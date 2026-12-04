package io.github.ppissias.jtransient.engine;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.core.PixelEncoding;
import io.github.ppissias.jtransient.quality.SkyStructure;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * Frames the caller leaves out ({@link ImageFrame#excluded}) keep their numbers, are rejected with their own reason
 * and do not shape the session: quality control judges the other frames exactly as if the excluded frames were not
 * there. The uneven-sky flag picks out a frame with a glow of its own.
 */
public class FrameExclusionTest {
    private static final int SIZE = 384;
    private static final double NOISE = 8;

    /** An excluded frame is listed, rejected as excluded, and the others keep their numbers. */
    @Test public void excludedFrameIsRejectedAndKeepsItsNumber() {
        List<ImageFrame> frames = frames(8, -1);
        frames.set(2, excluded(frames.get(2)));
        try (var engine = new JTransientEngine(2)) {
            FrameQualityResult result = engine.evaluateFrameQuality(frames, new DetectionConfig(), null);
            assertEquals(8, result.frames().size());
            FrameQualityResult.Frame frame = result.frames().get(2);
            assertEquals(2, frame.sequenceIndex());
            assertTrue(frame.excluded());
            assertTrue(frame.rejected());
            assertEquals(ImageFrame.EXCLUDED_REASON, frame.reason());
            assertTrue("its measurements are still shown", frame.starCount() > 0);
            assertEquals(7, result.keptFrames());

            PipelineResult run = engine.runPipeline(new ArrayList<>(frames), new DetectionConfig(), null);
            assertEquals(List.of(2), run.telemetry.userExcludedFrames);
            assertEquals(7, run.telemetry.totalFramesKept);
            assertTrue(run.telemetry.rejectedFrames.stream()
                    .anyMatch(r -> r.frameIndex == 2 && ImageFrame.EXCLUDED_REASON.equals(r.reason)));
        }
    }

    /**
     * Quality control judges the other frames as if an excluded frame were absent: the same limits, the same
     * decisions and the same quality area, even when the excluded frame is shifted far from the others and has few
     * stars.
     */
    @Test public void excludedFrameDoesNotShapeTheSession() {
        List<ImageFrame> frames = frames(9, -1);
        // Frame 4: shifted away (a wide fill band) and clouded (stars at a tenth).
        frames.set(4, new ImageFrame(4, "frame4", createFrame(new Random(404), stars(), 90, 0.1, 0), 4_000L, 1_000L));
        DetectionConfig config = new DetectionConfig();
        try (var engine = new JTransientEngine(2)) {
            FrameQualityResult included = engine.evaluateFrameQuality(frames, config, null);
            List<ImageFrame> withExclusion = new ArrayList<>(frames);
            withExclusion.set(4, excluded(frames.get(4)));
            FrameQualityResult excluded = engine.evaluateFrameQuality(withExclusion, config, null);
            List<ImageFrame> without = new ArrayList<>(frames);
            without.remove(4);
            FrameQualityResult absent = engine.evaluateFrameQuality(without, config, null);

            assertTrue("the shifted frame shrinks the quality area when it takes part",
                    included.qualityAreaFraction() < absent.qualityAreaFraction() || included.frames().get(4).rejected());
            assertEquals(absent.thresholds(), excluded.thresholds());
            assertEquals(absent.qualityAreaFraction(), excluded.qualityAreaFraction(), 0);
            assertEquals(absent.retainedAreaFraction(), excluded.retainedAreaFraction(), 0);
            for (FrameQualityResult.Frame other : absent.frames()) {
                FrameQualityResult.Frame same = excluded.frames().stream()
                        .filter(f -> f.sequenceIndex() == other.sequenceIndex()).findFirst().orElseThrow();
                assertEquals(other.rejected(), same.rejected());
                assertEquals(other.reason(), same.reason());
                assertEquals(other.starCount(), same.starCount());
                assertEquals(other.skyStructure(), same.skyStructure(), 0);
            }
        }
    }

    /** A frame with a glow of its own is flagged as uneven sky; the others are not, and nothing is rejected for it. */
    @Test public void glowFrameIsFlaggedAsUnevenSky() {
        List<ImageFrame> frames = frames(8, 5);
        try (var engine = new JTransientEngine(2)) {
            FrameQualityResult result = engine.evaluateFrameQuality(frames, new DetectionConfig(), null);
            assertEquals(SkyStructure.MIN_LIMIT_NOISE, result.thresholds().skyStructureLimit(), 1e-9);
            for (FrameQualityResult.Frame frame : result.frames()) {
                assertTrue(Double.isFinite(frame.skyStructure()));
                assertEquals("frame " + frame.sequenceIndex(), frame.sequenceIndex() == 5, frame.unevenSky());
                assertFalse(frame.rejected());
            }
            assertTrue(result.frames().get(5).skyStructure() > 3);
            assertTrue(result.frames().get(0).skyStructure() < 1);
        }
    }

    private static ImageFrame excluded(ImageFrame frame) {
        return new ImageFrame(frame.sequenceIndex, frame.filename, frame.pixelData, frame.timestamp,
                frame.exposureDuration, true);
    }

    /** Star fields with a little dither; {@code glowFrame} (or none, -1) gets a broad glow of five noise units. */
    private static List<ImageFrame> frames(int count, int glowFrame) {
        List<double[]> stars = stars();
        List<ImageFrame> frames = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            frames.add(new ImageFrame(i, "frame" + i,
                    createFrame(new Random(100 + i), stars, i % 3, 1.0, i == glowFrame ? 5 * NOISE : 0),
                    i * 1_000L, 1_000L));
        }
        return frames;
    }

    private static List<double[]> stars() {
        Random random = new Random(7);
        List<double[]> stars = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            stars.add(new double[]{15 + random.nextDouble() * (SIZE - 30), 15 + random.nextDouble() * (SIZE - 30),
                    3000.0 * Math.pow(30.0, random.nextDouble())});
        }
        return stars;
    }

    /**
     * Gaussian stars at {@code brightness} over a sky of 1000 ADU, registration fill in the leftmost columns, and a
     * glow of {@code glow} ADU at its centre around (120, 200).
     */
    private static short[][] createFrame(Random noise, List<double[]> stars, int fillColumns, double brightness,
                                         double glow) {
        short[][] pixels = new short[SIZE][SIZE];
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                double value = 1000 + noise.nextGaussian() * NOISE;
                if (glow > 0) value += glow * Math.exp(-((x - 120.0) * (x - 120.0) + (y - 200.0) * (y - 200.0)) / (2 * 70.0 * 70.0));
                for (double[] star : stars) {
                    double dx = x - star[0];
                    double dy = y - star[1];
                    if (dx * dx + dy * dy < 64) {
                        value += brightness * star[2] / (2 * Math.PI * 1.6) * Math.exp(-(dx * dx + dy * dy) / (2 * 1.6));
                    }
                }
                pixels[y][x] = PixelEncoding.fromShiftedPositiveInt(x < fillColumns ? 0 : (int) Math.min(60000, value));
            }
        }
        return pixels;
    }
}
