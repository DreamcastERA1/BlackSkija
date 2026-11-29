package org.blackaddons.blackskija.backend.video

import org.blackaddons.blackskija.backend.natives.FfmpegNatives
import org.blackaddons.blackskija.backend.natives.NativePlatform
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.AVERROR_EAGAIN
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.AVERROR_EOF
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.AV_NOPTS_VALUE
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.at
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.int
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.long
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.ptr
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.setPtr
import org.slf4j.LoggerFactory
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.MemorySegment.NULL
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.invoke.MethodHandle
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

internal class VideoDecoder(
    private val source: VideoSource,
    private val hardware: Boolean,
    private val state: VideoState,
    // Lets the decoder run outside Minecraft, where FfmpegNatives has no game dir to cache in.
    private val loadFfmpeg: () -> Ffmpeg? = FfmpegNatives::load,
) : Runnable {

    private lateinit var ff: Ffmpeg
    private lateinit var arena: Arena
    private lateinit var converter: FrameConverter
    private var bytesIo: BytesIo? = null

    private var fmt: MemorySegment = NULL
    private var ctx: MemorySegment = NULL
    private var hwDevice: MemorySegment = NULL
    private var packet: MemorySegment = NULL
    private var frame: MemorySegment = NULL
    private var swFrame: MemorySegment = NULL

    private var streamIndex = -1
    private var secondsPerTick = 0.0
    private var startTime = 0L

    private var gen = 0
    private var loopBase = Duration.ZERO
    private var lastPos: Duration? = null
    private var decodedThisPass = 0
    private var frameDuration = 1.seconds / 30
    private var discardBelow: Duration? = null
    private var deliveredAt: TimeSource.Monotonic.ValueTimeMark? = null
    private var corruptInARow = 0

    override fun run() {
        arena = Arena.ofConfined()
        try {
            ff = loadFfmpeg() ?: throw IOException("FFmpeg is unavailable on this system (see the log)")
            open()
            while (!state.closed) step()
        } catch (e: Throwable) {
            if (!state.closed) {
                state.error = e
                LOG.warn("Video {} stopped: {}", source.name, e.toString())
            }
        } finally {
            runCatching { freeNatives() }.onFailure { LOG.warn("Video {} cleanup failed", source.name, it) }
            arena.close()
            state.discardQueued()
        }
    }

    private fun open() {
        val bytes = (source as? VideoSource.Bytes)?.load()
        val created = ff.avformat_alloc_context.invoke() as MemorySegment
        if (created.address() == 0L) throw OutOfMemoryError("avformat_alloc_context")
        if (bytes != null) bytesIo = BytesIo(ff, bytes, arena).also { created.setPtr(Ffmpeg.FORMAT_PB, it.context) }
        installInterrupt(created)

        val url = (source as? VideoSource.Url)?.url ?: ""
        val options = arena.allocate(ADDRESS)
        // "none" matches no protocol, so in-memory bytes can't open anything else.
        dictSet(options, "protocol_whitelist", (source as? VideoSource.Url)?.protocols ?: "none")
        dictSet(options, "rw_timeout", READ_TIMEOUT.inWholeMicroseconds.toString())
        if (url.startsWith("http")) {
            dictSet(options, "reconnect", "1")
            dictSet(options, "reconnect_streamed", "1")
            dictSet(options, "reconnect_on_network_error", "1")
            dictSet(options, "reconnect_delay_max", RECONNECT_DELAY_MAX.inWholeSeconds.toString())
        }
        val fmtRef = arena.allocateFrom(ADDRESS, created)
        val opened = ff.avformat_open_input.invoke(fmtRef, arena.allocateFrom(url), NULL, options) as Int
        ff.av_dict_free.invoke(options)
        // A failed open has already freed the format context, but never our AVIOContext.
        if (opened < 0) throw IOException("can't open ${source.name}: ${ff.error(opened)}")
        fmt = fmtRef.get(ADDRESS, 0)

        check(ff.avformat_find_stream_info.invoke(fmt, NULL) as Int, "read stream info")
        val codecRef = arena.allocate(ADDRESS)
        streamIndex = ff.av_find_best_stream.invoke(fmt, Ffmpeg.AVMEDIA_TYPE_VIDEO, -1, -1, codecRef, 0) as Int
        if (streamIndex < 0) throw IOException("no playable video stream in ${source.name}: ${ff.error(streamIndex)}")
        val stream = fmt.ptr(Ffmpeg.FORMAT_STREAMS).ptr(streamIndex * 8L)
        secondsPerTick = stream.int(Ffmpeg.STREAM_TIME_BASE).toDouble() / stream.int(Ffmpeg.STREAM_TIME_BASE + 4)
        startTime = stream.long(Ffmpeg.STREAM_START_TIME).takeIf { it != AV_NOPTS_VALUE } ?: 0L
        state.duration = duration(stream)

        val codec = codecRef.get(ADDRESS, 0)
        ctx = ff.avcodec_alloc_context3.invoke(codec) as MemorySegment
        if (ctx.address() == 0L) throw OutOfMemoryError("avcodec_alloc_context3")
        check(ff.avcodec_parameters_to_context.invoke(ctx, stream.ptr(Ffmpeg.STREAM_CODECPAR)) as Int, "copy codec parameters")
        // "auto" would take every core for each video, competing with the game and with other videos.
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        ff.av_opt_set.invoke(ctx, arena.allocateFrom("threads"), arena.allocateFrom(threads.toString()), 0)
        if (hardware) attachHardware()
        check(ff.avcodec_open2.invoke(ctx, codec, NULL) as Int, "open the decoder")
        converter = FrameConverter(ff, ctx, arena)

        packet = ff.av_packet_alloc.invoke() as MemorySegment
        frame = ff.av_frame_alloc.invoke() as MemorySegment
        swFrame = ff.av_frame_alloc.invoke() as MemorySegment
        if (packet.address() == 0L || frame.address() == 0L || swFrame.address() == 0L) throw OutOfMemoryError("av_frame_alloc")
    }

    /*
     * FFmpeg polls interrupt_callback {callback, opaque} while it waits on I/O, so closing stops a stalled read at once
     * instead of after the read timeout. The callback is C's strlen on VideoState.interruptFlag: a Java upcall here
     * crashed the JVM on network sources once JIT-compiled. The struct sits right before the field fdebug points at.
     */
    private fun installInterrupt(fmt: MemorySegment) {
        val debugField = ff.av_opt_ptr.invoke(ff.avformat_get_class.invoke(), fmt, arena.allocateFrom("fdebug")) as MemorySegment
        if (debugField.address() == 0L) return
        debugField.at(-16).setPtr(0, ff.strlen)
        debugField.at(-8).setPtr(0, state.interruptFlag)
    }

    private fun duration(stream: MemorySegment): Duration? {
        val streamDuration = stream.long(Ffmpeg.STREAM_DURATION)
        val formatDuration = fmt.long(Ffmpeg.FORMAT_DURATION)
        return when {
            streamDuration != AV_NOPTS_VALUE && streamDuration > 0 -> ticks(streamDuration)
            formatDuration != AV_NOPTS_VALUE && formatDuration > 0 -> formatDuration.microseconds
            else -> null
        }
    }

    // Through Double seconds, because a time base tick is rarely a whole number of nanoseconds.
    private fun ticks(count: Long): Duration = (count * secondsPerTick).seconds

    // Once a device is attached avcodec picks hardware itself and falls back to software, so failing only costs speed.
    private fun attachHardware() {
        val kinds = when (NativePlatform.os) {
            "windows" -> listOf("d3d11va", "dxva2")
            "macos" -> listOf("videotoolbox")
            else -> listOf("vaapi", "vulkan")
        }
        for (kind in kinds) {
            val type = ff.av_hwdevice_find_type_by_name.invoke(arena.allocateFrom(kind)) as Int
            if (type <= 0) continue
            val deviceRef = arena.allocate(ADDRESS)
            if ((ff.av_hwdevice_ctx_create.invoke(deviceRef, type, NULL, NULL, 0) as Int) < 0) continue
            hwDevice = deviceRef.get(ADDRESS, 0)
            // hw_device_ctx sits right before hwaccel_flags, so the option table finds it without an AVCodecContext offset.
            val flags = ff.av_opt_ptr.invoke(ff.avcodec_get_class.invoke(), ctx, arena.allocateFrom("hwaccel_flags")) as MemorySegment
            if (flags.address() == 0L) return
            flags.at(-8).setPtr(0, ff.av_buffer_ref.invoke(hwDevice) as MemorySegment)
            LOG.debug("Video {}: hardware decoding via {}", source.name, kind)
            return
        }
    }

    private fun step() {
        val seek = state.seek.get()
        if (seek.gen != gen) {
            gen = seek.gen
            loopBase = Duration.ZERO
            restart(seek.target)
            discardBelow = seek.target - frameDuration / 2
            return
        }
        val read = ff.av_read_frame.invoke(fmt, packet) as Int
        if (read < 0) return endOfStream(read)
        try {
            if (packet.int(Ffmpeg.PACKET_STREAM_INDEX) == streamIndex) decode(packet)
        } finally {
            ff.av_packet_unref.invoke(packet)
        }
    }

    private fun decode(packet: MemorySegment) {
        while (true) {
            val sent = ff.avcodec_send_packet.invoke(ctx, packet) as Int
            if (sent < 0 && sent != AVERROR_EAGAIN) corrupt(sent)
            if (!drain()) return
            // EAGAIN: the decoder was full until drain() emptied it, so the same packet goes again.
            if (sent != AVERROR_EAGAIN) return
        }
    }

    // False when a seek or close interrupted it.
    private fun drain(): Boolean {
        while (true) {
            val received = ff.avcodec_receive_frame.invoke(ctx, frame) as Int
            if (received == AVERROR_EAGAIN || received == AVERROR_EOF) return true
            if (received < 0) {
                corrupt(received)
                return true
            }
            corruptInARow = 0
            if (!emit(frame)) return false
        }
    }

    // A damaged packet or frame is skipped, as players do; only a stream that never decodes again is an error.
    private fun corrupt(code: Int) {
        if (++corruptInARow > MAX_CORRUPT_IN_A_ROW) throw IOException("${source.name}: stream keeps failing to decode: ${ff.error(code)}")
        LOG.debug("Video {}: skipped a damaged frame: {}", source.name, ff.error(code))
    }

    private fun endOfStream(read: Int) {
        if (read != AVERROR_EOF) LOG.debug("Video {}: read ended with {}", source.name, ff.error(read))
        ff.avcodec_send_packet.invoke(ctx, NULL)
        if (!drain()) return
        // A pass that decoded nothing (an empty or unseekable stream) would loop forever.
        if (state.looping && decodedThisPass > 0) {
            loopBase += (lastPos ?: Duration.ZERO) + frameDuration
            restart(Duration.ZERO)
            discardBelow = null
            return
        }
        state.endedGen = gen
        while (!state.closed && state.seek.get().gen == gen) Thread.sleep(WAIT.toJavaDuration())
    }

    private fun restart(target: Duration) {
        val ts = startTime + (target.toDouble(DurationUnit.SECONDS) / secondsPerTick).toLong()
        val sought = ff.av_seek_frame.invoke(fmt, streamIndex, ts, Ffmpeg.AVSEEK_FLAG_BACKWARD) as Int
        // Live streams can't seek and just carry on.
        if (sought < 0) LOG.debug("Video {}: seek failed: {}", source.name, ff.error(sought))
        ff.avcodec_flush_buffers.invoke(ctx)
        lastPos = null
        decodedThisPass = 0
    }

    // False when a seek or close interrupted it.
    private fun emit(frame: MemorySegment): Boolean {
        var pts = frame.long(Ffmpeg.FRAME_PTS)
        if (pts == AV_NOPTS_VALUE) pts = frame.long(Ffmpeg.FRAME_PKT_DTS)
        val previous = lastPos
        val pos = if (pts != AV_NOPTS_VALUE) ticks(pts - startTime) else previous?.plus(frameDuration) ?: Duration.ZERO
        decodedThisPass++
        if (previous != null && pos > previous) frameDuration = (pos - previous).coerceIn(1.milliseconds, 1.seconds)
        lastPos = if (previous == null) pos else maxOf(previous, pos)
        if (discardBelow?.let { pos < it } == true) return true
        discardBelow = null

        val t = loopBase + pos
        // Late frames skip conversion, but one per LATE_GRACE still goes through so slow decoding shows motion.
        if (t + frameDuration < state.clock && deliveredAt?.let { it.elapsedNow() < LATE_GRACE } == true) return true

        val downloaded = isHardwareFrame(frame)
        if (downloaded) check(ff.av_hwframe_transfer_data.invoke(swFrame, frame, 0) as Int, "download a hardware frame")
        val image = if (downloaded) swFrame else frame
        state.width = image.int(Ffmpeg.FRAME_WIDTH)
        state.height = image.int(Ffmpeg.FRAME_HEIGHT)
        val planes = try {
            converter.convert(image, state.targetWidth, state.targetHeight)
        } finally {
            if (downloaded) ff.av_frame_unref.invoke(swFrame)
        }
        val decoded = VideoFrame(planes, converter.colorMatrix, t, pos, gen)
        while (!state.ready.offer(decoded, WAIT.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
            if (state.closed || state.seek.get().gen != gen) {
                decoded.close()
                return false
            }
        }
        deliveredAt = TimeSource.Monotonic.markNow()
        return true
    }

    private fun isHardwareFrame(frame: MemorySegment): Boolean {
        val desc = ff.av_pix_fmt_desc_get.invoke(frame.int(Ffmpeg.FRAME_FORMAT)) as MemorySegment
        return desc.address() != 0L && desc.long(Ffmpeg.PIXDESC_FLAGS) and Ffmpeg.AV_PIX_FMT_FLAG_HWACCEL != 0L
    }

    private fun freeNatives() {
        if (!::ff.isInitialized) return
        val ref = arena.allocate(ADDRESS)
        fun freeVia(fn: MethodHandle, p: MemorySegment) {
            if (p.address() == 0L) return
            ref.set(ADDRESS, 0, p)
            fn.invoke(ref)
        }
        if (::converter.isInitialized) converter.close()
        freeVia(ff.av_frame_free, frame)
        freeVia(ff.av_frame_free, swFrame)
        freeVia(ff.av_packet_free, packet)
        freeVia(ff.avcodec_free_context, ctx)
        freeVia(ff.av_buffer_unref, hwDevice)
        freeVia(ff.avformat_close_input, fmt)
        bytesIo?.close()
    }

    private fun dictSet(dict: MemorySegment, key: String, value: String) {
        ff.av_dict_set.invoke(dict, arena.allocateFrom(key), arena.allocateFrom(value), 0)
    }

    private fun check(code: Int, what: String) {
        if (code < 0) throw IOException("${source.name}: couldn't $what: ${ff.error(code)}")
    }

    private companion object {
        val LOG = LoggerFactory.getLogger("blackskija")
        val WAIT = 20.milliseconds
        // Without it, a server that stops sending would freeze the video for good.
        val READ_TIMEOUT = 15.seconds
        val RECONNECT_DELAY_MAX = 5.seconds
        val LATE_GRACE = 200.milliseconds
        const val MAX_CORRUPT_IN_A_ROW = 100
    }
}
