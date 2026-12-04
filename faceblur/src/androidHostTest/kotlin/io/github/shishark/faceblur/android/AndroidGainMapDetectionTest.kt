// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.android

import android.graphics.Bitmap
import android.graphics.Gainmap
import io.github.shishark.faceblur.BoxFormat
import io.github.shishark.faceblur.ColorOrder
import io.github.shishark.faceblur.CoordinateSpace
import io.github.shishark.faceblur.Detection
import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorModel
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.FaceMaskException
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.MaskShape
import io.github.shishark.faceblur.MaskingConfig
import io.github.shishark.faceblur.ModelSource
import io.github.shishark.faceblur.PixelScaling
import io.github.shishark.faceblur.RowLayout
import io.github.shishark.faceblur.TensorLayout
import io.github.shishark.faceblur.detect
import io.github.shishark.faceblur.detect.DetectionSettings
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.TensorRunner
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import io.github.shishark.faceblur.testmodel.Onnx
import io.github.shishark.faceblur.testmodel.pinnedTo
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `detect(bitmap)` of a bitmap with an HDR gain map returns the detection of the same pixels with only
 * [Detection.hasGainMap] set (0.1.3 release review, L-1): before, its rebuild dropped the omitted conditional parts, so a
 * rounded [MaskShape.RECTANGLE] plan that the pixel path refuses was returned without those parts.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class AndroidGainMapDetectionTest {
    /**
     * A generic one-row model on a 1,000 × 640 photo (passes: whole photo, tile x 0-640, tile x 360-1,000), told apart
     * by their pixels: the whole-photo pass has black padding at the bottom, the first tile starts red, the second
     * blue. The face (340, 200)-(500, 360) comes from the first two passes; the second tile sees a wide box cut at its
     * left border at a higher score, whose rectangle is not inside the face's ellipse: a conditional covered part.
     */
    private class PassRunner : TensorRunner {
        override val inputWidth = 640
        override val inputHeight = 640

        override fun initialize() = Unit

        override fun close() = Unit

        override fun run(input: FloatArray): Map<String, FloatArray> {
            // NHWC RGB, raw 0-255 values.
            val last = (639 * 640) * 3
            val padded = input[last] == 0f && input[last + 1] == 0f && input[last + 2] == 0f
            val row =
                when {
                    padded -> floatArrayOf(340f * 0.64f, 200f * 0.64f, 500f * 0.64f, 360f * 0.64f, 0.6f)
                    input[0] == 255f && input[2] == 0f -> floatArrayOf(340f, 200f, 500f, 360f, 0.6f)
                    input[0] == 0f && input[2] == 255f -> floatArrayOf(0f, 210f, 140f, 350f, 0.9f)
                    else -> floatArrayOf(0f, 0f, 10f, 10f, 0.01f)
                }
            return mapOf("det" to row)
        }
    }

    private fun model(): DetectorModel {
        val scaling = PixelScaling(1f, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))
        val format = DetectionFormat.GenericDetections(
            "det",
            0,
            null,
            4,
            RowLayout.ROWS,
            BoxFormat.XYXY,
            CoordinateSpace.INPUT_PIXELS,
            ColorOrder.RGB,
            TensorLayout.NHWC,
            scaling,
        )
        val profile = DetectorProfile(format, 640, 640, 0.5f, ANY_SHA256, 1.2f, 1.2f)
        val bytes = Onnx.genericModel(
            Onnx.valueInfo("input", Onnx.FLOAT, listOf(1, 640, 640, 3)),
            listOf(Onnx.valueInfo("det", Onnx.FLOAT, listOf(1, 1, 5))),
        )
        return DetectorModel.load(ModelSource.fromBytes(bytes), profile.pinnedTo(bytes))
    }

    private fun photo(gainMap: Boolean): Bitmap {
        val b = Bitmap.createBitmap(1000, 640, Bitmap.Config.ARGB_8888)
        b.setPixels(IntArray(1000 * 640) { if (it % 1000 < 360) RED else BLUE }, 0, 1000, 0, 0, 1000, 640)
        if (gainMap) {
            b.gainmap = Gainmap(Bitmap.createBitmap(16, 12, Bitmap.Config.ALPHA_8))
            assertTrue(b.hasGainmap(), "precondition: the bitmap carries a gain map")
        }
        return b
    }

    /** The names of the stored fields of [Detection] whose values differ between [a] and [b] (reflection: every field). */
    private fun differing(a: Detection, b: Detection): Set<String> = Detection::class.java.declaredFields
        .filter { !Modifier.isStatic(it.modifiers) }
        .onEach { it.isAccessible = true }
        .filter { it.get(a) != it.get(b) }
        .map { it.name }
        .toSet()

    @Test
    fun theGainMapDetectionKeepsTheOmittedConditionalPartsAndRefusesTheRoundedPlan() {
        val rounded = MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = 1f)
        // Mask limit 1: the face fits, its conditional covered part does not, so the merge omits it.
        FaceMasker.forTest(
            model(),
            FaceMaskerConfig(MaskingConfig()),
            RunnerRuntime(PassRunner(), mapOf("det" to longArrayOf(1, 1, 5))),
            DetectionSettings(0.5f, maxMasks = 1),
        ).use { masker ->
            val plain = masker.detect(photo(gainMap = false))
            assertFalse(plain.hasGainMap)
            assertEquals(1, plain.faces.size)
            assertEquals(1, plain.omittedConditionalParts, "precondition: the conditional part is omitted")
            val refused = assertFailsWith<FaceMaskException.InvalidConfiguration> { plain.toMaskPlan(rounded) }
            assertEquals("masks", refused.parameter)

            val viaGainMap = masker.detect(photo(gainMap = true))
            assertTrue(viaGainMap.hasGainMap)
            // Field by field: only the gain-map flag and the time of the call differ.
            assertEquals(setOf("hasGainMap", "timings"), differing(plain, viaGainMap))
            assertEquals(plain.omittedConditionalParts, viaGainMap.omittedConditionalParts)
            assertEquals(plain.view, viaGainMap.view)
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration> { viaGainMap.toMaskPlan(rounded) }
            assertEquals("masks", e.parameter)
            assertEquals(refused.message, e.message)
            // The detection's own plan is the same on both paths.
            assertEquals(plain.toMaskPlan().masks, viaGainMap.toMaskPlan().masks)
            assertEquals(plain.toMaskPlan().view, viaGainMap.toMaskPlan().view)
        }
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
        const val BLUE = 0xFF0000FF.toInt()
    }
}
