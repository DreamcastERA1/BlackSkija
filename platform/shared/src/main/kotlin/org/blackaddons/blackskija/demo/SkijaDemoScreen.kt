package org.blackaddons.blackskija.demo

import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.network.chat.Component
import org.blackaddons.blackskija.api.screen.SkijaScreen

// The SkijaDemo showcase hosted as a real SkijaScreen: opens like a menu, closes on ESC.
class SkijaDemoScreen : SkijaScreen(Component.literal("BlackSkija Demo")) {

    override fun draw() {
        SkijaDemo.draw()
    }

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean =
        SkijaDemo.press(event.x(), event.y()) || super.mouseClicked(event, doubleClick)

    override fun mouseDragged(event: MouseButtonEvent, dx: Double, dy: Double): Boolean =
        SkijaDemo.drag(event.x()) || super.mouseDragged(event, dx, dy)

    override fun mouseReleased(event: MouseButtonEvent): Boolean =
        SkijaDemo.release() || super.mouseReleased(event)
}
