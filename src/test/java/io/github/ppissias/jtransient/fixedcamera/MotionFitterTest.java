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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the motion-model fit's star-width selection.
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
}
