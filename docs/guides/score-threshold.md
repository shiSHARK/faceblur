<!-- SPDX-License-Identifier: Apache-2.0 -->
# Score threshold: choosing it, checking it, and the per-photo limits

The score threshold (`DetectorProfile.scoreThreshold`, strictly between 0 and 1) decides which of the model's boxes
become masks: a box is kept when its probability is at or above the threshold. Your app chooses it and is responsible
for it. FaceBlur checks only that the value is in range; it does not judge whether it suits your model or your photos,
and it has no recommended value. A model that scores faces differently needs a different threshold, and a model update
can change the right value. Choose it with evidence from your own photos.

- A **higher** threshold masks fewer boxes, so more faces can be missed.
- A **lower** threshold never removes or shrinks a mask of a call that succeeds: every pixel masked at a higher
  threshold is also masked at a lower one. The price is more masks, more false masks on things that are not faces, and
  more work. A threshold far below the model's useful range can hit the limits below.
- If the model filters scores inside its own graph, faces below that cut-off are lost even when your threshold is
  lower, and FaceBlur cannot see this.

Detection can miss faces whatever the threshold.

## Step 1: check the profile on one image

A wrong profile (colour order, pixel scaling, box format, coordinate space, a threshold that is too high) can find no
faces while loading, creating the masker and masking all report success. `FaceMasker.checkProfile` is an optional
self-check: you give it a test image and the boxes of faces you know are in it; it reports the best overlap
(intersection over union) of each expected face with a detection.

```kotlin
import io.github.shishark.faceblur.ExpectedFace
import io.github.shishark.faceblur.FaceMasker
import io.github.shishark.faceblur.PixelImage

/** Call off the main thread. The boxes are pixels of [image], origin top-left, right and bottom exclusive. */
fun profileFindsKnownFace(masker: FaceMasker, image: PixelImage): Boolean {
    val result = masker.checkProfile(image, listOf(ExpectedFace(left = 100f, top = 200f, right = 180f, bottom = 300f)))
    // result.bestIoU holds the best overlap per expected face; result.detections holds every detected box.
    return result.allFound // true when every expected face overlaps a detection with IoU >= 0.5 (the default)
}
```

`allFound = false` means the model and profile did not find a face you know is there: check the profile before you rely
on this setup. `allFound = true` on one image says nothing about other photos. The helper never writes to the image,
never logs, and FaceBlur ships no test image for it; use one you are allowed to use.

## Step 2: measure the threshold with faceblur-eval

faceblur-eval is a command-line tool that runs your model and profile on your own annotated photos and prints, for a
list of thresholds, how many faces are covered, how many masks land on non-faces and how many photos failed. It runs
from a checkout of this repository (it is not part of any published artifact), has no network code, prints no file
names unless you ask, and writes images only when you pass `--overlays`. The results go to you only; FaceBlur
publishes no claim from them.

Prepare a folder with your photos and three files: the model, the ground truth and the profile. Ground truth (`faceblur-gt`, version 1) lists every photo you want
measured, also photos without faces; boxes are pixels of the photo as displayed, origin top-left:

```json
{ "format": "faceblur-gt", "version": 1,
  "images": [
    { "file": "photo1.jpg", "faces": [ { "x": 100, "y": 200, "w": 80, "h": 100 } ] },
    { "file": "photo2.jpg", "faces": [] } ] }
```

The profile file holds the values of your `DetectorProfile` (the same checks apply, including the required hash):

```json
{ "format": "YuNetLayout", "inputWidth": 640, "inputHeight": 640, "scoreThreshold": 0.5,
  "expectedSha256": "<64 hexadecimal digits>" }
```

Then, from the repository root (paths are relative to where you start Gradle):

```
./gradlew :faceblur:faceblurEval --args="--model my-eval/model.onnx --profile my-eval/profile.json --images my-eval/photos --truth my-eval/ground_truth.json --thresholds 0.3,0.4,0.6,0.7"
```

The task sets `ORT_DISABLE_TELEMETRY=1` for the tool itself. The profile's own threshold is always added to the sweep
and marked with `*`. The output starts with a contract report (model hash, size, inputs, outputs, warnings, runtime
and FaceBlur versions) and then one row per threshold:

```
threshold  protected        photos fully protected  recall   precision  false masks/photo  errors
0.3        ...
0.5*       ...
```

How to read the columns:

| Column | Meaning |
|---|---|
| protected | faces with at least 80 % of their box under the opaque part of a mask (`--coverage` changes the fraction) |
| photos fully protected | photos whose every face is protected, of the photos with at least one face |
| recall, precision | detections matched one-to-one to a face at IoU 0.5 (`--match-iou` changes it) |
| false masks/photo | masks on things that are neither a face nor an ignored face (a face with `"ignore": true` counts neither as found nor as missed), per photo |
| errors | photos where FaceBlur stopped with an error at that threshold; their faces count as missed |

"Protected" is this tool's coverage measure on your photos; it is not a guarantee that faces in other photos are covered.

Pick the threshold from your own table: lower it until the faces you must cover are covered, and stop before false
masks or errors make the result unusable for your product. Photos that cannot be read stay in the totals and count as
missed; the tool says `image N: unreadable` and never prints a name. Re-run the sweep whenever you change the model or
the profile. The tool's own reference, including `--per-image`, `--overlays` and `--json`, is in the
[tool's README](../../faceblur/src/jvmTest/kotlin/io/github/shishark/faceblur/eval/README.md).

## Optional: lower thresholds for smaller faces (size rules)

Small, distant faces often get lower scores than large ones. `DetectorProfile.sizeRules` (from 0.1.3) lets boxes up
to a given size use a lower threshold than `scoreThreshold`; larger boxes keep `scoreThreshold`. Rules never raise a
threshold. They are optional: without them nothing changes.

```kotlin
import io.github.shishark.faceblur.DetectionFormat
import io.github.shishark.faceblur.DetectorProfile
import io.github.shishark.faceblur.ScoreSizeRule

val profile = DetectorProfile(
    DetectionFormat.YuNetLayout(), 640, 640,
    scoreThreshold = 0.5f,
    expectedSha256 = "<64 hexadecimal digits>",
    sizeRules = listOf(
        ScoreSizeRule(maxFaceSide = 16, scoreThreshold = 0.3f), // boxes up to 16 px: 0.3
        ScoreSizeRule(maxFaceSide = 32, scoreThreshold = 0.4f), // boxes above 16 and up to 32 px: 0.4
    ), // larger boxes: 0.5
)
```

Swift: `DetectorProfile(..., sizeRules: [ScoreSizeRule(maxFaceSide: 16, scoreThreshold: 0.3)])`. Java:
`new DetectorProfile.Builder()...sizeRules(List.of(new ScoreSizeRule(16, 0.3f))).build()`.

- **What "size" means.** The shorter side of the box in pixels of the model input, in the detector pass that found
  it (for `NORMALIZED` boxes: the box values times the input width and height). The same face is larger in a tile
  than in the whole-photo pass, which shrinks the photo to the model input. The first rule whose `maxFaceSide` is at
  least that size applies; a box exactly at `maxFaceSide` uses that rule.
- **Allowed values.** At most 4 rules; `maxFaceSide` from 4 to the smaller input side, strictly increasing; each
  threshold above 0, at most `scoreThreshold`, and not lower than the threshold of the rule before it. Anything else is
  refused with `InvalidConfiguration("sizeRules")`.
- **What holds** (for calls that succeed): a profile with rules masks every pixel that the same profile without
  rules masks, and lowering the lowest threshold of the profile (the first rule's) never removes or shrinks a mask.
- **What does not hold.** Raising or lowering a *higher* threshold (`scoreThreshold` or a later rule's) while a
  rule keeps a lower one can move masks: a box that is newly admitted can score above a box that only a rule admitted
  and win the merge against it, so some pixels masked before may no longer be masked. Compare such profiles with
  faceblur-eval before you ship them.
- **The price.** Lower thresholds find more small faces and also more false masks on things that are not faces, and
  more work. They can reach the per-photo limits below; the error message then names the lowest rule threshold as
  well. A face kept by a rule reports the model's own score, which is below `scoreThreshold`.

> **Warning.** Size rules are part of your threshold choice: you are responsible for them. Measure each set of rules
> with faceblur-eval (its profile file takes the same `"sizeRules"`) against the same profile without rules, on your
> own photos, and re-measure when you change the model, the input size or the rules.

## The limits that fail safely

Two per-photo limits exist so that a threshold that is far too low for the model cannot run for a long time or use a
large amount of memory. They are generous technical limits; exceeding one fails safely: the call throws a
`FaceMaskException.ModelOutputInvalid`, nothing is written, and the image is untouched. FaceBlur never drops boxes or
truncates a list to stay under a limit.

| Limit | Value | Error code |
|---|---|---|
| Masks per photo | 65,536; also the masks' summed working area at most 32 times max(image pixels, 1,048,576), a generous technical limit; exceeding it fails safely | `TOO_MANY_MASKS` |
| Duplicate-removal work per photo (box pair checks inside the detector passes) | 240,000,000 | `TOO_MANY_NMS_PAIR_CHECKS` |

Both errors say what was reached and which threshold was in use, and give the same advice. For example (the second
text is the output of a run with a very low threshold on a synthetic noise image; the first is the text pinned by the
library's tests):

```
Model output invalid: TOO_MANY_MASKS. 65,537 masks at score threshold 0.05 exceed the limit of 65,536: the score threshold is very likely too low for this model; check it with faceblur-eval.
Model output invalid: TOO_MANY_NMS_PAIR_CHECKS. 240,000,001 box pair checks of the duplicate removal at score threshold 0.001 exceed the limit of 240,000,000: the score threshold is very likely too low for this model; check it with faceblur-eval.
```

What to do when you see one:

1. Read the count and the threshold in the message. The threshold is the profile's value for this model.
2. The threshold is very likely too low for this model. Run the sweep in Step 2 with higher thresholds (for example
   `--thresholds 0.3,0.5,0.7`) and pick a value at which no photo fails and the faces you need are covered.
3. Do not publish the original in place of the masked image. The call produced no masked image.

The findings are string codes: treat any `ModelOutputInvalid` as a failure and do not match the list of codes
exhaustively. A plan that you build yourself with more than 65,536 masks, or whose summed working area is too large,
fails earlier with `InvalidConfiguration` (`masks`). When you call `applyMasks`, no detection runs, so only the mask
count and the summed working-area limits apply, and they fail as `InvalidConfiguration` (`masks`).

## Other warnings

- `SMALL_INPUT` (in `ModelInfo.warnings` and `Detection.warnings`): the model's input is small for the working size,
  so medium-size faces may be missed between the tile passes and the whole-photo pass. Measure with faceblur-eval.
- For photos, pass `detect` and `maskInPlace` the image at a long side of at least 3,500 px (or its own size if it is
  smaller) and scale down only after masking; detection quality depends on the face size in pixels.
- `TILES_SKIPPED_LARGE_FACE` (in the warnings of each result, with `tilePassesSkipped = true`): the opt-in tile skip
  below skipped this photo's tile passes. Show it to the user.

## Opt-in: skip the tile passes on a large face (weakens protection)

Off by default. `FaceMaskerConfig(largeFaceTileSkip = LargeFaceTileSkip(minScore = ...))` (Swift:
`FaceMaskerConfiguration(largeFaceTileSkip: try LargeFaceTileSkip(minScore: ...))`; Java:
`new FaceMaskerConfig.Builder().largeFaceTileSkip(new LargeFaceTileSkip(0.8f)).build()`, where 0.8 is an example)
makes a close portrait faster:
when the whole-photo pass finds a face whose own score is at least `minScore` and whose box, clipped to the image,
covers at least `minFaceArea` of the image area (0.25 to 1.0, default 0.30), no tile pass runs.

What is lost: when it triggers, only the whole-photo pass runs, so smaller faces (for example people in the
background) that only the tile passes would find stay unmasked. At a 3,500 px working size and a 640 px model input,
the whole-photo pass finds faces of about 55 to 88 px or more, if the detector needs faces of 10 to 16 px at its input
(an estimate: 10 to 16 px × 3,500 / 640); a model that needs larger faces needs more. A false large face with a high score also turns the tile passes off. Every result says when it
happened (`tilePassesSkipped` on `Detection`, `MaskResult` and `FileResult`, and the warning
`TILES_SKIPPED_LARGE_FACE`): show it to the user, so that they check the photo for other people.

`minScore` has no default and must be at least the profile's `scoreThreshold` (and below 1); otherwise creating the
masker fails with `InvalidConfiguration` (`minScore`). It does not move with the threshold, so a lower threshold
still never removes or shrinks a mask. Choose it, and decide whether to use the option at all, with faceblur-eval on
your own photos. A photo that fits the model input needs no tiles and is not affected; `PlanMasker` and calls that
apply a given plan detect nothing and never report it.
