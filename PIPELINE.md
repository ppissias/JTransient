# JTransient API And Pipeline Guide

This is the API contract reference: signatures, input rules, entrypoint scope, result fields, ownership and progress. Algorithm details live in [ALGORITHM.md](ALGORITHM.md); `DetectionConfig` defaults live in [CONFIG.md](CONFIG.md).

**Release policy (2026-10-23):** this documents current behavior, not a promise to preserve these Java signatures across library versions. SpacePixels/JTransient/JPlateSolve develop together and pin one exact combination for each application release. Historical engine entry-point/version/debug adapters have been removed; see [DEVELOPER.md](DEVELOPER.md#principles). Input snapshots, scientific behavior, ownership and persisted user data have separate contracts from historical API compatibility.

The public surface is split into three layers:

- standalone single-frame extraction via `SourceExtractor`
- sequence-level utilities and tracking via `JTransientEngine`
- configuration search via `CalibratedAutoTuner`

<!-- root-toc:start -->
## Contents

- [Pipeline Scope](#pipeline-scope)
  - [Standalone frame quality control](#standalone-frame-quality-control)
  - [Prepared-frame associations (1.0.6)](#prepared-frame-associations-106)
- [Per-operation tuner options (1.0.6)](#per-operation-tuner-options-106)
- [Per-operation diagnostics (1.0.6)](#per-operation-diagnostics-106)
  - [Optional Auto-Tune pictures](#optional-auto-tune-pictures)
- [Cancellation and worker lifetime](#cancellation-and-worker-lifetime)
- [Worker threads (1.0.6)](#worker-threads-106)
- [Structured operation outcomes (1.0.6)](#structured-operation-outcomes-106)
- [Input Rules](#input-rules)
- [Configuration snapshots and shared rules](#configuration-snapshots-and-shared-rules)
- [Entry Point Summary](#entry-point-summary)
- [SourceExtractor.extractSources(...)](#sourceextractorextractsources)
- [CalibratedAutoTuner.tune(...)](#calibratedautotunertune)
- [JTransientEngine.generateMasterStack(...)](#jtransientenginegeneratemasterstack)
- [JTransientEngine.detectTransients(...)](#jtransientenginedetecttransients)
- [JTransientEngine.runPipeline(...)](#jtransientenginerunpipeline)
  - [Photometry outputs and indexing](#photometry-outputs-and-indexing)
- [Timing And Frame-Exclusion Telemetry](#timing-and-frame-exclusion-telemetry)
- [What Changes When You Pass providedMasterStack](#what-changes-when-you-pass-providedmasterstack)
- [Typical Workflows](#typical-workflows)
- [Progress Reporting](#progress-reporting)
- [Stage observer (1.0.6)](#stage-observer-106)
- [Fixed-camera sequence analysis](#fixed-camera-sequence-analysis)
- [Related Documents](#related-documents)
<!-- root-toc:end -->

## Pipeline Scope

`runPipeline(...)` executes the complete analysis. `generateMasterStack(...)` shares registration/quality selection but returns only a median stack. `detectTransients(...)` adds extraction and stationary-star/streak filtering, then stops before point linking. Tuners search configurations on sampled crops; `SourceExtractor` works on one image. The [algorithm flow](ALGORITHM.md#high-level-flow) defines stage ordering.

### Standalone frame quality control

`evaluateFrameQuality(frames, config, listener)` runs the pipeline's quality/registration/common-area checks without ordinary transient extraction or downstream stages. Its immutable `FrameQualityResult` contains every original frame's scalar metrics, reference-star counts, keep/reject reason, session limits and area fractions. `thresholds().available()` distinguishes unavailable statistical limits; `tooFewFrames()` indicates that detection would stop with fewer than three retained frames. Padding-fit shifts/rotation/edge RMS describe registration geometry, not residual stellar alignment; an unavailable or zero fit is not proof of alignment. Residual stellar alignment is `registrationCheck()`: how far the stars move between frames over the session, for the whole frame and per zone in star widths, with `flaggedAreas()` as areas to exclude; frames whose stars jump are rejected with a `Registration jump` reason (see [ALGORITHM.md, section 5](ALGORITHM.md#5-session-level-frame-rejection)). No image buffers, coverage arrays or mutable telemetry escape in this result.

For file-backed inputs, `evaluateFrameQuality(frameCount, FrameLoader, config, listener)` uses two passes: one for validated metadata and registration coverage, then bounded parallel quality measurement on the same common area. The loader receives the original zero-based input position and must return stable metadata/pixels across repeated calls, supporting concurrent independent reads in the second pass. The engine checks metadata stability; the caller must prevent or detect pixel-file changes. Both overloads capture settings, preserve original sequence identities, borrow pixels read-only until joined completion, and share normal engine cancellation, operation ownership and failure diagnostics. Statistical baselines and forced-exclusion priority are identical to a full pipeline run; no new rejection rule is added.

Both overloads also take a `List<ExcludedArea>` as a last argument, for the areas the run will leave out (see `runPipeline` below). Registration is then measured on the whole frames and quality without the areas, exactly as the run does with the same areas. The frames stay read-only: each one is measured on a copy with the areas filled, so the second pass holds two images per worker.

```java
try (JTransientEngine engine = new JTransientEngine()) {
    FrameQualityResult quality = engine.evaluateFrameQuality(frames, config, listener);
    for (FrameQualityResult.Frame frame : quality.frames()) {
        System.out.println(frame.filename() + ": " + frame.reason());
    }
}
```

### Prepared-frame associations (1.0.6)

Preparation associates each borrowed frame descriptor with its metrics, extraction and registration, retaining empty detection slots. Original sequence IDs are not retained-list positions; tracker telemetry exposes both.

The ordinary `runPipeline`, `detectTransients` and `generateMasterStackWithDetails` APIs now sort a private list copy, accepting unsorted/unmodifiable inputs without changing caller order. There are no parallel `*Snapshot` engine methods. Pixel matrices/rows and descriptors are borrowed, not deep-copied; do not mutate them until joined completion/cancellation.

Photometry's ordinary `analyze` captures/validates aligned containers and a configuration copy. `Input.snapshot()` is the reusable input-value operation: metrics are required for every frame, known labels/detection IDs must agree, and empty slots remain present; a whole absent detection list is allowed. Light-curve arrays follow `VariableStarAnalysis.frames`, whose indices identify original sequence IDs. There is no separate permissive analysis API. Measurements/detections and large buffers remain shared.

## Per-operation tuner options (1.0.6)

`CalibratedAutoTuner` exposes immutable `Options`, `Options.builder()`, `Options.defaults()` and `toBuilder()`. Builders copy fixed private defaults; build and array accessors defensively copy grids. Explicit options control crop/search/budget policy without mutable global knobs. The calibration retains the effective policy. Pixels remain borrowed until joined completion. `Builder.excludedAreas` takes the areas the detection run will leave out; the tuner then measures without them (`Calibration.cropsWithExcludedAreas`, `cropsDroppedForExcludedAreas`). The tuner leaves out the frames a detection run of its frames would reject (`Calibration.rejectedPoolFrames`); `Builder.selectFrames = false` turns that off for frames already chosen from a larger session's kept frames.

## Per-operation diagnostics (1.0.6)

### Optional Auto-Tune pictures

`CalibratedAutoTuner.tune(frames, config, profile, progress, observer)` and its explicit-options overload accept an `AutoTuneObserver`; `calibrate(frames, config, options, progress, observer)` exposes the same feedback while retaining the complete sweep. These are additive overloads; existing calls retain their behavior. The library does not render pictures or reference Swing.

`wantsUpdate()` must atomically reserve one update and be thread-safe: extraction and trial-mask evaluation can call it on joined workers. Only a true answer constructs `AutoTuneSnapshot` annotations. `update(snapshot)` runs synchronously while the snapshot's image pixels and `BitSet` mask are valid, read-only borrowed data; detach anything retained after the callback. Small immutable marker/region lists use image-pixel coordinates. Kinds distinguish field frames, sampling regions, references, star measurements, injected test sources, masks, extraction before veto, recovery after veto and noise-control survivors. Recovery uses the existing extracted detections and the pictured mask-overlap trial, not a new extraction or a running best-profile decision. All artificial sources, including missed/vetoed sources, are marked; up to 200 noise positions are sampled across the crop while the caption gives its full count. Search pictures hold one sample for several updates before moving to another usable region. The noise-control image is `2 * master - frame`.

`phaseStarted(kind)` lets a consumer discard pending pictures when work changes phase; it never reserves a snapshot. Callbacks may delay their caller and should remain quick. Runtime callback failures are diagnosed and ignored without changing calibration or cancelling it. Scientific cancellation still propagates through the caller's `CancellationScope`, and all callback-producing workers are joined before return. Without an observer, or when all updates are declined, there is no display-only image copying, source matching or snapshot allocation. Sampling, candidate measurements and profile selection are unchanged.

`FrameDriftAnalyzer.analyze(frames, frameMeasured)` also supports a read-only per-usable-frame callback on the calling thread. Unlike the tuner observer adapter, this direct callback propagates its exception; null preserves the ordinary overload's behavior.

Open `DiagnosticContext.open(new DiagnosticOptions(enabled, sink))` around engine, tuner or standalone science work. All core and tuner text uses the same operation policy. Library defaults are silent: there are no engine debug globals, registration bridges or separate tuner text sink settings. Engine/tuner boundaries inherit scopes; managed workers propagate policy and restore prior state, including failure/cancellation cleanup.

Sinks receive formatted strings synchronously on caller/worker threads and must be thread-safe when shared. They must not mutate scientific inputs; slow/throwing sinks can delay/fail an operation. No asynchronous logger is implied. Sink fields are transient and JSON does not recreate callbacks.

SpacePixels captures `spacepixels.debug` through `DebugOutput.openEngineDiagnostics()` at engine/tuner boundaries and for standalone extraction. `openIfAbsent` respects an explicitly supplied caller scope, even an explicit disabled policy, rather than overriding it with application defaults. Later application-property changes do not change a running scope. Normal application logger configuration remains owned by SpacePixels.

## Cancellation and worker lifetime

Runtime diagnostic sinks are transient and excluded from serialized option provenance. Captured policy JSON is not a factory for restoring a live operation or callback; construct new validated options/builders for execution.

The cancellation types live in `io.github.ppissias.jtransient.execution`. To make an engine, tuner or standalone call cancellable, run it inside a cancellation scope on the calling thread:

```java
AtomicBoolean cancelled = new AtomicBoolean();
try (JTransientEngine engine = new JTransientEngine();
     CancellationScope scope = CancellationScope.open(cancelled::get)) {
    PipelineResult result = engine.runPipeline(frames, config, listener);
}
```

Another thread can set the flag. Scopes belong to their opening thread, restore the previous token when closed, and are carried into JTransient's worker batches. They do not change another operation's cancellation. Without a scope, an operation cannot be cancelled.

Cancellation throws `java.util.concurrent.CancellationException` and discards the partial scientific result. Extraction and image scans check between rows or bounded groups of pixels; tracking, tuning and photometry check their work loops. Waiting batches also poll cancellation. Interruption is treated as cancellation and the interrupt status is preserved. A blocking caller-supplied listener or an individual uninterruptible operation can still delay return; cancellation is cooperative, not a hard real-time guarantee.

When cancellation or a worker/listener failure occurs, a batch stops queued work, requests that running siblings stop, and waits for their task bodies and cleanup to end before returning. Worker exceptions retain their original cause. Calibrated tuning propagates cancellation instead of translating it to unsuccessful calibration. Other calibration failures still return the existing unsuccessful result, with the original exception available as `Calibration.failureCause`; this runtime-only field is excluded from saved JSON. Insufficient evidence keeps its ordinary unsuccessful-calibration outcome.

An engine admits one operation at a time. An overlapping operation, or `shutdown()`/`close()` during an active operation, throws `IllegalStateException`. Request cancellation and wait for the operation to return before closing it. The engine may be reused sequentially after cancellation or ordinary failure. Closing an idle engine waits for its worker threads to end and preserves interruption. Each tuner call starts and stops its own workers. A reported percentage, including 100%, is progress rather than a terminal outcome.

## Worker threads (1.0.6)

Each engine owns a pool of worker threads, one per available processor; each tuner call has its own. An operation's batches (frame extraction and quality, stack rows, calibration crops and photometry frames) use at most the smaller of the pool size, the number of work items and a scratch-memory estimate: 16 bytes per image pixel plus 1 MiB per worker, within a quarter of the maximum heap and half of the heap now free. When memory is the limit, the pool collects garbage once and measures the heap again, since the heap in use counts objects no longer referenced until a collection; it skips the collection when even an empty heap would allow no more workers (the quarter-heap cap sets the limit), since no collection can raise it then. The estimate is not a reservation; input and output buffers, retained crop/mask populations and unrelated JVM allocations are outside it. Results keep the task order. A batch started on a worker runs inline on that worker, so nested batches never wait for a full pool. Called outside an engine or tuner operation, a standalone stage such as `MasterMapGenerator.createMedianMasterStack` or `VariableStarAnalyzer.analyze` runs its batch on the calling thread.

`WorkerPool` and `OperationContext` are library-internal; they are public only so the library's own packages can share them. Each engine admits one active operation; this does not limit other engines or tuners in the JVM. Applications own admission control and dataset retention.

## Structured operation outcomes (1.0.6)

The canonical engine and tuner methods return scientific results or throw `OperationFailedException`. Its `failure()` gives stable stage, optional original frame identity, message and original cause; `getCause()` retains the scientific/listener exception. This is the contract used by ordinary SpacePixels calls, so its jobs/API/GUI receive useful stage/frame failure messages without an alternative engine entry point.

Cooperative cancellation/interruption remains `CancellationException`, after workers join; fatal errors propagate. Invalid consumed configuration is a structured `INPUT_VALIDATION` failure retaining the original rule issues in its cause. Engine admission/closed-instance errors and malformed option-builder arguments remain direct API-usage errors. Insufficient tuning evidence is a normal unsuccessful result with detached fallback settings, not an execution failure. Calibrated runtime failures throw instead of being hidden in a `failureCause` field.

`OperationContext.execute` supplies that throwing boundary. Stage/frame scopes label work, and the worker pool carries them into its threads. A nested operation recognizes an already structured exception and keeps its original metadata and cause rather than relabeling it.

Progress callbacks remain synchronous and may fail even at 100%; progress is not a terminal success signal. Typed stage progress/outcome details remain JA-09.


## Input Rules

Configuration capture/validation happens before frame processing; invalid configuration can therefore be reported before an invalid frame sequence.

Every `JTransientEngine` entry point and both auto-tuners check their frames and throw `IllegalArgumentException`, naming the frames, when:

- the frame list is empty (pipeline entry points), frames have no pixels or ragged rows, frames differ in size, or two frames share a sequence index;
- some frames have a timestamp and others don't (`-1` means missing; 0 is a real time);
- some frames have an exposure time and others don't, or the exposure times differ by more than 2 % (at least 0.1 s);
- a supplied master stack has another size than the frames.

`TrackLinker.findMovingObjects` throws when some detections have a timestamp and others have none. These are the SpacePixels import rules that still apply once the pixels are in memory.

Timestamps are taken as exposure starts. The linker compares them directly; SpacePixels converts to exposure midpoints only for the report.

## Configuration snapshots and shared rules

`DetectionConfig` keeps its public primitive fields and Gson profile shape. Each engine operation, tuner and direct `calibrate` captures its caller's config before progress/worker execution and uses private stage copies thereafter. Later caller edits cannot change that operation. The primitive copy is not a transaction across concurrent edits: synchronize callers that write several fields during capture. Pixel arrays and frame-list ownership are not changed by this config contract. Tuner options and core diagnostics have their separate operation-scoped capture contracts.

`DetectionConfigRules` is supported public API, independent of SpacePixels and Swing:

- `metadata()` covers all 107 fields with ID, type, default, stage and recommended domain; `pairs()` exposes shared ordering policies.
- `validate(config, operation[, timing])` returns immutable issues containing rule ID, severity, stage, fields and values, without changing the config.
- `snapshot(config, operation[, timing])` clones and throws `InvalidConfigurationException` for error-level issues; `issues()` retains the structured diagnostics.
- `align(config, operation[, policy])` returns a detached config and immutable adjustments (rule/stage/field IDs, old/new values and direction). Engine execution never requests alignment implicitly.

| Operation scope | Settings consumed |
|---|---|
| `CONFIGURATION` | All persisted numbers must be finite, including disabled preferences; advisory relationships follow enabled stages. Used by SpacePixels profiles/API requests. |
| `MASTER_STACK` | Background, extraction shape classification shared by quality, quality metrics and session rejection; not ordinary detection/master-reference thresholds. |
| `TRANSIENTS` | Shared preparation, frame extraction, master-reference extraction/veto; not downstream linking, optional slow movers, residual analysis or photometry. |
| `PIPELINE` | Shared preparation/extraction/reference plus linking and enabled optional stages. Timing scopes geometric-branch diagnostics. |
| `CALIBRATION` | The tuner's background/shape settings, master seed/minimum and the base pixel minimum used for streak corridors; no quality or downstream-stage settings. |
| `EXTRACTION` | Standalone background, extraction and shape settings. Low-level helpers do not automatically capture/validate on every call; direct users can request this scope explicitly. |

Non-finite consumed values are errors; finite out-of-domain or cross-field findings remain warnings/information for legacy compatibility. `LEGACY_GUI` retains the original six pair adjustment directions. `REVIEWED_CONSISTENCY` adds quality-grow and limited-amplitude policies and excludes rhythm/jump, which is not universally bounded after pruning. Neither policy invents a jitter/cap choice or persists resolved annulus factors. See [CONFIG.md](CONFIG.md#shared-rules-and-compatibility).

`CalibratedAutoTuner.tune(frames, base, profile, listener[, cancellation])` returns independent successful **and fallback** configs; inspect `success`. Direct `CalibratedAutoTuner.calibrate` also uses captured settings. Cancellation remains distinct from fallback. These APIs first appear in the unreleased `1.0.5` source line; a published dependency pair is not certified by the local composite tests.

## Entry Point Summary

| Entry point | Scope | Generates or uses a master stack | Returns tracks | Primary use |
| --- | --- | --- | --- | --- |
| `SourceExtractor.extractSources(...)` | One frame | No | No | Standalone object detection |
| `JTransientEngine.evaluateFrameQuality(...)` | Every input frame | No | No | Exact pipeline quality measurements, limits and rejection decisions before a full run |
| `CalibratedAutoTuner.tune(...)` | Crops of a sample of frames | Internal cropped master stacks | No | Measure false positives and sensitivity, pick the most sensitive settings within a profile budget |
| `JTransientEngine.generateMasterStack(...)` | Full frame sequence | Generates a median master stack | No | Reuse the stack across repeated runs |
| `JTransientEngine.detectTransients(...)` | Full frame sequence | Generates a median master stack | No | Export per-frame transients after stationary-star filtering |
| `JTransientEngine.detectTransients(..., providedMasterStack)` | Full frame sequence | Uses a provided median master stack | No | Same as above, but skip stacking |
| `JTransientEngine.runPipeline(...)` | Full frame sequence | Generates a median master stack | Yes | Full detection run |
| `JTransientEngine.runPipeline(..., providedMasterStack)` | Full frame sequence | Uses a provided median master stack | Yes | Full detection run without restacking |
| `JTransientEngine.runPipeline(..., providedMasterStack, observer)` | Full frame sequence | Generates one, or uses the provided one (may be null) | Yes | Full detection run that hands each finished stage to an observer |
| `SubStackAstrometry.measure(...)` | Cut-outs around one faint mover's path | A per-pixel median of the cut-outs | No | Centroids of a faint mover in independent sub-stacks, for MPC astrometry |
| `MovingObjectPhotometry.measure(...)` | One aligned frame at a moving object's position | No | No | Aperture photometry for a moving object's light curve (MP-1); `measureOnReference` on the frames' median-subtracted cut-outs, `contaminated` flags odd shapes, `saturationThreshold` per frame, `starFwhm` from given stars, `ensembleOffsets` corrects frames with comparison stars |

## `SourceExtractor.extractSources(...)`

Signature:

```java
SourceExtractor.ExtractionResult extractSources(
        short[][] image,
        double sigmaMultiplier,
        int minPixels,
        DetectionConfig config
)
```

What it does:

1. estimates the background with histogram-based sigma clipping
2. computes the seed and grow thresholds
3. scans the image with an 8-connected BFS blob grower
4. computes shape metrics for each surviving blob
5. keeps point-source footprints and streak centroids inside the search area (the default is the image minus a 3 px margin)

What it returns:

- `ExtractionResult.objects`
- `ExtractionResult.backgroundMetrics`
- `ExtractionResult.seedThreshold`
- `ExtractionResult.growThreshold`

What it does not do:

- no frame rejection
- no master stack
- no stationary-star veto
- no track linking

Use this when you only need object detection on one image or you want to build your own higher-level tracker.

The four-argument overload measures the sky over the whole image; it does not infer registration padding. The overloads taking `backgroundArea` and `searchArea` let callers supply coverage-derived areas. Use `DataArea.ofFrame(image)` for a standalone registered-frame area, or the engine for session-wide intersections. There are no darkness/void probes.

## `CalibratedAutoTuner.tune(...)`

Signatures:

```java
AutoTunerResult CalibratedAutoTuner.tune(
        List<ImageFrame> frames,
        DetectionConfig baseConfig,
        AutoTuneProfile profile,
        TransientEngineProgressListener listener
)

CalibratedAutoTuner.Calibration CalibratedAutoTuner.calibrate(
        List<ImageFrame> frames,
        DetectionConfig baseConfig,
        TransientEngineProgressListener listener
)
```

`tune(...)` measures all profile choices and returns the requested optimized config plus `success`, `summary`, `telemetryReport`, `noisePerMpixFrame` (the chosen setting's measured noise detections per megapixel per frame) and the complete `calibration`. On early failure it returns a fallback/base configuration; inspect `success` before treating the result as tuned.

`calibrate(...)` returns the measured candidates, FWHM (with `fwhmStars`, the stars measured), jitter, measured area and the per-profile `chosen`, `withinBudget` and `budgetVerifiable` arrays. Reuse it without repeating the measurement:

```java
DetectionConfig CalibratedAutoTuner.configFor(
        CalibratedAutoTuner.Calibration calibration,
        DetectionConfig baseConfig,
        AutoTuneProfile profile)
```

The result is a base-config clone with the selected values applied, including the measured jitter (`maxStarJitter`) and star width (`starFwhmPixels`, 0 when no star was measured). The [calibrated algorithm](ALGORITHM.md#calibrated-auto-tuning) defines measurements, grids and profile budgets.

## `JTransientEngine.generateMasterStack(...)`

Signature:

```java
short[][] generateMasterStack(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener
)
```

The method uses the same registration/coverage and quality selection as `runPipeline(...)`, then constructs a median stack of retained frames. It does not perform the main transient pass, extract master stars or link tracks.

What it returns:

- the median `short[][]` master stack
- `generateMasterStackWithDetails(...)` also returns the kept frames and the rejected frames with their reasons (`MasterStackResult`); an overload with a last `List<ExcludedArea>` argument builds the stack a run with those areas builds, with fill inside them (the frames are filled during the call and restored before it returns)

Use this when you want to reuse the same master stack across repeated `detectTransients(...)` or `runPipeline(...)` calls.

## `JTransientEngine.detectTransients(...)`

Signatures:

```java
List<FrameTransients> detectTransients(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener
)

List<FrameTransients> detectTransients(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener,
        short[][] providedMasterStack
)
```

This is the transient-only path of the engine. Internally it runs the same shared setup used by `runPipeline(...)`, then stops before point-track linking.

It shares the full pipeline's registration, per-frame extraction/quality, rejection, kept-frame data area and median/master-star preparation. `TrackLinker.filterTransients(...)` applies the stationary-star veto, separates point/streak populations and links surviving fast streaks. It stops before camera-fixed point rejection, point linking, anomaly rescue, common-motion/residual analysis and photometry. A provided stack skips only median construction.

What it returns:

- one `FrameTransients` object per retained frame
- each item contains:
  - `filename`
  - `transients`
  - `extractionResult`

It returns neither a maximum stack nor a `PipelineResult`. Use this when you want JTransient to do extraction plus stationary-star filtering, but you intend to do your own track assembly.

`inspectTransients(frames, config, listener)` returns those detections together with a `TransientReference` holding the kept frames, data areas, master stars and star mask. `redetectFrame(reference, keptIndex, config)` extracts one kept frame with new per-frame settings and applies that same mask without rebuilding it. Master settings, including `maxStarJitter`, do not change the kept mask; build a new inspection to change the reference. The reference borrows its pixel buffers, mask and detections, which must remain unmodified while it is in use.

`inspectTransients(frames, config, listener, excludedAreas)` leaves those areas out as `runPipeline` does: the frames are filled during the call and restored before it returns, and the reference keeps the areas (`TransientReference.excludedAreas()`), so `redetectFrame` measures a filled copy of its frame and finds what the inspection found with the same settings. `ExcludedArea.filledCopy(image, areas)` gives a single image as detection sees it, for callers that extract one frame themselves.

## `JTransientEngine.runPipeline(...)`

Signatures:

```java
PipelineResult runPipeline(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener
)

PipelineResult runPipeline(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener,
        short[][] providedMasterStack
)

PipelineResult runPipeline(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener,
        short[][] providedMasterStack,          // null: build the median stack
        PipelineStageObserver observer          // null: none
)

PipelineResult runPipeline(
        List<ImageFrame> inputFrames,
        DetectionConfig config,
        TransientEngineProgressListener listener,
        short[][] providedMasterStack,
        PipelineStageObserver observer,
        List<ExcludedArea> excludedAreas        // null or empty: none
)

PipelineResult runPipeline(
        int frameCount,
        FrameLoader loader,
        DetectionConfig config,
        TransientEngineProgressListener listener,
        short[][] providedMasterStack,
        PipelineStageObserver observer,
        List<ExcludedArea> excludedAreas        // null or empty: none
)
```

The `FrameLoader` overload runs the exact same pipeline without requiring all `frameCount` images to stay resident in heap at once. `FrameLoader` provides optional default methods `loadRows(int inputPosition, int startRow, int rowCount)` (for row-band master stacking and local patch/cutout reads), `onFramesSelected(int[] keptInputPositions)` (called once quality control chooses the kept frames so rejected frames can be evicted), and `residentFrameBytes()` (reporting live cached pixel bytes for faint-mover memory budgeting). Excluded areas are applied on copies of intersecting rows rather than mutating caller buffers in place.

`ExcludedArea` is a rectangle (`x`, `y`, `width`, `height`, in the frames' pixels) that detection leaves out of every frame, such as a blurred edge or a bad column ([algorithm](ALGORITHM.md#excluded-areas)). The engine measures the frames' registration first, then writes the fill level (0 ADU) into these rectangles of the borrowed frames and of `providedMasterStack`, and writes the original values back before it returns, also on failure or cancellation. It keeps a copy of the excluded pixels only. Callers must not read those frames from other threads during the run. `PipelineResult.dataArea` has the rectangles as holes (`DataArea.excludedRectangles()`).

This is the full engine entrypoint. It executes the [complete algorithm](ALGORITHM.md#high-level-flow), including camera-fixed rejection, common-motion filtering and the enabled slow-mover/residual/photometry branches.

Common-motion filtering has its own switch and removes groups before optional residual rescue/clustering; groups remain available even when residual analysis is disabled. Camera-fixed groups are removed from `allTransients`; common-motion groups remain in it for review. Slow-mover outputs are morphology candidates, not temporally confirmed movers. These category meanings are independent of application report-inclusion choices.

What it returns:

- `PipelineResult.tooFewFrames` (see below)
- `PipelineResult.tracks`
- `PipelineResult.telemetry`
- `PipelineResult.masterStackData`
- `PipelineResult.masterStars`
- `PipelineResult.slowMoverAnalysis`
- `PipelineResult.slowMoverStackData`
- `PipelineResult.slowMoverMedianVetoMask`
- `PipelineResult.slowMoverCandidates`
- `PipelineResult.anomalies`
- `PipelineResult.allTransients`
- `PipelineResult.unclassifiedTransients`
- `PipelineResult.residualTransientAnalysis`
- `PipelineResult.masterVetoMask`
- `PipelineResult.driftPoints`
- `PipelineResult.dataArea` (kept-frame coverage intersection with the search margin)
- `PipelineResult.cameraFixedGroups` (detections removed from `allTransients` before point linking)
- `PipelineResult.telemetry.slowMoverTelemetry`
- `PipelineResult.maximumStackData`
- `PipelineResult.variableStarAnalysis` (empty, verdict `NOT_RUN`, when disabled)
- `PipelineResult.telemetry.photometryTelemetry`

When slow-mover detection is enabled, `slowMoverStackData` is the same array as `maximumStackData`, and `slowMoverMedianVetoMask` is the same array as `slowMoverAnalysis.medianMask`.

Each `slowMoverAnalysis.candidates` entry also exposes `diagnostics.motionEvidence` (`SlowMoverMotionEvidence`): immutable copied supported aperture centroids, original sequence IDs, retained-list indices, capture times and a descriptive timed fit. Check `fitAvailable`, `correlationAvailable` and `unavailableReason`; unavailable numeric values are finite zeroes. The fit does not confirm motion, change detection gates or extrapolate across unsupported session time. No source frames or pixel buffers are retained by this evidence. Stack-only calls have an empty unavailable snapshot. Capture-time drift is an inspection quantity, not exposure-midpoint astrometry.

After tracking, callers can use `SlowMoverTrackMatcher.match(candidate.object, candidate.diagnostics.motionEvidence, track)` for immutable spatial/common-frame distance measurements. Null means no spatial correspondence under the documented display screen. A non-null `Match` is not a duplicate classification; frame comparisons exclude repeated original IDs/conflicting known times and have their own availability flag. This helper does not mutate the stage products, remove candidates or revise an earlier observer callback. See the [algorithm reference](ALGORITHM.md#temporal-review-and-track-correspondence).

**Faint-streak search.** With `DetectionConfig.enableFaintStreakSearch` (default on), the run extracts the kept frames a second time on smoothed copies and adds the streaks it finds to `tracks`, with normal priority ([Faint-streak search](ALGORITHM.md#135-faint-streak-search)). Their detections are marked `DetectedObject.fromFaintStreakSearch`; every measurement of such a detection is made on the smoothed frame, and its `peakSigma` and `integratedSigma` are in that frame's noise units. They appear only in streak tracks: never in `allTransients`, `unclassifiedTransients`, `anomalies` or the residual groups. Rescued anomalies on such a streak's path join it and leave `anomalies`. `PipelineResult.telemetry.faintStreakSearchTelemetry` (null when off) records the smoothing width and the counts; the observer hears the stage start as "Faint streak search". With the switch off, every result is the same as before the search existed. `TrackLinker.findMovingObjects` has an overload taking the search's `FaintStreakSearch.Result`; the other overloads pass none. `detectTransients`, `inspectTransients` and `redetectFrame` do not run the search.

**Faint-mover search (experimental).** With `faintMoverMode` point, trail or both (point by default), the full pipeline adds an independent digital-tracking stage, the point-like search, the short-trail search or both in that order, after residual analysis and before photometry. Callers can supply `ComputeOptions` to `new JTransientEngine(ComputeOptions)` (`AUTO`, `GPU`, or `CPU`, plus preferred OpenCL device ID and binary/benchmark cache folder); the no-arg `new JTransientEngine()` keeps CPU execution. OpenCL/JOCL bindings are isolated in `gpu` behind `compute`, so CPU callers never load OpenCL unless enabled. It returns unverified `faintMoverCandidates` and `telemetry.faintMoverSearchTelemetry` for the point-like search, and `trailedFaintMoverCandidates` and `telemetry.trailedFaintMoverSearchTelemetry` for the short-trail search; the latter is null when off. Candidates expose pixel position at a reference UTC millisecond time, velocity in px/min, empirical whole/half-session scores, stationary/camera comparisons and a 31 × 31 PSF-filtered score cutout. `FaintMoverSearchTelemetry` also records phase durations (`prepMs`, `coarseMs`, `refineMs`), exposure/point-like metrics (`exposureMinutes`, `pointLikeMaxSpeedPixelsPerMinute`, `trailFwhmAtMaxSpeed`), active caps (`maxMotionsApplied`, `timeLimitSecondsApplied`), and compute provenance (`coarsePath`, `coarseDevice`, `coarseDriver`, `openclVersion`, `coarseReason`, `gpuSelfTest`, `gpuBenchmarkSpeedup`, `cpuFallbackTiles`). Missing half scores are NaN; a camera comparison without usable registrations is negative infinity. Applications must represent those as unavailable evidence rather than standard JSON numbers. See [the algorithm](ALGORITHM.md#faint-mover-search) for interpretation and limits.

`FaintMoverSearchTelemetry.searchedFrameIndices` is an immutable list of the selected session's original `ImageFrame.sequenceIndex` values, in kept input order. It is empty before session selection; a later skip can still describe a selected session. Do not reconstruct it from timestamps or renumber kept frames. Evaluate paths only on these frames, at `timestamp + exposure / 2`, and honour `skippedReason`, `truncated`, `tilesSearched`, `tiles` and `searchedPixels`. The new field is additive and does not change search behaviour.

`FaintMoverCandidate.diagnostics` is additive review evidence (`FaintMoverDiagnostics`): candidate-owned residual rectangles, first/second-half maps and `Frame` samples with original `sequenceIndex`, midpoint, integer scoring coordinates, actual centre-mask test and processed residual signal. Arrays must be treated as read-only. No input frame/tile is retained. A path too long for one fixed rectangle (`FaintMoverDiagnostics.fixedRectangleFits`) gets one `FOLLOWING_SIDE` square per frame, at that `Frame`'s `x`, `y`, centred on its sample (`followsPath`); pixels outside the image or the search tile are NaN. An explicit `unavailableReason` replaces pixels when the 64 MiB review pool cannot hold them; selection/scores remain independent. `diagnosticsAvailable` and `diagnosticBytes` summarise retained evidence. These are processed review data, not detections or flux/error measurements; applications must not turn them into confidence grades or magnitudes. See [the algorithm](ALGORITHM.md#faint-mover-search) for masks, half-map normalisation and resource semantics.

**Too few frames.** When quality control keeps fewer than `JTransientEngine.MIN_KEPT_FRAMES` (3) frames, the run stops after quality control and returns a completed result with `tooFewFrames` true, not a failure. It holds the telemetry of extraction, quality control and frame rejection, the drift points and the data area of the kept frames (null when no frame was kept). The lists and analyses are empty, the stacks and masks are null, and no stage reaches the observer. This also applies when no frame is kept, which used to fail at the master reference. `generateMasterStack` and `detectTransients` do not apply the rule.

During faint-streak search, engine progress at 49 percent gives the count of completed kept frames. The observer can request a picture of the latest completed frame. Snapshots with phase `"Faint streak search"` hold up to 16 provisional streak centroids after the star mask, in original frame pixels. Updates are numbered as joined workers report their completions.

During faint-mover search, the existing stage observer can request work snapshots from joined tile workers. For `LiveSnapshot.phase == "Faint-mover search"`, four X/Y entries encode two opposite active-tile corners followed by two trial-path endpoints, in full-frame pixels; `frameIndex` identifies an example original input frame. These scalar copies describe search work, never retained candidates or processed scores. No snapshot is built unless `wantsUpdate()` accepts it. Optional `FaintMoverSearch.Input.observer` exposes the same contract to direct callers. Worker notices are globally throttled; progress messages include estimated phase-local work, completed tiles and preparing/coarse/refinement phases. The full pipeline maps the search to overall 92–93 percent. The cooperative deadline, cancellation, masks, scoring and selection are unchanged; slow synchronous observers can consume run time like existing observer callbacks.

The experimental short-trail branch sets `faintMoverSearchTelemetry.trailScoring` and returns its candidates through the same result field. It reports tile counts and partial coverage through text progress. The candidates carry a native line-score cutout and a fitted path. See [short-trail scoring](ALGORITHM.md#experimental-short-trail-search).

Result image/mask arrays are shared data, not defensive deep copies. In particular, slow-mover compatibility aliases refer to the same arrays. Treat engine outputs as read-only when passing them between viewers or analysis stages.

### Photometry outputs and indexing

`VariableStarAnalysis`:

- `readiness`: verdict, status of each check, the measurements behind them, and `messages`
- `frames`: one `PhotometryFrameStat` per clean frame, holding FWHM, aperture radius, sky, registration offset and spread, floor-clipped share, CI profile and linear limit, response slope, zero point and plane terms, star counts, flag counts, and the exclusion reason. Every light-curve array is aligned with this list.
- `stars`: one `StarLightCurve` per selected star, holding position, master flux, `meanMag`, per-frame `deltaMag`, `magError` and `flags`, the scores, gate diagnostics, tier and `notScoredReason`
- `candidates`, `highConfidenceCandidates()`
- `telemetry`: selection and exclusion counters, measurement-flag counts, gate failure counts, the noise model (scatter against magnitude per scored star, with tier), session FWHM, saturation level, and processing time

`telemetry.framesExcludedSpatial` records spatial exclusions; the aggregate text report includes it alongside other frame-exclusion counts. `telemetry.processingTimeMs` is the elapsed photometry duration. The full engine also records this phase in `PipelineTelemetry.stageTimeMs`; it is part of the engine total, not an additional cost to add to it.

Frame times are mid-exposure Julian dates (`timestamp + exposure / 2`). They are `NaN` without timestamps.


Use this when you want the library to go end-to-end and return all track-like detections.

## Timing And Frame-Exclusion Telemetry

`PipelineResult.telemetry.stageTimeMs` maps `PipelineTelemetry.Stage` values to elapsed milliseconds in execution order. Its stages are `DRIFT_ANALYSIS`, `SOURCE_EXTRACTION`, `QUALITY_FILTERING`, `MASTER_REFERENCE`, `MAXIMUM_STACK`, `SLOW_MOVERS`, `FAINT_STREAK_SEARCH`, `TRACKING`, `COMMON_MOTION`, `RESIDUAL_ANALYSIS`, `FAINT_MOVER_SEARCH`, and `PHOTOMETRY`. Only phases that ran are present; durations are measured using a monotonic clock. A failure in the faint-streak search names the stage `StageId.FAINT_STREAK_SEARCH`.

The phases do not overlap. Parallel extraction/photometry report elapsed wall time rather than summed worker CPU time. `processingTimeMs` includes the full engine run through photometry and orchestration overhead, but excludes application file loading, Auto-Tune and report export. With a provided master, master-reference timing includes only reuse and star extraction. `Stage.getLabel()` supplies a display name.

`trackerTelemetry.faintStreakFragmentTimeMs` is a tracking substep and is already included in `stageTimeMs.get(Stage.TRACKING)`; -1 means the pass did not run. Do not add it to the major-phase sum. The text telemetry report includes both the phase table and this substep.

`photometryTelemetry.framesExcludedSpatial` counts frames removed for a spatial brightness residual after the initial ensemble fit and before response check D. Their per-frame records retain `used = false` and `exclusionReason`. The text report includes this count alongside registration, star-shape, response and insufficient-star exclusions. These exclusions apply to variable-star photometry, not to the main transient detections.

## What Changes When You Pass `providedMasterStack`

The overloads with `providedMasterStack` skip only the median-stack construction step.

They still do the following:

- per-frame extraction
- frame quality analysis
- session rejection
- master-star extraction from the provided stack
- stationary-star filtering
- track linking, if you called `runPipeline(...)`
- slow-mover analysis, if you called `runPipeline(...)` and it is enabled
- anomaly rescue, common-motion filtering and optional residual transient analysis, if you called `runPipeline(...)`
- variable-star photometry, if you called `runPipeline(...)` and it is enabled; stars are selected from, and positioned on, the provided stack
- maximum-stack export, if you called `runPipeline(...)`

So `providedMasterStack` is a performance shortcut, not a full cached pipeline state.

## Typical Workflows

Tune once and pass `optimizedConfig` to `runPipeline(...)` for a complete run. Precompute a median stack and use a `providedMasterStack` overload for repeated threshold experiments. Choose `detectTransients(...)` only for per-frame post-veto candidates, or `SourceExtractor` for raw single-frame detections. [README.md](README.md#basic-usage) contains runnable usage examples.

## Progress Reporting

`runPipeline(...)` reports monotonic progress through the `TransientEngineProgressListener`:

| Range | Stage |
| --- | --- |
| 0-40% | drift diagnostics and per-frame extraction |
| 42% | session-level frame rejection |
| 45-49% | master stack, master stars, slow-mover analysis |
| 50-90% | stationary-star veto and track linking |
| 92% | common-motion filtering and optional residual transient analysis |
| 93-99% | variable-star photometry (when enabled) |
| 100% | complete; a run that keeps too few frames goes from 42% to 100% |

`detectTransients(...)` reports extraction and frame rejection up to 42%, the master stack at 45-48% and the stationary-star veto at 60-100%.

## Stage observer (1.0.6)

The five-argument `runPipeline(...)` hands each finished stage to a `PipelineStageObserver`, for example to show findings while the run continues. Each call receives one `PipelineStage` record, in this order:

| Record | After | Products |
| --- | --- | --- |
| `MasterReference` | master reference | median stack, master stars |
| `SlowMovers` | slow-mover analysis | `enabled`, maximum stack, slow-mover candidates |
| `Tracking` | track linking and anomaly rescue | tracks (point and streak), anomalies, the star mask the tracking applied |
| `CommonMotion` | common-motion filtering | `enabled`, the removed groups |
| `ResidualAnalysis` | residual analysis | `enabled`, local rescue candidates and activity clusters |
| `Photometry` | variable-star photometry | `enabled`, the variable-star analysis |

A switched-off stage still arrives, with `enabled` false and empty products. A run that keeps too few frames stops before the first stage, so none arrives. The products are the objects and arrays the `PipelineResult` will hold, not copies, and no later stage changes them: common-motion filtering and residual analysis work on the detections no track or anomaly took. Treat them as read-only and copy what you keep after the call.

The observer runs on the thread that runs the pipeline, once per stage; the run waits for it. An exception from it is caught, written to the run's diagnostics and ignored: it never fails or cancels the run, unlike a progress listener's. Nothing is called after the run returns or throws. Without an observer nothing is allocated. Results are identical with no observer, a no-op observer and a throwing one.

## Fixed-camera sequence analysis

`CameraScreening` and `CameraDetector` in the `io.github.ppissias.jtransient.fixedcamera` package analyse a fixed-camera (tripod) sequence in camera pixel coordinates, independently of registration, master stacks and `DetectionConfig`. Both are streaming passes over `CameraFrame` (monochrome signed-short pixel matrix, frame index, timestamp and exposure) and borrow the pixel arrays; callers keep them alive only until the detector has processed them.

- `CameraSettings` is the public settings object (rolling window half-width 180 s, window cap 21 frames, screening reservoir 25 frames, long motion baselines 300/900/1800 s capped at the segment span, per-kind switches and source thresholds (defaults: streaks, streak tracks and dotted trails on at 6 sigma with a 15 px minimum streak/track length; point flashes off at 15 sigma when enabled; shared source extraction uses the lowest enabled threshold), smoothing sigma 1.3, presence fraction 0.25, presence floor 1 sigma, neighbour distance 3, minimum missing neighbours 2, dotted trail and shape gates, foreground dilation 15 px, event cap 50, optional user-excluded rectangles `excludedAreas`). Pass a copy or use the defaults; operations snapshot the settings at construction.
- `new CameraScreening(settings)`: `accept(frame)` in time order; `finish()` returns a `CameraScreeningResult` with per-frame `FrameCondition` records (`skyMedian`, `skyNoise`, `starCount`, condition flags `SKY_LEVEL_HIGH`, `NOISE_HIGH`, `STAR_COUNT_DROP`) and `SegmentModel` records (learned `MotionModel`, `StarShapeModel`, hot-pixel and foreground masks, and the crowded-sky mask, which only the noise measurement leaves out). Screening memory is bounded by the reservoir and small per-frame star lists.
- `new CameraDetector(screeningResult, settings)`: `accept(frame)` returns events finalized by that call; `finish()` processes the remaining buffered frames, closes open tracks and releases every borrowed frame. The buffer keeps pending targets, past grid frames at a fixed time grid and the last few presence neighbours; `bufferedFrameCount()`, `retainedFrameIndices()` and `isRetained(frameIndex)` say which borrowed pixel arrays are still retained (a caller must not overwrite a frame while it is retained; `finish()` releases all). It holds a bounded rolling frame buffer (about the time window) and returns `CameraEvent` records of kind `STREAK`, `STREAK_TRACK`, `DOTTED_TRAIL` or `POINT_FLASH` with positions, endpoints, length, angle, peak SNR, dotted spacing, source count, reason and timestamps. Track linking predicts the next centre from the streak rate (length / exposure) and elapsed time, allows one missed frame and partly detected streaks, and lets sub-threshold point sources join a track as members without being emitted alone. Aircraft fragments (dotted pieces, streak pieces and dots on one line or gentle curve) are merged within a frame and across consecutive frames; a merged or multi-frame trail can be a `DOTTED_TRAIL` or `STREAK_TRACK` and carries every frame in `frameIndices`. `tooManyEventsFrames()` returns frame indices capped because more than `maxEventsPerFrame` events were grouped (no events are emitted for those frames).
- Linked `CameraEvent` results carry an ordered `observations` list of their individual measurements. A single observed span can carry `TrailEvidence` (local contrast, neighbouring contrast, signs of recurring peaks or foreground, and `newLight`, the share of the light that the stars of the neighbouring exposures do not explain). `CameraEvent.passes` rejects an event whose trails are all star patterns by that share. The detector filters repeated stellar patterns in short streaks and dotted groups before linking, with an exception for a newly bright continuous ridge. Each observed event has a sorted `footprint` of linear pixel indices (`y * width + x`) after source splitting. Read these from each observation of a track. Aggregate events and factory-created measurements have empty footprints. These records retain no frames. `appendSelected` applies final settings to the event, falling back to independently eligible trail observations only if the aggregate fails. This is shared by ordinary detection and filtering an already linked broad pass.
- `MotionModel` exposes the lens `projection` (`RECTILINEAR`, or `RADIAL` for a fisheye or distorted lens with its cubic coefficient `radialK3`), focal length, principal point, pole angles, fit RMS/median residual, match count, measured rate ratio and time-check message; `predict(x, y, dtSeconds)` maps a star position forward at the sidereal rate. `StarShapeModel` exposes local major FWHM and elongation in a 3 × 3 grid.

Frames must be provided in chronological order with timestamps that reflect the actual exposure times for the motion and time checks. Sensor hot pixels and static foreground are learned per segment; frames with different size or exposure or separated by a long gap split segments.

## Related Documents

- [README.md](README.md): setup and usage examples
- [ALGORITHM.md](ALGORITHM.md): detection, slow movers, variable stars and Auto-Tune
- [CONFIG.md](CONFIG.md): `DetectionConfig` fields/defaults
- [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md): algorithm proposals, decisions and deferred findings
- [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md): pending design and refactoring work
