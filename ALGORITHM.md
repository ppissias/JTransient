# JTransient Algorithms

This is the current algorithm reference for detection, slow movers, variable-star photometry and the auto-tuner. [PIPELINE.md](PIPELINE.md) owns API signatures/result contracts, [CONFIG.md](CONFIG.md) owns `DetectionConfig` fields/defaults, and [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md) owns algorithm proposals and decisions; [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md) owns structural work.

Historical evidence and delivery history are available separately in the [research archive](docs/research/slow-movers/README.md). This reference describes the implemented algorithms, their contracts and limitations.

| Topic | Sections |
|---|---|
| Inputs, registration, extraction and reference images | [Input assumptions](#input-assumptions), [pipeline flow](#high-level-flow), [coverage](#1-border-drift-diagnostics), [extraction](#3-single-frame-extraction-internals), [quality](#5-session-level-frame-rejection), [master stars](#7-master-star-extraction) |
| Slow-mover candidates | [Maximum-stack method, geometry and frame evidence](#slow-movers) |
| Tracks, instrumental patterns and residuals | [Veto/streaks/camera-fixed sources](#9-stationary-star-veto-filtering-and-streak-linking), [timed linking](#10-time-based-point-linking), [geometric linking](#11-geometric-point-linking), [anomalies](#13-faint-fragments-and-anomaly-rescue), [common motion](#14-common-motion-filtering), [residual analysis](#15-residual-transient-analysis) |
| Variable stars | [Photometry](#variable-star-photometry), [readiness](#photometry-8), [ensemble](#photometry-9), [scores and gates](#photometry-11), [limitations](#photometry-14) |
| Auto-Tune | [Calibrated tuner](#calibrated-auto-tuning) |

<!-- root-toc:start -->
## Contents

<details>
<summary>Show sections</summary>

- [Input Assumptions](#input-assumptions)
- [High-Level Flow](#high-level-flow)
- [1. Border Drift Diagnostics](#1-border-drift-diagnostics)
- [2. Parallel Extraction And Quality Measurement](#2-parallel-extraction-and-quality-measurement)
- [3. Single-Frame Extraction Internals](#3-single-frame-extraction-internals)
  - [3.1 Background estimation](#31-background-estimation)
  - [3.2 Hysteresis blob detection](#32-hysteresis-blob-detection)
  - [3.3 Shape analysis](#33-shape-analysis)
  - [3.4 Per-object filtering](#34-per-object-filtering)
- [4. Frame Quality Analysis](#4-frame-quality-analysis)
  - [Star width](#star-width)
- [5. Session-Level Frame Rejection](#5-session-level-frame-rejection)
- [6. Median Master Stack](#6-median-master-stack)
- [7. Master-Star Extraction](#7-master-star-extraction)
- [8. Optional Slow-Mover Analysis](#8-optional-slow-mover-analysis)
  - [Purpose and inputs](#purpose-and-inputs)
  - [Two stacks with different roles](#two-stacks-with-different-roles)
  - [Extraction and data areas](#extraction-and-data-areas)
  - [Geometry and motion estimates](#geometry-and-motion-estimates)
  - [Candidate gates](#candidate-gates)
  - [Frame evidence](#frame-evidence)
  - [Temporal review and track correspondence](#temporal-review-and-track-correspondence)
  - [Settings and interpretation](#settings-and-interpretation)
  - [Limitations of maximum-stack candidates](#maximum-stack-limits)
  - [Outputs and ownership](#outputs-and-ownership)
- [9. Stationary-Star Veto Filtering And Streak Linking](#9-stationary-star-veto-filtering-and-streak-linking)
  - [9.1 Streak separation](#91-streak-separation)
  - [9.2 Stationary-star veto mask](#92-stationary-star-veto-mask)
  - [9.3 Fast streak linking](#93-fast-streak-linking)
  - [9.4 Camera-fixed sources](#94-camera-fixed-sources)
- [10. Time-Based Point Linking](#10-time-based-point-linking)
- [11. Geometric Point Linking](#11-geometric-point-linking)
- [12. Anti-Hijack Pruning And Rhythm Validation](#12-anti-hijack-pruning-and-rhythm-validation)
  - [12.1 Anti-hijack pruning](#121-anti-hijack-pruning)
  - [12.2 Rhythm validation](#122-rhythm-validation)
- [13. Faint Fragments And Anomaly Rescue](#13-faint-fragments-and-anomaly-rescue)
  - [13.1 Peak-sigma rescue](#131-peak-sigma-rescue)
  - [13.2 Integrated-sigma rescue](#132-integrated-sigma-rescue)
  - [13.3 Final streak consolidation](#133-final-streak-consolidation)
  - [13.4 Anomalies on a streak's path](#134-anomalies-on-a-streaks-path)
  - [13.5 Faint-streak search](#135-faint-streak-search)
- [14. Common-Motion Filtering](#14-common-motion-filtering)
- [15. Residual Transient Analysis](#15-residual-transient-analysis)
- [16. Variable-Star Photometry](#16-variable-star-photometry)
  - [Photometry in plain English](#photometry-in-plain-english)
  - [16.1 Design Principles](#161-design-principles)
  - [16.2 Position In The Pipeline](#162-position-in-the-pipeline)
  - [16.3 Stage Overview](#163-stage-overview)
  - [16.4 Session FWHM And Saturation Level](#164-session-fwhm-and-saturation-level)
  - [16.5 Star Selection](#165-star-selection)
  - [16.6 Forced Aperture Photometry](#166-forced-aperture-photometry)
  - [16.7 Crossing Flags](#167-crossing-flags)
  - [16.8 Readiness Checks](#168-readiness-checks)
  - [16.9 Star Exclusion And The Ensemble Solve](#169-star-exclusion-and-the-ensemble-solve)
  - [16.10 Verdict](#1610-verdict)
  - [16.11 Variability Scoring](#1611-variability-scoring)
  - [16.12 Outputs](#1612-outputs)
  - [16.13 Fixed Constants](#1613-fixed-constants)
  - [16.14 Limitations](#1614-limitations)
- [17. Output Assembly](#17-output-assembly)
- [18. Runtime Diagnostics](#18-runtime-diagnostics)
- [19. Auto-Tuning](#19-auto-tuning)
  - [19.1 Calibrated tuning](#191-calibrated-tuning)
  - [19.2 Limits and intended use](#192-limits-and-intended-use)
- [20. Design Decisions And Future Work](#20-design-decisions-and-future-work)
- [21. Experimental Faint-Mover Search](#21-experimental-faint-mover-search)
- [22. Path Search](#22-path-search)
- [23. Star Registration](#23-star-registration)
- [24. Fixed-Camera Sequence Analysis](#24-fixed-camera-sequence-analysis)

</details>
<!-- root-toc:end -->

## Input Assumptions

The pipeline expects an ordered set of aligned images, and it uses timestamps when available to link motion more accurately.

The implementation expects:

- all frames to share the same dimensions
- aligned or registered monochrome frames
- pixel data as signed `short[][]`
- `sequenceIndex` to represent chronological order
- timestamps in milliseconds when time-based linking should be enabled

`runPipeline(...)` sorts frames by `sequenceIndex` before the main extraction work. If timestamps are missing, the engine still runs, but point-like mover discovery must rely on geometric linking. When timestamps are available, the time-based linker runs first and the geometric linker becomes an optional secondary pass controlled by `enableGeometricTrackLinking`.

## High-Level Flow

The pipeline measures image health, builds reference stacks, removes stationary structure, links moving detections, rescues strong leftovers, and packages the results.

The full run is organized into these major phases:

1. border drift diagnostics
2. parallel extraction and frame-quality measurement
3. session-level frame rejection; with fewer than three retained frames the run stops here
4. median master-stack generation
5. master-star extraction
6. maximum-stack generation and optional slow-mover candidate analysis
7. optional faint-streak search: a second, streak-only extraction of the kept frames smoothed to the star size
8. stationary-star veto filtering, streak linking and camera-fixed point filtering
9. time-based point linking
10. optional geometric point linking
11. same-frame faint-streak fragment assembly
12. anomaly rescue, streak consolidation, and joining anomalies on streak paths to their streaks; then the faint-streak search's streaks join, with normal priority
13. common-motion filtering of unclassified observations
14. optional residual analysis: local rescue, then activity clustering
15. optional experimental faint-mover search ([section 21](#faint-mover-search))
16. optional stationary-star photometry and variable-star scoring
17. output assembly and maximum-stack export

## 1. Border Drift Diagnostics

This stage measures where registration created empty borders so later detection can avoid treating edge artifacts as real objects.

Before extracting sources, `JTransientEngine` delegates border-padding measurement to `FrameDriftAnalyzer.analyze(...)`.

For each frame, `FrameDriftAnalyzer` measures how deep the alignment padding reaches from each edge:

1. It considers a pixel to be valid if its value is above a low threshold (`DRIFT_VALID_PIXEL_THRESHOLD`).
2. **Usability check.** A frame where less than half of the pixels are valid is blank or a failed registration. It is left out of the drift trajectory and of the data areas, and its sequence index is reported in `failedRegistrationFrames` (telemetry: `driftExcludedFrames`). The engine later rejects such frames at the session quality stage, even if they keep enough stars to pass the session statistics.
3. **Edge depths.** On every row of the central half of the frame height it counts the padded pixels from the left and from the right edge; on every column of the central half of the width, from the top and from the bottom. Fully padded rows and columns are skipped. Using only the central band keeps the padding of the neighbouring edges out of each measurement at the corners.
4. **Translation.** The median depth of each edge is its depth at the middle of the edge, so frames that registration also rotated (wedge-shaped padding) still give the right shift, and a few stray valid pixels in the padding do not change it:
   - `dx = median(left depth) - median(right depth)`
   - `dy = median(top depth) - median(bottom depth)`
5. **Padding extent.** The deepest padding within the central bands is the frame's padding extent.

The vectors of the usable frames are exported as `PipelineResult.driftPoints` (each point's `value` is the frame's sequence index).

The analyzer also records each usable frame's coverage (`FrameCoverage`): the first and last data pixel of every row and column, where data start at the first 3 pixels above the fill level (8 ADU). A few stray pixels inside the fill therefore don't end it, and cold pixels inside the image don't punch holes into it. From these the engine builds two areas (`DataArea`), each the intersection of the frames' coverages kept 3 px away from the fill and the image edge:

- the **quality area**, over every usable frame. A frame that alone shrinks it by 5 % of the frame or more is left out and rejected ("Shifted away from the other frames"), one at a time and at most a tenth of the frames. The sky and the quality metrics are measured here.
- the **data area**, over the frames kept by quality control (section 5). Detection, slow movers and photometry keep to it, and it is exported as `PipelineResult.dataArea` with the frames that limit it most (`PipelineTelemetry.dataAreaLimitingFrames`).

<a id="excluded-areas"></a>
**Excluded areas.** A caller can leave rectangles out of detection in every frame, such as blurred edges or a bad column (`runPipeline(..., excludedAreas)`). After the drift analysis, so that the registration still sees each frame's own borders, the engine writes registration fill into them in every frame (and in a provided median stack); every stage then treats them as having no data. Both areas above get the rectangles as holes, each grown by the 3 px margin of the fill: objects touching them are dropped, and the sky and noise of the frames and of the median stack are measured without them, as fill counted with the sky raises the threshold. The caller's pixels are restored when the run ends. A track whose detections partly fall inside an area loses those detections and can drop below the points it needs.

From the same coverage, `FrameRegistration.fit` measures how registration moved each usable frame: a shift and a rotation. Registration moves the camera's rectangle of pixels and the fill marks where it no longer reaches, so the first and last data pixel of each row and column (away from the corners) lie on the rectangle's sides. A least-squares fit of the turned rectangle to these points, with points more than 2 px off dropped, gives `tx`, `ty` and `theta` (DriftAnalysisResult.frameRegistrations). Sides without fill leave their shift at 0 (the frame moved less than a pixel that way); a frame without fill keeps the camera's position; a fit worse than 2 px rms marks the frame as not usable. A frame turned by 180 degrees (a meridian flip) leaves the same fill as one that is not turned, so its camera positions come out mirrored and it only matches frames of its own pier side.

The engine never changes the caller's configuration.

## 2. Parallel Extraction And Quality Measurement

Each retained input frame is scanned for objects and scored for quality at the same time.

The engine then processes frames in parallel. Each frame goes through two independent calculations:

- `SourceExtractor.extractSources(...)`
- `FrameQualityAnalyzer.evaluateFrame(...)`

The source-extraction result is annotated with sequence metadata afterward:

- `sourceFrameIndex`
- `sourceFilename`
- `timestamp`
- `exposureDuration`

At the same time, `PipelineTelemetry.frameExtractionStats` records:

- extracted object count
- background median
- background sigma
- seed threshold
- grow threshold

## 3. Single-Frame Extraction Internals

This stage turns bright connected pixels in one image into measured objects with positions, brightness, size, and shape.

`SourceExtractor` is the detector at the heart of the pipeline.

### 3.1 Background estimation

`calculateBackgroundSigmaClipped(...)` builds a 16-bit histogram from the shifted pixel values (`pixel + 32768`) inside the quality area, so registration fill doesn't widen it, and iteratively estimates the background:

1. compute the median within the current histogram bounds
2. compute sigma around that median
3. clamp the histogram bounds to `median +/- bgClippingFactor * sigma`
4. repeat for `bgClippingIterations`

The extraction thresholds are then:

- `seedThreshold = bg.median + bg.sigma * sigmaMultiplier`
- `growThreshold = bg.median + bg.sigma * growSigmaMultiplier`

### 3.2 Hysteresis blob detection

The image is scanned pixel-by-pixel. When an unvisited pixel rises above the seed threshold:

1. it becomes a new blob seed
2. a breadth-first search grows the region in 8 directions
3. neighboring pixels are absorbed while they stay above the grow threshold

The seed threshold is strict. The grow threshold is lower, which lets the blob keep faint edges once a convincing core has been found.

### 3.3 Shape analysis

Blobs that meet the `minPixels` requirement go through `analyzeShape(...)`.

The extractor computes:

- intensity-weighted centroid
- background-subtracted total flux
- `peakSigma`
- `integratedSigma` (both assume uncorrelated pixel noise; registration resamples the frames, so neighbouring pixels share noise and these significances are optimistic)
- elongation from second moments
- dominant angle
- approximate `fwhm`, computed as `2.355 * sqrt(λ1 + λ2)` from the second moments: for a round star that is √2 times the Gaussian FWHM, and the footprint is also cut at the grow threshold. Session rejection (`minFwhmEnvelope`, `fwhmSigmaDeviation`) and `maxFwhmRatio` are tuned in this unit. Photometry (`ApertureMeasurer`) and the SpacePixels Night & Equipment section measure star size separately, as a true FWHM.

This is the first stage where object shape is measured. At this point, shape is primarily used to classify detections into streak-like versus point-like objects.

An object is marked as a streak only when:

- `elongation > streakMinElongation`
- blob size `>= streakMinPixels`

Otherwise it stays alive as a point-like detection.

### 3.4 Per-object filtering

The extractor keeps an object only inside a search area: every pixel of a point source, and the centroid of a streak (a trail may continue where only this frame has data). The frame pass searches the whole frame less 3 px; after quality control the objects of the kept frames are filtered by the data area, because outside it some kept frame has no data and the median stack and star mask are wrong there.

## 4. Frame Quality Analysis

This stage asks whether each frame looks sharp, stable, and well exposed enough to trust.

`FrameQualityAnalyzer.evaluateFrame(...)` runs a stricter extraction pass using:

- `qualitySigmaMultiplier`
- `qualityGrowSigmaMultiplier`
- `qualityMinDetectionPixels`

It computes:

- `backgroundMedian`
- `backgroundNoise`
- `starCount`
- `medianEccentricity`
- `brightStarMedianEccentricity`
- `medianFWHM`

Important detail:

- eccentricity uses all non-streak detections
- bright-star eccentricity uses only non-streak detections whose `peakSigma` clears the configured bright-star cutoff
- FWHM uses only non-streak detections whose elongation is below `qualityMaxElongationForFwhm`
- the bright-star metric is reported as unavailable if too few bright stars qualify

These are frame-quality filters, not object-track filters. Shape is used here only to decide whether an entire frame is trustworthy enough to keep.

The sky is measured, and stars are counted and measured, only inside the quality area, so frames with a wider registration border are compared on the same sky as the others.

If the analyzer cannot compute a meaningful median, it falls back to `errorFallbackValue`.

### Star width

The faint-streak and faint-mover searches and the registration check need the stars' width as a Gaussian FWHM. `medianFWHM` is not one: it comes from second moments, which include the stars' wings, and it is cut at the grow threshold. `StarWidth` measures the core instead, as the calibrated Auto-Tune does on its sample regions:

- the stars: not streaks, elongation at most 1.3, peak 20 to 150 noise sigmas, no other detection within twice the window, and the window inside the image; the window is twice the star's second-moment FWHM, at least 4 px;
- each star's width: `2 sqrt(n / pi)` for the n pixels of the window at or above half the peak over the sky;
- each frame's width (`starWidthFwhm`, with `starWidthStars`): the mean of the middle half of its stars' widths, from at least 5 stars. The widths come in steps of whole pixel counts, and the middle half moves gradually where a median would jump a step.

Quality control measures every frame on the stars of its own extraction, which uses the tuner's thresholds (5 sigma, 5 px, grow 3), and quality control's sky level. The session's width (`FaintStreakSearch.width`) is `starFwhmPixels` when it is positive, as after Auto-Tune; otherwise the median of the kept frames' widths. Without any measurement it is 2.35 px. It is bounded to 1.18–7.06 px (smoothing sigma 0.5–3 px), and `PipelineTelemetry.starWidth` records it and where it came from.

On 23 reference sessions the width measured on the kept frames was 13 % below to 7 % above an elliptical Gaussian fit to bright isolated stars (median 3 % below), and within 8 % of the tuner's (median the same); the earlier width, the median `medianFWHM` divided by √2, read 8 to 32 % below the fit (median 20 %).

## 5. Session-Level Frame Rejection

This stage compares frames against the rest of the session and removes frames that would harm detection.

Once all frames have been measured, `SessionEvaluator.rejectOutlierFrames(...)` decides which frames remain in the run.

**Frames the caller leaves out.** A frame passed with `ImageFrame.excluded` set (in SpacePixels, a frame the user excluded) is checked and measured like the others, so its measurements can be shown, and is then rejected with the reason "Excluded by the user" (`ImageFrame.EXCLUDED_REASON`) before the rules below. It does not count towards the session's medians and limits, the drift and padding of the [drift analysis](#1-border-drift-diagnostics), or the quality area: quality control judges the other frames exactly as if it were not there. It keeps its sequence index, so the other frames keep their numbers. The indices are in `PipelineTelemetry.userExcludedFrames`, and `FrameQualityStat.excluded` and `FrameQualityResult.Frame.excluded` mark it.

**Depth.** A frame with fewer stars than `minStarCountFraction` (0.6) of the session's median star count is rejected ("Star count too low (clouds, haze or twilight)"). Stars are counted above each frame's own noise over the common quality area, so the count measures how deep the frame reaches. 0.6 keeps frames down to about half a magnitude shallower than the median frame. 0 turns the rule off. The limit is a share of the median, not of the spread:
- In a steady session the spread is small, and a spread-based limit rejected frames that had lost a tenth of a magnitude: 10 of 40 frames of one session.
- In a session with changing seeing the spread is large, and the same limit kept a frame with 28 % of the median stars through a passing cloud.

**Shape.** The engine computes a median and a MAD-derived sigma for:
- median FWHM;
- median eccentricity;
- bright-star median eccentricity, when enough frames provide a valid value.

Frames are rejected when one of them rises too far above its median: `fwhmSigmaDeviation`, `eccentricitySigmaDeviation` and `brightStarEccentricitySigmaDeviation` sigmas. Three absolute floors keep these envelopes from becoming too tight: `minFwhmEnvelope`, `minEccentricityEnvelope` and `minBrightStarEccentricityEnvelope`.

**The sky level is not a rule.** Every frame is measured against its own sky, so an even, brighter sky (twilight, moonlight) does no harm by itself. The depth it costs shows in the star count. Until 1.1.3 a frame whose background median deviated from the session's was rejected. On a slow sky change that cut fell at an arbitrary frame, and on 59 sessions 41 of the 110 frames it rejected were as deep as the kept frames. Uneven light (gradients, light leaks) is not measured by the level either; the uneven-sky flag below measures it.

**Uneven sky (a flag).** `SkyStructure` measures large-scale sky structure that one frame has and the others do not: a glow, a haze halo, a passing gradient or banding. While each frame's quality is measured, its sky is summarised as a map of 64-pixel tile levels inside the quality area (the mean of the middle half of every second pixel's value in each direction, so neither stars nor the rounding of a median to whole ADU move it), less the frame's sky level, together with its pixel noise inside the tiles (the median over the tiles of each tile's robust spread, which a broad glow does not raise). After the rules above, the reference is the median map of the kept frames (all measured frames when fewer than three are kept), and a frame's structure is the 99th percentile of the absolute difference between its map and the reference, less that difference's median, in noise units. A gradient every frame shares cancels out. A frame is flagged as uneven above the larger of 2 noise units and 2.5 times the kept frames' median structure. Nothing is rejected for it: such frames are often fine, and when they are not, detection shows it (SpacePixels then offers the user to exclude them). The values are `FrameQualityStat.skyStructure` and `unevenSky`, `FrameQualityResult.Frame.skyStructure()` and `unevenSky()`, and the limit `skyStructureLimit` in the thresholds. Brightened patches of about half the pixel noise are what the [faint-streak search](#13-faint-fragments-and-anomaly-rescue) breaks into many single-frame streaks, because it measures the smoothed frame against one sky level. On the 29 reference sessions it flags 13 of about 1,400 kept frames: all four frames of a nebula session that produce many false single-frame detections (1, 62, 63 and 64, with 85, 12, 107 and 61), two more frames of that session, and mild sky features in four other sessions whose frames produce few detections.

The limits are recorded in `PipelineTelemetry.qualityThresholds` and `FrameQualityResult.Thresholds`, with the median star count the star limit is a share of.

**Registration check.** The engine does not register frames: they arrive registered, and the [drift analysis](#1-border-drift-diagnostics) only finds how each was moved from its fill. With `enableRegistrationCheck` on (the default), `RegistrationCheck` measures whether the registration follows the stars, after the rules above and from the stars quality control already extracted: in each frame, the bright round stars of the bright-star shape metric whose elongation passes the FWHM gate (at most 3,000, brightest first). The reference is each star's median position over the five kept frames with the smallest stars. Each kept frame is matched to it (within one star width); its offset is the median over its stars, and each of 4 × 4 zones has a residual offset, its median minus the frame's (with at least 5 stars). The unit is the [star width](#star-width) of the faint searches: `starFwhmPixels`, or the kept frames' measured core width.

- **Jump.** A frame whose offset, or one of whose zone residuals, lies more than `qualityMaxRegistrationJumpFwhm` (0.5) from the median of up to three kept frames on each side in time is rejected: its registration failed.
- **Creep.** The largest distance between two times of the offset, and of each zone residual, each smoothed over two frames on each side. A slow change is the session's registration, such as a lens distortion it does not model or frames registered on a moving target, not one frame's; no frame is rejected for it. Above `qualityMaxRegistrationCreepFwhm` (0.3) the whole frame or the zone is flagged, and SpacePixels offers the flagged zones as excluded areas: stars that move leave light past the star masks, which the detection stages take for moving objects.

The result is `PipelineTelemetry.registrationCheck` and `FrameQualityResult.registrationCheck`, the same for detection, standalone quality control, the master stack and the tuner. On a 50 mm wide field whose registration left stars at the right edge creeping about 2 px over the session, three zones at the right and bottom edges are flagged (0.38–0.51 FWHM), and 19 of the session's 30 remaining faint-mover false positives lie in them. Stars are measured only where every frame has data, so with a large drift the zones at the edges of the drift keep fewer stars. The ten other reference sessions measure 0.20 FWHM or less in every zone, and on none of the eleven is a frame rejected (the largest jump of a kept frame is 0.21 FWHM).

**Transparency check.** `TransparencyCheck` measures how much starlight each kept frame lost against the session's clearest frames (clouds, haze, dew), after the rules above and from the objects quality control already extracted. It warns and rejects nothing: the [faint-mover search](#21-experimental-faint-mover-search) allows for clouds, and rejecting the cloudy frames would split and shorten the session. The reference is the kept frame with the most objects; its objects ranked 10 to 210 by flux (the brightest skipped as possibly saturated, at least 20) are the stars. A frame's transparency is the median flux ratio of the stars it has an object within 2 px of, or none when fewer than 10 match, which deep cloud also causes. The clearest frames' transparency is the 90th percentile over the kept frames, and a frame's loss is its magnitude difference from that. Frames losing more than 1 mag (`TransparencyCheck.LOSS_LIMIT_MAGNITUDES`), or matching too few stars, are flagged. The result is `PipelineTelemetry.transparencyCheck`: each kept frame's loss, the flagged frames and the largest loss. As a rejection rule it was worse on cloudy test nights: it rejected exactly the frames more than 1 mag down (24 and 44 frames on two nights), but the frames left still differed by up to 0.9 mag, so 292 and 431 false faint-mover candidates remained (4 and 166 with the search's own correction), the rejected block split one night's session from 293 to 122 minutes, and a track was lost on each night.

Rejected frames are recorded in `PipelineTelemetry.rejectedFrames`. Only the retained frames participate in stacking and tracking.

**Too few frames.** `runPipeline` goes on to the stacks only with at least three retained frames (`JTransientEngine.MIN_KEPT_FRAMES`), the number the tracker needs for a point track. With fewer, the run stops here and returns a completed result marked `PipelineResult.tooFewFrames`: the extraction and quality-control telemetry, the drift points and the data area of the retained frames, with no stacks and no findings. `generateMasterStack` and `detectTransients` do not apply this rule, and the tracker keeps its own: it forms no tracks from fewer than three frame lists.

## 6. Median Master Stack

This stage builds a stable sky reference by taking the median value at every pixel across the good frames.

If the caller did not pass a `providedMasterStack`, the engine builds one from the retained frames with `MasterMapGenerator.createMedianMasterStack(...)`.

For each pixel coordinate:

1. collect the pixel value from every retained frame
2. shift values into a positive integer domain
3. take the lower median, the value a sort would put at index `(numFrames - 1) / 2`, found by selection (quickselect) without sorting
4. shift back to a signed `short`

Each worker reads every frame's row contiguously, 128 columns at a time, so the values of those columns stay in the CPU cache.

This erases many transient or moving features while preserving the stationary sky.

## 7. Master-Star Extraction

In plain English, this stage finds the stationary objects in the median stack so they can be masked out later.

The engine next extracts stationary objects from the median master stack using a stage-local extraction config:

- `growSigmaMultiplier = MasterReferenceAnalyzer.effectiveMasterGrowSigma(config)`: positive `masterGrowSigmaMultiplier` capped to the master seed, otherwise the master seed
- no position limit: master stars are kept up to the image edge, so the star mask also covers stars cut by the frame edge

`MasterReferenceAnalyzer.extractStars` then finds the stars in two passes with the same grow threshold and minimum footprint:

1. on the stack with one sky level for the whole stack, as the frames are searched;
2. on a copy with the smooth sky subtracted (`SkyBackground.flatten`), seeded at 5 sigma (or the master sigma if higher) and grown as the first. An object of this pass is added when it shares no pixel with one of the first pass, so no object is listed twice and the mask covers at least what the first pass covers.

When the stack holds registration fill, both passes measure its sky level and noise inside its data area, as the frames do (`MasterReferenceAnalyzer.skyArea`); a stack without fill is measured over the whole image. Counted with the sky, fill widens the clipping window by about the square root of its share times the sky level, so with more than about a ninth of the stack as fill the clipping never removes it. On a real session whose frames drifted by about a sixth of the frame, the master's noise came out about 240 times the frames' and the star mask was empty. Smaller shares inflated the estimate less and gave a shallower mask.

The local-sky pass finds stationary sources that a global noise estimate can miss in a gradient. The original global pass remains because frame extraction also uses one sky level and can detect emission larger than a local sky box; those persistent extended objects still need masking. Local seeds use at least 5 sigma so that a threshold selected against inflated global noise is not reused unchanged against the smaller local noise. Both passes contribute to the master reference.

The sky map:

1. the stack is cut into boxes of about 512 px; each box's sky is the median of its pixels after clipping the stars (3 sigma, repeated);
2. a 3 x 3 median filter over the boxes removes boxes raised by a bright star or a galaxy of up to about a box across;
3. the sky at each pixel is interpolated between the box centres, continued linearly to the image edge;
4. registration fill is left out, and a box with more than a tenth of fill takes its level from its neighbours, continued linearly.

The stack itself is not changed: the report, slow movers and photometry measure on the original.

The resulting `masterStars` are the stationary reference objects used for veto masking. The caller's live `DetectionConfig` is left unchanged by this stage.

<a id="slow-movers"></a>
## 8. Optional Slow-Mover Analysis

### Purpose and inputs

This branch finds footprints that may belong to sources moving too slowly for normal frame-to-frame linking. It returns candidates, not confirmed motion. Seeing changes, elongated stars, merged neighbors, hot pixels and one-frame artifacts can mimic a suitable maximum-stack footprint.

`JTransientEngine.runPipeline(...)` supplies aligned, quality-filtered frames, their median stack and the session data area. `SlowMoverAnalyzer` also has overloads accepting maximum/median stacks directly, with optional original frames and an optional data area. Both stacks use the same signed-short representation and dimensions. Disabled or unavailable-input paths return `SlowMoverAnalysis.empty()`.

### Two stacks with different roles

- The per-pixel **maximum stack** preserves a source's swept footprint and supplies candidate connected components.
- The **median stack** supplies exact raw-pixel footprints of persistent objects. These form a separate boolean mask.

The stacks are not subtracted. Maximum-minus-median would change the footprint and introduce sensitivity to brightness/seeing differences. The slow-mover median mask is not the dilated stationary-star veto used by ordinary tracking, and does not use the two-pass `MasterReferenceAnalyzer` star list.

`MasterMapGenerator` borrows each source row once while reducing that maximum-stack row. It retains the shifted-positive integer comparison, frame reduction order, row scheduler and cancellation checks, and allocates independent output rows. This source-row caching changes no detection threshold or pixel value.

### Extraction and data areas

`SlowMoverAnalyzer` clones the supplied config and sets its grow threshold to `masterSlowMoverGrowSigmaMultiplier`. It extracts both stacks with `masterSlowMoverSigmaMultiplier` and `masterSlowMoverMinPixels`.

When an area is supplied, both stacks measure the sky there. The shared extractor requires every raw pixel of a point-classified component to be inside its search area; a streak-classified component uses its centroid instead, including in this branch. Median-mask objects use the image's normal 3 px search margin so objects crossing the session area's edge still contribute mask pixels. The mask paints their detected raw pixels without dilation. Stack-only calls without an explicit area use the extractor's default image-edge search area; they do not infer the pipeline's kept-frame intersection.

### Geometry and motion estimates

`SourceExtractor` computes intensity-weighted centroid, orientation and moment elongation. It separately projects every connected raw pixel parallel/perpendicular to that orientation. Each extent is the range of pixel-center projections plus one pixel.

```text
majorExtent = max(parallelExtent, perpendicularExtent)
minorExtent = min(parallelExtent, perpendicularExtent)
axisRatio = majorExtent / max(1, minorExtent)
fillFactor = rawPixelCount / (parallelExtent * perpendicularExtent)

estimatedMotionPixels = max(0, majorExtent - minorExtent)
estimatedMotionDiameters = estimatedMotionPixels / minorExtent  # 0 if minorExtent is not positive
```

Geometric `axisRatio` and intensity-weighted moment `elongation` describe different quantities. For an ideal capsule-shaped footprint, axis ratio minus one approximates the displacement in source diameters. These morphology estimates are separate from the descriptive original-frame centroid fit below; neither confirms a source's motion or supplies an angular velocity.

### Candidate gates

The analyzer applies these gates in order:

1. A nonempty raw footprint must meet `masterSlowMoverMinPixels`.
2. Geometric axis ratio must lie between the effective minimum and maximum.
3. Fill factor must meet the minimum.
4. The fraction of candidate raw pixels covered by the exact median mask must lie within both overlap bounds.
5. When frame evidence is available, frame support must meet its minimum and stationary likelihood must not exceed its maximum.

Effective thresholds are clamped by the analyzer and reported in telemetry: axis minimum at least 1, axis maximum at least the minimum, overlap bounds within 0–1 with upper at least lower, nonnegative fill-factor minimum, and percentages within 0–100. Passing a gate is not a physical identification.

### Frame evidence

When original retained frames are available, `SlowMoverFrameEvidence` searches for localized signal inside the candidate's maximum-stack footprint in each usable frame. The aperture radius is half the minor extent, limited to 1.5–4 px. It subtracts a local sky estimate and requires integrated SNR at least 5 for a supported position.

- **Frame support** is `100 * supported / usable` frames. It is available only with at least two usable frames.
- **Stationary likelihood** is the percentage of supported centroids in the largest cluster around one observed position. Its radius follows star jitter, limited by half the minor extent with a 0.75 px floor. It is available only when at least three supported frames span half the retained sequence.

Callers must check availability flags. Unavailable scores do not veto a candidate; numeric zero does not prove absence of signal or stationarity. A persistent star inside the footprint can dominate the position search. These are screening heuristics, not calibrated probabilities. There are no three-bin temporal stacks or motion-confirmation gates.

### Temporal review and track correspondence

`SlowMoverCandidateDiagnostics.motionEvidence` exports a copied immutable list of supported aperture positions: retained-list index, original sequence identity, capture timestamp in milliseconds, X/Y in pixels and aperture SNR. It retains no frames or pixel buffers. `SlowMoverMotionEvidence` fits X and Y independently against capture time with unweighted least squares, using relative minutes to avoid cancellation from large epoch values. It reports the drift components/magnitude, displacement over the **supported** span, two-dimensional RMS residual and signed Pearson coefficient along the footprint's moment axis. The report shows the absolute coefficient. These use the recorded capture timestamps, not an exposure-midpoint astrometric solution; differing exposures, blends, selection bias and centroid uncertainty limit interpretation.

The fit requires at least three ordered supported positions and valid, strictly increasing timestamps throughout the retained sequence. Timestamp zero is valid; missing, repeated or decreasing times have an explicit unavailable reason and never fall back to a per-frame rate disguised as px/min. Constant centroids can have a valid zero-drift fit with undefined correlation. Unavailable numeric fields are finite zeroes guarded by their availability flags. Supported/session spans and their ratio expose limited coverage; drift is not extrapolated over unsupported parts of the session. None of these values changes an acceptance gate, candidate order or configuration.

After tracks exist, `SlowMoverTrackMatcher.match(candidate.object, candidate.diagnostics.motionEvidence, track)` measures a possible correspondence without modifying either finding. Its spatial screen requires a track point within `clamp(0.55 * sqrt(footprintArea/pi) + 2, 3, 10)` pixels of the exact footprint (centroid fallback if absent). This is a display screen, not a duplicate threshold. Original sequence identities pair common supported frames; repeated IDs and conflicting known capture times are excluded and counted. The returned immutable `Match` gives spatial counts/distances, common-frame count and centroid RMS/maximum separation, with explicit availability. It does not match by nearest time or extrapolated position, and an overlap alone cannot establish identity, particularly for crossing, reversed or parallel paths.

### Settings and interpretation

The extraction, morphology, overlap and frame-evidence controls and their engine defaults are listed once in [CONFIG.md](CONFIG.md#2-master-stack-and-slow-mover-extraction). `slowMoverMinFillFactor = 0` disables the fill veto; overlap bounds are fractions, while frame support/stationarity are percentages with availability flags. The maximum-stack sigma is not interchangeable with a per-frame sigma. Auto-Tune does not tune slow-mover extraction thresholds.

<a id="maximum-stack-investigation"></a>
<a id="maximum-stack-limits"></a>

### Limitations of maximum-stack candidates

A maximum stack records the brightest sample at each pixel and discards its time order. An elongated footprint can therefore come from a moving source, a blend, changing seeing, a trail crossing or an artifact. Its geometric displacement estimate is not a measured trajectory. Low signal or merged components can prevent a real source from becoming a candidate before the frame screens run.

The local aperture can follow a neighbouring star inside the footprint. Frame support and stationary clustering are heuristic screens. Copied centroids, correlation and fit RMS provide descriptive review evidence with explicit availability; they are not independent confirmation or calibrated positional uncertainty. Track overlap is a review measurement and never merges or suppresses either finding. Maximum-stack candidates do not receive a temporal-bin or camera-path veto.

For point-like sources too faint in individual frames, the separate [digital-tracking stage](#faint-mover-search) integrates light along trial timed paths. Its search model, masks and score checks differ from this morphology route; neither route guarantees complete recovery.

### Outputs and ownership

`SlowMoverAnalysis` exports the maximum stack, exact `medianMask`, accepted `SlowMoverCandidateResult` values and `SlowMoverSummaryTelemetry`. Each candidate holds its `DetectedObject` and `SlowMoverCandidateDiagnostics`: geometry, mask overlap, estimated motion, measured frame evidence, copied temporal review positions/fit, availability flags and effective thresholds.

Telemetry includes extraction counts, per-gate rejection counters, shape/overlap distributions, frame-evidence availability and accepted-candidate summaries. Shape distributions cover size-qualified maximum objects; accepted motion summaries describe survivors. Do not interpret every telemetry list as the same population.

`PipelineResult.slowMoverAnalysis`, `slowMoverCandidates` and `telemetry.slowMoverTelemetry` expose these products. `slowMoverStackData` and `slowMoverMedianVetoMask` are compatibility aliases for the same maximum-stack/mask arrays. The candidate list is copied and unmodifiable; image/mask arrays are shared.

Slow-mover candidates are separate from point/streak tracks and rescued anomalies. Their footprints can flag nearby variable-star measurements across frames. The camera-fixed point-detection filter does not run on these stack candidates.

## 9. Stationary-Star Veto Filtering And Streak Linking

This stage removes detections that overlap known stationary stars, separates streak-like objects from point-like objects, and links compatible streak detections.

`TrackLinker.findMovingObjects(...)` runs the tracking stages in a fixed order (the `TrackLinker` class description lists them: veto, streak linking, camera-fixed rejection, the timed and geometric point linkers, faint streak fragments, anomaly rescue and the exports). It starts with `TrackLinker.filterTransients(...)`, which runs `TransientVeto` and `StreakLinker`.

That function performs three important tasks before point-track linking begins.

### 9.1 Streak separation

All detections are split into:

- streak-like objects
- point-like objects

This split uses the streak classification assigned earlier during extraction from elongation and blob size. No new shape measurement is performed here.

### 9.2 Stationary-star veto mask

Point detections and streak detections are both filtered against a boolean mask built from `masterStars`.

For every master-star footprint pixel, the tracker paints a disk with radius:

`round(maxStarJitter / 2.0)`, minimum `1`

Then each point-like or streak-like object is checked:

1. count how many footprint pixels touch the mask
2. compute `overlapFraction = overlapCount / rawPixels.size()`
3. purge the object if `overlapFraction > maxMaskOverlapFraction`

The surviving point detections go through the camera-fixed check (section 9.4) and are then the inputs to point-track linking. The surviving streak detections are the inputs to fast streak linking and are also preserved in the merged transient export. The exported `allTransients` list contains the post-veto population carried through tracking after camera-fixed groups are removed, while `unclassifiedTransients` contains only the detections that remain after tracks and anomalies are assigned.

### 9.3 Fast streak linking

Only post-veto streak detections are linked.

For each unmatched streak:

1. start a new streak track
2. search later streaks for the closest valid continuation, including same-frame streak fragments
3. require the streak angles to agree
4. establish a forward direction from the first valid jump
5. require later jumps to stay directionally consistent
6. require the candidate streak history to pass streak time/motion consistency

Single-frame streaks are only kept if:

- `peakSigma >= singleStreakMinPeakSigma`
- `SourceExtractor.isBinaryStarLikeStreakShape(...)` does not identify the footprint as a double-star impostor

After multi-point streak linking finishes, the unmatched single streaks are evaluated separately:

- streaks that pass both checks above become one-point `streakTracks`
- all other unmatched post-veto streaks remain preserved standalone streak detections and are merged into the exported transient list

Rejected binary-star-like streaks still increment `TrackerTelemetry.rejectedBinaryStarStreakShape`, but they are rejected only from single-streak track promotion, not from standalone export.

Streak time/motion consistency is evaluated using one centroid sample per frame. When timestamps are available, projected speeds must stay within `streakTimeConsistencyTolerance`. Without timestamps, multi-frame streak candidates use the same steady-rhythm logic as geometric point tracks.

### 9.4 Camera-fixed sources

When `enableCameraFixedRejection` is on, `CameraFixedRejector` sets aside the surviving point detections that stay at one camera position while the sky moves: hot pixels, warm pixels and dust that the calibration left. Registration moves them with the dither and the drift, so in the registered frames they look like faint movers (a hot pixel moving with a steady drift forms a perfectly straight track), repeats at one spot or common motion.

Each detection is mapped back to camera coordinates with its frame's registration (section 1). A group is the detections of at least 3 frames, one per frame, within 2 px of the group's median camera position, whose positions in the frames spread over at least 4 px; with less, the frames did not move enough to tell a camera position from a position on the sky. Frames whose registration is not usable are left out, and a dataset without registration fill is left as it is.

A slow mover can also stay within 2 px on the camera when the frames move little between exposures. A group of at least 4 frames is therefore tested for motion on the sky. A straight line against time (capture times, or frame order when a member has none) is fitted to its positions twice: in camera coordinates and in the registered frames. A hot pixel fits tightly on the camera and jumps with the dither in the frames; a mover does the opposite. When the registered fit's rms per axis is below 1 px and below half the camera fit's, the group follows the sky: its detections stay for linking, and the telemetry counts it (`cameraFixedGroupsFollowingSky`, `cameraFixedDetectionsFollowingSky`). When both fit tightly, as on frames that drift steadily without dither, the geometry cannot tell a hot pixel from a mover moving with the drift, and the group stays camera-fixed. The camera positions come from an approximate fill-edge fit, so camera-coordinate motion alone is insufficient to release a group.

Detections in groups that remain camera-fixed are removed from the point detections and from `allTransients`, so they become no tracks, anomalies, common-motion groups or residual candidates. The groups are exported as `PipelineResult.cameraFixedGroups` (tracker telemetry: `cameraFixedGroups`, `cameraFixedDetections`).

## 10. Time-Based Point Linking

This stage uses timestamps to connect point detections that move with consistent speed, direction, and shape.

If timestamps are available, the tracker attempts time-aware linking before any optional geometric linking.

For each proposed baseline pair `p1 -> p2`:

1. require forward time flow
2. require jump distance `>= maxStarJitter`
3. require morphology consistency from `isProfileConsistent(...)`
4. optionally require `strictExposureKinematics`
5. compute velocity `distance / deltaTime`

Here, morphology consistency means:

- similar `fwhm`, limited by `maxFwhmRatio`
- similar surface brightness (`totalFlux / pixelArea`), limited by `maxSurfaceBrightnessRatio`

For later points, the tracker looks for the best continuation that satisfies:

- velocity difference within:
  - `currentVelocity * timeBasedVelocityTolerance`
  - plus a slack term of `maxStarJitter / dt`
- line error within `predictionTolerance`
- directional consistency
- morphology consistency

When `strictExposureKinematics` is enabled, the allowed jump is bounded from exposure time and footprint size:

`maxAllowedJump = (((sqrt(pixelArea) + maxStarJitter) / exposureDuration) * dt * 1.5) + maxStarJitter`

Candidate lookups for third and subsequent points use a 2D spatial grid (`SpatialGrid`) over each candidate frame's detections to inspect only points within `maxAllowedJump`. Candidates are returned and evaluated in their original detection list order so tie-breaking and ranking remain deterministic. If strict exposure kinematics is disabled or timestamps are missing, the search falls back to a full linear scan of that frame.

Candidate time-based tracks are ranked by:

- length
- frame coverage
- span
- total distance
- line straightness
- angle stability
- speed stability

The tracker then accepts the highest-ranked non-conflicting candidates first.

Growth proceeds only after the second seed point; it does not backfill the interval between the seeds. The local direction test remains active for subpixel steps, so centroid jitter can fail that test even when the positions pass velocity, line and profile checks. Unlinked detections remain available to residual rescue. SpacePixels can display possible-continuation links without changing linking policy, assigning identity or merging findings.

## 11. Geometric Point Linking

This fallback links point detections by straight-line geometry when timestamps are missing or when geometric linking is explicitly enabled.

Unused point detections can go through a time-agnostic geometric linker.

This stage runs when either:

- timestamps are missing, in which case geometric linking is forced on because there is no time-based point-linking path
- timestamps are available and `enableGeometricTrackLinking` is `true`

If timestamps are available and `enableGeometricTrackLinking` is `false`, this stage is skipped.

The minimum track length is:

`minPointsRequired = max(3, ceil(numFrames / trackMinFrameRatio))`

and then capped by `absoluteMaxPointsRequired`.

For a candidate baseline `p1 -> p2`:

1. reject if the jump is below `maxStarJitter`
2. reject if the jump is above `maxJumpPixels`
3. reject if morphology consistency fails

As in the time-based linker, morphology consistency here compares:

- `fwhm`
- surface brightness (`totalFlux / pixelArea`)

When searching later frames, candidate points must satisfy:

- jump within `maxJumpPixels`
- line error within `predictionTolerance`
- directional consistency
- morphology consistency

The tracker keeps the best line-consistent continuation in each later frame.

## 12. Anti-Hijack Pruning And Rhythm Validation

This stage trims suspicious nearly stationary points from geometric tracks and keeps only tracks whose step pattern looks like real motion.

Before a geometric track is accepted, the tracker runs two cleanup checks.

### 12.1 Anti-hijack pruning

If a step in the candidate track is `<= maxStarJitter`, that point is removed. This prevents the trajectory from stalling on a background star that happened to lie on the projected line.

After pruning, the track must still satisfy `minPointsRequired`.

### 12.2 Rhythm validation

`hasSteadyRhythm(...)` then checks whether the step sizes are consistent enough to represent a real mover.

It:

1. computes all inter-point jump distances
2. takes the median jump
3. rejects the track immediately if the median jump is below `rhythmStationaryThreshold`
4. compares each jump against an integer multiple of the median jump
5. counts a jump as consistent if the error is within `rhythmAllowedVariance * multiplier`
6. requires the fraction of consistent jumps to be at least `rhythmMinConsistencyRatio`

This allows skipped frames while still rejecting erratic or mostly stationary tracks.

## 13. Faint Fragments And Anomaly Rescue

Before anomaly rescue, `FaintStreakFragmentGrouper.assemble(...)` joins same-frame pieces onto confirmed streaks and can discover a new single-frame line. Its switch is `enableFaintStreakFragments`, with perpendicular tolerance `faintStreakLineTolerance`.

A new line needs four pieces, a span of at least 80 pixels, no centroid gap larger than 40% of the span, and at least three stable elongated pieces whose angles agree within 25 degrees, with a strict majority of the stable pieces supporting the line. Stable pieces have at least six pixels and elongation at least 2; all candidate pieces have at least four pixels. Rounder pieces may fill gaps but cannot establish a line alone.

An existing streak can grow through connected pieces with gaps up to 80 pixels. Growth stays in the same frame and checks the angles of stable elongated pieces. The ordinary streak gates are unchanged. This discovery search is intentionally unchanged by the timing instrumentation; long fragment chains can be expensive. Its elapsed cost is `TrackerTelemetry.faintStreakFragmentTimeMs`, included in the tracking phase.

This stage gives strong untracked detections one more chance as standalone flashes.

If `enableAnomalyRescue` is enabled, the tracker scans merged transient detections that were not consumed by any accepted track.

### 13.1 Peak-sigma rescue

A single detection is rescued as a `PEAK_SIGMA` anomaly when:

- `pixelArea >= anomalyMinPixels`
- `peakSigma >= anomalyMinPeakSigma`

### 13.2 Integrated-sigma rescue

A single detection is rescued as an `INTEGRATED_SIGMA` anomaly when:

- it did not already qualify as `PEAK_SIGMA`
- `pixelArea >= anomalyMinPixels`
- `pixelArea >= anomalyMinIntegratedPixels`
- `integratedSigma >= anomalyMinIntegratedSigma`
- `peakSigma >= anomalyMinPeakSigmaFloor`

These rescued anomalies are exported as standalone anomaly results through `TrackingResult.anomalies` and `PipelineResult.anomalies`, rather than as one-point tracks.

The `PEAK_SIGMA` and `INTEGRATED_SIGMA` rescue checks are energy- and size-based. They do not apply a dedicated shape veto at this stage. Anomalies on the path of a confirmed streak are joined to that streak after the consolidation ([13.4](#134-anomalies-on-a-streaks-path)).

A streak can break into pieces that are rescued as anomalies, for example in the frames between the two ends of a satellite trail. After anomaly rescue, the tracker therefore groups the rescued anomalies of each frame that lie on a line (at least three within 6 px) and offers each group to the final streak consolidation. A group that the consolidation merges into a confirmed streak track becomes part of that track. Every other group is dropped and its anomalies stay standalone anomalies: a group is never returned on its own. (Until October 2026 such groups were returned as "suspected streak" tracks; on noisy frames random anomalies formed them too easily.) Pieces of a faint streak next to a known streak in the same frame are absorbed earlier, by the faint-fragment assembly (start of this section).

The final returned categories are mutually exclusive:

- tracks in `TrackingResult.tracks` and `PipelineResult.tracks`
- standalone anomalies (`PEAK_SIGMA` or `INTEGRATED_SIGMA`) in `TrackingResult.anomalies` and `PipelineResult.anomalies`

### 13.3 Final streak consolidation

After anomaly rescue, the tracker runs `StreakConsolidator.consolidateStreakTracks(...)` over the confirmed streak tracks, the promoted single streaks and the anomaly groups.

This pass:

1. orders confirmed streaks ahead of anomaly groups, then streaks seen in more frames, then with more points, then brighter ones
2. normalizes same-frame streak-fragment ordering along the best-fit streak axis
3. merges tracks when they pass frame-gap, angle, line-error (twice `predictionTolerance`, at least 6 px), and motion-consistency checks
4. promotes a merged track to `isStreakTrack` if it contains a confirmed streak or spans multiple frames, and drops a track made only of anomaly groups

### 13.4 Anomalies on a streak's path

A faint streak crossing a star changes the star's shape, and a tumbling satellite flashes along its path. Both are rescued as anomalies, although they are pieces of a streak. After the consolidation, `FaintStreakFragmentGrouper.joinAnomaliesOnStreakPaths(...)` therefore joins each remaining anomaly that lies on a confirmed streak's path to that streak. It is then no longer an anomaly.

- **In a frame with parts of the streak**, the anomaly lies on that frame's line, at most 80 px past the parts.
- **A streak seen in several frames** also takes an anomaly where the streak's motion puts it in the anomaly's frame. Positions are measured along the streak's line, oriented by its direction of motion. The anomaly must lie between the trails of the nearest frames before and after it, within 80 px. Without a frame on one side, the bound is one frame's motion past the other side's trail, from the median speed between the streak's frames. The frame may be one the streak skipped, or the frame just before or after it. The line is drawn through the streak's own parts in the two nearest other frames and in the anomaly's frame, because a path across the whole image bends a little.
- **On a line** means the anomaly's centre is within 6 px of it, or one of its pixels within 2 px. A streak through a star pulls the centre off the line.
- **Repeated joining.** Joining repeats until nothing more joins, so a filled frame can place the next one. Joined anomalies count where the streak was in their frame. They never draw a frame's line, because a round anomaly has no reliable direction.

Time is the frames' timestamps when every frame has one, otherwise the frame index.



### 13.5 Faint-streak search

A trail whose pixels are only 1–2 sigma above the sky never gives a seed in the normal extraction, although the eye sees it along its length. With `enableFaintStreakSearch` on (the default), `FaintStreakSearch` extracts the kept frames a second time on copies smoothed with a Gaussian the size of the stars, and `FaintStreakLinking` adds the streaks it finds to the streak tracks. Smoothing with the star profile (a matched filter) lowers the pixel noise by the sum of the squared one-dimensional kernel weights (about a factor 4 for a sigma of 1.25 px) but a trail's cross-section much less, so the trail rises above the seed threshold. A non-linear stretch such as asinh does not do this: the extraction measures the noise again on the stretched frame, and the stretch compresses everything above the sky relative to that noise.

**The search** runs after the master reference and the slow movers, before tracking, on the frames quality control kept. It does not run quality control again and changes nothing of the normal pass.

- **Width.** Sigma is the session's [star width](#star-width) divided by 2.3548: `starFwhmPixels`, or the median core width of the kept frames measured on at least 5 stars; 1.0 px without any measurement; bounded to 0.5–3 px. The kernel reaches 3 sigma.
- **Smoothing.** A normalised convolution over image pixels: registration fill neither enters the sky nor changes, and an image pixel never drops to the fill level. Where the smoothed noise would be below 4 ADU, the copy is stretched about the sky before rounding to 16 bits, and each candidate's flux and footprint values are scaled back, so the extraction's integer histogram keeps the noise. Rows are smoothed in bands of 256; each worker holds one frame's smoothed copy.
- **Extraction.** The normal extraction with the run's thresholds, on the smoothed copy. The sky clipping runs 20 passes instead of `bgClippingIterations`: smoothing narrows the noise far more than the star halos. Blobs smaller than `streakMinPixels` are not analysed. Only streak-shaped objects (`streakMinElongation`, `streakMinPixels`) whose centroid lies inside the data area shrunk by the kernel radius are kept.
- **Star mask.** The median stack is smoothed the same way and its stars extracted with the master settings; a candidate overlapping that mask more than `maxMaskOverlapFraction` is removed, because smoothing reveals fainter stars and joins close pairs.
- Every candidate is marked `DetectedObject.fromFaintStreakSearch` and keeps its frame's sequence index, file name, timestamp and exposure. All its measurements are those of the smoothed frame; its `peakSigma` and `integratedSigma` are in the smoothed frame's noise units and are not comparable with normal detections (XC-1 unchanged).

**Normal priority.** The candidates join after the normal streaks have been linked and consolidated and their anomalies joined ([13.3](#133-final-streak-consolidation), [13.4](#134-anomalies-on-a-streaks-path)), exactly as without the search:

1. A candidate that shares footprint pixels with a normal streak detection of its frame, at an angle within `angleToleranceDegrees`, measures the same piece of trail: it is dropped and the normal measurement kept. A candidate crossing a normal streak at another angle stays.
2. The other candidates are linked among themselves ([9.3](#93-fast-streak-linking)). An unlinked candidate becomes a single-frame streak without a peak gate (no `singleStreakMinPeakSigma`); the binary-star shape screen applies as for normal singles. A chain of two or more pieces needs no peak gate, as for normal streaks.
3. `StreakConsolidator.addStreakTracks` offers the resulting tracks to the consolidated tracks: each merges into the track it fits best or stays on its own, a track that took one may then merge with another it now fits, and tracks without faint pieces are never offered to each other again. A normal streak detection therefore stays in the track it has without the search; tracks only gain pieces or merge.
4. Rescued anomalies on the path of a track with faint pieces join it ([13.4](#134-anomalies-on-a-streaks-path)) and leave the anomaly list.
5. A candidate in no final track is discarded. The search's objects never reach point linking, camera-fixed rejection, fragment assembly, anomaly rescue, `allTransients`, `unclassifiedTransients`, common motion or residual analysis. Photometry flags the stars that any final track crosses, faint pieces included: a trail across a star contaminates its measurement whichever pass found it.

Faint pieces that are not streak-shaped (a faint trail broken into round pieces) are not used. `PipelineTelemetry.faintStreakSearchTelemetry` records the width, its source and the counts; `Stage.FAINT_STREAK_SEARCH` its time. `inspectTransients` and `redetectFrame` do not run the search.

## 14. Common-Motion Filtering

After the main tracker has assigned streaks, moving tracks and anomalies, `CommonMotionRejector.reject(trackResult.unclassifiedTransients, config)` processes the remaining observations. It runs independently of the residual-analysis switch, when `enableCommonMotionRejection` is true.

The input has one representation of each observation. Compact sources are linked in chronological order, looking up to six sequence-index steps ahead within 25 pixels. The first frame containing a possible match takes priority over a closer point in a later frame. A match must be uniquely nearest in both directions; a tied or conflicting association ends that source rather than forcing a choice. Unassigned observations can start later sources, and each observation belongs to at most one source.

A group requires two or more sources with centroids at least 30 pixels apart. Every pair's displacement relative to a shared reference frame must agree within `commonMotionShiftTolerance`, and every group member must share at least three of the same frames. Compact observations have area 1–40 pixels and elongation no greater than 2.5.

All observations of an accepted group are removed from the remaining unclassified lists. They stay in `allTransients` and in `residualTransientAnalysis.commonMotionGroups` for report review. The group's `sharedFrameCount` counts frames common to every member. Common displacement is evidence for hot pixels or registration residuals, not proof that an astrophysical source is false.

## 15. Residual Transient Analysis

This final mining stage looks through leftover point detections for weak local patterns that were not strong enough to become normal tracks or anomalies.

After common-motion filtering, `JTransientEngine.runPipeline(...)` runs:

```java
ResidualTransientAnalyzer.analyze(trackResult.unclassifiedTransients, config)
```

This stage only operates when `enableResidualTransientAnalysis` is true. It looks only at the remaining unclassified non-streak point detections. Common-motion observations have already been removed, so they cannot be rescued again or cause a partly affected cluster to be discarded.

The residual analyzer can export:

- `localRescueCandidates`, when `enableLocalRescueCandidates` is true
- `localActivityClusters`, when `enableLocalActivityClusters` is true

Local rescue candidates are ranked weak local patterns classified as:

- `MICRO_DRIFT`
- `SPARSE_LOCAL_DRIFT`
- `LOCAL_REPEAT`

Local repeats require at least three detections. This is a point-count minimum, not a distinct-frame minimum: the proximity-cluster path can include several detections from the same frame. The two moving rescue classes still require at least four detections. These weak candidates need visual review; the minimum does not establish that a source is real.

Accepted local rescue candidates consume their detections before optional local activity clustering runs. Local activity clusters then group remaining nearby detections by `localActivityClusterRadiusPixels` and require at least `localActivityClusterMinFrames` unique frames.

The result is exported as `PipelineResult.residualTransientAnalysis`; it does not add entries to `PipelineResult.tracks` or `PipelineResult.anomalies`.

<a id="variable-star-photometry"></a>
## 16. Variable-Star Photometry

The optional branch measures stationary stars in retained frames, checks whether they support photometry, and looks for excess variability relative to similarly bright stars. It does not mine residual common-motion lists. The implementation lives in `io.github.ppissias.jtransient.photometry`: `VariableStarAnalyzer`, `PhotometryStarSelector`, `ApertureMeasurer`, `PhotometricReadinessChecker`, `EnsembleSolver`, `SpatialFrameFilter`, `VariabilityScorer` and `PhotometryMath`. Configuration fields/defaults are in [CONFIG.md](CONFIG.md#8-variable-star-photometry).

### Photometry in plain English

Photometry measures a star's brightness. Here the aim is to find stars whose brightness changes during one observing session, after correcting for changes shared by other stars. The result is a list of candidates for inspection. The checks and their current limits are explained below; earlier photometry investigations and audit history are in git history.

**What is measured.** A star is spread across several pixels by the atmosphere, optics and sampling. This pattern is its **point-spread function (PSF)**. **FWHM**, full width at half maximum, describes the width of its central profile at half its peak height. It is a width, not an aperture radius. The algorithm measures a representative FWHM in each frame, then uses it to size circular measuring regions.

An **aperture** is the circle in which the star's light is summed. A **sky annulus** is a surrounding ring used to estimate the local background. After subtracting that background, the remaining signal is the star's **flux**. Stars near an edge, bright neighbours or a passing object can have unreliable fluxes; the algorithm either avoids them or flags the affected measurements. A flagged point remains available for display even when it is excluded from the calculations.

A **magnitude** expresses brightness on a logarithmic scale: smaller magnitudes are brighter. An **instrumental magnitude** comes from measured counts and has no catalogue calibration. A **differential magnitude** compares measurements within this session. In a light curve, `deltaMag > 0` means the star was fainter than its fitted mean. **Signal-to-noise ratio (SNR)** compares the signal with its estimated random uncertainty. The reported `magError` uses sky noise and is a lower bound on the full measurement uncertainty; the candidate detector also learns the actual scatter of comparison stars.

**How the comparison works.** An **ensemble** is a group of stars used together as the brightness reference. Its fitted **zero point** is the common magnitude shift of a frame, for example from changing transparency. An optional spatial plane models a brightness correction that changes across the field. A **residual** is what remains after subtracting the star's fitted mean and the frame correction. Real variability should remain in those residuals, while much of the shared change is removed. The ensemble method follows [Honeycutt's inhomogeneous ensemble photometry](https://articles.adsabs.harvard.edu/pdf/1992PASP..104..435H); JTransient's particular thresholds and gates are project choices.

**Can the session support photometry?** The readiness checks come before candidate scoring:

| Check | What it asks, and what the terms mean | Current consequence |
|---|---|---|
| Star selection and measurements | Are there sufficiently isolated, unsaturated stars with their aperture and sky ring inside the valid image area? **Crowding** means nearby stars contribute light to the measurement. **Saturation** means the detector or encoding has clipped a bright signal. | Unsuitable stars or measurements are excluded. |
| Check A: quantisation and floor clipping | Does the image retain enough different pixel levels? **Quantisation** is rounding into discrete brightness steps. **Floor clipping** sets negative background/noise values to zero and can bias faint fluxes. Counting levels is a suitability heuristic, not a measurement of the camera's native bit depth. | Fewer than 1,024 distinct levels fails; excessive zero-floor clipping makes the session LIMITED. |
| Registration | Do stars have consistent positions after alignment? **Residual registration spread** measures disagreement among the sampled stellar offsets after a common translation is removed. | A measured spread above 0.5 px excludes that frame from photometry. This is separate from the fill-edge camera-motion fit. |
| Check B: star shape versus brightness | Do bright stars have the same concentration of light as fainter stars? The **concentration index (CI)** is inner-aperture flux divided by larger-aperture flux. A **linear response** means proportional incident light produces proportional measured signal. Flattened bright-star cores can indicate saturation or nonlinear processing. | Determine a usable brightness range, flag brighter measurements, and exclude frames with too little verified range or too few references. The session can still fail if too many frames fail. |
| Ensemble and spatial residuals | Can enough comparison stars solve each frame? After correction, does one part of the image remain systematically brighter or fainter than the centre? | Unsolvable or sufficiently uneven frames are excluded and the ensemble is recomputed. |
| Check D: response versus magnitude | Does a change in transparency affect bright and faint stars consistently? A fitted **slope** in mag per mag measures residual dependence on stellar brightness. **Correlation** measures whether two quantities vary together: +1 is perfect agreement, -1 is opposite variation, and 0 is no linear association. | Significant slopes, or slopes tracking the zero point/sky, can fail the session. Too little transparency variation makes this test INCONCLUSIVE. A failure identifies an unresolved response problem; it does not uniquely identify its physical cause. |

There is no check C in the current implementation. **READY** means the tests found no blocking problem; it does not prove perfect linearity. **LIMITED** permits scoring with a higher amplitude requirement. **NOT_READY** stops variability scoring. In particular, too few good references or too little brightness range can prevent a conclusion even when no nonlinear shape departure was measured. A pure power-law stretch remains a documented blind spot; use original, unstretched data.

**Which stars become candidates?** The detector first requires both unusually large residual scatter and unusually strong adjacent-pair variability, relative to stars of similar brightness. **Scatter** measures the spread of the light curve. The **Stetson J index** used here measures whether consecutive usable residuals tend to have the same sign. Both standardized scores must reach the default value of 5. They are complementary statistics of the same measurements; that threshold is not a calibrated five-sigma false-alarm probability.

The following eight **gates** then look for supporting evidence or alternative explanations. These operate on candidate stars; most stars never reach this stage.

| Gate | Plain-English meaning and current default |
|---|---|
| DATA | At least 20 usable points, plus at least 30 minutes of span when all their times are available. Missing timing leaves the span test unavailable. |
| AMPLITUDE | The 95th minus 5th percentile of the residuals must be at least 0.05 mag (0.10 mag for LIMITED data) and four times the expected scatter. A **percentile** is a ranked position in the measurements; this range deliberately ignores the most extreme points and can understate a short eclipse's depth. |
| PERSISTENCE | At least five successive usable points must deviate from the median in the same direction by more than 1.5 times the expected scatter. This favors changes lasting several exposures. Usable-point adjacency can bridge missing observations. |
| SPLIT_HALF | The first and second members of consecutive, non-overlapping usable pairs must correlate by at least 0.5. These are interleaved samples, not the early and late halves of the night. It checks whether adjacent measurements support the same pattern. |
| APERTURE | Do the smaller and larger apertures show the same pattern through time? The share of the candidate's variation by which they differ must be at most 0.3, unless that difference is within twice its uncertainty. Opposite or shifted aperture curves fail even when their ranges are equal. |
| SYSTEMATICS | Could seeing, sky brightness, transparency or image-position changes explain the signal? A **systematic** is a repeatable measurement effect rather than independent random noise. This gate checks changes between frames and compares shared trends with responses of constant comparison stars. |
| LOCAL | Do nearby stars show a substantial share of the same variation? Shared local behavior can indicate clouds or an image/measurement fault. The check needs at least three suitable neighbours; an isolated true variable should retain its own signal. |
| LINEARITY | Does the star have a saturated or nonlinear measurement on a frame still used for photometry? Such a measurement counts even though it is left out of the light curve, because missing bright states can bias it. Flags on excluded frames stay visible but do not count. |

After both initial scores pass, zero failed gates gives **HIGH_CONFIDENCE**, one gives **POSSIBLE**, and two or more gives **REJECTED**. These are evidence tiers, not numerical probabilities or confirmation of an astrophysical variable. **NOT_SCORED** means the star lacked usable measurements or another prerequisite. **CONSTANT** means it did not pass both initial variability scores; a rapidly varying or poorly sampled star can receive that label too.

The current detector is consequently most sensitive to changes well sampled over several consecutive exposures. A single-frame flash, a short eclipse, or a cycle with only a few samples can be missed despite a large true change. The detailed sections below describe the calculations and exclusions; they should be read with that sensitivity limit in mind.

<a id="photometry-1"></a>
### 16.1 Design Principles

- **A missed variable is better than a false one.** Every stage tends to exclude data or reject candidates rather than keep them. A candidate must pass two complementary scores and then eight gates to be reported as high confidence.
- **Compare stars with stars of similar brightness in the same session.** The noise model is measured from the session's own stars, not taken from formal errors. A star is variable only if it scatters much more than stars of the same magnitude, measured the same way.
- **Check the data before trusting it.** Stretched, 8-bit, clipped or non-linear frames make constant stars look variable. The readiness checks look for these problems first, and when they find them nothing is scored.
- **Flag measurements instead of dropping them.** Every star keeps a value for every frame, and problems are recorded as per-measurement flags, so callers can display the full light curve and see why points were excluded.
- **Magnitudes are instrumental and differential.** No catalogue calibration, colour terms or filter transformations are applied. `deltaMag` is the change against the star's own session mean, positive when fainter.

<a id="photometry-2"></a>
### 16.2 Position In The Pipeline

The stage runs only when `enableVariableStarDetection` is `true`, after track linking and residual transient analysis. `detectTransients(...)`, `generateMasterStack(...)` and the auto-tuner never run it.

It uses outputs of the earlier phases:

| Input | Source | Used for |
| --- | --- | --- |
| Clean frames | Frames that passed session rejection, chronological | Measurements |
| Frame metrics | `FrameQualityAnalyzer` | Extraction FWHM and background per frame |
| Frame detections | All extracted objects of each frame, before the stationary-star veto | Crossing flags |
| Median master stack | Median-stack stage or `providedMasterStack` | Independent photometry star extraction, selection and positions |
| Detection master stars | `MasterReferenceAnalyzer` | Stationary-source context for crossing flags |
| Photometry sky mask | Its own star footprints, grown one pixel | Remove star pixels from sky annuli |
| Tracks | `TrackLinker` | Crossing flags |
| Slow-mover candidates | Slow-mover analysis, when enabled | Crossing flags |

The result is `PipelineResult.variableStarAnalysis`. It is `VariableStarAnalysis.empty()` (verdict `NOT_RUN`) when the stage is disabled. The same telemetry object is attached as `PipelineResult.telemetry.photometryTelemetry`.

The stage reports its progress through `VariableStarAnalyzer.Input.progress` (0 to 100: measuring the frames up to 80, then the readiness checks, the ensemble solve and the scoring). `runPipeline(...)` shows it as 93-99% of the pipeline.

<a id="photometry-3"></a>
### 16.3 Stage Overview

The stage checks quantisation, derives its star list and saturation estimate, measures all frames, flags crossings, excludes registration/shape failures, solves the ensemble, excludes spatially uneven frames, runs response check D and recomputes the ensemble if necessary. It then creates light curves and, only for READY/LIMITED data, applies variability scores and gates. The detailed order and conditions are explained below.

The stage returns early with `NOT_READY` and no light curves when:

- fewer than `max(3, variableMinFrames)` clean frames exist, or the master stack or master stars are missing
- no frame has a usable FWHM (finite, above 0.5 px and below `errorFallbackValue`)
- fewer than `linearityMinStars` stars survive selection

<a id="photometry-4"></a>
### 16.4 Session FWHM And Saturation Level

**Session FWHM.** The session FWHM is the median of the per-frame `medianFWHM` values from the quality analysis. A frame without a valid value uses the session median. This extraction FWHM is computed as `2.355 * sqrt(lambda1 + lambda2)`, which is about 1.4 times the Gaussian FWHM for an untruncated round Gaussian; thresholded footprints add their own bias. It is therefore only used for star selection, to size the moment window, and as a fallback. Apertures are sized from the FWHM that `ApertureMeasurer` measures ([registration offset and measured FWHM](#photometry-6-1)).

**Saturation level.** `PhotometryStarSelector.estimateSaturationLevel` looks for a pile-up of clipped pixels at the top of each frame's histogram. It counts the pixels within 0.1% of the frame maximum, and five or more count as a pile-up. The frame maximum is then that frame's saturation level. The session level is the median over the frames with a pile-up. When no frame has one, it is 95% of 65535 (all pixel values are in the shifted non-negative domain). Check B still guards against roll-off below full well in that case.

The working threshold is `photometrySaturationFraction x saturationLevel`.

<a id="photometry-5"></a>
### 16.5 Star Selection

Photometry does not reuse the detection profile's master star list. It extracts its own from the median master stack, at a fixed seed of 3 sigma, grow of 2 sigma and at least 3 pixels (sigmas in units of the stack's measured noise, with one sky level for the whole stack, unlike the detection's master stars, which add a pass against the local sky), so its star list, its crowding test and its sky mask do not change with the moving-object settings. The footprints of these stars, grown by one pixel, are the sky mask ([apertures and sky](#photometry-6-2)).

`PhotometryStarSelector.select` goes through these stars and drops, in this order:

1. streaks (`isStreak`)
2. stars more elongated than `photometryMaxElongation`
3. stars whose aperture and sky ring do not lie entirely inside the session data area (where every kept frame has image data), using an outer radius of `photometryAnnulusOuterFwhmFactor x FWHM + 2 px` (the extra 2 px allows for residual registration offsets). Every measured star therefore has data in every kept frame.
4. crowded stars, judged by contamination: the neighbours' light falling inside the star's main aperture, from a Gaussian profile at the session FWHM, exceeds 2% of the star's own aperture light; or a neighbour lies within 1 FWHM (centroids and apertures merge); or a neighbour with at least 10% of the star's flux lies within `photometryAnnulusInnerFwhmFactor x FWHM` (its wings reach the sky ring). A faint neighbour that adds no measurable light no longer makes a star crowded.
5. stars whose master-stack peak (3 x 3 around the centre) is already at or above the saturation threshold

Bright stars below saturation are kept on purpose: check B needs them to find where linearity ends. Their measurements in frames where they are too bright are flagged later.

When `photometryMaxStars > 0` and more stars survive, the cap is spread across an 8 x 8 grid of field regions. Each region contributes the same fraction of its stars, taken at evenly spaced brightness ranks. Taking the brightest stars would fill a rich field with near-saturated stars and leave too few in the linear range.

The selected stars are sorted brightest first. Their master-stack positions are the forced photometry positions.

<a id="photometry-6"></a>
### 16.6 Forced Aperture Photometry

`ApertureMeasurer.measure` runs once per frame. When the engine has an executor, frames run in parallel. The batch limits its workers by the memory for per-star measurements and aperture scratch space. Workers borrow the input images and the shared star mask.

<a id="photometry-6-1"></a>
#### 16.6.1 Registration offset and measured FWHM

Before measuring fluxes, the frame's FWHM and residual registration offset are measured from up to 50 bright stars. The brightest tenth of the selection is skipped because those stars may be saturated. For each star:

- the sky is the clipped median of an annulus (from the extraction FWHM)
- centroid and second moments are computed within a circular window of radius `max(3, 1.5 x extraction FWHM)`
- `FWHM = 2.355 x sqrt((Mxx + Myy) / 2)`

The frame offset is the median centroid offset from the master positions. `registrationSpread` is the robust sigma (1.4826 x MAD) of the offset distances around that median. The measured FWHM is the median over those stars. With fewer than five usable stars, the offset is zero, the spread is undefined, and the extraction FWHM is kept.

<a id="photometry-6-2"></a>
#### 16.6.2 Apertures and sky

Each star is measured at its master position plus the frame offset, in five concentric apertures:

| Index | Radius | Used for |
| --- | --- | --- |
| `R_CI_INNER` | 0.7 x FWHM | Concentration index (check B) |
| `R_SMALL` | 1.0 x FWHM | APERTURE gate |
| `R_MAIN` | `photometryApertureFwhmFactor` x FWHM | Photometry (main aperture; see [variability scoring](#photometry-11) for the per-brightness choice) |
| `R_LARGE` | 2.0 x FWHM | APERTURE gate |
| `R_CI_OUTER` | 2.5 x FWHM | Concentration index (check B) |

Every radius is at least 1 px. Pixels near an aperture edge (within 0.75 px) get fractional weights from 5 x 5 sub-pixel sampling.

The sky annulus runs from `max(largest aperture + 1, photometryAnnulusInnerFwhmFactor x FWHM)` to `max(inner + 2, photometryAnnulusOuterFwhmFactor x FWHM)`. Pixels of photometry's own star mask ([star selection](#photometry-5)) are excluded. The sky level and noise are a three-pass, 3-sigma clipped median and MAD sigma, and at least 10 pixels are required. The share of annulus pixels at exactly zero is also recorded, for check A.

All five apertures are summed in one pass over the pixels, so the concentration index, the photometry flux and the aperture-consistency gate all come from the same data.

<a id="photometry-6-3"></a>
#### 16.6.3 Errors and flags

An aperture's magnitude is `-2.5 log10(flux)`. Its error includes only the sky noise, with `N_ap` that aperture's area:

```text
sigma_F = sigma_sky * sqrt(N_ap * (1 + N_ap / N_sky))
magError = 1.0857 * sigma_F / flux
```

`sigma_sky` and `N_sky` belong to the same sample: the annulus pixels left after the earlier clipping passes, from which the sky level and its MAD sigma were computed (not the unclipped annulus, and not the pixels the last pass would keep). Every aperture gets its own error from this formula, NaN when its flux is not positive. Check B and the SNR cut use the main aperture's; a light curve measured in another aperture carries that aperture's ([measuring aperture per brightness](#photometry-11)). The error ignores the star's own photon noise and gain, so it is a lower bound. Scoring uses the empirical noise model instead.

**Sky-noise factor.** The formula treats pixels as independent, but registration interpolates the frames, so neighbouring pixels share noise and an aperture sum is noisier than the formula says. Each frame therefore measures the factor on blank sky. A 32 x 32 grid of positions covers the frame. A position counts when:
- its annulus gives a sky estimate as a star's would;
- its largest aperture lies inside the image;
- that aperture is free of master-star pixels, registration fill and any pixel 5 sky sigmas above the sky.

For every aperture, `skyNoiseFactor` is the robust spread of the sky-subtracted sums over the median spread the formula predicts for them, at least 1. It stays unset with fewer than 50 positions, and such a frame takes the session median of each aperture's factor.

The factor scales only the errors reported with the light curves (`StarLightCurve.magError`): check B and the SNR cut keep the formula's error, so stars, verdicts and candidates do not depend on it. Telemetry records it: `PhotometryFrameStat.skyNoiseFactor` holds the main aperture's factor per frame, and `PhotometryTelemetry.skyNoiseFactorMedian`, `skyNoiseFactorMin`, `skyNoiseFactorMax` and `framesWithoutSkyNoiseFactor` summarise it.

Bright-star scatter can still exceed the reported error because source photon noise, scintillation and flat-field errors are not modelled.

Flags set here:

| Flag | Condition |
| --- | --- |
| `EDGE_OR_VOID` | Annulus leaves the image, fewer than 10 sky pixels, more than 50% of annulus pixels at zero, or a main-aperture pixel at the fill level (8 ADU or less: a dead pixel) |
| `SATURATED` | Main-aperture peak at or above the saturation threshold |
| `BAD_FLUX` | Main-aperture flux not positive (no magnitude) |

<a id="photometry-7"></a>
**Moving objects (MP-1).** `MovingObjectPhotometry.measure` measures a moving object's light on one aligned frame through the same aperture step (`ApertureMeasurer.measureAperture`) as the comparison stars: a circle of radius 1.5 FWHM at the object's position, the sky from a sigma-clipped annulus from 3 to 5 FWHM, divided by the exposure. Faint and negative fluxes are kept, flagged `BAD_FLUX`, never dropped or set to zero; edge or void positions give no flux; a peak above the saturation threshold is `SATURATED`; an object whose trail during the exposure is longer than the aperture radius is `TRAILED`, since a round aperture then misses part of its trail. `saturationThreshold` gives one frame's threshold the way the comparison-star photometry finds a session's: `photometrySaturationFraction` (default 0.85) of the level where clipped pixels pile up at the top of the histogram, else of 95 % of the 16-bit maximum. `starFwhm` gives a frame's typical FWHM from stars at given positions, for photometry before any detection has measured it: the median second-moment FWHM of stars standing at least 10 sky-noise sigmas above the sky and peaking below the saturation threshold, measured within 8 pixels and then within 2 FWHM (6 to 25 pixels), every pixel counted so that noise does not widen it; on five real sessions it read 13 to 37 % above the variable-star photometry's per-frame FWHM. `measureOnReference` measures on a cut-out after subtracting the per-pixel median of the session's cut-outs (`SubStackAstrometry.medianReference`): fixed stars and galaxies the object passes are in the median and cancel, the object, which covers each pixel in only a few frames, is not; saturation is still judged on the original pixels. Each measurement has a concentration index, the light within 0.7 FWHM over the light within 2.5 FWHM; `contaminated` divides it by the frame's typical index from the comparison stars and flags a measurement that departs from the object's usual value by more than 5 robust sigma (spread at least 0.02), the comparison stars' shape rule. Such a point was hit by a cosmic ray, blended or spoiled: on a test session the rule flagged 5 of about 260 measurements, each 0.2 to 2 mag off its neighbours, and none where the light was really lower. `ensembleOffsets` gives each frame's magnitude offset from comparison stars measured the same way (the median, over at least three stars, of each star's flux relative to its own median), which removes changes common to the field such as transparency and extinction. A curve is relative: instrumental, corrected or not, never a calibrated magnitude. On synthetic frames the mean flux of a constant source matched its true light within 0.5 %, a doubled source was 0.75 mag brighter, and the stated error matched the scatter.

### 16.7 Crossing Flags

A moving object passing through a star's aperture or sky annulus changes its measured brightness for a few frames. This is the classic false variable. `VariableStarAnalyzer.flagCrossings` sets `CROSSING` on stars near the following. For frame detections the reach is the sky annulus's inner radius (`photometryAnnulusInnerFwhmFactor x` frame FWHM): the aperture and the gap before the sky ring, since the clipped sky median already ignores faint blobs in the ring itself. Tracks and slow-mover footprints reach the outer annulus radius (`photometryAnnulusOuterFwhmFactor x` frame FWHM).

Frame positions (detections, their pixels and track points) are first moved into the master system with the frame's measured registration offset, the same correction the apertures use ([forced aperture photometry](#photometry-6)), so a residual shift does not make stationary stars look like moving objects.

1. **Moving detections.** A detection in a frame that peaks at 5 sigma or more (or is a streak) and is not within `max(maxStarJitter, 0.5 x FWHM)` of any master star (of the detection or the photometry star list) is not stationary. Each of its pixels flags the stars around it in that frame. Fainter detections are left to the per-measurement checks (contaminated shape, isolated outliers), so a sensitive detection profile no longer floods the light curves with flags.
2. **Tracks.** For every frame in a track's time span: where the track was observed, every observed point of that frame is used (a streak can be extracted as several fragments); elsewhere the position is interpolated linearly between the surrounding track points, by capture time when the frame and both points have timestamps (pauses make the cadence uneven) and by sequence index otherwise. This covers frames where the object merged with a star and was not detected. Each point is treated as a segment along its footprint (centre, angle, half of `majorExtent - minorExtent`); a star is flagged when its distance to the segment is within the outer annulus radius plus the point's width (its minor extent for a streak, otherwise the larger of FWHM and minor extent). A point source is a segment of length zero, so it flags a disc; a satellite streak flags a band along its line instead of every star within its length. When a surrounding frame has several pieces, it enters the interpolation as their mean centre weighted by length in pixels (a piece shorter than one pixel weighs one), which for contiguous fragments of one trail is the centre of the whole trail. An interpolated frame takes the shape of one piece: the piece of the nearest observed frame (the earlier one on a tie) whose centre is closest to the interpolated position. Pieces are put in a fixed geometric order first, so the flags never depend on the order of the track's points. The pieces are not merged into one footprint: for a flashing satellite that would mask its whole path in a frame where it was not seen.
3. **Slow-mover candidates.** The maximum-stack footprint covers the whole session, so its pixels flag nearby stars in every frame.

<a id="photometry-7-1"></a>
#### 16.7.1 Contaminated shape

A hot pixel, cosmic ray or faint passing object inside an aperture changes the star's light by a large factor, sometimes in several frames in a row, so the isolated-outlier rule ([light-curve cleaning](#photometry-11-1)) cannot always remove it. It does change the star's shape, which real variability does not.

`VariableStarAnalyzer.flagContaminatedShapes` runs after check B:

1. Per frame, the median concentration index (flux within 0.7 FWHM over flux within 2.5 FWHM) of the clean measurements is the frame's seeing reference.
2. Each measurement's concentration is divided by that reference, and by the star's own median over the active frames, giving its fractional departure. A star needs at least 5 clean measurements on active frames; otherwise none of its measurements is judged.
3. Stars are grouped by their median magnitude on the active frames (about ten groups, at least 30 stars each). The tolerance of a group is the robust sigma of the departures of all its measurements on active frames, at least 2%. Taking it from the group rather than from the star keeps a star contaminated in many frames from widening its own tolerance.
4. A measurement departing by more than 5 tolerances is flagged `CONTAMINATED` and left out of the solve and the scoring.

"Active" means not yet excluded by the registration check or check B, which run before. A frame already excluded therefore cannot move a star's typical shape or widen a group's tolerance, but its measurements are still judged in step 4, so the report shows their contaminated measurements too. Frames that check D or the spatial filter exclude later still contribute; the statistics are not recomputed without them. In a session where fewer than 5 frames remain active at this point, no measurement is flagged; such a session is also too short to be scored.

For faint stars the concentration index is noisy, so a hot pixel a few pixels off-centre can still pass; the aperture gate ([gates](#photometry-11-4)) then usually rejects the star.

<a id="photometry-8"></a>
### 16.8 Readiness Checks

There are three checks, labelled A, B and D. There is no check C in the current implementation.

<a id="photometry-8-1"></a>
#### 16.8.1 Check A: quantisation and floor clipping

- **Quantisation.** If the middle frame has fewer than `linearityMinDistinctLevels` distinct pixel values, the data is 8-bit or heavily quantised. The check is `FAIL`.
- **Floor clipping.** If the median (over frames) share of sky-annulus pixels at zero exceeds `linearityMaxFloorClippedFraction`, negative sky noise was clipped. This happens, for example, when calibrated float data is converted to unsigned 16-bit. Faint-star fluxes are then biased high, and the check is `LIMITED`.

<a id="photometry-8-2"></a>
#### 16.8.2 Registration exclusion

Frames whose `registrationSpread` exceeds `photometryMaxRegistrationSpreadPixels` are excluded. A large spread means the frame is not registered consistently across the field (for example, field rotation or distortion), so forced positions are wrong for some stars.

<a id="photometry-8-3"></a>
#### 16.8.3 Check B: star shape against brightness

**Idea.** In linear data every unsaturated star has the same profile shape whatever its brightness, so the fraction of its flux in a small central aperture does not depend on magnitude. A non-linear stretch, or saturation and roll-off near full well, flattens the cores of bright stars, which then look broader than faint ones.

The concentration index (CI) is `flux(0.7 x FWHM) / flux(2.5 x FWHM)`. An inner radius of 0.7 FWHM is used because at 1.0 FWHM a Gaussian already has 94% of its flux inside and the index barely changes.

Per frame (`PhotometricReadinessChecker.analyzeShape`):

1. Use stars without `EDGE_OR_VOID`, `CROSSING` or `BAD_FLUX` and with `magError <= 0.05` (SNR of about 20 or more). The cut is wide enough that background-limited data, where stars saturate soon above the sky noise, still spans a usable magnitude range; the per-bin noise allowance absorbs the extra scatter of the fainter stars. If fewer than `linearityMinStars` remain, the frame is `INCONCLUSIVE` and is excluded.
2. Sort by magnitude. The **reference CI** is the median CI of the stars ranked between 50% and 90% of the brightness order (the faint half, without the faintest and noisiest tenth). The **faint bound** is the magnitude at the 90% rank.
3. Divide the stars from the brightest down to the faint bound into bins of `max(15, count / 15)` stars. Each bin's tolerance is `linearityMaxConcentrationDrift + 2 x` the standard error of the bin's median CI.
4. Walk towards brighter bins, starting at the faintest bin that still holds stars brighter than the reference ranks (bins wholly inside the reference scatter around it by definition, so they cannot end the walk). The first bin whose median CI departs from the reference by more than its tolerance marks the end of linearity. The **linear limit** is the brightest magnitude of the next fainter bin. If no bin departs, the limit is the brightest star.
5. **Linear range** = faint bound − linear limit. The frame passes when the range is at least `linearityMinRangeMag` and at least `linearityMinStars` stars lie inside it. A failing frame with no departing bin is linear over everything it can measure but too short to verify; its exclusion reason and the session message say so instead of calling it non-linear.

Because only stars up to the 90% rank count, `n` usable stars of distinct magnitude give at most `ceil(0.9 n)` references: 50 usable stars give 45, and 55 are the fewest that give the default 50. Stars tied in magnitude at the faint bound all count. `DetectionConfigRules.minimumStarsForLinearityCheck` computes this bound from the same `LINEARITY_REFERENCE_FRACTION` the check uses, and the star-cap warning uses it ([configuration](CONFIG.md#photometrymaxstars-default-0)). It is a lower bound: the cap selects stars over the whole brightness range, and only the precise, unflagged ones reach this check.

In every evaluated frame, including failing ones, all measurements brighter than the frame's linear limit are flagged `NONLINEAR`. Failing frames are excluded.

Session status:

- `INCONCLUSIVE` if no frame could be evaluated
- `FAIL` if more than `linearityMaxFailingFrameFraction` of the evaluated frames failed
- `LIMITED` if the median linear range is below `linearityMinRangeMag + 1` mag
- `PASS` otherwise

The binned profile of each frame is exported as `PhotometryFrameStat.concentrationProfile`.

<a id="photometry-8-4"></a>
#### 16.8.4 Check D: response against magnitude

Check D runs on the ensemble solution ([star exclusion and the ensemble solve](#photometry-9)). In linear data, a change of transparency scales every star's flux by the same factor, so every star's magnitude shifts by the same amount. The ensemble residuals of a frame therefore do not depend on magnitude. A non-linear response compresses bright and faint stars differently, so the residuals slope against magnitude, and the slope changes as the zero point or sky changes.

Per solved frame, a weighted line (weights `1 / sigma_i^2`) is fitted to residual against `M(i) − median(M)` over the usable measurements. A frame whose slope cannot be fitted (too little magnitude leverage) is `INCONCLUSIVE`, neither passing nor failing. The frame fails when `|slope| > linearityMaxFrameSlope` and `|slope| > 3` standard errors.

Across the session (at least 3 solved frames with a measured slope are needed, otherwise `INCONCLUSIVE`; failing fractions count measured frames):

- The **zero-point range** is the 5th to 95th percentile spread of `Z(j)`. Below `linearityMinZeroPointRangeMag` there is no lever arm, and the zero-point test cannot conclude anything.
- **Slope tracking.** The per-frame slopes are correlated with the zero point and with the frame sky median. A driver "tracks" when `|r| >= linearityMaxSlopeTrackingCorrelation` and the fitted change of slope over the driver's 5–95% range is at least `linearityMaxFrameSlope`. Sky tracking is tested whatever the zero-point range.

The status is `FAIL` if the slopes track the zero point or the sky, or if more than `linearityMaxFailingFrameFraction` of frames fail. Otherwise it is `INCONCLUSIVE` when the zero-point range is too small, and `PASS` when it is not.

Frames that failed are then excluded and the ensemble is solved once more without them. Check D is not repeated on the second solution.

<a id="photometry-8-5"></a>
#### 16.8.5 What the checks cannot see

A pure power-law stretch applied from zero, `f -> f^gamma`, passes all checks. Every star's profile is changed in the same way, so CI does not depend on brightness. Magnitudes become `gamma x m`, which the ensemble model fits exactly. Amplitudes in such data are scaled by `gamma`. `READY` means no non-linearity was detected, not that linearity is proven. Use original, unstretched frames.

<a id="photometry-9"></a>
### 16.9 Star Exclusion And The Ensemble Solve

<a id="photometry-9-1"></a>
#### 16.9.1 Star exclusion

Before the solve, a star is kept out of the ensemble and the scoring when, counting only the frames still active after the registration check and check B (`VariableStarAnalyzer.starExclusions`):

- more than half of its measured frames are flagged `SATURATED` or `NONLINEAR`, or
- its median per-frame SNR (`1.0857 / magError`, main aperture) is below `photometryMinSnr` (when that is above 0); a star with no measurement on those frames has no median and is excluded. After adaptive aperture selection (`chooseApertures`), stars whose median per-frame correlated-sky SNR (`1.0857 / reportedMagError` in their chosen measuring aperture) still falls below `photometryMinSnr` are also marked `NOT_SCORED` before scoring.

Measurements on frames already excluded count neither for nor against a star: check B flags `NONLINEAR` on the frames it rejects as well, and a star's flags there must not exclude it from the frames that remain.

Excluded stars stay in `VariableStarAnalysis.stars` with their flags, magnitude errors and `notScoredReason`. They never constrain the solve, so they have no `meanMag`, and their `deltaMag` values are `NaN`.

A measurement is **usable** for the solve when its star is not excluded, its frame is active, it has a finite magnitude, and none of `SATURATED`, `NONLINEAR`, `EDGE_OR_VOID`, `CROSSING`, `BAD_FLUX`, `CONTAMINATED` or `FRAME_EXCLUDED` is set.

<a id="photometry-9-2"></a>
#### 16.9.2 Model

`EnsembleSolver` implements inhomogeneous ensemble photometry (Honeycutt 1992):

```text
m(i,j) = M(i) + Z(j) + a(j) * x(i) + b(j) * y(i)
```

- `M(i)`: mean instrumental magnitude of star `i`
- `Z(j)`: zero point of frame `j` (transparency, airmass, exposure)
- `a(j), b(j)`: per-frame plane over normalised positions `x, y` in [-1, 1] from the frame centre. This absorbs gradients that change between frames, such as passing thin cloud or a moving gradient. It is fitted only with `photometryFitPlane` and at least 30 usable stars in the frame; otherwise only `Z(j)` is fitted.

Static spatial patterns such as vignetting or missing flats are constant per star, so `M(i)` absorbs them either way.

Every star in the field serves as a comparison star, not a hand-picked few. The solution remains well defined when individual stars are missing from some frames.

<a id="photometry-9-3"></a>
#### 16.9.3 Iteratively reweighted least squares

Initial values: `M(i)` is the median of the star's usable magnitudes, and `sigma_i` is their robust sigma. Then, for up to 15 iterations:

1. **Frame solve.** For each active frame with at least 10 usable stars, solve the 3 x 3 weighted normal equations for `Z, a, b` (or `Z` alone), with weights `w_ij / sigma_i^2`.
2. **Gauge fix.** Subtract the median `Z` and the mean `a`, `b` over solved frames. Without this, `M` and `Z` can trade a constant.
3. **Star solve.** `M(i)` is the `w_ij`-weighted mean of `m(i,j) − Z(j) − a(j)x(i) − b(j)y(i)`.
4. **Reweight.** Each star's own robust residual sigma is compared with the expected sigma, which is the median own sigma of the 50 stars nearest in magnitude. Then `sigma_i = max(own, expected)`, with a floor of 0.001 mag. Point weights are Cauchy weights, `w_ij = 1 / (1 + (r_ij / (3 sigma_i))^2)`.

The loop stops when the predicted correction `Z(j) + a(j)x(i) + b(j)y(i)` has changed by less than 1e-5 mag since the previous iteration at every usable measurement of a solved frame (a frame solved in only one of the two iterations counts as a change). Zero points and plane terms are tested together in magnitudes, so a plane still settling under the reweighting keeps the loop going after the zero points have settled; without a plane the test is the zero-point change. Each frame solve uses the weights of the previous iteration, so a converged correction is stable under its own final weights. After 15 iterations the loop stops anyway and keeps its last result. `Solution` records whether it converged, the iterations run and the last change; telemetry reports this for the final main-aperture fit (`ensembleConverged`, `ensembleIterations`, `ensembleLastChangeMag`) and counts the 0.7, 1.0 and 2.0 x FWHM fits that reached the limit (`apertureSolvesAtIterationLimit`). Reaching the limit is shown in the report and changes no verdict.

A variable star has a large own sigma, so `1 / sigma_i^2` lowers its weight in the frame solve. The variables remove themselves from the reference without having to be identified first. The Cauchy weights also limit the effect of individual bad points that no flag caught. Using `max(own, expected)` stops an unusually quiet star from getting too much weight.

Residuals `m − model` are returned for every finite measurement on a solved frame, flagged or not, so callers can still plot flagged points. Frames that cannot be solved are excluded ("Too few usable stars for the ensemble").

<a id="photometry-9-4"></a>
#### 16.9.4 Spatial frame exclusion

After the initial ensemble solve and exclusion of unsolved frames, `SpatialFrameFilter` divides the normalised field into a 3 × 3 grid. It compares each populated cell's median usable residual with the centre cell. Both cells must contain at least 30 usable stars; an absolute offset of 0.10 mag or more excludes that frame from photometry.

The exclusion happens before response check D. If any frame is dropped, the usable matrix and ensemble are recomputed; check D then runs once on that solution. Readiness, all alternative-aperture solves and final scoring use the filtered frame set. A session with no spatial exclusion keeps its original ensemble solution. The decision uses the main aperture and fixed constants, not a new profile setting.

Frames retain `FRAME_EXCLUDED` flags and per-frame reasons such as `Spatial residual 0.13 mag`. `PhotometryTelemetry.framesExcludedSpatial` counts them separately from other exclusions. This does not remove frames from the main moving-object or slow-mover analysis. A sparse centre or comparison cell cannot be judged by this check, and a fitted plane can absorb smooth gradients; it targets residual spatial differences rather than every possible photometric fault.

<a id="photometry-10"></a>
### 16.10 Verdict

| Verdict | Condition |
| --- | --- |
| `NOT_READY` | Check A `FAIL`, check B `FAIL` or `INCONCLUSIVE`, check D `FAIL`, or fewer than `variableMinFrames` frames still active |
| `LIMITED` | Not `NOT_READY`, and check A `LIMITED`, check B `LIMITED`, or check D `INCONCLUSIVE` |
| `READY` | Otherwise |

`PhotometricReadiness.messages` explains each finding in plain language.

Light curves are built for every star whatever the verdict. `deltaMag` is the main-aperture ensemble residual and `magError` the main aperture's error until scoring chooses the measuring aperture, and the flags include `FRAME_EXCLUDED` for inactive frames. Scoring runs only for `READY` and `LIMITED`. In a `NOT_READY` session every star is `NOT_SCORED`.

<a id="photometry-11"></a>
### 16.11 Variability Scoring

`VariabilityScorer.score` works on the usable residuals of each star. Before scoring, the ensemble is solved three more times, with the 0.7, 1.0 and 2.0 x FWHM apertures, using the same rules. The 1.0 and 2.0 x FWHM solutions are also used by the APERTURE gate.

**Measuring aperture per brightness.** The scored stars are split into 8 brightness ranges of equal size. In each range the aperture whose solution gives the stars (nearly all constant) the smallest median robust scatter is chosen, and the stars of that range are scored on its residuals. Each star's scatter is measured for every aperture on the same measurements: those the main aperture can use and every aperture has, so an aperture cannot look better by lacking difficult points. A star enters the comparison when every aperture has a finite scatter there. The main aperture stays unless another lowers the scatter by more than 3%, and another aperture is eligible only when its smallest radius on the frames used is at least 1.5 px (smaller ones turn the centring errors of undersampled stars into noise; above that, the constant stars' scatter shows any such noise). A star whose chosen aperture lacks a measurement its main aperture has keeps the main aperture; telemetry counts these stars (`apertureMainFallbacks`). Faint stars are limited by sky noise and do best in a small aperture; bright stars keep a larger one. A star of a range that chose another aperture gets that aperture's residuals and errors together, and records it as `apertureFwhmFactor`, with the smallest and largest radius the aperture had on the frames used (`apertureMinRadiusPixels`, `apertureMaxRadiusPixels`; each frame's radius follows its measured FWHM). `meanMag` stays the main aperture's: it is the common brightness scale for the ranges and the magnitude neighbours. The choice is exported as `apertureChoices`, with the same radius range per brightness range, and shown in the report.

<a id="photometry-11-1"></a>
#### 16.11.1 Light-curve cleaning

- A star with fewer than `variableMinFrames` usable measurements is `NOT_SCORED`.
- **Star peaks removed before registration** (`PeakRemovalCheck`, before scoring). Hot-pixel removal replaces a pixel that stands far above its neighbours with their level. On undersampled frames, the peak pixel of a star centred on a pixel looks the same, so the star loses that pixel's light while the sky stays as it was. Dithering moves the stars to other pixels at the next pointing, so the loss lasts one pointing and the light curve shows a brief fading.
  - *Pointings.* Consecutive frames share a pointing while the camera position of the image centre ([`FrameRegistration`](#1-border-drift-diagnostics), from the fill) moves by at most 1 px. A frame without a usable registration starts its own pointing.
  - *Brief fadings and brightenings.* The frames of one pointing that are fainter (or brighter) than the star's median by more than 4 robust sigmas and more than `variableMinAmplitudeMag` form a fading (or brightening).
  - *The one-pixel test.* Each fading or brightening is compared with the star's two nearest pointings that have neither. The change is the reference's mean sky-subtracted cutout minus the episode's, within max(3 px, 2 x FWHM). Its concentration is the largest single-pixel share of the change over the largest single-pixel share of the reference's light. A real change in brightness scales the whole profile and gives about 1; a removed peak gives about 2 to 4. A change counts as concentrated when its concentration is at least 1.8 against every reference.
  - *The session decision.* Noise, cosmic rays and hot pixels make concentrated changes in both directions. The session counts as having had its star peaks removed only when at least 20 fadings are concentrated, and at least 5 times as many as brightenings plus one. Only then are the concentrated fadings flagged `PEAK_REMOVED`: left out of scoring, kept for display, and explained in a readiness message.
  - *Telemetry:* `peakCheckFadings`, `peakCheckConcentratedFadings`, `peakCheckConcentratedBrightenings`, `peakRemovalFound`, `measurementsPeakRemoved`, and `PhotometryFrameStat.peakRemoved` per frame.
  - *Limitation.* Pixel phase differs between pointings, so a real dimming within one pointing whose references caught the star on a sharper pixel position can look concentrated. The check therefore acts only in sessions with the one-sided signature.
- **Isolated outliers.** A point more than 4 robust sigmas from the median is removed and flagged `OUTLIER`, unless a neighbouring usable point deviates by more than 2 sigmas on the same side. A neighbour counts only when the star has no missing measurement on a used frame between the two: deviations either side of a crossing-flagged or contaminated measurement do not keep each other, while a frame left out of the photometry does not separate them. Single-frame events (cosmic rays, hot pixels, satellite glints that were not detected) are dropped. Real dips or flares that span several frames are kept.
- From the cleaned curve: `scatter` (sample standard deviation), `amplitude` (95th minus 5th percentile), and `timeSpanMinutes` (first to last usable mid-exposure Julian date; `NaN` if any usable frame has no timestamp).

<a id="photometry-11-2"></a>
#### 16.11.2 Noise model and scores

The **noise model** is empirical. For each star, `expectedScatter` is the median scatter of the `variableNoiseModelNeighbors` stars nearest in mean magnitude (excluding the star itself). Their robust sigma is the spread. A star with no positive expected scatter is `NOT_SCORED`.

Two scores measure different things:

- **Excess scatter.** `scatterZ = (scatter − expectedScatter) / spread`, with the spread floored at 5% of the expected scatter. This measures how much more the star varies than its peers. `excessScatter = scatter / expectedScatter` is also reported.
- **Stetson J** (Stetson 1996). It is computed over consecutive usable points, using `expectedScatter` as the error of every point. It is large when consecutive measurements deviate in the same direction, which is the signature of a change spread over time rather than random noise. `stetsonJZ` is its robust z-score against the same neighbours, with the spread floored at 0.02.

A star is a **candidate** when both `scatterZ` and `stetsonJZ` are at least `variableScoreSigma` **and** its scatter is at least `variableMinExcessScatter` (default `3.0`) times `max(expectedScatter, localScatter)` (where `localScatter` is the median scatter of up to 20 nearest `CONSTANT` stars of similar brightness `±0.75 mag` within `max(500 px, 3 × variableLocalRadiusPixels)`, when at least 5 exist). Otherwise it is `CONSTANT`. Requiring both scores rejects noisy stars with uncorrelated scatter (high scatter, low J) and slow drifts that are too small to matter (high J, low scatter); the excess-scatter and local noise floor prevents marginal or locally noisy stars from being flagged when peers or neighbours are nearly as noisy.

<a id="photometry-11-3"></a>
#### 16.11.3 Systematic responses

Before the gates run, `SystematicsContext` measures how every scored star responds to five per-frame **drivers**:

| Driver | Series |
| --- | --- |
| zero point | `Z(j)` |
| FWHM | measured frame FWHM |
| sky | the star's own local sky level |
| x offset, y offset | registration offset |

A star's response to a driver is `|slope of its light curve against the driver| x` the driver's 5th–95th percentile range. This is the magnitude change that the driver accounts for over the session. For each candidate magnitude, the typical maximum response is the 99th percentile among the 200 `CONSTANT` stars nearest in magnitude.

<a id="photometry-11-4"></a>
#### 16.11.4 Gates

Each candidate is tested against eight gates:

| Gate | Fails when | Guards against |
| --- | --- | --- |
| `DATA` | Fewer than `variableMinFrames` usable points after outlier removal, or (with timestamps) a time span under `variableMinSpanMinutes` | Too little data to see a change |
| `AMPLITUDE` | Amplitude below `variableMinAmplitudeMag` (`variableLimitedMinAmplitudeMag` in a `LIMITED` session), or below `variableAmplitudeNoiseFactor x max(expectedScatter, localScatter)` | Statistically significant but tiny or locally noisy changes |
| `PERSISTENCE` | The longest run of consecutive points deviating on the same side by more than `1.5 x max(expectedScatter, localScatter)` is shorter than `variableMinPersistenceFrames` | Short events, a few bad frames |
| `SPLIT_HALF` | The correlation between the first and second points of consecutive non-overlapping pairs is below `variableMinSplitHalfCorrelation` | Noise; white noise gives about zero |
| `APERTURE` | On the frames where the scored, 1.0 x and 2.0 x FWHM curves are all finite, the slope of (2.0 x − 1.0 x) against the scored curve, `aperturePatternDifference` (0 when the apertures agree, −2 for opposite curves, −0.5 when the large aperture shows half), exceeds `variableMaxApertureAmplitudeDifference` in size and 2 of its regression standard errors (`aperturePatternDifferenceError`, from the residual scatter of the difference curve, which includes noise the overlapping apertures share); or it cannot be measured | Light from a neighbour leaking in, opposite or shifted aperture curves, or a wrong position. Real variability is the same in every aperture |
| `SYSTEMATICS` | See below | Changes caused by seeing, transparency, sky or registration |
| `LOCAL` | Fewer than 3 sufficiently precise comparison stars (including other candidates) are found within `variableLocalRadiusPixels`, or, in a sparse field, within 3 times that radius; or the median absolute correlation with the nearest 10 of them exceeds `variableMaxLocalCorrelation` and they also carry at least 30% of the candidate's pattern (median regression slope of their residuals on the candidate's, `localSharedFraction`). References are selected by their expected scatter, no larger than the greater of the candidate's expected scatter and its amplitude divided by `max(1, variableAmplitudeNoiseFactor)`. Selecting only quiet stars would remove the strongest evidence when a local fault makes neighbouring stars candidates too. A systematic shifts neighbours by about the same amount; a faint copy (light from a bright variable leaking into a neighbour's aperture) or a slight common trend correlates without sharing the amplitude | A local pattern the plane term cannot model (a dew patch, a local gradient) |
| `LINEARITY` | A measurement of the star on a frame without `FRAME_EXCLUDED` is flagged `SATURATED` or `NONLINEAR`, usable or not | Stars that come near the linear limit, for example when they brighten |

**SYSTEMATICS** runs two tests for each driver. The gate fails if either test fails for any driver:

1. **Frame to frame.** The correlation between consecutive differences of the light curve and of the driver exceeds `variableMaxSystematicsCorrelation`. A blend that leaks with seeing jumps whenever the FWHM jumps and fails here, whatever the size of the change. A smooth real variable barely changes between consecutive frames, so it does not correlate here.
2. **Trend.** The raw correlation exceeds `variableMaxSystematicsCorrelation` and the star's amplitude is at most `variableSystematicsResponseFactor` times the typical maximum response of constant stars. Raw correlation alone is not enough to fail a star. Any variable that brightens or fades steadily correlates with any steady drift in the session, such as airmass changing the zero point. The star fails only when such a drift could plausibly have produced its change.

`maxSystematicsSource`, `maxSystematicsCorrelation`, `maxFrameToFrameSystematicsCorrelation` and `systematicsLimitMag` record the details.

<a id="photometry-11-5"></a>
#### 16.11.5 Tiers

| Tier | Meaning |
| --- | --- |
| `HIGH_CONFIDENCE` | Candidate, every gate passed |
| `POSSIBLE` | Candidate, exactly one gate failed |
| `REJECTED` | Candidate, two or more gates failed |
| `CONSTANT` | Did not reach `variableScoreSigma` on both scores |
| `NOT_SCORED` | Excluded star, too few measurements, no noise model, or session not ready |

`VariableStarAnalysis.candidates` holds the `HIGH_CONFIDENCE`, `POSSIBLE` and `REJECTED` stars, best tier first, then by descending `scatterZ`. `highConfidenceCandidates()` returns the first tier only. `failedGates` lists the gates each candidate failed, in the order of `VariableStarAnalysis.GATE_NAMES`.

**Brief and fast variation.** A change must last about `variableMinPersistenceFrames` consecutive frames (5) to pass `PERSISTENCE`, so briefer dips and flares are at best `POSSIBLE`, and a change in one frame is removed as an outlier. Variation that alternates within three or four frames gives a negative Stetson J and does not become a candidate. These statistics favour persistent, positively correlated variation; a separate brief-event or fast-variation search is not implemented.

<a id="photometry-12"></a>
### 16.12 Outputs

Frame/light-curve indexing, result fields, candidate ordering and telemetry ownership are documented in [PIPELINE.md](PIPELINE.md#photometry-outputs-and-indexing). `deltaMag` is positive when fainter; timestamps are mid-exposure Julian dates. Disabling the stage returns verdict `NOT_RUN`.

<a id="photometry-13"></a>
### 16.13 Fixed Constants

These values are in the code and are not configurable:

| Constant | Value | Where |
| --- | --- | --- |
| Saturation pile-up tolerance / minimum pixels | 0.1% of frame max / 5 | `PhotometryStarSelector` |
| Saturation level without pile-up | 0.95 x 65535 | `PhotometryStarSelector` |
| Registration allowance in selection margin | 2 px | `PhotometryStarSelector` |
| Bright-neighbour flux ratio | 0.1 | `PhotometryStarSelector` |
| Photometry star list: seed / grow sigma / minimum pixels | 3 / 2 / 3 | `VariableStarAnalyzer` |
| Largest aperture contamination by neighbours | 2% | `PhotometryStarSelector` |
| Crossing detection minimum peak | 5 sigma | `VariableStarAnalyzer` |
| Aperture choice: ranges / minimum gain / smallest actual radius | 8 / 3% / 1.5 px | `VariableStarAnalyzer` |
| APERTURE gate significance | 2 standard errors | `VariabilityScorer` |
| Local gate: minimum shared share / widest radius | 30% / 3 x `variableLocalRadiusPixels` | `VariabilityScorer` |
| Selection grid | 8 x 8 | `PhotometryStarSelector` |
| Stars for FWHM and offset | 50, skipping the brightest 10%; minimum 5 | `ApertureMeasurer` |
| Moment window | max(3, 1.5 x extraction FWHM) | `ApertureMeasurer` |
| CI radii | 0.7 and 2.5 x FWHM | `ApertureMeasurer` |
| Gate apertures | 1.0 and 2.0 x FWHM | `ApertureMeasurer` |
| Sky clipping | 3 passes, 3 sigma, minimum 10 pixels | `ApertureMeasurer` |
| Floor share treated as void | 50% of annulus | `ApertureMeasurer` |
| Check B star error limit | 0.05 mag | `PhotometricReadinessChecker` |
| Check B reference ranks | 50%–90% | `PhotometricReadinessChecker` |
| Check B bins | max(15 stars, count / 15) | `PhotometricReadinessChecker` |
| Check B bin noise allowance | 2 standard errors | `PhotometricReadinessChecker` |
| Check D slope significance | 3 standard errors | `PhotometricReadinessChecker` |
| `LIMITED` linear-range margin | 1 mag | `VariableStarAnalyzer` |
| Mostly non-linear star | more than 50% of measurements | `VariableStarAnalyzer` |
| Shape check threshold / spread floor | 5 tolerances / 2% | `VariableStarAnalyzer` |
| Shape check groups / minimum stars per group / minimum measurements per star | 10 / 30 / 5 | `VariableStarAnalyzer` |
| Ensemble minimum stars per frame / for plane | 10 / 30 | `EnsembleSolver` |
| Spatial grid / minimum stars per compared cell / offset limit | 3 × 3 / 30 / 0.10 mag | `SpatialFrameFilter` |
| Ensemble iterations / convergence | 15 / 1e-5 mag | `EnsembleSolver` |
| Ensemble sigma floor / noise neighbours / Cauchy scale | 0.001 mag / 50 / 3 sigma | `EnsembleSolver` |
| Outlier / support threshold | 4 / 2 robust sigma | `VariabilityScorer` |
| Persistence threshold | 1.5 x expected scatter | `VariabilityScorer` |
| Scatter / J spread floors | 5% of expected / 0.02 | `VariabilityScorer` |
| Systematics neighbours / percentile | 200 constant stars / 99th | `VariabilityScorer` |
| Local gate stars / minimum | 10 / 3 | `VariabilityScorer` |

<a id="photometry-14"></a>
### 16.14 Limitations

- **Single session, instrumental magnitudes.** There is no catalogue cross-match, no colour or extinction terms, and no transformation to a standard system. Amplitudes are differential within the session.
- **Variability must show within the session.** A star that changes on timescales much longer than the session looks constant. A star that changes only during the gap between sessions is not visible at all.
- **Crowded, bright and edge stars are not measured.** A variable whose neighbours add more than 2% light to its aperture, one saturated in the master stack, or one whose sky ring reaches outside the session data area is never selected.
- **Power-law stretches are not detected** ([what the checks cannot see](#photometry-8-5)).
- **`magError` is a lower bound** (sky noise, including the measured noise neighbouring pixels share). Scoring uses the empirical `expectedScatter`; it is not a calibrated uncertainty on the measured amplitude.
- **Candidates are not confirmed variables.** Even `HIGH_CONFIDENCE` candidates should be checked against the images and a variable-star catalogue.
- **Aperture agreement assumes white noise.** The APERTURE gate's standard error treats successive frames as independent; noise correlated in time, for example from seeing changes, makes a difference look more significant than it is. A real variable blended with a neighbour that dilutes it in the large aperture can fail.
- **Usable-point adjacency can bridge gaps.** Persistence and serial statistics do not prove a state continued through missing observations.
- **Saturation is estimated heuristically.** Similar unsaturated maxima can resemble a clipping pile-up; there is no caller-supplied saturation limit.
- **Reference counts have different meanings.** Check B's default 50 references are counted inside its retained brightness range. An ideal selected sample needs at least 55 before further exclusions; selecting exactly 50 cannot satisfy that default check (VS-9).

These are limitations of the current implementation. The remaining proposals are listed in [FEATURE-REQUESTS.md](FEATURE-REQUESTS.md); closing a proposal does not change the documented behaviour. Earlier crossing-coordinate, timestamp/fragment interpolation and undefined-response findings are implemented fixes, not open proposals.

## 17. Output Assembly

The engine assembles stacks, masks, the data area, retained-frame detections, tracks, anomalies, camera-fixed/common-motion groups, residual candidates and optional photometry into `PipelineResult`. The maximum stack is shared with the slow-mover analysis. The field inventory, aliases, light-curve indexing and ownership are in [PIPELINE.md](PIPELINE.md#jtransientenginerunpipeline).

## 18. Runtime Diagnostics

The engine records non-overlapping elapsed wall time for major phases, plus tracking substep timing. Parallel worker CPU time is not summed. Engine time excludes application loading, Auto-Tune and report export. [PIPELINE.md](PIPELINE.md#timing-and-frame-exclusion-telemetry) defines timing fields and exclusions; its [progress contract](PIPELINE.md#progress-reporting) defines listener ranges. Diagnostics remain behind the debug switches.

<a id="auto-tuning"></a>
## 19. Auto-Tuning

JTransient supplies a measured, calibrated tuner (`CalibratedAutoTuner`). It takes a base config and a profile, and returns an `AutoTunerResult`; signatures, reusable calibration and fallback contracts are in [PIPELINE.md](PIPELINE.md#calibratedautotunertune).

Profiles are `LOW`, `MEDIUM`, `HIGH` and `MAXIMUM`. `AutoTuneProfile.parse(...)` also accepts conservative, balanced and aggressive as aliases for the first three. The current methods are described here; the configurable detection fields/defaults are documented once in [CONFIG.md](CONFIG.md).

<a id="calibrated-auto-tuning"></a>
### 19.1 Calibrated tuning

#### Idea

Instead of scoring proxies, the calibrated tuner tries a grid of settings on crops of the session's own frames and measures, for each combination:

- **false positives**: detections that a setting would report although nothing is there
- **sensitivity**: how many faint objects of known brightness it would find
- **mask coverage**: how much sky the star mask hides

Each profile is a false-positive budget per megapixel per frame. The budget counts false single-frame detections, not what a user finally sees (tracks, anomalies and residual candidates); a run within budget can still show a few false tracks. Among the combinations within budget, the tuner takes the one that recovers the most synthetic sources (near-ties go to the one that keeps more bright sources). A more permissive profile can therefore never be less sensitive.

| Profile | Budget (false positives per MPix per frame) |
| --- | --- |
| `LOW` | 0.05 |
| `MEDIUM` | 0.4 |
| `HIGH` | 1.5 |
| `MAXIMUM` | 3.5 |

Because the budget is per megapixel per frame, the number of false detections a profile allows grows with the sensor size and the number of frames. On a 61-megapixel sensor with 33 frames, `MAXIMUM` allows several thousand; it is meant for small sensors and targeted searches.

#### Tuned values

One calibration measures all profiles. `configFor(...)` applies a chosen profile to a base-config clone without repeating the measurement. The calibrated tuner supplies per-frame sigma/grow/minimum pixels, master sigma/grow/minimum pixels, mask overlap and measured jitter; other fields retain their base values. The API/result contract is in [PIPELINE.md](PIPELINE.md#calibratedautotunertune).

#### Preparation

1. **The frames detection keeps.** The tuner applies the pipeline's own frame selection to its frames (registration, quality measured without the excluded areas, the session's outlier rules) and measures only on the frames a detection run would keep, so its reference stacks are built from the same frames as the run's. At least 5 kept frames are needed. A caller whose frames were already chosen from a larger session's kept frames turns this off (`Options.selectFrames`), because the rules would otherwise judge the frames against the subset instead of the session.
2. **Crops.** The frames are cut into square crops of up to 1024 px: the centre and four corners on ordinary frames, an even grid of up to 4 x 4 on large ones. The border kept clear of the frame edges is the measured drift padding plus 50 px (between 50 and 200 px). Crops outside the intersection of usable-frame coverages are dropped. Where crops overlap, each searchable pixel is counted in one crop only, excluding the 3 px crop search margin. With [excluded areas](#excluded-areas) (`Options.excludedAreas`), the crops stay where they are and measure without them, as detection does: the areas are fill in the crop copies and holes in each crop's data area, so the sky, the noise and the stars are measured without them, no object in or within 3 px of them is counted, the rates are per remaining pixel, and no artificial star is placed there. A crop more than half inside the areas is dropped.
3. **Measurement frames.** Ten frames, evenly spaced; small sensors use more (up to 40) so that about 30 megapixel-frames are measured.
4. **Star size and jitter.** The star FWHM is the [star width](#star-width) of bright, isolated stars (the core width from the area above half the peak; second moments would include the wings), measured on up to 400 stars of the measurement crops. The per-star values come in whole-pixel steps; the star size is the mean of their middle half, which moves gradually with the sample where a median would jump a whole step. The tuned settings carry it as `starFwhmPixels` (0 when no star could be measured, so the run measures its kept frames), and the frame selection in step 1 measures the frames' own width whatever the base settings say. The residual registration jitter is measured from master-to-frame star distances.
5. **Three images per crop-frame:** the real frame; a negative image `2 x master - frame`, which has the noise of a frame but no real objects; and a copy with synthetic stars injected (see below).
6. **Streak pass.** A more sensitive extraction (2.5 / 1.5 sigma) of each real crop joins the fragments of faint satellite or meteor trails into elongated objects. Detections within one FWHM of such a streak (lying mostly outside the star mask) are treated as real objects, not false positives.

#### The settings grid

- Detection sigma 2.5 to 6.0; grow sigma = detection sigma minus 0.75 or 1.25.
- Minimum pixels: 0.3, 0.5, 0.75, 1, 1.5, 2 and 3 times the star core area (pi x (FWHM/2)^2), at least 3 and at most 15 pixels (`MAX_MIN_PIXELS`). Without the upper limit, wide stars would lead to sizes of 25 pixels and more, which reject small faint movers.
- Master sigma 1.5 to 5.0; master grow = master sigma minus 0, 0.5 or 1.0; master minimum pixels 3 or 0.25, 0.5 and 1 times the core area. The star mask is grown by max(1, round(jitter / 2)) px, and its stars are found in the pipeline's two passes (one sky level, then the local sky), both as in the pipeline.
- Veto overlap 0.5, 0.65, 0.75, 0.85 and 0.90.

Settings that already drown in noise before any veto are skipped. Crop evaluation uses the pipeline's extraction, master-star and star-mask routines. It does not execute the downstream linkers, anomaly/residual stages, slow-mover branch or photometry.

#### What is measured

**False positives**, per megapixel per frame:

- **noise**: detections in the negative image that survive the veto
- **star leakage**: real-frame survivors that touch the star mask; or reappear within the recurrence radius (max(1.5 px, jitter)) in another frame, on the sky or on the sensor (hot pixels move with the drift across registered frames; the sensor test only applies between frames whose drift differs); or lie within one FWHM of a star and reappear beside it in another frame
- **real-frame excess**: real-frame survivors above the lowest rate any setting reaches (faint stars visible only in better frames, seeing residuals and similar artefacts)

The false-positive figure is the larger of noise + leakage and the real-frame excess. A cautious estimate, (count + 1) / measured area, is compared with the budget. A budget smaller than one event over the measured area cannot be confirmed; it is relaxed to "no events".

**Sensitivity (the artificial star test).** On in-memory copies of the crops, the tuner injects Gaussian stars shaped like the session's measured stars, 12 per brightness level per crop-frame, at known positions at least 30 px inside the crop and peak SNR 2, 3, 4, 5, 6, 8, 10 and 15. For each combination it counts the injected stars that are detected near their position and survive the veto. This gives the completeness per level, the recovered fraction (mean over levels), the bright recovery (SNR 8 and above) and SNR50, the peak SNR at which half are found. The injected stars never reach the input files or the pipeline run.

#### Reading the report

The telemetry report lists the measurement area, the star FWHM and jitter, skipped settings and crops, the choice for every profile with its measurements, the best setting per detection sigma, the completeness curve of the chosen setting, and the final configuration.

#### Known limitations

- The injected stars are static point sources. A slow mover whose path crosses faint stars included only in a deep mask can be vetoed in many consecutive frames; the tuner cannot foresee that for a particular path.
- Diffuse objects such as comets are not represented by the injected stars, so the cost of a deep mask for them is underestimated.
- Runtime depends on image dimensions, crop/frame counts, the search grid and hardware; old session timings are not a performance guarantee.

### 19.2 Limits and intended use

The tuner provides a starting extraction configuration for a subsequent full pipeline run. It does not link tracks, run slow movers or photometry, export `PipelineResult`, or guarantee an optimum for every frame/downstream stage. False-positive budgets count surviving single-frame detections, not final false tracks or anomalies. Negative controls can retain structural residuals under changing seeing. Review telemetry and downstream results.

## 20. Design Decisions And Future Work

[FEATURE-REQUESTS.md](FEATURE-REQUESTS.md) records algorithm proposals, deferred limitations and maintainer decisions, including the declined ones. Public entry points are in [PIPELINE.md](PIPELINE.md) and field defaults in [CONFIG.md](CONFIG.md).

<a id="faint-mover-search"></a>
## 21. Experimental Faint-Mover Search

With [`faintMoverMode`](CONFIG.md#faintmovermode-default--1-from-the-older-switches) point or both (point is the default), `FaintMoverSearch` looks for point-like movers too faint for the single frames by digital tracking: the kept frames are shifted along trial motions and added, so a mover's light adds up while the noise averages down. It runs after residual analysis and before photometry, so it can mask the run's streaks and recognise its moving tracks. Its candidates are a separate list, `PipelineResult.faintMoverCandidates`, strongest first; no track, anomaly or other result changes. A candidate is unverified: its score is empirical, not a calibrated significance.

**Method reference.** [Heinze, Metchev & Trollo (2015), AJ 150, 125](https://doi.org/10.1088/0004-6256/150/4/125) describes constant-velocity digital tracking, motion-grid spacing constrained by image blur, and verification in separate time subsets. These are the shared methodological contributions; the residual preparation, empirical scoring and selection rules below describe this engine's implementation. The paper's survey performance does not establish this engine's sensitivity.

**Frames and times.** Every kept frame needs a capture time; mid-exposure times are used. A gap of over 120 minutes between consecutive kept frames separates sessions, since one constant motion does not hold across nights, and only the session with the most frames is searched (`framesOutsideSession` counts the others). At least 8 frames are needed.

**Search domain.** The star size is the session's [star width](#star-width), as for the [faint-streak search](#135-faint-streak-search). Motions range from `faintMoverMinDisplacementFwhm` FWHM over the session to the fastest motion, on a square grid whose step is the FWHM divided by the largest time from the session's mean mid-exposure, so that half a step moves the end frames by at most half the FWHM. The data area is searched in tiles of 512 px, each read with a margin for the largest shift.

**Fastest motion.** With `faintMoverAutoMaxSpeed` off, or for frames without exposure times, it is `faintMoverMaxSpeedPixelsPerMinute`. On (the default), the run chooses it: 2 star widths per median exposure, the fastest a mover stays point-like at, lowered to 90 % of the first pass's motion limit on the compute path in use (100,000 on the CPU, 400,000 on a GPU), then until one tile's work fits in a quarter of the heap (`tileBytes`), then until the search should finish within 80 % of the time left in `faintMoverMaxSeconds`. For the time, the tile nearest the image centre is prepared and its first pass run on a warm-up and then on an evenly spread sample of the motions (2 % on a GPU, 1 % on the CPU, at least 256). On a GPU a second sample of twice the motions separates each motion's cost from the tile's fixed cost, such as copying its frames to the device; the first passes of the workers share the device, so their times add up. On the CPU the same sample then runs on as many workers at once as the heap allows at the slowest speed the time limit may choose: the first pass is limited by the memory bandwidth, so the computer does only P tiles' worth of work at once, and with W workers each tile takes max(1, W / P) times as long as alone. At a slower motion, preparation scales with the tile's area including its margin, the first pass also with the motions and the coarse frames, both take 20 % longer for refinement and memory management, and the tiles are divided among the workers the heap allows. The time step never goes below `faintMoverMaxSpeedPixelsPerMinute`. Each step lowers the speed to the largest that fits, to 0.001 px/min; the telemetry says which step set it (`maxSpeedLimit`) and the estimated time.

Each trial path samples the tile's surrounding halo across all searched exposures. The margin covers the allowed motion, coarse-grid refinement and PSF/review support, so samples remain available when the path crosses into a neighbouring tile within the usable image. This geometric coverage does not make scores spatially uniform: background/noise normalisation and stack-noise calibration are tile-specific, so nearby reference positions in different tiles can receive different empirical scores.

**Residuals.** Per tile and frame:

1. the frame minus the static field scaled to the frame's transparency (see **Clouds** below);
2. minus its local background: a 41 px running mean of the residual clipped to 3 robust sigmas about its centre, over unmasked pixels (the sky level changes during a session);
3. divided by the residual's robust sigma and clipped to ±5, so that one exceptional pixel or frame cannot dominate, then multiplied by the frame's weight, its transparency over that sigma (root mean square 1 over the tile's frames);
4. set to zero where masked: outside the data area or registration fill in any frame (grown 4 px), star cores of the median stack (more than 8 sky sigmas above the tile sky or the local background, grown 3 px), and in its own frame each of the run's streaks (normal streak detections, faint-streak search candidates and streak-track detections), grown by one FWHM;
5. filtered with a Gaussian of the star size. Filtering commutes with whole-pixel shifts, so adding shifted filtered residuals gives the filtered stack of each motion.

**Clouds.** A frame through thin cloud shows only part of every star's light. Subtracting the plain median stack leaves the faint stars and galaxies in the clear frames' residuals and takes them out of the cloudy ones; in a night with a cloudy hour, that difference changes in blocks of time, which slow paths collect. On a test night whose transparency went from 1 to 0.07, the search reported 1,000 candidates (the cap), 626 slower than 0.1 px/min, nearly all on faint static sources. On that night the correction below leaves 4. So `FrameTransparency` measures each kept frame's transparency a_k against the median stack once per run, and when the spread of the a_k (standard deviation over median) exceeds [`faintMoverCloudSpread`](CONFIG.md#faintmovercloudspread-default-022) (0.22) the search allows for clouds; below it, the residuals are prepared exactly as without the correction, which costs 1.2 to 2 times the search time on large sessions. The transparency is the median ratio of the aperture fluxes (1.5 FWHM, sky from an annulus at 3 to 5 FWHM) of up to 300 bright, unsaturated, isolated stars of the stack (peaks over 50 sky sigmas and below half its brightest value), with at least 10 stars; otherwise a_k is 1. Per tile, each residual is the frame minus a_k times the median stack, and then the frames' own estimate of the static field replaces the median stack: per pixel, its difference D from the median is the mean of (residual − centre) / a_k weighted by a_k² / σ_k², first over the frames within 5 σ_k of the median stack (D = 0), then over those within 3 σ_k of that estimate, and each residual loses a_k × D (`refineReference`, in parallel over the tile's pixels). The median stack scaled alone is not enough: its own noise, subtracted in proportion to a_k, becomes a pattern that changes with the cloud. Clipping about the median stack first keeps a bright mover, far from it in a few frames, out of D, so it leaves no ghost in the other frames. The frames are then weighted by a_k / σ_k, since a mover is dimmed by the cloud as much as the stars. `FaintMoverSearchTelemetry` records the range (`transparencyMin`, `transparencyMax`), the spread (`transparencySpread`) and whether clouds were allowed for (`cloudCorrection`). The limit comes from measurements: clear sessions had spreads of 0.006 to 0.043, sessions with haze or a long night's extinction up to 0.21, all without false candidates; on a clear night with a block of 30 % of its frames dimmed, false candidates appeared from 0.24 and grew to 695 at 0.49, and the correction left only the real ones. Seeing that changes during the night is not corrected: the wings of bright stars then leave residuals just outside the star cores (on a test night whose stars went from 7–11 px to 5.5 px wide, 99 of the 151 candidates left lay within 20 px of a bright star, against 4 % of random places).

The local background uses the same unmasked pixel counts for every exposure of a tile. The Gaussian pass works across contiguous pixels in each row, keeping the order of additions for each pixel.

When the heap permits only one active tile, the caller searches the tiles in order and the worker pool can prepare separate exposures within each tile. After the shared masks and counts are ready, up to eight workers use separate scratch buffers within the available heap budget. The time estimate uses this preparation when its sample also has one tile worker.

#### Experimental short-trail search

With `faintMoverMode` trail or both, a search for 2–6 stellar FWHM of motion during a median exposure runs; with both, it runs after the point search on the same kept frames, star width, masks and tracks, with its own candidates (`PipelineResult.trailedFaintMoverCandidates`), telemetry (`trailedFaintMoverSearchTelemetry`) and limits, and a failure of it leaves the point result. The engine gives each search a copy of the settings with its own mode (`FaintMoverSearch.trailSearch`). It prepares every exposure once in parallel against the common reference and mask. The coarse search shares these planes across spatial tiles, using 2×2 bins for a measured FWHM of at least 3.5 pixels (or down to 2.0 pixels when an unbinned cube would exceed the heap share). Its polar velocity grid keeps perpendicular steps at the point-like `coarseStep` while widening radial steps with each ring's per-exposure trail length. Each trial stack has a small border for the line taps. Velocity-dependent reads from the shared planes replace per-tile exposure halos. Before choosing the strongest motion at each pixel, the search scores its line in the direction of motion with the length given by the median exposure and a normalization for the shared Gaussian filter. The OpenCL scorer caches compiled binaries, uploads Morton-ordered shift tables and line descriptors with uncovered pixels encoded as `NaN` across 1–4 resident exposure banks, and runs a 32×8 local-memory blocked kernel with a simple fallback; Java handles cubes that exceed the resident layout or the device's 75% VRAM budget in parallel across workers.

Native refinement rebuilds only the regions around the provisional trajectory in parallel, with the original frames' normalization, exposure-specific line lengths, trail-aligned velocity steps, and the binned-to-native Gaussian noise scale factor. It checks support on the line samples and applies the half-session and few-frame checks. The stationary and camera-fixed comparisons use the shared coarse planes. The score is empirical, and the experiment uses the current minimum score as a control. Surviving candidates carry the `trailed` flag together with bounded per-frame native residual cutouts and half-session score stacks under the shared 64 MiB review budget.

**Star cores on a gradient.** A gradient or nebulosity can raise the tile-wide threshold and leave faint star cores exposed. The additional local rule measures the median stack against a 41 × 41 px running mean, clipped in two passes. The first pass clips to 3 robust sigmas around the tile sky. The second clips around the first mean, using the robust spread about that mean. A pixel qualifies as a core when it exceeds the second local mean by more than 8 robust sigmas and its full window lies within the processed tile area, clear of registration fill. The tile-sky rule still covers bright extended light, and both sets of cores use the same growth. Where a faint mover passes a star, the mask can remove part of the mover's signal before Gaussian filtering.

**Score and peaks.** A motion's score at a position is its stack over the robust spread of such stacks in the tile (taken at a motion halfway through the speed range). Pixels outside the image or the data area hold 0, so where that motion's path leaves the data, as at most positions of a tile at the image edge, the sampled stack has fewer frames and spreads less; each sample is therefore scaled to a stack inside the data (its sum over the square root of the frames inside times all frames), and paths with fewer than half the frames inside are left out. Without this, edge tiles measured too low a noise: on three reference sessions whose last tile row or column is thin, a search to 4.5–8 px/min reported 8 to 54 false candidates there, all gone with the scaling, while a wide-field test session kept its 10 catalogue matches. The coarse search keeps each position's best motion; local maxima within 6 px that reach 0.7 × `faintMoverMinScore` are refined on a grid four times finer, one coarse step to either side and within 2 px, but never below the slowest motion, and must then reach `faintMoverMinScore`.

**Cheaper coarse search.** `faintMoverSearchSpeed` sets how much the coarse search may reduce what it adds. Refinement and every check below always use each searched frame's full-resolution residuals, so a candidate's score and checks mean the same at every speed; a cheaper coarse search can only miss candidates.

| Speed | 2 × 2 pixels added when the star size is at least | Consecutive frames added while the fastest motion moves at most |
|---|---|---|
| 0 normal | never | never |
| 1 fast (default) | 3.5 px (binned stars at least 1.75 px wide) | 0.65 star sizes (no frame more than a third of a star size from the group's path) |
| 2 faster | 2 px (binned stars at least 1 px wide) | 1.3 star sizes |

With binning, local maxima are taken within 3 binned pixels, and each one's refinement starts at the full-resolution pixel of its bin, or of a one-pixel border around it, with the largest stack along its coarse motion. Each group of frames is shifted for its mean time, and coarse scores use the robust spread of the group stacks. When neither reduction applies, the coarse search is the full one with unchanged results. `searchSpeed`, `coarseBin` and `coarseFrames` in the telemetry say what was used.

The reductions lose some signal at the fastest motions before refinement, which the 0.7 × `faintMoverMinScore` margin mostly absorbs. On two wide-star sessions of 115 and 166 frames, the fast speed missed about one in 50–100 recovered synthetic movers, each close to the score or stationary limit. On a 106-frame session with 2.35 px stars, the faster speed found every synthetic mover the normal one found, but missed its one real candidate, which was close to the score and half-session limits.

**Checks.** A refined peak is reported only when:

1. *each testable half of the session supports it.* The first and second half of the frames (in time) are stacked along its motion and must each reach 3 on the full-stack scale, normalised by the count of unmasked path centres. Masks are zeroed before PSF filtering; that filtering can spread neighbouring residual signal into a masked centre, and the half stack sums those processed samples too. A half with fewer than a third of its frames (at least 3) unmasked cannot be tested, as when the path crosses a bright star; at least one half must be tested.
2. *a few frames do not carry it* (with `enableFaintMoverFrameLimit`, on by default). Each frame's contribution along the motion is capped at the path's median unmasked frame plus 3 frame noises (a frame's noise is the stack noise times √n), and the capped score must still reach `faintMoverMinScore`. A faint mover is about equally faint in every frame, so the cap rarely touches it; a residual that a run of frames shares, such as faint star tails past the star mask during a gust of wind or a mount movement, loses most of its score. A residual spread over about a third of the frames or more is not stopped. The telemetry counts these as `rejectedFewFrames`.
3. *the stationary comparison passes.* Its score exceeds the best stationary stack within 4 px by at least 2.
4. *the camera comparison passes when available.* Each frame is read where its [registration](#1-border-drift-diagnostics) puts one camera pixel, within 4 px of the median camera position of the peak's path. The score must exceed that camera-fixed stack by at least 2, and the camera-fixed stack must stay below half the score. A hot pixel or defect adds up best at one camera position; it can add up along a straight sky path only partly, when the frames moved steadily. Needs usable registrations for at least `max(8, ceil(searchedFrames / 2))` frames; otherwise this comparison is unavailable and does not veto the peak.
5. *it is not a duplicate, a tracked object or a side lobe.* A weaker peak within 2.5 FWHM and 1.5 coarse steps of another repeats it (neighbouring tiles). A peak whose path passes a point track's timed detections within 2 FWHM (median) is removed as a track match. A peak whose path comes within 2 FWHM of a point track's detection, or of a peak at least twice as strong, at the same time in any frame is removed as a possible single-frame side lobe. These proximity checks are selection heuristics, not proof of physical identity.

<a id="faint-mover-validation"></a>

Each candidate carries its position at the session's mean mid-exposure time, its motion, its score, half scores (NaN when a half cannot be tested), stationary and camera-fixed scores and a 31 × 31 px cut-out of its filtered stack. `PipelineTelemetry.faintMoverSearchTelemetry` records the search domain and, in order, how many peaks each check removed; the text report shows them.

**Bounded review evidence.** After a peak passes the tile's score and artifact checks, small residual rectangles are copied while that tile is resident. A run-owned, synchronized 64 MiB review pool prioritises stronger peaks using deterministic score/position/motion/tile ordering. Global candidate selection remains unchanged and transfers only selected candidates' evidence; no full tile or input image is retained. A path whose rectangle, with 35 pixels of context, fits in 256 pixels per side and 128 × 256 × 256 pixel-frames shares one rectangle; a longer path gets a 71 × 71 square per frame centred on its scoring-path sample (`followsPath`), with NaN outside the image or the tile, so the evidence of any one candidate stays small however long the session. A candidate whose evidence alone exceeds the pool is not copied. Budget/geometry limits produce `diagnostics.unavailableReason` and never reject a candidate. `diagnosticsAvailable` and `diagnosticBytes` describe the selected evidence. Collection adds bounded work within the existing cooperative search budget; it does not repeat tile preprocessing after selection.

**Live work and phase progress.** Joined tile workers account for estimated preparation, coarse-motion and peak-check work, with globally throttled notices and completed-tile counts during long tiles. Only a requested observer snapshot copies active-tile corners and trial-path endpoints on an example original frame; there are no copied residual pixels, score images or implied detections. The application keeps its shared three-second gate, coalesces pending work and renders a bounded source crop. No mask, arithmetic, ordering or selection rule uses progress or preview values. Notices respect the existing cooperative deadline; synchronous observer delays consume run time like other observer callbacks. Skipped, completed and truncated outcomes remain distinct.

Each review frame preserves the original sequence index and midpoint, the actual whole-pixel scoring-path sample, its centre-mask test and locally normalised PSF-filtered residual signal. Masks are zeroed before filtering, so neighbouring signal can spread into a masked centre; the centre flag remains explicit. Samples are neither independent detections nor photometry, uncertainties or calibrated S/N. The first/second-half maps use the original tile noise, mask count, time order and full-stack normalisation. Their central refinement-area maxima reproduce the reported half scores; a half without sufficient support has no map. Candidate positions retain their original subpixel refinement. These additive diagnostics change no threshold, score or candidate-selection rule.

**Resources & OpenCL acceleration.** Tiles are searched in parallel in batches of 32. One tile holds each searched frame's residual with its margin, about `(512 + 2 * margin)^2 * (4 * frames + 12)` bytes, plus its coarse frames when they are binned or grouped, and the engine limits workers to fit (capped at 8 tile workers when an OpenCL GPU coarse backend is active so CPU tile preparation/refinement scales cleanly while device execution serializes safely over a single shared VRAM buffer set). Planning skips a search needing more than 100,000 coarse motions on CPU (400,000 when a verified OpenCL backend is active) or a quarter of the heap for one tile. In `AUTO` mode, `CoarseBackendFactory` verifies a graphics device once with a synthetic bit-identical `GpuSelfTest` and a multi-worker synthetic `GpuBenchmark`, caching compiled OpenCL binaries (`clGetProgramInfo`) and speedup ratios on disk (`GpuBenchmarkCache`), and only enables GPU when speedup exceeds 2×; in both `AUTO` and `GPU` modes, pre-plan VRAM checks (75% budget across memory banks) and per-tile `CoarseControl` runtime failures fall back seamlessly to the Java CPU coarse backend while incrementing `cpuFallbackTiles`. In practice, on an NVIDIA GeForce RTX 5060 Laptop GPU this delivers roughly 25×–75× coarse throughput and about 3×–14× end-to-end faint-mover stage speedups on multi-frame / motion-heavy sequences (while CPU-prep-bound 60 MP short-motion sessions stay near CPU wall times). The cooperative `faintMoverMaxSeconds` deadline (shared across CPU and OpenCL paths) is checked within tiles; workers join, incomplete tiles are discarded, and `tilesSearched` and `truncated` describe completed coverage. No conclusion about the unsearched field follows from an empty partial result.

At most 1,000 candidates are returned. Ceiling drops also increment `belowScore`, so that counter is not always a pure score rejection count. Review-budget limits affect diagnostic availability separately. Cost grows with coarse motions × coarse frames × pixels (a quarter of the pixels when binned) and with the shift margin; increasing a time limit does not improve the algorithm's scaling.

<a id="faint-mover-complementary-proposals"></a>
<a id="faint-mover-limits"></a>

**Limitations.** The model uses one constant motion, whole-pixel scoring shifts and one star size per run. Star masks can hide a path; median subtraction can attenuate low-displacement sources; nearby strong sources and track/side-lobe checks can exclude real companions. Structured bright-star residuals and chance alignments of sensor defects can survive. Steady undithered camera drift can be indistinguishable from a source moving with that drift. A good score, descriptive coadd or post-detection catalogue match is not calibrated discovery confidence. Temporal-bin and frame-point proposal methods and temporal-variance weighting are not production stages (the coarse search's frame groups only make the coarse search cheaper); earlier conditional extension proposals are in git history, and current filters and defaults remain.

**Positions for the Minor Planet Center.** A candidate's fitted path is a model, not astrometry. `SubStackAstrometry.measure` measures the object instead in independent sub-stacks: the frames are split in time order into groups (three by default in SpacePixels), each frame used once, as the MPC requires ("an image cannot be used in more than one stack"). The caller passes cut-outs of the aligned frames with one origin; a per-pixel median over all of them is subtracted, so the fixed stars cancel while the mover, which crosses each pixel in only a few frames, stays. Each group is shifted along the fitted motion to the object's place at the group's mean exposure midpoint and averaged around it. A Gaussian-weighted (windowed) centroid, iterated from the predicted place with the stars' FWHM, gives the position; a ring from 2.5 FWHM outwards gives the local background and the noise (scaled MAD); the sum in 0.85 FWHM (`SNR_APERTURE_FWHM`, at least 1.5 px — near the circular point-source S/N optimum while accommodating Moffat wings) gives the signal-to-noise. A sub-stack is clear at a signal-to-noise of at least 5 and with the centroid within 1 FWHM of the fitted path (`MAX_OFFSET_FWHM`); otherwise the measurement says why, and the MPC asks not to report such marginal detections. A centroid further off has usually been drawn to a star residual or a neighbour: over 98 faint movers of a multi-session test workspace (294 sub-stacks), the median centroid lay 0.46 px from the fitted path, while eight sub-stacks lay 1.2 to 4 FWHM off it (6 to 21 px), drawn by something other than the object (one onto a star residual at a signal-to-noise of 370), and bent the objects' orbits enough to lose real links between nights. On thirty synthetic frames with a mover of peak 2 sigma per frame among fixed stars, all three sub-stacks were clear and within 0.5 px of the true path; without a mover, none was clear.

## 22. Path Search

`PathSearch` looks for an object along a known path, given as its expected pixel position in each frame: for example a path predicted from an orbit in a session where the object was not detected (a short visit of three frames, or too faint for the [faint-mover search](#21-experimental-faint-mover-search)). It is the faint-mover search narrowed to one path: the frames are prepared exactly as that search prepares a tile, and the path is scored as it scores a motion. Knowing the path is what makes it reach fainter: the blind search tries about 10^12 positions and motions on a large sensor, so noise reaches about 7 sigma somewhere and its threshold must be high; the path search tries a few hundred to a few thousand offsets, where noise reaches about 4 sigma. SpacePixels' `recover` predicts the path and reads the frames; the search reads each frame through a `FrameSource` and keeps only the regions it searches.

**Motions and areas.** The caller gives one or more motions, each a path through the same frames, and for each the whole-pixel offsets from it to search: a circle, an ellipse (the 3σ uncertainty of a prediction) or a band (the part of an ellipse whose orbits share a motion), any of them cut to a box of offsets (`Area.within`, for example the offsets that keep the path on the frames when a wide ellipse reaches beyond them). The same offset applies to every frame of the path. One motion is enough when the possible orbits move alike during the session; when they drift apart by more than a fraction of a star width, the caller gives several, so that a stack follows each motion instead of smearing it.

**Pieces and regions.** The searched positions in the first frame are cut into pieces of 256 px, and only the pieces the areas reach are prepared, so a long thin ellipse costs what its own pixels cost. Each place, the path's and each control's (the same paths moved by the control offset), is prepared piece by piece; a piece's region covers its positions in every frame for every motion, with 64 px more, where the noise is sampled, and a margin for the filter. As many regions as fit a quarter of the heap are cut from each frame as it is read: the frames are read once when they all fit, and once per batch otherwise. Pixels within 25 px of the frame border or in an excluded area are fill, as registration fill is.

**Preparation.** The per-pixel median of the region's frames is the static sky (there is no run's median stack), and their per-pixel minimum is the image star cores are found on: an object that moves less than a star width during a short visit brightens the median, which would mask it as a star, but not the minimum. Each frame's transparency is measured on the full frames against the median of up to 9 frames spread over the path ([`FrameTransparency`](#21-experimental-faint-mover-search)), and clouds are allowed for above the caller's transparency spread limit, as in the faint-mover search. `FaintMoverSearch.prepareTile` then prepares the region as a tile, with the same code as the faint-mover search: the frame minus the static sky scaled to its transparency and corrected by the frames themselves (`StaticField`), minus its local background, divided by its noise and clipped to ±5, weighted by its transparency over its noise, star cores and fill masked, and filtered with a Gaussian of the star width.

**Score.** At each whole-pixel offset of each motion's area, the path's score is the sum of the frames' residuals at their positions on the moved path over n times the noise, with no frame adding more than the path's typical unmasked frame plus 3 frame noises (the faint-mover few-frame check, `frameLimitedScore`): one residual in one frame cannot make a detection. The noise is measured as the faint-mover search measures a tile's: the robust spread of the same path shape stacked at up to 20,000 positions across the piece's region (per motion, since the shape differs), each sum over the root of the frames with data times all frames; with fewer than 200 such positions (`MIN_NOISE_SAMPLES`, a piece that barely reaches usable pixels beside the border or an excluded area), the piece is not scored, since a few correlated samples would turn noise into a peak. At least three frames must have data at the offset. The best offset is the result: its score, offset and frames used.

**Controls.** The same search, with the same motions, areas and pieces, on the same frames along the paths moved by each control offset, measures what noise and star residuals reach with that many tries on that data. When no control place fits beside a region that fills the frames, `SignalMap.peakAway` gives the best other peak of the same search, away from the place found, which says what noise reaches with about as many tries. A control place without usable pixels gives no probe; each probe names its control offset (`Probe.control`, -1 for the path). The caller judges the path's score against them; `recover` calls it found at 5 or more and 2 above every control, and at most possible when no control was measured.

**Result.** The best motion and offset with its score at the path's place, the best at each control place, and a signal map: the best score over the motions at each searched position, as positions in the middle frame relative to the first motion's, for a reviewer to see whether one place stands out (kept up to 16 million positions).

## 23. Star Registration

The pipeline expects registered frames and does not register them. `StarRegistration` is the measurement for callers that register frames, or that check whether frames need registering: it takes a frame's stars to a reference frame's and returns the homography between them, with how many stars agree.

**Stars.** `StarRegistration.find` extracts sources with quality control's settings (`qualitySigmaMultiplier`, `qualityMinDetectionPixels`, `qualityGrowSigmaMultiplier`) and keeps the round ones (elongation below `qualityMaxElongationForFwhm`) that are neither streaks nor noise, brightest (by flux) first, at most 2,000.

**Rotation.** Every pair of the 40 brightest stars of the frame (at least 40 px apart) is compared with every pair of the reference's whose length agrees within 1 px + 0.3 %. Each agreement votes for the difference of the two directions, and half a turn more, because the pair may be the same two stars in the other order. Votes go into 0.25° bins. Pairs of stars common to both frames all vote for the true rotation, while chance agreements spread over all rotations. This does not depend on the order of the stars' brightness, which changes with the seeing; in crowded fields the brightest stars of two frames are often different stars, which defeats matching triangles of the brightest stars. The three best rotations are tried in turn.

**Shift.** With the frame turned by that rotation, the offsets between the 300 brightest stars of each frame vote in 2 px bins, counted in blocks of 2 × 2 bins so that a shift on a bin border is not split. The best block must have at least 4 votes and twice the votes of the best block elsewhere, or the frame is not registered (ambiguous). When it out-votes the rest by less than 5 times, the rotations 0.05° to 0.2° on either side are tried and the one whose shift stands out most is taken: on a 4,000 px frame a rotation off by 0.15° spreads the offsets over 10 px.

**Fit.** Each star of the frame is matched to the nearest reference star within 6 px of its predicted place. Matches farther than three times the typical residual (at least 0.3 px) are left out, and the map is fitted by least squares; the radius then shrinks to five times the residual (at least 1 px). Of eight rounds, the first five fit an affine map, and the last three fit a homography when at least 50 stars agree. The homography follows the small change of scale across the field that a large offset brings (field distortion); it is also the model Siril registers with.

**Result.** `Result` gives the map (`apply`), the matched stars, the residual, the rotation and scale, and `accepted(minMatches, minShare, maxRmsPx)`, the caller's rule for an unambiguous match. When a rotation's fit matches at least half of the stars, the other rotations are not tried.

**Measured.** On 19 frames of a test session registered by Siril (500 to 650 stars per frame, shifts up to 140 px), the map agreed with Siril's at the frame's corners and centre to 0.080 px (median of each frame's largest difference; worst 0.118 px). On 15 frames of a crowded test field (2,000 stars, shifts up to 260 px), it agreed to 0.061 px (worst 0.125 px). On the same crowded field, it matched 80 to 95 % of 2,000 stars in all 83 frames, residual 0.08 to 0.22 px, where Siril registered 16 of them. A frame takes about 0.4 s, most of it finding the stars.

## 24. Fixed-Camera Sequence Analysis

The fixed-camera analysis detects short-lived transient events directly in camera pixel coordinates, without registering frames or masking fixed stars into a master stack. It is a separate streaming mode in the `io.github.ppissias.jtransient.fixedcamera` package: `CameraScreening` learns each segment's sky motion, star shape, hot-pixel map and foreground masks, and `CameraDetector` reuses those models to find single-frame streaks, cross-frame streak tracks, dotted trails and point flashes. It targets tripod sequences of a few seconds per frame; sidereally tracked mounts with custom tracking rates are outside this model.

**Screening.** Frames arrive in time order as `CameraFrame` objects and are borrowed, not retained beyond a bounded reservoir. For each frame the pass measures the sky median and robust noise, detects bright stars with a high-pass and 3 × 3 smoothing, and flags a frame when its sky median or noise exceeds 1.1 times the running median (21 frames) or its star count drops below 0.6 times the running median. A change of frame size, exposure by more than 5 % or a time gap larger than the larger of five median gaps and 30 s starts a new segment. Up to 25 frames per segment are kept in an evenly decimated reservoir for a per-pixel temporal median. Each reservoir frame is shifted by its scalar sky median before the temporal median and the static foreground mask, so sky level changes through the night do not bias them; occupancy instead subtracts each frame's own coarse local sky (median of 64-pixel tiles) so twilight gradients and broad cloud brightness do not mark whole sky areas as foreground. Foreground combines a static mask (pixels of the scalar-normalised median differing from a 25-pixel mean by more than 6 noise sigmas in 8-connected components of at least 40 pixels) with a temporal occupancy mask (pixels deviating by more than 5 sigmas from their local normalised temporal median in more than a quarter of the reservoir frames). Pieces of fewer than 6 connected pixels are dropped, because in a crowded sky many single pixels see a star that often; the rest is closed and dilated by 15 pixels. All pieces together, closed and dilated the same way, make the crowded mask: this sky is searched, but left out when the noise of a frame is measured. Optional user-excluded rectangles (`CameraSettings.excludedAreas`, format x, y, width, height) are added exactly to the foreground mask. Isolated positive pixels in the median standing 8 sigmas above their 3 × 3 local mean and local maximum are masked as hot pixels and dilated by one pixel.

**Cloud patches.** Screening also divides each frame into 8 × 6 tiles and records each tile's sky level, the median of the 10-70 % trimmed means of its 16-pixel blocks (which leaves stars out and does not move in whole steps with 8-bit frames), and its number of star peaks. When screening finishes, `CloudPatches` compares each tile of a segment with its own centred running median over ±15 minutes (±7 frames when frames have no capture times), removes the change that the frame's sky tiles share, so that twilight, haze or an overcast over the whole frame is left to the whole-frame flags, and divides what is left by the tile's robust spread through the segment (1.4826 × MAD). Only tiles with a median of at least 3 star peaks through the segment are judged (black fisheye corners and unlit ground have none), and only segments of at least 10 frames. A tile that departs by 8 or more is a cloud tile of that frame: `FrameCondition.cloudTiles` holds the tiles as bits and the frame gets `CLOUD_PATCH`. The flag says that part of the frame changed; it is up to the caller to treat only events crossing those tiles as affected.

Star positions over the segment are fitted with a rigid-rotation model: focal length, principal point and pole direction in camera pixels, rotated at the sidereal rate by the recorded intervals. The lens is taken as rectilinear (r = f tan θ, θ being the angle from the optical axis) or as radial, a fisheye or an ordinary lens with distortion (r = f θ (1 + k₃ θ²), one more parameter). Initial consecutive-frame matches constrain an affine displacement field; long-baseline pairs at time separations of 5, 15 and 30 minutes (each capped at the segment span; a time grid rather than a frame count so a 5 s cadence anchors the same arcs as a 17 s one) are added using the first model and the parameters are refined by Huber-weighted Levenberg-Marquardt with restarts. The radial lens has its own schedule: the longest baseline grows threefold at a time from the cadence up to 30 minutes, and at each step the stars are matched again within 4 px of the model so far and all pairs refitted, because the consecutive frames of a wide lens fix its long arcs only roughly. For the long-baseline frame pairs that either fit matched, the squared distances from each predicted star to the nearest star seen, counted up to 3 px, are summed, leaving out sources that neither model can follow (branches, noise, stars behind a cloud); the radial lens is taken when its sum is below 0.8 times the rectilinear one, so a lens without noticeable distortion keeps the simpler model. The radial fit needs at least 60 matched stars. After the geometry is anchored, a one-dimensional golden-section search measures the rate ratio against the recorded intervals, on frame pairs far enough apart that a typical star moves at least 1.5 px (centroid noise would raise the ratio of nearly still stars); ratios below 0.8 or above 1.25 produce a message that the motion looks like a tracked mount or wrong times. On short arcs focal length and rate are nearly degenerate, so the warning is meaningful mainly for long sequences with large field rotation. Local star width and elongation are collected in a 3 × 3 grid of regions from 11 × 11 high-pass patches.

**Detection.** The detector keeps a bounded rolling buffer of frames and processes each target frame once the buffer reaches half the rolling window (default 180 seconds either side). All frames stay while they are pending targets in the forward half-window; after processing, non-grid frames are dropped except the last few neighbours needed by the presence test, and past median frames are kept only at a fixed time grid of total-window / 21 (about 17 s at the defaults), so memory is bounded about the past grid half-window plus the pending half-window (49 frames peak for a 5 s cadence of 6000 x 4000 short frames, about 2.35 GB). `CameraDetector.bufferedFrameCount()`, `retainedFrameIndices()` and `isRetained(frameIndex)` tell a caller when a borrowed pixel array can be released. Window frames in the same segment within the time window are selected from the target plus grid frames, up to 21 frames evenly in time, skipping neighbours flagged for sky level, noise or star-count drop. Each selected frame is shifted to the target's sky median; the per-pixel median of the selected frames is the rolling background and is subtracted from the target to form a residual. Masked pixels are zeroed. The rows are computed in bands on the caller's `WorkerPool` (inline without one); each pixel's median does not depend on the split.

Residual sources are extracted on a Gaussian-smoothed residual (sigma 1.3 pixels) after a robust p16/p84 noise estimate over the sky pixels outside the crowded mask (over all sky pixels when fewer than a tenth of them are outside it), so that what a crowded sky's stars leave behind does not raise the noise of the whole frame. Pixels above the lowest enabled kind threshold form 8-connected components, excluding a 25-pixel border and masked pixels; the default extraction seed is 6 smoothed sigmas. Components with moment elongation above 4 are treated as single line-like sources; otherwise components are split at 5 × 5 local maxima by nearest-peak assignment. Centroid, peak significance, major and minor FWHM, elongation, angle and extents are measured from intensity-weighted moments; the unsmoothed-to-smoothed peak ratio records sharpness. A source at least 20 pixels long is also measured in two-pixel pieces along its length, and the medians of their widths and ratios stand for it where they are more favourable: a wide lens bends a long trail, a star can touch it, and one soft pixel can carry its peak, while a patch of cloud is broad and soft all along.

A source is a transient candidate only when it is missing in at least two of the six nearest neighbours on either side (up to ±3 frames; when the middle of a long source cannot be compared, as beside a mask, a point a quarter of its length towards either end is): in a neighbour, the Gaussian-smoothed residual at the star-motion-predicted position, computed from that neighbour minus the target rolling background, must be below the larger of 0.25 times the candidate's smoothed peak and 1.0 times the smoothed noise sigma. To suppress slowly changing cloud patches it must also be missing at the same camera position where it was seen. Diffuse patches are rejected by shape: elongated candidates need elongation above the larger of 2.0 and 1.3 times the local star elongation, minor FWHM at most the larger of 2.1 local star FWHM and 4 pixels, and sharpness at least 1.45; point-like candidates need not be elongated or grossly long, the same minor-width limit, sharpness at least 1.9 and either at least 3 pixels or sharpness above 4. Collinear elongated candidates are grouped into one `STREAK`; collinear point candidates with evenly spaced gaps (at least `dottedTrailMinDots` dots, default 3, gaps within 35 % of their median) become a `DOTTED_TRAIL`; remaining point candidates become `POINT_FLASH`. The dotted-trail search is greedy: it takes the longest evenly spaced run within 4 px of the line through any two unused points, marks its points used and repeats. A line's run depends only on the unused points in its band, so `DottedTrailSearch` measures each pair once and again only after a chosen trail took a point from its band; the trails are the same as measuring every pair in every round, but a frame crowded with point candidates no longer pays the full measurement once per trail found. A band left with too few points for a run is known from its count without measuring; to measure a line, the search looks only at the points in the grid cells its band crosses, with the same distance test; and the pairs are measured, and each first point's best pair found, as tasks on the caller's `WorkerPool` (inline without one). None of these changes the trails. Fragments of a beaded aircraft trail on one line or gentle curve are merged within the frame: collinear streak pieces, dotted pieces and dots join when gaps are small, their directions agree, and the component has a substantial dotted piece (at least 30 px and positive spacing), at least two streak pieces, or a regular chain of at least `dottedTrailMinDots` dots (never fewer than three); two or more streak pieces become one `STREAK`, while components with a dotted piece or only dots become one `DOTTED_TRAIL`. Single-frame streaks and dotted trails continuing in the next frame or after one missed frame (±2) within 20 degrees and 12 pixels of the track line are chained into `STREAK_TRACK` (or a multi-frame `DOTTED_TRAIL` when the chain starts with a dotted trail); a streak continuing an open dotted trail joins it. The expected centre offset is the streak rate (detected length divided by exposure time) times the elapsed time between frames, in either direction along the line; the gate requires the along-line offset to be at least 0.45 times that expectation and at most five times it plus 30 px. The low side rejects stationary or much slower coincidences (spurious pairs sit near 0.05-0.36 of expectation, while genuine kept links are at least 0.60), and the high side keeps partly detected bright streaks linking (kept links reach about 2.2 for a partly detected bright diagonal streak and 5.1 for a short flare core). The direction check uses the track's last streak with a measured direction, so a point cannot bridge two trails of different directions. Point sources on the predicted line and timing of a track in a neighbouring frame become track members without needing the point-flash kind: a point may extend an immediately following frame or wait up to two frames to join a track that starts next, and is never emitted alone unless point flashes are on and it stays unmatched. With `dotChanceTest` on (default off), dots must also pass a chance test, because a frame can hold hundreds of point candidates (mostly stars dimming and brightening) that line up by chance. `ChanceAlignment` takes the frame's N point-like candidates as scattered at random with density ρ: the larger of the frame's mean and the density in a square around the match, at least 300 px across and reaching the match's ends plus one spacing, clipped to the frame and leaving out the match's own dots. A line of k dots with spacings up to s, all within a band of half-width w and with spacing tolerance τ, is expected by chance N·ρ·π·(k−1)²·s²·(8·w·τ·ρ·s)^(k−2)/2 times in the frame (any candidate as the first dot, the last within (k−1)·s of it, each dot between them in a box 2τs along and 4w across the line through the two, since a band holding both ends lies within 2w of that line, and each line counted from both ends). A trail from the search (w = 4 px; dots under 2 px apart along it, which the search takes without a spacing, count as one) or a chain of dots from the fragment merge (w = the farthest dot from the chain's fitted line, at least 4 px; s = its median gap) is kept only when that expectation is below 0.01; the dots of a dropped search trail stay point candidates. In the fragment merge, the dots of a component must pass the test as one chain to join anything; otherwise they stay single and the pieces join only among themselves, so stray dots cannot chain the pieces of a whole frame into one event. A dot joins a track only when ρ times the area of the window in which the track accepts it (24 px across, from 0.45 times to five times plus 30 px the expected offset, both directions) is below 0.01. Frame edges and the rule that a line holds no other dots between its dots are left out, and the boxes are larger than the dots' true freedom; all of these only raise the expectations, so the test errs towards calling a match chance: in 600 simulated frames of 100 to 1,000 random dots per megapixel the search found about 51,000 trails and the test kept none, while among 200 random dots in a 5184 × 3456 frame a line 30 to 50 px apart needs 4 dots, 5 where the dots crowd three times the frame's mean and 6 to 7 where they crowd ten times it. Small 2-pixel point sources with sharpness at least 1.8 and elongated components with minor FWHM up to the larger of 2.1 local star FWHM and 4.25 px are admitted, which recovers faint first/following points and a bright partially detected flare core. Each kind has an on/off switch and threshold in `CameraSettings`: streaks, streak tracks and dotted trails default to on at 6 sigma, point flashes default to off and use 15 sigma when enabled; single-frame streaks and streak tracks must also reach the minimum streak length (default 15 px), applied to streak groups before linking and to emitted tracks. More than 50 kept grouped events in one frame caps that frame, emits none of its events and records its index. A `ResidualListener` hook passes each target frame's negated rolling-median residual (excluded pixels zero) to the caller for a null-condition pass; `ConditionFlag` also names `NULL_RATE_HIGH` (added by the caller from the null events), `SKY_ABOVE_NIGHT` and `STARS_BELOW_NIGHT` (sustained conditions compared with the clean night median).

**Evidence per exposure.** Before releasing a frame, the detector samples each observed line at up to 512 positions. A wide lens bends long trails, so from 40 pixels on the samples follow the trail: a parabola fitted to its detected pixels, used when it leaves the straight line by a pixel or more. At each position it averages three central samples and subtracts the brighter median of two flanking strips four to nine sample steps away. The step is one third of the local minor stellar FWHM, clamped to 1–2 pixels. The median difference divided by the robust flank scatter (1.4826 times the median absolute deviation from the respective flank median, floor 0.5) gives contrast. This is a ranking measurement. It has no calibrated false-alarm probability. The same strip is measured on the adjacent exposures in the same segment. A missing neighbour or insufficient coverage leaves a missing measurement. For a span shorter than 25 pixels with contrast above two, a separate measurement samples 4–15 pixels beyond both ends to check whether the line continues.

For dotted trails the detector checks individual sources. For short streaks of 8–40 pixels it checks for a pair of stars at the quarter and three-quarter positions. The search includes the adjacent exposures and other available frames within the configured presence distance in the same segment. With a motion model and at least three nearby compact sources, the median displacement of up to nine of them corrects the prediction locally. Bright peaks recurring within two pixels of their predicted positions relative to local background suggest stars. A mask near much of the span, or a strong transverse brightness step that persists in another frame, suggests a foreground edge. A single matching exposure and foreground evidence are review hints.

Before counting groups or linking tracks, two matching exposures in the same segment veto a repeated pattern. A short streak requires both peaks. A dotted group requires at least two dots and at least half the group per exposure. A new continuous ridge overrides the veto. Its median contrast must exceed two, its lower quartile must exceed one unit of flank scatter and each measurable adjacent contrast must be less than 60% of the current contrast. The detector never requires a bridge of light between dots to accept a new dotted trail. When fragments were joined, each piece is checked too: if the group or any piece is vetoed, the join is undone, the vetoed pieces and the single dots are left out, and the other pieces are joined again among themselves and checked, so stars beside a real trail cannot take it with them. Long streaks and isolated points bypass this veto.

Long lines are checked by their light instead. Stars that happen to line up, such as a chain in the Milky Way seen through thinning haze, are also in the neighbouring exposures, moved with the sky. The brightness above the local sky (the brightest of three samples across the line, minus the median of the flanks six to nine pixels away, smoothed along the line) is taken at up to 512 points of the line, and at the places the motion model gives for these points in the other exposures within the presence distance. The median of those exposures at each point, or at the points beside it when brighter, is the starlight there. The new light is the sum of what exceeds 1.3 times the starlight, divided by the sum of all light along the line. It needs a motion model, two comparable exposures and half of the points. A line with less than 20% new light is taken for a star pattern and is not reported, unless it is a clear line that fades next door: contrast above two, and below one in each measurable adjacent exposure. A linked event is dropped only when every trail in it is a star pattern, and a piece of a joined group that is one is treated like a vetoed piece.

Each observed group carries the sorted row-major indices of the smoothed, above-threshold pixels assigned to its sources after splitting. These are independent of later event selection and require no retained image intensities. A track retains the individual measurements, including timestamps. If it fails the reporting settings, qualifying single streaks and dotted trails can still be emitted independently. A supporting point cannot turn into a separate flash this way.

**Validation and limitations.** Synthetic sequences with injected meteors, dotted trails, point flashes, sharp single-pixel cosmic rays and two-frame satellite streaks exercise screening, motion recovery, presence, grouping, dotted spacing, sharpness, cross-frame linking and the event cap; near-threshold tests check recovery at about the measured 7–8 sigma meteor level and above 15 sigma for point flashes, and no event below the 6-sigma extraction threshold. On real fixed-camera JPEG sequences the motion fit gives sub-0.1-pixel RMS and recovers detected meteor streaks, dotted trails and multi-frame tracks. Residual thin-cloud patches remain the main source of false alarms: diffuse shapes are rejected by width and sharpness but elongated cloud wisps can still pass on cloudy stretches, and the per-frame sky/noise flags do not catch patchy clouds because their global median is unchanged; the cloud tiles above mark most of those, for the caller to set apart. Static foliage masks are learned from the segment's own median; rapidly moving foreground requires the occupancy mask or falls through as false streaks near branch edges. The time-rate check has not been validated on short sequences and should be trusted only after long-arc fits. Neighbouring exposures are compared along a trail only (new light, recurring peaks), not as whole aligned pictures.
