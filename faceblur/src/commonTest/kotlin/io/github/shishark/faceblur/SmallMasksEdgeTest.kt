// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Edge cases of masks smaller than the default (0.1.3): the minimum per axis over a grid of profile and masking
 * values, asymmetric expansions (1.2 × 3.0), the default values and geometry, pixel coverage of a RECTANGLE at 1.2
 * for boxes at the image borders, tiny and huge boxes, and manual masks.
 */
class SmallMasksEdgeTest {
    private val xs = listOf(1.2f, 1.6f, 3f)
    private val ys = listOf(1.2f, 1.8f, 3f)
    private val colour = 0xFF10E020.toInt()

    private fun profile(x: Float, y: Float) =
        DetectorProfile(DetectionFormat.YuNetLayout(), 640, 640, 0.5f, ANY_SHA256, x, y)

    private fun masker(profile: DetectorProfile, masking: MaskingConfig) =
        FaceMasker.forTest(testYuNetModel(profile), FaceMaskerConfig(masking), RunnerRuntime(OneFaceRunner()))

    private fun image() = IntArrayPixels(640, 480, gradientPixels(640, 480))

    private fun assertGeometry(face: FaceBox, mask: Mask, x: Float, y: Float, label: String) {
        val w = face.right - face.left
        val h = face.bottom - face.top
        assertEquals((face.left + face.right) / 2f, mask.centerX, 1e-3f, "$label: centre x")
        assertEquals((face.top + face.bottom) / 2f - 0.08f * h, mask.centerY, 1e-3f, "$label: centre y")
        assertEquals(x * w / 2f, mask.radiusX, 1e-3f, "$label: radius x")
        assertEquals(y * h / 2f, mask.radiusY, 1e-3f, "$label: radius y")
    }

    /**
     * Profile minimum (3 x values by 3 y values) against masking (3 by 3), both shapes: the effective expansion of a
     * detected face is the larger value per axis, in the instance's own plan, in `maskInPlace` and in
     * `toMaskPlan(masking)` for every masking of the grid, whatever the instance was built with.
     */
    @Test
    fun theEffectiveExpansionIsTheLargerValuePerAxisOnEveryPath() {
        var checks = 0
        for (shape in MaskShape.entries) {
            for (px in xs) {
                for (py in ys) {
                    // The instance is built with the default masking; the grid goes through toMaskPlan(masking).
                    masker(profile(px, py), MaskingConfig(shape = shape)).use { m ->
                        val d = m.detect(image())
                        val face = d.faces.single()
                        assertGeometry(
                            face,
                            d.toMaskPlan().masks.single(),
                            maxOf(px, 1.6f),
                            maxOf(py, 1.8f),
                            "own plan",
                        )
                        for (mx in xs) {
                            for (my in ys) {
                                val masking = MaskingConfig(shape = shape, expandX = mx, expandY = my)
                                val mask = d.toMaskPlan(masking).masks.single()
                                assertGeometry(
                                    face,
                                    mask,
                                    maxOf(px, mx),
                                    maxOf(py, my),
                                    "profile $px/$py masking $mx/$my",
                                )
                                assertEquals(shape, mask.shape)
                                checks++
                            }
                        }
                    }
                    for (mx in xs) {
                        for (my in ys) {
                            val masking = MaskingConfig(shape = shape, expandX = mx, expandY = my)
                            masker(profile(px, py), masking).use { m ->
                                val image = image()
                                val d = m.detect(image)
                                val face = d.faces.single()
                                val ex = maxOf(px, mx)
                                val ey = maxOf(py, my)
                                assertEquals(ex, d.masking.expandX)
                                assertEquals(ey, d.masking.expandY)
                                assertGeometry(face, d.toMaskPlan().masks.single(), ex, ey, "detect $px/$py $mx/$my")
                                val written = m.maskInPlace(image)
                                assertGeometry(face, written.masks.single(), ex, ey, "maskInPlace $px/$py $mx/$my")
                                checks++
                            }
                        }
                    }
                }
            }
        }
        assertEquals(2 * 9 * 18, checks)
    }

    /** The defaults are unchanged: values, the profile minimum, the builders, and the geometry of the default mask. */
    @Test
    fun theDefaultsAndTheDefaultMaskAreUnchanged() {
        val m = MaskingConfig()
        assertEquals(1.6f, m.expandX)
        assertEquals(1.8f, m.expandY)
        assertEquals(1.6f, MaskingConfig.Builder().build().expandX)
        assertEquals(1.8f, MaskingConfig.Builder().build().expandY)
        val p = DetectorProfile(DetectionFormat.YuNetLayout(), 640, 640, 0.5f, ANY_SHA256)
        assertEquals(1.6f, p.minMaskExpandX)
        assertEquals(1.8f, p.minMaskExpandY)
        val built = DetectorProfile.Builder().format(DetectionFormat.YuNetLayout()).inputSize(640, 640)
            .scoreThreshold(0.5f).expectedSha256(ANY_SHA256).build()
        assertEquals(1.6f, built.minMaskExpandX)
        assertEquals(1.8f, built.minMaskExpandY)
        assertEquals(MaskingConfig(), FaceMaskerConfig().masking)
        // The default mask of a box: 1.6 x 1.8 of the box, shifted up by 0.08 of its height.
        val box = FaceBox.create(100f, 200f, 200f, 360f, 0.9f)
        val mask = Mask.fromFace(box)
        assertEquals(150f, mask.centerX, 1e-4f)
        assertEquals(280f - 0.08f * 160f, mask.centerY, 1e-4f)
        assertEquals(80f, mask.radiusX, 1e-4f)
        assertEquals(144f, mask.radiusY, 1e-4f)
        // Every 0.1.2-valid setting gives the same mask through toMaskPlan(masking) as through the factory.
        masker(p, MaskingConfig()).use { masker ->
            val d = masker.detect(image())
            for (mx in listOf(1.6f, 2f, 3f)) {
                for (my in listOf(1.8f, 2.4f, 3f)) {
                    for (shape in MaskShape.entries) {
                        val masking = MaskingConfig(shape = shape, expandX = mx, expandY = my)
                        assertEquals(Mask.fromFace(d.faces.single(), masking), d.toMaskPlan(masking).masks.single())
                    }
                }
            }
        }
    }

    /** Pixels whose centre lies inside the box, clipped to the image. */
    private inline fun forEachBoxPixel(l: Float, t: Float, r: Float, b: Float, w: Int, h: Int, f: (Int, Int) -> Unit) {
        for (y in maxOf(0, floor(t).toInt())..minOf(h - 1, ceil(b).toInt())) {
            for (x in maxOf(0, floor(l).toInt())..minOf(w - 1, ceil(r).toInt())) {
                val cx = x + 0.5f
                val cy = y + 0.5f
                if (cx >= l && cx <= r && cy >= t && cy <= b) f(x, y)
            }
        }
    }

    /**
     * RECTANGLE at 1.2 in the written pixels (public `applyMasks`), for boxes at the image borders and corners, one
     * and two pixels wide, the whole image, boxes that reach beyond the image and one far larger than it, as a face box
     * and as a manual box; at 1.2 × 1.2, 1.2 × 3.0 and 3.0 × 1.2.
     */
    @Test
    fun aRectangleAtTheSmallestExpansionCoversBoxesAtTheImageBorders() {
        val w = 400
        val h = 300
        // left, top, right, bottom
        val boxes = listOf(
            floatArrayOf(0f, 0f, 40f, 40f),
            floatArrayOf(360f, 260f, 400f, 300f),
            floatArrayOf(0f, 0f, 400f, 300f),
            floatArrayOf(0f, 100f, 1f, 200f),
            floatArrayOf(399f, 100f, 400f, 200f),
            floatArrayOf(100f, 0f, 200f, 1f),
            floatArrayOf(100f, 299f, 200f, 300f),
            floatArrayOf(0f, 0f, 2f, 2f),
            floatArrayOf(398f, 298f, 400f, 300f),
            floatArrayOf(0f, 0f, 1f, 1f),
            floatArrayOf(199f, 149f, 201f, 151f),
            floatArrayOf(0f, 0f, 0.5f, 0.5f),
            floatArrayOf(0.25f, 0.25f, 3.75f, 2.5f),
            floatArrayOf(-30f, -30f, 60f, 60f),
            floatArrayOf(350f, 250f, 450f, 350f),
            floatArrayOf(-1000f, -1000f, 1400f, 1300f),
            floatArrayOf(10.3f, 0f, 12.8f, 300f),
            floatArrayOf(0f, 20.6f, 400f, 22.1f),
        )
        val expansions = listOf(1.2f to 1.2f, 1.2f to 3f, 3f to 1.2f)
        var pixels = 0L
        for ((ex, ey) in expansions) {
            val masking =
                MaskingConfig(
                    style = MaskStyle.SOLID,
                    shape = MaskShape.RECTANGLE,
                    expandX = ex,
                    expandY = ey,
                    color = colour,
                )
            masker(profile(1.2f, 1.2f), masking).use { m ->
                for (b in boxes) {
                    val inBounds = b[0] >= 0f && b[1] >= 0f && b[2] <= w && b[3] <= h
                    val masks = buildList {
                        add(Mask.manual(b[0], b[1], b[2], b[3], masking))
                        // A face box is inside the image; the others are manual only.
                        if (inBounds) add(Mask.fromFace(FaceBox.create(b[0], b[1], b[2], b[3], 0.9f), masking))
                    }
                    for (mask in masks) {
                        val img = IntArrayPixels(w, h, gradientPixels(w, h))
                        val original = img.data.copyOf()
                        m.applyMasks(img, MaskPlan(w, h, listOf(mask)))
                        forEachBoxPixel(b[0], b[1], b[2], b[3], w, h) { x, y ->
                            assertEquals(colour, img.data[y * w + x], "$ex x $ey ${b.toList()} ($x,$y) not masked")
                            pixels++
                        }
                        // Feather 0.10 is outward only; nothing beyond it changes: the mask is no larger than 1.2.
                        // Not for boxes under 10 px on a side: there the feather of the 1 px minimum radius reaches far
                        // (the same at the default expansion, unchanged since 0.1.2).
                        val reach = 0.10f * 1.5f
                        val thin = b[2] - b[0] < 10f || b[3] - b[1] < 10f
                        for (y in 0 until h) {
                            for (x in 0 until w) {
                                if (thin) continue
                                val dx = abs(x + 0.5f - mask.centerX) / mask.radiusX
                                val dy = abs(y + 0.5f - mask.centerY) / mask.radiusY
                                if (maxOf(dx, dy) > 1f + reach + 0.05f) {
                                    assertEquals(
                                        original[y * w + x],
                                        img.data[y * w + x],
                                        "$ex x $ey ${b.toList()} ($x,$y)",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(pixels > 500_000, "pixels checked: $pixels")
    }

    /** The smallest mask is smaller than the default: 1.2 x 1.2 covers less area than 1.6 x 1.8 for any box. */
    @Test
    fun theSmallestMaskIsInsideTheDefaultMask() {
        val box = FaceBox.create(120f, 80f, 260f, 300f, 0.9f)
        for (shape in MaskShape.entries) {
            val small = Mask.fromFace(box, MaskingConfig(shape = shape, expandX = 1.2f, expandY = 1.2f)).toGeometry()
            val default = Mask.fromFace(box, MaskingConfig(shape = shape)).toGeometry()
            assertTrue(small.rx < default.rx && small.ry < default.ry)
            // Points of the small mask's outline are inside the default mask: made smaller, not shifted.
            for (sx in listOf(-1f, 0f, 1f)) {
                for (sy in listOf(-1f, 0f, 1f)) {
                    val px = small.cx + sx * small.rx * (if (shape == MaskShape.ELLIPSE) 0.7071f else 1f)
                    val py = small.cy + sy * small.ry * (if (shape == MaskShape.ELLIPSE) 0.7071f else 1f)
                    assertTrue(default.normalizedRadius(px, py) <= 1f, "$shape ($sx,$sy)")
                }
            }
            assertNotEquals(default, small)
        }
    }
}
