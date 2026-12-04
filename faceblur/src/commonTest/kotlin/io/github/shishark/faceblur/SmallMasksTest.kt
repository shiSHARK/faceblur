// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.geometry.RectF
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.mask.MaskPainter
import io.github.shishark.faceblur.mask.MaskSettings
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.nextDown
import kotlin.math.nextUp
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Masks smaller than the default (0.1.3): [MaskingConfig.expandX]/`Y` and [DetectorProfile.minMaskExpandX]/`Y` accept
 * 1.2 to 3.0 for both shapes, the effective expansion is the larger of the profile and the config, a RECTANGLE at
 * 1.2 × 1.2 still covers every pixel of the box, and an ELLIPSE at 1.2 × 1.2 leaves the box corners visible (as the
 * documentation says).
 */
class SmallMasksTest {
    private fun rejected(parameter: String, make: () -> Any) {
        val e = assertFailsWith<FaceMaskException.InvalidConfiguration>(parameter) { make() }
        assertEquals(parameter, e.parameter)
    }

    @Test
    fun maskingConfigRangeEdgesForBothShapes() {
        for (shape in MaskShape.entries) {
            val smallest = MaskingConfig(shape = shape, expandX = 1.2f, expandY = 1.2f)
            assertEquals(1.2f, smallest.expandX)
            assertEquals(1.2f, smallest.expandY)
            MaskingConfig(shape = shape, expandX = 3f, expandY = 3f)
            MaskingConfig(shape = shape, expandX = 1.2f, expandY = 3f)
            for (bad in listOf(1.1999f, 1.2f.nextDown(), 3f.nextUp(), Float.NaN, Float.NEGATIVE_INFINITY, 0f)) {
                rejected("expandX") { MaskingConfig(shape = shape, expandX = bad) }
                rejected("expandY") { MaskingConfig(shape = shape, expandY = bad) }
            }
            // The Java builder applies the same rules.
            assertEquals(smallest, MaskingConfig.Builder().shape(shape).expandX(1.2f).expandY(1.2f).build())
            rejected("expandX") { MaskingConfig.Builder().shape(shape).expandX(1.1999f).build() }
            rejected("expandY") { MaskingConfig.Builder().shape(shape).expandY(Float.NaN).build() }
        }
        // The first rejected field is named.
        rejected("expandX") { MaskingConfig(expandX = 1.1f, expandY = 1.1f) }
    }

    @Test
    fun profileMinimumRangeIsShapeAgnostic() {
        val yunet = DetectionFormat.YuNetLayout()
        val p = DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256, 1.2f, 1.2f)
        assertEquals(1.2f, p.minMaskExpandX)
        assertEquals(1.2f, p.minMaskExpandY)
        assertEquals(1.6f, DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256).minMaskExpandX)
        assertEquals(1.8f, DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256).minMaskExpandY)
        for (bad in listOf(1.1999f, 1.2f.nextDown(), Float.NaN, 3f.nextUp())) {
            rejected("minMaskExpandX") { DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256, bad, 1.8f) }
            rejected("minMaskExpandY") { DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256, 1.6f, bad) }
        }
        fun builder() = DetectorProfile.Builder().format(yunet).inputSize(640, 640).scoreThreshold(0.5f)
            .expectedSha256(ANY_SHA256)
        assertEquals(p, builder().minMaskExpandX(1.2f).minMaskExpandY(1.2f).build())
        rejected("minMaskExpandX") { builder().minMaskExpandX(1.1999f).build() }
        rejected("minMaskExpandY") { builder().minMaskExpandY(Float.NaN).build() }
    }

    @Test
    fun theEffectiveExpansionIsTheLargerOfProfileAndConfigPerAxis() {
        val yunet = DetectionFormat.YuNetLayout()
        val rect = MaskShape.RECTANGLE
        fun effective(profile: Pair<Float, Float>, masking: MaskingConfig): Pair<Float, Float> {
            val p = DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256, profile.first, profile.second)
            return FaceMasker.forTest(testYuNetModel(p), FaceMaskerConfig(masking), RunnerRuntime(OneFaceRunner()))
                .use { m ->
                    val d = m.detect(IntArrayPixels(640, 480, gradientPixels(640, 480)))
                    val face = d.faces.single()
                    val mask = d.toMaskPlan().masks.single()
                    assertEquals(d.masking.expandX * face.width / 2f, mask.radiusX, 1e-3f)
                    assertEquals(d.masking.expandY * face.height / 2f, mask.radiusY, 1e-3f)
                    assertEquals(masking.shape, d.masking.shape)
                    assertEquals(masking.shape, mask.shape)
                    d.masking.expandX to d.masking.expandY
                }
        }
        // Both lowered: 1.2 × 1.2, both shapes.
        assertEquals(1.2f to 1.2f, effective(1.2f to 1.2f, MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.2f)))
        assertEquals(1.2f to 1.2f, effective(1.2f to 1.2f, MaskingConfig(expandX = 1.2f, expandY = 1.2f)))
        // Only the config lowered: the profile default wins.
        assertEquals(1.6f to 1.8f, effective(1.6f to 1.8f, MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.2f)))
        // Only the profile lowered: the config default wins.
        assertEquals(1.6f to 1.8f, effective(1.2f to 1.2f, MaskingConfig()))
        // Per axis.
        assertEquals(1.3f to 2.5f, effective(1.3f to 2.5f, MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.4f)))
        assertEquals(2f to 1.2f, effective(1.2f to 1.2f, MaskingConfig(expandX = 2f, expandY = 1.2f)))
    }

    @Test
    fun toMaskPlanWithAnotherMaskingAppliesTheProfileMinimum() {
        val yunet = DetectionFormat.YuNetLayout()
        val rect = MaskShape.RECTANGLE
        fun detection(profile: Pair<Float, Float>, block: (Detection) -> Unit) {
            val p = DetectorProfile(yunet, 640, 640, 0.5f, ANY_SHA256, profile.first, profile.second)
            val config = FaceMaskerConfig(MaskingConfig(expandX = 2.5f, expandY = 2.5f))
            FaceMasker.forTest(testYuNetModel(p), config, RunnerRuntime(OneFaceRunner())).use { m ->
                block(m.detect(IntArrayPixels(640, 480, gradientPixels(640, 480))))
            }
        }
        fun plan(d: Detection, masking: MaskingConfig): Mask = d.toMaskPlan(masking).masks.single()
        // A profile minimum of 1.4 × 2.0 above the masking: the mask uses the minimum; the shape, style, feather and
        // colour still come from the masking passed.
        detection(1.4f to 2f) { d ->
            val face = d.faces.single()
            val below = MaskingConfig(MaskStyle.SOLID, rect, 1.2f, 1.2f, 0f, 0xFF102030.toInt())
            val raised = MaskingConfig(MaskStyle.SOLID, rect, 1.4f, 2f, 0f, 0xFF102030.toInt())
            assertEquals(Mask.fromFace(face, raised), plan(d, below))
            assertEquals(1.4f * face.width / 2f, plan(d, below).radiusX, 1e-3f)
            assertEquals(2f * face.height / 2f, plan(d, below).radiusY, 1e-3f)
            assertEquals(rect, plan(d, below).shape)
            // Per axis: only the axis below the minimum is raised.
            assertEquals(
                Mask.fromFace(face, MaskingConfig(expandX = 1.4f, expandY = 2.4f)),
                plan(d, MaskingConfig(expandX = 1.3f, expandY = 2.4f)),
            )
            assertEquals(
                Mask.fromFace(face, MaskingConfig(expandX = 2.2f, expandY = 2f)),
                plan(d, MaskingConfig(expandX = 2.2f, expandY = 1.5f)),
            )
            // At or above the minimum: unchanged, bit for bit.
            for (m in listOf(MaskingConfig(expandX = 1.4f, expandY = 2f), MaskingConfig(expandX = 3f, expandY = 3f))) {
                assertEquals(Mask.fromFace(face, m), plan(d, m))
            }
            // The detection's own masking is unchanged.
            assertEquals(2.5f, d.masking.expandX)
        }
        // The default profile: a smaller masking alone gets the default 1.6 × 1.8.
        detection(1.6f to 1.8f) { d ->
            val face = d.faces.single()
            assertEquals(Mask.fromFace(face, MaskingConfig()), plan(d, MaskingConfig(expandX = 1.2f, expandY = 1.2f)))
        }
        // A profile minimum at the bottom of the range: the masking is used as it is.
        detection(1.2f to 1.2f) { d ->
            val face = d.faces.single()
            val small = MaskingConfig(expandX = 1.2f, expandY = 1.2f)
            assertEquals(Mask.fromFace(face, small), plan(d, small))
        }
    }

    /** Pixels whose centre lies inside [box] (the pixels of the detected box). */
    private inline fun forEachBoxPixel(box: RectF, f: (Int, Int) -> Unit) {
        for (y in floor(box.top).toInt()..ceil(box.bottom).toInt()) {
            for (x in floor(box.left).toInt()..ceil(box.right).toInt()) {
                val cx = x + 0.5f
                val cy = y + 0.5f
                if (cx >= box.left && cx <= box.right && cy >= box.top && cy <= box.bottom) f(x, y)
            }
        }
    }

    /**
     * A RECTANGLE at 1.2 × 1.2 (and with one axis at 1.2) covers every pixel of the detected box, through the public
     * factory ([Mask.fromFace]) and in the written pixels; random boxes with fractional edges, 2 px to 400 px.
     */
    @Test
    fun aRectangleAtTheSmallestExpansionCoversEveryPixelOfTheBox() {
        val w = 480
        val h = 480
        val random = Random(1203)
        val colour = 0xFF10E020.toInt()
        val rect = MaskShape.RECTANGLE
        val maskings =
            listOf(
                MaskingConfig(style = MaskStyle.SOLID, shape = rect, expandX = 1.2f, expandY = 1.2f),
                MaskingConfig(style = MaskStyle.SOLID, shape = rect, expandX = 1.2f, expandY = 3f),
                MaskingConfig(style = MaskStyle.SOLID, shape = rect, expandX = 3f, expandY = 1.2f),
            )
        var checked = 0L
        repeat(120) { i ->
            val side = if (i < 20) 2f + random.nextFloat() * 10f else 12f + random.nextFloat() * 388f
            val bw = side * (0.6f + random.nextFloat() * 0.8f)
            val bh = side * (0.6f + random.nextFloat() * 0.8f)
            val l = 20f + random.nextFloat() * (w - 40f - min(bw, w - 40f))
            val t = 20f + random.nextFloat() * (h - 40f - min(bh, h - 40f))
            val box = RectF(l, t, min(l + bw, w - 1f), min(t + bh, h - 1f))
            for (masking in maskings) {
                val mask = Mask.fromFace(FaceBox.create(box.left, box.top, box.right, box.bottom, 1f), masking)
                val g = mask.toGeometry()
                val img = IntArrayPixels(w, h, gradientPixels(w, h))
                val settings = MaskSettings(style = MaskStyle.SOLID, shape = rect, color = colour)
                MaskPainter.applyMasks(img, listOf(g), settings)
                forEachBoxPixel(box) { x, y ->
                    assertTrue(g.containsPixel(x, y), "$masking $box ($x,$y) outside the mask")
                    assertEquals(colour, img.data[y * w + x], "$masking $box ($x,$y) not masked")
                    checked++
                }
            }
        }
        assertTrue(checked > 1_000_000, "pixels checked: $checked")
    }

    /**
     * What the documentation says about an ELLIPSE at 1.2 × 1.2: it leaves the corners of the box uncovered. The share
     * of the box it covers does not depend on the box's size or aspect ratio; the library's pixels agree with an
     * independent integration in box-normalised coordinates. Not a coverage guarantee: this pins the documented
     * behaviour so that a change of the geometry is noticed.
     */
    @Test
    fun anEllipseAtTheSmallestExpansionLeavesTheBoxCornersUncovered() {
        val masking = MaskingConfig(expandX = 1.2f, expandY = 1.2f)
        // Unit box centred at 0, ellipse centred 0.08 higher with half-axes 0.6: share of the box inside it.
        val n = 1_000
        var inside = 0
        for (i in 0 until n) {
            for (j in 0 until n) {
                val u = (i + 0.5) / n - 0.5
                val v = (j + 0.5) / n - 0.5 + MaskSettings.DEFAULT_SHIFT_UP
                if ((u / 0.6) * (u / 0.6) + (v / 0.6) * (v / 0.6) <= 1.0) inside++
            }
        }
        val expected = inside.toDouble() / (n * n)
        assertTrue(expected < 1.0, "the ellipse at 1.2 misses part of the box")
        for (box in listOf(RectF(100f, 100f, 400f, 400f), RectF(50f, 20f, 250f, 420f), RectF(10f, 10f, 410f, 210f))) {
            val g = Mask.fromFace(FaceBox.create(box.left, box.top, box.right, box.bottom, 1f), masking).toGeometry()
            for (x in listOf(box.left, box.right)) {
                assertTrue(g.normalizedRadius(x, box.bottom) > 1f, "$box: lower corner outside the ellipse")
                assertTrue(g.normalizedRadius(x, box.top) > 1f, "$box: upper corner outside the ellipse")
            }
            var covered = 0
            var total = 0
            forEachBoxPixel(box) { x, y ->
                total++
                if (g.containsPixel(x, y)) covered++
            }
            val share = covered.toDouble() / total
            assertEquals(expected, share, 0.005, "$box: ellipse at 1.2 covers $share of the box")
        }
    }
}
