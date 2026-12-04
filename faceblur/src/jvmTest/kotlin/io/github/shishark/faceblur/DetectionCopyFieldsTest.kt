// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.filemode.ImageFingerprint
import io.github.shishark.faceblur.image.IntArrayPixels
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Field by field over every stored field of [Detection], found by reflection, so a field added later is checked
 * without editing this test: the internal copies ([Detection.withGainMap], [Detection.boundTo]) change exactly the one
 * field they set and carry every other one.
 */
class DetectionCopyFieldsTest {
    private val fields: List<Field> = Detection::class.java.declaredFields
        .filter { !Modifier.isStatic(it.modifiers) }
        .onEach { it.isAccessible = true }

    private fun differing(a: Detection, b: Detection): Set<String> =
        fields.filter { it.get(a) != it.get(b) }.map { it.name }.toSet()

    @Test
    fun everyFieldOfTheSampleDiffersFromTheDefaults() {
        // Otherwise a copy that fell back to a default would not show. A new field needs a non-default value in
        // detectionWithEveryValue().
        val plain = Detection(
            1,
            1,
            emptyList(),
            Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
            false,
            MaskingConfig(),
            emptyList(),
            minExpandX = 1f,
            minExpandY = 1f,
        )
        val names = fields.map { it.name }.toSet()
        assertTrue("omittedConditionalParts" in names && "view" in names, "the fields are found: $names")
        assertEquals(names - setOf("hasGainMap", "fingerprint"), differing(plain, detectionWithEveryValue()))
    }

    @Test
    fun withGainMapChangesOnlyTheGainMapFlag() {
        val d = detectionWithEveryValue()
        assertEquals(setOf("hasGainMap"), differing(d, d.withGainMap()))
        val print = ImageFingerprint.of(IntArrayPixels(300, 260, IntArray(300 * 260)))
        assertEquals(setOf("hasGainMap"), differing(d.boundTo(print), d.boundTo(print).withGainMap()))
    }

    @Test
    fun boundToChangesOnlyTheBinding() {
        val d = detectionWithEveryValue()
        val bound = d.boundTo(ImageFingerprint.of(IntArrayPixels(300, 260, IntArray(300 * 260))))
        assertEquals(setOf("fingerprint"), differing(d, bound))
        assertNotEquals(null, bound.fingerprint)
    }
}
