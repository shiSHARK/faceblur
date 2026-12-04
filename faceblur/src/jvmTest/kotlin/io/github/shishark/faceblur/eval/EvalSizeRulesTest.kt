// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.eval

import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.FaceMaskException
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.ScoreSizeRule
import io.github.shishark.faceblur.detect.RunnerRuntime
import io.github.shishark.faceblur.detect.TensorRunner
import io.github.shishark.faceblur.detect.YUNET_STRIDES
import io.github.shishark.faceblur.detect.testYuNetModel
import io.github.shishark.faceblur.gradientPixels
import io.github.shishark.faceblur.image.IntArrayPixels
import io.github.shishark.faceblur.internal.model.Sha256
import io.github.shishark.faceblur.jvm.Json
import io.github.shishark.faceblur.jvm.JvmTestRuntime
import io.github.shishark.faceblur.testmodel.Onnx
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.ln
import kotlin.math.min
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * QA checks of the size rules in faceblur-eval (0.1.3 item 5): the profile file's values, the threshold sweep with
 * rules against full reruns (a rule above a swept threshold counts as that threshold), and the tool end to end.
 */
class EvalSizeRulesTest {
    private val root: File = Files.createTempDirectory("faceblur-eval-rules-test").toFile()

    @BeforeTest
    fun install() = JvmTestRuntime.install()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private val modelBytes = Onnx.yunetModel(640, 640)
    private val sha = Sha256.hex(modelBytes)

    private fun profileText(rules: String) =
        """{"format": "YuNetLayout", "inputWidth": 640, "inputHeight": 640, "scoreThreshold": 0.5,
            "expectedSha256": "$sha" $rules}"""

    // ---- the profile file -------------------------------------------------------------------------------------------

    @Test
    fun theProfileFileRefusesRulesThatAreNotWholeNumbersOrNotNumbers() {
        fun parse(rules: String) = ProfileFile.parse(profileText(", \"sizeRules\": $rules"))
        assertEquals(1, parse("""[{"maxFaceSide": 24, "scoreThreshold": 0.3}]""").sizeRules.size)
        // A whole number written as 24.0 is accepted; 24.5, a string, null and a missing value are input errors.
        assertEquals(24, parse("""[{"maxFaceSide": 24.0, "scoreThreshold": 0.3}]""").sizeRules.single().maxFaceSide)
        for (bad in listOf(
            """[{"maxFaceSide": 24.5, "scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": "24", "scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": null, "scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": 24, "scoreThreshold": "0.3"}]""",
            """[{"maxFaceSide": 24, "scoreThreshold": null}]""",
            """[{"scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": 3000000000, "scoreThreshold": 0.3}]""",
            """[null]""",
            """{"maxFaceSide": 24, "scoreThreshold": 0.3}""",
            """"rules"""",
        )) {
            assertFailsWith<EvalInputError>(bad) { parse(bad) }
        }
        // Values outside the library's ranges are the library's own InvalidConfiguration("sizeRules").
        for (bad in listOf(
            """[{"maxFaceSide": 3, "scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": 641, "scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": 24, "scoreThreshold": 0}]""",
            """[{"maxFaceSide": 24, "scoreThreshold": 0.6}]""",
            """[{"maxFaceSide": 24, "scoreThreshold": 0.4}, {"maxFaceSide": 24, "scoreThreshold": 0.4}]""",
            """[{"maxFaceSide": 24, "scoreThreshold": 0.4}, {"maxFaceSide": 48, "scoreThreshold": 0.3}]""",
            """[{"maxFaceSide": 8, "scoreThreshold": 0.1}, {"maxFaceSide": 16, "scoreThreshold": 0.1},
               {"maxFaceSide": 24, "scoreThreshold": 0.1}, {"maxFaceSide": 32, "scoreThreshold": 0.1},
               {"maxFaceSide": 40, "scoreThreshold": 0.1}]""",
        )) {
            val e = assertFailsWith<FaceMaskException.InvalidConfiguration>(bad) {
                parse(bad)
            }
            assertEquals("sizeRules", e.parameter, bad)
        }
    }

    // ---- the sweep ----------------------------------------------------------------------------------------------------

    /**
     * Six disjoint faces whatever the input: two of 16 px (scores 0.22, 0.42), two of 32 px (0.32, 0.62) and two of
     * 64 px (0.46, 0.82), each at its own cell of the stride-8, stride-16 and stride-32 grids.
     */
    private class SixFacesRunner : TensorRunner {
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
            val faces = listOf(
                Triple(8, 10 * 80 + 10, 0.22f),
                Triple(8, 10 * 80 + 30, 0.42f),
                Triple(16, 20 * 40 + 10, 0.32f),
                Triple(16, 20 * 40 + 30, 0.62f),
                Triple(32, 12 * 20 + 6, 0.46f),
                Triple(32, 12 * 20 + 14, 0.82f),
            )
            for ((s, idx, score) in faces) {
                m.getValue("cls_$s")[idx] = score
                m.getValue("obj_$s")[idx] = score
                m.getValue("bbox_$s")[idx * 4 + 2] = ln(2f)
                m.getValue("bbox_$s")[idx * 4 + 3] = ln(2f)
            }
            return m
        }
    }

    private fun profile(threshold: Float, rules: List<ScoreSizeRule>) =
        DetectorProfile(DetectionFormat.YuNetLayout(), 640, 640, threshold, sha, 1.6f, 1.8f, rules)

    private val rules = listOf(ScoreSizeRule(20, 0.35f), ScoreSizeRule(40, 0.45f))

    @Test
    fun eachSweptThresholdEqualsAFullRerunWithTheRulesAboveItClampedToIt() {
        val thresholds = listOf(0.15f, 0.3f, 0.5f, 0.7f)
        val img = IntArrayPixels(640, 480, gradientPixels(640, 480))
        val counts = ArrayList<Int>()
        ThresholdSweep(
            testYuNetModel(profile(0.5f, rules)),
            thresholds,
            FaceMaskerConfig(),
            RunnerRuntime(SixFacesRunner()),
        ).use { sweep ->
            val results = sweep.run(img).map { it.getOrThrow() }
            for ((i, t) in sweep.thresholds.withIndex()) {
                // The rerun: this threshold is the profile's base and every rule above it is lowered to it.
                val clamped = rules.map { ScoreSizeRule(it.maxFaceSide, min(it.scoreThreshold, t)) }
                FaceMasker.forTest(
                    testYuNetModel(profile(t, clamped)),
                    FaceMaskerConfig(),
                    RunnerRuntime(SixFacesRunner()),
                ).use { brute ->
                    val d = brute.detect(img)
                    assertEquals(d.faces, results[i].faces, "threshold $t: boxes and scores bit-identical")
                    assertEquals(d.toMaskPlan().masks, results[i].toMaskPlan().masks, "threshold $t: same masks")
                    counts += d.faces.size
                }
            }
        }
        // 16 px faces use min(0.35, t), 32 px faces min(0.45, t), 64 px faces t. Without rules: 6, 5, 2, 1.
        assertEquals(listOf(6, 5, 3, 3), counts)
    }

    @Test
    fun theSweepWithoutRulesIsTheUnchangedBaseline() {
        val thresholds = listOf(0.15f, 0.3f, 0.5f, 0.7f)
        val img = IntArrayPixels(640, 480, gradientPixels(640, 480))
        ThresholdSweep(
            testYuNetModel(profile(0.5f, emptyList())),
            thresholds,
            FaceMaskerConfig(),
            RunnerRuntime(SixFacesRunner()),
        ).use { sweep ->
            assertEquals(listOf(6, 5, 2, 1), sweep.run(img).map { it.getOrThrow().faces.size })
        }
    }

    // ---- the tool end to end ------------------------------------------------------------------------------------------

    private fun toolRun(rulesText: String): List<Int> {
        val images = File(root, "images").apply { mkdirs() }
        val grey = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB).apply {
            setRGB(0, 0, 640, 480, IntArray(640 * 480) { 0x808080 }, 0, 640)
        }
        ImageIO.write(grey, "png", File(images, "a.png"))
        val model = File(root, "model.onnx").apply { writeBytes(modelBytes) }
        File(root, "truth.json").writeText(
            """{"format": "faceblur-gt", "version": 1, "images": [{"file": "a.png", "faces": []}]}""",
        )
        File(root, "profile.json").writeText(profileText(rulesText))
        val out = ByteArrayOutputStream()
        val json = File(root, "totals.json")
        val code = FaceblurEval.run(
            arrayOf(
                "--model", model.path, "--profile", File(root, "profile.json").path, "--images", images.path,
                "--truth", File(root, "truth.json").path, "--thresholds", "0.15,0.3,0.7", "--json", json.path,
            ),
            PrintStream(out, true, "UTF-8"),
            RunnerRuntime(SixFacesRunner()),
        )
        assertEquals(0, code, out.toString("UTF-8"))
        @Suppress("UNCHECKED_CAST")
        val rows = (Json.parse(json.readText()) as Map<String, Any?>)["thresholds"] as List<Map<String, Any?>>
        // No ground truth: every mask is a false one, so the count of false masks is the count of faces found.
        return rows.sortedBy { (it["threshold"] as Number).toDouble() }.map { (it["falseMasks"] as Number).toInt() }
    }

    @Test
    fun theToolReadsTheProfilesRulesAndAppliesThemToEverySweptThreshold() {
        // The rows are 0.15, 0.3, 0.5 (the profile's) and 0.7.
        assertEquals(listOf(6, 5, 2, 1), toolRun(""), "no rules")
        assertEquals(
            listOf(6, 5, 3, 3),
            toolRun(
                """, "sizeRules": [{"maxFaceSide": 20, "scoreThreshold": 0.35},
                    {"maxFaceSide": 40, "scoreThreshold": 0.45}]""",
            ),
            "the rules of the profile file",
        )
    }

    @Test
    fun aProfileFileWithInvalidRulesIsRefusedAsAnInputError() {
        val e = assertFailsWith<EvalInputError> {
            toolRun(""", "sizeRules": [{"maxFaceSide": 640, "scoreThreshold": 0.6}]""")
        }
        assertTrue(e.message!!.startsWith("profile refused: InvalidConfiguration"), e.message)
        assertTrue(e.message!!.contains("sizeRules"), e.message)
    }
}
