# JTransient DetectionConfig Guide

`DetectionConfig` is the runtime configuration object for extraction, frame rejection, slow-mover analysis, tracking, and variable-star photometry.

All fields are public and mutable. A few implementation details matter when you use it:

- engine operations capture and validate a private primitive snapshot at entry, so later caller edits do not change an active run; callers must synchronize edits during capture
- the engine never changes the caller's config object; registration fill is handled by the session data area, not by a setting
- the engine uses stage-local config overrides for master-star and slow-mover extraction so the caller's config object is not left mutated afterward
- `CalibratedAutoTuner.tune(...)` returns success and fallback configurations detached from the caller

<!-- root-toc:start -->
## Contents

<details>
<summary>Show sections</summary>

- [Shared rules and compatibility](#shared-rules-and-compatibility)
- [1. Extraction And Blob Classification](#1-extraction-and-blob-classification)
  - [detectionSigmaMultiplier (default 3.5)](#detectionsigmamultiplier-default-35)
  - [growSigmaMultiplier (default 2.75)](#growsigmamultiplier-default-275)
  - [minDetectionPixels (default 10)](#mindetectionpixels-default-10)
  - [streakMinElongation (default 6.0)](#streakminelongation-default-60)
  - [streakMinPixels (default 25)](#streakminpixels-default-25)
  - [singleStreakMinPeakSigma (default 7.0)](#singlestreakminpeaksigma-default-70)
  - [enableBinaryStarLikeStreakShapeVeto (default true)](#enablebinarystarlikestreakshapeveto-default-true)
  - [enableFaintStreakFragments (default true)](#enablefaintstreakfragments-default-true)
  - [faintStreakLineTolerance (default 2.0)](#faintstreaklinetolerance-default-20)
  - [enableFaintStreakSearch (default true)](#enablefaintstreaksearch-default-true)
  - [bgClippingIterations (default 3)](#bgclippingiterations-default-3)
  - [bgClippingFactor (default 3.0)](#bgclippingfactor-default-30)
  - [strictExposureKinematics (default true)](#strictexposurekinematics-default-true)
- [2. Master Stack And Slow-Mover Extraction](#2-master-stack-and-slow-mover-extraction)
  - [masterSigmaMultiplier (default 2.25)](#mastersigmamultiplier-default-225)
  - [masterMinDetectionPixels (default 3)](#mastermindetectionpixels-default-3)
  - [masterGrowSigmaMultiplier (default 0.0)](#mastergrowsigmamultiplier-default-00)
  - [enableSlowMoverDetection (default true)](#enableslowmoverdetection-default-true)
  - [masterSlowMoverMinPixels (default 15)](#masterslowmoverminpixels-default-15)
  - [masterSlowMoverSigmaMultiplier (default 3.5)](#masterslowmoversigmamultiplier-default-35)
  - [masterSlowMoverGrowSigmaMultiplier (default 2.75)](#masterslowmovergrowsigmamultiplier-default-275)
  - [slowMoverMinAxisRatio (default 1.2)](#slowmoverminaxisratio-default-12)
  - [slowMoverMaxAxisRatio (default 2.8)](#slowmovermaxaxisratio-default-28)
  - [slowMoverMinFillFactor (default 0.5)](#slowmoverminfillfactor-default-05)
  - [slowMoverMedianSupportOverlapFraction (default 0.00)](#slowmovermediansupportoverlapfraction-default-000)
  - [slowMoverMedianSupportMaxOverlapFraction (default 0.80)](#slowmovermediansupportmaxoverlapfraction-default-080)
  - [slowMoverMinFrameSupport (default 40.0)](#slowmoverminframesupport-default-400)
  - [slowMoverMaxStationaryLikelihood (default 60.0)](#slowmovermaxstationarylikelihood-default-600)
- [3. Frame Quality Analysis](#3-frame-quality-analysis)
  - [qualitySigmaMultiplier (default 5.0)](#qualitysigmamultiplier-default-50)
  - [qualityGrowSigmaMultiplier (default 3.0)](#qualitygrowsigmamultiplier-default-30)
  - [qualityMinDetectionPixels (default 5)](#qualitymindetectionpixels-default-5)
  - [qualityBrightStarPeakSigmaOffset (default 30.0)](#qualitybrightstarpeaksigmaoffset-default-300)
  - [qualityBrightStarMinStars (default 8)](#qualitybrightstarminstars-default-8)
  - [qualityMaxElongationForFwhm (default 1.5)](#qualitymaxelongationforfwhm-default-15)
  - [errorFallbackValue (default 999.0)](#errorfallbackvalue-default-9990)
  - [minBackgroundDeviationADU (default 10.0)](#minbackgrounddeviationadu-default-100)
  - [minEccentricityEnvelope (default 0.10)](#mineccentricityenvelope-default-010)
  - [minBrightStarEccentricityEnvelope (default 0.10)](#minbrightstareccentricityenvelope-default-010)
  - [minFwhmEnvelope (default 0.5)](#minfwhmenvelope-default-05)
  - [enableRegistrationCheck (default true)](#enableregistrationcheck-default-true)
  - [qualityMaxRegistrationJumpFwhm (default 0.5)](#qualitymaxregistrationjumpfwhm-default-05)
  - [qualityMaxRegistrationCreepFwhm (default 0.3)](#qualitymaxregistrationcreepfwhm-default-03)
  - [starFwhmPixels (default 0.0)](#starfwhmpixels-default-00)
- [4. Tracking And Stationary-Star Vetoing](#4-tracking-and-stationary-star-vetoing)
  - [maxStarJitter (default 1.0)](#maxstarjitter-default-10)
  - [maxMaskOverlapFraction (default 0.75)](#maxmaskoverlapfraction-default-075)
  - [predictionTolerance (default 3.0)](#predictiontolerance-default-30)
  - [angleToleranceDegrees (default 2.0)](#angletolerancedegrees-default-20)
  - [trackMinFrameRatio (default 3.0)](#trackminframeratio-default-30)
  - [timeBasedVelocityTolerance (default 0.10)](#timebasedvelocitytolerance-default-010)
  - [streakTimeConsistencyTolerance (default 0.50)](#streaktimeconsistencytolerance-default-050)
  - [enableGeometricTrackLinking (default false)](#enablegeometrictracklinking-default-false)
  - [absoluteMaxPointsRequired (default 5)](#absolutemaxpointsrequired-default-5)
  - [maxJumpPixels (default 400.0)](#maxjumppixels-default-4000)
  - [maxFwhmRatio (default 2.0)](#maxfwhmratio-default-20)
  - [maxSurfaceBrightnessRatio (default 2.0)](#maxsurfacebrightnessratio-default-20)
  - [rhythmAllowedVariance (default 8.0)](#rhythmallowedvariance-default-80)
  - [rhythmMinConsistencyRatio (default 0.70)](#rhythmminconsistencyratio-default-070)
  - [rhythmStationaryThreshold (default 0.5)](#rhythmstationarythreshold-default-05)
- [5. Session Rejection](#5-session-rejection)
  - [minFramesForAnalysis (default 3)](#minframesforanalysis-default-3)
  - [starCountSigmaDeviation (default 2.0)](#starcountsigmadeviation-default-20)
  - [fwhmSigmaDeviation (default 2.5)](#fwhmsigmadeviation-default-25)
  - [eccentricitySigmaDeviation (default 3.0)](#eccentricitysigmadeviation-default-30)
  - [enableBrightStarEccentricityFilter (default true)](#enablebrightstareccentricityfilter-default-true)
  - [brightStarEccentricitySigmaDeviation (default 3.0)](#brightstareccentricitysigmadeviation-default-30)
  - [backgroundSigmaDeviation (default 3.0)](#backgroundsigmadeviation-default-30)
  - [zeroSigmaFallback (default 0.001)](#zerosigmafallback-default-0001)
- [6. Anomaly Rescue](#6-anomaly-rescue)
  - [enableAnomalyRescue (default true)](#enableanomalyrescue-default-true)
  - [anomalyMinPeakSigma (default 8.0)](#anomalyminpeaksigma-default-80)
  - [anomalyMinIntegratedSigma (default 12.0)](#anomalyminintegratedsigma-default-120)
  - [anomalyMinIntegratedPixels (default 25)](#anomalyminintegratedpixels-default-25)
  - [anomalyMinPeakSigmaFloor (default 3.0)](#anomalyminpeaksigmafloor-default-30)
  - [anomalyMinPixels (default 15)](#anomalyminpixels-default-15)
- [7. Common Motion And Residual Transient Analysis](#7-common-motion-and-residual-transient-analysis)
  - [enableCameraFixedRejection (default true)](#enablecamerafixedrejection-default-true)
  - [enableCommonMotionRejection (default true)](#enablecommonmotionrejection-default-true)
  - [commonMotionShiftTolerance (default 1.0)](#commonmotionshifttolerance-default-10)
  - [enableResidualTransientAnalysis (default true)](#enableresidualtransientanalysis-default-true)
  - [enableLocalRescueCandidates (default true)](#enablelocalrescuecandidates-default-true)
  - [enableLocalActivityClusters (default false)](#enablelocalactivityclusters-default-false)
  - [localActivityClusterRadiusPixels (default 10.0)](#localactivityclusterradiuspixels-default-100)
  - [localActivityClusterMinFrames (default 3)](#localactivityclusterminframes-default-3)
  - [Residual Rescue Heuristics](#residual-rescue-heuristics)
- [8. Variable-Star Photometry](#8-variable-star-photometry)
  - [enableVariableStarDetection (default true)](#enablevariablestardetection-default-true)
  - [photometryMaxStars (default 0)](#photometrymaxstars-default-0)
  - [photometryMinSnr (default 10.0)](#photometryminsnr-default-100)
  - [photometryMaxElongation (default 1.5)](#photometrymaxelongation-default-15)
  - [photometryApertureFwhmFactor (default 1.5)](#photometryaperturefwhmfactor-default-15)
  - [photometryAnnulusInnerFwhmFactor / photometryAnnulusOuterFwhmFactor (defaults 3.0 / 5.0)](#photometryannulusinnerfwhmfactor--photometryannulusouterfwhmfactor-defaults-30--50)
  - [photometrySaturationFraction (default 0.85)](#photometrysaturationfraction-default-085)
  - [photometryFitPlane (default true)](#photometryfitplane-default-true)
  - [photometryMaxRegistrationSpreadPixels (default 0.5)](#photometrymaxregistrationspreadpixels-default-05)
  - [linearityMinDistinctLevels (default 1024)](#linearitymindistinctlevels-default-1024)
  - [linearityMaxFloorClippedFraction (default 0.01)](#linearitymaxfloorclippedfraction-default-001)
  - [linearityMaxConcentrationDrift (default 0.03)](#linearitymaxconcentrationdrift-default-003)
  - [linearityMinRangeMag (default 2.0)](#linearityminrangemag-default-20)
  - [linearityMinStars (default 50)](#linearityminstars-default-50)
  - [linearityMaxFrameSlope (default 0.01)](#linearitymaxframeslope-default-001)
  - [linearityMinZeroPointRangeMag (default 0.05)](#linearityminzeropointrangemag-default-005)
  - [linearityMaxSlopeTrackingCorrelation (default 0.7)](#linearitymaxslopetrackingcorrelation-default-07)
  - [linearityMaxFailingFrameFraction (default 0.2)](#linearitymaxfailingframefraction-default-02)
  - [variableMinFrames (default 20)](#variableminframes-default-20)
  - [variableMinSpanMinutes (default 30.0)](#variableminspanminutes-default-300)
  - [variableNoiseModelNeighbors (default 50)](#variablenoisemodelneighbors-default-50)
  - [variableScoreSigma (default 7.0)](#variablescoresigma-default-70)
  - [variableMinExcessScatter (default 3.0)](#variableminexcessscatter-default-30)
  - [variableMinAmplitudeMag / variableLimitedMinAmplitudeMag (defaults 0.05 / 0.1)](#variableminamplitudemag--variablelimitedminamplitudemag-defaults-005--01)
  - [variableAmplitudeNoiseFactor (default 5.0)](#variableamplitudenoisefactor-default-50)
  - [variableMinPersistenceFrames (default 5)](#variableminpersistenceframes-default-5)
  - [variableMinSplitHalfCorrelation (default 0.5)](#variableminsplithalfcorrelation-default-05)
  - [variableMaxApertureAmplitudeDifference (default 0.3)](#variablemaxapertureamplitudedifference-default-03)
  - [variableMaxSystematicsCorrelation (default 0.6)](#variablemaxsystematicscorrelation-default-06)
  - [variableSystematicsResponseFactor (default 2.0)](#variablesystematicsresponsefactor-default-20)
  - [variableLocalRadiusPixels / variableMaxLocalCorrelation (defaults 100.0 / 0.3)](#variablelocalradiuspixels--variablemaxlocalcorrelation-defaults-1000--03)
- [9. Faint-Mover Search (Experimental)](#9-faint-mover-search-experimental)
  - [faintMoverMode (default -1: from the older switches)](#faintmovermode-default--1-from-the-older-switches)
  - [enableFaintMoverSearch (default true)](#enablefaintmoversearch-default-true)
  - [faintMoverMinDisplacementFwhm (default 2.0)](#faintmovermindisplacementfwhm-default-20)
  - [faintMoverMaxSpeedPixelsPerMinute (default 1.0)](#faintmovermaxspeedpixelsperminute-default-10)
  - [enableTrailedFaintMoverSearch (default false)](#enabletrailedfaintmoversearch-default-false)
  - [faintMoverAutoMaxSpeed (default true)](#faintmoverautomaxspeed-default-true)
  - [faintMoverMinScore (default 8.0)](#faintmoverminscore-default-80)
  - [enableFaintMoverFrameLimit (default true)](#enablefaintmoverframelimit-default-true)
  - [faintMoverCloudSpread (default 0.22)](#faintmovercloudspread-default-022)
  - [faintMoverSearchSpeed (default 1)](#faintmoversearchspeed-default-1)
  - [faintMoverMaxSeconds (default 600.0)](#faintmovermaxseconds-default-6000)
- [10. Auto-Tuners](#10-auto-tuners)
- [11. Practical Starting Point](#11-practical-starting-point)

</details>
<!-- root-toc:end -->

## Shared rules and compatibility

`DetectionConfigRules.metadata()` covers all 107 primitive fields with stable names, types, defaults, stages and recommended domains. `validate(config, operation[, timing])` returns immutable structured issues; it does not change the DTO. `snapshot` clones then rejects error-level issues. `align` returns an independent copy plus changes identifying the rule, field, related fields, old/new values and direction. No engine operation implicitly aligns scientific settings.

Non-finite values read by an operation are errors. `CONFIGURATION` checks every numeric field for finite serialization, even disabled settings. Other scopes follow actual consumers: master-stack quality, transient extraction, the full pipeline and enabled stages, standalone extraction and tuning (`CALIBRATION`). The tuner does not consume the quality settings, and it replaces several detection settings during its search. See [PIPELINE.md](PIPELINE.md#configuration-snapshots-and-shared-rules).

Finite values outside recommended domains remain warnings, not new rejection limits. Preserve master-grow <= 0 (automatic), nonpositive photometry caps (uncapped), nonpositive shape/brightness ratios (disabled), and nonpositive track-count defaults. Positive ratios below 1 warn. Relative tolerances may exceed 1; signed split-half correlation spans -1 to 1. Independent images' sigma/minimum-pixel thresholds are not ordered. Persistence may exceed the minimum measurement count; actual data governs readiness.

`LEGACY_GUI` aligns the original six SpacePixels pairs in their historical directions, including disabled preferences when applied to `CONFIGURATION`. `REVIEWED_CONSISTENCY` aligns enabled grow/seed and slow-mover pairs, adds hidden quality grow and limited-readiness amplitude, and excludes rhythm/jump. Other findings (geometric jitter/jump, star-cap impossibility, configured annulus geometry and anomaly redundancy) are advisory only. Geometric jitter/jump checks depend on `Timing` because timestamp-free data forces that branch even when its checkbox is off. Unknown timing yields conditional advice, not a readiness verdict.

This document tracks the fields that actually exist in `src/main/java/io/github/ppissias/jtransient/config/DetectionConfig.java`. The defaults given are the engine's. SpacePixels ships its own profile (`src/dist/config/default_detection_profile.json` in SpacePixels), which differs on purpose, for example:

- `detectionSigmaMultiplier` 3.5 and `growSigmaMultiplier` 2.75;
- slow movers: `masterSlowMoverMinPixels` 10, `masterSlowMoverSigmaMultiplier` 3.5, `masterSlowMoverGrowSigmaMultiplier` 2.75;
- `maxStarJitter` 1.0;
- `enableGeometricTrackLinking` true.

`autoTuneMaxCandidateFrames` exists only in the SpacePixels profile; it is a SpacePixels setting, not a field of `DetectionConfig`.

## 1. Extraction And Blob Classification

### `detectionSigmaMultiplier` (default `3.5`)

Primary seed threshold for `SourceExtractor.extractSources(...)`.

- seed threshold = `backgroundMedian + backgroundSigma * detectionSigmaMultiplier`
- higher values reduce sensitivity and false positives
- lower values detect fainter structure but increase noise
- both auto-tuners search this field

### `growSigmaMultiplier` (default `2.75`)

Secondary hysteresis threshold used while the BFS expands a blob.

- lower than the seed threshold by design
- controls how much faint edge structure is retained
- too low can leak into noise
- pipeline master-star extraction uses `MasterReferenceAnalyzer.effectiveMasterGrowSigma(config)`: a positive master-grow value capped to the master seed, otherwise the master seed
- slow-mover extraction uses a stage-local `growSigmaMultiplier = masterSlowMoverGrowSigmaMultiplier`
- both auto-tuners search this field

### `minDetectionPixels` (default `10`)

Minimum blob size required before shape analysis.

- rejects hot pixels and tiny noise islands
- applies to the main extraction pass
- both auto-tuners search this field

There are no border or void settings any more (`edgeMarginPixels`, `voidThresholdFraction` and `voidProximityRadius` were removed in October 2026). Detection keeps to the session data area: where every kept frame has image data, 3 px in from the registration fill and the image edge (`ALGORITHM.md`, section 1).

### `streakMinElongation` (default `6.0`)

Elongation threshold for streak classification.

- computed from image moments
- a blob becomes a streak only if this threshold and `streakMinPixels` are both satisfied
- the auto-tuner preserves the incoming value

### `streakMinPixels` (default `25`)

Minimum footprint size required for an elongated blob to be considered a streak.

- keeps tiny elongated noise from being flagged as a real streak

### `singleStreakMinPeakSigma` (default `7.0`)

Minimum `peakSigma` required for a one-point streak track.

- used after streak linking
- unmatched single-frame streaks below this significance stay as preserved standalone streak detections instead of becoming one-point streak tracks

### `enableBinaryStarLikeStreakShapeVeto` (default `true`)

Enables the binary-star-like shape veto for unmatched single-frame streaks.

- when enabled, short wide single-frame streaks that look like merged double stars can be rejected before promotion to one-point streak tracks
- only applies to unmatched single-frame streak candidates
- disabling it preserves compatibility with cases where such shapes are expected real streaks

### `enableFaintStreakFragments` (default `true`)

Enables same-frame faint-fragment assembly before anomaly rescue.

- confirmed streak segments absorb compatible pieces and connected extensions with gaps up to 80 pixels
- a new streak needs at least four pieces spanning at least 80 pixels, including at least three elongated pieces with agreeing angles and a strict majority of stable pieces supporting the line; round pieces may fill gaps
- the ordinary streak elongation, size and peak-sigma gates are unchanged
- `TrackerTelemetry.faintStreakFragmentTimeMs` reports this pass's wall-clock cost, included in tracking

### `faintStreakLineTolerance` (default `2.0`)

Maximum perpendicular distance, in pixels, for pieces joining a faint streak line. Negative values are treated as zero.

### `enableFaintStreakSearch` (default `true`)

Runs the faint-streak search: a second, streak-only extraction of the kept frames on copies smoothed with a Gaussian the size of the stars, for trails too faint for the normal extraction. See [Faint-streak search](ALGORITHM.md#135-faint-streak-search).

- the width comes from the kept frames' star size; the thresholds are the run's; there is no other setting
- streaks found this way are linked after the normal streaks and can join or extend normal streak tracks or form new ones; a normal streak detection stays in the track it has without the search
- a single-frame streak found only this way needs no `singleStreakMinPeakSigma`; the binary-star shape screen still applies
- its detections are marked `DetectedObject.fromFaintStreakSearch`, and their measurements are those of the smoothed frame
- no other result receives its objects; photometry flags stars crossed by its streaks, as by any streak
- independent of `enableFaintStreakFragments`, which works on the normal extraction's pieces
- with the switch off, results are identical to a run without the search

### `bgClippingIterations` (default `3`)

Number of sigma-clipping passes for the histogram-based background estimate.

- more iterations better isolate the sky background
- too many iterations can overfit unusual histograms

### `bgClippingFactor` (default `3.0`)

Sigma width used to clamp the histogram bounds during background estimation.

- lower values clip bright structure more aggressively
- higher values preserve more of the original histogram

### `strictExposureKinematics` (default `true`)

Optional physical speed limit for point-like detections.

- used in time-based point linking when timestamps and exposure durations exist
- not used by the geometric fallback linker
- if enabled, a point source is not allowed to jump farther than its footprint and exposure time imply
- useful when long exposures should physically blur fast movers into streaks
- not ideal for short glints or intermittent flashes

## 2. Master Stack And Slow-Mover Extraction

### `masterSigmaMultiplier` (default `2.25`)

Seed threshold for extracting stationary objects from the median master stack.

- the seed of the first master pass, with one sky level for the whole stack; a second pass against the local sky (`SkyBackground`) seeds at 5 sigma or this value if higher, and adds the faint stars a sky gradient hides from the first pass (`ALGORITHM.md`, section 7)
- usually lower than the main detection sigma
- used with `masterMinDetectionPixels`
- the auto-tuner searches this field
- master stars are grown at `masterGrowSigmaMultiplier` (`0` = the master sigma itself)

### `masterMinDetectionPixels` (default `3`)

Minimum size for master-stack objects.

- lower values produce a more complete stationary-star map
- can also increase mask density if set too low
- the auto-tuner searches this field

### `masterGrowSigmaMultiplier` (default `0.0`)

Hysteresis threshold used to grow master-map stars after they are seeded at `masterSigmaMultiplier`.

- `0` uses the master sigma itself (the previous behaviour, no hysteresis)
- a lower value extends star footprints into their faint wings without seeding new noise islands
- values above `masterSigmaMultiplier` are capped to it
- the auto-tuner searches this field

### `enableSlowMoverDetection` (default `true`)

Master switch for the slow-mover branch.

The slow-mover branch extracts candidate footprints from the maximum stack and builds an exact object-footprint mask from the median stack. It reports morphological candidates; motion is not temporally confirmed.

### `masterSlowMoverMinPixels` (default `15`)

Minimum blob size for slow-mover extraction.

- applied to both the maximum-stack candidates and median-mask objects

### `masterSlowMoverSigmaMultiplier` (default `3.5`)

Seed threshold for the slow-mover extraction pass.

- applied to the maximum stack
- also applied to the comparison extraction on the median master stack

### `masterSlowMoverGrowSigmaMultiplier` (default `2.75`)

Temporary grow threshold used only during the slow-mover extraction pass.

- slow-mover extraction uses a stage-local `growSigmaMultiplier = masterSlowMoverGrowSigmaMultiplier`

### `slowMoverMinAxisRatio` (default `1.2`)

Minimum geometric major/minor extent ratio of a maximum-stack connected footprint. The moment-based `elongation` remains available as a separate diagnostic.

The extents are measured by projecting raw pixels along and across the intensity-derived orientation, adding one pixel to each range. For a capsule-like source, `axisRatio - 1` is an approximate total displacement in source diameters.

### `slowMoverMaxAxisRatio` (default `2.8`)

Maximum geometric axis ratio, intended to exclude longer tracks handled by the normal mover pipeline.

### `slowMoverMinFillFactor` (default `0.5`)

Minimum raw-pixel count divided by the area of the oriented bounding rectangle. Zero disables this veto while preserving the measured fill factor in diagnostics.

### `slowMoverMedianSupportOverlapFraction` (default `0.00`)

Minimum fraction of a maximum-stack footprint that must overlap the exact median-stack object mask.

- `0.0` allows a blank-sky candidate through the lower bound
- larger values require median-mask support but may reject one-frame transients and real movers alike

### `slowMoverMedianSupportMaxOverlapFraction` (default `0.80`)

Maximum fraction of a maximum-stack footprint that may overlap the exact median-stack mask.

- lower values reject candidates that look too similar to stationary median-stack sources
- `1.0` disables this upper veto; the effective upper bound is clamped to at least `slowMoverMedianSupportOverlapFraction`

### `slowMoverMinFrameSupport` (default `40.0`)

Minimum percentage (0–100) of usable quality-filtered frames with significant localized signal inside a maximum-stack candidate's footprint. The measurement searches a small aperture within the footprint in each original frame, so the source can move between positions. It requires integrated signal-to-noise of at least `5.0`; this measurement floor is fixed. Zero disables the rejection gate but still records the measured percentage.

### `slowMoverMaxStationaryLikelihood` (default `60.0`)

Maximum allowed stationary-likelihood percentage (0–100). This heuristic is the largest fraction of supported frame positions clustering within the configured star-jitter scale of one location. It is not a calibrated probability. A high value indicates a persistent source at nearly the same position, but genuinely slow motion below the positional resolution can also score high. `100.0` disables the rejection gate but still records the measured percentage.

The frame measurements use local background subtraction independently of per-frame `SourceExtractor` detections. Frame support is unavailable with fewer than two usable frames; stationarity is unavailable unless at least three supported frames span half the retained sequence. Unavailable measurements cannot veto a candidate. No three-stage stack is built.

The former percentile-stack, elongation-baseline, and residual-footprint settings have been removed. No maximum-minus-median subtraction is used.

Accepted candidates, geometric motion estimates, overlap fractions, frame-support and stationary-likelihood percentages, and stage counters are exported through `PipelineResult.slowMoverAnalysis` and `PipelineResult.telemetry.slowMoverTelemetry`. Each candidate's diagnostics include both percentages, availability flags, and supported/usable frame counts. The aggregate telemetry also exposes aligned percentage and availability lists for accepted candidates.

`estimatedMotionPixels = majorExtent - minorExtent` is a footprint-based estimate, not a measured astrometric displacement. The telemetry shape distributions include size-qualified maximum-stack objects, while overlap distributions include objects that reach median-mask evaluation.

## 3. Frame Quality Analysis

### `qualitySigmaMultiplier` (default `5.0`)

Seed threshold for the quality-analysis extraction pass.

- used by `FrameQualityAnalyzer.evaluateFrame(...)`
- usually kept fairly strict so the quality metrics are based on clear stars

### `qualityGrowSigmaMultiplier` (default `3.0`)

Secondary hysteresis threshold for the quality-analysis extraction pass.

- controls how far a quality-analysis star is allowed to grow after seeding
- keeps frame scoring independent from the main detection `growSigmaMultiplier`
- only affects `FrameQualityAnalyzer.evaluateFrame(...)`

### `qualityMinDetectionPixels` (default `5`)

Minimum blob size for the quality-analysis extraction pass.

- used together with `qualitySigmaMultiplier`

### `qualityBrightStarPeakSigmaOffset` (default `30.0`)

Additional peak sigma required above `qualitySigmaMultiplier` before a measured quality star
contributes to the bright-star eccentricity metric.

- keeps the secondary shape gate focused on genuinely bright stars
- uses the same extracted quality stars; it does not trigger a second extraction pass

### `qualityBrightStarMinStars` (default `8`)

Minimum number of bright stars required before the bright-star eccentricity metric is considered valid.

- if fewer stars qualify, the bright-star metric is reported as unavailable
- the ordinary median eccentricity metric still remains valid

### `qualityMaxElongationForFwhm` (default `1.5`)

Upper elongation limit for stars that contribute to the frame's FWHM measurement.

- elongated stars still contribute to the eccentricity metric
- they are excluded from FWHM so trailing does not look like poor focus
- preserved by the auto-tuner; it is not auto-calibrated

### `errorFallbackValue` (default `999.0`)

Fallback metric value when the analyzer cannot compute a real median.

- helps the session evaluator reject obviously unusable frames

### `minBackgroundDeviationADU` (default `10.0`)

Absolute floor on the allowed background-median deviation.

- the allowed deviation is also never smaller than the session's median per-frame sky noise
- prevents over-sensitive rejection on very stable nights and on sessions whose sky levels were equalised during stacking

### `minEccentricityEnvelope` (default `0.10`)

Absolute floor on the eccentricity rejection envelope.

- stops the MAD threshold from collapsing too tightly

### `minBrightStarEccentricityEnvelope` (default `0.10`)

Absolute floor on the bright-star eccentricity rejection envelope.

- prevents the bright-star gate from becoming over-sensitive on extremely stable sessions

### `minFwhmEnvelope` (default `0.5`)

Absolute floor on the FWHM rejection envelope.

- stops tiny focus fluctuations from causing false rejection

### `enableRegistrationCheck` (default `true`)

Checks that the frames are registered on the stars ([ALGORITHM.md, section 5](ALGORITHM.md#5-session-level-frame-rejection)): bright stars are matched to their median position over the best frames, over the whole frame and in 4 × 4 zones. Frames whose stars jump against their neighbours in time are rejected; a slow change over the session is reported in `registrationCheck` with the zones it affects.

### `qualityMaxRegistrationJumpFwhm` (default `0.5`)

A frame whose star positions, over the whole frame or in one zone, differ by more than this many star widths (FWHM) from its neighbouring frames in time is rejected: its registration failed. On eleven reference sessions the largest jump of a kept frame is 0.21 FWHM.

### `qualityMaxRegistrationCreepFwhm` (default `0.3`)

The whole frame or a zone is flagged when its star positions change by more than this many star widths over the session. Stars that move between frames leave light past the star masks, which the detection stages can take for moving objects. Flagging rejects nothing; SpacePixels offers the flagged zones as excluded areas.

### `starFwhmPixels` (default `0.0`)

The stars' width, a Gaussian FWHM in pixels, for the faint-streak and faint-mover searches and the registration check. `0` measures it: quality control measures each frame's width (`FrameMetrics.starWidthFwhm`) on its bright, isolated, round stars, as the core width from the area above half their peak ([star width](ALGORITHM.md#star-width)), and the session's width is the median of the kept frames. The calibrated Auto-Tune measures the same width on its sample regions and sets this field to it. A positive value is used as given, bounded to 1.18–7.06 px. The telemetry records the width and where it came from (`PipelineTelemetry.starWidth`).

On 23 reference sessions the width measured on the kept frames was 13 % below to 7 % above an elliptical Gaussian fit to bright isolated stars (median 3 % below), and within 8 % of Auto-Tune's (median the same). The earlier width, the extraction's second-moment FWHM divided by √2, read 8 to 32 % below the fit (median 20 %).

## 4. Tracking And Stationary-Star Vetoing

### `maxStarJitter` (default `1.0`)

Core motion/jitter scale used across the tracker.

It affects several places:

- the veto mask dilation radius is derived from `round(maxStarJitter / 2.0)` with a minimum of `1`
- baseline pairs below this jump are treated as stationary
- anti-hijack pruning removes track steps that stall within this scale
- time-based velocity tolerance uses it as a physical slack term
- both auto-tuners measure and update this field

### `maxMaskOverlapFraction` (default `0.75`)

Fraction of an object's footprint that may overlap the veto mask before the object is purged.

- purge rule: `overlapFraction > maxMaskOverlapFraction`
- larger values are more permissive near stars
- smaller values are stricter
- both auto-tuners search this field

### `predictionTolerance` (default `3.0`)

Maximum perpendicular distance from a candidate point to the projected trajectory line.

- used in both time-based and geometric linking
- larger values tolerate more curvature or measurement error
- smaller values enforce straighter tracks

### `angleToleranceDegrees` (default `2.0`)

Angular tolerance for forward-direction checks.

- used in streak linking
- used in time-based and geometric linking to reject backward or sharply diverging candidates

### `trackMinFrameRatio` (default `3.0`)

Controls the required number of points in a point track.

- `minPointsRequired = max(3, ceil(numFrames / trackMinFrameRatio))`
- the result is later capped by `absoluteMaxPointsRequired`

### `timeBasedVelocityTolerance` (default `0.10`)

Relative speed tolerance for time-based linking.

- used when timestamps exist
- allowed speed error also includes a jitter term based on `maxStarJitter`

### `streakTimeConsistencyTolerance` (default `0.50`)

Relative projected-speed tolerance for multi-frame streak tracks.

- used when timestamps exist on streak detections
- evaluated on one aggregated centroid sample per frame, so same-frame streak fragments do not count as separate time steps
- intentionally looser than `timeBasedVelocityTolerance` because faint streak parts can be missed or broken up

### `enableGeometricTrackLinking` (default `false`)

Controls whether the frame-agnostic geometric point-track linker runs when timestamps are available.

- when timestamps are available, `false` uses the time-based linker without the geometric point-linking fallback
- when timestamps are missing, geometric linking still runs because it is the only point-track linker available
- only affects point-track linking; streak linking still runs separately

### `absoluteMaxPointsRequired` (default `5`)

Upper cap for `minPointsRequired`.

- prevents very large frame sets from demanding extremely long tracks

### `maxJumpPixels` (default `400.0`)

Maximum allowed jump for the geometric fallback linker.

- does not limit the initial time-based baseline the same way
- still relevant for later geometric extension

### `maxFwhmRatio` (default `2.0`)

Morphology consistency filter for linked points.

- ratio test between consecutive detections' `fwhm`
- set to `0` to disable

### `maxSurfaceBrightnessRatio` (default `2.0`)

Morphology consistency filter based on `totalFlux / pixelArea`.

- helps reject links between mismatched profiles
- set to `0` to disable

### `rhythmAllowedVariance` (default `8.0`)

Allowed jump-size error in the steady-rhythm check.

- compared against integer multiples of the median jump

### `rhythmMinConsistencyRatio` (default `0.70`)

Minimum fraction of consistent jumps required by the rhythm check.

- larger values are stricter

### `rhythmStationaryThreshold` (default `0.5`)

Minimum median jump required for a geometric track.

- tracks whose median step falls below this are treated as stationary leakage
- this is not universally bounded by `maxJumpPixels`: geometric pruning can remove an intermediate point, increasing the remaining step, and untimed streak checks also use rhythm. The shared validator warns; only the explicit legacy GUI alignment policy lowers it to the raw jump cap.

## 5. Session Rejection

### `minFramesForAnalysis` (default `3`)

Minimum number of frames required before session-level rejection is applied.

- below this count, the engine skips outlier rejection
- this is not the pipeline's own minimum: `runPipeline` stops after quality control when it keeps fewer than three frames (`JTransientEngine.MIN_KEPT_FRAMES`), whatever this value is

### `starCountSigmaDeviation` (default `2.0`)

Controls how far star count may fall below the session median before rejection. Whatever the session's spread, a drop of less than 5 % of the median count is never rejected.

### `fwhmSigmaDeviation` (default `2.5`)

Controls how far median FWHM may rise above the session median before rejection.

### `eccentricitySigmaDeviation` (default `3.0`)

Controls how far median eccentricity may rise above the session median before rejection.

### `enableBrightStarEccentricityFilter` (default `true`)

Enables the dedicated session-level rejection gate based on bright-star eccentricity.

- the bright-star metric is still measured for telemetry even when this gate is disabled

### `brightStarEccentricitySigmaDeviation` (default `3.0`)

Controls how far bright-star median eccentricity may rise above the session median before rejection.

### `backgroundSigmaDeviation` (default `3.0`)

Controls how far the background median may deviate from the session median before rejection.

### `zeroSigmaFallback` (default `0.001`)

Fallback sigma used when a MAD-derived sigma would be exactly zero.

- prevents divide-by-zero style threshold collapse

## 6. Anomaly Rescue

### `enableAnomalyRescue` (default `true`)

Enables the final single-frame rescue pass.

- scans the exported merged transient list after tracking, so preserved standalone streak detections are eligible too
- only rescues detections that were not consumed by accepted tracks

### `anomalyMinPeakSigma` (default `8.0`)

Minimum peak significance required for anomaly rescue.

- based on `DetectedObject.peakSigma`
- sharp one-frame glints can still be rescued through this path alone

### `anomalyMinIntegratedSigma` (default `12.0`)

Minimum integrated significance required for the diffuse anomaly-rescue path.

- based on `DetectedObject.integratedSigma`
- helps rescue broader flashes whose energy is spread across more pixels

### `anomalyMinIntegratedPixels` (default `25`)

Minimum footprint size required for the integrated-sigma anomaly path.

- only applies to the diffuse integrated-sigma rescue branch
- suppresses tiny streak fragments and compact artifacts that happen to have enough total flux

### `anomalyMinPeakSigmaFloor` (default `3.0`)

Minimum local peak required before the integrated-significance rescue path is allowed.

- prevents broad low-contrast mush from being rescued just because it has enough total flux
- does not affect the main sharp-glint path governed by `anomalyMinPeakSigma`

### `anomalyMinPixels` (default `15`)

Minimum footprint size required for anomaly rescue.

- acts as the general anomaly floor before either rescue branch is considered
- protects against hot pixels and tiny defects

## 7. Common Motion And Residual Transient Analysis

### `enableCameraFixedRejection` (default `true`)

Sets aside the point detections that stay at one camera position while the sky moves between frames: hot pixels, warm pixels and dust that the calibration left, which registration moves with the dither and the drift. Runs after the star mask and before tracking, so they become no tracks, anomalies, common-motion groups or residual candidates; the groups are exported as `PipelineResult.cameraFixedGroups`.

- each frame's shift and rotation are measured from its registration fill (`FrameRegistration`); frames without usable fill are not checked
- a group is at least 3 frames, within 2 px of one camera position, whose positions in the frames spread over at least 4 px
- a group of at least 4 frames whose positions follow a straight line against time in the registered frames much better than on the camera (rms below 1 px and below half the camera fit's) is a slow mover: it stays for linking
- frames of the two sides of a meridian flip only match frames of their own side

### `enableCommonMotionRejection` (default `true`)

Sets aside compact, separated sources sharing a displacement before local rescue and activity clustering. This switch is independent of `enableResidualTransientAnalysis`.

- reads only the unclassified observations remaining after tracks, streaks and anomalies
- sources are associated chronologically by uniquely nearest matches in both directions; ambiguous observations remain available for residual review
- compactness limits are area 1–40 pixels and elongation at most 2.5; the association radius is 25 pixels, with gaps of at most six sequence-index steps
- a group needs at least two sources separated by 30 pixels or more, with at least three frames common to every source
- each observation belongs to at most one source and accepted group
- all grouped observations are removed from subsequent residual analysis, but retained in `residualTransientAnalysis.commonMotionGroups` and the full `allTransients` export
- shared displacement suggests instrumental residuals; it does not establish that the sources are physically false

### `commonMotionShiftTolerance` (default `1.0`)

Maximum difference, in pixels, between sources' displacement vectors measured relative to a shared reference frame. Negative values are treated as zero. A lower value requires a closer match.


### `enableResidualTransientAnalysis` (default `true`)

Enables optional local rescue and activity clustering after common-motion filtering. Turning it off does not disable common-motion filtering.

- runs on the remaining `PipelineResult.unclassifiedTransients` after common-motion observations are removed
- exports results through `PipelineResult.residualTransientAnalysis`

### `enableLocalRescueCandidates` (default `true`)

Enables the object-like local rescue candidate pass.

- returns weak heuristic candidates as `MICRO_DRIFT`, `SPARSE_LOCAL_DRIFT`, or `LOCAL_REPEAT`
- local repeats require at least three detections; clustered detections can share a frame
- these are kept separate from ordinary confirmed tracks

### `enableLocalActivityClusters` (default `false`)

Enables the broader leftover-point activity clustering pass after accepted local rescue candidates are removed.

- uses the same per-cluster metrics structure as local rescue candidates
- never reuses points already consumed by accepted local rescue candidates

### `localActivityClusterRadiusPixels` (default `10.0`)

Linkage radius used for broad residual activity clustering.

- larger values merge nearby leftovers into bigger review clusters
- smaller values keep the review bucket more fragmented

### `localActivityClusterMinFrames` (default `3`)

Minimum number of unique frames required before a broad local activity cluster is exported.

### Residual Rescue Heuristics

The detailed local-rescue thresholds are now engine-internal rather than public `DetectionConfig` fields.

- this keeps the public config surface small
- the three rescue kinds still use the same underlying heuristics and metrics
- if we need more control later, the better direction is a small profile-style knob rather than exposing 20+ raw thresholds again

## 8. Variable-Star Photometry

Optional stage that runs after track linking on the frames that passed session rejection. It measures forced aperture photometry of isolated master stars in every frame, checks whether the frames respond linearly to light, solves an ensemble model `m(i,j) = M(i) + Z(j) + a(j)x + b(j)y`, and scores each star against stars of similar brightness. Results are in `PipelineResult.variableStarAnalysis`; session and per-frame diagnostics are in `PipelineResult.telemetry.photometryTelemetry`.

Readiness verdicts:

- `READY`: checks A, B and D passed
- `LIMITED`: no check failed, but sky pixels are clipped at zero, the linear range is under `linearityMinRangeMag + 1`, or check D was inconclusive; only amplitudes of at least `variableLimitedMinAmplitudeMag` reach high confidence
- `NOT_READY`: a check failed or too few frames remain; light curves are still returned for diagnostics but nothing is scored

A pure power-law stretch applied from zero passes all checks, so `READY` means no non-linearity was detected, not that linearity is proven.

Apertures use a FWHM measured in this stage from second moments of bright stars. The extraction FWHM (`sqrt(lambda1 + lambda2)`) reads about 1.4 times larger for round stars and is only used to size the moment window and as a fallback.

### `enableVariableStarDetection` (default `true`)

Master switch for the whole stage.

### `photometryMaxStars` (default `0`)

Maximum number of stars measured; `0` measures every usable star. When a cap is set, each of an 8 x 8 grid of field regions contributes its share, taken at evenly spaced brightness ranks so the whole magnitude range is covered. Stars whose master-stack peak is already above `photometrySaturationFraction` of the saturation level are never measured.

Validation warns when a positive cap is below the fewest stars from which check B can count `linearityMinStars` references, or below the ensemble's 10 stars when that is larger: check B counts only stars up to the 90% brightness rank, so the default 50 needs at least 55 (`DetectionConfigRules.minimumStarsForLinearityCheck`). Only stars measured to an SNR of about 20 and without flags reach check B, so a real field usually needs a cap several times higher. The warning does not change the setting.

### `photometryMinSnr` (default `10.0`)

Stars whose median per-frame signal-to-noise ratio (main aperture, correlated sky noise included when measured) is below this are still measured and exported, but kept out of the ensemble and the variability scoring. `0` disables the cut.

### `photometryMaxElongation` (default `1.5`)

Master stars more elongated than this are not measured.

### `photometryApertureFwhmFactor` (default `1.5`)

Main aperture radius in units of each frame's FWHM. Each brightness range of stars is scored with whichever of 0.7, 1.0, this value or 2.0 x FWHM gives its constant stars the least scatter (radius at least 2 px); this value stays unless another lowers the scatter by more than 3%.

### `photometryAnnulusInnerFwhmFactor` / `photometryAnnulusOuterFwhmFactor` (defaults `3.0` / `5.0`)

Sky annulus radii in FWHM. Pixels of photometry's own star list (extracted from the median stack at 3 sigma, independent of the detection settings) are masked in the annulus. A star is not measured when its neighbours add more than 2% light to its main aperture, a neighbour lies within 1 FWHM, or a neighbour with at least 10% of its flux lies within the inner radius. A frame detection marks a star as crossed only when it peaks at 5 sigma or more and reaches the inner radius.

`PhotometryGeometry.resolve(config, measuredFwhm)` resolves effective pixel radii consistently for selection, shape/offset estimation, measurement and crossing/edge checks. Each aperture has a 1 px floor; comparison apertures extend through 2.5 FWHM, even when the configured main aperture is smaller. The inner annulus is at least 1 px outside the largest aperture, and the outer annulus at least 2 px beyond the inner. Selection also retains its existing registration-offset allowance. Frame detections use the effective inner radius; tracks and slow movers use the effective outer radius. `geometry.adjustments(config, fwhm)` exposes field/rule IDs and configured/effective pixel values for diagnostics. Factors, including legacy crossed or nonpositive finite values, are not rewritten or rejected; the geometry warning describes runtime expansion rather than an automatic profile correction.

### `photometrySaturationFraction` (default `0.85`)

A measurement is flagged saturated when its peak exceeds this fraction of the session saturation level. The level is the pile-up of clipped pixels at the top of the frame histograms, or 95% of 65535 when no frame shows one.

### `photometryFitPlane` (default `true`)

Fits the per-frame plane term `a(j)x + b(j)y`. Static spatial patterns (vignetting, missing flats) are absorbed by the star magnitudes `M(i)` either way.

### `photometryMaxRegistrationSpreadPixels` (default `0.5`)

Frames whose bright-star centroids scatter more than this (robust sigma, pixels) around the median offset are excluded.

### `linearityMinDistinctLevels` (default `1024`)

Check A. Fewer distinct pixel levels in the middle frame means 8-bit origin or heavy quantisation; the session is refused.

### `linearityMaxFloorClippedFraction` (default `0.01`)

Check A. When the median share of sky-annulus pixels at zero exceeds this, negative sky noise was clipped (for example calibrated float data converted to 16-bit) and the session is limited.

### `linearityMaxConcentrationDrift` (default `0.03`)

Check B. The concentration index is the flux within 0.7 x FWHM divided by the flux within 2.5 x FWHM, using stars with SNR of about 20 or more. The faint half of those stars sets the reference; walking towards brighter stars, the first magnitude bin that departs by more than this value (plus two standard errors of the bin median) marks the frame's linear limit. Brighter stars are flagged non-linear in that frame.

### `linearityMinRangeMag` (default `2.0`)

Check B. A frame whose linear range is narrower than this is excluded.

### `linearityMinStars` (default `50`)

Check B. Minimum number of high-SNR stars in a frame (and inside its linear range), and the minimum number of selected stars for the stage to run. Check B counts stars only up to the 90% brightness rank of a frame's high-SNR stars, so reaching this number needs more usable stars than the number itself: at least 55 for the default 50 (see [`photometryMaxStars`](#photometrymaxstars-default-0)).

### `linearityMaxFrameSlope` (default `0.01`)

Check D. A frame fails when its ensemble residual slopes against magnitude by more than this (mag per mag) and by more than 3 standard errors. Failing frames are excluded and the ensemble is solved again.

### `linearityMinZeroPointRangeMag` (default `0.05`)

Check D. Below this zero-point spread (5th to 95th percentile) there is no lever arm and the slope-tracking test is inconclusive.

### `linearityMaxSlopeTrackingCorrelation` (default `0.7`)

Check D. The session fails when the per-frame slopes correlate with the zero point or the sky level at least this strongly and the implied slope change over that range exceeds `linearityMaxFrameSlope`.

### `linearityMaxFailingFrameFraction` (default `0.2`)

Checks B and D. Share of frames that may fail before the session is `NOT_READY`.

### `variableMinFrames` (default `20`)

Minimum usable measurements for a star to be scored, and minimum frames remaining for the session.

### `variableMinSpanMinutes` (default `30.0`)

DATA gate: minimum time span of a candidate's usable measurements. Ignored without timestamps.

### `variableNoiseModelNeighbors` (default `50`)

Stars nearest in magnitude used for the expected scatter and the robust z-scores.

### `variableScoreSigma` (default `7.0`)

Both the excess-scatter z-score and the Stetson J z-score must reach this for a star to become a candidate.

### `variableMinExcessScatter` (default `3.0`)

Minimum ratio of a candidate's scatter to the larger of the global expected scatter (same-brightness peers across the frame) and the local constant-star scatter (nearby peers of similar brightness when at least 5 exist). Stars below this multiple remain constant even if their robust z-score is high. Set to `0` to disable.

### `variableMinAmplitudeMag` / `variableLimitedMinAmplitudeMag` (defaults `0.05` / `0.1`)

AMPLITUDE gate: minimum robust amplitude (95th minus 5th percentile) for `READY` and `LIMITED` sessions.

### `variableAmplitudeNoiseFactor` (default `5.0`)

AMPLITUDE gate: the amplitude must also exceed this multiple of the larger of the global expected scatter and the local constant-star scatter.

### `variableMinPersistenceFrames` (default `5`)

PERSISTENCE gate: longest run of consecutive measurements deviating on the same side by more than 1.5 x expected scatter.

### `variableMinSplitHalfCorrelation` (default `0.5`)

SPLIT_HALF gate: correlation between consecutive non-overlapping measurement pairs. This guards against noise, not against shared systematics.

### `variableMaxApertureAmplitudeDifference` (default `0.3`)

APERTURE gate: the largest share of a candidate's variation by which its 1.0 x and 2.0 x FWHM curves may differ through time (the slope of their difference against the scored curve). A larger difference fails the gate only when it is also beyond two standard errors; a difference that cannot be measured fails it. The name is kept for profile compatibility; it compared percentile amplitudes until JTransient 1.0.8.

### `variableMaxSystematicsCorrelation` (default `0.6`)

SYSTEMATICS gate, applied to the frame zero point, FWHM, the star's local sky and the x/y registration offsets. The gate fails when either:

- the light curve's changes from one frame to the next correlate with the systematic's changes more strongly than this (the star follows it frame by frame, as a blend leaking with seeing does; smooth real variability barely changes between frames), or
- the raw correlation exceeds this and the candidate's amplitude is within `variableSystematicsResponseFactor` of what constant stars show for that systematic.

Raw correlation alone does not fail the gate, because a real variable that brightens or fades steadily correlates with any steady drift in the session.

### `variableSystematicsResponseFactor` (default `2.0`)

SYSTEMATICS gate: for each correlated systematic, the response of every constant star is measured (slope of its light curve against the systematic times the systematic's 5th-95th percentile range). The gate fails only when the candidate's amplitude is at most this factor times the 99th percentile of those responses among the 200 constant stars nearest in magnitude, i.e. when the systematic could plausibly have produced the change. The limit for the most correlated systematic is exported as `StarLightCurve.systematicsLimitMag`.

### `variableLocalRadiusPixels` / `variableMaxLocalCorrelation` (defaults `100.0` / `0.3`)

LOCAL gate: compare with up to 10 sufficiently precise nearby stars, including other candidates; at least 3 are required. The gate fails when the median absolute correlation exceeds this limit and the neighbours share at least 30% of the candidate's change. See [algorithm reference](ALGORITHM.md#variable-star-photometry) for reference selection.

Candidates that pass every gate are `HIGH_CONFIDENCE`, one failure gives `POSSIBLE`, more give `REJECTED`. A LINEARITY gate also fails when the star was flagged saturated or non-linear in any frame.

## 9. Faint-Mover Search (Experimental)

Digital tracking of point-like movers too faint for the single frames: the kept frames are shifted along trial motions and added, so a mover's light adds up while the noise averages down. Its candidates are a separate, unverified list (`PipelineResult.faintMoverCandidates`), not tracks, and no other result changes. The method, its checks and measurements are in [ALGORITHM.md](ALGORITHM.md#faint-mover-search).

### `faintMoverMode` (default `-1`: from the older switches)

Which faint-mover searches the run makes, after residual analysis: `0` none, `1` the point-like search, `2` the short-trail search (see `enableTrailedFaintMoverSearch` below for its range and needs), `3` both in the same run, the point search first. Both searches use the same kept frames, star width, streak masks and tracks; each has its own candidates (`PipelineResult.faintMoverCandidates` for point-like movers, `PipelineResult.trailedFaintMoverCandidates` for trailed ones), its own telemetry (`faintMoverSearchTelemetry`, `trailedFaintMoverSearchTelemetry`) and its own speed rules and time limit. With both, a trail search that fails is recorded (`skippedReason` "failed: ...") and the point result stands. The trail search took about five times as long as the point search on DECam sessions. The default, `-1`, takes the mode from the older switches `enableFaintMoverSearch` and `enableTrailedFaintMoverSearch` (giving `1` with their defaults), so configurations written before the mode keep their meaning; `DetectionConfig.effectiveFaintMoverMode()` gives the mode a run uses. The constants are `FAINT_MOVERS_OFF`, `FAINT_MOVERS_POINT`, `FAINT_MOVERS_TRAIL` and `FAINT_MOVERS_BOTH`.

### `enableFaintMoverSearch` (default `true`)

Deprecated: used only while `faintMoverMode` is `-1`, where off means mode `0`. The search runs after residual analysis. It needs capture times on the kept frames and at least 8 kept frames in one session; frames separated from the others by a gap of over two hours are left out. Its CPU run time grows with the number of trial motions, frames and pixels: about 70-90 s for 28 frames of 60 megapixels over 75 minutes and 225-300 s for ~106-111 frames of ~4-5 megapixels over four hours on a multi-core laptop/desktop. When instantiated with `ComputeOptions` (`AUTO` or `GPU`), it automatically uses an OpenCL GPU if available and verified bit-identical and faster than CPU (`AUTO` requires >2× benchmark speedup and falls back transparently to CPU otherwise). For example, on an NVIDIA GeForce RTX 5060 Laptop GPU, the coarse pass runs roughly 25×–75× faster, cutting long ~111-frame sequences from ~226 s to ~16 s (~14× stage speedup) and medium sessions by ~3×–4× (high-MP low-motion sessions remain limited mainly by CPU tile preparation around ~72–77 s). With wide stars or frames close in time, the first pass also adds pixels or frames together; see `faintMoverSearchSpeed`.

### `faintMoverMinDisplacementFwhm` (default `2.0`)

Slowest motion searched, as the distance moved over the session in star widths (FWHM); refinement never reports a slower one. A slower object stays inside its own median-stack footprint and is subtracted with the static field. SpacePixels displays the corresponding arcsec/min rate when WCS/timing are available, labels pre-run seeing estimates, and requires at least 2 FWHM/session in its controls. The engine field retains its relative-displacement meaning.

### `faintMoverMaxSpeedPixelsPerMinute` (default `1.0`)

Fastest motion searched, in pixels per minute, when `faintMoverAutoMaxSpeed` is off or the frames have no exposure times. The number of trial motions grows with its square, and the search is not run when it would need more than 100,000 on CPU (or 400,000 when using a verified OpenCL GPU backend) or one tile's work more than a quarter of the heap. With the automatic speed on, the time limit never lowers the speed below this value.

### `enableTrailedFaintMoverSearch` (default `false`)

Deprecated: used only while `faintMoverMode` is `-1`, where it means mode `2` (the short-trail search instead of the point search). The experimental short-trail search It needs exposure durations and searches from two stellar FWHM per median exposure to the configured maximum, capped at six FWHM. With automatic fastest motion on, the ceiling is six FWHM, subject to the motion budget. The trail search selects its own spatial bin and uses every retained exposure in the session. It reports partial coverage when the time limit interrupts the run. See [short-trail scoring](ALGORITHM.md#experimental-short-trail-search).

### `faintMoverAutoMaxSpeed` (default `true`)

Chooses the fastest motion during the run, from what only the run knows:

1. 2 star widths per exposure (`POINT_TRAIL_FWHM`), the fastest a mover stays point-like at, from the session's star width (`starFwhmPixels` or the kept frames' measurement) and the median exposure of the searched frames;
2. lowered to 90 % of the first pass's motion limit on the compute path in use: 100,000 on the CPU, 400,000 on a GPU that passed its self-test;
3. lowered until one tile's work fits in a quarter of the heap, so the search is never skipped for memory;
4. lowered until the search should finish within `faintMoverMaxSeconds`: one tile is prepared and its first pass timed on this computer, on a sample of the motions (2 % on a GPU, 1 % on the CPU, at least 256). On a GPU a second sample of twice that separates each motion's cost from the tile's fixed cost. On the CPU the same sample then runs on as many workers at once as the search can have, because the first pass is limited by the memory bandwidth: it measures how many tiles' worth of work the computer does at once. On a 97-frame session searched on a laptop CPU the search then took about 6 % longer than estimated. The search time at a slower motion follows from the tile's size with its margin, the motions, the coarse frames and the workers the heap allows, with 20 % added for refinement and memory management. The estimate must stay within 80 % of the time left. This step never lowers the speed below `faintMoverMaxSpeedPixelsPerMinute`.

The speed is rounded down to 0.001 px/min. The telemetry records it (`maxSpeedPixelsPerMinute`), what set it (`maxSpeedLimit`: `POINT_LIKE`, `MOTION_LIMIT`, `MEMORY`, `TIME_LIMIT`, or `NO_EXPOSURE_TIMES` when the configured value was used), the speed before the time limit lowered it, the estimated search time and the time the sample took (`sampleMs`, included in the search time).

### `faintMoverMinScore` (default `8.0`)

Score a candidate must reach: its PSF-filtered stack over the noise of such stacks in its tile. Empirical, not a calibrated significance. On the reference sessions, null controls (shuffled times, mirrored residuals) left at most about one candidate at 8 away from bright movers.

### `enableFaintMoverFrameLimit` (default `true`)

Rejects a candidate whose score comes from a few frames. Each frame's contribution along the path is capped at the path's median unmasked frame plus 3 frame noises, and the capped score must still reach `faintMoverMinScore`; the telemetry counts these rejections as `rejectedFewFrames`. A faint mover is about equally faint in every frame, so the cap rarely touches it; a residual that a run of frames shares, such as faint star tails past the star mask, loses most of its score. It cannot stop a residual spread over about a third of the frames or more. Switch it off to compare with the earlier behaviour.

### `faintMoverCloudSpread` (default `0.22`)

When the kept frames' transparency varies more than this, the faint-mover search allows for clouds. The search measures each frame's transparency once per run (the share of the median stack's starlight it shows, on up to 300 bright isolated stars), and the spread is their standard deviation over their median. Above the limit, each frame's residual subtracts the static sky scaled to its transparency and corrected by the frames themselves, and each frame is weighted by its transparency over its noise; below it, the search runs exactly as without the correction ([the algorithm](ALGORITHM.md#21-experimental-faint-mover-search)). The telemetry records the spread (`transparencySpread`) and whether clouds were allowed for (`cloudCorrection`); the path search takes the same limit.

Through clouds, subtracting the same median stack from every frame leaves faint stars and galaxies in the clear frames and takes them out of the cloudy ones, which slow paths collect as false candidates. The correction removes them but takes 1.2 to 2 times as long on large sessions. Clear sessions measured 0.006 to 0.043, and sessions with some haze or a long night's extinction up to 0.21, without false candidates. On a clear DECam night with a block of 30 % of its frames dimmed, false candidates appeared from 0.24 (1, then 9 at 0.29, 39 at 0.33, 172 at 0.39 and 695 at 0.49), and the correction left only the night's real candidates. 0 allows for clouds whenever the frames differ at all; a large value never does.

### `faintMoverSearchSpeed` (default `1`)

How much cheaper the first pass, which tries every motion at every position, may be. Every candidate is still refined and checked on all frames at full resolution, so its score means the same at every speed; a cheaper first pass can only miss candidates.

| Value | First pass | Measured, against the search before this setting existed |
|---|---|---|
| `0` normal | Every pixel of every frame | Identical results, up to about twice as fast |
| `1` fast | 2 × 2 pixels added when the star size is at least 3.5 px; consecutive frames added while the fastest motion moves at most 0.65 star sizes across them | 3.5 to 7 times faster on two DECam sessions with 4–5 px stars, missing about one in 50–100 recovered synthetic movers, each close to the score or stationary limit; identical results and 1.8 times faster on a 106-frame session with 2.35 px stars |
| `2` faster | 2 × 2 pixels added when the star size is at least 2 px; frames added across up to 1.3 star sizes | About 9 times faster on the DECam session and 13 times on the 2.35 px session, which kept every recovered synthetic mover but missed its one real candidate, close to the score and half-session limits |

The telemetry records the speed (`searchSpeed`) and what it did (`coarseBin`, `coarseFrames`). Other values are reported as outside the domain and treated as the nearest of these.

### `faintMoverMaxSeconds` (default `600.0`)

Shared time limit, in seconds from the start of the search, applying to both CPU and OpenCL GPU coarse paths. When it is reached, the remaining tiles are not searched and the telemetry says so (`truncated`, `tilesSearched` of `tiles`).

## 10. Auto-Tuners

The tuners return settings for a subsequent pipeline run; neither changes the base configuration while searching. [ALGORITHM.md](ALGORITHM.md#auto-tuning) defines both methods and their objectives, and [PIPELINE.md](PIPELINE.md#calibratedautotunertune) defines result/fallback contracts.

| Tuner | Fields supplied by the result |
|---|---|
| Calibrated | `detectionSigmaMultiplier`, `growSigmaMultiplier`, `minDetectionPixels`, `masterSigmaMultiplier`, `masterGrowSigmaMultiplier`, `masterMinDetectionPixels`, `maxMaskOverlapFraction`, `maxStarJitter`, `starFwhmPixels` (0 when it measured no star) |
| Legacy | The three per-frame fields, `maxMaskOverlapFraction` and `maxStarJitter`; master settings are preserved |

Fields outside the tuned set retain their base values. Auto-Tune does not set the slow-mover thresholds, photometry controls or faint-mover search. Sampling-side quality/background/streak settings can affect recommendations. Profile budgets and search grids are algorithm parameters, not additional `DetectionConfig` fields.

## 11. Practical Starting Point

If you do not have strong prior knowledge of the dataset:

1. start from `new DetectionConfig()`
2. run `CalibratedAutoTuner.tune(...)`
3. use the returned `optimizedConfig` with `runPipeline(...)`
4. only hand-tune fields like `enableSlowMoverDetection`, `strictExposureKinematics`, `maxJumpPixels`, or anomaly thresholds after reviewing telemetry

For variable stars, retain the general defaults: 50 magnitude neighbours for the empirical noise model, a separate 100-pixel local-comparison radius, score 5, persistence 5 frames, and amplitude floors of 0.05 mag (`READY`) / 0.10 mag (`LIMITED`). Auto-Tune does not estimate these settings. Increasing the comparison pool changes the brightness range represented, especially in sparse fields. Lowering the absolute amplitude floor does not bypass empirical-noise or consistency checks; catalogue membership alone does not demonstrate detectable variation during the session.
