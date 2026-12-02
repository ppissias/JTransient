package io.github.ppissias.jtransient.engine;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.core.FaintMoverCandidate;
import io.github.ppissias.jtransient.core.PixelEncoding;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The faint-mover mode: both searches run in one pipeline run with the results each gives alone, off runs none, and
 * the older switches still choose the mode while the mode is unset.
 */
public class FaintMoverModeTest {

    /** Twelve frames a minute apart (30 s exposures) with two stars and a faint, slow mover. */
    private static List<ImageFrame> frames() {
        Random random = new Random(11);
        List<ImageFrame> frames = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            short[][] pixels = new short[128][128];
            for (int row = 0; row < 128; row++) {
                for (int column = 0; column < 128; column++) {
                    double value = 1000 + 8 * random.nextGaussian();
                    value += 900 * Math.exp(-(Math.pow(column - 30, 2) + Math.pow(row - 40, 2)) / 4.0);
                    value += 600 * Math.exp(-(Math.pow(column - 90, 2) + Math.pow(row - 80, 2)) / 4.0);
                    value += 20 * Math.exp(-(Math.pow(column - 40 - 2 * index, 2) + Math.pow(row - 90 - index, 2)) / 3.0);
                    pixels[row][column] = PixelEncoding.fromShiftedPositiveInt((int) Math.round(value));
                }
            }
            frames.add(new ImageFrame(index, "frame-" + index, pixels, 1_700_000_000_000L + index * 60_000L, 30_000));
        }
        return frames;
    }

    private static PipelineResult run(DetectionConfig config) throws Exception {
        try (JTransientEngine engine = new JTransientEngine()) {
            return engine.runPipeline(frames(), config, null);
        }
    }

    private static DetectionConfig mode(int mode) {
        DetectionConfig config = new DetectionConfig();
        config.faintMoverMode = mode;
        config.faintMoverMaxSeconds = 60;
        return config;
    }

    private static List<String> summary(List<FaintMoverCandidate> candidates) {
        return candidates.stream().map(c -> String.format(java.util.Locale.US, "%.3f,%.3f,%.4f", c.x, c.y, c.score)).toList();
    }

    @Test
    public void bothRunsEachSearchAsItRunsAlone() throws Exception {
        PipelineResult point = run(mode(DetectionConfig.FAINT_MOVERS_POINT));
        PipelineResult trail = run(mode(DetectionConfig.FAINT_MOVERS_TRAIL));
        PipelineResult both = run(mode(DetectionConfig.FAINT_MOVERS_BOTH));

        assertNotNull(point.telemetry.faintMoverSearchTelemetry);
        assertNull(point.telemetry.trailedFaintMoverSearchTelemetry);
        assertTrue(point.trailedFaintMoverCandidates.isEmpty());
        assertNull(trail.telemetry.faintMoverSearchTelemetry);
        assertNotNull(trail.telemetry.trailedFaintMoverSearchTelemetry);
        assertTrue(trail.faintMoverCandidates.isEmpty());

        assertNotNull(both.telemetry.faintMoverSearchTelemetry);
        assertNotNull(both.telemetry.trailedFaintMoverSearchTelemetry);
        assertFalse(both.telemetry.faintMoverSearchTelemetry.trailScoring);
        assertTrue(both.telemetry.trailedFaintMoverSearchTelemetry.trailScoring);
        // Both searches ran on this data rather than skipping themselves.
        assertNull(both.telemetry.faintMoverSearchTelemetry.skippedReason, both.telemetry.faintMoverSearchTelemetry.skippedReason);
        assertNull(both.telemetry.trailedFaintMoverSearchTelemetry.skippedReason, both.telemetry.trailedFaintMoverSearchTelemetry.skippedReason);
        assertFalse("the point search finds the slow mover", both.faintMoverCandidates.isEmpty());
        assertEquals(summary(point.faintMoverCandidates), summary(both.faintMoverCandidates));
        assertEquals(summary(trail.trailedFaintMoverCandidates), summary(both.trailedFaintMoverCandidates));
        // The ordinary findings do not depend on the faint-mover searches.
        assertEquals(point.tracks.size(), both.tracks.size());
    }

    @Test
    public void offRunsNoSearch() throws Exception {
        PipelineResult off = run(mode(DetectionConfig.FAINT_MOVERS_OFF));
        assertNull(off.telemetry.faintMoverSearchTelemetry);
        assertNull(off.telemetry.trailedFaintMoverSearchTelemetry);
        assertTrue(off.faintMoverCandidates.isEmpty());
        assertTrue(off.trailedFaintMoverCandidates.isEmpty());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void theOlderSwitchesChooseTheModeWhileItIsUnset() {
        DetectionConfig config = new DetectionConfig();
        assertEquals(-1, config.faintMoverMode);
        assertEquals(DetectionConfig.FAINT_MOVERS_POINT, config.effectiveFaintMoverMode());
        config.enableTrailedFaintMoverSearch = true;
        assertEquals(DetectionConfig.FAINT_MOVERS_TRAIL, config.effectiveFaintMoverMode());
        config.enableFaintMoverSearch = false;
        assertEquals(DetectionConfig.FAINT_MOVERS_OFF, config.effectiveFaintMoverMode());
        config.faintMoverMode = DetectionConfig.FAINT_MOVERS_BOTH;
        assertEquals(DetectionConfig.FAINT_MOVERS_BOTH, config.effectiveFaintMoverMode());
        assertTrue(config.runsPointFaintMoverSearch());
        assertTrue(config.runsTrailedFaintMoverSearch());
    }
}
