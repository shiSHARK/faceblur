// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.filemode.ImageFingerprint
import io.github.shishark.faceblur.image.IntArrayPixels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The internal copies of a [Detection] ([Detection.withGainMap] for the Android gain-map bitmap, [Detection.boundTo]
 * for file mode) carry every value: a copy that drops one (as the gain-map rebuild of 0.1.3 dropped the omitted
 * conditional parts) changes what [Detection.toMaskPlan] draws or refuses.
 */
class DetectionCopyTest {
    private val face = FaceBox.create(40f, 30f, 160f, 170f, 0.9f)

    private fun assertSameValues(expected: Detection, actual: Detection, hasGainMap: Boolean) {
        assertEquals(expected.width, actual.width, "width")
        assertEquals(expected.height, actual.height, "height")
        assertEquals(expected.faces, actual.faces, "faces")
        assertEquals(expected.timings, actual.timings, "timings")
        assertEquals(hasGainMap, actual.hasGainMap, "hasGainMap")
        assertEquals(expected.masking, actual.masking, "masking")
        assertEquals(expected.warnings, actual.warnings, "warnings")
        assertEquals(expected.parts, actual.parts, "parts")
        assertEquals(expected.covers, actual.covers, "covers")
        assertEquals(expected.outputWidth, actual.outputWidth, "outputWidth")
        assertEquals(expected.outputHeight, actual.outputHeight, "outputHeight")
        assertEquals(expected.view, actual.view, "view")
        assertEquals(expected.tilePassesSkipped, actual.tilePassesSkipped, "tilePassesSkipped")
        assertEquals(expected.omittedCoveredParts, actual.omittedCoveredParts, "omittedCoveredParts")
        assertEquals(expected.omittedConditionalParts, actual.omittedConditionalParts, "omittedConditionalParts")
        assertEquals(expected.minExpandX, actual.minExpandX, "minExpandX")
        assertEquals(expected.minExpandY, actual.minExpandY, "minExpandY")
    }

    @Test
    fun withGainMapKeepsEveryValueAndSetsOnlyTheGainMap() {
        val d = detectionWithEveryValue()
        val copy = d.withGainMap()
        assertSameValues(d, copy, hasGainMap = true)
        assertNull(copy.fingerprint, "no binding added")
        assertNotEquals(d, copy, "hasGainMap differs")
        assertEquals(copy, d.withGainMap(), "equal values")
        // Every other value equal: the copy equals a detection built with the gain map set.
        val built = Detection(
            300,
            260,
            listOf(face),
            d.timings,
            true,
            d.masking,
            d.warnings,
            d.parts,
            d.covers,
            outputWidth = 150,
            outputHeight = 130,
            view = 6,
            tilePassesSkipped = true,
            omittedCoveredParts = 3,
            omittedConditionalParts = 2,
            minExpandX = 1.3f,
            minExpandY = 1.4f,
        )
        assertEquals(built, copy)
        // A bound detection keeps its binding.
        val print = ImageFingerprint.of(IntArrayPixels(300, 260, IntArray(300 * 260)))
        val bound = d.boundTo(print).withGainMap()
        assertSameValues(d, bound, hasGainMap = true)
        assertSame(print, bound.fingerprint)
    }

    @Test
    fun boundToKeepsEveryValueAndAddsOnlyTheBinding() {
        val d = detectionWithEveryValue()
        val print = ImageFingerprint.of(IntArrayPixels(300, 260, IntArray(300 * 260)))
        val bound = d.boundTo(print)
        assertSameValues(d, bound, hasGainMap = false)
        assertSame(print, bound.fingerprint)
        assertEquals(d, bound, "the binding is not compared")
    }

    @Test
    fun theGainMapCopyStillRefusesTheRoundedPlanWithOmittedConditionalParts() {
        // The omitted conditional parts keep a rounded RECTANGLE plan fail closed on the copy as on the original.
        val d = Detection(
            300,
            260,
            listOf(face),
            Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
            false,
            MaskingConfig(),
            emptyList(),
            omittedCoveredParts = 1,
            omittedConditionalParts = 1,
            minExpandX = 1.2f,
            minExpandY = 1.2f,
        )
        val rounded = MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = 1f)
        for (detection in listOf(d, d.withGainMap())) {
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration> { detection.toMaskPlan(rounded) }
            assertEquals("masks", e.parameter)
            assertEquals(1, detection.toMaskPlan().masks.size, "the detection's own plan is unchanged")
        }
        assertTrue(d.withGainMap().hasGainMap)
        assertFalse(d.hasGainMap)
    }
}

/**
 * A detection with a value other than the default in every field, so that a copy that falls back to a default shows
 * (also read by the field-by-field reflection test on the JVM). [Detection.hasGainMap] is false and there is no
 * binding: those are the two values the copies set.
 */
internal fun detectionWithEveryValue(): Detection = Detection(
    300,
    260,
    listOf(FaceBox.create(40f, 30f, 160f, 170f, 0.9f)),
    Timings(1.0, 2.0, 3.0, 7, 4.0, 5.0, 6.0, 0.5),
    false,
    MaskingConfig(MaskStyle.SOLID, MaskShape.RECTANGLE, 2f, 2.5f, 0.2f, -0x1000000, 0.5f),
    listOf("SMALL_INPUT", "TILES_SKIPPED_LARGE_FACE"),
    listOf(FacePart(0, FaceBox.create(50f, 40f, 150f, 160f, 0.8f), covered = true, conditional = true)),
    setOf(0),
    outputWidth = 150,
    outputHeight = 130,
    view = 6,
    tilePassesSkipped = true,
    omittedCoveredParts = 3,
    omittedConditionalParts = 2,
    minExpandX = 1.3f,
    minExpandY = 1.4f,
)
