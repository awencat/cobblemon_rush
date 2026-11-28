package rush

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.pokemon.activestate.InactivePokemonState
import com.cobblemon.mod.common.util.isTrading
import net.fabricmc.api.DedicatedServerModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory

class RushMod : DedicatedServerModInitializer {
    private val logger = LoggerFactory.getLogger("Pokemon Rush")

    override fun onInitializeServer() {
        val lobby = RushLobby()
        val arena = RushArena { player ->
            if (isBattling(player) || player.isTrading()) return@RushArena false
            Cobblemon.storage.getParty(player).filter { it.state !is InactivePokemonState }.forEach { it.recall() }
            clearPokemon(player).successful
        }
        val items = RushItems()
        val hunt = RushHunt(lobby, arena, items, ::isBattling) { player -> requestStarterSelection(player) }
        items.registerEvents()
        arena.registerEvents()
        hunt.registerEvents()
        lobby.registerEvents(hunt)

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            val storageCommand = literal("storage").requires { it.hasPermission(2) }
                .then(literal("inspect").then(argument("player", EntityArgument.player()).executes { context ->
                    inspectStorage(context.source, EntityArgument.getPlayer(context, "player"))
                }))
                .then(literal("clear").then(argument("players", EntityArgument.players()).executes { context ->
                    clearStorage(context.source, EntityArgument.getPlayers(context, "players"))
                }))

            val rush = literal("rush")
                .then(literal("starter").requires { it.hasPermission(2) }
                    .then(argument("player", EntityArgument.player()).executes { context ->
                        openStarterSelection(context.source, EntityArgument.getPlayer(context, "player"))
                    }))
                .then(storageCommand)
            lobby.registerCommands(rush, hunt)
            hunt.registerCommands(rush)
            items.registerCommands(rush)
            dispatcher.register(rush)
        }

        logger.info("Rush commands registered.")
    }

    private fun clearStorage(source: CommandSourceStack, players: Collection<ServerPlayer>): Int {
        var cleared = 0
        for (player in players) {
            val result = clearPokemon(player)
            if (result.successful) {
                cleared++
                if (players.size == 1) success(source, result.message)
            } else {
                failure(source, "${player.scoreboardName} 清理失败。${result.message}")
            }
        }
        if (players.size > 1) {
            val message = "已清理 $cleared/${players.size} 名玩家的宝可梦。"
            if (cleared > 0) success(source, message) else failure(source, message)
        }
        return cleared
    }

    private fun inspectStorage(source: CommandSourceStack, player: ServerPlayer): Int {
        val party = Cobblemon.storage.getParty(player)
        val pc = Cobblemon.storage.getPC(player)
        return success(source, "${player.scoreboardName} 的宝可梦数量：队伍 ${party.count()}，PC ${pc.count()}。")
    }

    private fun openStarterSelection(source: CommandSourceStack, player: ServerPlayer): Int {
        val error = requestStarterSelection(player)
        return if (error == null) success(source, "已为 ${player.scoreboardName} 打开初始宝可梦选择界面。")
        else failure(source, error)
    }

    private fun requestStarterSelection(player: ServerPlayer): String? {
        if (!player.isAlive || isBattling(player) || player.isTrading()) {
            return "请在玩家存活且退出对战和交易后开启初始宝可梦选择。"
        }
        if (Cobblemon.storage.getParty(player).any() || Cobblemon.storage.getPC(player).any()) {
            return "玩家的宝可梦队伍和 PC 都为空时才能重选初始宝可梦。"
        }

        val starterHandler = Cobblemon.starterHandler
        if (starterHandler.getStarterList(player).none { it.pokemon.isNotEmpty() }) {
            return "Cobblemon 当前没有可选的初始宝可梦。"
        }

        val data = Cobblemon.playerDataManager.getGenericData(player)
        data.starterSelected = false
        data.starterLocked = false
        data.starterUUID = null
        starterHandler.requestStarterChoice(player)
        data.sendToPlayer(player)
        return null
    }

    private fun clearPokemon(player: ServerPlayer): ClearResult {
        if (isBattling(player)) {
            return ClearResult("等该玩家的对战完全结束后再清理。")
        }
        if (player.isTrading()) return ClearResult("等该玩家退出交易后再清理。")

        val party = Cobblemon.storage.getParty(player)
        val pc = Cobblemon.storage.getPC(player)
        val partyPokemon = party.toList()
        val pcPokemon = pc.toList()
        if ((partyPokemon + pcPokemon).any { it.state !is InactivePokemonState || it.tetheringId != null }) {
            return ClearResult("清理前请召回宝可梦，并从牧场取回寄存的宝可梦。")
        }
        partyPokemon.forEach { party.remove(it) }
        pcPokemon.forEach { pc.remove(it) }
        if (party.any() || pc.any()) {
            return ClearResult("清理未完成。剩余队伍 ${party.count()} 只，PC ${pc.count()} 只。")
        }

        logger.info("Cleared Pokémon for {} ({}): party={}, PC={}", player.scoreboardName, player.uuid, partyPokemon.size, pcPokemon.size)
        return ClearResult(
            "已清理 ${player.scoreboardName} 的队伍 ${partyPokemon.size} 只和 PC ${pcPokemon.size} 只。",
            successful = true
        )
    }

    private fun isBattling(player: ServerPlayer): Boolean =
        BattleRegistry.getBattleByParticipatingPlayer(player) != null

    private fun success(source: CommandSourceStack, message: String): Int {
        source.sendSuccess({ Component.literal(message) }, false)
        return 1
    }

    private fun failure(source: CommandSourceStack, message: String): Int {
        source.sendFailure(Component.literal(message))
        return 0
    }

    private data class ClearResult(val message: String, val successful: Boolean = false)
}
