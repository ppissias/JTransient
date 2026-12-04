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

import io.github.ppissias.jtransient.core.DataArea;
import io.github.ppissias.jtransient.core.PixelEncoding;

import java.util.Arrays;
import java.util.List;

/**
 * Large-scale sky structure that one frame has and the session's other frames do not: a glow, a haze halo, a passing
 * gradient or banding. Each frame's sky is summarised as a map of {@value #TILE}-pixel tile levels (the mean of the
 * middle half of each tile's values) less the frame's own sky level; the session's reference is the median of those
 * maps over the frames quality control keeps. A frame's structure is the 99th percentile of its map's difference from
 * the reference, in units of the frame's pixel noise measured inside the tiles. Static structure, such as a gradient
 * every frame shares, cancels out.
 *
 * <p>Brightened patches of about half the pixel noise are what the faint-streak search breaks into many single-frame
 * detections, and frames with such patches stand out here. The measurement only flags frames: nothing is rejected or
 * changed for it.</p>
 */
public final class SkyStructure {
    /** Tile size in pixels. */
    public static final int TILE = 64;
    /** The flag limit is at least this many noise units. */
    public static final double MIN_LIMIT_NOISE = 2.0;
    /** ... and at least this many times the kept frames' median structure. */
    public static final double MEDIAN_FACTOR = 2.5;
    /** Every second pixel in each direction is sampled for a tile's median. */
    private static final int STEP = 2;

    private SkyStructure() {
    }

    /**
     * One frame's tile map: {@code columns} tiles per row, row-major, NaN where a tile lies mostly outside the area;
     * {@code noise} is the pixel noise inside the tiles (the median over the tiles of each tile's robust spread), which a
     * broad glow or gradient does not raise.
     */
    public record TileMap(int columns, int rows, float[] values, double noise) { }

    /**
     * The frame's tile levels less {@code sky}, measured inside {@code area} (null: the whole frame). A tile needs at
     * least half of its sampled pixels inside the area; partial tiles at the right and bottom edges are left out.
     *
     * @param image frame pixels in the engine's signed-short encoding
     * @param area where the session's frames all hold image data, or null
     * @param sky the frame's sky level in shifted unsigned ADU
     */
    public static TileMap tileMap(short[][] image, DataArea area, double sky) {
        int height = image.length;
        int width = image[0].length;
        int columns = width / TILE;
        int rows = height / TILE;
        float[] values = new float[columns * rows];
        float[] spreads = new float[columns * rows];
        int spreadCount = 0;
        int perTile = (TILE / STEP) * (TILE / STEP);
        int[] sample = new int[perTile];
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                int count = 0;
                for (int y = row * TILE; y < (row + 1) * TILE; y += STEP) {
                    short[] line = image[y];
                    for (int x = column * TILE; x < (column + 1) * TILE; x += STEP) {
                        if (area == null || area.contains(x, y)) sample[count++] = PixelEncoding.toShiftedPositiveInt(line[x]);
                    }
                }
                if (count * 2 < perTile) {
                    values[row * columns + column] = Float.NaN;
                    continue;
                }
                Arrays.sort(sample, 0, count);
                double median = sortedMedian(sample, count);
                // The mean of the middle half: as robust to stars as the median, but not rounded to whole ADU.
                values[row * columns + column] = (float) (middleMean(sample, count) - sky);
                float[] deviations = new float[count];
                for (int k = 0; k < count; k++) deviations[k] = (float) Math.abs(sample[k] - median);
                spreads[spreadCount++] = (float) (1.4826 * median(deviations, count));
            }
        }
        double noise = spreadCount == 0 ? Double.NaN : median(spreads, spreadCount);
        return new TileMap(columns, rows, values, noise);
    }

    /**
     * Each frame's structure against the median map of the {@code reference} frames, in units of the frame's own tile
     * noise; NaN for a frame without a map or a noise. With fewer than three reference frames, every frame with a map
     * is the reference.
     *
     * @param maps tile maps of the frames, null where none was measured; all measured maps have the same size
     * @param reference which frames make up the reference map
     */
    public static double[] structure(List<TileMap> maps, boolean[] reference) {
        int frames = maps.size();
        double[] result = new double[frames];
        Arrays.fill(result, Double.NaN);
        TileMap shape = maps.stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (shape == null || shape.values.length == 0) return result;
        int referenceCount = 0;
        for (int i = 0; i < frames; i++) if (reference[i] && maps.get(i) != null) referenceCount++;
        boolean useAll = referenceCount < 3;
        int tiles = shape.values.length;
        float[] ref = new float[tiles];
        float[] column = new float[frames];
        for (int t = 0; t < tiles; t++) {
            int count = 0;
            for (int i = 0; i < frames; i++) {
                TileMap map = maps.get(i);
                if (map == null || (!useAll && !reference[i]) || map.values.length != tiles) continue;
                float v = map.values[t];
                if (!Float.isNaN(v)) column[count++] = v;
            }
            ref[t] = count == 0 ? Float.NaN : (float) median(column, count);
        }
        float[] residual = new float[tiles];
        for (int i = 0; i < frames; i++) {
            TileMap map = maps.get(i);
            if (map == null || map.values.length != tiles || !(map.noise > 0) || !Double.isFinite(map.noise)) continue;
            int count = 0;
            for (int t = 0; t < tiles; t++) {
                float v = map.values[t] - ref[t];
                if (!Float.isNaN(v)) residual[count++] = v;
            }
            if (count == 0) continue;
            double centre = median(residual, count);
            double[] deviations = new double[count];
            for (int k = 0; k < count; k++) deviations[k] = Math.abs(residual[k] - centre) / map.noise;
            Arrays.sort(deviations);
            result[i] = percentile(deviations, 99);
        }
        return result;
    }

    /**
     * The flag limit: the larger of {@value #MIN_LIMIT_NOISE} noise units and {@value #MEDIAN_FACTOR} times the median
     * structure of the {@code reference} frames (all measured frames when fewer than three); NaN when none was measured.
     */
    public static double limit(double[] structure, boolean[] reference) {
        double[] values = Arrays.stream(indices(structure.length))
                .filter(i -> Double.isFinite(structure[i]) && reference[i]).mapToDouble(i -> structure[i]).toArray();
        if (values.length < 3) values = Arrays.stream(structure).filter(Double::isFinite).toArray();
        if (values.length == 0) return Double.NaN;
        Arrays.sort(values);
        double median = values.length % 2 == 1 ? values[values.length / 2]
                : (values[values.length / 2 - 1] + values[values.length / 2]) / 2;
        return Math.max(MIN_LIMIT_NOISE, MEDIAN_FACTOR * median);
    }

    private static int[] indices(int n) {
        int[] all = new int[n];
        for (int i = 0; i < n; i++) all[i] = i;
        return all;
    }

    /** Linear-interpolated percentile of sorted values. */
    static double percentile(double[] sorted, double p) {
        if (sorted.length == 1) return sorted[0];
        double position = p / 100.0 * (sorted.length - 1);
        int below = (int) Math.floor(position);
        int above = Math.min(sorted.length - 1, below + 1);
        return sorted[below] + (position - below) * (sorted[above] - sorted[below]);
    }

    private static double middleMean(int[] sorted, int count) {
        int from = count / 4;
        int to = Math.max(from + 1, count - count / 4);
        long sum = 0;
        for (int k = from; k < to; k++) sum += sorted[k];
        return sum / (double) (to - from);
    }

    private static double sortedMedian(int[] sorted, int count) {
        return count % 2 == 1 ? sorted[count / 2] : (sorted[count / 2 - 1] + (double) sorted[count / 2]) / 2;
    }

    private static double median(float[] values, int count) {
        float[] copy = Arrays.copyOf(values, count);
        Arrays.sort(copy);
        return count % 2 == 1 ? copy[count / 2] : (copy[count / 2 - 1] + (double) copy[count / 2]) / 2;
    }
}
