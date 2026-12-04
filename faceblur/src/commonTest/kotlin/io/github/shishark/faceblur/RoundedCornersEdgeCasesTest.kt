// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.MergeCandidate
import io.github.shishark.faceblur.detect.MergeResult
import io.github.shishark.faceblur.detect.Nms
import io.github.shishark.faceblur.detect.OutputCheckFailed
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.geometry.RectF
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.mask.MaskGeometry
import io.github.shishark.faceblur.mask.MaskPainter
import io.github.shishark.faceblur.mask.MaskSettings
import io.github.shishark.faceblur.mask.MaskStageLimits
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Edge cases of the rounded corners (0.1.3) that the other tests do not pin: negative zero, boxes the cap has to
 * give up on (degenerate and very thin), masks smaller than the stage's minimum radius, every style at the limit
 * values of [Mask.exact], and the conditional part masks at the real limit of 65,536 masks.
 */
class RoundedCornersEdgeCasesTest {
    private val rect = MaskShape.RECTANGLE
    private val fill = 0xFF10E020.toInt()

    private fun render(g: MaskGeometry, style: MaskStyle, w: Int, h: Int): IntArray {
        val img = IntArrayPixels(w, h, gradientPixels(w, h))
        MaskPainter.applyMasks(img, listOf(g), MaskSettings(style = style, color = fill))
        return img.data
    }

    // ---- Negative zero -------------------------------------------------------------------------------------------

    /**
     * -0f passes the range check (as in 0.1.3's Kotlin, builder and Swift range checks) and must act as 0: the same
     * masks and the same pixels as 0f for every style. (equals/hashCode tell -0f from 0f; that is cosmetic and not
     * asserted.)
     */
    @Test
    fun negativeZeroDrawsSquareCornersLikeZero() {
        val w = 160
        val h = 140
        for (style in MaskStyle.entries) {
            val zero = MaskingConfig(style, rect, 1.6f, 1.8f, 0.1f, fill, 0f)
            val negative = MaskingConfig(style, rect, 1.6f, 1.8f, 0.1f, fill, -0f)
            val built = MaskingConfig.Builder().style(style).shape(rect).expandX(1.6f).expandY(1.8f).feather(0.1f)
                .color(fill).cornerRadius(-0f).build()
            assertEquals(negative, built)
            val box = FaceBox.create(40f, 30f, 110f, 100f, 0.9f)
            val a = Mask.fromFace(box, zero)
            val b = Mask.fromFace(box, negative)
            assertTrue(b.cornerRadius == 0f, "numerically zero: ${b.cornerRadius}")
            assertEquals(a.toGeometry().copy(corner = 0f), b.toGeometry().copy(corner = 0f))
            assertContentEquals(render(a.toGeometry(), style, w, h), render(b.toGeometry(), style, w, h), "$style")
            // Mask.exact accepts -0f as well and draws the same pixels as the square mask.
            val exactZero = Mask.exact(rect, 70f, 60f, 30f, 20f)
            val exactNegative = Mask.exact(rect, 70f, 60f, 30f, 20f, -0f)
            assertContentEquals(
                render(exactZero.toGeometry(), style, w, h),
                render(exactNegative.toGeometry(), style, w, h),
                "exact $style",
            )
        }
    }

    // ---- Boxes the cap has to give up on --------------------------------------------------------------------------

    /**
     * Degenerate and very thin boxes with the largest corner radius: the cap leaves no room, so the mask is the same
     * as with corner radius 0 (same exception, or same geometry with corner 0), and every pixel centre of the box is
     * inside the opaque mask. Never a rounded corner that cuts into the box.
     */
    @Test
    fun thinAndDegenerateBoxesGetSquareOrCappedCornersNeverOnesThatCutTheBox() {
        val sizes = listOf(0f, 1e-6f, 1e-3f, 0.01f, 0.5f, 1f, 1.5f, 3f, 40f, 300f)
        var drawn = 0
        for (bw in sizes) {
            for (bh in sizes) {
                for (c in listOf(0.25f, 1f)) {
                    for ((ex, ey) in listOf(1.2f to 1.2f, 1.6f to 1.8f, 3f to 1.2f)) {
                        val l = 10.25f
                        val t = 20.5f
                        val flat = MaskingConfig(MaskStyle.SOLID, rect, ex, ey, 0.1f, fill, 0f)
                        val round = MaskingConfig(MaskStyle.SOLID, rect, ex, ey, 0.1f, fill, c)
                        val square = runCatching { Mask.manual(l, t, l + bw, t + bh, flat) }
                        val rounded = runCatching { Mask.manual(l, t, l + bw, t + bh, round) }
                        val label = "box $bw x $bh c $c expand $ex x $ey"
                        if (square.isFailure) {
                            assertEquals(
                                square.exceptionOrNull()!!::class,
                                rounded.exceptionOrNull()?.let {
                                    it::class
                                },
                                label,
                            )
                            continue
                        }
                        val m = rounded.getOrThrow()
                        val s = square.getOrThrow()
                        drawn++
                        assertEquals(s.toGeometry(), m.toGeometry().copy(corner = 0f), label)
                        assertTrue(m.cornerRadius <= c * min(m.radiusX, m.radiusY), label)
                        val g = m.toGeometry()
                        val right = l + bw
                        val bottom = t + bh
                        for (y in floor(t).toInt()..ceil(bottom).toInt()) {
                            for (x in floor(l).toInt()..ceil(right).toInt()) {
                                val px = x + 0.5f
                                val py = y + 0.5f
                                if (px >= l && px <= right && py >= t && py <= bottom) {
                                    assertTrue(g.containsPixel(x, y), "$label pixel ($x,$y), corner ${m.cornerRadius}")
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(drawn > 100, "masks built: $drawn")
    }

    // ---- Masks below the stage's minimum radius, and the limit values of Mask.exact -----------------------------

    /**
     * Mask.exact at the limit corner radius (= the shorter radius) and with radii under the stage's 1 px minimum:
     * the stage accepts it and every pixel centre inside the mask (as the overlay geometry sees it) is the fill, in
     * every style, opaque.
     */
    @Test
    fun exactMasksAtTheCornerLimitAndBelowTheMinimumRadiusAreOpaqueInsideForEveryStyle() {
        val w = 70
        val h = 60
        val cases = listOf(
            listOf(30.5f, 25.5f, 12f, 8f, 8f), // corner = shorter radius (stadium)
            listOf(30.5f, 25.5f, 8f, 8f, 8f), // square mask with the largest corner: a disc
            listOf(30.5f, 25.5f, 0.4f, 0.4f, 0.4f), // below the 1 px minimum radius
            listOf(30.5f, 25.5f, 0.4f, 12f, 0.4f),
            listOf(0.5f, 0.5f, 5f, 5f, 5f), // at the image corner, partly outside
            listOf(69.5f, 59.5f, 20f, 3f, 3f),
        )
        for (style in MaskStyle.entries) {
            for (case in cases) {
                val m = Mask.exact(rect, case[0], case[1], case[2], case[3], case[4])
                assertEquals(case[4], m.cornerRadius)
                val g = m.toGeometry()
                val out = render(g, style, w, h)
                var inside = 0
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        if (g.containsPixel(x, y)) {
                            inside++
                            val argb = out[y * w + x]
                            assertEquals(0xFF, argb ushr 24, "$style $case ($x,$y) not opaque")
                            if (style == MaskStyle.SOLID) assertEquals(fill, argb, "$style $case ($x,$y)")
                        }
                    }
                }
                assertTrue(inside > 0, "$style $case: at least one pixel inside")
            }
        }
    }

    // ---- Conditional part masks and the real limit -----------------------------------------------------------------

    /**
     * Faces in a grid ([cells] of them, 400 px apart), each a whole face (score 0.6) plus a covered part (score 0.9)
     * that sticks out of the face's default-size ellipse: a conditional part. Each pair merges into one face with one
     * conditional part.
     */
    private fun faceAndConditionalPartPairs(cells: Int): List<MergeCandidate> {
        val side = 182
        val out = ArrayList<MergeCandidate>(cells * 2)
        for (i in 0 until cells) {
            val ox = (i % side) * 400f
            val oy = (i / side) * 400f
            out += MergeCandidate(DetectedFace(RectF(ox + 100f, oy + 100f, ox + 180f, oy + 230f), 0.9f), true)
            out += MergeCandidate(DetectedFace(RectF(ox + 100f, oy + 100f, ox + 250f, oy + 250f), 0.6f), false)
        }
        return out
    }

    private fun detection(m: MergeResult) = Detection(
        80_000,
        80_000,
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

    /**
     * At the real limit of 65,536 masks: 32,768 faces + 32,768 conditional parts are exactly the limit for an instance
     * that draws them (rounded corners), one more face makes the merge fail with TOO_MANY_MASKS before any object
     * exists; an instance that does not draw them (corner radius 0) is unaffected and a rounded plan on its result is
     * refused with the count.
     */
    @Test
    fun conditionalPartsCountAgainstTheRealLimitOf65536Masks() {
        val limit = MaskStageLimits.MAX_MASKS_PER_IMAGE
        assertEquals(65_536, limit)
        val half = limit / 2
        val atLimit = Nms.mergeCandidates(faceAndConditionalPartPairs(half), 0.4f, 0.7f, drawConditionalParts = true)
        assertEquals(half, atLimit.faces.size)
        assertEquals(half, atLimit.allParts.size)
        assertTrue(atLimit.allParts.all { it.conditional })
        assertEquals(0, atLimit.omittedConditionalParts)
        val d = detection(atLimit)
        assertEquals(limit, d.toMaskPlan(MaskingConfig(shape = rect, cornerRadius = 0.5f)).masks.size)
        assertEquals(half, d.toMaskPlan().masks.size, "square corners at the default: faces only, as in 0.1.2")
        val over = assertFailsWith<OutputCheckFailed> {
            Nms.mergeCandidates(faceAndConditionalPartPairs(half + 1), 0.4f, 0.7f, drawConditionalParts = true)
        }
        assertEquals(listOf("TOO_MANY_MASKS"), over.findings)
        assertEquals(limit + 2L, over.maskCount)
        assertEquals(limit, over.maskLimit)
        // Without drawing them: one face more is fine (32,769 masks), the parts are not kept.
        val plain = Nms.mergeCandidates(faceAndConditionalPartPairs(half + 1), 0.4f, 0.7f)
        assertEquals(half + 1, plain.faces.size)
        assertEquals(emptyList(), plain.allParts)
        assertEquals(half + 1, plain.omittedCoveredParts)
        assertEquals(half + 1, plain.omittedConditionalParts)
        val e = assertFailsWith<FaceMaskException.InvalidConfiguration> {
            detection(plain).toMaskPlan(MaskingConfig(shape = rect, cornerRadius = 0.5f))
        }
        assertEquals("masks", e.parameter)
        assertTrue(e.message!!.endsWith("; the plan has 65,538 masks"), "${e.message}")
        assertEquals(half + 1, detection(plain).toMaskPlan().masks.size)
    }
}
