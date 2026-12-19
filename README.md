# JTransient

JTransient is a Java library for transient extraction, moving-object track linking and optional variable-star detection on aligned monochrome astronomical image sequences. It works on `short[][]` pixel matrices and can be used in three ways:

- run the full pipeline with `JTransientEngine`
- stop after transient extraction with `JTransientEngine.detectTransients(...)`
- use `SourceExtractor.extractSources(...)` directly on a single frame

It is the core detection engine powering [SpacePixels](https://github.com/ppissias/SpacePixels).

<!-- root-toc:start -->
## Contents

- [What The Library Exposes](#what-the-library-exposes)
- [Documentation](#documentation)
- [Build](#build)
- [Data Model](#data-model)
- [Basic Usage](#basic-usage)
  - [1. Run the full pipeline](#1-run-the-full-pipeline)
  - [2. Detect variable stars](#2-detect-variable-stars)
  - [3. Auto-tune a configuration](#3-auto-tune-a-configuration)
  - [4. Reuse a precomputed master stack](#4-reuse-a-precomputed-master-stack)
  - [5. Export transients without linking tracks](#5-export-transients-without-linking-tracks)
  - [6. Use SourceExtractor directly on a single frame](#6-use-sourceextractor-directly-on-a-single-frame)
- [Choosing The Right Entry Point](#choosing-the-right-entry-point)
- [License](#license)
<!-- root-toc:end -->

## What The Library Exposes

- `CalibratedAutoTuner.tune(...)`: derives a `DetectionConfig` for a session by measuring false positives and sensitivity on its own frames, within the false-positive budget of a profile (low, medium, high, maximum)
- `JTransientEngine.runPipeline(...)`: full extraction, quality filtering, master-stack masking, slow-mover candidate detection, track linking, faint-mover digital tracking, and optional variable-star detection
- `new JTransientEngine(ComputeOptions)`: optional OpenCL GPU acceleration for the faint-mover coarse search (`Auto` mode verifies bit-identical parity and >2× speedup before enabling the GPU, falling back cleanly to CPU otherwise; on an NVIDIA GeForce RTX 5060 Laptop GPU this delivers roughly 25×–75× coarse-pass and 3×–14× stage speedups on compute-heavy sequences)
- `JTransientEngine.detectTransients(...)`: same early pipeline, but stops after the stationary-star veto and returns per-frame transients
- `JTransientEngine.generateMasterStack(...)`: precomputes a reusable median master stack
- `SourceExtractor.extractSources(...)`: standalone single-frame object extraction
- `CameraScreening` / `CameraDetector`: streaming fixed-camera (tripod) sequence screening and transient event detection in camera coordinates (streaks, streak tracks, dotted trails and point flashes)
- `DetectionConfigRules`: shared, operation-scoped validation/metadata and explicit copy-based alignment; engine operations capture settings before processing
- `CalibratedAutoTuner.tune(...)`: detached tuning results, including unsuccessful fallback configs
- `OperationFailedException`: engine and tuner failures name the stage and the original frame where they happened; cancellation stays a `CancellationException`

## Documentation

| Document | Purpose |
|---|---|
| [ALGORITHM.md](ALGORITHM.md) | Detection, slow movers, variable-star photometry and both auto-tuners in one reference |
| [Slow-mover investigation archive](docs/research/slow-movers/README.md) | Dated protocols, results, case tables, figures and delivered code history |
| [PIPELINE.md](PIPELINE.md) | Public entry points, result contracts and progress |
| [CONFIG.md](CONFIG.md) | `DetectionConfig` fields and engine defaults |
| [DEVELOPER.md](DEVELOPER.md) | Principles, working rules, build and code organisation |
| [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md) | Pending design and refactoring work |
| [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md) | Algorithm proposals, maintainer decisions and known limitations |
| [PUBLISHING.md](PUBLISHING.md) | Maven Central staging and release bundles |
| [RELEASE_NOTES.md](RELEASE_NOTES.md) | Changes in each library version |

## Build

This repository is a Gradle Java library project targeting **Java 21** bytecode. Install JDK 21 or newer and make sure `java` is available on `PATH`, or that `JAVA_HOME` points to it. The build uses the active JDK (`>= 21`) and compiles all source sets with `--release 21` so Java 21+ JREs can execute the resulting artifacts.

For development, document every new Java class, record, enum and interface at type level, including nested types and tests. Give each new method and explicit constructor a concise Javadoc description, including private helpers; explain important ownership/mutation, units and compatibility contracts. Keep these descriptions current when behavior changes and include them in the feature commit. The development rules are in [DEVELOPER.md](DEVELOPER.md); machine-specific paths are in the git-ignored `LOCAL-ENVIRONMENT.txt`.

```powershell
.\gradlew.bat build
```

The project name is `JTransient`, and its version is declared in `build.gradle`. SpacePixels declares the library version it requires in its own dependency declarations; its development composite build uses the sibling checkout directly.

`check` checks adopted config/execution/science/compute bytecode boundaries (`verifyArchitecture`); `openclTest` exercises the optional OpenCL faint-mover coarse backend against Java on available hardware; `mavenCentralBundle` also compiles and runs a current-version `apiConsumer` (run `apiConsumer` directly after an API change). SpacePixels declares its required library versions directly in its dependency declarations and checks its packaged API with `apiConsumerTest`. See the [SpacePixels publishing guide](https://github.com/ppissias/SpacePixels/blob/master/PUBLISHING.md#maven-central-publishing).

When running with OpenCL GPU acceleration on Java 21+ (or the Windows launcher), pass `--enable-native-access=ALL-UNNAMED` so JOCL native bindings load cleanly; headless `new JTransientEngine(ComputeOptions)` defaults to deterministic CPU execution when omitted (`new JTransientEngine()`).

To prepare a Maven Central release bundle locally:

```powershell
.\gradlew.bat mavenCentralBundle
```

See [PUBLISHING.md](PUBLISHING.md) for the required signing and Portal setup.

## Data Model

All engine entrypoints operate on `ImageFrame` objects:

```java
ImageFrame frame = new ImageFrame(
        sequenceIndex,
        "frame_001.fit",
        pixelData,          // short[][]
        timestampMillis,    // use -1 if unavailable
        exposureMillis      // use -1 if unavailable
);
```

Notes:

- frames must all have the same dimensions
- the data should already be aligned/registered to the same pixel grid
- `sequenceIndex` must be unique and chronological; gaps are allowed for sparse subsets. The engine sorts the supplied `List<ImageFrame>` in place by this value. Per-frame transient export lists use retained-frame order, while detections preserve their original `sourceFrameIndex` for source-image lookup.
- time-based linking activates when timestamps are present; for reliable time-based tracking, populate timestamps consistently and in increasing capture order, or leave them as `-1` and rely on geometric linking
- variable-star detection uses the timestamp and exposure for mid-exposure Julian dates; without timestamps the light curves have no times and the minimum time-span check is skipped
- for variable-star detection, pass the original linear (unstretched) data; 8-bit frames and most stretches are detected and refused, and a sky clipped at zero limits the result

## Basic Usage

Each engine uses a bounded worker pool, limited by CPU count, frame count and estimated scratch
memory for the largest frame. The memory estimate reserves 16 bytes per pixel plus 1 MiB per worker,
with a budget of at most one quarter of the maximum heap and half the remaining heap headroom.
When memory is the limit, the pool collects garbage once before measuring the heap, unless even an
empty heap would allow no more workers.
This reduces concurrent allocation pressure; it does not guarantee that a large input set fits in
memory. Reuse an engine sequentially, not for concurrent pipeline calls, and call `shutdown()`
when finished, or use it in try-with-resources (`JTransientEngine` implements `AutoCloseable`).

Operations support cooperative cancellation through an enclosing `CancellationScope`.
Cancelled worker batches finish their cleanup before the operation throws `CancellationException`; calibrated tuning
also propagates cancellation. See the [cancellation and worker-lifetime contract](PIPELINE.md#cancellation-and-worker-lifetime)
for standalone operations, interruption and sequential engine reuse. Closing an engine during a run is rejected;
cancel and await the run first.

The following examples are written as standalone skeletons. Any `load...()` helper
shown in an example is an application-specific placeholder that you should replace.

### 1. Run the full pipeline

This is the main entrypoint. It performs extraction, frame rejection, master-stack generation, optional slow-mover candidate detection, streak linking, time-based linking when timestamps exist, geometric linking when timestamps are unavailable or `config.enableGeometricTrackLinking` is enabled, anomaly rescue, and, when `config.enableVariableStarDetection` is enabled, variable-star detection.

```java
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.engine.JTransientEngine;
import io.github.ppissias.jtransient.engine.PipelineResult;
import java.util.List;

public final class RunPipelineExample {
    public static void main(String[] args) throws Exception {
        List<ImageFrame> frames = loadFrames();
        DetectionConfig config = new DetectionConfig();
        JTransientEngine engine = new JTransientEngine();

        try {
            PipelineResult result = engine.runPipeline(
                    frames,
                    config,
                    (percent, message) -> System.out.printf("%3d%% %s%n", percent, message)
            );

            System.out.println("Tracks found: " + result.tracks.size());
            System.out.println("Anomalies rescued: " + result.anomalies.size());
            System.out.println("Slow mover candidates: " + result.slowMoverAnalysis.candidates.size());
            System.out.println(result.telemetry.generateReport());

            result.tracks.forEach(track -> {
                System.out.println(
                        "Track points=" + track.points.size()
                                + " streak=" + track.isStreakTrack
                                + " timeBased=" + track.isTimeBasedTrack
                );
            });
        } finally {
            engine.shutdown();
        }
    }

    private static List<ImageFrame> loadFrames() {
        throw new UnsupportedOperationException("Replace with your frame-loading code.");
    }
}
```

Key `PipelineResult` fields:

- `tracks`: returned `model.Track` objects: streak tracks, single streaks and point tracks
- `anomalies`: rescued single-frame anomalies kept separate from normal tracks
- `allTransients`: per-frame export of the full post-veto transient population carried through tracking, including point detections and mobile streak detections
- `unclassifiedTransients`: observations remaining after tracks, anomalies and common-motion filtering; local rescue candidates still reference their observations here
- `residualTransientAnalysis`: common-motion groups plus optional local rescue candidates and activity clusters built after those groups are removed; common-motion filtering has its own switch
- `masterStackData`: median master stack used to extract stationary stars
- `maximumStackData`: maximum stack exported for visualization/post-processing
- `masterStars`: stationary objects extracted from the master stack
- `masterVetoMask`: boolean veto mask used to purge stationary stars
- `slowMoverAnalysis`: maximum-stack morphological candidates, exact median mask, geometric diagnostics, and aggregate telemetry; motion is not temporally confirmed
- `slowMoverStackData`, `slowMoverMedianVetoMask`, and `slowMoverCandidates`: compatibility exports; the stack now aliases `maximumStackData`
- `driftPoints`: per-frame border-drift diagnostics
- `variableStarAnalysis`: photometric readiness verdict, per-star light curves and variable-star candidates; empty when variable-star detection is disabled
- `telemetry`: pipeline and tracker counters, ordered major-phase wall-clock `stageTimeMs`, and nested slow-mover and photometry diagnostics

Slow-mover diagnostics report `axisRatio = majorExtent / minorExtent`, an optional fill factor, exact median-mask overlap, and two 0–100 frame-based heuristics: `frameSupportPercentage` and `stationaryLikelihoodPercentage`. Their config thresholds default to `40` and `60`, rejecting low-support or stationary-looking candidates when evidence is available; `0` and `100` disable the respective gates. `estimatedMotionPixels = majorExtent - minorExtent` is a shape-based estimate; motion is not temporally confirmed.

The common-motion pass uses only unclassified observations and runs before optional local rescue and activity clustering. Associations are chronological and uniquely nearest in both directions; observations are owned once and ambiguous links are left for review. Groups need at least three frames shared by every member, and remain visible as `residualTransientAnalysis.commonMotionGroups`. Matching displacement suggests instrumental residuals but does not prove that sources are false. See [ALGORITHM.md](ALGORITHM.md) and [CONFIG.md](CONFIG.md).

Runtime diagnostics include every completed major phase from extraction through photometry. `telemetry.processingTimeMs` covers the full engine run; application file loading, Auto-Tune and report generation are outside it. Parallel phases report wall-clock elapsed time, not summed worker time. The faint-fragment cost is `telemetry.trackerTelemetry.faintStreakFragmentTimeMs` (-1 if not run), already included in tracking. Spatial photometry exclusions are counted by `telemetry.photometryTelemetry.framesExcludedSpatial`. See [PIPELINE.md](PIPELINE.md#timing-and-frame-exclusion-telemetry).

### 2. Detect variable stars

Variable-star detection is an optional stage of `runPipeline(...)`. It is on by default; set `enableVariableStarDetection = false` to skip it. When enabled, it measures forced aperture photometry of isolated master stars in every retained frame. It then checks whether the frames respond linearly to light, removes per-frame transparency and gradients with an ensemble solve, and scores each star against stars of similar brightness in the same session. See [Variable-star photometry](ALGORITHM.md#variable-star-photometry) for the details.

```java
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.engine.JTransientEngine;
import io.github.ppissias.jtransient.engine.PipelineResult;
import io.github.ppissias.jtransient.photometry.StarLightCurve;
import io.github.ppissias.jtransient.photometry.VariableStarAnalysis;
import java.util.List;

public final class VariableStarExample {
    public static void main(String[] args) throws Exception {
        List<ImageFrame> frames = loadFrames();
        DetectionConfig config = new DetectionConfig();
        config.enableVariableStarDetection = true;
        JTransientEngine engine = new JTransientEngine();

        try {
            PipelineResult result = engine.runPipeline(frames, config, null);
            VariableStarAnalysis photometry = result.variableStarAnalysis;

            System.out.println("Photometry verdict: " + photometry.readiness.verdict);
            photometry.readiness.messages.forEach(System.out::println);

            for (StarLightCurve star : photometry.candidates) {
                System.out.printf(
                        "x=%.1f y=%.1f tier=%s amplitude=%.3f mag scatterZ=%.1f failedGates=%s%n",
                        star.x,
                        star.y,
                        star.tier,
                        star.amplitude,
                        star.scatterZ,
                        star.failedGates
                );
            }
        } finally {
            engine.shutdown();
        }
    }

    private static List<ImageFrame> loadFrames() {
        throw new UnsupportedOperationException("Replace with your frame-loading code.");
    }
}
```

The readiness verdict decides whether stars are scored:

- `READY`: no non-linearity was detected; stars are scored
- `LIMITED`: no check failed but one was marginal; stars are scored, and only larger amplitudes can reach high confidence
- `NOT_READY`: the frames look stretched, quantised or non-linear, or too few frames remain; light curves are returned for diagnostics but nothing is scored

`candidates` holds the stars that passed both scores, best tier first: `HIGH_CONFIDENCE` (every gate passed), `POSSIBLE` (one gate failed) and `REJECTED` (two or more failed). `stars` holds every measured star. Each `StarLightCurve` has per-frame `deltaMag` (positive = fainter), `magError` and `PhotometryFlags`, all aligned with `photometry.frames`. Magnitudes are instrumental and differential: there is no catalogue calibration or matching.

### 3. Auto-tune a configuration

`CalibratedAutoTuner` measures, on crops of the session's frames, how many false detections each combination of settings produces and how many injected synthetic stars it recovers. It returns the most sensitive combination within the false-positive budget of the chosen profile.

```java
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.AutoTuneProfile;
import io.github.ppissias.jtransient.engine.AutoTunerResult;
import io.github.ppissias.jtransient.engine.CalibratedAutoTuner;
import io.github.ppissias.jtransient.engine.ImageFrame;
import java.util.List;

public final class AutoTuneExample {
    public static void main(String[] args) {
        List<ImageFrame> frames = loadFrames();
        DetectionConfig baseConfig = new DetectionConfig();

        AutoTunerResult tuning = CalibratedAutoTuner.tune(
                frames,
                baseConfig,
                AutoTuneProfile.MEDIUM,
                (percent, message) -> System.out.printf("%3d%% %s%n", percent, message)
        );

        DetectionConfig config = tuning.optimizedConfig;
        System.out.println("Auto-tune success: " + tuning.success);
        System.out.println(tuning.summary);
        System.out.println(tuning.telemetryReport);
    }

    private static List<ImageFrame> loadFrames() {
        throw new UnsupportedOperationException("Replace with your frame-loading code.");
    }
}
```

Profiles: `LOW` (fewest false detections), `MEDIUM`, `HIGH` (close to the noise level) and `MAXIMUM` (as sensitive as possible; on large sensors it leaves many candidates to review, so it is meant for small sensors or targeted searches for a faint object).

See [Auto-tuning](ALGORITHM.md#auto-tuning) for what the tuner measures and how a profile picks its settings.

Per-operation options (introduced in 1.0.6) avoid changing static knobs:

```java
var policy = CalibratedAutoTuner.Options.builder();
policy.sigmasToTest = new double[] {3.0, 4.0, 5.0};
policy.falsePositiveBudgetPerMpixFrame = new double[] {0.05, 0.4, 1.5, 3.5};
var result = CalibratedAutoTuner.tune(frames, config, policy.build(),
        AutoTuneProfile.MEDIUM, listener);
```

All arrays are snapshotted. See [option ownership and diagnostics](PIPELINE.md#per-operation-tuner-options-106).

### 4. Reuse a precomputed master stack

If you are iterating on parameters or running UI workflows, you can precompute the median master stack once and pass it into the overloads that accept `providedMasterStack`.

```java
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.FrameTransients;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.engine.JTransientEngine;
import io.github.ppissias.jtransient.engine.PipelineResult;
import java.util.List;

public final class ReuseMasterStackExample {
    public static void main(String[] args) throws Exception {
        List<ImageFrame> frames = loadFrames();
        DetectionConfig config = new DetectionConfig();
        JTransientEngine engine = new JTransientEngine();

        try {
            short[][] masterStack = engine.generateMasterStack(frames, config, null);

            PipelineResult pipeline = engine.runPipeline(frames, config, null, masterStack);
            System.out.println("Tracks found: " + pipeline.tracks.size());

            List<FrameTransients> transients =
                    engine.detectTransients(frames, config, null, masterStack);
            System.out.println("Frames with exported transients: " + transients.size());
        } finally {
            engine.shutdown();
        }
    }

    private static List<ImageFrame> loadFrames() {
        throw new UnsupportedOperationException("Replace with your frame-loading code.");
    }
}
```

`generateMasterStack(...)` is lighter than a full run: it performs the drift check, quality evaluation and session rejection exactly as the pipeline does, then stacks the retained frames, but it does not extract frame objects or link tracks. `generateMasterStackWithDetails(...)` also reports which frames were kept and rejected.

### 5. Export transients without linking tracks

`detectTransients(...)` runs the same early stages as the full engine and returns the per-frame export produced after stationary-star filtering, with preserved streak detections included.

```java
import io.github.ppissias.jtransient.engine.FrameTransients;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.engine.JTransientEngine;
import io.github.ppissias.jtransient.config.DetectionConfig;
import java.util.List;

public final class DetectTransientsExample {
    public static void main(String[] args) throws Exception {
        List<ImageFrame> frames = loadFrames();
        DetectionConfig config = new DetectionConfig();
        JTransientEngine engine = new JTransientEngine();

        try {
            List<FrameTransients> frameTransients =
                    engine.detectTransients(frames, config, null);

            for (FrameTransients frame : frameTransients) {
                System.out.println(frame.filename + " -> " + frame.transients.size() + " transients");
                System.out.println("Seed threshold: " + frame.extractionResult.seedThreshold);
                System.out.println("Grow threshold: " + frame.extractionResult.growThreshold);
            }
        } finally {
            engine.shutdown();
        }
    }

    private static List<ImageFrame> loadFrames() {
        throw new UnsupportedOperationException("Replace with your frame-loading code.");
    }
}
```

This entrypoint is useful when you want JTransient's extraction and stationary-star filtering, but you plan to do your own higher-level linking.

### 6. Use `SourceExtractor` directly on a single frame

If you only want object detection on one image, call `SourceExtractor.extractSources(...)` directly.

```java
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.core.SourceExtractor;
import io.github.ppissias.jtransient.model.DetectedObject;

public final class ExtractSingleFrameExample {
    public static void main(String[] args) {
        short[][] image = loadImage();
        DetectionConfig config = new DetectionConfig();

        SourceExtractor.ExtractionResult extraction = SourceExtractor.extractSources(
                image,
                config.detectionSigmaMultiplier,
                config.minDetectionPixels,
                config
        );

        System.out.println("Objects: " + extraction.objects.size());
        System.out.println("Background median: " + extraction.backgroundMetrics.median);
        System.out.println("Background sigma: " + extraction.backgroundMetrics.sigma);

        for (DetectedObject object : extraction.objects) {
            System.out.printf(
                    "x=%.2f y=%.2f area=%.0f elongation=%.2f streak=%s%n",
                    object.x,
                    object.y,
                    object.pixelArea,
                    object.elongation,
                    object.isStreak
            );
        }
    }

    private static short[][] loadImage() {
        throw new UnsupportedOperationException("Replace with your single-frame loading code.");
    }
}
```

The extractor returns:

- `objects`: detected blobs that survived the size and artifact filters
- `backgroundMetrics`: sigma-clipped background median and sigma
- `seedThreshold`: threshold used to start a blob
- `growThreshold`: hysteresis threshold used to expand the blob

## Choosing The Right Entry Point

- use `CalibratedAutoTuner.tune(...)` before production runs if the dataset changes often
- use `runPipeline(...)` when you want confirmed tracks and full telemetry
- use `detectTransients(...)` when you want frame-by-frame candidates after stationary-star masking
- use `generateMasterStack(...)` plus the overloads with `providedMasterStack` when repeated runs would otherwise spend too much time stacking
- use `SourceExtractor.extractSources(...)` when you only need single-frame object detection

## License

BSD License. See [LICENSE](LICENSE).
