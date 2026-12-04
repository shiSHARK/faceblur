// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.android

import android.graphics.Bitmap
import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.Mask
import io.github.shishark.faceblur.MaskShape
import io.github.shishark.faceblur.MaskStyle
import io.github.shishark.faceblur.MaskingConfig
import io.github.shishark.faceblur.OneFaceRunner
import io.github.shishark.faceblur.detect
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.maskInPlace
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Masks smaller than the default through the Android `Bitmap` route (0.1.3): the detection that `detect(bitmap)` builds
 * carries the profile minimum (`toMaskPlan(masking)` raises to it), and a RECTANGLE at 1.2 × 1.2 covers every pixel of
 * the detected box in the bitmap.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class AndroidSmallMasksTest {
    private val colour = 0xFF10E020.toInt()

    private fun masker(minX: Float, minY: Float, masking: MaskingConfig): FaceMasker {
        val profile = DetectorProfile(
            DetectionFormat.YuNetLayout(),
            640,
            640,
            0.5f,
            ANY_SHA256,
            minX,
            minY,
        )
        return FaceMasker.forTest(testYuNetModel(profile), FaceMaskerConfig(masking), RunnerRuntime(OneFaceRunner()))
    }

    private fun rectangle(expand: Float) = MaskingConfig(
        style = MaskStyle.SOLID,
        shape = MaskShape.RECTANGLE,
        expandX = expand,
        expandY = expand,
        feather = 0f,
        color = colour,
    )

    @Test
    fun theDetectionOfABitmapAppliesTheProfileMinimumToAnotherMasking() {
        val small = rectangle(1.2f)
        val bitmap = TestImages.picture(640, 480).copy(Bitmap.Config.ARGB_8888, false)
        masker(1.6f, 1.8f, small).use { m ->
            val found = m.detect(bitmap)
            val face = found.faces.single()
            val atDefault = Mask.fromFace(
                face,
                MaskingConfig(MaskStyle.SOLID, MaskShape.RECTANGLE, 1.6f, 1.8f, 0f, colour),
            )
            assertEquals(atDefault, found.toMaskPlan().masks.single(), "own plan: the profile's 1.6 x 1.8")
            assertEquals(atDefault, found.toMaskPlan(small).masks.single(), "toMaskPlan(masking): the same")
        }
        masker(1.2f, 1.2f, small).use { m ->
            val found = m.detect(bitmap)
            val face = found.faces.single()
            assertEquals(Mask.fromFace(face, small), found.toMaskPlan().masks.single())
            assertEquals(Mask.fromFace(face, small), found.toMaskPlan(small).masks.single())
        }
    }

    @Test
    fun aRectangleAtTheSmallestExpansionCoversTheDetectedBoxInTheBitmap() {
        val bitmap = TestImages.picture(640, 480).copy(Bitmap.Config.ARGB_8888, true)
        val before = IntArray(640 * 480).also { bitmap.getPixels(it, 0, 640, 0, 0, 640, 480) }
        masker(1.2f, 1.2f, rectangle(1.2f)).use { m ->
            val result = m.maskInPlace(bitmap)
            val face = result.faces.single()
            val after = IntArray(640 * 480).also { bitmap.getPixels(it, 0, 640, 0, 0, 640, 480) }
            var inBox = 0
            for (y in floor(face.top).toInt()..ceil(face.bottom).toInt()) {
                for (x in floor(face.left).toInt()..ceil(face.right).toInt()) {
                    val cx = x + 0.5f
                    val cy = y + 0.5f
                    if (cx >= face.left && cx <= face.right && cy >= face.top && cy <= face.bottom) {
                        inBox++
                        assertEquals(colour, after[y * 640 + x], "($x,$y) of the detected box is masked")
                    }
                }
            }
            assertTrue(inBox > 1_000, "the box has pixels: $inBox")
            // A pixel a default mask would cover (1.5 box widths out) but the 1.2 mask does not: unchanged.
            val mask = result.masks.single()
            val farX = (mask.centerX + 0.75f * (face.right - face.left)).toInt()
            val at = mask.centerY.toInt() * 640 + farX
            assertEquals(before[at], after[at], "beyond 1.2 nothing is written")
        }
    }
}
