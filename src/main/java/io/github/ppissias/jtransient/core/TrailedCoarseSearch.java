package io.github.ppissias.jtransient.core;

import java.util.Arrays;

/** Runs one trail-scoring pass over shared binned residuals, with no per-tile exposure halos. */
public interface TrailedCoarseSearch extends AutoCloseable {
    /** Read-only row-major exposure planes and common coverage. Times are in minutes from the reference instant. */
    record Cube(float[][] planes, byte[] coverage, byte[] centres, int width, int height, int bin, double[] minutes) { }

    /** Reads a tile in coarse pixels. Caller owns its score and winning-motion buffers. */
    record Tile(int x, int y, int width, int height, float[] best, int[] motion) { }

    /** Line taps in plane pixels, with a normalization for the shared PSF filter's correlated noise. */
    record Line(float dx, float dy, int taps, float scale) {
        /** Samples a trail at regular intervals and normalizes its summed noise, in the same units as a point. */
        public static Line of(double vx, double vy, double exposure, double fwhm, int bin) {
            double stepLength = Math.hypot(vx, vy) * exposure;
            int taps = Math.max(1, (int) Math.ceil(stepLength / (0.45 * fwhm)));
            double step = stepLength / taps, sigma = fwhm / 2.3548;
            double variance = taps;
            for (int i = 1; i < taps; i++) variance += 2 * (taps - i) * Math.exp(-i * i * step * step / (4 * sigma * sigma));
            return new Line((float) (vx * exposure / (taps * bin)), (float) (vy * exposure / (taps * bin)),
                    taps, (float) (1 / Math.sqrt(variance)));
        }
    }

    /** Writes the best line-filtered stack and original velocity index at each pixel. */
    boolean search(Tile tile, CoarseControl control) throws CoarseBackendException;

    /** Releases run-owned resources. */
    @Override default void close() { }

    /** Pad only the completed stack for the line filter, in binned pixels. */
    static int padding(double fwhm, int bin) {
        return (int) Math.ceil(FaintMoverSearch.MAX_TRAIL_FWHM * fwhm / (2 * bin)) + 2;
    }

    /** CPU implementation. Each worker owns one shifted sum and support plane at a time. */
    static TrailedCoarseSearch java(Cube cube, double[][] velocities, double exposure, double fwhm) {
        return (tile, control) -> {
            int pad = padding(fwhm, cube.bin), stride = tile.width + 2 * pad, rows = tile.height + 2 * pad;
            float[] sums = new float[stride * rows];
            int[] support = new int[sums.length];
            Arrays.fill(tile.best, Float.NEGATIVE_INFINITY);
            for (int m = 0; m < velocities.length; m++) {
                control.checkCancelled();
                if (control.pastDeadline()) return false;
                if ((m & 127) == 0) control.progress(m, velocities.length, m);
                double vx = velocities[m][0], vy = velocities[m][1];
                Arrays.fill(sums, 0f);
                Arrays.fill(support, 0);
                for (int k = 0; k < cube.planes.length; k++) {
                    int x0 = tile.x - pad + (int) Math.round(vx * cube.minutes[k] / cube.bin);
                    int y0 = tile.y - pad + (int) Math.round(vy * cube.minutes[k] / cube.bin);
                    accumulate(cube, cube.planes[k], x0, y0, stride, rows, sums, support);
                }
                for (int p = 0; p < sums.length; p++) {
                    sums[p] = 2 * support[p] >= cube.planes.length ? sums[p] / (float) Math.sqrt(support[p])
                            : Float.NEGATIVE_INFINITY;
                }
                Line line = Line.of(vx, vy, exposure, fwhm, cube.bin);
                for (int y = 0; y < tile.height; y++) {
                    for (int x = 0; x < tile.width; x++) {
                        int p = y * tile.width + x;
                        if (cube.centres[(tile.y + y) * cube.width + tile.x + x] == 0) continue;
                        float candidate = atLine(sums, stride, x + pad, y + pad, line);
                        if (candidate > tile.best[p]) {
                            tile.best[p] = candidate;
                            tile.motion[p] = m;
                        }
                    }
                }
            }
            return true;
        };
    }

    /** Adds the covered pixels of one shifted exposure to the caller's work buffers. */
    private static void accumulate(Cube cube, float[] plane, int x0, int y0, int stride, int rows,
                                   float[] sum, int[] count) {
        int startX = Math.max(0, -x0), endX = Math.min(stride, cube.width - x0);
        for (int y = Math.max(0, -y0); y < Math.min(rows, cube.height - y0); y++) {
            int in = (y + y0) * cube.width + x0, out = y * stride;
            for (int x = startX; x < endX; x++) {
                if (cube.coverage[in + x] != 0) {
                    sum[out + x] += plane[in + x];
                    count[out + x]++;
                }
            }
        }
    }

    /** Filters a padded shifted sum with bilinear sampling of the trial's centred line. */
    private static float atLine(float[] sums, int stride, int x, int y, Line line) {
        float total = 0;
        for (int t = 0; t < line.taps; t++) {
            float k = t - (line.taps - 1) * 0.5f;
            float u = x + k * line.dx, v = y + k * line.dy;
            int a = (int) u, b = (int) v, i = b * stride + a;
            float aa = sums[i], ab = sums[i + 1], ba = sums[i + stride], bb = sums[i + stride + 1];
            if (!Float.isFinite(Math.min(Math.min(aa, ab), Math.min(ba, bb)))) return Float.NEGATIVE_INFINITY;
            float lo = aa + (u - a) * (ab - aa), hi = ba + (u - a) * (bb - ba);
            total += lo + (v - b) * (hi - lo);
        }
        return total * line.scale;
    }
}
