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

import io.github.ppissias.jtransient.execution.WorkerPool;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Pins the dotted-trail search to the search it replaced, which measured every line in every round: the same trails,
 * points and spacings in the same order, on planted trails, clusters, crowded frames and exact ties; and the search
 * spread over a worker pool to the search on one thread.
 */
public class DottedTrailSearchTest {

    /** Random frames with planted trails, near-duplicate points and noise give the same trails as the old search. */
    @Test
    public void matchesTheSearchItReplaced() {
        Random random = new Random(20261220L);
        for (int trial = 0; trial < 3000; trial++) {
            int noise = random.nextInt(trial < 2500 ? 40 : 160);
            List<double[]> points = new ArrayList<>();
            double size = random.nextBoolean() ? 300 : 2600;
            for (int i = 0; i < noise; i++) points.add(new double[]{random.nextDouble() * size, random.nextDouble() * size});
            int trails = random.nextInt(4);
            for (int t = 0; t < trails; t++) {
                double x0 = random.nextDouble() * size, y0 = random.nextDouble() * size;
                double angle = random.nextDouble() * Math.PI * 2;
                double spacing = 2 + random.nextDouble() * 40;
                int dots = 2 + random.nextInt(9);
                for (int d = 0; d < dots; d++) {
                    double jitter = random.nextDouble() < 0.3 ? random.nextGaussian() * spacing * 0.2 : 0;
                    double along = d * spacing + jitter;
                    double across = random.nextGaussian() * 1.5;
                    points.add(new double[]{x0 + along * Math.cos(angle) - across * Math.sin(angle),
                            y0 + along * Math.sin(angle) + across * Math.cos(angle)});
                }
            }
            if (random.nextInt(5) == 0 && !points.isEmpty()) {
                double[] p = points.get(random.nextInt(points.size()));
                points.add(new double[]{p[0] + random.nextDouble(), p[1] + random.nextDouble()});
            }
            Collections.shuffle(points, random);
            int minDots = 2 + random.nextInt(3);
            double tolerance = random.nextBoolean() ? 0.35 : random.nextDouble();
            compare(points, minDots, tolerance, "trial " + trial);
        }
    }

    /** Points on an exact grid tie on positions and line lengths; the first line and run must still win. */
    @Test
    public void keepsTheOrderOnExactTies() {
        Random random = new Random(7L);
        for (int trial = 0; trial < 300; trial++) {
            List<double[]> points = new ArrayList<>();
            int count = 3 + random.nextInt(30);
            for (int i = 0; i < count; i++) {
                points.add(new double[]{10.0 * random.nextInt(8), 10.0 * random.nextInt(8)});
            }
            compare(points, 3, 0.35, "grid " + trial);
        }
    }

    /** A point with a non-finite position is never on a line, as in the old search. */
    @Test
    public void nonFinitePointsAreNeverOnALine() {
        Random random = new Random(11L);
        for (int trial = 0; trial < 50; trial++) {
            List<double[]> points = new ArrayList<>();
            for (int i = 0; i < 30; i++) points.add(new double[]{random.nextDouble() * 200, random.nextDouble() * 200});
            for (int d = 0; d < 6; d++) points.add(new double[]{50 + 12.0 * d, 80 + 5.0 * d});
            points.add(new double[]{Double.NaN, 40});
            points.add(new double[]{60, Double.POSITIVE_INFINITY});
            Collections.shuffle(points, random);
            compare(points, 3, 0.35, "non-finite " + trial);
        }
    }

    /**
     * Frames crowded with candidates, measured in parallel tasks on a worker pool, give the same trails as measured
     * on the calling thread alone.
     */
    @Test
    public void workerPoolGivesTheSameTrails() {
        Random random = new Random(20261221L);
        try (WorkerPool pool = new WorkerPool(4)) {
            for (int trial = 0; trial < 6; trial++) {
                int count = 300 + random.nextInt(400);
                double[] x = new double[count];
                double[] y = new double[count];
                for (int i = 0; i < count; i++) {
                    x[i] = random.nextDouble() * 2600;
                    y[i] = random.nextDouble() * 1700;
                }
                int minDots = 3 + trial % 2;
                List<DottedTrailSearch.Trail> alone = DottedTrailSearch.find(x, y, minDots, 0.35);
                List<DottedTrailSearch.Trail> pooled;
                try (WorkerPool.Scope scope = pool.open()) {
                    assertEquals(4, pool.limitWork(1700, 2600));
                    pooled = DottedTrailSearch.find(x, y, minDots, 0.35);
                }
                assertTrue("crowded frame " + trial + " should hold chance trails", alone.size() > 10);
                assertSame("crowded frame " + trial, alone, pooled);
            }
        }
    }

    /** No points, too few points and coincident points give no trail. */
    @Test
    public void smallInputsGiveNoTrail() {
        assertEquals(0, DottedTrailSearch.find(new double[0], new double[0], 3, 0.35).size());
        assertEquals(0, DottedTrailSearch.find(new double[]{1, 2}, new double[]{1, 2}, 3, 0.35).size());
        assertEquals(0, DottedTrailSearch.find(new double[]{5, 5, 5}, new double[]{5, 5, 5}, 3, 0.35).size());
    }

    private static void compare(List<double[]> points, int minDots, double tolerance, String label) {
        double[] x = new double[points.size()];
        double[] y = new double[points.size()];
        for (int i = 0; i < points.size(); i++) {
            x[i] = points.get(i)[0];
            y[i] = points.get(i)[1];
        }
        assertSame(label, Legacy.find(x, y, minDots, tolerance), DottedTrailSearch.find(x, y, minDots, tolerance));
    }

    private static void assertSame(String label, List<DottedTrailSearch.Trail> expected,
                                   List<DottedTrailSearch.Trail> actual) {
        assertEquals(label + ": trail count", expected.size(), actual.size());
        for (int t = 0; t < expected.size(); t++) {
            assertArrayEquals(label + ": trail " + t, expected.get(t).points, actual.get(t).points);
            assertEquals(label + ": spacing " + t, Double.doubleToLongBits(expected.get(t).spacing),
                    Double.doubleToLongBits(actual.get(t).spacing));
        }
    }

    /** The search as it was before {@link DottedTrailSearch}: every line through two unused points, every round. */
    private static final class Legacy {
        static List<DottedTrailSearch.Trail> find(double[] x, double[] y, int minDots, double tolerance) {
            List<DottedTrailSearch.Trail> out = new ArrayList<>();
            int n = x.length;
            boolean[] usedPoint = new boolean[n];
            while (true) {
                List<Integer> bestChain = null;
                double bestSpacing = 0;
                for (int i = 0; i < n; i++) {
                    if (usedPoint[i]) continue;
                    for (int j = i + 1; j < n; j++) {
                        if (usedPoint[j]) continue;
                        double dx = x[j] - x[i];
                        double dy = y[j] - y[i];
                        double d = Math.hypot(dx, dy);
                        if (d < 2.0) continue;
                        double ux = dx / d;
                        double uy = dy / d;
                        List<int[]> onLine = new ArrayList<>();
                        List<Double> proj = new ArrayList<>();
                        for (int k = 0; k < n; k++) {
                            if (usedPoint[k]) continue;
                            double rx = x[k] - x[i];
                            double ry = y[k] - y[i];
                            double along = rx * ux + ry * uy;
                            double perp = Math.abs(-rx * uy + ry * ux);
                            if (perp <= 4.0) {
                                onLine.add(new int[]{k});
                                proj.add(along);
                            }
                        }
                        if (onLine.size() < Math.max(2, minDots)) continue;
                        Integer[] order = new Integer[proj.size()];
                        for (int q = 0; q < order.length; q++) order[q] = q;
                        Arrays.sort(order, (p, q) -> Double.compare(proj.get(p), proj.get(q)));
                        List<Integer> chain = new ArrayList<>();
                        List<Double> coords = new ArrayList<>();
                        for (int q = 0; q < order.length; q++) {
                            chain.add(onLine.get(order[q])[0]);
                            coords.add(proj.get(order[q]));
                        }
                        int start = 0;
                        while (start < chain.size() - 1) {
                            List<Double> spacings = new ArrayList<>();
                            int end = start + 1;
                            while (end < chain.size()) {
                                double gap = coords.get(end) - coords.get(end - 1);
                                if (gap < 2.0) {
                                    end++;
                                    continue;
                                }
                                spacings.add(gap);
                                List<Double> sortedSp = new ArrayList<>(spacings);
                                Collections.sort(sortedSp);
                                double medSp = sortedSp.get(sortedSp.size() / 2);
                                boolean ok = true;
                                for (double sp : spacings) {
                                    if (Math.abs(sp - medSp) > tolerance * medSp) {
                                        ok = false;
                                        break;
                                    }
                                }
                                if (!ok) break;
                                end++;
                            }
                            int count = end - start;
                            if (count >= minDots && (bestChain == null || count > bestChain.size())) {
                                double[] sps = new double[count - 1];
                                for (int q = 0; q + 1 < count; q++) sps[q] = coords.get(start + q + 1) - coords.get(start + q);
                                Arrays.sort(sps);
                                bestSpacing = sps[sps.length / 2];
                                bestChain = new ArrayList<>(chain.subList(start, end));
                            }
                            start++;
                        }
                    }
                }
                if (bestChain == null) break;
                int[] members = new int[bestChain.size()];
                for (int q = 0; q < members.length; q++) {
                    members[q] = bestChain.get(q);
                    usedPoint[members[q]] = true;
                }
                out.add(new DottedTrailSearch.Trail(members, bestSpacing));
            }
            return out;
        }
    }
}
