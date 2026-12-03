// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.android

import android.graphics.Bitmap
import android.graphics.Gainmap
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.LargeFaceRunner
import io.github.shishark.faceblur.LargeFaceTileSkip
import io.github.shishark.faceblur.detect
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.mask.ReservedBytes
import io.github.shishark.faceblur.maskInPlace
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The opt-in tile skip on a large face through the Android `Bitmap` forms (0.1.3): the results that the binding
 * rebuilds for a bitmap with an HDR gain map (`detect`, `maskInPlace`) keep `tilePassesSkipped` and the warning.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class AndroidTileSkipTest {
    private fun withGainMap(b: Bitmap): Bitmap = b.apply {
        gainmap = Gainmap(Bitmap.createBitmap(16, 12, Bitmap.Config.ALPHA_8))
        assertTrue(hasGainmap(), "precondition: the bitmap carries a gain map")
    }

    @Test
    fun theBitmapFormsWithAGainMapReportTheSkip() {
        val config = FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(0.6f))
        FaceMasker.forTest(testYuNetModel(), config, RunnerRuntime(LargeFaceRunner())).use { masker ->
            val found = masker.detect(withGainMap(TestImages.picture(1280, 960)))
            assertTrue(found.hasGainMap, "the rebuilt detection")
            assertTrue(found.tilePassesSkipped)
            assertEquals(1, found.timings.passes)
            assertEquals(listOf("TILES_SKIPPED_LARGE_FACE"), found.warnings)

            val bitmap = withGainMap(TestImages.picture(1280, 960))
            val masked = masker.maskInPlace(bitmap)
            assertTrue(masked.gainMapRemoved, "the rebuilt result")
            assertFalse(bitmap.hasGainmap())
            assertTrue(masked.tilePassesSkipped)
            assertEquals(1, masked.timings.passes)
            assertEquals(listOf("TILES_SKIPPED_LARGE_FACE"), masked.warnings)
        }
        FaceMasker.forTest(testYuNetModel(), FaceMaskerConfig(), RunnerRuntime(LargeFaceRunner())).use { off ->
            val found = off.detect(withGainMap(TestImages.picture(1280, 960)))
            assertFalse(found.tilePassesSkipped)
            assertEquals(7, found.timings.passes)
            assertTrue(found.warnings.isEmpty())
        }
        assertEquals(0L, ReservedBytes.current(), "no working area stays reserved")
    }
}
