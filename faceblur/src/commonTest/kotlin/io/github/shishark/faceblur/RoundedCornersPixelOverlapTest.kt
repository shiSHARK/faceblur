// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.mask.MaskGeometry
import io.github.shishark.faceblur.mask.MaskPainter
import io.github.shishark.faceblur.mask.MaskSettings
import io.github.shishark.faceblur.mask.floatAtOrBelow
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The corner cap and the pixels that a box only partly covers (0.1.3 regression finding F-2).
 *
 * A pixel [x, x + 1] × [y, y + 1] that overlaps the face box with positive area must be exactly as opaque with rounded
 * corners as with square corners: fully opaque whenever the mask has rounded corners, whatever the expansion (1.2 to
 * 3), the corner radius, the feather and the sub-pixel position of the box. Before the fix the cap kept only the box
 * itself (every pixel centre inside the box) in the opaque core, so a pixel whose centre lay just outside a box corner
 * could fall into the soft edge. The masks are rendered by the real mask stage on transparent images (alpha 0), so the
 * output alpha is the mask's opacity; a window around each box corner keeps large boxes cheap.
 */
class RoundedCornersPixelOverlapTest {
    private val rect = MaskShape.RECTANGLE
    private val fill = 0xFF10E020.toInt()
    private val expansions = floatArrayOf(1.2f, 1.6f, 3f)
    private val corners = floatArrayOf(0.25f, 1f)
    private val feathers = floatArrayOf(0f, 0.1f, 0.5f)

    /** Side of the rendered window; the box corner under test lies near its centre. */
    private val window = 48

    /** The output alpha of every pixel when [g] is drawn SOLID with [feather] on a transparent [window]² image. */
    private fun alphas(g: MaskGeometry, feather: Float): IntArray {
        val img = IntArrayPixels(window, window, IntArray(window * window))
        MaskPainter.applyMasks(img, listOf(g), MaskSettings(style = MaskStyle.SOLID, feather = feather, color = fill))
        return IntArray(img.data.size) { img.data[it] ushr 24 }
    }

    /** The pixel columns (or rows) 0 until [window] whose span [x, x + 1] overlaps [lo, hi] with positive area. */
    private fun overlapping(lo: Float, hi: Float): IntRange {
        val first = max(0, floor(lo).toInt())
        val last = min(window - 1, ceil(hi).toInt() - 1)
        return first..last
    }

    /** One box with sub-pixel edges and the corner of it (0..3: left/right × top/bottom) placed inside the window. */
    private class Box(val l: Float, val t: Float, val r: Float, val b: Float)

    private fun place(random: Random, w: Float, h: Float, corner: Int): Box {
        val x = window / 2 + random.nextFloat()
        val y = window / 2 + random.nextFloat()
        val left = corner % 2 == 0
        val top = corner / 2 == 0
        val l = if (left) x else x - w
        val r = if (left) x + w else x
        val t = if (top) y else y - h
        val b = if (top) y + h else y
        return Box(l, t, r, b)
    }

    private fun size(random: Random, i: Int): Float = when (i % 4) {
        0 -> 1f + random.nextFloat() * 11f
        1 -> 12f + random.nextFloat() * 48f
        2 -> 60f + random.nextFloat() * 340f
        else -> 400f + random.nextFloat() * 19_600f
    }

    private fun aspect(random: Random, i: Int): Float = when (i % 5) {
        0 -> 0.1f + random.nextFloat() * 0.2f
        1 -> 3f + random.nextFloat() * 7f
        else -> 0.5f + random.nextFloat() * 1.5f
    }

    /** The mask of [box] through the detected-face path or the manual path (both go through the same cap). */
    private fun mask(box: Box, masking: MaskingConfig, detected: Boolean): Mask = if (detected) {
        Mask.fromFace(FaceBox.create(box.l, box.t, box.r, box.b, 1f), masking)
    } else {
        Mask.manual(box.l, box.t, box.r, box.b, masking)
    }

    @Test
    fun everyPixelThatOverlapsTheBoxIsAsOpaqueAsWithSquareCornersAndFullyOpaqueWhenRounded() {
        var checked = 0L
        var roundedMasks = 0
        var cappedMasks = 0
        var softPixelsSquare = 0L
        for (seed in listOf(3, 17, 29, 43)) {
            val random = Random(seed)
            repeat(400) { i ->
                val w = size(random, i)
                val h = min(w * aspect(random, i), 30_000f)
                val ex = expansions[random.nextInt(expansions.size)]
                val ey = expansions[random.nextInt(expansions.size)]
                val c = corners[i % corners.size]
                val feather = feathers[(i / 2) % feathers.size]
                val detected = i % 3 != 0
                for (corner in 0 until 4) {
                    val box = place(random, w, h, corner)
                    if (!(box.r > box.l && box.b > box.t)) continue
                    val square = mask(box, MaskingConfig(MaskStyle.SOLID, rect, ex, ey, feather, fill, 0f), detected)
                    val rounded = mask(box, MaskingConfig(MaskStyle.SOLID, rect, ex, ey, feather, fill, c), detected)
                    val label = "seed $seed case $i corner $corner box (${box.l}, ${box.t}, ${box.r}, ${box.b}) " +
                        "expand $ex x $ey c $c feather $feather corner ${rounded.cornerRadius}"
                    assertEquals(square.toGeometry(), rounded.toGeometry().copy(corner = 0f), label)
                    assertTrue(rounded.cornerRadius <= c * min(rounded.radiusX, rounded.radiusY), label)
                    if (rounded.cornerRadius > 0f) {
                        roundedMasks++
                        if (rounded.cornerRadius < c * min(rounded.radiusX, rounded.radiusY)) cappedMasks++
                    }
                    val a = alphas(square.toGeometry(), feather)
                    val g = rounded.toGeometry()
                    val o = alphas(g, feather)
                    for (y in overlapping(box.t, box.b)) {
                        for (x in overlapping(box.l, box.r)) {
                            checked++
                            val k = y * window + x
                            if (a[k] != 0xFF) softPixelsSquare++
                            assertEquals(a[k], o[k], "$label pixel ($x, $y): not as opaque as with square corners")
                            if (rounded.cornerRadius > 0f) {
                                assertEquals(0xFF, o[k], "$label pixel ($x, $y): not fully opaque")
                                assertTrue(g.containsPixel(x, y), "$label pixel ($x, $y): centre not in the core")
                            }
                        }
                    }
                }
            }
        }
        assertTrue(checked > 200_000, "pixels checked: $checked")
        assertTrue(roundedMasks > 3_000, "masks with rounded corners: $roundedMasks")
        assertTrue(cappedMasks > 500, "masks whose corner the cap reduced: $cappedMasks")
        // Tiny boxes at the smallest expansion: even square corners leave the outer partial pixels in the soft edge;
        // those masks get square corners (counted here so that the sweep is seen to reach them).
        assertTrue(softPixelsSquare > 0, "partial pixels outside a square mask: $softPixelsSquare")
    }

    /**
     * The cap of the box alone (before the fix: the box's own margins less 0.05 px plus 1e-4 of the larger radius,
     * without the half pixel) on the same kind of boxes: some pixels that overlap a box corner are not fully opaque.
     * This is the negative control of the sweep above.
     */
    @Test
    fun theCapOfTheBoxAloneLeavesPartialPixelsOutsideTheCore() {
        var notOpaque = 0
        var rendered = 0
        for (seed in listOf(3, 17)) {
            val random = Random(seed)
            repeat(300) { i ->
                val w = 30f + random.nextFloat() * 300f
                val h = w * (0.8f + random.nextFloat() * 0.6f)
                for (corner in 0 until 4) {
                    val box = place(random, w, h, corner)
                    val masking = MaskingConfig(MaskStyle.SOLID, rect, 1.2f, 1.2f, 0.1f, fill, 1f)
                    val g = Mask.manual(box.l, box.t, box.r, box.b, masking).toGeometry()
                    val old = g.copy(corner = boxOnlyCap(g, box, min(g.rx, g.ry)))
                    if (!(old.corner > g.corner)) continue
                    rendered++
                    val o = alphas(old, 0.1f)
                    for (y in overlapping(box.t, box.b)) {
                        for (x in overlapping(box.l, box.r)) {
                            if (o[y * window + x] != 0xFF) notOpaque++
                        }
                    }
                }
            }
        }
        assertTrue(rendered > 1_000, "masks with a larger corner under the old cap: $rendered")
        assertTrue(notOpaque > 0, "the old cap must leave a partial pixel outside the core ($notOpaque)")
    }

    /**
     * A box corner on quarter pixels at 1.2 × 1.2: the old cap leaves the diagonal partial pixel soft; with the cap
     * it is fully opaque.
     */
    @Test
    fun aQuarterPixelCornerIsFullyOpaqueWithTheCapButNotWithTheCapOfTheBoxAlone() {
        val masking = MaskingConfig(MaskStyle.SOLID, rect, 1.2f, 1.2f, 0.1f, fill, 1f)
        // Lower-left corner at (8.75, 40.25): the pixel (8, 40) overlaps the box by a quarter pixel on each axis.
        val box = Box(8.75f, 40.25f - 108f, 8.75f + 96f, 40.25f)
        val g = Mask.manual(box.l, box.t, box.r, box.b, masking).toGeometry()
        val old = g.copy(corner = boxOnlyCap(g, box, min(g.rx, g.ry)))
        assertTrue(g.corner > 0f && old.corner > g.corner, "corners: ${g.corner} and ${old.corner}")
        assertEquals(0xFF, alphas(g, 0.1f)[40 * window + 8])
        assertTrue(alphas(old, 0.1f)[40 * window + 8] < 0xFF, "the old cap leaves the pixel soft")
    }

    /**
     * Corner radius 0: every mask is the 0.1.2 geometry (built here as 0.1.2 built it) with corner 0, and its pixels
     * are the same as with the 0.1.2 constructor, for both shapes and every feather.
     */
    @Test
    fun cornerRadiusZeroIsTheSameMaskAndTheSamePixelsAsBefore() {
        val random = Random(7)
        repeat(300) { i ->
            val w = size(random, i)
            val h = min(w * aspect(random, i), 30_000f)
            val ex = expansions[random.nextInt(expansions.size)]
            val ey = expansions[random.nextInt(expansions.size)]
            val feather = feathers[i % feathers.size]
            val box = place(random, w, h, i % 4)
            for (shape in MaskShape.entries) {
                val before = MaskingConfig(MaskStyle.SOLID, shape, ex, ey, feather, fill)
                val zero = MaskingConfig(MaskStyle.SOLID, shape, ex, ey, feather, fill, 0f)
                for (detected in listOf(true, false)) {
                    val m = mask(box, zero, detected)
                    assertEquals(0, m.cornerRadius.toBits(), "case $i $shape")
                    val bw = max(0f, box.r - box.l)
                    val bh = max(0f, box.b - box.t)
                    val expected = MaskGeometry(
                        cx = (box.l + box.r) / 2f,
                        cy = (box.t + box.b) / 2f - MaskSettings.DEFAULT_SHIFT_UP * bh,
                        rx = bw * ex / 2f,
                        ry = bh * ey / 2f,
                        shape = shape,
                    )
                    assertEquals(expected, m.toGeometry(), "case $i $shape")
                    assertContentEquals(
                        alphas(mask(box, before, detected).toGeometry(), feather),
                        alphas(m.toGeometry(), feather),
                        "case $i $shape",
                    )
                }
            }
        }
    }

    /** The cap before the fix: the box's own margins less 0.05 px plus 1e-4 of the larger radius (no half pixel). */
    private fun boxOnlyCap(g: MaskGeometry, box: Box, wanted: Float): Float {
        val cx = g.cx.toDouble()
        val cy = g.cy.toDouble()
        val rx = g.rx.toDouble()
        val ry = g.ry.toDouble()
        val margin = 0.05 + 1e-4 * max(rx, ry)
        val dx = min(box.l.toDouble() - (cx - rx), (cx + rx) - box.r.toDouble()) - margin
        val dy = min(box.t.toDouble() - (cy - ry), (cy + ry) - box.b.toDouble()) - margin
        if (!(dx > 0.0 && dy > 0.0)) return 0f
        return min(floatAtOrBelow(dx + dy + sqrt(2.0 * dx * dy)), wanted)
    }
}
