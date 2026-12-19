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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests the fixed-camera rolling buffer bound for a 5 second cadence on large frames.
 */
public class RollingWindowBufferTest {

    /**
     * Simulates a 5 second cadence of 6000 x 4000 frames through the buffer policy without running
     * the pixel pipeline: retained frames stay near the past grid half-window plus the pending
     * half-window, and finish releases them all.
     */
    @Test
    public void fiveSecondCadenceOnLargeFramesStaysBounded() {
        int width = 6000;
        int height = 4000;
        short[][] sharedPixels = new short[height][width];
        SegmentModel segment = new SegmentModel(0, 9999, width, height, null, null, null, null);
        RollingWindowBuffer buffer = new RollingWindowBuffer(180.0, 21, 3);
        long cadence = 5000L;
        int peak = 0;
        int frames = 120;
        for (int k = 0; k < frames; k++) {
            CameraFrame frame = new CameraFrame(k, "frame_" + k, k * cadence, 5000L, sharedPixels);
            buffer.add(frame, segment, k * cadence, 1000.0, null);
            while (buffer.hasPendingTarget()
                    && buffer.latestTimeMillis() >= buffer.nextPendingTarget().timeMillis + buffer.halfMillis()) {
                buffer.markProcessed();
                buffer.trim();
            }
            peak = Math.max(peak, buffer.size());
        }
        int forwardPending = (int) Math.ceil(180.0 / 5.0) + 1;
        int gridHalf = (int) Math.ceil(21 / 2.0) + 2;
        int bound = forwardPending + gridHalf + 4;
        long peakBytes = (long) peak * width * height * 2L;
        System.out.printf(java.util.Locale.ROOT,
                "buffer peak: %d frames (%d bytes at %dx%d short)%n", peak, peakBytes, width, height);
        assertTrue("peak retained frames " + peak + " should stay within " + bound, peak <= bound);
        assertEquals("last frame must be retained as pending", true, buffer.isRetained(frames - 1));
        assertTrue("an old processed frame should no longer be retained", !buffer.isRetained(0));
        buffer.clear();
        assertEquals(0, buffer.size());
    }

    /**
     * At a slow cadence every frame is a grid frame and is released once the pending half-window
     * plus the neighbour distance has passed it.
     */
    @Test
    public void slowCadenceReleasesOldFrames() {
        short[][] pixels = new short[30][40];
        SegmentModel segment = new SegmentModel(0, 999, 40, 30, null, null, null, null);
        RollingWindowBuffer buffer = new RollingWindowBuffer(60.0, 5, 2);
        for (int k = 0; k < 40; k++) {
            CameraFrame frame = new CameraFrame(k, "f" + k, k * 20_000L, 20_000L, pixels);
            buffer.add(frame, segment, k * 20_000L, 100.0, null);
            while (buffer.hasPendingTarget()
                    && buffer.latestTimeMillis() >= buffer.nextPendingTarget().timeMillis + buffer.halfMillis()) {
                buffer.markProcessed();
                buffer.trim();
            }
        }
        assertTrue("buffer should stay small at 20 s cadence: " + buffer.size(), buffer.size() <= 12);
        assertTrue("old frame should be released", !buffer.isRetained(0));
        assertTrue("recent frame should be retained", buffer.isRetained(39));
    }
}
