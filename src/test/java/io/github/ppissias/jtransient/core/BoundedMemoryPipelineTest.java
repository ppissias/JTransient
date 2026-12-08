/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.WorkerPool;
import io.github.ppissias.jtransient.model.DetectedObject;
import io.github.ppissias.jtransient.quality.FrameQualityAnalyzer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies bounded-memory building blocks: row-band master stacking, worker scratch budgeting, live-heap trail/point
 * admission skipping, and single-pass slow-mover frame evidence.
 */
public class BoundedMemoryPipelineTest {

    /** Row-band streamed median and maximum stacks are bit-identical to the direct whole-frame builders. */
    @Test
    public void streamedMasterStacksMatchDirectMedianAndMaximum() {
        Random random = new Random(42L);
        int width = 97;
        int height = 83;
        int frameCount = 9;
        List<ImageFrame> frames = new ArrayList<>(frameCount);
        for (int f = 0; f < frameCount; f++) {
            short[][] pixels = new short[height][width];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    pixels[y][x] = (short) (random.nextInt(65536) - 32768);
                }
            }
            frames.add(new ImageFrame(f, "frame_" + f + ".fit", pixels, 1_700_000_000_000L + f * 60_000L, 60_000L));
        }

        short[][] expectedMedian = MasterMapGenerator.createMedianMasterStack(frames);
        short[][] expectedMaximum = MasterMapGenerator.createMaximumMasterStack(frames);
        MasterMapGenerator.StackedMasters streamed = MasterMapGenerator.createMasterStacks(
                width, height, FramePixelAccess.of(frames), true, true);

        assertNotNull(streamed.median());
        assertNotNull(streamed.maximum());
        for (int y = 0; y < height; y++) {
            assertArrayEquals("Median row " + y, expectedMedian[y], streamed.median()[y]);
            assertArrayEquals("Maximum row " + y, expectedMaximum[y], streamed.maximum()[y]);
        }
    }

    /** {@link WorkerPool#workersForBudget} returns 0 when even one worker cannot fit and scales cleanly otherwise. */
    @Test
    public void workersForBudgetReturnsZeroWhenOneWorkerDoesNotFit() {
        long scratch = 200L << 20;
        assertEquals(0, WorkerPool.workersForBudget(16, 100, scratch, 100L << 20));
        assertEquals(1, WorkerPool.workersForBudget(16, 100, scratch, 300L << 20));
        assertEquals(3, WorkerPool.workersForBudget(16, 100, scratch, 700L << 20));
        assertEquals(2, WorkerPool.workersForBudget(16, 2, scratch, 4096L << 20));
    }

    /** Trail memory planning skips cleanly before allocation when retained session memory leaves too little room. */
    @Test
    public void trailPlanSkipsCleanlyWhenRetainedHeapLeavesInsufficientRoom() {
        FaintMoverSearch.Input input = syntheticFaintMoverInput(160, 160, 10);
        // Reserve nearly the entire JVM heap so the trail cube + 1 prep worker cannot fit.
        input.retainedHeapBytes = Runtime.getRuntime().maxMemory() - (4L << 20);
        DetectionConfig config = new DetectionConfig();
        config.enableFaintMoverSearch = true;
        config.enableTrailedFaintMoverSearch = true;
        config.faintMoverMaxSpeedPixelsPerMinute = 20.0;
        config.faintMoverAutoMaxSpeed = false;

        FaintMoverSearch.Plan plan = FaintMoverSearch.plan(input, config);
        assertNotNull("Trail plan should skip when live session memory leaves insufficient headroom", plan.skippedReason);
        assertTrue(plan.skippedReason, plan.skippedReason.contains("shared trail residual cube"));
        assertTrue(plan.skippedReason, plan.skippedReason.contains("live session memory"));
    }

    /** Point-only planning skips cleanly before tile allocation when retained session memory leaves too little room. */
    @Test
    public void pointPlanSkipsCleanlyWhenRetainedHeapLeavesInsufficientRoom() {
        FaintMoverSearch.Input input = syntheticFaintMoverInput(160, 160, 10);
        input.retainedHeapBytes = Runtime.getRuntime().maxMemory() - (4L << 20);
        DetectionConfig config = new DetectionConfig();
        config.enableFaintMoverSearch = true;
        config.enableTrailedFaintMoverSearch = false;
        config.faintMoverMaxSpeedPixelsPerMinute = 1.0;
        config.faintMoverAutoMaxSpeed = false;

        FaintMoverSearch.Plan plan = FaintMoverSearch.plan(input, config);
        assertNotNull("Point plan should skip when live session memory leaves insufficient headroom", plan.skippedReason);
    }

    /** Single-pass {@link SlowMoverFrameEvidence#measureAll} matches per-candidate {@code measure} with 1 read/frame. */
    @Test
    public void slowMoverSinglePassMatchesPerCandidateMeasurement() {
        int width = 128;
        int height = 128;
        int frameCount = 6;
        Random random = new Random(123L);
        List<ImageFrame> frames = new ArrayList<>(frameCount);
        for (int f = 0; f < frameCount; f++) {
            short[][] pixels = new short[height][width];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    pixels[y][x] = (short) (-31768 + random.nextInt(25));
                }
            }
            // Candidate 0: moving point source across frames.
            stampGaussian(pixels, 30 + f * 2, 30, 5000);
            // Candidate 1: stationary source.
            stampGaussian(pixels, 90, 90, 5000);
            frames.add(new ImageFrame(f, "f" + f + ".fit", pixels, 1_700_000_000_000L + f * 60_000L, 60_000L));
        }

        short[][] maxStack = MasterMapGenerator.createMaximumMasterStack(frames);
        DetectionConfig config = new DetectionConfig();
        List<DetectedObject> objects = SourceExtractor.extractSources(maxStack, 5.0, 5, config).objects;
        assertTrue("Expected at least two extracted footprints", objects.size() >= 2);

        AtomicInteger frameReads = new AtomicInteger();
        FramePixelAccess countingAccess = new FramePixelAccess() {
            @Override
            public int frameCount() {
                return frames.size();
            }

            @Override
            public short[][] pixels(int index) {
                frameReads.incrementAndGet();
                return frames.get(index).pixelData;
            }
        };

        List<SlowMoverFrameEvidence> batched = SlowMoverFrameEvidence.measureAll(
                objects, frames, countingAccess, config, width, height);
        assertEquals("Batched evaluation must read each frame exactly once", frameCount, frameReads.get());
        assertEquals(objects.size(), batched.size());

        for (int i = 0; i < objects.size(); i++) {
            SlowMoverFrameEvidence single = SlowMoverFrameEvidence.measure(objects.get(i), frames, config);
            SlowMoverFrameEvidence batch = batched.get(i);
            assertEquals(single.usableFrameCount, batch.usableFrameCount);
            assertEquals(single.supportedFrameCount, batch.supportedFrameCount);
            assertEquals(single.frameSupportAvailable, batch.frameSupportAvailable);
            assertEquals(single.stationaryLikelihoodAvailable, batch.stationaryLikelihoodAvailable);
            assertEquals(single.frameSupportPercentage, batch.frameSupportPercentage, 0.0);
            assertEquals(single.stationaryLikelihoodPercentage, batch.stationaryLikelihoodPercentage, 0.0);
        }
    }

    /** Builds a minimal synthetic faint-mover input with flat noisy sky and valid timestamps. */
    private static FaintMoverSearch.Input syntheticFaintMoverInput(int width, int height, int frameCount) {
        Random random = new Random(7L);
        List<ImageFrame> frames = new ArrayList<>(frameCount);
        List<FrameQualityAnalyzer.FrameMetrics> metrics = new ArrayList<>(frameCount);
        List<List<DetectedObject>> detections = new ArrayList<>(frameCount);
        for (int f = 0; f < frameCount; f++) {
            short[][] pixels = new short[height][width];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    pixels[y][x] = (short) (-31768 + random.nextInt(20));
                }
            }
            frames.add(new ImageFrame(f, "f" + f + ".fit", pixels, 1_700_000_000_000L + f * 120_000L, 60_000L));
            FrameQualityAnalyzer.FrameMetrics metric = new FrameQualityAnalyzer.FrameMetrics();
            metric.filename = "f" + f + ".fit";
            metric.backgroundMedian = 1000.0;
            metric.backgroundNoise = 5.0;
            metric.medianFWHM = 2.5;
            metric.medianEccentricity = 1.0;
            metric.starCount = 20;
            metrics.add(metric);
            detections.add(List.of());
        }
        FaintMoverSearch.Input input = new FaintMoverSearch.Input();
        input.frames = frames;
        input.frameMetrics = metrics;
        input.masterStack = MasterMapGenerator.createMedianMasterStack(frames);
        return input;
    }

    /** Adds a small symmetric star profile onto {@code image}. */
    private static void stampGaussian(short[][] image, int cx, int cy, int peak) {
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && x < image[0].length && y >= 0 && y < image.length) {
                    int add = (int) Math.round(peak * Math.exp(-(dx * dx + dy * dy) / 3.0));
                    int v = Math.min(65535, PixelEncoding.toShiftedPositiveInt(image[y][x]) + add);
                    image[y][x] = PixelEncoding.fromShiftedPositiveInt(v);
                }
            }
        }
    }
}
