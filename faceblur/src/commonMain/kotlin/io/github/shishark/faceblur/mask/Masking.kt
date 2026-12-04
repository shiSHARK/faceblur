// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.mask

import io.github.shishark.faceblur.CoreFailure
import io.github.shishark.faceblur.HiddenFromJava
import io.github.shishark.faceblur.MaskShape
import io.github.shishark.faceblur.MaskStyle
import io.github.shishark.faceblur.MutablePixelImage
import io.github.shishark.faceblur.geometry.DetectedFace
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal enum class CenterColorSource {
    /** Use [MaskSettings.color]. */
    FIXED,

    /** Average colour of the ring of pixels just outside the mask. */
    SURROUNDING_MEAN,
}

/**
 * Mask geometry and fill settings. Internal until the safe public ranges of protection-relevant settings are
 * approved; the defaults are the library defaults (whole-face ellipse with margin, outward feather, GRADIENT_OVAL
 * as decided by the project owner).
 *
 * Fail closed: construction throws [CoreFailure.InvalidSetting] for a non-finite or out-of-range value (an expansion
 * below [MIN_EXPAND]) and for any geometry whose opaque mask would not
 * contain the reference mask of the same face box ([containsReferenceMask]: no shrinking by the shift).
 */
internal data class MaskSettings(
    val style: MaskStyle = MaskStyle.GRADIENT_OVAL,
    val shape: MaskShape = MaskShape.ELLIPSE,
    /** Mask width = face box width × expandX (covers ears / cheeks). */
    val expandX: Float = DEFAULT_EXPAND_X,
    /** Mask height = face box height × expandY (covers hair / chin). */
    val expandY: Float = DEFAULT_EXPAND_Y,
    /** Move the mask centre up by this fraction of the face box height (hair is above the box). */
    val shiftUp: Float = DEFAULT_SHIFT_UP,
    /** Soft edge OUTSIDE the opaque mask, as a fraction of the mask radius (never lets face pixels show). */
    val feather: Float = DEFAULT_FEATHER,
    /** ARGB colour for SOLID, and for GRADIENT_OVAL when [centerColorSource] = FIXED (alpha is ignored). */
    val color: Int = DEFAULT_COLOR,
    val centerColorSource: CenterColorSource = CenterColorSource.FIXED,
    /** GRADIENT_OVAL: fraction of the radius (0..1) that is pure centre colour before the gradient starts. */
    val innerSolidFraction: Float = 0.45f,
    /** GRADIENT_OVAL / SMOOTH_FILL: width of the sampling ring outside the mask, as a fraction of the radius. */
    val ringWidth: Float = 0.15f,
    /**
     * RECTANGLE only: corner radius as a fraction of the shorter half-side (0..1), capped per mask in [MaskPainter.maskFor]
     * so that the corner never reaches a pixel that the face box overlaps. Ignored for ELLIPSE.
     */
    val cornerRadius: Float = 0f,
) {
    init {
        requireIn("expandX", expandX, MIN_EXPAND, MAX_EXPAND)
        requireIn("expandY", expandY, MIN_EXPAND, MAX_EXPAND)
        requireIn("shiftUp", shiftUp, -MAX_EXPAND, MAX_EXPAND)
        requireIn("feather", feather, 0f, 1f)
        requireIn("innerSolidFraction", innerSolidFraction, 0f, 1f)
        requireIn("ringWidth", ringWidth, 0f, 1f)
        requireIn("cornerRadius", cornerRadius, 0f, 1f)
        if (!containsReferenceMask()) {
            throw CoreFailure.InvalidSetting(
                "shiftUp",
                "only with expandX/expandY large enough that the mask contains the reference mask of the same box",
            )
        }
    }

    /**
     * True when, for every face box, the opaque mask of these settings contains the reference mask of the same shape:
     * centred at the fixed shift [DEFAULT_SHIFT_UP], with the default expansion per axis, or this expansion where it is
     * smaller (masks smaller than the default are allowed down to [MIN_EXPAND], but a shift never shrinks them
     * further). Exact test in box-normalised coordinates (x / box width, y / box height; independent of the box): the
     * reference is centred at y = -[DEFAULT_SHIFT_UP] with half-axes min([expandX], [DEFAULT_EXPAND_X]) / 2 and
     * min([expandY], [DEFAULT_EXPAND_Y]) / 2. For every setting valid before 0.1.3 (expansion at least the default)
     * the reference is the default mask, as before. Rounded rectangles ([cornerRadius] > 0) are accepted only at the
     * fixed shift.
     */
    private fun containsReferenceMask(): Boolean {
        val a0 = minOf(expandX, DEFAULT_EXPAND_X) / 2.0
        val b0 = minOf(expandY, DEFAULT_EXPAND_Y) / 2.0
        val a = expandX / 2.0
        val b = expandY / 2.0
        // Offset of the default centre in this mask's frame (y grows downwards, shiftUp moves the mask up).
        val d = shiftUp.toDouble() - DEFAULT_SHIFT_UP.toDouble()
        // Rounded corners only at the fixed shift: the mask is then its own reference.
        if (rounded) return d == 0.0
        if (shape == MaskShape.RECTANGLE) return a >= a0 && d - b0 >= -b - EPS && d + b0 <= b + EPS
        // A default boundary point (a0 cos t, d + b0 sin t) must satisfy (x / a)² + (y / b)² <= 1 for every t.
        // With s = sin t this is the quadratic f(s) = p s² + q s + c on [-1, 1].
        val k = (a0 / a) * (a0 / a)
        val p = (b0 * b0) / (b * b) - k
        val q = 2.0 * d * b0 / (b * b)
        val c = k + (d * d) / (b * b)
        var maxF = maxOf(p - q + c, p + q + c)
        if (p < 0.0) {
            val vertex = -q / (2.0 * p)
            if (vertex > -1.0 && vertex < 1.0) maxF = maxOf(maxF, c - q * q / (4.0 * p))
        }
        return maxF <= 1.0 + EPS
    }

    /** True when masks of these settings are rectangles with rounded corners. */
    val rounded: Boolean get() = shape == MaskShape.RECTANGLE && cornerRadius > 0f

    companion object {
        /** Largest expansion factor accepted (keeps mask extents finite and bounded). */
        const val MAX_EXPAND: Float = 4f
        private const val EPS = 1e-9

        private fun requireIn(parameter: String, value: Float, min: Float, max: Float) {
            if (!(value >= min && value <= max)) throw CoreFailure.InvalidSetting(parameter, "$min..$max")
        }

        const val DEFAULT_EXPAND_X: Float = 1.6f
        const val DEFAULT_EXPAND_Y: Float = 1.8f

        /** Smallest expansion per axis, both shapes (0.1.3; also the profile minimum). */
        const val MIN_EXPAND: Float = 1.2f
        const val DEFAULT_SHIFT_UP: Float = 0.08f
        const val DEFAULT_FEATHER: Float = 0.10f
        const val DEFAULT_COLOR: Int = 0xFF7F7F7F.toInt()
    }
}

/**
 * Final mask placed on the image for one face (ellipse or rectangle, full-image pixel coordinates). [corner] is the
 * corner radius of a rectangle in pixels (0..min([rx], [ry]); 0: square corners); ignored for an ellipse.
 */
internal data class MaskGeometry(
    val cx: Float,
    val cy: Float,
    val rx: Float,
    val ry: Float,
    val shape: MaskShape,
    val corner: Float = 0f,
) {
    /**
     * Normalized radius of the point ([px], [py]): 1 on the mask boundary, < 1 inside. Ellipse: Euclidean in
     * coordinates scaled by 1/rx, 1/ry; rectangle: Chebyshev (max of the two); rounded rectangle: its gauge function
     * ([shapeRadius]). The pixel (x, y) is represented by its centre (x + 0.5, y + 0.5).
     */
    fun normalizedRadius(px: Float, py: Float): Float {
        if (rx <= 0f || ry <= 0f) return Float.POSITIVE_INFINITY
        val dx = (px - cx) / rx
        val dy = (py - cy) / ry
        val ellipse = shape == MaskShape.ELLIPSE
        return shapeRadius(dx, dy, ellipse, cornerRatio(ellipse, corner, rx), cornerRatio(ellipse, corner, ry))
    }

    /** True when the centre of pixel ([x], [y]) is inside the opaque mask (exactly the pixels that are fully replaced). */
    fun containsPixel(x: Int, y: Int): Boolean = normalizedRadius(x + 0.5f, y + 0.5f) <= 1f
}

/**
 * Pure-Kotlin face masking shared by every platform (identical output everywhere), through the bounded mask stage
 * ([MaskEngine], ADR 0013): every check, allocation and fill computation happens before the first pixel is written,
 * and the memory is reserved in full up front.
 *
 * Rules shared by all styles:
 * * Inside the mask (normalized radius r ≤ 1, see [MaskGeometry.normalizedRadius]) the colour is 100 % the fill.
 *   The soft edge is OUTWARD only: for 1 < r < 1 + feather the fill is blended into the photo with a smoothstep
 *   (at least a 1 px anti-aliasing band even when feather = 0). Inside the mask every pixel is fully opaque
 *   (alpha 255); in the soft edge the alpha moves towards 255 with the same weight as the colour, so the
 *   opacity never increases with r; beyond the soft edge nothing is changed.
 * * SOLID, GRADIENT_OVAL and SMOOTH_FILL never use the colour of a pixel that lies inside ANY face's mask (not only
 *   their own), so neither the face itself nor a neighbouring face leaks into the fill.
 * * Every fill is computed from the ORIGINAL pixels (nothing is written before the final copy), so overlapping faces
 *   do not feed each other's fills.
 * * The masks are composited smallest first ([drawOrder]): where masks overlap, the bigger mask is on top. Only pixels
 *   that two masks reach (inside or soft edge) depend on the order.
 */
internal object MaskPainter {
    /**
     * Where the mask for [face] goes (also used by UI overlays and by the protection metric).
     * Throws [CoreFailure.InvalidFaceBox] for a non-finite or inverted box.
     */
    fun maskFor(face: DetectedFace, config: MaskSettings): MaskGeometry {
        val r = face.rect
        if (!(r.left.isFinite() && r.top.isFinite() && r.right.isFinite() && r.bottom.isFinite())) {
            throw CoreFailure.InvalidFaceBox("non-finite coordinate")
        }
        if (r.right < r.left || r.bottom < r.top) throw CoreFailure.InvalidFaceBox("inverted edges")
        val w = max(0f, r.width)
        val h = max(0f, r.height)
        val g = MaskGeometry(
            cx = r.centerX,
            cy = r.centerY - config.shiftUp * h,
            rx = w * config.expandX / 2f,
            ry = h * config.expandY / 2f,
            shape = config.shape,
        )
        return if (config.rounded) g.copy(corner = cappedCorner(face, g, config.cornerRadius)) else g
    }

    /**
     * The corner radius in pixels of the rounded rectangle [g] for the face box of [face]: [fraction] × the shorter
     * half-side, capped so that the corner never reaches a pixel that overlaps the box. A pixel is fully opaque, for
     * every feather, when its centre is in the opaque core (gauge at most 1, [MaskGeometry.containsPixel]; the
     * feather lies outside it), and the pixel [x, x + 1] × [y, y + 1] overlaps the box with positive area only when
     * its centre lies less than [CAP_PIXEL_REACH] (half a pixel) outside the box on each axis. So the cap keeps the
     * box grown by half a pixel per side inside the core: the binding corner of that grown box is the one with the
     * smallest margins dx, dy to the mask's sides (with the fixed shift, a lower one); its corner arc passes outside
     * that corner when (r - dx)² + (r - dy)² <= r², i.e. r <= dx + dy + sqrt(2 dx dy). The margins are taken from the
     * float geometry as drawn, in double precision, less [CAP_PIXEL_REACH] and less [CAP_MARGIN_PX] plus
     * [CAP_MARGIN_REL] of the larger radius, so that the float evaluation of the mask pixels keeps every such pixel
     * centre inside the core. A margin at or below 0 gives square corners (0): then every pixel is as opaque as with
     * corner radius 0.
     */
    private fun cappedCorner(face: DetectedFace, g: MaskGeometry, fraction: Float): Float {
        val wanted = fraction * min(g.rx, g.ry)
        if (!(wanted > 0f)) return 0f
        val b = face.rect
        val cx = g.cx.toDouble()
        val cy = g.cy.toDouble()
        val rx = g.rx.toDouble()
        val ry = g.ry.toDouble()
        val margin = CAP_PIXEL_REACH + CAP_MARGIN_PX + CAP_MARGIN_REL * max(rx, ry)
        val dx = min(b.left.toDouble() - (cx - rx), (cx + rx) - b.right.toDouble()) - margin
        val dy = min(b.top.toDouble() - (cy - ry), (cy + ry) - b.bottom.toDouble()) - margin
        if (!(dx > 0.0 && dy > 0.0)) return 0f
        val rMax = dx + dy + sqrt(2.0 * dx * dy)
        val cap = floatAtOrBelow(rMax)
        return if (cap < wanted) cap else wanted
    }

    /**
     * How far outside the box the centre of a pixel that overlaps the box can lie, per axis: less than half a pixel
     * (the pixel [x, x + 1] overlaps [left, right] with positive area only when left - 0.5 < x + 0.5 < right + 0.5).
     */
    private const val CAP_PIXEL_REACH = 0.5

    /** Float margin of the corner cap: 0.05 px plus 1e-4 of the larger radius (as the part test's). */
    private const val CAP_MARGIN_PX = 0.05
    private const val CAP_MARGIN_REL = 1e-4

    /**
     * Apply [config] to every face in place. Fail closed: invalid boxes, masks or images throw a
     * [CoreFailure] before any pixel is read or written; a write that does not read back throws
     * [CoreFailure.WriteNotApplied] (the image must then be discarded).
     */
    fun apply(image: MutablePixelImage, faces: List<DetectedFace>, config: MaskSettings) {
        applyMasks(image, faces.map { maskFor(it, config) }, config)
    }

    /**
     * Apply [config] to explicit masks (e.g. masks drawn or edited by the user), composited in [drawOrder].
     * [MaskSettings.shape] is ignored. [checkCancelled] is called during the computation (it throws to stop, before
     * anything is written). Synthetic on the JVM and Android ([HiddenFromJava]), as it takes the [StageSeams].
     */
    @HiddenFromJava
    fun applyMasks(
        image: MutablePixelImage,
        masks: List<MaskGeometry>,
        config: MaskSettings,
        checkCancelled: () -> Unit = {},
        seams: StageSeams = StageSeams(),
    ) {
        MaskEngine.apply(image, drawOrder(masks), config, checkCancelled, seams)
    }

    /**
     * The order in which [masks] are composited: smallest first, so that where masks overlap the bigger mask is drawn
     * over the smaller one (a small mask never draws its soft edge or fill over a bigger mask's inside). The size is
     * the area of the opaque mask as drawn ([drawnArea]). Masks of the same size keep their order (stable sort). Every
     * mask's inside stays opaque in any order, and every fill is computed from the original pixels, so the order only
     * decides pixels that two masks reach.
     */
    fun drawOrder(masks: List<MaskGeometry>): List<MaskGeometry> =
        if (masks.size < 2) masks else masks.sortedWith(byDrawnArea)

    /**
     * The area in square pixels of [g]'s opaque mask as the stage draws it (radii below [PreparedMask.MIN_RADIUS]
     * raised to it): π·(rx·ry) for an ellipse, 4·rx·ry for a rectangle, 4·rx·ry - (4 - π)·r² for a rectangle with
     * corner radius r. NaN for a mask the stage rejects.
     */
    fun drawnArea(g: MaskGeometry): Double {
        val rx = max(g.rx, PreparedMask.MIN_RADIUS).toDouble()
        val ry = max(g.ry, PreparedMask.MIN_RADIUS).toDouble()
        if (g.shape == MaskShape.ELLIPSE) return PI * (rx * ry)
        if (!(g.corner > 0f)) return 4.0 * rx * ry
        val c = g.corner.toDouble()
        return 4.0 * rx * ry - (4.0 - PI) * (c * c)
    }

    /** Ascending [drawnArea] (a total order: NaN last); no boxing. */
    private val byDrawnArea = Comparator<MaskGeometry> { a, b -> drawnArea(a).compareTo(drawnArea(b)) }
}

/**
 * The normalised radius of the offset ([dx], [dy]) from a mask's centre, divided by its radii: 1 on the boundary,
 * below 1 inside. Ellipse: sqrt(dx² + dy²); rectangle: max(|dx|, |dy|), unchanged; rectangle with rounded corners
 * ([rhoX] and [rhoY] > 0: the corner radius divided by each radius, from [cornerRatio]): its gauge function
 * ([roundedRadius]). Every place that decides "inside" or computes a fill radius calls this, with the same float
 * inputs, so the decision is the same everywhere.
 */
internal fun shapeRadius(dx: Float, dy: Float, ellipse: Boolean, rhoX: Float, rhoY: Float): Float = when {
    ellipse -> sqrt(dx * dx + dy * dy)
    rhoX > 0f && rhoY > 0f -> roundedRadius(abs(dx), abs(dy), rhoX, rhoY)
    else -> max(abs(dx), abs(dy))
}

/** The corner radius [corner] in units of the radius [r] (0 for an ellipse or square corners). */
internal fun cornerRatio(ellipse: Boolean, corner: Float, r: Float): Float =
    if (ellipse || !(corner > 0f)) 0f else corner / r

/**
 * The gauge function of the rounded rectangle with half-sides 1 and corner radii [rhoX], [rhoY] (normalised: an
 * elliptical corner arc) at the point ([ax], [ay]) >= 0: the scale λ at which the point lies on the boundary of λ·R.
 * λ <= 1 is the rounded rectangle itself; the outward soft edge and the fills follow its scaled copies.
 *
 * With m = max(ax, ay) (the rectangle's gauge, a lower bound): outside the corner zone (ax <= m (1 - rhoX) or
 * ay <= m (1 - rhoY)) the gauge is m. In the corner zone λ solves
 * ((ax - λ(1 - rhoX)) / rhoX)² + ((ay - λ(1 - rhoY)) / rhoY)² = λ², computed without cancellation as
 * λ = g / (b + rhoX rhoY sqrt(g - e²)) with g = (ax rhoY)² + (ay rhoX)², b = (1 - rhoX) ax rhoY² + (1 - rhoY) ay rhoX²
 * and e = (1 - rhoX) ay - (1 - rhoY) ax (double precision). A result that is not a finite number above m gives m:
 * the rectangle's gauge, which only adds masking.
 */
internal fun roundedRadius(ax: Float, ay: Float, rhoX: Float, rhoY: Float): Float {
    val m = max(ax, ay)
    if (!(ax > m * (1f - rhoX) && ay > m * (1f - rhoY))) return m
    val x = ax.toDouble()
    val y = ay.toDouble()
    val px = rhoX.toDouble()
    val py = rhoY.toDouble()
    val qx = 1.0 - px
    val qy = 1.0 - py
    val xs = x * py
    val ys = y * px
    val g = xs * xs + ys * ys
    val b = qx * x * py * py + qy * y * px * px
    val e = qx * y - qy * x
    val lambda = (g / (b + px * py * sqrt(max(0.0, g - e * e)))).toFloat()
    return if (lambda > m && lambda.isFinite()) lambda else m
}

/**
 * The largest float at or below [v], or 0 when that is not a positive finite float (v at or below 0, NaN, infinite,
 * below the smallest float, or above the largest): a corner radius from here is then 0 (square corners, the full
 * rectangle), never NaN or infinite. Common code has no Float.nextDown; for a positive finite float the next one below
 * is its bit pattern minus 1, and the guards keep that step away from +0f (whose bit pattern minus 1 is a NaN).
 */
internal fun floatAtOrBelow(v: Double): Float {
    if (!(v > 0.0) || v.isInfinite()) return 0f
    var f = v.toFloat()
    if (f > 0f && f.isFinite() && f.toDouble() > v) f = Float.fromBits(f.toBits() - 1)
    return if (f > 0f && f.isFinite() && f.toDouble() <= v) f else 0f
}
