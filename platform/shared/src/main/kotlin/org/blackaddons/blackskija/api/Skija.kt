package org.blackaddons.blackskija.api

import io.github.humbleui.skija.*
import io.github.humbleui.skija.skottie.Animation
import io.github.humbleui.types.Point
import io.github.humbleui.types.RRect
import io.github.humbleui.types.Rect
import org.blackaddons.blackskija.api.Skija.flush
import org.blackaddons.blackskija.api.Skija.gradientRect
import org.blackaddons.blackskija.api.Skija.image
import org.blackaddons.blackskija.api.Skija.path
import org.blackaddons.blackskija.api.Skija.polygon
import org.blackaddons.blackskija.api.Skija.rect
import org.blackaddons.blackskija.api.Skija.text
import org.blackaddons.blackskija.api.Skija.textGradient
import org.blackaddons.blackskija.api.Skija.textWidth
import org.blackaddons.blackskija.api.Skija.wrappedTextBounds
import org.blackaddons.blackskija.api.draw.SkijaSvg
import org.blackaddons.blackskija.backend.common.BlurSource
import org.blackaddons.blackskija.backend.video.VideoState
import org.blackaddons.blackskija.backend.video.VideoYuv
import org.joml.Matrix3x2fc
import org.slf4j.LoggerFactory
import java.awt.Color
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Backend-agnostic drawing surface, a thin API over a Skija Canvas. Coordinates take [Number]
 * (no `.toFloat()` at call sites); colors are [java.awt.Color].
 *
 * Immediate-mode: call [rect], [text] and friends from anywhere on the render thread with no
 * begin/end. Each call is appended to a per-frame buffer that `SkijaCompositor` replays via
 * [flush] inside one isolated GPU frame, then clears. An empty buffer costs nothing.
 *
 * Render-thread only, including the measuring helpers ([textWidth], [wrappedTextBounds]): they
 * build and reuse native paragraphs in a shared cache, so calling them off-thread can race a
 * frame flush and corrupt the native allocator. Enforced — an off-thread call throws where it is
 * made rather than corrupting a later frame; see [RenderThread].
 *
 * Two tools keep a heavy frame cheap: a [SkijaShape] is geometry built once ([shape]) and drawn in
 * one call ([fillShape], [strokeShape]), and a [SkijaLayer] is a whole run of drawing recorded once
 * and replayed until it changes ([layer]).
 */
object Skija {
    private val LOG = LoggerFactory.getLogger("blackskija")

    // Native Skija handles, created lazily. Every draw touches these only inside a batch lambda, which
    // the compositor replays at flush and only once the native is ready — so merely referencing this
    // object before then (queuing a draw, or discard() on the not-ready path) must not force the native
    // load. Eager `= Paint()` fields would load it at class-init, before SkijaNatives has provisioned
    // the native and set skija.library.path: an UnsatisfiedLinkError, and the startup race behind it.
    private val paint by lazy { Paint() }
    private val imgPaint by lazy { Paint() }
    private val textPaint by lazy { Paint() }

    // This frame's queued draws, replayed in order at flush and reused across frames. State ops
    // (alpha/push/pop) share the list with draws so per-call alpha and transforms sequence right.
    private val batch = ArrayList<(Canvas) -> Unit>()

    // Where draw() appends: the batch, or the op list of a layer whose content is running. The batch's
    // own size is what the compositor splits on, so a layer's ops never shift its ranges.
    private var target: MutableList<(Canvas) -> Unit> = batch

    // Layers whose content is being recorded right now, nested; nonzero forbids frame-borrowed textures.
    private var capturing = 0

    /** True while a [layer]'s content is being captured rather than queued into the frame. */
    internal val isCapturing: Boolean get() = capturing > 0

    private var recordingLayers = 0

    internal val isRecordingLayer: Boolean get() = recordingLayers > 0

    // Layers recorded this frame, so a frame dropped before its flush can mark them stale again.
    private val recordedThisFrame = ArrayList<SkijaLayer>()

    // Draws a layer's picture under the global alpha. Its own, so a replay inside a draw can't clobber [paint].
    private val layerPaint by lazy { Paint() }

    /** Default antialiasing state used at the start of every composed range. */
    var antiAlias: Boolean = true

    private var activeAntiAlias: Boolean = true
    private val antiAliasStack = ArrayDeque<Boolean>()

    private var alpha: Float = 1f
    private val alphaStack = ArrayDeque<Float>()

    // Canvas saves we pushed this frame; guards pop/popScissor against imbalanced caller push/pop.
    private var saveDepth = 0

    // Blur masks reused across frames, keyed by sigma. Never closed; they live for the process.
    private val blurMaskCache = HashMap<Float, MaskFilter>()

    private val blurPaint by lazy { Paint() }
    private val blurFilterCache = HashMap<Float, ImageFilter>()

    // Fixes a bug in the blur that would cause parts of the sky to be completely white
    private val opaqueFilter by lazy {
        ColorFilter.makeBlend(0xFF000000.toInt(), BlendMode.DST_OVER)
    }

    internal var blurRequested = false

    // A full logical pixel becomes visibly detached when a HUD is scaled up.
    private const val TEXT_SHADOW_OFFSET = 0.5f

    internal fun hasContent(): Boolean = batch.isNotEmpty()

    /** How many ops are queued so far this frame — the compositor's split point between layers. */
    internal fun size(): Int = batch.size

    internal fun discard() {
        batch.clear()
        FrameSignature.reset()
        SkijaProfiler.discard()
        // A layer recorded on a frame that was dropped before its flush never made its picture, and
        // its ops may hold shapes freed at the end of this frame: record it again next time.
        for (layer in recordedThisFrame) {
            if (layer.pending != null) {
                layer.pending = null
                layer.stale = true
            }
        }
        recordedThisFrame.clear()
    }

    internal class FlushSession internal constructor(
        val canvas: Canvas,
        val baseSave: Int,
    )

    /** Starts one isolated replay pass. All slices in the pass share render state. */
    internal fun beginFlush(canvas: Canvas, pose: Matrix3x2fc): FlushSession {
        alpha = 1f
        alphaStack.clear()
        activeAntiAlias = antiAlias
        antiAliasStack.clear()
        saveDepth = 0
        val base = canvas.save()
        canvas.concat(pose.toMatrix33())
        return FlushSession(canvas, base)
    }

    /** Replays one slice of the active pass without resetting render state. */
    internal fun flush(session: FlushSession, from: Int = 0, to: Int = Int.MAX_VALUE) {
        val canvas = session.canvas
        // Indexed loop: tolerant of op queuing further work mid-replay.
        var i = from
        while (i < minOf(to, batch.size)) {
            batch[i](canvas)
            i++
        }
    }

    /** Finishes the active pass and prevents unbalanced caller state leaking into the next frame. */
    internal fun endFlush(session: FlushSession) {
        if (saveDepth != 0 || alphaStack.isNotEmpty() || antiAliasStack.isNotEmpty()) {
            LOG.warn(
                "BlackSkija: unbalanced render state in frame (saveDepth={}, alphaStack={}, antiAliasStack={}) - auto-unwound",
                saveDepth, alphaStack.size, antiAliasStack.size,
            )
        }
        // Unwind to base regardless of imbalance or a mid-batch throw, so leftover clips or
        // transforms can't bleed into the next range or frame (the canvas is reused).
        session.canvas.restoreToCount(session.baseSave)
        alpha = 1f
        alphaStack.clear()
        activeAntiAlias = antiAlias
        antiAliasStack.clear()
        saveDepth = 0
    }

    // [args] must hold every value the op reads, or a change to one is missed and a stale frame reused.
    private fun draw(vararg args: Any?, op: (Canvas) -> Unit) {
        RenderThread.require("a draw was queued")
        if (capturing == 0) FrameSignature.sign(op.javaClass, args)
        target.add(op)
    }

    // For SkijaItems and SkijaEntity, which draw straight to the canvas at replay time rather than
    // queuing more Skija calls. Both borrow Minecraft textures for this one frame, which a layer's
    // picture would outlive.
    internal fun enqueue(op: (Canvas) -> Unit) {
        RenderThread.require("a draw was queued")
        check(capturing == 0) {
            "BlackSkija: items and entities cannot be drawn into a SkijaLayer - they borrow Minecraft " +
                "textures for one frame, and the layer would replay them after they are freed"
        }
        FrameSignature.markVolatile()
        target.add(op)
    }

    fun push() = draw {
        alphaStack.addLast(alpha)
        it.save()
        saveDepth++
    }

    fun pop() = draw {
        if (saveDepth > 0) {
            it.restore()
            saveDepth--
        }
        alpha = if (alphaStack.isNotEmpty()) alphaStack.removeLast() else 1f
    }

    fun translate(x: Float, y: Float) = draw(x, y) { it.translate(x, y) }
    fun translate(x: Number, y: Number) = translate(x.toFloat(), y.toFloat())
    fun scale(x: Float, y: Float) = draw(x, y) { it.scale(x, y) }
    fun scale(x: Number, y: Number) = scale(x.toFloat(), y.toFloat())
    fun scale(n: Number) = scale(n.toFloat(), n.toFloat())
    fun rotate(radians: Number) = draw(radians) { it.rotate(Math.toDegrees(radians.toDouble()).toFloat()) }
    fun transform(matrix: Matrix3x2fc) =
        draw(matrix.m00(), matrix.m01(), matrix.m10(), matrix.m11(), matrix.m20(), matrix.m21()) { it.concat(matrix.toMatrix33()) }

    fun globalAlpha(amount: Number) = draw(amount) { alpha = amount.toFloat().coerceIn(0f, 1f) }

    fun pushAntiAlias(enabled: Boolean) = draw(enabled) {
        antiAliasStack.addLast(activeAntiAlias)
        activeAntiAlias = enabled
    }

    fun popAntiAlias() = draw {
        activeAntiAlias = if (antiAliasStack.isNotEmpty()) antiAliasStack.removeLast() else antiAlias
    }

    fun pushScissor(x: Number, y: Number, w: Number, h: Number) = draw(x, y, w, h) {
        it.save()
        saveDepth++
        it.clipRect(Rect.makeXYWH(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat()))
    }

    fun popScissor() = draw {
        if (saveDepth > 0) {
            it.restore()
            saveDepth--
        }
    }

    fun rect(x: Float, y: Float, w: Float, h: Float, color: Color) = draw(x, y, w, h, color) {
        it.drawRect(Rect.makeXYWH(x, y, w, h), fill(color))
    }

    fun rect(x: Number, y: Number, w: Number, h: Number, color: Color) =
        rect(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), color)

    fun rect(x: Float, y: Float, w: Float, h: Float, color: Color, radius: Float) = draw(x, y, w, h, color, radius) {
        it.drawRRect(RRect.makeXYWH(x, y, w, h, radius), fill(color))
    }

    fun rect(x: Number, y: Number, w: Number, h: Number, color: Color, radius: Number) =
        rect(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), color, radius.toFloat())

    data class BatchRect(val x: Float, val y: Float, val width: Float, val height: Float)

    fun rects(rects: List<BatchRect>, color: Color, radius: Number = 0f) {
        if (rects.isEmpty()) return
        val cornerRadius = radius.toFloat()
        draw(rects, color, cornerRadius) { canvas ->
            val fill = fill(color)
            for (rect in rects) {
                val bounds = Rect.makeXYWH(rect.x, rect.y, rect.width, rect.height)
                if (cornerRadius == 0f) canvas.drawRect(bounds, fill)
                else canvas.drawRRect(RRect.makeXYWH(rect.x, rect.y, rect.width, rect.height, cornerRadius), fill)
            }
        }
    }

    fun hollowRect(
        x: Float, y: Float, w: Float, h: Float, thickness: Float, color: Color, radius: Float,
    ) = draw(x, y, w, h, thickness, color, radius) {
        it.drawRRect(RRect.makeXYWH(x, y, w, h, radius), stroke(color, thickness))
    }

    fun hollowRect(x: Number, y: Number, w: Number, h: Number, thickness: Number, color: Color, radius: Number) =
        hollowRect(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), thickness.toFloat(), color, radius.toFloat())

    /** Filled rect rounded on only the top corners ([roundTop]) or only the bottom. */
    fun drawHalfRoundedRect(
        x: Number, y: Number, w: Number, h: Number, color: Color, radius: Number, roundTop: Boolean,
    ) = draw(x, y, w, h, color, radius, roundTop) {
        val r = radius.toFloat()
        val radii = if (roundTop) floatArrayOf(r, r, 0f, 0f) else floatArrayOf(0f, 0f, r, r) // tl, tr, br, bl
        it.drawRRect(RRect.makeComplexXYWH(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), radii), fill(color))
    }

    /* TODO: consider a HUD blurRect mode. Only if needed, for now LGTM */
    /** Blurs the world behind a rounded rect. Only the world. */
    fun blurRect(x: Number, y: Number, w: Number, h: Number, radius: Number, sigma: Number = 4) {
        RenderThread.require("a blur was queued")
        blurRequested = true
        enqueue { canvas ->
            // Take a copy of the world before any of our HUD elements
            val img = BlurSource.image ?: return@enqueue
            val sg = sigma.toFloat()
            val filter = blurFilterCache.getOrPut(sg) { ImageFilter.makeBlur(sg, sg, FilterTileMode.CLAMP) }

            val save = canvas.save()
            try {
                canvas.clipRRect(RRect.makeXYWH(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), radius.toFloat()), true)
                canvas.resetMatrix()
                canvas.translate(0f, img.height.toFloat())
                canvas.scale(1f, -1f)
                blurPaint.reset()
                blurPaint.colorFilter = opaqueFilter
                blurPaint.imageFilter = filter
                canvas.drawImage(img, 0f, 0f, blurPaint)
                blurPaint.colorFilter = null
                blurPaint.imageFilter = null
            } finally {
                canvas.restoreToCount(save)
            }
        }
    }

    /** Soft drop shadow in [color]: a rounded box grown by [spread] and blurred by [blur]. Draw it before the element on top. */
    fun dropShadow(
        x: Number, y: Number, w: Number, h: Number,
        blur: Number, spread: Number, radius: Number, color: Color = Color(0, 0, 0, 128),
    ) = draw(x, y, w, h, blur, spread, radius, color) {
        val s = spread.toFloat()
        val rect = RRect.makeXYWH(x.toFloat() - s, y.toFloat() - s, w.toFloat() + 2 * s, h.toFloat() + 2 * s, radius.toFloat())
        val sigma = blur.toFloat() / 2f
        paint.reset()
        paint.isAntiAlias = activeAntiAlias
        paint.color = argb(color)
        paint.maskFilter = blurMask(sigma)
        it.drawRRect(rect, paint)
        paint.maskFilter = null
    }

    private fun blurMask(sigma: Float): MaskFilter? {
        if (sigma <= 0f) return null
        return blurMaskCache.getOrPut(sigma) { MaskFilter.makeBlur(FilterBlurMode.NORMAL, sigma) }
    }

    fun line(x1: Float, y1: Float, x2: Float, y2: Float, thickness: Float, color: Color) = draw(x1, y1, x2, y2, thickness, color) {
        it.drawLine(x1, y1, x2, y2, stroke(color, thickness).setStrokeCap(PaintStrokeCap.ROUND))
    }

    fun line(x1: Number, y1: Number, x2: Number, y2: Number, thickness: Number, color: Color) =
        line(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), thickness.toFloat(), color)

    fun circle(x: Float, y: Float, radius: Float, color: Color) = draw(x, y, radius, color) {
        it.drawCircle(x, y, radius, fill(color))
    }

    fun circle(x: Number, y: Number, radius: Number, color: Color) =
        circle(x.toFloat(), y.toFloat(), radius.toFloat(), color)

    /**
     * Filled polygon through [points] - interleaved `x, y`, three vertices or more - closed back to
     * the first. [corner] traces a tangent arc at every vertex by that radius in pixels.
     *
     * One shape and one antialiased outline for an outline a rect cannot make: an L, a notch, a
     * speech bubble tail. Built from overlapping rects instead, each rect antialiases its own edge
     * and the seams between them stay visible against the background.
     *
     * Built on every call; for a polygon drawn every frame, build a [SkijaShape] once instead
     * ([shape] with [ShapeBuilder.polygon]).
     */
    fun polygon(points: FloatArray, color: Color, corner: Number = 0) {
        requirePolygon(points)
        draw(points, color, corner) {
            val path = polygonPath(points, corner.toFloat())
            val paint = fill(color)
            it.drawPath(path, paint)
            path.close()
        }
    }

    /** Outline of [polygon], [thickness] pixels wide. */
    fun hollowPolygon(points: FloatArray, thickness: Number, color: Color, corner: Number = 0) {
        requirePolygon(points)
        draw(points, thickness, color, corner) {
            val paint = stroke(color, thickness.toFloat())
            paint.strokeJoin = PaintStrokeJoin.ROUND
            val path = polygonPath(points, corner.toFloat())
            it.drawPath(path, paint)
            path.close()
        }
    }

    // One native builder for every shape: building is render-thread only, so one is never shared.
    private val shapeBuilder by lazy { PathBuilder() }

    /**
     * Builds a [SkijaShape] from what [build] records - lines, curves, rects, polygons, as many
     * contours as it likes. Keep the shape and draw it every frame; [deleteShape] it once stale.
     */
    fun shape(build: ShapeBuilder.() -> Unit): SkijaShape {
        RenderThread.require("a shape was built")
        try {
            ShapeBuilder(shapeBuilder).build()
            return SkijaShape(shapeBuilder.detach())
        } catch (t: Throwable) {
            // A half-recorded contour must not leak into the next shape.
            shapeBuilder.reset()
            throw t
        }
    }

    /** Fills every closed contour and rectangle of [shape] in the current transform. */
    fun fillShape(shape: SkijaShape, color: Color) {
        requireAlive(shape)
        draw(shape, color) { it.drawPath(shape.native, fill(color)) }
    }

    /**
     * Strokes every contour of [shape] [thickness] units wide in the current transform, with round caps
     * and joins. A [thickness] of 0 is a hairline: one device pixel wide whatever the transform, the
     * cheapest stroke Skia has - the right one for thin lines in a zoomed-out view.
     */
    fun strokeShape(shape: SkijaShape, thickness: Number, color: Color) {
        requireAlive(shape)
        val w = thickness.toFloat().coerceAtLeast(0f)
        draw(shape, w, color) {
            val paint = stroke(color, w)
            paint.strokeCap = PaintStrokeCap.ROUND
            paint.strokeJoin = PaintStrokeJoin.ROUND
            it.drawPath(shape.native, paint)
        }
    }

    /**
     * Gives [shape] back after its final draw. Its native path survives until the current frame has
     * been flushed, so draws already queued this frame still read valid memory and still draw.
     */
    fun deleteShape(shape: SkijaShape) {
        RenderThread.require("a shape was deleted")
        check(!shape.deleted) { "BlackSkija: a shape was deleted twice" }
        shape.deleted = true
        DeferredFree.later(shape.native)
    }

    private fun requireAlive(shape: SkijaShape) = check(!shape.deleted) { "BlackSkija: a deleted shape was drawn" }

    /**
     * Draws [layer]: runs [content] to record it if it is stale (new, [SkijaLayer.invalidate]d or
     * [SkijaLayer.clear]ed), otherwise replays what was recorded without running [content] at all.
     *
     * [content] draws through this API as usual, in the transform in force here; the recording keeps
     * those draws relative to it, so the layer can be drawn again under another transform - panned,
     * zoomed - and stay sharp. ([x], [y], [w], [h]) bounds the content in those same units: Skia
     * skips the whole replay when the box is off screen, and may cut off what is drawn outside it.
     * See [SkijaLayer] for what a recording can and cannot hold.
     */
    fun layer(layer: SkijaLayer, x: Number, y: Number, w: Number, h: Number, content: () -> Unit) {
        RenderThread.require("a layer was drawn")
        if (layer.stale) {
            val ops = ArrayList<(Canvas) -> Unit>()
            val outer = target
            target = ops
            capturing++
            try {
                content()
            } finally {
                target = outer
                capturing--
            }
            layer.pending = ops
            layer.bounds = Rect.makeXYWH(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat())
            layer.stale = false
            layer.recordings++
            recordedThisFrame += layer
        }
        // A new recording bumps the count, which is all that can change what the layer shows.
        draw(layer, layer.recordings) { replayLayer(it, layer) }
    }

    private fun replayLayer(canvas: Canvas, layer: SkijaLayer) {
        layer.pending?.let { record(layer, it) }
        val picture = layer.picture ?: return
        if (alpha >= 1f) {
            canvas.drawPicture(picture)
            return
        }
        layerPaint.reset()
        layerPaint.alpha = (alpha * 255).roundToInt().coerceIn(0, 255)
        canvas.drawPicture(picture, null, layerPaint)
    }

    /**
     * Turns a layer's ops into its picture, on the frame they were queued - at replay, like every
     * other op, so text and shapes resolve exactly as they would drawn directly.
     *
     * The ops run on a fresh canvas from a clean slate: alpha 1 (the alpha in force where the layer is
     * drawn is applied to the whole picture instead) and no saves of the frame's own, which is what
     * lets one recording be replayed into any later frame.
     */
    private fun record(layer: SkijaLayer, ops: List<(Canvas) -> Unit>) {
        layer.pending = null
        val outerAlpha = alpha
        val outerAlphaStack = ArrayList(alphaStack)
        val outerSaveDepth = saveDepth
        alpha = 1f
        alphaStack.clear()
        saveDepth = 0
        recordingLayers++
        try {
            PictureRecorder().use { recorder ->
                val canvas = recorder.beginRecording(layer.bounds)
                for (op in ops) op(canvas)
                if (saveDepth != 0) {
                    LOG.warn("BlackSkija: unbalanced render state in a layer (saveDepth={}) - auto-unwound", saveDepth)
                    while (saveDepth > 0) {
                        canvas.restore()
                        saveDepth--
                    }
                }
                layer.picture?.let(DeferredFree::later)
                layer.picture = recorder.finishRecordingAsPicture()
            }
        } finally {
            recordingLayers--
            alpha = outerAlpha
            alphaStack.clear()
            alphaStack.addAll(outerAlphaStack)
            saveDepth = outerSaveDepth
        }
    }

    /**
     * Draws [path] - authored in a square `viewBox`-unit box, the way an SVG icon set is - into a
     * [size]-pixel square at ([x], [y]), scaled uniformly. [thickness] is a stroke width **in
     * viewBox units** (so an icon keeps its weight at every size); 0 fills the path instead.
     *
     * The box comes from [viewBox] rather than from the path's own bounds on purpose: measured
     * bounds would blow every glyph up to fill the box, and a set whose icons no longer share a
     * baseline or a size is not a set. Parse and cache the path with
     * [org.blackaddons.blackskija.api.draw.SkijaVectors].
     */
    fun path(
        path: Path, x: Number, y: Number, size: Number, color: Color,
        viewBox: Number = 24, thickness: Number = 0,
    ) = draw(path, x, y, size, color, viewBox, thickness) {
        val scale = size.toFloat() / viewBox.toFloat()
        val stroke = thickness.toFloat()
        val paint = if (stroke > 0f) stroke(color, stroke).apply {
            strokeJoin = PaintStrokeJoin.ROUND
            strokeCap = PaintStrokeCap.ROUND
        } else fill(color)
        it.save()
        it.translate(x.toFloat(), y.toFloat())
        it.scale(scale, scale)
        it.drawPath(path, paint)
        it.restore()
    }

    /**
     * Renders a whole SVG document into the box at ([x], [y]) - art with its own fills, strokes and
     * gradients, which [path] deliberately cannot express.
     *
     * Fills the box, the way [image] fills its destination rect: a document authored in a `viewBox`
     * is scaled into it, so a file that declares itself 24 pixels wide still draws at whatever size
     * is asked for. Only a document with no `viewBox` at all is left to lay itself out against the
     * box. Load it with [org.blackaddons.blackskija.api.draw.SkijaVectors].
     */
    fun svg(svg: SkijaSvg, x: Number, y: Number, w: Number, h: Number) = draw(svg, x, y, w, h) {
        val fx = x.toFloat(); val fy = y.toFloat(); val fw = w.toFloat(); val fh = h.toFloat()
        // The document paints itself, so the global alpha can only be applied to the result.
        val layer = if (alpha < 1f) it.saveLayerAlpha(Rect.makeXYWH(fx, fy, fw, fh), (alpha * 255).roundToInt()) else it.save()
        it.translate(fx, fy)
        val box = svg.viewBox
        if (box == null) {
            svg.dom.setContainerSize(fw, fh)
        } else {
            svg.dom.setContainerSize(box.width, box.height)
            it.scale(fw / box.width, fh / box.height)
            it.translate(-box.left, -box.top)
        }
        svg.dom.render(it)
        it.restoreToCount(layer)
    }

    /**
     * Renders a Lottie animation into the box at ([x], [y]), at [elapsedMs] since it started,
     * looping. Vector all the way to the pixel, so it is as sharp at 200 pixels as at 20 - which is
     * the whole reason an animated sticker arrives as one.
     *
     * Seeking happens here, inside the frame, not when the call was made: one animation drawn twice
     * in a frame at two different times is two different pictures, and an animation seeked at queue
     * time would show the last seek for both. Load it with
     * [org.blackaddons.blackskija.api.draw.SkijaLottie].
     */
    fun lottie(animation: Animation, elapsedMs: Long, x: Number, y: Number, w: Number, h: Number) = draw(animation, elapsedMs, x, y, w, h) {
        val fx = x.toFloat(); val fy = y.toFloat(); val fw = w.toFloat(); val fh = h.toFloat()
        // Guarded in milliseconds rather than seconds: an animation shorter than a millisecond
        // rounds its loop length to zero, and the modulo below is a division.
        val loopMs = (animation.duration * 1000f).toLong()
        if (loopMs > 0L) animation.seekFrameTime(elapsedMs % loopMs / 1000f)
        // The animation paints itself, so the global alpha can only be applied to the result.
        val layer = if (alpha < 1f) it.saveLayerAlpha(Rect.makeXYWH(fx, fy, fw, fh), (alpha * 255).roundToInt()) else it.save()
        animation.render(it, Rect.makeXYWH(fx, fy, fw, fh))
        it.restoreToCount(layer)
    }

    internal fun requirePolygon(points: FloatArray) = require(points.size >= 6 && points.size % 2 == 0) {
        "BlackSkija: a polygon takes interleaved x, y for three vertices or more, got ${points.size} floats"
    }

    private fun vertices(points: FloatArray): Array<Point> =
        Array(points.size / 2) { Point(points[it * 2], points[it * 2 + 1]) }

    private data class RoundedCorner(val start: Point, val radius: Float)

    private fun polygonPath(points: FloatArray, corner: Float): Path {
        if (corner <= 0f) return Path.makePolygon(vertices(points), true)
        return PathBuilder().use { builder ->
            appendPolygon(builder, points, corner)
            builder.detach()
        }
    }

    internal fun appendPolygon(builder: PathBuilder, points: FloatArray, corner: Float) {
        if (corner <= 0f) {
            builder.addPolygon(points, true)
            return
        }
        val vertices = vertices(points)
        val corners = Array(vertices.size) { index ->
            roundedCorner(
                vertices[(index - 1 + vertices.size) % vertices.size],
                vertices[index],
                vertices[(index + 1) % vertices.size],
                corner,
            )
        }
        // closePath only joins the last edge to this point; start at the first arc's tangent
        // so it stays curved too instead of leaving one sharp vertex.
        builder.moveTo(corners[0].start)
        for (index in vertices.indices) {
            val vertex = vertices[index]
            val next = vertices[(index + 1) % vertices.size]
            val radius = corners[index].radius
            if (radius > 0f) builder.tangentArcTo(vertex, next, radius)
            else builder.lineTo(vertex)
        }
        builder.closePath()
    }

    private fun roundedCorner(previous: Point, vertex: Point, next: Point, requestedRadius: Float): RoundedCorner {
        val incomingX = previous.x - vertex.x
        val incomingY = previous.y - vertex.y
        val outgoingX = next.x - vertex.x
        val outgoingY = next.y - vertex.y
        val incomingLength = sqrt(incomingX * incomingX + incomingY * incomingY)
        val outgoingLength = sqrt(outgoingX * outgoingX + outgoingY * outgoingY)
        if (incomingLength == 0f || outgoingLength == 0f) return RoundedCorner(vertex, 0f)

        val cosine = ((incomingX * outgoingX + incomingY * outgoingY) / (incomingLength * outgoingLength))
            .coerceIn(-1f, 1f)
        val halfAngle = acos(cosine) / 2f
        if (halfAngle <= 0f || halfAngle >= (PI / 2).toFloat()) return RoundedCorner(vertex, 0f)

        val tangent = tan(halfAngle)
        val distance = (requestedRadius / tangent).coerceAtMost(minOf(incomingLength, outgoingLength) / 2f)
        val radius = distance * tangent
        return RoundedCorner(
            Point(vertex.x + incomingX / incomingLength * distance, vertex.y + incomingY / incomingLength * distance),
            radius,
        )
    }

    /**
     * Filled rounded rect painted with a linear gradient across [colors] (2+). [stops], if given,
     * must match [colors] in length, each in `0..1` ascending; null spaces them evenly. [gradient]
     * picks the axis.
     */
    /**
     * Fills a rounded rect with an SkSL shader, `half4 main(float2 p)` with `p` in the rect's own
     * coordinates. [uniforms] are set by name, each array as long as that uniform's float count; a missing
     * one stays zero. The source is compiled once and cached by its text, so pass a constant. A source that
     * does not compile logs once and draws nothing.
     */
    fun shaderRect(
        x: Number, y: Number, w: Number, h: Number,
        sksl: String, uniforms: Map<String, FloatArray>, radius: Number = 0,
    ) {
        val rect = RRect.makeXYWH(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), radius.toFloat())
        // Copied now: the caller may reuse its arrays before the frame replays.
        val values = uniforms.mapValues { it.value.copyOf() }
        draw(x, y, w, h, radius, sksl, values) {
            val effect = runtimeEffect(sksl) ?: return@draw
            val data = Data.makeFromBytes(packUniforms(effect, values))
            val shader = effect.makeShader(data, arrayOf<Shader>())
            paint.reset()
            paint.isAntiAlias = activeAntiAlias
            paint.shader = shader
            paint.alphaf = alpha
            it.drawRRect(rect, paint)
            paint.shader = null
            shader.close()
            data.close()
        }
    }

    // The Y, Cb and Cr planes must stay open until the frame is flushed.
    internal fun videoFrame(planes: List<Image>, colorMatrix: ColorMatrix, x: Number, y: Number, w: Number, h: Number, radius: Number, state: VideoState) {
        val rect = RRect.makeXYWH(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), radius.toFloat())
        // The decoder fills the planes on its own schedule, so a video never matches the last frame.
        FrameSignature.markVolatile()
        draw {
            val (sx, sy) = deviceScales(it)
            state.targetWidth = ceil(rect.width * sx).toInt()
            state.targetHeight = ceil(rect.height * sy).toInt()
            val (luma, cb, cr) = planes.mapIndexed { channel, plane ->
                val toRect = Matrix33.makeTranslate(rect.left, rect.top)
                    .makeConcat(Matrix33.makeScale(rect.width / plane.width, rect.height / plane.height))
                // Linear, because the half-size chroma planes are stretched over the luma's pixels.
                plane.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR, toRect)
                    .use { shader -> shader.makeWithColorFilter(VideoYuv.channelFilters[channel]) }
            }
            val lumaCb = Shader.makeBlend(BlendMode.PLUS, luma, cb)
            val yuv = Shader.makeBlend(BlendMode.PLUS, lumaCb, cr)
            listOf(luma, cb, cr, lumaCb).forEach(Shader::close)
            val filter = ColorFilter.makeMatrix(colorMatrix)
            paint.reset()
            paint.isAntiAlias = activeAntiAlias
            paint.shader = yuv
            paint.colorFilter = filter
            paint.alphaf = alpha
            it.drawRRect(rect, paint)
            paint.shader = null
            paint.colorFilter = null
            filter.close()
            yuv.close()
        }
    }

    // Null marks a source that failed to compile, so a broken shader logs once instead of every frame.
    private val runtimeEffects = HashMap<String, RuntimeEffect?>()

    private fun runtimeEffect(sksl: String): RuntimeEffect? = runtimeEffects.getOrPut(sksl) {
        runCatching { RuntimeEffect.makeForShader(sksl) }
            .onFailure { LOG.error("BlackSkija: SkSL shader failed to compile - not drawn", it) }
            .getOrNull()
    }

    // Skia lays uniforms out itself; the offsets come from the compiled effect, never from declaration order.
    private fun packUniforms(effect: RuntimeEffect, values: Map<String, FloatArray>): ByteArray {
        val buffer = ByteBuffer.allocate(effect.uniformSize).order(ByteOrder.nativeOrder())
        for (info in effect.uniforms) {
            val floats = values[info.name] ?: continue
            buffer.position(info.offset)
            floats.take(info.sizeInBytes / Float.SIZE_BYTES).forEach(buffer::putFloat)
        }
        return buffer.array()
    }

    fun gradientRect(
        x: Number, y: Number, w: Number, h: Number,
        colors: List<Color>, gradient: Gradient, radius: Number, stops: FloatArray? = null,
    ) = draw(x, y, w, h, colors, gradient, radius, stops) {
        val fx = x.toFloat(); val fy = y.toFloat(); val fw = w.toFloat(); val fh = h.toFloat()
        val shader = linearShader(fx, fy, fw, fh, gradient, colors, stops)
        paint.reset()
        paint.isAntiAlias = activeAntiAlias
        paint.shader = shader
        it.drawRRect(RRect.makeXYWH(fx, fy, fw, fh, radius.toFloat()), paint)
        paint.shader = null
        shader.close()
    }

    /** Two-color convenience for [gradientRect]. */
    fun gradientRect(
        x: Number, y: Number, w: Number, h: Number,
        color1: Color, color2: Color, gradient: Gradient, radius: Number,
    ) = gradientRect(x, y, w, h, listOf(color1, color2), gradient, radius)

    private fun linearShader(
        fx: Float, fy: Float, fw: Float, fh: Float,
        gradient: Gradient, colors: List<Color>, stops: FloatArray?,
    ): Shader {
        val x1: Float; val y1: Float
        when (gradient) {
            Gradient.LEFT_RIGHT -> { x1 = fx + fw; y1 = fy }
            Gradient.TOP_BOTTOM -> { x1 = fx; y1 = fy + fh }
        }
        val argbColors = IntArray(colors.size) { argb(colors[it]) }
        return Shader.makeLinearGradient(fx, fy, x1, y1, argbColors, stops)
    }

    fun image(
        image: Image, x: Number, y: Number, w: Number, h: Number,
        radius: Number = 0, tint: Color? = null,
    ) = draw(image, x, y, w, h, radius, tint) {
        drawImage(it, image, null, x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), radius.toFloat(), tint)
    }

    fun image(
        image: Image, srcX: Number, srcY: Number, srcW: Number, srcH: Number,
        x: Number, y: Number, w: Number, h: Number, radius: Number = 0, tint: Color? = null,
    ) = draw(image, srcX, srcY, srcW, srcH, x, y, w, h, radius, tint) {
        val src = Rect.makeXYWH(srcX.toFloat(), srcY.toFloat(), srcW.toFloat(), srcH.toFloat())
        drawImage(it, image, src, x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), radius.toFloat(), tint)
    }

    // How to resample an image drawn from `src` into `dst`, decided by how much it shrinks ON THE
    // DEVICE. Measured in canvas units it is wrong by the whole transform — at least the GUI Scale the
    // compositor concats — so an image landing 1:1 on screen read as a 2x downscale and got a cubic,
    // which blurs even at 1:1 (Mitchell is not interpolating: 2.75 mean error on pixel art where
    // nearest and linear are exact).
    //
    // Nearest keeps Minecraft's art crisp at or above its own resolution. Shrinking, bilinear up to
    // 2.5x beat Mitchell on every content measured (pixel art, a logo, a photo-like field, a 1px
    // checker) — at 2x it is an exact box filter. Past that it skips source pixels outright, and the
    // cubic's wider reach aliases less (the checker at 3x: 63 against 113). No mipmaps either way:
    // these images wrap GPU textures that have none.
    private fun sampling(canvas: Canvas, src: Rect, dst: Rect): SamplingMode {
        val (scaleX, scaleY) = deviceScales(canvas)
        val shrink = maxOf(src.width / (dst.width * scaleX), src.height / (dst.height * scaleY))
        return when {
            shrink <= DOWNSCALE_SLACK -> SamplingMode.DEFAULT
            shrink <= LINEAR_MAX_SHRINK -> SamplingMode.LINEAR
            else -> SamplingMode.MITCHELL
        }
    }

    /** Ignore a hair of shrinkage (rounding, a half-pixel layout) — that isn't a real downscale. */
    private const val DOWNSCALE_SLACK = 1.05f

    private const val LINEAR_MAX_SHRINK = 2.5f

    // Device pixels per canvas unit along each axis: the length of the transformed unit vectors, so a
    // rotation does not read as a shrink.
    private fun deviceScales(canvas: Canvas): Pair<Float, Float> {
        val m = canvas.localToDeviceAsMatrix33.mat
        return hypot(m[0], m[3]) to hypot(m[1], m[4])
    }

    /** Device pixels per canvas unit at this point of the replay; the larger axis if they differ. */
    internal fun deviceScale(canvas: Canvas): Float = deviceScales(canvas).let { (x, y) -> maxOf(x, y) }

    private fun drawImage(
        canvas: Canvas, image: Image, src: Rect?, x: Float, y: Float, w: Float, h: Float, radius: Float, tint: Color?,
    ) {
        val srcRect = src ?: Rect.makeWH(image.width.toFloat(), image.height.toFloat())
        val dstRect = Rect.makeXYWH(x, y, w, h)
        val tintFilter = tint?.let { ColorFilter.makeBlend(argb(it), BlendMode.MODULATE) }
        imgPaint.reset()
        imgPaint.isAntiAlias = activeAntiAlias
        imgPaint.colorFilter = tintFilter
        if (tintFilter == null) imgPaint.color = argb(Color.WHITE) // alpha = global alpha
        val rounded = radius > 0f
        if (rounded) {
            canvas.save()
            canvas.clipRRect(RRect.makeXYWH(x, y, w, h, radius), activeAntiAlias)
        }
        canvas.drawImageRect(image, srcRect, dstRect, sampling(canvas, srcRect, dstRect), imgPaint, true)
        if (rounded) canvas.restore()
        imgPaint.colorFilter = null
        tintFilter?.close()
    }

    // Direct (non-queued) subregion draw, for SkijaItems to call from inside its own queued op.
    internal fun drawImageDirect(
        canvas: Canvas, image: Image,
        srcX: Float, srcY: Float, srcW: Float, srcH: Float,
        x: Float, y: Float, w: Float, h: Float, radius: Float, tint: Color?,
    ) {
        drawImage(canvas, image, Rect.makeXYWH(srcX, srcY, srcW, srcH), x, y, w, h, radius, tint)
    }

    enum class Align { LEFT, CENTER, RIGHT }

    fun text(
        text: String, x: Number, y: Number, size: Number, color: Color, family: String = SkijaFonts.DEFAULT,
    ) = draw(text, x, y, size, color, family) {
        TextLayoutCache.drawSolid(it, text, size.toFloat(), family, Float.POSITIVE_INFINITY, 1f, argb(color), activeAntiAlias, x.toFloat(), y.toFloat())
    }

    /** [text] with a close dark drop shadow underneath. */
    fun textShadow(
        text: String, x: Number, y: Number, size: Number, color: Color, family: String = SkijaFonts.DEFAULT,
    ) = draw(text, x, y, size, color, family) {
        val fx = x.toFloat(); val fy = y.toFloat(); val fs = size.toFloat()
        TextLayoutCache.drawSolid(it, text, fs, family, Float.POSITIVE_INFINITY, 1f, argb(Color(0, 0, 0, color.alpha)), activeAntiAlias, fx + TEXT_SHADOW_OFFSET, fy + TEXT_SHADOW_OFFSET)
        TextLayoutCache.drawSolid(it, text, fs, family, Float.POSITIVE_INFINITY, 1f, argb(color), activeAntiAlias, fx, fy)
    }

    /**
     * Text with pictures in it - emoji - wrapped at [w] like [wrappedText]: each [RichRun.Picture] takes a
     * box in the line and is drawn into it.
     */
    fun richText(
        runs: List<RichRun>, x: Number, y: Number, w: Number, size: Number, color: Color,
        family: String = SkijaFonts.DEFAULT, lineHeight: Number = 1f,
    ) = draw(runs, x, y, w, size, color, family, lineHeight) {
        TextLayoutCache.drawRich(
            it, runs, size.toFloat(), family, w.toFloat(), lineHeight.toFloat(), argb(color), activeAntiAlias,
            x.toFloat(), y.toFloat(),
        )
    }

    /** `[width, height]` of [richText] at [w]. Render-thread only. */
    fun richTextBounds(
        runs: List<RichRun>, w: Number, size: Number, family: String = SkijaFonts.DEFAULT, lineHeight: Number = 1f,
    ): FloatArray = TextLayoutCache.measureRich(runs, w.toFloat(), size.toFloat(), family, lineHeight.toFloat())

    /** Width of [text] at [size]. Render-thread only (builds/reuses a native paragraph). */
    fun textWidth(text: String, size: Number, family: String = SkijaFonts.DEFAULT): Float =
        TextLayoutCache.measureWidth(text, size.toFloat(), family)

    /**
     * Vertical extent of one line of [family] at [size], as `[ascent, descent]` in pixels —
     * both positive, measured from the baseline.
     *
     * [size] is an **em** size, so it is not the height of the drawn glyphs: `ascent + descent`
     * is, and it typically runs to ~1.3x [size]. Text drawn by [text] occupies `y` through
     * `y + ascent + descent`, so centering a line in a box needs these numbers, not [size].
     */
    fun textMetrics(size: Number, family: String = SkijaFonts.DEFAULT): FloatArray =
        TextLayoutCache.metrics(size.toFloat(), family)

    /**
     * Draws [text] filled with a linear gradient across [colors] (2+); see [gradientRect] for
     * [stops]/[gradient]. The gradient spans the measured text width (horizontal) or the font
     * [size] (vertical).
     */
    fun textGradient(
        text: String, x: Number, y: Number, size: Number,
        colors: List<Color>, gradient: Gradient, family: String = SkijaFonts.DEFAULT, stops: FloatArray? = null,
    ) = draw(text, x, y, size, colors, gradient, family, stops) {
        val fx = x.toFloat(); val fy = y.toFloat(); val fs = size.toFloat()
        val shader = linearShader(fx, fy, TextLayoutCache.measureWidth(text, fs, family), fs, gradient, colors, stops)
        textPaint.reset()
        textPaint.isAntiAlias = activeAntiAlias
        textPaint.shader = shader
        // updateForegroundPaint copies the paint and refs the shader into the cached paragraph,
        // so closing our handle right after painting is safe.
        TextLayoutCache.drawShader(it, text, fs, family, Float.POSITIVE_INFINITY, 1f, textPaint, fx, fy)
        textPaint.shader = null
        shader.close()
    }

    /** Two-color convenience for [textGradient]. */
    fun textGradient(
        text: String, x: Number, y: Number, size: Number,
        color1: Color, color2: Color, gradient: Gradient, family: String = SkijaFonts.DEFAULT,
    ) = textGradient(text, x, y, size, listOf(color1, color2), gradient, family)

    /**
     * Word-wrapped text in `[x, x+maxWidth]`; returns the laid-out block height.
     * [lineHeight] is a multiple of the font size (1 = natural leading).
     */
    fun wrappedText(
        text: String, x: Number, y: Number, maxWidth: Number, size: Number, color: Color,
        family: String = SkijaFonts.DEFAULT, lineHeight: Number = 1f,
    ): Float {
        val fs = size.toFloat()
        val mw = maxWidth.toFloat()
        val lh = lineHeight.toFloat()
        // Layout is color-independent: measure now, reuse the same cached paragraph at draw time.
        val height = TextLayoutCache.measureHeight(text, fs, family, mw, lh)
        draw(text, x, y, mw, fs, color, family, lh) {
            TextLayoutCache.drawSolid(it, text, fs, family, mw, lh, argb(color), activeAntiAlias, x.toFloat(), y.toFloat())
        }
        return height
    }

    /**
     * Measures wrapped text without drawing. Render-thread only. Returns `[width, height]`, where
     * width is the longest laid-out line (<= [maxWidth]).
     */
    fun wrappedTextBounds(
        text: String, maxWidth: Number, size: Number,
        family: String = SkijaFonts.DEFAULT, lineHeight: Number = 1f,
    ): FloatArray = TextLayoutCache.measureBounds(text, maxWidth.toFloat(), size.toFloat(), family, lineHeight.toFloat())

    private fun fill(color: Color): Paint {
        paint.reset()
        paint.isAntiAlias = activeAntiAlias
        paint.mode = PaintMode.FILL
        paint.color = argb(color)
        return paint
    }

    private fun stroke(color: Color, width: Float): Paint {
        paint.reset()
        paint.isAntiAlias = activeAntiAlias
        paint.mode = PaintMode.STROKE
        paint.strokeWidth = width
        paint.color = argb(color)
        return paint
    }

    // Folds the current alpha multiplier into the color's alpha.
    private fun argb(color: Color): Int {
        val a = (color.alpha * alpha).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (color.red shl 16) or (color.green shl 8) or color.blue
    }
}

// JOML 2D affine (column-major) to Skija Matrix33 (row-major 3x3).
private fun Matrix3x2fc.toMatrix33(): Matrix33 =
    Matrix33(
        m00(), m10(), m20(),
        m01(), m11(), m21(),
        0f, 0f, 1f,
    )
