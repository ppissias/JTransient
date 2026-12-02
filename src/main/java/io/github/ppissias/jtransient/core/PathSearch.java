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

import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.CancellationScope;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Looks for an object along a known path, for example one predicted from its orbit in a session where it was not
 * detected (too few frames, too faint for a blind search). It is the faint-mover search narrowed to one path: the
 * frames are prepared exactly as the faint-mover search prepares a tile, and the path is scored as it scores a motion.
 *
 * <p>Per probe (the path, and the same path moved by each control offset) a region around the moved path is cut from
 * every frame. The per-pixel median of the cut-outs is the static sky, their per-pixel minimum the image the star
 * cores are found on (a slow object brightens the median of a short visit, not its minimum), and each frame's
 * transparency is measured on the full frames against the median of up to {@value #REFERENCE_FRAMES} of them
 * ({@link FrameTransparency}); as in the faint-mover search, the residuals allow for clouds only when the frames'
 * transparency spread is above the given limit. {@link FaintMoverSearch#prepareTile} then turns each frame into a weighted, normalised
 * and filtered residual: the frame minus the static sky scaled to its transparency and corrected by the frames
 * themselves ({@link StaticField}), minus its local background, divided by its noise, clipped, weighted by its
 * transparency over its noise, with star cores and fill masked, and filtered with a Gaussian of the star width.</p>
 *
 * <p>The path's score at an offset is the sum of the frames' residuals at their positions on the moved path over the
 * empirical noise of such sums: the robust spread of the same path shape stacked across the region, as the faint-mover
 * search measures a tile's noise. As in its few-frame check, no frame adds more than the path's typical frame plus
 * {@link FaintMoverSearch#FRAME_LIMIT_SIGMA} frame noises, so one residual in one frame cannot make a detection. The
 * best score over the whole-pixel offsets within the search radius is the result.</p>
 */
public final class PathSearch {
    /** Pixels from the frame border that are not searched. */
    static final int BORDER = 25;
    /** Frames, spread over the path, whose median is the reference for the frames' transparency. */
    static final int REFERENCE_FRAMES = 9;
    /** Pixels around the searched offsets where the path's noise is sampled. */
    static final int NOISE_REACH = 64;
    /** Most positions sampled for the noise. */
    static final int NOISE_SAMPLES = 20_000;

    /** Stateless. */
    private PathSearch() { }

    /** Gives a frame's pixels by its index, 16-bit signed as JTransient stores frames (value + 32768 is the ADU). */
    @FunctionalInterface
    public interface FrameSource {
        short[][] frame(int index) throws IOException;
    }

    /** The object's expected pixel position in one frame, given by the frame's index in the {@link FrameSource}. */
    public record Position(int frame, double x, double y) { }

    /** The search at one place: best offset from the path (pixels), its signal-to-noise, and the frames used. */
    public record Probe(double dx, double dy, double snr, int frames) { }

    /** The search on the path and at the control places. */
    public record Result(Probe path, List<Probe> controls) {
        /** The highest control signal-to-noise, or NaN without controls. */
        public double controlMax() {
            return controls.stream().mapToDouble(Probe::snr).max().orElse(Double.NaN);
        }
    }

    /**
     * Searches the frames along the path, and along the same path moved by {@code controlOffsets} (pixels, as {dx, dy}
     * pairs, for the controls). Each frame is read twice at most (up to {@value #REFERENCE_FRAMES} of them for the
     * transparency reference, then every frame once), and only the regions searched are kept. Cancelled through
     * {@link CancellationScope}.
     *
     * @param predictions the path: at least three frames, since the median sky of fewer would keep the object
     * @param radius search radius around the path, pixels
     * @param fwhm the stars' width, pixels
     * @param excluded areas left out, as {x, y, width, height} in frame pixels
     * @param cloudSpread the frames' transparency spread above which clouds are allowed for, as the faint-mover search's
     *                    {@link io.github.ppissias.jtransient.config.DetectionConfig#faintMoverCloudSpread}
     * @throws IllegalArgumentException with fewer than three frames on the path
     * @throws IOException when the source cannot give a frame
     */
    public static Result search(FrameSource frames, List<Position> predictions, double radius, double fwhm,
                                List<double[]> controlOffsets, List<int[]> excluded, double cloudSpread) throws IOException {
        if (predictions.size() < 3) throw new IllegalArgumentException("A path search needs at least three frames on the path.");
        List<double[]> offsets = new ArrayList<>();
        offsets.add(new double[]{0, 0});
        offsets.addAll(controlOffsets);
        float[] kernel = FaintStreakSearch.kernel(fwhm / 2.3548);
        int margin = kernel.length + FaintMoverSearch.FILL_GROW;
        int reach = (int) Math.ceil(radius) + NOISE_REACH;
        // Per probe: the searched region (the moved path with the reach), and the cut-out, that region with the margin.
        int probes = offsets.size();
        int[][] region = new int[probes][];
        for (int p = 0; p < probes; p++) {
            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (Position q : predictions) {
                minX = Math.min(minX, q.x() + offsets.get(p)[0]); maxX = Math.max(maxX, q.x() + offsets.get(p)[0]);
                minY = Math.min(minY, q.y() + offsets.get(p)[1]); maxY = Math.max(maxY, q.y() + offsets.get(p)[1]);
            }
            int x0 = (int) Math.floor(minX) - reach - margin, y0 = (int) Math.floor(minY) - reach - margin;
            region[p] = new int[]{x0, y0, (int) Math.ceil(maxX) + reach + margin - x0 + 1,
                    (int) Math.ceil(maxY) + reach + margin - y0 + 1};
        }
        int n = predictions.size();
        FrameTransparency.Reference reference = transparencyReference(frames, predictions, fwhm);
        double[] transparency = new double[n];
        short[][][][] cuts = new short[probes][n][][];
        for (int k = 0; k < n; k++) {
            CancellationScope.check();
            short[][] pixels = frames.frame(predictions.get(k).frame());
            transparency[k] = reference == null ? Double.NaN : reference.of(pixels);
            for (int p = 0; p < probes; p++) cuts[p][k] = crop(pixels, region[p], excluded);
        }
        Probe path = null;
        List<Probe> controls = new ArrayList<>();
        for (int p = 0; p < probes; p++) {
            Probe probe = probe(cuts[p], transparency, predictions, offsets.get(p), region[p], radius, fwhm, margin, cloudSpread);
            cuts[p] = null;
            if (p == 0) path = probe; else if (probe != null) controls.add(probe);
        }
        return new Result(path, controls);
    }

    /**
     * One probe: the region's frames prepared as a faint-mover tile, then the best path score over the offsets within
     * the radius; null when no offset has three frames with data.
     */
    private static Probe probe(short[][][] cut, double[] transparency, List<Position> predictions, double[] shift,
                               int[] region, double radius, double fwhm, int margin, double cloudSpread) {
        int n = cut.length, height = cut[0].length, width = cut[0][0].length;
        FaintMoverSearch.Input input = new FaintMoverSearch.Input();
        List<ImageFrame> frames = new ArrayList<>(n);
        for (int k = 0; k < n; k++) frames.add(new ImageFrame(k, "", cut[k], 0L, 0L));
        input.frames = frames;
        input.masterStack = new short[height][width];
        input.starReference = new short[height][width];
        medianAndMinimum(cut, input.masterStack, input.starReference);
        input.transparency = transparency;
        input.transparencyMeasured = true;
        input.cloudCorrection = FaintMoverSearch.cloudCorrection(FaintMoverSearch.transparencySpread(transparency), cloudSpread);
        FaintMoverSearch.Plan plan = FaintMoverSearch.regionPlan(input, fwhm, margin);
        int w = width - 2 * margin, h = height - 2 * margin;
        FaintMoverSearch.PreparedTile tile = FaintMoverSearch.prepareTile(plan, margin, margin, w, h, null, true);
        float[][] residuals = tile.residuals();
        boolean[] bad = tile.bad();
        boolean[] outside = tile.outside();

        // Each frame's position on the moved path in the cut-out, and relative to the first frame.
        int[] px = new int[n], py = new int[n], sx = new int[n], sy = new int[n];
        for (int k = 0; k < n; k++) {
            px[k] = (int) Math.round(predictions.get(k).x() + shift[0] - region[0]);
            py[k] = (int) Math.round(predictions.get(k).y() + shift[1] - region[1]);
            sx[k] = px[k] - px[0];
            sy[k] = py[k] - py[0];
        }
        double noise = noise(residuals, outside, bad, width, height, margin, sx, sy);
        if (!(noise > 0)) return null;
        int r = (int) Math.ceil(radius);
        Probe best = null;
        for (int dy = -r; dy <= r; dy++) for (int dx = -r; dx <= r; dx++) {
            if (dx * dx + dy * dy > radius * radius) continue;
            int x = px[0] + dx, y = py[0] + dy;
            int used = 0;
            for (int k = 0; k < n; k++) {
                int i = (y + sy[k]) * width + x + sx[k];
                if (!bad[i]) used++;
            }
            if (used < 3) continue;
            // The faint-mover few-frame check takes tile coordinates: the cut-out less the margin.
            double score = FaintMoverSearch.frameLimitedScore(plan, residuals, bad, tile.streakMasks(), width,
                    x - margin, y - margin, sx, sy, noise);
            if (best == null || score > best.snr()) best = new Probe(dx, dy, score, used);
        }
        return best;
    }

    /**
     * The robust spread of the path shape's stack over the region, on the faint-mover search's scale: at evenly spread
     * positions whose first frame lies outside the masks, the sum over the frames over the root of the frames with data
     * times all frames (paths with fewer than half the frames on data left out), as {@link FaintMoverSearch#stackNoise}.
     */
    private static double noise(float[][] residuals, boolean[] outside, boolean[] bad, int width, int height, int margin,
                                int[] sx, int[] sy) {
        int n = residuals.length;
        int minSx = 0, maxSx = 0, minSy = 0, maxSy = 0;
        for (int k = 0; k < n; k++) {
            minSx = Math.min(minSx, sx[k]); maxSx = Math.max(maxSx, sx[k]);
            minSy = Math.min(minSy, sy[k]); maxSy = Math.max(maxSy, sy[k]);
        }
        int x0 = margin - minSx, x1 = width - margin - maxSx, y0 = margin - minSy, y1 = height - margin - maxSy;
        if (x1 <= x0 || y1 <= y0) return 0;
        long positions = (long) (x1 - x0) * (y1 - y0);
        int stride = (int) Math.max(1, positions / NOISE_SAMPLES);
        float[] sample = new float[(int) Math.min(NOISE_SAMPLES + 1, positions)];
        int count = 0;
        for (long j = 0; j < positions && count < sample.length; j += stride) {
            int x = x0 + (int) (j % (x1 - x0)), y = y0 + (int) (j / (x1 - x0));
            if (bad[y * width + x]) continue;
            float sum = 0f;
            int valid = 0;
            for (int k = 0; k < n; k++) {
                int i = (y + sy[k]) * width + x + sx[k];
                if (!outside[i]) valid++;
                sum += residuals[k][i];
            }
            if (2 * valid >= n) sample[count++] = (float) (sum / Math.sqrt((double) valid * n));
        }
        return count > 0 ? FaintMoverSearch.centreAndSpread(sample, count)[1] : 0;
    }

    /** Per pixel, the median and the minimum of the cut-outs' data (fill where no frame has data). */
    private static void medianAndMinimum(short[][][] cut, short[][] median, short[][] minimum) {
        int n = cut.length, height = median.length, width = median[0].length;
        short[] values = new short[n];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int m = 0;
            for (short[][] frame : cut) {
                short v = frame[y][x];
                if (v > DataArea.FILL_THRESHOLD) values[m++] = v;
            }
            if (m == 0) {
                median[y][x] = Short.MIN_VALUE;
                minimum[y][x] = Short.MIN_VALUE;
                continue;
            }
            Arrays.sort(values, 0, m);
            median[y][x] = m % 2 == 1 ? values[m / 2] : (short) ((values[m / 2 - 1] + values[m / 2]) / 2);
            minimum[y][x] = values[0];
        }
    }

    /**
     * The stars the frames' transparency is measured on: those of the per-pixel median of up to
     * {@value #REFERENCE_FRAMES} frames spread over the path. Null when the median has too few stars; the frames then
     * count as equally transparent.
     */
    private static FrameTransparency.Reference transparencyReference(FrameSource source, List<Position> predictions,
                                                                     double fwhm) throws IOException {
        int n = predictions.size();
        int m = Math.min(REFERENCE_FRAMES, n);
        short[][][] frames = new short[m][][];
        for (int i = 0; i < m; i++) {
            CancellationScope.check();
            int k = m == 1 ? 0 : (int) Math.round((double) i * (n - 1) / (m - 1));
            frames[i] = source.frame(predictions.get(k).frame());
        }
        int height = frames[0].length, width = frames[0][0].length;
        short[][] median = new short[height][width];
        short[] values = new short[m];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                for (int i = 0; i < m; i++) values[i] = y < frames[i].length && x < frames[i][y].length ? frames[i][y][x] : Short.MIN_VALUE;
                Arrays.sort(values);
                median[y][x] = values[m / 2];
            }
        }
        return FrameTransparency.reference(median, null, fwhm);
    }

    /**
     * The frame's pixels in a region: fill (the lowest value) outside the frame, within {@value #BORDER} px of its
     * border, in its registration fill, or in an excluded area ({x, y, width, height}).
     */
    private static short[][] crop(short[][] pixels, int[] r, List<int[]> excluded) {
        short[][] out = new short[r[3]][r[2]];
        int height = pixels.length, width = pixels[0].length;
        for (int y = 0; y < r[3]; y++) for (int x = 0; x < r[2]; x++) {
            int fx = r[0] + x, fy = r[1] + y;
            short v = Short.MIN_VALUE;
            boolean masked = fx < BORDER || fy < BORDER || fx >= width - BORDER || fy >= height - BORDER;
            for (int[] e : excluded) masked |= fx >= e[0] && fy >= e[1] && fx < e[0] + e[2] && fy < e[1] + e[3];
            if (!masked) v = pixels[fy][fx];
            out[y][x] = v;
        }
        return out;
    }
}
