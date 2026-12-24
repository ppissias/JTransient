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

    /** Frames of a sky whose stars move with the model, for the frames next to the target. */
    private static List<RollingWindowBuffer.Entry> movingSky(SegmentModel s, int[][] stars, int... frames) {
        List<RollingWindowBuffer.Entry> out = new ArrayList<>();
        for (int k : frames) {
            short[][] p = new short[300][400];
            for (int[] star : stars) {
                double[] at = SyntheticFixedCamera.TRUE_MODEL.predict(star[0], star[1], (k - 7) * 40.0);
                int x = (int) Math.round(at[0]), y = (int) Math.round(at[1]);
                for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) p[y + j][x + i] = 80;
            }
            out.add(frame(k, s, p));
        }
        return out;
    }

    /**
     * Stars that happen to line up are in the neighbouring exposures too, moved with the sky, so the line brings no new
     * light and is not reported. The same line with a trail across the stars does, and is.
     */
    @Test
    public void linedUpStarsBringNoNewLight() {
        SegmentModel blank = segment();
        SegmentModel s = new SegmentModel(0, 14, 400, 300, SyntheticFixedCamera.TRUE_MODEL, blank.starShapeModel,
                blank.hotPixelMask, blank.foregroundMask);
        int[][] stars = {{152, 120}, {161, 120}, {170, 120}, {181, 120}, {190, 120}, {199, 120}};
        CameraEvent line = CameraEvent.streak(7, 0, 150, 120, 201, 120, 175, 120, 30, 6, "");
        List<RollingWindowBuffer.Entry> near = movingSky(s, stars, 4, 5, 9, 10);
        List<RollingWindowBuffer.Entry> next = movingSky(s, stars, 6, 8);
        RollingWindowBuffer.Entry target = movingSky(s, stars, 7).get(0);
        TrailEvidence chain = TrailEvidence.measure(line, target, next.get(0), next.get(1), List.of(), List.of(), near);
        assertTrue("new light of a star chain: " + chain.newLight(), chain.newLight() < 0.1);
        CameraSettings settings = new CameraSettings();
        assertFalse(line.measured(chain, List.of()).passes(settings));

        for (int x = 150; x <= 201; x++) for (int y = 119; y <= 121; y++) target.frame.pixels[y][x] += 60;
        TrailEvidence trail = TrailEvidence.measure(line, target, next.get(0), next.get(1), List.of(), List.of(), near);
        assertTrue("new light of a trail: " + trail.newLight(), trail.newLight() > 0.4);
        assertTrue(line.measured(trail, List.of()).passes(settings));
    }

    /** Without two comparable neighbours nothing is said about new light, and the line is kept. */
    @Test
    public void newLightNeedsNeighbours() {
        SegmentModel blank = segment();
        SegmentModel s = new SegmentModel(0, 14, 400, 300, SyntheticFixedCamera.TRUE_MODEL, blank.starShapeModel,
                blank.hotPixelMask, blank.foregroundMask);
        int[][] stars = {{152, 120}, {170, 120}, {199, 120}};
        CameraEvent line = CameraEvent.streak(7, 0, 150, 120, 201, 120, 175, 120, 30, 3, "");
        TrailEvidence alone = TrailEvidence.measure(line, movingSky(s, stars, 7).get(0), movingSky(s, stars, 6).get(0),
                null, List.of());
        assertNull(alone.newLight());
        assertTrue(line.measured(alone, List.of()).passes(new CameraSettings()));
    }

    /** One piece with light of its own keeps a linked event; a clear line that fades next door is never a star pattern. */
    @Test
    public void starPatternNeedsEveryPiece() {
        TrailEvidence stars = new TrailEvidence(5., 3., 3., true, null, false, 0.05);
        TrailEvidence fresh = new TrailEvidence(1., 0., 0., false, null, false, 0.6);
        TrailEvidence ridge = new TrailEvidence(5., 0.5, -1., true, null, false, 0.05);
        assertTrue(stars.starPattern());
        assertFalse(fresh.starPattern());
        assertFalse(ridge.starPattern());
        CameraEvent a = CameraEvent.streak(26, 20, 5, 1, 45, 1, 25, 1, 20, 1, "");
        CameraEvent b = CameraEvent.streak(27, 30, 55, 1, 95, 1, 75, 1, 20, 1, "");
        CameraEvent track = CameraEvent.streakTrack(new int[]{26, 27}, 20, 5, 1, 95, 1, 50, 1, 20, "");
        CameraSettings settings = new CameraSettings();
        assertFalse(track.measured(null, List.of(a.measured(stars, List.of()), b.measured(stars, List.of()))).passes(settings));
        assertTrue(track.measured(null, List.of(a.measured(stars, List.of()), b.measured(fresh, List.of()))).passes(settings));
    }
}
