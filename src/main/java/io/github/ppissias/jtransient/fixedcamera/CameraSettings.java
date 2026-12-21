/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.fixedcamera;

/**
 * Settings of the fixed-camera screening and detection passes.
 *
 * <p>Fields are public and mutable so a caller may adjust a copy before starting an operation.
 * An operation reads its settings at construction; changing them afterwards does not affect it.</p>
 */
public final class CameraSettings {
    /** Half-width of the rolling-background time window in seconds (default 180). */
    public double rollingWindowSeconds = 180.0;
    /** Maximum frames selected from the rolling window, spread evenly in time (default 21). */
    public int maxWindowFrames = 21;
    /** Maximum frames kept by the screening reservoir for masks and median sky (default 25). */
    public int screeningReservoirFrames = 25;
    /** Per-frame star-detection seed threshold in noise sigmas (default 6). */
    public double starDetectionSigma = 6.0;
    /** Maximum bright stars kept per frame for motion fitting (default 300). */
    public int maxStarsPerFrame = 300;
    /** Initial neighbour-match radius in pixels for consecutive-frame star matching (default 6). */
    public double starMatchRadiusPx = 6.0;
    /** Initial focal-length guess in pixels for the motion fit (default 1500). */
    public double initialFocalLengthPx = 1500.0;
    /** Long time baselines in seconds included after the initial fit, each capped at the segment span (default 5, 15 and 30 minutes). */
    public double[] longBaselineSeconds = {300.0, 900.0, 1800.0};
    /** Whether single-frame streaks are reported (default on). */
    public boolean streaksEnabled = true;
    /** Source threshold in noise sigmas for single-frame streaks (default 6). */
    public double streakSigma = 6.0;
    /** Whether multi-frame streak tracks are reported (default on). */
    public boolean streakTracksEnabled = true;
    /** Source threshold in noise sigmas for matching a streak track (default 6). */
    public double streakTrackSigma = 6.0;
    /** Whether dotted trails are reported (default on). */
    public boolean dottedTrailsEnabled = true;
    /** Source threshold in noise sigmas for dotted trails (default 6). */
    public double dottedTrailSigma = 6.0;
    /** Whether point flashes are reported (default off). */
    public boolean pointFlashesEnabled = false;
    /** Source threshold in noise sigmas for point flashes when enabled (default 15). */
    public double pointFlashSigma = 15.0;
    /** Minimum reported length in pixels of a streak or streak track (default 15). */
    public double minStreakLengthPx = 15.0;
    /** Minimum source footprint pixels (default 2). */
    public int sourceMinPixels = 2;
    /** A neighbour still shows the source when its flux is at least this fraction of the candidate (default 0.25). */
    public double presenceFraction = 0.25;
    /** Minimum neighbour flux above local sky, in units of the matched-filter noise sigma, required to count as present (default 1.0). */
    public double presenceFloorSigma = 1.0;
    /** Number of missing neighbouring frames needed to fail the presence test (default 2). */
    public int presenceMinMissingNeighbours = 2;
    /** Maximum frame separation searched for the presence test (default 3). */
    public int presenceNeighbourDistance = 3;
    /** A source remains a star unless it is longer than this multiple of the local star width (default 3). */
    public double grossLengthFactor = 3.0;
    /** Moment elongation above which a missing source is reported as a streak (default 2.0). */
    public double streakElongation = 2.0;
    /** Minimum dots for a dotted trail, found on one line or joined from nearby dots (default 3). */
    public int dottedTrailMinDots = 3;
    /** Allowed fractional deviation of a dot spacing from the trail median (default 0.35). */
    public double dottedSpacingTolerance = 0.35;
    /**
     * Whether lines of dots and dots joining tracks must pass the chance test: a match is kept only when the frame's
     * point candidates, scattered at random with the density found around it, would make one like it less than once
     * in a hundred frames, or track links (default off).
     */
    public boolean dotChanceTest = false;
    /** Foreground-mask dilation radius in pixels (default 15). */
    public int foregroundDilationPx = 15;
    /** Sky median ratio above which a frame gets the SKY_LEVEL_HIGH flag (default 1.1). */
    public double skyHighFactor = 1.1;
    /** Noise ratio above which a frame gets the NOISE_HIGH flag (default 1.1). */
    public double noiseHighFactor = 1.1;
    /** Star-count ratio below which a frame gets the STAR_COUNT_DROP flag (default 0.6). */
    public double starCountDropFactor = 0.6;
    /** Maximum events reported in one frame before the frame is capped (default 50). */
    public int maxEventsPerFrame = 50;
    /** Optional user-excluded rectangles as {x, y, width, height} in frame pixels (default none). */
    public int[][] excludedAreas = new int[0][];

    /**
     * Returns an independent copy of these settings.
     *
     * @return copied settings
     */
    public CameraSettings copy() {
        CameraSettings c = new CameraSettings();
        c.rollingWindowSeconds = rollingWindowSeconds;
        c.maxWindowFrames = maxWindowFrames;
        c.screeningReservoirFrames = screeningReservoirFrames;
        c.starDetectionSigma = starDetectionSigma;
        c.maxStarsPerFrame = maxStarsPerFrame;
        c.starMatchRadiusPx = starMatchRadiusPx;
        c.initialFocalLengthPx = initialFocalLengthPx;
        c.longBaselineSeconds = longBaselineSeconds == null ? new double[0] : longBaselineSeconds.clone();
        c.streaksEnabled = streaksEnabled;
        c.streakSigma = streakSigma;
        c.streakTracksEnabled = streakTracksEnabled;
        c.streakTrackSigma = streakTrackSigma;
        c.dottedTrailsEnabled = dottedTrailsEnabled;
        c.dottedTrailSigma = dottedTrailSigma;
        c.pointFlashesEnabled = pointFlashesEnabled;
        c.pointFlashSigma = pointFlashSigma;
        c.minStreakLengthPx = minStreakLengthPx;
        c.sourceMinPixels = sourceMinPixels;
        c.presenceFraction = presenceFraction;
        c.presenceFloorSigma = presenceFloorSigma;
        c.presenceMinMissingNeighbours = presenceMinMissingNeighbours;
        c.presenceNeighbourDistance = presenceNeighbourDistance;
        c.grossLengthFactor = grossLengthFactor;
        c.streakElongation = streakElongation;
        c.dottedTrailMinDots = dottedTrailMinDots;
        c.dottedSpacingTolerance = dottedSpacingTolerance;
        c.dotChanceTest = dotChanceTest;
        c.foregroundDilationPx = foregroundDilationPx;
        c.skyHighFactor = skyHighFactor;
        c.noiseHighFactor = noiseHighFactor;
        c.starCountDropFactor = starCountDropFactor;
        c.maxEventsPerFrame = maxEventsPerFrame;
        c.excludedAreas = new int[excludedAreas == null ? 0 : excludedAreas.length][];
        if (excludedAreas != null) {
            for (int i = 0; i < excludedAreas.length; i++) {
                c.excludedAreas[i] = excludedAreas[i] == null ? new int[0] : excludedAreas[i].clone();
            }
        }
        return c;
    }
}
