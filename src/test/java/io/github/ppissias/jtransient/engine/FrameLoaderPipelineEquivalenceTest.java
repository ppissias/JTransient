/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.engine;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.core.PixelEncoding;
import io.github.ppissias.jtransient.model.Track;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that {@link JTransientEngine#runPipeline(int, JTransientEngine.FrameLoader, DetectionConfig,
 * TransientEngineProgressListener, java.util.Collection)} produces byte-identical results to the in-memory list
 * overload, notifies the loader of kept frame indices, and never reloads rejected frames after selection.
 */
public class FrameLoaderPipelineEquivalenceTest {

    /** Streamed loader execution matches in-memory list execution and never reloads rejected frames after selection. */
    @Test
    public void frameLoaderPipelineMatchesInMemoryListAndNeverReloadsRejectedFrames() throws Exception {
        int width = 160;
        int height = 160;
        int frameCount = 8;
        int badFrameIndex = 3;
        Random random = new Random(99L);

        int[][] stars = {
                {30, 30}, {70, 35}, {120, 40}, {40, 80}, {95, 85},
                {130, 95}, {35, 130}, {85, 125}, {125, 130}, {60, 60}
        };

        List<ImageFrame> frames = new ArrayList<>(frameCount);
        for (int f = 0; f < frameCount; f++) {
            short[][] pixels = new short[height][width];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    pixels[y][x] = (short) (-31768 + 500 + random.nextInt(16));
                }
            }
            if (f == badFrameIndex) {
                // Corrupt frame with very high sky noise / zero stars so quality filtering rejects it.
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        pixels[y][x] = (short) (-31768 + 15000 + random.nextInt(1000));
                    }
                }
            } else {
                for (int[] star : stars) {
                    stampGaussian(pixels, star[0], star[1], 12000, 1.5);
                }
                // Moving transient across clean frames.
                stampGaussian(pixels, 20 + f * 12, 110 - f * 4, 8000, 1.4);
            }
            frames.add(new ImageFrame(f, "frame_" + f + ".fit", pixels,
                    1_700_000_000_000L + f * 60_000L, 60_000L));
        }

        List<ExcludedArea> excludedAreas = List.of(new ExcludedArea(0, 0, 12, 12));
        DetectionConfig config = new DetectionConfig();
        config.enableSlowMoverDetection = true;
        config.enableFaintStreakSearch = true;
        config.enableFaintMoverSearch = false;
        config.enableVariableStarDetection = true;

        JTransientEngine engine = new JTransientEngine();
        PipelineResult inMemory = engine.runPipeline(frames, config, null, null, null, excludedAreas);

        AtomicReference<int[]> selectedRef = new AtomicReference<>();
        Set<Integer> reloadedAfterSelection = new HashSet<>();
        JTransientEngine.FrameLoader loader = new JTransientEngine.FrameLoader() {
            @Override
            public ImageFrame load(int inputPosition) {
                int[] kept = selectedRef.get();
                if (kept != null && Arrays.stream(kept).noneMatch(i -> i == inputPosition)) {
                    reloadedAfterSelection.add(inputPosition);
                }
                ImageFrame src = frames.get(inputPosition);
                return new ImageFrame(src.sequenceIndex, src.filename, copy(src.pixelData),
                        src.timestamp, src.exposureDuration, src.excluded);
            }

            @Override
            public short[][] loadRows(int inputPosition, int startRow, int rowCount) {
                int[] kept = selectedRef.get();
                if (kept != null && Arrays.stream(kept).noneMatch(i -> i == inputPosition)) {
                    reloadedAfterSelection.add(inputPosition);
                }
                short[][] full = frames.get(inputPosition).pixelData;
                short[][] rows = new short[rowCount][];
                for (int r = 0; r < rowCount; r++) {
                    rows[r] = full[startRow + r].clone();
                }
                return rows;
            }

            @Override
            public void onFramesSelected(int[] keptInputPositions) {
                selectedRef.set(keptInputPositions.clone());
            }

            @Override
            public long residentFrameBytes() {
                return 0L;
            }
        };

        PipelineResult streamed = engine.runPipeline(frames.size(), loader, config, null, null, null, excludedAreas);

        assertNotNull("onFramesSelected must be invoked", selectedRef.get());
        assertEquals(frameCount - 1, selectedRef.get().length);
        assertFalse("Bad frame should not be in kept positions",
                Arrays.stream(selectedRef.get()).anyMatch(i -> i == badFrameIndex));
        assertTrue("Rejected frames must never be reloaded after selection", reloadedAfterSelection.isEmpty());

        assertEquals(inMemory.telemetry.rejectedFrames.size(), streamed.telemetry.rejectedFrames.size());
        assertEquals(inMemory.tracks.size(), streamed.tracks.size());
        assertEquals(inMemory.anomalies.size(), streamed.anomalies.size());
        assertEquals(inMemory.slowMoverCandidates.size(), streamed.slowMoverCandidates.size());
        assertEquals(inMemory.masterStars.size(), streamed.masterStars.size());

        for (int y = 0; y < height; y++) {
            assertArrayEquals("Master median row " + y, inMemory.masterStackData[y], streamed.masterStackData[y]);
            assertArrayEquals("Master maximum row " + y, inMemory.maximumStackData[y], streamed.maximumStackData[y]);
        }
        for (int t = 0; t < inMemory.tracks.size(); t++) {
            Track a = inMemory.tracks.get(t);
            Track b = streamed.tracks.get(t);
            assertEquals(a.points.size(), b.points.size());
            for (int p = 0; p < a.points.size(); p++) {
                assertEquals(a.points.get(p).x, b.points.get(p).x, 0.0);
                assertEquals(a.points.get(p).y, b.points.get(p).y, 0.0);
                assertEquals(a.points.get(p).sourceFrameIndex, b.points.get(p).sourceFrameIndex);
            }
        }
        assertNotNull(streamed.variableStarAnalysis);
        assertEquals(inMemory.variableStarAnalysis.readiness.verdict, streamed.variableStarAnalysis.readiness.verdict);
        assertEquals(inMemory.variableStarAnalysis.candidates.size(), streamed.variableStarAnalysis.candidates.size());
    }

    /** Deep-copies a 2D pixel matrix so mutations cannot alias across test runs. */
    private static short[][] copy(short[][] src) {
        short[][] out = new short[src.length][];
        for (int y = 0; y < src.length; y++) {
            out[y] = src[y].clone();
        }
        return out;
    }

    /** Stamps a circular Gaussian profile onto {@code image}. */
    private static void stampGaussian(short[][] image, int cx, int cy, int peak, double sigma) {
        double denom = 2.0 * sigma * sigma;
        for (int dy = -5; dy <= 5; dy++) {
            for (int dx = -5; dx <= 5; dx++) {
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && x < image[0].length && y >= 0 && y < image.length) {
                    int add = (int) Math.round(peak * Math.exp(-(dx * dx + dy * dy) / denom));
                    int v = Math.min(65535, PixelEncoding.toShiftedPositiveInt(image[y][x]) + add);
                    image[y][x] = PixelEncoding.fromShiftedPositiveInt(v);
                }
            }
        }
    }
}
