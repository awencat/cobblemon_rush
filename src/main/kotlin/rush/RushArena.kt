package rush

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.api.battles.model.BattleEndResult
import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.battles.BattleBuilder
import com.cobblemon.mod.common.battles.BattleFormat
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.battles.ErroredBattleStart
import com.cobblemon.mod.common.battles.SuccessfulBattleStart
import com.cobblemon.mod.common.net.messages.client.battle.BattleEndPacket
import com.cobblemon.mod.common.net.serverhandling.battle.SpectateBattleHandler
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import rush.RushHunt.Companion.failure
import rush.RushHunt.Companion.nanos
import rush.RushHunt.Companion.readSpawn
import rush.RushHunt.Companion.spawnTag
import rush.RushHunt.Companion.success
import rush.RushHunt.Companion.teleport
import rush.RushHunt.Spawn
import rush.RushLobby.Team
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.function.Consumer

internal class RushArena(private val clearPokemon: (ServerPlayer) -> Boolean) {
    private val logger = LoggerFactory.getLogger("Pokemon Rush Arena")
    private val battleEnds = ConcurrentLinkedQueue<BattleEnd>()
    private val pendingCleanup = mutableSetOf<UUID>()
    private var tournament: Tournament? = null
    private var launching: Pairing? = null
    @Volatile private var trackedBattle: UUID? = null

    fun registerEvents() {
        CobblemonEvents.BATTLE_ENDED.subscribe(Consumer { event ->
            val battle = event.battle
            if (battle.battleId == trackedBattle) {
                battleEnds.add(BattleEnd(battle.battleId, event.result, battle.winners.map { it.uuid }, event.forfeitedBy?.uuid))
            }
        })
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            onPlayerUnavailable(handler.player.uuid, disconnected = true)
        }
        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            server.commandStorage.get(CLEANUP).allKeys.mapNotNullTo(pendingCleanup) {
                runCatching { UUID.fromString(it) }.getOrNull()
            }
        }
        ServerLifecycleEvents.SERVER_STOPPED.register {
            tournament = null
            trackedBattle = null
            launching = null
            pendingCleanup.clear()
            battleEnds.clear()
        }
    }

    fun registerCommands(rush: LiteralArgumentBuilder<CommandSourceStack>, hasRound: () -> Boolean) {
        rush.then(literal("rounds").requires { it.hasPermission(2) }
            .executes { success(it.source, "当前设置为 ${settings(it.source.server).rounds} 轮。") }
            .then(argument("count", IntegerArgumentType.integer(1, 4)).executes {
                val count = IntegerArgumentType.getInteger(it, "count")
                updateSettings(it.source, hasRound, "已设置轮打次数为 $count 轮。") { tag -> tag.putInt("rounds", count) }
            }))
        val formats = literal("format").requires { it.hasPermission(2) }
        for (mode in listOf("singles", "doubles")) {
            formats.then(literal(mode).executes {
                updateSettings(it.source, hasRound, "已设置擂台为${if (mode == "doubles") "双打" else "单打"}。") { tag ->
                    tag.putBoolean("doubles", mode == "doubles")
                }
            })
        }
        rush.then(formats)
        val duration = literal("duration").requires { it.hasPermission(2) }.executes { context ->
            val tag = context.source.server.commandStorage.get(CONFIG)
            val values = Timing.entries.joinToString("，") { "${it.label} ${it.read(tag)} 秒" }
            success(context.source, "下一局预设 $values。")
        }
        for (timing in Timing.entries) {
            duration.then(literal(timing.key).then(argument("seconds", IntegerArgumentType.integer(timing.minimum)).executes {
                val seconds = IntegerArgumentType.getInteger(it, "seconds")
                saveSetting(it.source.server) { tag -> tag.putInt(timing.key, seconds) }
                success(it.source, "已将下一局的${timing.label}设为 $seconds 秒。")
            }))
        }
        rush.then(duration)
        rush.then(literal("setpoint").requires { it.hasPermission(2) }
            .then(literal("arena_a").executes { setPoint(it.source, hasRound, Team.A) })
            .then(literal("arena_b").executes { setPoint(it.source, hasRound, Team.B) }))
    }

    fun settings(server: MinecraftServer): Settings {
        val tag = server.commandStorage.get(CONFIG)
        return Settings(
            tag.getInt("rounds").coerceIn(1, 4),
            if (tag.getBoolean("doubles")) BattleFormat.GEN_9_DOUBLES else BattleFormat.GEN_9_SINGLES,
            readSpawn(tag.getCompound("A")) ?: Spawn(BlockPos(96, 65, 0), -90f),
            readSpawn(tag.getCompound("B")) ?: Spawn(BlockPos(108, 65, 0), 90f),
            huntSeconds = Timing.HUNT.read(tag),
            beforeSeconds = Timing.BEFORE.read(tag),
            betweenSeconds = Timing.BETWEEN.read(tag),
            midgameSeconds = Timing.MIDGAME.read(tag)
        )
    }

    fun validPoints(level: ServerLevel, settings: Settings, lobby: BlockPos, insideWaiting: (BlockPos) -> Boolean): Boolean {
        val a = settings.pointA.position
        val b = settings.pointB.position
        return a != b && listOf(a, b).all { it != lobby && !insideWaiting(it) && RushLobby.isSafeSpawn(level, it) }
    }

    fun start(server: MinecraftServer, roster: Map<UUID, Team>, settings: Settings) {
        val a = roster.filterValues { it == Team.A }.keys.toList()
        val b = roster.filterValues { it == Team.B }.keys.toList()
        val largerIsA = a.size >= b.size
        val larger = if (largerIsA) a else b
        val smaller = (if (largerIsA) b else a).shuffled()
        var cursor = 0
        val schedule = (1..settings.rounds).flatMap { round ->
            larger.shuffled().map { player ->
                val opponent = smaller[cursor % smaller.size]
                cursor++
                if (largerIsA) Pairing(round, player, opponent) else Pairing(round, opponent, player)
            }
        }
        val game = Tournament(roster, settings, schedule)
        tournament = game
        pendingCleanup.addAll(roster.keys)
        saveCleanup(server)
        announce(server, game, "擂台赛共 ${settings.rounds} 轮 ${schedule.size} 场。首场将在 ${settings.beforeSeconds} 秒后开始。")
    }

    fun isLaunching(players: List<UUID>): Boolean = launching?.let { pair ->
        players.size == 2 && pair.a in players && pair.b in players
    } == true

    fun isFighting(player: UUID): Boolean = tournament?.bout?.let { player in it.pairing } == true

    fun isSpectating(player: UUID): Boolean = tournament?.bout?.spectators?.contains(player) == true

    fun onPlayerUnavailable(player: UUID, disconnected: Boolean = false) {
        val bout = tournament?.bout ?: return
        if (player !in bout.pairing) {
            bout.spectators.remove(player)
            BattleRegistry.getBattle(bout.id)?.spectators?.remove(player)
            return
        }
        bout.unavailable.add(player)
        if (disconnected) {
            bout.disconnected = true
            BattleRegistry.getBattle(bout.id)?.let { stopBout(bout, it) }
        }
    }

    private fun stopBout(bout: Bout, battle: PokemonBattle) {
        if (bout.stopRequested || battle.ended) return
        bout.stopRequested = true
        battle.stop()
    }

    fun abort() {
        tournament?.aborted = true
    }

    fun needsCleanup(player: UUID): Boolean = player in pendingCleanup

    fun cleanReturningPlayer(server: MinecraftServer, player: ServerPlayer) {
        if (!needsCleanup(player.uuid) || tournament?.roster?.containsKey(player.uuid) == true) return
        if (tryCleanup(player)) saveCleanup(server)
        else player.sendSystemMessage(Component.literal("上一局的宝可梦待清理。请结束对战与交易，取回寄存宝可梦后重新登录。"))
    }

    fun standings(): Standings {
        val game = tournament ?: return Standings()
        val round = game.schedule.getOrElse(game.index) { game.schedule.last() }.round
        val pair = game.bout?.pairing
        val fighters = if (pair == null) emptySet() else setOf(pair.a, pair.b)
        val nextMatchAt = game.readyAt.takeIf { pair == null && !game.aborted && game.index < game.schedule.size }
        val result = if (game.aborted || game.index == game.schedule.size) game.outcome() else null
        return Standings(round, game.scoreA, game.scoreB, fighters, nextMatchAt, result)
    }

    // 返回 true 时，先显示最终比分，再结算整局。
    fun tick(server: MinecraftServer, prepared: Set<UUID>): Boolean {
        val game = tournament ?: return true
        val now = System.nanoTime()
        val bout = game.bout
        while (true) {
            val result = battleEnds.poll() ?: break
            if (bout?.id == result.id) bout.result = result
        }
        if (bout != null) {
            val battle = BattleRegistry.getBattle(bout.id)
            for (id in listOf(bout.pairing.a, bout.pairing.b)) {
                if (onlineFighter(server, id, prepared) == null) bout.unavailable.add(id)
            }
            if (battle == null) {
                trackedBattle = null
                game.bout = null
                if (!game.aborted) {
                    val pair = bout.pairing
                    val result = bout.result
                    val completedWinner = result?.takeIf { it.reason == BattleEndResult.VICTORY || it.reason == BattleEndResult.FORFEIT }
                        ?.winners?.singleOrNull()?.takeIf { it in pair } ?: when {
                        result?.reason == BattleEndResult.FORFEIT && result.forfeitedBy == pair.a -> pair.b
                        result?.reason == BattleEndResult.FORFEIT && result.forfeitedBy == pair.b -> pair.a
                        else -> null
                    }
                    val winner = completedWinner ?: bout.unavailable.singleOrNull()?.let(pair::other)
                    val reason = when {
                        completedWinner != null -> "对战结束"
                        bout.disconnected && winner != null -> "掉线选手判负"
                        bout.disconnected -> "选手掉线，本场结束"
                        bout.unavailable.isNotEmpty() -> "有选手离场"
                        else -> "对战结束"
                    }
                    score(server, game, pair, winner, reason)
                }
            } else if (!bout.stopRequested && (game.aborted || bout.unavailable.isNotEmpty())) {
                stopBout(bout, battle)
            } else if (!bout.stopRequested && battle.started && !battle.ended) {
                syncSpectators(server, game, bout, battle, prepared)
            }
        }
        if (game.bout != null) return false
        if (game.aborted || game.index == game.schedule.size) return true
        if (now - game.readyAt >= 0) launch(server, game, prepared)
        return false
    }

    private fun syncSpectators(server: MinecraftServer, game: Tournament, bout: Bout, battle: PokemonBattle, prepared: Set<UUID>) {
        val target = server.playerList.getPlayer(bout.pairing.a) ?: return
        val level = target.serverLevel()
        bout.spectators.removeIf { it !in game.roster && it !in battle.spectators }
        val lobbySpectators = battle.spectators.filter { server.playerList.getPlayer(it)?.level() === level }
        for (id in game.roster.keys + lobbySpectators) {
            if (id in bout.pairing) continue
            val player = server.playerList.getPlayer(id)
            val participates = id in game.roster
            if (player == null || !player.isAlive || (participates && id !in prepared) || player.level() !== level) {
                bout.spectators.remove(id)
                if (battle.spectators.remove(id) && player != null) BattleEndPacket().sendToPlayer(player)
                continue
            }
            if (bout.spectators.add(id) && RushLobby.isSafeSpawn(level, SPECTATOR_POINT.position)) {
                teleport(player, level, SPECTATOR_POINT)
            }
            if (participates && id !in battle.spectators) SpectateBattleHandler.spectateBattle(target, player)
        }
        // Cobblemon closes the spectating UI for everyone still watching when the battle ends.
    }

    private fun launch(server: MinecraftServer, game: Tournament, prepared: Set<UUID>) {
        val pair = game.schedule[game.index]
        val a = onlineFighter(server, pair.a, prepared)
        val b = onlineFighter(server, pair.b, prepared)
        val required = game.settings.format.battleType.slotsPerActor
        val available = listOfNotNull(a, b).filter { Cobblemon.storage.getParty(it).count() >= required }
        if (a == null || b == null) {
            score(server, game, pair, available.singleOrNull()?.uuid, "有选手无法到场")
            return
        }
        if (available.size != 2) {
            score(server, game, pair, available.singleOrNull()?.uuid, "出战队伍不足 $required 只宝可梦")
            return
        }
        val level = a.serverLevel()
        val pointA = game.settings.pointA
        val pointB = game.settings.pointB
        if (!RushLobby.isSafeSpawn(level, pointA.position) || !RushLobby.isSafeSpawn(level, pointB.position) ||
            !teleport(a, level, pointA) || !teleport(b, level, pointB)) {
            score(server, game, pair, null, "点位不可用")
            return
        }
        launching = pair
        try {
            when (val result = BattleBuilder.pvp1v1(a, b, battleFormat = game.settings.format, cloneParties = true, healFirst = true)) {
                is SuccessfulBattleStart -> {
                    val id = result.battle.battleId
                    game.bout = Bout(pair, id)
                    trackedBattle = id
                    announce(server, game, "第 ${pair.round} 轮 · ${a.scoreboardName} 对战 ${b.scoreboardName}。")
                }
                is ErroredBattleStart -> {
                    logger.warn("Rush arena battle failed: {}", result.errors.joinToString(" / ") { it.getMessageFor(a).string })
                    score(server, game, pair, null, "Cobblemon 开战失败")
                }
                else -> score(server, game, pair, null, "Cobblemon 返回未知开战结果")
            }
        } finally {
            launching = null
        }
    }

    private fun onlineFighter(server: MinecraftServer, id: UUID, prepared: Set<UUID>): ServerPlayer? =
        server.playerList.getPlayer(id)?.takeIf {
            id in prepared && it.isAlive && !it.isSpectator && it.level().dimension() == RushLobby.WORLD
        }

    private fun score(server: MinecraftServer, game: Tournament, pair: Pairing, winner: UUID?, reason: String) {
        val outcome = when (winner) {
            pair.a -> { game.scoreA++; "A 队加 1 分" }
            pair.b -> { game.scoreB++; "B 队加 1 分" }
            else -> "本场双方均未得分"
        }
        val match = game.index % (game.schedule.size / game.settings.rounds) + 1
        announce(server, game, "第 ${pair.round} 轮第 $match 场，$reason。$outcome。")
        game.index++
        game.readyAt = System.nanoTime() + nanos(game.settings.betweenSeconds)
    }

    fun finish(server: MinecraftServer) {
        val game = tournament ?: return
        announce(server, game, "擂台赛结束。${game.outcome()}。最终比分 A 队 ${game.scoreA} 比 ${game.scoreB} B 队。")
        for (id in game.roster.keys) {
            val player = server.playerList.getPlayer(id) ?: continue
            if (!tryCleanup(player)) {
                player.sendSystemMessage(Component.literal("本局宝可梦待清理。请结束对战与交易，取回寄存宝可梦后重新登录。"))
            }
        }
        saveCleanup(server)
        tournament = null
    }

    private fun tryCleanup(player: ServerPlayer): Boolean {
        if (!clearPokemon(player)) return false
        pendingCleanup.remove(player.uuid)
        return true
    }

    private fun saveCleanup(server: MinecraftServer) {
        val tag = CompoundTag()
        pendingCleanup.forEach { tag.putBoolean(it.toString(), true) }
        server.commandStorage.set(CLEANUP, tag)
        server.overworld().dataStorage.save()
    }

    private fun announce(server: MinecraftServer, game: Tournament, message: String) {
        audience(server, game).forEach { it.sendSystemMessage(Component.literal(message)) }
        logger.info(message)
    }

    private fun audience(server: MinecraftServer, game: Tournament): List<ServerPlayer> =
        server.playerList.players.filter { it.uuid in game.roster || it.level().dimension() == RushLobby.WORLD }

    private fun setPoint(source: CommandSourceStack, hasRound: () -> Boolean, team: Team): Int {
        val player = source.playerOrException
        val pos = player.blockPosition()
        if (player.level().dimension() != RushLobby.WORLD || !RushLobby.isSafeSpawn(player.serverLevel(), pos)) {
            return failure(source, "请站在 Rush 大厅维度内可安全落脚的位置。")
        }
        return updateSettings(source, hasRound, "已设置 ${team.name} 队选手点位 ${pos.x} ${pos.y} ${pos.z}。") {
            it.put(team.name, spawnTag(Spawn(pos, player.yRot)))
        }
    }

    private fun updateSettings(source: CommandSourceStack, hasRound: () -> Boolean, message: String, change: (CompoundTag) -> Unit): Int {
        if (hasRound()) return failure(source, "请在两局之间修改擂台设置。")
        saveSetting(source.server, change)
        return success(source, message)
    }

    private fun saveSetting(server: MinecraftServer, change: (CompoundTag) -> Unit) {
        val tag = server.commandStorage.get(CONFIG)
        change(tag)
        server.commandStorage.set(CONFIG, tag)
    }

    internal data class Settings(
        val rounds: Int, val format: BattleFormat, val pointA: Spawn, val pointB: Spawn,
        val huntSeconds: Int, val beforeSeconds: Int, val betweenSeconds: Int, val midgameSeconds: Int
    )

    private enum class Timing(val key: String, val label: String, val defaultSeconds: Int, val minimum: Int) {
        HUNT("hunt", "捕捉时长", 1200, 1),
        BEFORE("before", "场前准备", 8, 0),
        BETWEEN("between", "场间准备", 8, 0),
        MIDGAME("midgame", "中场物资发放时的捕捉剩余时间", 300, 1);

        fun read(tag: CompoundTag): Int =
            if (tag.contains(key, Tag.TAG_INT.toInt())) tag.getInt(key).coerceAtLeast(minimum) else defaultSeconds
    }

    internal data class Standings(
        val round: Int = 0, val scoreA: Int = 0, val scoreB: Int = 0,
        val fighters: Set<UUID> = emptySet(), val nextMatchAt: Long? = null, val result: String? = null
    )

    private data class Pairing(val round: Int, val a: UUID, val b: UUID) {
        operator fun contains(player: UUID): Boolean = player == a || player == b
        fun other(player: UUID): UUID = if (player == a) b else a
    }

    private data class BattleEnd(val id: UUID, val reason: BattleEndResult, val winners: List<UUID>, val forfeitedBy: UUID?)

    private class Bout(val pairing: Pairing, val id: UUID) {
        var result: BattleEnd? = null
        var stopRequested = false
        var disconnected = false
        val unavailable = mutableSetOf<UUID>()
        val spectators = mutableSetOf<UUID>()
    }

    private class Tournament(val roster: Map<UUID, Team>, val settings: Settings, val schedule: List<Pairing>) {
        var index = 0
        var scoreA = 0
        var scoreB = 0
        var readyAt = System.nanoTime() + nanos(settings.beforeSeconds)
        var bout: Bout? = null
        var aborted = false

        fun outcome(): String = when {
            aborted -> "管理员结束了擂台赛"
            scoreA > scoreB -> "A 队获胜"
            scoreB > scoreA -> "B 队获胜"
            else -> "平局"
        }
    }

    private companion object {
        val SPECTATOR_POINT = Spawn(BlockPos(102, 65, 8), 180f)
        val CONFIG = ResourceLocation.fromNamespaceAndPath("rush", "arena")
        val CLEANUP = ResourceLocation.fromNamespaceAndPath("rush", "arena_cleanup")
    }
}
