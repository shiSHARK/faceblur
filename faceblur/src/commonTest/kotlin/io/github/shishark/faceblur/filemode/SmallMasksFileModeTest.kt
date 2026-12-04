// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.filemode

import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.FaceBox
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.FileOptions
import io.github.shishark.faceblur.Mask
import io.github.shishark.faceblur.MaskShape
import io.github.shishark.faceblur.MaskStyle
import io.github.shishark.faceblur.MaskingConfig
import io.github.shishark.faceblur.OneFaceRunner
import io.github.shishark.faceblur.OutputTarget
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.gradientPixels
import io.github.shishark.faceblur.internal.runtime.FaceBlurRuntime
import io.github.shishark.faceblur.internal.runtime.PlatformDefaults
import io.github.shishark.faceblur.mask.ReservedBytes
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Masks smaller than the default in file mode (0.1.3): `maskFile` and `detectFile` + `toMaskPlan` + `maskFile` write
 * the same file, a RECTANGLE at 1.2 × 1.2 covers every pixel of the detected box in the written pixels, nothing but
 * the mask changes, and the profile minimum applies to the masks of a detected face on both routes.
 */
class SmallMasksFileModeTest {
    private val fakes = FileModeFakes()
    private val source = "/photos/canary-holiday.jpg"
    private val options = FileOptions(maxLongSide = 0)
    private val colour = 0xFF10E020.toInt()
    private val width = 800
    private val height = 600

    @BeforeTest
    fun setUp() {
        FaceBlurRuntime.overrideDefaults(PlatformDefaults.NONE)
        FaceBlurRuntime.installImageCodec(fakes.codec)
        FaceBlurRuntime.installTargetWriter(fakes.writer)
    }

    @AfterTest
    fun tearDown() {
        FaceBlurRuntime.installImageCodec(null)
        FaceBlurRuntime.installTargetWriter(null)
        FaceBlurRuntime.overrideDefaults(null)
        assertEquals(0L, ReservedBytes.current(), "every reservation is released")
    }

    private fun masker(profileMin: Pair<Float, Float>, masking: MaskingConfig): FaceMasker {
        val profile = DetectorProfile(
            DetectionFormat.YuNetLayout(),
            640,
            640,
            0.5f,
            ANY_SHA256,
            profileMin.first,
            profileMin.second,
        )
        return FaceMasker.forTest(testYuNetModel(profile), FaceMaskerConfig(masking), RunnerRuntime(OneFaceRunner()))
    }

    private fun solid(shape: MaskShape, x: Float, y: Float) =
        MaskingConfig(style = MaskStyle.SOLID, shape = shape, expandX = x, expandY = y, feather = 0f, color = colour)

    /** The pixels whose centre lies inside [box]. */
    private inline fun forEachBoxPixel(box: FaceBox, f: (Int, Int) -> Unit) {
        for (y in floor(box.top).toInt()..ceil(box.bottom).toInt()) {
            for (x in floor(box.left).toInt()..ceil(box.right).toInt()) {
                val cx = x + 0.5f
                val cy = y + 0.5f
                if (cx >= box.left && cx <= box.right && cy >= box.top && cy <= box.bottom) f(x, y)
            }
        }
    }

    /**
     * `maskFile` at 1.2 × 1.2 (profile minimum lowered too): every pixel of the detected box carries the mask colour in
     * the written pixels, the mask is smaller than the default one (the rectangle ends beside the default's edge), and
     * every other pixel is the decoded one.
     */
    @Test
    fun aRectangleAtTheSmallestExpansionCoversTheDetectedBoxInTheWrittenFile() {
        val masking = solid(MaskShape.RECTANGLE, 1.2f, 1.2f)
        masker(1.2f to 1.2f, masking).use { m ->
            val r = m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options)
            // The fake model finds its face in the whole image and in every tile of the 800 x 600 image.
            assertTrue(r.faces.isNotEmpty())
            assertEquals(r.faces.size, r.masks.size)
            val written = fakes.encodedPixels.single()
            assertEquals(width * height, written.size)
            var inBox = 0
            for (face in r.faces) {
                forEachBoxPixel(face) { x, y ->
                    inBox++
                    assertEquals(colour, written[y * width + x], "($x,$y) of a detected box is masked")
                }
            }
            assertTrue(inBox > 1_000, "the boxes have pixels: $inBox")
            for ((face, mask) in r.faces.zip(r.masks)) {
                assertEquals(1.2f * (face.right - face.left) / 2f, mask.radiusX, 1e-3f)
                assertEquals(1.2f * (face.bottom - face.top) / 2f, mask.radiusY, 1e-3f)
            }
            // Nothing outside every mask changes (the feather is 0).
            val original = gradientPixels(width, height)
            for (i in written.indices) {
                val x = i % width
                val y = i / width
                val outside = r.masks.all {
                    val dx = (x + 0.5f - it.centerX) / it.radiusX
                    val dy = (y + 0.5f - it.centerY) / it.radiusY
                    maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) > 1.02f
                }
                if (outside) assertEquals(original[i], written[i], "($x,$y) outside the masks is unchanged")
            }
        }
    }

    /** Detect, then write the plan: the same file as `maskFile` in one call, at 1.2 and at the default. */
    @Test
    fun detectFileThenMaskFileWritesTheSameFileAsMaskFileAtTheSmallestExpansion() {
        for (shape in MaskShape.entries) {
            val masking = solid(shape, 1.2f, 1.2f)
            masker(1.2f to 1.2f, masking).use { m ->
                fakes.writes.clear()
                fakes.encodedPixels.clear()
                val direct = m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options)
                val detection = m.detectFile(source, options)
                val viaPlan = m.maskFile(source, OutputTarget.NewFile("/out/b.jpg"), options, detection.toMaskPlan())
                assertEquals(2, fakes.writes.size)
                assertContentEquals(fakes.writes[0], fakes.writes[1], "$shape: byte-identical files")
                assertContentEquals(fakes.encodedPixels[0], fakes.encodedPixels[1], "$shape: identical pixels")
                assertEquals(direct.masks, viaPlan.masks)
                // The masking passed again, equal to the detection's own: the same plan.
                assertEquals(direct.masks, detection.toMaskPlan(masking).masks)
            }
        }
    }

    /**
     * The profile minimum applies to a detected face in file mode, on both routes: with the default profile minimum a
     * masking of 1.2 × 1.2 writes the default-size mask, and `toMaskPlan(masking)` with a masking below the minimum
     * gives the minimum; with the minimum lowered the masking is used as it is.
     */
    @Test
    fun theProfileMinimumAppliesToMasksOfDetectedFacesInFileMode() {
        val small = solid(MaskShape.RECTANGLE, 1.2f, 1.2f)
        masker(1.6f to 1.8f, small).use { m ->
            val detection = m.detectFile(source, options)
            assertTrue(detection.faces.isNotEmpty())
            fun expected(x: Float, y: Float) =
                detection.faces.map { Mask.fromFace(it, solid(MaskShape.RECTANGLE, x, y)) }
            assertEquals(
                expected(1.6f, 1.8f),
                detection.toMaskPlan().masks,
                "the instance's own plan: the default size",
            )
            assertEquals(expected(1.6f, 1.8f), detection.toMaskPlan(small).masks, "toMaskPlan(masking): the same")
            assertEquals(expected(1.6f, 1.8f), m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options).masks)
            // Raising per axis: only the axis below the minimum.
            val wide = solid(MaskShape.RECTANGLE, 2.5f, 1.2f)
            assertEquals(expected(2.5f, 1.8f), detection.toMaskPlan(wide).masks)
        }
        masker(1.2f to 1.2f, small).use { m ->
            val detection = m.detectFile(source, options)
            val expected = detection.faces.map { Mask.fromFace(it, small) }
            assertEquals(expected, detection.toMaskPlan().masks)
            assertEquals(expected, detection.toMaskPlan(small).masks)
        }
    }

    /** A manual mask at 1.2 in file mode covers its box like a detected one and uses the masking as passed. */
    @Test
    fun aManualMaskAtTheSmallestExpansionCoversItsBoxInTheWrittenFile() {
        val masking = solid(MaskShape.RECTANGLE, 1.2f, 1.2f)
        masker(1.6f to 1.8f, masking).use { m ->
            val detection = m.detectFile(source, options)
            val box = FaceBox.create(300f, 200f, 380f, 310f, 1f)
            val manual = Mask.manual(box.left, box.top, box.right, box.bottom, masking)
            assertEquals(0.6f * 80f, manual.radiusX, 1e-3f, "the masking as passed, no profile minimum")
            assertEquals(0.6f * 110f, manual.radiusY, 1e-3f)
            val plan = detection.toMaskPlan().withMasks(listOf(manual))
            m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options, plan)
            val written = fakes.encodedPixels.single()
            forEachBoxPixel(box) { x, y -> assertEquals(colour, written[y * width + x], "($x,$y) of the manual box") }
            assertEquals(gradientPixels(width, height)[10], written[10])
        }
    }
}
