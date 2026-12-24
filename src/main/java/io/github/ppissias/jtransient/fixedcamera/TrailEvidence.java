/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 */
package io.github.ppissias.jtransient.fixedcamera;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.github.ppissias.jtransient.fixedcamera.RollingWindowBuffer.Entry;

/**
 * Local evidence for reviewing one observed trail span. No frame data is retained.
 * Contrast is the median excess above the brighter flank in units of local scatter, not a significance.
 * A null contrast means too few usable samples. Adjacent exposures are checked in camera coordinates.
 *
 * @param contrast line contrast in this exposure
 * @param previous contrast in the preceding exposure, when available
 * @param next contrast in the following exposure, when available
 * @param recurringPeaks multiple bright peaks recur at the predicted stellar positions
 * @param extensionContrast contrast just beyond both ends of a short span, if measurable
 * @param nearForeground the span runs along the learned foreground or a persistent structured edge
 * @param newLight share of the light along the span that neighbouring exposures do not show at the places the stars
 *                 move to, 0 to 1, or null when it cannot be compared
 */
public record TrailEvidence(Double contrast, Double previous, Double next, boolean recurringPeaks,
                            Double extensionContrast, boolean nearForeground, Double newLight) {
    /** Below this share of new light a span is taken for stars that happen to line up. */
    private static final double MIN_NEW_LIGHT = 0.20;
    /** A star may be this much brighter here than in the neighbouring exposures without counting as new light. */
    private static final double STAR_BRIGHTNESS_MARGIN = 1.3;
    /** Most samples along a span when measuring new light. */
    private static final int LIGHT_SAMPLES = 512;

    /**
     * Whether the stars account for the light along the span: nearly all of it is also in the neighbouring exposures,
     * where the same stars have moved to. A clear line that fades in both adjacent exposures is never one.
     */
    public boolean starPattern() {
        if (newLight == null || newLight >= MIN_NEW_LIGHT) return false;
        return !(contrast != null && contrast > 2 && (previous == null || previous < 1) && (next == null || next < 1));
    }

    /** Evaluates a group while its adjacent frames are still in the rolling buffer. */
    static TrailEvidence measure(CameraEvent span, Entry target, Entry before, Entry after,
                                 List<CameraSourceExtractor.Source> sources) {
        return measure(span, target, before, after, sources, List.of(), List.of());
    }

    /** Also checks other retained neighbours for stellar matches, using isolated field stars for a local offset. */
    static TrailEvidence measure(CameraEvent span, Entry target, Entry before, Entry after,
                                 List<CameraSourceExtractor.Source> sources, List<CameraSourceExtractor.Source> field,
                                 List<Entry> neighbours) {
        return assess(span, target, before, after, sources, field, neighbours).evidence();
    }

    /** One neighbour is a review hint. A recurrent pattern without a new ridge can be dropped before linking. */
    record Assessment(TrailEvidence evidence, boolean recurringPattern) { }

    /** Borrows distinct rolling exposures and the extracted source list only for the duration of this check. */
    static Assessment assess(CameraEvent span, Entry target, Entry before, Entry after,
                             List<CameraSourceExtractor.Source> sources, List<CameraSourceExtractor.Source> field,
                             List<Entry> neighbours) {
        if (before != null && before.segment != target.segment) before = null;
        if (after != null && after.segment != target.segment) after = null;
        SegmentModel segment = target.segment;
        double width = segment.starShapeModel.typicalMinorFwhm(span.x, span.y, segment.width, segment.height);
        double step = Math.clamp(width / 3.0, 1, 2);
        Bend bend = Bend.of(span, sources, segment.width);
        Profile now = profile(span, target, step, bend, false);
        Profile left = profile(span, before, step, bend, false);
        Profile right = profile(span, after, step, bend, false);
        int matches = repeats(span, sources, field, target, before, now.noise) ? 1 : 0;
        if (after != before && repeats(span, sources, field, target, after, now.noise)) matches++;
        for (Entry other : neighbours) {
            if (matches >= 2) break;
            if (other != before && other != after && repeats(span, sources, field, target, other, now.noise)) matches++;
        }
        // Short local detections sometimes trace only the bright core of a much longer line.
        Double extension = span.length < 25 && now.value != null && now.value > 2
                ? profile(span, target, step, bend, true).value : null;
        TrailEvidence evidence = new TrailEvidence(now.value, left.value, right.value, matches > 0, extension,
                now.masked || now.edge && (left.edge || right.edge), newLight(span, bend, target, before, after, neighbours));
        // A genuine line can cross stars. Protect it when most of the centre strip rises above both
        // flanks in this exposure and the line fades in the adjacent images. Dots need no connecting light.
        boolean newRidge = now.continuous && (left.value == null || left.value < now.value * 0.6)
                && (right.value == null || right.value < now.value * 0.6);
        return new Assessment(evidence, matches >= 2 && !newRidge);
    }

    /**
     * The path of a trail beside the straight line between its ends, which a wide lens bends: at a distance s from
     * the first end the path is {@code a + b s + c s^2} away from that line.
     */
    private record Bend(double a, double b, double c) {
        static final Bend NONE = new Bend(0, 0, 0);
        /** Shorter trails are taken as straight. */
        private static final double MIN_LENGTH = 40;
        /** Length of the pieces whose middles the path is fitted to. */
        private static final double PIECE = 2;

        double at(double s) {
            return a + s * (b + s * c);
        }

        /** Fits the path to the pixels of the span's sources; none unless it leaves the line by a pixel or more. */
        static Bend of(CameraEvent span, List<CameraSourceExtractor.Source> sources, int width) {
            if (span.length < MIN_LENGTH || span.kind == CameraEventKind.DOTTED_TRAIL) return NONE;
            int n = 1 + (int) (span.length / PIECE);
            double[] sum = new double[n], count = new double[n];
            double dx = (span.x2 - span.x1) / span.length, dy = (span.y2 - span.y1) / span.length;
            for (CameraSourceExtractor.Source source : sources) {
                for (int pixel : source.pixels) {
                    double x = pixel % width - span.x1, y = pixel / width - span.y1;
                    double s = x * dx + y * dy;
                    if (s < 0 || s > span.length) continue;
                    int k = Math.min(n - 1, (int) (s / PIECE));
                    sum[k] += y * dx - x * dy;
                    count[k]++;
                }
            }
            Bend fit = NONE;
            // A star that touches the trail pulls a few pieces aside: fit again without them.
            for (int pass = 0; pass < 3; pass++) {
                double[][] m = new double[3][4];
                int used = 0;
                for (int k = 0; k < n; k++) {
                    if (count[k] == 0) continue;
                    double s = (k + 0.5) * PIECE, q = sum[k] / count[k];
                    if (pass > 0 && Math.abs(q - fit.at(s)) > 2) continue;
                    used++;
                    double[] power = {1, s, s * s, q};
                    for (int i = 0; i < 3; i++) for (int j = 0; j < 4; j++) m[i][j] += power[i] * power[j];
                }
                if (used * 2 < n) return NONE;
                fit = solve(m);
                if (fit == null) return NONE;
            }
            double most = 0;
            for (int k = 0; k < n; k++) most = Math.max(most, Math.abs(fit.at((k + 0.5) * PIECE)));
            return most < 1 ? NONE : fit;
        }

        /** Solves the three normal equations, or returns null when they do not fix the path. */
        private static Bend solve(double[][] m) {
            for (int i = 0; i < 3; i++) {
                int best = i;
                for (int r = i + 1; r < 3; r++) if (Math.abs(m[r][i]) > Math.abs(m[best][i])) best = r;
                double[] row = m[best];
                m[best] = m[i];
                m[i] = row;
                if (Math.abs(row[i]) < 1e-9) return null;
                for (int r = 0; r < 3; r++) {
                    if (r == i) continue;
                    double f = m[r][i] / row[i];
                    for (int j = i; j < 4; j++) m[r][j] -= f * row[j];
                }
            }
            return new Bend(m[0][3] / m[0][0], m[1][3] / m[1][1], m[2][3] / m[2][2]);
        }
    }

    /**
     * Measures how much of the light along a span is new. The same line of sky is sampled in the neighbouring
     * exposures at the places the motion model gives for each point; the median neighbour shows what the stars
     * contribute there. Star light is taken off the span's light, and the rest is compared with all of it.
     */
    private static Double newLight(CameraEvent span, Bend bend, Entry target, Entry before, Entry after, List<Entry> neighbours) {
        MotionModel model = target.segment.motionModel;
        if (model == null || span.length < 1) return null;
        List<Entry> others = new ArrayList<>(neighbours);
        if (before != null && !others.contains(before)) others.add(before);
        if (after != null && !others.contains(after)) others.add(after);
        others.removeIf(e -> e == target || e.segment != target.segment);
        if (others.size() < 2) return null;
        int n = Math.max(6, Math.min(LIGHT_SAMPLES, 1 + (int) span.length));
        double[] xs = new double[n], ys = new double[n];
        for (int i = 0; i < n; i++) {
            double aside = bend.at(span.length * i / (n - 1)) / span.length;
            xs[i] = span.x1 + (span.x2 - span.x1) * i / (n - 1) - (span.y2 - span.y1) * aside;
            ys[i] = span.y1 + (span.y2 - span.y1) * i / (n - 1) + (span.x2 - span.x1) * aside;
        }
        double[] here = heights(target, xs, ys);
        double[][] there = new double[others.size()][];
        for (int k = 0; k < there.length; k++) {
            double seconds = (others.get(k).timeMillis - target.timeMillis) / 1000.0;
            double[] px = new double[n], py = new double[n];
            for (int i = 0; i < n; i++) {
                double[] p = model.predict(xs[i], ys[i], seconds);
                px[i] = p[0];
                py[i] = p[1];
            }
            there[k] = heights(others.get(k), px, py);
        }
        double[] stars = new double[n], values = new double[there.length];
        for (int i = 0; i < n; i++) {
            int count = 0;
            for (double[] h : there) if (!Double.isNaN(h[i])) values[count++] = h[i];
            stars[i] = count < 2 ? Double.NaN : median(values, count);
        }
        double all = 0, fresh = 0;
        int compared = 0;
        for (int i = 0; i < n; i++) {
            if (Double.isNaN(here[i]) || Double.isNaN(stars[i])) continue;
            compared++;
            // A pixel either way allows for the last of the motion error.
            double star = Math.max(0, stars[i]);
            if (i > 0 && stars[i - 1] > star) star = stars[i - 1];
            if (i < n - 1 && stars[i + 1] > star) star = stars[i + 1];
            double light = Math.max(0, here[i]);
            all += light;
            fresh += Math.max(0, light - STAR_BRIGHTNESS_MARGIN * star);
        }
        return compared * 2 < n || !(all > 0) ? null : fresh / all;
    }

    /** Light above the local sky at each point of a line; NaN in masked places and near the frame's edge. */
    private static double[] heights(Entry entry, double[] xs, double[] ys) {
        int n = xs.length;
        double dx = xs[n - 1] - xs[0], dy = ys[n - 1] - ys[0];
        double length = Math.hypot(dx, dy);
        double[] centre = new double[n], sky = new double[n], out = new double[n], flank = new double[8];
        Arrays.fill(out, Double.NaN);
        if (length < 1e-6) return out;
        double nx = -dy / length, ny = dx / length;
        short[][] pixels = entry.frame.pixels;
        for (int i = 0; i < n; i++) {
            double x = xs[i], y = ys[i];
            sky[i] = Double.NaN;
            if (x < 11 || y < 11 || x >= entry.frame.width - 12 || y >= entry.frame.height - 12
                    || entry.segment.isExcluded(x, y)) continue;
            for (int k = 0; k < 4; k++) {
                flank[2 * k] = pixel(pixels, x + (6 + k) * nx, y + (6 + k) * ny);
                flank[2 * k + 1] = pixel(pixels, x - (6 + k) * nx, y - (6 + k) * ny);
            }
            sky[i] = median(flank, 8);
            centre[i] = Math.max(pixel(pixels, x, y), Math.max(pixel(pixels, x + 1.2 * nx, y + 1.2 * ny),
                    pixel(pixels, x - 1.2 * nx, y - 1.2 * ny)));
        }
        // A star beside the line lifts the sky at a few points only: smooth it along the line.
        double[] near = new double[9];
        for (int i = 0; i < n; i++) {
            if (Double.isNaN(sky[i])) continue;
            int count = 0;
            for (int j = Math.max(0, i - 4); j <= Math.min(n - 1, i + 4); j++) {
                if (!Double.isNaN(sky[j])) near[count++] = sky[j];
            }
            out[i] = centre[i] - median(near, count);
        }
        return out;
    }

    /** Contrast, pixel scatter, mask proximity and strong transverse gradient in one frame. */
    private record Profile(Double value, double noise, boolean masked, boolean edge, boolean continuous) {
        static final Profile EMPTY = new Profile(null, 0, false, false, false);
    }

    /**
     * Samples the central strip along the trail's path and two six-pixel flanks, capping work on long lines. For a
     * short segment, the extension samples 4 to 15 pixels beyond each end instead, omitting the core.
     */
    private static Profile profile(CameraEvent span, Entry entry, double step, Bend bend, boolean extension) {
        if (entry == null || span.length < 1) return Profile.EMPTY;
        int n = extension ? 24 : Math.min(512, 1 + (int) span.length);
        double dx = (span.x2 - span.x1) / span.length;
        double dy = (span.y2 - span.y1) / span.length;
        double[] differences = new double[n], slopes = new double[n], scatter = new double[n * 12];
        double[] left = new double[6], right = new double[6];
        int used = 0, masked = 0;
        short[][] pixels = entry.frame.pixels;
        for (int i = 0; i < n; i++) {
            double along = extension ? (i < 12 ? -4 - i : span.length + 4 + i - 12) : span.length * i / (n - 1);
            double x = span.x1 + dx * along - dy * bend.at(along);
            double y = span.y1 + dy * along + dx * bend.at(along);
            if (entry.segment.isExcluded(x, y)) continue;
            if (entry.segment.isForeground((int) Math.round(x + 16 * dy), (int) Math.round(y - 16 * dx))
                    || entry.segment.isForeground((int) Math.round(x - 16 * dy), (int) Math.round(y + 16 * dx))) masked++;
            if (x < 9 * step || y < 9 * step || x >= entry.frame.width - 1 - 9 * step
                    || y >= entry.frame.height - 1 - 9 * step) continue;
            for (int k = 0; k < 6; k++) {
                double d = (k + 4) * step;
                left[k] = pixel(pixels, x + d * dy, y - d * dx);
                right[k] = pixel(pixels, x - d * dy, y + d * dx);
            }
            double a = median(left, 6), b = median(right, 6);
            for (int k = 0; k < 6; k++) {
                scatter[12 * used + k] = Math.abs(left[k] - a);
                scatter[12 * used + 6 + k] = Math.abs(right[k] - b);
            }
            double centre = (pixel(pixels, x, y) + pixel(pixels, x + step * dy, y - step * dx)
                    + pixel(pixels, x - step * dy, y + step * dx)) / 3;
            differences[used] = centre - Math.max(a, b);
            slopes[used++] = Math.abs(a - b);
        }
        if (used < 3 || used * 2 < n) return Profile.EMPTY;
        double noise = Math.max(0.5, 1.4826 * median(scatter, used * 12));
        double contrast = median(differences, used) / noise;
        // median sorted the samples. A few isolated bright peaks cannot lift the lower quartile.
        boolean continuous = contrast > 2 && differences[used / 4] > noise;
        return new Profile(contrast, noise, masked * 3 >= n, median(slopes, used) > 6 * noise, continuous);
    }

    /** Bilinear sample inside the checked image bounds. */
    private static double pixel(short[][] p, double x, double y) {
        int i = (int) x, j = (int) y;
        double u = x - i, v = y - j;
        return (1 - v) * ((1 - u) * p[j][i] + u * p[j][i + 1])
                + v * ((1 - u) * p[j + 1][i] + u * p[j + 1][i + 1]);
    }

    /** Sorts the populated prefix of a private scratch array and returns its median. */
    private static double median(double[] data, int n) {
        Arrays.sort(data, 0, n);
        return (data[(n - 1) / 2] + data[n / 2]) * 0.5;
    }

    /** Checks individual dots or the separated lobes of a short blend against the local sky in another frame. */
    private static boolean repeats(CameraEvent span, List<CameraSourceExtractor.Source> sources,
                                   List<CameraSourceExtractor.Source> field, Entry target, Entry other, double noise) {
        if (other == null || other == target || noise == 0 || other.segment != target.segment) return false;
        if (span.kind != CameraEventKind.DOTTED_TRAIL && (span.length > 40 || span.length < 8)) return false;
        Offset shift = localOffset(span, field, target, other, noise);
        int present = 0;
        if (span.kind == CameraEventKind.DOTTED_TRAIL) {
            for (CameraSourceExtractor.Source dot : sources) {
                if (recurs(dot.x, dot.y, target, other, noise, shift)) present++;
            }
            return present >= 2 && present * 2 >= sources.size();
        }
        double dx = (span.x2 - span.x1) / 4, dy = (span.y2 - span.y1) / 4;
        return recurs(span.x1 + dx, span.y1 + dy, target, other, noise, shift)
                && recurs(span.x2 - dx, span.y2 - dy, target, other, noise, shift);
    }

    /** Residual displacement after applying the fitted sky motion. */
    private record Offset(double x, double y) {
        static final Offset NONE = new Offset(0, 0);
    }

    /** Median residual of up to nine nearby compact sources, excluding the event and its immediate surroundings. */
    private static Offset localOffset(CameraEvent span, List<CameraSourceExtractor.Source> field, Entry target,
                                      Entry other, double noise) {
        MotionModel model = target.segment.motionModel;
        if (model == null || field.isEmpty()) return Offset.NONE;
        double[] dx = new double[9], dy = new double[9];
        int n = 0;
        for (var star : field) {
            if (star.elongation > 1.6 || star.peakSnr < 8 || star.fwhm > 8) continue;
            double distance = Math.hypot(star.x - span.x, star.y - span.y);
            if (distance > 180 || distance < span.length / 2 + 10) continue;
            double[] p = model.predict(star.x, star.y, (other.timeMillis - target.timeMillis) / 1000.0);
            int x = (int) Math.round(p[0]), y = (int) Math.round(p[1]);
            if (x < 10 || y < 10 || x >= other.frame.width - 10 || y >= other.frame.height - 10) continue;
            int bx = x, by = y;
            short[][] pixels = other.frame.pixels;
            for (int j = y - 4; j <= y + 4; j++) {
                for (int i = x - 4; i <= x + 4; i++) {
                    if (pixels[j][i] > pixels[by][bx]) { bx = i; by = j; }
                }
            }
            if (localPeak(other, bx, by) < 6 * noise) continue;
            dx[n] = bx - p[0];
            dy[n++] = by - p[1];
            if (n == dx.length) break;
        }
        return n < 3 ? Offset.NONE : new Offset(median(dx, n), median(dy, n));
    }

    /** Allows two pixels of local motion-fit error and requires a distinct peak over the surrounding ring. */
    private static boolean recurs(double x, double y, Entry target, Entry other, double noise, Offset shift) {
        double peak = localPeak(target, x, y);
        if (peak < 6 * noise) return false;
        MotionModel model = target.segment.motionModel;
        if (model != null) {
            double[] p = model.predict(x, y, (other.timeMillis - target.timeMillis) / 1000.0);
            x = p[0];
            y = p[1];
        }
        return localPeak(other, x + shift.x, y + shift.y) >= Math.max(5 * noise, peak * 0.35);
    }

    /** Returns the brightest nearby pixel above a ring median, ignoring masked centres. */
    private static double localPeak(Entry entry, double x, double y) {
        int i = (int) Math.round(x), j = (int) Math.round(y);
        if (i < 6 || j < 6 || i >= entry.frame.width - 6 || j >= entry.frame.height - 6
                || entry.segment.isExcluded(x, y)) return 0;
        short[][] p = entry.frame.pixels;
        double peak = Double.NEGATIVE_INFINITY;
        for (int row = j - 2; row <= j + 2; row++) {
            for (int col = i - 2; col <= i + 2; col++) {
                if (!entry.segment.isExcluded(col, row)) peak = Math.max(peak, p[row][col]);
            }
        }
        double[] ring = {p[j][i - 6], p[j][i + 6], p[j - 6][i], p[j + 6][i],
                p[j - 4][i - 4], p[j - 4][i + 4], p[j + 4][i - 4], p[j + 4][i + 4]};
        return peak - median(ring, ring.length);
    }
}
