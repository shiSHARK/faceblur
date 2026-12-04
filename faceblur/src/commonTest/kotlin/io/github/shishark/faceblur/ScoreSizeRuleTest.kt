// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.testmodel.ANY_SHA256
import kotlin.math.nextDown
import kotlin.math.nextUp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** [DetectorProfile.sizeRules]: validation at every edge, the 0.1.2 constructor, equality, builder and texts. */
class ScoreSizeRuleTest {
    private fun profile(rules: List<ScoreSizeRule>, threshold: Float = 0.5f, width: Int = 640, height: Int = 480) =
        DetectorProfile(DetectionFormat.YuNetLayout(), width, height, threshold, ANY_SHA256, 1.6f, 1.8f, rules)

    private fun refused(rules: List<ScoreSizeRule>, threshold: Float = 0.5f, width: Int = 640, height: Int = 480) {
        val e = assertFailsWith<FaceMaskException.InvalidConfiguration>("$rules") {
            profile(rules, threshold, width, height)
        }
        assertEquals("sizeRules", e.parameter)
    }

    private fun r(side: Int, t: Float) = ScoreSizeRule(side, t)

    @Test
    fun noRulesIsTheDefaultOfEveryOtherConstructorAndOfTheBuilder() {
        val old = DetectorProfile(DetectionFormat.YuNetLayout(), 640, 480, 0.5f, ANY_SHA256)
        assertEquals(emptyList(), old.sizeRules)
        assertEquals(old, profile(emptyList()))
        assertEquals(old.hashCode(), profile(emptyList()).hashCode())
        val built =
            DetectorProfile.Builder().format(DetectionFormat.YuNetLayout()).inputSize(640, 480).scoreThreshold(0.5f)
                .expectedSha256(ANY_SHA256).build()
        assertEquals(old, built)
    }

    @Test
    fun withoutRulesTheTextAndHashAreThoseOf012() {
        val p = DetectorProfile(DetectionFormat.YuNetLayout(), 640, 480, 0.5f, ANY_SHA256)
        assertEquals(
            "DetectorProfile(format=YuNetLayout, inputWidth=640, inputHeight=480, scoreThreshold=0.5, " +
                "expectedSha256=$ANY_SHA256, minMaskExpandX=1.6, minMaskExpandY=1.8)",
            p.toString(),
        )
        val values = listOf(
            DetectionFormat.YuNetLayout(),
            640,
            480,
            0.5f.toBits(),
            1.6f.toBits(),
            1.8f.toBits(),
            ANY_SHA256,
        )
        assertEquals(values.hashCode(), p.hashCode())
    }

    @Test
    fun theRulesTakePartInEqualityAndText() {
        val a = profile(listOf(r(16, 0.3f)))
        assertEquals(a, profile(listOf(r(16, 0.3f))))
        assertEquals(a.hashCode(), profile(listOf(r(16, 0.3f))).hashCode())
        assertNotEquals(a, profile(listOf(r(16, 0.31f))))
        assertNotEquals(a, profile(listOf(r(17, 0.3f))))
        assertNotEquals(a, profile(emptyList()))
        assertTrue(a.toString().endsWith(", sizeRules=[ScoreSizeRule(maxFaceSide=16, scoreThreshold=0.3)])"))
        assertEquals(ScoreSizeRule(16, 0.3f), ScoreSizeRule(16, 0.3f))
        assertEquals(ScoreSizeRule(16, 0.3f).hashCode(), ScoreSizeRule(16, 0.3f).hashCode())
        assertFalse(ScoreSizeRule(16, 0.3f).equals("ScoreSizeRule"))
    }

    @Test
    fun theGuideExampleNamesTheRulesLastWithTheDefaultExpansions() {
        // The call of docs/guides/score-threshold.md, "Optional: lower thresholds for smaller faces".
        val p = DetectorProfile(
            DetectionFormat.YuNetLayout(),
            640,
            640,
            scoreThreshold = 0.5f,
            expectedSha256 = ANY_SHA256,
            sizeRules = listOf(
                ScoreSizeRule(maxFaceSide = 16, scoreThreshold = 0.3f),
                ScoreSizeRule(maxFaceSide = 32, scoreThreshold = 0.4f),
            ),
        )
        assertEquals(1.6f, p.minMaskExpandX)
        assertEquals(1.8f, p.minMaskExpandY)
        assertEquals(listOf(16, 32), p.sizeRules.map { it.maxFaceSide })
    }

    @Test
    fun theBuilderSetsTheRules() {
        val rules = listOf(r(16, 0.3f), r(48, 0.4f))
        val built =
            DetectorProfile.Builder().format(DetectionFormat.YuNetLayout()).inputSize(640, 480).scoreThreshold(0.5f)
                .expectedSha256(ANY_SHA256).sizeRules(rules).build()
        assertEquals(profile(rules), built)
        assertEquals(rules, built.sizeRules)
        assertFailsWith<FaceMaskException.InvalidConfiguration> {
            DetectorProfile.Builder().format(DetectionFormat.YuNetLayout()).inputSize(640, 480).scoreThreshold(0.5f)
                .expectedSha256(ANY_SHA256).sizeRules(listOf(r(16, 0.6f))).build()
        }
    }

    @Test
    fun theRulesAreAReadOnlyCopy() {
        val source = mutableListOf(r(16, 0.3f))
        val p = profile(source)
        source += r(32, 0.4f)
        assertEquals(listOf(r(16, 0.3f)), p.sizeRules)
        @Suppress("UNCHECKED_CAST")
        val asMutable = p.sizeRules as? MutableList<ScoreSizeRule>
        if (asMutable != null) assertFailsWith<UnsupportedOperationException> { asMutable.add(r(32, 0.4f)) }
    }

    @Test
    fun atMostFourRules() {
        val four = listOf(r(8, 0.1f), r(16, 0.2f), r(32, 0.3f), r(64, 0.4f))
        assertEquals(four, profile(four).sizeRules)
        refused(four + r(128, 0.45f))
    }

    @Test
    fun maxFaceSideFromFourToTheSmallerInputSide() {
        refused(listOf(r(3, 0.3f)))
        refused(listOf(r(0, 0.3f)))
        refused(listOf(r(-16, 0.3f)))
        assertEquals(4, profile(listOf(r(4, 0.3f))).sizeRules.single().maxFaceSide)
        // 640 x 480: the smaller side is the height.
        assertEquals(480, profile(listOf(r(480, 0.3f))).sizeRules.single().maxFaceSide)
        refused(listOf(r(481, 0.3f)))
        // 480 x 640: the smaller side is the width.
        assertEquals(480, profile(listOf(r(480, 0.3f)), width = 480, height = 640).sizeRules.single().maxFaceSide)
        refused(listOf(r(481, 0.3f)), width = 480, height = 640)
        refused(listOf(r(Int.MAX_VALUE, 0.3f)))
    }

    @Test
    fun maxFaceSideStrictlyIncreasing() {
        refused(listOf(r(16, 0.3f), r(16, 0.3f)))
        refused(listOf(r(32, 0.3f), r(16, 0.3f)))
        refused(listOf(r(8, 0.2f), r(32, 0.3f), r(16, 0.3f)))
        assertEquals(2, profile(listOf(r(16, 0.3f), r(17, 0.3f))).sizeRules.size)
    }

    @Test
    fun thresholdFiniteAboveZeroAndAtMostTheProfileThreshold() {
        refused(listOf(r(16, 0f)))
        refused(listOf(r(16, -0f)))
        refused(listOf(r(16, -0.1f)))
        refused(listOf(r(16, Float.NaN)))
        refused(listOf(r(16, Float.POSITIVE_INFINITY)))
        refused(listOf(r(16, Float.NEGATIVE_INFINITY)))
        refused(listOf(r(16, 0.5f.nextUp())))
        refused(listOf(r(16, 0.9f)))
        assertEquals(0.5f, profile(listOf(r(16, 0.5f))).sizeRules.single().scoreThreshold, "equal to the base")
        assertEquals(Float.MIN_VALUE, profile(listOf(r(16, Float.MIN_VALUE))).sizeRules.single().scoreThreshold)
        // A later rule above the base is refused too.
        refused(listOf(r(16, 0.3f), r(32, 0.51f)))
    }

    @Test
    fun thresholdsNeverDecreaseWithTheSide() {
        refused(listOf(r(16, 0.3f), r(32, 0.2f)))
        refused(listOf(r(8, 0.1f), r(16, 0.3f), r(32, 0.3f.nextDown())))
        assertEquals(3, profile(listOf(r(8, 0.3f), r(16, 0.3f), r(32, 0.3f))).sizeRules.size, "equal thresholds")
    }

    @Test
    fun theRuleLookupUsesBandsThatOnlyLower() {
        val rules = listOf(r(16, 0.2f), r(32, 0.3f))
        assertEquals(0.2f, rules.thresholdFor(0f, 0.5f))
        assertEquals(0.2f, rules.thresholdFor(16f, 0.5f), "at the edge: the rule applies")
        assertEquals(0.3f, rules.thresholdFor(16f.nextUp(), 0.5f), "just above: the next rule")
        assertEquals(0.3f, rules.thresholdFor(32f, 0.5f))
        assertEquals(0.5f, rules.thresholdFor(32f.nextUp(), 0.5f), "above every rule: the base")
        assertEquals(0.25f, rules.thresholdFor(20f, 0.25f), "never above the base")
        assertEquals(0.2f, rules.lowestThreshold(0.5f))
        assertEquals(0.1f, rules.lowestThreshold(0.1f))
        assertEquals(0.5f, emptyList<ScoreSizeRule>().lowestThreshold(0.5f))
        assertEquals(0.5f, emptyList<ScoreSizeRule>().thresholdFor(3f, 0.5f))
    }

    @Test
    fun aFaceBelowTheBaseThresholdWasAdmittedBySizeRule() {
        val p = profile(listOf(r(16, 0.3f)))
        assertTrue(p.admittedBySizeRule(0.3f))
        assertTrue(p.admittedBySizeRule(0.5f.nextDown()))
        assertFalse(p.admittedBySizeRule(0.5f))
        assertFalse(profile(emptyList()).admittedBySizeRule(0.3f))
    }

    @Test
    fun theLimitMessagesNameTheLowestRuleThresholdOnlyWhenItIsLower() {
        val advice = "the score threshold is very likely too low for this model; check it with faceblur-eval."
        assertEquals(
            "2 masks at score threshold 0.5 (size rules down to 0.3) exceed the limit of 1: $advice",
            MaskLimitText.count(2, 1, 0.5f, 0.3f),
        )
        assertEquals("2 masks at score threshold 0.5 exceed the limit of 1: $advice", MaskLimitText.count(2, 1, 0.5f))
        assertEquals(
            "2 masks at score threshold 0.5 exceed the limit of 1: $advice",
            MaskLimitText.count(2, 1, 0.5f, 0.5f),
        )
        assertEquals(
            "3 box pair checks of the duplicate removal at score threshold 0.5 (size rules down to 0.25) exceed the " +
                "limit of 2: $advice",
            MaskLimitText.nmsPairChecks(3, 2, 0.5f, 0.25f),
        )
        assertEquals(
            "2 masks at score threshold 0.5 (size rules down to 0.3) have a summed working area of 10 pixels, above " +
                "the limit of 5: $advice",
            MaskLimitText.area(2, 0.5f, 10, 5, 0.3f),
        )
    }
}
