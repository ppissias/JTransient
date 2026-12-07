package io.github.ppissias.jtransient.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The path search, the faint-mover search narrowed to one path, finds a faint object on its predicted path among noise and static stars, at the right offset and
 * above the controls; a bright residual in one frame does not make a detection, and without the object nothing is.
 */
public class PathSearchTest {

    private static final int SIZE = 300, FRAMES = 5;

    /** Frames with noise 10, stars, the object (peak {@code peak}) at path + (3, -2) px, and one frame's bright spot. */
    private static short[][][] frames(double peak) {
        return frames(peak, new double[]{1, 1, 1, 1, 1});
    }

    /** As {@link #frames(double)}, with the stars and the object of frame k dimmed to {@code transparency[k]}. */
    private static short[][][] frames(double peak, double[] transparency) {
        return frames(peak, transparency, 0);
    }

    /** As {@link #frames(double, double[])}, with the object drifting {@code drift} px a frame down from the path. */
    private static short[][][] frames(double peak, double[] transparency, double drift) {
        Random random = new Random(3);
        double[][] stars = new double[30][];
        for (int i = 0; i < stars.length; i++) {
            double x, y;
            do { x = 20 + random.nextDouble() * 260; y = 20 + random.nextDouble() * 260; }
            while (Math.abs(y - 155) < 30 && x > 95 && x < 175);   // stars off the path (their masks would hide it)
            stars[i] = new double[]{x, y, 2000 + 4000 * random.nextDouble()};
        }
        short[][][] frames = new short[FRAMES][][];
        for (int k = 0; k < FRAMES; k++) {
            float[][] sky = new float[SIZE][SIZE];
            for (float[] row : sky) for (int x = 0; x < SIZE; x++) row[x] = 1000 + 10 * (float) random.nextGaussian();
            for (double[] s : stars) add(sky, s[0], s[1], transparency[k] * s[2]);
            add(sky, path(k)[0] + 3, path(k)[1] - 2 + drift * (k - FRAMES / 2), transparency[k] * peak);
            if (k == 2) add(sky, path(k)[0] - 8, path(k)[1] + 6, 3000);   // a residual in one frame only
            short[][] raw = new short[SIZE][SIZE];
            for (int y = 0; y < SIZE; y++) for (int x = 0; x < SIZE; x++) raw[y][x] = (short) (Math.round(sky[y][x]) - 32768);
            frames[k] = raw;
        }
        return frames;
    }

    /** The predicted path: 6 px a frame to the right across the middle. */
    private static double[] path(int k) { return new double[]{120 + 6 * k, 150 + 2 * k}; }

    private static void add(float[][] sky, double cx, double cy, double peak) {
        double sigma = 4 / 2.3548;
        for (int y = (int) cy - 10; y <= cy + 10; y++) for (int x = (int) cx - 10; x <= cx + 10; x++) {
            if (x < 0 || y < 0 || x >= SIZE || y >= SIZE) continue;
            sky[y][x] += (float) (peak * Math.exp(-((x - cx) * (x - cx) + (y - cy) * (y - cy)) / (2 * sigma * sigma)));
        }
    }

    private static PathSearch.Result search(short[][][] frames) throws Exception {
        return PathSearch.search(index -> frames[index], predictions(), 12, 4,
                List.of(new double[]{0, 90}, new double[]{0, -90}), List.of(), 0.22);
    }

    private static List<PathSearch.Position> predictions() {
        List<PathSearch.Position> p = new ArrayList<>();
        for (int k = 0; k < FRAMES; k++) p.add(new PathSearch.Position(k, path(k)[0], path(k)[1]));
        return p;
    }

    /** A faint object (peak 4 noise units) is found at its offset, clearly above the controls. */
    @Test public void findsAFaintObjectOnItsPath() throws Exception {
        var result = search(frames(40));
        assertEquals(result.toString(), 3, result.path().dx(), 1);
        assertEquals(-2, result.path().dy(), 1);
        assertTrue("signal " + result.path().snr(), result.path().snr() > 8);
        assertTrue("controls " + result.controlMax(), result.path().snr() > result.controlMax() + 2);
    }

    /** Without the object, the one-frame residual on the path does not stand out from the controls. */
    @Test public void aResidualInOneFrameIsNotADetection() throws Exception {
        var result = search(frames(0));
        assertTrue("signal " + result.path().snr(), result.path().snr() < 5);
    }

    /** Two of five frames through cloud: the object is still found above the controls. */
    @Test public void findsAFaintObjectThroughCloud() throws Exception {
        var result = search(frames(60, new double[]{1, 0.3, 1, 0.4, 1}));
        assertEquals(result.toString(), 3, result.path().dx(), 1);
        assertEquals(-2, result.path().dy(), 1);
        assertTrue("controls " + result.controlMax() + ", signal " + result.path().snr(), result.path().snr() > result.controlMax() + 2);
    }


    /** A path drifting {@code drift} px a frame down from the predicted one, around the middle frame. */
    private static List<PathSearch.Position> drifted(double drift) {
        List<PathSearch.Position> p = new ArrayList<>();
        for (int k = 0; k < FRAMES; k++) p.add(new PathSearch.Position(k, path(k)[0], path(k)[1] + drift * (k - FRAMES / 2)));
        return p;
    }

    private static final List<double[]> CONTROLS = List.of(new double[]{0, 90}, new double[]{0, -90});

    /**
     * An object whose motion differs from the prediction (4 px a frame) smears along the predicted path; with the
     * right motion offered as a second one, the search follows it, finds it at its offset and scores it higher.
     */
    @Test public void followsTheMotionTheObjectHas() throws Exception {
        short[][][] frames = frames(40, new double[]{1, 1, 1, 1, 1}, 4);
        var one = PathSearch.search(index -> frames[index], List.of(new PathSearch.Motion(predictions(), PathSearch.Area.circle(12))),
                4, CONTROLS, List.of(), 0.22);
        var two = PathSearch.search(index -> frames[index], List.of(new PathSearch.Motion(predictions(), PathSearch.Area.circle(12)),
                new PathSearch.Motion(drifted(4), PathSearch.Area.circle(12))), 4, CONTROLS, List.of(), 0.22);
        assertEquals(two.toString(), 1, two.path().motion());
        assertEquals(3, two.path().dx(), 1);
        assertEquals(-2, two.path().dy(), 1);
        assertTrue(one.path().snr() + " then " + two.path().snr(), two.path().snr() > one.path().snr() + 3);
        assertTrue("controls " + two.controlMax(), two.path().snr() > two.controlMax() + 2);
        assertEquals(-1, two.path().control());
        assertEquals("each control names its offset", List.of(0, 1), two.controls().stream().map(PathSearch.Probe::control).toList());
    }

    /** Only the area's offsets are searched: a thin ellipse beside the object misses it, one around it finds it. */
    @Test public void searchesOnlyTheArea() throws Exception {
        short[][][] frames = frames(40);
        var beside = PathSearch.search(index -> frames[index], List.of(new PathSearch.Motion(predictions(),
                new PathSearch.Ellipse(0, 10, 12, 2, 0))), 4, CONTROLS, List.of(), 0.22);
        var around = PathSearch.search(index -> frames[index], List.of(new PathSearch.Motion(predictions(),
                new PathSearch.Ellipse(0, -2, 12, 2, 10))), 4, CONTROLS, List.of(), 0.22);
        assertTrue("beside " + beside.path(), Math.abs(beside.path().dy() - 10) <= 2 && beside.path().snr() < 5);
        assertEquals(around.toString(), 3, around.path().dx(), 1);
        assertEquals(-2, around.path().dy(), 1);
        assertTrue("signal " + around.path().snr(), around.path().snr() > 8);

        // Clipped to offsets left of the object, the search misses it; clipped to nothing, it searches nothing.
        var left = PathSearch.search(index -> frames[index], List.of(new PathSearch.Motion(predictions(),
                new PathSearch.Ellipse(0, -2, 12, 2, 10).within(-20, -20, -2, 20))), 4, CONTROLS, List.of(), 0.22);
        assertTrue("left " + left.path(), left.path().dx() <= -2 && left.path().snr() < 5);
        var none = PathSearch.search(index -> frames[index], List.of(new PathSearch.Motion(predictions(),
                new PathSearch.Ellipse(0, 0, 12, 2, 0).within(30, 30, 40, 40))), 4, CONTROLS, List.of(), 0.22);
        assertNull(none.path());
        // The best other peak in the map, away from the object, is noise.
        double away = around.map().peakAway(around.path().dx(), around.path().dy(), 6);
        assertTrue("other peak " + away, away < around.path().snr() - 3);
    }

    /**
     * A long band cut into many small pieces finds the object where one piece does; reading the frames once per piece
     * (the smallest budget) gives exactly the result of reading them once; the signal map peaks at the object.
     */
    @Test public void piecesAndBatchesFindTheSameObject() throws Exception {
        short[][][] frames = frames(40);
        var band = List.of(new PathSearch.Motion(predictions(), new PathSearch.Band(-40, -2, 40, -2, 4)));
        var whole = PathSearch.search(index -> frames[index], band, 4, CONTROLS, List.of(), 0.22, Long.MAX_VALUE, 256);
        var pieces = PathSearch.search(index -> frames[index], band, 4, CONTROLS, List.of(), 0.22, Long.MAX_VALUE, 16);
        int[] reads = {0};
        var batches = PathSearch.search(index -> { reads[0]++; return frames[index]; }, band, 4, CONTROLS, List.of(), 0.22, 1, 16);
        assertEquals(whole.toString(), 3, whole.path().dx(), 1);
        assertEquals(pieces.toString(), 3, pieces.path().dx(), 1);
        assertEquals(-2, pieces.path().dy(), 1);
        assertEquals(whole.path().snr(), pieces.path().snr(), 0.25 * whole.path().snr());
        assertEquals(pieces, new PathSearch.Result(batches.path(), batches.controls(), pieces.map()));
        assertTrue("frames read per piece: " + reads[0], reads[0] > 3 * FRAMES * FRAMES);
        var map = pieces.map();
        assertEquals((float) pieces.path().snr(), map.at((int) pieces.path().dx(), (int) pieces.path().dy()), 1e-4);
        assertTrue(Float.isNaN(map.at(0, 10)));
        float highest = Float.NEGATIVE_INFINITY;
        for (float v : map.snr()) if (!Float.isNaN(v)) highest = Math.max(highest, v);
        assertEquals((float) pieces.path().snr(), highest, 1e-4);
    }

    /** A control place lying wholly in an excluded area has no probe, and the other control keeps its own offset's index. */
    @Test public void aControlWithoutPixelsIsLeftOutAndTheOthersKeepTheirOffsets() throws Exception {
        short[][][] frames = frames(40);
        var result = PathSearch.search(index -> frames[index], predictions(), 12, 4, CONTROLS,
                List.of(new int[]{0, 220, SIZE, SIZE - 220}), 0.22);
        assertEquals(result.toString(), 1, result.controls().size());
        assertEquals("the control above the path is the second offset", 1, result.controls().get(0).control());
    }
}
