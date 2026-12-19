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
 * Kind of a transient event recorded by the fixed-camera detector.
 */
public enum CameraEventKind {
    /** Single-frame streak that does not continue in the neighbouring frames. */
    STREAK,
    /** Streak continuing end to end across consecutive frames. */
    STREAK_TRACK,
    /** Evenly spaced collinear dots in one frame. */
    DOTTED_TRAIL,
    /** Point-like light in one frame, missing from its neighbours. */
    POINT_FLASH
}
