// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.detect

import io.github.shishark.faceblur.FakeDetectionImage
import io.github.shishark.faceblur.LargeFaceTileSkip
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.geometry.RectF
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * More edge cases of the opt-in tile skip at the tiler (0.1.3, QA): the trigger reads the whole-photo pass only; the
 * area bound 1.0; a second engine is never asked for when the tile passes are skipped.
 */
class LargeFaceTileSkipEdgeTest {
    /** Pass number k (0 = the global pass) reports the listed image-space boxes; counts its calls. */
    private class Scripted(private val passes: List<List<Pair<RectF, Float>>>) : FaceDetectorEngine {
        override val inputWidth = 640
        override val inputHeight = 640
        var calls = 0

        override fun detect(image: DetectionImage, minScore: Float, checkCancelled: () -> Unit): List<DetectedFace> {
            val crop = image as FakeDetectionImage
            val sx = crop.width / crop.srcW
            val sy = crop.height / crop.srcH
            return passes.getOrElse(calls++) { emptyList() }.filter { it.second >= minScore }.map { (r, s) ->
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

    private fun detect(passes: List<List<Pair<RectF, Float>>>, skip: LargeFaceTileSkip?): Pair<DetectionOutcome, Int> {
        val engine = Scripted(passes)
        val out = TiledFaceDetector(engine, DetectionSettings(0.5f), largeFaceTileSkip = skip)
            .detect(FakeDetectionImage(W, H))
        assertEquals(out.passes, engine.calls, "every reported pass ran, no other")
        return out to engine.calls
    }

    @Test
    fun aLargeHighScoreFaceFoundOnlyInATilePassNeverSkipsAnything() {
        // The box is 500 x 510 = 31 % of the image with score 0.99, but the whole-photo pass did not find it: the tile
        // passes run (the trigger reads the whole-photo pass only) and the result says so.
        val tileOnly = listOf(emptyList(), listOf(r(100, 50, 600, 560) to 0.99f))
        val (out, calls) = detect(tileOnly, LargeFaceTileSkip(minScore = 0.6f))
        assertFalse(out.tilePassesSkipped)
        assertEquals(4, out.passes)
        assertEquals(4, calls)
        assertEquals(1, out.faces.size, "the tile-only face is kept")
    }

    @Test
    fun theAreaBoundOneNeedsTheWholeImage() {
        val skip = LargeFaceTileSkip(minScore = 0.6f, minFaceArea = 1.0f)
        val (full, _) = detect(listOf(listOf(r(0, 0, W, H) to 0.9f)), skip)
        assertTrue(full.tilePassesSkipped, "a box that covers the whole image")
        assertEquals(1, full.passes)
        // One pixel column less: (W - 1) x H is below 100 %.
        val (almost, _) = detect(listOf(listOf(r(0, 0, W - 1, H) to 0.9f)), skip)
        assertFalse(almost.tilePassesSkipped, "one column short")
        assertEquals(4, almost.passes)
        // A box larger than the image is clipped to the image: still exactly 100 %.
        val (over, _) = detect(listOf(listOf(r(-50, -50, W + 50, H + 50) to 0.9f)), skip)
        assertTrue(over.tilePassesSkipped, "clipped to the whole image")
    }

    @Test
    fun aSecondEngineIsNeitherAskedForNorUsedWhenTheTilePassesAreSkipped() {
        val large = listOf(listOf(r(100, 50, 700, 600) to 0.9f))
        for ((skip, expectSkipped) in listOf(LargeFaceTileSkip(0.6f) to true, null to false)) {
            val lead = Scripted(large)
            val second = Scripted(emptyList())
            var asked = 0
            val out = TiledFaceDetector(
                lead,
                DetectionSettings(0.5f),
                secondEngine = {
                    asked++
                    second
                },
                largeFaceTileSkip = skip,
            ).detect(FakeDetectionImage(W, H))
            assertEquals(expectSkipped, out.tilePassesSkipped)
            if (expectSkipped) {
                assertEquals(0, asked, "no second engine for a skipped call")
                assertEquals(0, second.calls)
                assertEquals(1, lead.calls)
            } else {
                assertEquals(1, asked)
                assertEquals(4, lead.calls + second.calls, "control: the tile passes ran on the two engines")
                assertTrue(second.calls > 0)
            }
        }
    }

    private companion object {
        const val W = 1280
        const val H = 640
    }
}
