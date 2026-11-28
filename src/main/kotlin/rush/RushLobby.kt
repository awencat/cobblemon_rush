package rush

import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.damagesource.DamageTypes
import net.minecraft.world.item.BlockItem
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ButtonBlock
import net.minecraft.world.level.block.entity.CommandBlockEntity
import net.minecraft.world.level.block.state.properties.AttachFace
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.BlockHitResult
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.UUID
import java.util.function.Consumer

internal class RushLobby {
    private val logger = LoggerFactory.getLogger("Pokemon Rush Lobby")
    private val teams = mutableMapOf<UUID, Team>()
    private val previousNameTeams = mutableMapOf<String, String>()
    private val pendingArrivals = mutableMapOf<UUID, Boolean>()
    private val teamButtonPresses = mutableMapOf<BlockPos, TeamButtonPress>()

    fun registerEvents(hunt: RushHunt) {
        ServerPlayConnectionEvents.JOIN.register { handler, _, _ -> pendingArrivals.putIfAbsent(handler.player.uuid, false) }
        ServerPlayerEvents.AFTER_RESPAWN.register { _, player, _ -> pendingArrivals[player.uuid] = true }
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register { player, origin, destination ->
            if (!hunt.ownsLocation(player.uuid) && origin.dimension() == WORLD && destination.dimension() != WORLD && !player.hasPermissions(2)) {
                pendingArrivals[player.uuid] = true
            }
        }
        ServerTickEvents.END_SERVER_TICK.register { server ->
            if (teamButtonPresses.isNotEmpty()) {
                val level = server.getLevel(WORLD)
                teamButtonPresses.values.removeIf { level == null || !isPoweredButton(level, it.button) }
            }
            sendArrivalsToLobby(server, hunt)
        }
        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            clearNameTeams(server)
            if (server.getLevel(WORLD) == null) logger.error("Rush lobby dimension is missing: {}", LOBBY_ID)
            else logger.info("Rush lobby dimension loaded: {}", LOBBY_ID)
        }
        ServerLifecycleEvents.SERVER_STOPPING.register(::clearNameTeams)
        ServerLifecycleEvents.SERVER_STOPPED.register {
            pendingArrivals.clear()
            teamButtonPresses.clear()
            teams.clear()
        }

        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, source, _ ->
            entity.level().dimension() != WORLD || source.`is`(DamageTypes.FELL_OUT_OF_WORLD)
        }
        PlayerBlockBreakEvents.BEFORE.register { level, player, _, _, _ ->
            level.dimension() != WORLD || player.hasPermissions(2)
        }
        UseBlockCallback.EVENT.register { player, level, hand, hit ->
            if (level.dimension() != WORLD) return@register InteractionResult.PASS
            if (level is ServerLevel && player is ServerPlayer && player.isAlive && !player.isSpectator) {
                pressTeamButton(level, player, hit)?.let { return@register it }
            }
            if (!player.hasPermissions(2) && player.getItemInHand(hand).item is BlockItem) {
                InteractionResult.FAIL
            } else {
                InteractionResult.PASS
            }
        }
        CobblemonEvents.POKEMON_ENTITY_SPAWN.subscribe(Consumer { event ->
            if (event.entity.level().dimension() == WORLD) event.cancel()
        })
    }

    fun registerCommands(rush: LiteralArgumentBuilder<CommandSourceStack>, hunt: RushHunt) {
        rush.then(literal("lobby").executes { context ->
            val player = context.source.playerOrException
            if (hunt.ownsLocation(player.uuid)) return@executes failure(context.source, "本局进行时由服务器安排传送。")
            if (sendToLobby(context.source.server, player)) 1
            else failure(context.source, "大厅出生点不可用，请联系管理员。")
        })
        val join = literal("join")
        for (team in Team.entries) {
            join.then(literal(team.name.lowercase(Locale.ROOT))
                .executes { joinFromSource(it.source, team, hunt) }
                .then(argument("player", EntityArgument.player()).requires { it.hasPermission(2) }.executes {
                    joinFromSource(it.source, team, hunt) { EntityArgument.getPlayer(it, "player") }
                }))
        }
        rush.then(join)
        rush.then(literal("team").then(literal("random-all").requires { it.hasPermission(2) }.executes {
            randomizeTeams(it.source, hunt)
        }))
        rush.then(literal("leave").executes { context ->
            val player = context.source.playerOrException
            if (hunt.isEnrolled(player.uuid)) return@executes failure(context.source, "本局名单已锁定。")
            val oldTeam = teams.remove(player.uuid)
                ?: return@executes failure(context.source, "你还没有加入队伍。")
            updateNameTeam(context.source.server, player, null)
            success(context.source, "已退出 ${oldTeam.name} 队。")
        })
        rush.then(literal("teams").executes { context -> showTeams(context.source) })
        rush.then(literal("setpoint").requires { it.hasPermission(2) }
            .then(literal("lobby").executes { context ->
                if (hunt.hasRound()) failure(context.source, "请先结束当前对局。")
                else setLobbySpawn(context.source)
            }))
    }

    fun onlineRoster(server: MinecraftServer): Map<UUID, Team> = server.playerList.players
        .filter { it.level().dimension() == WORLD }
        .mapNotNull { player -> teams[player.uuid]?.let { player.uuid to it } }.toMap()

    private fun sendArrivalsToLobby(server: MinecraftServer, hunt: RushHunt) {
        if (pendingArrivals.isEmpty()) return
        val arrivals = pendingArrivals.toMap()
        pendingArrivals.clear()
        for ((id, respawn) in arrivals) {
            val player = server.playerList.getPlayer(id) ?: continue
            if (!player.isAlive) continue
            updateNameTeam(server, player, teams[id])
            if (hunt.handleArrival(server, player, respawn)) continue
            if (sendToLobby(server, player)) {
                val team = teams[id]
                val message = if (team == null) "欢迎来到 Rush 大厅。用 /rush join a 或 /rush join b 分队。"
                else "已返回 Rush 大厅。你在 ${team.name} 队。"
                player.sendSystemMessage(Component.literal(message))
            } else {
                player.sendSystemMessage(Component.literal("大厅出生点不可用，请联系管理员。"))
            }
        }
    }

    fun sendToLobby(server: MinecraftServer, player: ServerPlayer): Boolean {
        val level = server.getLevel(WORLD) ?: return false
        val tag = server.commandStorage.get(SPAWN_STORAGE)
        val position = NbtUtils.readBlockPos(tag, "position").orElse(DEFAULT_SPAWN)
        val saved = LobbySpawn(position, tag.getFloat("yaw"), tag.getFloat("pitch"))
        val spawn = when {
            isSafeSpawn(level, saved.position) -> saved
            saved.position != DEFAULT_SPAWN && isSafeSpawn(level, DEFAULT_SPAWN) -> LobbySpawn()
            else -> return false
        }
        val pos = spawn.position
        player.stopRiding()
        if (!player.teleportTo(level, pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5, emptySet(), spawn.yaw, spawn.pitch)) {
            return false
        }
        if (!player.hasPermissions(2)) player.setGameMode(GameType.ADVENTURE)
        return true
    }

    private fun setLobbySpawn(source: CommandSourceStack): Int {
        val player = source.playerOrException
        val level = player.serverLevel()
        val pos = player.blockPosition()
        if (level.dimension() != WORLD) return failure(source, "请先用 /rush lobby 进入 Rush 大厅。")
        if (!isSafeSpawn(level, pos)) return failure(source, "请站在实地上，确保脚部和头部各有一格空气。")

        val tag = CompoundTag()
        tag.put("position", NbtUtils.writeBlockPos(pos))
        tag.putFloat("yaw", player.yRot)
        tag.putFloat("pitch", player.xRot)
        source.server.commandStorage.set(SPAWN_STORAGE, tag)
        return success(source, "已设置大厅出生点 ${pos.x} ${pos.y} ${pos.z}。")
    }

    fun lobbyPosition(server: MinecraftServer): BlockPos =
        NbtUtils.readBlockPos(server.commandStorage.get(SPAWN_STORAGE), "position").orElse(DEFAULT_SPAWN)

    private fun pressTeamButton(level: ServerLevel, player: ServerPlayer, hit: BlockHitResult): InteractionResult? {
        val state = level.getBlockState(hit.blockPos)
        if (state.block !is ButtonBlock) return null
        val support = when (state.getValue(BlockStateProperties.ATTACH_FACE)) {
            AttachFace.FLOOR -> Direction.DOWN
            AttachFace.CEILING -> Direction.UP
            AttachFace.WALL -> state.getValue(BlockStateProperties.HORIZONTAL_FACING).opposite
        }
        val pos = hit.blockPos.relative(support)
        val block = level.getBlockEntity(pos) as? CommandBlockEntity ?: return null
        if (!block.blockState.`is`(Blocks.COMMAND_BLOCK) || block.isAutomatic) return null
        val team = buttonTeam(block) ?: return null
        if (!state.getValue(ButtonBlock.POWERED) && !block.isPowered) {
            teamButtonPresses[pos] = TeamButtonPress(block, hit.blockPos, team, player.uuid)
        }
        // 让原版按钮发出脉冲，命令方块执行时再取本次按下它的玩家。
        return state.useWithoutItem(level, player, hit)
    }

    private fun joinFromSource(source: CommandSourceStack, team: Team, hunt: RushHunt, target: (() -> ServerPlayer)? = null): Int {
        if (source.entity == null && source.level.dimension() == WORLD) {
            val pos = BlockPos.containing(source.position)
            val block = source.level.getBlockEntity(pos) as? CommandBlockEntity
            if (block != null && source.position == block.commandBlock.position &&
                source.textName == block.commandBlock.name.string && buttonTeam(block) == team) {
                val press = teamButtonPresses.remove(pos)
                val player = press?.takeIf { it.block === block && it.team == team && isPoweredButton(source.level, it.button) }
                    ?.let { source.server.playerList.getPlayer(it.player) }
                if (player == null || !player.isAlive || player.isSpectator) {
                    throw NO_BUTTON_PRESS.create()
                }
                return joinTeam(source, player, team, hunt)
            }
        }
        return joinTeam(source, target?.invoke() ?: source.playerOrException, team, hunt)
    }

    private fun isPoweredButton(level: ServerLevel, pos: BlockPos): Boolean {
        if (!level.hasChunkAt(pos)) return false
        val state = level.getBlockState(pos)
        return state.block is ButtonBlock && state.getValue(ButtonBlock.POWERED)
    }

    private fun buttonTeam(block: CommandBlockEntity): Team? {
        val command = block.commandBlock.command.trim().removePrefix("/")
        return Team.entries.firstOrNull { team ->
            val join = "rush join ${team.name.lowercase(Locale.ROOT)}"
            command == join || command == "$join @p" || (command.startsWith("$join @p[") && command.endsWith("]"))
        }
    }

    private fun joinTeam(source: CommandSourceStack, player: ServerPlayer, team: Team, hunt: RushHunt): Int {
        if (player.level().dimension() != WORLD) return failure(source, "请先用 /rush lobby 进入 Rush 大厅。")
        if (hunt.isEnrolled(player.uuid)) return failure(source, "本局名单已锁定。")
        val previousTeam = assignTeam(source.server, player, team)
        val message = when (previousTeam) {
            null -> "已加入 ${team.name} 队。"
            team -> "你已经在 ${team.name} 队。"
            else -> "已从 ${previousTeam.name} 队换到 ${team.name} 队。"
        }
        if (source.entity === player) return success(source, message)
        player.sendSystemMessage(Component.literal(message))
        return success(source, "${player.scoreboardName} 当前在 ${team.name} 队。")
    }

    private fun randomizeTeams(source: CommandSourceStack, hunt: RushHunt): Int {
        if (hunt.hasRound()) return failure(source, "请在两局之间随机分队。")
        val players = source.server.playerList.players.filter { it.level().dimension() == WORLD && it.isAlive && !it.isSpectator }.shuffled()
        if (players.isEmpty()) return failure(source, "大厅里没有可分队的在线玩家。")
        val offset = Team.entries.indices.random()
        for ((index, player) in players.withIndex()) {
            val team = Team.entries[(index + offset) % Team.entries.size]
            assignTeam(source.server, player, team)
            player.sendSystemMessage(Component.literal("随机分队完成。你在 ${team.name} 队。"))
        }
        val a = players.count { teams[it.uuid] == Team.A }
        return success(source, "随机分队完成。A 队 $a 人，B 队 ${players.size - a} 人。")
    }

    private fun assignTeam(server: MinecraftServer, player: ServerPlayer, team: Team): Team? {
        val previous = teams.put(player.uuid, team)
        updateNameTeam(server, player, team)
        return previous
    }

    private fun updateNameTeam(server: MinecraftServer, player: ServerPlayer, team: Team?) {
        val scoreboard = server.scoreboard
        val name = player.scoreboardName
        val current = scoreboard.getPlayersTeam(name)
        val isRushTeam = Team.entries.any { it.scoreboardTeam == current?.name }
        if (team == null) {
            val previous = previousNameTeams.remove(name)?.let(scoreboard::getPlayerTeam)
            if (isRushTeam && current != null) scoreboard.removePlayerFromTeam(name, current)
            if (isRushTeam && previous != null) scoreboard.addPlayerToTeam(name, previous)
            return
        }
        if (current?.name == team.scoreboardTeam) return
        if (current != null && !isRushTeam) previousNameTeams[name] = current.name
        val nameTeam = scoreboard.getPlayerTeam(team.scoreboardTeam) ?: scoreboard.addPlayerTeam(team.scoreboardTeam).also {
            it.displayName = Component.literal("${team.name} 队")
            it.color = team.color
        }
        scoreboard.addPlayerToTeam(name, nameTeam)
    }

    private fun clearNameTeams(server: MinecraftServer) {
        val scoreboard = server.scoreboard
        for ((playerName, teamName) in previousNameTeams) {
            if (Team.entries.any { it.scoreboardTeam == scoreboard.getPlayersTeam(playerName)?.name }) {
                scoreboard.getPlayerTeam(teamName)?.let { scoreboard.addPlayerToTeam(playerName, it) }
            }
        }
        previousNameTeams.clear()
        Team.entries.mapNotNull { scoreboard.getPlayerTeam(it.scoreboardTeam) }.forEach(scoreboard::removePlayerTeam)
    }

    private fun showTeams(source: CommandSourceStack): Int {
        val groups = Team.entries.map { team ->
            val names = source.server.playerList.players.filter { teams[it.uuid] == team }.map { it.scoreboardName }
            "${team.name} 队（${names.size} 人）${names.joinToString("、").ifEmpty { "暂无玩家" }}"
        }
        return success(source, groups.joinToString("\n"))
    }

    private fun success(source: CommandSourceStack, message: String): Int {
        source.sendSuccess({ Component.literal(message) }, false)
        return 1
    }

    private fun failure(source: CommandSourceStack, message: String): Int {
        source.sendFailure(Component.literal(message))
        return 0
    }

    enum class Team(val color: ChatFormatting, val scoreboardTeam: String) {
        A(ChatFormatting.RED, "rush_team_a"),
        B(ChatFormatting.BLUE, "rush_team_b")
    }

    private data class LobbySpawn(val position: BlockPos = DEFAULT_SPAWN, val yaw: Float = 0f, val pitch: Float = 0f)
    private data class TeamButtonPress(val block: CommandBlockEntity, val button: BlockPos, val team: Team, val player: UUID)

    companion object {
        private val LOBBY_ID: ResourceLocation = ResourceLocation.fromNamespaceAndPath("rush", "lobby")
        val WORLD = ResourceKey.create(Registries.DIMENSION, LOBBY_ID)
        private val SPAWN_STORAGE: ResourceLocation = ResourceLocation.fromNamespaceAndPath("rush", "lobby_spawn")
        private val DEFAULT_SPAWN = BlockPos(0, 65, 0)
        private val NO_BUTTON_PRESS = SimpleCommandExceptionType(Component.literal("请由玩家按下直接装在此命令方块上的按钮。"))

        fun isSafeSpawn(level: ServerLevel, pos: BlockPos): Boolean {
            val floor = pos.below()
            return !level.isOutsideBuildHeight(floor) && !level.isOutsideBuildHeight(pos.above()) &&
                level.worldBorder.isWithinBounds(pos) && level.isEmptyBlock(pos) && level.isEmptyBlock(pos.above()) &&
                level.getBlockState(floor).isFaceSturdy(level, floor, Direction.UP)
        }
    }
}
