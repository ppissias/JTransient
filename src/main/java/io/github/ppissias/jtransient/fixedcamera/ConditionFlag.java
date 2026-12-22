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

/**
 * Condition flags recorded for a frame in the screening timeline.
 */
public enum ConditionFlag {
    /** Sky level rose above the configured factor of the running median. */
    SKY_LEVEL_HIGH,
    /** Measured noise rose above the configured factor of the running median. */
    NOISE_HIGH,
    /** Detected star count fell below the configured factor of the running median. */
    STAR_COUNT_DROP,
    /** Detection produced more events than the per-frame cap. */
    TOO_MANY_EVENTS,
    /**
     * A centred five-minute window had negated-residual null events in at least three places (cloud bank or
     * disturbed sky); set by the caller, which in SpacePixels counts streaks and streak tracks only.
     */
    NULL_RATE_HIGH,
    /** Sky level is above the clean night median by the night-baseline factor (sustained twilight or haze). */
    SKY_ABOVE_NIGHT,
    /** Star count is below the clean night median by the night-baseline factor (sustained twilight or haze). */
    STARS_BELOW_NIGHT,
    /**
     * Part of the sky changed brightness against its own recent level and the rest of the frame, as under a
     * passing cloud; {@link FrameCondition#cloudTiles} says which tiles ({@link CloudPatches}). The rest of the
     * frame is not affected.
     */
    CLOUD_PATCH
}
