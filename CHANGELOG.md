<!-- SPDX-License-Identifier: Apache-2.0 -->
# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). The project follows
[Semantic Versioning](https://semver.org/); the API is not stable before 1.0, and breaking changes are listed here.

## [0.1.3] - 2026-12-04

### Added

- Opt-in `FaceMaskerConfig.largeFaceTileSkip` (`LargeFaceTileSkip(minScore, minFaceArea = 0.30)`), off by default; it
  weakens protection. When the whole-photo pass finds a face with a score of at least `minScore` whose box covers at
  least `minFaceArea` of the image, the tile passes are skipped, so smaller faces that only the tile passes would find
  (for example people in the background) stay unmasked. `minScore` is required and must be at least the profile's
  `scoreThreshold` (`InvalidConfiguration` when the masker is created). Every result reports a skip:
  `tilePassesSkipped` on `Detection`, `MaskResult` and `FileResult`, and the warning `TILES_SKIPPED_LARGE_FACE`.
  Show it to the user. With the option off, the faces, masks and files are the same as in 0.1.2. New constructor
  `FaceMaskerConfig(masking, onnxThreads, largeFaceTileSkip)` and `Builder.largeFaceTileSkip`; the existing
  constructors are unchanged.
- Optional score thresholds by face size: `DetectorProfile.sizeRules`, a list of up to 4 `ScoreSizeRule(maxFaceSide,
  scoreThreshold)`, lets boxes up to a given size (the shorter box side in model-input pixels of the detector pass)
  use a lower threshold than `scoreThreshold`; rules never raise a threshold. Kotlin: a new `DetectorProfile`
  constructor whose last parameter is the rule list; Java: `DetectorProfile.Builder.sizeRules`; the 0.1.2
  constructors are unchanged and mean "no rules", which gives exactly the results of 0.1.2. A profile with rules masks
  every pixel the same profile without rules masks, and lowering the lowest threshold never removes or shrinks a mask;
  changing a higher threshold while a rule keeps a lower one can move masks (see the score-threshold guide). The
  `TOO_MANY_MASKS` and `TOO_MANY_NMS_PAIR_CHECKS` messages also name the lowest rule threshold. faceblur-eval reads
  `"sizeRules"` in its profile file.
- Rounded corners for `RECTANGLE` masks: `MaskingConfig.cornerRadius` (Swift: `MaskingConfiguration.cornerRadius`),
  0 to 1 of the mask's shorter half-side, default 0. The 0.1.2 constructor is unchanged; the radius is the last,
  required parameter of a new constructor (Java: `MaskingConfig.Builder.cornerRadius`). FaceBlur reduces the radius of a
  mask where needed so that the corner never cuts into the detected face box: every pixel that overlaps the box, even
  by a fraction of a pixel, is exactly as opaque as with square corners. The mask never covers less than an `ELLIPSE`
  with the same expansion. `Mask.cornerRadius` holds the radius in pixels, and a new `Mask.exact` overload
  takes one as given. Ignored for `ELLIPSE`; with 0 every mask and image is the same as before. Rounded masks are
  tested pixel by pixel, so with radius 1 the mask step takes about twice as long as with square corners.

### Changed

- `Detection.toMaskPlan(masking)` (Swift: `toMaskPlan(masking:)`) now applies the profile minimum too: the expansion
  per axis is the larger of the masking passed and `DetectorProfile.minMaskExpandX`/`minMaskExpandY`, as for every
  other mask of a detected face. Before, the masking was used as passed, so a masking below the profile minimum now
  gets the larger mask of that minimum.
- Masks can be made smaller than the default 1.6 × 1.8. `MaskingConfig.expandX`/`expandY` and
  `DetectorProfile.minMaskExpandX`/`minMaskExpandY` (Swift: `MaskingConfiguration`, `DetectorProfile`) accept 1.2 to 3.0
  for both shapes; the defaults are unchanged, and detected faces still get the larger of the profile minimum and the
  `MaskingConfig` value, so a smaller mask needs both lowered. Below the default a mask can leave forehead, chin, ears
  or hair visible. At 1.2 × 1.2 an `ELLIPSE` leaves the corners of the detected face box uncovered; a `RECTANGLE` covers
  the whole box. Lower the expansion only after checking your photos with faceblur-eval. Every configuration that was
  valid before gives the same masks as before, except the previous item.

## [0.1.2] - 2026-11-24

Patch release; the public API is unchanged. One version number covers the Maven artifact
`io.github.shishark:faceblur`, the `FaceBlurCore` XCFramework and the `faceblur-swift` Swift package.

### Changed

- Build scripts: the CI workflows resolve Maven Central through Google's mirror of it, with Maven Central itself as the
  fallback, because GitHub's shared runners are sometimes refused by Maven Central (HTTP 429). Two steps of
  `scripts/ci-steps.sh` install and report one Gradle init script. Dependency verification stays strict and unchanged,
  no cache is added, and `scripts/ci-local.sh` behaves as before.
- Detection runs two passes at a time. The first detection of a photo that needs at least two tiles opens a second
  runtime session, created and checked like the first, and the tiles alternate between the two sessions. The faces are
  merged in tile order, so the faces and masks are the same as with one session. Each session gets half of
  `onnxThreads` (2 each when it is 0, the default); with `onnxThreads = 1`, or when the runtime cannot create the second
  session, detection runs on one session. Every run of both sessions has the existing time limit, and a run that times
  out or fails in either session fails the call with the existing errors. `close()` releases both sessions. The
  second session keeps its own runtime memory: on Android a masker holds noticeably more native memory once it has
  detected a photo that needs tiles, until it is closed (iOS: a small increase). Close a masker when the screen or
  task that uses it ends; set `onnxThreads = 1` to keep a single session.
- A runtime session opened again after a timeout must report the same `modelInfo` as the first one; otherwise the call
  fails with `ModelOutputInvalid` (`RUN_FAILED`). A cancellation requested while that session was being opened is
  honoured before detection starts.
- Masking is faster, especially for large masks: each row of a mask is filled as one span, and only the pixels of the
  soft edge are computed one by one. The masked pixels are unchanged.
- Where masks overlap, the bigger mask is now drawn on top: the masks of a plan are drawn smallest first (masks of the
  same size in the plan's order), so a small mask, for example a part mask or a neighbouring face, no longer draws its
  soft edge or fill over the inside of a bigger one. Every pixel inside every mask stays opaque; only pixels that two
  masks reach can change. `MaskPlan.masks` and `MaskResult.masks` keep the plan's order.
- iOS: the thread contract of `OnnxBridgeFactory` is documented: `create` runs on a library thread, not on the app's
  thread; calls on one glue never overlap; a masker now uses two glues that may run at the same time;
  `OnnxBridge.close` runs on the masker's calling thread, on a library thread when the session cannot be opened, or,
  for a session given up while one of its passes is running (after a timeout, or a failure in the other session), on the
  library thread of that pass once it returns. A glue that assumed the main thread or one fixed thread must be checked.

### Fixed

- The read-back check of the mask copy compares every row run with the library's own copy of the masked pixels, as it
  already did for whole 64 × 64 blocks, so an image that changes the pixel array it is given fails closed.

## [0.1.1] - 2026-11-23

Bug-fix release; the public API is unchanged. One version number covers the Maven artifact
`io.github.shishark:faceblur`, the `FaceBlurCore` XCFramework and the `faceblur-swift` Swift package.

### Fixed

- A model run that never returns, or a model that never finishes loading, no longer blocks the masking call or the
  creation of a `FaceMasker`, on Android and on iOS. Every run and every runtime session creation has a time limit
  (the limit of one pass is the larger of 2 seconds and 20 times the duration of the check pass at creation; creating
  a session may take at most 60 seconds). A call still waiting at its limit ends with the existing error: `ModelOutputInvalid`
  with the finding `RUN_TIMEOUT` while masking, `ModelRejected` with `TIMEOUT` when creating a `FaceMasker`. Nothing is
  written and nothing of that run is used: the next call on the same `FaceMasker` opens a new runtime session first.
  Before, iOS could not stop a run and waited for it.
- A run that ONNX Runtime cannot stop (on iOS no run can be stopped) keeps a thread and its session's memory until it
  returns. Such runs and creations are therefore bounded process-wide: once the bound is reached, every `FaceMasker` in
  the process, also one with a healthy model, fails at once with the same errors (`RUN_TIMEOUT`, or `TIMEOUT` when
  creating) until one of them returns.
- Cancellation is unchanged: it is still read between passes, and a pass inside the runtime is not interrupted, but the
  time limit now ends the call.

### Changed

- Detection input and mask writing do less work (one pixel copy per detection pass, whole-tile mask writes); the
  output is unchanged.
- Android demo app: accessibility pass. Body text uses the primary text colour and the system-bar icons are dark on the
  light background (the dark theme keeps light icons); the photo preview stays in view while a mask is placed
  (landscape: beside the controls); title and status no longer take a third of the screen at 200 % font; Move and
  Resize announce the new position and size; focus moves to the new screen, the placing panel and the control that
  replaces a vanished one; errors and the model hash are read once, line by line; a mask larger than the photo reads at
  most 100 %.
- Build verification: the dependency-verification files of the root build and of the two consumer builds now list the
  Android aapt2 packages for Linux and Windows hosts, the Kotlin/Native toolchain archive for Windows hosts, and the
  module files that a build on Linux needs. Every entry is an exact SHA-256 value with its origin; verification stays
  strict.
- Build scripts: a helper in `scripts/` (`own_publication_trust.py`) lets a local or CI run of the consumer checks
  trust the library's own just-built publication for the duration of that run only and then restores the metadata
  file; the CI workflow and the consumer device-test script use it.

### Documentation

- The Swift and Kotlin Multiplatform iOS guides gain a "Known issue" section on the App Store validation messages
  ITMS-90360 / ITMS-90530 for `onnxruntime.framework`, with a build-phase workaround.
- The threading guide and the Android and Swift guides describe the run time limit and its errors.

## [0.1.0] - 2026-11-12

First release, for Android and iOS. One version number covers the Maven artifact `io.github.shishark:faceblur`, the
`FaceBlurCore` XCFramework and the `faceblur-swift` Swift package.

### Added

- `FaceMasker`: finds faces with the app's own model and covers them with opaque masks. `detect` returns the face
  boxes, `applyMasks` writes a mask plan (made or edited by the app) into an image, `maskInPlace` does both in place,
  and `checkProfile` is an optional self-check of a model and profile on a test image with known face boxes
  (`ExpectedFace`, `ProfileCheckResult`). One call at a time per instance; one instance per worker. Every call blocks:
  run it off the main thread. Calls take an optional `CancellationToken`.
- File mode: `maskFile` and `detectFile` read a JPEG, HEIC or PNG file, mask it and write a new JPEG built from the
  masked pixels, without the source's metadata unless the app opts in with an allow-list
  (`FileOptions`, `MetadataPolicy`, `OutputFormat.Jpeg`). Targets: `OutputTarget.NewFile` (with `replaceExisting`,
  default `false`) and `OutputTarget.OverwriteSource`, which replace a file in one step, and on Android the platform
  targets of `AndroidOutputTargets` for content Uris. The result, `FileResult`, reports the sizes, the faces, the
  masks and `gainMapRemoved`. On Android the stream form `maskJpeg` reads at most 64 MiB (`SourceTooLarge`); use the
  file or `Uri` form for larger inputs. Every output passes the library's own fail-closed structure and metadata check
  before it is kept.
- In-memory mode: `Bitmap` calls on Android, and on iOS the pixel-buffer forms through `FaceBlurIos.wrapRgba` and the
  Swift calls of `faceblur-swift`. Pixel access goes through the `PixelImage` and `MutablePixelImage` interfaces
  (non-premultiplied ARGB_8888 ints), so a large photo never has to be copied into one array. On Android 14 and newer, a
  `Bitmap` or source file with an HDR gain map is masked with the gain map removed (`MaskResult.gainMapRemoved`,
  `FileResult.gainMapRemoved`), so that a later encode cannot write the unmasked faces through it.
- `PlanMasker` (and `UprightBox`) for apps that bring their own detector: it loads no model and no runtime; the app
  supplies the face boxes.
- `DetectorModel.load` with `ModelSource.fromBytes` and `ModelSource.fromFile`. FaceBlur ships no model: the app
  provides it and is responsible for it, its licence and its training data. Loading checks, in this order, the size
  (default cap 50 MiB, `maxModelBytes` 1 to 2,147,483,639), the SHA-256 against the profile's `expectedSha256`
  (a file with another hash is never parsed), the structure of the ONNX file, and the model's inputs and outputs
  against the profile; only then does a runtime see the bytes. `ModelInfo` reports the loaded bytes and `warnings`
  (`SMALL_INPUT`).
- `DetectorProfile` (and `DetectorProfile.Builder` for Java) describes the app's model: `DetectionFormat.YuNetLayout`
  or `DetectionFormat.GenericDetections` (decoded rows or columns; box format, coordinate space, colour order, tensor
  layout, `PixelScaling`, `nmsInGraph`), input size 128 to 1,280 px, the score threshold, the expected SHA-256 and the
  smallest mask expansion. `expectedSha256` is required and non-null: a model with another hash is refused with
  `ModelIntegrity` before it is parsed. Compute the value with `shasum -a 256 model.onnx` and keep it in your app's
  code. FaceBlur checks the values technically and does not judge whether a model, profile or threshold suits the
  app's photos.
- Masks: `Mask` (`fromFace`, `manual`, `exact`), `MaskPlan`, `MaskingConfig` and `FaceMaskerConfig` (builders for
  Java). Masks are always opaque and can only be made larger than the defaults: a face's mask is 1.6 times the width
  and 1.8 times the height of its box by default, and these defaults are also the smallest values allowed
  (`MaskingConfig.expandX`/`expandY` and `DetectorProfile.minMaskExpandX`/`minMaskExpandY` accept 1.6 / 1.8 to 3.0;
  smaller values throw `FaceMaskException.InvalidConfiguration`). The styles are `GRADIENT_OVAL`, `SMOOTH_FILL` and
  `SOLID`, the shapes `ELLIPSE` and `RECTANGLE`. A lower score threshold never removes or shrinks a mask of a call that
  succeeds. No blur, pixelation or other reversible style exists.
- Memory: the in-place call reserves its whole working area before it writes the first pixel and checks it against the
  memory that is available now, together with the other running calls. If it does not fit it throws
  `NotEnoughMemory` and the image is untouched. The masks' summed working area is limited to 32 times the image area
  (at least 32 times 1,048,576 pixels); exceeding it fails safely with an actionable error. A call that fails with a
  `FaceMaskException` leaves the image untouched except after `MaskWriteFailed`; a cancellation never leaves a
  half-masked image. Recommendation: at most 2 masking calls in parallel on phones, masking off the main thread, and
  a way to cancel. See [Threading, cancellation and memory](docs/guides/threading-and-memory.md).
- Fail-closed errors, all subtypes of `FaceMaskException` (including `ModelIntegrity`, `ModelRejected`,
  `ModelOutputInvalid`, `NotEnoughMemory`, `Cancelled`, `ConcurrentUse`, `Closed`, `InvalidConfiguration`). Finding
  codes are stable strings: a code is never renamed, removed or given another meaning without an entry here, and new
  codes may be added. `Detection`, `MaskResult` and `FileResult` report the outcome, including `outputWidth` and
  `outputHeight`.
- Per-photo limits that fail safely: at most 65,536 masks and at most 240,000,000 box pair checks in the in-pass
  duplicate removal. `TOO_MANY_MASKS` and `TOO_MANY_NMS_PAIR_CHECKS` report the count and the profile's score
  threshold and say the threshold is very likely too low for this model. See
  [Score threshold](docs/guides/score-threshold.md).
- Android: `minSdk` 30; ONNX Runtime for Android 1.31.0 with the model read from bytes or a file; the AAR ships consumer
  R8/ProGuard rules that keep ONNX Runtime's Java API, so a minified release build opens a model session. The
  library removes ONNX Runtime's telemetry start-up provider from the app's manifest; the guide shows two lines that
  remove ONNX Runtime's two network permissions from an app that needs none.
- iOS: `iosArm64` and `iosSimulatorArm64`; ONNX Runtime for iOS 1.20.0 through a small bridge that the app registers
  once (`FaceBlurIos.registerOnnxRuntime`); the model session is created from the verified bytes in memory and no model
  file is written. The `FaceBlurCore` XCFramework is built from this repository and used by the `faceblur-swift`
  package.
- Android demo app (`samples/android`, Kotlin, Views): picks a model file (with a hash confirmation) and a photo with
  the system pickers, shows the detected boxes and masks, lets the user keep a mask unmasked or add one with buttons
  (no gestures needed), and saves a new JPEG with file mode. A second screen runs the in-memory pipeline on a Bitmap.
  Its manifest removes ONNX Runtime's two permissions, and the build task `checkReleaseMergedManifest` fails if the
  merged release manifest declares a network, location or storage permission.
- faceblur-eval, a command-line tool in the test sources of this repository (not part of any published artifact), run
  with `./gradlew :faceblur:faceblurEval`: measures a model and profile on the developer's own annotated photos across
  a list of score thresholds. It has no network code and prints no file names unless asked.
- Build checks: the resolved runtime dependencies and the dependencies in the published POM and Gradle module metadata
  are compared with a reviewed list (a networking, telemetry, analytics or crash-reporting library fails the check);
  every file-access line of the library sources is compared with a reviewed classification; licence texts for every
  runtime dependency are checked and packaged.
- Licence notices: `LICENSE`, `NOTICE` and the licence texts of the third-party components (`licenses/`) are packaged
  inside the Android AAR, the root jar, the sources and javadoc jars, and at the root of the XCFramework zip.
- Guides: [FaceBlur on Android](docs/guides/android.md), [FaceBlur in a Swift app](docs/guides/swift.md),
  [FaceBlur in a Kotlin Multiplatform app on iOS](docs/guides/kmp-ios.md),
  [Providing your model](docs/guides/providing-your-model.md), [Score threshold](docs/guides/score-threshold.md),
  [Threading, cancellation and memory](docs/guides/threading-and-memory.md).

### Known issues

- Known issue (iOS): FaceBlur runs with ONNX Runtime 1.20.0 on iOS, an older runtime that lacks some later memory-safety fixes. FaceBlur requires the SHA-256 of your model and refuses models that reference external data before the runtime reads the file, but it cannot make a malicious model safe: load only models you trust, ship them inside your app and hard-code their hash.
