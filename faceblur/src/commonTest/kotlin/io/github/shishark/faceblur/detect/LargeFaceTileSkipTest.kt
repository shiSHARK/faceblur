// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.detect

import io.github.shishark.faceblur.FaceMaskException
import io.github.shishark.faceblur.FakeDetectionImage
import io.github.shishark.faceblur.LargeFaceTileSkip
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.geometry.RectF
import kotlin.math.nextDown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The opt-in tile skip on a large face at the tiler (0.1.3): after the global pass, a box clipped to the image with a
 * score of at least `minScore` and an area of at least `minFaceArea` of the image skips the tile passes. Off (null),
 * a box that does not trigger and an image without tiles run exactly as before.
 */
class LargeFaceTileSkipTest {
    /** Returns, for pass number k (0 = the global pass), the listed image-space boxes at or above the threshold. */
    private class ScriptedEngine(private val passes: List<List<Pair<RectF, Float>>>) : FaceDetectorEngine {
        override val inputWidth = 640
        override val inputHeight = 640
        var calls = 0

        override fun detect(image: DetectionImage, minScore: Float, checkCancelled: () -> Unit): List<DetectedFace> {
            val crop = image as FakeDetectionImage
            val sx = crop.width / crop.srcW
            val sy = crop.height / crop.srcH
            val boxes = passes.getOrElse(calls++) { emptyList() }
            return boxes.filter { it.second >= minScore }.map { (r, s) ->
                DetectedFace(
                    RectF(
                        (r.left - crop.srcX) * sx,
                        (r.top - crop.srcY) * sy,
                        (r.right - crop.srcX) * sx,
                        (r.bottom - crop.srcY) * sy,
                    ),
                    s,
                )
            }
        }

        override fun close() = Unit
    }

    private fun r(l: Number, t: Number, rr: Number, b: Number) =
        RectF(l.toFloat(), t.toFloat(), rr.toFloat(), b.toFloat())

    /**
     * 1280 x 640: the global pass is scaled by exactly 0.5 (no rounding in the box mapping), then 3 tiles (x = 0, 320,
     * 640). Image area 819,200 px. The global pass finds [global]; tile 2 finds a small face at (1000, 300).
     */
    private fun run(global: Pair<RectF, Float>, skip: LargeFaceTileSkip?, threshold: Float = 0.5f): DetectionOutcome {
        val engine = ScriptedEngine(listOf(listOf(global), emptyList(), emptyList(), listOf(SMALL to 0.9f)))
        val out = TiledFaceDetector(engine, DetectionSettings(threshold), largeFaceTileSkip = skip)
            .detect(FakeDetectionImage(W, H))
        assertEquals(out.passes, engine.calls, "every reported pass ran, no other")
        return out
    }

    private fun assertSkipped(out: DetectionOutcome, what: String) {
        assertTrue(out.tilePassesSkipped, "$what: skipped")
        assertEquals(1, out.passes, "$what: the global pass only")
        assertEquals(1, out.faces.size, "$what: the tile-only face is not searched for")
    }

    private fun assertNotSkipped(out: DetectionOutcome, what: String) {
        assertFalse(out.tilePassesSkipped, "$what: not skipped")
        assertEquals(4, out.passes, "$what: the global pass and 3 tiles")
        assertEquals(2, out.faces.size, "$what: the tile-only face is found")
    }

    @Test
    fun offRunsEveryPassAndGivesTheSameOutcomeAsANonTriggeringSkip() {
        val large = r(100, 50, 700, 600) to 0.9f
        val off = run(large, null)
        assertNotSkipped(off, "off")
        // A skip whose trigger score is above the face's score: the same outcome, field by field.
        val notTriggered = run(large, LargeFaceTileSkip(minScore = 0.95f))
        assertEquals(off, notTriggered)
    }

    @Test
    fun theAreaTriggerIsInclusiveAtTheBound() {
        // minFaceArea 0.25 is exact in binary: 0.25 x 819,200 = 204,800 px = 400 x 512.
        val skip = LargeFaceTileSkip(minScore = 0.6f, minFaceArea = 0.25f)
        assertSkipped(run(r(100, 64, 500, 576) to 0.9f, skip), "exactly 25 %")
        assertNotSkipped(run(r(100, 64, 500, 575.5f) to 0.9f, skip), "just below 25 %")
    }

    @Test
    fun theDefaultAreaTriggersJustAboveThirtyPercentAndNotJustBelow() {
        val skip = LargeFaceTileSkip(minScore = 0.6f)
        assertEquals(0.30f, skip.minFaceArea)
        // 30 % of 819,200 px = 245,760 px; 480 px wide: 512 px high is 30 % exactly.
        assertSkipped(run(r(100, 64, 580, 578) to 0.9f, skip), "30.12 %")
        assertNotSkipped(run(r(100, 64, 580, 574) to 0.9f, skip), "29.88 %")
    }

    @Test
    fun theScoreTriggerIsInclusiveAndUsesTheBoxScore() {
        val box = r(100, 50, 700, 600)
        val skip = LargeFaceTileSkip(minScore = 0.8f)
        assertSkipped(run(box to 0.8f, skip), "score = minScore")
        assertNotSkipped(run(box to 0.8f.nextDown(), skip), "score just below minScore")
        // The box is detected at the threshold 0.5, but its own score is what counts, not the threshold.
        assertNotSkipped(run(box to 0.7f, skip, threshold = 0.5f), "detected, below the trigger score")
    }

    @Test
    fun theAreaIsMeasuredOnTheBoxClippedToTheImage() {
        val skip = LargeFaceTileSkip(minScore = 0.6f)
        // 600 x 600 = 43.9 % before clipping; clipped to the image's top-left corner 300 x 300 = 11 %: no skip.
        assertNotSkipped(run(r(-300, -300, 300, 300) to 0.9f, skip), "mostly outside")
        // 700 x 700 before clipping; clipped 500 x 500 = 30.5 %: skip.
        assertSkipped(run(r(-200, -200, 500, 500) to 0.9f, skip), "clipped and still large")
    }

    @Test
    fun anImageWithoutTilesIsNeverReportedAsSkipped() {
        val engine = ScriptedEngine(listOf(listOf(r(0, 0, 600, 400) to 0.99f)))
        val out = TiledFaceDetector(engine, DetectionSettings(0.5f), largeFaceTileSkip = LargeFaceTileSkip(0.6f))
            .detect(FakeDetectionImage(640, 480))
        assertFalse(out.tilePassesSkipped)
        assertEquals(1, out.passes)
        assertEquals(1, engine.calls)
    }

    @Test
    fun theFirstTriggeringBoxIsEnoughAndOtherGlobalBoxesStayInTheMerge() {
        val skip = LargeFaceTileSkip(minScore = 0.6f)
        val engine =
            ScriptedEngine(
                listOf(
                    listOf(r(10, 10, 40, 40) to 0.7f, r(100, 50, 700, 600) to 0.9f, r(900, 100, 960, 160) to 0.55f),
                    listOf(SMALL to 0.9f),
                ),
            )
        val out = TiledFaceDetector(engine, DetectionSettings(0.5f), largeFaceTileSkip = skip)
            .detect(FakeDetectionImage(W, H))
        assertTrue(out.tilePassesSkipped)
        assertEquals(1, engine.calls)
        assertEquals(3, out.faces.size, "every global box is kept")
    }

    @Test
    fun thePassLimitStillAppliesBeforeAnyPass() {
        val engine = ScriptedEngine(listOf(listOf(r(0, 0, 2000, 2000) to 0.99f)))
        val tiler =
            TiledFaceDetector(
                engine,
                DetectionSettings(0.5f, maxPasses = 2),
                largeFaceTileSkip = LargeFaceTileSkip(0.6f),
            )
        assertFailsWith<FaceMaskException.ImageTooLarge> { tiler.detect(FakeDetectionImage(W, H)) }
        assertEquals(0, engine.calls, "refused before the global pass, as without the option")
    }

    private companion object {
        const val W = 1280
        const val H = 640
        val SMALL = RectF(1000f, 300f, 1040f, 340f)
    }
}
