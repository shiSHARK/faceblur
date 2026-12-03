// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur

import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.TensorRunner
import io.github.shishark.faceblur.detect.YUNET_STRIDES
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.detect.yunetProfile
import io.github.shishark.faceblur.filemode.FileModeFakes
import io.github.shishark.faceblur.filemode.Size
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.internal.runtime.FaceBlurRuntime
import io.github.shishark.faceblur.internal.runtime.PlatformDefaults
import io.github.shishark.faceblur.mask.ReservedBytes
import kotlin.math.ln
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every pass finds one face of [side] x [side] model-input pixels centred at (320, 320) with the score [score]
 * (stride 32, cell (10, 10)).
 */
internal class LargeFaceRunner(private val side: Float = 400f, private val score: Float = 0.9f) : TensorRunner {
    override val inputWidth = 640
    override val inputHeight = 640

    override fun initialize() = Unit

    override fun close() = Unit

    override fun run(input: FloatArray): Map<String, FloatArray> {
        val m = HashMap<String, FloatArray>()
        for (s in YUNET_STRIDES) {
            val n = (640 / s) * (640 / s)
            m["cls_$s"] = FloatArray(n)
            m["obj_$s"] = FloatArray(n)
            m["bbox_$s"] = FloatArray(n * 4)
        }
        val idx = 10 * 20 + 10
        m.getValue("cls_32")[idx] = score
        m.getValue("obj_32")[idx] = score
        m.getValue("bbox_32")[idx * 4 + 2] = ln(side / 32f)
        m.getValue("bbox_32")[idx * 4 + 3] = ln(side / 32f)
        return m
    }
}

/**
 * The opt-in tile skip on a large face through the public API (0.1.3): off by default and then the same result as
 * before; when it triggers, `detect`, `maskInPlace`, `detectFile` and `maskFile` all report it (`tilePassesSkipped`,
 * one pass, the warning `TILES_SKIPPED_LARGE_FACE`); a given plan and `PlanMasker` never do; a trigger score below the
 * profile's threshold is refused when the masker is created, before any runtime session is opened.
 */
class LargeFaceTileSkipMaskerTest {
    private val fakes = FileModeFakes()
    private val source = "/photos/large-face.jpg"
    private val options = FileOptions(maxLongSide = 0)
    private val opened = ArrayList<FaceMasker>()

    @BeforeTest
    fun setUp() {
        FaceBlurRuntime.overrideDefaults(PlatformDefaults.NONE)
        FaceBlurRuntime.installImageCodec(fakes.codec)
        FaceBlurRuntime.installTargetWriter(fakes.writer)
        fakes.size = Size(W, H)
    }

    @AfterTest
    fun tearDown() {
        for (m in opened) m.close()
        FaceBlurRuntime.installImageCodec(null)
        FaceBlurRuntime.installTargetWriter(null)
        FaceBlurRuntime.overrideDefaults(null)
        assertEquals(0L, ReservedBytes.current(), "every reservation is released")
    }

    private fun masker(config: FaceMaskerConfig, runner: TensorRunner = LargeFaceRunner()): FaceMasker =
        FaceMasker.forTest(testYuNetModel(), config, RunnerRuntime(runner)).also { opened += it }

    private fun on(minScore: Float = 0.6f) = FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(minScore))

    private fun image(w: Int = W, h: Int = H) = IntArrayPixels(w, h, gradientPixels(w, h))

    /** 1280 x 960: the global pass and 6 tiles. */
    private val tiled = 7

    @Test
    fun offIsTheDefaultAndGivesTheSameMasksAsTheConstructorsOfTheLastRelease() {
        assertNull(FaceMaskerConfig().largeFaceTileSkip)
        assertNull(FaceMaskerConfig(MaskingConfig(), 2).largeFaceTileSkip)
        assertNull(FaceMaskerConfig.Builder().build().largeFaceTileSkip)
        assertEquals(FaceMaskerConfig(), FaceMaskerConfig(MaskingConfig(), 0, null))
        assertEquals(FaceMaskerConfig().hashCode(), FaceMaskerConfig(MaskingConfig(), 0, null).hashCode())

        val before = image()
        val old = masker(FaceMaskerConfig()).maskInPlace(before)
        val after = image()
        val new = masker(FaceMaskerConfig(MaskingConfig(), 0, null)).maskInPlace(after)
        assertContentEquals(before.data, after.data, "the same pixels")
        assertEquals(old.faces, new.faces)
        assertEquals(old.masks, new.masks)
        assertEquals(old.warnings, new.warnings)
        assertEquals(tiled, old.timings.passes)
        assertEquals(tiled, new.timings.passes)
        assertFalse(old.tilePassesSkipped)
        assertFalse(new.tilePassesSkipped)
    }

    @Test
    fun allFourCallKindsReportASkip() {
        val m = masker(on())
        val d = m.detect(image())
        assertSkipped(d.tilePassesSkipped, d.timings.passes, d.warnings, "detect")
        val r = m.maskInPlace(image())
        assertSkipped(r.tilePassesSkipped, r.timings.passes, r.warnings, "maskInPlace")
        assertEquals(d.toMaskPlan().masks, r.masks)
        val df = m.detectFile(source, options)
        assertSkipped(df.tilePassesSkipped, df.timings.passes, df.warnings, "detectFile")
        val f = m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options)
        assertSkipped(f.tilePassesSkipped, f.timings.passes, f.warnings, "maskFile")
        assertEquals(1, fakes.writes.size)
    }

    @Test
    fun theSameCallsWithTheOptionOffRunEveryTile() {
        val m = masker(FaceMaskerConfig())
        val d = m.detect(image())
        assertNotSkipped(d.tilePassesSkipped, d.timings.passes, d.warnings, tiled, "detect")
        val r = m.maskInPlace(image())
        assertNotSkipped(r.tilePassesSkipped, r.timings.passes, r.warnings, tiled, "maskInPlace")
        val df = m.detectFile(source, options)
        assertNotSkipped(df.tilePassesSkipped, df.timings.passes, df.warnings, tiled, "detectFile")
        val f = m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options)
        assertNotSkipped(f.tilePassesSkipped, f.timings.passes, f.warnings, tiled, "maskFile")
    }

    @Test
    fun aGivenPlanAndPlanMaskerNeverReportASkip() {
        val m = masker(on())
        val img = image()
        val d = m.detect(img)
        assertTrue(d.tilePassesSkipped)
        val applied = m.applyMasks(img, d.toMaskPlan())
        assertFalse(applied.tilePassesSkipped)
        assertTrue(applied.warnings.isEmpty())

        val plan = m.detectFile(source, options).toMaskPlan()
        val withPlan = m.maskFile(source, OutputTarget.NewFile("/out/a.jpg"), options, plan)
        assertFalse(withPlan.tilePassesSkipped, "maskFile with a plan does not detect")
        assertEquals(0, withPlan.timings.passes)

        val planMasker = PlanMasker()
        val own = planMasker.planFile(source, options)
        val r = planMasker.maskFile(source, OutputTarget.NewFile("/out/b.jpg"), own, options)
        assertFalse(r.tilePassesSkipped)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun aSmallFaceOrALowerScoreDoesNotTrigger() {
        val small = masker(on(), OneFaceRunner()).detect(image())
        assertNotSkipped(small.tilePassesSkipped, small.timings.passes, small.warnings, tiled, "a small face")
        // Found at the profile's threshold 0.5, but its own score 0.9 is below the trigger score 0.95.
        val lower = masker(on(minScore = 0.95f)).detect(image())
        assertNotSkipped(lower.tilePassesSkipped, lower.timings.passes, lower.warnings, tiled, "score below")
        assertTrue(lower.faces.isNotEmpty())
    }

    @Test
    fun anImageThatFitsTheModelInputIsNotReported() {
        val d = masker(on()).detect(image(640, 480))
        assertNotSkipped(d.tilePassesSkipped, d.timings.passes, d.warnings, 1, "no tiles")
        assertTrue(d.faces.isNotEmpty())
    }

    @Test
    fun aTriggerScoreBelowTheProfileThresholdIsRefusedBeforeAnySessionIsOpened() {
        val profile = yunetProfile(threshold = 0.5f)
        for (minScore in listOf(0.49f, 0.5f.nextDownValue(), 0.01f)) {
            val runtime = RunnerRuntime(LargeFaceRunner())
            val config = FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(minScore))
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration>("$minScore") {
                FaceMasker.forTest(testYuNetModel(profile), config, runtime)
            }
            assertEquals("minScore", e.parameter)
            assertEquals(0, runtime.opened, "no session opened for $minScore")
        }
        // At the threshold and above: accepted.
        for (minScore in listOf(0.5f, 0.99f)) {
            val m = masker(FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(minScore)))
            assertEquals(minScore, m.config.largeFaceTileSkip?.minScore)
        }
    }

    @Test
    fun theOptionValidatesItsRanges() {
        assertEquals(0.30f, LargeFaceTileSkip(0.5f).minFaceArea, "default 0.30")
        for (bad in listOf(0f, 1f, -0.1f, 1.5f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration>("minScore $bad") { LargeFaceTileSkip(bad) }
            assertEquals("minScore", e.parameter)
        }
        for (bad in listOf(0.25f.nextDownValue(), 0.2f, 0f, 1.0001f, Float.NaN)) {
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration>("minFaceArea $bad") {
                LargeFaceTileSkip(0.5f, bad)
            }
            assertEquals("minFaceArea", e.parameter)
        }
        for (ok in listOf(0.25f, 0.30f, 0.5f, 1.0f)) assertEquals(ok, LargeFaceTileSkip(0.5f, ok).minFaceArea)
        assertEquals(LargeFaceTileSkip(0.7f, 0.4f), LargeFaceTileSkip(0.7f, 0.4f))
        assertEquals(LargeFaceTileSkip(0.7f, 0.4f).hashCode(), LargeFaceTileSkip(0.7f, 0.4f).hashCode())
        assertFalse(LargeFaceTileSkip(0.7f, 0.4f) == LargeFaceTileSkip(0.7f, 0.5f))
        assertEquals("LargeFaceTileSkip(minScore=0.7, minFaceArea=0.4)", LargeFaceTileSkip(0.7f, 0.4f).toString())

        val skip = LargeFaceTileSkip(0.8f)
        val built = FaceMaskerConfig.Builder().onnxThreads(1).largeFaceTileSkip(skip).build()
        assertEquals(FaceMaskerConfig(MaskingConfig(), 1, skip), built)
        assertFalse(built == FaceMaskerConfig(MaskingConfig(), 1))
        assertNull(FaceMaskerConfig.Builder().largeFaceTileSkip(skip).largeFaceTileSkip(null).build().largeFaceTileSkip)
        assertFailsWith<FaceMaskException.InvalidConfiguration> { FaceMaskerConfig(MaskingConfig(), 5, skip) }
    }

    private fun assertSkipped(skipped: Boolean, passes: Int, warnings: List<String>, what: String) {
        assertTrue(skipped, "$what: tilePassesSkipped")
        assertEquals(1, passes, "$what: the whole-photo pass only")
        assertEquals(listOf("TILES_SKIPPED_LARGE_FACE"), warnings, "$what: the warning")
    }

    private fun assertNotSkipped(skipped: Boolean, passes: Int, warnings: List<String>, expected: Int, what: String) {
        assertFalse(skipped, "$what: tilePassesSkipped")
        assertEquals(expected, passes, "$what: passes")
        assertFalse("TILES_SKIPPED_LARGE_FACE" in warnings, "$what: no warning")
    }

    private fun Float.nextDownValue(): Float = Float.fromBits(toBits() - 1)

    private companion object {
        const val W = 1280
        const val H = 960
    }
}
