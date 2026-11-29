package org.blackaddons.blackskija.demo

import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.blackaddons.blackskija.api.Gradient
import org.blackaddons.blackskija.api.Skija
import org.blackaddons.blackskija.api.SkijaLayer
import org.blackaddons.blackskija.api.SkijaShape
import org.blackaddons.blackskija.api.draw.*
import org.blackaddons.blackskija.backend.common.SkijaBackends
import java.awt.Color
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object SkijaDemo {

    private val BG_TOP = Color(30, 33, 43)
    private val BG_BOTTOM = Color(18, 19, 24)
    private val BORDER = Color(90, 130, 255, 200)
    internal val ACCENT = Color(90, 130, 255)
    internal val INK = Color(210, 215, 230)
    internal val MUTED = Color(120, 128, 150)

    private val BLOCK_ATLAS = Identifier.withDefaultNamespace("textures/atlas/blocks.png")
    private val STONE_SPRITE = Identifier.withDefaultNamespace("block/stone")
    private const val ICON = "/assets/blackskija/icon.png"
    private const val BADGE_SVG = "/assets/blackskija/demo/badge.svg"
    private const val SPINNER_LOTTIE = "/assets/blackskija/demo/spinner.json"
    private const val ORBIT_GIF = "/assets/blackskija/demo/orbit.gif"
    internal const val HERO_AV1 = "https://cdn.blackaddons.com/static/landing/hero-loop-mobile-v1-av1.mp4"
    private const val HERO_H264 = "https://cdn.blackaddons.com/static/landing/hero-loop-mobile-v1.mp4"

    // Icon paths in a 24-unit box, the shape every line-icon set ships in.
    private const val ICON_CHECK = "M20 6 9 17l-5-5"
    private const val ICON_PLUS = "M5 12h14M12 5v14"
    internal const val ICON_PLAY = "M8 5v14l11-7z"

    private val DEMO_ITEM by lazy { ItemStack(Items.DIAMOND_SWORD) }

    fun draw() {
        val window = Minecraft.getInstance().window
        val sw = window.guiScaledWidth
        val sh = window.guiScaledHeight
        val t = (System.nanoTime() / 1_000_000L) / 1000.0

        val pw = (sw * 0.7f).coerceIn(460f, 820f)
        val ph = (sh * 0.78f).coerceIn(470f, 720f)
        val px = (sw - pw) / 2f
        val py = (sh - ph) / 2f

        Skija.dropShadow(px, py, pw, ph, 26, 2, 16, Color(0, 0, 0, 150))
        Skija.gradientRect(px, py, pw, ph, BG_TOP, BG_BOTTOM, Gradient.TOP_BOTTOM, 14)
        Skija.hollowRect(px, py, pw, ph, 1.5, BORDER, 14)

        val titleH = 36f
        val footerH = 26f
        Skija.drawHalfRoundedRect(px, py, pw, titleH, Color(255, 255, 255, 14), 14, roundTop = true)
        SkijaText.drawGradient("BlackSkija", px + 16, py + 11, ACCENT, Color(150, 205, 255), 15f)
        // Live backend marker (Vulkan / OpenGL).
        SkijaText.draw("Skija · ${SkijaBackends.activeName}", px + pw - 66, py + 14, MUTED, 9f, align = Skija.Align.RIGHT)
        Skija.circle(px + pw - 22, py + 18, 5, Color(235, 90, 110))
        Skija.circle(px + pw - 38, py + 18, 5, Color(240, 190, 90))
        Skija.circle(px + pw - 54, py + 18, 5, Color(120, 210, 150))

        SkijaImages.drawMcSprite(BLOCK_ATLAS, STONE_SPRITE, px + 14, py + ph - 22, 16, 16)
        SkijaText.draw(
            "rect · gradient · line · rotate · scissor · alpha · text · item · polygon · vector · animation · shape · layer · video",
            px + pw / 2, py + ph - 17, MUTED, 9f, align = Skija.Align.CENTER, shadow = true,
        )

        val pad = 16f
        val bx = px + pad
        val by = py + titleH + pad
        val bw = pw - pad * 2
        val bh = ph - titleH - footerH - pad * 2
        val cols = 4
        val rows = 5
        val gap = 14f
        val cw = (bw - gap * (cols - 1)) / cols
        val ch = (bh - gap * (rows - 1)) / rows

        fun cell(c: Int, r: Int, label: String, body: (x: Float, y: Float, w: Float, h: Float) -> Unit) {
            val cx = bx + c * (cw + gap)
            val cy = by + r * (ch + gap)
            Skija.rect(cx, cy, cw, ch, Color(255, 255, 255, 10), 10)
            Skija.hollowRect(cx, cy, cw, ch, 1.0, Color(255, 255, 255, 22), 10)
            body(cx, cy, cw, ch)
            SkijaText.draw(label, cx + cw / 2, cy + ch - 13, INK, 8f, align = Skija.Align.CENTER)
        }

        cell(0, 0, "rect") { x, y, w, h ->
            Skija.rect(x + 14, y + 16, w - 28, 22, ACCENT)
            Skija.rect(x + 14, y + h - 38, w - 28, 22, Color(120, 210, 150), 11)
        }

        cell(1, 0, "hollowRect") { x, y, w, h ->
            Skija.hollowRect(x + 14, y + 14, w - 28, h - 28, 1.0, INK, 8)
            Skija.hollowRect(x + 24, y + 24, w - 48, h - 48, 3.0, ACCENT, 6)
        }

        cell(2, 0, "gradientRect") { x, y, w, h ->
            val gw = (w - 42) / 2
            Skija.gradientRect(x + 14, y + 16, gw, h - 32, Color(255, 120, 90), Color(150, 40, 120), Gradient.TOP_BOTTOM, 8)
            Skija.gradientRect(
                x + 14 + gw + 14, y + 16, gw, h - 32,
                listOf(Color(90, 200, 255), Color(150, 90, 220), Color(255, 120, 90)),
                Gradient.LEFT_RIGHT, 8,
            )
        }

        cell(3, 0, "alpha") { x, y, w, h ->
            // Bright backdrop so falling alpha reads as transparency, not darkening.
            Skija.gradientRect(x + 10, y + 12, w - 20, h - 24, Color(250, 238, 205), Color(250, 170, 110), Gradient.LEFT_RIGHT, 8)
            val cy = y + h / 2
            for (i in 0 until 5) {
                Skija.push()
                Skija.globalAlpha(1f - i * 0.18f)
                Skija.circle(x + 22 + i * ((w - 44) / 4f), cy, 12, Color(50, 80, 200))
                Skija.pop()
            }
        }

        cell(0, 1, "line") { x, y, w, h ->
            Skija.line(x + 14, y + h - 16, x + w - 14, y + 16, 2, Color(255, 170, 90))
            Skija.line(x + 14, y + 16, x + w - 14, y + h - 16, 2, Color(255, 90, 120))
            val ox = x + w / 2
            val oy = y + h - 16
            for (i in 0..4) {
                val a = PI + i * (PI / 8)
                Skija.line(ox, oy, ox + (cos(a) * (w / 2 - 16)).toFloat(), oy + (sin(a) * (h / 2)).toFloat(), 1.5, MUTED)
            }
        }

        cell(1, 1, "rotate") { x, y, w, h ->
            val cx = x + w / 2
            val cy = y + h / 2
            Skija.push()
            Skija.translate(cx, cy)
            Skija.rotate(t)
            Skija.rect(-18, -18, 36, 36, ACCENT, 6)
            Skija.pop()
            Skija.push()
            Skija.translate(cx, cy)
            Skija.rotate(-t * 0.6)
            Skija.hollowRect(-26, -26, 52, 52, 2.0, Color(120, 210, 150, 180), 8)
            Skija.pop()
        }

        cell(2, 1, "scissor") { x, y, w, h ->
            Skija.pushScissor(x + 14, y + 14, w - 28, h - 28)
            val bob = (sin(t * 2) * 14).toFloat()
            Skija.gradientRect(x + 6, y + 6, w - 12, h - 12, Color(60, 70, 110), Color(30, 35, 60), Gradient.TOP_BOTTOM, 0)
            Skija.circle(x + w / 2, y + h / 2 + bob, h * 0.55f, Color(255, 200, 120))
            Skija.popScissor()
        }

        cell(3, 1, "mc item") { x, y, w, h ->
            val side = minOf(w, h) - 20
            SkijaItems.draw(DEMO_ITEM, x + (w - side) / 2, y + (h - side) / 2 - 4, side, side)
        }

        cell(0, 2, "wrappedText") { x, y, w, h ->
            SkijaText.drawWrapped(
                "Word-wrapped paragraph, laid out and measured by Skija to the cell width.",
                x + 12, y + 12, w - 24, INK, 8f, lineHeight = 1.15f,
            )
        }

        cell(1, 2, "image · tint") { x, y, w, h ->
            val icon = SkijaImages.resource(ICON)
            val side = minOf(w, h) - 26
            val k = ((sin(t * 2) + 1) / 2).toFloat()
            val tint = Color((255 * (0.55f + 0.45f * k)).toInt(), (255 * (0.7f + 0.3f * k)).toInt(), 255)
            Skija.image(icon, x + (w - side) / 2, y + (h - side) / 2 - 4, side, side, radius = 10, tint = tint)
        }

        cell(2, 2, "drawMc") { x, y, w, h ->
            val side = minOf(w, h) - 20
            SkijaImages.drawMc(BLOCK_ATLAS, x + (w - side) / 2, y + (h - side) / 2 - 4, side, side, radius = 6)
        }

        cell(3, 2, "mc entity") { x, y, w, h ->
            // A live mob drawn through SkijaEntity — proof an entity composites over the Skija panel,
            // not under it. Inset above the cell's label.
            DemoEntity.draw(x, y + 4, w, h - 20, t)
        }

        cell(0, 3, "polygon") { x, y, w, h ->
            // One L with real tangent arcs at its elbows - the shape two rects cannot make cleanly.
            val ox = x + 14
            val oy = y + 14
            val side = minOf(w - 28, h - 34)
            val arm = side * 0.42f
            val l = floatArrayOf(
                ox, oy,
                ox + arm, oy,
                ox + arm, oy + side - arm,
                ox + side, oy + side - arm,
                ox + side, oy + side,
                ox, oy + side,
            )
            Skija.polygon(l, Color(90, 130, 255, 90), corner = 6)
            Skija.hollowPolygon(l, 1.5, ACCENT, corner = 6)
        }

        cell(1, 3, "svg path") { x, y, w, h ->
            // Path data drawn with our own paint, which is what makes one file serve every colour
            // and size. Stroked icons keep their weight as the size changes; a filled one has none.
            val big = minOf(w - 28, h - 40)
            SkijaVectors.icon(ICON_CHECK, x + 14, y + 14, big, Color(120, 210, 150))
            SkijaVectors.icon(ICON_PLUS, x + w - 40, y + 16, 18, INK)
            SkijaVectors.icon(ICON_PLAY, x + w - 40, y + 40, 18, Color(255, 170, 90), thickness = 0)
        }

        cell(2, 3, "svg doc") { x, y, w, h ->
            // The file states width="24" height="24"; drawing it far larger is the proof the box is
            // honoured rather than the document's own opinion of its size.
            val side = minOf(w, h) - 26
            Skija.svg(SkijaVectors.svgResource(BADGE_SVG), x + (w - side) / 2, y + (h - side) / 2 - 5, side, side)
        }

        cell(3, 3, "lottie · gif") { x, y, w, h ->
            val ms = (t * 1000).toLong()
            val side = minOf((w - 34) / 2, h - 30)
            val cy = y + (h - side) / 2 - 5
            Skija.lottie(SkijaLottie.resource(SPINNER_LOTTIE), ms, x + 12, cy, side, side)
            SkijaImages.animated(ORBIT_GIF, gifBytes).draw(ms, x + w - side - 12, cy, side, side, radius = 8)
        }

        cell(0, 4, "shape") { x, y, w, h ->
            // Thirty curves built once into one shape, then drawn as one call every frame.
            val fan = fanShape(w - 28, h - 34)
            Skija.push()
            Skija.translate(x + 14, y + 12)
            Skija.strokeShape(fan, 1.2, ACCENT)
            Skija.pop()
        }

        cell(1, 4, "layer") { x, y, w, h ->
            // Two thousand dots recorded once and replayed: an idle frame runs none of the loop below.
            // Re-recorded every two seconds, so the counter shows it is the cache drawing, not the loop.
            if (layerRecordedAt < 0 || t - layerRecordedAt > 2.0) {
                dots.invalidate()
                layerRecordedAt = t
            }
            val hue = (t / 2.0).toInt() % 3
            Skija.layer(dots, x, y, w, h) {
                val color = listOf(ACCENT, Color(120, 210, 150), Color(255, 170, 90))[hue]
                for (i in 0 until 2000) {
                    val a = i * 0.618 * 2 * PI
                    val r = sqrt(i / 2000.0)
                    Skija.rect(
                        x + w / 2 + (cos(a) * r * (w / 2 - 14)).toFloat(),
                        y + (h - 16) / 2 + (sin(a) * r * ((h - 16) / 2 - 8)).toFloat(),
                        1.2f, 1.2f, color,
                    )
                }
            }
            SkijaText.draw("recorded ${dots.recordings}×", x + 8, y + 6, MUTED, 7f)
        }

        cell(2, 4, "video · av1") { x, y, w, h -> av1Tile.draw(x, y, w, h) }
        cell(3, 4, "video · h264") { x, y, w, h -> h264Tile.draw(x, y, w, h) }
    }

    private val av1Tile = DemoVideoTile { SkijaVideo.url(HERO_AV1) }
    private val h264Tile = DemoVideoTile { SkijaVideo.url(HERO_H264) }

    // Mouse input from SkijaDemoScreen, in the same gui-scaled coordinates the tiles drew in.
    fun press(x: Double, y: Double): Boolean = av1Tile.press(x, y) || h264Tile.press(x, y)

    fun drag(x: Double): Boolean = av1Tile.drag(x) || h264Tile.drag(x)

    fun release(): Boolean = av1Tile.release() || h264Tile.release()

    // Built on first use and kept: the cell size is fixed for the screen's lifetime in practice, and
    // a stale size only means the fan is a little off its cell until the demo is reopened.
    private var fan: SkijaShape? = null

    private fun fanShape(w: Float, h: Float): SkijaShape = fan ?: Skija.shape {
        for (i in 0 until 30) {
            val ty = h * i / 29f
            moveTo(0f, h / 2)
            cubicTo(w * 0.5f, h / 2, w * 0.5f, ty, w, ty)
        }
    }.also { fan = it }

    private val dots = SkijaLayer()
    private var layerRecordedAt = -1.0

    // Read on the first frame that draws it, then held: SkijaImages only looks at the bytes on a
    // cache miss, but they would still be re-read off the classpath every frame to be handed over.
    private val gifBytes: ByteArray by lazy {
        SkijaDemo::class.java.getResourceAsStream(ORBIT_GIF)?.use { it.readBytes() }
            ?: error("BlackSkija demo: $ORBIT_GIF missing")
    }
}
