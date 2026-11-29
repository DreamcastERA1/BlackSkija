package org.blackaddons.blackskija.backend.video

import org.blackaddons.blackskija.backend.natives.NativePlatform
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.nio.file.Path

/*
 * FFmpeg's C API through the Foreign Function & Memory API, for the one build FfmpegNatives pins (FFmpeg 8.1:
 * avutil 60, avcodec 62, avformat 62, swscale 9). The struct offsets below are read off those headers and hold on
 * every supported platform (LP64 and Win64 agree: no `long` precedes any of them); the constructor refuses any
 * other major version rather than read the wrong field.
 */
internal class Ffmpeg(libraries: List<Path>) {

    private val linker = Linker.nativeLinker()
    private val lookup: SymbolLookup = libraries
        .map { SymbolLookup.libraryLookup(it, Arena.global()) }
        .reduce(SymbolLookup::or)

    private fun fn(name: String, ret: MemoryLayout?, vararg args: MemoryLayout): MethodHandle {
        val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("FFmpeg: missing symbol $name") }
        val descriptor = if (ret == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(ret, *args)
        return linker.downcallHandle(symbol, descriptor)
    }

    private val P = ADDRESS
    private val I = JAVA_INT
    private val L = JAVA_LONG

    val avutil_version = fn("avutil_version", I)
    val av_log_set_level = fn("av_log_set_level", null, I)
    val av_strerror = fn("av_strerror", I, I, P, L)
    val av_malloc = fn("av_malloc", P, L)
    val av_free = fn("av_free", null, P)
    val av_frame_alloc = fn("av_frame_alloc", P)
    val av_frame_free = fn("av_frame_free", null, P)
    val av_frame_unref = fn("av_frame_unref", null, P)
    val av_buffer_ref = fn("av_buffer_ref", P, P)
    val av_buffer_unref = fn("av_buffer_unref", null, P)
    val av_hwdevice_find_type_by_name = fn("av_hwdevice_find_type_by_name", I, P)
    val av_hwdevice_ctx_create = fn("av_hwdevice_ctx_create", I, P, I, P, P, I)
    val av_hwframe_transfer_data = fn("av_hwframe_transfer_data", I, P, P, I)
    val av_pix_fmt_desc_get = fn("av_pix_fmt_desc_get", P, I)
    val av_get_pix_fmt = fn("av_get_pix_fmt", I, P)
    val av_opt_set = fn("av_opt_set", I, P, P, P, I)
    val av_opt_get_int = fn("av_opt_get_int", I, P, P, I, P)
    val av_opt_ptr = fn("av_opt_ptr", P, P, P, P)
    val av_dict_set = fn("av_dict_set", I, P, P, P, I)
    val av_dict_free = fn("av_dict_free", null, P)

    val avcodec_version = fn("avcodec_version", I)
    val avcodec_get_class = fn("avcodec_get_class", P)
    val avcodec_alloc_context3 = fn("avcodec_alloc_context3", P, P)
    val avcodec_parameters_to_context = fn("avcodec_parameters_to_context", I, P, P)
    val avcodec_open2 = fn("avcodec_open2", I, P, P, P)
    val avcodec_free_context = fn("avcodec_free_context", null, P)
    val avcodec_send_packet = fn("avcodec_send_packet", I, P, P)
    val avcodec_receive_frame = fn("avcodec_receive_frame", I, P, P)
    val avcodec_flush_buffers = fn("avcodec_flush_buffers", null, P)
    val av_packet_alloc = fn("av_packet_alloc", P)
    val av_packet_free = fn("av_packet_free", null, P)
    val av_packet_unref = fn("av_packet_unref", null, P)

    val avformat_version = fn("avformat_version", I)
    val avformat_network_init = fn("avformat_network_init", I)
    val avformat_get_class = fn("avformat_get_class", P)
    val avformat_alloc_context = fn("avformat_alloc_context", P)
    val avformat_open_input = fn("avformat_open_input", I, P, P, P, P)
    val avformat_find_stream_info = fn("avformat_find_stream_info", I, P, P)
    val av_find_best_stream = fn("av_find_best_stream", I, P, I, I, I, P, I)
    val av_read_frame = fn("av_read_frame", I, P, P)
    val av_seek_frame = fn("av_seek_frame", I, P, I, L, I)
    val avformat_close_input = fn("avformat_close_input", null, P)
    val avio_alloc_context = fn("avio_alloc_context", P, P, I, I, P, P, P, P)
    val avio_context_free = fn("avio_context_free", null, P)

    val swscale_version = fn("swscale_version", I)
    val sws_getCachedContext = fn("sws_getCachedContext", P, P, I, I, I, I, I, I, I, P, P, P)
    val sws_setColorspaceDetails = fn("sws_setColorspaceDetails", I, P, P, I, P, I, I, I, I)
    val sws_getCoefficients = fn("sws_getCoefficients", P, I)
    val sws_scale = fn("sws_scale", I, P, P, P, I, I, P, P)
    val sws_freeContext = fn("sws_freeContext", null, P)

    // FFmpeg's interrupt callback, see VideoDecoder.installInterrupt.
    val strlen: MemorySegment = linker.defaultLookup().find("strlen").orElseThrow { UnsatisfiedLinkError("libc: missing symbol strlen") }

    // Looked up by name, so no enum value is copied out of pixfmt.h.
    val pixFmtYuv420p: Int

    init {
        val expected = listOf(
            Triple("avutil", avutil_version, 60),
            Triple("avcodec", avcodec_version, 62),
            Triple("avformat", avformat_version, 62),
            Triple("swscale", swscale_version, 9),
        )
        for ((lib, version, want) in expected) {
            val major = (version.invoke() as Int) ushr 16
            check(major == want) { "FFmpeg: $lib major $major, expected $want (offsets are for FFmpeg 8.x)" }
        }
        av_log_set_level.invoke(AV_LOG_ERROR)
        avformat_network_init.invoke()
        pixFmtYuv420p = Arena.ofConfined().use { av_get_pix_fmt.invoke(it.allocateFrom("yuv420p")) as Int }
    }

    fun error(code: Int): String = Arena.ofConfined().use { arena ->
        val buf = arena.allocate(256)
        av_strerror.invoke(code, buf, 256L)
        "${buf.getString(0)} ($code)"
    }

    companion object {
        const val AV_LOG_ERROR = 16
        const val AVMEDIA_TYPE_VIDEO = 0
        const val AVSEEK_FLAG_BACKWARD = 1
        const val AVSEEK_SIZE = 0x10000
        const val AVSEEK_FORCE = 0x20000
        const val SWS_BILINEAR = 2
        const val AVCOL_SPC_UNSPECIFIED = 2
        const val AVCOL_SPC_BT709 = 1
        const val AVCOL_SPC_FCC = 4
        const val AVCOL_SPC_SMPTE240M = 7
        const val AVCOL_SPC_BT2020_NCL = 9
        const val AVCOL_SPC_BT2020_CL = 10
        const val AVCOL_RANGE_JPEG = 2
        const val AV_PIX_FMT_FLAG_HWACCEL = 1L shl 3
        const val AV_NOPTS_VALUE = Long.MIN_VALUE

        val AVERROR_EOF = -('E'.code or ('O'.code shl 8) or ('F'.code shl 16) or (' '.code shl 24))

        // AVERROR(EAGAIN) is the negated errno, and Darwin numbers EAGAIN differently.
        val AVERROR_EAGAIN = if (NativePlatform.os == "macos") -35 else -11

        // AVFrame
        const val FRAME_LINESIZE = 64L
        const val FRAME_WIDTH = 104L
        const val FRAME_HEIGHT = 108L
        const val FRAME_FORMAT = 116L
        const val FRAME_PTS = 136L
        const val FRAME_PKT_DTS = 144L

        // AVPacket
        const val PACKET_STREAM_INDEX = 36L

        // AVStream
        const val STREAM_CODECPAR = 16L
        const val STREAM_TIME_BASE = 32L
        const val STREAM_START_TIME = 40L
        const val STREAM_DURATION = 48L

        // AVFormatContext
        const val FORMAT_PB = 32L
        const val FORMAT_STREAMS = 48L
        const val FORMAT_DURATION = 104L

        // AVIOContext
        const val IO_BUFFER = 8L

        // AVPixFmtDescriptor
        const val PIXDESC_FLAGS = 16L

        // Every struct pointer FFmpeg hands back is a zero-length segment; these read a field off one.
        fun MemorySegment.int(offset: Long): Int = reinterpret(offset + 4).get(JAVA_INT, offset)
        fun MemorySegment.long(offset: Long): Long = reinterpret(offset + 8).get(JAVA_LONG, offset)
        fun MemorySegment.ptr(offset: Long): MemorySegment = reinterpret(offset + 8).get(ADDRESS, offset)
        fun MemorySegment.setPtr(offset: Long, value: MemorySegment) = reinterpret(offset + 8).set(ADDRESS, offset, value)
        fun MemorySegment.at(offset: Long): MemorySegment = MemorySegment.ofAddress(address() + offset)
    }
}
