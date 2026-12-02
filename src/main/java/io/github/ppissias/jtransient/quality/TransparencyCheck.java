/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.quality;

import io.github.ppissias.jtransient.model.DetectedObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks how much starlight each kept frame lost against the session's clearest frames (clouds, haze, dew), from the
 * fluxes of the objects that source extraction found. It warns and rejects nothing: the faint-mover search scales and
 * weights its residuals by each frame's transparency, and rejecting the cloudy frames would shorten the session.
 *
 * <p>The reference frame is the kept frame with the most objects. Its objects ranked {@value #SKIP_BRIGHTEST} to
 * {@value #LAST_RANK} by flux (the brightest skipped as possibly saturated) are the stars. Each frame's transparency is
 * the median flux ratio of the stars it has an object within {@value #MATCH_PIXELS} px of; a frame matching fewer than
 * {@value #MIN_MATCHES} has too few stars to measure, which deep cloud also causes. The clearest frames' transparency is
 * the {@value #CLEAREST_PERCENTILE} percentile, and a frame's loss is its magnitude difference from that. Frames losing
 * more than {@value #LOSS_LIMIT_MAGNITUDES} mag are flagged.</p>
 */
public final class TransparencyCheck {
    /** Frames that lost more than this, in magnitudes, against the clearest frames are flagged. */
    public static final double LOSS_LIMIT_MAGNITUDES = 1.0;
    /** The brightest reference objects skipped, as possibly saturated. */
    static final int SKIP_BRIGHTEST = 10;
    /** The faintest flux rank used as a star. */
    static final int LAST_RANK = 210;
    /** Fewest reference stars for a check. */
    static final int MIN_STARS = 20;
    /** Fewest matched stars for a frame's transparency. */
    static final int MIN_MATCHES = 10;
    /** Match radius, pixels. */
    static final double MATCH_PIXELS = 2.0;
    /** Percentile of the frames' transparency taken as the clearest frames'. */
    static final int CLEAREST_PERCENTILE = 90;

    private TransparencyCheck() { }

    /**
     * The check's result. {@code lossMagnitudes} has one entry per given frame: its loss against the clearest frames,
     * {@code +Infinity} when it matched too few stars, or NaN for a frame given as rejected.
     */
    public static final class Result {
        public boolean available;
        public String reason;
        public int referenceStars;
        public int framesMeasured;
        public double[] lossMagnitudes = new double[0];
    }

    /**
     * @param objects each frame's extracted objects, in time order (null for a frame without extraction)
     * @param rejected which frames are already rejected; they are left out and get NaN
     */
    public static Result evaluate(List<List<DetectedObject>> objects, boolean[] rejected) {
        Result result = new Result();
        int frames = objects.size();
        result.lossMagnitudes = new double[frames];
        Arrays.fill(result.lossMagnitudes, Double.NaN);
        int reference = -1;
        int measurable = 0;
        for (int k = 0; k < frames; k++) {
            if (rejected[k] || objects.get(k) == null) continue;
            measurable++;
            if (reference < 0 || objects.get(k).size() > objects.get(reference).size()) reference = k;
        }
        if (measurable < 3) {
            result.reason = "fewer than three kept frames";
            return result;
        }
        List<DetectedObject> sorted = new ArrayList<>(objects.get(reference));
        sorted.sort((a, b) -> Double.compare(b.totalFlux, a.totalFlux));
        List<DetectedObject> stars = sorted.subList(Math.min(SKIP_BRIGHTEST, sorted.size()), Math.min(LAST_RANK, sorted.size()));
        if (stars.size() < MIN_STARS) {
            result.reason = "too few stars";
            return result;
        }
        result.referenceStars = stars.size();
        double[] transparency = new double[frames];
        Arrays.fill(transparency, Double.NaN);
        double[] measured = new double[measurable];
        int m = 0;
        for (int k = 0; k < frames; k++) {
            if (rejected[k] || objects.get(k) == null) continue;
            transparency[k] = transparency(stars, objects.get(k));
            measured[m++] = transparency[k];
            if (transparency[k] > 0) result.framesMeasured++;
        }
        Arrays.sort(measured, 0, m);
        double clearest = measured[(int) Math.floor(CLEAREST_PERCENTILE / 100.0 * (m - 1))];
        if (!(clearest > 0)) {
            result.reason = "too few stars";
            return result;
        }
        for (int k = 0; k < frames; k++) {
            if (Double.isNaN(transparency[k])) continue;
            result.lossMagnitudes[k] = transparency[k] > 0 ? -2.5 * Math.log10(transparency[k] / clearest)
                    : Double.POSITIVE_INFINITY;
        }
        result.available = true;
        return result;
    }

    /** The median flux ratio of the matched stars, or 0 when fewer than {@value #MIN_MATCHES} match. */
    private static double transparency(List<DetectedObject> stars, List<DetectedObject> frame) {
        Map<Long, List<DetectedObject>> grid = new HashMap<>();
        double cell = 2 * MATCH_PIXELS;
        for (DetectedObject o : frame) {
            grid.computeIfAbsent(key((long) Math.floor(o.x / cell), (long) Math.floor(o.y / cell)), g -> new ArrayList<>()).add(o);
        }
        double[] ratios = new double[stars.size()];
        int n = 0;
        for (DetectedObject star : stars) {
            DetectedObject best = null;
            double bestDistance = MATCH_PIXELS;
            long gx = (long) Math.floor(star.x / cell), gy = (long) Math.floor(star.y / cell);
            for (long dx = -1; dx <= 1; dx++) for (long dy = -1; dy <= 1; dy++) {
                List<DetectedObject> near = grid.get(key(gx + dx, gy + dy));
                if (near == null) continue;
                for (DetectedObject o : near) {
                    double d = Math.hypot(o.x - star.x, o.y - star.y);
                    if (d < bestDistance) {
                        bestDistance = d;
                        best = o;
                    }
                }
            }
            if (best != null && star.totalFlux > 0) ratios[n++] = best.totalFlux / star.totalFlux;
        }
        if (n < MIN_MATCHES) return 0;
        Arrays.sort(ratios, 0, n);
        return n % 2 == 1 ? ratios[n / 2] : 0.5 * (ratios[n / 2 - 1] + ratios[n / 2]);
    }

    private static long key(long gx, long gy) {
        return (gx << 32) ^ (gy & 0xffffffffL);
    }
}
