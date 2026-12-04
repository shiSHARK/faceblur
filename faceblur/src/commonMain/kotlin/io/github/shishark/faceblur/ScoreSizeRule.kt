// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import kotlin.math.min

/**
 * One band of [DetectorProfile.sizeRules]: a box whose shorter side, in pixels of the model input of the detector
 * pass that found it, is at most [maxFaceSide] is kept when its score is at or above [scoreThreshold] instead of
 * [DetectorProfile.scoreThreshold].
 *
 * The values are checked by [DetectorProfile] (the rule alone accepts any value): at most 4 rules; [maxFaceSide]
 * from 4 to the smaller model input side, strictly increasing from rule to rule; [scoreThreshold] finite, above 0,
 * at most [DetectorProfile.scoreThreshold] and never lower than the threshold of the rule before it.
 *
 * Immutable and thread-safe.
 */
public class ScoreSizeRule public constructor(
    /** The largest shorter box side, in model-input pixels of the pass, that this rule applies to (inclusive). */
    public val maxFaceSide: Int,
    /** The score threshold of the boxes this rule applies to; never above [DetectorProfile.scoreThreshold]. */
    public val scoreThreshold: Float,
) {
    /** True when [other] is a [ScoreSizeRule] with the same values. */
    override fun equals(other: Any?): Boolean = other is ScoreSizeRule &&
        maxFaceSide == other.maxFaceSide &&
        scoreThreshold.toBits() == other.scoreThreshold.toBits()

    /** Hash code consistent with [equals]. */
    override fun hashCode(): Int = 31 * maxFaceSide + scoreThreshold.toBits()

    /** Debug text with every value. */
    override fun toString(): String = "ScoreSizeRule(maxFaceSide=$maxFaceSide, scoreThreshold=$scoreThreshold)"

    internal companion object {
        /** At most this many rules per profile. */
        const val MAX_RULES: Int = 4

        /** The smallest allowed [maxFaceSide]. */
        const val MIN_FACE_SIDE: Int = 4
    }
}

/**
 * The score threshold of a box whose shorter side in model-input pixels is [side]: the threshold of the first rule
 * (the rules are ordered by [ScoreSizeRule.maxFaceSide]) with `side <= maxFaceSide`, otherwise [base]. Never above
 * [base]: a rule only lowers. Without rules always [base].
 */
internal fun List<ScoreSizeRule>.thresholdFor(side: Float, base: Float): Float {
    for (i in indices) {
        val rule = this[i]
        if (side <= rule.maxFaceSide.toFloat()) return min(rule.scoreThreshold, base)
    }
    return base
}

/**
 * The lowest threshold any box can meet with these rules and the base threshold [base]: the first rule's (the
 * thresholds do not decrease), never above [base]; [base] without rules. A detector pass decodes at this value.
 */
internal fun List<ScoreSizeRule>.lowestThreshold(base: Float): Float =
    if (isEmpty()) base else min(this[0].scoreThreshold, base)

/**
 * True when a face with the raw model score [score] was kept only because a size rule lowered its threshold: its
 * score is below the profile's [DetectorProfile.scoreThreshold]. Faces keep the model's own score (FaceBlur never
 * changes it), so a check of the form `score >= t` with `t >= scoreThreshold` never accepts such a face.
 */
internal fun DetectorProfile.admittedBySizeRule(score: Float): Boolean =
    sizeRules.isNotEmpty() && score < scoreThreshold
