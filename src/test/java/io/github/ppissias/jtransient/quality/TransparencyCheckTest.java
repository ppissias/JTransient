package io.github.ppissias.jtransient.quality;

import io.github.ppissias.jtransient.model.DetectedObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The transparency check measures each kept frame's loss of starlight against the clearest frames and flags the cloudy ones. */
public class TransparencyCheckTest {

    /** 100 stars at fixed places with fluxes from 1000 to 100000, scaled by {@code transparency}, jittered by 0.3 px. */
    private static List<DetectedObject> frame(double transparency, int stars, Random random) {
        Random field = new Random(5);
        List<DetectedObject> objects = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            double x = 50 + field.nextDouble() * 900, y = 50 + field.nextDouble() * 900;
            double flux = 1000 * Math.pow(100, field.nextDouble());
            if (i >= stars) continue;
            objects.add(new DetectedObject(x + 0.3 * random.nextGaussian(), y + 0.3 * random.nextGaussian(),
                    flux * transparency * (1 + 0.02 * random.nextGaussian()), 20));
        }
        return objects;
    }

    @Test
    public void aCloudyFrameIsFlaggedAndARejectedFrameIsLeftOut() {
        Random random = new Random(1);
        List<List<DetectedObject>> frames = new ArrayList<>();
        double[] transparency = {1, 1, 0.95, 1, 0.3, 1, 0.5};
        for (double t : transparency) frames.add(frame(t, 100, random));
        frames.add(frame(1, 5, random));       // deep cloud: almost no star found
        frames.add(frame(0.1, 100, random));   // already rejected
        boolean[] rejected = new boolean[frames.size()];
        rejected[8] = true;

        TransparencyCheck.Result result = TransparencyCheck.evaluate(frames, rejected);

        assertTrue(result.reason, result.available);
        assertEquals("the 100 stars less the 10 brightest", 90, result.referenceStars);
        assertEquals(0, result.lossMagnitudes[0], 0.05);
        assertEquals(-2.5 * Math.log10(0.3), result.lossMagnitudes[4], 0.05);
        assertEquals(-2.5 * Math.log10(0.5), result.lossMagnitudes[6], 0.05);
        assertTrue(result.lossMagnitudes[4] > TransparencyCheck.LOSS_LIMIT_MAGNITUDES);
        assertFalse(result.lossMagnitudes[6] > TransparencyCheck.LOSS_LIMIT_MAGNITUDES);
        assertEquals(Double.POSITIVE_INFINITY, result.lossMagnitudes[7], 0);
        assertTrue(Double.isNaN(result.lossMagnitudes[8]));
        assertEquals(7, result.framesMeasured);
    }

    @Test
    public void tooFewFramesOrStarsAreNotMeasured() {
        Random random = new Random(2);
        List<List<DetectedObject>> two = List.of(frame(1, 100, random), frame(1, 100, random));
        TransparencyCheck.Result result = TransparencyCheck.evaluate(two, new boolean[2]);
        assertFalse(result.available);
        assertEquals("fewer than three kept frames", result.reason);

        List<List<DetectedObject>> sparse = List.of(frame(1, 25, random), frame(1, 25, random), frame(1, 25, random));
        result = TransparencyCheck.evaluate(sparse, new boolean[3]);
        assertFalse(result.available);
        assertEquals("too few stars", result.reason);
    }
}
