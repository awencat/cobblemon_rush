package rush

import com.cobblemon.mod.common.CobblemonItems
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.literal
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.slf4j.LoggerFactory
import rush.RushHunt.Companion.failure
import rush.RushHunt.Companion.nanos
import rush.RushHunt.Companion.success
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW

internal class RushItems {
    private val directory = FabricLoader.getInstance().configDir.resolve("rush")
    private val deployment = ItemFile(directory.resolve("deployment-items.json"), """
        [
          { "item": "cobblemon:poke_ball", "count": 16 },
          { "item": "minecraft:cooked_beef", "count": 8 }
        ]
    """.trimIndent())
    private val kills = ItemFile(directory.resolve("kill-rewards.json"), """
        [
          { "item": "cobblemon:poke_ball", "count": 4 }
        ]
    """.trimIndent())
    private val midgame = ItemFile(directory.resolve("midgame-supplies.json"), """
        [
          { "item": "cobblemon:exp_candy_xl", "count": 30 },
          { "item": "cobblemon:ability_capsule", "count": 3 }
        ]
    """.trimIndent())
    private val files = listOf(deployment, kills, midgame)
    private var checkedAt = 0L

    fun registerEvents() {
        ServerLifecycleEvents.SERVER_STARTED.register {
            for (file in files) file.createDefault()
            reload()
        }
        ServerTickEvents.END_SERVER_TICK.register {
            if (System.nanoTime() - checkedAt >= nanos(1)) reload()
        }
    }

    fun registerCommands(rush: LiteralArgumentBuilder<CommandSourceStack>) {
        rush.then(literal("reload").requires { it.hasPermission(2) }
            .then(literal("items").executes {
                val errors = reload()
                if (errors.isEmpty()) success(it.source, "已重载投送物品、击杀奖励和中场物资配置。")
                else failure(it.source, errors.joinToString("；"))
            }))
    }

    fun giveDeploymentItems(player: ServerPlayer) = deployment.giveTo(player)

    fun rewardKill(player: ServerPlayer) = kills.giveTo(player)

    fun compensateDeath(player: ServerPlayer, deaths: Int) {
        player.inventory.placeItemBackInInventory(ItemStack(CobblemonItems.EXPERIENCE_CANDY_L, deaths))
    }

    fun giveMidgameSupplies(player: ServerPlayer) {
        if (midgame.giveTo(player)) player.sendSystemMessage(Component.literal("中场物资已发放。"))
    }

    private fun reload(): List<String> {
        checkedAt = System.nanoTime()
        return files.mapNotNull(ItemFile::refresh)
    }

    private class ItemFile(private val path: Path, private val template: String) {
        private var lastRead: String? = null
        private var error: String? = null
        private var stacks = emptyList<ItemStack>()

        fun createDefault() {
            if (!Files.notExists(path)) return
            try {
                Files.createDirectories(path.parent)
                Files.writeString(path, "$template\n", CREATE_NEW)
            } catch (exception: IOException) {
                if (Files.notExists(path)) LOGGER.warn("Could not create {}", path, exception)
            }
        }

        fun refresh(): String? {
            val contents = try {
                Files.readString(path)
            } catch (exception: IOException) {
                lastRead = null
                return reject(exception.message ?: "无法读取文件")
            }
            if (contents == lastRead) return error
            lastRead = contents
            try {
                stacks = parse(contents)
                error = null
                LOGGER.info("Loaded {} with {} item stacks", path.fileName, stacks.size)
            } catch (exception: RuntimeException) {
                return reject(exception.message ?: "JSON 格式错误")
            } catch (exception: IOException) {
                return reject(exception.message ?: "JSON 格式错误")
            }
            return null
        }

        fun giveTo(player: ServerPlayer): Boolean {
            for (stack in stacks) player.inventory.placeItemBackInInventory(stack.copy())
            return stacks.isNotEmpty()
        }

        private fun reject(reason: String): String {
            val message = "${path.fileName}：$reason"
            if (error != message) LOGGER.warn("Keeping the last loaded item stacks for {}: {}", path.fileName, reason)
            error = message
            return message
        }

        private fun parse(contents: String): List<ItemStack> {
            val array = JsonReader(StringReader(contents)).use { reader ->
                val entries = ARRAY_ADAPTER.read(reader)
                require(entries != null && reader.peek() == JsonToken.END_DOCUMENT) { "需要一个 JSON 数组" }
                entries
            }
            return array.mapIndexed { index, entry ->
                val label = "第 ${index + 1} 条"
                require(entry.isJsonObject) { "$label 需要一个物品对象" }
                val row = entry.asJsonObject
                val rawId = row.get("item")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val id = rawId?.let(ResourceLocation::tryParse)
                val item = id?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) }
                require(item != null && item != Items.AIR) { "$label 的物品 ID 无效或未注册：$rawId" }
                val count = row.get("count")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()
                val limit = item.defaultMaxStackSize
                require(count != null && count in 1..limit) { "$label 的 count 必须是 1 到 $limit 的整数" }
                ItemStack(item, count)
            }
        }
    }

    private companion object {
        val LOGGER = LoggerFactory.getLogger("Pokemon Rush Items")
        val ARRAY_ADAPTER = Gson().getAdapter(JsonArray::class.java)
    }
}
