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
        int count = 11;
        double vx = 10.8, vy = 2.1;
        var input = trailInput();
        var config = trailConfig();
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

    /**
     * A viewer that wants pictures gets the frames as their residuals are prepared and the tile being searched with a
     * trial motion; the candidates are the same as without one.
     */
    @Test
    public void picturesOfTheWorkLeaveTheCandidatesUnchanged() throws Exception {
        var plain = FaintMoverSearch.search(FaintMoverSearch.plan(trailInput(), trailConfig()));
        var pictures = new java.util.concurrent.CopyOnWriteArrayList<io.github.ppissias.jtransient.engine.LiveSnapshot>();
        var input = trailInput();
        input.observer = new io.github.ppissias.jtransient.engine.PipelineStageObserver() {
            @Override public void stageFinished(io.github.ppissias.jtransient.engine.PipelineStage ignored) { }
            @Override public boolean wantsUpdate() { return true; }
            @Override public void liveUpdate(io.github.ppissias.jtransient.engine.LiveSnapshot snapshot) { pictures.add(snapshot); }
        };
        var shown = FaintMoverSearch.search(FaintMoverSearch.plan(input, trailConfig()));
        var gson = new com.google.gson.GsonBuilder().serializeSpecialFloatingPointValues().create();
        assertEquals(gson.toJson(plain.candidates), gson.toJson(shown.candidates));
        assertTrue(pictures.stream().anyMatch(p -> p.phase().equals("Trailed faint-mover preparation")
                && p.caption().contains("preparing the frames' residuals")));
        var tiles = pictures.stream().filter(p -> p.phase().equals("Faint-mover search")).toList();
        assertFalse("tile pictures: " + pictures, tiles.isEmpty());
        for (var tile : tiles) {
            assertTrue(tile.caption(), tile.caption().startsWith("Trailed faint-mover search · "));
            assertEquals(4, tile.x().length);
            assertEquals(4, tile.y().length);
        }
    }

    /** Eleven 136-pixel frames with a mover trailing three star widths per exposure, from (67, 65) at the middle frame. */
    private static FaintMoverSearch.Input trailInput() {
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
        return input;
    }

    private static DetectionConfig trailConfig() {
        var config = new DetectionConfig();
        config.enableTrailedFaintMoverSearch = true;
        config.faintMoverAutoMaxSpeed = false;
        config.faintMoverMaxSpeedPixelsPerMinute = 14;
        config.faintMoverMinScore = 8;
        config.faintMoverMaxSeconds = 90;
        config.starFwhmPixels = 3.6;
        return config;
    }

    /**
     * Garbage left by earlier stages does not make the search look too large for the GPU: it is collected before the
     * search is refused, in the trail search and in the point search. With heap to spare nothing is collected, and a
     * heap that is really full still refuses the search.
     */
    @Test
    public void garbageDoesNotRefuseTheGpu() {
        long full = Runtime.getRuntime().maxMemory();
        for (boolean trail : new boolean[]{true, false}) {
            DetectionConfig config = trailConfig();
            config.enableTrailedFaintMoverSearch = trail;
            if (!trail) config.faintMoverMaxSpeedPixelsPerMinute = 1;
            String search = trail ? "trail search" : "point search";
            long[] used = {full};
            int[] collections = {0};
            CoarseWorkloadEstimate estimate = FaintMoverSearch.estimateWorkload(trailInput(), config, () -> used[0], () -> {
                collections[0]++;
                used[0] = 0;
            });
            assertTrue(search + ": the garbage hides enough heap", estimate.eligible());
            assertEquals(search, 1, collections[0]);

            assertTrue(search, FaintMoverSearch.estimateWorkload(trailInput(), config, () -> 0L,
                    () -> fail(search + ": nothing to collect")).eligible());
            assertFalse(search + ": the heap is full of live data",
                    FaintMoverSearch.estimateWorkload(trailInput(), config, () -> full, () -> { }).eligible());
        }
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
