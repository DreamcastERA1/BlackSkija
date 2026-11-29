package org.blackaddons.blackskija.backend.video

import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.ptr
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.MemorySegment.NULL
import java.lang.foreign.ValueLayout
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.math.min

internal class BytesIo(private val ff: Ffmpeg, private val bytes: ByteArray, private val arena: Arena) : AutoCloseable {

    private var cursor = 0L

    val context: MemorySegment

    init {
        val read = upcall("readPacket", Int::class.java, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        val seek = upcall("seekPacket", Long::class.java, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT)
        val buffer = ff.av_malloc.invoke(BUFFER_SIZE.toLong()) as MemorySegment
        if (buffer.address() == 0L) throw OutOfMemoryError("av_malloc")
        context = ff.avio_alloc_context.invoke(buffer, BUFFER_SIZE, 0, NULL, read, NULL, seek) as MemorySegment
        if (context.address() == 0L) {
            ff.av_free.invoke(buffer)
            throw OutOfMemoryError("avio_alloc_context")
        }
    }

    // Call only after avformat_close_input, which still reads through the context.
    override fun close() {
        // FFmpeg may have swapped the buffer, so free the one the context holds now.
        ff.av_free.invoke(context.ptr(Ffmpeg.IO_BUFFER))
        ff.avio_context_free.invoke(arena.allocateFrom(ADDRESS, context))
    }

    private fun upcall(method: String, returns: Class<*>, result: ValueLayout, vararg args: ValueLayout): MemorySegment {
        val handle = MethodHandles.lookup().bind(this, method, MethodType.methodType(returns, args.map { it.carrier() }))
        return Linker.nativeLinker().upcallStub(handle, FunctionDescriptor.of(result, *args), arena)
    }

    // FFmpeg calls these on the decoder thread. They must not throw: an exception escaping an upcall kills the JVM.
    @Suppress("unused", "UNUSED_PARAMETER")
    private fun readPacket(opaque: MemorySegment, buf: MemorySegment, size: Int): Int {
        val left = bytes.size - cursor
        if (left <= 0 || size <= 0) return Ffmpeg.AVERROR_EOF
        val n = min(size.toLong(), left).toInt()
        MemorySegment.copy(bytes, cursor.toInt(), buf.reinterpret(n.toLong()), JAVA_BYTE, 0, n)
        cursor += n
        return n
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private fun seekPacket(opaque: MemorySegment, offset: Long, whence: Int): Long {
        val target = when (whence and Ffmpeg.AVSEEK_FORCE.inv()) {
            Ffmpeg.AVSEEK_SIZE -> return bytes.size.toLong()
            SEEK_SET -> offset
            SEEK_CUR -> cursor + offset
            SEEK_END -> bytes.size + offset
            else -> return -1
        }
        if (target < 0 || target > bytes.size) return -1
        cursor = target
        return target
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val SEEK_SET = 0
        const val SEEK_CUR = 1
        const val SEEK_END = 2
    }
}
