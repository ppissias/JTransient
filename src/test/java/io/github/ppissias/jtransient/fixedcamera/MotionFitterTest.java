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
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the motion-model fit's star-width selection and choice of lens projection.
 */
public class MotionFitterTest {
    private static final int WIDTH = 400;
    private static final int HEIGHT = 300;
    private static final long DT_MILLIS = 40_000L;
    private static final int FRAMES = 12;
    private static final MotionModel TRUE_MODEL = new MotionModel(Math.log(1500.0), WIDTH / 2.0, HEIGHT / 2.0,
            2.60, 0.0, 0, 0, 0, 1.0, "");

    /**
     * Broad foreground blobs inside the foreground mask must not set the typical star width and
     * reject the narrow open-sky stars the fit needs.
     */
    @Test
    public void foregroundBlobsDoNotRaiseTypicalStarWidth() {
        boolean[][] foreground = new boolean[HEIGHT][WIDTH];
        for (int y = 0; y < HEIGHT / 2; y++) for (int x = 0; x < WIDTH; x++) foreground[y][x] = true;
        // 200 broad static blobs in the masked top half outnumber the narrow moving stars.
        List<double[]> broad = new ArrayList<>();
        for (int by = 30; by <= 120; by += 9) {
            for (int bx = 16; bx <= WIDTH - 16; bx += 16) broad.add(new double[]{bx, by});
        }
        // Narrow sky stars in the open bottom half, all staying in frame through the sequence.
        Random random = new Random(7);
        List<double[]> narrow = new ArrayList<>();
        int guard = 0;
        while (narrow.size() < 18 && guard++ < 5000) {
            double x = 30 + random.nextDouble() * (WIDTH - 60);
            double y = HEIGHT / 2.0 + 20 + random.nextDouble() * (HEIGHT / 2.0 - 45);
            boolean ok = true;
            for (int k = 0; k < FRAMES; k++) {
                double[] p = TRUE_MODEL.predict(x, y, k * DT_MILLIS / 1000.0);
                if (p[0] < 20 || p[1] < HEIGHT / 2.0 + 10 || p[0] > WIDTH - 21 || p[1] > HEIGHT - 21) {
                    ok = false;
                    break;
                }
            }
            if (ok) narrow.add(new double[]{x, y});
        }

        List<StarFrame> starFrames = new ArrayList<>();
        boolean[][] noHot = new boolean[HEIGHT][WIDTH];
        for (int k = 0; k < FRAMES; k++) {
            List<DetectedStar> stars = new ArrayList<>();
            for (double[] b : broad) stars.add(new DetectedStar(b[0], b[1], 900.0, 6.0));
            for (double[] b : narrow) {
                double[] p = TRUE_MODEL.predict(b[0], b[1], k * DT_MILLIS / 1000.0);
                stars.add(new DetectedStar(p[0], p[1], 120.0, 1.5));
            }
            starFrames.add(new StarFrame(k, 1_000_000L + k * DT_MILLIS, stars));
        }

        MotionModel fitted = MotionFitter.fit(WIDTH, HEIGHT, starFrames, foreground, noHot, new CameraSettings());
        assertNotNull("motion model should be fitted from the open-sky stars", fitted);
        assertTrue("fit should have many matches: " + fitted.fitMatches, fitted.fitMatches > 100);
        assertTrue("fit RMS should be small: " + fitted.fitRmsPx, fitted.fitRmsPx < 0.5);
        assertTrue("focal length should be near 1500 px: " + fitted.focalLengthPx(),
                Math.abs(fitted.focalLengthPx() - 1500.0) < 30.0);
    }

    /**
     * An all-sky fisheye frame, whose stars no rectilinear lens can follow, must be fitted with the radial
     * projection: stars are placed to a fraction of a pixel half an hour ahead, and the motion is not mistaken
     * for a tracked mount.
     */
    @Test
    public void allSkyFisheyeIsFittedAsFisheye() {
        int size = 1000;
        MotionModel truth = new MotionModel(MotionModel.Projection.RADIAL, Math.log(320.0), 508.0, 495.0,
                0.9, 1.4, -0.042, 0, 0, 0, 1.0, "");
        List<StarFrame> frames = starFrames(truth, size, size, 480.0, 60, 400, 0.15);
        MotionModel fitted = MotionFitter.fit(size, size, frames, new boolean[size][size], new boolean[size][size],
                new CameraSettings());
        assertNotNull(fitted);
        assertEquals(MotionModel.Projection.RADIAL, fitted.projection);
        assertEquals("focal length", 320.0, fitted.focalLengthPx(), 5.0);
        assertEquals("rate ratio", 1.0, fitted.measuredRateRatio, 0.05);
        assertEquals("", fitted.timeCheckMessage);
        for (int r = 0; r <= 440; r += 110) {
            for (int a = 0; a < 360; a += 45) {
                double x = 508 + r * Math.cos(Math.toRadians(a));
                double y = 495 + r * Math.sin(Math.toRadians(a));
                double[] expected = truth.predict(x, y, 1800);
                double[] actual = fitted.predict(x, y, 1800);
                assertEquals("x at radius " + r, expected[0], actual[0], 0.5);
                assertEquals("y at radius " + r, expected[1], actual[1], 0.5);
            }
        }
    }

    /** Exposures a few seconds apart move the stars less than the noise; the measured speed must still be right. */
    @Test
    public void shortIntervalsDoNotRaiseTheMeasuredSpeed() {
        int size = 1000;
        MotionModel truth = new MotionModel(MotionModel.Projection.RADIAL, Math.log(320.0), 508.0, 495.0,
                0.9, 1.4, -0.042, 0, 0, 0, 1.0, "");
        List<StarFrame> frames = starFrames(truth, size, size, 480.0, 300, 300, 0.1, 6_000L);
        MotionModel fitted = MotionFitter.fit(size, size, frames, new boolean[size][size], new boolean[size][size],
                new CameraSettings());
        assertNotNull(fitted);
        assertEquals("rate ratio", 1.0, fitted.measuredRateRatio, 0.03);
        assertEquals("", fitted.timeCheckMessage);
    }

    /** An ordinary lens keeps the rectilinear projection, although the radial model has one more parameter. */
    @Test
    public void ordinaryLensStaysRectilinear() {
        MotionModel truth = new MotionModel(Math.log(1500.0), 600.0, 400.0, 2.60, 0.0, 0, 0, 0, 1.0, "");
        List<StarFrame> frames = starFrames(truth, 1200, 800, Double.MAX_VALUE, 60, 300, 0.15);
        MotionModel fitted = MotionFitter.fit(1200, 800, frames, new boolean[800][1200], new boolean[800][1200],
                new CameraSettings());
        assertNotNull(fitted);
        assertEquals(MotionModel.Projection.RECTILINEAR, fitted.projection);
        assertEquals("focal length", 1500.0, fitted.focalLengthPx(), 30.0);
    }

    /** A fisheye prediction undoes itself, also beyond the horizon where the lens circle ends. */
    @Test
    public void fisheyePredictionIsReversible() {
        MotionModel model = new MotionModel(MotionModel.Projection.RADIAL, Math.log(480.0), 704.0, 708.0,
                0.9, 1.4, -0.044, 0, 0, 0, 1.0, "");
        for (int r = 0; r <= 760; r += 95) {
            double[] ahead = model.predict(704 + 0.6 * r, 708 - 0.8 * r, 3600);
            double[] back = model.predict(ahead[0], ahead[1], -3600);
            assertEquals(704 + 0.6 * r, back[0], 1e-3);
            assertEquals(708 - 0.8 * r, back[1], 1e-3);
        }
    }

    /** Star lists of a model's sky: random stars that enter and leave the frame, with centroid noise. */
    private static List<StarFrame> starFrames(MotionModel model, int width, int height, double circleRadius,
                                              int frameCount, int starCount, double noisePx) {
        return starFrames(model, width, height, circleRadius, frameCount, starCount, noisePx, DT_MILLIS);
    }

    /** The same with the given time between the frames. */
    private static List<StarFrame> starFrames(MotionModel model, int width, int height, double circleRadius,
                                              int frameCount, int starCount, double noisePx, long stepMillis) {
        Random random = new Random(11);
        List<double[]> sky = new ArrayList<>();
        while (sky.size() < starCount) {
            double x = random.nextDouble() * width;
            double y = random.nextDouble() * height;
            if (Math.hypot(x - model.centerX, y - model.centerY) < circleRadius) sky.add(new double[]{x, y});
        }
        List<StarFrame> frames = new ArrayList<>();
        for (int k = 0; k < frameCount; k++) {
            List<DetectedStar> stars = new ArrayList<>();
            for (double[] star : sky) {
                double[] p = model.predict(star[0], star[1], k * stepMillis / 1000.0);
                if (p[0] < 5 || p[1] < 5 || p[0] > width - 6 || p[1] > height - 6) continue;
                if (Math.hypot(p[0] - model.centerX, p[1] - model.centerY) > circleRadius) continue;
                stars.add(new DetectedStar(p[0] + noisePx * random.nextGaussian(),
                        p[1] + noisePx * random.nextGaussian(), 120.0, 1.5));
            }
            frames.add(new StarFrame(k, 1_000_000L + k * stepMillis, stars));
        }
        return frames;
    }
}
