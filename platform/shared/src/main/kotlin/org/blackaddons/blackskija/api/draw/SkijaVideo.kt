package org.blackaddons.blackskija.api.draw

import io.github.humbleui.skija.ColorMatrix
import io.github.humbleui.skija.Image
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import org.blackaddons.blackskija.api.DeferredFree
import org.blackaddons.blackskija.api.RenderThread
import org.blackaddons.blackskija.api.Skija
import org.blackaddons.blackskija.api.SkijaLayer
import org.blackaddons.blackskija.backend.common.SkijaCompositor
import org.blackaddons.blackskija.backend.natives.SkijaNatives
import org.blackaddons.blackskija.backend.video.VideoDecoder
import org.blackaddons.blackskija.backend.video.VideoFrame
import org.blackaddons.blackskija.backend.video.VideoSource
import org.blackaddons.blackskija.backend.video.VideoState
import java.lang.ref.Cleaner
import java.net.URI
import java.nio.file.Path
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A video drawn like an image: any container and codec FFmpeg decodes (MP4, WebM, MKV; H.264, HEVC, VP9, AV1, ...).
 * Video only, audio is ignored.
 *
 * Decodes on its own thread, with hardware decoding where the platform has it. FFmpeg is downloaded from Maven
 * Central the first time a video is drawn, so the first video shows nothing for a moment; one that can't play
 * says why in [error]. Plays and loops by default, and its clock only runs while it is drawn, so a video that goes
 * off screen resumes where it was.
 *
 * Render-thread only, and never inside a [SkijaLayer]. Holds a thread and native memory until [close]; an unclosed
 * one is cleaned up once collected.
 */
class SkijaVideo private constructor(private val source: VideoSource, private val hardware: Boolean) : AutoCloseable {

    private val state = VideoState()
    private val cleanable: Cleaner.Cleanable

    init {
        val shared = state
        cleanable = CLEANER.register(this) { shared.closed = true }
    }

    private var started = false
    private var closed = false
    private var gen = 0

    // On the frames' timeline, which keeps growing across loops.
    private var clock = Duration.ZERO
    private var lastTick: TimeSource.Monotonic.ValueTimeMark? = null

    // After opening or seeking, the clock waits for the first frame, which shows at once and sets it.
    private var waiting = true
    private var waitingPos = Duration.ZERO

    private var planes: List<Image> = emptyList()
    private lateinit var colorMatrix: ColorMatrix
    private var shownT = Duration.ZERO
    private var shownPos = Duration.ZERO
    private var frameDuration = 1.seconds / 30

    /** Size of the video in pixels; 0 until the first frame is decoded. */
    val width: Int get() = state.width
    val height: Int get() = state.height

    /** Null while unknown: not opened yet, or a live stream. */
    val duration: Duration? get() = state.duration

    var looping: Boolean
        get() = state.looping
        set(value) {
            state.looping = value
        }

    var isPlaying = true
        private set

    /** True once a non-looping video has shown its last frame; [play] starts it over. */
    var isEnded = false
        private set

    /** Why the video can't play, or null. */
    val error: Throwable? get() = state.error

    val position: Duration
        get() = clamp(if (waiting) waitingPos else shownPos + (clock - shownT))

    fun play() {
        if (isEnded) seek(Duration.ZERO)
        isPlaying = true
    }

    fun pause() {
        isPlaying = false
    }

    /** The current frame stays up until the one at [position] is decoded. */
    fun seek(position: Duration) {
        RenderThread.require("a video was seeked")
        if (closed) return
        val target = clamp(position)
        state.seek.set(VideoState.Seek(++gen, target))
        waiting = true
        waitingPos = target
        clock = target
        isEnded = false
    }

    private fun clamp(position: Duration): Duration =
        position.coerceIn(Duration.ZERO, duration ?: Duration.INFINITE)

    /**
     * Starts decoding on first use and moves to the frame due now. [draw] calls it; call it yourself to learn
     * [width] and [height] before the first draw.
     */
    fun update() {
        RenderThread.require("a video was updated")
        if (closed) return
        // The decoder makes Skija bitmaps, so it waits for the Skija native.
        if (!started) {
            if (!SkijaNatives.ready) return
            Thread(VideoDecoder(source, hardware, state), "blackskija-video").apply { isDaemon = true }.start()
            started = true
        }
        tick()
        while (true) {
            val next = state.ready.peek() ?: break
            if (next.gen == gen && !waiting && next.t > clock) break
            state.ready.poll()
            if (next.gen != gen) {
                next.close()
                continue
            }
            if (waiting) {
                waiting = false
                clock = next.t
            }
            show(next)
        }
        if (!isEnded && !waiting && state.endedGen == gen && state.ready.isEmpty() && clock >= shownT + frameDuration) {
            isEnded = true
            isPlaying = false
        }
        state.clock = clock
    }

    /** Draws the frame due now, stretched to the box, and has the decoder scale frames down to that size. */
    fun draw(x: Number, y: Number, w: Number, h: Number, radius: Number = 0) {
        check(!Skija.isCapturing) { "BlackSkija: a video cannot be drawn into a SkijaLayer - the layer would hold one frame" }
        if (state.targetWidth == 0) {
            val guiScale = SkijaCompositor.guiScale
            state.targetWidth = ceil(w.toFloat() * guiScale).toInt()
            state.targetHeight = ceil(h.toFloat() * guiScale).toInt()
        }
        update()
        if (planes.isEmpty()) return
        Skija.videoFrame(planes, colorMatrix, x, y, w, h, radius, state)
    }

    private fun tick() {
        val now = TimeSource.Monotonic.markNow()
        val dt = lastTick?.let { now - it }
        lastTick = now
        if (isPlaying && !waiting && dt != null && dt <= MAX_TICK) clock += dt
    }

    // The images share the bitmaps' pixels, so closing the bitmaps only drops our handles.
    private fun show(frame: VideoFrame) {
        planes.forEach(DeferredFree::later)
        planes = frame.planes.map(Image::makeRasterFromBitmap)
        frame.close()
        colorMatrix = frame.colorMatrix
        if (frame.t > shownT) frameDuration = (frame.t - shownT).coerceIn(1.milliseconds, 1.seconds)
        shownT = frame.t
        shownPos = frame.pos
    }

    override fun close() {
        if (closed) return
        closed = true
        planes.forEach(DeferredFree::later)
        planes = emptyList()
        cleanable.clean()
        state.discardQueued()
    }

    companion object {
        private val MAX_TICK = 250.milliseconds
        private val CLEANER = Cleaner.create()

        fun file(path: Path, hardware: Boolean = true): SkijaVideo =
            SkijaVideo(VideoSource.Url("file:" + path.toAbsolutePath(), "file"), hardware)

        /** Streams an http(s) address, HLS included. */
        fun url(url: String, hardware: Boolean = true): SkijaVideo {
            val scheme = URI(url).scheme?.lowercase()
            require(scheme == "https" || scheme == "http") { "BlackSkija: only http(s) video URLs are supported: $url" }
            return SkijaVideo(VideoSource.Url(url, "http,https,tls,tcp,crypto"), hardware)
        }

        /** The array is read while the video plays, so don't change it. */
        fun bytes(bytes: ByteArray, hardware: Boolean = true): SkijaVideo =
            SkijaVideo(VideoSource.Bytes("<${bytes.size} bytes>") { bytes }, hardware)

        /** A video in mod assets or a resource pack, e.g. `mymod:videos/intro.mp4`. */
        fun resource(id: Identifier, hardware: Boolean = true): SkijaVideo =
            SkijaVideo(VideoSource.Bytes(id.toString()) { Minecraft.getInstance().resourceManager.open(id).use { it.readAllBytes() } }, hardware)
    }
}
