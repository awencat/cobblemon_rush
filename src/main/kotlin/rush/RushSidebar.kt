package rush

import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.numbers.BlankFormat
import net.minecraft.network.protocol.game.ClientboundResetScorePacket
import net.minecraft.network.protocol.game.ClientboundSetDisplayObjectivePacket
import net.minecraft.network.protocol.game.ClientboundSetObjectivePacket
import net.minecraft.network.protocol.game.ClientboundSetScorePacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.scores.DisplaySlot
import net.minecraft.world.scores.Scoreboard
import net.minecraft.world.scores.criteria.ObjectiveCriteria
import java.util.Locale
import java.util.Optional
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class RushSidebar {
    private val viewers = mutableSetOf<ServerPlayer>()
    private var previousLines = emptyList<Component>()

    fun update(
        server: MinecraftServer,
        settings: RushArena.Settings,
        roster: Set<UUID> = emptySet(),
        startedAt: Long? = null,
        standings: RushArena.Standings = RushArena.Standings()
    ) {
        val audience = server.playerList.players.filterTo(mutableSetOf()) {
            it.uuid in roster || it.level().dimension() == RushLobby.WORLD
        }
        for (player in viewers - audience) {
            if (server.playerList.getPlayer(player.uuid) === player) hide(server, player)
        }
        val joined = audience - viewers
        for (player in joined) {
            player.connection.send(ClientboundSetObjectivePacket(OBJECTIVE, ClientboundSetObjectivePacket.METHOD_ADD))
            player.connection.send(ClientboundSetDisplayObjectivePacket(DisplaySlot.SIDEBAR, OBJECTIVE))
        }
        viewers.retainAll(audience)
        viewers.addAll(joined)
        if (audience.isEmpty()) return

        val format = if (settings.format.battleType.slotsPerActor == 2) "双打" else "单打"
        val lines = buildList {
            if (startedAt == null) {
                add(Component.literal("等待开局").withStyle(ChatFormatting.AQUA))
                add(Component.literal("预设规则 $format").withStyle(ChatFormatting.YELLOW))
                add(Component.literal("预设轮数 ${settings.rounds}").withStyle(ChatFormatting.GREEN))
            } else {
                val elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt)
                val time = String.format(Locale.ROOT, "%02d:%02d:%02d", elapsed / 3600, elapsed / 60 % 60, elapsed % 60)
                add(Component.literal("本局时长 $time").withStyle(ChatFormatting.AQUA))
                add(Component.literal("本局规则 $format").withStyle(ChatFormatting.YELLOW))
                add(Component.literal("轮打 ${standings.round}/${settings.rounds}").withStyle(ChatFormatting.GREEN))
                add(Component.literal("A 队积分 ${standings.scoreA}").withStyle(RushLobby.Team.A.color))
                add(Component.literal("B 队积分 ${standings.scoreB}").withStyle(RushLobby.Team.B.color))
            }
            add(Component.literal("捕捉时长 ${settings.huntSeconds} 秒").withStyle(ChatFormatting.WHITE))
            add(Component.literal("场前准备 ${settings.beforeSeconds} 秒").withStyle(ChatFormatting.WHITE))
            add(Component.literal("场间准备 ${settings.betweenSeconds} 秒").withStyle(ChatFormatting.WHITE))
            add(Component.literal("中场物资在剩余 ${settings.midgameSeconds} 秒发放").withStyle(ChatFormatting.WHITE))
        }
        for (index in lines.size until previousLines.size) {
            val packet = ClientboundResetScorePacket("rush_line_$index", OBJECTIVE.name)
            audience.forEach { it.connection.send(packet) }
        }
        for ((index, line) in lines.withIndex()) {
            val recipients = if (line == previousLines.getOrNull(index)) joined else audience
            if (recipients.isEmpty()) continue
            val packet = ClientboundSetScorePacket("rush_line_$index", OBJECTIVE.name, -index,
                Optional.of(line), Optional.of(BlankFormat.INSTANCE))
            recipients.forEach { it.connection.send(packet) }
        }
        previousLines = lines
    }

    fun close(server: MinecraftServer) {
        viewers.filter { server.playerList.getPlayer(it.uuid) === it }.forEach { hide(server, it) }
        viewers.clear()
    }

    private fun hide(server: MinecraftServer, player: ServerPlayer) {
        player.connection.send(ClientboundSetObjectivePacket(OBJECTIVE, ClientboundSetObjectivePacket.METHOD_REMOVE))
        player.connection.send(ClientboundSetDisplayObjectivePacket(DisplaySlot.SIDEBAR, server.scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR)))
    }

    private companion object {
        val OBJECTIVE = Scoreboard().addObjective("rush_arena", ObjectiveCriteria.DUMMY,
            Component.literal("Pokémon Rush").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD),
            ObjectiveCriteria.RenderType.INTEGER, false, BlankFormat.INSTANCE)
    }
}
