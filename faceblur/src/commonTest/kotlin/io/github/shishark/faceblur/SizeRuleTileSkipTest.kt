// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.internal.runtime.FaceBlurRuntime
import io.github.shishark.faceblur.internal.runtime.PlatformDefaults
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The opt-in tile skip together with score thresholds by face size (0.1.3): a box that only a size rule admits (its
 * score is below the profile's `scoreThreshold`) never triggers the skip, however large it is, because the trigger
 * score `minScore` is at least `scoreThreshold`. Control: the same box with a score of at least `minScore` does.
 */
class SizeRuleTileSkipTest {
    private val opened = ArrayList<FaceMasker>()

    @BeforeTest
    fun setUp() {
        FaceBlurRuntime.overrideDefaults(PlatformDefaults.NONE)
    }

    @AfterTest
    fun tearDown() {
        for (m in opened) m.close()
        FaceBlurRuntime.overrideDefaults(null)
    }

    /** Threshold 0.5; boxes up to the whole model input (640 px) are kept from 0.3. */
    private val profile = DetectorProfile(
        DetectionFormat.YuNetLayout(),
        640,
        640,
        0.5f,
        ANY_SHA256,
        1.6f,
        1.8f,
        listOf(ScoreSizeRule(maxFaceSide = 640, scoreThreshold = 0.3f)),
    )

    /** The lowest trigger score allowed (the profile's threshold) and the smallest trigger area. */
    private val skip = FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(minScore = 0.5f, minFaceArea = 0.25f))

    private fun detect(score: Float): Detection {
        // A 600 px box in the 640 px model input: about 1,200 px in the 1280 x 960 image, so its box clipped to the
        // image covers most of the image area, far above minFaceArea.
        val m = FaceMasker.forTest(testYuNetModel(profile), skip, RunnerRuntime(LargeFaceRunner(600f, score)))
        opened += m
        return m.detect(IntArrayPixels(W, H, gradientPixels(W, H)))
    }

    @Test
    fun aHugeBoxAdmittedOnlyByASizeRuleNeverSkipsTheTiles() {
        for (score in listOf(0.4f, 0.31f, 0.49f)) {
            val d = detect(score)
            assertTrue(d.faces.isNotEmpty(), "$score: the box is kept by the rule")
            for (f in d.faces) {
                assertTrue(f.score < profile.scoreThreshold, "$score: below the profile's threshold")
                assertTrue(profile.admittedBySizeRule(f.score), "$score: admitted only by the rule")
            }
            val largest = d.faces.maxOf {
                (minOf(it.right, W.toFloat()) - maxOf(it.left, 0f)) *
                    (minOf(it.bottom, H.toFloat()) - maxOf(it.top, 0f))
            }
            assertTrue(largest >= 0.8f * W * H, "$score: huge ($largest)")
            assertFalse(d.tilePassesSkipped, "$score: no skip")
            assertEquals(TILED, d.timings.passes, "$score: every tile ran")
            assertFalse("TILES_SKIPPED_LARGE_FACE" in d.warnings, "$score: no warning")
        }
    }

    @Test
    fun theSameBoxAtTheTriggerScoreSkipsTheTiles() {
        for (score in listOf(0.5f, 0.9f)) {
            val d = detect(score)
            assertTrue(d.faces.isNotEmpty(), "$score")
            assertFalse(profile.admittedBySizeRule(d.faces.maxOf { it.score }), "$score: at or above the threshold")
            assertTrue(d.tilePassesSkipped, "$score: skipped")
            assertEquals(1, d.timings.passes, "$score: the whole-photo pass only")
            assertEquals(listOf("TILES_SKIPPED_LARGE_FACE"), d.warnings, "$score: the warning")
        }
    }

    private companion object {
        const val W = 1280
        const val H = 960

        /** The whole-photo pass and 6 tiles of a 1280 x 960 image at a 640 px model input. */
        const val TILED = 7
    }
}
