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

import java.util.Arrays;
import java.util.List;

/**
 * One transient event in camera pixel coordinates.
 *
 * <p>An event is a measurement, not an identification. Positions and lengths are in pixels,
 * angles in radians from the +x axis, brightness in signal-to-noise of the smoothed residual
 * unless stated otherwise, and dotted spacing in pixels.</p>
 */
public final class CameraEvent {
    /** Event kind. */
    public final CameraEventKind kind;
    /** First frame sequence index. */
    public final int firstFrameIndex;
    /** Last frame sequence index (equal to the first for single-frame events). */
    public final int lastFrameIndex;
    /** Sequence indices of the frames that make up the event, in chronological order. */
    public final int[] frameIndices;
    /** Capture time of the first frame in milliseconds, or -1. */
    public final long timestampMillis;
    /** Intensity-weighted centroid x in pixels. */
    public final double x;
    /** Intensity-weighted centroid y in pixels. */
    public final double y;
    /** Start x of the reported segment or streak line in pixels. */
    public final double x1;
    /** Start y of the reported segment or streak line in pixels. */
    public final double y1;
    /** End x of the reported segment or streak line in pixels. */
    public final double x2;
    /** End y of the reported segment or streak line in pixels. */
    public final double y2;
    /** Length of the reported segment in pixels (zero for an ideal point). */
    public final double length;
    /** Direction of the segment in radians from +x, in {@code [-pi/2, pi/2]}. */
    public final double angleRadians;
    /** Peak signal-to-noise of the strongest source in the event. */
    public final double peakSnr;
    /** Median spacing between dots for a dotted trail, or 0. */
    public final double dottedSpacingPx;
    /** Number of sources joined into the event. */
    public final int sourceCount;
    /** Short evidence text describing why the source failed the star test. */
    public final String reason;
    /** True when the source is no larger than a local star (used to separate flashes from streaks). */
    public final boolean starShaped;

    /** Individual observations of a linked event, in time order. Empty on a single observation. */
    public final List<CameraEvent> observations;
    /** Pixel evidence for one observed span, or null for a point, an aggregate or a supplied event. */
    public final TrailEvidence evidence;
    /** Sorted row-major frame indices of the detected pixels. Linked events keep them on each observation. */
    public final int[] footprint;

    /** Builds a measurement without pixel evidence or linked observations. */
    private CameraEvent(CameraEventKind kind, int firstFrameIndex, int lastFrameIndex, int[] frameIndices,
                        long timestampMillis, double x, double y, double x1, double y1, double x2, double y2,
                        double length, double angleRadians, double peakSnr, double dottedSpacingPx,
                        int sourceCount, String reason, boolean starShaped) {
        this(kind, firstFrameIndex, lastFrameIndex, frameIndices, timestampMillis, x, y, x1, y1, x2, y2,
                length, angleRadians, peakSnr, dottedSpacingPx, sourceCount, reason, starShaped, null, List.of(), new int[0]);
    }

    /** Copies the small measurements only. No detector frame or candidate is retained. */
    CameraEvent measured(TrailEvidence evidence, List<CameraEvent> observations) {
        return new CameraEvent(kind, firstFrameIndex, lastFrameIndex, frameIndices, timestampMillis, x, y, x1, y1,
                x2, y2, length, angleRadians, peakSnr, dottedSpacingPx, sourceCount, reason, starShaped,
                evidence, observations, footprint);
    }

    /** Attaches owned, sorted source indices to this observation without retaining frame data. */
    CameraEvent withFootprint(int[] indices) {
        return new CameraEvent(kind, firstFrameIndex, lastFrameIndex, frameIndices, timestampMillis, x, y, x1, y1,
                x2, y2, length, angleRadians, peakSnr, dottedSpacingPx, sourceCount, reason, starShaped,
                evidence, observations, indices);
    }

    /** Constructs a measurement with its immutable observation list. */
    private CameraEvent(CameraEventKind kind, int firstFrameIndex, int lastFrameIndex, int[] frameIndices,
                        long timestampMillis, double x, double y, double x1, double y1, double x2, double y2,
                        double length, double angleRadians, double peakSnr, double dottedSpacingPx,
                        int sourceCount, String reason, boolean starShaped,
                        TrailEvidence evidence, List<CameraEvent> observations, int[] footprint) {
        this.footprint = footprint;
        this.observations = List.copyOf(observations);
        this.evidence = evidence;
        this.kind = kind;
        this.firstFrameIndex = firstFrameIndex;
        this.lastFrameIndex = lastFrameIndex;
        this.frameIndices = frameIndices == null ? new int[]{firstFrameIndex} : frameIndices;
        this.timestampMillis = timestampMillis;
        this.x = x;
        this.y = y;
        this.x1 = x1;
        this.y1 = y1;
        this.x2 = x2;
        this.y2 = y2;
        this.length = length;
        this.angleRadians = angleRadians;
        this.peakSnr = peakSnr;
        this.dottedSpacingPx = dottedSpacingPx;
        this.sourceCount = sourceCount;
        this.reason = reason == null ? "" : reason;
        this.starShaped = starShaped;
    }

    /**
     * Creates a single-frame streak event.
     *
     * @param frameIndex frame sequence index
     * @param timestampMillis frame capture time or -1
     * @param x1 start x of the streak
     * @param y1 start y of the streak
     * @param x2 end x of the streak
     * @param y2 end y of the streak
     * @param x centroid x
     * @param y centroid y
     * @param peakSnr peak signal-to-noise
     * @param sourceCount number of joined sources
     * @param reason star-test failure evidence
     * @return streak event
     */
    public static CameraEvent streak(int frameIndex, long timestampMillis, double x1, double y1, double x2, double y2,
                                     double x, double y, double peakSnr, int sourceCount, String reason) {
        double length = Math.hypot(x2 - x1, y2 - y1);
        double angle = length > 0 ? normalizeAngle(Math.atan2(y2 - y1, x2 - x1)) : 0;
        return new CameraEvent(CameraEventKind.STREAK, frameIndex, frameIndex, new int[]{frameIndex}, timestampMillis,
                x, y, x1, y1, x2, y2, length, angle, peakSnr, 0, sourceCount, reason, false);
    }

    /**
     * Creates a streak-track event spanning consecutive frames.
     *
     * @param frameIndices frames that make up the track
     * @param timestampMillis first frame capture time or -1
     * @param x1 overall start x
     * @param y1 overall start y
     * @param x2 overall end x
     * @param y2 overall end y
     * @param x centroid x
     * @param y centroid y
     * @param peakSnr peak signal-to-noise
     * @param reason star-test failure evidence
     * @return streak-track event
     */
    public static CameraEvent streakTrack(int[] frameIndices, long timestampMillis, double x1, double y1,
                                          double x2, double y2, double x, double y, double peakSnr, String reason) {
        int first = frameIndices[0];
        int last = frameIndices[frameIndices.length - 1];
        double length = Math.hypot(x2 - x1, y2 - y1);
        double angle = length > 0 ? normalizeAngle(Math.atan2(y2 - y1, x2 - x1)) : 0;
        return new CameraEvent(CameraEventKind.STREAK_TRACK, first, last, Arrays.copyOf(frameIndices, frameIndices.length),
                timestampMillis, x, y, x1, y1, x2, y2, length, angle, peakSnr, 0, frameIndices.length, reason, false);
    }

    /**
     * Creates a dotted-trail event.
     *
     * @param frameIndex frame sequence index
     * @param timestampMillis frame capture time or -1
     * @param x1 start x
     * @param y1 start y
     * @param x2 end x
     * @param y2 end y
     * @param x centroid x
     * @param y centroid y
     * @param peakSnr peak signal-to-noise
     * @param spacing median dot spacing in pixels
     * @param dotCount number of dots
     * @param reason star-test failure evidence
     * @return dotted-trail event
     */
    public static CameraEvent dottedTrail(int frameIndex, long timestampMillis, double x1, double y1, double x2, double y2,
                                          double x, double y, double peakSnr, double spacing, int dotCount, String reason) {
        return dottedTrail(new int[]{frameIndex}, timestampMillis, x1, y1, x2, y2, x, y, peakSnr, spacing, dotCount,
                reason);
    }

    /**
     * Creates a dotted-trail event, possibly merged across consecutive frames. A single-frame trail
     * uses a one-element frame array.
     *
     * @param frameIndices frames that make up the trail, in chronological order
     * @param timestampMillis first frame capture time or -1
     * @param x1 start x
     * @param y1 start y
     * @param x2 end x
     * @param y2 end y
     * @param x centroid x
     * @param y centroid y
     * @param peakSnr peak signal-to-noise
     * @param spacing median dot spacing in pixels, or 0
     * @param dotCount number of dots or merged fragments
     * @param reason star-test failure evidence
     * @return dotted-trail event
     */
    public static CameraEvent dottedTrail(int[] frameIndices, long timestampMillis, double x1, double y1,
                                          double x2, double y2, double x, double y, double peakSnr, double spacing,
                                          int dotCount, String reason) {
        int first = frameIndices[0];
        int last = frameIndices[frameIndices.length - 1];
        double length = Math.hypot(x2 - x1, y2 - y1);
        double angle = length > 0 ? normalizeAngle(Math.atan2(y2 - y1, x2 - x1)) : 0;
        return new CameraEvent(CameraEventKind.DOTTED_TRAIL, first, last, Arrays.copyOf(frameIndices, frameIndices.length),
                timestampMillis, x, y, x1, y1, x2, y2, length, angle, peakSnr, spacing, dotCount, reason, true);
    }

    /**
     * Creates a point-flash event.
     *
     * @param frameIndex frame sequence index
     * @param timestampMillis frame capture time or -1
     * @param x centroid x
     * @param y centroid y
     * @param peakSnr peak signal-to-noise
     * @param reason star-test failure evidence, including sharpness notes
     * @param starShaped whether the measured shape is no larger than a local star
     * @return point-flash event
     */
    public static CameraEvent pointFlash(int frameIndex, long timestampMillis, double x, double y, double peakSnr,
                                         String reason, boolean starShaped) {
        return new CameraEvent(CameraEventKind.POINT_FLASH, frameIndex, frameIndex, new int[]{frameIndex},
                timestampMillis, x, y, x, y, x, y, 0, 0, peakSnr, 0, 1, reason, starShaped);
    }

    /**
     * Whether the stars account for the light of the event: of a single trail, or of every measured trail of a linked
     * event (points are left out, and one trail with light of its own keeps the whole event).
     */
    private boolean starPattern() {
        if (observations.isEmpty()) return evidence != null && evidence.starPattern();
        boolean measured = false;
        for (CameraEvent part : observations) {
            if (part.kind == CameraEventKind.POINT_FLASH) continue;
            if (part.evidence == null || !part.evidence.starPattern()) return false;
            measured = true;
        }
        return measured;
    }

    /**
     * Tests the final kind, peak and length against the enabled thresholds, and that the event is not a pattern of
     * stars ({@link TrailEvidence#starPattern()}).
     */
    public boolean passes(CameraSettings settings) {
        if (starPattern()) return false;
        return switch (kind) {
            case STREAK -> settings.streaksEnabled && peakSnr >= settings.streakSigma
                    && length >= settings.minStreakLengthPx;
            case STREAK_TRACK -> settings.streakTracksEnabled && peakSnr >= settings.streakTrackSigma
                    && length >= settings.minStreakLengthPx;
            case DOTTED_TRAIL -> settings.dottedTrailsEnabled && peakSnr >= settings.dottedTrailSigma;
            case POINT_FLASH -> settings.pointFlashesEnabled && peakSnr >= settings.pointFlashSigma;
        };
    }

    /**
     * Appends this event once if accepted, otherwise independently qualifying trail observations.
     * A supporting point alone is never promoted to a flash when a link fails.
     *
     * @param settings effective reporting thresholds and switches
     * @param output caller-owned list to extend
     */
    public void appendSelected(CameraSettings settings, List<CameraEvent> output) {
        if (passes(settings)) {
            output.add(this);
            return;
        }
        for (CameraEvent part : observations) {
            if (part.kind != CameraEventKind.POINT_FLASH && part.passes(settings)) output.add(part);
        }
    }

    /**
     * Normalizes an angle to {@code [-pi/2, pi/2]} so opposite directions of the same line agree.
     *
     * @param angle input angle in radians
     * @return normalized line angle
     */
    public static double normalizeAngle(double angle) {
        double a = angle;
        while (a > Math.PI / 2) a -= Math.PI;
        while (a < -Math.PI / 2) a += Math.PI;
        return a;
    }
}
