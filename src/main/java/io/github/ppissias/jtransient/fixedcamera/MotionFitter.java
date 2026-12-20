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
 * five-parameter Levenberg-Marquardt search. After the pole and focal length are anchored, the
 * rotation rate is measured separately against the recorded intervals.</p>
 */
final class MotionFitter {
    private static final double HUBER_DELTA_PX = 0.5;
    private static final double[] PARAM_STEPS = {1e-6, 1e-3, 1e-3, 1e-6, 1e-6};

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

        double[] init = initialParams(consecutive, width, height, settings.initialFocalLengthPx);
        List<PairData> allPairs = new ArrayList<>(consecutive);
        FitResult best = fitWithRestarts(allPairs, init, width, height);

        // Add long-baseline pairs matched with the first model, then refit. Baselines are times, not
        // frame counts, so a 5 s cadence anchors the pole and focal length on the same arcs as 17 s.
        List<PairData> longPairs = new ArrayList<>(consecutive);
        double spanSeconds = (frames.get(frames.size() - 1).timestampMillis - frames.get(0).timestampMillis) / 1000.0;
        boolean[][] usedPair = new boolean[frames.size()][frames.size()];
        if (spanSeconds > 0) {
            MotionModel model = new MotionModel(best.params[0], best.params[1], best.params[2], best.params[3],
                    best.params[4], 0, 0, 0, 1.0, "");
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
                        added++;
                    }
                }
            }
        }
        if (longPairs.size() > consecutive.size()) {
            FitResult refit = fitWithRestarts(longPairs, best.params, width, height);
            if (refit.matches > 0) best = refit;
        }

        // Fit metrics on the consecutive pairs at the recorded times.
        double[] residuals = residuals(best.params, consecutive, 1.0);
        double rms = Math.sqrt(meanSquare(residuals));
        double median = median(residuals);
        double ratio = measureTimeScale(best.params, consecutive);
        String message = "";
        if (ratio < 0.8 || ratio > 1.25) {
            message = String.format(Locale.ROOT,
                    "star motion is %.2fx what a fixed camera would show: tracked mount or wrong times", ratio);
        }
        return new MotionModel(best.params[0], best.params[1], best.params[2], best.params[3], best.params[4],
                rms, median, best.matches, ratio, message);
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

    /** Runs the fit from the initial guess and from its mirrored-pole and scaled-focal variants. */
    private static FitResult fitWithRestarts(List<PairData> pairs, double[] init, int width, int height) {
        List<double[]> starts = new ArrayList<>();
        starts.add(init.clone());
        double[] mirrored = init.clone();
        mirrored[3] = Math.PI - mirrored[3];
        mirrored[4] = mirrored[4] + Math.PI;
        if (mirrored[4] > Math.PI) mirrored[4] -= 2 * Math.PI;
        starts.add(mirrored);
        double[] scaledUp = init.clone();
        scaledUp[0] += Math.log(1.6);
        starts.add(scaledUp);
        double[] scaledDown = init.clone();
        scaledDown[0] -= Math.log(1.6);
        starts.add(scaledDown);
        FitResult best = null;
        for (double[] start : starts) {
            FitResult r = levenbergMarquardt(pairs, start, width, height);
            if (best == null || r.rms < best.rms) best = r;
        }
        return best;
    }

    /** Five-parameter Huber-weighted Levenberg-Marquardt fit. */
    private static FitResult levenbergMarquardt(List<PairData> pairs, double[] start, int width, int height) {
        double[] params = start.clone();
        clampParams(params, width, height);
        double cost = robustCost(params, pairs, 1.0);
        double lambda = 1e-3;
        double[] residuals = residuals(params, pairs, 1.0);
        int m = residuals.length;
        for (int iteration = 0; iteration < 60; iteration++) {
            double[] weights = huberWeights(residuals);
            double[][] jac = new double[5][m];
            double[] base = predictedResiduals(params, pairs);
            for (int k = 0; k < 5; k++) {
                double[] q = params.clone();
                double h = PARAM_STEPS[k];
                q[k] += h;
                double[] r = predictedResiduals(q, pairs);
                for (int i = 0; i < m; i++) jac[k][i] = (r[i] - base[i]) / h;
            }
            boolean accepted = false;
            for (int attempt = 0; attempt < 8; attempt++) {
                double[][] hess = new double[5][5];
                double[] grad = new double[5];
                for (int k = 0; k < 5; k++) {
                    for (int i = 0; i < m; i++) grad[k] += weights[i] * jac[k][i] * residuals[i];
                    for (int l = 0; l < 5; l++) {
                        double s = 0;
                        for (int i = 0; i < m; i++) s += weights[i] * jac[k][i] * jac[l][i];
                        hess[k][l] = s;
                    }
                }
                double[][] a = new double[5][5];
                for (int k = 0; k < 5; k++) {
                    for (int l = 0; l < 5; l++) a[k][l] = hess[k][l];
                    a[k][k] += lambda * (hess[k][k] + 1e-9);
                }
                double[] dp = solveLinear(a, grad);
                if (dp == null) {
                    lambda *= 5;
                    continue;
                }
                double[] candidate = params.clone();
                for (int k = 0; k < 5; k++) candidate[k] -= dp[k];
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

    /** Solves a 5x5 linear system with partial pivoting, returning null when singular. */
    private static double[] solveLinear(double[][] a, double[] b) {
        double[][] m = new double[5][6];
        for (int i = 0; i < 5; i++) {
            System.arraycopy(a[i], 0, m[i], 0, 5);
            m[i][5] = b[i];
        }
        for (int col = 0; col < 5; col++) {
            int piv = col;
            for (int r = col + 1; r < 5; r++) if (Math.abs(m[r][col]) > Math.abs(m[piv][col])) piv = r;
            if (Math.abs(m[piv][col]) < 1e-14) return null;
            double[] tmp = m[col];
            m[col] = m[piv];
            m[piv] = tmp;
            double v = m[col][col];
            for (int c = col; c < 6; c++) m[col][c] /= v;
            for (int r = 0; r < 5; r++) {
                if (r == col) continue;
                double f = m[r][col];
                for (int c = col; c < 6; c++) m[r][c] -= f * m[col][c];
            }
        }
        double[] x = new double[5];
        for (int i = 0; i < 5; i++) x[i] = m[i][5];
        return x;
    }

    /** Clamps parameters to a loose physically plausible domain. */
    private static void clampParams(double[] p, int width, int height) {
        p[0] = Math.max(Math.log(200), Math.min(Math.log(20000), p[0]));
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
        MotionModel model = new MotionModel(params[0], params[1], params[2], params[3], params[4], 0, 0, 0, 1.0, "");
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
