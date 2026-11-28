package rush.client

import com.cobblemon.mod.common.client.gui.battle.BattleGUI
import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents
import net.minecraft.ChatFormatting
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.network.chat.Component
import org.lwjgl.glfw.GLFW
import rush.RushHudPayload

class RushClient : ClientModInitializer {
    private val toggle = key("roster", GLFW.GLFW_KEY_K)
    private val previousPage = key("previous_page", GLFW.GLFW_KEY_PAGE_UP)
    private val nextPage = key("next_page", GLFW.GLFW_KEY_PAGE_DOWN)
    private val keys = listOf(toggle, previousPage, nextPage)
    private var info = RushHudPayload.EMPTY
    private var expanded = false
    private var page = 0
    private var battleScreen: BattleGUI? = null
    private val heldHudKeys = mutableSetOf<KeyMapping>()
    private val heldBattleKeys = mutableSetOf<Int>()

    override fun onInitializeClient() {
        keys.forEach(KeyBindingHelper::registerKeyBinding)
        ClientPlayNetworking.registerGlobalReceiver(RushHudPayload.TYPE) { payload, _ ->
            info = payload
            if (payload.summary.isEmpty()) closeRoster()
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            info = RushHudPayload.EMPTY
            closeRoster()
            heldHudKeys.clear()
            heldBattleKeys.clear()
        }
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            for (key in keys) {
                while (key.consumeClick()) {
                    if (client.screen == null && heldHudKeys.add(key)) useKey(key)
                }
                if (!key.isDown) heldHudKeys.remove(key)
            }
        }
        HudRenderCallback.EVENT.register { graphics, _ ->
            val client = Minecraft.getInstance()
            if (client.screen !is BattleGUI) render(client, graphics)
        }
        ScreenEvents.AFTER_INIT.register { client, screen, _, _ ->
            if (screen !is BattleGUI || screen === battleScreen) return@register
            battleScreen = screen
            ScreenEvents.afterRender(screen).register { _, graphics, _, _, _ -> render(client, graphics) }
            ScreenKeyboardEvents.allowKeyPress(screen).register onPress@{ _, code, scan, _ ->
                val key = keys.firstOrNull { it.matches(code, scan) }
                if (key == null || info.summary.isEmpty() || (key !== toggle && !expanded)) return@onPress true
                if (heldBattleKeys.add(code)) useKey(key)
                false
            }
            ScreenKeyboardEvents.afterKeyRelease(screen).register { _, code, _, _ -> heldBattleKeys.remove(code) }
            ScreenEvents.remove(screen).register {
                heldBattleKeys.clear()
                battleScreen = null
            }
        }
    }

    private fun useKey(key: KeyMapping) {
        if (info.summary.isEmpty()) return
        when (key) {
            toggle -> if (expanded) closeRoster() else expanded = true
            previousPage -> if (expanded) page--
            nextPage -> if (expanded) page++
        }
    }

    private fun closeRoster() {
        expanded = false
        page = 0
    }

    private fun render(client: Minecraft, graphics: GuiGraphics) {
        if (client.options.hideGui || info.summary.isEmpty()) return
        val font = client.font
        val lines = info.summary + Component.translatable("hud.rush.roster_hint", toggle.translatedKeyMessage)
            .withStyle(ChatFormatting.GRAY)
        val summaryWidth = minOf(lines.maxOf { font.width(it) } + 2 * PADDING, graphics.guiWidth() - 2 * MARGIN)
        val summaryHeight = lines.size * LINE + 2 * PADDING
        panel(graphics, MARGIN, MARGIN, summaryWidth, summaryHeight)
        lines.forEachIndexed { index, line ->
            draw(graphics, font, line, MARGIN + PADDING, MARGIN + PADDING + index * LINE, summaryWidth - 2 * PADDING)
        }
        if (expanded) renderRoster(graphics, font, summaryWidth, summaryHeight)
    }

    private fun renderRoster(graphics: GuiGraphics, font: Font, summaryWidth: Int, summaryHeight: Int) {
        val width = (graphics.guiWidth() - 2 * MARGIN).coerceAtMost(320)
        val x = graphics.guiWidth() - MARGIN - width
        val y = if (x >= 2 * MARGIN + summaryWidth) MARGIN else 2 * MARGIN + summaryHeight
        val fixedHeight = 2 * PADDING + LINE * (3 + info.settings.size)
        val availableRows = (graphics.guiHeight() - MARGIN - y - fixedHeight) / LINE
        if (width < 80 || availableRows < 1) return

        val rowCount = maxOf(info.teamA.size, info.teamB.size, 1)
        val rows = minOf(rowCount, availableRows)
        val pages = (rowCount - 1) / rows + 1
        page = page.coerceIn(0, pages - 1)

        panel(graphics, x, y, width, fixedHeight + rows * LINE)
        val left = x + PADDING
        val columnWidth = (width - 3 * PADDING) / 2
        val top = y + PADDING
        draw(graphics, font, Component.translatable("hud.rush.title").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD),
            left, top, width - 2 * PADDING)
        drawTeam(graphics, font, "A", ChatFormatting.RED, info.teamA, left, top + LINE, columnWidth, rows)
        drawTeam(graphics, font, "B", ChatFormatting.BLUE, info.teamB, left + columnWidth + PADDING, top + LINE, columnWidth, rows)

        var lineY = top + (2 + rows) * LINE
        for (line in info.settings) {
            draw(graphics, font, line, left, lineY, width - 2 * PADDING)
            lineY += LINE
        }
        if (pages > 1) {
            val hint = Component.translatable("hud.rush.page", page + 1, pages, previousPage.translatedKeyMessage, nextPage.translatedKeyMessage)
                .withStyle(ChatFormatting.GRAY)
            draw(graphics, font, hint, left, lineY, width - 2 * PADDING)
        }
    }

    private fun drawTeam(graphics: GuiGraphics, font: Font, team: String, color: ChatFormatting,
                         players: List<Component>, x: Int, y: Int, width: Int, rows: Int) {
        val heading = Component.translatable("hud.rush.team", team, players.size).withStyle(color, ChatFormatting.BOLD)
        draw(graphics, font, heading, x, y, width)
        for (row in 0 until rows) {
            val line = players.getOrNull(page * rows + row) ?: continue
            draw(graphics, font, line, x, y + (row + 1) * LINE, width)
        }
        if (players.isEmpty() && page == 0) {
            draw(graphics, font, Component.translatable("hud.rush.empty_team").withStyle(ChatFormatting.GRAY), x, y + LINE, width)
        }
    }

    private fun draw(graphics: GuiGraphics, font: Font, line: Component, x: Int, y: Int, width: Int) {
        val textWidth = font.width(line)
        if (textWidth <= width) {
            graphics.drawString(font, line, x, y, 0xFFFFFF, false)
            return
        }
        val pose = graphics.pose()
        val scale = width.toFloat() / textWidth
        pose.pushPose()
        pose.translate(x.toFloat(), y.toFloat(), 0f)
        pose.scale(scale, scale, 1f)
        graphics.drawString(font, line, 0, 0, 0xFFFFFF, false)
        pose.popPose()
    }

    private fun panel(graphics: GuiGraphics, x: Int, y: Int, width: Int, height: Int) {
        graphics.fill(x, y, x + width, y + height, 0xE5121620.toInt())
        graphics.fill(x, y, x + width, y + 1, 0xFF9D794B.toInt())
    }

    private companion object {
        const val MARGIN = 8
        const val PADDING = 6
        const val LINE = 12

        fun key(name: String, keyCode: Int) = KeyMapping("key.rush.$name", InputConstants.Type.KEYSYM, keyCode, "key.categories.rush")
    }
}
