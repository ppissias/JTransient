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

import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.WorkerPool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/**
 * Detection pass of the fixed-camera analysis: accepts monochrome frames one at a time in time
 * order, computes the sky-normalised rolling median background, extracts sources, applies the
 * star test (shape and significance neighbour presence), groups collinear sources into streaks
 * and dotted trails, links streaks across frames and returns transient events.
 *
 * <p>Frames are borrowed; a pixel array stays referenced only while its frame is retained in the
 * bounded rolling buffer (pending targets, past grid frames at a fixed time grid and the last few
 * presence neighbours). At a 5 second cadence of 6000 x 4000 short frames the buffer peaks at 49
 * frames (about 2.35 GB of pixel arrays), against 73 in an unbounded time window; callers can ask
 * {@link #isRetained(int)} or {@link #retainedFrameIndices()} when a frame may be released, and
 * {@link #finish()} releases every frame. Frames are normalized to the target frame's scalar sky
 * level before entering the median.</p>
 *
 * <p>Reuse note: the core {@code StreakLinker} and {@code StreakConsolidator} are package-private,
 * batch-only passes over {@code DetectedObject}/{@code Track}/{@code DetectionConfig}. Their
 * 7-sigma single-streak gate would drop 4 of 41 real single-frame streak candidates in a
 * 100-frame test, they assume moving streaks and return only tracks, losing dotted-trail and
 * point-flash kinds and the evidence text, and they cannot emit events as frames leave the rolling
 * buffer. Same-frame collinear grouping and the small consecutive-frame open-track link therefore
 * remain here. Each event kind has an on/off switch and its own source threshold, and single-frame
 * streaks and tracks share a minimum reported length (defaults: streaks, tracks and dotted trails
 * on at 6 sigma; point flashes off, at 15 sigma when enabled; minimum length 15 px). The shared
 * source extraction uses the lowest enabled threshold. The presence rule compares the smoothed
 * neighbour residual at the star-predicted position (at least 0.25 of the candidate peak and
 * 1 sigma) and also requires absence at the same camera position to reject slowly varying cloud
 * patches; a matched-flux difference with noise-only sigma was measured and flagged 225 of 2,417
 * stars on one real frame.</p>
 */
public final class CameraDetector {
    private final CameraSettings settings;
    private final double extractionSigma;
    private final CameraScreeningResult screening;
    private final RollingWindowBuffer buffer;
    private boolean finished;
    private final List<OpenTrack> openTracks = new ArrayList<>();
    private final List<OpenAircraftTrack> openAircraftTracks = new ArrayList<>();
    private final List<PendingPoint> pendingPoints = new ArrayList<>();
    private final Set<Integer> tooManyEventsFrames = new HashSet<>();
    /** Optional observer receiving each target frame's negated residual (excluded pixels zeroed). */
    public interface ResidualListener {
        /**
         * Receives a target frame and its negated rolling-median residual.
         *
         * @param frame target frame
         * @param negatedResidual negated residual matrix, excluded pixels zero, borrowed for the call
         */
        void accept(CameraFrame frame, short[][] negatedResidual);
    }
    private ResidualListener residualListener;

    /**
     * Sets an observer called for every processed target frame with its negated residual. The matrix
     * is borrowed for the call only; copy it if it must outlive the call.
     *
     * @param listener listener or null
     */
    public void setResidualListener(ResidualListener listener) {
        this.residualListener = listener;
    }
    private final Map<Integer, FrameCondition> conditionByIndex = new HashMap<>();

    /** One candidate source that failed the star test, before grouping. */
    private static final class Candidate {
        final CameraSourceExtractor.Source obj;
        final boolean missing;
        final boolean grosslyLong;
        final boolean elongated;
        final String reason;

        Candidate(CameraSourceExtractor.Source obj, boolean missing, boolean grosslyLong, boolean elongated, String reason) {
            this.obj = obj;
            this.missing = missing;
            this.grosslyLong = grosslyLong;
            this.elongated = elongated;
            this.reason = reason;
        }
    }

    /** One streak observation in an open cross-frame track. */
    private static final class StreakObservation {
        final int frameIndex;
        final CameraEventKind kind;
        final double x1, y1, x2, y2, x, y, angle, length, peakSnr;
        final double dottedSpacing;
        final String reason;
        final int sourceCount;
        final long timestampMillis;
        final long exposureMillis;

        final CameraEvent measurement;

        /** Captures the group before its frame leaves the detector. */
        StreakObservation(int frameIndex, Grouped g, long timestampMillis, long exposureMillis) {
            this.frameIndex = frameIndex;
            kind = g.kind;
            x1 = g.x1;
            y1 = g.y1;
            x2 = g.x2;
            y2 = g.y2;
            x = g.x;
            y = g.y;
            angle = g.angle;
            length = g.length;
            peakSnr = g.peakSnr;
            dottedSpacing = g.dottedSpacing;
            reason = g.reason;
            sourceCount = g.sourceCount;
            this.timestampMillis = timestampMillis;
            this.exposureMillis = exposureMillis;
            measurement = g.toEvent(frameIndex, timestampMillis);
        }
    }

    /** A point source kept briefly so it can join a track in a neighbouring frame. */
    private static final class PendingPoint {
        final int frameIndex;
        final long timestampMillis;
        final long exposureMillis;
        final Grouped group;
        final boolean reportable;
        /** The chance test of the point's frame, or null when the test is off. */
        final ChanceAlignment chance;

        PendingPoint(int frameIndex, long timestampMillis, long exposureMillis, Grouped group, boolean reportable,
                     ChanceAlignment chance) {
            this.frameIndex = frameIndex;
            this.timestampMillis = timestampMillis;
            this.exposureMillis = exposureMillis;
            this.group = group;
            this.reportable = reportable;
            this.chance = chance;
        }
    }

    /** An open chain of single-frame streaks linked across consecutive frames. */
    private static final class OpenTrack {
        final List<StreakObservation> observations = new ArrayList<>();

        StreakObservation last() {
            return observations.get(observations.size() - 1);
        }
    }

    /** One merged aircraft-trail observation in an open cross-frame trail. */
    private static final class AircraftObservation {
        final int frameIndex;
        final Grouped group;

        final long timestampMillis;

        /** Retains the capture time for independent re-evaluation of the piece. */
        AircraftObservation(int frameIndex, Grouped group, long timestampMillis) {
            this.timestampMillis = timestampMillis;
            this.frameIndex = frameIndex;
            this.group = group;
        }
    }

    /** An open aircraft dotted/beaded trail linked across consecutive frames. */
    private static final class OpenAircraftTrack {
        final List<AircraftObservation> observations = new ArrayList<>();

        AircraftObservation last() {
            return observations.get(observations.size() - 1);
        }
    }

    /**
     * Creates a detection pass with default settings.
     *
     * @param screening screening result used for motion, star shape and masks
     */
    public CameraDetector(CameraScreeningResult screening) {
        this(screening, new CameraSettings());
    }

    /**
     * Creates a detection pass capturing a copy of the supplied settings.
     *
     * @param screening screening result used for motion, star shape and masks
     * @param settings settings to copy
     */
    public CameraDetector(CameraScreeningResult screening, CameraSettings settings) {
        if (screening == null) throw new IllegalArgumentException("screening must not be null");
        this.screening = screening;
        this.settings = settings == null ? new CameraSettings() : settings.copy();
        this.extractionSigma = extractionSigma(this.settings);
        this.buffer = new RollingWindowBuffer(this.settings.rollingWindowSeconds, this.settings.maxWindowFrames,
                this.settings.presenceNeighbourDistance);
        for (FrameCondition c : screening.conditions()) conditionByIndex.put(c.frameIndex, c);
    }

    /** Returns the lowest enabled kind threshold, used as the shared source extraction seed. */
    private static double extractionSigma(CameraSettings settings) {
        double sigma = Double.MAX_VALUE;
        if (settings.streaksEnabled) sigma = Math.min(sigma, settings.streakSigma);
        if (settings.streakTracksEnabled) sigma = Math.min(sigma, settings.streakTrackSigma);
        if (settings.dottedTrailsEnabled) sigma = Math.min(sigma, settings.dottedTrailSigma);
        if (settings.pointFlashesEnabled) sigma = Math.min(sigma, settings.pointFlashSigma);
        return sigma == Double.MAX_VALUE ? 6.0 : sigma;
    }

    /**
     * Accepts the next frame in time order and returns events that became final while processing
     * buffered frames (single streaks that ended, streak tracks that closed, dotted trails and
     * point flashes). Events for the newest frames may be returned by later calls or by
     * {@link #finish()}.
     *
     * <p>The pixel array is borrowed. The detector retains it only while its frame index is in
     * {@link #retainedFrameIndices()}: pending targets in the forward half-window, a bounded set
     * of past grid frames for the rolling median, and the last few past frames needed by the
     * neighbour presence test. Callers that reuse pixel arrays must not overwrite a frame until it
     * is no longer retained (or {@link #finish()} has returned).</p>
     *
     * @param frame borrowed frame; not modified
     * @return events finalized by this call, in chronological order
     */
    public List<CameraEvent> accept(CameraFrame frame) {
        if (finished) throw new IllegalStateException("detector already finished");
        if (frame == null) throw new IllegalArgumentException("frame must not be null");
        SegmentModel segment = screening.segmentFor(frame.frameIndex);
        if (segment == null) return Collections.emptyList();
        FrameCondition condition = conditionByIndex.get(frame.frameIndex);
        long time = effectiveTime(frame);
        double skyMedian = condition != null ? condition.skyMedian : skyMedianOf(frame.pixels);
        buffer.add(frame, segment, time, skyMedian, condition);
        List<CameraEvent> out = new ArrayList<>();
        long half = buffer.halfMillis();
        while (buffer.hasPendingTarget()) {
            RollingWindowBuffer.Entry target = buffer.nextPendingTarget();
            if (buffer.latestTimeMillis() < target.timeMillis + half) break;
            processTarget(target, out);
            buffer.markProcessed();
            buffer.trim();
        }
        return out;
    }

    /**
     * Finishes detection, processes all remaining buffered frames and closes open tracks. After
     * this call the detector no longer retains any borrowed pixel array.
     *
     * @return remaining events in chronological order
     */
    public List<CameraEvent> finish() {
        if (finished) return Collections.emptyList();
        List<CameraEvent> out = new ArrayList<>();
        while (buffer.hasPendingTarget()) {
            RollingWindowBuffer.Entry target = buffer.nextPendingTarget();
            processTarget(target, out);
            buffer.markProcessed();
            buffer.trim();
        }
        for (PendingPoint p : pendingPoints) {
            if (!p.reportable) continue;
            CameraEvent e = p.group.toEvent(p.frameIndex, p.timestampMillis);
            if (e.passes(settings)) out.add(e);
        }
        pendingPoints.clear();
        closeAllOpenTracks(out);
        closeAllOpenAircraftTracks(out);
        buffer.clear();
        finished = true;
        return out;
    }

    /**
     * Returns the number of frames currently retained in the rolling buffer.
     *
     * @return retained frame count
     */
    public int bufferedFrameCount() {
        return buffer.size();
    }

    /**
     * Returns the frame indices whose borrowed pixel arrays are still retained by the detector.
     *
     * @return retained frame indices in buffer order
     */
    public int[] retainedFrameIndices() {
        return buffer.retainedFrameIndices();
    }

    /**
     * Returns whether a frame's borrowed pixel array is still retained by the detector.
     *
     * @param frameIndex frame sequence index
     * @return true while the frame remains in the rolling buffer
     */
    public boolean isRetained(int frameIndex) {
        return buffer.isRetained(frameIndex);
    }

    /**
     * Returns frame indices that produced more than {@link CameraSettings#maxEventsPerFrame}
     * events and were capped.
     *
     * @return unmodifiable set of capped frame indices
     */
    public Set<Integer> tooManyEventsFrames() {
        return Collections.unmodifiableSet(tooManyEventsFrames);
    }

    /** Returns the effective timestamp in milliseconds, falling back to frame index seconds. */
    private static long effectiveTime(CameraFrame frame) {
        return frame.timestampMillis > 0 ? frame.timestampMillis : frame.frameIndex * 1000L;
    }

    /**
     * In how many neighbouring exposures a candidate is missing.
     *
     * @param expected neighbours that can be compared
     * @param missing those without its light where the stars have moved to
     * @param staticMissing those of them without its light at the same camera position either
     */
    private record Presence(int expected, int missing, int staticMissing) {
    }

    /** Looks for the light of a candidate at a place of the target frame in the neighbouring exposures. */
    private Presence presence(double x, double y, double need, RollingWindowBuffer.Entry target,
                              Map<Integer, RollingWindowBuffer.Entry> byIndex, short[][] background, int targetSky) {
        SegmentModel segment = target.segment;
        int width = target.frame.width, height = target.frame.height;
        int expected = 0;
        int missingCount = 0;
        int staticMissingCount = 0;
        for (int off = -settings.presenceNeighbourDistance; off <= settings.presenceNeighbourDistance; off++) {
            if (off == 0) continue;
            RollingWindowBuffer.Entry nb = byIndex.get(target.frame.frameIndex + off);
            if (nb == null || nb.segment != segment) continue;
            if (nb.condition != null && (nb.condition.has(ConditionFlag.SKY_LEVEL_HIGH)
                    || nb.condition.has(ConditionFlag.NOISE_HIGH))) continue;
            double dt = (nb.timeMillis - target.timeMillis) / 1000.0;
            double px;
            double py;
            if (segment.motionModel != null) {
                double[] pred = segment.motionModel.predict(x, y, dt);
                px = pred[0];
                py = pred[1];
            } else {
                px = x;
                py = y;
            }
            if (px < 2 || py < 2 || px >= width - 2 || py >= height - 2) continue;
            if (segment.isExcluded(px, py)) continue;
            expected++;
            int nbOffset = (int) Math.round(nb.skyMedian) - targetSky;
            double v = smoothedNeighbourResidual(nb.frame.pixels, background, nbOffset, px, py,
                    width, height, segment);
            if (Double.isNaN(v)) {
                expected--;
                continue;
            }
            if (v < need) {
                missingCount++;
                // A transient is also absent at the same camera position; a cloud or other
                // slowly changing structure that was merely missed at the star-predicted
                // position is still visible where the candidate was seen.
                double vStatic = smoothedNeighbourResidual(nb.frame.pixels, background, nbOffset,
                        x, y, width, height, segment);
                if (Double.isNaN(vStatic) || vStatic < need) staticMissingCount++;
            }
        }
        return new Presence(expected, missingCount, staticMissingCount);
    }

    /** Processes one target frame against its centred window. */
    private void processTarget(RollingWindowBuffer.Entry target, List<CameraEvent> out) {
        CancellationScope.check();
        CameraFrame tf = target.frame;
        int width = tf.width;
        int height = tf.height;
        SegmentModel segment = target.segment;
        long half = Math.round(settings.rollingWindowSeconds * 1000.0);

        // Select window frames in the same segment, inside the time window, not flagged as cloud/noise.
        List<RollingWindowBuffer.Entry> candidates = new ArrayList<>();
        for (RollingWindowBuffer.Entry b : buffer.entries()) {
            if (b.frame.width != width || b.frame.height != height || b.segment != segment) continue;
            if (b != target && !b.grid) continue;
            if (Math.abs(b.timeMillis - target.timeMillis) > half) continue;
            if (b != target && b.condition != null
                    && (b.condition.has(ConditionFlag.SKY_LEVEL_HIGH)
                    || b.condition.has(ConditionFlag.NOISE_HIGH)
                    || b.condition.has(ConditionFlag.STAR_COUNT_DROP))) {
                continue;
            }
            candidates.add(b);
        }
        if (candidates.isEmpty()) candidates.add(target);
        List<RollingWindowBuffer.Entry> selected = selectWindowFrames(candidates, target, settings.maxWindowFrames);

        // Normalized background median: each window frame is shifted to the target's sky median.
        int n = selected.size();
        int[] offsets = new int[n];
        int targetSky = (int) Math.round(target.skyMedian);
        for (int i = 0; i < n; i++) {
            offsets[i] = (int) Math.round(selected.get(i).skyMedian) - targetSky;
        }
        short[][] residual = new short[height][width];
        short[][] background = new short[height][width];
        short[][][] window = new short[n][][];
        for (int i = 0; i < n; i++) window[i] = selected.get(i).frame.pixels;
        backgroundAndResidual(window, offsets, tf.pixels, segment, background, residual);

        if (residualListener != null) {
            short[][] negated = new short[height][width];
            for (int y = 0; y < height; y++) {
                short[] row = negated[y];
                short[] rr = residual[y];
                for (int x = 0; x < width; x++) {
                    row[x] = segment.isExcluded(x, y) ? 0 : (short) clampShort(-rr[x]);
                }
            }
            residualListener.accept(tf, negated);
        }
        CameraSourceExtractor.Result extraction = CameraSourceExtractor.extract(residual, segment,
                extractionSigma, settings.sourceMinPixels, CameraSourceExtractor.SMOOTHING_SIGMA);
        double sigmaRaw = extraction.sigma;
        if (!(sigmaRaw > 1e-6)) sigmaRaw = 1.0;
        StarShapeModel shapeModel = segment.starShapeModel;

        // Lookup for neighbouring frames within the buffer.
        Map<Integer, RollingWindowBuffer.Entry> byIndex = new HashMap<>();
        for (RollingWindowBuffer.Entry b : buffer.entries()) byIndex.put(b.frame.frameIndex, b);

        List<Candidate> candidatesOut = new ArrayList<>();
        for (CameraSourceExtractor.Source obj : extraction.sources) {
            int ix = (int) Math.round(obj.x);
            int iy = (int) Math.round(obj.y);
            if (ix < 0 || iy < 0 || ix >= width || iy >= height) continue;
            if (segment.isExcluded(obj.x, obj.y)) continue;
            double typicalFwhm = shapeModel.typicalMajorFwhm(obj.x, obj.y, width, height);
            double typicalElong = shapeModel.typicalElongation(obj.x, obj.y, width, height);
            boolean grosslyLong = obj.fwhm > settings.grossLengthFactor * typicalFwhm;
            boolean elongated = obj.elongation > Math.max(settings.streakElongation, 1.3 * typicalElong);
            // Reject diffuse cloud patches and broad low-gradient structures: they are wide across
            // both axes and lack the sharp profile of stars, streaks, flashes and cosmic rays.
            double maxStarMinor = Math.max(2.1 * typicalFwhm, 4.25);
            // A long trail counts by its width along the way: it may be bent, or a star may touch it.
            boolean tooWide = Math.min(obj.fwhmMinor, obj.ridgeWidth) > maxStarMinor;
            boolean pointLike = !elongated && !grosslyLong && !tooWide
                    && ((obj.sharpness >= 1.9 && (obj.pixelCount >= 3 || obj.sharpness > 4.0))
                    || (obj.pixelCount == 2 && obj.sharpness >= 1.8));
            if (!elongated && !pointLike) continue;
            if (elongated && (tooWide || Math.max(obj.sharpness, obj.ridgeSharpness) < 1.45)) continue;

            double need = Math.max(settings.presenceFraction * Math.max(0.0, obj.peak),
                    settings.presenceFloorSigma * sigmaRaw);
            Presence presence = presence(obj.x, obj.y, need, target, byIndex, background, targetSky);
            // The middle of a long source may lie where the neighbours are masked: look nearer its ends then.
            for (int side = -1; side <= 1 && presence.expected < settings.presenceMinMissingNeighbours
                    && obj.majorExtent >= CameraSourceExtractor.MIN_RIDGE_LENGTH; side += 2) {
                double along = side * obj.majorExtent / 4;
                presence = presence(obj.x + along * Math.cos(obj.angle), obj.y + along * Math.sin(obj.angle), need,
                        target, byIndex, background, targetSky);
            }
            boolean missing = presence.expected >= settings.presenceMinMissingNeighbours
                    && presence.missing >= settings.presenceMinMissingNeighbours
                    && presence.staticMissing >= settings.presenceMinMissingNeighbours;
            if (!missing) continue;

            StringBuilder reason = new StringBuilder();
            if (missing) reason.append("missing in ").append(presence.missing).append("/").append(presence.expected).append(" neighbours");
            if (grosslyLong) {
                if (reason.length() > 0) reason.append("; ");
                reason.append("longer than ").append(String.format(java.util.Locale.ROOT, "%.1fx", obj.fwhm / Math.max(typicalFwhm, 1e-6)))
                        .append(" local star");
            }
            if (!elongated && obj.sharpness > 6.0) {
                if (reason.length() > 0) reason.append("; ");
                reason.append("sharper than local star (cosmic ray or hot pixel?)");
            }
            candidatesOut.add(new Candidate(obj, missing, grosslyLong, elongated, reason.toString()));
        }

        ChanceAlignment chance = settings.dotChanceTest ? chanceTest(candidatesOut, width, height) : null;
        List<Grouped> preMerge = groupCandidates(candidatesOut, target, chance);
        List<Grouped> rawGroups = mergeAircraftFragments(preMerge, chance);
        List<Grouped> grouped = new ArrayList<>();
        List<RollingWindowBuffer.Entry> neighbours = new ArrayList<>();
        for (int off = -settings.presenceNeighbourDistance; off <= settings.presenceNeighbourDistance; off++) {
            if (Math.abs(off) <= 1) continue;
            var neighbour = byIndex.get(tf.frameIndex + off);
            if (neighbour != null && neighbour.segment == segment) neighbours.add(neighbour);
        }
        int reportableGroups = 0;
        RollingWindowBuffer.Entry before = byIndex.get(tf.frameIndex - 1);
        RollingWindowBuffer.Entry after = byIndex.get(tf.frameIndex + 1);
        Function<Grouped, TrailEvidence.Assessment> assess = g -> TrailEvidence.assess(
                g.geometry(tf.frameIndex, tf.timestampMillis), target, before, after,
                g.members.stream().map(c -> c.obj).toList(), extraction.sources, neighbours);
        // The pieces of a joined group that turns out to hold stars are added at the end, to be checked themselves.
        List<Grouped> toCheck = new ArrayList<>(rawGroups);
        for (int k = 0; k < toCheck.size(); k++) {
            Grouped g = toCheck.get(k);
            if (!keepGroup(g)) continue;
            if (g.kind != CameraEventKind.POINT_FLASH) {
                List<Grouped> pieces = g.parts.stream().filter(p -> p.kind != CameraEventKind.POINT_FLASH).toList();
                List<Grouped> others = pieces.stream().filter(p -> {
                    var piece = assess.apply(p);
                    return !piece.recurringPattern() && !piece.evidence().starPattern();
                }).toList();
                var assessment = assess.apply(g);
                if (assessment.recurringPattern() || others.size() < pieces.size()) {
                    // Stars beside a real trail can be joined to it; they must not take it with them.
                    if (others.size() >= 2 && others.size() < pieces.size()) addMergedOrParts(others, false, toCheck);
                    else toCheck.addAll(others);
                    continue;
                }
                g.evidence = assessment.evidence();
            }
            grouped.add(g);
            if (g.kind != CameraEventKind.STREAK || g.length >= settings.minStreakLengthPx) reportableGroups++;
        }
        if (reportableGroups > settings.maxEventsPerFrame) {
            tooManyEventsFrames.add(tf.frameIndex);
            // Close tracks that did not continue, but report no events from this frame.
            closeEndedOpenTracks(tf.frameIndex + 1, out);
            closeEndedOpenAircraftTracks(tf.frameIndex, out);
            return;
        }

        // Point sources may join a streak track as members even when point flashes are off or below
        // the point-flash threshold; they are never emitted alone unless point flashes report them.
        double memberSigma = settings.streakTracksEnabled ? Double.MAX_VALUE : Double.MAX_VALUE;
        if (settings.streakTracksEnabled) memberSigma = settings.streakTrackSigma;
        if (settings.streakTracksEnabled && settings.streaksEnabled) memberSigma = Math.min(memberSigma, settings.streakSigma);
        List<Grouped> pointCandidates = new ArrayList<>();
        if (settings.streakTracksEnabled) {
            for (Grouped g : rawGroups) {
                if (g.kind != CameraEventKind.POINT_FLASH) continue;
                boolean reportablePoint = settings.pointFlashesEnabled && g.peakSnr >= settings.pointFlashSigma;
                if (g.peakSnr >= memberSigma || reportablePoint) pointCandidates.add(g);
            }
        }

        // Cross-frame linking for single-frame streaks, or immediate reporting if track linking is off.
        List<Grouped> singleStreaks = new ArrayList<>();
        List<Grouped> aircraftObservations = new ArrayList<>();
        List<Grouped> immediatePoints = new ArrayList<>();
        List<CameraEvent> immediate = new ArrayList<>();
        for (Grouped g : grouped) {
            if (g.kind == CameraEventKind.STREAK) singleStreaks.add(g);
            else if (g.kind == CameraEventKind.DOTTED_TRAIL) aircraftObservations.add(g);
            else if (g.kind == CameraEventKind.POINT_FLASH) {
                if (!settings.streakTracksEnabled) {
                    CameraEvent event = g.toEvent(tf.frameIndex, tf.timestampMillis);
                    if (event.passes(settings)) immediate.add(event);
                } else {
                    immediatePoints.add(g);
                }
            }
        }
        for (Grouped g : aircraftObservations) {
            AircraftObservation obs = new AircraftObservation(tf.frameIndex, g, tf.timestampMillis);
            OpenAircraftTrack match = findAircraftTrackToExtend(obs);
            if (match != null) {
                match.observations.add(obs);
                continue;
            }
            StreakObservation dotted = new StreakObservation(tf.frameIndex, g, tf.timestampMillis, tf.exposureMillis);
            boolean aircraftDotted = g.dottedSpacing > 0 && g.length >= MIN_AIRCRAFT_DOTTED_PIECE_PX;
            if (aircraftDotted && settings.streakTracksEnabled && !openTracks.isEmpty()) {
                OpenTrack trackMatch = findTrackToExtend(dotted);
                if (trackMatch != null) {
                    trackMatch.observations.add(dotted);
                    continue;
                }
            }
            if (aircraftDotted) {
                OpenAircraftTrack nt = new OpenAircraftTrack();
                nt.observations.add(obs);
                openAircraftTracks.add(nt);
            } else {
                CameraEvent event = g.toEvent(tf.frameIndex, tf.timestampMillis);
                if (event.passes(settings)) immediate.add(event);
            }
        }
        for (Grouped g : singleStreaks) {
            // A streak piece can continue an open aircraft trail (fast beaded trail whose pieces are
            // not all dotted); it then becomes a track member and is not reported as a lone streak.
            if (settings.dottedTrailsEnabled && !openAircraftTracks.isEmpty()) {
                AircraftObservation candidate = new AircraftObservation(tf.frameIndex, g, tf.timestampMillis);
                OpenAircraftTrack match = findAircraftTrackToExtend(candidate);
                if (match != null) {
                    match.observations.add(candidate);
                    continue;
                }
            }
            if (!settings.streakTracksEnabled) {
                if (!settings.streaksEnabled) continue;
                CameraEvent event = g.toEvent(tf.frameIndex, tf.timestampMillis);
                if (event.passes(settings)) immediate.add(event);
                continue;
            }
            StreakObservation obs = new StreakObservation(tf.frameIndex, g, tf.timestampMillis, tf.exposureMillis);
            OpenTrack match = findTrackToExtend(obs);
            if (match != null) {
                match.observations.add(obs);
            } else {
                OpenTrack nt = new OpenTrack();
                nt.observations.add(obs);
                openTracks.add(nt);
            }
        }
        // Point members: join an open track in a previous frame, otherwise wait up to two frames for
        // a track to form; a reportable point flash is emitted only if it never joins a track.
        for (Grouped g : pointCandidates) {
            boolean reportablePoint = settings.pointFlashesEnabled && g.peakSnr >= settings.pointFlashSigma
                    && immediatePoints.contains(g);
            StreakObservation obs = new StreakObservation(tf.frameIndex, g, tf.timestampMillis, tf.exposureMillis);
            // Forward point members only extend an immediately following frame; a point after a
            // missed frame waits briefly so a track starting next frame can claim it.
            OpenTrack match = findTrackToExtend(obs, 1, chance);
            if (match != null) {
                match.observations.add(obs);
            } else {
                pendingPoints.add(new PendingPoint(tf.frameIndex, tf.timestampMillis, tf.exposureMillis, g,
                        reportablePoint, chance));
            }
        }
        attachPendingPointsToTracks();
        for (java.util.Iterator<PendingPoint> it = pendingPoints.iterator(); it.hasNext(); ) {
            PendingPoint p = it.next();
            if (tf.frameIndex - p.frameIndex >= 2) {
                if (p.reportable) {
                    CameraEvent event = p.group.toEvent(p.frameIndex, p.timestampMillis);
                    if (event.passes(settings)) immediate.add(event);
                }
                it.remove();
            }
        }
        closeEndedOpenTracks(tf.frameIndex, out);
        closeEndedOpenAircraftTracks(tf.frameIndex, out);
        out.addAll(immediate);
    }

    /** Selects at most max frames evenly spread by time, always including the target. */
    private static List<RollingWindowBuffer.Entry> selectWindowFrames(List<RollingWindowBuffer.Entry> candidates, RollingWindowBuffer.Entry target, int max) {
        if (candidates.size() <= max || max < 1) return candidates;
        List<RollingWindowBuffer.Entry> sorted = new ArrayList<>(candidates);
        sorted.sort((a, b) -> Long.compare(a.timeMillis, b.timeMillis));
        List<RollingWindowBuffer.Entry> out = new ArrayList<>();
        for (int k = 0; k < max; k++) {
            int idx = (int) Math.round(k * (sorted.size() - 1) / (double) (max - 1));
            RollingWindowBuffer.Entry b = sorted.get(idx);
            if (!out.contains(b)) out.add(b);
        }
        if (!out.contains(target)) {
            // Replace the closest selected frame to the target.
            int replace = 0;
            long best = Long.MAX_VALUE;
            for (int i = 0; i < out.size(); i++) {
                long d = Math.abs(out.get(i).timeMillis - target.timeMillis);
                if (d < best) {
                    best = d;
                    replace = i;
                }
            }
            out.set(replace, target);
            out.sort((a, b) -> Long.compare(a.timeMillis, b.timeMillis));
        }
        return out;
    }

    /**
     * Samples the Gaussian-smoothed residual of a neighbour frame at a predicted position. The
     * neighbour residual is its pixels shifted to the target sky level minus the rolling-median
     * background of the target frame.
     *
     * @return smoothed residual value, or NaN when the support touches the frame edge or an
     *         excluded pixel
     */
    private static double smoothedNeighbourResidual(short[][] nbPixels, short[][] background, int nbOffset,
                                                    double x, double y, int width, int height,
                                                    SegmentModel segment) {
        double sigma = CameraSourceExtractor.SMOOTHING_SIGMA;
        int r = (int) Math.ceil(4.0 * sigma);
        int x0 = Math.max(0, (int) Math.floor(x) - r);
        int x1 = Math.min(width - 1, (int) Math.ceil(x) + r);
        int y0 = Math.max(0, (int) Math.floor(y) - r);
        int y1 = Math.min(height - 1, (int) Math.ceil(y) + r);
        double sum = 0;
        double weightSum = 0;
        double inv = 1.0 / (2.0 * sigma * sigma);
        for (int yy = y0; yy <= y1; yy++) {
            for (int xx = x0; xx <= x1; xx++) {
                double dx = xx - x;
                double dy = yy - y;
                double wt = Math.exp(-(dx * dx + dy * dy) * inv);
                if (wt < 1e-4) continue;
                if (segment.isExcluded(xx, yy)) return Double.NaN;
                sum += wt * ((nbPixels[yy][xx] - nbOffset) - background[yy][xx]);
                weightSum += wt;
            }
        }
        if (!(weightSum > 0)) return Double.NaN;
        return sum / weightSum;
    }

    /** A grouped event before conversion to {@link CameraEvent}. */
    private static final class Grouped {
        CameraEventKind kind;
        final List<Candidate> members = new ArrayList<>();
        double x, y, x1, y1, x2, y2, length, angle, peakSnr, dottedSpacing;
        int sourceCount;
        String reason = "";
        /** The fragments a joined group was made of, or empty. */
        List<Grouped> parts = List.of();

        TrailEvidence evidence;

        /** Builds an observation with the union of its component pixels, without retaining any frame. */
        CameraEvent toEvent(int frameIndex, long timestampMillis) {
            int[] indices = members.stream().flatMapToInt(c -> java.util.Arrays.stream(c.obj.pixels)).sorted().toArray();
            return geometry(frameIndex, timestampMillis).withFootprint(indices);
        }

        /** Builds the geometry alone for profile sampling before deciding whether to keep this group. */
        CameraEvent geometry(int frameIndex, long timestampMillis) {
            if (kind == CameraEventKind.STREAK) {
                return CameraEvent.streak(frameIndex, timestampMillis, x1, y1, x2, y2, x, y, peakSnr, sourceCount, reason)
                        .measured(evidence, List.of());
            }
            if (kind == CameraEventKind.DOTTED_TRAIL) {
                return CameraEvent.dottedTrail(frameIndex, timestampMillis, x1, y1, x2, y2, x, y, peakSnr,
                        dottedSpacing, sourceCount, reason).measured(evidence, List.of());
            }
            return CameraEvent.pointFlash(frameIndex, timestampMillis, x, y, peakSnr, reason, true);
        }
    }

    /** Minimum length of a raw dotted piece that counts as aircraft-trail evidence. */
    private static final double MIN_AIRCRAFT_DOTTED_PIECE_PX = 30.0;

    /**
     * Merges aircraft fragments (dotted pieces, streak pieces and dots on one line or gentle curve)
     * within one frame into a single event. Two or more collinear streak pieces become one streak;
     * components with a dotted piece, or with at least {@link CameraSettings#dottedTrailMinDots} dots
     * (never fewer than three) on a plausible trail, become a dotted trail. A lone streak with a stray
     * point, or a tiny dotted piece with one streak, is left alone. With the chance test, the dots of a
     * component must pass it as one chain to join anything; otherwise they stay single and the pieces
     * are joined only among themselves.
     */
    private List<Grouped> mergeAircraftFragments(List<Grouped> raw, ChanceAlignment chance) {
        if (!settings.dottedTrailsEnabled) return raw;
        double minSnr = settings.dottedTrailSigma;
        List<Grouped> fragments = new ArrayList<>();
        List<Grouped> rest = new ArrayList<>();
        for (Grouped g : raw) {
            boolean eligible = (g.kind == CameraEventKind.DOTTED_TRAIL || g.kind == CameraEventKind.POINT_FLASH
                    || g.kind == CameraEventKind.STREAK) && g.peakSnr >= minSnr;
            if (eligible) fragments.add(g);
            else rest.add(g);
        }
        int n = fragments.size();
        if (n < 2) return raw;
        // Edges in priority order: elongated-elongated, point-elongated, point-point. When joining
        // components that both carry an elongated direction, require compatible directions so a
        // crossing point cannot fuse two different trails.
        List<int[]> edges = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                Grouped a = fragments.get(i), b = fragments.get(j);
                boolean pointA = a.kind == CameraEventKind.POINT_FLASH;
                boolean pointB = b.kind == CameraEventKind.POINT_FLASH;
                if (pointA && pointB) {
                    if (Math.hypot(a.x - b.x, a.y - b.y) <= 55.0) edges.add(new int[]{2, i, j});
                } else if (pointA || pointB) {
                    Grouped point = pointA ? a : b;
                    Grouped piece = pointA ? b : a;
                    double distance = distancePointToSegment(point.x, point.y, piece.x1, piece.y1, piece.x2, piece.y2);
                    if (distance < 5.0 || distance > 65.0) continue;
                    double perp = Math.abs((point.x - piece.x) * Math.sin(piece.angle)
                            - (point.y - piece.y) * Math.cos(piece.angle));
                    if (perp <= 20.0) edges.add(new int[]{1, i, j});
                } else if (aircraftElongatedConnect(a, b)) {
                    edges.add(new int[]{0, i, j});
                }
            }
        }
        edges.sort((p, q) -> Integer.compare(p[0], q[0]));
        int[] parent = joinFragments(fragments, edges, true);
        // With the chance test, the pieces' own joins, for components whose dots fail it.
        int[] piecesOnly = chance != null ? joinFragments(fragments, edges, false) : null;
        Map<Integer, List<Grouped>> components = new LinkedHashMap<>();
        Map<Integer, List<Integer>> members = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            components.computeIfAbsent(root, k -> new ArrayList<>()).add(fragments.get(i));
            members.computeIfAbsent(root, k -> new ArrayList<>()).add(i);
        }
        List<Grouped> out = new ArrayList<>(rest);
        for (Map.Entry<Integer, List<Grouped>> entry : components.entrySet()) {
            List<Grouped> component = entry.getValue();
            if (component.size() == 1) {
                out.add(component.get(0));
                continue;
            }
            int pointCount = 0;
            for (Grouped g : component) if (g.kind == CameraEventKind.POINT_FLASH) pointCount++;
            boolean dotChain = pointCount >= Math.max(3, settings.dottedTrailMinDots) && pointsFormTrail(component)
                    && (chance == null || dotChainPassesChanceTest(component, pointCount, chance));
            if (chance == null || pointCount == 0 || dotChain) {
                addMergedOrParts(component, dotChain, out);
                continue;
            }
            // Dots that fail the chance test join nothing: they stay single, and the pieces join only among
            // themselves, so stray dots cannot chain the pieces of a whole frame into one event.
            Map<Integer, List<Grouped>> pieces = new LinkedHashMap<>();
            for (int i : members.get(entry.getKey())) {
                Grouped g = fragments.get(i);
                if (g.kind == CameraEventKind.POINT_FLASH) out.add(g);
                else pieces.computeIfAbsent(find(piecesOnly, i), k -> new ArrayList<>()).add(g);
            }
            for (List<Grouped> part : pieces.values()) {
                if (part.size() == 1) out.add(part.get(0));
                else addMergedOrParts(part, false, out);
            }
        }
        return out;
    }

    /**
     * Adds a component of aircraft fragments to {@code out} as one event when it has a substantial dotted piece, at
     * least two streak pieces, or a dot chain that was accepted, and as its separate parts otherwise.
     */
    private static void addMergedOrParts(List<Grouped> component, boolean dotChain, List<Grouped> out) {
        boolean goodDotted = false;
        int streakCount = 0;
        for (Grouped g : component) {
            if (g.kind == CameraEventKind.DOTTED_TRAIL && g.length >= MIN_AIRCRAFT_DOTTED_PIECE_PX) goodDotted = true;
            else if (g.kind == CameraEventKind.STREAK) streakCount++;
        }
        if (goodDotted || streakCount >= 2 || dotChain) out.add(combineAircraftFragments(component));
        else out.addAll(component);
    }

    /**
     * Joins fragments along the edges, in order, and returns the union-find parents: two parts that both have a
     * direction join only when their directions are within 22 degrees. Without {@code withPoints}, edges that touch
     * a point are left out.
     */
    private static int[] joinFragments(List<Grouped> fragments, List<int[]> edges, boolean withPoints) {
        int n = fragments.size();
        int[] parent = new int[n];
        boolean[] hasAngle = new boolean[n];
        double[] angle = new double[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
            if (fragments.get(i).kind != CameraEventKind.POINT_FLASH) {
                hasAngle[i] = true;
                angle[i] = fragments.get(i).angle;
            }
        }
        for (int[] e : edges) {
            if (!withPoints && (!hasAngleAt(fragments, e[1]) || !hasAngleAt(fragments, e[2]))) continue;
            int ra = find(parent, e[1]), rb = find(parent, e[2]);
            if (ra == rb) continue;
            if (hasAngle[ra] && hasAngle[rb]
                    && Math.abs(CameraEvent.normalizeAngle(angle[ra] - angle[rb])) > Math.toRadians(22.0)) continue;
            parent[rb] = ra;
            if (!hasAngle[ra] && hasAngle[rb]) {
                hasAngle[ra] = true;
                angle[ra] = angle[rb];
            }
        }
        return parent;
    }

    /** Returns whether the fragment at index i has a direction, that is, is not a point. */
    private static boolean hasAngleAt(List<Grouped> fragments, int i) {
        return fragments.get(i).kind != CameraEventKind.POINT_FLASH;
    }

    /** Union-find root lookup. */
    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    /** Returns whether two elongated fragments lie on the same line or gentle curve. */
    private static boolean aircraftElongatedConnect(Grouped a, Grouped b) {
        double angleDiff = Math.abs(CameraEvent.normalizeAngle(a.angle - b.angle));
        if (angleDiff > Math.toRadians(22.0)) return false;
        double perp = Math.abs((b.x - a.x) * Math.sin(a.angle) - (b.y - a.y) * Math.cos(a.angle));
        if (perp > 16.0) return false;
        return segmentGap(a, b) <= 170.0;
    }

    /** Returns whether a component of point-only fragments forms a plausible gently curved dotted trail. */
    private boolean pointsFormTrail(List<Grouped> points) {
        if (points.size() < 3) return false;
        ChainFit fit = fitChain(points);
        double median = fit.medianGap();
        if (median <= 0) return false;
        for (double gap : fit.sortedGaps()) {
            if (Math.abs(gap - median) > settings.dottedSpacingTolerance * median) return false;
        }
        return true;
    }

    /**
     * The line through a component's members: their centre, the direction of their principal axis, and the gaps
     * between their positions along it, sorted.
     */
    private record ChainFit(double centreX, double centreY, double ux, double uy, double[] sortedGaps) {
        /** The median gap along the line. */
        double medianGap() {
            return sortedGaps[sortedGaps.length / 2];
        }
    }

    /** Fits the line through a component's members, at least two of them. */
    private static ChainFit fitChain(List<Grouped> members) {
        double sx = 0, sy = 0;
        for (Grouped g : members) {
            sx += g.x;
            sy += g.y;
        }
        sx /= members.size();
        sy /= members.size();
        double sxx = 0, syy = 0, sxy = 0;
        for (Grouped g : members) {
            double dx = g.x - sx, dy = g.y - sy;
            sxx += dx * dx;
            syy += dy * dy;
            sxy += dx * dy;
        }
        double angle = 0.5 * Math.atan2(2.0 * sxy, sxx - syy);
        double ux = Math.cos(angle), uy = Math.sin(angle);
        double[] proj = new double[members.size()];
        for (int i = 0; i < proj.length; i++) proj[i] = members.get(i).x * ux + members.get(i).y * uy;
        Arrays.sort(proj);
        double[] gaps = new double[proj.length - 1];
        for (int i = 0; i < gaps.length; i++) gaps[i] = proj[i + 1] - proj[i];
        Arrays.sort(gaps);
        return new ChainFit(sx, sy, ux, uy, gaps);
    }

    /**
     * Returns whether a chain of dots that {@link #pointsFormTrail} accepts passes the chance test: its dots, the
     * median gap along its line, and the farthest any dot lies from that line (at least the search's band) as the
     * band's half-width.
     */
    private boolean dotChainPassesChanceTest(List<Grouped> component, int dots, ChanceAlignment chance) {
        ChainFit fit = fitChain(component);
        double centreX = 0, centreY = 0;
        for (Grouped g : component) {
            if (g.kind != CameraEventKind.POINT_FLASH) continue;
            centreX += g.x;
            centreY += g.y;
        }
        centreX /= dots;
        centreY /= dots;
        double halfWidth = DottedTrailSearch.LINE_HALF_WIDTH_PX;
        double halfLength = 0;
        for (Grouped g : component) {
            if (g.kind != CameraEventKind.POINT_FLASH) continue;
            double rx = g.x - fit.centreX(), ry = g.y - fit.centreY();
            halfWidth = Math.max(halfWidth, Math.abs(-rx * fit.uy() + ry * fit.ux()));
            halfLength = Math.max(halfLength, Math.hypot(g.x - centreX, g.y - centreY));
        }
        return chance.keepsLine(centreX, centreY, halfLength, dots, dots, fit.medianGap(), halfWidth,
                settings.dottedSpacingTolerance);
    }

    /** Returns the minimum distance between two line segments or points. */
    private static double segmentGap(Grouped a, Grouped b) {
        if (segmentsIntersect(a.x1, a.y1, a.x2, a.y2, b.x1, b.y1, b.x2, b.y2)) return 0.0;
        double gap = distancePointToSegment(a.x1, a.y1, b.x1, b.y1, b.x2, b.y2);
        gap = Math.min(gap, distancePointToSegment(a.x2, a.y2, b.x1, b.y1, b.x2, b.y2));
        gap = Math.min(gap, distancePointToSegment(b.x1, b.y1, a.x1, a.y1, a.x2, a.y2));
        gap = Math.min(gap, distancePointToSegment(b.x2, b.y2, a.x1, a.y1, a.x2, a.y2));
        return gap;
    }

    /** Returns the distance from a point to a line segment. */
    private static double distancePointToSegment(double px, double py, double x1, double y1, double x2, double y2) {
        double dx = x2 - x1, dy = y2 - y1;
        double len2 = dx * dx + dy * dy;
        if (len2 <= 1e-12) return Math.hypot(px - x1, py - y1);
        double t = ((px - x1) * dx + (py - y1) * dy) / len2;
        t = Math.max(0.0, Math.min(1.0, t));
        return Math.hypot(px - (x1 + t * dx), py - (y1 + t * dy));
    }

    /** Returns whether two segments cross. */
    private static boolean segmentsIntersect(double ax, double ay, double bx, double by,
                                             double cx, double cy, double dx, double dy) {
        double d1 = cross(cx, cy, dx, dy, ax, ay);
        double d2 = cross(cx, cy, dx, dy, bx, by);
        double d3 = cross(ax, ay, bx, by, cx, cy);
        double d4 = cross(ax, ay, bx, by, dx, dy);
        return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0));
    }

    /** Two-dimensional cross product of vectors AB and AC. */
    private static double cross(double ax, double ay, double bx, double by, double cx, double cy) {
        return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
    }

    /** Combines aircraft fragments into one event with principal-axis endpoints. */
    private static Grouped combineAircraftFragments(List<Grouped> parts) {
        Grouped g = new Grouped();
        g.parts = List.copyOf(parts);
        boolean hasDotted = false;
        int pointCount = 0, streakCount = 0;
        double sx = 0, sy = 0, sw = 0, peak = 0, spacingSum = 0;
        int spacingN = 0, sources = 0;
        List<double[]> samples = new ArrayList<>();
        LinkedHashSetBuilder reasons = new LinkedHashSetBuilder();
        for (Grouped p : parts) {
            g.members.addAll(p.members);
            if (p.kind == CameraEventKind.DOTTED_TRAIL) hasDotted = true;
            if (p.kind == CameraEventKind.POINT_FLASH) pointCount++;
            if (p.kind == CameraEventKind.STREAK) streakCount++;
            double w = Math.max(1.0, p.peakSnr);
            sx += p.x * w;
            sy += p.y * w;
            sw += w;
            peak = Math.max(peak, p.peakSnr);
            sources += Math.max(1, p.sourceCount);
            if (p.dottedSpacing > 0) {
                spacingSum += p.dottedSpacing;
                spacingN++;
            }
            if (!p.reason.isEmpty()) reasons.add(p.reason);
            if (p.kind == CameraEventKind.POINT_FLASH) {
                samples.add(new double[]{p.x, p.y});
            } else {
                samples.add(new double[]{p.x1, p.y1});
                samples.add(new double[]{p.x2, p.y2});
                samples.add(new double[]{p.x, p.y});
            }
        }
        g.kind = (hasDotted || (streakCount == 0 && pointCount > 0))
                ? CameraEventKind.DOTTED_TRAIL : CameraEventKind.STREAK;
        g.x = sw > 0 ? sx / sw : parts.get(0).x;
        g.y = sw > 0 ? sy / sw : parts.get(0).y;
        double sxx = 0, syy = 0, sxy = 0;
        for (double[] s : samples) {
            double dx = s[0] - g.x, dy = s[1] - g.y;
            sxx += dx * dx;
            syy += dy * dy;
            sxy += dx * dy;
        }
        double angle = 0.5 * Math.atan2(2.0 * sxy, sxx - syy);
        double ux = Math.cos(angle), uy = Math.sin(angle);
        double minP = Double.MAX_VALUE, maxP = -Double.MAX_VALUE;
        double[] minPt = null, maxPt = null;
        for (double[] s : samples) {
            double p = s[0] * ux + s[1] * uy;
            if (p < minP) {
                minP = p;
                minPt = s;
            }
            if (p > maxP) {
                maxP = p;
                maxPt = s;
            }
        }
        g.x1 = minPt[0];
        g.y1 = minPt[1];
        g.x2 = maxPt[0];
        g.y2 = maxPt[1];
        g.length = Math.hypot(g.x2 - g.x1, g.y2 - g.y1);
        g.angle = CameraEvent.normalizeAngle(Math.atan2(g.y2 - g.y1, g.x2 - g.x1));
        g.peakSnr = peak;
        g.dottedSpacing = spacingN > 0 ? spacingSum / spacingN : 0.0;
        g.sourceCount = sources;
        String base = reasons.toString();
        g.reason = (base.isEmpty() ? "" : base + "; ") + "merged from " + parts.size() + " fragments";
        return g;
    }

    /** Finds an open aircraft trail from the previous frame that this observation continues. */
    private OpenAircraftTrack findAircraftTrackToExtend(AircraftObservation obs) {
        OpenAircraftTrack best = null;
        double bestScore = Double.MAX_VALUE;
        Grouped b = obs.group;
        for (OpenAircraftTrack t : openAircraftTracks) {
            AircraftObservation last = t.last();
            if (last.frameIndex != obs.frameIndex - 1) continue;
            Grouped a = last.group;
            double angleDiff = Math.abs(CameraEvent.normalizeAngle(a.angle - b.angle));
            if (angleDiff > Math.toRadians(20.0)) continue;
            double avg = 0.5 * (a.angle + b.angle);
            double ux = Math.cos(avg), uy = Math.sin(avg);
            double rx = b.x - a.x, ry = b.y - a.y;
            double perp = Math.abs(-rx * uy + ry * ux);
            if (perp > 25.0) continue;
            double along = Math.abs(rx * ux + ry * uy);
            if (along > Math.max(a.length, b.length) + 220.0) continue;
            double gap = segmentGap(a, b);
            if (gap > 160.0) continue;
            double score = perp + angleDiff * 100.0 + gap * 0.1;
            if (score < bestScore) {
                bestScore = score;
                best = t;
            }
        }
        return best;
    }

    /** Closes aircraft trails not extended by the current frame. */
    private void closeEndedOpenAircraftTracks(int currentFrameIndex, List<CameraEvent> out) {
        List<OpenAircraftTrack> remaining = new ArrayList<>();
        for (OpenAircraftTrack t : openAircraftTracks) {
            if (t.last().frameIndex < currentFrameIndex) emitAircraftTrack(t, out);
            else remaining.add(t);
        }
        openAircraftTracks.clear();
        openAircraftTracks.addAll(remaining);
    }

    /** Closes all open aircraft trails at the end of the sequence. */
    private void closeAllOpenAircraftTracks(List<CameraEvent> out) {
        for (OpenAircraftTrack t : openAircraftTracks) emitAircraftTrack(t, out);
        openAircraftTracks.clear();
    }

    /** Converts an open aircraft trail into one single- or multi-frame dotted-trail event. */
    private void emitAircraftTrack(OpenAircraftTrack t, List<CameraEvent> out) {
        int n = t.observations.size();
        if (n == 1) {
            AircraftObservation o = t.observations.get(0);
            Grouped g = o.group;
            g.toEvent(o.frameIndex, o.timestampMillis).appendSelected(settings, out);
            return;
        }
        int[] frames = new int[n];
        for (int i = 0; i < n; i++) frames[i] = t.observations.get(i).frameIndex;
        Grouped first = t.observations.get(0).group;
        Grouped last = t.observations.get(n - 1).group;
        double dx = last.x - first.x, dy = last.y - first.y;
        double norm = Math.hypot(dx, dy);
        double ux = norm > 1e-9 ? dx / norm : Math.cos(first.angle);
        double uy = norm > 1e-9 ? dy / norm : Math.sin(first.angle);
        double minP = Double.MAX_VALUE, maxP = -Double.MAX_VALUE;
        double[] a = null, b = null;
        double peak = 0, cx = 0, cy = 0, spacingSum = 0;
        int spacingN = 0, sources = 0;
        for (AircraftObservation o : t.observations) {
            Grouped g = o.group;
            peak = Math.max(peak, g.peakSnr);
            cx += g.x;
            cy += g.y;
            sources += Math.max(1, g.sourceCount);
            if (g.dottedSpacing > 0) {
                spacingSum += g.dottedSpacing;
                spacingN++;
            }
            for (double[] e : new double[][]{{g.x1, g.y1}, {g.x2, g.y2}}) {
                double p = e[0] * ux + e[1] * uy;
                if (p < minP) {
                    minP = p;
                    a = e;
                }
                if (p > maxP) {
                    maxP = p;
                    b = e;
                }
            }
        }
        cx /= n;
        cy /= n;
        double spacing = spacingN > 0 ? spacingSum / spacingN : 0.0;
        CameraEvent event = CameraEvent.dottedTrail(frames, t.observations.getFirst().timestampMillis, a[0], a[1], b[0], b[1], cx, cy,
                peak, spacing, sources, first.reason + " (continues across frames)");
        event.measured(null, t.observations.stream().map(o -> o.group.toEvent(o.frameIndex, o.timestampMillis))
                .toList()).appendSelected(settings, out);
    }

    /** Returns whether a grouped candidate belongs to an enabled kind at its kind threshold. */
    private boolean keepGroup(Grouped g) {
        if (g.kind == CameraEventKind.STREAK) {
            double sigma = Double.MAX_VALUE;
            if (settings.streaksEnabled) sigma = Math.min(sigma, settings.streakSigma);
            if (settings.streakTracksEnabled) sigma = Math.min(sigma, settings.streakTrackSigma);
            if (sigma == Double.MAX_VALUE || g.peakSnr < sigma) return false;
            // Short streak observations may still continue into a track; they are dropped on emission
            // when no track is formed and are not counted as reportable single-frame events.
            return settings.streakTracksEnabled || g.length >= settings.minStreakLengthPx;
        }
        if (g.kind == CameraEventKind.DOTTED_TRAIL) {
            return settings.dottedTrailsEnabled && g.peakSnr >= settings.dottedTrailSigma;
        }
        return settings.pointFlashesEnabled && g.peakSnr >= settings.pointFlashSigma;
    }

    /**
     * Groups candidates in one frame into streaks, dotted trails and point flashes. With the chance test, a trail the
     * search found that fails it is dropped, and its dots stay point candidates.
     */
    private List<Grouped> groupCandidates(List<Candidate> candidates, RollingWindowBuffer.Entry target,
                                          ChanceAlignment chance) {
        List<Grouped> result = new ArrayList<>();
        List<Candidate> streaky = new ArrayList<>();
        List<Candidate> points = new ArrayList<>();
        for (Candidate c : candidates) {
            if (c.elongated) streaky.add(c);
            else points.add(c);
        }

        // Group collinear elongated candidates.
        List<Grouped> streakGroups = new ArrayList<>();
        boolean[] used = new boolean[streaky.size()];
        if (!(settings.streaksEnabled || settings.streakTracksEnabled || settings.dottedTrailsEnabled)) {
            for (int i = 0; i < streaky.size(); i++) used[i] = true;
        }
        for (int i = 0; i < streaky.size(); i++) {
            if (used[i]) continue;
            used[i] = true;
            List<Candidate> members = new ArrayList<>();
            members.add(streaky.get(i));
            boolean grew = true;
            while (grew) {
                grew = false;
                Grouped rep = buildStreak(members, target);
                for (int j = 0; j < streaky.size(); j++) {
                    if (used[j]) continue;
                    Candidate cj = streaky.get(j);
                    if (!collinear(rep, cj)) continue;
                    members.add(cj);
                    used[j] = true;
                    grew = true;
                }
            }
            Grouped g = buildStreak(members, target);
            streakGroups.add(g);
            result.add(g);
        }

        // Dotted trails from point-like candidates.
        boolean[] usedPoint = new boolean[points.size()];
        if (settings.dottedTrailsEnabled) {
            double[] px = new double[points.size()];
            double[] py = new double[points.size()];
            for (int i = 0; i < points.size(); i++) {
                px[i] = points.get(i).obj.x;
                py[i] = points.get(i).obj.y;
            }
            for (DottedTrailSearch.Trail trail : DottedTrailSearch.find(px, py, settings.dottedTrailMinDots,
                    settings.dottedSpacingTolerance)) {
                if (chance != null && !chance.keepsTrail(px, py, trail, settings.dottedSpacingTolerance)) continue;
                Grouped g = new Grouped();
                g.kind = CameraEventKind.DOTTED_TRAIL;
                for (int idx : trail.points) {
                    usedPoint[idx] = true;
                    g.members.add(points.get(idx));
                }
                finishDotted(g, trail.spacing);
                result.add(g);
            }
        }

        for (int i = 0; i < points.size(); i++) {
            if (usedPoint[i]) continue;
            Candidate c = points.get(i);
            Grouped g = new Grouped();
            g.kind = CameraEventKind.POINT_FLASH;
            g.members.add(c);
            g.x = c.obj.x;
            g.y = c.obj.y;
            g.x1 = g.x2 = g.x;
            g.y1 = g.y2 = g.y;
            g.length = 0;
            g.angle = 0;
            g.peakSnr = c.obj.peakSnr;
            g.sourceCount = 1;
            g.reason = c.reason;
            result.add(g);
        }
        return result;
    }

    /** The chance test of one frame, over its point-like candidates: the points the dotted-trail search is given. */
    private static ChanceAlignment chanceTest(List<Candidate> candidates, int width, int height) {
        int count = 0;
        for (Candidate c : candidates) if (!c.elongated) count++;
        double[] x = new double[count];
        double[] y = new double[count];
        int k = 0;
        for (Candidate c : candidates) {
            if (c.elongated) continue;
            x[k] = c.obj.x;
            y[k] = c.obj.y;
            k++;
        }
        return new ChanceAlignment(x, y, width, height);
    }

    /** Builds a streak group from one or more elongated candidates. */
    private Grouped buildStreak(List<Candidate> members, RollingWindowBuffer.Entry target) {
        Grouped g = new Grouped();
        g.kind = CameraEventKind.STREAK;
        g.members.addAll(members);
        finishLineGroup(g, 0);
        return g;
    }

    /** Fills line geometry, brightness and reason of a line-grouped event. */
    private static void finishLineGroup(Grouped g, double dottedSpacing) {
        double sx = 0, sy = 0, sw = 0;
        double peak = 0;
        double dirX = 0, dirY = 0;
        List<double[]> ends = new ArrayList<>();
        LinkedHashSetBuilder reasons = new LinkedHashSetBuilder();
        for (Candidate c : g.members) {
            double w = Math.max(1.0, c.obj.peakSnr);
            sx += c.obj.x * w;
            sy += c.obj.y * w;
            sw += w;
            peak = Math.max(peak, c.obj.peakSnr);
            double ext = Math.max(c.obj.majorExtent, c.obj.fwhm);
            if (ext < 1.0) ext = 1.0;
            double ang = c.obj.angle;
            double dx = Math.cos(ang) * ext / 2.0;
            double dy = Math.sin(ang) * ext / 2.0;
            ends.add(new double[]{c.obj.x - dx, c.obj.y - dy});
            ends.add(new double[]{c.obj.x + dx, c.obj.y + dy});
            dirX += Math.cos(ang) * w;
            dirY += Math.sin(ang) * w;
            if (!c.reason.isEmpty()) reasons.add(c.reason);
        }
        g.x = sw > 0 ? sx / sw : g.members.get(0).obj.x;
        g.y = sw > 0 ? sy / sw : g.members.get(0).obj.y;
        double norm = Math.hypot(dirX, dirY);
        if (norm < 1e-9) {
            dirX = 1;
            dirY = 0;
        } else {
            dirX /= norm;
            dirY /= norm;
        }
        double minP = Double.MAX_VALUE, maxP = -Double.MAX_VALUE;
        double[] minPt = null, maxPt = null;
        for (double[] e : ends) {
            double p = (e[0] - g.x) * dirX + (e[1] - g.y) * dirY;
            if (p < minP) {
                minP = p;
                minPt = e;
            }
            if (p > maxP) {
                maxP = p;
                maxPt = e;
            }
        }
        g.x1 = minPt[0];
        g.y1 = minPt[1];
        g.x2 = maxPt[0];
        g.y2 = maxPt[1];
        g.length = Math.hypot(g.x2 - g.x1, g.y2 - g.y1);
        g.angle = CameraEvent.normalizeAngle(Math.atan2(dirY, dirX));
        g.peakSnr = peak;
        g.dottedSpacing = dottedSpacing;
        g.sourceCount = g.members.size() > 1 ? g.members.size() : Math.max(1, g.members.get(0).obj.pixelCount > 0 ? 1 : 1);
        g.reason = reasons.toString();
    }

    /** Fills geometry of a dotted trail from its ordered dots. */
    private static void finishDotted(Grouped g, double spacing) {
        double sx = 0, sy = 0, sw = 0, peak = 0;
        double minProj = Double.MAX_VALUE, maxProj = -Double.MAX_VALUE;
        double[] first = null, last = null;
        LinkedHashSetBuilder reasons = new LinkedHashSetBuilder();
        double ux0 = 1, uy0 = 0;
        if (g.members.size() > 1) {
            Candidate a = g.members.get(0);
            Candidate b = g.members.get(g.members.size() - 1);
            double dx = b.obj.x - a.obj.x;
            double dy = b.obj.y - a.obj.y;
            double d = Math.hypot(dx, dy);
            if (d > 1e-9) {
                ux0 = dx / d;
                uy0 = dy / d;
            }
        }
        for (Candidate c : g.members) {
            double w = Math.max(1.0, c.obj.peakSnr);
            sx += c.obj.x * w;
            sy += c.obj.y * w;
            sw += w;
            peak = Math.max(peak, c.obj.peakSnr);
            double p = c.obj.x * ux0 + c.obj.y * uy0;
            if (p < minProj) {
                minProj = p;
                first = new double[]{c.obj.x, c.obj.y};
            }
            if (p > maxProj) {
                maxProj = p;
                last = new double[]{c.obj.x, c.obj.y};
            }
            if (!c.reason.isEmpty()) reasons.add(c.reason);
        }
        g.x = sw > 0 ? sx / sw : g.members.get(0).obj.x;
        g.y = sw > 0 ? sy / sw : g.members.get(0).obj.y;
        g.x1 = first[0];
        g.y1 = first[1];
        g.x2 = last[0];
        g.y2 = last[1];
        g.length = Math.hypot(g.x2 - g.x1, g.y2 - g.y1);
        g.angle = CameraEvent.normalizeAngle(Math.atan2(g.y2 - g.y1, g.x2 - g.x1));
        g.peakSnr = peak;
        g.dottedSpacing = spacing;
        g.sourceCount = g.members.size();
        g.reason = reasons.toString();
    }

    /** Small helper that joins distinct reason strings with "; ". */
    private static final class LinkedHashSetBuilder {
        private final List<String> parts = new ArrayList<>();

        void add(String s) {
            if (!parts.contains(s)) parts.add(s);
        }

        @Override
        public String toString() {
            return String.join("; ", parts);
        }
    }

    /** Returns whether a candidate lies on the line of a streak group and close enough to join it. */
    private static boolean collinear(Grouped line, Candidate c) {
        double ux = Math.cos(line.angle);
        double uy = Math.sin(line.angle);
        double rx = c.obj.x - line.x;
        double ry = c.obj.y - line.y;
        double perp = Math.abs(-rx * uy + ry * ux);
        if (perp > 8.0) return false;
        double candAngle = c.obj.angle;
        double diff = Math.abs(CameraEvent.normalizeAngle(candAngle - line.angle));
        if (diff > Math.toRadians(20)) return false;
        double along = rx * ux + ry * uy;
        double half = line.length / 2.0;
        double ext = Math.max(c.obj.majorExtent, c.obj.fwhm);
        if (along < -half - ext / 2.0 - 25.0 || along > half + ext / 2.0 + 25.0) return false;
        return true;
    }

    /**
     * Finds an open track that an observation continues, in the next frame or after one missed
     * frame (±2). The expected centre offset follows from the streak rate (length / exposure) and
     * the elapsed time, in either direction along the line; the tolerance scales with that offset
     * so a partly detected streak still links. Points use the track's line and rate.
     */
    private OpenTrack findTrackToExtend(StreakObservation obs) {
        return findTrackToExtend(obs, 2, null);
    }

    /**
     * Finds an open track to extend, allowing frames up to {@code maxFrameDiff} after its last. With the chance test
     * of the observation's frame, a dot extends only a track whose window it passes the test for.
     */
    private OpenTrack findTrackToExtend(StreakObservation obs, int maxFrameDiff, ChanceAlignment chance) {
        OpenTrack best = null;
        double bestScore = Double.MAX_VALUE;
        for (OpenTrack t : openTracks) {
            StreakObservation last = t.last();
            int frameDiff = obs.frameIndex - last.frameIndex;
            if (frameDiff < 1 || frameDiff > maxFrameDiff) continue;
            StreakObservation directional = lastDirectional(t);
            double lineAngle = directional != null ? directional.angle : obs.angle;
            double baseRate = trackRate(t);
            if (!trackCompatible(last, obs, frameDiff, baseRate, lineAngle)) continue;
            if (chance != null && !dotPassesChanceTest(last, obs, frameDiff, baseRate, obs, chance)) continue;
            double score = matchScore(last, obs, frameDiff, baseRate, lineAngle);
            if (score < bestScore) {
                bestScore = score;
                best = t;
            }
        }
        return best;
    }

    /** Returns the last observation in the track with a measured direction, or null for points only. */
    private static StreakObservation lastDirectional(OpenTrack t) {
        for (int i = t.observations.size() - 1; i >= 0; i--) {
            StreakObservation o = t.observations.get(i);
            if (o.length > 0) return o;
        }
        return null;
    }

    /** Returns the largest streak rate in pixels per second among a track's observations. */
    private static double trackRate(OpenTrack t) {
        double rate = 0.0;
        for (StreakObservation o : t.observations) rate = Math.max(rate, streakRate(o));
        return rate;
    }

    /** Farthest a continuation may lie from the track's line, in pixels. */
    private static final double TRACK_PERP_LIMIT_PX = 12.0;
    /** A continuation lies at most this many times the expected offset along the line, plus the slack below. */
    private static final double TRACK_ALONG_FACTOR = 5.0;
    /** Slack added to the farthest offset along the line, in pixels. */
    private static final double TRACK_ALONG_SLACK_PX = 30.0;
    /** A continuation lies at least this fraction of the expected offset along the line. */
    private static final double TRACK_MIN_ALONG_FRACTION = 0.45;

    /** Returns the expected offset along a track between two observations, in pixels: rate times elapsed time. */
    private static double expectedOffset(StreakObservation last, StreakObservation obs, int frameDiff, double baseRate) {
        double dt = timingSeconds(last, obs, frameDiff);
        double rate = Math.max(baseRate, Math.max(streakRate(last), streakRate(obs)));
        return rate * dt;
    }

    /**
     * Returns whether a dot joining a track passes the chance test of its frame: the window in which
     * {@link #trackCompatible} accepts it, within {@link #TRACK_PERP_LIMIT_PX} of the line and between the least and
     * the greatest offset along it in either direction, must be unlikely to hold one of the frame's candidates.
     */
    private static boolean dotPassesChanceTest(StreakObservation last, StreakObservation obs, int frameDiff,
                                               double baseRate, StreakObservation dot, ChanceAlignment chance) {
        double expected = expectedOffset(last, obs, frameDiff, baseRate);
        double greatest = TRACK_ALONG_FACTOR * expected + TRACK_ALONG_SLACK_PX;
        double least = expected > 1e-9 ? TRACK_MIN_ALONG_FRACTION * expected : 0.0;
        double area = 2.0 * (greatest - least) * 2.0 * TRACK_PERP_LIMIT_PX;
        return chance.keepsDot(dot.x, dot.y, area, greatest);
    }

    /** Returns whether two observations could belong to one track at a frame distance of 1 or 2. */
    private static boolean trackCompatible(StreakObservation last, StreakObservation obs, int frameDiff,
                                           double baseRate, double lineAngle) {
        boolean lastPoint = last.length <= 0.0;
        boolean obsPoint = obs.length <= 0.0;
        if (lastPoint && obsPoint) return false; // two points cannot form or extend a track alone
        if (!obsPoint) {
            double angleDiff = Math.abs(CameraEvent.normalizeAngle(obs.angle - lineAngle));
            if (angleDiff > Math.toRadians(20.0)) return false;
        }
        double perpAngle = (!lastPoint && !obsPoint) ? 0.5 * (last.angle + obs.angle) : lineAngle;
        double ux = Math.cos(perpAngle), uy = Math.sin(perpAngle);
        double rx = obs.x - last.x;
        double ry = obs.y - last.y;
        double perp = Math.abs(-rx * uy + ry * ux);
        if (perp > TRACK_PERP_LIMIT_PX) return false;
        ux = Math.cos(lineAngle);
        uy = Math.sin(lineAngle);
        double expected = expectedOffset(last, obs, frameDiff, baseRate);
        double tol = TRACK_ALONG_FACTOR * expected + TRACK_ALONG_SLACK_PX;
        double along = Math.abs(rx * ux + ry * uy);
        if (along > tol) return false;
        // A partly detected streak underestimates the object's speed, so a real continuation
        // rarely falls well below the expected displacement. Require at least 0.45 times it;
        // the upper limit stays generous for short bright cores and partial detections.
        if (expected > 1e-9 && along < TRACK_MIN_ALONG_FRACTION * expected) return false;
        double g1 = Math.min(Math.hypot(obs.x1 - last.x1, obs.y1 - last.y1),
                Math.hypot(obs.x1 - last.x2, obs.y1 - last.y2));
        double g2 = Math.min(Math.hypot(obs.x2 - last.x1, obs.y2 - last.y1),
                Math.hypot(obs.x2 - last.x2, obs.y2 - last.y2));
        double gap = Math.min(g1, g2);
        return gap <= tol + 2.0 * Math.max(last.length, obs.length) + 40.0;
    }

    /** Returns a preference score for a compatible pair (lower is better). */
    private static double matchScore(StreakObservation last, StreakObservation obs, int frameDiff,
                                     double baseRate, double lineAngle) {
        boolean obsPoint = obs.length <= 0.0;
        double angleDiff = obsPoint ? 0.0
                : Math.abs(CameraEvent.normalizeAngle(obs.angle - lineAngle));
        double rx = obs.x - last.x, ry = obs.y - last.y;
        boolean lastPoint = last.length <= 0.0;
        double perpAngle = (!lastPoint && !obsPoint) ? 0.5 * (last.angle + obs.angle) : lineAngle;
        double ux = Math.cos(perpAngle), uy = Math.sin(perpAngle);
        double perp = Math.abs(-rx * uy + ry * ux);
        ux = Math.cos(lineAngle);
        uy = Math.sin(lineAngle);
        double dt = timingSeconds(last, obs, frameDiff);
        double expected = Math.max(baseRate, Math.max(streakRate(last), streakRate(obs))) * dt;
        double along = Math.abs(rx * ux + ry * uy);
        return perp + angleDiff * 100.0 + Math.abs(along - expected) * 0.1;
    }

    /** Returns the streak rate in pixels per second, or 0 when length or exposure is unavailable. */
    private static double streakRate(StreakObservation o) {
        if (o.length <= 0 || o.exposureMillis <= 0) return 0.0;
        return o.length / (o.exposureMillis / 1000.0);
    }

    /** Returns elapsed seconds between two observations, falling back to frame spacing. */
    private static double timingSeconds(StreakObservation last, StreakObservation obs, int frameDiff) {
        if (last.timestampMillis > 0 && obs.timestampMillis > last.timestampMillis) {
            return (obs.timestampMillis - last.timestampMillis) / 1000.0;
        }
        double exp = Math.max(last.exposureMillis, obs.exposureMillis);
        if (exp > 0) return frameDiff * exp / 1000.0;
        return frameDiff;
    }

    /** Prepends waiting points from earlier frames to open tracks they fit. */
    private void attachPendingPointsToTracks() {
        if (pendingPoints.isEmpty() || openTracks.isEmpty()) return;
        for (java.util.Iterator<PendingPoint> it = pendingPoints.iterator(); it.hasNext(); ) {
            PendingPoint p = it.next();
            StreakObservation pointObs = new StreakObservation(p.frameIndex, p.group, p.timestampMillis, p.exposureMillis);
            OpenTrack bestTrack = null;
            double bestScore = Double.MAX_VALUE;
            for (OpenTrack t : openTracks) {
                StreakObservation first = t.observations.get(0);
                int frameDiff = first.frameIndex - p.frameIndex;
                if (frameDiff < 1 || frameDiff > 2) continue;
                StreakObservation directional = lastDirectional(t);
                double lineAngle = directional != null ? directional.angle : first.angle;
                double baseRate = trackRate(t);
                if (!trackCompatible(pointObs, first, frameDiff, baseRate, lineAngle)) continue;
                if (p.chance != null
                        && !dotPassesChanceTest(pointObs, first, frameDiff, baseRate, pointObs, p.chance)) continue;
                double score = matchScore(pointObs, first, frameDiff, baseRate, lineAngle);
                if (score < bestScore) {
                    bestScore = score;
                    bestTrack = t;
                }
            }
            if (bestTrack != null) {
                bestTrack.observations.add(0, pointObs);
                it.remove();
            }
        }
    }

    /** Closes tracks that were not extended by the current frame, emitting their events. */
    private void closeEndedOpenTracks(int currentFrameIndex, List<CameraEvent> out) {
        List<OpenTrack> remaining = new ArrayList<>();
        for (OpenTrack t : openTracks) {
            if (t.last().frameIndex < currentFrameIndex - 1) {
                emitTrack(t, out);
            } else {
                remaining.add(t);
            }
        }
        openTracks.clear();
        openTracks.addAll(remaining);
    }

    /** Closes all open tracks at the end of the sequence. */
    private void closeAllOpenTracks(List<CameraEvent> out) {
        for (OpenTrack t : openTracks) emitTrack(t, out);
        openTracks.clear();
    }

    /** Converts an open track into a streak track or single streak event. */
    private void emitTrack(OpenTrack t, List<CameraEvent> out) {
        if (t.observations.size() == 1) {
            StreakObservation o = t.observations.get(0);
            o.measurement.appendSelected(settings, out);
            return;
        }
        int n = t.observations.size();
        int[] frames = new int[n];
        for (int i = 0; i < n; i++) frames[i] = t.observations.get(i).frameIndex;
        StreakObservation first = t.observations.get(0);
        StreakObservation last = t.observations.get(n - 1);
        double dx = last.x - first.x;
        double dy = last.y - first.y;
        double norm = Math.hypot(dx, dy);
        double ux = norm > 1e-9 ? dx / norm : Math.cos(first.angle);
        double uy = norm > 1e-9 ? dy / norm : Math.sin(first.angle);
        double minP = Double.MAX_VALUE, maxP = -Double.MAX_VALUE;
        double[] a = null, b = null;
        double peak = 0, cx = 0, cy = 0, spacingSum = 0;
        int spacingN = 0, sources = 0;
        boolean dottedTrack = first.kind == CameraEventKind.DOTTED_TRAIL;
        for (StreakObservation o : t.observations) {
            peak = Math.max(peak, o.peakSnr);
            cx += o.x;
            cy += o.y;
            sources += Math.max(1, o.sourceCount);
            if (o.dottedSpacing > 0) {
                spacingSum += o.dottedSpacing;
                spacingN++;
            }
            for (double[] e : new double[][]{{o.x1, o.y1}, {o.x2, o.y2}}) {
                double p = e[0] * ux + e[1] * uy;
                if (p < minP) {
                    minP = p;
                    a = e;
                }
                if (p > maxP) {
                    maxP = p;
                    b = e;
                }
            }
        }
        cx /= n;
        cy /= n;
        String reason = first.reason + " (continues across frames)";
        CameraEvent track;
        if (dottedTrack) {
            double spacing = spacingN > 0 ? spacingSum / spacingN : 0.0;
            track = CameraEvent.dottedTrail(frames, first.timestampMillis, a[0], a[1], b[0], b[1], cx, cy, peak,
                    spacing, sources, reason);
        } else {
            track = CameraEvent.streakTrack(frames, first.timestampMillis, a[0], a[1], b[0], b[1], cx, cy, peak,
                    reason);
        }
        track.measured(null, t.observations.stream().map(o -> o.measurement).toList())
                .appendSelected(settings, out);
    }

    /** Clamps an integer to the signed short domain. */
    /**
     * Fills the rolling-median background and the target's residual from it, in bands of rows on the worker pool
     * bound to the calling thread (inline without one). Each pixel's background is the median of the window frames'
     * values shifted by their sky offsets, the mean of the two middle values rounded for an even count; excluded
     * pixels get a zero residual. The result does not depend on how the rows are split.
     *
     * @param window the window frames' pixels
     * @param offsets each window frame's sky offset from the target, subtracted from its values
     * @param target the target frame's pixels
     * @param segment the target's segment, for its excluded pixels
     * @param background receives the background, the target's size
     * @param residual receives the target minus the background, the target's size
     */
    private static void backgroundAndResidual(short[][][] window, int[] offsets, short[][] target, SegmentModel segment,
                                              short[][] background, short[][] residual) {
        int height = target.length;
        int bands = Math.min(height, 4 * WorkerPool.currentMaxWorkers());
        List<Callable<Void>> tasks = new ArrayList<>(bands);
        for (int b = 0; b < bands; b++) {
            int from = (int) ((long) height * b / bands);
            int to = (int) ((long) height * (b + 1) / bands);
            tasks.add(() -> {
                backgroundRows(from, to, window, offsets, target, segment, background, residual);
                return null;
            });
        }
        try {
            WorkerPool.invokeAll(tasks);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Rolling-median background failed.", cause);
        }
    }

    /** {@link #backgroundAndResidual} for rows {@code from} (inclusive) to {@code to} (exclusive). */
    private static void backgroundRows(int from, int to, short[][][] window, int[] offsets, short[][] target,
                                       SegmentModel segment, short[][] background, short[][] residual) {
        int n = window.length;
        int[] vals = new int[n];
        short[][] rows = new short[n][];
        for (int y = from; y < to; y++) {
            CancellationScope.check();
            for (int i = 0; i < n; i++) rows[i] = window[i][y];
            short[] targetRow = target[y];
            short[] backgroundRow = background[y];
            short[] residualRow = residual[y];
            for (int x = 0; x < targetRow.length; x++) {
                for (int i = 0; i < n; i++) vals[i] = rows[i][x] - offsets[i];
                Arrays.sort(vals, 0, n);
                int med = (n & 1) == 1 ? vals[n / 2] : (int) Math.round(0.5 * (vals[n / 2 - 1] + vals[n / 2]));
                int res = segment.isExcluded(x, y) ? 0 : targetRow[x] - med;
                backgroundRow[x] = (short) clampShort(med);
                residualRow[x] = (short) clampShort(res);
            }
        }
    }

    private static int clampShort(int v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return v;
    }

    /** Returns a simple median sky level for a frame (fallback when no screening record exists). */
    private static double skyMedianOf(short[][] pixels) {
        int[] hist = new int[65536];
        long total = 0;
        for (short[] row : pixels) {
            for (short v : row) {
                hist[v + 32768]++;
                total++;
            }
        }
        long half = total / 2;
        long cum = 0;
        for (int i = 0; i < hist.length; i++) {
            cum += hist[i];
            if (cum > half) return i - 32768;
        }
        return 0;
    }
}
