/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 */
package io.github.ppissias.jtransient.fixedcamera;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.*;

/** Pixel evidence uses only neighbours of the same camera segment, without erasing unusual trails. */
public class TrailEvidenceTest {
    /** A plain segment sharing the synthetic sky's star width, without predicted motion. */
    private static SegmentModel segment() {
        SegmentModel sky = SyntheticFixedCamera.screening(new CameraSettings()).segmentFor(7);
        return new SegmentModel(0, 14, 400, 300, null, sky.starShapeModel,
                new boolean[300][400], new boolean[300][400]);
    }

    /** Wraps caller-owned pixels in a test exposure. */
    private static RollingWindowBuffer.Entry frame(int index, SegmentModel segment, short[][] pixels) {
        return new RollingWindowBuffer.Entry(SyntheticFixedCamera.cameraFrame(index, pixels), segment,
                index * 40000L, 0, null, true);
    }

    /** The short central core alone cannot establish that a line extends into the surrounding sky. */
    @Test
    public void shortCoreAndExtendedLine() {
        SegmentModel s = segment();
        short[][] a = new short[300][400];
        java.util.Arrays.fill(a[100], 90, 111, (short) 100);
        CameraEvent line = CameraEvent.streak(7, 0, 90, 100, 110, 100, 100, 100, 30, 1, "");
        assertEquals(0, TrailEvidence.measure(line, frame(7, s, a), null, null, List.of()).extensionContrast(), 0);
        java.util.Arrays.fill(a[100], 75, 126, (short) 100);
        assertTrue(TrailEvidence.measure(line, frame(7, s, a), null, null, List.of()).extensionContrast() > 2);
    }

    /** Two peaks on either side of an empty centre must survive a small positional error. */
    @Test
    public void repeatedBlend() {
        SegmentModel s = segment();
        short[][] a = new short[300][400], b = new short[300][400];
        a[100][95] = a[100][105] = 100;
        b[102][96] = b[102][106] = 100;
        CameraEvent line = CameraEvent.streak(7, 0, 90, 100, 110, 100, 100, 100, 30, 1, "");
        TrailEvidence check = TrailEvidence.measure(line, frame(7, s, a), frame(6, s, b), null, List.of());
        assertTrue(check.recurringPeaks());
        assertNull(check.next());
        b[102][106] = 0;
        assertFalse(TrailEvidence.measure(line, frame(7, s, a), frame(6, s, b), null, List.of()).recurringPeaks());
    }

    /** Two repeat exposures veto a blend, unless the target contains an independent continuous ridge. */
    @Test
    public void rejectOnlyConfirmedRepeats() {
        SegmentModel s = segment();
        short[][] a = new short[300][400], b = new short[300][400];
        a[100][95] = a[100][105] = 100;
        b[102][96] = b[102][106] = 100;
        var line = CameraEvent.streak(7, 0, 90, 100, 110, 100, 100, 100, 30, 1, "");
        var target = frame(7, s, a);
        var before = frame(6, s, b);
        var after = frame(8, s, b);
        assertFalse(TrailEvidence.assess(line, target, before, null, List.of(), List.of(),
                List.of(before, frame(9, segment(), b))).recurringPattern());
        assertTrue(TrailEvidence.assess(line, target, before, after, List.of(), List.of(), List.of()).recurringPattern());
        assertTrue(TrailEvidence.assess(line, target, null, after, List.of(), List.of(),
                List.of(frame(5, s, b))).recurringPattern());
        java.util.Arrays.fill(a[100], 90, 111, (short) 100);
        assertFalse(TrailEvidence.assess(line, target, before, after, List.of(), List.of(), List.of()).recurringPattern());
    }

    /** Repeated dot patterns in a moving star field use the prediction for each dot, not the group centre. */
    @Test
    public void dotsFollowTheSky() {
        SegmentModel blank = segment();
        MotionModel model = SyntheticFixedCamera.TRUE_MODEL;
        SegmentModel s = new SegmentModel(0, 14, 400, 300, model, blank.starShapeModel,
                blank.hotPixelMask, blank.foregroundMask);
        short[][] a = new short[300][400], b = new short[300][400];
        List<CameraSourceExtractor.Source> dots = new ArrayList<>();
        for (int x : new int[]{95, 115, 135}) {
            a[100][x] = 100;
            double[] p = model.predict(x, 100, 40);
            b[(int) Math.round(p[1])][(int) Math.round(p[0])] = 90;
            dots.add(new CameraSourceExtractor.Source(x, 100, 100, 10, 3, 3, 1, 0, 4, 4, 9, 2));
        }
        CameraEvent line = CameraEvent.dottedTrail(7, 0, 95, 100, 135, 100, 115, 100, 10, 20, 3, "");
        assertTrue(TrailEvidence.measure(line, frame(7, s, a), null, frame(8, s, b), dots).recurringPeaks());
        short[][] c = new short[300][400];
        for (var dot : dots) {
            double[] p = model.predict(dot.x, dot.y, -40);
            c[(int) Math.round(p[1])][(int) Math.round(p[0])] = 90;
        }
        assertTrue(TrailEvidence.assess(line, frame(7, s, a), frame(6, s, c), frame(8, s, b),
                dots, List.of(), List.of()).recurringPattern());
        assertFalse(TrailEvidence.measure(line, frame(7, s, a), null,
                frame(8, s, new short[300][400]), dots).recurringPeaks());
    }

    /** Background stars recover a shared motion error outside the two-pixel peak search. */
    @Test
    public void nearbyStarsRefineMotionInAnotherExposure() {
        SegmentModel blank = segment();
        MotionModel model = SyntheticFixedCamera.TRUE_MODEL;
        SegmentModel s = new SegmentModel(0, 14, 400, 300, model, blank.starShapeModel,
                blank.hotPixelMask, blank.foregroundMask);
        short[][] a = new short[300][400], b = new short[300][400];
        List<CameraSourceExtractor.Source> field = new ArrayList<>();
        for (int x : new int[]{45, 70, 95, 105, 150, 200}) {
            a[100][x] = 100;
            double[] p = model.predict(x, 100, 80);
            b[(int) Math.round(p[1])][(int) Math.round(p[0]) + 4] = 100;
            field.add(new CameraSourceExtractor.Source(x, 100, 100, 10, 3, 3, 1, 0, 4, 4, 9, 2));
        }
        CameraEvent line = CameraEvent.streak(7, 0, 90, 100, 110, 100, 100, 100, 30, 1, "");
        var other = List.of(frame(9, s, b));
        assertFalse(TrailEvidence.measure(line, frame(7, s, a), null, null, List.of(), List.of(), other).recurringPeaks());
        assertTrue(TrailEvidence.measure(line, frame(7, s, a), null, null, List.of(), field, other).recurringPeaks());
    }

    /** A persistent step is an edge, a temporary narrow ridge is supported, and unrelated neighbours are skipped. */
    @Test
    public void edgeAndMissingNeighbour() {
        SegmentModel s = segment();
        short[][] a = new short[300][400];
        for (int y = 100; y < 300; y++) java.util.Arrays.fill(a[y], (short) 100);
        CameraEvent line = CameraEvent.streak(7, 0, 50, 100, 150, 100, 100, 100, 20, 1, "");
        TrailEvidence edge = TrailEvidence.measure(line, frame(7, s, a), frame(6, s, a), null, List.of());
        assertTrue(edge.nearForeground());
        assertTrue(edge.contrast() <= 0);
        short[][] ridge = new short[300][400];
        java.util.Arrays.fill(ridge[100], (short) 100);
        TrailEvidence bright = TrailEvidence.measure(line, frame(7, s, ridge), frame(6, segment(), a), null, List.of());
        assertTrue(bright.contrast() > 2);
        assertNull(bright.previous());
        assertFalse(bright.nearForeground());
    }

    /** An accepted streak can be recovered independently. Neither points nor too-short pieces leak out. */
    @Test
    public void recoverOnlyEligibleSpans() {
        CameraEvent streak = CameraEvent.streak(26, 20, 5, 1, 120, 1, 62, 1, 8.16, 1, "");
        CameraEvent track = CameraEvent.streakTrack(new int[]{25, 26, 27}, 10, 0, 1, 130, 1, 65, 1, 8.16, "")
                .measured(null, List.of(CameraEvent.pointFlash(25, 10, 0, 1, 8, "", true), streak,
                        CameraEvent.streak(27, 30, 122, 1, 130, 1, 126, 1, 8, 1, "")));
        CameraSettings s = new CameraSettings();
        s.streakTrackSigma = 15;
        s.pointFlashesEnabled = true;
        s.pointFlashSigma = 6;
        List<CameraEvent> selected = new ArrayList<>();
        track.appendSelected(s, selected);
        assertEquals(List.of(streak), selected);
    }
}
