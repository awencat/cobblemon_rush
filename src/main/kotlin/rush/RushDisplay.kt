package rush

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import java.util.Locale
import java.util.UUID

internal class RushDisplay {
    private var viewers = emptySet<ServerPlayer>()
    private var previous = RushHudPayload.EMPTY

    fun update(server: MinecraftServer, roster: Set<UUID>, snapshot: () -> RushHudPayload) {
        val audience = server.playerList.players.filterTo(mutableSetOf()) { player ->
            (player.uuid in roster || player.level().dimension() == RushLobby.WORLD) &&
                ServerPlayNetworking.canSend(player, RushHudPayload.TYPE)
        }
        if (viewers.any { it !in audience }) hide(server, viewers - audience)
        if (audience.isNotEmpty()) {
            val current = snapshot()
            val recipients = if (current == previous) audience - viewers else audience
            for (player in recipients) ServerPlayNetworking.send(player, current)
            previous = current
        }
        viewers = audience
    }

    fun close(server: MinecraftServer) {
        hide(server, viewers)
        viewers = emptySet()
        previous = RushHudPayload.EMPTY
    }

    private fun hide(server: MinecraftServer, players: Set<ServerPlayer>) {
        for (player in players) {
            if (server.playerList.getPlayer(player.uuid) === player && ServerPlayNetworking.canSend(player, RushHudPayload.TYPE)) {
                ServerPlayNetworking.send(player, RushHudPayload.EMPTY)
            }
        }
    }

    companion object {
        fun time(seconds: Long): String = if (seconds >= 3600) {
            String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
        }

        fun teamLine(members: List<RushLobby.Member>, fighters: Set<UUID>): List<Component> = members.map { member ->
            val (status, color) = when {
                !member.online -> "离线" to ChatFormatting.GRAY
                member.id in fighters -> "对战中" to ChatFormatting.GOLD
                else -> "在线" to ChatFormatting.GREEN
            }
            Component.literal(member.name).withColor(member.team.color)
                .append(Component.literal("  $status").withStyle(color))
        }
    }
}
