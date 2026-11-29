package org.blackaddons.blackskija.backend.video

import io.github.humbleui.skija.Bitmap
import io.github.humbleui.skija.ColorAlphaType
import io.github.humbleui.skija.ColorMatrix
import io.github.humbleui.skija.ColorType
import io.github.humbleui.skija.ImageInfo
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.at
import org.blackaddons.blackskija.backend.video.Ffmpeg.Companion.int
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.MemorySegment.NULL
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import kotlin.math.min

/*
 * Scales decoded frames into YUV 4:2:0 planes no bigger than the drawn size; the GPU turns them into RGB. The images
 * the render thread makes from these bitmaps share their pixels, and Skia's refcount frees them with the last image.
 */
internal class FrameConverter(private val ff: Ffmpeg, private val codec: MemorySegment, arena: Arena) : AutoCloseable {

    private val dstData = arena.allocate(ADDRESS, 4)
    private val dstStride = arena.allocate(JAVA_INT, 4)
    private val optionOut = arena.allocate(JAVA_LONG)
    private val colorspaceKey = arena.allocateFrom("colorspace")
    private val colorRangeKey = arena.allocateFrom("color_range")

    private var sws: MemorySegment = NULL
    private var swsColorFor = 0L
    private var swsColor = -1

    lateinit var colorMatrix: ColorMatrix
        private set

    fun convert(src: MemorySegment, targetWidth: Int, targetHeight: Int): List<Bitmap> {
        val w = src.int(Ffmpeg.FRAME_WIDTH)
        val h = src.int(Ffmpeg.FRAME_HEIGHT)
        val format = src.int(Ffmpeg.FRAME_FORMAT)
        val outW = scaledSize(w, targetWidth)
        val outH = scaledSize(h, targetHeight)
        sws = ff.sws_getCachedContext.invoke(sws, w, h, format, outW, outH, ff.pixFmtYuv420p, Ffmpeg.SWS_BILINEAR, NULL, NULL, NULL) as MemorySegment
        if (sws.address() == 0L) throw IOException("no conversion to YUV from pixel format $format")
        applyColorspace(w, h)

        val planes = ArrayList<Bitmap>(3)
        try {
            planes += plane(0, outW, outH)
            planes += plane(1, (outW + 1) / 2, (outH + 1) / 2)
            planes += plane(2, (outW + 1) / 2, (outH + 1) / 2)
            // An AVFrame starts with data[] then linesize[], so the frame itself is the slice array sws_scale takes.
            val rows = ff.sws_scale.invoke(sws, src, src.at(Ffmpeg.FRAME_LINESIZE), 0, h, dstData, dstStride) as Int
            if (rows <= 0) throw IOException("pixel conversion failed: ${ff.error(rows)}")
        } catch (e: Throwable) {
            planes.forEach(Bitmap::close)
            throw e
        }
        planes.forEach(Bitmap::setImmutable)
        return planes
    }

    private fun plane(index: Int, width: Int, height: Int): Bitmap {
        // 32-byte rows keep swscale on its SIMD path.
        val stride = (width + 31) / 32 * 32
        val plane = Bitmap()
        try {
            if (!plane.allocPixels(ImageInfo(width, height, ColorType.GRAY_8, ColorAlphaType.OPAQUE), stride.toLong())) {
                throw OutOfMemoryError("frame plane ${width}x$height")
            }
            val address = plane.peekPixels()?.use { it.addr } ?: throw IOException("frame plane has no pixels")
            dstData.setAtIndex(ADDRESS, index.toLong(), MemorySegment.ofAddress(address))
            dstStride.setAtIndex(JAVA_INT, index.toLong(), stride)
        } catch (e: Throwable) {
            plane.close()
            throw e
        }
        return plane
    }

    // Rounded up to 16 px, so a size animating a pixel at a time doesn't rebuild the scaler every frame.
    private fun scaledSize(full: Int, target: Int): Int =
        if (target <= 0 || target >= full) full else min(full, (target + 15) / 16 * 16)

    private fun applyColorspace(w: Int, h: Int) {
        var colorspace = codecOption(colorspaceKey).toInt()
        // Untagged HD is BT.709 in practice, as browsers assume; untagged SD stays BT.601.
        if (colorspace == Ffmpeg.AVCOL_SPC_UNSPECIFIED && (w >= 1280 || h >= 720)) colorspace = Ffmpeg.AVCOL_SPC_BT709
        val fullRange = codecOption(colorRangeKey) == Ffmpeg.AVCOL_RANGE_JPEG.toLong()
        val color = colorspace * 2 + if (fullRange) 1 else 0
        if (color != swsColor) colorMatrix = VideoYuv.colorMatrix(colorspace, fullRange)
        // sws_getCachedContext forgets the color setup whenever it rebuilds the context.
        if (sws.address() == swsColorFor && color == swsColor) return
        // The same matrix and range on both sides: YUV passes through as decoded, RGB sources get this matrix.
        val coefficients = ff.sws_getCoefficients.invoke(colorspace) as MemorySegment
        val range = if (fullRange) 1 else 0
        ff.sws_setColorspaceDetails.invoke(sws, coefficients, range, coefficients, range, 0, 1 shl 16, 1 shl 16)
        swsColorFor = sws.address()
        swsColor = color
    }

    private fun codecOption(key: MemorySegment): Long =
        if ((ff.av_opt_get_int.invoke(codec, key, 0, optionOut) as Int) < 0) -1L else optionOut.get(JAVA_LONG, 0)

    override fun close() {
        if (sws.address() != 0L) ff.sws_freeContext.invoke(sws)
    }
}
