// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.DetectionSettings
import io.github.shishark.faceblur.detect.MergeCandidate
import io.github.shishark.faceblur.detect.MergeResult
import io.github.shishark.faceblur.detect.Nms
import io.github.shishark.faceblur.detect.OutputCheckFailed
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.TensorRunner
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.geometry.RectF
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.mask.MaskStageLimits
import io.github.shishark.faceblur.mask.RecordingImage
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import io.github.shishark.faceblur.testmodel.Onnx
import io.github.shishark.faceblur.testmodel.pinnedTo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Covered part masks and the mask limit (ADR 0013 decision 2). A part whose mask lies inside its face's mask at the
 * default expansion is drawn only below the default. Below the default it counts against the 65,536-mask limit in the
 * merge (`TOO_MANY_MASKS` with the threshold advice); at the default and above the merge keeps covered parts only
 * while the faces plus every part stay within the limit, so the result objects stay bounded and every 0.1.2
 * configuration gives the same result and the same errors as before.
 */
class CoveredPartsLimitTest {
    private val advice = "the score threshold is very likely too low for this model; check it with faceblur-eval."

    /**
     * [side] × [side] faces, 120 px apart, each a chain of [steps] + 1 cut boxes that grow by 1 px per side: every
     * face grows [steps] times and every earlier state is a covered part (concentric, inside the face's mask).
     */
    private fun growingFaces(side: Int, steps: Int): List<MergeCandidate> {
        val out = ArrayList<MergeCandidate>(side * side * (steps + 1))
        for (gy in 0 until side) {
            for (gx in 0 until side) {
                val cx = 60f + gx * 120f
                val cy = 60f + gy * 120f
                for (k in 0..steps) {
                    val half = 10f + k
                    out += MergeCandidate(DetectedFace(RectF(cx - half, cy - half, cx + half, cy + half), 0.9f), true)
                }
            }
        }
        return out
    }

    private fun detection(m: MergeResult, masking: MaskingConfig = MaskingConfig()) = Detection(
        6_000,
        6_000,
        m.faces.map { it.toFaceBox() },
        Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
        false,
        masking,
        emptyList(),
        m.allParts.map { FacePart(it.face, DetectedFace(it.rect).toFaceBox(), it.covered) },
        m.covers,
        omittedCoveredParts = m.omittedCoveredParts,
        minExpandX = 1.2f,
        minExpandY = 1.2f,
    )

    /** 47 × 47 faces, each grown 32 times (the most that keeps part masks): faces plus parts exceed the limit. */
    private val probe by lazy { growingFaces(47, MaskStageLimits.MAX_PART_MASK_GROWTH) }

    @Test
    fun belowTheDefaultCoveredPartsCountAgainstTheLimitInTheMerge() {
        // 2,209 faces + 70,688 covered parts = 72,897 masks drawn below the default: TOO_MANY_MASKS in the merge.
        val e = assertFailsWith<OutputCheckFailed> { Nms.mergeCandidates(probe, 0.4f, 0.7f, drawAllParts = true) }
        assertEquals(listOf("TOO_MANY_MASKS"), e.findings)
        assertEquals(72_897L, e.maskCount, "faces plus every part")
        assertEquals(MaskStageLimits.MAX_MASKS_PER_IMAGE, e.maskLimit)
    }

    @Test
    fun atTheDefaultTheManyFaceInputBehavesAsBefore() {
        // As in 0.1.2: 2,209 faces, no part drawn (every part covered), no error; no covered part is kept either.
        val m = Nms.mergeCandidates(probe, 0.4f, 0.7f)
        assertEquals(2_209, m.faces.size)
        assertEquals(emptyList(), m.parts, "no part is drawn at the default")
        assertEquals(emptyList(), m.allParts, "faces plus every part exceed the limit: no covered part is kept")
        assertEquals(70_688, m.omittedCoveredParts)
        assertEquals(emptySet(), m.covers)
        val d = detection(m)
        val plan = d.toMaskPlan()
        assertEquals(2_209, plan.masks.size)
        assertEquals(d.faces.map { Mask.fromFace(it, MaskingConfig()) }, plan.masks, "one mask per face, in order")
        val atOrAbove = listOf(MaskingConfig(expandX = 1.6f, expandY = 1.8f), MaskingConfig(expandX = 3f, expandY = 3f))
        for (masking in atOrAbove) {
            assertEquals(2_209, d.toMaskPlan(masking).masks.size, "at or above the default: the same masks")
        }
        // A smaller masking on this detection would draw every part: refused like a plan of that size.
        val below = listOf(
            MaskingConfig(expandX = 1.2f, expandY = 1.2f),
            MaskingConfig(expandX = 1.6f, expandY = 1.79f),
        )
        for (masking in below) {
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration> { d.toMaskPlan(masking) }
            assertEquals("masks", e.parameter)
            assertTrue(e.message!!.endsWith("; the plan has 72,897 masks"), "the count is reported: ${e.message}")
        }
    }

    @Test
    fun coveredPartsAreKeptExactlyWhileFacesPlusEveryPartFitTheLimit() {
        // One face that grew 3 times: 1 face + 3 covered parts.
        val one = growingFaces(1, 3)
        val all = Nms.mergeCandidates(one, 0.4f, 0.7f, maxMasks = 4)
        assertEquals(1, all.faces.size)
        assertEquals(3, all.allParts.size)
        assertTrue(all.allParts.all { it.covered })
        assertEquals(emptyList(), all.parts)
        assertEquals(0, all.omittedCoveredParts)
        assertEquals(4, detection(all).toMaskPlan(MaskingConfig(expandX = 1.2f, expandY = 1.2f)).masks.size)
        // One below: no covered part is kept, the default result is unchanged, a smaller masking is refused.
        val cut = Nms.mergeCandidates(one, 0.4f, 0.7f, maxMasks = 3)
        assertEquals(all.faces, cut.faces)
        assertEquals(emptyList(), cut.allParts)
        assertEquals(3, cut.omittedCoveredParts)
        assertEquals(1, detection(cut).toMaskPlan().masks.size)
        val e = assertFailsWith<FaceMaskException.InvalidConfiguration> {
            detection(cut).toMaskPlan(MaskingConfig(expandX = 1.2f, expandY = 1.2f))
        }
        assertTrue(e.message!!.endsWith("; the plan has 4 masks"), "the count is reported: ${e.message}")
        // At the default the limit still counts only the drawn masks (faces and uncovered parts), as in 0.1.2.
        assertEquals(1, Nms.mergeCandidates(one, 0.4f, 0.7f, maxMasks = 1).faces.size)
        val none = assertFailsWith<OutputCheckFailed> { Nms.mergeCandidates(one, 0.4f, 0.7f, maxMasks = 0) }
        assertEquals(1L, none.maskCount)
        // Below the default every part counts.
        assertEquals(3, Nms.mergeCandidates(one, 0.4f, 0.7f, maxMasks = 4, drawAllParts = true).allParts.size)
        val below = assertFailsWith<OutputCheckFailed> {
            Nms.mergeCandidates(one, 0.4f, 0.7f, maxMasks = 3, drawAllParts = true)
        }
        assertEquals(listOf("TOO_MANY_MASKS"), below.findings)
        assertEquals(4L, below.maskCount)
        assertEquals(3, below.maskLimit)
    }

    /**
     * A generic one-row model on a 1,000 × 640 photo (passes: whole photo, tile x 0-640, tile x 360-1,000), told
     * apart by their pixels: the whole-photo pass has black padding at the bottom, the first tile starts red, the
     * second blue. The whole face (340, 200)-(500, 360) comes from the first two passes at score 0.6; the second tile
     * sees a smaller box cut at its left border at score 0.9. The cut box is kept first and grows into the face, so
     * the face has one part, whose mask lies inside the face's mask at the default expansion (a covered part).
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
                    input[0] == 0f && input[2] == 255f -> floatArrayOf(0f, 230f, 120f, 330f, 0.9f)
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

    private fun photo() =
        RecordingImage(IntArrayPixels(1000, 640, IntArray(1000 * 640) { if (it % 1000 < 360) RED else BLUE }))

    private fun masker(masking: MaskingConfig, maxMasks: Int = MaskStageLimits.MAX_MASKS_PER_IMAGE) =
        FaceMasker.forTest(
            model(),
            FaceMaskerConfig(masking),
            RunnerRuntime(PassRunner(), mapOf("det" to longArrayOf(1, 1, 5))),
            DetectionSettings(0.5f, maxMasks = maxMasks),
        )

    @Test
    fun theFixtureHasOneFaceWithOneCoveredPart() {
        masker(MaskingConfig()).use { m ->
            val d = m.detect(photo())
            assertEquals(1, d.faces.size)
            assertEquals(1, d.toMaskPlan().masks.size, "the part is covered: not drawn at the default")
            assertEquals(2, d.toMaskPlan(MaskingConfig(expandX = 1.2f, expandY = 1.2f)).masks.size, "drawn below")
        }
    }

    @Test
    fun anInstanceBelowTheDefaultReportsTooManyMasksWithTheThresholdAdvice() {
        val text =
            "Model output invalid: TOO_MANY_MASKS. 2 masks at score threshold 0.5 exceed the limit of 1: $advice"
        val small = MaskingConfig(expandX = 1.2f, expandY = 1.2f)
        masker(small, maxMasks = 1).use { m ->
            val d = assertFailsWith<FaceMaskException.ModelOutputInvalid> { m.detect(photo()) }
            assertEquals(listOf("TOO_MANY_MASKS"), d.findings)
            assertEquals(text, d.message, "detect: count, threshold and advice")
            val image = photo()
            val p = assertFailsWith<FaceMaskException.ModelOutputInvalid> { m.maskInPlace(image) }
            assertEquals(listOf("TOO_MANY_MASKS"), p.findings)
            assertEquals(text, p.message, "maskInPlace: count, threshold and advice")
            assertEquals(0, image.writes, "nothing was written")
        }
        // At the limit the same photo passes with both masks.
        masker(small, maxMasks = 2).use { m ->
            val image = photo()
            assertEquals(2, m.maskInPlace(image).masks.size)
        }
    }

    @Test
    fun anInstanceAtTheDefaultCountsOnlyTheMasksItDraws() {
        // As in 0.1.2: one drawn mask fits a limit of 1; the covered part is not kept, so a smaller plan is refused.
        masker(MaskingConfig(), maxMasks = 1).use { m ->
            val d = m.detect(photo())
            assertEquals(1, d.toMaskPlan().masks.size)
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration> {
                d.toMaskPlan(MaskingConfig(expandX = 1.2f, expandY = 1.2f))
            }
            assertEquals("masks", e.parameter)
            assertTrue(e.message!!.endsWith("; the plan has 2 masks"), "the count is reported: ${e.message}")
            assertEquals(1, m.maskInPlace(photo()).masks.size)
        }
    }

    /**
     * The covered part is drawn when either axis of the effective expansion is below the default, and only then: the
     * mask count of `detect`, `maskInPlace` and `toMaskPlan(masking)` follows the per-axis rule (profile minimum 1.2).
     */
    @Test
    fun theCoveredPartIsDrawnWhenEitherAxisIsBelowTheDefaultAndOnlyThen() {
        val cases = listOf(
            Triple(1.6f, 1.8f, 1),
            Triple(1.6f, 1.79f, 2),
            Triple(1.59f, 1.8f, 2),
            Triple(1.2f, 3f, 2),
            Triple(3f, 1.2f, 2),
            Triple(1.2f, 1.2f, 2),
            Triple(3f, 3f, 1),
            Triple(1.6f, 3f, 1),
            Triple(3f, 1.8f, 1),
        )
        for ((x, y, count) in cases) {
            val masking = MaskingConfig(expandX = x, expandY = y)
            masker(masking).use { m ->
                val d = m.detect(photo())
                assertEquals(count, d.toMaskPlan().masks.size, "detect $x x $y")
                assertEquals(count, m.maskInPlace(photo()).masks.size, "maskInPlace $x x $y")
            }
            // The same through toMaskPlan(masking) of a detection made at the default.
            masker(MaskingConfig()).use { m ->
                assertEquals(count, m.detect(photo()).toMaskPlan(masking).masks.size, "toMaskPlan $x x $y")
            }
        }
    }

    /** With the limit at one mask, a drawn covered part (either axis below the default) is `TOO_MANY_MASKS`. */
    @Test
    fun theLimitCountsTheCoveredPartForAnAsymmetricExpansionBelowTheDefault() {
        for ((x, y) in listOf(1.2f to 3f, 3f to 1.2f, 1.6f to 1.79f, 1.59f to 1.8f)) {
            masker(MaskingConfig(expandX = x, expandY = y), maxMasks = 1).use { m ->
                val image = photo()
                val e = assertFailsWith<FaceMaskException.ModelOutputInvalid>("$x x $y") { m.maskInPlace(image) }
                assertEquals(listOf("TOO_MANY_MASKS"), e.findings)
                assertEquals(0, image.writes, "nothing was written")
            }
        }
        for ((x, y) in listOf(1.6f to 1.8f, 3f to 1.8f, 1.6f to 3f, 3f to 3f)) {
            masker(MaskingConfig(expandX = x, expandY = y), maxMasks = 1).use { m ->
                assertEquals(1, m.maskInPlace(photo()).masks.size, "$x x $y")
            }
        }
        // toMaskPlan(masking) of a detection kept at the default: the plan with the part would exceed the limit.
        masker(MaskingConfig(), maxMasks = 1).use { m ->
            val d = m.detect(photo())
            for ((x, y) in listOf(1.2f to 3f, 3f to 1.2f, 1.6f to 1.79f)) {
                val e = assertFailsWith<FaceMaskException.InvalidConfiguration>("$x x $y") {
                    d.toMaskPlan(MaskingConfig(expandX = x, expandY = y))
                }
                assertEquals("masks", e.parameter)
            }
            assertEquals(1, d.toMaskPlan(MaskingConfig(expandX = 3f, expandY = 1.8f)).masks.size)
        }
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
        const val BLUE = 0xFF0000FF.toInt()
    }

    /**
     * Rounded corners (0.1.3): the conditional covered parts are drawn for a RECTANGLE with rounded corners, so they
     * count against the limit in the merge when the instance draws them, are kept preferentially when faces plus every
     * part exceed the limit, and a rounded masking on a detection that lacks them is refused like a plan of that size.
     */
    @Test
    fun conditionalPartsCountAgainstTheLimitForRoundedCorners() {
        fun r(l: Number, t: Number, rr: Number, b: Number) = RectF(l.toFloat(), t.toFloat(), rr.toFloat(), b.toFloat())
        val candidates = listOf(
            // Face A: a covered part whose rectangle sticks out of the face's ellipse (conditional).
            MergeCandidate(DetectedFace(r(100, 100, 180, 230), 0.9f), true),
            MergeCandidate(DetectedFace(r(100, 100, 250, 250), 0.6f), false),
            // Face B: a covered part whose rectangle lies inside the face's ellipse.
            MergeCandidate(DetectedFace(r(550, 150, 600, 200), 0.9f), true),
            MergeCandidate(DetectedFace(r(500, 100, 650, 250), 0.6f), false),
        )
        val rounded = MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = 0.5f)
        val smaller = MaskingConfig(expandX = 1.2f, expandY = 1.2f)
        fun detection(m: MergeResult) = Detection(
            6_000,
            6_000,
            m.faces.map { it.toFaceBox() },
            Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
            false,
            MaskingConfig(),
            emptyList(),
            m.allParts.map { FacePart(it.face, DetectedFace(it.rect).toFaceBox(), it.covered, it.conditional) },
            m.covers,
            omittedCoveredParts = m.omittedCoveredParts,
            omittedConditionalParts = m.omittedConditionalParts,
            minExpandX = 1.2f,
            minExpandY = 1.2f,
        )
        val all = Nms.mergeCandidates(candidates, 0.4f, 0.7f, maxMasks = 4)
        assertEquals(2, all.faces.size)
        assertEquals(listOf(true, true), all.allParts.map { it.covered })
        assertEquals(listOf(true, false), all.allParts.map { it.conditional })
        assertEquals(2, detection(all).toMaskPlan().masks.size, "default: faces only, as in 0.1.2")
        assertEquals(3, detection(all).toMaskPlan(rounded).masks.size, "rounded: plus the conditional part")
        assertEquals(4, detection(all).toMaskPlan(smaller).masks.size, "below the default: every part")
        // Faces plus every part exceed 3: no covered part is kept (as without rounded corners); rounded and smaller
        // maskings are refused with their counts.
        val three = Nms.mergeCandidates(candidates, 0.4f, 0.7f, maxMasks = 3)
        assertEquals(emptyList(), three.allParts)
        assertEquals(2, three.omittedCoveredParts)
        assertEquals(1, three.omittedConditionalParts)
        assertEquals(2, detection(three).toMaskPlan().masks.size)
        assertEquals(2, detection(three).toMaskPlan(MaskingConfig(shape = MaskShape.RECTANGLE)).masks.size)
        val e3 = assertFailsWith<FaceMaskException.InvalidConfiguration> { detection(three).toMaskPlan(smaller) }
        assertTrue(e3.message!!.endsWith("; the plan has 4 masks"), "${e3.message}")
        val e2 = assertFailsWith<FaceMaskException.InvalidConfiguration> { detection(three).toMaskPlan(rounded) }
        assertEquals("masks", e2.parameter)
        assertTrue(e2.message!!.endsWith("; the plan has 3 masks"), "${e2.message}")
        // An instance that draws the conditional parts keeps and counts them: 3 fit, the other covered part is
        // omitted; its own rounded plan draws 3 masks.
        val kept = Nms.mergeCandidates(candidates, 0.4f, 0.7f, maxMasks = 3, drawConditionalParts = true)
        assertEquals(listOf(true), kept.allParts.map { it.conditional })
        assertEquals(1, kept.omittedCoveredParts)
        assertEquals(0, kept.omittedConditionalParts)
        assertEquals(3, detection(kept).toMaskPlan(rounded).masks.size)
        // An instance that draws the conditional parts counts them in the merge.
        assertEquals(
            1,
            Nms.mergeCandidates(candidates, 0.4f, 0.7f, maxMasks = 3, drawConditionalParts = true).allParts.size,
        )
        val over = assertFailsWith<OutputCheckFailed> {
            Nms.mergeCandidates(candidates, 0.4f, 0.7f, maxMasks = 2, drawConditionalParts = true)
        }
        assertEquals(listOf("TOO_MANY_MASKS"), over.findings)
        assertEquals(3L, over.maskCount)
    }
}
