// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.mask.MaskGeometry
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.nextDown
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Large boxes and the cap's safety margin (review finding LOW-2 of the rounded-corners change).
 *
 * The cap of the corner radius (dx + dy + sqrt(2 dx dy), less a margin of 0.05 px plus 1e-4 of the larger radius) is
 * exact in real numbers; the margin is what keeps the float evaluation of the mask from putting a box corner one ulp
 * outside the opaque mask. The failure only shows on boxes of thousands of pixels, with a pixel centre exactly on the
 * box edge (half-pixel edges), at the smallest expansion, so the small-box tests of [RoundedCornersTest] cannot pin
 * the margin. This test is deterministic (fixed seed, no timing) and checks, for boxes up to tens of thousands of
 * pixels at coordinates up to about 65,000, expansions from 1.2 and corner radii 0.25, 0.5 and 1, that the four box
 * corners and the pixel centres of the box next to each corner lie inside the opaque mask ([MaskGeometry.containsPixel]).
 * Setting the margin to 0 makes it fail (mutation run recorded in the QA log of the change).
 */
class RoundedCornersLargeBoxTest {
    private val rect = MaskShape.RECTANGLE
    private val corners = floatArrayOf(0.25f, 0.5f, 1f)

    /** Box edge on a half pixel (the pixel centre lies exactly on the edge) or at a free float position. */
    private fun edge(random: Random, base: Float, halfPixel: Boolean): Float =
        if (halfPixel) floor(base) + 0.5f else base + random.nextFloat()

    /**
     * The first problem found for [g] and the box ([l], [t], [r], [b]) (null when none): a box corner or a pixel
     * centre of the box within 3 px of a corner that is not inside the opaque mask. [counter] counts the checks.
     */
    private fun firstOutside(g: MaskGeometry, l: Float, t: Float, r: Float, b: Float, counter: LongArray): String? {
        for ((x, y) in listOf(l to t, r to t, l to b, r to b)) {
            counter[0]++
            val n = g.normalizedRadius(x, y)
            if (!(n <= 1f)) return "box corner ($x, $y) of ($l, $t, $r, $b) outside, n $n, corner ${g.corner}"
        }
        val x0 = ceil(l - 0.5f).toInt()
        val x1 = floor(r - 0.5f).toInt()
        val y0 = ceil(t - 0.5f).toInt()
        val y1 = floor(b - 0.5f).toInt()
        if (x1 < x0 || y1 < y0) return null
        for (y in (y0..min(y1, y0 + 3)) + (max(y0, y1 - 3)..y1)) {
            for (x in (x0..min(x1, x0 + 3)) + (max(x0, x1 - 3)..x1)) {
                val px = x + 0.5f
                val py = y + 0.5f
                if (!(px >= l && px <= r && py >= t && py <= b)) continue
                counter[0]++
                if (!g.containsPixel(x, y)) return "pixel ($x, $y) of box ($l, $t, $r, $b) outside, corner ${g.corner}"
            }
        }
        return null
    }

    /**
     * The geometry the library would build with the cap's safety margin set to 0: the corner radius capped at the
     * exact real-number bound dx + dy + sqrt(2 dx dy), rounded down to a float (negative control of the sweep).
     */
    private fun withoutTheMargin(g: MaskGeometry, l: Float, t: Float, r: Float, b: Float, c: Float): MaskGeometry {
        val dx = min(l.toDouble() - (g.cx.toDouble() - g.rx), (g.cx.toDouble() + g.rx) - r.toDouble())
        val dy = min(t.toDouble() - (g.cy.toDouble() - g.ry), (g.cy.toDouble() + g.ry) - b.toDouble())
        if (!(dx > 0.0 && dy > 0.0)) return g.copy(corner = 0f)
        val bound = dx + dy + sqrt(2.0 * dx * dy)
        var cap = bound.toFloat()
        if (cap.toDouble() > bound) cap = cap.nextDown()
        return g.copy(corner = min(cap, c * min(g.rx, g.ry)))
    }

    /**
     * A deterministic sweep: sizes from 2 px to 30,000 px, aspect ratios 0.01 to 100, positions up to about 65,000,
     * expansions of exactly 1.2 (the cap binds hardest), 1.2 plus a hair, and up to 3, half-pixel edges (pixel
     * centres exactly on the box edges) in the others. Every second case is aimed at the cap margin: a box of 1,000 to
     * 28,000 px near the origin with a free position and a vertical expansion of 1.2, where the float evaluation
     * without the margin is most likely to put a corner one ulp outside (the negative control counts them).
     */
    @Test
    fun largeBoxesStayInsideTheOpaqueRoundedMaskWithTheCapMargin() {
        val random = Random(20261204)
        val counter = LongArray(1)
        val problems = ArrayList<String>()
        var unsafeWithoutMargin = 0
        var capped = 0
        val cases = 300_000
        repeat(cases) { i ->
            val aimed = i % 2 == 1
            val width = if (aimed) {
                1_000f + random.nextFloat() * 27_000f
            } else {
                when ((i / 2) % 6) {
                    0 -> 2f + random.nextFloat() * 40f
                    1 -> 40f + random.nextFloat() * 400f
                    2 -> 400f + random.nextFloat() * 2_000f
                    3 -> 2_000f + random.nextFloat() * 8_000f
                    4 -> 8_000f + random.nextFloat() * 16_000f
                    else -> 16_000f + random.nextFloat() * 14_000f
                }
            }
            val aspect = if (aimed) {
                0.3f + random.nextFloat() * 3f
            } else {
                when (i % 7) {
                    0 -> 0.01f + random.nextFloat() * 0.1f
                    1 -> 10f + random.nextFloat() * 90f
                    else -> 0.3f + random.nextFloat() * 3f
                }
            }
            val height = min(width * aspect, 30_000f)
            val far = !aimed && i % 4 == 0 // positions near 65,000 (float spacing 1/256 there), else near the origin
            val left0 = if (far) 65_000f - width - random.nextFloat() * 100f else random.nextFloat() * 1_000f
            val top0 = if (far) 65_000f - height - random.nextFloat() * 100f else random.nextFloat() * 1_000f
            val half = !aimed
            val l = edge(random, left0, half)
            val t = edge(random, top0, half)
            val r = if (half) floor(left0 + width) + 0.5f else l + width
            val b = if (half) floor(top0 + height) + 0.5f else t + height
            if (!(r > l && b > t)) return@repeat
            val ex = when (i % 3) {
                0 -> 1.2f
                1 -> 1.2f + random.nextFloat() * 0.05f
                else -> 1.2f + random.nextFloat() * 1.8f
            }
            val ey = if (aimed) {
                1.2f
            } else {
                when (i % 11) {
                    0 -> 1.2f
                    1 -> 3f
                    else -> 1.2f + random.nextFloat() * 1.8f
                }
            }
            val c = corners[i % corners.size]
            val masking = MaskingConfig(MaskStyle.SOLID, rect, ex, ey, 0.1f, -0x1000000, c)
            val mask = try {
                Mask.manual(l, t, r, b, masking)
            } catch (e: FaceMaskException) {
                return@repeat // a box the library refuses (not a mask that could miss a pixel)
            }
            assertTrue(mask.cornerRadius <= c * min(mask.radiusX, mask.radiusY), "case $i: above the wanted radius")
            if (mask.cornerRadius < c * min(mask.radiusX, mask.radiusY)) capped++
            val g = mask.toGeometry()
            firstOutside(g, l, t, r, b, counter)?.let { problems += "case $i: $it" }
            // Negative control: with the margin at 0 the same sweep finds boxes that stick out.
            if (firstOutside(withoutTheMargin(g, l, t, r, b, c), l, t, r, b, LongArray(1)) !=
                null
            ) {
                unsafeWithoutMargin++
            }
        }
        assertEquals(emptyList(), problems.take(5), "boxes outside the opaque mask: ${problems.size}")
        assertTrue(unsafeWithoutMargin >= 30, "the sweep must be able to see a missing margin ($unsafeWithoutMargin)")
        val checked = counter[0]
        assertTrue(checked > 1_000_000, "checks: $checked")
        assertTrue(capped > 10_000, "the cap binds in many cases ($capped)")
    }

    /**
     * The same property through the face path ([Mask.fromFace], which goes through the detection geometry, not the
     * manual one), on a smaller sweep at the smallest expansion and every corner radius.
     */
    @Test
    fun largeFaceBoxesAtTheSmallestExpansionStayInside() {
        val random = Random(2417)
        var checked = 0L
        repeat(20_000) { i ->
            val width = 2_000f + random.nextFloat() * 28_000f
            val height = 2_000f + random.nextFloat() * 28_000f
            val left = floor(random.nextFloat() * 30_000f) + 0.5f
            val top = floor(random.nextFloat() * 30_000f) + 0.5f
            val right = floor(left + width) + 0.5f
            val bottom = floor(top + height) + 0.5f
            val c = corners[i % corners.size]
            val masking = MaskingConfig(MaskStyle.SOLID, rect, 1.2f, 1.2f, 0.1f, -0x1000000, c)
            val face = Mask.fromFace(FaceBox.create(left, top, right, bottom, 1f), masking)
            val manual = Mask.manual(left, top, right, bottom, masking)
            assertEquals(manual.toGeometry(), face.toGeometry(), "face and manual masks agree, case $i")
            val g = face.toGeometry()
            for ((x, y) in listOf(left to top, right to top, left to bottom, right to bottom)) {
                checked++
                assertTrue(g.normalizedRadius(x, y) <= 1f, "case $i: corner ($x, $y) of ($left, $top, $right, $bottom)")
            }
        }
        assertTrue(checked == 80_000L)
    }
}
