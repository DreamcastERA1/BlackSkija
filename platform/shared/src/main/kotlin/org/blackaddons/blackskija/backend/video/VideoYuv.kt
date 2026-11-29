package org.blackaddons.blackskija.backend.video

import io.github.humbleui.skija.ColorFilter
import io.github.humbleui.skija.ColorMatrix

internal object VideoYuv {

    // The gray Y, Cb and Cr planes go to red, green and blue, so adding them up gives one YUV color.
    val channelFilters: List<ColorFilter> by lazy { List(3, ::channelFilter) }

    private fun channelFilter(channel: Int): ColorFilter {
        val matrix = FloatArray(20)
        matrix[channel * 5] = 1f
        matrix[3 * 5 + 3] = 1f
        return ColorFilter.makeMatrix(ColorMatrix(*matrix))
    }

    // Limited range also stretches Y from 16..235 and chroma from 16..240 to the full 0..255.
    fun colorMatrix(colorspace: Int, fullRange: Boolean): ColorMatrix {
        val (kr, kb) = when (colorspace) {
            Ffmpeg.AVCOL_SPC_BT709 -> 0.2126f to 0.0722f
            Ffmpeg.AVCOL_SPC_FCC -> 0.30f to 0.11f
            Ffmpeg.AVCOL_SPC_SMPTE240M -> 0.212f to 0.087f
            Ffmpeg.AVCOL_SPC_BT2020_NCL, Ffmpeg.AVCOL_SPC_BT2020_CL -> 0.2627f to 0.0593f
            else -> 0.299f to 0.114f
        }
        val kg = 1 - kr - kb
        val yScale = if (fullRange) 1f else 255f / 219
        val cScale = if (fullRange) 1f else 255f / 224
        val yBias = if (fullRange) 0f else -yScale * 16 / 255
        val cMid = 128f / 255

        val rCr = cScale * 2 * (1 - kr)
        val gCb = -cScale * 2 * kb * (1 - kb) / kg
        val gCr = -cScale * 2 * kr * (1 - kr) / kg
        val bCb = cScale * 2 * (1 - kb)
        return ColorMatrix(
            yScale, 0f, rCr, 0f, yBias - rCr * cMid,
            yScale, gCb, gCr, 0f, yBias - (gCb + gCr) * cMid,
            yScale, bCb, 0f, 0f, yBias - bCb * cMid,
            0f, 0f, 0f, 1f, 0f,
        )
    }
}
