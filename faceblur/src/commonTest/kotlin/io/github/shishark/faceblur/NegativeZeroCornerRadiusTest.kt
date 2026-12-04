// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A corner radius of -0 (0.1.3) is accepted and stored as +0, in every place that compares or hashes a masking: the
 * configuration, the masker's configuration, a mask, a plan and a detection; and nothing that was rejected is accepted.
 */
class NegativeZeroCornerRadiusTest {
    private val face = FaceBox.create(40f, 30f, 160f, 170f, 0.9f)

    private fun config(radius: Float, shape: MaskShape = MaskShape.RECTANGLE) =
        MaskingConfig(MaskStyle.SOLID, shape, 1.7f, 1.9f, 0.1f, -0x1000000, radius)

    private fun rejected(parameter: String, block: () -> Unit) {
        val e = assertFailsWith<FaceMaskException.InvalidConfiguration> { block() }
        assertEquals(parameter, e.parameter)
    }

    @Test
    fun theMaskerConfigurationAndTheDetectionTreatMinusZeroAsZero() {
        val zero = FaceMaskerConfig(config(0f))
        val minus = FaceMaskerConfig(config(-0f))
        assertEquals(zero, minus)
        assertEquals(zero.hashCode(), minus.hashCode())
        assertEquals(setOf(zero), setOf(minus), "one entry in a hash set")
        val withMinus = Detection(
            300,
            260,
            listOf(face),
            Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
            false,
            config(-0f),
            emptyList(),
            minExpandX = 1.2f,
            minExpandY = 1.2f,
        )
        val withZero = Detection(
            300,
            260,
            listOf(face),
            Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
            false,
            config(0f),
            emptyList(),
            minExpandX = 1.2f,
            minExpandY = 1.2f,
        )
        assertEquals(withZero, withMinus)
        assertEquals(withZero.hashCode(), withMinus.hashCode())
        // The plans of the two are the same, mask for mask, for both shapes and with an explicit masking.
        for (shape in MaskShape.entries) {
            assertEquals(withZero.toMaskPlan(config(0f, shape)), withMinus.toMaskPlan(config(-0f, shape)))
            assertEquals(
                withZero.toMaskPlan(config(0f, shape)).hashCode(),
                withMinus.toMaskPlan(config(-0f, shape)).hashCode(),
            )
        }
        assertEquals(withZero.toMaskPlan(), withMinus.toMaskPlan())
    }

    @Test
    fun aMaskOfMinusZeroEqualsTheMaskOfZeroAndHashesTheSame() {
        for (shape in MaskShape.entries) {
            val zero = Mask.exact(shape, 60f, 70f, 30f, 20f, 0f)
            val minus = Mask.exact(shape, 60f, 70f, 30f, 20f, -0f)
            assertEquals(zero, minus)
            assertEquals(zero.hashCode(), minus.hashCode())
            assertEquals(zero.toString(), minus.toString())
            assertEquals(0f.toBits(), minus.cornerRadius.toBits())
            assertEquals(MaskPlan(300, 260, listOf(zero)), MaskPlan(300, 260, listOf(minus)))
            assertEquals(MaskPlan(300, 260, listOf(zero)).hashCode(), MaskPlan(300, 260, listOf(minus)).hashCode())
        }
        // A rounded mask is still different from the square one.
        assertNotEquals(
            Mask.exact(MaskShape.RECTANGLE, 60f, 70f, 30f, 20f, 0f),
            Mask.exact(MaskShape.RECTANGLE, 60f, 70f, 30f, 20f, 5f),
        )
        assertEquals(5f, Mask.exact(MaskShape.RECTANGLE, 60f, 70f, 30f, 20f, 5f).cornerRadius)
        // The smallest positive radius is kept as it is (only a zero is replaced).
        assertEquals(
            Float.MIN_VALUE,
            Mask.exact(MaskShape.RECTANGLE, 60f, 70f, 30f, 20f, Float.MIN_VALUE).cornerRadius,
        )
        assertEquals(
            Float.MIN_VALUE,
            MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = Float.MIN_VALUE).cornerRadius,
        )
    }

    @Test
    fun theFixAcceptsNothingThatWasRejected() {
        for (shape in MaskShape.entries) {
            val notNonNegative = listOf(-Float.MIN_VALUE, -0.01f, -1f, Float.NaN, Float.NEGATIVE_INFINITY)
            for (bad in notNonNegative + listOf(1.01f, Float.POSITIVE_INFINITY)) {
                rejected("cornerRadius") { MaskingConfig(MaskStyle.SOLID, shape, 1.7f, 1.9f, 0.1f, -0x1000000, bad) }
                rejected("cornerRadius") { MaskingConfig.Builder().shape(shape).cornerRadius(bad).build() }
            }
            // Mask.exact allows up to the shorter radius in pixels (20 here) and rejects what is not a number.
            for (bad in notNonNegative + listOf(20.5f, Float.POSITIVE_INFINITY)) {
                rejected("cornerRadius") { Mask.exact(shape, 60f, 70f, 30f, 20f, bad) }
            }
        }
        // The upper bounds of both are still accepted.
        assertEquals(1f, MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = 1f).cornerRadius)
        assertEquals(20f, Mask.exact(MaskShape.RECTANGLE, 60f, 70f, 30f, 20f, 20f).cornerRadius)
    }

    @Test
    fun theBuilderKeepsTheStoredZeroWhenOtherValuesAreSetAfterwards() {
        for (shape in MaskShape.entries) {
            val built = MaskingConfig.Builder().cornerRadius(-0f).shape(shape).expandX(2f).build()
            assertEquals(0f.toBits(), built.cornerRadius.toBits())
            val zero = MaskingConfig(MaskStyle.GRADIENT_OVAL, shape, 2f, MaskingConfig().expandY)
            assertEquals(zero, built)
            assertEquals(zero.hashCode(), built.hashCode())
            // A later positive value replaces the zero; a later -0 replaces a positive value.
            val rounded = MaskingConfig.Builder().cornerRadius(-0f).cornerRadius(0.25f).shape(shape).build()
            assertEquals(0.25f, rounded.cornerRadius)
            val back = MaskingConfig.Builder().cornerRadius(0.25f).cornerRadius(-0f).shape(shape).build()
            assertEquals(0f.toBits(), back.cornerRadius.toBits())
        }
        assertTrue(MaskingConfig().cornerRadius.toBits() == 0)
    }
}
