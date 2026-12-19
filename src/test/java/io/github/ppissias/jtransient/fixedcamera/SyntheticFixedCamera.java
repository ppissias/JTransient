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

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Deterministic synthetic fixed-camera sequence: a moving star field under a known projective
 * rotation model plus optional injected meteors, dotted trails, point flashes and hot pixels.
 */
final class SyntheticFixedCamera {
    static final int WIDTH = 400;
    static final int HEIGHT = 300;
    static final long DT_MILLIS = 40_000L;
    static final double SKY = 1000.0;
    static final double NOISE = 2.0;
    static final int FRAME_COUNT = 15;
    static final MotionModel TRUE_MODEL = new MotionModel(Math.log(1500.0), WIDTH / 2.0, HEIGHT / 2.0,
            2.60, 0.0, 0, 0, 0, 1.0, "");
    static final double[][] STAR_BASES;
    static final double[][] STAR_AMPS;

    static {
        Random random = new Random(42);
        List<double[]> bases = new ArrayList<>();
        List<double[]> amps = new ArrayList<>();
        int guard = 0;
        while (bases.size() < 22 && guard++ < 10000) {
            double x = 50 + random.nextDouble() * (WIDTH - 100);
            double y = 50 + random.nextDouble() * (HEIGHT - 100);
            boolean ok = true;
            for (int k = 0; k < FRAME_COUNT; k++) {
                double[] p = TRUE_MODEL.predict(x, y, k * DT_MILLIS / 1000.0);
                if (p[0] < 25 || p[1] < 25 || p[0] > WIDTH - 26 || p[1] > HEIGHT - 26) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                bases.add(new double[]{x, y});
                amps.add(new double[]{140 + random.nextDouble() * 260});
            }
        }
        STAR_BASES = bases.toArray(new double[0][]);
        STAR_AMPS = amps.toArray(new double[0][]);
    }

    private SyntheticFixedCamera() {
    }

    /** Returns star positions in frame k. */
    static double[][] starsAt(int k) {
        double[][] out = new double[STAR_BASES.length][];
        for (int i = 0; i < out.length; i++) {
            out[i] = TRUE_MODEL.predict(STAR_BASES[i][0], STAR_BASES[i][1], k * DT_MILLIS / 1000.0);
        }
        return out;
    }

    /** Builds a clean sky frame with moving stars and Gaussian noise. */
    static short[][] baseFrame(int k) {
        double[][] img = new double[HEIGHT][WIDTH];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) img[y][x] = SKY;
        }
        double[][] stars = starsAt(k);
        for (int i = 0; i < stars.length; i++) {
            addGaussian(img, stars[i][0], stars[i][1], STAR_AMPS[i][0], 1.0);
        }
        Random random = new Random(1000 + k);
        short[][] out = new short[HEIGHT][WIDTH];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                out[y][x] = (short) Math.round(img[y][x] + random.nextGaussian() * NOISE);
            }
        }
        return out;
    }

    /** Returns a frame descriptor for frame k. */
    static CameraFrame cameraFrame(int k, short[][] pixels) {
        return new CameraFrame(k, "frame_" + k, 1_000_000L + k * DT_MILLIS, DT_MILLIS, pixels);
    }

    /** Returns a frame that screens cleanly from the synthetic star field. */
    static CameraScreeningResult screening(CameraSettings settings) {
        CameraScreening s = new CameraScreening(settings);
        for (int k = 0; k < FRAME_COUNT; k++) {
            s.accept(cameraFrame(k, baseFrame(k)));
        }
        return s.finish();
    }

    /** Returns a clean frame with stars and noise, ready for an injection. */
    static short[][] cleanFrame(int k) {
        return baseFrame(k);
    }

    /** Adds a 2D Gaussian spot to a double image. */
    static void addGaussian(double[][] img, double cx, double cy, double amp, double sigma) {
        int r = (int) Math.ceil(4 * sigma) + 2;
        int x0 = Math.max(0, (int) Math.floor(cx) - r);
        int x1 = Math.min(WIDTH - 1, (int) Math.ceil(cx) + r);
        int y0 = Math.max(0, (int) Math.floor(cy) - r);
        int y1 = Math.min(HEIGHT - 1, (int) Math.ceil(cy) + r);
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                double dx = x - cx;
                double dy = y - cy;
                img[y][x] += amp * Math.exp(-(dx * dx + dy * dy) / (2 * sigma * sigma));
            }
        }
    }

    /** Adds a straight uniform Gaussian-cross-section streak to a short frame. */
    static void addStreak(short[][] pixels, double x0, double y0, double x1, double y1, double amp, double sigmaW) {
        double length = Math.hypot(x1 - x0, y1 - y0);
        double ux = (x1 - x0) / length;
        double uy = (y1 - y0) / length;
        int r = (int) Math.ceil(4 * sigmaW) + 2;
        int minX = Math.max(0, (int) Math.floor(Math.min(x0, x1)) - r);
        int maxX = Math.min(WIDTH - 1, (int) Math.ceil(Math.max(x0, x1)) + r);
        int minY = Math.max(0, (int) Math.floor(Math.min(y0, y1)) - r);
        int maxY = Math.min(HEIGHT - 1, (int) Math.ceil(Math.max(y0, y1)) + r);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                double rx = x - x0;
                double ry = y - y0;
                double t = rx * ux + ry * uy;
                double perp = -rx * uy + ry * ux;
                if (t < 0 || t > length) continue;
                double along = Math.min(1.0, Math.min(t / 2.0, (length - t) / 2.0));
                double value = amp * Math.exp(-perp * perp / (2 * sigmaW * sigmaW)) * along;
                pixels[y][x] = (short) Math.round(pixels[y][x] + value);
            }
        }
    }

    /** Adds evenly spaced Gaussian dots along a line to a short frame. */
    static void addDottedTrail(short[][] pixels, double x0, double y0, double x1, double y1, int dots,
                               double amp, double sigma) {
        double[][] img = new double[HEIGHT][WIDTH];
        for (int y = 0; y < HEIGHT; y++) for (int x = 0; x < WIDTH; x++) img[y][x] = pixels[y][x];
        for (int i = 0; i < dots; i++) {
            double t = dots == 1 ? 0.5 : i / (double) (dots - 1);
            double cx = x0 + (x1 - x0) * t;
            double cy = y0 + (y1 - y0) * t;
            addGaussian(img, cx, cy, amp, sigma);
        }
        for (int y = 0; y < HEIGHT; y++) for (int x = 0; x < WIDTH; x++) pixels[y][x] = (short) Math.round(img[y][x]);
    }

    /** Adds a single bright pixel to a short frame. */
    static void addHotPixel(short[][] pixels, int x, int y, double amp) {
        pixels[y][x] = (short) Math.round(pixels[y][x] + amp);
    }


    /** Adds a 2D Gaussian point flash to a short frame. */
    static void addPointFlash(short[][] pixels, double cx, double cy, double amp, double sigma) {
        double[][] img = new double[HEIGHT][WIDTH];
        for (int y = 0; y < HEIGHT; y++) for (int x = 0; x < WIDTH; x++) img[y][x] = pixels[y][x];
        addGaussian(img, cx, cy, amp, sigma);
        for (int y = 0; y < HEIGHT; y++) for (int x = 0; x < WIDTH; x++) pixels[y][x] = (short) Math.round(img[y][x]);
    }

    /** Finds a clear line segment in frames from k-1 to k+1. */
    static double[] freeLine(int k, double length, double minStarDistance) {
        for (int y = 35; y <= HEIGHT - 35; y += 10) {
            for (int x = 35; x <= WIDTH - 35; x += 10) {
                for (int a = 0; a < 16; a++) {
                    double ang = a * Math.PI / 16.0;
                    double x1 = x + Math.cos(ang) * length;
                    double y1 = y + Math.sin(ang) * length;
                    if (x1 < 25 || y1 < 25 || x1 > WIDTH - 26 || y1 > HEIGHT - 26) continue;
                    if (lineClear(k, x, y, x1, y1, minStarDistance)) {
                        return new double[]{x, y, x1, y1};
                    }
                }
            }
        }
        return new double[]{WIDTH / 2.0 - 30, HEIGHT - 35.0, WIDTH / 2.0 - 30 + length, HEIGHT - 35.0};
    }

    /** Finds a point far from the star field in frames k-1..k+1. */
    static double[] freePoint(int k, double minStarDistance) {
        for (int y = 30; y <= HEIGHT - 30; y += 10) {
            for (int x = 30; x <= WIDTH - 30; x += 10) {
                boolean ok = true;
                for (int f = Math.max(0, k - 1); f <= Math.min(FRAME_COUNT - 1, k + 1) && ok; f++) {
                    for (double[] s : starsAt(f)) {
                        if (Math.hypot(s[0] - x, s[1] - y) < minStarDistance) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (ok) return new double[]{x, y};
            }
        }
        return new double[]{WIDTH / 2.0, HEIGHT - 25.0};
    }


    /** Finds several points far from the stars and from each other. */
    static double[][] freePoints(int k, int count, double minStarDistance, double minSeparation) {
        List<double[]> out = new ArrayList<>();
        for (int y = 35; y <= HEIGHT - 35 && out.size() < count; y += 10) {
            for (int x = 35; x <= WIDTH - 35 && out.size() < count; x += 10) {
                boolean ok = true;
                for (double[] s : starsAt(k)) {
                    if (Math.hypot(s[0] - x, s[1] - y) < minStarDistance) { ok = false; break; }
                }
                if (ok) {
                    for (double[] p : out) {
                        if (Math.hypot(p[0] - x, p[1] - y) < minSeparation) { ok = false; break; }
                    }
                }
                if (ok) out.add(new double[]{x, y});
            }
        }
        return out.toArray(new double[0][]);
    }

    /** Returns whether a line segment stays at least minStarDistance from stars in frames k-1..k+1. */
    static boolean lineClear(int k, double x0, double y0, double x1, double y1, double minStarDistance) {
        for (double t = 0; t <= 1.0001; t += 0.05) {
            double px = x0 + (x1 - x0) * t;
            double py = y0 + (y1 - y0) * t;
            for (int f = Math.max(0, k - 1); f <= Math.min(FRAME_COUNT - 1, k + 1); f++) {
                for (double[] s : starsAt(f)) {
                    if (Math.hypot(s[0] - px, s[1] - py) < minStarDistance) return false;
                }
            }
        }
        return true;
    }
}
