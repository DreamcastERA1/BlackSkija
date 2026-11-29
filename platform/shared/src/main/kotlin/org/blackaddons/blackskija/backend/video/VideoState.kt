package org.blackaddons.blackskija.backend.video

import io.github.humbleui.skija.Bitmap
import io.github.humbleui.skija.ColorMatrix
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

internal sealed interface VideoSource {
    val name: String

    // protocols is FFmpeg's whitelist, which also binds anything the stream itself references.
    class Url(val url: String, val protocols: String) : VideoSource {
        override val name: String get() = url
    }

    class Bytes(override val name: String, val load: () -> ByteArray) : VideoSource
}

// t is on the playback timeline, which keeps growing across loops; pos is the position within the video.
internal class VideoFrame(val planes: List<Bitmap>, val colorMatrix: ColorMatrix, val t: Duration, val pos: Duration, val gen: Int) {
    fun close() = planes.forEach(Bitmap::close)
}

// Shared by the render thread (SkijaVideo) and the decoder thread.
internal class VideoState {
    // FFmpeg reads it from the decoder thread (see VideoDecoder.installInterrupt) while the render thread writes it.
    val interruptFlag: MemorySegment = Arena.ofAuto().allocate(2)

    @Volatile var closed = false
        set(value) {
            field = value
            interruptFlag.set(JAVA_BYTE, 0, if (value) 1 else 0)
        }
    @Volatile var looping = true
    @Volatile var error: Throwable? = null
    @Volatile var duration: Duration? = null
    @Volatile var width = 0
    @Volatile var height = 0

    // The pixel size the video is drawn at, 0 for full size. Frames are scaled down to it, never up.
    @Volatile var targetWidth = 0
    @Volatile var targetHeight = 0

    @Volatile var clock = Duration.ZERO
    @Volatile var endedGen = -1

    class Seek(val gen: Int, val target: Duration)

    val seek = AtomicReference(Seek(0, Duration.ZERO))
    val ready = ArrayBlockingQueue<VideoFrame>(3)

    fun discardQueued() {
        while (true) (ready.poll() ?: return).close()
    }
}
