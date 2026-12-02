package io.github.ppissias.jtransient.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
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
            add(sky, path(k)[0] + 3, path(k)[1] - 2, transparency[k] * peak);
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

}
