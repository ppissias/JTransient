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
 * Finds the dotted trails among one frame's point-like candidates.
 *
 * <p>A trail is a run of points within {@value #LINE_HALF_WIDTH_PX} px of the line through two unused points, taken in
 * order along that line, whose spacings stay within a fractional tolerance of their median; gaps under
 * {@value #MIN_DOT_GAP_PX} px are kept in the run without being checked. The search is greedy: each round takes the
 * longest run of all lines (on a tie, the first line in point order, and the first run along it), marks its points
 * used, and repeats until no run of the minimum length is left.</p>
 *
 * <p>A line's longest run depends only on the unused points within its band, so each pair of points is measured once
 * and again only after a chosen trail took a point from its band. That gives the same trails, in the same order, as
 * measuring every pair in every round, at the cost of one count per pair. The first measurement still looks at every
 * point for every pair; a frame flooded with candidates costs the cube of their number once instead of once per
 * trail found.</p>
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

    /** The working state of one search: point usage, each pair's longest run and scratch arrays. */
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
        // Scratch for measuring one line.
        private final int[] onLine;
        private final double[] along;
        private final int[] order;
        private final double[] coords;
        private final double[] sortedSpacings;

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
            this.onLine = new int[n];
            this.along = new double[n];
            this.order = new int[n];
            this.coords = new double[n];
            this.sortedSpacings = new double[n];
        }

        List<Trail> run() {
            List<Trail> trails = new ArrayList<>();
            if (n < needOnLine) return trails;
            for (int i = 0; i < n; i++) {
                CancellationScope.check();
                for (int j = i + 1; j < n; j++) longest[pairIndex(i, j)] = measure(i, j);
            }
            while (true) {
                CancellationScope.check();
                int bestI = -1, bestJ = -1, bestCount = 0;
                for (int i = 0; i < n; i++) {
                    if (used[i]) continue;
                    int base = pairIndex(i, i + 1);
                    for (int j = i + 1; j < n; j++) {
                        if (used[j]) continue;
                        int count = longest[base + (j - i - 1)];
                        if (count > bestCount) {
                            bestCount = count;
                            bestI = i;
                            bestJ = j;
                        }
                    }
                }
                if (bestI < 0) break;
                Trail trail = trailOf(bestI, bestJ, bestCount);
                trails.add(trail);
                for (int p : trail.points) used[p] = true;
                remeasureLinesThrough(trail.points);
            }
            return trails;
        }

        /** Measures again every live pair whose band holds one of the points just taken. */
        private void remeasureLinesThrough(int[] taken) {
            for (int i = 0; i < n; i++) {
                if (used[i]) continue;
                CancellationScope.checkEvery64(i);
                for (int j = i + 1; j < n; j++) {
                    if (used[j]) continue;
                    int index = pairIndex(i, j);
                    if (longest[index] < 0) continue;
                    double dx = x[j] - x[i];
                    double dy = y[j] - y[i];
                    double d = Math.hypot(dx, dy);
                    double ux = dx / d;
                    double uy = dy / d;
                    for (int k : taken) {
                        double rx = x[k] - x[i];
                        double ry = y[k] - y[i];
                        if (Math.abs(-rx * uy + ry * ux) <= LINE_HALF_WIDTH_PX) {
                            longest[index] = measure(i, j);
                            break;
                        }
                    }
                }
            }
        }

        /** Index of pair i < j in {@link #longest}. */
        private int pairIndex(int i, int j) {
            return (int) ((long) i * n - (long) i * (i + 1) / 2 + (j - i - 1));
        }

        /**
         * The longest run on the line through unused points i and j, or {@link #NO_LINE} or {@link #TOO_FEW};
         * 0 when the band holds enough points but no run of the minimum length.
         */
        private int measure(int i, int j) {
            int count = collect(i, j);
            if (count < 0) return count;
            return longestRun(count)[0];
        }

        /** The run the search takes on the line through i and j, with its spacing. */
        private Trail trailOf(int i, int j, int expected) {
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
            int count = 0;
            for (int k = 0; k < n; k++) {
                if (used[k]) continue;
                double rx = x[k] - ax;
                double ry = y[k] - ay;
                double perp = Math.abs(-rx * uy + ry * ux);
                if (perp <= LINE_HALF_WIDTH_PX) {
                    onLine[count] = k;
                    along[count] = rx * ux + ry * uy;
                    count++;
                }
            }
            if (count < needOnLine) return TOO_FEW;
            sortAlong(count);
            for (int q = 0; q < count; q++) coords[q] = along[order[q]];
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
