package rush

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.entity.pokeball.EmptyPokeBallEntity
import com.cobblemon.mod.common.pokemon.activestate.InactivePokemonState
import com.cobblemon.mod.common.util.isTrading
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ChunkResult
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.BossEvent
import net.minecraft.world.InteractionResult
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.damagesource.DamageTypes
import net.minecraft.world.entity.AreaEffectCloud
import net.minecraft.world.entity.TamableAnimal
import net.minecraft.world.entity.item.PrimedTnt
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.ChunkAccess
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.levelgen.Heightmap
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal class RushHunt(
    private val lobby: RushLobby,
    private val arena: RushArena,
    private val items: RushItems,
    private val isBattling: (ServerPlayer) -> Boolean,
    private val openStarter: (ServerPlayer) -> Unit
) {
    private val logger = LoggerFactory.getLogger("Pokemon Rush Hunt")
    private val display = RushDisplay()
    private var round: HuntRound? = null
    private var lastResult: RushArena.Standings? = null
    private var resultUntil = 0L
    private var originalSpawn: Spawn? = null
    private val pendingCleanup = mutableSetOf<UUID>()
    private val completedCleanup = mutableSetOf<UUID>()

    fun registerEvents() {
        ServerLifecycleEvents.SERVER_STARTED.register { server -> loadJournal(server) }
        ServerLifecycleEvents.SERVER_STOPPING.register { server ->
            display.close(server)
            originalSpawn?.let { server.overworld().setDefaultSpawnPos(it.position, it.angle) }
        }
        ServerLifecycleEvents.SERVER_STOPPED.register {
            round?.bar?.removeAllPlayers()
            round = null
            lastResult = null
            resultUntil = 0L
            originalSpawn = null
            pendingCleanup.clear()
            completedCleanup.clear()
        }
        ServerTickEvents.END_SERVER_TICK.register { server -> tick(server) }
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ -> round?.bar?.removePlayer(handler.player) }

        AttackEntityCallback.EVENT.register { attacker, _, _, target, _ ->
            if (attacker is ServerPlayer && target is ServerPlayer && !canAttack(attacker.uuid, target.uuid)) {
                InteractionResult.FAIL
            } else InteractionResult.PASS
        }
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, source, _ ->
            val target = entity as? ServerPlayer ?: return@register true
            if (isFinishing(target.uuid) && !source.`is`(DamageTypes.FELL_OUT_OF_WORLD)) return@register false
            val attacker = playerAttacker(source)
            attacker == null || canAttack(attacker, target.uuid)
        }
        ServerLivingEntityEvents.AFTER_DEATH.register { entity, source ->
            val victim = entity as? ServerPlayer ?: return@register
            val game = round ?: return@register
            if (game.phase != Phase.HUNT || hasExpired(game) || victim.uuid !in game.deployed ||
                victim.level().dimension() != Level.OVERWORLD) return@register
            game.pendingDeathCompensation.merge(victim.uuid, 1, Int::plus)
            val attacker = playerAttacker(source) ?: return@register
            if (attacker == victim.uuid || attacker !in game.deployed || !canAttack(attacker, victim.uuid)) return@register
            val killer = victim.serverLevel().server.playerList.getPlayer(attacker) ?: return@register
            if (killer.isAlive && killer.level() === victim.level()) items.rewardKill(killer)
        }
        UseBlockCallback.EVENT.register { player, _, _, _ ->
            if (isFinishing(player.uuid)) InteractionResult.FAIL else InteractionResult.PASS
        }
        UseItemCallback.EVENT.register { player, _, hand ->
            val stack = player.getItemInHand(hand)
            if (isFinishing(player.uuid)) InteractionResultHolder.fail(stack) else InteractionResultHolder.pass(stack)
        }
        CobblemonEvents.THROWN_POKEBALL_HIT.subscribe(Consumer { event ->
            val game = round ?: return@Consumer
            val owner = event.pokeBall.owner as? ServerPlayer ?: return@Consumer
            if (owner.uuid !in game.roster || event.pokeBall.level().dimension() != Level.OVERWORLD) return@Consumer
            if (game.phase == Phase.HUNT && !hasExpired(game)) game.captures[event.pokeBall] = owner.uuid
            else event.cancel()
        })
        CobblemonEvents.BATTLE_STARTED_PRE.subscribe(Consumer { event ->
            val game = round ?: return@Consumer
            val players = event.battle.playerUUIDs.toList()
            if (players.any(::isFinishing) || (game.phase == Phase.ARENA &&
                    players.any(game.roster::containsKey) && !arena.isLaunching(players)) ||
                (game.phase == Phase.HUNT && players.size > 1 &&
                    !canAttack(players[0], players[1]))) {
                event.cancel()
            }
        })
    }

    fun registerCommands(rush: LiteralArgumentBuilder<CommandSourceStack>) {
        rush.then(literal("info").executes { context ->
            val source = context.source
            val info = displaySnapshot(source.server, round)
            source.sendSuccess({ chatLines(info.summary + info.settings) }, false)
            1
        })
        rush.then(literal("teams").executes { context ->
            val source = context.source
            val info = displaySnapshot(source.server, round)
            val lines = buildList {
                for ((team, members) in listOf(RushLobby.Team.A to info.teamA, RushLobby.Team.B to info.teamB)) {
                    add(Component.literal("${team.name} 队 · ${members.size} 人").withColor(team.color))
                    addAll(members.ifEmpty { listOf(Component.literal("暂无队员").withStyle(ChatFormatting.GRAY)) })
                }
            }
            source.sendSuccess({ chatLines(lines) }, false)
            1
        })
        rush.then(literal("start").requires { it.hasPermission(2) }
            .executes { start(it.source) }
            .then(argument("seconds", IntegerArgumentType.integer(1)).executes {
                start(it.source, IntegerArgumentType.getInteger(it, "seconds"))
            }))
        rush.then(literal("abort").requires { it.hasPermission(2) }.executes { abort(it.source) })
        // Brigadier merges this branch with the lobby point command.
        rush.then(literal("setpoint").requires { it.hasPermission(2) }
            .then(literal("preparation").executes { setPreparationPoint(it.source) }))
        arena.registerCommands(rush, ::hasRound)
    }

    fun isEnrolled(id: UUID): Boolean = round?.roster?.containsKey(id) == true

    fun hasRound(): Boolean = round != null

    fun ownsLocation(id: UUID): Boolean = round?.let { id in it.roster && it.phase != Phase.COUNTDOWN } == true

    fun handleArrival(server: MinecraftServer, player: ServerPlayer, respawn: Boolean): Boolean {
        val game = round
        if (game != null && player.uuid in game.roster) {
            when (game.phase) {
                Phase.COUNTDOWN -> Unit
                Phase.HUNT -> {
                    if (!hasExpired(game)) {
                        if (respawn || player.uuid !in game.deployed || !insideHunt(player)) deploy(server, game, player)
                        game.bar.addPlayer(player)
                    }
                    return true
                }
                Phase.TRANSITION, Phase.ARENA -> {
                    if (respawn || !arena.isFighting(player.uuid)) arena.onPlayerUnavailable(player.uuid)
                    transfer(server, game, player)
                    return true
                }
            }
        }
        if (player.uuid in pendingCleanup) {
            clearInventory(player)
            completedCleanup.add(player.uuid)
        }
        arena.cleanReturningPlayer(server, player)
        return false
    }

    private fun start(source: CommandSourceStack, seconds: Int? = null): Int {
        if (round != null) return failure(source, "当前已有一局，请先用 /rush abort 返回大厅。")
        val server = source.server
        val roster = lobby.onlineRoster(server)
        if (!hasBothTeams(roster.values)) return failure(source, "大厅中的 A 队和 B 队都需要有在线玩家。")
        if (onlinePlayers(server, roster.keys).any { !it.isAlive || isBattling(it) || it.isTrading() }) {
            return failure(source, "请等所有参赛者存活并退出对战、交易后再开局。")
        }
        if (roster.keys.any(arena::needsCleanup)) return failure(source, "有参赛者的上一局宝可梦尚未清理，请先召回宝可梦并重新登录。")
        val prep = preparationPoint(server)
        val lobbyLevel = server.getLevel(RushLobby.WORLD) ?: return failure(source, "大厅维度尚未加载。")
        if (!RushLobby.isSafeSpawn(lobbyLevel, prep.position) || insidePreparation(lobby.lobbyPosition(server), prep)) {
            return failure(source, "准备区不可用。请用 /rush setpoint preparation 设置安全且远离大厅出生点的位置。")
        }

        val preset = arena.settings(server)
        val settings = if (seconds == null) preset else preset.copy(huntSeconds = seconds)
        if (!arena.validPoints(lobbyLevel, settings, lobby.lobbyPosition(server)) { insidePreparation(it, prep) }) {
            return failure(source, "擂台点位不可用。请用 /rush setpoint arena_a 和 arena_b 设置两个安全、独立且位于准备区外的位置。")
        }
        val game = HuntRound(roster, prep, settings)
        round = game
        lastResult = null
        game.bar.name = Component.literal("正在寻找主世界出生点")
        onlinePlayers(server, roster.keys).forEach(game.bar::addPlayer)
        return success(source, "已锁定 ${roster.size} 名参赛者，正在寻找主世界出生点。")
    }

    private fun tick(server: MinecraftServer) {
        flushCompletedCleanup(server)
        val game = round
        if (game == null) {
            updateDisplay(server)
            return
        }
        val players = onlinePlayers(server, game.roster.keys)
        game.captures.keys.removeIf { ball ->
            // 丢失的球也要结束捕捉，避免它已排队的回调在转场后写入队伍。
            if (!ball.isAlive) ball.captureFuture.complete(false)
            ball.captureFuture.isDone
        }
        when (game.phase) {
            Phase.COUNTDOWN -> tickCountdown(server, game, players)
            Phase.HUNT -> {
                val remaining = game.deadline - System.nanoTime()
                if (remaining <= 0) {
                    beginTransition(server, game, players)
                    updateDisplay(server)
                    return
                }
                val suppliesSeconds = game.settings.midgameSeconds
                val suppliesReady = game.settings.huntSeconds >= suppliesSeconds && remaining <= nanos(suppliesSeconds)
                for (player in players) {
                    if (!player.isAlive) continue
                    if (player.uuid !in game.deployed || !insideHunt(player)) deploy(server, game, player)
                    if (player.uuid !in game.deployed || !insideHunt(player)) continue
                    game.pendingDeathCompensation.remove(player.uuid)?.let { items.compensateDeath(player, it) }
                    // 等客户端确认跨维度投送，避免加载画面覆盖初始宝可梦选择界面。
                    if (!player.isChangingDimension && game.pendingStarters.remove(player.uuid)) openStarter(player)
                    if (suppliesReady && game.midgameRecipients.add(player.uuid)) items.giveMidgameSupplies(player)
                }
                updateBar(game, "捕捉剩余", game.settings.huntSeconds)
            }
            Phase.TRANSITION, Phase.ARENA -> {
                for (player in players) {
                    val spectatingInLobby = player.level().dimension() == RushLobby.WORLD && arena.isSpectating(player.uuid)
                    if (player.isAlive && (player.uuid !in game.prepared ||
                            (!game.aborting && !arena.isFighting(player.uuid) && !spectatingInLobby && !inPreparation(player, game.preparation)))) {
                        transfer(server, game, player)
                    }
                }
                if (game.phase == Phase.TRANSITION && players.filter { it.isAlive }.all { it.uuid in game.prepared }) {
                    if (game.aborting) {
                        announce(server, game, "本局已结束，可以重新分队开局。")
                        closeRound(game)
                    } else {
                        game.phase = Phase.ARENA
                        announce(server, game, "捕捉阶段结束，已进入对战准备区。")
                        arena.start(server, game.roster, game.settings)
                    }
                }
                if (!game.aborting) {
                    server.getLevel(RushLobby.WORLD)?.players()?.filter { player ->
                        player.uuid !in game.roster && !player.hasPermissions(2) && !arena.isSpectating(player.uuid) &&
                            inPreparation(player, game.preparation)
                    }?.forEach { lobby.sendToLobby(server, it) }
                }
                if (game.phase == Phase.ARENA && arena.tick(server, game.prepared)) {
                    lastResult = arena.standings()
                    resultUntil = System.nanoTime() + nanos(8)
                    arena.finish(server)
                    closeRound(game)
                    players.filter { it.isAlive }.forEach { lobby.sendToLobby(server, it) }
                }
            }
        }
        updateDisplay(server)
    }

    private fun updateDisplay(server: MinecraftServer) {
        val game = round
        display.update(server, game?.roster?.keys.orEmpty()) { displaySnapshot(server, game) }
    }

    private fun displaySnapshot(server: MinecraftServer, game: HuntRound?): RushHudPayload {
        val now = System.nanoTime()
        val settings = game?.settings ?: arena.settings(server)
        val standings = arena.standings()
        val members = lobby.members(server, game?.roster).groupBy { it.team }
        val teamA = members[RushLobby.Team.A].orEmpty()
        val teamB = members[RushLobby.Team.B].orEmpty()
        val format = if (settings.format.battleType.slotsPerActor == 2) "双打" else "单打"
        fun remaining(deadline: Long): Long = ceil((deadline - now) / 1_000_000_000.0).toLong().coerceAtLeast(0)

        val phase = when (game?.phase) {
            null -> "等待开局"
            Phase.COUNTDOWN -> if (game.spawn == null) "寻找出生点" else "开局倒计时 ${RushDisplay.time(remaining(game.deadline))}"
            Phase.HUNT -> "捕捉剩余 ${RushDisplay.time(remaining(game.deadline))}"
            Phase.TRANSITION -> if (game.aborting) "正在结束本局" else "前往对战准备区"
            Phase.ARENA -> standings.nextMatchAt?.let { "开战剩余 ${RushDisplay.time(remaining(it))}" } ?: "擂台赛"
        }
        val summary = buildList {
            add(Component.literal("$phase · $format").withStyle(ChatFormatting.AQUA))
            if (game == null) {
                add(Component.literal("预设轮数 ${settings.rounds}").withStyle(ChatFormatting.YELLOW))
                add(teamValues("${teamA.count { it.online }} 人", "${teamB.count { it.online }} 人"))
                lastResult?.takeIf { now - resultUntil < 0 }?.let { result ->
                    add(Component.literal("${result.result ?: "上局结束"} · ${result.scoreA} : ${result.scoreB}").withStyle(ChatFormatting.GOLD))
                }
            } else {
                val elapsed = RushDisplay.time(TimeUnit.NANOSECONDS.toSeconds(now - game.searchStarted))
                add(Component.literal("用时 $elapsed · 轮打 ${standings.round}/${settings.rounds}").withStyle(ChatFormatting.YELLOW))
                add(teamValues("${standings.scoreA} 分", "${standings.scoreB} 分"))
                if (game.phase == Phase.HUNT && remaining(game.protectedUntil) > 0) {
                    add(Component.literal("交战保护 ${RushDisplay.time(remaining(game.protectedUntil))}").withStyle(ChatFormatting.GREEN))
                }
            }
        }
        val timing = listOf(
            Component.literal("捕捉时长 ${RushDisplay.time(settings.huntSeconds.toLong())}"),
            Component.literal("场前准备 ${settings.beforeSeconds} 秒 · 场间准备 ${settings.betweenSeconds} 秒"),
            Component.literal("中场物资在剩余 ${RushDisplay.time(settings.midgameSeconds.toLong())} 时发放")
        )
        return RushHudPayload(summary, timing, RushDisplay.teamLine(teamA, standings.fighters), RushDisplay.teamLine(teamB, standings.fighters))
    }

    private fun teamValues(a: String, b: String): Component = Component.empty()
        .append(Component.literal("A 队 $a").withColor(RushLobby.Team.A.color))
        .append("  /  ")
        .append(Component.literal("B 队 $b").withColor(RushLobby.Team.B.color))

    private fun chatLines(lines: List<Component>): Component = Component.empty().apply {
        for ((index, line) in lines.withIndex()) {
            if (index > 0) append("\n")
            append(line)
        }
    }

    private fun tickCountdown(server: MinecraftServer, game: HuntRound, players: List<ServerPlayer>) {
        if (game.spawn == null) {
            val search = game.search
            if (search == null) {
                val candidate = randomCandidate(server.overworld())
                if (candidate == null || game.attempts >= 40 || System.nanoTime() - game.searchStarted >= nanos(90)) {
                    cancelCountdown(server, game, "未能在指定范围内找到安全出生点，本局已取消。")
                    return
                }
                game.search = SpawnSearch(candidate, server.overworld().chunkSource.getChunkFuture(
                    candidate.x shr 4, candidate.z shr 4, ChunkStatus.FULL, true
                ))
                game.attempts++
                return
            }
            if (!search.ready.isDone) {
                if (System.nanoTime() - game.searchStarted >= nanos(90)) {
                    cancelCountdown(server, game, "等待主世界区块超时，本局已取消。")
                }
                return
            }
            game.search = null
            val world = server.overworld()
            if (!search.ready.isCompletedExceptionally && search.ready.getNow(null)?.isSuccess() == true) {
                val pos = world.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, search.column)
                if (isSafeHuntSpawn(world, pos)) {
                    game.spawn = Spawn(pos)
                    game.deadline = System.nanoTime() + nanos(COUNTDOWN_SECONDS)
                }
            }
            return
        }
        players.forEach(game.bar::addPlayer)
        if (!hasExpired(game)) {
            updateBar(game, "开局倒计时", COUNTDOWN_SECONDS)
            return
        }

        val ready = players.filter { it.isAlive && it.level().dimension() == RushLobby.WORLD && !isBattling(it) && !it.isTrading() }
        if (ready.size != players.size || !hasBothTeams(ready.mapNotNull { game.roster[it.uuid] })) {
            cancelCountdown(server, game, "参赛者已离开大厅、掉线或进入其他活动，本局已取消。")
            return
        }
        val world = server.overworld()
        val spawn = game.spawn ?: return
        if (!isSafeHuntSpawn(world, spawn.position)) {
            cancelCountdown(server, game, "选中的出生点已变为不安全，本局已取消。")
            return
        }
        originalSpawn = Spawn(world.sharedSpawnPos, world.sharedSpawnAngle)
        // 先保存回滚位置和实际参赛者的待清理记录，再更改出生点及玩家状态。
        pendingCleanup.addAll(ready.map { it.uuid })
        saveJournal(server)
        world.setDefaultSpawnPos(spawn.position, spawn.angle)
        game.phase = Phase.HUNT
        for (player in ready) deploy(server, game, player)
        val now = System.nanoTime()
        game.deadline = now + nanos(game.settings.huntSeconds)
        game.protectedUntil = now + nanos(PROTECTION_SECONDS)
        announce(server, game, "捕捉开始。共同出生点 ${spawn.position.x} ${spawn.position.y} ${spawn.position.z}，前三分钟禁止玩家互相攻击。")
        updateBar(game, "捕捉剩余", game.settings.huntSeconds)
    }

    private fun deploy(server: MinecraftServer, game: HuntRound, player: ServerPlayer) {
        val spawn = game.spawn ?: return
        if (!teleport(player, server.overworld(), spawn)) return
        player.setGameMode(GameType.SURVIVAL)
        if (game.deployed.add(player.uuid)) {
            if (pendingCleanup.add(player.uuid)) saveJournal(server)
            clearInventory(player)
            items.giveDeploymentItems(player)
            game.pendingStarters.add(player.uuid)
        }
    }

    private fun beginTransition(server: MinecraftServer, game: HuntRound, players: List<ServerPlayer>) {
        game.phase = Phase.TRANSITION
        game.bar.removeAllPlayers()
        players.filter { it.isAlive }.forEach { it.setGameMode(GameType.ADVENTURE) }
        restoreSpawn(server)
        announce(server, game, "捕捉已停止，正在收尾已开始的捕捉和对战。")
    }

    private fun transfer(server: MinecraftServer, game: HuntRound, player: ServerPlayer) {
        val id = player.uuid
        if (id in game.captures.values) return
        val battle = BattleRegistry.getBattleByParticipatingPlayer(player)
        if (battle != null && (id !in game.prepared || game.aborting)) {
            if (game.stoppingBattles.add(battle.battleId)) battle.stop()
            return
        }
        val level = server.getLevel(RushLobby.WORLD) ?: return
        val clean = id !in game.prepared && (!game.aborting || id in pendingCleanup)
        if (clean) {
            player.stopRiding()
            Cobblemon.storage.getParty(player).filter { it.state !is InactivePokemonState }.forEach { it.recall() }
        }
        if (game.aborting) {
            if (!lobby.sendToLobby(server, player)) return
        } else {
            if (!teleport(player, level, game.preparation)) return
            player.setGameMode(GameType.ADVENTURE)
        }
        game.prepared.add(id)
        if (clean) {
            clearInventory(player)
            if (id in pendingCleanup) completedCleanup.add(id)
        }
    }

    private fun abort(source: CommandSourceStack): Int {
        val server = source.server
        val game = round ?: return failure(source, "当前没有正在进行的 Rush 对局。")
        if (game.phase == Phase.COUNTDOWN) {
            cancelCountdown(server, game, "管理员取消了开局。")
        } else if (game.phase == Phase.ARENA) {
            arena.abort()
        } else {
            game.aborting = true
            game.prepared.clear()
            beginTransition(server, game, onlinePlayers(server, game.roster.keys))
        }
        return success(source, "已安排本局参赛者返回大厅。")
    }

    private fun cancelCountdown(server: MinecraftServer, game: HuntRound, message: String) {
        announce(server, game, message)
        closeRound(game)
    }

    private fun closeRound(game: HuntRound) {
        game.bar.removeAllPlayers()
        round = null
    }

    private fun setPreparationPoint(source: CommandSourceStack): Int {
        if (round != null) return failure(source, "请先结束当前对局。")
        val player = source.playerOrException
        val pos = player.blockPosition()
        val point = Spawn(pos, player.yRot)
        if (player.level().dimension() != RushLobby.WORLD || !RushLobby.isSafeSpawn(player.serverLevel(), pos)) {
            return failure(source, "请先站到 Rush 大厅维度中可安全落脚的位置。")
        }
        if (insidePreparation(lobby.lobbyPosition(source.server), point)) {
            return failure(source, "大厅出生点不能位于准备区内。")
        }
        source.server.commandStorage.set(PREP_STORAGE, spawnTag(point))
        return success(source, "已设置准备区中心 ${pos.x} ${pos.y} ${pos.z}，水平各 $PREP_RADIUS 格，高度上下各 $PREP_HEIGHT 格。")
    }

    private fun loadJournal(server: MinecraftServer) {
        val tag = server.commandStorage.get(JOURNAL)
        originalSpawn = readSpawn(tag.getCompound("originalSpawn"))
        tag.getCompound("pending").allKeys.mapNotNullTo(pendingCleanup) { runCatching { UUID.fromString(it) }.getOrNull() }
        restoreSpawn(server)
    }

    private fun restoreSpawn(server: MinecraftServer) {
        val saved = originalSpawn ?: return
        server.overworld().setDefaultSpawnPos(saved.position, saved.angle)
        // 世界和玩家数据保存完成后，才移除崩溃时使用的恢复记录。
        if (server.saveEverything(true, false, true)) {
            originalSpawn = null
            saveJournal(server)
        }
    }

    private fun saveJournal(server: MinecraftServer) {
        val tag = CompoundTag()
        originalSpawn?.let { tag.put("originalSpawn", spawnTag(it)) }
        if (pendingCleanup.isNotEmpty()) {
            val cleanup = CompoundTag()
            pendingCleanup.forEach { cleanup.putBoolean(it.toString(), true) }
            tag.put("pending", cleanup)
        }
        server.commandStorage.set(JOURNAL, tag)
        server.overworld().dataStorage.save()
    }

    private fun flushCompletedCleanup(server: MinecraftServer) {
        if (completedCleanup.isEmpty()) return
        server.playerList.saveAll()
        pendingCleanup.removeAll(completedCleanup)
        completedCleanup.clear()
        saveJournal(server)
    }

    private fun canAttack(attacker: UUID, target: UUID): Boolean {
        if (attacker == target) return true
        val game = round ?: return true
        if (game.phase == Phase.ARENA) return attacker !in game.roster && target !in game.roster
        if (game.phase != Phase.HUNT) return !isFinishing(attacker) && !isFinishing(target)
        val attackerTeam = game.roster[attacker]
        val targetTeam = game.roster[target]
        if (attackerTeam == null && targetTeam == null) return true
        return attackerTeam != null && targetTeam != null && attackerTeam != targetTeam &&
            !hasExpired(game) && System.nanoTime() >= game.protectedUntil
    }

    private fun playerAttacker(source: DamageSource): UUID? = when (val cause = source.entity) {
        is ServerPlayer -> cause.uuid
        is TamableAnimal -> cause.ownerUUID
        else -> when (val direct = source.directEntity) {
            is Projectile -> (direct.owner as? ServerPlayer)?.uuid
            is PrimedTnt -> (direct.owner as? ServerPlayer)?.uuid
            is AreaEffectCloud -> (direct.owner as? ServerPlayer)?.uuid
            else -> null
        }
    }

    private fun isFinishing(id: UUID): Boolean = round?.let { game ->
        id in game.roster && (game.phase == Phase.TRANSITION || (game.phase == Phase.HUNT && hasExpired(game)))
    } == true

    private fun updateBar(game: HuntRound, title: String, totalSeconds: Int) {
        val seconds = ceil((game.deadline - System.nanoTime()) / 1_000_000_000.0).toInt().coerceIn(0, totalSeconds)
        val protection = if (game.phase == Phase.HUNT) {
            ceil((game.protectedUntil - System.nanoTime()) / 1_000_000_000.0).toInt().coerceAtLeast(0)
        } else 0
        if (game.displayedSeconds == seconds && game.displayedProtection == protection) return
        game.displayedSeconds = seconds
        game.displayedProtection = protection
        val suffix = if (protection > 0) " · 交战保护 $protection 秒" else ""
        game.bar.name = Component.literal("$title $seconds 秒$suffix")
        game.bar.progress = seconds.toFloat() / totalSeconds
    }

    private fun announce(server: MinecraftServer, game: HuntRound, message: String) {
        onlinePlayers(server, game.roster.keys).forEach { it.sendSystemMessage(Component.literal(message)) }
        logger.info(message)
    }

    internal data class Spawn(val position: BlockPos, val angle: Float = 0f)
    private data class SpawnSearch(val column: BlockPos, val ready: CompletableFuture<ChunkResult<ChunkAccess>>)
    private enum class Phase { COUNTDOWN, HUNT, TRANSITION, ARENA }

    private class HuntRound(
        val roster: Map<UUID, RushLobby.Team>, val preparation: Spawn, val settings: RushArena.Settings
    ) {
        var phase = Phase.COUNTDOWN
        var spawn: Spawn? = null
        var search: SpawnSearch? = null
        var attempts = 0
        val searchStarted = System.nanoTime()
        var deadline = 0L
        var protectedUntil = 0L
        var displayedSeconds = -1
        var displayedProtection = -1
        var aborting = false
        val deployed = mutableSetOf<UUID>()
        val pendingStarters = mutableSetOf<UUID>()
        val pendingDeathCompensation = mutableMapOf<UUID, Int>()
        val midgameRecipients = mutableSetOf<UUID>()
        val prepared = mutableSetOf<UUID>()
        val stoppingBattles = mutableSetOf<UUID>()
        val captures = mutableMapOf<EmptyPokeBallEntity, UUID>()
        val bar = ServerBossEvent(Component.empty(), BossEvent.BossBarColor.GREEN, BossEvent.BossBarOverlay.PROGRESS)
    }

    internal companion object {
        const val COUNTDOWN_SECONDS = 5
        const val PROTECTION_SECONDS = 180
        const val SPAWN_RANGE = 4000
        const val HUNT_RANGE = 5000
        const val PREP_RADIUS = 12
        const val PREP_HEIGHT = 4
        val PREP_STORAGE = ResourceLocation.fromNamespaceAndPath("rush", "preparation")
        val JOURNAL = ResourceLocation.fromNamespaceAndPath("rush", "hunt_recovery")
        val DEFAULT_PREPARATION = Spawn(BlockPos(64, 65, 0))

        fun hasBothTeams(teams: Collection<RushLobby.Team>): Boolean = RushLobby.Team.entries.all { it in teams }
        fun nanos(seconds: Int): Long = TimeUnit.SECONDS.toNanos(seconds.toLong())
        private fun hasExpired(game: HuntRound): Boolean = System.nanoTime() - game.deadline >= 0
        fun onlinePlayers(server: MinecraftServer, ids: Set<UUID>): List<ServerPlayer> = ids.mapNotNull { server.playerList.getPlayer(it) }
        fun insideHunt(player: ServerPlayer): Boolean = player.level().dimension() == Level.OVERWORLD &&
            abs(player.x) <= HUNT_RANGE && abs(player.z) <= HUNT_RANGE && player.serverLevel().worldBorder.isWithinBounds(player.blockPosition())
        fun insidePreparation(pos: BlockPos, point: Spawn): Boolean =
            abs(pos.x - point.position.x) <= PREP_RADIUS && abs(pos.z - point.position.z) <= PREP_RADIUS &&
                abs(pos.y - point.position.y) <= PREP_HEIGHT
        fun inPreparation(player: ServerPlayer, point: Spawn): Boolean =
            player.level().dimension() == RushLobby.WORLD && insidePreparation(player.blockPosition(), point)
        fun isSafeHuntSpawn(level: ServerLevel, pos: BlockPos): Boolean = RushLobby.isSafeSpawn(level, pos) &&
            !level.getBlockState(pos.below()).`is`(Blocks.MAGMA_BLOCK)

        fun randomCandidate(level: ServerLevel): BlockPos? {
            val border = level.worldBorder
            val minX = maxOf(-SPAWN_RANGE, ceil(border.minX - 0.5).toInt())
            val minZ = maxOf(-SPAWN_RANGE, ceil(border.minZ - 0.5).toInt())
            val maxX = minOf(SPAWN_RANGE - 1, floor(border.maxX - 0.5).toInt())
            val maxZ = minOf(SPAWN_RANGE - 1, floor(border.maxZ - 0.5).toInt())
            if (minX > maxX || minZ > maxZ) return null
            val random = ThreadLocalRandom.current()
            return BlockPos(random.nextInt(minX, maxX + 1), 0, random.nextInt(minZ, maxZ + 1))
        }

        fun teleport(player: ServerPlayer, level: ServerLevel, spawn: Spawn): Boolean {
            val pos = spawn.position
            player.stopRiding()
            return player.teleportTo(level, pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5, emptySet(), spawn.angle, 0f)
        }

        fun clearInventory(player: ServerPlayer) {
            player.containerMenu.carried = ItemStack.EMPTY
            player.inventory.clearContent()
            player.closeContainer()
            player.inventory.clearContent()
            player.enderChestInventory.clearContent()
            player.containerMenu.broadcastChanges()
        }

        fun preparationPoint(server: MinecraftServer): Spawn = readSpawn(server.commandStorage.get(PREP_STORAGE)) ?: DEFAULT_PREPARATION
        fun readSpawn(tag: CompoundTag): Spawn? = NbtUtils.readBlockPos(tag, "position").orElse(null)?.let { Spawn(it, tag.getFloat("angle")) }
        fun spawnTag(spawn: Spawn): CompoundTag = CompoundTag().also {
            it.put("position", NbtUtils.writeBlockPos(spawn.position))
            it.putFloat("angle", spawn.angle)
        }

        fun success(source: CommandSourceStack, message: String): Int {
            source.sendSuccess({ Component.literal(message) }, false)
            return 1
        }
        fun failure(source: CommandSourceStack, message: String): Int {
            source.sendFailure(Component.literal(message))
            return 0
        }
    }
}
