// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.image.IntArrayPixels
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every masking valid in 0.1.2 (expansion at least 1.6 / 1.8 on the axes) gives the same masks and the same pixels in
 * 0.1.3: a digest of the plans and of the masked pixels over a grid of styles, shapes, expansions and feathers, with
 * the default profile. The expected digest was computed with the 0.1.2 library code (release commit before this
 * change) and is the same with the 0.1.3 code: a changed digest means that a configuration that was valid before now
 * gives other masks or other pixels.
 */
class LegacyMasksGoldenTest {
    private class Digest {
        var h = -0x340d631b7bdddcdbL // FNV-1a offset basis

        fun add(v: Long) {
            for (i in 0 until 8) {
                h = (h xor ((v ushr (8 * i)) and 0xFF)) * 0x100000001b3L
            }
        }

        fun add(v: Int) = add(v.toLong())

        fun add(v: Float) = add(v.toRawBits())
    }

    @Test
    fun digestOfEveryLegacyConfiguration() {
        val digest = Digest()
        var configurations = 0
        val sizes = listOf(1.6f to 1.8f, 2.0f to 1.8f, 1.6f to 3.0f, 3.0f to 3.0f, 2.2f to 2.5f)
        for (shape in MaskShape.entries) {
            for (style in MaskStyle.entries) {
                for ((ex, ey) in sizes) {
                    for (feather in listOf(0f, 0.1f, 0.5f)) {
                        val masking = MaskingConfig(style, shape, ex, ey, feather, 0xFF336699.toInt())
                        FaceMasker.forTest(testYuNetModel(), FaceMaskerConfig(masking), RunnerRuntime(OneFaceRunner()))
                            .use { m ->
                                val image = IntArrayPixels(640, 480, gradientPixels(640, 480))
                                val d = m.detect(image)
                                val plan = d.toMaskPlan()
                                val other = d.toMaskPlan(masking)
                                assertEquals(plan.masks, other.masks)
                                for (mask in plan.masks) {
                                    digest.add(mask.centerX)
                                    digest.add(mask.centerY)
                                    digest.add(mask.radiusX)
                                    digest.add(mask.radiusY)
                                }
                                m.maskInPlace(image)
                                for (p in image.data) digest.add(p)
                                configurations++
                            }
                    }
                }
            }
        }
        assertEquals(2 * 3 * 5 * 3, configurations)
        assertEquals(EXPECTED_DIGEST, digest.h, "masks and pixels of the 0.1.2-valid configurations")
    }

    private companion object {
        const val EXPECTED_DIGEST = -4618759683261720069L
    }
}
