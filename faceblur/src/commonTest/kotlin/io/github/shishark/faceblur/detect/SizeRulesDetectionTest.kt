// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.detect

import io.github.shishark.faceblur.BoxFormat
import io.github.shishark.faceblur.ColorOrder
import io.github.shishark.faceblur.CoordinateSpace
import io.github.shishark.faceblur.Detection
import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.FaceMaskException
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.FacePart
import io.github.shishark.faceblur.FakeDetectionImage
import io.github.shishark.faceblur.FakeEngine
import io.github.shishark.faceblur.Mask
import io.github.shishark.faceblur.MaskShape
import io.github.shishark.faceblur.MaskingConfig
import io.github.shishark.faceblur.OneFaceRunner
import io.github.shishark.faceblur.PixelScaling
import io.github.shishark.faceblur.RowLayout
import io.github.shishark.faceblur.ScoreSizeRule
import io.github.shishark.faceblur.TensorLayout
import io.github.shishark.faceblur.Timings
import io.github.shishark.faceblur.admittedBySizeRule
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.gradientPixels
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.internal.runtime.ModelSession
import io.github.shishark.faceblur.internal.runtime.PassOutput
import io.github.shishark.faceblur.internal.runtime.SessionTensor
import io.github.shishark.faceblur.mask.PreparedMask
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import io.github.shishark.faceblur.testmodel.Onnx
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.nextDown
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The rows of the model output of each pass (by pass number). */
private typealias Outputs = (Int) -> List<FloatArray>

/**
 * Score thresholds by face size ([DetectorProfile.sizeRules]) in the detector pass and through the tiler, merge and
 * mask plan: the band edges, the shorter side, NORMALIZED boxes, the YuNet layout, the in-pass NMS order, the
 * properties G1 (rules never lose a masked pixel against the profile without them) and G2 (lowering the lowest
 * threshold never loses one) on random fake model outputs, the raw score of rule-admitted faces, and the mask limit
 * failing closed.
 */
class SizeRulesDetectionTest {
    private val scaling = PixelScaling(1f, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))

    private fun generic(space: CoordinateSpace = CoordinateSpace.INPUT_PIXELS, nms: Boolean = false) =
        DetectionFormat.GenericDetections(
            "det",
            0,
            null,
            4,
            RowLayout.ROWS,
            BoxFormat.XYXY,
            space,
            ColorOrder.RGB,
            TensorLayout.NCHW,
            scaling,
            nms,
        )

    private fun profile(
        rules: List<ScoreSizeRule>,
        format: DetectionFormat = generic(),
        width: Int = 640,
        height: Int = 640,
        threshold: Float = 0.5f,
    ) = DetectorProfile(format, width, height, threshold, ANY_SHA256, 1.6f, 1.8f, rules)

    /** A session that returns, for its k-th run, the rows (x1, y1, x2, y2, score) of [rowsFor] as "det" [1, N, 5]. */
    private class RowsSession(private val rowsFor: (Int) -> List<FloatArray>) : ModelSession {
        override val runtimeVersion = "test"
        override val executionProvider = "CPU"
        override val inputs = emptyList<SessionTensor>()
        override val outputs = emptyList<SessionTensor>()
        var runs = 0

        override fun run(
            input: FloatArray,
            inputShape: LongArray,
            outputNames: List<String>,
            maxElements: Long,
            timeoutMillis: Long,
        ): Map<String, PassOutput> {
            // An all-zero row keeps the output non-empty; its score is below every threshold.
            val rows = rowsFor(runs++) + floatArrayOf(0f, 0f, 1f, 1f, 0f)
            val data = FloatArray(rows.size * 5)
            for ((i, row) in rows.withIndex()) row.copyInto(data, i * 5)
            return mapOf("det" to PassOutput(Onnx.FLOAT, longArrayOf(1, rows.size.toLong(), 5), data))
        }

        override fun close() = Unit
    }

    private fun row(l: Float, t: Float, r: Float, b: Float, score: Float) = floatArrayOf(l, t, r, b, score)

    private fun onePass(p: DetectorProfile, rows: List<FloatArray>): List<DetectedFace> =
        ModelDetector(RowsSession { rows }, p).detect(FakeDetectionImage(p.inputWidth, p.inputHeight), p.scoreThreshold)

    private fun scoresOf(faces: List<DetectedFace>) = faces.map { it.score }.sorted()

    @Test
    fun eachBoxUsesTheThresholdOfItsBandAndTheEdgeBelongsToTheRule() {
        val p = profile(listOf(ScoreSizeRule(16, 0.2f), ScoreSizeRule(32, 0.3f)))
        // Disjoint boxes (no in-pass suppression); the shorter side decides.
        val rows = listOf(
            row(0f, 0f, 16f, 16f, 0.2f), // side 16 = edge of rule 1: kept at 0.2
            row(40f, 0f, 56f, 16f, 0.2f.nextDown()), // just below rule 1: dropped
            row(80f, 0f, 96.01f, 16.01f, 0.25f), // side just above 16: rule 2 needs 0.3, dropped
            row(120f, 0f, 152f, 32f, 0.3f), // side 32 = edge of rule 2: kept at 0.3
            row(200f, 0f, 232.5f, 232.5f, 0.45f), // side 32.5, above every rule: base 0.5, dropped
            row(300f, 0f, 340f, 40f, 0.5f), // base: kept
            row(400f, 0f, 600f, 10f, 0.21f), // 200 wide, 10 high: shorter side 10, rule 1, kept
            row(400f, 100f, 410f, 600f, 0.19f), // 10 wide, 500 high: rule 1 needs 0.2, dropped
        )
        val kept = onePass(p, rows)
        assertEquals(listOf(0.2f, 0.21f, 0.3f, 0.5f), scoresOf(kept))
        // The same rows without rules: only the base threshold.
        assertEquals(listOf(0.5f), scoresOf(onePass(profile(emptyList()), rows)))
        // Faces keep the model's own score; those below the base are the ones a rule admitted.
        assertEquals(
            listOf(0.2f, 0.21f, 0.3f),
            kept.filter {
                p.admittedBySizeRule(it.score)
            }.map { it.score }.sorted(),
        )
    }

    @Test
    fun normalizedBoxesAreMeasuredInInputPixelsOnEachAxis() {
        // 640 x 512: 0.0625 is 40 px across and 32 px down, so the shorter side is 32.
        val p = profile(
            listOf(ScoreSizeRule(32, 0.2f), ScoreSizeRule(40, 0.3f)),
            format = generic(CoordinateSpace.NORMALIZED),
            width = 640,
            height = 512,
        )
        val rows = listOf(
            row(0f, 0f, 0.0625f, 0.0625f, 0.25f), // 40 x 32: rule 1 (with the x scale on both axes: rule 2, dropped)
            row(0.5f, 0.5f, 1f, 1f, 0.25f), // 320 x 256: base 0.5, dropped (unconverted 0.5 px: rule 1, kept)
            row(0.2f, 0f, 0.2625f, 0.0625f, 0.2f.nextDown()), // 40 x 32 just below rule 1: dropped
        )
        val kept = onePass(p, rows)
        assertEquals(listOf(0.25f), scoresOf(kept))
        assertEquals(32f, min(kept.single().rect.width, kept.single().rect.height), 1e-3f)
    }

    @Test
    fun theYuNetDecoderAppliesTheRulesToItsBoxes() {
        // One stride-8 anchor with a 16 px box (exp(ln 2) x 8) at score sqrt(0.3 x 0.3) = 0.3, and one stride-32
        // anchor with a 64 px box at 0.3 too.
        val runner = object : TensorRunner {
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
                for ((s, idx) in listOf(8 to 40 * 80 + 40, 32 to 4 * 20 + 4)) {
                    m.getValue("cls_$s")[idx] = 0.3f
                    m.getValue("obj_$s")[idx] = 0.3f
                    m.getValue("bbox_$s")[idx * 4 + 2] = ln(2f)
                    m.getValue("bbox_$s")[idx * 4 + 3] = ln(2f)
                }
                return m
            }
        }
        val image = FakeDetectionImage(640, 640)
        val base = yunetProfile()
        assertEquals(emptyList(), yunetDetector(runner, base).detect(image, 0.5f))
        val rules = profile(listOf(ScoreSizeRule(20, 0.29f)), DetectionFormat.YuNetLayout())
        val small = yunetDetector(runner, rules).detect(image, 0.5f)
        assertEquals(1, small.size, "only the 16 px box: the 64 px box needs the base threshold")
        assertEquals(16f, small.single().rect.width, 1e-3f)
        val both = yunetDetector(runner, profile(listOf(ScoreSizeRule(70, 0.29f)), DetectionFormat.YuNetLayout()))
        assertEquals(2, both.detect(image, 0.5f).size)
    }

    @Test
    fun aBoxItsRuleRejectsNeverSuppressesAnotherInThePass() {
        // A large box at 0.45 (base 0.5: rejected) over a small box at 0.3 (rule: kept). If the filter ran after the
        // in-pass NMS, the large box would suppress the small one (IoU > 0.3) and then be dropped itself.
        val p = profile(listOf(ScoreSizeRule(48, 0.3f)))
        val rows = listOf(row(100f, 100f, 160f, 160f, 0.45f), row(105f, 105f, 150f, 150f, 0.3f))
        assertEquals(listOf(0.3f), scoresOf(onePass(p, rows)))
        // With NMS in the graph the same two rows give the same result.
        val inGraph = profile(listOf(ScoreSizeRule(48, 0.3f)), format = generic(nms = true))
        assertEquals(listOf(0.3f), scoresOf(onePass(inGraph, rows)))
    }

    @Test
    fun withoutRulesTheDecodedBoxesAreTheSameWhicheverConstructorMadeTheProfile() {
        val random = Random(4711)
        repeat(50) {
            val rows = List(random.nextInt(1, 40)) {
                val l = random.nextFloat() * 600f
                val t = random.nextFloat() * 600f
                row(l, t, l + 1f + random.nextFloat() * 100f, t + 1f + random.nextFloat() * 100f, random.nextFloat())
            }
            val old = DetectorProfile(generic(), 640, 640, 0.5f, ANY_SHA256)
            val a = onePass(old, rows)
            val b = onePass(profile(emptyList()), rows)
            assertEquals(a, b)
            // Rules whose thresholds equal the base change nothing either.
            assertEquals(a, onePass(profile(listOf(ScoreSizeRule(64, 0.5f), ScoreSizeRule(640, 0.5f))), rows))
        }
    }

    // ---- G1 and G2 through the tiler, the merge and the mask plan -----------------------------------------------

    private val imageW = 700
    private val imageH = 560
    private val inW = 320
    private val inH = 256

    /**
     * Random model output that depends only on the pass number: faces of 6 to 200 px in image pixels, seen by each
     * pass with a jitter, often cut at the pass's crop (a part of the face at a tile border), each with its own
     * random score, plus noise boxes; written in input pixels of that pass.
     */
    private fun randomOutputs(seed: Int): (Int) -> List<FloatArray> {
        val setup = Random(seed)
        val faces = List(setup.nextInt(2, 7)) {
            val s = 6f + setup.nextFloat() * setup.nextFloat() * 194f
            val x = setup.nextFloat() * (imageW - s)
            val y = setup.nextFloat() * (imageH - s)
            floatArrayOf(x, y, x + s, y + s * (1f + setup.nextFloat() * 0.3f))
        }
        val tiler = TiledFaceDetector(FakeEngine(emptyList(), inW, inH), DetectionSettings(0.5f))
        val target = TiledFaceDetector.fitMaxSide(imageW, imageH, inW, inH)
        val g = target.toFloat() / max(imageW, imageH)
        // The global crop as the fake image makes it (FakeDetectionImage.cropScaled), in input pixels per image pixel.
        val gx = max(1, (imageW * g).roundToInt()) / imageW.toFloat()
        val gy = max(1, (imageH * g).roundToInt()) / imageH.toFloat()
        val crops =
            listOf(floatArrayOf(0f, 0f, imageW.toFloat(), imageH.toFloat(), gx, gy)) +
                tiler.planTiles(imageW, imageH).map { (x, y, w, h) ->
                    floatArrayOf(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), 1f, 1f)
                }
        return { pass ->
            val random = Random(seed * 1_000 + pass)
            val c = crops[pass]
            val out = ArrayList<FloatArray>()
            fun emit(l: Float, t: Float, r: Float, b: Float) {
                val il = (l - c[0]) * c[4]
                val iy = (t - c[1]) * c[5]
                val ir = (r - c[0]) * c[4]
                val ib = (b - c[1]) * c[5]
                if (ir - il >= 0.5f && ib - iy >= 0.5f) out += row(il, iy, ir, ib, 0.02f + random.nextFloat() * 0.97f)
            }
            for (f in faces) {
                if (random.nextFloat() < 0.25f) continue
                val w = f[2] - f[0]
                val h = f[3] - f[1]
                var l = f[0] + (random.nextFloat() - 0.5f) * 0.1f * w
                var t = f[1] + (random.nextFloat() - 0.5f) * 0.1f * h
                var r = f[2] + (random.nextFloat() - 0.5f) * 0.1f * w
                var b = f[3] + (random.nextFloat() - 0.5f) * 0.1f * h
                if (random.nextBoolean()) {
                    // The part inside the crop: a face cut at a tile border.
                    l = max(l, c[0])
                    t = max(t, c[1])
                    r = min(r, c[2])
                    b = min(b, c[3])
                }
                emit(l, t, r, b)
            }
            repeat(random.nextInt(0, 4)) {
                val s = 3f + random.nextFloat() * 60f
                val l = c[0] + random.nextFloat() * (c[2] - c[0])
                val t = c[1] + random.nextFloat() * (c[3] - c[1])
                emit(l, t, l + s, t + s)
            }
            out
        }
    }

    private fun randomRules(random: Random, base: Float): List<ScoreSizeRule> {
        val n = random.nextInt(1, 5)
        val sides = (4..inH).shuffled(random).take(n).sorted()
        val thresholds = List(n) { 0.03f + random.nextFloat() * (base - 0.03f) }.sorted()
        return List(n) { ScoreSizeRule(sides[it], thresholds[it]) }
    }

    private fun maskPlan(p: DetectorProfile, outputs: (Int) -> List<FloatArray>, masking: MaskingConfig): List<Mask> {
        val engine = ModelDetector(RowsSession(outputs), p)
        val out = TiledFaceDetector(
            engine,
            DetectionSettings(p.scoreThreshold),
        ).detect(FakeDetectionImage(imageW, imageH))
        val d = Detection(
            imageW,
            imageH,
            out.faces.map { it.toFaceBox() },
            Timings(null, null, 0.0, out.passes, 0.0, null, 0.0, null),
            false,
            masking,
            emptyList(),
            out.parts.map { FacePart(it.face, DetectedFace(it.rect).toFaceBox(), it.covered) },
            out.covers,
            omittedCoveredParts = out.omittedCoveredParts,
            minExpandX = p.minMaskExpandX,
            minExpandY = p.minMaskExpandY,
        )
        return d.toMaskPlan().masks
    }

    private val maskings = listOf(MaskingConfig(shape = MaskShape.ELLIPSE), MaskingConfig(shape = MaskShape.RECTANGLE))

    /** G1: every pixel the profile without rules masks is masked by the same profile with rules. */
    @Test
    fun rulesNeverLoseAMaskedPixelAgainstTheProfileWithoutThem() {
        val random = Random(20261203)
        var moreMasks = 0
        var cases = 0
        repeat(80) { case ->
            val outputs = randomOutputs(case + 1)
            val base = 0.5f
            val rules = randomRules(random, base)
            for (masking in maskings) {
                val without =
                    maskPlan(profile(emptyList(), width = inW, height = inH, threshold = base), outputs, masking)
                val with = maskPlan(profile(rules, width = inW, height = inH, threshold = base), outputs, masking)
                val what = "case $case, $rules, ${masking.shape}"
                assertEquals(emptyList(), uncovered(without, with, library = true), "$what (library)")
                assertEquals(emptyList(), uncovered(without, with, library = false), "$what (oracle)")
                cases++
                if (with.size > without.size) moreMasks++
            }
        }
        assertTrue(moreMasks > cases / 4, "the rules add masks in many cases ($moreMasks of $cases)")
    }

    /** G2: lowering the lowest threshold (the first rule's) never loses a masked pixel. */
    @Test
    fun loweringTheLowestThresholdNeverLosesAMaskedPixel() {
        val random = Random(4242)
        var moreMasks = 0
        var cases = 0
        repeat(80) { case ->
            val outputs = randomOutputs(10_000 + case)
            val base = 0.5f
            val rules = randomRules(random, base)
            val first = rules.first()
            val lowered =
                listOf(ScoreSizeRule(first.maxFaceSide, first.scoreThreshold * (0.1f + 0.9f * random.nextFloat()))) +
                    rules.drop(1)
            for (masking in maskings) {
                val high = maskPlan(profile(rules, width = inW, height = inH, threshold = base), outputs, masking)
                val low = maskPlan(profile(lowered, width = inW, height = inH, threshold = base), outputs, masking)
                val what = "case $case, $rules -> $lowered, ${masking.shape}"
                assertEquals(emptyList(), uncovered(high, low, library = true), "$what (library)")
                assertEquals(emptyList(), uncovered(high, low, library = false), "$what (oracle)")
                cases++
                if (low.size > high.size) moreMasks++
            }
        }
        assertTrue(moreMasks > 0, "lowering the first rule adds masks in some cases ($moreMasks of $cases)")
    }

    /** Pixels inside a mask of [high] and outside every mask of [low] (at most 10). */
    private fun uncovered(high: List<Mask>, low: List<Mask>, library: Boolean): List<Pair<Int, Int>> {
        val inLow = BooleanArray(imageW * imageH)
        for (m in low) forEachInside(m, library) { x, y -> inLow[y * imageW + x] = true }
        val out = ArrayList<Pair<Int, Int>>()
        for (m in high) forEachInside(m, library) { x, y -> if (!inLow[y * imageW + x] && out.size < 10) out += x to y }
        return out
    }

    private inline fun forEachInside(m: Mask, library: Boolean, f: (Int, Int) -> Unit) {
        val x0 = max(0, floor(m.centerX - m.radiusX - 1).toInt())
        val x1 = min(imageW - 1, ceil(m.centerX + m.radiusX + 1).toInt())
        val y0 = max(0, floor(m.centerY - m.radiusY - 1).toInt())
        val y1 = min(imageH - 1, ceil(m.centerY + m.radiusY + 1).toInt())
        val g = PreparedMask.usable(m.toGeometry())
        val rx = max(m.radiusX.toDouble(), 1.0)
        val ry = max(m.radiusY.toDouble(), 1.0)
        for (y in y0..y1) {
            for (x in x0..x1) {
                val inside =
                    if (library) {
                        g.containsPixel(x, y)
                    } else {
                        val dx = (x + 0.5 - m.centerX.toDouble()) / rx
                        val dy = (y + 0.5 - m.centerY.toDouble()) / ry
                        if (m.shape == MaskShape.ELLIPSE) dx * dx + dy * dy <= 1.0 else max(abs(dx), abs(dy)) <= 1.0
                    }
                if (inside) f(x, y)
            }
        }
    }

    // ---- G1 and G2 for other output conventions and other base thresholds (QA) -----------------------------------

    /** The same model output with the boxes written as fractions of the input tensor (NORMALIZED). */
    private fun normalized(outputs: Outputs): Outputs = { pass ->
        outputs(pass).map { row(it[0] / inW, it[1] / inH, it[2] / inW, it[3] / inH, it[4]) }
    }

    private fun checkG1(format: DetectionFormat, base: Float, seed: Int, wrap: (Outputs) -> Outputs) {
        val random = Random(seed)
        var moreMasks = 0
        repeat(40) { case ->
            val outputs = wrap(randomOutputs(seed + case))
            val rules = randomRules(random, base)
            for (masking in maskings) {
                val without = maskPlan(profile(emptyList(), format, inW, inH, base), outputs, masking)
                val with = maskPlan(profile(rules, format, inW, inH, base), outputs, masking)
                val what = "base $base, case $case, $rules, ${masking.shape}"
                assertEquals(emptyList(), uncovered(without, with, library = true), "$what (library)")
                assertEquals(emptyList(), uncovered(without, with, library = false), "$what (oracle)")
                if (with.size > without.size) moreMasks++
            }
        }
        assertTrue(moreMasks > 0, "the rules add masks in some cases (base $base)")
    }

    private fun checkG2(format: DetectionFormat, base: Float, seed: Int, wrap: (Outputs) -> Outputs) {
        val random = Random(seed)
        repeat(40) { case ->
            val outputs = wrap(randomOutputs(seed + case))
            val rules = randomRules(random, base)
            val first = rules.first()
            val lowered =
                listOf(ScoreSizeRule(first.maxFaceSide, first.scoreThreshold * (0.1f + 0.9f * random.nextFloat()))) +
                    rules.drop(1)
            for (masking in maskings) {
                val high = maskPlan(profile(rules, format, inW, inH, base), outputs, masking)
                val low = maskPlan(profile(lowered, format, inW, inH, base), outputs, masking)
                val what = "base $base, case $case, $rules -> $lowered, ${masking.shape}"
                assertEquals(emptyList(), uncovered(high, low, library = true), "$what (library)")
                assertEquals(emptyList(), uncovered(high, low, library = false), "$what (oracle)")
            }
        }
    }

    @Test
    fun g1AndG2HoldForNormalizedBoxes() {
        checkG1(generic(CoordinateSpace.NORMALIZED), 0.5f, 777, ::normalizedOutputs)
        checkG2(generic(CoordinateSpace.NORMALIZED), 0.5f, 888, ::normalizedOutputs)
    }

    @Test
    fun g1AndG2HoldForALowAndAHighBaseThreshold() {
        for (base in listOf(0.15f, 0.85f)) {
            checkG1(generic(), base, 1_207, ::identityOutputs)
            checkG2(generic(), base, 2_002, ::identityOutputs)
        }
    }

    @Test
    fun g1AndG2HoldWhenTheModelRemovesDuplicatesInItsGraph() {
        // No in-pass NMS: every overlapping box of the model reaches the cross-pass merge.
        checkG1(generic(nms = true), 0.5f, 3_313, ::identityOutputs)
        checkG2(generic(nms = true), 0.5f, 4_004, ::identityOutputs)
    }

    private fun identityOutputs(o: Outputs) = o

    private fun normalizedOutputs(o: Outputs) = normalized(o)

    // ---- Item 3 hand-over and the mask limit -------------------------------------------------------------------

    /** The one-face runner plus a 16 px face at score 0.3 (stride 8), disjoint from the first. */
    private class TwoFacesRunner : TensorRunner by OneFaceRunner() {
        private val one = OneFaceRunner()

        override fun run(input: FloatArray): Map<String, FloatArray> {
            val m = one.run(input)
            val idx = 40 * 80 + 40
            m.getValue("cls_8")[idx] = 0.3f
            m.getValue("obj_8")[idx] = 0.3f
            m.getValue("bbox_8")[idx * 4 + 2] = ln(2f)
            m.getValue("bbox_8")[idx * 4 + 3] = ln(2f)
            return m
        }
    }

    private fun rulesProfile() = profile(listOf(ScoreSizeRule(20, 0.29f)), DetectionFormat.YuNetLayout())

    @Test
    fun aRuleAdmittedFaceReachesTheResultWithItsOwnScoreBelowTheBase() {
        val image = IntArrayPixels(640, 480, gradientPixels(640, 480))
        FaceMasker.forTest(testYuNetModel(yunetProfile()), FaceMaskerConfig(), RunnerRuntime(TwoFacesRunner())).use {
            assertEquals(1, it.detect(image).faces.size, "without rules only the 0.9 face")
        }
        val p = rulesProfile()
        FaceMasker.forTest(testYuNetModel(p), FaceMaskerConfig(), RunnerRuntime(TwoFacesRunner())).use {
            val faces = it.detect(image).faces
            assertEquals(2, faces.size)
            val admitted = faces.filter { f -> p.admittedBySizeRule(f.score) }
            assertEquals(1, admitted.size)
            assertEquals(0.3f, admitted.single().score, 1e-6f)
            assertTrue(admitted.single().score < p.scoreThreshold, "a check `score >= minScore >= base` excludes it")
        }
    }

    @Test
    fun tooManyMasksStillFailsClosedAndNamesTheLowestRuleThreshold() {
        val pixels = gradientPixels(640, 480)
        val image = IntArrayPixels(640, 480, pixels.copyOf())
        val one = DetectionSettings(0.5f, maxMasks = 1)
        // Without rules: one mask, at the limit.
        FaceMasker.forTest(testYuNetModel(yunetProfile()), FaceMaskerConfig(), RunnerRuntime(TwoFacesRunner()), one)
            .use { assertEquals(1, it.maskInPlace(image).masks.size) }
        // With the rule: two masks, one above the limit; nothing is written.
        val clean = IntArrayPixels(640, 480, pixels.copyOf())
        val text =
            "Model output invalid: TOO_MANY_MASKS. 2 masks at score threshold 0.5 (size rules down to 0.29) exceed " +
                "the limit of 1: the score threshold is very likely too low for this model; check it with " +
                "faceblur-eval."
        FaceMasker.forTest(testYuNetModel(rulesProfile()), FaceMaskerConfig(), RunnerRuntime(TwoFacesRunner()), one)
            .use {
                val d = assertFailsWith<FaceMaskException.ModelOutputInvalid> { it.detect(clean) }
                assertEquals(listOf("TOO_MANY_MASKS"), d.findings)
                assertEquals(text, d.message)
                val p = assertFailsWith<FaceMaskException.ModelOutputInvalid> { it.maskInPlace(clean) }
                assertEquals(listOf("TOO_MANY_MASKS"), p.findings)
                assertEquals(text, p.message)
            }
        assertContentEquals(pixels, clean.data, "nothing was written")
    }
}
