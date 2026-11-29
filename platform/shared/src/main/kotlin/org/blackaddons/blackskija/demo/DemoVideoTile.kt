package org.blackaddons.blackskija.demo

import org.blackaddons.blackskija.api.Skija
import org.blackaddons.blackskija.api.draw.SkijaText
import org.blackaddons.blackskija.api.draw.SkijaVectors
import org.blackaddons.blackskija.api.draw.SkijaVideo
import org.blackaddons.blackskija.demo.SkijaDemo.ACCENT
import org.blackaddons.blackskija.demo.SkijaDemo.ICON_PLAY
import org.blackaddons.blackskija.demo.SkijaDemo.INK
import org.blackaddons.blackskija.demo.SkijaDemo.MUTED
import java.awt.Color

/*
 * A video with controls: click the picture or the button to pause, click or drag the bar to seek (applied on
 * release), toggle loop. controlSize is the icon size in gui units.
 */
internal class DemoVideoTile(private val controlSize: Float = 10f, open: () -> SkijaVideo) {

    private val lazyVideo = lazy(open)
    private val video by lazyVideo

    private val picture = Box()
    private val playButton = Box()
    private val bar = Box()
    private val loopButton = Box()
    private var scrub = -1f

    fun draw(x: Float, y: Float, w: Float, h: Float) {
        val pad = controlSize * 0.8f
        val rowY = y + h - controlSize * 3
        val areaH = rowY - y - pad
        if (video.width == 0) {
            video.update()
            val status = video.error?.let { "unavailable: ${it.message}" } ?: "loading"
            SkijaText.draw(status, x + w / 2, y + areaH / 2, MUTED, 8f, align = Skija.Align.CENTER)
        } else {
            val scale = minOf((w - pad * 2) / video.width, (areaH - 4) / video.height)
            picture.set(x + (w - video.width * scale) / 2, y + 4, video.width * scale, video.height * scale)
            video.draw(picture.x, picture.y, picture.w, picture.h, radius = 6)
        }

        playButton.set(x + pad, rowY, controlSize, controlSize)
        loopButton.set(x + w - pad - controlSize, rowY, controlSize, controlSize)
        val barH = controlSize * 0.3f
        bar.set(playButton.x + controlSize * 2.2f, rowY + (controlSize - barH) / 2, w - (pad + controlSize * 2.2f) * 2, barH)
        SkijaVectors.icon(if (video.isPlaying) ICON_PAUSE else ICON_PLAY, playButton.x, playButton.y, controlSize, INK, thickness = 0)
        SkijaVectors.icon(ICON_LOOP, loopButton.x, loopButton.y, controlSize, if (video.looping) ACCENT else MUTED)
        val duration = video.durationMs
        val progress = when {
            scrub >= 0 -> scrub
            duration > 0 -> (video.positionMs.toFloat() / duration).coerceIn(0f, 1f)
            else -> 0f
        }
        Skija.rect(bar.x, bar.y, bar.w, bar.h, Color(255, 255, 255, 30), barH / 2)
        Skija.rect(bar.x, bar.y, bar.w * progress, bar.h, ACCENT, barH / 2)
        Skija.circle(bar.x + bar.w * progress, bar.y + bar.h / 2, barH, INK)
    }

    fun togglePlay() = if (video.isPlaying) video.pause() else video.play()

    fun press(mx: Double, my: Double): Boolean {
        when {
            playButton.contains(mx, my) || picture.contains(mx, my) -> togglePlay()
            loopButton.contains(mx, my) -> video.looping = !video.looping
            // The bar is a few px tall; grabbing it needs some slack.
            bar.contains(mx, my, slack = controlSize / 2) -> scrub = fraction(mx)
            else -> return false
        }
        return true
    }

    fun drag(mx: Double): Boolean {
        if (scrub < 0) return false
        scrub = fraction(mx)
        return true
    }

    fun release(): Boolean {
        if (scrub < 0) return false
        val duration = video.durationMs
        if (duration > 0) video.seek((scrub * duration).toLong())
        scrub = -1f
        return true
    }

    fun close() {
        if (lazyVideo.isInitialized()) video.close()
    }

    private fun fraction(mx: Double): Float = ((mx - bar.x) / bar.w).toFloat().coerceIn(0f, 1f)

    private class Box {
        var x = 0f
        var y = 0f
        var w = 0f
        var h = 0f

        fun set(x: Float, y: Float, w: Float, h: Float) {
            this.x = x
            this.y = y
            this.w = w
            this.h = h
        }

        fun contains(px: Double, py: Double, slack: Float = 0f): Boolean =
            w > 0 && px >= x && px <= x + w && py >= y - slack && py <= y + h + slack
    }

    private companion object {
        const val ICON_PAUSE = "M6 4h4v16H6zM14 4h4v16h-4z"
        const val ICON_LOOP = "M17 2l4 4-4 4M3 11v-1a4 4 0 0 1 4-4h14M7 22l-4-4 4-4M21 13v1a4 4 0 0 1-4 4H3"
    }
}
