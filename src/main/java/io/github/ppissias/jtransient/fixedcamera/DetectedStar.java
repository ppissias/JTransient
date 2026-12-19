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
 * One bright star measured in a screening frame for motion fitting.
 */
final class DetectedStar {
    /** Sub-pixel centroid x in pixels. */
    final double x;
    /** Sub-pixel centroid y in pixels. */
    final double y;
    /** Smoothed high-pass peak used for ranking and centroiding. */
    final double peak;
    /** Patch-moment major FWHM in pixels; NaN when not measured. */
    final double fwhmMajor;

    /**
     * Creates a star measurement.
     *
     * @param x centroid x
     * @param y centroid y
     * @param peak smoothed high-pass peak
     * @param fwhmMajor patch-moment major FWHM
     */
    DetectedStar(double x, double y, double peak, double fwhmMajor) {
        this.x = x;
        this.y = y;
        this.peak = peak;
        this.fwhmMajor = fwhmMajor;
    }
}
