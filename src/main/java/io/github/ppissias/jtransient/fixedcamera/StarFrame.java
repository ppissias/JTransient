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

import java.util.List;

/**
 * Star measurements of one frame kept for the motion fit.
 */
final class StarFrame {
    /** Frame sequence index. */
    final int frameIndex;
    /** Capture time in milliseconds, or -1. */
    final long timestampMillis;
    /** Detected stars sorted by decreasing peak. */
    final List<DetectedStar> stars;

    /**
     * Creates a star frame record.
     *
     * @param frameIndex frame sequence index
     * @param timestampMillis capture time in milliseconds, or -1
     * @param stars detected stars
     */
    StarFrame(int frameIndex, long timestampMillis, List<DetectedStar> stars) {
        this.frameIndex = frameIndex;
        this.timestampMillis = timestampMillis;
        this.stars = stars;
    }
}
