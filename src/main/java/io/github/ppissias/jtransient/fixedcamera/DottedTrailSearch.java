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
import io.github.ppissias.jtransient.execution.WorkerPool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

/**
 * Finds the dotted trails among one frame's point-like candidates.
 *
 * <p>A trail is a run of points within {@value #LINE_HALF_WIDTH_PX} px of the line through two unused points, taken in
 * order along that line, whose spacings stay within a fractional tolerance of their median; gaps under
 * {@value #MIN_DOT_GAP_PX} px are kept in the run without being checked. The search is greedy: each round takes the
 * longest run of all lines (on a tie, the first line in point order, and the first run along it), marks its points
 * used, and repeats until no run of the minimum length is left.</p>
 *
 * <p>A line's longest run depends only on the unused points within its band, so each pair of points is measured once
 * and again only after a chosen trail took a point from its band; a band left with too few points for a run is known
 * from its count without measuring. That gives the same trails, in the same order, as measuring every pair in every
 * round. To measure a line, the search looks only at the points in the grid cells its band crosses, with the same
 * distance test. The pairs are measured, and each first point's best pair found, as tasks on the worker pool bound to
 * the calling thread (inline without one, or for few points); each pair's result is the same however they are
 * split.</p>
 */
final class DottedTrailSearch {
    /** Half-width of the band around a line, in pixels. */
    static final double LINE_HALF_WIDTH_PX = 4.0;
    /** Two points closer than this, in pixels, define no line. */
    static final double MIN_PAIR_SEPARATION_PX = 2.0;
    /** Spacings shorter than this, in pixels, stay in a run without being checked. */
    static final double MIN_DOT_GAP_PX = 2.0;

    /** Pair state: the two points are too close to define a line. */
    private static final int NO_LINE = -1;
    /** Pair state: fewer points in the band than a run needs; removing points never adds any. */
    private static final int TOO_FEW = -2;
    /**
     * Extra reach, in pixels, of the cells looked at beyond the band, so that rounding never leaves out a point the
     * distance test would take; the distance test itself is unchanged.
     */
    private static final double CELL_MARGIN_PX = 1.0;
    /**
     * Extra width, in pixels, of the test that picks the pairs to measure again, so that rounding never skips a pair
     * whose band lost a point; far more than the rounding of pixel coordinates.
     */
    private static final double REMEASURE_MARGIN_PX = 0.01;
    /** Fewest points for which the pairs are measured in parallel tasks. */
    private static final int PARALLEL_MIN_POINTS = 256;
    /** Tasks per worker when measuring pairs, to even out uneven work. */
    private static final int TASKS_PER_WORKER = 4;

    private DottedTrailSearch() {
    }

    /** One dotted trail: its points in order along the line, and the median of their spacings in pixels. */
    static final class Trail {
        /** Indices into the searched points, in order along the line. */
        final int[] points;
        /** Upper median of the consecutive spacings along the line, including gaps under the minimum, in pixels. */
        final double spacing;

        Trail(int[] points, double spacing) {
            this.points = points;
            this.spacing = spacing;
        }
    }

    /**
     * Finds the dotted trails, in the order the greedy search takes them.
     *
     * @param x point x positions in pixels
     * @param y point y positions in pixels, the same length as {@code x}
     * @param minDots fewest points in a trail
     * @param spacingTolerance largest allowed deviation of a spacing from the run's median, as a fraction of it
     * @return the trails; a point belongs to at most one
     */
    static List<Trail> find(double[] x, double[] y, int minDots, double spacingTolerance) {
        if (x.length != y.length) throw new IllegalArgumentException("x and y must have the same length");
        Search search = new Search(x, y, minDots, spacingTolerance);
        return search.run();
    }

    /**
     * The points in square cells, each cell's points in index order, so that the points near a line are found by
     * looking at the cells its band crosses. Points with a non-finite coordinate are left out: no distance test takes
     * them.
     */
    private static final class PointGrid {
        final double minX;
        final double minY;
        final double cell;
        final int cols;
        final int rows;
        /** Start of each cell's points in {@link #members}; one more entry than cells. */
        final int[] start;
        final int[] members;

        PointGrid(double[] x, double[] y) {
            int n = x.length;
            double loX = Double.POSITIVE_INFINITY, hiX = Double.NEGATIVE_INFINITY;
            double loY = Double.POSITIVE_INFINITY, hiY = Double.NEGATIVE_INFINITY;
            int finite = 0;
            for (int k = 0; k < n; k++) {
                if (!Double.isFinite(x[k]) || !Double.isFinite(y[k])) continue;
                finite++;
                loX = Math.min(loX, x[k]);
                hiX = Math.max(hiX, x[k]);
                loY = Math.min(loY, y[k]);
                hiY = Math.max(hiY, y[k]);
            }
            if (finite == 0) {
                loX = hiX = loY = hiY = 0;
            }
            double width = hiX - loX;
            double height = hiY - loY;
            double area = (width + 1) * (height + 1);
            // About two points per cell.
            double size = Math.max(8.0, Math.sqrt(2 * area / Math.max(1, finite)));
            this.minX = loX;
            this.minY = loY;
            this.cell = size;
            this.cols = (int) Math.min(Integer.MAX_VALUE / 4, Math.floor(width / size) + 1);
            this.rows = (int) Math.min(Integer.MAX_VALUE / 4, Math.floor(height / size) + 1);
            int cells = Math.multiplyExact(cols, rows);
            int[] cellOf = new int[n];
            int[] counts = new int[cells + 1];
            for (int k = 0; k < n; k++) {
                if (!Double.isFinite(x[k]) || !Double.isFinite(y[k])) {
                    cellOf[k] = -1;
                    continue;
                }
                int c = row(y[k]) * cols + column(x[k]);
                cellOf[k] = c;
                counts[c + 1]++;
            }
            for (int c = 0; c < cells; c++) counts[c + 1] += counts[c];
            this.start = counts.clone();
            this.members = new int[finite];
            int[] next = counts;
            for (int k = 0; k < n; k++) {
                if (cellOf[k] >= 0) members[next[cellOf[k]]++] = k;
            }
        }

        int column(double v) {
            return clamp((v - minX) / cell, cols);
        }

        int row(double v) {
            return clamp((v - minY) / cell, rows);
        }

        private static int clamp(double position, int count) {
            if (!(position > 0)) return 0;
            if (position >= count) return count - 1;
            return (int) position;
        }
    }

    /** The working state of one search: point usage, each pair's longest run and the point grid. */
    private static final class Search {
        private final double[] x;
        private final double[] y;
        private final int n;
        private final int minDots;
        private final int needOnLine;
        private final double tolerance;
        private final boolean[] used;
        /** Longest run per pair i < j at {@link #pairIndex}, or {@link #NO_LINE} / {@link #TOO_FEW}. */
        private final int[] longest;
        /** Unused points in each measured pair's band, where {@link #longest} is a run (zero or more). */
        private final int[] bandCount;
        /**
         * Per first point i: the longest run of its pairs with unused second points, and the first j that has it
         * (0 and -1 when none has a run), kept by the task that last measured the row.
         */
        private final int[] rowBest;
        private final int[] rowBestJ;
        private final PointGrid grid;

        Search(double[] x, double[] y, int minDots, double tolerance) {
            this.x = x;
            this.y = y;
            this.n = x.length;
            this.minDots = minDots;
            this.needOnLine = Math.max(2, minDots);
            this.tolerance = tolerance;
            this.used = new boolean[n];
            long pairs = (long) n * (n - 1) / 2;
            if (pairs > Integer.MAX_VALUE) throw new IllegalArgumentException("Too many points for the dotted-trail search: " + n);
            this.longest = new int[(int) pairs];
            this.bandCount = new int[(int) pairs];
            this.rowBest = new int[n];
            this.rowBestJ = new int[n];
            this.grid = n < needOnLine ? null : new PointGrid(x, y);
        }

        List<Trail> run() {
            List<Trail> trails = new ArrayList<>();
            if (n < needOnLine) return trails;
            inTasks((line, i) -> {
                int base = pairIndex(i, i + 1);
                int best = 0, bestJ = -1;
                for (int j = i + 1; j < n; j++) {
                    int index = base + (j - i - 1);
                    int run = line.measure(i, j);
                    longest[index] = run;
                    bandCount[index] = line.count;
                    if (run > best) {
                        best = run;
                        bestJ = j;
                    }
                }
                rowBest[i] = best;
                rowBestJ[i] = bestJ;
            });
            Line line = new Line();
            while (true) {
                CancellationScope.check();
                // The longest run of all live pairs, the first in pair order on a tie.
                int bestI = -1, bestJ = -1, bestCount = 0;
                for (int i = 0; i < n; i++) {
                    if (used[i]) continue;
                    if (rowBest[i] > bestCount) {
                        bestCount = rowBest[i];
                        bestI = i;
                        bestJ = rowBestJ[i];
                    }
                }
                if (bestI < 0) break;
                Trail trail = line.trailOf(bestI, bestJ, bestCount);
                trails.add(trail);
                for (int p : trail.points) used[p] = true;
                remeasureLinesThrough(trail.points);
            }
            return trails;
        }

        /**
         * Measures again every live pair whose band held one of the points just taken, and finds each row's best
         * pair again. A quick test a little wider than the band picks the pairs to look at; for those, the distance
         * test of {@link Line#collect} says which taken points were in the band. A band that lost none keeps its run;
         * one left with fewer points than a run needs is {@link #TOO_FEW} without measuring.
         */
        private void remeasureLinesThrough(int[] taken) {
            double reach = LINE_HALF_WIDTH_PX + REMEASURE_MARGIN_PX;
            double reachSquared = reach * reach;
            inTasks((line, i) -> {
                if (used[i]) return;
                double ax = x[i];
                double ay = y[i];
                int base = pairIndex(i, i + 1);
                int best = 0, bestJ = -1;
                for (int j = i + 1; j < n; j++) {
                    if (used[j]) continue;
                    int index = base + (j - i - 1);
                    int run = longest[index];
                    if (run < 0) continue;
                    double dx = x[j] - ax;
                    double dy = y[j] - ay;
                    double limit = reachSquared * (dx * dx + dy * dy);
                    boolean near = false;
                    for (int k : taken) {
                        double cross = (y[k] - ay) * dx - (x[k] - ax) * dy;
                        if (cross * cross <= limit) {
                            near = true;
                            break;
                        }
                    }
                    if (near) {
                        double d = Math.hypot(dx, dy);
                        double ux = dx / d;
                        double uy = dy / d;
                        int lost = 0;
                        for (int k : taken) {
                            double rx = x[k] - ax;
                            double ry = y[k] - ay;
                            if (Math.abs(-rx * uy + ry * ux) <= LINE_HALF_WIDTH_PX) lost++;
                        }
                        if (lost > 0) {
                            if (bandCount[index] - lost < needOnLine) {
                                run = TOO_FEW;
                            } else {
                                run = line.measure(i, j);
                                bandCount[index] = line.count;
                            }
                            longest[index] = run;
                        }
                    }
                    if (run > best) {
                        best = run;
                        bestJ = j;
                    }
                }
                rowBest[i] = best;
                rowBestJ[i] = bestJ;
            });
        }

        /** Work on the pairs of one first point, with a task's own scratch. */
        private interface PairWork {
            void forFirst(Line line, int i);
        }

        /**
         * Runs {@code work} for every first point i, in tasks of about equal pair counts on the worker pool bound to
         * the calling thread (inline without one). Each task has its own scratch and writes only its own pairs.
         */
        private void inTasks(PairWork work) {
            int workers = WorkerPool.currentMaxWorkers();
            if (workers <= 1 || n < PARALLEL_MIN_POINTS) {
                Line line = new Line();
                for (int i = 0; i < n; i++) {
                    CancellationScope.check();
                    work.forFirst(line, i);
                }
                return;
            }
            int tasks = (int) Math.min(n, (long) workers * TASKS_PER_WORKER);
            long pairs = (long) n * (n - 1) / 2;
            List<Callable<Void>> list = new ArrayList<>(tasks);
            int from = 0;
            long done = 0;
            for (int t = 1; t <= tasks && from < n; t++) {
                long target = pairs * t / tasks;
                int to = from;
                while (to < n && (done < target || to == from)) {
                    done += n - 1 - to;
                    to++;
                }
                if (t == tasks) to = n;
                int first = from;
                int last = to;
                list.add(() -> {
                    Line line = new Line();
                    for (int i = first; i < last; i++) {
                        CancellationScope.check();
                        work.forFirst(line, i);
                    }
                    return null;
                });
                from = to;
            }
            try {
                WorkerPool.invokeAll(list);
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IllegalStateException("Dotted-trail search failed.", cause);
            }
        }

        /** Index of pair i < j in {@link #longest}. */
        private int pairIndex(int i, int j) {
            return (int) ((long) i * n - (long) i * (i + 1) / 2 + (j - i - 1));
        }

        /** Scratch for measuring one line at a time, grown as needed; one per task. */
        private final class Line {
            private int[] onLine = new int[16];
            private double[] along = new double[16];
            private int[] order = new int[16];
            private double[] coords = new double[16];
            private double[] sortedSpacings = new double[16];
            /** Points in the band of the line last measured, when it held enough for a run. */
            int count;

            /**
             * The longest run on the line through unused points i and j, or {@link #NO_LINE} or {@link #TOO_FEW};
             * 0 when the band holds enough points but no run of the minimum length.
             */
            int measure(int i, int j) {
                count = collect(i, j);
                if (count < 0) return count;
                return longestRun(count)[0];
            }

            /** The run the search takes on the line through i and j, with its spacing. */
            Trail trailOf(int i, int j, int expected) {
                int count = collect(i, j);
                int[] run = longestRun(count);
                if (run[0] != expected) throw new IllegalStateException("Dotted-trail count changed for a pair");
                int start = run[1];
                int[] points = new int[expected];
                for (int q = 0; q < expected; q++) points[q] = onLine[order[start + q]];
                double[] spacings = new double[expected - 1];
                for (int q = 0; q + 1 < expected; q++) spacings[q] = coords[start + q + 1] - coords[start + q];
                Arrays.sort(spacings);
                return new Trail(points, spacings[spacings.length / 2]);
            }

            /**
             * Fills {@link #onLine}, {@link #along}, {@link #order} and {@link #coords} for the line through i and j:
             * the unused points within its band in index order, then sorted along the line, keeping index order on
             * equal positions. Returns how many, or {@link #NO_LINE} or {@link #TOO_FEW}.
             */
            private int collect(int i, int j) {
                double dx = x[j] - x[i];
                double dy = y[j] - y[i];
                double d = Math.hypot(dx, dy);
                if (d < MIN_PAIR_SEPARATION_PX) return NO_LINE;
                double ux = dx / d;
                double uy = dy / d;
                double ax = x[i];
                double ay = y[i];
                int count = Math.abs(ux) >= Math.abs(uy)
                        ? collectByColumns(ax, ay, ux, uy)
                        : collectByRows(ax, ay, ux, uy);
                if (count < needOnLine) return TOO_FEW;
                if (along.length < count) {
                    along = new double[onLine.length];
                    order = new int[onLine.length];
                    coords = new double[onLine.length];
                    sortedSpacings = new double[onLine.length];
                }
                if (count <= 32) {
                    for (int q = 1; q < count; q++) {
                        int item = onLine[q];
                        int p = q - 1;
                        while (p >= 0 && onLine[p] > item) {
                            onLine[p + 1] = onLine[p];
                            p--;
                        }
                        onLine[p + 1] = item;
                    }
                } else {
                    Arrays.sort(onLine, 0, count);
                }
                for (int q = 0; q < count; q++) {
                    int k = onLine[q];
                    double rx = x[k] - ax;
                    double ry = y[k] - ay;
                    along[q] = rx * ux + ry * uy;
                }
                sortAlong(count);
                for (int q = 0; q < count; q++) coords[q] = along[order[q]];
                return count;
            }

            /**
             * For a line closer to horizontal: in each column of cells, the rows the band can reach there, widened by
             * {@link #CELL_MARGIN_PX}. Returns how many unused points pass the distance test, in {@link #onLine}.
             */
            private int collectByColumns(double ax, double ay, double ux, double uy) {
                double slope = uy / ux;
                double half = LINE_HALF_WIDTH_PX / Math.abs(ux) + CELL_MARGIN_PX;
                int count = 0;
                for (int column = 0; column < grid.cols; column++) {
                    double left = grid.minX + column * grid.cell;
                    double atLeft = ay + (left - ax) * slope;
                    double atRight = ay + (left + grid.cell - ax) * slope;
                    int from = grid.row(Math.min(atLeft, atRight) - half);
                    int to = grid.row(Math.max(atLeft, atRight) + half);
                    for (int row = from; row <= to; row++) {
                        count = collectCell(row * grid.cols + column, ax, ay, ux, uy, count);
                    }
                }
                return count;
            }

            /** {@link #collectByColumns} for a line closer to vertical, by rows of cells. */
            private int collectByRows(double ax, double ay, double ux, double uy) {
                double slope = ux / uy;
                double half = LINE_HALF_WIDTH_PX / Math.abs(uy) + CELL_MARGIN_PX;
                int count = 0;
                for (int row = 0; row < grid.rows; row++) {
                    double top = grid.minY + row * grid.cell;
                    double atTop = ax + (top - ay) * slope;
                    double atBottom = ax + (top + grid.cell - ay) * slope;
                    int from = grid.column(Math.min(atTop, atBottom) - half);
                    int to = grid.column(Math.max(atTop, atBottom) + half);
                    int rowStart = row * grid.cols;
                    for (int column = from; column <= to; column++) {
                        count = collectCell(rowStart + column, ax, ay, ux, uy, count);
                    }
                }
                return count;
            }

            /** Adds the unused points of one cell that pass the distance test, the same test for every point. */
            private int collectCell(int cell, double ax, double ay, double ux, double uy, int count) {
                for (int m = grid.start[cell], end = grid.start[cell + 1]; m < end; m++) {
                    int k = grid.members[m];
                    if (used[k]) continue;
                    double rx = x[k] - ax;
                    double ry = y[k] - ay;
                    double perp = Math.abs(-rx * uy + ry * ux);
                    if (perp <= LINE_HALF_WIDTH_PX) {
                        if (count == onLine.length) onLine = Arrays.copyOf(onLine, Math.min(n, 2 * count));
                        onLine[count++] = k;
                    }
                }
                return count;
            }

            /** Stable sort of positions 0..count-1 by {@link #along}, in {@link Double#compare} order. */
            private void sortAlong(int count) {
                for (int q = 0; q < count; q++) order[q] = q;
                if (count <= 64) {
                    for (int q = 1; q < count; q++) {
                        int item = order[q];
                        double key = along[item];
                        int p = q - 1;
                        while (p >= 0 && Double.compare(along[order[p]], key) > 0) {
                            order[p + 1] = order[p];
                            p--;
                        }
                        order[p + 1] = item;
                    }
                    return;
                }
                Integer[] boxed = new Integer[count];
                for (int q = 0; q < count; q++) boxed[q] = q;
                Arrays.sort(boxed, (p, q) -> Double.compare(along[p], along[q]));
                for (int q = 0; q < count; q++) order[q] = boxed[q];
            }

            /**
             * The longest regular run among {@code count} sorted positions in {@link #coords}, and the first start
             * that reaches it: {length, start}, with length 0 when no run has the minimum length.
             */
            private int[] longestRun(int count) {
                int bestLength = 0;
                int bestStart = -1;
                for (int start = 0; start < count - 1; start++) {
                    int spacings = 0;
                    int end = start + 1;
                    while (end < count) {
                        double gap = coords[end] - coords[end - 1];
                        if (gap < MIN_DOT_GAP_PX) {
                            end++;
                            continue;
                        }
                        insertSorted(gap, spacings);
                        spacings++;
                        double median = sortedSpacings[spacings / 2];
                        // The spacings deviate most from the median at the smallest and the largest.
                        double limit = tolerance * median;
                        if (Math.abs(sortedSpacings[0] - median) > limit
                                || Math.abs(sortedSpacings[spacings - 1] - median) > limit) {
                            break;
                        }
                        end++;
                    }
                    int length = end - start;
                    if (length >= minDots && length > bestLength) {
                        bestLength = length;
                        bestStart = start;
                    }
                }
                return new int[]{bestLength, bestStart};
            }

            /** Inserts a spacing into the first {@code size} sorted entries of {@link #sortedSpacings}. */
            private void insertSorted(double gap, int size) {
                int p = size - 1;
                while (p >= 0 && Double.compare(sortedSpacings[p], gap) > 0) {
                    sortedSpacings[p + 1] = sortedSpacings[p];
                    p--;
                }
                sortedSpacings[p + 1] = gap;
            }
        }
    }
}
