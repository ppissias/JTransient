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

import org.junit.Test;

import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Unit tests for the chance test of lines of dots and of dots joining tracks. */
public class ChanceAlignmentTest {
    private static final int SIZE = 1000;

    /** The expectation follows N rho pi (k-1)^2 s^2 (8 w t rho s)^(k-2) / 2. */
    @Test
    public void expectedLinesFollowTheFormula() {
        ChanceAlignment field = new ChanceAlignment(new double[200], new double[200], SIZE, SIZE);
        double rho = 200.0 / (SIZE * SIZE);
        double expected = 200 * rho * Math.PI * 9 * 50 * 50 * Math.pow(8 * 4 * 0.35 * rho * 50, 2) / 2;
        assertEquals(expected, field.expectedLines(4, 50, 4, 0.35, rho), expected * 1e-12);
    }

    /** The density is the frame's mean where dots are sparse and the local count, without the match's own, where crowded. */
    @Test
    public void densityIsLocalWhereCrowdedAndLeavesOutTheMatch() {
        double[] x = new double[110];
        double[] y = new double[110];
        for (int i = 0; i < 100; i++) {
            x[i] = 10 + (i % 10) * 10;   // 100 dots crowded in the square 10..100
            y[i] = 10 + (i / 10) * 10;
        }
        for (int i = 100; i < 110; i++) {
            x[i] = 500 + (i - 100) * 40; // 10 dots far away
            y[i] = 800;
        }
        ChanceAlignment field = new ChanceAlignment(x, y, SIZE, SIZE);
        double mean = 110.0 / (SIZE * SIZE);
        assertEquals("far from the crowd the mean applies", mean, field.densityAround(500, 300, 150, 0), 0.0);
        // The square 0..200 x 0..200 holds the 100 crowded dots; leaving out 4 of them gives 96.
        assertEquals(96.0 / (200 * 200), field.densityAround(50, 50, 150, 4), 1e-15);
    }

    /** Random dots make no kept lines, and a regular line among them is kept. */
    @Test
    public void randomDotsMakeNoKeptLinesButARealLineIsKept() {
        Random random = new Random(7);
        int keptChance = 0;
        int foundChance = 0;
        for (int frame = 0; frame < 20; frame++) {
            double[] x = new double[300];
            double[] y = new double[300];
            for (int i = 0; i < 300; i++) {
                x[i] = random.nextDouble() * SIZE;
                y[i] = random.nextDouble() * SIZE;
            }
            ChanceAlignment field = new ChanceAlignment(x, y, SIZE, SIZE);
            for (DottedTrailSearch.Trail trail : DottedTrailSearch.find(x, y, 3, 0.35)) {
                foundChance++;
                if (field.keepsTrail(x, y, trail, 0.35)) keptChance++;
            }
        }
        assertTrue("the search finds chance lines among random dots: " + foundChance, foundChance > 100);
        assertTrue("the test keeps almost none of them: " + keptChance, keptChance <= 1);

        // Ten dots 25 px apart among 300 random ones.
        double[] x = new double[310];
        double[] y = new double[310];
        for (int i = 0; i < 300; i++) {
            x[i] = random.nextDouble() * SIZE;
            y[i] = random.nextDouble() * SIZE;
        }
        for (int i = 0; i < 10; i++) {
            x[300 + i] = 400 + i * 25 * 0.8;
            y[300 + i] = 600 + i * 25 * 0.6;
        }
        ChanceAlignment field = new ChanceAlignment(x, y, SIZE, SIZE);
        List<DottedTrailSearch.Trail> trails = DottedTrailSearch.find(x, y, 3, 0.35);
        boolean realKept = false;
        for (DottedTrailSearch.Trail trail : trails) {
            int ownDots = 0;
            for (int p : trail.points) if (p >= 300) ownDots++;
            // A random dot between two of the line's dots cuts the run there, so the search may take most of it.
            if (ownDots >= 8) realKept = field.keepsTrail(x, y, trail, 0.35);
        }
        assertTrue("the regular ten-dot line is kept, at least eight of its dots", realKept);
    }

    /** A dot in a large window among many dots is chance; in a small window among few it is not. */
    @Test
    public void dotsInLargeWindowsAreChance() {
        double[] x = new double[500];
        double[] y = new double[500];
        Random random = new Random(3);
        for (int i = 0; i < 500; i++) {
            x[i] = random.nextDouble() * SIZE;
            y[i] = random.nextDouble() * SIZE;
        }
        ChanceAlignment crowded = new ChanceAlignment(x, y, SIZE, SIZE);
        assertFalse(crowded.keepsDot(x[0], y[0], 2 * 700 * 24, 730));
        ChanceAlignment sparse = new ChanceAlignment(new double[]{500}, new double[]{500}, SIZE, SIZE);
        assertTrue(sparse.keepsDot(500, 500, 2 * 80 * 24, 110));
    }
}
