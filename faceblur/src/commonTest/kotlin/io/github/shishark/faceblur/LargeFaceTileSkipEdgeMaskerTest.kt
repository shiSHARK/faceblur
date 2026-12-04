// SPDX-License-Identifier: Apache-2.0
@file:OptIn(ExperimentalAtomicApi::class)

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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.ln
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A 320 x 320 model input: every pass finds one 200 px face (score 0.9) centred at (160, 160). */
private class SmallModelRunner : TensorRunner {
    override val inputWidth = 320
    override val inputHeight = 320

    override fun initialize() = Unit

    override fun close() = Unit

    override fun run(input: FloatArray): Map<String, FloatArray> {
        val m = HashMap<String, FloatArray>()
        for (s in YUNET_STRIDES) {
            val n = (320 / s) * (320 / s)
            m["cls_$s"] = FloatArray(n)
            m["obj_$s"] = FloatArray(n)
            m["bbox_$s"] = FloatArray(n * 4)
        }
        val idx = 5 * 10 + 5
        m.getValue("cls_32")[idx] = 0.9f
        m.getValue("obj_32")[idx] = 0.9f
        m.getValue("bbox_32")[idx * 4 + 2] = ln(200f / 32f)
        m.getValue("bbox_32")[idx * 4 + 3] = ln(200f / 32f)
        return m
    }
}

/**
 * More edge cases of the opt-in tile skip through the public API (0.1.3, QA): the runner really runs once; no state
 * stays between calls; the warning order; the masks of the whole-photo pass are still applied; two sessions; a
 * file whose working image is scaled down.
 */
class LargeFaceTileSkipEdgeMaskerTest {
    /** Counts the model runs of every session that uses it and switches between a large and a small face. */
    private class SwitchRunner : TensorRunner {
        val large = LargeFaceRunner()
        val small = OneFaceRunner()
        val runs = AtomicInt(0)

        @kotlin.concurrent.Volatile
        var useLarge = true
        override val inputWidth = 640
        override val inputHeight = 640

        override fun initialize() = Unit

        override fun close() = Unit

        override fun run(input: FloatArray): Map<String, FloatArray> {
            runs.addAndFetch(1)
            return if (useLarge) large.run(input) else small.run(input)
        }
    }

    private val fakes = FileModeFakes()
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

    private fun masker(config: FaceMaskerConfig, runner: TensorRunner): FaceMasker =
        FaceMasker.forTest(testYuNetModel(), config, RunnerRuntime(runner)).also { opened += it }

    private val on = FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(0.6f))

    private fun image(w: Int = W, h: Int = H) = IntArrayPixels(w, h, gradientPixels(w, h))

    @Test
    fun theModelRunsOnceWhenSkippedAndOnEveryTileOtherwise() {
        // One session (onnxThreads = 1): the default two sessions open a second one, with its own probe run, for tiles.
        val runner = SwitchRunner()
        val m = masker(FaceMaskerConfig(onnxThreads = 1, largeFaceTileSkip = LargeFaceTileSkip(0.6f)), runner)
        val created = runner.runs.load()
        val d = m.detect(image())
        assertTrue(d.tilePassesSkipped)
        assertEquals(1, runner.runs.load() - created, "the model ran for the whole-photo pass only")
        val off = SwitchRunner()
        val offMasker = masker(FaceMaskerConfig(onnxThreads = 1), off)
        val offCreated = off.runs.load()
        val o = offMasker.detect(image())
        assertFalse(o.tilePassesSkipped)
        assertEquals(7, off.runs.load() - offCreated, "control: the option off runs 1 + 6 tiles")
        assertEquals(o.timings.passes, off.runs.load() - offCreated)
    }

    @Test
    fun noStateStaysBetweenCallsOfOneMasker() {
        val runner = SwitchRunner()
        val m = masker(on, runner)
        assertTrue(m.detect(image()).tilePassesSkipped)
        runner.useLarge = false
        val small = m.detect(image())
        assertFalse(small.tilePassesSkipped, "a small face after a skipped call")
        assertEquals(7, small.timings.passes)
        assertFalse("TILES_SKIPPED_LARGE_FACE" in small.warnings)
        val smallMask = m.maskInPlace(image())
        assertFalse(smallMask.tilePassesSkipped)
        assertFalse("TILES_SKIPPED_LARGE_FACE" in smallMask.warnings)
        runner.useLarge = true
        assertTrue(m.maskInPlace(image()).tilePassesSkipped, "and again after")
    }

    @Test
    fun theWorkingSizeWarningComesFirstThenTheSkipWarning() {
        // A 320 px model and a 3,000 px long side: SMALL_INPUT (gap 384 x sqrt(3000 / 3500) = 355 px > 320).
        val profile = yunetProfile(320, 320)
        val wide = { IntArrayPixels(3000, 2250, gradientPixels(3000, 2250)) }
        val model = testYuNetModel(profile)
        val offMasker = FaceMasker.forTest(model, FaceMaskerConfig(), RunnerRuntime(SmallModelRunner()))
        opened += offMasker
        val off = offMasker.detect(wide())
        assertEquals(listOf("SMALL_INPUT"), off.warnings, "precondition: the size warning fires")
        assertFalse(off.tilePassesSkipped)
        val onMasker = FaceMasker.forTest(model, on, RunnerRuntime(SmallModelRunner()))
        opened += onMasker
        val d = onMasker.detect(wide())
        assertTrue(d.tilePassesSkipped, "the face covers about half of the image")
        assertEquals(listOf("SMALL_INPUT", "TILES_SKIPPED_LARGE_FACE"), d.warnings)
    }

    @Test
    fun theMasksOfTheWholePhotoPassAreStillApplied() {
        val before = image()
        val after = image()
        val r = masker(on, SwitchRunner()).maskInPlace(after)
        assertTrue(r.tilePassesSkipped)
        assertTrue(r.faces.isNotEmpty() && r.masks.isNotEmpty(), "the large face is found and masked")
        val changed = before.data.indices.count { before.data[it] != after.data[it] }
        assertTrue(changed > W * H / 10, "the large face's mask covers pixels ($changed changed)")
    }

    @Test
    fun twoSessionsGiveTheSameSkipAndNeverRunATile() {
        val runner = SwitchRunner()
        val m = masker(FaceMaskerConfig(onnxThreads = 4, largeFaceTileSkip = LargeFaceTileSkip(0.6f)), runner)
        val created = runner.runs.load()
        val d = m.detect(image())
        assertTrue(d.tilePassesSkipped)
        assertEquals(1, d.timings.passes)
        assertEquals(1, runner.runs.load() - created, "no tile ran on either session")
        assertEquals(listOf("TILES_SKIPPED_LARGE_FACE"), d.warnings)
        val off = SwitchRunner()
        val offMasker = masker(FaceMaskerConfig(onnxThreads = 4), off)
        val offCreated = off.runs.load()
        val o = offMasker.detect(image())
        assertFalse(o.tilePassesSkipped)
        assertTrue(off.runs.load() - offCreated >= 7, "control: the tiles ran on the two sessions")
    }

    @Test
    fun aFileWhoseWorkingImageIsScaledDownStillReportsTheSkip() {
        fakes.size = Size(5000, 3750)
        val m = masker(on, SwitchRunner())
        val default = FileOptions()
        val d = m.detectFile("/photos/big.jpg", default)
        assertTrue(d.tilePassesSkipped, "scaled to the default working size")
        assertEquals(1, d.timings.passes)
        assertEquals(listOf("TILES_SKIPPED_LARGE_FACE"), d.warnings.filter { it == "TILES_SKIPPED_LARGE_FACE" })
        val f = m.maskFile("/photos/big.jpg", OutputTarget.NewFile("/out/big.jpg"), default)
        assertTrue(f.tilePassesSkipped)
        assertEquals(1, f.timings.passes)
        assertEquals(1, fakes.writes.size)
    }

    private companion object {
        const val W = 1280
        const val H = 960
    }
}
