/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.model.DetectedObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Registers a frame on a reference frame by their stars: the transform that takes a pixel of the frame to the same
 * point of the sky in the reference, as a homography (the model Siril registers with), with how many stars agree.
 *
 * <p>The engine itself does not register frames; this is the measurement behind registration done outside it, and
 * the check whether frames need registering at all. It works in three steps, none of which depends on the order of
 * the stars' brightness, which changes with the seeing (in crowded fields, the brightest stars of two frames are often
 * different stars, which defeats matching triangles of the brightest stars):</p>
 * <ol>
 *   <li><b>Rotation.</b> Every pair of the {@link #PATTERN_STARS} brightest stars of the frame is compared with every
 *   pair of the reference's of the same length; each agreement votes for the difference of their directions. Pairs
 *   of stars common to both frames all vote for the true rotation, chance agreements spread over all of them.</li>
 *   <li><b>Shift.</b> With that rotation, the offsets between the {@link #OFFSET_STARS} brightest stars of each frame
 *   vote in {@link #OFFSET_BIN_PX} bins: common stars all give the true shift. The best bin must stand out from the
 *   second best, away from it, by {@link #MIN_PEAK_RATIO}; otherwise the frames are not registered (ambiguous).</li>
 *   <li><b>Fit.</b> Each star of the frame is matched to the nearest reference star within a radius around its
 *   predicted place, matches farther than three times the residual are left out, and an affine map is fitted by least
 *   squares, a few times with a shrinking radius; the last rounds fit a homography, which also follows the small
 *   change of scale across the field that a large offset brings (field distortion).</li>
 * </ol>
 *
 * <p>Positions are array coordinates: x the column, y the row, as the engine's images index them. Whether a result is
 * good enough is the caller's rule ({@link Result#accepted}): many matched stars, a small residual.</p>
 */
public final class StarRegistration {
    /** Most stars kept per frame, brightest first. */
    public static final int MAX_STARS = 2000;
    /** Brightest stars whose pairs vote for the rotation. */
    static final int PATTERN_STARS = 40;
    /** Brightest stars whose offsets vote for the shift. */
    static final int OFFSET_STARS = 300;
    /** Shortest star pair used for the rotation, in pixels: shorter pairs give imprecise directions. */
    static final double MIN_PAIR_PX = 40;
    /** Rotation vote bin. */
    static final double ROTATION_BIN = Math.toRadians(0.25);
    /** Shift vote bin, in pixels. */
    static final double OFFSET_BIN_PX = 2.0;
    /** How much the best shift must out-vote the best one elsewhere. */
    static final double MIN_PEAK_RATIO = 2.0;
    /** Fewest votes for a shift to be taken. */
    static final int MIN_OFFSET_VOTES = 4;
    /** Rotations tried around each voted one, on each side, to find the one whose shift stands out most. */
    static final int ROTATION_REFINE_STEPS = 4;
    /** A shift that stands out this clearly needs no refined rotation. */
    static final double CLEAR_PEAK_RATIO = 5.0;
    /** Step of those rotations. */
    static final double ROTATION_REFINE_STEP = Math.toRadians(0.05);
    /** Rotations tried, best voted first. */
    static final int ROTATION_CANDIDATES = 3;
    private static final int FIT_ITERATIONS = 8;
    /** The last rounds of the fit that fit a homography instead of an affine map. */
    static final int HOMOGRAPHY_ITERATIONS = 3;
    /** Fewest matched stars for a homography; with fewer the map stays affine. */
    static final int MIN_HOMOGRAPHY_STARS = 50;
    private static final double FIRST_RADIUS_PX = 6.0;
    private static final double MIN_RADIUS_PX = 1.0;

    private StarRegistration() { }

    /** Star positions of a frame, brightest first. */
    public static final class Stars {
        final double[] x;
        final double[] y;

        private Stars(double[] x, double[] y) {
            this.x = x;
            this.y = y;
        }

        /** Positions given brightest first (tests, callers with their own star lists). */
        public static Stars of(double[] x, double[] y) {
            if (x.length != y.length) throw new IllegalArgumentException("x and y differ in length");
            int n = Math.min(x.length, MAX_STARS);
            return new Stars(Arrays.copyOf(x, n), Arrays.copyOf(y, n));
        }

        /** How many stars there are. */
        public int size() {
            return x.length;
        }

        /** The {@code n} brightest of these stars. */
        public Stars brightest(int n) {
            int kept = Math.max(0, Math.min(n, x.length));
            return new Stars(Arrays.copyOf(x, kept), Arrays.copyOf(y, kept));
        }
    }

    /**
     * The stars of a frame as quality control finds them (its detection threshold, smallest size and growth), keeping
     * the round ones (elongation below {@link DetectionConfig#qualityMaxElongationForFwhm}) that are neither streaks
     * nor noise, brightest first, at most {@link #MAX_STARS}.
     */
    public static Stars find(short[][] image, DetectionConfig config) {
        DetectionConfig extraction = config.clone();
        extraction.growSigmaMultiplier = config.qualityGrowSigmaMultiplier;
        List<DetectedObject> objects = SourceExtractor.extractSources(image, config.qualitySigmaMultiplier,
                config.qualityMinDetectionPixels, extraction).objects;
        List<DetectedObject> stars = new ArrayList<>();
        for (DetectedObject object : objects) {
            if (!object.isStreak && !object.isNoise && object.elongation < config.qualityMaxElongationForFwhm) stars.add(object);
        }
        stars.sort((a, b) -> Double.compare(b.totalFlux, a.totalFlux));
        int n = Math.min(stars.size(), MAX_STARS);
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            x[i] = stars.get(i).x;
            y[i] = stars.get(i).y;
        }
        return new Stars(x, y);
    }

    /**
     * How a frame maps onto the reference: the homography {@code map} (row-major 3 x 3, {@code map[8] = 1}) takes the
     * frame's pixel (x, y) to the reference, from {@code matches} stars with residual {@code rmsPx}. {@code found} is
     * false when no shift stood out (then the other values are not meaningful); {@code peakRatio} is how much the
     * chosen shift out-voted the best other one.
     */
    public record Result(boolean found, double[] map, int matches, int frameStars, int referenceStars,
                         double rmsPx, double peakRatio) {
        /** Where the frame's pixel (x, y) lands in the reference, as {x, y}. */
        public double[] apply(double x, double y) {
            return project(map, x, y);
        }

        /** The rotation at the frame's origin, in degrees counter-clockwise in array coordinates. */
        public double rotationDegrees() {
            return Math.toDegrees(Math.atan2(map[3] - map[1], map[0] + map[4]));
        }

        /** The mean scale at the frame's origin. */
        public double scale() {
            return Math.sqrt(Math.abs(map[0] * map[4] - map[1] * map[3]));
        }

        /** Of the frame's stars, the share matched. */
        public double matchedShare() {
            return Math.min(frameStars, referenceStars) == 0 ? 0 : matches / (double) Math.min(frameStars, referenceStars);
        }

        /**
         * Whether the match is unambiguous: found, at least {@code minMatches} stars and {@code minShare} of the stars
         * (of the frame with fewer) matched, residual at most {@code maxRmsPx}.
         */
        public boolean accepted(int minMatches, double minShare, double maxRmsPx) {
            return found && matches >= minMatches && matchedShare() >= minShare && rmsPx <= maxRmsPx;
        }

        /**
         * The largest distance, over the corners and the centre of a {@code width} x {@code height} frame, between
         * this map and the homography {@code other}, in pixels.
         */
        public double largestDifference(double[] other, int width, int height) {
            double largest = 0;
            for (double[] p : new double[][]{{0, 0}, {width - 1, 0}, {0, height - 1}, {width - 1, height - 1},
                    {(width - 1) / 2.0, (height - 1) / 2.0}}) {
                double[] mine = apply(p[0], p[1]);
                double[] theirs = project(other, p[0], p[1]);
                largest = Math.max(largest, Math.hypot(mine[0] - theirs[0], mine[1] - theirs[1]));
            }
            return largest;
        }
    }

    /** Where the homography {@code map} takes (x, y). */
    public static double[] project(double[] map, double x, double y) {
        double z = map[6] * x + map[7] * y + map[8];
        return new double[]{(map[0] * x + map[1] * y + map[2]) / z, (map[3] * x + map[4] * y + map[5]) / z};
    }

    /** Registers {@code frame} on {@code reference}. */
    public static Result register(Stars reference, Stars frame) {
        Result none = new Result(false, new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1}, 0, frame.size(), reference.size(), Double.NaN, 0);
        if (reference.size() < 3 || frame.size() < 3) return none;
        Result best = none;
        for (double voted : rotations(reference, frame)) {
            CancellationScope.check();
            // The voted rotation is good to a bin or so; a large frame needs it better for the shifts to agree, so the
            // rotation whose shift stands out most nearby is taken.
            double rotation = voted;
            double[] shift = shift(reference, frame, voted);
            if (shift == null || shift[2] < CLEAR_PEAK_RATIO) {
                for (int step = -ROTATION_REFINE_STEPS; step <= ROTATION_REFINE_STEPS; step++) {
                    if (step == 0) continue;
                    double trial = voted + step * ROTATION_REFINE_STEP;
                    double[] candidate = shift(reference, frame, trial);
                    if (candidate != null && (shift == null || candidate[3] > shift[3])) {
                        shift = candidate;
                        rotation = trial;
                    }
                }
            }
            if (shift == null) continue;
            double c = Math.cos(rotation), s = Math.sin(rotation);
            double[] start = {c, -s, shift[0], s, c, shift[1], 0, 0, 1};
            Result fitted = fit(reference, frame, start, shift[2]);
            if (fitted.found && (!best.found || fitted.matches > best.matches)) best = fitted;
            // Most stars agree: the other voted rotations cannot do better.
            if (best.found && best.matchedShare() >= 0.5) break;
        }
        return best;
    }

    /** The best voted rotations, best first; 0 alone when too few pairs vote. */
    static double[] rotations(Stars reference, Stars frame) {
        double[][] referencePairs = pairs(reference);
        double[][] framePairs = pairs(frame);
        int bins = (int) Math.round(2 * Math.PI / ROTATION_BIN);
        double[] votes = new double[bins];
        double[] lengths = referencePairs[0];
        for (int k = 0; k < framePairs[0].length; k++) {
            double length = framePairs[0][k];
            double tolerance = 1.0 + 0.003 * length;
            int from = lowerBound(lengths, length - tolerance);
            for (int i = from; i < lengths.length && lengths[i] <= length + tolerance; i++) {
                double turn = referencePairs[1][i] - framePairs[1][k];
                // The pair may be the same two stars in the other order: half a turn more.
                vote(votes, turn, bins);
                vote(votes, turn + Math.PI, bins);
            }
        }
        double[] smoothed = new double[bins];
        for (int i = 0; i < bins; i++) smoothed[i] = votes[(i + bins - 1) % bins] + votes[i] + votes[(i + 1) % bins];
        List<Double> chosen = new ArrayList<>();
        boolean[] used = new boolean[bins];
        for (int candidate = 0; candidate < ROTATION_CANDIDATES; candidate++) {
            int peak = -1;
            for (int i = 0; i < bins; i++) if (!used[i] && (peak < 0 || smoothed[i] > smoothed[peak])) peak = i;
            if (peak < 0 || smoothed[peak] <= 0) break;
            // The weighted centre of the peak's three bins.
            double sum = 0, weighted = 0;
            for (int d = -1; d <= 1; d++) {
                double v = votes[(peak + d + bins) % bins];
                sum += v;
                weighted += v * d;
            }
            chosen.add((peak + (sum > 0 ? weighted / sum : 0)) * ROTATION_BIN);
            for (int d = -4; d <= 4; d++) used[(peak + d + bins) % bins] = true;
        }
        if (chosen.isEmpty()) chosen.add(0.0);
        return chosen.stream().mapToDouble(Double::doubleValue).toArray();
    }

    private static void vote(double[] votes, double turn, int bins) {
        double normalized = turn % (2 * Math.PI);
        if (normalized < 0) normalized += 2 * Math.PI;
        votes[(int) Math.round(normalized / ROTATION_BIN) % bins]++;
    }

    /** Lengths (sorted) and directions of the pairs of the brightest stars: {lengths, directions}. */
    private static double[][] pairs(Stars stars) {
        int n = Math.min(PATTERN_STARS, stars.size());
        List<double[]> pairs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                double dx = stars.x[j] - stars.x[i], dy = stars.y[j] - stars.y[i];
                double length = Math.hypot(dx, dy);
                if (length >= MIN_PAIR_PX) pairs.add(new double[]{length, Math.atan2(dy, dx)});
            }
        }
        pairs.sort((a, b) -> Double.compare(a[0], b[0]));
        double[] lengths = new double[pairs.size()];
        double[] directions = new double[pairs.size()];
        for (int i = 0; i < pairs.size(); i++) {
            lengths[i] = pairs.get(i)[0];
            directions[i] = pairs.get(i)[1];
        }
        return new double[][]{lengths, directions};
    }

    private static int lowerBound(double[] sorted, double value) {
        int low = 0, high = sorted.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (sorted[middle] < value) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    /**
     * With the frame turned by {@code rotation}, the shift voted by the offsets of the brightest stars, as
     * {x, y, peakRatio, votes}; null when no shift stands out.
     */
    static double[] shift(Stars reference, Stars frame, double rotation) {
        double c = Math.cos(rotation), s = Math.sin(rotation);
        int nr = Math.min(OFFSET_STARS, reference.size()), nf = Math.min(OFFSET_STARS, frame.size());
        Map<Long, Integer> votes = new HashMap<>();
        for (int k = 0; k < nf; k++) {
            double fx = c * frame.x[k] - s * frame.y[k];
            double fy = s * frame.x[k] + c * frame.y[k];
            for (int i = 0; i < nr; i++) {
                votes.merge(pack((long) Math.floor((reference.x[i] - fx) / OFFSET_BIN_PX),
                        (long) Math.floor((reference.y[i] - fy) / OFFSET_BIN_PX)), 1, Integer::sum);
            }
        }
        // The best 2 x 2 block of bins, so that a shift on a bin border is not split.
        long bestKey = 0;
        int best = 0;
        Map<Long, Integer> blocks = new HashMap<>();
        for (Map.Entry<Long, Integer> entry : votes.entrySet()) {
            long bx = entry.getKey() >> 32, by = (int) (long) entry.getKey();
            for (int dx = -1; dx <= 0; dx++) for (int dy = -1; dy <= 0; dy++) {
                blocks.merge(pack(bx + dx, by + dy), entry.getValue(), Integer::sum);
            }
        }
        for (Map.Entry<Long, Integer> entry : blocks.entrySet()) {
            if (entry.getValue() > best) {
                best = entry.getValue();
                bestKey = entry.getKey();
            }
        }
        if (best < MIN_OFFSET_VOTES) return null;
        long bx = bestKey >> 32, by = (int) bestKey;
        int second = 0;
        for (Map.Entry<Long, Integer> entry : blocks.entrySet()) {
            long ox = entry.getKey() >> 32, oy = (int) (long) entry.getKey();
            if (Math.abs(ox - bx) <= 2 && Math.abs(oy - by) <= 2) continue;
            second = Math.max(second, entry.getValue());
        }
        double ratio = second == 0 ? Double.POSITIVE_INFINITY : best / (double) second;
        if (ratio < MIN_PEAK_RATIO) return null;
        // The mean of the offsets inside the best block.
        double sumX = 0, sumY = 0;
        int count = 0;
        double x0 = bx * OFFSET_BIN_PX, y0 = by * OFFSET_BIN_PX;
        for (int k = 0; k < nf; k++) {
            double fx = c * frame.x[k] - s * frame.y[k];
            double fy = s * frame.x[k] + c * frame.y[k];
            for (int i = 0; i < nr; i++) {
                double ox = reference.x[i] - fx, oy = reference.y[i] - fy;
                if (ox >= x0 && ox < x0 + 2 * OFFSET_BIN_PX && oy >= y0 && oy < y0 + 2 * OFFSET_BIN_PX) {
                    sumX += ox;
                    sumY += oy;
                    count++;
                }
            }
        }
        return new double[]{sumX / count, sumY / count, ratio, best};
    }

    private static long pack(long x, long y) {
        return (x << 32) | (y & 0xffffffffL);
    }

    /**
     * Matches the stars around {@code start} and fits the map, shrinking the match radius: an affine map first, a
     * homography in the last {@link #HOMOGRAPHY_ITERATIONS} rounds when enough stars agree.
     */
    static Result fit(Stars reference, Stars frame, double[] start, double peakRatio) {
        SpatialIndex index = new SpatialIndex(reference);
        double[] map = start.clone();
        double radius = FIRST_RADIUS_PX;
        int matches = 0;
        double rms = Double.NaN;
        for (int iteration = 0; iteration < FIT_ITERATIONS; iteration++) {
            List<int[]> pairs = new ArrayList<>();
            List<Double> residuals = new ArrayList<>();
            for (int k = 0; k < frame.size(); k++) {
                double[] p = project(map, frame.x[k], frame.y[k]);
                int i = index.nearest(p[0], p[1], radius);
                if (i < 0) continue;
                pairs.add(new int[]{k, i});
                residuals.add(Math.hypot(reference.x[i] - p[0], reference.y[i] - p[1]));
            }
            if (pairs.size() < 3) return new Result(false, map, pairs.size(), frame.size(), reference.size(), Double.NaN, peakRatio);
            // Leave out matches farther than three times the typical residual (after the first, coarse round).
            double limit = iteration == 0 ? radius : Math.max(0.3, 3 * rmsOf(residuals));
            List<int[]> kept = new ArrayList<>();
            for (int p = 0; p < pairs.size(); p++) if (residuals.get(p) <= limit) kept.add(pairs.get(p));
            if (kept.size() < 3) return new Result(false, map, kept.size(), frame.size(), reference.size(), Double.NaN, peakRatio);
            boolean homography = iteration >= FIT_ITERATIONS - HOMOGRAPHY_ITERATIONS && kept.size() >= MIN_HOMOGRAPHY_STARS;
            double[] next = homography ? homography(reference, frame, kept) : affine(reference, frame, kept);
            if (next == null) return new Result(false, map, kept.size(), frame.size(), reference.size(), Double.NaN, peakRatio);
            map = next;
            matches = kept.size();
            double sum = 0;
            for (int[] pair : kept) {
                double[] p = project(map, frame.x[pair[0]], frame.y[pair[0]]);
                double dx = reference.x[pair[1]] - p[0], dy = reference.y[pair[1]] - p[1];
                sum += dx * dx + dy * dy;
            }
            rms = Math.sqrt(sum / matches);
            radius = Math.max(MIN_RADIUS_PX, Math.min(FIRST_RADIUS_PX, 5 * rms));
        }
        return new Result(true, map, matches, frame.size(), reference.size(), rms, peakRatio);
    }

    private static double rmsOf(List<Double> values) {
        double sum = 0;
        for (double v : values) sum += v * v;
        return Math.sqrt(sum / values.size());
    }

    /** The affine map taking the frame's matched stars to the reference's, by least squares; null when degenerate. */
    private static double[] affine(Stars reference, Stars frame, List<int[]> pairs) {
        // Centred for numerical stability.
        double mx = 0, my = 0;
        for (int[] p : pairs) {
            mx += frame.x[p[0]];
            my += frame.y[p[0]];
        }
        mx /= pairs.size();
        my /= pairs.size();
        double sxx = 0, sxy = 0, syy = 0, sx = 0, sy = 0, n = pairs.size();
        double bx0 = 0, bx1 = 0, bx2 = 0, by0 = 0, by1 = 0, by2 = 0;
        for (int[] p : pairs) {
            double u = frame.x[p[0]] - mx, v = frame.y[p[0]] - my;
            double X = reference.x[p[1]], Y = reference.y[p[1]];
            sxx += u * u;
            sxy += u * v;
            syy += v * v;
            sx += u;
            sy += v;
            bx0 += u * X;
            bx1 += v * X;
            bx2 += X;
            by0 += u * Y;
            by1 += v * Y;
            by2 += Y;
        }
        double[][] m = {{sxx, sxy, sx}, {sxy, syy, sy}, {sx, sy, n}};
        double[] px = solve3(m, new double[]{bx0, bx1, bx2});
        double[] py = solve3(m, new double[]{by0, by1, by2});
        if (px == null || py == null) return null;
        // x' = px0 (x - mx) + px1 (y - my) + px2
        return new double[]{px[0], px[1], px[2] - px[0] * mx - px[1] * my, py[0], py[1], py[2] - py[0] * mx - py[1] * my, 0, 0, 1};
    }

    /**
     * The homography taking the frame's matched stars to the reference's, by linear least squares on coordinates
     * centred and scaled to about 1 (for a well-conditioned system); null when degenerate.
     */
    private static double[] homography(Stars reference, Stars frame, List<int[]> pairs) {
        double fx = 0, fy = 0, rx = 0, ry = 0;
        for (int[] p : pairs) {
            fx += frame.x[p[0]];
            fy += frame.y[p[0]];
            rx += reference.x[p[1]];
            ry += reference.y[p[1]];
        }
        int n = pairs.size();
        fx /= n;
        fy /= n;
        rx /= n;
        ry /= n;
        double fs = 0, rs = 0;
        for (int[] p : pairs) {
            fs += Math.hypot(frame.x[p[0]] - fx, frame.y[p[0]] - fy);
            rs += Math.hypot(reference.x[p[1]] - rx, reference.y[p[1]] - ry);
        }
        fs = fs > 0 ? n / fs : 1;
        rs = rs > 0 ? n / rs : 1;
        double[][] normal = new double[8][8];
        double[] right = new double[8];
        for (int[] p : pairs) {
            double x = (frame.x[p[0]] - fx) * fs, y = (frame.y[p[0]] - fy) * fs;
            double X = (reference.x[p[1]] - rx) * rs, Y = (reference.y[p[1]] - ry) * rs;
            double[][] rows = {{x, y, 1, 0, 0, 0, -X * x, -X * y}, {0, 0, 0, x, y, 1, -Y * x, -Y * y}};
            double[] values = {X, Y};
            for (int r = 0; r < 2; r++) {
                for (int i = 0; i < 8; i++) {
                    right[i] += rows[r][i] * values[r];
                    for (int j = 0; j < 8; j++) normal[i][j] += rows[r][i] * rows[r][j];
                }
            }
        }
        double[] h = solve(normal, right);
        if (h == null) return null;
        // Undo the normalisation: map = R^-1 * H * F, with F = [fs 0 -fs fx; 0 fs -fs fy; 0 0 1], R likewise.
        double[] hn = {h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7], 1};
        double[] f = {fs, 0, -fs * fx, 0, fs, -fs * fy, 0, 0, 1};
        double[] rInverse = {1 / rs, 0, rx, 0, 1 / rs, ry, 0, 0, 1};
        double[] map = multiply(rInverse, multiply(hn, f));
        for (int i = 0; i < 9; i++) map[i] /= map[8];
        return map;
    }

    private static double[] multiply(double[] a, double[] b) {
        double[] r = new double[9];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) for (int k = 0; k < 3; k++) r[3 * i + j] += a[3 * i + k] * b[3 * k + j];
        return r;
    }

    /** Solves {@code a x = b} by Gaussian elimination with partial pivoting; null when singular. */
    private static double[] solve(double[][] a, double[] b) {
        int n = b.length;
        double[][] m = new double[n][];
        for (int i = 0; i < n; i++) {
            m[i] = Arrays.copyOf(a[i], n + 1);
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int row = col + 1; row < n; row++) if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) pivot = row;
            if (Math.abs(m[pivot][col]) < 1e-12) return null;
            double[] swap = m[col];
            m[col] = m[pivot];
            m[pivot] = swap;
            for (int row = col + 1; row < n; row++) {
                double factor = m[row][col] / m[col][col];
                for (int k = col; k <= n; k++) m[row][k] -= factor * m[col][k];
            }
        }
        double[] x = new double[n];
        for (int row = n - 1; row >= 0; row--) {
            double sum = m[row][n];
            for (int k = row + 1; k < n; k++) sum -= m[row][k] * x[k];
            x[row] = sum / m[row][row];
        }
        return x;
    }

    private static double[] solve3(double[][] m, double[] b) {
        double det = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
                - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
                + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
        if (Math.abs(det) < 1e-9) return null;
        double[] r = new double[3];
        for (int col = 0; col < 3; col++) {
            double[][] a = {m[0].clone(), m[1].clone(), m[2].clone()};
            for (int row = 0; row < 3; row++) a[row][col] = b[row];
            r[col] = (a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1])
                    - a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0])
                    + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])) / det;
        }
        return r;
    }

    /** Nearest reference star within a radius, on a grid of cells. */
    private static final class SpatialIndex {
        private static final double CELL = 8.0;
        private final Stars stars;
        private final Map<Long, List<Integer>> cells = new HashMap<>();

        SpatialIndex(Stars stars) {
            this.stars = stars;
            for (int i = 0; i < stars.size(); i++) {
                cells.computeIfAbsent(pack((long) Math.floor(stars.x[i] / CELL), (long) Math.floor(stars.y[i] / CELL)),
                        key -> new ArrayList<>()).add(i);
            }
        }

        int nearest(double x, double y, double radius) {
            long cx0 = (long) Math.floor((x - radius) / CELL), cx1 = (long) Math.floor((x + radius) / CELL);
            long cy0 = (long) Math.floor((y - radius) / CELL), cy1 = (long) Math.floor((y + radius) / CELL);
            int best = -1;
            double bestDistance = radius;
            for (long cx = cx0; cx <= cx1; cx++) {
                for (long cy = cy0; cy <= cy1; cy++) {
                    List<Integer> cell = cells.get(pack(cx, cy));
                    if (cell == null) continue;
                    for (int i : cell) {
                        double d = Math.hypot(stars.x[i] - x, stars.y[i] - y);
                        if (d <= bestDistance) {
                            bestDistance = d;
                            best = i;
                        }
                    }
                }
            }
            return best;
        }
    }
}
