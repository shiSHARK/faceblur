// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.mask.floatAtOrBelow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The corner cap's step down to a float never yields NaN, infinity or a negative radius. */
class RoundedCornersCapGuardTest {
    private val rect = MaskShape.RECTANGLE

    @Test
    fun theStepDownIsZeroForEveryValueWithoutAPositiveFiniteFloatAtOrBelowIt() {
        for (v in listOf(
            0.0,
            -0.0,
            -1.0,
            Double.MIN_VALUE, // rounds to +0f: bits - 1 of +0f would be a NaN
            1e-50,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            1e40, // above Float.MAX_VALUE: toFloat() is infinite
        )) {
            assertEquals(0f, floatAtOrBelow(v), "v = $v")
        }
    }

    @Test
    fun theStepDownIsTheLargestFloatAtOrBelowTheValue() {
        assertEquals(Float.MIN_VALUE, floatAtOrBelow(Float.MIN_VALUE.toDouble()))
        assertEquals(Float.MAX_VALUE, floatAtOrBelow(Float.MAX_VALUE.toDouble()))
        assertEquals(Float.MAX_VALUE, floatAtOrBelow(Float.MAX_VALUE.toDouble() * (1 + 1e-12)))
        val random = Random(41)
        repeat(20_000) {
            val v = random.nextDouble() * 10.0 * (if (it % 2 == 0) 1.0 else 1e4) + 1e-30
            val f = floatAtOrBelow(v)
            assertTrue(f > 0f && f.isFinite(), "v = $v -> $f")
            assertTrue(f.toDouble() <= v, "v = $v -> $f above")
            assertTrue(Float.fromBits(f.toBits() + 1).toDouble() > v, "v = $v -> $f not the largest")
        }
    }

    /**
     * Degenerate boxes (tiny size, margins at or near 0; a zero-size box is refused by Mask.manual): square corners
     * or a finite radius within the half-sides, never NaN.
     */
    @Test
    fun degenerateBoxesGetAFiniteNonNegativeCornerRadius() {
        for (s in listOf(1e-6f, 1e-3f, 0.02f, 0.1f, 0.5f, 1f, 2f)) {
            for ((ex, ey) in listOf(1.2f to 1.2f, 1.2f to 3f, 3f to 1.2f, 1.6f to 1.8f)) {
                val masking = MaskingConfig(shape = rect, expandX = ex, expandY = ey, cornerRadius = 1f)
                val m = Mask.manual(10f, 10f, 10f + s, 10f + s, masking)
                val r = m.cornerRadius
                assertTrue(r.isFinite() && r >= 0f && r <= minOf(m.radiusX, m.radiusY), "size $s, $ex x $ey: r = $r")
            }
        }
    }
}
