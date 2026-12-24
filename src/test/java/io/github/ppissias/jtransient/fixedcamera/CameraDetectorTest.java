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

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the fixed-camera detection pass with injected meteors, dotted trails, point
 * flashes, cosmic rays and a two-frame satellite streak.
 */
public class CameraDetectorTest {
    private static final int EVENT_FRAME = 7;

    /** Applies an injection to one frame's pixels. */
    private interface Injection {
        void paint(short[][] pixels);
    }

    /** Runs screening and detection over the synthetic sequence with per-frame injections. */
    private static List<CameraEvent> run(Map<Integer, List<Injection>> injections, CameraSettings settings) {
        CameraScreeningResult result = SyntheticFixedCamera.screening(settings);
        CameraDetector detector = new CameraDetector(result, settings);
        List<CameraEvent> events = new ArrayList<>();
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            short[][] pixels = SyntheticFixedCamera.baseFrame(k);
            List<Injection> list = injections.get(k);
            if (list != null) {
                for (Injection injection : list) injection.paint(pixels);
            }
            events.addAll(detector.accept(SyntheticFixedCamera.cameraFrame(k, pixels)));
        }
        events.addAll(detector.finish());
        return events;
    }

    /** Returns events raised on a specific frame. */
    private static List<CameraEvent> onFrame(List<CameraEvent> events, int frame) {
        List<CameraEvent> out = new ArrayList<>();
        for (CameraEvent e : events) {
            if (e.firstFrameIndex == frame || e.lastFrameIndex == frame) out.add(e);
        }
        return out;
    }

    /** A clean moving star field must not raise events. */
    @Test
    public void cleanStarFieldRaisesNoEvents() {
        List<CameraEvent> events = run(new HashMap<>(), new CameraSettings());
        assertTrue("expected no events on clean synthetic field but got " + events.size() + ": " + describe(events),
                events.isEmpty());
    }

    /** A single-frame meteor streak is grouped into one STREAK event with plausible geometry. */
    @Test
    public void injectedMeteorBecomesStreak() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 60.0, 30.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addStreak(p, line[0], line[1],
                line[2], line[3], 60.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        List<CameraEvent> frameEvents = onFrame(events, EVENT_FRAME);
        assertEquals("expected one event, got " + describe(events), 1, frameEvents.size());
        CameraEvent e = frameEvents.get(0);
        assertEquals(CameraEventKind.STREAK, e.kind);
        assertTrue(e.footprint.length > 10);
        for (int i = 1; i < e.footprint.length; i++) assertTrue(e.footprint[i] > e.footprint[i - 1]);
        assertEquals(EVENT_FRAME, e.firstFrameIndex);
        assertEquals(EVENT_FRAME, e.lastFrameIndex);
        double expectedLength = Math.hypot(line[2] - line[0], line[3] - line[1]);
        assertTrue("streak length should be near " + expectedLength + ": " + e.length,
                Math.abs(e.length - expectedLength) < 18.0);
        double expectedAngle = CameraEvent.normalizeAngle(Math.atan2(line[3] - line[1], line[2] - line[0]));
        double angleDiff = Math.abs(CameraEvent.normalizeAngle(e.angleRadians - expectedAngle));
        assertTrue("streak angle should match injection, diff=" + Math.toDegrees(angleDiff), angleDiff < Math.toRadians(12));
        double midX = 0.5 * (line[0] + line[2]);
        double midY = 0.5 * (line[1] + line[3]);
        assertTrue("streak midpoint should match injection: " + e.x + "," + e.y,
                Math.hypot(e.x - midX, e.y - midY) < 8.0);
        assertTrue("peak SNR should be high: " + e.peakSnr, e.peakSnr > 12.0);
        assertTrue("reason should mention missing neighbours: " + e.reason, e.reason.contains("missing in"));
    }

    /** An evenly spaced dotted trail is grouped and keeps its spacing and dot count. */
    @Test
    public void injectedDottedTrailIsGroupedWithSpacing() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 72.0, 28.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addDottedTrail(p, line[0], line[1],
                line[2], line[3], 5, 150.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        List<CameraEvent> frameEvents = onFrame(events, EVENT_FRAME);
        assertEquals("expected one dotted event, got " + describe(events), 1, frameEvents.size());
        CameraEvent e = frameEvents.get(0);
        assertEquals(CameraEventKind.DOTTED_TRAIL, e.kind);
        assertEquals("five dots expected", 5, e.sourceCount);
        assertTrue("spacing should be near 18 px: " + e.dottedSpacingPx,
                Math.abs(e.dottedSpacingPx - 18.0) < 2.0);
        assertTrue("trail length should be near 72 px: " + e.length, Math.abs(e.length - 72.0) < 6.0);
    }

    /** A single point flash is reported as POINT_FLASH. */
    @Test
    public void injectedPointFlashIsReported() {
        double[] point = SyntheticFixedCamera.freePoint(EVENT_FRAME, 30.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addPointFlash(p, point[0], point[1], 120.0, 1.0)));
        CameraSettings settings = new CameraSettings();
        settings.pointFlashesEnabled = true;
        List<CameraEvent> events = run(injections, settings);
        List<CameraEvent> frameEvents = onFrame(events, EVENT_FRAME);
        assertEquals("expected one point event, got " + describe(events), 1, frameEvents.size());
        CameraEvent e = frameEvents.get(0);
        assertEquals(CameraEventKind.POINT_FLASH, e.kind);
        assertTrue("position should match injection: " + e.x + "," + e.y,
                Math.hypot(e.x - point[0], e.y - point[1]) < 3.0);
        assertTrue("reason should mention missing neighbours: " + e.reason, e.reason.contains("missing in"));
    }

    /** A one-pixel cosmic ray is reported and flagged as sharper than the local star. */
    @Test
    public void sharpCosmicRayIsFlagged() {
        double[] point = SyntheticFixedCamera.freePoint(EVENT_FRAME, 30.0);
        CameraSettings settings = new CameraSettings();
        settings.sourceMinPixels = 1;
        settings.pointFlashesEnabled = true;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addHotPixel(p, (int) point[0], (int) point[1], 300.0)));
        List<CameraEvent> events = run(injections, settings);
        List<CameraEvent> frameEvents = onFrame(events, EVENT_FRAME);
        assertEquals("expected one sharp event, got " + describe(events), 1, frameEvents.size());
        CameraEvent e = frameEvents.get(0);
        assertEquals(CameraEventKind.POINT_FLASH, e.kind);
        assertTrue("reason should mention sharper than local star: " + e.reason,
                e.reason.contains("sharper than local star"));
    }

    /** A streak continuing in the next frame is linked into one STREAK_TRACK. */
    @Test
    public void satelliteStreakAcrossFramesBecomesTrack() {
        int frame = EVENT_FRAME - 1;
        double[] line = SyntheticFixedCamera.freeLine(frame, 64.0, 32.0);
        double mx = 0.5 * (line[0] + line[2]);
        double my = 0.5 * (line[1] + line[3]);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(frame, List.of(p -> SyntheticFixedCamera.addStreak(p, line[0], line[1], mx, my, 60.0, 1.0)));
        injections.put(frame + 1, List.of(p -> SyntheticFixedCamera.addStreak(p, mx, my, line[2], line[3], 60.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        CameraEvent track = null;
        for (CameraEvent e : events) {
            if (e.kind == CameraEventKind.STREAK_TRACK) track = e;
        }
        assertTrue("expected a streak track, got " + describe(events), track != null);
        assertEquals(2, track.frameIndices.length);
        assertEquals(2, track.observations.size());
        for (CameraEvent part : track.observations) {
            assertEquals(CameraEventKind.STREAK, part.kind);
            assertTrue(part.evidence.contrast() > 2);
            assertTrue(part.footprint.length > 0);
            assertTrue(part.observations.isEmpty());
        }
        List<CameraEvent> selected = new ArrayList<>();
        CameraSettings thresholds = new CameraSettings();
        track.appendSelected(thresholds, selected);
        assertEquals(List.of(track), selected);
        thresholds.streakTrackSigma = track.peakSnr + 1;
        selected.clear();
        track.appendSelected(thresholds, selected);
        assertEquals(track.observations, selected);
        assertEquals(2, run(injections, thresholds).stream().filter(e -> e.kind == CameraEventKind.STREAK).count());
        thresholds.streaksEnabled = false;
        selected.clear();
        track.appendSelected(thresholds, selected);
        assertTrue(selected.isEmpty());
        assertEquals(frame, track.frameIndices[0]);
        assertEquals(frame + 1, track.frameIndices[1]);
        double expectedLength = Math.hypot(line[2] - line[0], line[3] - line[1]);
        assertTrue("track length should be near " + expectedLength + ": " + track.length,
                Math.abs(track.length - expectedLength) < 18.0);
        assertTrue("track reason should mention continuation: " + track.reason,
                track.reason.contains("continues across frames"));
    }

    /**
     * Injection recovery near the measured baseline thresholds: a meteor at 7-8 sigma and a point
     * flash above 15 sigma are recovered, while injections below the 6-sigma extraction threshold
     * produce no event. The baseline recovery is 93-100% for 7-8 sigma meteors and 100% above
     * 15 sigma point flashes.
     */
    @Test
    public void injectionRecoveryNearThresholdMatchesBaseline() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 60.0, 30.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addStreak(p, line[0], line[1],
                line[2], line[3], 6.0, 1.0)));
        CameraSettings meteorSettings = new CameraSettings();
        meteorSettings.minStreakLengthPx = 0.0;
        List<CameraEvent> events = run(injections, meteorSettings);
        List<CameraEvent> frameEvents = onFrame(events, EVENT_FRAME);
        assertEquals("a 7-8 sigma meteor must be recovered, got " + describe(events), 1, frameEvents.size());
        assertEquals(CameraEventKind.STREAK, frameEvents.get(0).kind);

        double[] point = SyntheticFixedCamera.freePoint(EVENT_FRAME, 30.0);
        Map<Integer, List<Injection>> flashInjections = new HashMap<>();
        flashInjections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addPointFlash(p, point[0], point[1], 20.0, 1.0)));
        CameraSettings flashSettings = new CameraSettings();
        flashSettings.pointFlashesEnabled = true;
        List<CameraEvent> flashEvents = run(flashInjections, flashSettings);
        List<CameraEvent> flashFrame = onFrame(flashEvents, EVENT_FRAME);
        assertEquals("a >15 sigma point flash must be recovered, got " + describe(flashEvents), 1, flashFrame.size());
        assertEquals(CameraEventKind.POINT_FLASH, flashFrame.get(0).kind);

        Map<Integer, List<Injection>> weakInjections = new HashMap<>();
        weakInjections.put(EVENT_FRAME, List.of(
                p -> SyntheticFixedCamera.addStreak(p, line[0], line[1], line[2], line[3], 1.5, 1.0),
                p -> SyntheticFixedCamera.addPointFlash(p, point[0], point[1], 3.0, 1.0)));
        CameraSettings weakSettings = new CameraSettings();
        weakSettings.pointFlashesEnabled = true;
        List<CameraEvent> weakEvents = run(weakInjections, weakSettings);
        assertTrue("sub-threshold injections must produce no event, got " + describe(weakEvents),
                onFrame(weakEvents, EVENT_FRAME).isEmpty());
    }

    /**
     * Default settings switch off point flashes and keep streaks, streak tracks and dotted trails on
     * at 6 sigma, with a 15 px minimum streak length.
     */
    @Test
    public void defaultsControlKindsThresholdsAndMinimumLength() {
        CameraSettings defaults = new CameraSettings();
        assertTrue(defaults.streaksEnabled);
        assertEquals(6.0, defaults.streakSigma, 0.0);
        assertTrue(defaults.streakTracksEnabled);
        assertEquals(6.0, defaults.streakTrackSigma, 0.0);
        assertTrue(defaults.dottedTrailsEnabled);
        assertEquals(6.0, defaults.dottedTrailSigma, 0.0);
        assertFalse(defaults.pointFlashesEnabled);
        assertEquals(15.0, defaults.pointFlashSigma, 0.0);
        assertEquals(15.0, defaults.minStreakLengthPx, 0.0);

        double[] point = SyntheticFixedCamera.freePoint(EVENT_FRAME, 30.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addPointFlash(p, point[0], point[1], 120.0, 1.0)));
        List<CameraEvent> defaultEvents = run(injections, new CameraSettings());
        assertTrue("point flashes are off by default, got " + describe(defaultEvents),
                onFrame(defaultEvents, EVENT_FRAME).isEmpty());

        CameraSettings enabled = new CameraSettings();
        enabled.pointFlashesEnabled = true;
        List<CameraEvent> enabledEvents = run(injections, enabled);
        assertEquals("enabling point flashes should report the flash, got " + describe(enabledEvents), 1,
                onFrame(enabledEvents, EVENT_FRAME).size());
        assertEquals(CameraEventKind.POINT_FLASH, onFrame(enabledEvents, EVENT_FRAME).get(0).kind);

        CameraSettings tooHigh = new CameraSettings();
        tooHigh.pointFlashesEnabled = true;
        tooHigh.pointFlashSigma = 500.0;
        assertTrue("point flashes below their own threshold must be dropped",
                onFrame(run(injections, tooHigh), EVENT_FRAME).isEmpty());
    }

    /** Kind switches, per-kind thresholds and the minimum streak length change what is reported. */
    @Test
    public void kindOptionsChangeReportedEvents() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 60.0, 30.0);
        double[] dottedLine = SyntheticFixedCamera.freeLine(EVENT_FRAME, 72.0, 28.0);
        Map<Integer, List<Injection>> streak = new HashMap<>();
        streak.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addStreak(p, line[0], line[1],
                line[2], line[3], 60.0, 1.0)));
        CameraSettings noStreaks = new CameraSettings();
        noStreaks.streaksEnabled = false;
        assertTrue("streaks off should suppress the meteor", onFrame(run(streak, noStreaks), EVENT_FRAME).isEmpty());
        CameraSettings highSigma = new CameraSettings();
        highSigma.streakSigma = 500.0;
        assertTrue("streak threshold above the peak should suppress the meteor",
                onFrame(run(streak, highSigma), EVENT_FRAME).isEmpty());
        CameraSettings longMinimum = new CameraSettings();
        longMinimum.minStreakLengthPx = 500.0;
        assertTrue("minimum streak length above the streak should suppress it",
                onFrame(run(streak, longMinimum), EVENT_FRAME).isEmpty());

        Map<Integer, List<Injection>> dotted = new HashMap<>();
        dotted.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addDottedTrail(p, dottedLine[0], dottedLine[1],
                dottedLine[2], dottedLine[3], 5, 150.0, 1.0)));
        CameraSettings noDotted = new CameraSettings();
        noDotted.dottedTrailsEnabled = false;
        assertTrue("dotted trails off should suppress the trail", onFrame(run(dotted, noDotted), EVENT_FRAME).isEmpty());
        CameraSettings highDottedSigma = new CameraSettings();
        highDottedSigma.dottedTrailSigma = 500.0;
        assertTrue("dotted threshold above the peak should suppress the trail",
                onFrame(run(dotted, highDottedSigma), EVENT_FRAME).isEmpty());
    }

    /** Aircraft dotted pieces, a streak piece and dots on one line merge into one dotted trail. */
    @Test
    public void aircraftFragmentsInOneFrameMergeIntoTypedTrail() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 130.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(
                p -> SyntheticFixedCamera.addDottedTrail(p, line[0], line[1],
                        line[0] + ux * 44, line[1] + uy * 44, 3, 140.0, 1.0),
                p -> SyntheticFixedCamera.addStreak(p, line[0] + ux * 58, line[1] + uy * 58,
                        line[0] + ux * 104, line[1] + uy * 104, 60.0, 1.0),
                p -> SyntheticFixedCamera.addPointFlash(p, line[0] + ux * 124, line[1] + uy * 124, 130.0, 1.0)));
        CameraSettings settings = new CameraSettings();
        settings.pointFlashesEnabled = true;
        List<CameraEvent> events = run(injections, settings);
        List<CameraEvent> frameEvents = onFrame(events, EVENT_FRAME);
        assertEquals("expected one merged aircraft event, got " + describe(events), 1, frameEvents.size());
        CameraEvent e = frameEvents.get(0);
        assertEquals(CameraEventKind.DOTTED_TRAIL, e.kind);
        assertTrue("merged trail should span the fragments, length=" + e.length, e.length > 100.0);
        assertTrue("reason should mention merged fragments: " + e.reason, e.reason.contains("merged from"));
        assertTrue("source count should include fragments, got " + e.sourceCount, e.sourceCount >= 5);
    }

    /** Dots joined into a trail by the fragment merge need the same minimum as a trail found on one line. */
    @Test
    public void mergedDotsNeedTheMinimumDots() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 120.0, 30.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addDottedTrail(p, line[0], line[1],
                line[2], line[3], 4, 140.0, 1.0)));
        CameraSettings four = new CameraSettings();
        four.pointFlashesEnabled = true;
        four.dottedTrailMinDots = 4;
        List<CameraEvent> found = onFrame(run(injections, four), EVENT_FRAME);
        assertEquals("four dots make a trail when four are needed: " + describe(found), 1, found.size());
        assertEquals(CameraEventKind.DOTTED_TRAIL, found.get(0).kind);
        assertEquals(4, found.get(0).sourceCount);

        CameraSettings five = four.copy();
        five.dottedTrailMinDots = 5;
        List<CameraEvent> left = onFrame(run(injections, five), EVENT_FRAME);
        assertEquals("four dots stay four point flashes when five are needed: " + describe(left), 4, left.size());
        for (CameraEvent e : left) assertEquals(CameraEventKind.POINT_FLASH, e.kind);
    }

    /** With the chance test, a long regular line of dots stays a trail and three dots far apart do not. */
    @Test
    public void chanceTestKeepsLongTrailsAndDropsSparseOnes() {
        CameraSettings on = new CameraSettings();
        on.pointFlashesEnabled = true;
        on.dotChanceTest = true;
        CameraSettings off = on.copy();
        assertTrue("copy keeps the chance test", off.dotChanceTest);
        off.dotChanceTest = false;

        double[] longLine = SyntheticFixedCamera.freeLine(EVENT_FRAME, 210.0, 30.0);
        Map<Integer, List<Injection>> eight = new HashMap<>();
        eight.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addDottedTrail(p, longLine[0], longLine[1],
                longLine[2], longLine[3], 8, 140.0, 1.0)));
        List<CameraEvent> kept = onFrame(run(eight, on), EVENT_FRAME);
        assertEquals("eight dots 30 px apart stay a trail: " + describe(kept), 1, kept.size());
        assertEquals(CameraEventKind.DOTTED_TRAIL, kept.get(0).kind);
        assertEquals(8, kept.get(0).sourceCount);

        // Three dots 60 px apart: too far apart for the fragment merge, a trail only for the search.
        double[] shortLine = SyntheticFixedCamera.freeLine(EVENT_FRAME, 120.0, 30.0);
        Map<Integer, List<Injection>> three = new HashMap<>();
        three.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addDottedTrail(p, shortLine[0], shortLine[1],
                shortLine[2], shortLine[3], 3, 140.0, 1.0)));
        List<CameraEvent> before = onFrame(run(three, off), EVENT_FRAME);
        assertEquals("three dots make a trail without the test: " + describe(before), 1, before.size());
        assertEquals(CameraEventKind.DOTTED_TRAIL, before.get(0).kind);
        List<CameraEvent> after = onFrame(run(three, on), EVENT_FRAME);
        assertEquals("three dots far apart are point flashes with the test: " + describe(after), 3, after.size());
        for (CameraEvent e : after) assertEquals(CameraEventKind.POINT_FLASH, e.kind);
    }

    /** With the chance test, an uneven chain of dots no longer joins two streak pieces far apart into one event. */
    @Test
    public void chanceTestStopsStrayDotsJoiningPieces() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 300.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        // Positions along the line and across it: two pieces 215 px apart, with dots between them close enough to
        // link each other and the pieces, but too uneven to make a trail.
        double[][] dots = {{60, 12}, {80, -6}, {130, -2}, {150, -8}, {200, 6}};
        List<Injection> parts = new ArrayList<>();
        parts.add(p -> SyntheticFixedCamera.addStreak(p, line[0], line[1], line[0] + ux * 40, line[1] + uy * 40,
                60.0, 1.0));
        parts.add(p -> SyntheticFixedCamera.addStreak(p, line[0] + ux * 255, line[1] + uy * 255,
                line[0] + ux * 295, line[1] + uy * 295, 60.0, 1.0));
        for (double[] d : dots) {
            double x = line[0] + ux * d[0] - uy * d[1];
            double y = line[1] + uy * d[0] + ux * d[1];
            parts.add(p -> SyntheticFixedCamera.addPointFlash(p, x, y, 140.0, 1.0));
        }
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, parts);
        CameraSettings off = new CameraSettings();
        off.pointFlashesEnabled = true;
        List<CameraEvent> joined = onFrame(run(injections, off), EVENT_FRAME);
        assertEquals("without the test the dots join the pieces into one event: " + describe(joined), 1, joined.size());

        CameraSettings on = off.copy();
        on.dotChanceTest = true;
        List<CameraEvent> apart = onFrame(run(injections, on), EVENT_FRAME);
        int streaks = 0, points = 0;
        for (CameraEvent e : apart) {
            if (e.kind == CameraEventKind.STREAK) streaks++;
            if (e.kind == CameraEventKind.POINT_FLASH) points++;
        }
        assertEquals("with the test the pieces stay apart: " + describe(apart), 2, streaks);
        assertEquals("and the dots stay single: " + describe(apart), 5, points);
        assertEquals(describe(apart), 7, apart.size());
    }

    /** A row of stars that the search takes for a dotted trail and joins to a meteor does not take it away. */
    @Test
    public void starsJoinedToATrailDoNotTakeItAway() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 150.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        // The dots move with the stars and are seen in three frames only, as faint stars near the limit are.
        for (int k = EVENT_FRAME - 1; k <= EVENT_FRAME + 1; k++) {
            double seconds = (k - EVENT_FRAME) * SyntheticFixedCamera.DT_MILLIS / 1000.0;
            List<Injection> stars = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                double[] p = SyntheticFixedCamera.TRUE_MODEL.predict(line[0] + ux * 14 * i, line[1] + uy * 14 * i, seconds);
                stars.add(pixels -> SyntheticFixedCamera.addPointFlash(pixels, p[0], p[1], 140.0, 1.0));
            }
            injections.put(k, stars);
        }
        List<CameraEvent> alone = onFrame(run(injections, new CameraSettings()), EVENT_FRAME);
        assertTrue("the row of stars alone is no event: " + describe(alone), alone.isEmpty());

        injections.get(EVENT_FRAME).add(pixels -> SyntheticFixedCamera.addStreak(pixels, line[0] + ux * 85,
                line[1] + uy * 85, line[0] + ux * 145, line[1] + uy * 145, 60.0, 1.0));
        List<CameraEvent> events = onFrame(run(injections, new CameraSettings()), EVENT_FRAME);
        assertEquals("the meteor stays, without the stars: " + describe(events), 1, events.size());
        assertEquals(CameraEventKind.STREAK, events.get(0).kind);
        assertTrue("length " + events.get(0).length, events.get(0).length < 80);
    }

    /** Sources of a frame with a bent line of the given brightness profile width, on noise. */
    private static CameraSourceExtractor.Source bentLine(double sigma, double bow, boolean star) {
        int width = SyntheticFixedCamera.WIDTH, height = SyntheticFixedCamera.HEIGHT;
        java.util.Random random = new java.util.Random(3);
        double[][] light = new double[height][width];
        for (int k = 0; k <= 320; k++) {
            double t = k / 320.0, cx = 120 + 160 * t, cy = 150 + 4 * bow * t * (1 - t);
            for (int y = (int) (cy - 5 * sigma); y <= cy + 5 * sigma; y++) {
                for (int x = (int) (cx - 5 * sigma); x <= cx + 5 * sigma; x++) {
                    double d = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                    light[y][x] = Math.max(light[y][x], 400 * Math.exp(-d / (2 * sigma * sigma)));
                }
            }
        }
        short[][] residual = new short[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double d = (x - 160) * (x - 160) + (y - 162) * (y - 162);
                double beside = star ? 3000 * Math.exp(-d / 6) : 0;
                residual[y][x] = (short) Math.round(light[y][x] + beside + random.nextGaussian() * 10);
            }
        }
        boolean[][] none = new boolean[height][width];
        return CameraSourceExtractor.extract(residual, new SegmentModel(0, 1, width, height, null, null, none, none), 6, 3,
                CameraSourceExtractor.SMOOTHING_SIGMA).sources.stream()
                .max(java.util.Comparator.comparingInt(s -> s.pixelCount)).orElseThrow();
    }

    /** The width of a long trail is measured along its way: a bend and a touching star do not make it broad. */
    @Test
    public void bentTrailIsNotTakenForABroadPatch() {
        CameraSourceExtractor.Source bent = bentLine(1.0, 9, true);
        assertTrue("the whole trail " + bent.majorExtent, bent.majorExtent > 150);
        assertTrue("its bend makes it broad " + bent.fwhmMinor, bent.fwhmMinor > 4.25);
        assertTrue("width along the way " + bent.ridgeWidth, bent.ridgeWidth < 4.25);
        assertTrue("sharpness along the way " + bent.ridgeSharpness, bent.ridgeSharpness >= 1.45);

        CameraSourceExtractor.Source cloud = bentLine(5, 0, false);
        assertTrue("a band of cloud stays broad " + cloud.ridgeWidth, cloud.ridgeWidth > 4.25);
        assertTrue("and soft " + cloud.ridgeSharpness, cloud.ridgeSharpness < 1.45);
    }

    /** A bent trail across the frame is found, as one through a fisheye lens is. */
    @Test
    public void bentTrailIsFound() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 170.0, 20.0);
        double dx = line[2] - line[0], dy = line[3] - line[1], length = Math.hypot(dx, dy);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> {
            double[] at = null;
            for (int k = 0; k <= 16; k++) {
                double t = k / 16.0, bow = 40 * t * (1 - t);
                double[] to = {line[0] + dx * t - dy / length * bow, line[1] + dy * t + dx / length * bow};
                if (at != null) SyntheticFixedCamera.addStreak(p, at[0], at[1], to[0], to[1], 150.0, 1.0);
                at = to;
            }
        }));
        List<CameraEvent> found = run(injections, new CameraSettings()).stream()
                .filter(e -> e.length > 0.8 * length).toList();
        assertEquals("one event as long as the trail", 1, found.size());
        TrailEvidence evidence = found.get(0).evidence;
        assertTrue("measured along the bend: " + evidence, evidence.contrast() > 5 && evidence.newLight() > 0.8);
    }

    /** What the stars of a crowded sky leave behind does not raise the noise that trails are measured against. */
    @Test
    public void crowdedSkyIsLeftOutOfTheNoise() {
        int width = SyntheticFixedCamera.WIDTH, height = SyntheticFixedCamera.HEIGHT;
        java.util.Random random = new java.util.Random(3);
        short[][] residual = new short[height][width];
        boolean[][] none = new boolean[height][width], crowded = new boolean[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                crowded[y][x] = x >= width / 2;
                residual[y][x] = (short) Math.round(random.nextGaussian() * (crowded[y][x] ? 40 : 10));
            }
        }
        double all = noise(residual, new SegmentModel(0, 1, width, height, null, null, none, none));
        double quiet = noise(residual, new SegmentModel(0, 1, width, height, null, null, none, none, crowded));
        assertTrue("noise of all sky " + all + ", of quiet sky " + quiet, quiet < 0.7 * all);
        // Without enough quiet sky the whole sky counts.
        for (boolean[] row : crowded) java.util.Arrays.fill(row, true);
        assertEquals(all, noise(residual, new SegmentModel(0, 1, width, height, null, null, none, none, crowded)), 1e-9);
    }

    private static double noise(short[][] residual, SegmentModel segment) {
        return CameraSourceExtractor.extract(residual, segment, 50, 3, CameraSourceExtractor.SMOOTHING_SIGMA).sigma;
    }

    /** An aircraft trail in consecutive frames merges into one multi-frame dotted trail. */
    @Test
    public void aircraftFragmentsAcrossConsecutiveFramesMergeIntoOneEvent() {
        int frame = EVENT_FRAME - 2;
        double[] line = SyntheticFixedCamera.freeLine(frame, 150.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(frame, List.of(
                p -> SyntheticFixedCamera.addDottedTrail(p, line[0], line[1],
                        line[0] + ux * 42, line[1] + uy * 42, 3, 140.0, 1.0),
                p -> SyntheticFixedCamera.addStreak(p, line[0] + ux * 56, line[1] + uy * 56,
                        line[0] + ux * 100, line[1] + uy * 100, 60.0, 1.0)));
        injections.put(frame + 1, List.of(
                p -> SyntheticFixedCamera.addDottedTrail(p, line[0] + ux * 50, line[1] + uy * 50,
                        line[0] + ux * 92, line[1] + uy * 92, 3, 140.0, 1.0),
                p -> SyntheticFixedCamera.addStreak(p, line[0] + ux * 108, line[1] + uy * 108,
                        line[0] + ux * 148, line[1] + uy * 148, 60.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        List<CameraEvent> aircraft = new ArrayList<>();
        for (CameraEvent e : events) {
            if (e.kind == CameraEventKind.DOTTED_TRAIL) aircraft.add(e);
        }
        assertEquals("expected one multi-frame aircraft event, got " + describe(events), 1, aircraft.size());
        CameraEvent e = aircraft.get(0);
        assertEquals(2, e.frameIndices.length);
        assertEquals(frame, e.frameIndices[0]);
        assertEquals(frame + 1, e.frameIndices[1]);
        assertTrue("reason should mention continuation: " + e.reason,
                e.reason.contains("continues across frames"));
    }

    /** Timing-based linking joins partly detected streaks across one frame at a consistent rate. */
    @Test
    public void timingLinksPartlyDetectedStreaksAlongLine() {
        int frame = EVENT_FRAME - 2;
        double[] line = SyntheticFixedCamera.freeLine(frame, 170.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        double ax = line[0] + ux * 20, ay = line[1] + uy * 20;
        double bx = line[0] + ux * 150, by = line[1] + uy * 150;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(frame, List.of(p -> SyntheticFixedCamera.addStreak(p,
                ax - ux * 20, ay - uy * 20, ax + ux * 20, ay + uy * 20, 60.0, 1.0)));
        injections.put(frame + 1, List.of(p -> SyntheticFixedCamera.addStreak(p,
                bx - ux * 20, by - uy * 20, bx + ux * 20, by + uy * 20, 60.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        CameraEvent track = null;
        for (CameraEvent e : events) if (e.kind == CameraEventKind.STREAK_TRACK) track = e;
        assertTrue("partly detected streaks at a consistent rate should link, got " + describe(events), track != null);
        assertEquals(2, track.frameIndices.length);
        assertEquals(frame, track.frameIndices[0]);
        assertEquals(frame + 1, track.frameIndices[1]);
    }

    /** A streak at nearly the same place in the next frame is not a continuation. */
    @Test
    public void stationaryStreakPairDoesNotLink() {
        int frame = EVENT_FRAME - 2;
        double[] line = SyntheticFixedCamera.freeLine(frame, 130.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        double ax = line[0] + ux * 20, ay = line[1] + uy * 20;
        double bx = ax + ux * 2.0, by = ay + uy * 2.0;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(frame, List.of(p -> SyntheticFixedCamera.addStreak(p,
                ax - ux * 20, ay - uy * 20, ax + ux * 20, ay + uy * 20, 60.0, 1.0)));
        injections.put(frame + 1, List.of(p -> SyntheticFixedCamera.addStreak(p,
                bx - ux * 20, by - uy * 20, bx + ux * 20, by + uy * 20, 60.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        for (CameraEvent e : events) {
            assertFalse("nearly stationary streaks must stay single-frame, got " + describe(events),
                    e.kind == CameraEventKind.STREAK_TRACK);
        }
        int streaks = 0;
        for (CameraEvent e : events) if (e.kind == CameraEventKind.STREAK) streaks++;
        assertEquals("expected two single-frame streaks, got " + describe(events), 2, streaks);
    }

    /** A sub-threshold point before a streak joins its track and is never emitted alone. */
    @Test
    public void subThresholdPointBeforeStreakJoinsTrack() {
        int frame = EVENT_FRAME - 2;
        double[] line = SyntheticFixedCamera.freeLine(frame, 120.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        double cx = line[0] + ux * 60, cy = line[1] + uy * 60;
        double px = cx - ux * 40, py = cy - uy * 40;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(frame, List.of(p -> SyntheticFixedCamera.addStreak(p,
                cx - ux * 20, cy - uy * 20, cx + ux * 20, cy + uy * 20, 60.0, 1.0)));
        injections.put(frame + 1, List.of(p -> SyntheticFixedCamera.addPointFlash(p, px + ux * 80, py + uy * 80,
                12.0, 1.0)));
        CameraSettings settings = new CameraSettings();
        List<CameraEvent> events = run(injections, settings);
        CameraEvent track = null;
        for (CameraEvent e : events) {
            if (e.kind == CameraEventKind.POINT_FLASH) throw new AssertionError("sub-threshold point alone: " + describe(events));
            if (e.kind == CameraEventKind.STREAK_TRACK) track = e;
        }
        assertTrue("point after streak on its line should join the track, got " + describe(events), track != null);
        assertEquals(2, track.frameIndices.length);
    }

    /** A point in the frame before a streak joins its track as a member. */
    @Test
    public void pointBeforeStreakBecomesTrackMember() {
        int frame = EVENT_FRAME - 2;
        double[] line = SyntheticFixedCamera.freeLine(frame, 120.0, 30.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len, uy = (line[3] - line[1]) / len;
        double cx = line[0] + ux * 60, cy = line[1] + uy * 60;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(frame, List.of(p -> SyntheticFixedCamera.addStreak(p,
                cx - ux * 20, cy - uy * 20, cx + ux * 20, cy + uy * 20, 60.0, 1.0)));
        injections.put(frame - 1, List.of(p -> SyntheticFixedCamera.addPointFlash(p, cx - ux * 40, cy - uy * 40,
                12.0, 1.0)));
        List<CameraEvent> events = run(injections, new CameraSettings());
        CameraEvent track = null;
        for (CameraEvent e : events) {
            if (e.kind == CameraEventKind.POINT_FLASH) throw new AssertionError("point alone: " + describe(events));
            if (e.kind == CameraEventKind.STREAK_TRACK) track = e;
        }
        assertTrue("point before streak on its line should join the track, got " + describe(events), track != null);
        assertEquals(2, track.frameIndices.length);
        assertEquals(frame - 1, track.frameIndices[0]);
        assertEquals(frame, track.frameIndices[1]);
    }

    /** The public retention API reports buffered frames and releases them on finish. */
    @Test
    public void detectorReportsRetainedFramesAndReleasesOnFinish() {
        CameraSettings settings = new CameraSettings();
        CameraScreeningResult result = SyntheticFixedCamera.screening(settings);
        CameraDetector detector = new CameraDetector(result, settings);
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            detector.accept(SyntheticFixedCamera.cameraFrame(k, SyntheticFixedCamera.baseFrame(k)));
        }
        assertTrue("newest pending frame should be retained", detector.isRetained(SyntheticFixedCamera.FRAME_COUNT - 1));
        assertTrue("buffer should hold frames", detector.bufferedFrameCount() > 0);
        boolean foundLast = false;
        for (int fi : detector.retainedFrameIndices()) {
            if (fi == SyntheticFixedCamera.FRAME_COUNT - 1) foundLast = true;
        }
        assertTrue("retained indices should list the newest pending frame", foundLast);
        detector.finish();
        assertEquals("finish should release every borrowed frame", 0, detector.bufferedFrameCount());
        assertEquals(0, detector.retainedFrameIndices().length);
        assertTrue("no frame should be retained after finish", !detector.isRetained(SyntheticFixedCamera.FRAME_COUNT - 1));
    }

    /** Exceeding the per-frame event cap drops the frame's events and records it. */
    @Test
    public void tooManyEventsCapRecordsFrame() {
        double[] line = SyntheticFixedCamera.freeLine(EVENT_FRAME, 70.0, 28.0);
        double len = Math.hypot(line[2] - line[0], line[3] - line[1]);
        double ux = (line[2] - line[0]) / len;
        double uy = (line[3] - line[1]) / len;
        CameraSettings settings = new CameraSettings();
        settings.maxEventsPerFrame = 2;
        settings.pointFlashesEnabled = true;
        Map<Integer, List<Injection>> injections = new HashMap<>();
        List<Injection> list = new ArrayList<>();
        // Three isolated flashes with irregular spacings (15 and 45 px) so they stay separate events.
        for (double along : new double[]{0.0, 15.0, 60.0}) {
            double fx = line[0] + ux * along;
            double fy = line[1] + uy * along;
            list.add(px -> SyntheticFixedCamera.addPointFlash(px, fx, fy, 150.0, 1.0));
        }
        injections.put(EVENT_FRAME, list);
        CameraScreeningResult result = SyntheticFixedCamera.screening(settings);
        CameraDetector detector = new CameraDetector(result, settings);
        List<CameraEvent> events = new ArrayList<>();
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            short[][] pixels = SyntheticFixedCamera.baseFrame(k);
            List<Injection> frameInj = injections.get(k);
            if (frameInj != null) {
                for (Injection injection : frameInj) injection.paint(pixels);
            }
            events.addAll(detector.accept(SyntheticFixedCamera.cameraFrame(k, pixels)));
        }
        events.addAll(detector.finish());
        assertTrue("frame should be marked as capped: " + detector.tooManyEventsFrames(),
                detector.tooManyEventsFrames().contains(EVENT_FRAME));
        assertTrue("no events should be emitted from capped frame: " + describe(events),
                onFrame(events, EVENT_FRAME).isEmpty());
        assertFalse("clean frames should not be capped: " + detector.tooManyEventsFrames(),
                detector.tooManyEventsFrames().contains(EVENT_FRAME - 1));
    }

    /**
     * The rolling median spread over a worker pool gives the same residuals and events as on the calling thread
     * alone: the rows are split into bands, but each pixel's median is the same.
     */
    @Test
    public void workerPoolGivesTheSameResidualsAndEvents() {
        double[] meteor = SyntheticFixedCamera.freeLine(EVENT_FRAME, 60.0, 30.0);
        double[] point = SyntheticFixedCamera.freePoint(EVENT_FRAME + 2, 20.0);
        Map<Integer, List<Injection>> injections = new HashMap<>();
        injections.put(EVENT_FRAME, List.of(p -> SyntheticFixedCamera.addStreak(p, meteor[0], meteor[1], meteor[2],
                meteor[3], 60.0, 1.0)));
        injections.put(EVENT_FRAME + 2, List.of(p -> SyntheticFixedCamera.addStreak(p, point[0], point[1], point[0],
                point[1], 80.0, 1.0)));
        CameraSettings settings = new CameraSettings();
        settings.pointFlashesEnabled = true;
        List<short[][]> alone = new ArrayList<>();
        String aloneEvents = describe(runRecording(injections, settings, alone));
        List<short[][]> pooled = new ArrayList<>();
        String pooledEvents;
        try (io.github.ppissias.jtransient.execution.WorkerPool pool = new io.github.ppissias.jtransient.execution.WorkerPool(4)) {
            try (io.github.ppissias.jtransient.execution.WorkerPool.Scope scope = pool.open()) {
                assertEquals(4, pool.limitWork(SyntheticFixedCamera.HEIGHT, SyntheticFixedCamera.WIDTH));
                pooledEvents = describe(runRecording(injections, settings, pooled));
            }
        }
        assertFalse(aloneEvents.isEmpty());
        assertEquals(aloneEvents, pooledEvents);
        assertEquals(alone.size(), pooled.size());
        for (int i = 0; i < alone.size(); i++) {
            assertTrue("residual " + i + " differs", java.util.Arrays.deepEquals(alone.get(i), pooled.get(i)));
        }
    }

    /** {@link #run} keeping a copy of each negated residual the detector hands to its listener. */
    private static List<CameraEvent> runRecording(Map<Integer, List<Injection>> injections, CameraSettings settings,
                                                  List<short[][]> residuals) {
        CameraScreeningResult result = SyntheticFixedCamera.screening(settings);
        CameraDetector detector = new CameraDetector(result, settings);
        detector.setResidualListener((frame, negated) -> {
            short[][] copy = new short[negated.length][];
            for (int y = 0; y < negated.length; y++) copy[y] = negated[y].clone();
            residuals.add(copy);
        });
        List<CameraEvent> events = new ArrayList<>();
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            short[][] pixels = SyntheticFixedCamera.baseFrame(k);
            List<Injection> list = injections.get(k);
            if (list != null) {
                for (Injection injection : list) injection.paint(pixels);
            }
            events.addAll(detector.accept(SyntheticFixedCamera.cameraFrame(k, pixels)));
        }
        events.addAll(detector.finish());
        return events;
    }

    /** Returns a compact description of a list of events. */
    private static String describe(List<CameraEvent> events) {
        StringBuilder sb = new StringBuilder();
        for (CameraEvent e : events) {
            sb.append('[').append(e.kind).append(" f=").append(e.firstFrameIndex)
                    .append(" x=").append(String.format(java.util.Locale.ROOT, "%.1f,%.1f", e.x, e.y))
                    .append(" len=").append(String.format(java.util.Locale.ROOT, "%.1f", e.length))
                    .append(" snr=").append(String.format(java.util.Locale.ROOT, "%.1f", e.peakSnr))
                    .append(" src=").append(e.sourceCount).append(" '").append(e.reason).append("'] ");
        }
        return sb.toString();
    }

    /** The residual listener receives each target frame's negated residual with excluded pixels zero. */
    @Test
    public void residualListenerReceivesNegatedResiduals() {
        CameraSettings settings = new CameraSettings();
        CameraScreeningResult result = SyntheticFixedCamera.screening(settings);
        CameraDetector detector = new CameraDetector(result, settings);
        List<Integer> frames = new ArrayList<>();
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            detector.setResidualListener((frame, negated) -> frames.add(frame.frameIndex));
            detector.accept(SyntheticFixedCamera.cameraFrame(k, SyntheticFixedCamera.baseFrame(k)));
        }
        detector.finish();
        assertTrue("listener should see target frames, got " + frames.size(), frames.size() >= SyntheticFixedCamera.FRAME_COUNT - 2);
        assertTrue(frames.contains(0));
    }
}
