// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.geometry.RectF
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.mask.MaskGeometry
import io.github.shishark.faceblur.mask.MaskPainter
import io.github.shishark.faceblur.mask.MaskSettings
import io.github.shishark.faceblur.mask.PreparedMask
import io.github.shishark.faceblur.mask.roundedRadius
import io.github.shishark.faceblur.mask.shapeRadius
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.nextDown
import kotlin.math.nextUp
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Rounded corners for RECTANGLE masks (0.1.3): the configuration and its range, the gauge function the renderer uses,
 * the per-mask cap that keeps every pixel of the detected box inside the opaque mask (with a negative control without
 * the cap), the containment of the ellipse of the same radii, [Mask.exact] with a corner radius, and that every
 * configuration of 0.1.2 (corner radius 0) gives the same masks and pixels as before.
 */
class RoundedCornersTest {
    private fun rejected(parameter: String, make: () -> Any) {
        val e = assertFailsWith<FaceMaskException.InvalidConfiguration>(parameter) { make() }
        assertEquals(parameter, e.parameter)
    }

    private val rect = MaskShape.RECTANGLE

    // ---- Configuration -------------------------------------------------------------------------------------------

    @Test
    fun cornerRadiusRangeBuilderEqualityAndTheOldConstructor() {
        for (shape in MaskShape.entries) {
            for (c in listOf(0f, 0.25f, 1f, Float.MIN_VALUE, 1f.nextDown())) {
                val m = MaskingConfig(shape = shape, cornerRadius = c)
                assertEquals(c, m.cornerRadius)
                assertEquals(m, MaskingConfig.Builder().shape(shape).cornerRadius(c).build())
            }
            for (bad in listOf(1f.nextUp(), -0.01f, -Float.MIN_VALUE, Float.NaN, Float.POSITIVE_INFINITY)) {
                rejected("cornerRadius") { MaskingConfig(shape = shape, cornerRadius = bad) }
                rejected("cornerRadius") { MaskingConfig.Builder().shape(shape).cornerRadius(bad).build() }
            }
        }
        // The 0.1.2 constructor and builder: corner radius 0, equal to the new constructor with 0.
        val old = MaskingConfig(MaskStyle.SOLID, rect, 2f, 2.2f, 0.2f, 0xFF102030.toInt())
        val new = MaskingConfig(MaskStyle.SOLID, rect, 2f, 2.2f, 0.2f, 0xFF102030.toInt(), 0f)
        assertEquals(0f, old.cornerRadius)
        assertEquals(0f, MaskingConfig().cornerRadius)
        assertEquals(0f, MaskingConfig.Builder().build().cornerRadius)
        assertEquals(old, new)
        assertEquals(old.hashCode(), new.hashCode())
        // The 0.1.2 hash code is kept for corner radius 0.
        val h012 = listOf(
            old.style,
            old.shape,
            old.expandX.toBits(),
            old.expandY.toBits(),
            old.feather.toBits(),
            old.color,
        )
            .hashCode()
        assertEquals(h012, old.hashCode())
        val rounded = MaskingConfig(MaskStyle.SOLID, rect, 2f, 2.2f, 0.2f, 0xFF102030.toInt(), 0.5f)
        assertNotEquals(old, rounded)
        assertNotEquals(old.hashCode(), rounded.hashCode())
        assertTrue(rounded.toString().endsWith("cornerRadius=0.5)"), rounded.toString())
        // Other values are still checked first, in their order; the corner radius last.
        rejected("expandX") { MaskingConfig(expandX = 1f, cornerRadius = 2f) }
        rejected("color") { MaskingConfig(color = 0x00FFFFFF, cornerRadius = 2f) }
    }

    @Test
    fun aCornerRadiusOfMinusZeroIsStoredAsZero() {
        // -0 is accepted (it is not below 0) and stored as +0, so equals and hashCode agree with the 0 configuration.
        for (shape in MaskShape.entries) {
            val zero = MaskingConfig(MaskStyle.SOLID, shape, 2f, 2.2f, 0.2f, 0xFF102030.toInt(), 0f)
            val minus = MaskingConfig(MaskStyle.SOLID, shape, 2f, 2.2f, 0.2f, 0xFF102030.toInt(), -0f)
            val built = MaskingConfig.Builder().style(MaskStyle.SOLID).shape(shape).expandX(2f).expandY(2.2f)
                .feather(0.2f).color(0xFF102030.toInt()).cornerRadius(-0f).build()
            for (m in listOf(minus, built)) {
                assertEquals(0f.toBits(), m.cornerRadius.toBits(), "$shape: +0, not -0")
                assertEquals(zero, m)
                assertEquals(zero.hashCode(), m.hashCode())
                assertEquals(MaskingConfig(MaskStyle.SOLID, shape, 2f, 2.2f, 0.2f, 0xFF102030.toInt()), m)
                assertEquals(zero.toString(), m.toString())
            }
            // Mask.exact: the same for a given corner radius in pixels.
            val exact = Mask.exact(shape, 50f, 60f, 30f, 20f, -0f)
            assertEquals(0f.toBits(), exact.cornerRadius.toBits(), "$shape: exact +0, not -0")
            assertEquals(Mask.exact(shape, 50f, 60f, 30f, 20f, 0f), exact)
            assertEquals(Mask.exact(shape, 50f, 60f, 30f, 20f).hashCode(), exact.hashCode())
            // The masks of a face are those of the 0 configuration.
            val face = FaceBox.create(40f, 30f, 160f, 170f, 0.9f)
            assertEquals(Mask.fromFace(face, zero), Mask.fromFace(face, minus))
        }
    }

    @Test
    fun theMaskerCarriesTheCornerRadiusIntoTheDetectionsMasking() {
        val masking = MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.2f, cornerRadius = 0.5f)
        val profile = DetectorProfile(DetectionFormat.YuNetLayout(), 640, 640, 0.5f, ANY_SHA256, 1.2f, 1.2f)
        FaceMasker.forTest(
            testYuNetModel(profile),
            FaceMaskerConfig(masking),
            RunnerRuntime(OneFaceRunner()),
        ).use { m ->
            val d = m.detect(IntArrayPixels(640, 480, gradientPixels(640, 480)))
            assertEquals(0.5f, d.masking.cornerRadius)
            val face = d.faces.single()
            val mask = d.toMaskPlan().masks.single()
            assertEquals(Mask.fromFace(face, d.masking), mask)
            assertTrue(mask.cornerRadius > 0f, "the plan's mask has rounded corners")
        }
    }

    // ---- Gauge function ------------------------------------------------------------------------------------------

    /** Inside test of the rounded rectangle in double precision (half-sides 1, corner radii [px], [py]). */
    private fun insideRounded(x: Double, y: Double, px: Double, py: Double): Boolean {
        val ax = abs(x)
        val ay = abs(y)
        if (ax > 1.0 || ay > 1.0) return false
        if (ax <= 1.0 - px || ay <= 1.0 - py) return true
        val u = (ax - (1.0 - px)) / px
        val v = (ay - (1.0 - py)) / py
        return u * u + v * v <= 1.0
    }

    /** The gauge by bisection on [insideRounded]: the smallest λ with (x, y) / λ inside. */
    private fun gaugeByBisection(x: Double, y: Double, px: Double, py: Double): Double {
        var lo = 0.0
        var hi = 8.0
        repeat(80) {
            val mid = (lo + hi) / 2
            if (insideRounded(x / mid, y / mid, px, py)) hi = mid else lo = mid
        }
        return hi
    }

    @Test
    fun theGaugeFunctionMatchesBisectionAndItsLimits() {
        // Known value: corner 0.5 of a square, at the rectangle's corner: λ = 2√2 / (1 + √2).
        assertEquals((2 * sqrt(2.0) / (1 + sqrt(2.0))).toFloat(), roundedRadius(1f, 1f, 0.5f, 0.5f), 1e-6f)
        // Full radius on a square: a circle.
        assertEquals(hypot(0.6, 0.7).toFloat(), roundedRadius(0.6f, 0.7f, 1f, 1f), 1e-6f)
        // Outside the corner zone: the rectangle's gauge, exactly.
        assertEquals(0.9f, roundedRadius(0.9f, 0.2f, 0.5f, 0.5f))
        assertEquals(0f, roundedRadius(0f, 0f, 0.5f, 0.5f))
        // No corner: exactly the 0.1.2 expression, for both shapes.
        val random = Random(4711)
        repeat(10_000) {
            val dx = random.nextFloat() * 4f - 2f
            val dy = random.nextFloat() * 4f - 2f
            assertEquals(max(abs(dx), abs(dy)), shapeRadius(dx, dy, false, 0f, 0f))
            assertEquals(sqrt(dx * dx + dy * dy), shapeRadius(dx, dy, true, 0.5f, 0.5f))
        }
        // Random points and corners (also elliptical corner arcs and tiny radii) against bisection.
        repeat(20_000) {
            val px = if (it % 10 == 0) 1e-6f else 0.01f + random.nextFloat() * 0.99f
            val py = if (it % 3 == 0) px else 0.01f + random.nextFloat() * 0.99f
            val x = random.nextFloat() * 3f
            val y = random.nextFloat() * 3f
            val g = roundedRadius(x, y, px, py)
            val ref = gaugeByBisection(x.toDouble(), y.toDouble(), px.toDouble(), py.toDouble())
            assertEquals(ref, g.toDouble(), 2e-6 * max(1.0, ref), "($x, $y) rho ($px, $py)")
            assertTrue(g >= max(x, y), "never below the rectangle's gauge")
            assertTrue(g <= hypot(x.toDouble(), y.toDouble()).toFloat() * 1.000001f, "never above the ellipse's")
        }
    }

    @Test
    fun theGaugeIsHomogeneousSoTheSoftEdgeFollowsScaledCopies() {
        val random = Random(77)
        repeat(5_000) {
            val px = 0.05f + random.nextFloat() * 0.95f
            val py = 0.05f + random.nextFloat() * 0.95f
            val x = random.nextFloat()
            val y = random.nextFloat()
            val s = 0.5f + random.nextFloat() * 1.5f
            val g = roundedRadius(x, y, px, py)
            assertEquals(s * g, roundedRadius(x * s, y * s, px, py), 1e-5f * max(1f, s * g))
        }
    }

    /** Always true: the rounded rectangle with r <= min(a, b) contains the ellipse of the same radii (grid). */
    @Test
    fun aRoundedRectangleContainsTheEllipseOfTheSameRadii() {
        val random = Random(31)
        var inside = 0
        repeat(200) {
            val rx = 2f + random.nextFloat() * 200f
            val ry = rx * (0.3f + random.nextFloat() * 3.2f)
            val corner = random.nextFloat() * min(rx, ry)
            val rounded = MaskGeometry(0f, 0f, rx, ry, rect, corner)
            val ellipse = MaskGeometry(0f, 0f, rx, ry, MaskShape.ELLIPSE)
            for (i in 0..60) {
                for (j in 0..60) {
                    val x = -rx * 1.1f + i * rx * 2.2f / 60
                    val y = -ry * 1.1f + j * ry * 2.2f / 60
                    if (ellipse.normalizedRadius(x, y) <= 1f) {
                        inside++
                        assertTrue(rounded.normalizedRadius(x, y) <= 1f, "($x, $y) rx $rx ry $ry r $corner")
                    }
                }
            }
        }
        assertTrue(inside > 100_000)
    }

    // ---- Cap ---------------------------------------------------------------------------------------------------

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

    private fun randomBox(random: Random, w: Int, h: Int, i: Int): RectF {
        val side = if (i < 40) 2f + random.nextFloat() * 10f else 12f + random.nextFloat() * 300f
        val bw = side * (0.4f + random.nextFloat() * 1.2f)
        val bh = side * (0.4f + random.nextFloat() * 1.2f)
        val l = 20f + random.nextFloat() * (w - 40f - min(bw, w - 40f))
        val t = 20f + random.nextFloat() * (h - 40f - min(bh, h - 40f))
        return RectF(l, t, min(l + bw, w - 1f), min(t + bh, h - 1f))
    }

    /**
     * The cap property: for random boxes (fractional edges, 2 px to about 470 px, aspect 0.25 to 4), expansions in
     * [1.2, 3] and corner radii in [0, 1], every pixel centre of the box is inside the opaque mask built by the public
     * factories ([Mask.fromFace], [Mask.manual]) and every such pixel is written with the fill.
     */
    @Test
    fun everyBoxPixelIsInsideTheOpaqueRoundedMask() {
        val w = 480
        val h = 480
        val random = Random(2903)
        val colour = 0xFF10E020.toInt()
        var checked = 0L
        var capped = 0
        repeat(300) { i ->
            val box = randomBox(random, w, h, i)
            // Every third case near the smallest expansion with a large corner, where the cap binds.
            val near = i % 3 == 0
            val ex = 1.2f + random.nextFloat() * (if (near) 0.2f else 1.8f)
            val ey = 1.2f + random.nextFloat() * (if (near) 0.2f else 1.8f)
            val c = if (near) 0.6f + random.nextFloat() * 0.4f else random.nextFloat()
            val masking = MaskingConfig(MaskStyle.SOLID, rect, ex, ey, 0.1f, colour, c)
            val fromFace = Mask.fromFace(FaceBox.create(box.left, box.top, box.right, box.bottom, 1f), masking)
            val manual = Mask.manual(box.left, box.top, box.right, box.bottom, masking)
            assertEquals(fromFace.toGeometry(), manual.toGeometry(), "manual masks get the same corner")
            assertTrue(fromFace.cornerRadius <= c * min(fromFace.radiusX, fromFace.radiusY))
            if (fromFace.cornerRadius < c * min(fromFace.radiusX, fromFace.radiusY)) capped++
            val g = fromFace.toGeometry()
            val img = IntArrayPixels(w, h, gradientPixels(w, h))
            MaskPainter.applyMasks(img, listOf(g), MaskSettings(style = MaskStyle.SOLID, color = colour))
            forEachBoxPixel(box) { x, y ->
                assertTrue(g.containsPixel(x, y), "$masking $box ($x,$y) outside the mask")
                assertEquals(colour, img.data[y * w + x], "$masking $box ($x,$y) not masked")
                checked++
            }
        }
        assertTrue(checked > 1_000_000, "pixels checked: $checked")
        assertTrue(capped > 30, "the cap binds in some cases ($capped)")
    }

    /**
     * Exhaustive near the cap: square and flat boxes at 1.2 × 1.2 with corner 1, sub-pixel positions, through the
     * exact geometry (containsPixel), and through the cap formula: at the default 1.6 × 1.8 the cap never binds for a
     * square box; at 1.2 × 1.2 it limits the radius to about 0.18 of the box side less about 2 px.
     */
    @Test
    fun theCapAtTheSmallestExpansionAndAtTheDefault() {
        val atDefault = Mask.manual(0f, 0f, 200f, 200f, MaskingConfig(shape = rect, cornerRadius = 1f))
        assertEquals(min(atDefault.radiusX, atDefault.radiusY), atDefault.cornerRadius, "not capped at the default")
        val smallest = Mask.manual(
            0f,
            0f,
            200f,
            200f,
            MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.2f, cornerRadius = 1f),
        )
        // dx = 20, dy = 4 (the shift), less the margins (half a pixel for the pixels that overlap the box, plus the
        // float margin): r <= dx + dy + sqrt(2 dx dy) = 34.4.
        val margin = 0.5 + 0.05 + 1e-4 * 120
        val dx = 20 - margin
        val dy = 4 - margin
        assertEquals((dx + dy + sqrt(2 * dx * dy)).toFloat(), smallest.cornerRadius, 1e-3f)
        assertTrue(smallest.cornerRadius / 200f in 0.17f..0.19f, "${smallest.cornerRadius}")
        // A box too small for any rounding at 1.2 × 1.2 (the margin exceeds dy): square corners.
        assertEquals(
            0f,
            Mask.manual(
                0f,
                0f,
                1f,
                1f,
                MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.2f, cornerRadius = 1f),
            ).cornerRadius,
        )
        val random = Random(9)
        repeat(400) {
            val s = 3f + random.nextFloat() * 120f
            val l = random.nextFloat() * 10f
            val t = random.nextFloat() * 10f
            for (aspect in listOf(1f, 0.5f, 2f)) {
                val box = RectF(l, t, l + s, t + s * aspect)
                val m = Mask.manual(
                    box.left,
                    box.top,
                    box.right,
                    box.bottom,
                    MaskingConfig(shape = rect, expandX = 1.2f, expandY = 1.2f, cornerRadius = 1f),
                )
                val g = m.toGeometry()
                // The four box corners themselves (not only pixel centres) are inside.
                for ((x, y) in listOf(
                    box.left to box.top,
                    box.right to box.top,
                    box.left to box.bottom,
                    box.right to box.bottom,
                )) {
                    assertTrue(g.normalizedRadius(x, y) <= 1f, "corner ($x, $y) of $box, r ${m.cornerRadius}")
                }
                forEachBoxPixel(box) { x, y -> assertTrue(g.containsPixel(x, y), "$box ($x,$y)") }
            }
        }
    }

    /** Negative control: without the cap, at 1.2 × 1.2 with corner 1, the corners cut into the box. */
    @Test
    fun withoutTheCapTheRoundedCornersCutIntoTheBox() {
        val box = RectF(100f, 100f, 300f, 300f)
        val settings = MaskSettings(shape = rect, expandX = 1.2f, expandY = 1.2f)
        val square = MaskPainter.maskFor(DetectedFace(box), settings)
        val uncapped = square.copy(corner = min(square.rx, square.ry))
        var outside = 0
        var total = 0
        forEachBoxPixel(box) { x, y ->
            total++
            if (!uncapped.containsPixel(x, y)) outside++
        }
        assertTrue(outside > total / 50, "uncapped: $outside of $total box pixels outside")
        val capped = MaskPainter.maskFor(DetectedFace(box), settings.copy(cornerRadius = 1f))
        assertTrue(capped.corner in 0.1f * 200f..0.2f * 200f, "${capped.corner}")
        forEachBoxPixel(box) { x, y -> assertTrue(capped.containsPixel(x, y), "capped ($x,$y)") }
    }

    // ---- Shapes and factories -------------------------------------------------------------------------------------

    @Test
    fun theEllipseIgnoresTheCornerRadius() {
        val box = FaceBox.create(10f, 20f, 110f, 150f, 0.9f)
        val plain = Mask.fromFace(box, MaskingConfig())
        val withCorner = Mask.fromFace(box, MaskingConfig(cornerRadius = 1f))
        assertEquals(plain, withCorner)
        assertEquals(0f, withCorner.cornerRadius)
        assertEquals(1f, MaskingConfig(cornerRadius = 1f).cornerRadius, "kept as given")
        assertEquals(
            MaskSettings(cornerRadius = 1f).let {
                MaskPainter.maskFor(DetectedFace(RectF(0f, 0f, 9f, 9f)), it)
            }.corner,
            0f,
        )
    }

    @Test
    fun exactTakesACornerRadiusInPixelsWithoutTheCap() {
        val m = Mask.exact(rect, 50f, 60f, 30f, 20f, 20f)
        assertEquals(20f, m.cornerRadius)
        assertEquals(MaskOrigin.MANUAL, m.origin)
        assertEquals(0f, Mask.exact(rect, 50f, 60f, 30f, 20f, 0f).cornerRadius)
        assertEquals(Mask.exact(rect, 50f, 60f, 30f, 20f), Mask.exact(rect, 50f, 60f, 30f, 20f, 0f))
        assertEquals(0f, Mask.exact(rect, 50f, 60f, 30f, 20f).cornerRadius)
        assertNotEquals(Mask.exact(rect, 50f, 60f, 30f, 20f), m)
        // ELLIPSE: checked, then ignored.
        assertEquals(0f, Mask.exact(MaskShape.ELLIPSE, 50f, 60f, 30f, 20f, 20f).cornerRadius)
        for (shape in MaskShape.entries) {
            for (bad in listOf(20f.nextUp(), -0.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
                rejected("cornerRadius") { Mask.exact(shape, 50f, 60f, 30f, 20f, bad) }
            }
            // The other values are checked first.
            rejected("radiusX") { Mask.exact(shape, 50f, 60f, 0f, 20f, 0f) }
        }
        // Exact means no cap: the corner can cut into the box a detected face would have had.
        assertEquals(20f, Mask.exact(rect, 50f, 60f, 20f, 20f, 20f).cornerRadius)
        // Hash: the 0.1.2 value when the corner radius is 0.
        val sq = Mask.exact(rect, 50f, 60f, 30f, 20f)
        val h012 = listOf(sq.shape, sq.origin, 50f.toBits(), 60f.toBits(), 30f.toBits(), 20f.toBits()).hashCode()
        assertEquals(h012, sq.hashCode())
    }

    @Test
    fun theDrawnAreaAndTheDrawOrderOfRoundedMasks() {
        val g = MaskGeometry(0f, 0f, 32f, 18f, rect, 10f)
        assertEquals(4.0 * 32 * 18 - (4.0 - PI) * 100, MaskPainter.drawnArea(g), 1e-9)
        assertEquals(4.0 * 32 * 18, MaskPainter.drawnArea(g.copy(corner = 0f)))
        // The rounded rectangle (2,218 px²) is drawn before (under) a square one of 2,304 px².
        val square = MaskGeometry(0f, 0f, 32f, 18f, rect)
        assertEquals(listOf(g, square), MaskPainter.drawOrder(listOf(square, g)))
        // A geometry with a corner radius above the shorter radius is refused by the stage (fail closed).
        assertFailsWith<CoreFailure.InvalidMask> { PreparedMask.validate(g.copy(corner = 18f.nextUp())) }
        assertFailsWith<CoreFailure.InvalidMask> { PreparedMask.validate(g.copy(corner = -1f)) }
        assertFailsWith<CoreFailure.InvalidMask> { PreparedMask.validate(g.copy(corner = Float.NaN)) }
        assertFailsWith<CoreFailure.InvalidSetting> { MaskSettings(cornerRadius = 1.5f) }
        // Rounded corners only at the fixed shift (internal settings).
        assertFailsWith<CoreFailure.InvalidSetting> { MaskSettings(shape = rect, cornerRadius = 0.5f, shiftUp = 0.1f) }
        MaskSettings(shape = rect, cornerRadius = 0.5f)
    }

    // ---- 0.1.2 configurations unchanged ---------------------------------------------------------------------------

    /**
     * Corner radius 0 through the new constructor gives the same masks and the same pixels as the 0.1.2 constructor,
     * for every style and shape (the pixel goldens of the mask stage pin the 0.1.2 output itself).
     */
    @Test
    fun cornerRadiusZeroIsTheSameAsBefore() {
        val w = 300
        val h = 260
        val boxes = listOf(FaceBox.create(40f, 30f, 160f, 170f, 0.9f), FaceBox.create(150.5f, 90.25f, 280f, 250f, 0.8f))
        for (style in MaskStyle.entries) {
            for (shape in MaskShape.entries) {
                for ((ex, ey) in listOf(1.6f to 1.8f, 1.2f to 1.2f, 2.5f to 3f)) {
                    val old = MaskingConfig(style, shape, ex, ey, 0.1f, 0xFF7F7F7F.toInt())
                    val new = MaskingConfig(style, shape, ex, ey, 0.1f, 0xFF7F7F7F.toInt(), 0f)
                    val oldMasks = boxes.map { Mask.fromFace(it, old) }
                    val newMasks = boxes.map { Mask.fromFace(it, new) }
                    assertEquals(oldMasks, newMasks)
                    assertTrue(newMasks.all { it.cornerRadius == 0f })
                    val a = IntArrayPixels(w, h, randomPixels(w, h, 5))
                    val b = IntArrayPixels(w, h, randomPixels(w, h, 5))
                    MaskPainter.applyMasks(a, oldMasks.map { it.toGeometry() }, old.toSettings())
                    MaskPainter.applyMasks(b, newMasks.map { it.toGeometry() }, new.toSettings())
                    assertContentEquals(a.data, b.data, "$style $shape $ex x $ey")
                }
            }
        }
    }

    /** With rounded corners the mask differs from the square one only near the corners, and covers less. */
    @Test
    fun roundedCornersChangeOnlyTheCorners() {
        val w = 300
        val h = 300
        val box = FaceBox.create(80f, 80f, 200f, 220f, 0.9f)
        val square = Mask.fromFace(box, MaskingConfig(MaskStyle.SOLID, rect, 1.6f, 1.8f, 0f, 0xFFFFFFFF.toInt()))
        val rounded = Mask.fromFace(box, MaskingConfig(MaskStyle.SOLID, rect, 1.6f, 1.8f, 0f, 0xFFFFFFFF.toInt(), 0.5f))
        assertEquals(48f, rounded.cornerRadius, 1e-4f)
        val gs = square.toGeometry()
        val gr = rounded.toGeometry()
        var onlySquare = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inS = gs.containsPixel(x, y)
                val inR = gr.containsPixel(x, y)
                assertFalse(inR && !inS, "($x,$y) inside the rounded mask only")
                if (inS && !inR) {
                    onlySquare++
                    val nearCorner = abs(x + 0.5f - gs.cx) > gs.rx - 48f && abs(y + 0.5f - gs.cy) > gs.ry - 48f
                    assertTrue(nearCorner, "($x,$y) differs away from the corners")
                }
            }
        }
        // Four corners of (4 - π) r² / 4 each: about 1,978 px.
        assertEquals((4 - PI) * 48 * 48, onlySquare.toDouble(), 60.0)
    }
}
