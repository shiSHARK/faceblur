// SPDX-License-Identifier: Apache-2.0
package io.github.shishark.faceblur.jvm

import io.github.shishark.faceblur.FaceBox
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.FaceMaskerConfig
import io.github.shishark.faceblur.Mask
import io.github.shishark.faceblur.MaskPlan
import io.github.shishark.faceblur.MaskShape
import io.github.shishark.faceblur.MaskStyle
import io.github.shishark.faceblur.MaskingConfig
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The JVM test runtime turns off the KleidiAI matrix kernels of the runtime's math library (`mlas.disable_kleidiai`),
 * so that the exact golden values do not depend on the CPU; the library's own bindings keep the runtime's default
 * kernels. This test runs the images of [GoldenOutputJvmTest] (the public fixtures and the 1,920 × 1,280 composite)
 * with both and requires, on every image and for every mask style:
 * - (a) the run with the default kernels finds the same number of faces as the run with the kernels off;
 * - (b) every pixel inside every face box of the kernels-off run is opaque-masked in the masked output of the
 *   default-kernels run: its centre lies inside a mask of that output (masks are fully opaque inside), its alpha is
 *   255, and its value does not depend on the photo (the same masks written on a copy whose pixels inside those boxes
 *   are inverted give the same value there).
 * It prints whether the two runs' boxes differed, so a run on a CPU with the Arm SME extension shows that it compared
 * two different results. One runtime thread, as in the golden test. Needs the reference model (a local fixture,
 * config/local-fixture-tests.txt).
 */
class KleidiAiMaskJvmTest {
    @Test
    fun withTheDefaultKernelsEveryFaceOfTheKernelsOffRunIsFoundAndOpaqueMaskedInEveryStyle() {
        val model = TestModels.yunet()
        val images = GoldenImages.images()
        assertEquals(23, images.size, "the public fixture set and the composite")
        val reference = LinkedHashMap<String, List<FaceBox>>()
        FaceMasker.forTest(model, FaceMaskerConfig(onnxThreads = 1), OrtModelRuntime(disableKleidiAi = true)).use {
            for ((name, image) in images) reference[name] = it.detect(image()).faces
        }
        val defaultKernels = OrtModelRuntime(disableKleidiAi = false)
        val problems = ArrayList<String>()
        val differing = ArrayList<String>()
        var largestShift = 0.0
        var checked = 0L
        for (style in MaskStyle.entries) {
            val config = FaceMaskerConfig(MaskingConfig(style = style), onnxThreads = 1)
            FaceMasker.forTest(model, config, defaultKernels).use { masker ->
                for ((name, image) in images) {
                    val original = image()
                    val boxes = reference.getValue(name)
                    val output = original.copy()
                    val result = masker.maskInPlace(output)
                    if (result.faces.size != boxes.size) {
                        problems += "$name $style: ${result.faces.size} faces with the default kernels, " +
                            "${boxes.size} with the kernels off"
                    }
                    if (style == MaskStyle.entries.first() && result.faces != boxes) {
                        differing += name
                        largestShift = maxOf(largestShift, largestEdgeShift(boxes, result.faces))
                    }
                    val inside = pixelsInside(boxes, original.width, original.height)
                    val inverted = original.copy()
                    for (i in inside) inverted.data[i] = inverted.data[i] xor 0x00FFFFFF
                    masker.applyMasks(inverted, MaskPlan(original.width, original.height, result.masks))
                    var notMasked = 0
                    for (i in inside) {
                        val x = i % original.width
                        val y = i / original.width
                        val opaque = output.data[i] ushr 24 == 0xFF
                        if (!opaque || output.data[i] != inverted.data[i] || result.masks.none { it.covers(x, y) }) {
                            notMasked++
                        }
                    }
                    checked += inside.size
                    if (notMasked > 0) {
                        problems += "$name $style: $notMasked of ${inside.size} pixels inside the kernels-off boxes " +
                            "are not opaque-masked with the default kernels"
                    }
                }
            }
        }
        val comparison =
            if (differing.isEmpty()) {
                "are identical to the kernels-off boxes on all ${images.size} images (no difference was exercised)"
            } else {
                "DIFFER from the kernels-off boxes on ${differing.size} of ${images.size} images " +
                    "(largest edge shift ${"%.3e".format(largestShift)} px)"
            }
        println(
            "KleidiAiMaskJvmTest: boxes with the default kernels $comparison; $checked box pixels checked over " +
                "${MaskStyle.entries.size} styles",
        )
        assertTrue(checked > 0, "no face box was checked")
        assertEquals(emptyList(), problems, problems.joinToString("\n"))
    }

    /** Indices of the pixels that overlap any of [boxes] (partly covered edge pixels included), inside the image. */
    private fun pixelsInside(boxes: List<FaceBox>, width: Int, height: Int): IntArray {
        val seen = BooleanArray(width * height)
        for (b in boxes) {
            val x0 = floor(b.left).toInt().coerceIn(0, width)
            val x1 = ceil(b.right).toInt().coerceIn(0, width)
            val y0 = floor(b.top).toInt().coerceIn(0, height)
            val y1 = ceil(b.bottom).toInt().coerceIn(0, height)
            for (y in y0 until y1) for (x in x0 until x1) seen[y * width + x] = true
        }
        return seen.indices.filter { seen[it] }.toIntArray()
    }

    /** True when the centre of pixel ([x], [y]) lies inside the opaque part of this mask. */
    private fun Mask.covers(x: Int, y: Int): Boolean {
        val dx = (x + 0.5 - centerX) / radiusX
        val dy = (y + 0.5 - centerY) / radiusY
        return if (shape == MaskShape.ELLIPSE) dx * dx + dy * dy <= 1.0 else maxOf(abs(dx), abs(dy)) <= 1.0
    }

    /** For each box of [a], the smallest largest-edge difference to a box of [b]; the largest of these, in pixels. */
    private fun largestEdgeShift(a: List<FaceBox>, b: List<FaceBox>): Double = a.maxOfOrNull { p ->
        b.minOfOrNull { q ->
            maxOf(abs(p.left - q.left), abs(p.top - q.top), abs(p.right - q.right), abs(p.bottom - q.bottom))
                .toDouble()
        } ?: Double.POSITIVE_INFINITY
    } ?: 0.0
}
