// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.detect

import io.github.shishark.faceblur.BoxFormat
import io.github.shishark.faceblur.ColorOrder
import io.github.shishark.faceblur.CoordinateSpace
import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.FakeDetectionImage
import io.github.shishark.faceblur.PixelScaling
import io.github.shishark.faceblur.RowLayout
import io.github.shishark.faceblur.ScoreSizeRule
import io.github.shishark.faceblur.TensorLayout
import io.github.shishark.faceblur.geometry.DetectedFace
import io.github.shishark.faceblur.internal.runtime.ModelSession
import io.github.shishark.faceblur.internal.runtime.PassOutput
import io.github.shishark.faceblur.internal.runtime.SessionTensor
import io.github.shishark.faceblur.testmodel.ANY_SHA256
import io.github.shishark.faceblur.testmodel.Onnx
import kotlin.math.min
import kotlin.math.nextDown
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * QA edge cases of [DetectorProfile.sizeRules] (0.1.3 item 5), on top of [SizeRulesDetectionTest]: all four bands at
 * and beside each edge, every box format and row layout, NORMALIZED boxes on both axes, a single rule equal to the
 * base and the empty list, the global pass against a tile pass, raw scores through the merge, malformed rows read at
 * the lower threshold, and the fail-closed limits.
 */
class SizeRulesEdgeCasesTest {
    private val scaling = PixelScaling(1f, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))

    private fun generic(
        boxFormat: BoxFormat = BoxFormat.XYXY,
        space: CoordinateSpace = CoordinateSpace.INPUT_PIXELS,
        layout: RowLayout = RowLayout.ROWS,
        nms: Boolean = false,
    ) = DetectionFormat.GenericDetections(
        "det",
        0,
        null,
        4,
        layout,
        boxFormat,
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

    /** The k-th run returns the rows (a, b, c, d, score) of [rowsFor] as "det", [1, N, 5] or [1, 5, N] for COLUMNS. */
    private class RowsSession(private val columns: Boolean = false, private val rowsFor: (Int) -> List<FloatArray>) :
        ModelSession {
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
            val n = rows.size
            val data = FloatArray(n * 5)
            for ((i, row) in rows.withIndex()) {
                for (k in 0 until 5) data[if (columns) k * n + i else i * 5 + k] = row[k]
            }
            val shape = if (columns) longArrayOf(1, 5, n.toLong()) else longArrayOf(1, n.toLong(), 5)
            return mapOf("det" to PassOutput(Onnx.FLOAT, shape, data))
        }

        override fun close() = Unit
    }

    private fun row(a: Float, b: Float, c: Float, d: Float, score: Float) = floatArrayOf(a, b, c, d, score)

    private fun onePass(p: DetectorProfile, columns: Boolean = false, rows: List<FloatArray>): List<DetectedFace> =
        ModelDetector(RowsSession(columns) { rows }, p)
            .detect(FakeDetectionImage(p.inputWidth, p.inputHeight), p.scoreThreshold)

    /** The threshold of a box of shorter side [side]: written independently of the library's lookup. */
    private fun expectedThreshold(rules: List<ScoreSizeRule>, base: Float, side: Int): Float {
        for (r in rules) if (side <= r.maxFaceSide) return r.scoreThreshold
        return base
    }

    // ---- bands ---------------------------------------------------------------------------------------------------

    @Test
    fun fourRulesEveryEdgeAndBothNeighboursOfIt() {
        val rules = listOf(
            ScoreSizeRule(8, 0.1f),
            ScoreSizeRule(16, 0.2f),
            ScoreSizeRule(32, 0.3f),
            ScoreSizeRule(64, 0.4f),
        )
        val p = profile(rules)
        for (side in listOf(4, 5, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65, 200)) {
            val t = expectedThreshold(rules, 0.5f, side)
            val s = side.toFloat()
            val rows = listOf(
                row(10f, 10f, 10f + s, 10f + s, t), // exactly its threshold: kept
                row(300f, 10f, 300f + s, 10f + s, t.nextDown()), // one ULP below: dropped
            )
            val kept = onePass(p, rows = rows)
            assertEquals(listOf(t), kept.map { it.score }, "side $side")
            assertEquals(s, min(kept.single().rect.width, kept.single().rect.height), 1e-3f, "side $side")
        }
    }

    @Test
    fun theShorterSideDecidesWhicheverAxisIsShorterAndAnInvertedAspectChangesNothing() {
        val rules = listOf(ScoreSizeRule(16, 0.2f), ScoreSizeRule(48, 0.4f))
        val p = profile(rules)
        // Wide and tall boxes with the same shorter side, 16 and 17: 16 uses rule 1, 17 rule 2.
        val rows = listOf(
            row(10f, 10f, 210f, 26f, 0.2f), // 200 x 16: kept
            row(300f, 10f, 316f, 210f, 0.2f), // 16 x 200: kept
            row(10f, 300f, 227f, 317f, 0.2f), // 217 x 17: rule 2 needs 0.4, dropped
            row(400f, 300f, 417f, 517f, 0.39f), // 17 x 217: rule 2 needs 0.4, dropped
            row(10f, 500f, 227f, 517f, 0.4f), // 217 x 17: kept
        )
        assertEquals(listOf(0.2f, 0.2f, 0.4f), onePass(p, rows = rows).map { it.score }.sorted())
    }

    @Test
    fun aSingleRuleEqualToTheBaseAndTheEmptyListChangeNothing() {
        val random = Random(99)
        val old = DetectorProfile(generic(), 640, 640, 0.5f, ANY_SHA256)
        val same = listOf(
            profile(emptyList()),
            profile(listOf(ScoreSizeRule(4, 0.5f))),
            profile(listOf(ScoreSizeRule(640, 0.5f))),
            profile(List(4) { ScoreSizeRule(10 * (it + 1), 0.5f) }),
        )
        repeat(60) {
            val rows = List(random.nextInt(1, 40)) {
                val l = random.nextFloat() * 500f
                val t = random.nextFloat() * 500f
                row(l, t, l + 2f + random.nextFloat() * 120f, t + 2f + random.nextFloat() * 120f, random.nextFloat())
            }
            val expected = onePass(old, rows = rows)
            for (p in same) assertEquals(expected, onePass(p, rows = rows), "${p.sizeRules}")
        }
    }

    // ---- formats ---------------------------------------------------------------------------------------------------

    @Test
    fun everyBoxFormatAndRowLayoutUsesTheSameBands() {
        val rules = listOf(ScoreSizeRule(16, 0.2f), ScoreSizeRule(32, 0.3f))
        // Integer-valued floats and even sizes keep every format exact, so the edges are exactly 16 and 32.
        val boxes = listOf(
            listOf(100f, 100f, 16f, 16f, 0.2f), // side 16, rule 1, kept
            listOf(300f, 100f, 16f, 18f, 0.2f), // side 16, kept
            listOf(100f, 300f, 18f, 18f, 0.2f), // side 18: rule 2 needs 0.3, dropped
            listOf(300f, 300f, 32f, 32f, 0.3f), // side 32: kept
            listOf(500f, 300f, 34f, 34f, 0.3f.nextDown()), // side 34: base 0.5, dropped
            listOf(100f, 500f, 34f, 34f, 0.5f), // base: kept
        )
        val keptScores = listOf(0.2f, 0.2f, 0.3f, 0.5f)
        for (layout in listOf(RowLayout.ROWS, RowLayout.COLUMNS)) {
            val columns = layout == RowLayout.COLUMNS
            // XYWH: (x, y, w, h)
            val xywh = boxes.map { (x, y, w, h, s) -> row(x, y, w, h, s) }
            assertEquals(
                keptScores,
                onePass(profile(rules, generic(BoxFormat.XYWH, layout = layout)), columns, xywh).map { it.score }
                    .sorted(),
                "XYWH $layout",
            )
            // CXCYWH: the centre is the integer corner plus half the size
            val cxcywh = boxes.map { (x, y, w, h, s) -> row(x + w / 2f, y + h / 2f, w, h, s) }
            assertEquals(
                keptScores,
                onePass(profile(rules, generic(BoxFormat.CXCYWH, layout = layout)), columns, cxcywh).map { it.score }
                    .sorted(),
                "CXCYWH $layout",
            )
            // XYXY
            val xyxy = boxes.map { (x, y, w, h, s) -> row(x, y, x + w, y + h, s) }
            assertEquals(
                keptScores,
                onePass(profile(rules, generic(BoxFormat.XYXY, layout = layout)), columns, xyxy).map { it.score }
                    .sorted(),
                "XYXY $layout",
            )
        }
    }

    @Test
    fun normalizedBoxesAndPixelBoxesGiveTheSameDecisionAtEverySide() {
        // 512 x 512: dividing an integer by 512 and multiplying back is exact, so the edge cases are exact.
        val rules = listOf(ScoreSizeRule(20, 0.3f))
        val pixel = profile(rules, width = 512, height = 512)
        val normalized = profile(rules, generic(space = CoordinateSpace.NORMALIZED), width = 512, height = 512)
        for (side in 2..66) {
            val s = side.toFloat()
            val px = listOf(row(8f, 8f, 8f + s, 8f + s, 0.35f))
            val nm = listOf(row(8f / 512f, 8f / 512f, (8f + s) / 512f, (8f + s) / 512f, 0.35f))
            val a = onePass(pixel, rows = px)
            val b = onePass(normalized, rows = nm)
            assertEquals(side <= 20, a.size == 1, "pixel side $side")
            assertEquals(a.map { it.score }, b.map { it.score }, "normalized side $side")
        }
    }

    @Test
    fun normalizedBoxesUseTheWidthForXAndTheHeightForYOnANonSquareInput() {
        // 512 x 256: 1/8 across is 64 px, 1/16 down is 16 px. The shorter side is 16, not 32 (the x scale on y).
        val rules = listOf(ScoreSizeRule(16, 0.2f), ScoreSizeRule(32, 0.3f))
        val p = profile(rules, generic(space = CoordinateSpace.NORMALIZED), width = 512, height = 256)
        val wide = row(0.25f, 0.5f, 0.375f, 0.5625f, 0.2f) // 64 x 16
        val tall = row(0.5f, 0.0f, 0.53125f, 0.5f, 0.2f) // 16 x 128
        assertEquals(2, onePass(p, rows = listOf(wide, tall)).size, "both sit in the first band")
        // 256 / 16 = 16: a box 1/16 high at 0.2 is kept; at 0.2 a box 1/8 high (32 px) needs rule 2 and is dropped.
        val high32 = row(0.25f, 0.25f, 0.375f, 0.375f, 0.2f) // 64 x 32
        assertEquals(0, onePass(p, rows = listOf(high32)).size)
        assertEquals(1, onePass(p, rows = listOf(row(0.25f, 0.25f, 0.375f, 0.375f, 0.3f))).size)
    }

    // ---- the global pass against a tile pass -----------------------------------------------------------------------

    private val imageW = 700
    private val imageH = 560
    private val inW = 320
    private val inH = 256

    private fun tiled(
        rules: List<ScoreSizeRule>,
        settings: DetectionSettings = DetectionSettings(0.5f),
        rowsFor: (Int) -> List<FloatArray>,
    ): DetectionOutcome {
        val p = profile(rules, width = inW, height = inH)
        return TiledFaceDetector(ModelDetector(RowsSession(rowsFor = rowsFor), p), settings)
            .detect(FakeDetectionImage(imageW, imageH))
    }

    @Test
    fun theSameFaceIsLargerInATileSoTheSizeIsMeasuredInThePassThatFoundIt() {
        val rules = listOf(ScoreSizeRule(20, 0.3f))
        val passes = tiled(emptyList()) { emptyList() }.passes
        assertTrue(passes > 1, "the photo is tiled ($passes passes)")
        // Global pass: the face is 18 px (downscaled): rule 1, kept at 0.35. A tile sees it at 40 px: base, dropped.
        val small = row(100f, 100f, 118f, 118f, 0.35f)
        val large = row(100f, 100f, 140f, 140f, 0.35f)
        val global = tiled(rules) { pass -> if (pass == 0) listOf(small) else listOf(large) }
        assertEquals(listOf(0.35f), global.faces.map { it.score }, "found by the global pass only")
        assertEquals(1, global.faces.size)
        // Only a tile finds it, at 40 px: not kept.
        assertEquals(emptyList(), tiled(rules) { pass -> if (pass == 0) emptyList() else listOf(large) }.faces)
        // Only a tile finds it, at 18 px (a face half the size in the tile): kept.
        val tileSmall = tiled(rules) { pass -> if (pass == 1) listOf(small) else emptyList() }
        assertEquals(listOf(0.35f), tileSmall.faces.map { it.score })
        // Without rules none of these is kept.
        assertEquals(emptyList(), tiled(emptyList()) { pass -> if (pass == 0) listOf(small) else listOf(large) }.faces)
    }

    /** An outcome as plain values: the merged parts are compared by face and rectangle (the class has no equals). */
    private fun same(expected: DetectionOutcome, actual: DetectionOutcome, what: String) {
        assertEquals(expected.copy(parts = emptyList()), actual.copy(parts = emptyList()), what)
        assertEquals(
            expected.parts.map { it.face to it.rect },
            actual.parts.map { it.face to it.rect },
            "$what: parts",
        )
    }

    @Test
    fun rawScoresSurviveTheMergeAndNoFaceCarriesAScoreTheModelDidNotEmit() {
        var admitted = 0
        repeat(60) { case ->
            val rules = listOf(ScoreSizeRule(24, 0.25f), ScoreSizeRule(60, 0.4f))
            val emitted = HashSet<Float>()
            val rowsFor = { pass: Int ->
                val r = Random(case * 100 + pass)
                List(r.nextInt(0, 14)) {
                    val s = 4f + r.nextFloat() * 90f
                    val l = r.nextFloat() * (inW - s)
                    val t = r.nextFloat() * (inH - s)
                    // Scores in 0.05 steps: ties between candidates are likely, so the merge's order matters.
                    val score = 0.05f * (1 + r.nextInt(19))
                    emitted += score
                    row(l, t, l + s, t + s * (1f + r.nextFloat() * 0.2f), score)
                }
            }
            val out = tiled(rules, rowsFor = rowsFor)
            for (f in out.faces) {
                assertTrue(f.score in emitted, "case $case: score ${f.score} was emitted by the model")
                if (f.score < 0.5f) admitted++
            }
            // The same run again gives the same outcome.
            same(out, tiled(rules, rowsFor = rowsFor), "case $case: deterministic")
        }
        assertTrue(admitted > 0, "some faces were admitted by a rule below the base")
    }

    @Test
    fun noRulesAndRulesEqualToTheBaseGiveTheSameOutcomeThroughTheTilerAsThe012Profile() {
        repeat(30) { case ->
            val rowsFor = { pass: Int ->
                val r = Random(case * 100 + pass)
                List(r.nextInt(0, 14)) {
                    val s = 4f + r.nextFloat() * 90f
                    val l = r.nextFloat() * (inW - s)
                    val t = r.nextFloat() * (inH - s)
                    row(l, t, l + s, t + s, 0.02f + r.nextFloat() * 0.97f)
                }
            }
            val old = TiledFaceDetector(
                ModelDetector(RowsSession(rowsFor = rowsFor), DetectorProfile(generic(), inW, inH, 0.5f, ANY_SHA256)),
                DetectionSettings(0.5f),
            ).detect(FakeDetectionImage(imageW, imageH))
            same(old, tiled(emptyList(), rowsFor = rowsFor), "case $case: empty list")
            same(old, tiled(listOf(ScoreSizeRule(4, 0.5f)), rowsFor = rowsFor), "case $case: one rule = base")
            same(
                old,
                tiled(List(4) { ScoreSizeRule(10 * (it + 1), 0.5f) }, rowsFor = rowsFor),
                "case $case: four rules = base",
            )
        }
    }

    // ---- rows read at the lower threshold ----------------------------------------------------------------------------

    @Test
    fun aMalformedRowAtOrAboveTheLowestThresholdFailsClosedWhateverItsBand() {
        val rules = listOf(ScoreSizeRule(16, 0.2f))
        val p = profile(rules)
        // Inverted box at 0.25: above the lowest threshold 0.2 -> checked and refused, even though 0.25 < 0.5 for
        // every size outside the rule. Without rules the row is below the threshold and never read.
        val inverted = row(50f, 50f, 40f, 60f, 0.25f)
        val e = assertFailsWith<OutputCheckFailed> { onePass(p, rows = listOf(inverted)) }
        assertEquals(listOf(ModelDetector.BOX_INVERTED), e.findings)
        assertEquals(emptyList(), onePass(profile(emptyList()), rows = listOf(inverted)))
        // Just below the lowest threshold it is not read either.
        assertEquals(emptyList(), onePass(p, rows = listOf(row(50f, 50f, 40f, 60f, 0.2f.nextDown()))))
        // A box far beyond the technical bounds at 0.25 (a band that would reject it) is refused the same way.
        val huge = row(0f, 0f, 5000f, 5000f, 0.25f)
        val b = assertFailsWith<OutputCheckFailed> { onePass(p, rows = listOf(huge)) }
        assertEquals(listOf(ModelDetector.BOX_BOUNDS), b.findings)
        assertEquals(emptyList(), onePass(profile(emptyList()), rows = listOf(huge)))
    }

    // ---- limits ------------------------------------------------------------------------------------------------------

    private val threeSmall = listOf(
        row(10f, 10f, 20f, 20f, 0.3f),
        row(100f, 10f, 110f, 20f, 0.3f),
        row(200f, 10f, 210f, 20f, 0.3f),
    )

    @Test
    fun theInPassNmsBoundCountsTheBoxesARuleAdmittedAndFailsClosed() {
        val rules = listOf(ScoreSizeRule(16, 0.3f))
        fun run(r: List<ScoreSizeRule>, bound: Long) = TiledFaceDetector(
            ModelDetector(RowsSession { threeSmall }, profile(r)),
            DetectionSettings(0.5f, maxNmsWork = bound),
        ).detect(FakeDetectionImage(640, 640))
        // 0 + 1 + 2 = 3 pair checks for the three admitted boxes.
        val e = assertFailsWith<OutputCheckFailed> { run(rules, 2) }
        assertEquals(listOf(ModelDetector.TOO_MANY_NMS_PAIR_CHECKS), e.findings)
        assertEquals(3L, e.pairChecks)
        assertEquals(2L, e.pairCheckLimit)
        val ok = run(rules, 3)
        assertEquals(3, ok.faces.size)
        assertEquals(3L, ok.nmsWork)
        // The same bound without rules is not reached: nothing is admitted.
        assertEquals(0, run(emptyList(), 2).faces.size)
    }

    @Test
    fun theMergeCandidateBoundCountsTheBoxesARuleAdmittedAndFailsClosed() {
        val rules = listOf(ScoreSizeRule(16, 0.3f))
        fun run(r: List<ScoreSizeRule>, bound: Int) = TiledFaceDetector(
            ModelDetector(RowsSession { threeSmall }, profile(r)),
            DetectionSettings(0.5f, maxMergeCandidates = bound),
        ).detect(FakeDetectionImage(640, 640))
        val e = assertFailsWith<OutputCheckFailed> { run(rules, 2) }
        assertEquals(listOf(ModelDetector.TOO_MANY_MERGE_CANDIDATES), e.findings)
        assertEquals(3, run(rules, 3).faces.size)
        assertEquals(0, run(emptyList(), 2).faces.size)
    }

    @Test
    fun theMaskCountBoundCountsTheBoxesARuleAdmittedAndFailsClosed() {
        val rules = listOf(ScoreSizeRule(16, 0.3f))
        fun run(r: List<ScoreSizeRule>, bound: Int) = TiledFaceDetector(
            ModelDetector(RowsSession { threeSmall }, profile(r)),
            DetectionSettings(0.5f, maxMasks = bound),
        ).detect(FakeDetectionImage(640, 640))
        val e = assertFailsWith<OutputCheckFailed> { run(rules, 2) }
        assertEquals(listOf(ModelDetector.TOO_MANY_MASKS), e.findings)
        assertEquals(3L, e.maskCount)
        assertEquals(3, run(rules, 3).faces.size)
        assertEquals(0, run(emptyList(), 2).faces.size)
    }
}
