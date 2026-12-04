package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.config.DetectionConfig;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Star registration recovers known transforms: shifts, small and large rotations, half a turn, crowded fields whose
 * brightness order changes between frames, sparse fields, and refuses frames that share no stars.
 */
public class StarRegistrationTest {
    private static final int W = 2046, H = 4094;

    /** A sky of stars and the frame that sees it moved by a known map, with centroid noise, lost and new stars. */
    private record Pair(StarRegistration.Stars reference, StarRegistration.Stars frame, double[] truth) { }

    /**
     * {@code count} stars; the frame sees reference point P at frame pixel T^-1(P), keeps {@code kept} of them, adds
     * {@code extra} unrelated ones, and re-orders brightness by a seeing factor of spread {@code seeing} (log-normal).
     */
    private static Pair sky(long seed, int count, double rotationDegrees, double dx, double dy, double scale,
                            double kept, double extra, double seeing) {
        Random random = new Random(seed);
        double theta = Math.toRadians(rotationDegrees);
        double c = Math.cos(theta) * scale, s = Math.sin(theta) * scale;
        // truth: frame (x, y) -> reference (c x - s y + dx, s x + c y + dy)
        double[] truth = {c, -s, dx, s, c, dy, 0, 0, 1};
        double det = c * c + s * s;
        List<double[]> reference = new ArrayList<>();
        List<double[]> frame = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            double x = random.nextDouble() * W, y = random.nextDouble() * H;
            double flux = Math.pow(random.nextDouble(), -1.5);
            reference.add(new double[]{x + random.nextGaussian() * 0.03, y + random.nextGaussian() * 0.03, flux});
            if (random.nextDouble() > kept) continue;
            // Inverse map: frame = T^-1(reference).
            double rx = x - dx, ry = y - dy;
            double fx = (c * rx + s * ry) / det, fy = (-s * rx + c * ry) / det;
            if (fx < 0 || fy < 0 || fx >= W || fy >= H) continue;
            double seen = flux * Math.exp(random.nextGaussian() * seeing);
            frame.add(new double[]{fx + random.nextGaussian() * 0.05, fy + random.nextGaussian() * 0.05, seen});
        }
        for (int i = 0; i < count * extra; i++) {
            frame.add(new double[]{random.nextDouble() * W, random.nextDouble() * H, Math.pow(random.nextDouble(), -1.5)});
        }
        return new Pair(stars(reference), stars(frame), truth);
    }

    private static StarRegistration.Stars stars(List<double[]> list) {
        list.sort((a, b) -> Double.compare(b[2], a[2]));
        double[] x = new double[list.size()], y = new double[list.size()];
        for (int i = 0; i < list.size(); i++) {
            x[i] = list.get(i)[0];
            y[i] = list.get(i)[1];
        }
        return StarRegistration.Stars.of(x, y);
    }

    private static void assertRecovered(Pair pair, double tolerancePx) {
        StarRegistration.Result result = StarRegistration.register(pair.reference, pair.frame);
        assertTrue("found", result.found());
        double difference = result.largestDifference(pair.truth, W, H);
        assertTrue("off by " + difference + " px; " + result, difference <= tolerancePx);
        assertTrue("rms " + result.rmsPx(), result.rmsPx() < 0.2);
    }

    @Test public void recoversAShift() {
        assertRecovered(sky(1, 800, 0, 137.4, -52.8, 1, 0.9, 0.1, 0.3), 0.06);
    }

    @Test public void recoversSmallAndLargeRotations() {
        assertRecovered(sky(2, 800, 0.3, 12.2, 8.9, 1, 0.9, 0.1, 0.3), 0.06);
        assertRecovered(sky(3, 800, 7.0, -40, 300, 1.0005, 0.9, 0.1, 0.3), 0.06);
        assertRecovered(sky(4, 800, 90, 3000, -500, 1, 0.9, 0.1, 0.3), 0.06);
    }

    @Test public void recoversHalfATurn() {
        assertRecovered(sky(5, 800, 180, W - 1 + 15.5, H - 1 - 20.25, 1, 0.9, 0.1, 0.3), 0.06);
    }

    /**
     * A crowded field (the MAX_STARS brightest kept of 6000) whose brightness order changes strongly with the seeing,
     * so that the brightest stars of the two frames are mostly different stars, as on the DECam field where Siril's
     * matching failed.
     */
    @Test public void recoversACrowdedFieldWithChangingBrightnessOrder() {
        Pair pair = sky(6, 6000, 0.02, 25.6, -11.3, 1, 0.95, 0.05, 1.0);
        StarRegistration.Result result = StarRegistration.register(pair.reference, pair.frame);
        assertTrue(result.toString(), result.found());
        assertTrue(result.largestDifference(pair.truth, W, H) <= 0.02);
        assertTrue("many stars agree: " + result.matches(), result.matches() > 500);
    }

    @Test public void recoversASparseField() {
        assertRecovered(sky(7, 30, 1.5, -60, 45, 1, 0.9, 0.1, 0.3), 0.2);
    }

    @Test public void framesWithoutCommonStarsAreNotAccepted() {
        Pair a = sky(8, 400, 0, 0, 0, 1, 1, 0, 0.3);
        Pair b = sky(9, 400, 0, 0, 0, 1, 1, 0, 0.3);
        StarRegistration.Result result = StarRegistration.register(a.reference, b.reference);
        assertFalse(result.toString(), result.accepted(20, 0.25, 0.3));
    }

    /** From real star images, through the star finder: a sub-pixel shift is measured to a few hundredths of a pixel. */
    @Test public void findsStarsInImagesAndMeasuresASubPixelShift() {
        int w = 600, h = 500;
        Random random = new Random(10);
        int n = 250;
        double[][] stars = new double[n][3];
        for (double[] star : stars) {
            star[0] = 10 + random.nextDouble() * (w - 20);
            star[1] = 10 + random.nextDouble() * (h - 20);
            star[2] = 300 + 8000 * Math.pow(random.nextDouble(), 3);
        }
        double dx = 3.37, dy = -7.61;
        short[][] reference = render(stars, w, h, 0, 0, random);
        short[][] frame = render(stars, w, h, -dx, -dy, random);
        DetectionConfig config = new DetectionConfig();
        StarRegistration.Stars a = StarRegistration.find(reference, config);
        StarRegistration.Stars b = StarRegistration.find(frame, config);
        assertTrue("stars found: " + a.size(), a.size() > 100);
        StarRegistration.Result result = StarRegistration.register(a, b);
        assertTrue(result.toString(), result.found());
        assertEquals(dx, result.apply(w / 2.0, h / 2.0)[0] - w / 2.0, 0.03);
        assertEquals(dy, result.apply(w / 2.0, h / 2.0)[1] - h / 2.0, 0.03);
    }

    /** Gaussian stars (FWHM 3 px) on a sky of 1000 with noise, moved by (ox, oy), in the engine's signed storage. */
    private static short[][] render(double[][] stars, int w, int h, double ox, double oy, Random random) {
        double sigma = 3 / 2.3548;
        short[][] image = new short[h][w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double value = 1000 + random.nextGaussian() * 10;
                image[y][x] = (short) (Math.round(value) - 32768);
            }
        }
        for (double[] star : stars) {
            double sx = star[0] + ox, sy = star[1] + oy;
            for (int y = (int) sy - 8; y <= (int) sy + 8; y++) {
                for (int x = (int) sx - 8; x <= (int) sx + 8; x++) {
                    if (x < 0 || y < 0 || x >= w || y >= h) continue;
                    double r2 = (x - sx) * (x - sx) + (y - sy) * (y - sy);
                    int value = image[y][x] + 32768 + (int) Math.round(star[2] * Math.exp(-r2 / (2 * sigma * sigma)));
                    image[y][x] = (short) (Math.min(65535, value) - 32768);
                }
            }
        }
        return image;
    }
}
