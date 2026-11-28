package de.ringmilo.inkcard

import android.graphics.Bitmap
import kotlin.math.abs

/** An immutable 832 × 768 frame. Input pixel coordinates use a top-left origin. */
class InkCardFrame private constructor(private val packed: ByteArray) {
    companion object {
        const val WIDTH = 832
        const val HEIGHT = 768
        internal const val SIZE = WIDTH * HEIGHT / 4

        /** The A12 indices are 0 = black, 1 = white, 2 = yellow, 3 = red. */
        fun fromPaletteIndices(indices: ByteArray): InkCardFrame {
            require(indices.size == WIDTH * HEIGHT) { "Expected ${WIDTH * HEIGHT} palette indices" }
            return pack { i ->
                indices[i].toInt().also { require(it in 0..3) { "Invalid palette index at pixel $i" } }
            }
        }

        /** Converts ARGB pixels using the nearest A12 color. Transparency is flattened onto white. */
        fun fromArgb(pixels: IntArray): InkCardFrame {
            require(pixels.size == WIDTH * HEIGHT) { "Expected ${WIDTH * HEIGHT} ARGB pixels" }
            return pack { nearestColor(pixels[it]) }
        }

        /** Reads a CPU-accessible bitmap. Render the RingMilo sign at WIDTH × HEIGHT first. */
        fun fromBitmap(bitmap: Bitmap): InkCardFrame {
            require(bitmap.width == WIDTH && bitmap.height == HEIGHT) {
                "Expected a ${WIDTH}x${HEIGHT} bitmap"
            }
            val pixels = IntArray(WIDTH * HEIGHT)
            bitmap.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
            return fromArgb(pixels)
        }

        private inline fun pack(pixel: (Int) -> Int): InkCardFrame {
            val packed = ByteArray(SIZE)
            var source = WIDTH * HEIGHT - 1
            for (i in packed.indices) {
                packed[i] = ((pixel(source) shl 6) or (pixel(source - 1) shl 4) or
                    (pixel(source - 2) shl 2) or pixel(source - 3)).toByte()
                source -= 4
            }
            return InkCardFrame(packed)
        }

        private fun nearestColor(argb: Int): Int {
            val alpha = argb ushr 24
            fun onWhite(shift: Int) = (((argb ushr shift and 255) * alpha) + 255 * (255 - alpha) + 127) / 255

            val red = onWhite(16)
            val green = onWhite(8)
            val blue = onWhite(0)
            val blackDistance = 3 * red + 6 * green + blue
            val whiteDistance = 2550 - blackDistance
            val yellowDistance = 3 * abs(255 - red) + 6 * abs(255 - green) + blue
            val redDistance = 3 * abs(255 - red) + 6 * green + blue
            val best = minOf(blackDistance, whiteDistance, yellowDistance, redDistance)
            return when (best) {
                blackDistance -> 0
                whiteDistance -> 1
                yellowDistance -> 2
                else -> 3
            }
        }
    }

    internal fun copyRange(offset: Int, count: Int, into: ByteArray, destinationOffset: Int) {
        packed.copyInto(into, destinationOffset, offset, offset + count)
    }
}
