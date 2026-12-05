# Design improvements

This file lists design, refactoring and code-quality work for JTransient: changes to how the engine's code is organised, not to what it detects. Detection, tuning and photometry algorithm proposals are in [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md). The current design is in [DEVELOPER.md](DEVELOPER.md), [PIPELINE.md](PIPELINE.md) and [ALGORITHM.md](ALGORITHM.md).

Every item is a proposal until the maintainer decides on it. When an item is completed or closed, remove it from this file; describe implemented behaviour in the reference documents, and use git history for the proposal and its reviews. A refactoring must leave the results byte-identical on the reference datasets (see [DEVELOPER.md](DEVELOPER.md#real-data-checks)).

**How to use the issue reviews (2026-10-24).** Before implementing an item, consider and evaluate its review comments against the current code, tests and documented API. Record which comments are accepted, adjusted or rejected, why, and the relevant verification with the change. They are review input, not authorization to implement the proposal or automatic proof of a current bug. This was a static review; no runtime or real-data checks were run. Scientific parity alone does not establish parity of input acceptance, diagnostics, cancellation or public API behaviour.

## Code review of 2026-12-05

A review of the detection pipeline end to end: `SourceExtractor` and background estimation, drift/coverage and the shared front end, frame quality and session rejection, master stack and master stars, the veto, the streak and point linkers, anomaly rescue, camera-fixed and common-motion filtering, residual analysis, and the engine orchestration with `WorkerPool`. Static review, plus the unit suite (475 tests, all passing on 2026-12-05) and a scratch harness for the two measured claims (JT-09, JT-12). No real-data regression was run.

**Overall.** No result-corrupting bug was found; the findings are performance work and a few small consistency fixes. The stage structure, the shared front end (`registerSession`/`measureFrames`), the area rules (`DataArea`, `FrameCoverage`, `ExcludedPixels` paint/restore) and the worker-pool failure joining all read cleanly and match their tests. Items already covered by other entries are cross-referenced, not repeated: the dead `DetectedObject.isNoise` flag stays in [JT-01](#jt-01-remove-dead-code-and-compatibility-aliases)'s scope, and the faint-mover/faint-streak paths' known costs stay in [JT-08](#jt-08-use-the-cpus-on-large-sensors-then-the-gpu-for-faint-mover-tiles).

### Recommended changes

| ID | Change | Priority | Size |
|---|---|---|---|
| [JT-09](#jt-09-reuse-the-extraction-background-in-frame-quality) | Reuse the extraction's background metrics in `FrameQualityAnalyzer.evaluateFrame` instead of recomputing them | Medium | Small, exact |
| [JT-10](#jt-10-bound-the-baseline-pair-search-in-the-point-linkers) | Bound the p2 scan in the timed and geometric point linkers with the per-frame `SpatialGrid` | Medium | Medium, exact |
| [JT-11](#jt-11-cut-the-quadratic-rescans-in-the-late-tracking-stages) | Grid- or set-based lookups in `StreakLinker`, `ResidualTransientAnalyzer` and `GeometricPointLinker.isTrackAlreadyFound` | Low | Small, exact |
| [JT-12](#jt-12-read-stack-rows-contiguously-in-the-master-stacks) | Contiguous per-row reads in the median and maximum master stacks | Low | Small, exact |
| [JT-13](#jt-13-small-correctness-and-consistency-fixes) | Small correctness and consistency fixes found in the review | Low | Small each |
| [JT-14](#jt-14-harden-the-trailed-gpu-paths-parity-with-the-cpu) | Harden the trailed GPU path's parity with the CPU (faint-mover review) | Medium | Medium |
| [JT-15](#jt-15-enforce-the-time-limit-in-the-point-paths-refinement) | Enforce the time limit in the point path's refinement | Low | Small |
| [JT-16](#jt-16-align-fallback-telemetry-with-pipelinemds-provenance-wording) | Align fallback telemetry semantics with PIPELINE.md | Low | Small |
| [JT-17](#jt-17-faint-path-performance-notes) | Faint-path performance notes (GPU/CPU overlap, uploads, minor scans) | Low | Medium |

### JT-09. Reuse the extraction background in frame quality

**Problem.** `FrameQualityAnalyzer.evaluateFrame` (`quality/FrameQualityAnalyzer.java:108-120`) calls `SourceExtractor.extractSources(...)`, which already computes the sigma-clipped background, and then recomputes it with an explicit `SourceExtractor.calculateBackgroundSigmaClipped(...)` call. The quality config clone only changes `growSigmaMultiplier`, which the background does not use, so the two results are identical: a scratch check on a synthetic 512 x 512 frame gave bit-identical median and sigma from both paths. The duplicate costs one full-frame histogram build plus `bgClippingIterations` clipping passes per frame per run (three background builds per frame in a full pipeline, counting the pipeline's own extraction). This was pending work under JT-08 step 1; it is moved here with the verification.

**Proposal.** Take `extractionResult.backgroundMetrics` in `evaluateFrame` (only its unused `threshold` field differs). The refactoring rule applies: results must stay byte-identical on the reference datasets, and the `FrameQualityResultTest` equality tests must pass unchanged.

### JT-10. Bound the baseline-pair search in the point linkers

**Problem.** `TimedPointLinker` (`core/TimedPointLinker.java:87`) scans every detection of every later frame for every p1 — O(F^2 * P^2) over frames and detections — while the per-frame `SpatialGrid` is built only for the p3+ lookups and only when `strictExposureKinematics` is on (`TimedPointLinker.java:40-55`). `GeometricPointLinker.java:61` has the same full-scan structure, though there the jump is always bounded by `maxJumpPixels`. On dense post-veto fields (FEATURE-REQUESTS PT-10 documents several hundred detections per frame) the pair loop dominates the linking time.

**Proposal.** Build the per-frame grids unconditionally and query p2 within the applicable radius: `maxJumpPixels` for the geometric linker, and `maxAllowedJump` from the strict-kinematics bound when available (otherwise `maxJumpPixels` as a coarse pre-filter, keeping the exact gate afterwards). `SpatialGrid.queryCandidates` already returns candidates in original list order, so tie-breaking and results stay deterministic. Exact: byte-identical tracks on the reference datasets.

### JT-11. Cut the quadratic rescans in the late tracking stages

**Problem.**
- `StreakLinker.java:77`: the chain-growth loop rescans all unmatched streaks at every step — O(S^2 * chain length). `CommonMotionRejector` already shows the pattern to reuse (per-frame grid).
- `ResidualTransientAnalyzer`: `clusterNodesByProximity` is O(n^2) (`core/ResidualTransientAnalyzer.java:456`) and `growLocalRescueCandidate` rescans all nodes at every chain step. A spatial grid keyed by the max-step radius would cut both.
- `GeometricPointLinker.isTrackAlreadyFound` uses `List.contains` per point — O(T * P^2); one identity set per existing track makes it O(T * P).

`FaintStreakFragmentGrouper.bestNewLine` (O(S * P + M^2) per line) is deliberately left alone: ALGORITHM.md documents it as intentionally unchanged, and it is measured inside `faintStreakFragmentTimeMs`.

**Proposal.** Exact lookups only (grids keyed by the relevant radius, identity sets for membership); no gate changes. Byte-identical results required.

### JT-12. Read stack rows contiguously in the master stacks

**Problem.** `MasterMapGenerator.createMedianMasterStack` (`core/MasterMapGenerator.java:51-60`) and `createMaximumMasterStack` (`:101-110`) loop x outer, frame inner, so each step reads one element from every frame's row — strided across N rows of W * 2 bytes.

**Measurement (scratch harness, this machine).** Reading each frame's row contiguously into an `int[W][N]` buffer and sorting per column gave identical stacks, and ran 2701 ms vs 2488 ms for the current order at 2048 x 2048 x 48 frames (~8 % faster); at 1024 x 1024 x 24 there was no difference (223 vs 220 ms). The gain grows with frame size and count.

**Proposal.** Transpose the read per row in both stack builders. Exact: the stacks must stay byte-identical.

### JT-13. Small correctness and consistency fixes

- `core/CameraFixedRejector.java:230` decides "timed" with `timestamp > 0`, but the documented rule (`InputRules`, `TrackLinker.checkUniformTimestamps`, PIPELINE.md) is "-1 means missing; 0 is a real time". A timestamp-0 detection would silently fall back to frame-index time in the follows-sky fit. The same family in the faint-mover path: `core/FaintMoverSearch.java:659` (`frame.timestamp <= 0` skips the whole search with "kept frames without a capture time") and `:2958`, `:2988` (`point.timestamp <= 0` skips track points in the track-match and side-lobe checks). Fix all four to `!= -1`.
- `core/CommonMotionRejector.java:104` and `core/FaintStreakFragmentGrouper.java:419` mutate a borrowed detection's `sourceFrameIndex` when it is -1. In-engine this never triggers (the engine stamps sequence indices), but direct API users get their input objects rewritten. Either document the mutation or derive the frame index locally.
- Median definition differs by class: `SessionEvaluator.calculateMedianAndSigma` (`quality/SessionEvaluator.java:202`) takes the upper middle element for even counts, while `FrameQualityAnalyzer.calculateMedian` and `RegistrationCheck.median` average the two middle values. Pick one definition per use or document the difference.
- `detectTransients`/`generateMasterStack` with zero kept frames fail with a blunt "masterStackData must be non-empty" from `MasterReferenceAnalyzer`; `runPipeline` guards the same case with `tooFewFrames`. Consider a stage-labelled failure for the other entry points.

### Faint-mover and faint-streak paths (same review, 2026-12-05)

A second pass of the 2026-12-05 review over the experimental faint-mover search (`FaintMoverSearch`, `TrailedMoverSearch`, `TrailedResiduals`, `TrailedCoarseSearch`, `PathSearch`), the faint-streak search and linking (`FaintStreakSearch`, `FaintStreakLinking`), and the coarse-backend plumbing (`JavaCoarseSearch`, `compute/`, all of `gpu/`): a delegated review of the OpenCL kernels and device plumbing, with every finding verified line by line against the CPU counterparts and the docs. The unit suite pins the key behaviours (faint mover recovered, hot pixel and side lobes rejected, both halves required, time limit, clouds, path search, fallback equality).

| ID | Change | Priority | Size |
|---|---|---|---|
| [JT-14](#jt-14-harden-the-trailed-gpu-paths-parity-with-the-cpu) | Harden the trailed GPU path's parity with the CPU | Medium | Medium |
| [JT-15](#jt-15-enforce-the-time-limit-in-the-point-paths-refinement) | Enforce the time limit in the point path's refinement | Low | Small |
| [JT-16](#jt-16-align-fallback-telemetry-with-pipelinemds-provenance-wording) | Align fallback telemetry semantics with PIPELINE.md | Low | Small |
| [JT-17](#jt-17-faint-path-performance-notes) | Faint-path performance: host/device overlap, upload pipelining, minor scans | Low | Medium |

### JT-14. Harden the trailed GPU path's parity with the CPU

**Findings** (`gpu/` vs `core/`, each verified at line level):

- **Shift tables.** The CPU computes `Math.round(vx * minutes[k] / bin)` (`core/TrailedCoarseSearch.java:126-127`); the GPU computes `dt = minutes[k] / bin` and then `Math.round(v * dt)` (`gpu/OpenClTrailedSearch.java:293-299`). For a power-of-two `bin` — the only value used, `COARSE_BIN = 2` — the two are exactly equal: a 20-million-sample numeric check found no divergence, because halving is exact in binary floating point. The equality is fragile, though: a non-power-of-two bin would allow 1 px differences, and the divergence would be integer, not floating-point detail, so outside the tolerance JT-08 grants the GPU. The point path already avoids the whole class by sharing host-computed integer shift tables (`core/FaintMoverSearch.java:409-415`). Proposal: precompute the trailed integer shift table on the host once per run and hand it to both paths, as the point path does.
- **Normalisation.** The GPU divides by single-precision `sqrt((float) cnt)` (`trailed_search.cl`); the CPU by `(float) Math.sqrt(support)` (double) — 1-ulp differences, inside the parity test's 2e-6 tolerance but not bit-identical.
- **Stale motion index.** After readback the GPU resets `best` but not `motion` at non-centre pixels (`gpu/OpenClTrailedSearch.java:527-529`); the CPU leaves both at their initial values. Harmless today (`TrailedMoverSearch.seeds` reads `motion` only where `best` passes), but against the "populates identically to the Java" contract.
- **Gating and caching.** `GpuSelfTest` covers only the point kernel; the benchmark/self-test cache key includes the SHA-256 of `coarse_search.cl` only (`gpu/OpenClContextManager.java:61`, `gpu/GpuBenchmarkCache.java:43`), so edits to `trailed_search.cl` neither invalidate cached outcomes nor get a parity self-test at selection. And the JT-08 tolerance decision (GPU may differ in FP detail; the AUTO self-test "then needs a tolerance-based check") is not implemented anywhere: the self-test still demands bit-exactness (`gpu/GpuSelfTest.java:130-134`).

### JT-15. Enforce the time limit in the point path's refinement

The cooperative deadline is checked between tile batches and inside the coarse pass, but the refinement peak loop (`core/FaintMoverSearch.java:1997-2013`) and `refine(...)` (`:2536`) take no deadline, so one batch of up to 32 tiles refines to completion after `faintMoverMaxSeconds`; the trail path checks per seed (`core/TrailedMoverSearch.java:244-246`). No wrong candidates result — `truncated` stays consistent — but wall time can overshoot by a full batch of refinement. Either pass the deadline into the peak loop/`refine`, or document that the deadline bounds the coarse search and tile batches.

### JT-16. Align fallback telemetry with PIPELINE.md's provenance wording

`cpuFallbackTiles` counts fallback *events*, not tiles: a `beginRun` failure makes it 1 with `tilesSearched == 0` (`core/FaintMoverSearch.java:1536-1538` and `:466`). And any fallback overwrites `coarseReason` with the fallback reason, discarding the original selection reason (`core/FaintMoverSearch.java:1590-1593`); `coarsePath` flips to "Java" only when zero tiles completed on the GPU. Keep both reasons, or document the semantics.

### JT-17. Faint-path performance notes

- The trail path serialises host and device work per tile (`core/TrailedMoverSearch.java:66-103`): a blocking readback, then CPU refinement while the GPU idles. Overlapping the next tile's kernels with the current refinement would hide one of the two costs (the point path amortises this over up to 8 tile workers).
- `OpenClMemoryPlan.writePlanes` issues one blocking `clEnqueueWriteBuffer` per plane; non-blocking writes with events would pipeline the uploads.
- The OpenCL host launch loops allocate fresh scalar arrays per batch (`gpu/OpenClCoarseSearch.java:296-310,357-371`); hoist them into fields.
- `faintMoverMode = both` selects and self-tests the backend twice per run (`engine/JTransientEngine.java:1732-1763`); select once.
- `FrameTransparency.reference` scans all peaks against all accepted stars (O(peaks x stars)) and then makes a second full-image pass for the maximum; a grid and a merged pass would cut both.
- `FaintMoverSearch.grow` clones the whole mask per dilation step; a two-pass distance transform avoids the clones.

**Verified good, no action needed.** Point-path CPU/GPU parity holds by construction: shared host integer shift tables, identical summation order and tie-breaking, `#pragma OPENCL FP_CONTRACT OFF` plus `assertSafeOptions`, and a self-test that injects subnormals, +-0.0 and exact ties. No buffer leaks in the OpenCL context/memory plan; the 75% VRAM budget is enforced live. Mid-run tile failure re-runs the whole tile on Java with identical results (pinned by `FaintMoverBackendFallbackTest`), and a trail-mode failure leaves the point result. Plan caps (100k/400k motions, 8 GPU workers, 32-tile batches, 90% motion and 80% time shares, quarter-heap tiles) match ALGORITHM.md section 21. Edge-noise scaling, mask growth and tile-boundary handling are host-side and shared verbatim by both backends; the trailed cube's NaN encoding is exactly equivalent to the CPU coverage test.

### Review of the 2026-12-05 findings (JT-09 to JT-17)

Evaluated line by line against the current code and JT-08's measured stage costs:

- **JT-09 (Reuse extraction background in `FrameQualityAnalyzer`) — Accept.** Confirmed exact: `SourceExtractor.extractSources` already computes the identical sigma-clipped background into `ExtractionResult.backgroundMetrics` (`core/SourceExtractor.java:159`), which `FrameQualityAnalyzer.evaluateFrame` discards before recomputing (`quality/FrameQualityAnalyzer.java:107-120`). Best quick win of the batch.
- **JT-10 (Bound `p2` pair search with `SpatialGrid`) — Adjust / hold; two pitfalls in the proposal.**
  1. Using `maxJumpPixels` as a pre-filter in `TimedPointLinker` when `strictExposureKinematics` is off (or `exposureDuration <= 0`) is **not exact**: `TimedPointLinker.java:106` intentionally bypasses `maxJumpPixels` for extreme speeds, so pre-filtering by it would silently drop fast movers.
  2. Both `TimedPointLinker` and `GeometricPointLinker` increment `TrackerTelemetry` baseline rejection counters (`countBaselineJitter`, `countBaselineJump`, `countBaselineSize`) on every rejected pair, so skipping pairs via the grid changes telemetry counts unless accounted for. Across multi-frame gaps `maxAllowedJump` can also exceed `SpatialGrid.MAX_GRID_WINDOW_BEFORE_LINEAR_SCAN` (512 cells) or `queryBuffer` (512) and fall back to linear scan. Revisit only if dense-field linking appears in real profiles, and only for `GeometricPointLinker` and `TimedPointLinker` strictly when `strictExposureKinematics && p1.exposureDuration > 0`.
- **JT-11 (Quadratic rescans in late tracking stages) — Reject `StreakLinker` grid; low ROI overall.** `StreakLinker` (`core/StreakLinker.java:77-119`) has no spatial distance bound (a fast satellite can jump across the sensor between frames), so a `SpatialGrid` cannot accelerate it (grouping by frame index to stop at the smallest `frameGap` would). Moving streaks and post-veto residual nodes are small populations taking milliseconds; avoid adding grid machinery without a measured bottleneck.
- **JT-12 (Contiguous row reads in `MasterMapGenerator`) — Combine with JT-08 selection instead of doing alone.** ~8% at 2048 x 2048 x 48 (0% at 1024 x 1024 x 24) on its own; replacing `Arrays.sort` with linear-time selection in `createMedianMasterStack` (already planned in JT-08) is the main win. Do both together with a per-worker reused transpose buffer.
- **JT-13 (Small consistency fixes) — Cherry-pick; do not change `SessionEvaluator`'s median.** Changing `SessionEvaluator.calculateMedianAndSigma` (`quality/SessionEvaluator.java:202`) from upper-middle to average-of-two-middle on even frame counts changes rejection thresholds and is not an exact refactoring; document it instead. Aligning `timestamp > 0` to `!= -1` is trivial (only affects synthetic epoch-0 tests). The other two points affect direct API callers only.
- **JT-14 (Harden trailed GPU parity) — Accept selectively.** Include `TRAILED_SOURCE` SHA-256 in the benchmark cache key (`gpu/OpenClContextManager.java:61`, `gpu/GpuBenchmarkCache.java:43`), add a trailed kernel check to `GpuSelfTest`, share host-computed integer shift tables, and clear stale `motion` at non-centre pixels (`gpu/OpenClTrailedSearch.java:526-529`). Skip changing `sqrt((float) cnt)` (1-ulp, harmless) and keep the point kernel's bit-exact self-test strict (it already holds by construction).
- **JT-15 & JT-16 (Refinement deadline & fallback telemetry) — Defer / document.** Stopping refinement mid-tile in `FaintMoverSearch.java:1996-2019` would require discarding the tile's partial peaks and marking it `timedOut`; documenting that the deadline bounds tile batches and the coarse pass (or checking once before refinement starts) is cleaner. JT-16 is minor telemetry wording.
- **JT-17 (Faint-path performance notes) — Accept one item, reject one, defer the rest.**
  - **Accept:** select/self-test the GPU backend once when `faintMoverMode = both` (`engine/JTransientEngine.java:1725-1758`).
  - **Reject non-blocking `writePlanes`:** `OpenClMemoryPlan.writePlanes` (`gpu/OpenClMemoryPlan.java:250-276`) intentionally reuses one `planeStaging` direct buffer to cap host memory; non-blocking writes would require multi-buffering and event management to save a few milliseconds of PCIe upload.
  - **Measure before acting on `TrailedMoverSearch` overlap:** worthwhile only if `coarseMs` and `refineMs` are both a large share of trailed wall time. Skip the micro-optimizations (`OpenClCoarseSearch` tiny arrays, `FrameTransparency.reference` once per session, `FaintMoverSearch.grow` distance transform).

#### First-round implementation plan (items 1–4)

Four exact, low-risk, medium/high-value engine changes selected to run **one at a time**, each verified against the full `DEVELOPER.md` regression process (unit tests, `check`, `apiConsumer`, SpacePixels `test` + `realDataSmokeTest`, full-report byte-identical comparison on Tier 1 + Klangwolke-2 + B1m + the affected Tier 3 group with only volatile timestamps/durations normalized, plus a 3-run median `--data-only` timing check on an 8 GiB heap, reported before committing):

1. **Skip pointless `System.gc()` in `WorkerPool.workerCount` (JT-08 step 1).**
   - *Implementation:* In `execution/WorkerPool.java:113-122`, compute `int maxForEmptyHeap = workerCount(maxWorkers, workCount, pixelsPerWork, maximumHeap, 0L);` and return `workers` immediately when `workers >= maxForEmptyHeap` (skipping `collectGarbage.run()` whenever even an empty heap cannot raise the worker limit above the 25% `maximumHeap` cap).
   - *Tests & checks:* Extend `WorkerPoolTest` to assert `collectGarbage` is not called when `usedHeap = 0` yields the same worker count, and still runs when freeing heap can increase workers. Regression: Tier 1, Klangwolke-2, B1m, and Tier 3 cadence/memory (`m101-reg`, `m81-reg`, `klangwolke-1`, `klangwolke-1-7-same-night`); compare GC pause time and wall time on Klangwolke-2.

2. **Quickselect and contiguous row reads in `MasterMapGenerator` (JT-08 step 1 + JT-12).**
   - *Implementation:* In `core/MasterMapGenerator.java:35-118`, allocate worker-local scratch once per worker row-range task rather than per row:
     - `createMedianMasterStack`: process each row in cache-sized column strips (e.g. 128 columns, `int[strip][numFrames]`, ~50 KB per worker so it stays L1/L2-hot without multi-MB allocations), reading each frame's row contiguously into the strip and replacing `Arrays.sort(pixelValues)` with Hoare quickselect (`selectInPlace(int[], int, int)` for `safeMedianIndex = (numFrames - 1) / 2`, matching `PhotometryMath.selectInPlace` and returning the exact lower median).
     - `createMaximumMasterStack`: keep a single `int[width]` (or `short[width]`) row accumulator per worker initialized from frame 0, then scan `i = 1..numFrames-1` outer and `x = 0..width-1` inner so every frame row is read contiguously.
   - *Tests & checks:* Unit tests pinning bit-identical median and maximum stacks against reference `Arrays.sort`/max across odd/even frame counts, duplicates, ties and signed-short boundary values (`Short.MIN_VALUE`, `0`, `Short.MAX_VALUE`). Regression: Tier 1, Klangwolke-2, B1m, and Tier 3 cadence/memory, plus hashed `PipelineResult` master-stack comparison and median-master stage timings.

3. **Reuse clipped-sky scratch arrays in `ApertureMeasurer.clippedMedianAndSigma` (JT-08 step 1).**
   - *Implementation:* In `photometry/ApertureMeasurer.java:560-600`, add a package-private overload `clippedMedianAndSigma(double[] values, int count, double[] work, double[] scratch)` that copies `values[0..count)` into `work` via `System.arraycopy` instead of allocating `Arrays.copyOf(values, count)` and `new double[count]` per call (keeping the 2-arg overload as a thin delegating helper for tests). Allocate `work` and `scratch` once beside each existing `skyBuffer` in `measureFrame` (`:184`, threaded into `measureAperture` `:476`), `measureBlankSky` (`:229`, `:269`) and `measureShapeAndOffset` (`:340`, `:362`) — already covered by `measurementScratchBytes`'s `4L * annulusPixels * Double.BYTES` estimate (`:78`).
   - *Tests & checks:* Unit tests verifying bit-identical `[median, sigma, used]` between the 2-arg and reused-buffer overloads across repeated calls with varying `count` (confirming no stale tail data leaks across calls). Regression: Tier 1, Klangwolke-2, B1m, and Tier 3 variable stars (`Andromeda-variables-check`, `M81-kumar-L-dataset-registered`, `m13-variable-stars`, `UG 6524-kumar-L-dataset-registeed`, `m5-reg`), plus photometry wall time and GC pauses.

4. **Reuse extraction background in `FrameQualityAnalyzer.evaluateFrame` (JT-09).**
   - *Implementation:* In `quality/FrameQualityAnalyzer.java:107-123`, keep the `SourceExtractor.ExtractionResult` returned by `SourceExtractor.extractSources(...)`, use `extraction.objects` and `extraction.backgroundMetrics` directly for `metrics.backgroundMedian` and `metrics.backgroundNoise`, and delete the duplicate `SourceExtractor.calculateBackgroundSigmaClipped(...)` call (`:118-119`).
   - *Tests & checks:* Existing `FrameQualityResultTest` equality tests (standalone quality control vs pipeline) plus a unit test confirming identical `backgroundMedian`/`backgroundNoise` against `calculateBackgroundSigmaClipped` with and without a `DataArea`. Regression: Tier 1, Klangwolke-2, B1m (and `klangwolke-1` / `orion` for frame-rejection coverage), verifying byte-identical frame metrics, rejected frames and full reports.

## Code review of 2026-10-23

A fresh review of the engine (about 20,000 lines of main code and 7,700 of tests), against the principles in [DEVELOPER.md](DEVELOPER.md#principles): readable code, clear boundaries, a few patterns applied consistently, and no abstraction without a real need.

**Overall.** The scientific code is in good shape. Since the track linker was split into stages, the core reads as a sequence of named stages with explicit inputs and outputs. The model types are small. `PipelineResult` has a builder, and the stage observer is small and isolated. The remaining work concerns verified unused code and legacy exports, duplicated validation, a coordinated logging review and clearer pipeline orchestration. The maintainer revised this scope on 2026-11-02; the existing failure-context scopes and configurable tuner options remain part of the current design.

### What is good and should stay

- **The stage classes** in `core` (`TransientVeto`, `StreakLinker`, `TimedPointLinker`, `GeometricPointLinker`, `AnomalyRescuer`, `StreakConsolidator`, `TrackingExports`, with `DetectionAssignments` making claims explicit), orchestrated by `TrackLinker`.
- **The model** (`model.DetectedObject`, `Track`, `AnomalyDetection`, `Pixel`) and the `PipelineResult` builder.
- **`WorkerPool`:** one pool per engine, with results in task order and a joined failure or cancellation.
- **`CancellationScope`:** cancellation reaches deep loops without a parameter in every signature. Preserve the existing failure-context and diagnostic contracts too.
- **`PipelineStageObserver`:** an explicit, optional parameter, isolated from failures.
- **Input and area rules** (`InputRules`, `FrameCoverage`, `DataArea`): small, documented and tested.

### Recommended changes

| ID | Change | Priority | Size |
|---|---|---|---|
| [JT-01](#jt-01-remove-dead-code-and-compatibility-aliases) | Remove dead code and compatibility aliases | High | Small (with SpacePixels callers) |
| [JT-02](#jt-02-centralize-shared-validation-and-setting-rules) | Centralize shared validation and setting rules | Medium | In-depth review first |
| [JT-04](#jt-04-review-logging-across-the-three-repositories) | Review logging across SpacePixels, JTransient and JPlateSolve | Medium | Review first |
| [JT-05](#jt-05-let-the-pipeline-method-read-as-the-algorithm) | Let the pipeline method read as the algorithm | Medium | Small |
| [JT-08](#jt-08-use-the-cpus-on-large-sensors-then-the-gpu-for-faint-mover-tiles) | Use the CPUs on large sensors, then the GPU for faint-mover tiles | High (planned next) | Exact CPU memory and parallelism changes first; OpenCL tile preparation only if they fall short |

**Working order.** Verify the dead-code subset of JT-01 first. Evaluate JT-02 in depth before choosing changes, and review JT-04 across all three repositories before choosing a logging approach. Keep each change independently reviewable. JT-05 remains a small orchestration cleanup; release-artifact checks continue through the existing [coordinated publishing procedure](../SpacePixels/PUBLISHING.md#maven-central-publishing).

### JT-01. Remove dead code and compatibility aliases

**Problem.**
- `PipelineResult.slowMoverStackData` is the same array as `maximumStackData`. `slowMoverMedianVetoMask` is the same as `SlowMoverAnalysis.medianMask`, and `slowMoverCandidates` lists the same objects as `SlowMoverAnalysis.candidates`. `SlowMoverAnalysis` keeps further aliases.
- `SlowMoverSummaryTelemetry.toLegacyTelemetry(candidates)` converts to older counters, and its parameter is "retained for compatibility" and unused.
- `TrackerTelemetry` keeps a "legacy zero-based position", which `ExtractedFramesContext.labelTrackerFrames` relabels afterwards.

The libraries are now developed together with SpacePixels, so none of these needs to survive.

**Proposal.** Keep one name per product, drop the aliases and the legacy telemetry conversion, and update SpacePixels' report code (about 70 references) in the same change. Record the original frame identity in the tracker telemetry directly.

**Issue review (2026-10-24; evaluate before implementation).**
- Verify absence of callers separately from deciding to remove an exposed capability. `PipelineResult` and its builder are public, and their products are documented in README.md and PIPELINE.md. Update the API consumer, SpacePixels reports and examples together, and document intentional signature changes.
- Preserve optional-product semantics: `slowMoverStackData` is documented as null when slow movers are disabled, whereas `maximumStackData` is a separate pipeline product. Removing the alias must not make a disabled analysis appear enabled in callers. Preserve shared buffer ownership without introducing image copies.
- Tracker statistics currently translate retained positions through `ExtractedFramesContext.labelTrackerFrames`. Test original identity after rejected frames, empty detections and non-contiguous sequence indices when removing that translation; an array position is not an original frame identity.

### JT-02. Centralize shared validation and setting rules

**Maintainer decision (2026-11-02).** Keep this proposal and evaluate it in depth. The goal is to avoid duplicate logic: shared checks should have one implementation, and the same configuration should not undergo the same checks twice without a reason. The earlier proposal to remove validation scopes and metadata is replaced by this review.

**Review scope.** Trace the checks in JTransient's `DetectionConfigRules`, engine/tuner/extraction entry points, and SpacePixels' setting definitions, spinner ranges, profile loading, "Review rules…", Auto-Tune application and run admission.

1. Inventory each rule, its owner, consumers, entry points and call order. Include numeric ranges, finite-number checks, paired-field ordering, types, defaults, sentinel values, advisory findings and alignment policy. Identify both repeated definitions and repeated execution on an unchanged captured configuration.
2. Distinguish equivalent shared rules from checks with different responsibilities. Parsing a GUI value, checking a saved profile's serializability and validating the fields consumed by an engine operation need not have identical semantics. Establish where checks truly duplicate each other before removing them.
3. Propose one authoritative implementation for each shared rule. Engine invariants belong in JTransient; SpacePixels should consume the same rule or metadata where applicable. If a GUI range represents the same constraint, derive it from that source rather than defining it again. Keep presentation details such as spinner steps and labels with the UI.
4. Trace the public API, CLI and GUI paths so delegating a check does not leave an independently callable entry point unprotected. Consider reusing validation evidence only when the configuration snapshot and validation context are demonstrably unchanged; preserve capture before callbacks and workers.
5. Recommend the smallest concrete changes, with the duplicate definitions/check executions removed and the contracts each remaining boundary protects. Evaluate the benefit before introducing any new validation machinery.

**Deliverable before implementation.** A rule/owner/caller table, evidence of the duplication, and a proposed change list for agreement. Changes to accepted inputs, warnings, alignment or defaults must be identified separately from consolidation.

**Constraints and verification.** Preserve operation/timing scopes, disabled-stage and sentinel semantics, `NUMERIC_DOMAIN` advisories, caller immutability and configuration snapshots unless a change is explicitly decided. The existing tests accept some non-finite values when an operation does not read them, while persisted profiles require finite values; do not conflate those contracts. Check profile round trips, GUI ranges and "Review rules…", every public entry point, and unchanged scientific outputs after any agreed implementation.

### JT-04. Review logging across the three repositories

**Maintainer decision (2026-11-02).** Keep an overall logging review covering SpacePixels, JTransient and JPlateSolve. This is the canonical shared proposal, linked from the other two design plans. The earlier prescribed replacement with `java.util.logging` is replaced by an assessment of current behaviour and concrete improvements.

**Review scope.**

- Inventory normal output, optional debug diagnostics, warnings/errors, exception reporting and owned subprocess output across the GUI, CLI and library entry points. Trace `DebugOutput`, JTransient's diagnostic scopes, existing loggers and JPlateSolve's HTTP/process diagnostics, including their levels, destinations, ownership and shutdown.
- Look for duplicated messages or routing logic, missing useful failure context, unexpected normal-console output, inconsistent verbosity, expensive disabled diagnostics and secrets or observing-site information in logs. Distinguish progress notifications from diagnostic logging and user-visible failure messages.
- Review concurrent independent library calls, nested scopes and worker propagation. SpacePixels' single GUI job does not establish the requirements of embedding callers. Preserve cancellation, original failure causes and stage/frame identity.
- Propose the smallest useful improvements across the three repositories, with a clear owner for configuration and output. Choose any logging backend, adapters or scope changes only after evaluating the current contracts and the benefit; library code must not reconfigure the host's global logging handlers.

**Deliverable before implementation.** A current output-path/owner table and a ranked set of findings and proposed changes, including observable output and public-contract changes. Prefer consistency and removal of genuine duplication over replacing a working mechanism for its own sake.

**Constraints and verification.** Keep quiet library defaults, per-operation enable/disable and routing policies, credential/session redaction and borrowed-resource ownership. Check normal/debug GUI and CLI runs, independent concurrent engines/tuners/solves, worker and sink failures, cancellation and disabled-formatting cost. Use synthetic credentials for captured-log checks. Relevant existing tests include `EngineDiagnosticsTest`, `AutoTunerOptionsTest`, SpacePixels' `DebugOutputTest` and JPlateSolve's diagnostic-redaction tests. The review itself changes no logging or scientific behaviour.

### JT-05. Let the pipeline method read as the algorithm

**Problem.** `JTransientEngine.runPipelineInternal` is a long procedural method in which the stage calls are a small part. For each stage it repeats the same pattern:
- a diagnostic banner;
- `OperationContext.notify` for progress;
- `OperationContext.compute` around the call;
- `telemetry.recordStage` timing;
- the observer notification;
- often a large block of `printf` lines that format the telemetry.

The phase comments are numbered 0, 0.5, 4 and 5.

**Proposal.** A small private helper: `runStage(stage, percent, message, work)` handles timing, progress and the failure label. Move the telemetry printing into `PipelineTelemetry`'s own formatter, which already writes a text report. Name the phases by what they do. The method then reads as: extract, select frames, build the reference, slow movers, tracking, common motion, residual analysis, photometry.

**Issue review (2026-10-24; evaluate before implementation).**
- A small private helper is reasonable if it preserves stage-specific result types and leaves branch decisions visible. Do not introduce an untyped stage framework to shorten the method.
- Preserve the ordering of progress, stage timing and observer delivery, including disabled/empty stages and early returns. PIPELINE.md distinguishes observer exceptions, which are isolated, from progress-listener exceptions, which fail the operation. Keep that distinction when centralizing callbacks and timing.
- Compare scientific results and stage/observer sequences separately from elapsed-time values. Retain the current failure-context, per-worker frame identity and joined cancellation guarantees; extract orchestration without simultaneously changing diagnostic policy.

### JT-08. Use the CPUs on large sensors, then the GPU for faint-mover tiles

**Planned (2026-11-20; profiled again and plan revised 2026-11-22).** Large sensors leave most of a 32-thread machine idle, and memory pressure (worker budgets, garbage collection, paging) costs more time than the computation itself. Fix memory use and CPU parallelism first. Move faint-mover tile preparation to OpenCL only if the CPU work falls short.

#### Rules for every step

- **One baseline.** Measure every change against the same baseline: the saved reference profiles of Klangwolke-2, B1m and Austral Kiwi, data-only export, one session at a time with nothing else running, and a heap that does not page (about 8 GiB on a 15 GB machine). Take the median of three runs. Record engine and stage wall time, garbage-collection pauses, peak heap and page faults. The November 22 figures below include paging and are not this baseline.
- **CPU changes are exact.** Steps 1 and 2 must leave `report-data.json` byte-identical on the reference sessions and keep cancellation behaviour.
- **GPU results need not be bit-identical (maintainer, 2026-11-22).** An OpenCL path may differ from the CPU in floating-point detail, provided it is tested on real scientific data, loses no candidate, and the differences are measured and recorded: candidates gained and lost per session, score differences of matched candidates, and mask differences. The **Auto** mode's parity self-test, which now requires an exact match, then needs a tolerance-based check for those stages.

#### Proposed order of work

1. **Right-size worker budgets and remove overhead (exact).**
   - **Per-stage worker budgets.** Forced aperture photometry now budgets its workers from the per-star measurement arrays and aperture scratch space. The workers share the input frames and star mask. The earlier full-frame estimate left most cores idle on large sensors. Reusing the clipped-sky arrays within each photometry worker remains open.
   - **Cancellation checks.** Source extraction, aperture photometry and Auto-Tune now poll at bounded row or batch intervals in hot loops. The shared star-mask overlap check also polls in batches.
   - **Explicit collection.** Skip the `System.gc` in `WorkerPool.workerCount` when even an empty heap would not allow another worker. One such collection took 31 s on Klangwolke-2.
   - **Smaller exact reuses.** Faint-mover preparation now counts valid pixels once per tile's local-background windows and filters contiguous rows in the same per-pixel order. Pending work includes giving the saturation scan its early exit (see the measurements), and using selection to build the median master. The median reference and star map took 74 s on Klangwolke-2 and Kiwi. (Reusing the strict extraction's background statistics in the frame-quality check is now [JT-09](#jt-09-reuse-the-extraction-background-in-frame-quality); the master stacks' read order is [JT-12](#jt-12-read-stack-rows-contiguously-in-the-master-stacks).)
2. **Parallel CPU preparation inside a faint-mover tile (implemented).** When the heap limits a search to one active tile, the worker pool prepares its exposures independently after the shared masks are built. Each preparation worker has private scratch and fits the available heap budget. Searches that can run multiple tiles use the existing tile parallelism.
3. **OpenCL tile preparation, only if step 2 leaves preparation dominant.** Prototype on B1m: residual assembly, normalisation and the Gaussian pass next to the existing coarse kernel, keeping the frames and reference on the device across tiles when they fit. Reuse the device selection, memory planning and CPU fallback. The Java noise estimates, refinement and diagnostic cutouts also use the residuals, so compare full-plane readback (about 1.03 GiB for a full B1m tile) with returning only the samples and regions the CPU needs. Measure uploads, kernels, readbacks and peak host and device memory against the step 2 CPU result, and the result differences under the GPU rule above. Preserve tile-local normalisation, mask growth, noise estimates and candidate evidence at tile boundaries.
4. **Later, each measured separately.**
   - OpenCL faint-streak smoothing, once the memory work is measured. Smoothing and convolution were 84–90% of the faint-streak samples, with 61–76 s of garbage collection inside the stage.
   - An earlier photometry readiness verdict for sessions like Kiwi, which spent 308 s in photometry and then returned `NOT_READY` after the shape-linearity check rejected 97 of 98 frames. It must reproduce the full check's verdict, frame diagnostics and flags.
   - **Not proposed.** GPU ports of aperture photometry (its cost is the worker budget and the cancellation checks; a sky median per star fits a GPU poorly), source extraction (branchy component labelling) and Auto-Tune (its next gains are the cancellation checks and a spatial index for its all-pairs recurrence test).

#### Measurements

**November 20**, shipped default profile, one session at a time, 32-thread machine with a laptop RTX 5060, Java Flight Recorder:

| Session | Total | Largest stages |
|---|---|---|
| Klangwolke-2 (61 MP, 28 kept frames) | 240 s | photometry 103 s, faint-mover search 44 s, faint-streak search 39 s, extraction 22 s, median master 13 s |
| Austral Kiwi (26 MP, 98 kept frames) | 573 s | faint-mover search 273 s, photometry 164 s, faint-streak search 66 s |
| B1m (8 MP) | 32 s | faint-mover search 13 s |
| Klangwolke-2 with Auto-Tune medium | 567 s | Auto-Tune about 210 s; the later stages slower (photometry 192 s) with the heap fuller |

Large sensors used 1.5–3 of 32 cores in every stage, while B1m used 11–23 in the same stages.

**November 22**, JTransient 1.1.2 with the saved reference profiles (larger search domains than the default; B1m has a 583 px motion margin), data-only export, faint-mover search, faint-streak search and variable-star photometry on. The heap cap was 10 GiB for Klangwolke-2 and B1m and 11 GiB for Kiwi. OpenCL completed all 247, 32 and 104 faint-mover tiles with no CPU fallback. These runs paged: garbage-collection pauses totalled 102, 21 and 344 s, about 265 s of them inside Kiwi's faint-mover stage. Klangwolke-2 grew from 240 s to 931 s partly from the profile and partly from paging.

| Stage (s) | Klangwolke-2 (28 frames) | B1m (98 frames) | Austral Kiwi (98 frames) |
|---|---:|---:|---:|
| Engine total | 931.0 | 466.8 | 1,778.8 |
| Faint movers | 135.0 | 434.2 | 1,035.2 |
| Photometry | 404.7 | 5.8 | 308.4 |
| Faint streaks | 178.5 | 17.6 | 169.1 |
| Source extraction | 114.5 | 2.0 | 88.9 |
| Median reference and star map | 74.1 | 1.2 | 74.6 |
| Other engine work | 24.2 | 5.9 | 102.6 |

- **Faint-mover preparation** was 86–94% of the summed per-tile preparation, coarse and refinement timers; workers overlap, so these sums measure accumulated work. In Klangwolke-2 and Kiwi about 80% of the faint-mover samples were the pixel read and median subtraction in `FaintMoverSearch.readResiduals`; in B1m, `normalise` and `filter` took about 76%.
- **Photometry.** Klangwolke-2 spent 284 s measuring apertures. The clipped-sky calculation allocates two working arrays on each call that reaches clipping.
- **Saturation scan.** `PhotometryStarSelector.pileUpLevel` needs only the maximum and whether five pixels fall within its tolerance, so keeping the five brightest values, ties included, gives the same decision, and a frame can stop once the maximum reaches 65535 and the fifth value 65469. A scratch version matched the production method on all 259 raw frames of the three fields. The median call fell from 21.6–22.5 ms to 0.009–0.046 ms on Klangwolke-2, 3.1–3.4 to 2.2–2.4 ms on B1m and 10.0–12.1 to 7.0–8.7 ms on Kiwi. That is about a second per session at most: worth doing, not a priority.

## Removed from the previous plan (2026-10-23)

- **JA-09, typed progress events.** Not needed. The stage observer that SpacePixels uses is done, and nothing needs the rest.
- **The target package layout, the class-separation analysis and the migration table.** The package layout is described in DEVELOPER.md; nothing schedules a migration.
- **The completed and closed records in `docs/archive`.** Removed; git history keeps them. The binding "declined" decisions are kept in [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md#declined).
