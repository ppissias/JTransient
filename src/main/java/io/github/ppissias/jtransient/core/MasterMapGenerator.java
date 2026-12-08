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

import io.github.ppissias.jtransient.execution.DiagnosticContext;

import io.github.ppissias.jtransient.engine.ImageFrame;

import java.util.List;
import io.github.ppissias.jtransient.execution.WorkerPool;
import io.github.ppissias.jtransient.execution.CancellationScope;

import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Builds stacked reference images from a sequence of aligned frames.
 */
public class MasterMapGenerator {

    /** Columns gathered at once for the median: their values from every frame stay in the CPU cache. */
    private static final int MEDIAN_STRIP_COLUMNS = 128;
    /** Target memory cap for one row band across all kept frames during bounded-memory stacking. */
    private static final long ROW_BAND_TARGET_BYTES = 128L << 20;

    /** Both stacks built from a bounded-memory row-band pass; {@code median} may be null when precomputed. */
    public record StackedMasters(short[][] median, short[][] maximum) { }

    /**
     * Generates the median master stack (when {@code buildMedian}) and/or the maximum stack (when {@code buildMaximum})
     * by streaming horizontal row bands across {@code access}. Keeps at most ~128 MiB of source rows resident at once
     * while producing results bit-identical to {@link #createMedianMasterStack} and {@link #createMaximumMasterStack}.
     */
    public static StackedMasters createMasterStacks(int width, int height, FramePixelAccess access,
                                                    boolean buildMedian, boolean buildMaximum) {
        if (access == null || access.frameCount() <= 0 || (!buildMedian && !buildMaximum)) {
            return new StackedMasters(null, null);
        }
        int numFrames = access.frameCount();
        int medianIndex = (numFrames - 1) / 2;
        short[][] medianMap = buildMedian ? new short[height][width] : null;
        short[][] maxMap = buildMaximum ? new short[height][width] : null;

        long bytesPerRowAllFrames = Math.max(1L, (long) numFrames * width * Short.BYTES);
        int bandRows = (int) Math.max(16L, Math.min(height, ROW_BAND_TARGET_BYTES / bytesPerRowAllFrames));

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.printf("%n[PHASE 0] Streaming master stacks across %d frames (%d rows/band)...%n",
                    numFrames, bandRows);
        }

        short[][][] band = new short[numFrames][][];
        for (int startRow = 0; startRow < height; startRow += bandRows) {
            CancellationScope.check();
            int rows = Math.min(bandRows, height - startRow);
            for (int i = 0; i < numFrames; i++) {
                CancellationScope.check();
                band[i] = access.rows(i, startRow, rows);
            }
            int bandStart = startRow;
            forEachRow(rows, () -> {
                int[] strip = buildMedian ? new int[MEDIAN_STRIP_COLUMNS * numFrames] : null;
                short[][] sourceRows = buildMaximum ? new short[numFrames][] : null;
                return localY -> {
                    int y = bandStart + localY;
                    if (buildMedian) {
                        short[] medianRow = medianMap[y];
                        for (int x0 = 0; x0 < width; x0 += MEDIAN_STRIP_COLUMNS) {
                            int columns = Math.min(MEDIAN_STRIP_COLUMNS, width - x0);
                            for (int i = 0; i < numFrames; i++) {
                                short[] row = band[i][localY];
                                for (int c = 0; c < columns; c++) {
                                    strip[c * numFrames + i] = PixelEncoding.toShiftedPositiveInt(row[x0 + c]);
                                }
                            }
                            for (int c = 0; c < columns; c++) {
                                medianRow[x0 + c] = PixelEncoding.fromShiftedPositiveInt(
                                        selectInPlace(strip, c * numFrames, numFrames, medianIndex));
                            }
                        }
                    }
                    if (buildMaximum && width > 0) {
                        for (int i = 0; i < numFrames; i++) {
                            sourceRows[i] = band[i][localY];
                        }
                        short[] maxRow = maxMap[y];
                        for (int x = 0; x < width; x++) {
                            int maxPixelValue = 0;
                            for (int i = 0; i < numFrames; i++) {
                                int shifted = PixelEncoding.toShiftedPositiveInt(sourceRows[i][x]);
                                if (shifted > maxPixelValue) {
                                    maxPixelValue = shifted;
                                }
                            }
                            maxRow[x] = PixelEncoding.fromShiftedPositiveInt(maxPixelValue);
                        }
                    }
                };
            });
            for (int i = 0; i < numFrames; i++) {
                band[i] = null;
            }
        }
        return new StackedMasters(medianMap, maxMap);
    }

    /**
     * Generates a Deep Median Master Stack from the sequence to erase transients and perfectly isolate the star map.
     * Each pixel is the lower median of its values in all frames. Rows are processed in parallel; within a row, each
     * frame's row is read contiguously one strip of columns at a time, and the median is found by selection, not by
     * sorting. Selection returns the same value a sort would put at that index.
     */
    public static short[][] createMedianMasterStack(List<ImageFrame> frames) {
        if (frames == null || frames.isEmpty()) return null;

        int height = frames.get(0).pixelData.length;
        int width = frames.get(0).pixelData[0].length;
        int numFrames = frames.size();
        // Lower median, which is the middle value for an odd frame count.
        int medianIndex = (numFrames - 1) / 2;

        short[][] masterMap = new short[height][width];

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n[PHASE 0] Generating Median Master Stack across " + numFrames + " frames...");
        }

        forEachRow(height, () -> {
            // One worker's scratch: a strip's values, one column after another, all frames of a column together.
            int[] strip = new int[MEDIAN_STRIP_COLUMNS * numFrames];
            return y -> {
                short[] medianRow = masterMap[y];
                for (int x0 = 0; x0 < width; x0 += MEDIAN_STRIP_COLUMNS) {
                    int columns = Math.min(MEDIAN_STRIP_COLUMNS, width - x0);
                    for (int i = 0; i < numFrames; i++) {
                        short[] row = frames.get(i).pixelData[y];
                        for (int c = 0; c < columns; c++) {
                            // Shifted to a positive int, so values compare as unsigned 16-bit intensities.
                            strip[c * numFrames + i] = PixelEncoding.toShiftedPositiveInt(row[x0 + c]);
                        }
                    }
                    for (int c = 0; c < columns; c++) {
                        medianRow[x0 + c] = PixelEncoding.fromShiftedPositiveInt(
                                selectInPlace(strip, c * numFrames, numFrames, medianIndex));
                    }
                }
            };
        });

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("  -> Master Stack generation complete.");
        }

        return masterMap;
    }

    /**
     * Hoare quickselect over {@code a[from, from + n)}: places the k-th smallest of those values at {@code from + k}
     * and returns it. Runs of equal values split evenly, so constant columns (fill, saturation) stay linear.
     */
    static int selectInPlace(int[] a, int from, int n, int k) {
        int lo = from;
        int hi = from + n - 1;
        int target = from + k;
        while (lo < hi) {
            int pivot = a[(lo + hi) >>> 1];
            int i = lo;
            int j = hi;
            while (i <= j) {
                while (a[i] < pivot) i++;
                while (a[j] > pivot) j--;
                if (i <= j) {
                    int t = a[i];
                    a[i] = a[j];
                    a[j] = t;
                    i++;
                    j--;
                }
            }
            if (target <= j) {
                hi = j;
            } else if (target >= i) {
                lo = i;
            } else {
                break;
            }
        }
        return a[target];
    }

    /**
     * Generates a Maximum Value Master Stack from the sequence.
     * This preserves swept source footprints for slow-mover morphology and is also exported for visualization.
     * Borrows source pixels read-only, caching their row references during each row's reduction; output rows are new.
     */
    public static short[][] createMaximumMasterStack(List<ImageFrame> frames) {
        if (frames == null || frames.isEmpty()) return null;

        int height = frames.get(0).pixelData.length;
        int width = frames.get(0).pixelData[0].length;
        int numFrames = frames.size();

        short[][] masterMap = new short[height][width];

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n[POST-PROCESS] Generating Maximum Master Stack across " + numFrames + " frames...");
        }

        forEachRow(height, () -> y -> {
            // Borrow each source row once; keep the same shifted-pixel reduction and row cancellation checks. Each
            // pixel's maximum stays in a register over all frames: measured faster than reading each frame's row
            // into a running-maximum row, which loads and stores that row once per frame.
            if (width == 0) return;
            short[][] sourceRows = new short[numFrames][];
            for (int i = 0; i < numFrames; i++) {
                sourceRows[i] = frames.get(i).pixelData[y];
            }
            short[] maximumRow = masterMap[y];
            for (int x = 0; x < width; x++) {
                int maxPixelValue = 0;
                for (int i = 0; i < numFrames; i++) {
                    int shiftedPixelValue = PixelEncoding.toShiftedPositiveInt(sourceRows[i][x]);
                    if (shiftedPixelValue > maxPixelValue) {
                        maxPixelValue = shiftedPixelValue;
                    }
                }
                maximumRow[x] = PixelEncoding.fromShiftedPositiveInt(maxPixelValue);
            }
        });

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("  -> Maximum Stack generation complete.");
        }

        return masterMap;
    }

    /**
     * Runs a row operation over all rows, split into one contiguous range per CPU. Each range gets its own operation
     * from {@code perTask}, so scratch it allocates is private to the worker that runs the range.
     */
    private static void forEachRow(int height, Supplier<IntConsumer> perTask) {
        CancellationScope.check();
        int rowsPerTask = Math.max(1, (height + Runtime.getRuntime().availableProcessors() - 1)
                / Runtime.getRuntime().availableProcessors());
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int start = 0; start < height; start += rowsPerTask) {
            int firstRow = start;
            int lastRow = Math.min(height, start + rowsPerTask);
            tasks.add(() -> {
                IntConsumer operation = perTask.get();
                for (int row = firstRow; row < lastRow; row++) {
                    CancellationScope.check();
                    operation.accept(row);
                }
                return null;
            });
        }
        try {
            WorkerPool.invokeAll(tasks);
        } catch (ExecutionException failure) {
            throw new IllegalStateException("Master-stack row processing failed.", failure.getCause());
        }
    }
}
