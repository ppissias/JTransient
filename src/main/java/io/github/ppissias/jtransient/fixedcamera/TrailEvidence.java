/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 */
package io.github.ppissias.jtransient.fixedcamera;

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
 */
public record TrailEvidence(Double contrast, Double previous, Double next, boolean recurringPeaks,
                            Double extensionContrast, boolean nearForeground) {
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
        Profile now = profile(span, target, step);
        Profile left = profile(span, before, step);
        Profile right = profile(span, after, step);
        int matches = repeats(span, sources, field, target, before, now.noise) ? 1 : 0;
        if (after != before && repeats(span, sources, field, target, after, now.noise)) matches++;
        for (Entry other : neighbours) {
            if (matches >= 2) break;
            if (other != before && other != after && repeats(span, sources, field, target, other, now.noise)) matches++;
        }
        // Short local detections sometimes trace only the bright core of a much longer line.
        Double extension = span.length < 25 && now.value != null && now.value > 2
                ? profile(span, target, step, true).value : null;
        TrailEvidence evidence = new TrailEvidence(now.value, left.value, right.value, matches > 0, extension,
                now.masked || now.edge && (left.edge || right.edge));
        // A genuine line can cross stars. Protect it when most of the centre strip rises above both
        // flanks in this exposure and the line fades in the adjacent images. Dots need no connecting light.
        boolean newRidge = now.continuous && (left.value == null || left.value < now.value * 0.6)
                && (right.value == null || right.value < now.value * 0.6);
        return new Assessment(evidence, matches >= 2 && !newRidge);
    }

    /** Contrast, pixel scatter, mask proximity and strong transverse gradient in one frame. */
    private record Profile(Double value, double noise, boolean masked, boolean edge, boolean continuous) {
        static final Profile EMPTY = new Profile(null, 0, false, false, false);
    }

    /** Samples the central strip and two six-pixel flanks, capping work on long lines. */
    private static Profile profile(CameraEvent span, Entry entry, double step) {
        return profile(span, entry, step, false);
    }

    /** For a short segment, the extension samples 4 to 15 pixels beyond each end, omitting the core. */
    private static Profile profile(CameraEvent span, Entry entry, double step, boolean extension) {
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
            double x = span.x1 + dx * along;
            double y = span.y1 + dy * along;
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
