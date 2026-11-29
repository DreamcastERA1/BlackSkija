package org.blackaddons.blackskija.demo

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.network.chat.Component
import org.blackaddons.blackskija.api.Skija
import org.blackaddons.blackskija.api.draw.SkijaText
import org.blackaddons.blackskija.api.draw.SkijaVideo
import org.blackaddons.blackskija.api.screen.SkijaScreen
import org.blackaddons.blackskija.demo.SkijaDemo.MUTED

// One video at nearly full window size, opened by /blackskija video [url or path]. Space pauses.
class SkijaVideoScreen(private val label: String, open: () -> SkijaVideo) : SkijaScreen(Component.literal("BlackSkija Video")) {

    private val tile = DemoVideoTile(controlSize = 16f, open = open)

    override fun draw() {
        val window = Minecraft.getInstance().window
        val w = window.guiScaledWidth.toFloat()
        val h = window.guiScaledHeight.toFloat()
        SkijaText.draw(label, w / 2, 8, MUTED, 8f, align = Skija.Align.CENTER, shadow = true)
        tile.draw(16f, 22f, w - 32, h - 34)
    }

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean =
        tile.press(event.x(), event.y()) || super.mouseClicked(event, doubleClick)

    override fun mouseDragged(event: MouseButtonEvent, dx: Double, dy: Double): Boolean =
        tile.drag(event.x()) || super.mouseDragged(event, dx, dy)

    override fun mouseReleased(event: MouseButtonEvent): Boolean =
        tile.release() || super.mouseReleased(event)

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.key() != InputConstants.KEY_SPACE) return super.keyPressed(event)
        tile.togglePlay()
        return true
    }

    override fun removed() {
        super.removed()
        tile.close()
    }
}
