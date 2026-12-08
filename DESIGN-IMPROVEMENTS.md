# Design improvements

This file lists design, refactoring and code-quality work for JTransient: changes to how the engine's code is organised, not to what it detects. Detection, tuning and photometry algorithm proposals are in [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md). The current design is in [DEVELOPER.md](DEVELOPER.md), [PIPELINE.md](PIPELINE.md) and [ALGORITHM.md](ALGORITHM.md).

Every item is a proposal until the maintainer decides on it. When an item is completed or closed, remove it from this file; describe implemented behaviour in the reference documents, and use git history for the proposal and its reviews. A refactoring must leave the results byte-identical on the reference datasets (see [DEVELOPER.md](DEVELOPER.md#real-data-checks)).

**How to use issue reviews.** Before implementing an item, evaluate its review comments against the current code, tests and documented API. Record which comments are accepted, adjusted or rejected, why, and the relevant verification with the change. Reviews are input, not authorization to implement a proposal or automatic proof of a current bug. Scientific parity alone does not establish parity of input acceptance, diagnostics, cancellation or public API behaviour.

## Pending work

Consolidated from the 2026-10-23 architecture review, the 2026-11-20/22 performance profiling, and the 2026-12-05 end-to-end and OpenCL reviews (rechecked against `HEAD`, 2026-12-08; rejected sub-proposals removed). Core architecture — the stage classes in `core`, small model types, `WorkerPool`, `CancellationScope`, `PipelineStageObserver`, `InputRules`/`FrameCoverage`/`DataArea`, and point-path CPU/GPU parity — is in good shape and stays as designed.

| ID | Change | Priority | Size |
|---|---|---|---|
| [JT-01](#jt-01-remove-dead-code-and-compatibility-aliases) | Remove dead code (`DetectedObject.isNoise`) and compatibility aliases | High | Small (with SpacePixels callers) |
| [JT-08](#jt-08-performance-cpugpu-efficiency-and-faint-path-overhead) | Performance: CPU/GPU efficiency and faint-path overhead (incl. `JT-17`, `RV-1.7`) | High | Staged, measured per step |
| [JT-02](#jt-02-centralize-shared-validation-and-setting-rules) | Centralize shared validation and setting rules | Medium | Review first |
| [JT-04](#jt-04-review-logging-across-the-three-repositories) | Review logging across SpacePixels, JTransient and JPlateSolve | Medium | Review first |
| [JT-05](#jt-05-let-the-pipeline-method-read-as-the-algorithm) | Let the pipeline method (`runPipelineFromContext`) read as the algorithm | Medium | Small |
| [JT-14](#jt-14-harden-the-trailed-gpu-paths-parity-with-the-cpu) | Harden the trailed GPU path's parity with the CPU | Medium | Medium |
| [JT-13](#jt-13-small-correctness-telemetry-and-doc-fixes) | Small correctness, telemetry and doc fixes (incl. `JT-15`, `JT-16`, `RV-1.4`, `RV-1.5`) | Low | Small each |
| [JT-10 / JT-11](#jt-10--jt-11-linker-and-tracking-quadratic-scan-cleanups) | Linker and tracking quadratic-scan cleanups (held until measured in profiles) | Low | Small–Medium, exact |

**Working order.** Verify and land the dead-code/alias cleanup (`JT-01`) or quick wins (`JT-08` single GPU backend selection, `JT-13`, `JT-14`) independently; run the in-depth reviews for `JT-02` and `JT-04` before changing contracts. Keep each change independently reviewable; release-artifact checks continue through the [coordinated publishing procedure](../SpacePixels/PUBLISHING.md#maven-central-publishing).

### JT-01. Remove dead code and compatibility aliases

**Problem (verified 2026-12-08).**
- `PipelineResult.slowMoverStackData` (and `SlowMoverAnalysis.slowMoverStackData`) duplicates `maximumStackData`; `slowMoverMedianVetoMask` (and `SlowMoverAnalysis.medianVetoMask`) duplicates `SlowMoverAnalysis.medianMask`; `slowMoverCandidates` duplicates `SlowMoverAnalysis.candidates` (used across `JTransientEngine`, `PipelineResult`, `VariableStarAnalyzer.Input`, and SpacePixels reporting/overlays).
- `SlowMoverSummaryTelemetry.toLegacyTelemetry(candidates)` (`core/SlowMoverSummaryTelemetry.java:130-168`) has an unused parameter and only one call site (`engine/JTransientEngine.java:1896`).
- `TrackerTelemetry.FrameStarMapStat.frameIndex` (`telemetry/TrackerTelemetry.java:47`) stores a retained-list position that `ExtractedFramesContext.labelTrackerFrames` later relabels (`originalFrame`). Note: `SpacePixels/report/PipelineDiagnosticsSectionWriter.java:841-851` currently reads `starStat.frameIndex` to index `frameExtractionStats` and must be updated together.
- `DetectedObject.isNoise` (`model/DetectedObject.java:53`) is never set `true` anywhere (`SourceExtractor.java:540, 543` sets `false` in both branches) despite reads in JTransient (`SourceExtractor`, `StarRegistration`, `FrameQualityAnalyzer`) and SpacePixels (6 reads across viewers, `NightEquipment`, and `PlateCorrectionFitter`).

**Proposal.** Keep one name per product, drop the aliases, `isNoise`, and `toLegacyTelemetry`, record original frame identity in `TrackerTelemetry` directly, and update SpacePixels callers in the same change.

**Review constraints:**
- `PipelineResult` and its builder are public and documented in `README.md`/`PIPELINE.md`; update API docs, SpacePixels callers and examples together.
- Preserve optional-product semantics (`slowMoverStackData` is null when slow movers are disabled, whereas `maximumStackData` is a separate product) without introducing image copies.
- Test original frame identity after rejected frames, empty detections and non-contiguous sequence indices when removing `labelTrackerFrames`.

### JT-02. Centralize shared validation and setting rules

**Maintainer decision (2026-11-02).** Keep this proposal and evaluate it in depth. Shared checks should have one implementation, and the same configuration should not undergo the same checks twice without a reason. Today SpacePixels uses `DetectionConfigRules` for profile snapshots and "Review rules…", but still duplicates setting metadata/ranges in `config/*Settings.java`, hardcoded GUI spinner bounds in `DetectionConfigurationPanel`, and ad-hoc profile JSON range checks in `SpacePixelsDetectionProfileIO`.

**Review scope.** Trace checks across JTransient's `DetectionConfigRules`, engine/tuner/extraction entry points, and SpacePixels' setting definitions, spinner ranges, profile loading, "Review rules…", Auto-Tune application and run admission:
1. Inventory each rule, owner, consumers, entry points and call order (numeric ranges, finite checks, paired ordering, types, defaults, sentinels, advisories, alignment policy).
2. Distinguish truly duplicated rules from distinct responsibilities (GUI parsing, profile serialisability, engine operation validation).
3. Propose one authoritative owner per shared rule (engine invariants in JTransient; presentation details like spinner steps/labels in SpacePixels).
4. Trace public API, CLI and GUI entry points so delegating checks never leaves an entry point unprotected; preserve capture before callbacks and workers.
5. Deliver a rule/owner/caller table and minimal concrete change list for agreement before implementing.

**Constraints and verification.** Preserve operation/timing scopes, disabled-stage and sentinel semantics, `NUMERIC_DOMAIN` advisories, caller immutability and configuration snapshots unless explicitly decided. Keep the distinction between operations that accept non-finite unused fields and persisted profiles that require finite values.

### JT-04. Review logging across the three repositories

**Maintainer decision (2026-11-02).** Keep an overall logging review covering SpacePixels, JTransient and JPlateSolve. This is the canonical shared proposal, linked from the other two design plans.

**Review scope.**
- Inventory normal output, optional debug diagnostics, warnings/errors, exception reporting and subprocess output across GUI, CLI and library entry points (`DebugOutput` and 50+ JUL callers in SpacePixels; `DiagnosticContext`/`DiagnosticOptions` in JTransient; `java.util.logging` `FINE` logs and ASTAP process output buffering in JPlateSolve).
- Identify duplicated messages/routing, missing failure context, unexpected console output, inconsistent verbosity, expensive disabled diagnostics, and secret or observing-site leaks. Separate progress notifications from diagnostic logging and user-visible errors.
- Review concurrent independent library calls, nested scopes and worker propagation; library code must never reconfigure the host's global logging handlers.
- Deliver an output-path/owner table and ranked minimal improvements before changing behaviour.

**Constraints and verification.** Keep quiet library defaults, per-operation enable/disable and routing policies, credential/session redaction and borrowed-resource ownership. Existing coverage includes `EngineDiagnosticsTest`, `AutoTunerOptionsTest`, SpacePixels' `DebugOutputTest` and JPlateSolve's diagnostic-redaction tests.

### JT-05. Let the pipeline method read as the algorithm

**Problem (rechecked 2026-12-08).** After SM-F14 extracted `runPipelineFromContext` (`engine/JTransientEngine.java:1788-2200`, 413 lines behind a 15-line `runPipelineInternal`), it still repeats the same boilerplate for every stage (diagnostic banner, `OperationContext.notify`, `OperationContext.compute`, `telemetry.recordStage`, `notifyObserver`, inline telemetry `printf` blocks) with legacy phase numbers (`PHASE 0`, `0.5`, `0.75`, `4`, `4.8`, `5`).

**Proposal.** Introduce a small typed private helper `runStage(stage, percent, message, work)` handling timing, progress and failure labelling, move inline telemetry printing into `PipelineTelemetry`'s formatter, and name phases by what they do.

**Review constraints:** keep stage-specific result types and visible branch decisions (no untyped stage framework); preserve ordering of progress, stage timing and observer delivery including disabled/empty stages and early returns; preserve the `PIPELINE.md` distinction between isolated observer exceptions and operation-failing progress-listener exceptions; keep failure-context, per-worker frame identity and joined cancellation guarantees.

<a id="jt-17-faint-path-performance-notes"></a>
### JT-08. Performance: CPU/GPU efficiency and faint-path overhead

**Consolidated plan (2026-11-20/22 profiling + 2026-12-05 review + `RV-1.7`; rechecked 2026-12-08).**

**Already done:** per-stage photometry worker budgets; bounded-interval cancellation polling in extraction, photometry, Auto-Tune and star-mask overlap; single-pass valid-pixel counting and contiguous row filtering in faint-mover preparation; parallel CPU preparation inside a faint-mover tile; skipping useless GC before worker sizing, selection-based median master stack, and reusing extraction background in frame quality (`350b7a3`); bounded live memory and `FrameLoader` streaming (`SM-F14`, `f78d6db`).

#### Rules for every step

- **One baseline:** measure against the saved reference profiles of the wide-field reference, deep reference and large-sensor session (data-only export, one session at a time, non-paging heap, median of three runs), recording engine/stage wall time, GC pauses, peak heap and page faults.
- **CPU changes are exact:** byte-identical `report-data.json` on the reference sessions and unchanged cancellation behaviour.
- **GPU tolerance rule (maintainer, 2026-11-22):** an OpenCL path may differ from CPU in floating-point detail only if tested on real scientific data, losing no candidate, with matched score/mask/candidate differences recorded and a tolerance-based check for those stages.

#### Remaining work (ordered by value)

1. **Select and self-test the GPU backend once in `faintMoverMode = both` (accepted from `JT-17`, exact, small).** `JTransientEngine.runPipelineFromContext` (`:2092-2126`) currently calls `searchFaintMovers` twice (Point, then Trail), invoking `CoarseBackendFactory.select` (`:1366`) and closing the backend twice per run. Share the selected backend across both passes.
2. **Copy diagnostics outside the `EvidencePool` lock (from `RV-1.7`, small).** `FaintMoverSearch.EvidencePool.capture` (`core/FaintMoverSearch.java:731-738`) is `synchronized` and runs `diagnostics(plan, peak, tile)` (up to ~33 MB per peak) while holding the lock, even for peaks immediately evicted from a full 64 MiB pool. Check rank/budget under lock, copy outside it, then insert/evict under lock.
3. **Small exact CPU cleanups (measure before regression):**
   - *Reuse clipped-sky scratch arrays in `ApertureMeasurer.clippedMedianAndSigma`* (`photometry/ApertureMeasurer.java:560-600`): add a package-private 4-arg overload accepting reusable `work` and `scratch` arrays (allocated once beside `skyBuffer` in `measureFrame`, `measureBlankSky`, `measureShapeAndOffset`, already covered by `measurementScratchBytes`) to avoid `Arrays.copyOf` + `new double[count]` per call; measure photometry time and GC pauses on the wide-field reference first.
   - *Early exit in `PhotometryStarSelector.pileUpLevel`* (`photometry/PhotometryStarSelector.java:214-232`): track the top 5 pixel values (with ties) and stop once max reaches 65535 and fifth reaches 65469 instead of allocating `int[65536]` and scanning every pixel (~1 s/session max; low priority).
4. **Larger GPU / pipeline speedups (measure before acting):**
   - *Overlap `TrailedMoverSearch` GPU coarse pass with CPU refinement* (`core/TrailedMoverSearch.java:64-102`, from `JT-17`): currently blocks on readback then refines on CPU while GPU idles; worthwhile only if profiles show both `coarseMs` and `refineMs` are large shares of trailed wall time.
   - *OpenCL faint-mover tile preparation* (only if parallel CPU tile prep still leaves preparation dominant): prototype residual assembly, normalisation and Gaussian pass on device vs host readback cost under the GPU rule above.
   - *OpenCL faint-streak smoothing:* smoothing/convolution accounted for 84–90% of faint-streak samples (`core/FaintStreakSearch.java:307-367`).
   - *Earlier photometry readiness verdict:* avoid measuring all frames (`photometry/VariableStarAnalyzer.java:280-281`) before Check B rejects nearly every frame (e.g. 308 s spent on the large-sensor session before returning `NOT_READY`), while reproducing exact verdicts, diagnostics and flags.

*(Reviewed and not pursued: non-blocking `OpenClMemoryPlan.writePlanes` — intentionally reuses one staging buffer to cap host RAM; GPU ports of aperture photometry, source extraction and Auto-Tune; trivial micro-optimisations in `OpenClCoarseSearch` scalar arrays, `FrameTransparency.reference` and `FaintMoverSearch.grow`.)*

### JT-14. Harden the trailed GPU path's parity with the CPU

**Accepted items from the 2026-12-05 OpenCL review (rechecked 2026-12-08):**

- **Share host-computed integer shift tables.** `TrailedCoarseSearch.java:126-127` computes `Math.round(vx * minutes[k] / bin)` while `OpenClTrailedSearch.java:293-299` computes `dt = minutes[k] / bin` then `Math.round(v * dt)`. Currently exact only because `COARSE_BIN = 2` is a power of two; precompute the trailed integer shift table once on the host and share it between CPU and GPU as the point path already does (`FaintMoverSearch.java:548-557`).
- **Include `trailed_search.cl` in the benchmark/self-test cache key.** `OpenClContextManager.java:60-61` and `GpuBenchmarkCache.java:43` hash only `coarse_search.cl`, so edits to `trailed_search.cl` do not invalidate cached GPU selection outcomes.
- **Cover the trailed kernel in `GpuSelfTest`.** `GpuSelfTest.java:46-138` currently tests only the point kernel (`OpenClCoarseSearch`). Add a trailed-kernel parity check while keeping the point kernel's bit-exact self-test strict (skip changing single-precision `sqrt((float) cnt)` in `trailed_search.cl`, whose 1-ulp difference is harmless).
- **Clear stale `motion` index on readback.** `OpenClTrailedSearch.java:526-529` resets `tile.best()[p]` to `-Infinity` where `cube.centres()[i] == 0` without resetting `tile.motion()[p]`; clear both to match the CPU contract.

<a id="jt-15-enforce-the-time-limit-in-the-point-paths-refinement"></a>
<a id="jt-16-align-fallback-telemetry-with-pipelinemds-provenance-wording"></a>
### JT-13. Small correctness, telemetry and doc fixes

**Consolidated small items (2026-12-05 review + `JT-15`, `JT-16`, `RV-1.4`, `RV-1.5`; line numbers verified 2026-12-08):**

- **Timestamp sentinel `!= -1` instead of `> 0` / `<= 0`.** `InputRules` and `PIPELINE.md` define `-1` as missing and `0` as a valid time, but four sites test `> 0` / `<= 0`: `core/CameraFixedRejector.java:230` and `core/FaintMoverSearch.java:814, 3154, 3184`. Fix all four to `!= -1`.
- **Saturating elapsed-time limit in point faint-mover search (from `RV-1.4`).** `core/FaintMoverSearch.java:1652, 1721` computes `plan.startedNanos + (long) (plan.timeLimitSeconds * 1e9)` and compares at `:1656, 1738, 1816, 1818, 1875`, overflowing for huge limits (e.g. `Double.MAX_VALUE`). Use saturating `limitNanos` and `System.nanoTime() - startedNanos >= limitNanos`, as `TrailedMoverSearch.java:34-43` already does.
- **Borrowed `sourceFrameIndex` mutation.** `core/CommonMotionRejector.java:103-105` and `core/FaintStreakFragmentGrouper.java:418-420` mutate `sourceFrameIndex` on caller-supplied detections when `-1` (affects direct API callers only). Derive the index locally or document the mutation.
- **Zero-kept-frame guard on secondary entry points.** `engine/JTransientEngine.java:734` (`detectTransientsInternal`) throws a blunt `"masterStackData must be non-empty"` from `MasterReferenceAnalyzer`, and `:578` (`generateMasterStackWithDetailsInternal`) returns `null`, whereas `runPipeline` returns `tooFewFramesResult`. Consider a consistent stage-labelled guard.
- **Document `SessionEvaluator` median convention (do not change code).** `quality/SessionEvaluator.java:202, 209` uses the upper-middle element on even counts, while `FrameQualityAnalyzer` and `RegistrationCheck` average the two middle values. Changing it alters rejection thresholds; document the difference instead.
- **Point-path refinement deadline (`JT-15`, defer / document).** `FaintMoverSearch.java:2189-2212` and `refine(...)` (`:2732-2821`) do not check `deadline`, so one batch of up to 32 tiles finishes refinement after `faintMoverMaxSeconds` (unlike `TrailedMoverSearch.java:226, 240`). Either check once before starting refinement or document in `PIPELINE.md` that the deadline bounds coarse search and tile batches.
- **Fallback telemetry wording (`JT-16`, minor).** `cpuFallbackTiles` (`FaintMoverSearch.java:618, 1728`; `TrailedMoverSearch.java:277, 286`) counts fallback *events* (including `beginRun`/`open` failure with 0 tiles searched), and `FaintMoverSearch.java:1780-1786` overwrites `coarseReason` on any fallback. Either preserve both reasons or align `PIPELINE.md` wording.
- **Orphaned `notifyObserver` Javadoc (from `RV-1.5`).** Move the orphaned Javadoc comment at `engine/JTransientEngine.java:1256` (currently sitting above `searchFaintStreaks`) back onto `notifyObserver` at `:1510`.

<a id="jt-10-bound-the-baseline-pair-search-in-the-point-linkers"></a>
<a id="jt-11-cut-the-quadratic-rescans-in-the-late-tracking-stages"></a>
### JT-10 / JT-11. Linker and tracking quadratic-scan cleanups

**Held / low ROI (2026-12-05 review; revisit only if dense-field linking appears in real profiles):**

- **Baseline `p2` pair scan (`JT-10`).** `TimedPointLinker.java:87-90` and `GeometricPointLinker.java:61-66` scan all `f2`/`p2` pairs (`O(F² · P²)`) without using `SpatialGrid`.
  - *Constraints if implemented:* only pre-filter `GeometricPointLinker` (by `maxJumpPixels`) and `TimedPointLinker` **strictly when `strictExposureKinematics && p1.exposureDuration > 0`** (`TimedPointLinker.java:106` intentionally bypasses `maxJumpPixels` otherwise, so using it as a coarse pre-filter would silently drop fast movers); account for `TrackerTelemetry` baseline rejection counters (`countBaselineJitter`/`Jump`/`Size`), which currently count every rejected pair; note that large multi-frame `maxAllowedJump` can fall back to `SpatialGrid`'s linear scan.
- **Late tracking rescans (`JT-11`).** `ResidualTransientAnalyzer.clusterNodesByProximity` (`:456-469`) and `growLocalRescueCandidate` (`:298-327`) scan all residual nodes (`O(n²)`), and `GeometricPointLinker.isTrackAlreadyFound` (`:199-214`) calls `List.contains` per point (`O(T · P²)`). Both populations are normally small (milliseconds). *(Rejected from original proposal: a spatial grid for `StreakLinker` is invalid because fast streaks have no spatial distance bound — grouping by frame index is the only exact speedup if ever needed. `FaintStreakFragmentGrouper.bestNewLine` is deliberately unchanged per `ALGORITHM.md`.)*

## Historical notes

- **Removed on 2026-10-23:** `JA-09` (typed progress events, unneeded), target package layout / migration table, and `docs/archive` completed records (git history keeps them; binding declined decisions stay in [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md#declined)).
