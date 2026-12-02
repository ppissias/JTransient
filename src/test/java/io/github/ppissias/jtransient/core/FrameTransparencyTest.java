package io.github.ppissias.jtransient.core;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** A frame's transparency is the share of the reference's starlight it shows, whatever its sky level. */
public class FrameTransparencyTest {
    private static final int SIZE = 600;

    /** Sky {@code sky} with noise 10 and 60 stars (FWHM 3 px, peaks 2000 to 20000) scaled by {@code transparency}. */
    private static short[][] image(double sky, double transparency, int stars, long seed) {
        Random field = new Random(7);
        Random noise = new Random(seed);
        float[][] v = new float[SIZE][SIZE];
        for (float[] row : v) for (int x = 0; x < SIZE; x++) row[x] = (float) (sky + 10 * noise.nextGaussian());
        double sigma = 3 / 2.3548;
        for (int i = 0; i < stars; i++) {
            double cx = 40 + field.nextDouble() * (SIZE - 80), cy = 40 + field.nextDouble() * (SIZE - 80);
            double peak = transparency * 2000 * Math.pow(10, field.nextDouble());
            for (int y = (int) cy - 8; y <= cy + 8; y++) for (int x = (int) cx - 8; x <= cx + 8; x++) {
                v[y][x] += (float) (peak * Math.exp(-((x - cx) * (x - cx) + (y - cy) * (y - cy)) / (2 * sigma * sigma)));
            }
        }
        short[][] out = new short[SIZE][SIZE];
        for (int y = 0; y < SIZE; y++) for (int x = 0; x < SIZE; x++) out[y][x] = (short) (Math.round(v[y][x]) - 32768);
        return out;
    }

    @Test
    public void aFrameThroughCloudShowsItsShareOfTheStarlight() {
        FrameTransparency.Reference reference = FrameTransparency.reference(image(1000, 1, 60, 1), null, 3);
        assertNotNull(reference);
        assertTrue("stars " + reference.stars(), reference.stars() >= 30);
        assertEquals(1.0, reference.of(image(1000, 1, 60, 2)), 0.02);
        assertEquals(0.4, reference.of(image(1300, 0.4, 60, 3)), 0.02);
    }

    @Test
    public void aReferenceWithoutStarsGivesNoMeasurement() {
        assertNull(FrameTransparency.reference(image(1000, 1, 5, 1), null, 3));
    }
}
