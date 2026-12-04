// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.PartCover
import io.github.shishark.faceblur.filemode.ImageFingerprint

/**
 * Time spent in each step of one call, in milliseconds. `null` means the call did not perform that step (in-memory
 * calls never decode or encode; [gcMs] is reported on iOS only). [totalMs] is the call's own work; the wall time a
 * caller sees is `totalMs` plus `gcMs` (if any) plus wrapper overhead, so performance measurements use a wall clock.
 */
public class Timings internal constructor(
    /**
     * Decoding the source file (file mode only): opening it, reading its header, the target pre-check of `maskFile`,
     * decoding the pixels with the orientation applied and, where a plan is bound or checked, the fingerprint of the
     * decoded pixels.
     */
    public val decodeMs: Double?,
    /**
     * Scaling the masked image down to a smaller output (file mode only); `null` when the call did not scale. The
     * orientation is applied while decoding (part of [decodeMs]).
     */
    public val orientScaleMs: Double?,
    /** Detection, all passes; 0 when the call did not detect (applying a plan). */
    public val detectMs: Double,
    /**
     * Detector passes: 1 global pass plus one per tile; 0 when the call did not detect. When the opt-in
     * [FaceMaskerConfig.largeFaceTileSkip] skipped the tile passes, only the global pass ran and this is 1
     * (see [Detection.tilePassesSkipped]).
     */
    public val passes: Int,
    /** Writing the masks; 0 when the call wrote none (detect only). */
    public val maskMs: Double,
    /** Encoding the output, rebuilding and checking it (file mode only; `null` for `detectFile`). */
    public val encodeMs: Double?,
    /** The call's own work. */
    public val totalMs: Double,
    /** Garbage collection after the call (iOS only). */
    public val gcMs: Double?,
) {
    /** True when [other] is a [Timings] with the same values. */
    override fun equals(other: Any?): Boolean = other is Timings &&
        decodeMs == other.decodeMs &&
        orientScaleMs == other.orientScaleMs &&
        detectMs == other.detectMs &&
        passes == other.passes &&
        maskMs == other.maskMs &&
        encodeMs == other.encodeMs &&
        totalMs == other.totalMs &&
        gcMs == other.gcMs

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int =
        listOf(decodeMs, orientScaleMs, detectMs, passes, maskMs, encodeMs, totalMs, gcMs).hashCode()

    /** Debug text with every value. */
    override fun toString(): String =
        "Timings(decodeMs=$decodeMs, orientScaleMs=$orientScaleMs, detectMs=$detectMs, passes=$passes, " +
            "maskMs=$maskMs, encodeMs=$encodeMs, totalMs=$totalMs, gcMs=$gcMs)"
}

/**
 * Result of detection: the faces found in an image of [width] × [height] pixels, in that image's pixel coordinates
 * (top-left origin). Nothing was written to the image.
 *
 * A detection from `detectFile` is bound to the decoded pixels of the file (file mode): the plans built from it
 * ([toMaskPlan]) carry that binding, and `maskFile` refuses them for a file whose pixels changed since
 * ([FaceMaskException.SourceChanged]). The binding is not part of [equals], [hashCode] or [toString]. A detection from
 * the in-memory `detect` has no file binding; it records the view of the pixels it read (the orientation of an iOS
 * buffer wrapper, upright for every other image), and its plans are applied only through the same view (see
 * [FaceMasker.applyMasks]).
 */
public class Detection private constructor(
    /** Width of the analysed image in pixels. */
    public val width: Int,
    /** Height of the analysed image in pixels. */
    public val height: Int,
    faces: List<FaceBox>,
    /** Time per step. */
    public val timings: Timings,
    /** True when the source carried an HDR gain map (Android 14+ file mode only; always false here). */
    public val hasGainMap: Boolean,
    /**
     * The [MaskingConfig] of the [FaceMasker] that produced this detection, with the expansion raised to the model
     * profile's minimum where that is larger; [toMaskPlan] uses it.
     */
    public val masking: MaskingConfig,
    warnings: List<String>,
    /**
     * Part masks of merged faces (internal; drawn by [toMaskPlan]), grouped by face in face order; covered parts are
     * drawn only below the default expansion.
     */
    internal val parts: List<FacePart>,
    /** Indexes into [faces] of the faces drawn as one rectangle cover (internal; drawn by [toMaskPlan]). */
    internal val covers: Set<Int>,
    /**
     * Width of the image a file-mode call writes for this source and these options: equal to [width] in in-memory
     * mode, smaller after `detectFile` when `FileOptions.maxOutputLongSide` scales the output down. Coordinates and
     * the plan stay in pixels of [width] × [height]; a preview of the output maps them with `outputWidth / width`.
     */
    public val outputWidth: Int,
    /** Height of the image a file-mode call writes; equal to [height] in in-memory mode (see [outputWidth]). */
    public val outputHeight: Int,
    /** The binding to the decoded file (file mode only; ADR 0015 decision 6). Synthetic on the JVM and Android. */
    @get:HiddenFromJava internal val fingerprint: ImageFingerprint?,
    /**
     * The view of the pixels the in-memory `detect` read ([PlanView.viewOf]); `null` in file mode. Synthetic on the
     * JVM and Android.
     */
    @get:HiddenFromJava internal val view: Int?,
    /**
     * True when this call skipped the tile passes because the whole-photo pass found a large face: the opt-in
     * [FaceMaskerConfig.largeFaceTileSkip] triggered, [Timings.passes] is 1 and [warnings] holds
     * `TILES_SKIPPED_LARGE_FACE`. Faces that only the tile passes would find (for example people in the background)
     * were not searched for and may be unmasked: show this to the user. False when the option is off, when the image
     * needed no tiles and when it did not trigger.
     */
    public val tilePassesSkipped: Boolean,
    /**
     * Covered parts the merge did not keep (internal): faces plus every part would exceed the mask limit, so a
     * masking below the default on an axis cannot be drawn ([toMaskPlan] then throws).
     */
    internal val omittedCoveredParts: Int,
    /**
     * Of [omittedCoveredParts], the conditional ones ([FacePart.conditional]; internal): a RECTANGLE masking with
     * rounded corners cannot be drawn either ([toMaskPlan] then throws).
     */
    internal val omittedConditionalParts: Int,
    /** The model profile's minimum expansion per axis (internal; [toMaskPlan] raises every masking to it). */
    internal val minExpandX: Float,
    /** See [minExpandX]. */
    internal val minExpandY: Float,
) {
    /** A detection without a file binding (in-memory mode with [view], and file mode before [boundTo]). */
    internal constructor(
        width: Int,
        height: Int,
        faces: List<FaceBox>,
        timings: Timings,
        hasGainMap: Boolean,
        masking: MaskingConfig,
        warnings: List<String>,
        parts: List<FacePart> = emptyList(),
        covers: Set<Int> = emptySet(),
        outputWidth: Int = width,
        outputHeight: Int = height,
        view: Int? = null,
        tilePassesSkipped: Boolean = false,
        omittedCoveredParts: Int = 0,
        omittedConditionalParts: Int = 0,
        minExpandX: Float,
        minExpandY: Float,
    ) : this(
        width,
        height,
        faces,
        timings,
        hasGainMap,
        masking,
        warnings,
        parts,
        covers,
        outputWidth,
        outputHeight,
        null,
        view,
        tilePassesSkipped,
        omittedCoveredParts,
        omittedConditionalParts,
        minExpandX,
        minExpandY,
    )

    /**
     * This detection bound to [fingerprint], the decoded image of `detectFile` (ADR 0015 decision 6). Synthetic on the
     * JVM and Android ([HiddenFromJava]), so Java code cannot bind a detection to anything.
     */
    @HiddenFromJava
    internal fun boundTo(fingerprint: ImageFingerprint): Detection = copy(fingerprint = fingerprint)

    /**
     * This detection with [hasGainMap] true (the Android `detect(bitmap)` of a bitmap with an HDR gain map); every
     * other value, the view binding included, is kept. Synthetic on the JVM and Android ([HiddenFromJava]).
     */
    @HiddenFromJava
    internal fun withGainMap(): Detection = copy(hasGainMap = true)

    /**
     * The one place that copies a detection: every value is carried over unless given, so a value added later cannot
     * be dropped by one of the copies ([boundTo], [withGainMap]).
     */
    private fun copy(
        hasGainMap: Boolean = this.hasGainMap,
        fingerprint: ImageFingerprint? = this.fingerprint,
    ): Detection = Detection(
        width,
        height,
        faces,
        timings,
        hasGainMap,
        masking,
        warnings,
        parts,
        covers,
        outputWidth,
        outputHeight,
        fingerprint,
        view,
        tilePassesSkipped,
        omittedCoveredParts,
        omittedConditionalParts,
        minExpandX,
        minExpandY,
    )

    /**
     * Non-blocking warning codes of this call, usually empty; read-only. `SMALL_INPUT` (0.1.0, for this call's working
     * size, the long side of the analysed image): medium-size faces may be missed between the tile passes and the
     * whole-photo pass; measure with faceblur-eval. `TILES_SKIPPED_LARGE_FACE` (0.1.3): the opt-in
     * [FaceMaskerConfig.largeFaceTileSkip] skipped the tile passes ([tilePassesSkipped]), so smaller faces may be
     * unmasked; show it to the user. New codes may be added in any release.
     */
    public val warnings: List<String> = warnings.readOnly()

    /**
     * The detected faces (final merged boxes, one per face), in pixels of the analysed image; read-only. The mask
     * plan ([toMaskPlan]) can hold more masks than this list has faces (part masks).
     */
    public val faces: List<FaceBox> = faces.readOnly()

    /**
     * The plan built with [masking]: exactly what `maskInPlace` would write. It holds one mask per face and, for a
     * face that crosses a tile border, may hold part masks of that face right after the face's own mask: earlier,
     * smaller states of the merged box whose masks stick out of the face's mask. They keep the rule that a lower
     * score threshold never removes or shrinks a mask, so a plan can hold more masks than [faces] has entries. An
     * editor that removes one face's mask should remove its part masks too; [Mask.fromFace] alone builds only the
     * face's own mask.
     *
     * A face whose box grew in more than 32 merge steps (usually only at very low score thresholds or with unusual
     * model output) gets no part masks: it is covered by one [MaskShape.RECTANGLE] mask, whatever shape [masking]
     * asks for. The rectangle holds the face's expanded mask and every earlier state, snapped outwards to whole
     * pixels; it is about 27 % larger than the face's ellipse.
     *
     * After `detectFile` the plan is bound to the file's decoded pixels: `maskFile` accepts it (also edited with
     * [MaskPlan.withMasks]) only for the same, unchanged pixels. After the in-memory `detect` the plan is bound to the
     * view the detection read: [FaceMasker.applyMasks] accepts it (also edited) only through the same view.
     */
    @Throws(FaceMaskException::class)
    public fun toMaskPlan(): MaskPlan = toMaskPlan(masking)

    /**
     * The plan built with another [masking] on purpose; the same masks as [toMaskPlan], part masks included, and the
     * same binding. As for every mask of a detected face, the expansion per axis is the larger of [masking]'s and the
     * model profile's minimum ([DetectorProfile.minMaskExpandX], [DetectorProfile.minMaskExpandY]); style, shape,
     * feather, colour and corner radius come from [masking]. Changed in 0.1.3: before, [masking] was used as it was, so
     * a masking below the profile's minimum now gets the larger mask of that minimum. With an expansion smaller than
     * the default 1.6 × 1.8 on either axis, a merged face can get more part masks than with the default: earlier states
     * whose masks lie inside the face's mask only at the default size and above are added then. A
     * [MaskShape.RECTANGLE] masking with rounded corners ([MaskingConfig.cornerRadius] > 0) can add part masks too, at
     * any expansion: earlier states whose masks are not proven to lie inside the face's mask once the corners are
     * rounded. Such a plan can exceed the limit of 65,536 masks that the detection's own plan keeps.
     *
     * @throws FaceMaskException.InvalidConfiguration (`masks`) when the plan would hold more than 65,536 masks.
     */
    @Throws(FaceMaskException::class)
    public fun toMaskPlan(masking: MaskingConfig): MaskPlan {
        // The profile's minimum applies to every mask of a detected face (unchanged when the masking is at least it).
        val effective = masking.atLeast(minExpandX, minExpandY)
        // Below the default expansion the part test's answer does not apply: every part is drawn. With rounded corners
        // the parts whose containment is proven for ellipses only are drawn too (FacePart.drawnWith).
        val allParts = !PartCover.holdsFor(effective.expandX, effective.expandY)
        val rounded = effective.shape == MaskShape.RECTANGLE && effective.cornerRadius > 0f
        val missing = if (allParts) {
            omittedCoveredParts
        } else if (rounded) {
            omittedConditionalParts
        } else {
            0
        }
        if (missing > 0) {
            // The merge did not keep these covered parts because faces plus the parts exceed the limit: refuse as the
            // plan would.
            val count = faces.size.toLong() + parts.count { it.drawnWith(effective) } + missing
            throw FaceMaskException.InvalidConfiguration("masks", MaskLimitText.planCount(count))
        }
        val masks = ArrayList<Mask>(faces.size + parts.size)
        var p = 0
        for ((i, face) in faces.withIndex()) {
            masks += if (i in covers) Mask.cover(face, effective) else Mask.fromFace(face, effective)
            while (p < parts.size && parts[p].face == i) {
                val part = parts[p++]
                if (part.drawnWith(effective)) masks += Mask.fromFace(part.box, effective)
            }
        }
        return MaskPlan.bound(width, height, masks, fingerprint, view)
    }

    /** True when [other] is a [Detection] with the same values (the file binding is not compared). */
    override fun equals(other: Any?): Boolean = other is Detection &&
        width == other.width &&
        height == other.height &&
        faces == other.faces &&
        timings == other.timings &&
        hasGainMap == other.hasGainMap &&
        masking == other.masking &&
        warnings == other.warnings &&
        parts == other.parts &&
        covers == other.covers &&
        outputWidth == other.outputWidth &&
        outputHeight == other.outputHeight &&
        tilePassesSkipped == other.tilePassesSkipped &&
        omittedCoveredParts == other.omittedCoveredParts &&
        omittedConditionalParts == other.omittedConditionalParts &&
        minExpandX == other.minExpandX &&
        minExpandY == other.minExpandY

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int = listOf(
        width,
        height,
        faces,
        timings,
        hasGainMap,
        masking,
        warnings,
        parts,
        covers,
        outputWidth,
        outputHeight,
        tilePassesSkipped,
    ).hashCode()

    /** Debug text with the sizes, the number of faces and the timings (no coordinates). */
    override fun toString(): String = "Detection(width=$width, height=$height, outputWidth=$outputWidth, " +
        "outputHeight=$outputHeight, faces=${faces.size}, timings=$timings, tilePassesSkipped=$tilePassesSkipped)"
}

/**
 * Result of writing masks into an image of [width] × [height] pixels. Every mask in [masks] was written fully opaque.
 */
public class MaskResult internal constructor(
    /** Width of the masked image in pixels. */
    public val width: Int,
    /** Height of the masked image in pixels. */
    public val height: Int,
    /** Faces detected by this call (`maskInPlace`); empty when a given plan was applied (`applyMasks`). */
    public val faces: List<FaceBox>,
    /**
     * The masks that were written, in the plan's order (where masks overlap, the bigger one is drawn on top: see
     * [MaskPlan.masks]). After detection (`maskInPlace`) these are the face masks and the part masks of merged faces,
     * so there can be more masks than [faces] (see [Detection.toMaskPlan]).
     */
    public val masks: List<Mask>,
    /** Time per step. */
    public val timings: Timings,
    /** True when an HDR gain map was removed (Android 14+ only; always false here). */
    public val gainMapRemoved: Boolean,
    warnings: List<String>,
    /**
     * True when this call's detection skipped the tile passes because of a large face (the opt-in
     * [FaceMaskerConfig.largeFaceTileSkip]; see [Detection.tilePassesSkipped]): smaller faces may be unmasked, show it
     * to the user. Always false when a given plan was applied.
     */
    public val tilePassesSkipped: Boolean,
) {
    /**
     * Non-blocking warning codes of this call, usually empty; always empty when no detection ran (a given plan was
     * applied). See [Detection.warnings]. Read-only.
     */
    public val warnings: List<String> = warnings.readOnly()

    /** True when [other] is a [MaskResult] with the same values. */
    override fun equals(other: Any?): Boolean = other is MaskResult &&
        width == other.width &&
        height == other.height &&
        faces == other.faces &&
        masks == other.masks &&
        timings == other.timings &&
        gainMapRemoved == other.gainMapRemoved &&
        warnings == other.warnings &&
        tilePassesSkipped == other.tilePassesSkipped

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int =
        listOf(width, height, faces, masks, timings, gainMapRemoved, warnings, tilePassesSkipped).hashCode()

    /** Debug text with the size, the counts and the timings (no coordinates). */
    override fun toString(): String = "MaskResult(width=$width, height=$height, faces=${faces.size}, " +
        "masks=${masks.size}, timings=$timings, tilePassesSkipped=$tilePassesSkipped)"
}

/**
 * Result of a file-mode `maskFile` call: the masked JPEG was written to the target, [outputBytes] bytes, rebuilt from
 * pixels with no source metadata except what `FileOptions.metadata` names.
 *
 * Three sizes, all with the orientation applied: the source ([sourceWidth] × [sourceHeight], before any scaling), the
 * working image that detection and masking ran on ([width] × [height]; the coordinates of [faces] and [masks] refer to
 * it, and a plan for `maskFile` must have this size) and the written file ([outputWidth] × [outputHeight]). The file
 * was scaled when the output size differs from the source size.
 */
public class FileResult internal constructor(
    /** Width of the working image in pixels (detection, masks and coordinates). */
    public val width: Int,
    /** Height of the working image in pixels. */
    public val height: Int,
    /** Width of the source in pixels, orientation applied, before any scaling. */
    public val sourceWidth: Int,
    /** Height of the source in pixels, orientation applied, before any scaling. */
    public val sourceHeight: Int,
    /** Width of the written file in pixels. */
    public val outputWidth: Int,
    /** Height of the written file in pixels. */
    public val outputHeight: Int,
    /** Size of the written file in bytes. */
    public val outputBytes: Long,
    faces: List<FaceBox>,
    masks: List<Mask>,
    /** Time per step. */
    public val timings: Timings,
    /** True when the source carried an HDR gain map; it was not written (Android 14+ only; otherwise false). */
    public val gainMapRemoved: Boolean,
    warnings: List<String>,
    /**
     * True when this call's detection skipped the tile passes because of a large face (the opt-in
     * [FaceMaskerConfig.largeFaceTileSkip]; see [Detection.tilePassesSkipped]): smaller faces may be unmasked, show it
     * to the user. Always false when a given plan was applied and for [PlanMasker].
     */
    public val tilePassesSkipped: Boolean,
) {
    /**
     * Faces detected by this call, in pixels of the working image; empty when a given plan was applied. Read-only.
     */
    public val faces: List<FaceBox> = faces.readOnly()

    /**
     * The masks that were written, in the plan's order, in pixels of the working image (see [MaskResult.masks]);
     * read-only.
     */
    public val masks: List<Mask> = masks.readOnly()

    /** Non-blocking warning codes for this call's working size, usually empty (see [Detection.warnings]). Read-only. */
    public val warnings: List<String> = warnings.readOnly()

    /** True when [other] is a [FileResult] with the same values. */
    override fun equals(other: Any?): Boolean = other is FileResult &&
        width == other.width &&
        height == other.height &&
        sourceWidth == other.sourceWidth &&
        sourceHeight == other.sourceHeight &&
        outputWidth == other.outputWidth &&
        outputHeight == other.outputHeight &&
        outputBytes == other.outputBytes &&
        faces == other.faces &&
        masks == other.masks &&
        timings == other.timings &&
        gainMapRemoved == other.gainMapRemoved &&
        warnings == other.warnings &&
        tilePassesSkipped == other.tilePassesSkipped

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int = listOf(
        width,
        height,
        sourceWidth,
        sourceHeight,
        outputWidth,
        outputHeight,
        outputBytes,
        faces,
        masks,
        timings,
        gainMapRemoved,
        warnings,
        tilePassesSkipped,
    ).hashCode()

    /** Debug text with the sizes, the counts and the timings (no coordinates, no path). */
    override fun toString(): String = "FileResult(width=$width, height=$height, sourceWidth=$sourceWidth, " +
        "sourceHeight=$sourceHeight, outputWidth=$outputWidth, outputHeight=$outputHeight, " +
        "outputBytes=$outputBytes, faces=${faces.size}, masks=${masks.size}, timings=$timings, " +
        "tilePassesSkipped=$tilePassesSkipped)"
}

/**
 * One part mask of a merged face: the box of an earlier state of face number [face] of a [Detection]. [covered]: its
 * mask lies inside the face's mask at every expansion of at least the default 1.6 / 1.8, so it is drawn only for a
 * masking below the default on an axis ([io.github.shishark.faceblur.detect.PartCover.holdsFor]). [conditional]
 * (covered parts only): that containment is not proven for rectangles with rounded corners, so the part is drawn for
 * such a masking at every expansion ([io.github.shishark.faceblur.detect.MergedPart.conditional]).
 */
internal class FacePart(val face: Int, val box: FaceBox, val covered: Boolean, val conditional: Boolean = false) {
    /**
     * True when the part is drawn with [masking]: always unless [covered]; a covered part below the default expansion
     * on an axis, or, if [conditional], when [masking] is a rectangle with rounded corners.
     */
    fun drawnWith(masking: MaskingConfig): Boolean = !covered ||
        !PartCover.holdsFor(masking.expandX, masking.expandY) ||
        (conditional && masking.shape == MaskShape.RECTANGLE && masking.cornerRadius > 0f)

    override fun equals(other: Any?): Boolean = other is FacePart &&
        face == other.face &&
        box == other.box &&
        covered == other.covered &&
        conditional == other.conditional

    override fun hashCode(): Int {
        val h = (31 * face + box.hashCode()) * 31 + covered.hashCode()
        return if (conditional) 31 * h + 1 else h
    }
}
