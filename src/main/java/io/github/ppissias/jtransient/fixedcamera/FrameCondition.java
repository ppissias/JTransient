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

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Measurements and condition flags recorded for one frame during screening.
 */
public final class FrameCondition {
    /** Frame sequence index. */
    public final int frameIndex;
    /** Capture time in milliseconds, or -1. */
    public final long timestampMillis;
    /** Measured sky median in stored pixel units. */
    public final double skyMedian;
    /** Measured pixel noise in stored pixel units. */
    public final double skyNoise;
    /** Number of stars detected in the reduced screening search. */
    public final int starCount;
    /** Condition flags raised for this frame; an empty set for a normal frame. */
    public final Set<ConditionFlag> flags;

    /**
     * Creates a frame condition record.
     *
     * @param frameIndex frame sequence index
     * @param timestampMillis capture time or -1
     * @param skyMedian measured sky median
     * @param skyNoise measured noise
     * @param starCount detected stars
     * @param flags condition flags, copied into an unmodifiable set
     */
    public FrameCondition(int frameIndex, long timestampMillis, double skyMedian, double skyNoise, int starCount,
                          EnumSet<ConditionFlag> flags) {
        this.frameIndex = frameIndex;
        this.timestampMillis = timestampMillis;
        this.skyMedian = skyMedian;
        this.skyNoise = skyNoise;
        this.starCount = starCount;
        this.flags = flags == null || flags.isEmpty() ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(flags));
    }

    /**
     * Returns whether the frame carries the given condition flag.
     *
     * @param flag flag to check
     * @return true when present
     */
    public boolean has(ConditionFlag flag) {
        return flags.contains(flag);
    }
}
