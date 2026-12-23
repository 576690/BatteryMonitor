package dev.shiko.batterymonitor.widget

import kotlin.math.exp
import kotlin.math.roundToInt

/** Separable Gaussian on a small, already opaque, center-cropped card. */
internal fun gaussian(rgb: IntArray, width: Int, height: Int, radius: Int): IntArray {
    if (radius == 0) return rgb
    val sigma = radius / 3.0
    val kernel = DoubleArray(radius * 2 + 1) {
        val d = it - radius
        exp(-d * d / (2 * sigma * sigma))
    }
    val sum = kernel.sum()
    val weights = FloatArray(kernel.size) { (kernel[it] / sum).toFloat() }

    fun pass(input: IntArray, w: Int, h: Int): IntArray {
        val output = IntArray(input.size)
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0f
            var g = 0f
            var b = 0f
            for (i in weights.indices) {
                val c = input[y * w + (x + i - radius).coerceIn(0, w - 1)]
                r += (c shr 16 and 255) * weights[i]
                g += (c shr 8 and 255) * weights[i]
                b += (c and 255) * weights[i]
            }
            output[x * h + y] = (255 shl 24) or (r.roundToInt() shl 16) or
                (g.roundToInt() shl 8) or b.roundToInt()
        }
        return output
    }
    return pass(pass(rgb, width, height), height, width)
}
