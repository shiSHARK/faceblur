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
import io.github.shishark.faceblur.MaskStyle
import io.github.shishark.faceblur.MaskingConfig
import io.github.shishark.faceblur.ModelSource
import io.github.shishark.faceblur.OutputTarget
import io.github.shishark.faceblur.PixelScaling
import io.github.shishark.faceblur.RowLayout
import io.github.shishark.faceblur.TensorLayout
import io.github.shishark.faceblur.applyMasks
import io.github.shishark.faceblur.detect
import io.github.shishark.faceblur.detect.DetectionSettings
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.TensorRunner
import io.github.shishark.faceblur.internal.runtime.FaceBlurRuntime
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import io.github.shishark.faceblur.testmodel.Onnx
import io.github.shishark.faceblur.testmodel.pinnedTo
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `detect(bitmap)` of a bitmap with an HDR gain map against the same pixels without one (0.1.3 batch): the detection
 * differs only in [Detection.hasGainMap] (and the call's time), and `toMaskPlan(masking)` gives the same masks or the
 * same refusal for both shapes, corner radius 0 and rounded, the default expansion and below it, with and without
 * dropped covered and conditional parts. Then the bindings after the copy: the in-memory plan fits the same bitmap
 * (and removes the gain map) and not a bitmap of another size; the file-mode plan fits the unchanged file and not a
 * changed one.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class AndroidGainMapPlanMatrixTest {
    /** What the second tile adds to the face that the whole-photo pass and the first tile both find. */
    private enum class Extra { NOTHING, INNER_BOX, WIDE_BOX }

    /**
     * One generic row per pass on a 1,000 x 640 photo (red left of x 360, blue right of it): whole photo (black padding
     * at the bottom) and first tile (red start) find the face (340, 200)-(500, 360); the second tile (blue start) adds
     * [extra]: a box cut at the tile's left border, wide (not inside the face's ellipse) or inner (inside it). Colours
     * are compared with a margin, so the same runner works on a decoded JPEG.
     */
    private class PassRunner(private val extra: Extra) : TensorRunner {
        override val inputWidth = 640
        override val inputHeight = 640

        override fun initialize() = Unit

        override fun close() = Unit

        override fun run(input: FloatArray): Map<String, FloatArray> {
            val last = (639 * 640) * 3
            val padded = input[last] == 0f && input[last + 1] == 0f && input[last + 2] == 0f
            // Column 20 of the first row: red in the first tile, blue in the second (20 px from the colour edge, so a
            // JPEG's blur there does not reach it).
            val red = input[20 * 3] > 200f && input[20 * 3 + 2] < 60f
            val blue = input[20 * 3] < 60f && input[20 * 3 + 2] > 200f
            val row = when {
                padded -> floatArrayOf(340f * 0.64f, 200f * 0.64f, 500f * 0.64f, 360f * 0.64f, 0.6f)
                red -> floatArrayOf(340f, 200f, 500f, 360f, 0.6f)
                blue && extra == Extra.WIDE_BOX -> floatArrayOf(0f, 210f, 140f, 350f, 0.9f)
                blue && extra == Extra.INNER_BOX -> floatArrayOf(0f, 230f, 110f, 330f, 0.9f)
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

    /** [maxMasks] 1: the merge keeps no covered part (the face fills the limit); the default keeps them. */
    private fun masker(extra: Extra, maxMasks: Int?): FaceMasker {
        val settings = if (maxMasks == null) DetectionSettings(0.5f) else DetectionSettings(0.5f, maxMasks = maxMasks)
        return FaceMasker.forTest(
            model(),
            FaceMaskerConfig(MaskingConfig()),
            RunnerRuntime(PassRunner(extra), mapOf("det" to longArrayOf(1, 1, 5))),
            settings,
        )
    }

    private fun photo(gainMap: Boolean, width: Int = 1000): Bitmap {
        val b = Bitmap.createBitmap(width, 640, Bitmap.Config.ARGB_8888)
        b.setPixels(IntArray(width * 640) { if (it % width < 360) RED else BLUE }, 0, width, 0, 0, width, 640)
        if (gainMap) {
            b.gainmap = Gainmap(Bitmap.createBitmap(16, 12, Bitmap.Config.ALPHA_8))
            assertTrue(b.hasGainmap(), "precondition: the bitmap carries a gain map")
        }
        return b
    }

    private class Case(val name: String, val extra: Extra, val maxMasks: Int?, val covered: Int, val conditional: Int)

    private val cases = listOf(
        Case("nothing dropped, no part", Extra.NOTHING, 1, 0, 0),
        Case("covered part dropped", Extra.INNER_BOX, 1, 1, 0),
        Case("conditional part dropped", Extra.WIDE_BOX, 1, 1, 1),
        Case("covered part kept", Extra.INNER_BOX, null, 0, 0),
        Case("conditional part kept", Extra.WIDE_BOX, null, 0, 0),
    )

    private fun maskings(): List<MaskingConfig> = buildList {
        for (shape in MaskShape.entries) {
            for (radius in listOf(0f, 0.5f, 1f)) {
                for ((x, y) in listOf(1.6f to 1.8f, 1.2f to 1.2f, 1.2f to 1.8f, 1.6f to 1.2f)) {
                    add(MaskingConfig(MaskStyle.SOLID, shape, x, y, 0.1f, -0x1000000, radius))
                }
            }
        }
    }

    private fun below(m: MaskingConfig) = m.expandX < 1.6f || m.expandY < 1.8f

    private fun rounded(m: MaskingConfig) = m.shape == MaskShape.RECTANGLE && m.cornerRadius > 0f

    @Test
    fun theGainMapDetectionGivesTheSamePlansAndRefusalsAsThePixelDetection() {
        var refusals = 0
        var plans = 0
        for (case in cases) {
            masker(case.extra, case.maxMasks).use { masker ->
                val plain = masker.detect(photo(gainMap = false))
                val viaGainMap = masker.detect(photo(gainMap = true))
                assertFalse(plain.hasGainMap, case.name)
                assertTrue(viaGainMap.hasGainMap, case.name)
                assertEquals(1, plain.faces.size, "${case.name}: one face")
                // The preconditions of the case really hold in the pixel detection (and so in the gain-map one).
                assertEquals(case.covered, plain.omittedCoveredParts, "${case.name}: dropped covered parts")
                assertEquals(case.conditional, plain.omittedConditionalParts, "${case.name}: dropped conditional parts")
                assertEquals(plain.omittedCoveredParts, viaGainMap.omittedCoveredParts, case.name)
                assertEquals(plain.omittedConditionalParts, viaGainMap.omittedConditionalParts, case.name)
                assertEquals(plain.parts, viaGainMap.parts, case.name)
                assertEquals(plain.covers, viaGainMap.covers, case.name)
                if (case.extra != Extra.NOTHING && case.maxMasks == null) {
                    assertTrue(plain.parts.any { it.covered }, "${case.name}: the covered part is kept")
                }
                if (case.extra == Extra.WIDE_BOX && case.maxMasks == null) {
                    assertTrue(plain.parts.any { it.conditional }, "${case.name}: the part is conditional")
                }
                if (case.extra == Extra.INNER_BOX) assertTrue(plain.parts.none { it.conditional }, case.name)
                for (m in maskings()) {
                    val label = "${case.name} / ${m.shape} r=${m.cornerRadius} ${m.expandX}x${m.expandY}"
                    val refused = if (below(m)) case.covered > 0 else rounded(m) && case.conditional > 0
                    if (refused) {
                        val a = assertFailsWith<FaceMaskException.InvalidConfiguration>(label) { plain.toMaskPlan(m) }
                        val b = assertFailsWith<FaceMaskException.InvalidConfiguration>(label) {
                            viaGainMap.toMaskPlan(m)
                        }
                        assertEquals("masks", b.parameter, label)
                        assertEquals(a.parameter, b.parameter, label)
                        assertEquals(a.message, b.message, label)
                        refusals++
                    } else {
                        val a = plain.toMaskPlan(m)
                        val b = viaGainMap.toMaskPlan(m)
                        assertEquals(a.masks, b.masks, label)
                        assertEquals(a.view, b.view, label)
                        assertEquals(1 + plain.parts.count { it.drawnWith(m) }, b.masks.size, label)
                        plans++
                    }
                }
                // The detection's own plan (default masking, corner radius 0) is never refused and is the same.
                assertEquals(plain.toMaskPlan().masks, viaGainMap.toMaskPlan().masks, case.name)
                assertEquals(plain.toMaskPlan(plain.masking).masks, viaGainMap.toMaskPlan(viaGainMap.masking).masks)
            }
        }
        assertTrue(refusals > 0 && plans > 0, "both outcomes were reached: refusals $refusals, plans $plans")
    }

    @Test
    fun aPlanOfAGainMapDetectionFitsTheSameBitmapAndRemovesTheGainMap() {
        masker(Extra.WIDE_BOX, 1).use { masker ->
            val bitmap = photo(gainMap = true)
            val detection = masker.detect(bitmap)
            assertTrue(detection.hasGainMap)
            val plan = detection.toMaskPlan()
            assertEquals(1000 to 640, plan.width to plan.height)
            assertNull(plan.fingerprint, "in-memory: no file binding")
            assertNotNull(plan.view, "in-memory: the view binding is carried")
            val before = IntArray(1000 * 640).also { bitmap.getPixels(it, 0, 1000, 0, 0, 1000, 640) }
            val result = masker.applyMasks(bitmap, plan)
            assertTrue(result.gainMapRemoved, "the gain map is reported removed")
            assertFalse(bitmap.hasGainmap(), "and removed from the bitmap")
            assertEquals(plan.masks, result.masks)
            val after = IntArray(1000 * 640).also { bitmap.getPixels(it, 0, 1000, 0, 0, 1000, 640) }
            // The face centre (420, 280) is inside the mask, drawn opaque; a corner far from it is untouched.
            assertTrue(after[280 * 1000 + 420] != before[280 * 1000 + 420], "the mask changed the face centre")
            assertEquals(before[10 * 1000 + 990], after[10 * 1000 + 990], "outside the mask nothing is written")
            assertEquals(0xFF, (after[280 * 1000 + 420] ushr 24) and 0xFF, "opaque")
        }
    }

    @Test
    fun aPlanOfAGainMapDetectionIsRefusedForAnImageOfAnotherSizeAndNothingChanges() {
        masker(Extra.WIDE_BOX, 1).use { masker ->
            val detection = masker.detect(photo(gainMap = true))
            val plan = detection.toMaskPlan()
            val other = photo(gainMap = true, width = 800)
            val before = IntArray(800 * 640).also { other.getPixels(it, 0, 800, 0, 0, 800, 640) }
            val e = assertFailsWith<FaceMaskException.MaskPlanMismatch> { masker.applyMasks(other, plan) }
            assertNotNull(e.message)
            val after = IntArray(800 * 640).also { other.getPixels(it, 0, 800, 0, 0, 800, 640) }
            assertContentEquals(before, after, "the refused bitmap is untouched")
            assertTrue(other.hasGainmap(), "a call that throws before writing leaves the gain map in place")
            // The same plan edited keeps the refusal.
            val edited = plan.withMasks(emptyList())
            assertFailsWith<FaceMaskException.MaskPlanMismatch> { masker.applyMasks(other, edited) }
            assertTrue(other.hasGainmap())
        }
    }

    // File mode: the binding added by boundTo, on the host's real file system.

    private lateinit var dir: File

    @Before
    fun setUp() {
        FaceBlurRuntime.installImageCodec(AndroidImageCodec.using(HostFiles))
        FaceBlurRuntime.installTargetWriter(AndroidTargetWriter.using(HostFiles))
        dir = Files.createTempDirectory("faceblur-gainmap-plan").toFile()
    }

    @After
    fun tearDown() {
        FaceBlurRuntime.installImageCodec(null)
        FaceBlurRuntime.installTargetWriter(null)
        dir.deleteRecursively()
    }

    private fun writeJpeg(name: String, bitmap: Bitmap): File = File(dir, name).apply {
        outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
    }

    @Test
    fun aFileModePlanWithDroppedPartsStaysBoundAndRefusesTheRoundedRectangle() {
        masker(Extra.WIDE_BOX, 1).use { masker ->
            val input = writeJpeg("in.jpg", photo(gainMap = false))
            val out = File(dir, "out.jpg")
            val detection = masker.detectFile(input.path)
            assertNotNull(detection.fingerprint, "detectFile binds its detection")
            assertEquals(1000 to 640, detection.width to detection.height)
            assertEquals(1, detection.faces.size)
            assertEquals(1, detection.omittedConditionalParts, "precondition: the conditional part is dropped")
            val rounded = MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = 0.5f)
            val refused = assertFailsWith<FaceMaskException.InvalidConfiguration> { detection.toMaskPlan(rounded) }
            assertEquals("masks", refused.parameter)
            val plan = detection.toMaskPlan()
            assertNotNull(plan.fingerprint, "the plan copies the binding")
            assertNull(plan.view, "file mode has no view binding")
            // The unchanged source takes the plan; the file is the masked output.
            val result = masker.maskFile(input.path, OutputTarget.NewFile(out.path), plan = plan)
            assertEquals(plan.masks, result.masks)
            assertTrue(out.length() > 0)
            // A changed source (same size, other pixels) is refused with the fixed error and nothing is written.
            val changed = photo(gainMap = false).apply { eraseColor(0xFF204080.toInt()) }
            writeJpeg("in.jpg", changed)
            val out2 = File(dir, "out2.jpg")
            assertFailsWith<FaceMaskException.SourceChanged> {
                masker.maskFile(input.path, OutputTarget.NewFile(out2.path), plan = plan)
            }
            assertFalse(out2.exists(), "nothing is written")
            assertEquals(emptyList(), dir.list()!!.filter { it.contains(".faceblur-") }, "no temporary file is left")
        }
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
        const val BLUE = 0xFF0000FF.toInt()
    }
}
