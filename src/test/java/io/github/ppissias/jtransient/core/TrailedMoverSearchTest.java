package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.ImageFrame;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;

import static org.junit.Assert.*;

/** Exercises the experimental branch through the normal faint-mover plan and search. */
public class TrailedMoverSearchTest {
    /** A three-width mover is recovered with time-resolved evidence in both halves. */
    @Test
    public void recoversTrailWithBothHalves() throws Exception {
        int side = 136, count = 11;
        double vx = 10.8, vy = 2.1;
        var input = new FaintMoverSearch.Input();
        var frames = new ArrayList<ImageFrame>();
        var random = new Random(70018);
        for (int k = 0; k < count; k++) {
            short[][] pixels = new short[side][side];
            for (int y = 0; y < side; y++) {
                for (int x = 0; x < side; x++) {
                    double t0 = (k - count / 2) * .95;
                    double value = 1400 + 7 * random.nextGaussian();
                    for (int s = 0; s < 21; s++) {
                        double t = t0 + (s - 10) / 21.0;
                        double dx = x - 67 - vx * t, dy = y - 65 - vy * t;
                        value += 62 * Math.exp(-(dx * dx + dy * dy) / 4.5) / 21;
                    }
                    pixels[y][x] = PixelEncoding.fromShiftedPositiveInt((int) Math.round(value));
                }
            }
            frames.add(new ImageFrame(k, "trail-" + k, pixels, 3_000_000 + k * 57_000, 60_000));
        }
        input.frames = frames;
        input.masterStack = new short[side][side];
        for (short[] row : input.masterStack) Arrays.fill(row, PixelEncoding.fromShiftedPositiveInt(1400));
        var config = new DetectionConfig();
        config.enableTrailedFaintMoverSearch = true;
        config.faintMoverAutoMaxSpeed = false;
        config.faintMoverMaxSpeedPixelsPerMinute = 14;
        config.faintMoverMinScore = 8;
        config.faintMoverMaxSeconds = 90;
        config.starFwhmPixels = 3.6;
        var plan = FaintMoverSearch.plan(input, config);
        assertNull(plan.skippedReason, plan.skippedReason);
        assertEquals(2, plan.coarseBin);
        var result = FaintMoverSearch.search(plan);
        assertTrue(result.telemetry.trailScoring);
        assertFalse(result.telemetry.truncated);
        var match = result.candidates.stream().filter(c -> Math.hypot(c.x - 67, c.y - 65) < 4
                && Math.hypot(c.vx - vx, c.vy - vy) < 1
                && c.firstHalfScore > 3 && c.secondHalfScore > 3).findFirst().orElse(null);
        assertNotNull("Expected trailed mover candidate", match);
        assertTrue(match.trailed);
        assertNotNull(match.diagnostics);
        assertNull(match.diagnostics.unavailableReason);
        assertEquals(count, match.diagnostics.frames.size());
        assertNotNull(match.diagnostics.firstHalf);
        assertNotNull(match.diagnostics.secondHalf);
        assertTrue(result.telemetry.diagnosticsAvailable >= 1);
    }

    /** The anisotropic polar grid uses fewer motions than an isotropic grid and respects motion caps. */
    @Test
    public void anisotropicTrailGridReducesMotionsAndRespectsLimit() {
        double fwhm = 4.64, exposure = 2.0, coarseStep = 0.03474;
        double min = 2.0 * fwhm / exposure;
        double max = 6.0 * fwhm / exposure;
        double[][] aniso = FaintMoverSearch.trailMotionGrid(min, max, coarseStep, exposure, fwhm, 400_000, false);
        assertNotNull(aniso);
        assertTrue("Expected well under 250k motions for the full 2-6 FWHM range of a deep test session, got " + aniso.length,
                aniso.length > 100_000 && aniso.length < 250_000);
        assertNull(FaintMoverSearch.trailMotionGrid(min, max, coarseStep, exposure, fwhm, 50_000, false));
        double[][] truncated = FaintMoverSearch.trailMotionGrid(min, max, coarseStep, exposure, fwhm, 50_000, true);
        assertNotNull(truncated);
        assertTrue(truncated.length > 0 && truncated.length <= 50_000);
        assertEquals(1.0, TrailedMoverSearch.nativeToCoarseNoiseRatio(fwhm, 1), 1e-12);
        assertEquals(1.0322, TrailedMoverSearch.nativeToCoarseNoiseRatio(fwhm, 2), 0.002);
    }
}
