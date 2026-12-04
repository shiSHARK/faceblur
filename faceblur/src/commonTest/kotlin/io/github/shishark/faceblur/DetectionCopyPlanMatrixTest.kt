// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.filemode.ImageFingerprint
import io.github.shishark.faceblur.image.IntArrayPixels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `toMaskPlan(masking)` of a detection after each internal copy ([Detection.withGainMap], [Detection.boundTo] and both
 * orders) gives exactly what the original gives: the same masks, binding and view, or the same refusal. Run over both
 * shapes, corner radius 0 and rounded, the default expansion and below it on either axis, and detections with and
 * without dropped covered and conditional parts. The expected outcome is computed from the rules, not from the
 * original.
 */
class DetectionCopyPlanMatrixTest {
    private val face = FaceBox.create(40f, 30f, 160f, 170f, 0.9f)
    private val inner = FaceBox.create(50f, 40f, 150f, 160f, 0.8f)
    private val print = ImageFingerprint.of(IntArrayPixels(300, 260, IntArray(300 * 260)))

    private class Scenario(
        val name: String,
        val parts: List<FacePart>,
        val omittedCovered: Int,
        val omittedConditional: Int,
    )

    private val scenarios = listOf(
        Scenario("nothing dropped, no part", emptyList(), 0, 0),
        Scenario("covered part kept", listOf(FacePart(0, inner, covered = true)), 0, 0),
        Scenario("conditional part kept", listOf(FacePart(0, inner, covered = true, conditional = true)), 0, 0),
        Scenario("covered part dropped", emptyList(), 1, 0),
        Scenario("conditional part dropped", emptyList(), 1, 1),
        Scenario("both kinds dropped", emptyList(), 3, 2),
        Scenario("drawn part kept, conditional dropped", listOf(FacePart(0, inner, covered = false)), 1, 1),
    )

    private fun detection(s: Scenario, hasGainMap: Boolean = false, view: Int? = 1) = Detection(
        300,
        260,
        listOf(face),
        Timings(null, null, 0.0, 1, 0.0, null, 0.0, null),
        hasGainMap,
        MaskingConfig(),
        emptyList(),
        s.parts,
        emptySet(),
        view = view,
        omittedCoveredParts = s.omittedCovered,
        omittedConditionalParts = s.omittedConditional,
        minExpandX = 1.2f,
        minExpandY = 1.2f,
    )

    private val shapes = MaskShape.entries
    private val radii = listOf(0f, 0.5f, 1f)

    /** Default 1.6 x 1.8, the profile minimum 1.2 x 1.2, below the default on one axis only, and above it. */
    private val expansions = listOf(1.6f to 1.8f, 1.2f to 1.2f, 1.2f to 1.8f, 1.6f to 1.2f, 3f to 3f)

    private fun maskings(): List<MaskingConfig> = buildList {
        for (shape in shapes) {
            for (r in radii) {
                for ((x, y) in expansions) add(MaskingConfig(MaskStyle.SOLID, shape, x, y, 0.1f, -0x1000000, r))
            }
        }
    }

    private fun below(m: MaskingConfig) = m.expandX < 1.6f || m.expandY < 1.8f

    private fun rounded(m: MaskingConfig) = m.shape == MaskShape.RECTANGLE && m.cornerRadius > 0f

    /** The copies under test, each starting from a detection with the given bound state. */
    private fun copies(d: Detection): Map<String, Detection> = mapOf(
        "original" to d,
        "withGainMap" to d.withGainMap(),
        "boundTo" to d.boundTo(print),
        "boundTo.withGainMap" to d.boundTo(print).withGainMap(),
        "withGainMap.boundTo" to d.withGainMap().boundTo(print),
    )

    @Test
    fun theExpectedOutcomeHoldsForTheOriginalAndEveryCopy() {
        var refusals = 0
        var plans = 0
        for (s in scenarios) {
            for (m in maskings()) {
                val effectiveBelow = below(m) // the profile minimum 1.2 is the lowest the validation allows
                val refused = if (effectiveBelow) s.omittedCovered > 0 else rounded(m) && s.omittedConditional > 0
                for ((copyName, d) in copies(detection(s))) {
                    val label = "${s.name} / $copyName / ${m.shape} r=${m.cornerRadius} ${m.expandX}x${m.expandY}"
                    if (refused) {
                        val e = assertFailsWith<FaceMaskException.InvalidConfiguration>(label) { d.toMaskPlan(m) }
                        assertEquals("masks", e.parameter, label)
                        refusals++
                    } else {
                        val drawnParts = s.parts.count { it.drawnWith(m) }
                        val plan = d.toMaskPlan(m)
                        assertEquals(1 + drawnParts, plan.masks.size, label)
                        assertEquals(Mask.fromFace(face, m), plan.masks.first(), label)
                        plans++
                    }
                }
            }
        }
        // The matrix reaches both outcomes (a refusal in every scenario with dropped parts, a plan in the others).
        assertTrue(refusals > 0 && plans > 0, "refusals $refusals, plans $plans")
    }

    @Test
    fun everyCopyGivesTheSamePlanOrTheSameRefusalAsTheOriginal() {
        for (s in scenarios) {
            val original = detection(s)
            for (m in maskings()) {
                val reference = runCatching { original.toMaskPlan(m) }
                for ((copyName, d) in copies(original)) {
                    val label = "${s.name} / $copyName / ${m.shape} r=${m.cornerRadius} ${m.expandX}x${m.expandY}"
                    val result = runCatching { d.toMaskPlan(m) }
                    if (reference.isSuccess) {
                        val plan = result.getOrThrow()
                        val expected = reference.getOrThrow()
                        assertEquals(expected.masks, plan.masks, label)
                        assertEquals(expected.width to expected.height, plan.width to plan.height, label)
                        assertEquals(expected.view, plan.view, "$label: view binding")
                        assertSame(d.fingerprint, plan.fingerprint, "$label: file binding follows the detection")
                    } else {
                        val e = assertFailsWith<FaceMaskException.InvalidConfiguration>(label) { result.getOrThrow() }
                        val r = reference.exceptionOrNull() as FaceMaskException.InvalidConfiguration
                        assertEquals(r.parameter, e.parameter, label)
                        assertEquals(r.message, e.message, label)
                    }
                }
            }
        }
    }

    @Test
    fun theViewAndFileBindingsSurviveEveryCopy() {
        val s = scenarios.first { it.name == "conditional part dropped" }
        val d = detection(s)
        assertNull(d.fingerprint)
        for ((name, copy) in copies(d)) {
            assertEquals(1, copy.view, "$name: the view stays")
            assertEquals(1, copy.toMaskPlan().view, "$name: the plan carries the view")
            val bound = name.contains("boundTo")
            assertEquals(bound, copy.fingerprint != null, "$name: bound only when boundTo was called")
            if (bound) assertSame(print, copy.toMaskPlan().fingerprint, name)
            assertEquals(name.contains("withGainMap"), copy.hasGainMap, name)
            // The binding is kept when the plan is edited and the dropped parts still refuse a rounded rectangle.
            assertEquals(
                copy.toMaskPlan().fingerprint,
                copy.toMaskPlan().withMasks(emptyList()).fingerprint,
                "$name: withMasks keeps the binding",
            )
            assertFailsWith<FaceMaskException.InvalidConfiguration>(name) {
                copy.toMaskPlan(MaskingConfig(shape = MaskShape.RECTANGLE, cornerRadius = 0.5f))
            }
        }
        // A detection without a view (file mode before the binding) keeps that too.
        val noView = detection(s, view = null).withGainMap().boundTo(print)
        assertNull(noView.view)
        assertNotNull(noView.fingerprint)
        assertNull(noView.toMaskPlan().view)
    }
}
