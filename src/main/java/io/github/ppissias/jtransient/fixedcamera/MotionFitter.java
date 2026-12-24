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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Fits the projective rigid-rotation motion model to matched stars over a whole segment.
 *
 * <p>The fit starts from consecutive-frame matches, adds longer-baseline matches at time
 * separations of 5, 15 and 30 minutes (each capped at the segment span, so the baselines are the
 * same arcs whatever the cadence), and minimises a Huber-weighted residual with a
 * Levenberg-Marquardt search. After the pole and focal length are anchored, the
 * rotation rate is measured separately against the recorded intervals.</p>
 *
 * <p>The whole fit runs for an ordinary (rectilinear) lens and again for a radial lens (fisheye or
 * distorted), which has one more parameter. That model is taken only when it places the stars of the
 * long-baseline frame pairs clearly better.</p>
 */
final class MotionFitter {
    private static final double HUBER_DELTA_PX = 0.5;
    private static final double[] PARAM_STEPS = {1e-6, 1e-3, 1e-3, 1e-6, 1e-6, 1e-5};
    /** Radial-lens focal lengths tried, as fractions of the frame diagonal. */
    private static final double[] RADIAL_FOCAL_STARTS = {0.24, 0.32, 0.55, 1.0};
    /** Range of the cubic radial coefficient; the lower end keeps the radius growing out to the horizon. */
    private static final double MIN_RADIAL_K3 = -0.1;
    private static final double MAX_RADIAL_K3 = 0.35;
    /** Shortest radial-lens focal length in pixels. */
    private static final double MIN_RADIAL_FOCAL_PX = 60.0;
    /** Consecutive frame pairs on which the radial lens's first guesses are compared. */
    private static final int RADIAL_START_PAIRS = 8;
    /** How far a star may be from its predicted place to be matched while the radial lens is fitted, in pixels. */
    private static final double RADIAL_MATCH_PX = 4.0;
    /** Fewest matched stars from which the six-parameter radial model is fitted. */
    private static final int MIN_RADIAL_MATCHES = 60;
    /** The radial model is taken when its star placement error is below this fraction of the rectilinear one. */
    private static final double RADIAL_MAX_ERROR_RATIO = 0.8;
    /** Distance in pixels at which a star without a nearby counterpart stops adding to the placement error. */
    private static final double PLACEMENT_LIMIT_PX = 3.0;
    /** The speed of the stars is measured on frames far enough apart that a typical star moves at least this far. */
    private static final double TIME_CHECK_MOTION_PX = 1.5;

    /** One matched star pair between two frames. */
    private static final class PairData {
        final double[] ax;
        final double[] ay;
        final double[] bx;
        final double[] by;
        final double dtSeconds;

        PairData(double[] ax, double[] ay, double[] bx, double[] by, double dtSeconds) {
            this.ax = ax;
            this.ay = ay;
            this.bx = bx;
            this.by = by;
            this.dtSeconds = dtSeconds;
        }

        int size() {
            return ax.length;
        }
    }

    /** Result of a single Levenberg-Marquardt fit. */
    private static final class FitResult {
        final double[] params;
        final double rms;
        final double median;
        final int matches;

        FitResult(double[] params, double rms, double median, int matches) {
            this.params = params;
            this.rms = rms;
            this.median = median;
            this.matches = matches;
        }
    }

    private MotionFitter() {
    }

    /**
     * Fits a motion model for one segment.
     *
     * @param width frame width in pixels
     * @param height frame height in pixels
     * @param frames star measurements of the segment in time order
     * @param foregroundMask foreground mask (true excluded)
     * @param hotPixelMask hot-pixel mask (true excluded)
     * @param settings captured settings
     * @return fitted motion model, or null when fewer than two frames with valid times or too few matches exist
     */
    static MotionModel fit(int width, int height, List<StarFrame> frames, boolean[][] foregroundMask,
                           boolean[][] hotPixelMask, CameraSettings settings) {
        if (frames.size() < 2) return null;
        // Filter star lists: inside frame, outside excluded masks, and with a typical star width.
        double medianFwhm = medianStarFwhm(frames, width, height, foregroundMask, hotPixelMask);
        List<List<double[]>> filtered = new ArrayList<>();
        for (StarFrame sf : frames) {
            List<double[]> list = new ArrayList<>();
            for (DetectedStar s : sf.stars) {
                if (s.x < 4 || s.y < 4 || s.x > width - 5 || s.y > height - 5) continue;
                int ix = (int) Math.round(s.x);
                int iy = (int) Math.round(s.y);
                if (foregroundMask[iy][ix] || hotPixelMask[iy][ix]) continue;
                if (Double.isFinite(s.fwhmMajor) && medianFwhm > 0) {
                    if (s.fwhmMajor < 0.5 * medianFwhm || s.fwhmMajor > 1.6 * medianFwhm) continue;
                }
                list.add(new double[]{s.x, s.y});
            }
            filtered.add(list);
        }

        // Consecutive-frame pairs, sampled across the segment.
        List<PairData> consecutive = new ArrayList<>();
        int sampleStride = Math.max(1, frames.size() / 48);
        for (int i = 0; i + 1 < frames.size(); i += sampleStride) {
            double dt = (frames.get(i + 1).timestampMillis - frames.get(i).timestampMillis) / 1000.0;
            if (!(dt > 0)) continue;
            PairData p = matchUnpredicted(filtered.get(i), filtered.get(i + 1), dt,
                    settings.starMatchRadiusPx, width, height);
            if (p != null && p.size() >= 6) consecutive.add(p);
        }
        if (consecutive.isEmpty()) return null;

        List<int[]> checks = new ArrayList<>();
        FitResult best = fitRectilinear(filtered, frames, consecutive,
                List.of(initialParams(consecutive, width, height, settings.initialFocalLengthPx)),
                checks, settings, width, height);
        int matched = 0;
        for (PairData p : consecutive) matched += p.size();
        if (matched >= MIN_RADIAL_MATCHES) {
            List<double[]> starts = new ArrayList<>();
            for (double fraction : RADIAL_FOCAL_STARTS) {
                double focal = Math.max(MIN_RADIAL_FOCAL_PX, fraction * Math.hypot(width, height));
                starts.add(Arrays.copyOf(initialParams(consecutive, width, height, focal), 6));
            }
            FitResult radial = fitRadial(filtered, frames, consecutive, starts, checks, settings, width, height);
            if (placementRatio(radial.params, best.params, filtered, frames, checks) < RADIAL_MAX_ERROR_RATIO) {
                best = radial;
            }
        }

        // Fit metrics on the consecutive pairs at the recorded times.
        double[] residuals = residuals(best.params, consecutive, 1.0);
        double rms = Math.sqrt(meanSquare(residuals));
        double median = median(residuals);
        double ratio = measureTimeScale(best.params, timeCheckPairs(best.params, filtered, frames, consecutive,
                settings, width, height));
        String message = "";
        if (ratio < 0.8 || ratio > 1.25) {
            message = String.format(Locale.ROOT,
                    "star motion is %.2fx what a fixed camera would show: tracked mount or wrong times", ratio);
        }
        return modelOf(best.params, rms, median, best.matches, ratio, message);
    }

    /** Builds the model of a parameter vector: five parameters for a rectilinear lens, six for a radial one. */
    private static MotionModel modelOf(double[] p, double rms, double median, int matches, double ratio,
                                       String message) {
        return p.length > 5
                ? new MotionModel(MotionModel.Projection.RADIAL, p[0], p[1], p[2], p[3], p[4], p[5],
                        rms, median, matches, ratio, message)
                : new MotionModel(p[0], p[1], p[2], p[3], p[4], rms, median, matches, ratio, message);
    }

    /**
     * Fits a radial lens. The first fit, on consecutive frames, fixes the long arcs only roughly, so the time between
     * the paired frames grows threefold at a time: each step matches the stars with the model so far, within a few
     * pixels, and fits all pairs again.
     *
     * @param starts first guesses of the six parameters
     * @param usedPairs receives the frame pairs {@code {first, second}} of the last step
     */
    private static FitResult fitRadial(List<List<double[]>> filtered, List<StarFrame> frames,
                                       List<PairData> consecutive, List<double[]> starts, List<int[]> usedPairs,
                                       CameraSettings settings, int width, int height) {
        // The guesses are far apart: compare them on a few frame pairs, then fit all pairs from the best one.
        List<PairData> few = new ArrayList<>();
        int step = Math.max(1, consecutive.size() / RADIAL_START_PAIRS);
        for (int i = 0; i < consecutive.size(); i += step) few.add(consecutive.get(i));
        FitResult best = fitWithRestarts(few, starts, width, height);
        best = levenbergMarquardt(consecutive, best.params, width, height);
        double[] intervals = consecutive.stream().mapToDouble(p -> p.dtSeconds).toArray();
        double longest = 0;
        for (double baseline : settings.longBaselineSeconds) longest = Math.max(longest, baseline);
        longest = Math.min(longest, secondsBetween(frames, 0, frames.size() - 1));
        List<Double> baselines = new ArrayList<>();
        List<int[]> matchedPairs = new ArrayList<>();
        for (double t = median(intervals); t < longest; ) {
            t = Math.min(longest, 3 * t);
            baselines.add(t);
            MotionModel model = modelOf(best.params, 0, 0, 0, 1.0, "");
            List<PairData> pairs = new ArrayList<>(consecutive);
            matchedPairs.clear();
            for (double baseline : baselines) {
                for (int[] pair : pairsApart(frames, baseline)) {
                    PairData p = matchPredicted(filtered.get(pair[0]), filtered.get(pair[1]),
                            secondsBetween(frames, pair[0], pair[1]), model, RADIAL_MATCH_PX, width, height);
                    if (p == null || p.size() < 4) continue;
                    pairs.add(p);
                    matchedPairs.add(pair);
                }
            }
            best = levenbergMarquardt(pairs, best.params, width, height);
        }
        usedPairs.addAll(matchedPairs);
        return best;
    }

    /** Up to 12 frame pairs spread over the segment whose times are at least the given seconds apart. */
    private static List<int[]> pairsApart(List<StarFrame> frames, double seconds) {
        List<int[]> out = new ArrayList<>();
        int stride = Math.max(1, frames.size() / 12);
        for (int i = 0; i < frames.size() - 1 && out.size() < 12; i += stride) {
            int j = i + 1;
            while (j < frames.size() && secondsBetween(frames, i, j) < seconds - 0.5) j++;
            if (j < frames.size()) out.add(new int[]{i, j});
        }
        return out;
    }

    /** Seconds from one frame to another. */
    private static double secondsBetween(List<StarFrame> frames, int from, int to) {
        return (frames.get(to).timestampMillis - frames.get(from).timestampMillis) / 1000.0;
    }

    /**
     * Fits a rectilinear lens to the consecutive pairs, then again with the long baselines it can match.
     *
     * @param usedPairs receives the frame pairs {@code {first, second}} matched over long baselines
     */
    private static FitResult fitRectilinear(List<List<double[]>> filtered, List<StarFrame> frames,
                                            List<PairData> consecutive, List<double[]> starts, List<int[]> usedPairs,
                                            CameraSettings settings, int width, int height) {
        FitResult best = fitWithRestarts(consecutive, starts, width, height);

        // Add long-baseline pairs matched with the first model, then refit. Baselines are times, not
        // frame counts, so a 5 s cadence anchors the pole and focal length on the same arcs as 17 s.
        List<PairData> longPairs = new ArrayList<>(consecutive);
        double spanSeconds = (frames.get(frames.size() - 1).timestampMillis - frames.get(0).timestampMillis) / 1000.0;
        boolean[][] usedPair = new boolean[frames.size()][frames.size()];
        if (spanSeconds > 0) {
            MotionModel model = modelOf(best.params, 0, 0, 0, 1.0, "");
            for (double wanted : settings.longBaselineSeconds) {
                if (!(wanted > 0)) continue;
                double target = Math.min(wanted, spanSeconds);
                if (!(target > 0)) continue;
                // Each baseline contributes up to 12 pairs spread over the segment, at the frame pair
                // whose time separation is closest to the target on or after it.
                int added = 0;
                int stride = Math.max(1, frames.size() / 12);
                for (int i = 0; i < frames.size() - 1 && added < 12; i += stride) {
                    long targetMs = frames.get(i).timestampMillis + Math.round(target * 1000.0);
                    int j = i + 1;
                    while (j < frames.size() && frames.get(j).timestampMillis < targetMs) j++;
                    if (j >= frames.size() && i > 0) j = frames.size() - 1;
                    if (j <= i) continue;
                    if (target >= spanSeconds - 1e-6) {
                        // The full span is one pair: first to last.
                        if (i != 0) continue;
                        j = frames.size() - 1;
                    }
                    if (usedPair[i][j]) continue;
                    double dt = (frames.get(j).timestampMillis - frames.get(i).timestampMillis) / 1000.0;
                    if (!(dt > 0)) continue;
                    PairData p = matchPredicted(filtered.get(i), filtered.get(j), dt, model, 5.0,
                            width, height);
                    if (p != null && p.size() >= 4) {
                        usedPair[i][j] = true;
                        longPairs.add(p);
                        usedPairs.add(new int[]{i, j});
                        added++;
                    }
                }
            }
        }
        if (longPairs.size() > consecutive.size()) {
            FitResult refit = fitWithRestarts(longPairs, List.of(best.params), width, height);
            if (refit.matches > 0) best = refit;
        }
        return best;
    }

    /**
     * Compares how well two models place the stars over the given frame pairs: the sum of the squared distances from
     * each predicted star to the nearest star seen, first model over second. A distance counts up to
     * {@link #PLACEMENT_LIMIT_PX}. Sources that neither model can follow (branches, noise, stars behind a cloud) are
     * left out, or many of them would hide a clear difference.
     *
     * @return the ratio, or 1 when no star can be compared
     */
    private static double placementRatio(double[] first, double[] second, List<List<double[]>> stars,
                                         List<StarFrame> frames, List<int[]> pairs) {
        MotionModel a = modelOf(first, 0, 0, 0, 1.0, "");
        MotionModel b = modelOf(second, 0, 0, 0, 1.0, "");
        double limit = PLACEMENT_LIMIT_PX * PLACEMENT_LIMIT_PX;
        double sumA = 0, sumB = 0;
        for (int[] pair : pairs) {
            double dt = (frames.get(pair[1]).timestampMillis - frames.get(pair[0]).timestampMillis) / 1000.0;
            for (double[] star : stars.get(pair[0])) {
                double[] pa = a.predict(star[0], star[1], dt);
                double[] pb = b.predict(star[0], star[1], dt);
                double nearA = limit, nearB = limit;
                for (double[] seen : stars.get(pair[1])) {
                    nearA = Math.min(nearA, squaredDistance(seen, pa));
                    nearB = Math.min(nearB, squaredDistance(seen, pb));
                }
                if (nearA >= limit && nearB >= limit) continue;
                sumA += nearA;
                sumB += nearB;
            }
        }
        return sumB > 0 ? sumA / sumB : 1;
    }

    /** Squared distance between two points. */
    private static double squaredDistance(double[] a, double[] b) {
        double dx = a[0] - b[0];
        double dy = a[1] - b[1];
        return dx * dx + dy * dy;
    }

    /**
     * Returns the median finite major FWHM of stars outside the foreground and hot-pixel masks, or
     * 0 when none is measured. Foreground structures can fill most selected stars with broad blobs;
     * including them would push the median far above the open-sky star width and reject the stars
     * the motion fit needs.
     */
    private static double medianStarFwhm(List<StarFrame> frames, int width, int height,
                                         boolean[][] foregroundMask, boolean[][] hotPixelMask) {
        List<Double> values = new ArrayList<>();
        for (StarFrame sf : frames) {
            for (DetectedStar s : sf.stars) {
                if (!(Double.isFinite(s.fwhmMajor) && s.fwhmMajor > 0)) continue;
                if (s.x < 4 || s.y < 4 || s.x > width - 5 || s.y > height - 5) continue;
                int ix = (int) Math.round(s.x);
                int iy = (int) Math.round(s.y);
                if (foregroundMask[iy][ix] || hotPixelMask[iy][ix]) continue;
                values.add(s.fwhmMajor);
                if (values.size() > 4000) break;
            }
        }
        if (values.isEmpty()) return 0;
        double[] a = new double[values.size()];
        for (int i = 0; i < a.length; i++) a[i] = values.get(i);
        Arrays.sort(a);
        return a[a.length / 2];
    }

    /** Matches two star lists by mutual nearest neighbours without a motion prediction. */
    private static PairData matchUnpredicted(List<double[]> a, List<double[]> b, double dt, double radius,
                                             int width, int height) {
        int na = a.size();
        int nb = b.size();
        if (na == 0 || nb == 0) return null;
        int[] nearestB = new int[na];
        double[] distB = new double[na];
        int[] nearestA = new int[nb];
        double[] distA = new double[nb];
        Arrays.fill(nearestB, -1);
        Arrays.fill(nearestA, -1);
        Arrays.fill(distB, Double.MAX_VALUE);
        Arrays.fill(distA, Double.MAX_VALUE);
        double r2 = radius * radius;
        for (int i = 0; i < na; i++) {
            double ax = a.get(i)[0];
            double ay = a.get(i)[1];
            for (int j = 0; j < nb; j++) {
                double dx = b.get(j)[0] - ax;
                double dy = b.get(j)[1] - ay;
                double d2 = dx * dx + dy * dy;
                if (d2 < distB[i]) {
                    distB[i] = d2;
                    nearestB[i] = j;
                }
                if (d2 < distA[j]) {
                    distA[j] = d2;
                    nearestA[j] = i;
                }
            }
        }
        int count = 0;
        for (int i = 0; i < na; i++) {
            int j = nearestB[i];
            if (j >= 0 && distB[i] <= r2 && nearestA[j] == i) {
                double dx = b.get(j)[0] - a.get(i)[0];
                double dy = b.get(j)[1] - a.get(i)[1];
                if (dx * dx + dy * dy > 0.15 * 0.15) count++;
            }
        }
        if (count == 0) return null;
        double[] ax = new double[count], ay = new double[count], bx = new double[count], by = new double[count];
        int k = 0;
        for (int i = 0; i < na; i++) {
            int j = nearestB[i];
            if (j >= 0 && distB[i] <= r2 && nearestA[j] == i) {
                double dx = b.get(j)[0] - a.get(i)[0];
                double dy = b.get(j)[1] - a.get(i)[1];
                if (dx * dx + dy * dy > 0.15 * 0.15) {
                    ax[k] = a.get(i)[0];
                    ay[k] = a.get(i)[1];
                    bx[k] = b.get(j)[0];
                    by[k] = b.get(j)[1];
                    k++;
                }
            }
        }
        return new PairData(ax, ay, bx, by, dt);
    }

    /** Matches two star lists using the model prediction, with mutual nearest neighbours. */
    private static PairData matchPredicted(List<double[]> a, List<double[]> b, double dt, MotionModel model,
                                           double radius, int width, int height) {
        int na = a.size();
        int nb = b.size();
        if (na == 0 || nb == 0) return null;
        double[] px = new double[na];
        double[] py = new double[na];
        for (int i = 0; i < na; i++) {
            double[] pred = model.predict(a.get(i)[0], a.get(i)[1], dt);
            px[i] = pred[0];
            py[i] = pred[1];
        }
        int[] nearestB = new int[na];
        double[] distB = new double[na];
        int[] nearestA = new int[nb];
        double[] distA = new double[nb];
        Arrays.fill(nearestB, -1);
        Arrays.fill(nearestA, -1);
        Arrays.fill(distB, Double.MAX_VALUE);
        Arrays.fill(distA, Double.MAX_VALUE);
        double r2 = radius * radius;
        for (int i = 0; i < na; i++) {
            for (int j = 0; j < nb; j++) {
                double dx = b.get(j)[0] - px[i];
                double dy = b.get(j)[1] - py[i];
                double d2 = dx * dx + dy * dy;
                if (d2 < distB[i]) {
                    distB[i] = d2;
                    nearestB[i] = j;
                }
                if (d2 < distA[j]) {
                    distA[j] = d2;
                    nearestA[j] = i;
                }
            }
        }
        int count = 0;
        for (int i = 0; i < na; i++) {
            int j = nearestB[i];
            if (j >= 0 && distB[i] <= r2 && nearestA[j] == i) count++;
        }
        if (count == 0) return null;
        double[] ax = new double[count], ay = new double[count], bx = new double[count], by = new double[count];
        int k = 0;
        for (int i = 0; i < na; i++) {
            int j = nearestB[i];
            if (j >= 0 && distB[i] <= r2 && nearestA[j] == i) {
                ax[k] = a.get(i)[0];
                ay[k] = a.get(i)[1];
                bx[k] = b.get(j)[0];
                by[k] = b.get(j)[1];
                k++;
            }
        }
        return new PairData(ax, ay, bx, by, dt);
    }

    /** Initial parameter guess from the affine displacement field of the best-filled pair. */
    private static double[] initialParams(List<PairData> pairs, int width, int height, double focalGuess) {
        PairData p = pairs.get(0);
        for (PairData q : pairs) {
            if (q.size() > p.size()) p = q;
        }
        int n = p.size();
        double cx = width / 2.0;
        double cy = height / 2.0;
        double s00 = n, s01 = 0, s02 = 0, s11 = 0, s12 = 0, s22 = 0;
        double bx0 = 0, bx1 = 0, bx2 = 0, by0 = 0, by1 = 0, by2 = 0;
        for (int i = 0; i < n; i++) {
            double X = (p.ax[i] - cx) / (width / 2.0);
            double Y = (p.ay[i] - cy) / (height / 2.0);
            double dx = p.bx[i] - p.ax[i];
            double dy = p.by[i] - p.ay[i];
            s01 += X;
            s02 += Y;
            s11 += X * X;
            s12 += X * Y;
            s22 += Y * Y;
            bx0 += dx;
            bx1 += X * dx;
            bx2 += Y * dx;
            by0 += dy;
            by1 += X * dy;
            by2 += Y * dy;
        }
        double[][] A = {{s00, s01, s02}, {s01, s11, s12}, {s02, s12, s22}};
        double[] dxc = solve3(A, new double[]{bx0, bx1, bx2});
        double[] dyc = solve3(A, new double[]{by0, by1, by2});
        double omegaDtF = MotionModel.SIDEREAL_RATE_RAD_PER_SECOND * p.dtSeconds * focalGuess;
        double px = -dyc[0] / omegaDtF;
        double py = dxc[0] / omegaDtF;
        double pn = Math.hypot(px, py);
        if (pn > 0.98) {
            px = px / pn * 0.98;
            py = py / pn * 0.98;
        }
        double pz = Math.sqrt(Math.max(1e-6, 1 - px * px - py * py));
        double alpha = Math.acos(pz);
        double beta = Math.atan2(py, px);
        return new double[]{Math.log(focalGuess), cx, cy, alpha, beta};
    }

    /** Solves a 3x3 linear system with partial pivoting. */
    private static double[] solve3(double[][] a, double[] b) {
        double[][] m = {{a[0][0], a[0][1], a[0][2], b[0]}, {a[1][0], a[1][1], a[1][2], b[1]},
                {a[2][0], a[2][1], a[2][2], b[2]}};
        for (int col = 0; col < 3; col++) {
            int piv = col;
            for (int r = col + 1; r < 3; r++) if (Math.abs(m[r][col]) > Math.abs(m[piv][col])) piv = r;
            double[] tmp = m[col];
            m[col] = m[piv];
            m[piv] = tmp;
            double v = m[col][col];
            if (Math.abs(v) < 1e-12) continue;
            for (int c = col; c < 4; c++) m[col][c] /= v;
            for (int r = 0; r < 3; r++) {
                if (r == col) continue;
                double f = m[r][col];
                for (int c = col; c < 4; c++) m[r][c] -= f * m[col][c];
            }
        }
        return new double[]{m[0][3], m[1][3], m[2][3]};
    }

    /**
     * Runs the fit from each initial guess and its mirrored-pole variant; a single guess is also tried with a
     * longer and a shorter focal length.
     */
    private static FitResult fitWithRestarts(List<PairData> pairs, List<double[]> guesses, int width, int height) {
        List<double[]> starts = new ArrayList<>();
        for (double[] guess : guesses) {
            starts.add(guess.clone());
            double[] mirrored = guess.clone();
            mirrored[3] = Math.PI - mirrored[3];
            mirrored[4] = mirrored[4] + Math.PI;
            if (mirrored[4] > Math.PI) mirrored[4] -= 2 * Math.PI;
            starts.add(mirrored);
        }
        if (guesses.size() == 1) addScaledFocals(starts, guesses.get(0));
        FitResult best = null;
        for (double[] start : starts) {
            FitResult r = levenbergMarquardt(pairs, start, width, height);
            if (best == null || r.rms < best.rms) best = r;
        }
        return best;
    }

    /** Adds a guess with a longer and one with a shorter focal length. */
    private static void addScaledFocals(List<double[]> starts, double[] init) {
        double[] scaledUp = init.clone();
        scaledUp[0] += Math.log(1.6);
        starts.add(scaledUp);
        double[] scaledDown = init.clone();
        scaledDown[0] -= Math.log(1.6);
        starts.add(scaledDown);
    }

    /** Huber-weighted Levenberg-Marquardt fit of all parameters in {@code start}. */
    private static FitResult levenbergMarquardt(List<PairData> pairs, double[] start, int width, int height) {
        int n = start.length;
        double[] params = start.clone();
        clampParams(params, width, height);
        double cost = robustCost(params, pairs, 1.0);
        double lambda = 1e-3;
        double[] residuals = residuals(params, pairs, 1.0);
        int m = residuals.length;
        for (int iteration = 0; iteration < 60; iteration++) {
            double[] weights = huberWeights(residuals);
            double[][] jac = new double[n][m];
            double[] base = predictedResiduals(params, pairs);
            for (int k = 0; k < n; k++) {
                double[] q = params.clone();
                double h = PARAM_STEPS[k];
                q[k] += h;
                double[] r = predictedResiduals(q, pairs);
                for (int i = 0; i < m; i++) jac[k][i] = (r[i] - base[i]) / h;
            }
            boolean accepted = false;
            double[][] hess = new double[n][n];
            double[] grad = new double[n];
            for (int k = 0; k < n; k++) {
                for (int i = 0; i < m; i++) grad[k] += weights[i] * jac[k][i] * residuals[i];
                for (int l = 0; l < n; l++) {
                    double s = 0;
                    for (int i = 0; i < m; i++) s += weights[i] * jac[k][i] * jac[l][i];
                    hess[k][l] = s;
                }
            }
            for (int attempt = 0; attempt < 8; attempt++) {
                double[][] a = new double[n][n];
                for (int k = 0; k < n; k++) {
                    for (int l = 0; l < n; l++) a[k][l] = hess[k][l];
                    a[k][k] += lambda * (hess[k][k] + 1e-9);
                }
                double[] dp = solveLinear(a, grad);
                if (dp == null) {
                    lambda *= 5;
                    continue;
                }
                double[] candidate = params.clone();
                for (int k = 0; k < n; k++) candidate[k] -= dp[k];
                clampParams(candidate, width, height);
                double newCost = robustCost(candidate, pairs, 1.0);
                if (newCost < cost) {
                    params = candidate;
                    cost = newCost;
                    residuals = residuals(params, pairs, 1.0);
                    lambda = Math.max(1e-9, lambda * 0.3);
                    accepted = true;
                    break;
                }
                lambda *= 5;
            }
            if (!accepted) break;
        }
        double[] absRes = new double[m];
        for (int i = 0; i < m; i++) absRes[i] = Math.abs(residuals[i]);
        double rms = Math.sqrt(meanSquare(residuals));
        double med = median(absRes);
        return new FitResult(params, rms, med, m / 2);
    }

    /** Solves a square linear system with partial pivoting, returning null when singular. */
    private static double[] solveLinear(double[][] a, double[] b) {
        int n = b.length;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            System.arraycopy(a[i], 0, m[i], 0, n);
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int piv = col;
            for (int r = col + 1; r < n; r++) if (Math.abs(m[r][col]) > Math.abs(m[piv][col])) piv = r;
            if (Math.abs(m[piv][col]) < 1e-14) return null;
            double[] tmp = m[col];
            m[col] = m[piv];
            m[piv] = tmp;
            double v = m[col][col];
            for (int c = col; c <= n; c++) m[col][c] /= v;
            for (int r = 0; r < n; r++) {
                if (r == col) continue;
                double f = m[r][col];
                for (int c = col; c <= n; c++) m[r][c] -= f * m[col][c];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }

    /** Clamps parameters to a loose physically plausible domain. */
    private static void clampParams(double[] p, int width, int height) {
        double shortest = p.length > 5 ? MIN_RADIAL_FOCAL_PX : 200;
        p[0] = Math.max(Math.log(shortest), Math.min(Math.log(20000), p[0]));
        if (p.length > 5) p[5] = Math.max(MIN_RADIAL_K3, Math.min(MAX_RADIAL_K3, p[5]));
        p[1] = Math.max(-width, Math.min(2.0 * width, p[1]));
        p[2] = Math.max(-height, Math.min(2.0 * height, p[2]));
        while (p[3] < 0.001) p[3] += Math.PI;
        while (p[3] > Math.PI - 0.001) p[3] -= Math.PI;
        while (p[4] < -Math.PI) p[4] += 2 * Math.PI;
        while (p[4] > Math.PI) p[4] -= 2 * Math.PI;
    }

    /** Computes Huber weights for residuals. */
    private static double[] huberWeights(double[] r) {
        double[] w = new double[r.length];
        for (int i = 0; i < r.length; i++) {
            double a = Math.abs(r[i]);
            w[i] = a <= HUBER_DELTA_PX ? 1.0 : HUBER_DELTA_PX / a;
        }
        return w;
    }

    /** Computes the Huber robust cost for the given parameters and time scale. */
    private static double robustCost(double[] params, List<PairData> pairs, double timeScale) {
        double[] r = residuals(params, pairs, timeScale);
        double c = 0;
        for (double v : r) {
            double a = Math.abs(v);
            c += a <= HUBER_DELTA_PX ? 0.5 * v * v : HUBER_DELTA_PX * (a - 0.5 * HUBER_DELTA_PX);
        }
        return c;
    }

    /** Computes predicted-minus-observed residual components for all pairs. */
    private static double[] residuals(double[] params, List<PairData> pairs, double timeScale) {
        int m = 0;
        for (PairData p : pairs) m += 2 * p.size();
        double[] out = new double[m];
        int k = 0;
        MotionModel model = modelOf(params, 0, 0, 0, 1.0, "");
        for (PairData p : pairs) {
            double angle = MotionModel.SIDEREAL_RATE_RAD_PER_SECOND * p.dtSeconds * timeScale;
            for (int i = 0; i < p.size(); i++) {
                double[] q = model.predictWithAngle(p.ax[i], p.ay[i], angle);
                out[k++] = q[0] - p.bx[i];
                out[k++] = q[1] - p.by[i];
            }
        }
        return out;
    }

    /** Same residual vector as {@link #residuals(double[], List, double)} but allocates only the output. */
    private static double[] predictedResiduals(double[] params, List<PairData> pairs) {
        return residuals(params, pairs, 1.0);
    }

    /**
     * Frame pairs for measuring the speed of the stars. With short intervals the stars move less than the noise from
     * one frame to the next, and {@link #matchUnpredicted} drops the ones that hardly move, so the speed would come
     * out too high. The pairs are then taken further apart. They are matched without the model, which assumes the
     * speed that is being checked.
     *
     * @return the wider pairs, or the consecutive ones when those move enough or the segment is too short
     */
    private static List<PairData> timeCheckPairs(double[] params, List<List<double[]>> filtered,
                                                 List<StarFrame> frames, List<PairData> consecutive,
                                                 CameraSettings settings, int width, int height) {
        MotionModel model = modelOf(params, 0, 0, 0, 1.0, "");
        List<Double> speeds = new ArrayList<>();
        for (PairData p : consecutive) {
            for (int i = 0; i < p.size(); i++) {
                double[] q = model.predict(p.ax[i], p.ay[i], p.dtSeconds);
                speeds.add(Math.hypot(q[0] - p.ax[i], q[1] - p.ay[i]) / p.dtSeconds);
            }
        }
        double speed = median(speeds.stream().mapToDouble(Double::doubleValue).toArray());
        double interval = median(consecutive.stream().mapToDouble(p -> p.dtSeconds).toArray());
        if (!(speed > 0) || speed * interval >= TIME_CHECK_MOTION_PX) return consecutive;
        List<PairData> wider = new ArrayList<>();
        for (int[] pair : pairsApart(frames, TIME_CHECK_MOTION_PX / speed)) {
            PairData p = matchUnpredicted(filtered.get(pair[0]), filtered.get(pair[1]),
                    secondsBetween(frames, pair[0], pair[1]), settings.starMatchRadiusPx, width, height);
            if (p != null && p.size() >= 6) wider.add(p);
        }
        return wider.isEmpty() ? consecutive : wider;
    }

    /** Finds the time scale that best aligns the anchored model with the recorded intervals. */
    private static double measureTimeScale(double[] params, List<PairData> pairs) {
        double lo = Math.log(0.25);
        double hi = Math.log(2.5);
        double gr = (Math.sqrt(5) - 1) / 2;
        double c = hi - gr * (hi - lo);
        double d = lo + gr * (hi - lo);
        double fc = robustCost(params, pairs, Math.exp(c));
        double fd = robustCost(params, pairs, Math.exp(d));
        for (int it = 0; it < 45; it++) {
            if (fc < fd) {
                hi = d;
                d = c;
                fd = fc;
                c = hi - gr * (hi - lo);
                fc = robustCost(params, pairs, Math.exp(c));
            } else {
                lo = c;
                c = d;
                fc = fd;
                d = lo + gr * (hi - lo);
                fd = robustCost(params, pairs, Math.exp(d));
            }
        }
        return Math.exp(0.5 * (lo + hi));
    }

    /** Returns the median of an array (copying it for sorting). */
    private static double median(double[] values) {
        if (values.length == 0) return 0;
        double[] a = values.clone();
        Arrays.sort(a);
        int n = a.length;
        return (n & 1) == 1 ? a[n / 2] : 0.5 * (a[n / 2 - 1] + a[n / 2]);
    }

    /** Returns the mean square of an array. */
    private static double meanSquare(double[] values) {
        if (values.length == 0) return 0;
        double s = 0;
        for (double v : values) s += v * v;
        return s / values.length;
    }
}
