# Feature requests and algorithm proposals

Proposed changes to what JTransient detects, measures or tunes. Code organisation belongs in [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md), current behavior in [ALGORITHM.md](ALGORITHM.md), and application features in SpacePixels' [feature requests](../SpacePixels/FEATURE-REQUESTS.md).

These are proposals, not implementation authorisations. Retain current algorithms and defaults until evidence supports a change and the maintainer agrees. Change one algorithm at a time and check recovery, false candidates, cost and unaffected results as described in [DEVELOPER.md](DEVELOPER.md#real-data-checks). Remove completed or closed requests; git history and the [existing research archive](docs/research/slow-movers/README.md) preserve their reviews. The declined decisions below remain binding.

## Open proposals

| ID | Status | Remaining scope and trigger |
|---|---|---|
| [QC-1](#qc-1-star-count-rejection-envelope) | Agreed in principle (2026-12-04); prototype measured, details open | Replace the spread-based star-count limit with a share of the session's median count (60 % measured). |
| [QC-2](#qc-2-no-rejection-on-the-background-level-alone) | Agreed in principle (2026-12-04); details open | Stop rejecting frames for their background level alone; depth losses are left to QC-1 and uneven light to QC-3. |
| [QC-3](#qc-3-frames-that-produce-many-single-frame-detections) | Proposed (2026-12-04) | After detection, find frames that produce far more single-frame detections than the rest of the session, and set those detections aside or run again without the frame. |
| [PT-5](#pt-5-registration-quality-and-shared-jitter-tolerances) | Proposed assessment; registration now measured (2026-11-20) | Use the registration check's measurements to decide whether shared jitter tolerances need to change. |
| [PT-10](#pt-10-minimum-fill-for-timed-point-tracks) | Proposed | Require timed point tracks to cover a minimum share of the frames they span; measure faint real movers first. |
| [SM-F8](#sm-f8-frame-check-for-runs-of-leaky-frames) | Proposed; later addition | Leave out runs of frames whose star tails leak past the faint-mover mask, which the few-frame check cannot stop when they cover a third of the frames or more. Needs a second affected session. |
| [SM-F9](#sm-f9-slow-mover-candidates-made-by-hot-pixels) | Proposed | Reject maximum-stack candidates that stay at one camera position: hot pixels that the drift draws into short dashes. |
| [SM-F11](#sm-f11-faster-faint-movers-trails-and-memory) | Opt-in pilot implemented; calibration and device streaming open | Search faster faint movers with a shared coarse residual cube and exposure-specific native refinement. |
| [SM-F12](#sm-f12-score-threshold-for-the-number-of-motions-searched) | Proposed (2026-11-27); first evidence explained by an edge-noise fault, fixed in 1.1.2 | Scale `faintMoverMinScore` with the number of motions only if wide searches still give near-threshold chance candidates; look first at star light past the mask. |
| [SM-F13](#sm-f13-fit-a-reference-to-each-exposure-for-faint-movers) | Proposed experiment | Fit a static-sky reference to each exposure and measure whether it improves faint-mover recovery near stars at the same false-candidate rate. |
| [ST-8](#st-8-line-shaped-filter-for-faint-streaks) | Proposed experiment | Search for faint single-exposure streaks with a line-shaped filter before applying a detection threshold. |
| [XC-3](#xc-3-local-background-and-noise-for-frame-extraction) | Open; parked at maintainer request; new evidence (2026-11-08) | Resume with local sky correction alone, keeping baseline noise and thresholds fixed; preserve associations, photometry and boundary calibration. |
| [VS-13](#vs-13-variable-star-recovery-and-false-candidate-investigation) | Investigation plan recorded; experiments pending | Audit known-variable recovery and suspicious candidates on saved reference runs before proposing individual photometry changes. |
| [RV-1](#rv-1-findings-from-the-pull-request-1-review) | Open; no fix agreed | Six code-review findings, led by hot pixels that can pass the follows-sky test on steadily drifting frames. Decide each item separately. |

**Mover consolidation decision (2026-11-05).** The digital-tracking delivery (SM-F2 and SpacePixels F25) is complete. Close the current SM-F1/SM-F3 temporal, morphology, position and gate investigations and the bounded SM-F6 validation/review campaign. Retire SM-F4 residual weighting and SM-F5 acceleration as separate open proposals; both remain unimplemented, with no validated replacement selected. Retain the present scientific filters and defaults; this closure does not claim universal completeness, calibrated confidence or the absence of difficult sources. The existing archive and [code history](docs/research/slow-movers/CODE-HISTORY.md) remain available separately.

## QC-1. Star-count rejection envelope

**Agreed in principle (2026-12-04); prototype measured, details open.** The star-count rule rejects a frame below the session median minus `starCountSigmaDeviation` (2) robust sigmas, with the limit never closer to the median than 5 %. A limit taken from the spread fails both ways:

- In steady sessions the spread is small, so frames with 80–90 % of the median stars are rejected: about 0.1–0.2 mag of depth. m13-variable-stars loses 10 of 40 frames this way, m101-reg 5, Klangwolke-2 3.
- In sessions with changing seeing the spread is large, so the limit falls far below the median. In the 84-frame A1j session it is 395 stars against a median of about 2,600, and a frame with 28 % of the median stars and four times the usual noise (a passing cloud) is kept.

**Proposal.** Reject a frame with fewer stars than a fixed share of the session's median star count. The count is of stars above each frame's own noise, so it measures depth. This replaces `starCountSigmaDeviation` and the 5 % tolerance.

**Prototype and regression (2026-12-04).** The prototype used 60 % of the median, together with [QC-2](#qc-2-no-rejection-on-the-background-level-alone). FWHM and eccentricity rules were unchanged. It ran on the 23 Tier 1 and Tier 2 sessions plus m13-variable-stars, UG 6524, Andromeda-variables-check and orion-bad-quality-gradient-false-noise-detections, against the current build, with each reference run's saved `detection_config.json` (no Auto-Tune, data-only reports):

| Session | Frames back | Effect |
|---|---|---|
| B1m | 12 (twilight frames 102 and 105–115) | All 9 moving targets kept, 8 with more points (T8 23→35, T1 98→107, T4 75→84). The same 5 variable candidates, with more points. 21 of 24 faint movers kept; the 3 lost scored 8.1–9.1. 12 new faint movers at 8.1–9.4, and one at 22.9 that matches no known body to *V* 25 and needs review. Single-frame anomalies 1,261 → 1,375, in line with 12 % more frames. Time 519 → 661 s. |
| Klangwolke-2 | 3 | The 3 moving targets gain a point each. All faint movers kept, 1 new at 8.4. Camera-fixed 75 → 92. Variable candidates 24 → 26 (2 lost, 4 new). |
| Tier 1 | Apophis 1, m31-b-reg 2, m5-reg 3 | Nothing lost. One new 2-frame streak track in Apophis. m5-reg anomalies 155 → 162. |
| m13-variable-stars | 8 | Variable candidates 2 → 3 (1 lost, 2 new). |
| UG 6524 | 6 | The variable candidate gains 5 points. The longer session slows the faint-mover search: 33 → 122 s. |
| Andromeda-variables-check | 1 (normal star count and FWHM) | Both high-confidence variables kept; 3 of 4 possible variables lost. |
| Africano, Andromeda-moving-object, Helix-asteroid(-before), Iwamoto-huge, dc-large, dc-light-2, klangwolke-1, m101-reg, m81-reg | 1–5 each | Tracks kept or longer (Africano 12 → 14 points). m101-reg gains one faint mover at 8.6. |
| orion-bad-quality-gradient-false-noise-detections | 6 | Frames 62 and 63 return with 24 and 96 false single-frame detections. Star count cannot see this; see [QC-3](#qc-3-frames-that-produce-many-single-frame-detections). |

Eagle-noisy, eagle-possible-fm-2, Lagoon, helix-reg, ic-5070-reg, klangwolke-1-7-same-night, Integral-spacecraft-challenge and iTelescope-slow-mover-hot-pixels were unchanged.

**Open points:**
- **The share.** 60 % brought back the frames above; 70 % would also reject B1m 82 and 101 and some DECam frames at 61–70 %. Choose from the recovery and false-detection numbers, not from the frame count.
- **Blurred frames.** These lose stars as well as sharpness. The FWHM rule runs separately; check whether the two together reject a frame twice for one cause, or let a frame at the edge of both through.
- **Settings.** The setting becomes a percentage. Saved profiles with `starCountSigmaDeviation` need a migration or must ignore the key, and SpacePixels' settings panel and the report's rejection explanation follow (SpacePixels [F47](../SpacePixels/FEATURE-REQUESTS.md#f47-frame-quality-settings-and-explanations-follow-qc-1-to-qc-3)).
- **Tests.** Unit tests for steady, cloudy and sparse sessions.

Current behavior: [session rejection](ALGORITHM.md#5-session-level-frame-rejection), [SessionEvaluator](src/main/java/io/github/ppissias/jtransient/quality/SessionEvaluator.java).

## QC-2. No rejection on the background level alone

**Agreed in principle (2026-12-04); details open.** A frame is rejected when its median background differs from the session's median by more than `backgroundSigmaDeviation` (3) robust sigmas, floored at `minBackgroundDeviationADU` (10) and the median frame noise. Detection measures every frame against its own sky level, so an even, brighter sky does no harm by itself. It matters only when it costs depth, which the star count measures ([QC-1](#qc-1-star-count-rejection-envelope)), or when the light is uneven, which the level does not measure.

**Evidence.** Over 59 sessions (3,695 frames, default settings), 41 of the 110 frames this rule rejected had at least as many stars as the lowest quarter of the kept frames. On a slow sky change the cut falls at an arbitrary point:

- B1m: frames 102 and 105–111 are rejected with about 75 % of the median stars, like kept frames 93–104. Frame 102 (sky 860 ADU) is rejected while frame 104 (853) is kept.
- A1j: frames 58 and 59 have the sharpest stars of the night (FWHM 4.7 px) and among the most stars, and are rejected after a sky step at frame 54. Frame 61 (1,507) is kept and frame 55 (1,513) rejected.
- UG 6524: six frames at +17 to +25 noise units have normal star counts and the sharpest stars of the night.
- NepMoons (DECam): the rule rejects 27 frames of 2025-10-14 S29 and 14 of 2025-08-29.

**Proposal.** Remove the background-level rejection and its two settings. The regression in QC-1 ran without it.

**Open points:**
- Whether uneven light (gradients, light leaks, headlights) needs its own frame test. The regression's only damage came from such frames, and their background level did not single them out. [QC-3](#qc-3-frames-that-produce-many-single-frame-detections) finds them by their effect instead.
- What the report and the quality step still show about the background, for example the level per frame as information.

## QC-3. Frames that produce many single-frame detections

**Proposed (2026-12-04).** Some frames are bad in a way that neither star count, FWHM, eccentricity nor background level shows: uneven light, gradients or patches. Their effect is plain after detection. They produce far more single-frame detections (anomalies and single-frame streaks) than the other frames.

**Evidence (2026-12-04, the QC-1 prototype runs).**
- In orion-bad-quality-gradient-false-noise-detections, frames 1, 62, 63 and 64 produce 145, 24, 96 and 98 single-frame detections. The other 76 kept frames produce 0–2 each.
- Frames 62 and 63 have 85 % of the median stars, and frames 1 and 64 about 80 %, so no star-count share separates them from good frames in other sessions.
- A frame stands out when its count exceeds max(10, 5 × the session median, median + 10 robust sigmas). That test picks exactly those four frames in orion and none in the other ten sessions checked: B1m (median 12 per frame, 111 frames including the returned twilight frames), Klangwolke-2, m5-reg, m13-variable-stars, UG 6524, Andromeda-variables-check, Apophis, Integral, iTelescope and m31-b-reg.

**Options to decide:**
1. **Set the frame's single-frame detections aside.** Keep the frame for tracks and the master stack, and list them as coming from a flagged frame in the report. This is cheap, but the frame still feeds the master stack and the faint-mover search.
2. **Run again without the frame.** Reject the frame as quality control would, and repeat detection. This is clean, but it costs a second pass when it triggers.
3. **Both.** Set the detections aside at once, and run again only above a stronger limit.

**Open points:**
- The limit, and whether to count each category separately.
- Whether a flagged frame's points in multi-frame tracks stay.
- How the report names a flagged frame.
- Measure on the gradient sessions (andromeda-wide-gradient-chaos, Andromeda-false-detections-on-galaxy) and on sessions with real crowding of single-frame events (meteors, satellites), which must not be flagged as bad.

**Codex review (2026-12-04).** The Orion result supports a pilot that flags candidate-rich frames for review. Keep their candidates and track memberships visible during the pilot so an observer can judge the excess and still recover a real event in the same frame.

- **Define the count at the engine boundary.** Use every kept frame, including frames with zero findings. Count each final anomaly once and each streak confined to one distinct source frame once, regardless of how many fragments the streak contains. Keep the two counts available separately. The [linker](src/main/java/io/github/ppissias/jtransient/core/TrackLinker.java) claims detections for tracks before rescuing anomalies, and [anomaly rescue](src/main/java/io/github/ppissias/jtransient/core/AnomalyRescuer.java) moves pieces off the anomaly list when they join a streak. Compare the final count against the per-frame candidate load before linking on the gradient sessions. Dense artifacts can also be claimed by false multi-frame tracks. Record which categories were enabled alongside the counts, since disabling anomaly rescue or changing streak settings changes what the statistic sees.
- **Treat the threshold as a check for isolated bursts.** At the stated cutoff, counts of `0, 0, 24, 24` flag no frame because both the median and MAD rise. Counts of `0, 0, 24` do flag the last frame, but rejecting it would leave two, below the [engine's minimum of three](src/main/java/io/github/ppissias/jtransient/engine/JTransientEngine.java). Include both cases in the pilot. Record the source frame number, both counts, and the cutoff so the same warning can be explained in the report and viewers.
- **Make a full rerun a separate decision.** A report flag leaves the suspect exposure in the [master reference](src/main/java/io/github/ppissias/jtransient/core/MasterReferenceAnalyzer.java), faint-mover search and photometry. If exclusion helps on held-out gradients, test one bounded rerun on an explicit retained frame set, with original frame identities and times, and rebuild the reference from that set even when the first pass used a supplied master. Compare false tracks and retained real movers, single-frame events and variable-star measurements as well as the singleton count and total runtime. State whether other quality decisions are carried over or recomputed, since changing the frame set can move the session-relative cuts.

## PT-5. Registration quality and shared jitter tolerances

**Proposed assessment.** The maintainer prefers assessing registration quality before splitting `maxStarJitter` into more settings. No tolerance or migration change is agreed.

**Registration now measured (2026-11-20).** Quality control's [registration check](ALGORITHM.md#5-session-level-frame-rejection) measures residual stellar alignment per frame and in 4 x 4 zones, in star widths, and rejects frames whose stars jump. On eleven reference sessions it measured at most 0.20 FWHM of creep in any zone except a 50 mm wide field (0.38-0.51 FWHM at its edges). What remains of this item is the jitter-tolerance question, now with those measurements to hand.

Measure residual stellar alignment across the field, including translation, rotation, sparse/crowded fields and uncertain matches. Determine whether photometry measurements can supply one shared, authoritative assessment, its cost, and its place relative to extraction and frame rejection. The fill-edge camera transform is not a measure of remaining stellar misalignment.

Separate measured uncertainty from detection-policy minima before changing jitter consumers. Validate useful-mover retention and stationary false tracks on good and poor registrations; coordinate any new settings with SpacePixels. Current behavior: [registration](ALGORITHM.md#1-border-drift-diagnostics), [configuration](CONFIG.md).

## PT-10. Minimum fill for timed point tracks

**Proposed; no rule is agreed.** In a long sequence a timed point track needs only five points, wherever they fall: the required count is the frame count divided by `trackMinFrameRatio`, capped at `absoluteMaxPointsRequired` (5). `TimedPointLinker` has no continuity rule; the rhythm check runs only in the geometric linker and in streak consolidation. Where single-frame detections are dense, unrelated ones line up by chance. Current behavior: [time-based linking](ALGORITHM.md#10-time-based-point-linking).

**Evidence (2026-11-08).** A SpacePixels archive batch at maximum auto-tune gave long DSLR sequences hundreds of moving tracks each. A typical false track has 5-6 points spread over most of the session and appears in 5-8% (median) of the kept frames between its first and last point. These tracks don't follow the frame drift (0-1% within 20% of its velocity), and they sit where detections are dense ([XC-3](#xc-3-local-background-and-noise-for-frame-extraction)). Real tracks fill their span:

| Sequence | Moving tracks | Tracks that appear in at least 30% of their span |
|---|---|---|
| DSLR, M31, 101 frames | 1,661 | 0 |
| DSLR, wide field, 150 frames | 1,366 | 1 |
| DSLR, wide field, defocused, 42 frames | 1,505 | 108 |
| DSLR, M31, 97 frames | 640 | 1 |
| M33 field, 38 frames | 129 | 44 |
| klangwolke-2, known asteroids | 3 | 3 (fill 43-100%, median 83%) |
| Apophis | 1 | 1 (100%) |

**Proposal.** Require a track's points to cover a minimum share of the kept frames it spans, for example 30%, or limit the longest gap between consecutive points. Applied while a track grows rather than only at the end, the rule would also shorten candidate evaluation across long spans (the local third-point search is accelerated by `SpatialGrid`, JT-06).

**Before adopting.** Only four real tracks were checked. A faint real mover that falls below the threshold in many frames, crosses star masks or bright regions, or loses rejected frames could drop under the line. Measure injected faint movers and the reference regression, and compare a fill share with a gap limit. Timed tracks may still bend ([PT-3](#declined)). Reducing the detection density first ([XC-3](#xc-3-local-background-and-noise-for-frame-extraction)) may remove most of these tracks; decide the order from that comparison.

<!-- Stable targets for retired request IDs in historical documents. -->
<a id="sm-f1-temporal-confirmation-of-slow-mover-candidates"></a>
<a id="sm-f3-improvements-to-maximum-stack-slow-mover-detection"></a>
<a id="sm-f4-bright-star-residuals-in-faint-mover-searches"></a>
<a id="sm-f5-faint-mover-runtime-and-memory-scaling"></a>
<a id="sm-f6-faint-mover-validation-and-candidate-review"></a>
<a id="sm-f7-complementary-high-sensitivity-moving-object-searches"></a>
<a id="sm-f7-slow-and-faint-mover-extensions"></a>
<a id="vs-9-selected-stars-and-the-linearity-check-minimum"></a>
<a id="vs-11-photometry-strictness-defaults-and-recovery-review"></a>

## SM-F8. Frame check for runs of leaky frames

**Proposed; a later addition to the delivered few-frame check.** In a 68-frame session, every star in frames 4-11 had a faint one-sided tail in the same direction, roughly 1% of its light or less, and quality control passed those frames (bright-star elongation 1.16-1.31 against a 1.32 limit). Bright stars' tails reached past the faint-mover star mask, and the search reported 200 false candidates. The few-frame check, `enableFaintMoverFrameLimit` (on by default, see [ALGORITHM.md](ALGORITHM.md#faint-mover-search)), removes candidates whose score comes from a few frames. On a crop of that session it left 1 of 174, whose strongest frames were in that run. It cannot stop a residual that a third or more of the frames share.

**Evidence for the check (2026-11-08, real-engine runs on crops).** Injected movers were recovered as before: 25 of 35 in quiet sky and 12 of 12 passing a bright star. klangwolke-2 kept its 10 known candidates with unchanged scores, and other false candidates on the injected crop fell from 102 to 2. A wider mask around bright stars (cores over 100 sigma grown by 1.5 FWHM) was rejected: it lost 3 of the 12 movers passing a bright star. Leaving out each path's strongest 18% of frames was rejected too, because it loses 41% of real movers at score 8 over 65 frames (simulation). Tightening quality control on elongation would also reject 26 of the session's 60 other frames.

**Proposal: a frame check.** Measure the light just past the mask of about 150 moderately bright, unsaturated stars (over 100 sigma in the stack; the brightest stars' masks hide the lobes) in 12 directions, in frame noises. Flag runs of 3 or more consecutive frames at 0.5-0.75 or more, each pointing within 45 degrees of the one before, and leave them out of the faint-mover search. Across 25 datasets this flagged exactly frames 4-11 of that session, 6 of 211 frames in one wide-field DSLR sequence (whether they cause candidates is unknown), and nothing else. It was designed on the only known bad session, so it needs another affected session before adoption. It would cover the long bad stretches that the few-frame check cannot.

## SM-F9. Slow-mover candidates made by hot pixels

**Proposed (2026-11-08).** In a batch of 102 archive sessions, two uncalibrated sessions gave 36 and 23 slow-mover candidates, where most sessions gave none: a 44-frame session on a 0.4 MP sensor and a 6-frame session on a 1.9 MP sensor. Their maximum-stack cut-outs are full of short parallel dashes with the length and direction of the session's drift (5 x 1 px and 7 x 2 px). They are hot pixels that registration moves along with the dither and the drift.

The camera-fixed rejection does not see them. It works on frame detections, and a single hot pixel is below `minDetectionPixels`, so it never becomes one; only the maximum stack joins its positions into an object large enough for `masterSlowMoverMinPixels`. The slow-mover stage has no camera check of its own: [`SlowMoverFrameEvidence`](src/main/java/io/github/ppissias/jtransient/core/SlowMoverFrameEvidence.java) only leaves out frames whose footprint is registration fill.

**Proposal.** Before a maximum-stack candidate is accepted, follow its brightest pixel back to camera coordinates in each frame (its position minus the frame's offset). Reject it when one camera position, within a pixel, is above the noise in most of the frames, as a hot pixel is; a real slow mover moves in camera coordinates as well. A cheaper shape test, a dash as long as the drift and pointing along it, would also reject a real mover that happens to move with the drift. Validate on the slow movers that the reference datasets keep, and count what remains on the two sessions.

## SM-F11. Faster faint movers: trails and memory

**Proposed (2026-11-15); the design is open.** The faint-mover search scores point-like movers, and on long sessions it cannot reach fast motions. On the 2022-08-24 B1m DECam session (115 kept frames over 283 minutes, 120 s exposures, 0.262″/px, star size 4.14 px), a run at 1″/min (3.81 px/min) completed in 31 minutes with 47,652 coarse motions and 29 candidates; at 2″/min the run skipped the search for needing 190,604 motions, over `MAX_MOTIONS` (100,000). The limit for that session is about 1.45″/min. The six predicted asteroids to V 25 in that field all move slower than 1″/min; motions above about 1.4″/min are mostly near-Earth objects.

**Two obstacles grow with speed.**

- *Trailing.* A mover trails v × exposure in each frame. On B1m that is 1 star width at 0.55″/min, 1.8 at 1″/min, 3.7 at 2″/min and 6 at 3.3″/min. Estimated for a Gaussian star (not yet measured), a point score keeps about 68% of the signal at 2 star widths, 41% at 3.7 and 25% at 6; a matched line keeps about 75%, 64% and 50%. Beyond about 6 star widths the per-frame streak detection (elongation from about 3.3 star widths) and the faint streak search are the tools.
- *Memory.* Each 512 px tile holds every frame's prepared residual for the tile plus a margin as wide as the fastest motion travels over half the session, and one tile may use a quarter of the heap. On B1m: 1.1 GiB per tile at 1″/min, 1.7 at 1.4″/min, 3.0 at 2″/min and 6.6 at 3.3″/min, which would need 4.4, 6.9, 11.9 and 26.5 GiB of heap. With an 11 GB heap the memory check stops the search near 2″/min even without the motion cap. The coarse shift tables, `[motions][frames]` ints twice over, add about 175 MB at 190,000 motions.

**Agreed so far.** Trails longer than 6 star widths are not searched (maintainer, 2026-11-15). SpacePixels' settings already show the fastest motion's trail per frame, warn above 2 star widths, and warn before a run that would exceed `MAX_MOTIONS` (or `MAX_MOTIONS_GPU` when an OpenCL device is active), with the highest speed that fits; once a trailed backend exists, the settings should say where trail-aware scoring starts and the fastest motion the dataset allows.

**B1m pilot (2026-11-29).** Score each velocity's shifted stack with a line along the trial motion before choosing the best motion. In four short windows, residual-stage injections at 2–6 star widths recovered 21 of 288 with point scoring and 50 with line scoring at the same per-region shuffled-control budget. The line score on the 2×2 binned planes recovered 49. The gains came from two regions, and the brighter injection runs produced more unmatched line peaks. At six star widths, streaming the full 98-frame session in batches of 12 gave identical coarse sums and coverage counts in the sampled positions and directions. The GPU frame buffer fell from 821 MB to 101 MB.

The opt-in engine branch now uses a shared binned cube and native refinement with exposure-specific templates. In a cropped B1m FITS injection run through the full pipeline, with both scores using the same motion grid, the trail branch recovered 13 of 24 injections and the point branch recovered nine at an eight-candidate uninjected-control budget. Native refinement dominated the added work. Calibrate across more unmodified sessions and measure refinement costs before considering a default change.

The coarse cube stays resident across up to four device buffers. Streaming exposures is a candidate when the cube exceeds the resident memory budget. Reusing each upload across eight B1m patches beat the Java coarse step in the sampled comparison. Repeated uploads can lose to parallel Java. Size the active spatial and motion work from the device budget, and combine the sums and support before taking a maximum or thresholding. Measure full-session runtime before selecting a streaming fallback automatically.

**Update (2026-11-18): OpenCL baseline, B1m benchmark, and memory/ceiling analysis.**

- *What OpenCL already changed:* `OpenClCoarseSearch` (`MAX_MOTIONS_GPU = 400_000`, transposed `short` shift tables, `POINT_TRAIL_FWHM = 2.0`, `MAX_TRAIL_FWHM = 6.0`) removes the 100,000 motion-count wall up to 400,000 motions and shifts execution time off CPU coarse stacking. On the masked `2022-08-24 B1m` DECam session (115 frames, 98 kept over 255.5 min, 57,660 coarse motions at `~1.1″/min`), an apples-to-apples comparison on an 11 GB heap matched every finding and CSV (`30` faint movers, `0` differences): `--gpu=cpu` took `2,183.4 s` (`36m 23s`) in the faint-mover stage (`2,418.5 s` total wall), while `--gpu=auto` on an NVIDIA GeForce RTX 5060 Laptop GPU took **`154.5 s` (`2m 35s`)** (`393.7 s` total wall) — **14.1× faster in the faint-mover stage** (`80.2×` faster summed coarse stacking).
- *Why splitting speed bands (`2–4`, `4–6 FWHM`) alone does not solve memory:* Splitting motions into point (`<= 2 FWHM`) and trailed (`2–6 FWHM`) passes cleanly separates kernels and keeps per-pass motion counts smaller, **but it does not reduce tile heap**, because the fastest pass (`4–6 FWHM`) still pads every `512 × 512` tile with `margin = v_max × halfSpan` across all frames (`~6.6 GiB` per tile on B1m at `6 FWHM`) and repeats tile preparation across passes. Smaller spatial tiles (`256 × 256`) also barely shrink a tile once `margin` dwarfs the tile (`~1,590 px`).
- *Updated ceiling choice:* Keep `POINT_TRAIL_FWHM = 2.0` as the handoff (modeled line-filter gain is <=12% below 2 FWHM) and **`MAX_TRAIL_FWHM = 6.0`** as the default maximum (~50% modeled Gaussian SNR retained vs ~25% for point stacking, cleanly meeting `SourceExtractor` / `FaintStreakSearch` morphology overlap from ~3.3–6+ FWHM). Pushing up to `8 FWHM` (`~43%` SNR) is only a specialized outer stretch on short/medium sessions; beyond that, signal dilution, false line-noise alignments, frame-edge crossings, and margin growth erode net sensitivity.
- *Implementation options considered before the pilot (deferred M9 / Phase S):*
  1. **Per-frame tight margins (exact, ~2.4×–3× RAM saving):** Allocate each frame $k$'s padded margin from $v_{\max} \cdot |t_k - t_{\text{ref}}|$ rather than `maxAbs` for all frames, keeping middle frames compact (`~6.6 GiB → ~2.3–2.7 GiB` on B1m at `6 FWHM`, fitting in an 11 GB heap) with zero change to scientific results.
  2. **Shared `coarseBin` full-image residual cube (breaks the halo duplication wall at high speeds):** When `margin > 512`, `512`-pixel tiles duplicate the same outer pixels ~25× across 32 tiles; storing one shared `coarseBin = 2` normalized residual array for the entire `2046 × 4094` sensor across all 98 frames takes only `~821 MB` (`float`) or `~410 MB` (`short`) at **any** speed and can be uploaded to OpenCL VRAM once per run, retaining per-tile noise scalars and extracting small full-resolution patches only around coarse peaks during `refine()`.
  3. **`TrailedStackBackend` kernel & calibration:** Anisotropic coarse motion steps (finer perpendicular to velocity, coarser along it), `~0.5–1.0 FWHM` sampling along already-PSF-smoothed planes, per-length/angle tile noise calibration, and trailed half-session/few-frame/stationary/camera checks, validated on synthetic `1.5–8 FWHM` injections before default activation.
  4. **Time-windowed split fallback:** Split into overlapping sub-sessions only when even tight margins or a shared coarse cube exceed memory on extreme frame counts.

**Candidate approaches, to evaluate.**

- *Trail-aware scoring.* For trails over about 1 star width, score the shifted stack with a line of the trail's length and direction (the residuals are already PSF-filtered), normalised by the measured noise of such line sums; use coarser motion steps along the motion than across it. A rough count for B1m gives about 67,000 motions at 2″/min instead of 213,000. The halfway checks, frame limit, stationary and camera checks would use the same line.
- *Memory heuristics:* fewer frames (every second frame halves memory and work for about 0.38 mag of depth); a 3 x 3 binned coarse pass with full-resolution refinement prepared only around peaks (about 9 times less memory for the coarse pass; binned stars are about 1.4 px wide on B1m); margins that grow with each frame's time from the middle of the session (about 2.4 times less memory at 2″/min on B1m); every frame's residual prepared once for the whole image in 16 bits and shared by all tiles (1.8 GiB for B1m at any speed; changes results slightly through rounding and regional noise); and shifts computed per motion instead of stored tables.
- *Shorter time windows* searched separately and linked: motions and margins fall with the square of the window, at about 0.75 mag of depth for four windows.
- *Directions restricted* along the ecliptic, which would miss most near-Earth objects.

**Validation.** Inject synthetic movers at 0.5-3.5″/min and several magnitudes into the B1m frames and measure recovery and score against speed for the current search and each candidate, before choosing; then the 18-dataset regression, where slow-mover results must stay unchanged.

## SM-F12. Score threshold for the number of motions searched

**Proposed (2026-11-27); needs investigation, no rule agreed.** `faintMoverMinScore` (8.0) is the same however many motions the search tries, while the chance that noise alone reaches it somewhere grows with the number of motions and positions. On Africano (12 searched frames of 30 s over 155 minutes, 1.81 px stars by the detection's width), the GPU search at 6.67 px/min tried 318,060 motions in 59 s and kept 66 candidates, against none at 1.0 px/min. Their scores were 8.01-8.99 (median 8.27), and 31 of them lie in one band (y 1,500-1,700, x below 500). On the same day B1m went from 3 to 33 candidates at 4.14 px/min, about 20 of them moving alike at 22-32″/h with scores up to 47 and no catalogue match, which look like real faint main-belt asteroids, so a wider search is worth keeping.

**Update (2026-11-27, later).** The Africano band was not chance peaks among many motions: the candidates lay in tiles at the image edge, whose noise was measured on stacks that ran off the image and read low (the same on m81-reg and m101-reg). JTransient 1.1.2 scales those noise samples; with that, Africano searched to 8.37 px/min over 359,920 motions gives no candidate, while B1m keeps 19 candidates moving alike. There is no remaining evidence that the threshold must grow with the number of motions; keep this open for wide searches on more sessions.

**Investigate first.** The maintainer's experience is that the biggest source of false slow movers is light from nearby stars that the mask does not cover fully ([SM-F8](#sm-f8-frame-check-for-runs-of-leaky-frames) is one such case). Check whether Africano's band follows stars or star tails, a gradient, or nothing, and how many such candidates injected-noise frames give at the same motion count. Then choose between a threshold that rises with the number of trials (for example the score at which the expected number of chance peaks stays constant), a stronger star mask, or both. Validate on B1m's coherent candidates, Klangwolke-2's catalogue matches and injected movers.

## SM-F13. Fit a reference to each exposure for faint movers

**Proposed experiment (2026-11-28).** Fit the static sky in each exposure as a non-negative weighted blend of a few median reference stacks from other time blocks. Estimate the weights from unsaturated stars and choose reference blocks with enough time separation to limit self-subtraction of movers. Keep the current star mask, searched frames and motion grid fixed for the first comparison. The previous local 5 × 5 star-shape correction suppressed several false paths but also weakened the known asteroid (11579) Tsujitsuka. [Heinze et al., §4.2.4](https://arxiv.org/pdf/1508.01599#page=26) · [Earlier JTransient trials](docs/research/slow-movers/12-faint-mover-star-mask/README.md#other-approaches-tested)

Compare blind searches on Andromeda and Austral Kiwi for reviewed false paths and on Klangwolke-2 for known asteroid recovery. Inject movers into the input exposures across brightnesses and speeds, both near stars and in quiet sky. Compare false-candidate counts at matched recovery and recovery at matched false-candidate counts. Measure runtime and how much signal the slowest injections lose during subtraction. [Paired baseline runs](docs/research/slow-movers/12-faint-mover-star-mask/README.md#matched-full-session-results)

## ST-8. Line-shaped filter for faint streaks

**Proposed experiment (2026-11-28).** Search individual exposures with line templates broadened to the measured star width, using a small set of lengths and angles. Threshold the resulting line scores so that weak pixels along a trail can contribute before a connected footprint would form. Compare with the current Gaussian-smoothed extraction on the same exposures and use the existing streak linking in both runs. [Current faint-streak search](ALGORITHM.md#135-faint-streak-search) · [Nir et al.](https://arxiv.org/abs/1806.04204)

Measure recovery of real and injected trails by length and brightness, and review diffraction spikes and other false streaks at matched recovery. Count duplicate detections across templates and measure runtime. [SM-F11](#sm-f11-faster-faint-movers-trails-and-memory) covers trailed movers in the separate shift-and-stack search.

## XC-3. Local background and noise for frame extraction

**Open, parked at the maintainer's request; retain the current per-frame model.** A continuous local sky/noise prototype improved fixed-flux recovery, but also lost some controlled recoveries, changed source associations and photometry classifications/readiness, and added many unverified findings. No production algorithm, gate or default change is selected. The master reference's existing local-sky pass remains unchanged.

**Next experiment if resumed.** Change only the continuous local sky estimate, retaining the baseline's exact per-frame global noise estimates and configured seed and grow multipliers. Compare reviewed false timed tracks and known-mover recovery in galaxy and gradient fields, with flat sky as a control. Use consistent local background subtraction for measurements on the original pixels. Check how footprints, centroids, fluxes, elongation and source associations change. Evaluate another noise estimator separately, after this comparison. Frame extraction needs its own local sky estimate, before the photometry stage.

Keep path coverage and score calibration separate: continuous background interpolation avoids hard cell boundaries, and digital tracking already reads motion-sized halos, while per-tile noise estimates can still change scores near a reference-tile boundary. Successor validation needs crossing and near-threshold controls, retained source support/associations, star-by-star photometry, false-candidate review and runtime across gradients, extended emission and flat sky. Preserve the master reference's coverage. Current implementation: [extraction](ALGORITHM.md#3-single-frame-extraction-internals), [master stars](ALGORITHM.md#7-master-star-extraction), [faint search](ALGORITHM.md#faint-mover-search), [SourceExtractor](src/main/java/io/github/ppissias/jtransient/core/SourceExtractor.java).

**New evidence (2026-11-08).** A SpacePixels archive batch at maximum auto-tune gave long DSLR sequences hundreds of false moving tracks each ([PT-10](#pt-10-minimum-fill-for-timed-point-tracks)). Per-frame extraction thresholds the raw frame at one frame-wide median plus k sigma, so where the sky or an extended object is brighter than that median the threshold sits closer to the noise. Measured in 128-px blocks, in units of each block's own pixel noise:
- In a 101-frame M31 sequence, the 3.7% of blocks below 6 (the galaxy) hold 88% of the track points.
- In a 150-frame wide-field sequence with a gradient, the 23% of blocks below 6 hold 94%.
- Flat sky sits at 7-8, because the frame-wide sigma is about twice the pixel noise. The values differ between cameras; the comparison holds within a sequence.

In these sequences the auto-tuner also raised `maxMaskOverlapFraction` (0.65-0.85, against 0.5 in quiet sequences), and 12-21% of their track points lie on the saved star mask. Revisit that choice after a local-sky change. This evidence supports resuming with the planned local-sky experiment; whether to resume is the maintainer's decision.

Retain the frozen profile, executable/source and dependency snapshots, native baseline results, input hashes and boundary controls for resumption. The local resume bundle and its verification are located through the machine's ignored environment notes; detailed experimental material remains outside the algorithm reference and repository.

## VS-13. Variable-star recovery and false-candidate investigation

**Investigation plan (2026-11-13; proposed 2026-11-12).** Compare JTransient's measured stars and variable-star candidates with external catalogue evidence to understand known-variable recovery and false-candidate mechanisms. Begin with a per-star baseline audit, then propose experiments from the observed failures. Experiments are pending; no production algorithm or default change is selected.

### Input datasets

- **Primary benchmark:** `klangwolke-2` (using `_16bit_converted`), the golden reference. The saved 2026.11-02 report `detections_20261109_202345` has 70 variable candidates (51 high confidence, 19 possible). Catalogue confirmation of those candidates is this investigation.
- **Initial comparison sessions:** `Andromeda-variables-check` and `M81-kumar-L-dataset-registered`. The latter has 18 candidates in `detections_20261111_174343`. Start from the saved reports and configurations named in the local `REFERENCE-DATASETS.md`; rerun when additional measurements are needed.
- **Crowded-field follow-up:** `m13-variable-stars`, using an appropriate cluster-variable catalogue alongside VSX. VSX generally excludes globular-cluster variables, so its coverage alone cannot establish recovery or false-candidate rates there.

### Investigation scope

1. **Known-variable recovery:**
   - Inventory every catalogue variable in the usable field, including those absent from the measured-star list. Cross-match against extracted sources, measured/scored stars and reported candidates (`HIGH_CONFIDENCE`, `POSSIBLE`, `REJECTED`), retaining match separation and ambiguity. Ordinary Gaia DR3 matches supply identity and context; variability requires an explicit variability record.
   - Assess **detectability during this session** using brightness, empirical measurement noise/SNR, usable frames, observing duration, cadence and filter, together with catalogue amplitude, variability type and reliable period/epoch information where available. Catalogue amplitude or a span-to-period ratio alone does not establish observable variation; an eclipse may fall outside the observations. Keep insufficient evidence explicit rather than counting every unrecovered catalogue entry as a miss.
   - For each star, record whether it was not extracted, excluded from measurement, measured below the variability threshold, rejected by a candidate gate, or reported as a candidate. Trace the responsible stage:
     - Extraction / star selection (e.g. `photometryMinSnr`, saturation, proximity to edges/neighbours);
     - Check B qualification / linear range exclusion;
     - Contamination / spatial exclusion;
     - Candidate gate failure (e.g. `APERTURE`, `PERSISTENCE`, `AMPLITUDE_FLOOR`, `LINEARITY`).

2. **Suspicious-candidate analysis:**
   - Review matched and unmatched candidates. Absence from a catalogue is not evidence of constant brightness, and a positional match does not establish that the measured variation is astrophysical. Account for catalogue coverage, passbands, uncertain values and blends; distinguish supported variability, demonstrated artifacts and unresolved cases.
   - Compare candidate light curves with seeing, registration shifts, sky background, transparency and neighbouring stars; inspect aperture dependence and whether a few frames dominate the signal.
   - Trace the mechanisms allowing subtle or random frame noise to mimic real astrophysical variability:
     - Frame noise fluctuations aligning spuriously across apertures;
     - Star profile / seeing variations across exposures in undersampled frames;
     - Border, registration drift, or padding interpolation artifacts;
     - Undetected cosmic rays or cosmetic flaws leaking past star-peak / outlier cleaners;
     - Blended neighbours or faint unmasked companions contaminating the aperture.
   - Use demonstrated mechanisms to propose one experiment at a time. Compare recovery and false candidates with the frozen baseline, and reserve a separate dataset from tuning to check whether an improvement carries across fields. Controlled variable-signal injection into scratch copies is a later sensitivity experiment if needed.

### Deliverables and verification

- Keep input data and saved reports intact; place diagnostic harnesses, rerun outputs and detailed evidence in a scratch folder outside the repositories, with isolated settings as required by the developer guide.
- First deliver a per-star audit with clearly explained successes, misses, artifacts and unresolved cases. Summarize recovery against the explicitly justified detectable subset, failures by pipeline stage, and any confirmed false-candidate mechanisms. Report uncertain eligibility separately.
- Review evidence-based proposals with the maintainer before implementing algorithm or threshold changes. Each eventual engine change follows the ordinary cross-repository tests and real-data checks.
- Catalogue limitations: [VSX submission guidance](https://vsx.aavso.org/index.php?view=about.notice) and [VSX FAQ](https://vsx.aavso.org/vsx/index.php?view=about.faq).

## RV-1. Findings from the pull request 1 review

**Open; no fix is agreed.** The cloud code review of [pull request 1](https://github.com/ppissias/JTransient/pull/1) (2026-11-07) reported one normal-severity finding and six nits. GitHub refused the review's comment on the pull request, so this entry is the record of its findings. They are kept together at the maintainer's request, although RV-1.5 to RV-1.7 are code-quality items of the kind [DESIGN-IMPROVEMENTS.md](DESIGN-IMPROVEMENTS.md) normally holds.

Each mechanism below was checked by reading the reviewed source, which is identical to commit `1b7e4fd`; line numbers refer to that commit. None was reproduced by running the code or on real data. Evaluate each item and record the decision with its change, as [DEVELOPER.md](DEVELOPER.md#working-rules) requires, and retain current behavior until then.

| Item | Severity | Effect | Applies when |
|---|---|---|---|
| [RV-1.1](#rv-11-hot-pixels-can-pass-the-follows-sky-test) | Normal | False tracks; seen in 4 of 102 archive sessions | Steady sub-pixel drift without dither |
| [RV-1.2](#rv-12-faint-trails-can-be-reported-twice) | Nit | Same trail exported twice | Default configuration; normal pass finds only point-like pieces of a trail |
| [RV-1.4](#rv-14-very-large-faint-mover-time-limit-overflows) | Nit | Faint-mover search stops at once | Search on (the default), limit of about 9.2e9 seconds or more |
| [RV-1.5](#rv-15-orphaned-notifyobserver-javadoc) | Nit | Documentation only | Always |
| [RV-1.6](#rv-16-duplicated-star-veto-overlap-rule) | Nit | Maintenance risk | Always |
| [RV-1.7](#rv-17-diagnostics-are-copied-under-the-evidence-pool-lock) | Nit | Run time and garbage collection | Faint-mover search on, many passing peaks |

### RV-1.1 Hot pixels can pass the follows-sky test

**Possible false detections compared with the last release, which has no follows-sky exception.** [`CameraFixedRejector.followsSky`](src/main/java/io/github/ppissias/jtransient/core/CameraFixedRejector.java) (lines 219-252) leaves a group to linking when its straight-line fit in the registered frames has an rms below 1 px and below half the rms of its fit in camera coordinates. [ALGORITHM.md](ALGORITHM.md#94-camera-fixed-sources) says a group on frames that drift steadily without dither stays camera-fixed, because both fits are tight.

The camera fit may not be tight on real registrations. For a pure translation, [`FrameRegistration.fit`](src/main/java/io/github/ppissias/jtransient/core/FrameRegistration.java) (lines 93-131) fits the whole-pixel fill edges measured by `FrameCoverage`, so a true shift of 0, 0.8, 1.6, 2.4, 3.2 px becomes whole-pixel steps such as 0, 1, 2, 2, 3 px. That rounding adds about 0.3 px rms to each drifting axis of the camera positions. A hot pixel's registered positions follow the true drift with only centroid noise, which the review puts at about 0.05 px. The group then counts as following the sky, its detections stay in `transients`, and their straight path can link into a false track or a local-rescue repeat.

- **Trigger.** Steady sub-pixel drift without dither, pure translation, sub-pixel registration upstream, at least 4 frames and at least 4 px of spread in the frames. From the rms formula alone, the per-axis centroid scatter must also be below about 0.12 px for drift along one axis, or 0.17 px along both; this is an estimate, not a measurement.
- **Test gap.** `CameraFixedRejectorTest.aMoverRidingASteadyDriftCannotBeToldFromAHotPixel` builds exact fractional shifts with `FrameRegistration.of`, so it does not exercise the rounded fill-edge fit.
- **Real sessions (2026-11-08).** In a batch of 102 archive sessions, 7 moving tracks in 4 sessions are hot pixels that passed this test. Each follows its frames' whole-pixel offsets (the report's drift table) to within 0.4-0.9 px. Its straight-line fit has an rms of 0.07-0.12 px in the registered frames and 0.35-0.42 px in camera coordinates, about the rounding of whole-pixel offsets (0.29 px per drifting axis), so the ratio is 0.18-0.35, under the 0.5 limit. In three of the four sessions the hot pixel is the only track reported.
- **Next step.** Reproduce it with registrations fitted from `FrameCoverage`; real sessions do reach it (above). The review proposes no fix. A fix must keep the slow movers that the follows-sky exception protects, so it needs the [algorithm-change comparison](DEVELOPER.md#real-data-checks).

### RV-1.2 Faint trails can be reported twice

**Default configuration.** In [`TrackLinker`](src/main/java/io/github/ppissias/jtransient/core/TrackLinker.java) (lines 325-347), `FaintStreakFragmentGrouper.assemble` absorbs same-frame point detections only into the streak tracks that already exist, before the faint-search tracks are added; a new line needs at least 4 pieces and an 80 px span. `FaintStreakLinking.add` later joins only rescued anomalies to the new tracks. Unrescued normal pieces on the trail therefore stay in `unclassifiedTransients`, which common-motion rejection and residual analysis both read, and the trail appears both as a streak track and as unclassified transients.

**Correction to the review.** It also says these pieces can become a `LOCAL_REPEAT`, citing `ResidualTransientAnalyzerTest.minimumDoesNotRequireThreeDistinctFrames`. That test uses detections from two frames, and a `LOCAL_REPEAT` needs a cluster radius of at most 2.5 px and a total displacement of at most 3 px, so pieces spread along a trail would not normally qualify. Three close pieces in a single frame were not checked.

[ALGORITHM.md](ALGORITHM.md#135-faint-streak-search) says the search changes nothing of the normal pass, and absorbing these pieces would change what the normal pass exports. Decide whether that is wanted, with evidence on trail recovery and false absorption.

### RV-1.4 Very large faint-mover time limit overflows

**Experimental search, on by default.** [`FaintMoverSearch`](src/main/java/io/github/ppissias/jtransient/core/FaintMoverSearch.java) computes `plan.startedNanos + (long) (faintMoverMaxSeconds * 1e9)` (line 514). At about 9.2e9 seconds (about 292 years), the addition overflows when `System.nanoTime()` is positive, leaving a negative deadline. `DetectionConfigRules` accepts any finite value above 0, including `Double.MAX_VALUE`, so a caller who sets a huge limit to mean "no limit" gets a search that stops before its first tile and reports truncation.

Compare elapsed time with `System.nanoTime() - started` against a limit that saturates, as the `System.nanoTime` documentation recommends, at all four comparison sites (lines 521, 579, 581 and 745).

### RV-1.5 Orphaned `notifyObserver` Javadoc

**Documentation only.** In [`JTransientEngine`](src/main/java/io/github/ppissias/jtransient/engine/JTransientEngine.java), the new search methods were inserted between `notifyObserver` (line 1056) and its Javadoc, which now sits at line 962 directly above the `searchFaintStreaks` Javadoc. Move it back above `notifyObserver`.

### RV-1.6 Duplicated star-veto overlap rule

**Maintenance risk.** `FaintStreakSearch.maskOverlap` ([lines 333-345](src/main/java/io/github/ppissias/jtransient/core/FaintStreakSearch.java)) repeats the private `TransientVeto.computeMaskOverlapFraction` ([lines 147-162](src/main/java/io/github/ppissias/jtransient/core/TransientVeto.java)), so a change to one would make the normal pass and the faint search veto stars differently. The copies differ only in that `TransientVeto` takes the width from the first row and checks for cancellation at each pixel; on a rectangular mask both return the same value.

Make the `TransientVeto` method package-private and call it from `FaintStreakSearch`.

### RV-1.7 Diagnostics are copied under the evidence-pool lock

**Run time and garbage collection.** `EvidencePool.capture` in [`FaintMoverSearch`](src/main/java/io/github/ppissias/jtransient/core/FaintMoverSearch.java) (lines 303-310) is synchronized and starts by copying the peak's full diagnostics: one rectangle of up to 128 x 256 x 256 floats, about 33 MB, or a 71 x 71 square per frame on a longer path, plus two half maps. Only then does it insert the copy and evict down to the 64 MiB budget. Tile workers with passing peaks wait on that lock, and a peak ranked below the weakest entry of a full pool can be copied only to be evicted at once.

Check the rank or reserve the size inside the lock, copy outside it, then insert and evict inside it. Only review evidence is copied, so candidates change only if the extra time makes the search reach `faintMoverMaxSeconds`.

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
