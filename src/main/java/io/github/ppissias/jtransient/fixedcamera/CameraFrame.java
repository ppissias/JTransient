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
 * One monochrome frame of a fixed-camera sequence in camera pixel coordinates.
 *
 * <p>The pixel matrix is borrowed, read-only and must not be mutated until the screening or
 * detection operation that received it has returned and no longer holds it in its rolling window.
 * Values are stored in the signed-short domain used by the rest of JTransient.</p>
 */
public final class CameraFrame {
    /** Chronological sequence index assigned by the caller; unique and increasing. */
    public final int frameIndex;
    /** Frame label for diagnostics and reports; may be empty but not null. */
    public final String label;
    /** Capture time in milliseconds, or {@code -1} when unknown. */
    public final long timestampMillis;
    /** Exposure duration in milliseconds, or {@code -1} when unknown. */
    public final long exposureMillis;
    /** Borrowed pixel rows of equal width. */
    public final short[][] pixels;
    /** Image width in pixels. */
    public final int width;
    /** Image height in pixels. */
    public final int height;

    /**
     * Creates a frame descriptor.
     *
     * @param frameIndex chronological index
     * @param label diagnostic label, copied as given
     * @param timestampMillis capture time in milliseconds, or -1
     * @param exposureMillis exposure in milliseconds, or -1
     * @param pixels borrowed rectangular pixel matrix
     */
    public CameraFrame(int frameIndex, String label, long timestampMillis, long exposureMillis, short[][] pixels) {
        if (pixels == null || pixels.length == 0 || pixels[0] == null || pixels[0].length == 0) {
            throw new IllegalArgumentException("pixels must be a non-empty rectangular matrix");
        }
        this.frameIndex = frameIndex;
        this.label = label == null ? "" : label;
        this.timestampMillis = timestampMillis;
        this.exposureMillis = exposureMillis;
        this.pixels = pixels;
        this.height = pixels.length;
        this.width = pixels[0].length;
        for (int y = 0; y < height; y++) {
            if (pixels[y] == null || pixels[y].length != width) {
                throw new IllegalArgumentException("pixels rows must have equal width");
            }
        }
    }
}
