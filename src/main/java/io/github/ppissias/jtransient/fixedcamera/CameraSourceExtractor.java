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

/**
 * Source extraction for the fixed-camera detection pass: smooths the sky-normalised residual,
 * thresholds it at a robust noise level, splits connected components at local maxima and measures
 * centroid, peak significance, width, elongation and extents.
 *
 * <p>Using a narrow Gaussian smoothing before thresholding suppresses single-pixel hot pixels
 * and sharply penalises unresolved cosmic rays, while the moment measurements are taken on the
 * smoothed residual above threshold. Pixels excluded by the foreground or hot-pixel masks and a
 * 25-pixel border are ignored.</p>
 *
 * <p>Reuse note: the core {@code SourceExtractor} was measured on real fixed-camera residual frames
 * before writing this class. With its default 2.75-sigma hysteresis growth one frame gave 3,139
 * objects, a largest blob of 7,038 pixels, 61 objects above 6 px FWHM (largest 112.9 px) and a
 * raw-residual sigma of 1.98; raising growth to 6 sigma still left 2,379 objects and a 5,585-pixel
 * blob. It has no mask input, no pre-smoothing, no local-maximum splitting, no minor FWHM or
 * unsmoothed sharpness field, and its noise and FWHM conventions do not match the screening star
 * shape. Those properties are needed for the cloud rejection and near-threshold gates here, so the
 * fixed-camera extraction stays in this package.</p>
 */
final class CameraSourceExtractor {
    /** Border margin in pixels excluded from extraction. */
    static final int BORDER = 25;
    /** The noise is measured on quiet sky only when at least this share of the open sky is quiet. */
    private static final double MIN_QUIET_SHARE = 0.1;
    /** Shortest source, in pixels, whose width and sharpness are also measured piece by piece along its length. */
    static final double MIN_RIDGE_LENGTH = 20;
    /** Length in pixels of these pieces. */
    private static final double RIDGE_PIECE = 2;
    /** Gaussian smoothing sigma in pixels applied to the residual before thresholding. */
    static final double SMOOTHING_SIGMA = 1.3;

    /** One extracted source measured on the smoothed residual. */
    static final class Source {
        /** Intensity-weighted centroid x in pixels. */
        final double x;
        /** Intensity-weighted centroid y in pixels. */
        final double y;
        /** Peak smoothed residual value. */
        final double peak;
        /** Peak smoothed residual divided by the smoothed noise sigma. */
        final double peakSnr;
        /** Major-axis FWHM measured from weighted second moments. */
        final double fwhm;
        /** Minor-axis FWHM measured from weighted second moments. */
        final double fwhmMinor;
        /** Axis ratio of the moment standard deviations. */
        final double elongation;
        /** Major-axis orientation in radians from +x. */
        final double angle;
        /** Full extent along the major axis in pixels. */
        final double majorExtent;
        /** Full extent along the minor axis in pixels. */
        final double minorExtent;
        /** Number of smoothed pixels above threshold in the source footprint. */
        final int pixelCount;
        /** Owned row-major frame indices of the actual smoothed, above-threshold component after splitting. */
        final int[] pixels;
        /** Ratio of the unsmoothed pixel value to the smoothed peak; high for unresolved sharp events. */
        final double sharpness;
        /**
         * Median FWHM across a long source, measured piece by piece along it, so that neither a bend nor a star that
         * touches it counts as width. The minor-axis FWHM for other sources.
         */
        double ridgeWidth;
        /** Median along a long source of the ratio in {@link #sharpness}, which is that ratio for other sources. */
        double ridgeSharpness;

        Source(double x, double y, double peak, double peakSnr, double fwhm, double fwhmMinor,
               double elongation, double angle, double majorExtent, double minorExtent, int pixelCount,
               double sharpness, int... pixels) {
            this.pixels = pixels;
            this.x = x;
            this.y = y;
            this.peak = peak;
            this.peakSnr = peakSnr;
            this.fwhm = fwhm;
            this.fwhmMinor = fwhmMinor;
            this.elongation = elongation;
            this.angle = angle;
            this.majorExtent = majorExtent;
            this.minorExtent = minorExtent;
            this.pixelCount = pixelCount;
            this.sharpness = sharpness;
            this.ridgeWidth = fwhmMinor;
            this.ridgeSharpness = sharpness;
        }
    }

    /** Result of source extraction for one frame. */
    static final class Result {
        /** Extracted sources. */
        final List<Source> sources;
        /** Robust noise sigma of the smoothed residual. */
        final double sigma;

        Result(List<Source> sources, double sigma) {
            this.sources = sources;
            this.sigma = sigma;
        }
    }

    private CameraSourceExtractor() {
    }

    /**
     * Extracts sources from a residual frame.
     *
     * @param residual sky-normalised residual frame in pixel units
     * @param segment segment model providing frame size and exclusion masks
     * @param sigmaMultiplier threshold in smoothed noise sigmas
     * @param minPixels minimum footprint area in pixels
     * @param smoothingSigma Gaussian smoothing sigma in pixels
     * @return extracted sources and the measured smoothed noise sigma
     */
    static Result extract(short[][] residual, SegmentModel segment, double sigmaMultiplier, int minPixels,
                          double smoothingSigma) {
        int h = residual.length;
        int w = residual[0].length;
        double[][] raw = new double[h][w];
        for (int y = 0; y < h; y++) {
            short[] row = residual[y];
            double[] dst = raw[y];
            for (int x = 0; x < w; x++) dst[x] = row[x];
        }
        double[][] sm = MaskOps.gaussianBlur(raw, smoothingSigma);
        double sigma = robustSigma(sm, segment);
        if (!(sigma > 1e-6)) sigma = 1.0;
        double threshold = sigmaMultiplier * sigma;

        boolean[][] mask = new boolean[h][w];
        for (int y = BORDER; y < h - BORDER; y++) {
            boolean[] fg = segment.foregroundMask[y];
            boolean[] hot = segment.hotPixelMask[y];
            double[] row = sm[y];
            boolean[] mrow = mask[y];
            for (int x = BORDER; x < w - BORDER; x++) {
                if (fg[x] || hot[x]) continue;
                if (row[x] > threshold) mrow[x] = true;
            }
        }

        List<Source> out = new ArrayList<>();
        boolean[][] visited = new boolean[h][w];
        int[] stack = new int[w * h];
        int[] peaksX = new int[256];
        int[] peaksY = new int[256];
        for (int y = BORDER; y < h - BORDER; y++) {
            for (int x = BORDER; x < w - BORDER; x++) {
                if (!mask[y][x] || visited[y][x]) continue;
                // Collect one 8-connected component above threshold.
                int count = 0;
                stack[count++] = y * w + x;
                visited[y][x] = true;
                int cursor = 0;
                while (cursor < count) {
                    int idx = stack[cursor++];
                    int cy = idx / w;
                    int cx = idx % w;
                    for (int dy = -1; dy <= 1; dy++) {
                        int ny = cy + dy;
                        if (ny < 0 || ny >= h) continue;
                        for (int dx = -1; dx <= 1; dx++) {
                            int nx = cx + dx;
                            if (nx < 0 || nx >= w) continue;
                            if (mask[ny][nx] && !visited[ny][nx]) {
                                visited[ny][nx] = true;
                                stack[count++] = ny * w + nx;
                            }
                        }
                    }
                }
                // A long line-like component is a single streak: do not split it at noise peaks along it.
                boolean lineLike = componentElongation(sm, stack, count, w) > 4.0;
                // Find local maxima inside the component (5x5 neighbourhood, plateau tie-break).
                int peakCount = 0;
                for (int i = 0; i < count && !lineLike; i++) {
                    int idx = stack[i];
                    int py = idx / w;
                    int px = idx % w;
                    double v = sm[py][px];
                    if (!isLocalPeak(sm, mask, px, py, v)) continue;
                    if (peakCount == peaksX.length) {
                        peaksX = Arrays.copyOf(peaksX, peaksX.length * 2);
                        peaksY = Arrays.copyOf(peaksY, peaksY.length * 2);
                    }
                    peaksX[peakCount] = px;
                    peaksY[peakCount] = py;
                    peakCount++;
                }
                if (peakCount == 0) {
                    // Fallback: highest pixel of the component.
                    int best = stack[0];
                    double bestVal = sm[best / w][best % w];
                    for (int i = 1; i < count; i++) {
                        double v = sm[stack[i] / w][stack[i] % w];
                        if (v > bestVal) {
                            bestVal = v;
                            best = stack[i];
                        }
                    }
                    if (peakCount == peaksX.length) {
                        peaksX = Arrays.copyOf(peaksX, peaksX.length * 2);
                        peaksY = Arrays.copyOf(peaksY, peaksY.length * 2);
                    }
                    peaksX[0] = best % w;
                    peaksY[0] = best / w;
                    peakCount = 1;
                }
                if (peakCount == 1) {
                    emitGroup(out, sm, residual, stack, count, 0, 0, w, sigma, minPixels);
                } else {
                    // Split the component by nearest peak (Voronoi by pixel distance).
                    int[] assignCounts = new int[peakCount];
                    int[] assign = new int[count];
                    for (int i = 0; i < count; i++) {
                        int idx = stack[i];
                        int py = idx / w;
                        int px = idx % w;
                        int best = 0;
                        double bestD = Double.MAX_VALUE;
                        for (int p = 0; p < peakCount; p++) {
                            double dx = px - peaksX[p];
                            double dy = py - peaksY[p];
                            double d = dx * dx + dy * dy;
                            if (d < bestD) {
                                bestD = d;
                                best = p;
                            }
                        }
                        assign[i] = best;
                        assignCounts[best]++;
                    }
                    int[] groupStack = new int[count];
                    for (int p = 0; p < peakCount; p++) {
                        if (assignCounts[p] < minPixels) continue;
                        int g = 0;
                        for (int i = 0; i < count; i++) {
                            if (assign[i] == p) groupStack[g++] = stack[i];
                        }
                        emitGroup(out, sm, residual, groupStack, g, peaksX[p], peaksY[p], w, sigma, minPixels);
                    }
                }
            }
        }
        return new Result(out, sigma);
    }

    /** Returns whether the pixel at (px,py) is the chosen local maximum in a 5x5 neighbourhood. */
    private static boolean isLocalPeak(double[][] sm, boolean[][] mask, int px, int py, double v) {
        int h = sm.length;
        int w = sm[0].length;
        for (int dy = -2; dy <= 2; dy++) {
            int ny = py + dy;
            if (ny < 0 || ny >= h) continue;
            for (int dx = -2; dx <= 2; dx++) {
                if (dx == 0 && dy == 0) continue;
                int nx = px + dx;
                if (nx < 0 || nx >= w) continue;
                double n = sm[ny][nx];
                if (n > v + 1e-9) return false;
                if (Math.abs(n - v) <= 1e-9 && (ny > py || (ny == py && nx > px)) && mask[ny][nx]) return false;
            }
        }
        return true;
    }

    /** Returns the moment elongation of a pixel group on the smoothed residual. */
    private static double componentElongation(double[][] sm, int[] pixels, int count, int width) {
        double tot = 0, sx = 0, sy = 0;
        for (int i = 0; i < count; i++) {
            int idx = pixels[i];
            double wgt = sm[idx / width][idx % width];
            if (wgt <= 0) continue;
            tot += wgt;
            sx += wgt * (idx % width);
            sy += wgt * (idx / width);
        }
        if (!(tot > 0)) return 1;
        double mx = sx / tot;
        double my = sy / tot;
        double cxx = 0, cyy = 0, cxy = 0;
        for (int i = 0; i < count; i++) {
            int idx = pixels[i];
            int y = idx / width;
            int x = idx % width;
            double wgt = sm[y][x];
            if (wgt <= 0) continue;
            double dx = x - mx;
            double dy = y - my;
            cxx += wgt * dx * dx;
            cyy += wgt * dy * dy;
            cxy += wgt * dx * dy;
        }
        cxx /= tot;
        cyy /= tot;
        cxy /= tot;
        double tr = cxx + cyy;
        double det = cxx * cyy - cxy * cxy;
        double disc = Math.sqrt(Math.max(0.0, tr * tr / 4.0 - det));
        double l1 = Math.max(1e-6, tr / 2.0 + disc);
        double l2 = Math.max(1e-6, tr / 2.0 - disc);
        return Math.sqrt(l1 / l2);
    }

    /** Measures one group of pixels and appends it as a source when large enough. */
    private static void emitGroup(List<Source> out, double[][] sm, short[][] residual, int[] pixels, int count,
                                  int peakX, int peakY, int width, double sigma, int minPixels) {
        if (count < Math.max(1, minPixels)) return;
        double tot = 0, sx = 0, sy = 0;
        double peakVal = 0;
        int peakIdx = pixels[0];
        for (int i = 0; i < count; i++) {
            int idx = pixels[i];
            int y = idx / width;
            int x = idx % width;
            double wgt = sm[y][x];
            if (wgt <= 0) continue;
            tot += wgt;
            sx += wgt * x;
            sy += wgt * y;
            if (wgt > peakVal) {
                peakVal = wgt;
                peakIdx = idx;
            }
        }
        if (!(tot > 0)) return;
        double mx = sx / tot;
        double my = sy / tot;
        double cxx = 0, cyy = 0, cxy = 0;
        for (int i = 0; i < count; i++) {
            int idx = pixels[i];
            int y = idx / width;
            int x = idx % width;
            double wgt = sm[y][x];
            if (wgt <= 0) continue;
            double dx = x - mx;
            double dy = y - my;
            cxx += wgt * dx * dx;
            cyy += wgt * dy * dy;
            cxy += wgt * dx * dy;
        }
        cxx /= tot;
        cyy /= tot;
        cxy /= tot;
        double tr = cxx + cyy;
        double det = cxx * cyy - cxy * cxy;
        double disc = Math.sqrt(Math.max(0.0, tr * tr / 4.0 - det));
        double lambda1 = Math.max(1e-6, tr / 2.0 + disc);
        double lambda2 = Math.max(1e-6, tr / 2.0 - disc);
        double sMajor = Math.sqrt(lambda1);
        double sMinor = Math.sqrt(lambda2);
        double elongation = sMajor / Math.max(sMinor, 0.6);
        double angle = 0.5 * Math.atan2(2.0 * cxy, cxx - cyy);
        double ux = Math.cos(angle);
        double uy = Math.sin(angle);
        double minP = Double.MAX_VALUE, maxP = -Double.MAX_VALUE;
        double minQ = Double.MAX_VALUE, maxQ = -Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            int idx = pixels[i];
            int y = idx / width;
            int x = idx % width;
            double rx = x - mx;
            double ry = y - my;
            double p = rx * ux + ry * uy;
            double q = -rx * uy + ry * ux;
            if (p < minP) minP = p;
            if (p > maxP) maxP = p;
            if (q < minQ) minQ = q;
            if (q > maxQ) maxQ = q;
        }
        if (peakVal <= 0) peakVal = sm[Math.max(0, Math.min(sm.length - 1, peakY))]
                [Math.max(0, Math.min(sm[0].length - 1, peakX))];
        double rawAtPeak = residual[peakIdx / width][peakIdx % width];
        double sharpness = peakVal > 0 ? rawAtPeak / peakVal : 0;
        Source source = new Source(mx, my, peakVal, peakVal / sigma, 2.3548 * sMajor, 2.3548 * sMinor,
                elongation, angle, maxP - minP + 1.0, maxQ - minQ + 1.0, count, sharpness, Arrays.copyOf(pixels, count));
        if (source.majorExtent >= MIN_RIDGE_LENGTH && elongation >= 2) measureRidge(source, sm, residual, minP);
        out.add(source);
    }

    /** Measures the width and the sharpness of a long source in short pieces along it and keeps the medians. */
    private static void measureRidge(Source source, double[][] sm, short[][] residual, double start) {
        int width = sm[0].length;
        int n = 1 + (int) (source.majorExtent / RIDGE_PIECE);
        double[] sum = new double[n], first = new double[n], second = new double[n], peak = new double[n], raw = new double[n];
        double ux = Math.cos(source.angle), uy = Math.sin(source.angle);
        for (int idx : source.pixels) {
            int x = idx % width, y = idx / width;
            double weight = sm[y][x];
            if (weight <= 0) continue;
            double p = (x - source.x) * ux + (y - source.y) * uy, q = (y - source.y) * ux - (x - source.x) * uy;
            int k = Math.clamp((int) ((p - start) / RIDGE_PIECE), 0, n - 1);
            sum[k] += weight;
            first[k] += weight * q;
            second[k] += weight * q * q;
            if (weight > peak[k]) {
                peak[k] = weight;
                raw[k] = residual[y][x];
            }
        }
        double[] widths = new double[n], ratios = new double[n];
        int used = 0;
        for (int k = 0; k < n; k++) {
            if (!(sum[k] > 0)) continue;
            double mean = first[k] / sum[k];
            widths[used] = 2.3548 * Math.sqrt(Math.max(0, second[k] / sum[k] - mean * mean));
            ratios[used++] = raw[k] / peak[k];
        }
        if (used == 0) return;
        Arrays.sort(widths, 0, used);
        Arrays.sort(ratios, 0, used);
        source.ridgeWidth = widths[used / 2];
        source.ridgeSharpness = ratios[used / 2];
    }

    /**
     * Estimates the robust noise sigma of the smoothed residual from sky pixels. Crowded sky is left out, as what
     * its stars leave behind is not noise, unless too little other sky remains.
     */
    private static double robustSigma(double[][] sm, SegmentModel segment) {
        int h = sm.length;
        int w = sm[0].length;
        // Quiet sky fills the array from the front, crowded sky from the back.
        double[] sample = new double[(h / 2 + 1) * (w / 2 + 1)];
        int n = 0, crowded = 0;
        for (int y = BORDER; y < h - BORDER; y += 2) {
            boolean[] fg = segment.foregroundMask[y];
            boolean[] hot = segment.hotPixelMask[y];
            boolean[] full = segment.crowdedMask == null ? null : segment.crowdedMask[y];
            double[] row = sm[y];
            for (int x = BORDER; x < w - BORDER; x += 2) {
                if (fg[x] || hot[x]) continue;
                if (full != null && full[x]) sample[sample.length - ++crowded] = row[x];
                else sample[n++] = row[x];
            }
        }
        if (n < MIN_QUIET_SHARE * (n + crowded)) {
            System.arraycopy(sample, sample.length - crowded, sample, n, crowded);
            n += crowded;
        }
        if (n < 16) return 0;
        Arrays.sort(sample, 0, n);
        double p16 = sample[(int) (0.16 * (n - 1))];
        double p84 = sample[(int) (0.84 * (n - 1))];
        return (p84 - p16) / 2.0;
    }
}
