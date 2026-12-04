// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.geometry.DetectedFace
import kotlin.jvm.JvmOverloads

/**
 * Opt-in, **weakens protection**: skip the tile passes of a photo when its whole-photo pass finds one large face
 * ([FaceMaskerConfig.largeFaceTileSkip]; off by default).
 *
 * Detection normally runs a whole-photo pass and then a pass on every tile of the model's input size. With this
 * option, when one box of the whole-photo pass has a score of at least [minScore] and, clipped to the image, covers at
 * least [minFaceArea] of the image area, no tile pass runs: the call is faster for close portraits, and
 * `Timings.passes` is 1.
 *
 * What is lost: when it triggers, only the whole-photo pass runs, so smaller faces (for example people in the
 * background) that only the tile passes would find stay unmasked. At a 3,500 px working size and a 640 px model
 * input the whole-photo pass finds faces of about 55 to 88 px or more, if the detector needs faces of 10 to 16 px at
 * its input (an estimate: 10 to 16 px × 3,500 / 640; ADR 0012 decision 3); a model that needs larger faces needs
 * more. A false large face with a high score also turns the tile passes off. Every result
 * says when the tile passes were skipped ([Detection.tilePassesSkipped], [MaskResult.tilePassesSkipped],
 * [FileResult.tilePassesSkipped] and the warning code `TILES_SKIPPED_LARGE_FACE`): show it to the user.
 *
 * The trigger uses the box's own score, compared with [minScore]; it does not move with the profile's
 * [DetectorProfile.scoreThreshold], so a lower threshold still never removes or shrinks a mask. A photo that needs no
 * tiles (it fits the model input) is not affected.
 *
 * @throws FaceMaskException.InvalidConfiguration when a value is outside its range (`minScore`, `minFaceArea`).
 * Creating a [FaceMasker] also throws it (`minScore`) when [minScore] is below the model profile's
 * [DetectorProfile.scoreThreshold].
 */
public class LargeFaceTileSkip
@JvmOverloads
@Throws(FaceMaskException::class)
constructor(
    /**
     * The smallest score of the large face, greater than 0 and less than 1, and at least the profile's
     * [DetectorProfile.scoreThreshold] (checked when the [FaceMasker] is created). Required: there is no default.
     */
    public val minScore: Float,
    /**
     * The smallest area of the large face's box, clipped to the image, as a fraction of the image area: 0.25 to 1.0
     * (default 0.30).
     */
    public val minFaceArea: Float = DEFAULT_MIN_FACE_AREA,
) {
    init {
        if (!(minScore > 0f && minScore < 1f)) {
            throw FaceMaskException.InvalidConfiguration("minScore", "greater than 0 and less than 1")
        }
        if (!(minFaceArea >= MIN_FACE_AREA && minFaceArea <= 1f)) {
            throw FaceMaskException.InvalidConfiguration("minFaceArea", "$MIN_FACE_AREA..1.0")
        }
    }

    /**
     * True when [face] of the whole-photo pass (in image pixels, already clipped to an image of [width] × [height])
     * triggers the skip: its own score is at least [minScore] and its area at least [minFaceArea] of the image area.
     */
    internal fun triggers(face: DetectedFace, width: Int, height: Int): Boolean {
        if (!(face.score >= minScore)) return false
        val r = face.rect
        val area = (r.right - r.left).toDouble() * (r.bottom - r.top).toDouble()
        return area >= minFaceArea.toDouble() * width.toDouble() * height.toDouble()
    }

    /** True when [other] is a [LargeFaceTileSkip] with the same values. */
    override fun equals(other: Any?): Boolean = other is LargeFaceTileSkip &&
        minScore.toBits() == other.minScore.toBits() &&
        minFaceArea.toBits() == other.minFaceArea.toBits()

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int = 31 * minScore.toBits() + minFaceArea.toBits()

    /** Debug text with every value. */
    override fun toString(): String = "LargeFaceTileSkip(minScore=$minScore, minFaceArea=$minFaceArea)"

    private companion object {
        const val DEFAULT_MIN_FACE_AREA = 0.30f
        const val MIN_FACE_AREA = 0.25f
    }
}
