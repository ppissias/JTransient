# Feature requests and algorithm proposals

Proposed changes to what JTransient detects, measures or tunes. Code organisation belongs in [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md), current behavior in [ALGORITHM.md](ALGORITHM.md), and application features in SpacePixels' [feature requests](../SpacePixels/FEATURE-REQUESTS.md).

These are proposals, not implementation authorisations. Retain current algorithms and defaults until evidence supports a change and the maintainer agrees. Change one algorithm at a time and check recovery, false candidates, cost and unaffected results as described in [DEVELOPER.md](DEVELOPER.md#real-data-checks). Remove completed or closed requests; git history and the [existing research archive](docs/research/slow-movers/README.md) preserve their reviews. The declined decisions below remain binding.

## Open proposals

| ID | Status | Remaining scope and trigger |
|---|---|---|
| [PT-5](#pt-5-registration-quality-and-shared-jitter-tolerances) | Registration measured (2026-11-20); jitter review open | Use the registration check's measurements to decide whether shared `maxStarJitter` tolerances need to change. |
| [PT-10](#pt-10-minimum-fill-for-timed-point-tracks) | Proposed | Require timed point tracks to cover a minimum share of the frames they span; measure faint real movers first and compare order against [XC-3](#xc-3-local-background-and-noise-for-frame-extraction). |
| [SM-F8](#sm-f8-frame-check-for-runs-of-leaky-frames) | Proposed; later addition | Leave out runs of frames whose star tails leak past the faint-mover mask (where the few-frame check cannot stop a third or more of frames). Needs a second affected session. |
| [SM-F9](#sm-f9-slow-mover-candidates-made-by-hot-pixels) | Proposed | Reject maximum-stack slow-mover candidates that stay at one camera position (hot pixels drawn into dashes by drift). Related: [RV-1.1](#rv-11-hot-pixels-can-pass-the-follows-sky-test). |
| [SM-F11](#sm-f11-faster-faint-movers-trails-and-memory) | Opt-in trail search shipped (2026-12-02); calibration & streaming open | Calibrate trail mode across unmodified sessions before default changes, add GPU exposure streaming beyond resident VRAM, and consider per-frame tight margins for point-only mode. |
| [SM-F12](#sm-f12-score-threshold-for-the-number-of-motions-searched) | Watch item (edge-noise fault fixed in 1.1.2) | Scale `faintMoverMinScore` with motion count only if wide searches still show near-threshold chance candidates on more sessions. |
| [SM-F13](#sm-f13-fit-a-reference-to-each-exposure-for-faint-movers) | Proposed experiment | Fit a non-negative weighted static-sky blend per exposure and measure faint-mover recovery near stars at matched false-candidate rate. |
| [ST-8](#st-8-line-shaped-filter-for-faint-streaks) | Proposed experiment | Search individual exposures with oriented line templates before thresholding, compared with current Gaussian-smoothed faint-streak extraction. |
| [XC-3](#xc-3-local-background-and-noise-for-frame-extraction) | Open; parked at maintainer request | Resume with continuous local sky correction alone (keeping baseline noise and thresholds fixed); preserve associations, photometry and boundary calibration. |
| [VS-13](#vs-13-variable-star-recovery-and-false-candidate-investigation) | Investigation plan recorded; experiments pending | Audit known-variable recovery and suspicious candidates on saved reference runs before proposing photometry changes. |
| [RV-1](#rv-1-findings-from-the-pull-request-1-review) | Open; two behavioral findings remain | `RV-1.1` hot pixels passing follows-sky test on steady sub-pixel drift; `RV-1.2` faint trails also exported as unclassified transients. (`RV-1.4`/`1.5`/`1.7` moved to [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md).) |

**Mover consolidation decision (2026-11-05).** The digital-tracking delivery (SM-F2 and SpacePixels F25) is complete. Close the current SM-F1/SM-F3 temporal, morphology, position and gate investigations and the bounded SM-F6 validation/review campaign. Retire SM-F4 residual weighting and SM-F5 acceleration as separate open proposals; both remain unimplemented, with no validated replacement selected. Retain the present scientific filters and defaults; this closure does not claim universal completeness, calibrated confidence or the absence of difficult sources. The existing archive and [code history](docs/research/slow-movers/CODE-HISTORY.md) remain available separately.

**Memory bounding (SM-F14, implemented 2026-12-08, retired).** Compact extraction footprints (`CompactPixelList`), earlier extraction release, explicit live-memory reservation with clean pre-allocation skips (`FaintMoverSearch`, `WorkerPool`), row-band master stacks and `FrameLoader` full-pipeline streaming with rejected-frame eviction (coordinated with SpacePixels `SessionFrameStore`) are complete and documented in [PIPELINE.md](PIPELINE.md).

<!-- Stable targets for retired request IDs in historical documents. -->
<a id="sm-f1-temporal-confirmation-of-slow-mover-candidates"></a>
<a id="sm-f3-improvements-to-maximum-stack-slow-mover-detection"></a>
<a id="sm-f4-bright-star-residuals-in-faint-mover-searches"></a>
<a id="sm-f5-faint-mover-runtime-and-memory-scaling"></a>
<a id="sm-f6-faint-mover-validation-and-candidate-review"></a>
<a id="sm-f7-complementary-high-sensitivity-moving-object-searches"></a>
<a id="sm-f7-slow-and-faint-mover-extensions"></a>
<a id="sm-f14-bound-detection-memory-for-large-sessions"></a>
<a id="rv-14-very-large-faint-mover-time-limit-overflows"></a>
<a id="rv-15-orphaned-notifyobserver-javadoc"></a>
<a id="rv-16-duplicated-star-veto-overlap-rule"></a>
<a id="rv-17-diagnostics-are-copied-under-the-evidence-pool-lock"></a>
<a id="vs-9-selected-stars-and-the-linearity-check-minimum"></a>
<a id="vs-11-photometry-strictness-defaults-and-recovery-review"></a>

## PT-5. Registration quality and shared jitter tolerances

**Proposed assessment.** The maintainer prefers assessing registration quality before splitting `maxStarJitter` into more settings. No tolerance or migration change is agreed.

**Registration now measured (2026-11-20).** Quality control's [registration check](ALGORITHM.md#5-session-level-frame-rejection) (`RegistrationCheck`) measures residual stellar alignment per frame and in 4 × 4 zones, in star widths, and rejects frames whose stars jump. On eleven reference sessions it measured at most 0.20 FWHM of creep in any zone except a 50 mm wide field (0.38–0.51 FWHM at its edges). `RegistrationCheck` does not yet feed into any `maxStarJitter` consumer (`MasterVetoMask`, point/streak linkers, slow-mover evidence, photometry, Auto-Tune and SpacePixels reporting).

What remains is the jitter-tolerance question, now with those measurements to hand: determine whether photometry or `RegistrationCheck` should supply one shared assessment, separate measured uncertainty from detection-policy minima before changing jitter consumers, and validate useful-mover retention and stationary false tracks on good and poor registrations (coordinating any settings changes with SpacePixels). Current behavior: [registration](ALGORITHM.md#1-border-drift-diagnostics), [configuration](CONFIG.md).

## PT-10. Minimum fill for timed point tracks

**Proposed; no rule is agreed.** In a long sequence a timed point track needs only five points, wherever they fall: the required count is the frame count divided by `trackMinFrameRatio`, capped at `absoluteMaxPointsRequired` (5). `TimedPointLinker` has no continuity gate (`coverageRatio` is used only to rank candidates); the rhythm check runs only in `GeometricPointLinker` and in streak consolidation. Where single-frame detections are dense, unrelated ones line up by chance. Current behavior: [time-based linking](ALGORITHM.md#10-time-based-point-linking).

**Evidence (2026-11-08).** A SpacePixels archive batch at maximum auto-tune gave long DSLR sequences hundreds of moving tracks each. A typical false track has 5–6 points spread over most of the session and appears in 5–8% (median) of the kept frames between its first and last point. These tracks don't follow the frame drift (0–1% within 20% of its velocity), and they sit where detections are dense ([XC-3](#xc-3-local-background-and-noise-for-frame-extraction)). Real tracks fill their span:

| Sequence | Moving tracks | Tracks that appear in at least 30% of their span |
|---|---|---|
| DSLR, galaxy, 101 frames | 1,661 | 0 |
| DSLR, wide field, 150 frames | 1,366 | 1 |
| DSLR, wide field, defocused, 42 frames | 1,505 | 108 |
| DSLR, galaxy, 97 frames | 640 | 1 |
| Galaxy field, 38 frames | 129 | 44 |
| Wide-field reference, known asteroids | 3 | 3 (fill 43–100%, median 83%) |
| Near-Earth asteroid session | 1 | 1 (100%) |

**Proposal.** Require a track's points to cover a minimum share of the kept frames it spans (for example 30%), or limit the longest gap between consecutive points. Applied while a track grows rather than only at the end, the rule would also shorten candidate evaluation across long spans.

**Before adopting.** Only four real tracks were checked. A faint real mover that falls below the threshold in many frames, crosses star masks or bright regions, or loses rejected frames could drop under the line. Measure injected faint movers and the reference regression, and compare a fill share with a gap limit. Timed tracks may still bend ([PT-3](#declined)). Reducing detection density first ([XC-3](#xc-3-local-background-and-noise-for-frame-extraction)) may remove most of these tracks; decide the order from that comparison.

## SM-F8. Frame check for runs of leaky frames

**Proposed; a later addition to the delivered few-frame check.** In a 68-frame session, every star in frames 4–11 had a faint one-sided tail in the same direction (roughly 1% of its light or less), and quality control passed those frames (bright-star elongation 1.16–1.31 against a 1.32 limit). Bright stars' tails reached past the faint-mover star mask, and the search reported 200 false candidates. The few-frame check, `enableFaintMoverFrameLimit` (on by default, see [ALGORITHM.md](ALGORITHM.md#faint-mover-search)), removes candidates whose score comes from a few frames (leaving 1 of 174 on a crop of that session), but cannot stop a residual shared by a third or more of the frames.

**Evidence for the check (2026-11-08, real-engine runs on crops).** Injected movers were recovered as before (25 of 35 in quiet sky and 12 of 12 passing a bright star); the wide-field reference kept its 10 known candidates with unchanged scores; other false candidates on the injected crop fell from 102 to 2. A wider bright-star mask (lost 3 of 12 injected movers passing a bright star), dropping the strongest 18% of frames per path (lost 41% of score-8 movers), and tightening QC elongation (rejected 26 of 60 good frames) were all rejected.

**Proposal.** Measure light just past the mask of about 150 moderately bright, unsaturated stars (over 100 sigma in the stack) in 12 directions, in frame noises. Flag runs of 3 or more consecutive frames at 0.5–0.75 or more, each pointing within 45 degrees of the one before, and leave them out of the faint-mover search. Across 25 datasets this flagged exactly frames 4–11 of that session, 6 of 211 frames in one wide-field DSLR sequence, and nothing else. Because it was designed on the only known affected session, wait for a second affected session before adoption. (Related star-residual proposals: [SM-F13](#sm-f13-fit-a-reference-to-each-exposure-for-faint-movers) and SpacePixels [F40](../SpacePixels/FEATURE-REQUESTS.md#f40-sessions-with-changing-transparency-and-seeing) item 3.)

## SM-F9. Slow-mover candidates made by hot pixels

**Proposed (2026-11-08).** In a batch of 102 archive sessions, two uncalibrated sessions gave 36 and 23 slow-mover candidates where most sessions gave none (44 frames on a 0.4 MP sensor; 6 frames on a 1.9 MP sensor). Their maximum-stack cut-outs are full of short parallel dashes matching the session's drift (5 × 1 px and 7 × 2 px): hot pixels dragged by dither/drift.

Camera-fixed rejection does not see them because a single hot pixel falls below `minDetectionPixels`, so it never becomes a per-frame detection; only the maximum stack joins its positions into an object large enough for `masterSlowMoverMinPixels`. `SlowMoverAnalyzer` / `SlowMoverFrameEvidence` has no camera-coordinate check of its own (`FrameRegistration` is not passed in, and `SlowMoverFrameEvidence` only filters registration fill).

**Proposal.** Before accepting a maximum-stack candidate, project its brightest pixel back to camera coordinates in each frame (position minus frame offset) and reject it when one camera position (within a pixel) is above noise in most frames; a real slow mover moves in camera coordinates as well. (Do not use a shape/drift-direction veto, which is declined under [SM-1](#declined) and would reject real movers aligned with drift.) Validate on the slow movers kept by reference datasets and count what remains on the two sessions. (Related hot-pixel item on point tracks: [RV-1.1](#rv-11-hot-pixels-can-pass-the-follows-sky-test).)

## SM-F11. Faster faint movers: trails and memory

**Implemented (opt-in trail search, 2026-12-02; memory admission hardened under SM-F14, 2026-12-08).** The opt-in trail search (`faintMoverMode = FAINT_MOVERS_TRAIL` or `FAINT_MOVERS_BOTH`, covering `POINT_TRAIL_FWHM = 2.0` to `MAX_TRAIL_FWHM = 6.0` star widths; maintainer agreed not to search trails above 6 star widths) ships with:
- Anisotropic polar coarse motion grid (`trailMotionGrid`, `estimateTrailGrid`) and explicit live-memory admission (`planTrailMemory`);
- Shared `COARSE_BIN = 2` full-image residual cube with no per-tile motion halos (`TrailedResiduals`), line-filtered coarse stacking on CPU (`TrailedCoarseSearch`) and OpenCL GPU (`OpenClTrailedSearch`, up to 4 resident device banks / 75% VRAM, `MAX_MOTIONS_GPU = 400_000` vs CPU `100_000`);
- Exposure-specific native patch refinement with split-half, few-frame, stationary and camera checks (`TrailedMoverSearch`).

In the cropped deep-reference FITS injection pilot (same motion grid, 8-candidate uninjected-control budget), the trail branch recovered 13 of 24 injections vs 9 for point scoring, with native refinement dominating the added work.

**Remaining open scope:**

1. **Calibration and refinement cost before any default change.** Trail search remains opt-in (default is Point-only). Measure recovery, false-candidate rates, and native-refinement runtime across unmodified sessions and synthetic 0.5–3.5″/min injections before deciding whether to change defaults; preserve slow-mover outputs on the reference regression.
2. **GPU exposure streaming when the coarse cube exceeds resident VRAM.** `OpenClTrailedSearch` keeps the coarse cube resident across up to 4 device banks (75% VRAM budget) and currently falls back to Java on `OUT_OF_MEMORY`. In the pilot, streaming 98 frames in batches of 12 gave identical coarse sums and coverage while cutting the GPU frame buffer from 821 MB to 101 MB, and reusing each upload across 8 patches beat Java coarse stacking (whereas repeated uploads can lose to parallel Java). Size spatial/motion batches from the device budget, combine sums and support before taking maxima/thresholds, and measure full-session runtime before enabling automatic streaming fallback.
3. **Per-frame tight margins for point-only mode (optional memory saving).** `FaintMoverSearch` in point-only mode still pads every frame of a 512 px tile by the uniform `v_max × halfSpan` margin; allocating each frame `k` its exact `v_max × |t_k - t_ref|` margin saves ~2.4–3× tile RAM at high point speeds with zero change to scientific results.

## SM-F12. Score threshold for the number of motions searched

**Watch item (2026-11-27); no rule agreed.** `faintMoverMinScore` (default 8.0) is fixed regardless of how many motions a search tries. The original motivating comet-session burst (66 low-score candidates over 318,060 GPU motions) turned out to be an edge-tile noise-underestimation fault, fixed in JTransient 1.1.2 (`stackNoise` scaling in `FaintMoverSearch`); with that fix, the comet session yields zero candidates over 359,920 motions while the deep reference keeps 19 coherent faint asteroid candidates.

No current evidence requires raising `faintMoverMinScore` with motion count. Keep this open only as a watch item for wide searches on additional sessions; if near-threshold chance candidates still appear, check star light past the mask ([SM-F8](#sm-f8-frame-check-for-runs-of-leaky-frames), [SM-F13](#sm-f13-fit-a-reference-to-each-exposure-for-faint-movers)) and injected-noise controls before adopting a trials-adjusted threshold.

## SM-F13. Fit a reference to each exposure for faint movers

**Proposed experiment (2026-11-28).** Fit the static sky in each exposure as a non-negative weighted blend of a few median reference stacks from other time blocks, estimated from unsaturated stars with enough time separation to limit self-subtraction of movers. Keep the current star mask, searched frames and motion grid fixed for the first comparison. (Existing `StaticField` only refines a single scalar-scaled static field under cloud correction, and an earlier local 5 × 5 star-shape correction weakened known asteroid (11579) Tsujitsuka.) [Heinze et al., §4.2.4](https://arxiv.org/pdf/1508.01599#page=26) · [Earlier JTransient trials](docs/research/slow-movers/12-faint-mover-star-mask/README.md#other-approaches-tested)

Compare blind searches on a galaxy session and a large nebula session for reviewed false paths and on the wide-field reference for known asteroid recovery. Inject movers across brightnesses and speeds, both near stars and in quiet sky; compare false-candidate counts at matched recovery, recovery at matched false-candidate counts, runtime and self-subtraction of the slowest injections. [Paired baseline runs](docs/research/slow-movers/12-faint-mover-star-mask/README.md#matched-full-session-results)

## ST-8. Line-shaped filter for faint streaks

**Proposed experiment (2026-11-28).** Search individual exposures with line templates broadened to the measured star width, using a small set of lengths and angles, and threshold the resulting line scores so weak pixels along a trail contribute before a connected footprint forms. Compare with the current isotropic Gaussian-smoothed extraction in `FaintStreakSearch`, using the existing streak linking in both runs. [Current faint-streak search](ALGORITHM.md#135-faint-streak-search) · [Nir et al.](https://arxiv.org/abs/1806.04204)

Measure recovery of real and injected trails by length and brightness, review diffraction spikes and other false streaks at matched recovery, count duplicate detections across templates, and measure runtime. ([SM-F11](#sm-f11-faster-faint-movers-trails-and-memory) covers trailed movers in shift-and-stack.)

## XC-3. Local background and noise for frame extraction

**Open, parked at the maintainer's request; retain the current per-frame model.** A continuous local sky/noise prototype improved fixed-flux recovery, but also lost some controlled recoveries, changed source associations and photometry classifications/readiness, and added many unverified findings. No production algorithm, gate or default change is selected. The master reference's existing local-sky pass remains unchanged.

**Next experiment if resumed.** Change only the continuous local sky estimate, retaining the baseline's exact per-frame global noise estimates and configured seed and grow multipliers. Compare reviewed false timed tracks and known-mover recovery in galaxy and gradient fields, with flat sky as a control. Use consistent local background subtraction for measurements on the original pixels. Check how footprints, centroids, fluxes, elongation and source associations change. Evaluate another noise estimator separately, after this comparison. Frame extraction needs its own local sky estimate, before the photometry stage.

Keep path coverage and score calibration separate: continuous background interpolation avoids hard cell boundaries, and digital tracking already reads motion-sized halos, while per-tile noise estimates can still change scores near a reference-tile boundary. Successor validation needs crossing and near-threshold controls, retained source support/associations, star-by-star photometry, false-candidate review and runtime across gradients, extended emission and flat sky. Preserve the master reference's coverage. Current implementation: [extraction](ALGORITHM.md#3-single-frame-extraction-internals), [master stars](ALGORITHM.md#7-master-star-extraction), [faint search](ALGORITHM.md#faint-mover-search), [SourceExtractor](src/main/java/io/github/ppissias/jtransient/core/SourceExtractor.java).

**New evidence (2026-11-08).** A SpacePixels archive batch at maximum auto-tune gave long DSLR sequences hundreds of false moving tracks each ([PT-10](#pt-10-minimum-fill-for-timed-point-tracks)). Per-frame extraction thresholds the raw frame at one frame-wide median plus k sigma, so where the sky or an extended object is brighter than that median the threshold sits closer to the noise. Measured in 128-px blocks, in units of each block's own pixel noise:
- In a 101-frame galaxy sequence, the 3.7% of blocks below 6 (the galaxy) hold 88% of the track points.
- In a 150-frame wide-field sequence with a gradient, the 23% of blocks below 6 hold 94%.
- Flat sky sits at 7–8, because the frame-wide sigma is about twice the pixel noise.

In these sequences the auto-tuner also raised `maxMaskOverlapFraction` (0.65–0.85, against 0.5 in quiet sequences), and 12–21% of their track points lie on the saved star mask. Revisit that choice after a local-sky change. This evidence supports resuming with the planned local-sky experiment; whether to resume is the maintainer's decision.

Retain the frozen profile, executable/source and dependency snapshots, native baseline results, input hashes and boundary controls for resumption. The local resume bundle and its verification are located through the machine's ignored environment notes; detailed experimental material remains outside the algorithm reference and repository.

## VS-13. Variable-star recovery and false-candidate investigation

**Investigation plan (2026-11-13; proposed 2026-11-12).** Compare JTransient's measured stars and variable-star candidates with external catalogue evidence to understand known-variable recovery and false-candidate mechanisms. Begin with a per-star baseline audit, then propose experiments from the observed failures. Experiments are pending; no production algorithm or default change is selected.

### Input datasets

- **Primary benchmark:** the wide-field golden reference (saved 2026.11-02 report: 70 variable candidates — 51 high confidence, 19 possible).
- **Initial comparison sessions:** two galaxy-field variable-star sessions named in the inventory (the second has 18 candidates in its saved report). Start from saved reports and configurations in the local `REFERENCE-DATASETS.md`; rerun when additional measurements are needed.
- **Crowded-field follow-up:** a globular-cluster session, using an appropriate cluster-variable catalogue alongside VSX (VSX generally excludes globular-cluster variables).

### Investigation scope

1. **Known-variable recovery:**
   - Inventory every catalogue variable in the usable field (including those absent from the measured-star list), cross-matched against extracted sources, measured/scored stars and reported candidates (`HIGH_CONFIDENCE`, `POSSIBLE`, `REJECTED`) with match separation and ambiguity. Ordinary Gaia matches supply identity and context; variability requires an explicit variability record.
   - Assess detectability during the session from brightness, empirical noise/SNR, usable frames, duration, cadence, filter, catalogue amplitude, type and period/epoch (keep insufficient evidence explicit rather than counting unrecovered entries as misses).
   - Trace misses by stage: extraction/star selection (`photometryMinSnr`, saturation, edges/neighbours), Check B qualification / linear-range exclusion, contamination/spatial exclusion, or candidate gate failure (`APERTURE`, `PERSISTENCE`, `AMPLITUDE_FLOOR`, `LINEARITY`).
2. **Suspicious-candidate analysis:**
   - Review matched and unmatched candidates accounting for catalogue coverage, passbands, uncertainties and blends; distinguish supported variability, demonstrated artifacts and unresolved cases.
   - Compare candidate light curves with seeing, registration shifts, sky background, transparency and neighbours; inspect aperture dependence and whether a few frames dominate.
   - Trace artifact mechanisms: noise aligning across apertures, seeing/profile changes in undersampled frames, border/registration-drift/padding artifacts, cosmic rays or cosmetic flaws, and blended neighbours or unmasked companions.
   - Propose one evidence-based experiment at a time against the frozen baseline, reserving a separate dataset from tuning to check generalisation.

### Deliverables and verification

- Keep input data and saved reports intact; place harnesses, rerun outputs and detailed evidence in a scratch folder outside the repositories with isolated settings.
- First deliver a per-star audit summarising recovery against the justified detectable subset, failures by pipeline stage, confirmed artifact mechanisms and uncertain eligibility separately.
- Review proposals with the maintainer before changing algorithms or thresholds; follow ordinary cross-repository tests and real-data checks. Catalogue limitations: [VSX submission guidance](https://vsx.aavso.org/index.php?view=about.notice) · [VSX FAQ](https://vsx.aavso.org/vsx/index.php?view=about.faq).

## RV-1. Findings from the pull request 1 review

**Open; no fix is agreed (consolidated 2026-12-08).** From the cloud code review of [pull request 1](https://github.com/ppissias/JTransient/pull/1) (2026-11-07), `RV-1.3` and `RV-1.6` are fixed, and the three pure code-quality/bug/performance nits have been moved into [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md) (`RV-1.4` and `RV-1.5` under [JT-13](DESIGN-IMPROVEMENTS.md#jt-13-small-correctness-telemetry-and-doc-fixes); `RV-1.7` under [JT-08](DESIGN-IMPROVEMENTS.md#jt-08-performance-cpugpu-efficiency-and-faint-path-overhead)). Two detection-behavior items remain here:

### RV-1.1 Hot pixels can pass the follows-sky test

**Normal severity (seen in 4 of 102 archive sessions).** [`CameraFixedRejector.followsSky`](src/main/java/io/github/ppissias/jtransient/core/CameraFixedRejector.java#L219-L252) leaves a group to linking when its straight-line fit in registered frames has an rms below 1 px and below half the rms of its fit in camera coordinates. For a pure translation, [`FrameRegistration.fit`](src/main/java/io/github/ppissias/jtransient/core/FrameRegistration.java#L93-L131) fits the whole-pixel fill edges measured by `FrameCoverage`, adding about 0.3 px rms of rounding to each drifting axis of the camera positions. On steadily drifting frames without dither (≥ 4 frames, ≥ 4 px spread), a hot pixel's registered positions follow the smooth sub-pixel drift with ~0.07–0.12 px rms vs 0.35–0.42 px camera rms (ratio 0.18–0.35 < 0.5), so it passes as sky-following and links into a false track.

- **Real sessions (2026-11-08):** 7 moving tracks across 4 of 102 archive sessions (the only track reported in 3 of the 4).
- **Test gap:** `CameraFixedRejectorTest.aMoverRidingASteadyDriftCannotBeToldFromAHotPixel` constructs exact fractional shifts with `FrameRegistration.of`, never exercising rounded `FrameCoverage` fits.
- **Next step:** reproduce with `FrameCoverage`-fitted registrations; any fix must preserve the slow movers `followsSky` protects and pass the [algorithm-change comparison](DEVELOPER.md#real-data-checks). (Related hot-pixel item on maximum stacks: [SM-F9](#sm-f9-slow-mover-candidates-made-by-hot-pixels).)

### RV-1.2 Faint trails can be reported twice

**Nit (default configuration).** In [`TrackLinker`](src/main/java/io/github/ppissias/jtransient/core/TrackLinker.java#L326-L347), `FaintStreakFragmentGrouper.assemble` absorbs same-frame point detections only into normal-pass streak tracks before faint-search tracks are added; `FaintStreakLinking.add` later joins only rescued anomalies to the new tracks. Unrescued normal-pass pieces along a faint trail therefore remain in `unclassifiedTransients`, so the trail appears both as a streak track and as unclassified transients. ([ALGORITHM.md](ALGORITHM.md#135-faint-streak-search) says the faint-streak search changes nothing of the normal pass; decide whether absorbing those pieces is wanted, with evidence on trail recovery and false absorption.)

## Declined

These decisions are binding. Do not propose them again without new evidence.

| ID | Decision |
|---|---|
| IN-3 | Tracking returns no categories when fewer than three frame lists remain; slow movers and photometry are separate stages. Do not reinterpret this as an instruction to recover one- or two-frame tracks. |
| ST-4 | Keep the existing streak-chain linking without a new global common-line or distance gate. |
| PT-1 | Keep the geometric rhythm check's distance-based rule; it makes no capture-time assumption. |
| PT-3 | Keep timed tracks that can bend; no final straightness requirement. |
| SM-1 | No drift-path veto on maximum-stack slow-mover candidates. Camera-fixed point filtering does not implement this proposal. |
| PH-1 | Slow-mover footprints continue to flag nearby photometry stars across frames. |
| EX-3 | The extraction FWHM keeps its second-moment convention (about √2 above a round Gaussian FWHM); documented. Photometry and SpacePixels' Night & Equipment measure size separately. |
| XC-1 | Integrated significance assumes uncorrelated pixels, and photometry errors omit source photon noise; documented. Do not insert a numerical correlation correction without blank-aperture evidence. |
| VS-12 4C | Do not add weighted Check-D slope tracking without new evidence: the study changed no readiness verdict, and the existing per-frame slope rule already uses its error. |
| VS-12 4G | Do not add per-candidate ensemble refits without a demonstrated self-leverage problem: in the 151 held-out tests the in-fit amplitudes were at least 99.7 % of the held-out ones, with substantial extra cost for refitting. |
