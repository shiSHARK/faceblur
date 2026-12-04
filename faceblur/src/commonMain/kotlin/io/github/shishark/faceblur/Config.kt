// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.mask.MaskSettings
import kotlin.jvm.JvmOverloads

/**
 * Cooperative cancellation for one call. FaceBlur reads [isCancellationRequested] before detection, between detector
 * passes, during long loops over many detections (at very low score thresholds) and immediately before writing masks;
 * see [FaceMaskException.Cancelled] for what the image looks like then. A pass already inside the runtime is not
 * interrupted.
 */
public interface CancellationToken {
    /** True once the caller wants the call to stop. */
    public val isCancellationRequested: Boolean
}

/**
 * How masks look. Every style is opaque and the colour must be opaque. Masks are 1.6 times the face box width and 1.8
 * times its height by default; they can be made larger (up to 3.0) and, since 0.1.3, smaller than the default down to
 * 1.2 × 1.2.
 *
 * Below the default 1.6 × 1.8 a mask can leave forehead, chin, ears or hair visible. At 1.2 × 1.2 an
 * [MaskShape.ELLIPSE] leaves the corners of the detected face box uncovered; a [MaskShape.RECTANGLE] covers the whole
 * box. Lower the expansion only after checking your photos with faceblur-eval; for detected faces the expansion is the
 * larger of this value and the profile's [DetectorProfile.minMaskExpandX] / [DetectorProfile.minMaskExpandY], so those
 * must be lowered as well.
 *
 * Since 0.1.3 a [MaskShape.RECTANGLE] can have rounded corners ([cornerRadius]); the constructor that takes it is the
 * one with [cornerRadius] as its last, required parameter (Java: [Builder.cornerRadius]).
 *
 * @throws FaceMaskException.InvalidConfiguration when a value is outside its range (the exception names it).
 */
public class MaskingConfig
@Throws(FaceMaskException::class)
constructor(
    style: MaskStyle = MaskStyle.GRADIENT_OVAL,
    shape: MaskShape = MaskShape.ELLIPSE,
    expandX: Float = DEFAULT_EXPAND_X,
    expandY: Float = DEFAULT_EXPAND_Y,
    feather: Float = DEFAULT_FEATHER,
    color: Int = DEFAULT_COLOR,
    cornerRadius: Float,
) {
    /**
     * The configuration without rounded corners ([cornerRadius] 0), with the parameters of 0.1.2 and earlier.
     *
     * @throws FaceMaskException.InvalidConfiguration when a value is outside its range (the exception names it).
     */
    @JvmOverloads
    @Throws(FaceMaskException::class)
    public constructor(
        style: MaskStyle = MaskStyle.GRADIENT_OVAL,
        shape: MaskShape = MaskShape.ELLIPSE,
        expandX: Float = DEFAULT_EXPAND_X,
        expandY: Float = DEFAULT_EXPAND_Y,
        feather: Float = DEFAULT_FEATHER,
        color: Int = DEFAULT_COLOR,
    ) : this(style, shape, expandX, expandY, feather, color, 0f)

    /** Fill of the mask; every style is opaque. Default [MaskStyle.GRADIENT_OVAL]. */
    public val style: MaskStyle = style

    /** Outline of the mask. Default [MaskShape.ELLIPSE]. */
    public val shape: MaskShape = shape

    /**
     * Mask width as a multiple of the face box width: 1.2 to 3.0, default 1.6. Below the default a mask can leave
     * parts of a face visible.
     */
    public val expandX: Float = expandX

    /**
     * Mask height as a multiple of the face box height: 1.2 to 3.0, default 1.8. Below the default a mask can leave
     * parts of a face visible.
     */
    public val expandY: Float = expandY

    /** Width of the soft edge outside the opaque mask, as a fraction of the radius: 0 to 0.5 (default 0.10). */
    public val feather: Float = feather

    /** Colour of [MaskStyle.SOLID] and of the centre of [MaskStyle.GRADIENT_OVAL]; alpha byte must be 0xFF. */
    public val color: Int = color

    /**
     * Rounds the corners of [MaskShape.RECTANGLE] masks: the corner radius as a fraction of the mask's shorter
     * half-side, 0 to 1 (default 0, square corners; 1 gives a fully rounded short side). The library reduces the
     * radius of a mask where needed so that the corner never cuts into the detected face box: every pixel that
     * overlaps the box, even by a fraction of a pixel, is exactly as opaque as with square corners. The mask never
     * covers less than [MaskShape.ELLIPSE] with the same expansion. Ignored for [MaskShape.ELLIPSE] (kept as given,
     * drawn as 0). A given -0 is stored as 0. Since 0.1.3.
     */
    public val cornerRadius: Float = if (cornerRadius == 0f) 0f else cornerRadius

    init {
        requireRange("expandX", expandX, MIN_EXPAND, MAX_EXPAND)
        requireRange("expandY", expandY, MIN_EXPAND, MAX_EXPAND)
        requireRange("feather", feather, 0f, MAX_FEATHER)
        val opaque = color ushr 24 == 0xFF
        if (!opaque) throw FaceMaskException.InvalidConfiguration("color", "an opaque colour (alpha 0xFF)")
        requireRange("cornerRadius", cornerRadius, 0f, MAX_CORNER_RADIUS)
    }

    /** The renderer settings; the fixed constants are the measured configuration (ADR 0002 decision 10). */
    internal fun toSettings(): MaskSettings = MaskSettings(
        style = style,
        shape = shape,
        expandX = expandX,
        expandY = expandY,
        feather = feather,
        color = color,
        cornerRadius = cornerRadius,
    )

    /**
     * This masking with the expansion raised per axis to at least [minX] / [minY] (a model profile's minimum): this
     * instance itself when it is already at least that on both axes.
     */
    internal fun atLeast(minX: Float, minY: Float): MaskingConfig = if (expandX >= minX && expandY >= minY) {
        this
    } else {
        MaskingConfig(style, shape, maxOf(expandX, minX), maxOf(expandY, minY), feather, color, cornerRadius)
    }

    /** True when [other] is a [MaskingConfig] with the same values. */
    override fun equals(other: Any?): Boolean = other is MaskingConfig &&
        style == other.style &&
        shape == other.shape &&
        expandX.toBits() == other.expandX.toBits() &&
        expandY.toBits() == other.expandY.toBits() &&
        feather.toBits() == other.feather.toBits() &&
        color == other.color &&
        cornerRadius.toBits() == other.cornerRadius.toBits()

    /** Hash code consistent with [equals] (the 0.1.2 value when [cornerRadius] is 0). */
    override fun hashCode(): Int {
        val h = listOf(style, shape, expandX.toBits(), expandY.toBits(), feather.toBits(), color).hashCode()
        return if (cornerRadius.toBits() == 0) h else 31 * h + cornerRadius.toBits()
    }

    /** Debug text with every value. */
    override fun toString(): String =
        "MaskingConfig(style=$style, shape=$shape, expandX=$expandX, expandY=$expandY, feather=$feather, " +
            "color=0x${color.toUInt().toString(16).uppercase()}, cornerRadius=$cornerRadius)"

    /** Builder for Java callers; starts from the defaults. */
    public class Builder {
        private var style = MaskStyle.GRADIENT_OVAL
        private var shape = MaskShape.ELLIPSE
        private var expandX = DEFAULT_EXPAND_X
        private var expandY = DEFAULT_EXPAND_Y
        private var feather = DEFAULT_FEATHER
        private var color = DEFAULT_COLOR
        private var cornerRadius = 0f

        /** Sets [MaskingConfig.style]. */
        public fun style(value: MaskStyle): Builder = apply { style = value }

        /** Sets [MaskingConfig.shape]. */
        public fun shape(value: MaskShape): Builder = apply { shape = value }

        /** Sets [MaskingConfig.expandX]. */
        public fun expandX(value: Float): Builder = apply { expandX = value }

        /** Sets [MaskingConfig.expandY]. */
        public fun expandY(value: Float): Builder = apply { expandY = value }

        /** Sets [MaskingConfig.feather]. */
        public fun feather(value: Float): Builder = apply { feather = value }

        /** Sets [MaskingConfig.color]. */
        public fun color(value: Int): Builder = apply { color = value }

        /** Sets [MaskingConfig.cornerRadius] (since 0.1.3). */
        public fun cornerRadius(value: Float): Builder = apply { cornerRadius = value }

        /** Builds and validates the configuration. */
        @Throws(FaceMaskException::class)
        public fun build(): MaskingConfig = MaskingConfig(style, shape, expandX, expandY, feather, color, cornerRadius)
    }

    private companion object {
        const val DEFAULT_EXPAND_X = 1.6f
        const val DEFAULT_EXPAND_Y = 1.8f
        const val DEFAULT_FEATHER = 0.10f
        const val DEFAULT_COLOR = 0xFF7F7F7F.toInt()
        const val MIN_EXPAND = MaskSettings.MIN_EXPAND
        const val MAX_EXPAND = 3.0f
        const val MAX_FEATHER = 0.5f
        const val MAX_CORNER_RADIUS = 1f
    }
}

/**
 * Settings of one [FaceMasker]: how masks look ([masking]), the ONNX Runtime worker threads ([onnxThreads]) and the
 * opt-in [largeFaceTileSkip] (off by default; it weakens protection). The library's own detection rules (tiling,
 * merging, NMS, mask shift) are fixed and not exposed; the model, its profile and its score threshold are the app's
 * ([DetectorModel]).
 *
 * @throws FaceMaskException.InvalidConfiguration when a value is outside its range (the exception names it).
 */
public class FaceMaskerConfig
@Throws(FaceMaskException::class)
constructor(
    /** Mask appearance; default [MaskingConfig]. */
    public val masking: MaskingConfig = MaskingConfig(),
    /**
     * ONNX Runtime worker threads: 0 (automatic, the default) to 4. They are split over the masker's two runtime
     * sessions (detection runs two passes at a time): 0 gives each session 2 threads; otherwise the first session
     * gets half of [onnxThreads] rounded up and the second the rest, so 1 keeps a single session with one thread.
     */
    public val onnxThreads: Int = 0,
    /**
     * Opt-in, **weakens protection**: skip the tile passes when the whole-photo pass finds one large face (see
     * [LargeFaceTileSkip] for what is lost); `null` (off) by default. When it triggers, faces that only the tile passes
     * would find, such as people in the background, stay unmasked; every result reports it
     * ([Detection.tilePassesSkipped] and the warning `TILES_SKIPPED_LARGE_FACE`), so show it to the user. Its
     * [LargeFaceTileSkip.minScore] must be at least the profile's [DetectorProfile.scoreThreshold], checked when the
     * [FaceMasker] is created.
     */
    public val largeFaceTileSkip: LargeFaceTileSkip?,
) {
    /** The settings without [largeFaceTileSkip] (off), as in 0.1.2. */
    @JvmOverloads
    @Throws(FaceMaskException::class)
    public constructor(
        masking: MaskingConfig = MaskingConfig(),
        onnxThreads: Int = 0,
    ) : this(masking, onnxThreads, null)

    init {
        val inRange = onnxThreads in 0..MAX_THREADS
        if (!inRange) throw FaceMaskException.InvalidConfiguration("onnxThreads", "0..$MAX_THREADS")
    }

    /** True when [other] is a [FaceMaskerConfig] with the same values. */
    override fun equals(other: Any?): Boolean = other is FaceMaskerConfig &&
        masking == other.masking &&
        onnxThreads == other.onnxThreads &&
        largeFaceTileSkip == other.largeFaceTileSkip

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int {
        val base = 31 * masking.hashCode() + onnxThreads
        return if (largeFaceTileSkip == null) base else 31 * base + largeFaceTileSkip.hashCode()
    }

    /** Debug text with every value. */
    override fun toString(): String =
        "FaceMaskerConfig(masking=$masking, onnxThreads=$onnxThreads, largeFaceTileSkip=$largeFaceTileSkip)"

    /** Builder for Java callers; starts from the defaults. */
    public class Builder {
        private var masking = MaskingConfig()
        private var onnxThreads = 0
        private var largeFaceTileSkip: LargeFaceTileSkip? = null

        /** Sets [FaceMaskerConfig.masking]. */
        public fun masking(value: MaskingConfig): Builder = apply { masking = value }

        /** Sets [FaceMaskerConfig.onnxThreads]. */
        public fun onnxThreads(value: Int): Builder = apply { onnxThreads = value }

        /**
         * Sets [FaceMaskerConfig.largeFaceTileSkip] (opt-in, weakens protection; `null` turns it off, the default).
         */
        public fun largeFaceTileSkip(value: LargeFaceTileSkip?): Builder = apply { largeFaceTileSkip = value }

        /** Builds and validates the configuration. */
        @Throws(FaceMaskException::class)
        public fun build(): FaceMaskerConfig = FaceMaskerConfig(masking, onnxThreads, largeFaceTileSkip)
    }

    private companion object {
        const val MAX_THREADS = 4
    }
}

private fun requireRange(parameter: String, value: Float, min: Float, max: Float) {
    if (!(value >= min && value <= max)) throw FaceMaskException.InvalidConfiguration(parameter, "$min..$max")
}
