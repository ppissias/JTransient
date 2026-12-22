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

import io.github.ppissias.jtransient.execution.CancellationScope;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Per-tile sky levels and cloud patches of the fixed-camera screening.
 *
 * <p>Each frame is divided into {@link #COLUMNS} x {@link #ROWS} tiles. A tile's sky level is the
 * median of the 10-70 % trimmed means of its small square blocks (every second pixel of a 16-pixel
 * block), which leaves stars out and does not move in whole steps with 8-bit frames; its star count is the number of screening star peaks
 * in it. After screening, {@link #mark} compares each tile of a segment with its own centred
 * running median over {@link #WINDOW_MILLIS}, removes the change that the frame's sky tiles share
 * (twilight, haze or a deck over the whole sky is left to the whole-frame flags) and divides what
 * is left by the tile's robust spread through the segment. A sky tile, one whose median star count
 * through the segment is at least {@link #MIN_SKY_TILE_STARS}, that departs by
 * {@link #PATCH_SIGMA} or more is a cloud tile of that frame, and the frame gets
 * {@link ConditionFlag#CLOUD_PATCH}.</p>
 */
public final class CloudPatches {
    /** Tile columns across a frame. */
    public static final int COLUMNS = 8;
    /** Tile rows down a frame. */
    public static final int ROWS = 6;
    /** Number of tiles in a frame; tile {@code row * COLUMNS + column}. */
    public static final int TILES = COLUMNS * ROWS;
    /** Departure from the tile's running level, in robust sigmas, that makes it a cloud tile. */
    public static final double PATCH_SIGMA = 8.0;
    /** Half-width of the centred running median of a tile's level, in milliseconds. */
    public static final long WINDOW_MILLIS = 900_000L;
    /** Half-width in frames of the running median when frames have no capture times. */
    static final int WINDOW_FRAMES = 7;
    /**
     * Fewest median star peaks through a segment for a tile to count as sky. It keeps out black fisheye
     * corners and unlit ground, whose level hardly moves, while a sparse all-sky camera's tiles still count.
     */
    static final double MIN_SKY_TILE_STARS = 3.0;
    /** Fewest frames of a segment for its tiles to be judged. */
    static final int MIN_SEGMENT_FRAMES = 10;
    /** Largest block side in pixels. */
    static final int BLOCK = 16;

    private CloudPatches() {
    }

    /**
     * Returns the tile that holds a pixel position.
     *
     * @param x pixel column
     * @param y pixel row
     * @param width frame width
     * @param height frame height
     * @return tile index {@code row * COLUMNS + column}, or -1 outside the frame
     */
    public static int tileIndex(double x, double y, int width, int height) {
        if (!(x >= 0 && y >= 0 && x < width && y < height)) return -1;
        int column = Math.min(COLUMNS - 1, (int) (x * COLUMNS / width));
        int row = Math.min(ROWS - 1, (int) (y * ROWS / height));
        return row * COLUMNS + column;
    }

    /**
     * Returns the pixel rectangle of a tile.
     *
     * @param tile tile index
     * @param width frame width
     * @param height frame height
     * @return {x, y, width, height}
     */
    public static int[] tileRect(int tile, int width, int height) {
        int column = tile % COLUMNS, row = tile / COLUMNS;
        int x0 = (int) Math.ceil(column * (double) width / COLUMNS);
        int x1 = (int) Math.ceil((column + 1) * (double) width / COLUMNS);
        int y0 = (int) Math.ceil(row * (double) height / ROWS);
        int y1 = (int) Math.ceil((row + 1) * (double) height / ROWS);
        return new int[]{x0, y0, Math.min(width, x1) - x0, Math.min(height, y1) - y0};
    }

    /**
     * Measures the sky level of every tile of a frame.
     *
     * @param pixels borrowed frame pixels; not modified
     * @param width frame width
     * @param height frame height
     * @return levels in stored pixel units, NaN for a tile without a whole block
     */
    static float[] tileSky(short[][] pixels, int width, int height) {
        int block = Math.max(1, Math.min(BLOCK, Math.min(width / COLUMNS, height / ROWS) / 2));
        int step = block >= 8 ? 2 : 1;
        int side = (block + step - 1) / step;
        int blocksX = width / block, blocksY = height / block;
        int[] blockTile = new int[blocksX * blocksY];
        double[] blockLevel = new double[blocksX * blocksY];
        int[] perTile = new int[TILES];
        int[] values = new int[side * side];
        int low = values.length / 10, high = Math.max(low + 1, values.length * 7 / 10);
        for (int by = 0; by < blocksY; by++) {
            CancellationScope.check();
            for (int bx = 0; bx < blocksX; bx++) {
                int n = 0;
                for (int y = by * block; y < (by + 1) * block; y += step) {
                    short[] row = pixels[y];
                    for (int x = bx * block; x < (bx + 1) * block; x += step) values[n++] = row[x];
                }
                Arrays.sort(values, 0, n);
                double sum = 0;
                for (int k = low; k < high; k++) sum += values[k];
                int b = by * blocksX + bx;
                blockTile[b] = tileIndex(bx * block + block / 2.0, by * block + block / 2.0, width, height);
                blockLevel[b] = sum / (high - low);
                perTile[blockTile[b]]++;
            }
        }
        double[][] levels = new double[TILES][];
        for (int t = 0; t < TILES; t++) levels[t] = new double[perTile[t]];
        int[] filled = new int[TILES];
        for (int b = 0; b < blockTile.length; b++) levels[blockTile[b]][filled[blockTile[b]]++] = blockLevel[b];
        float[] out = new float[TILES];
        for (int t = 0; t < TILES; t++) out[t] = (float) median(levels[t], levels[t].length);
        return out;
    }

    /**
     * Counts star peaks per tile.
     *
     * @param xs peak columns
     * @param ys peak rows
     * @param count number of peaks to use
     * @param width frame width
     * @param height frame height
     * @return peaks per tile
     */
    static int[] tileStars(double[] xs, double[] ys, int count, int width, int height) {
        int[] out = new int[TILES];
        for (int i = 0; i < count; i++) {
            int tile = tileIndex(xs[i], ys[i], width, height);
            if (tile >= 0) out[tile]++;
        }
        return out;
    }

    /**
     * Returns the conditions with cloud tiles and {@link ConditionFlag#CLOUD_PATCH} set, segment by
     * segment. Frames without tile levels, and segments with fewer than {@link #MIN_SEGMENT_FRAMES}
     * frames, are returned unchanged.
     *
     * @param conditions screening conditions in time order
     * @param segments learned segments
     * @return new list of conditions
     */
    static List<FrameCondition> mark(List<FrameCondition> conditions, List<SegmentModel> segments) {
        List<FrameCondition> out = new ArrayList<>(conditions);
        for (SegmentModel segment : segments) {
            List<Integer> members = new ArrayList<>();
            for (int i = 0; i < conditions.size(); i++) {
                FrameCondition c = conditions.get(i);
                if (c.frameIndex >= segment.firstFrameIndex && c.frameIndex <= segment.lastFrameIndex && c.hasTiles()) {
                    members.add(i);
                }
            }
            if (members.size() < MIN_SEGMENT_FRAMES) continue;
            long[] masks = cloudMasks(conditions, members);
            for (int k = 0; k < members.size(); k++) {
                if (masks[k] == 0L) continue;
                out.set(members.get(k), conditions.get(members.get(k)).withCloudTiles(masks[k]));
            }
        }
        return out;
    }

    /** Returns the cloud-tile mask of each member frame of one segment. */
    private static long[] cloudMasks(List<FrameCondition> conditions, List<Integer> members) {
        int n = members.size();
        boolean timed = true;
        long[] times = new long[n];
        double[][] level = new double[n][TILES];
        for (int k = 0; k < n; k++) {
            FrameCondition c = conditions.get(members.get(k));
            times[k] = c.timestampMillis;
            if (c.timestampMillis < 0) timed = false;
            for (int t = 0; t < TILES; t++) level[k][t] = c.tileSky(t);
        }
        boolean[] sky = new boolean[TILES];
        double[] column = new double[n];
        for (int t = 0; t < TILES; t++) {
            boolean finite = true;
            for (int k = 0; k < n; k++) {
                column[k] = conditions.get(members.get(k)).tileStars(t);
                finite &= Double.isFinite(level[k][t]);
            }
            sky[t] = finite && median(column, n) >= MIN_SKY_TILE_STARS;
        }
        double[][] residual = new double[n][TILES];
        double[] window = new double[n];
        for (int t = 0; t < TILES; t++) {
            if (!sky[t]) continue;
            CancellationScope.check();
            int lo = 0, hi = 0;
            for (int k = 0; k < n; k++) {
                if (timed) {
                    while (times[lo] < times[k] - WINDOW_MILLIS) lo++;
                    while (hi + 1 < n && times[hi + 1] <= times[k] + WINDOW_MILLIS) hi++;
                } else {
                    lo = Math.max(0, k - WINDOW_FRAMES);
                    hi = Math.min(n - 1, k + WINDOW_FRAMES);
                }
                int m = 0;
                for (int j = lo; j <= hi; j++) window[m++] = level[j][t];
                residual[k][t] = level[k][t] - median(window, m);
            }
        }
        double[] shared = new double[TILES];
        for (int k = 0; k < n; k++) {
            int m = 0;
            for (int t = 0; t < TILES; t++) if (sky[t]) shared[m++] = residual[k][t];
            double common = m > 0 ? median(shared, m) : 0.0;
            for (int t = 0; t < TILES; t++) if (sky[t]) residual[k][t] -= common;
        }
        long[] masks = new long[n];
        for (int t = 0; t < TILES; t++) {
            if (!sky[t]) continue;
            for (int k = 0; k < n; k++) column[k] = residual[k][t];
            double centre = median(column, n);
            for (int k = 0; k < n; k++) window[k] = Math.abs(residual[k][t] - centre);
            double spread = Math.max(1.4826 * median(window, n), 1e-6);
            for (int k = 0; k < n; k++) {
                if (Math.abs(residual[k][t]) >= PATCH_SIGMA * spread) masks[k] |= 1L << t;
            }
        }
        return masks;
    }

    /** Median of the first n values; sorts a copy. */
    private static double median(double[] values, int n) {
        if (n <= 0) return Double.NaN;
        double[] a = Arrays.copyOf(values, n);
        Arrays.sort(a);
        return (n & 1) == 1 ? a[n / 2] : 0.5 * (a[n / 2 - 1] + a[n / 2]);
    }
}
