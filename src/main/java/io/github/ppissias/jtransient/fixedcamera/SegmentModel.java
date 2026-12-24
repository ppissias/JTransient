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
 * Sky model learned for one continuous segment of a fixed-camera sequence.
 */
public final class SegmentModel {
    /** First frame sequence index in the segment. */
    public final int firstFrameIndex;
    /** Last frame sequence index in the segment. */
    public final int lastFrameIndex;
    /** Width of the frames in pixels. */
    public final int width;
    /** Height of the frames in pixels. */
    public final int height;
    /** Learned star motion model, or null when the segment was too short to fit. */
    public final MotionModel motionModel;
    /** Learned local star shape model. */
    public final StarShapeModel starShapeModel;
    /** Hot-pixel mask (dilated by one pixel); true means excluded from detection. */
    public final boolean[][] hotPixelMask;
    /** Foreground mask (filled and dilated); true means excluded from sky detection. */
    public final boolean[][] foregroundMask;
    /**
     * Sky so full of stars that they come and go at many of its pixels, or null when there is none. It is searched
     * like the rest, but left out when a frame's noise is measured.
     */
    public final boolean[][] crowdedMask;

    /**
     * Creates an immutable segment model without crowded sky.
     *
     * @param firstFrameIndex first frame index
     * @param lastFrameIndex last frame index
     * @param width frame width
     * @param height frame height
     * @param motionModel learned motion model, or null
     * @param starShapeModel learned star shape model
     * @param hotPixelMask hot-pixel mask, borrowed read-only
     * @param foregroundMask foreground mask, borrowed read-only
     */
    public SegmentModel(int firstFrameIndex, int lastFrameIndex, int width, int height,
                        MotionModel motionModel, StarShapeModel starShapeModel,
                        boolean[][] hotPixelMask, boolean[][] foregroundMask) {
        this(firstFrameIndex, lastFrameIndex, width, height, motionModel, starShapeModel, hotPixelMask,
                foregroundMask, null);
    }

    /**
     * Creates an immutable segment model.
     *
     * @param firstFrameIndex first frame index
     * @param lastFrameIndex last frame index
     * @param width frame width
     * @param height frame height
     * @param motionModel learned motion model, or null
     * @param starShapeModel learned star shape model
     * @param hotPixelMask hot-pixel mask, borrowed read-only
     * @param foregroundMask foreground mask, borrowed read-only
     * @param crowdedMask sky left out of the noise measurement, borrowed read-only, or null
     */
    public SegmentModel(int firstFrameIndex, int lastFrameIndex, int width, int height,
                        MotionModel motionModel, StarShapeModel starShapeModel,
                        boolean[][] hotPixelMask, boolean[][] foregroundMask, boolean[][] crowdedMask) {
        this.firstFrameIndex = firstFrameIndex;
        this.lastFrameIndex = lastFrameIndex;
        this.width = width;
        this.height = height;
        this.motionModel = motionModel;
        this.starShapeModel = starShapeModel;
        this.hotPixelMask = hotPixelMask;
        this.foregroundMask = foregroundMask;
        this.crowdedMask = crowdedMask;
    }

    /**
     * Returns whether a pixel lies in the foreground mask.
     *
     * @param x pixel x
     * @param y pixel y
     * @return true when foreground
     */
    public boolean isForeground(int x, int y) {
        return x < 0 || y < 0 || x >= width || y >= height || foregroundMask[y][x];
    }

    /**
     * Returns whether a pixel lies in the hot-pixel mask.
     *
     * @param x pixel x
     * @param y pixel y
     * @return true when hot
     */
    public boolean isHot(int x, int y) {
        return x >= 0 && y >= 0 && x < width && y < height && hotPixelMask[y][x];
    }

    /**
     * Returns whether a pixel is excluded from sky detection (foreground, hot or outside the frame).
     *
     * @param x pixel x (rounded to nearest integer)
     * @param y pixel y (rounded to nearest integer)
     * @return true when excluded
     */
    public boolean isExcluded(double x, double y) {
        int ix = (int) Math.round(x);
        int iy = (int) Math.round(y);
        if (ix < 0 || iy < 0 || ix >= width || iy >= height) return true;
        return foregroundMask[iy][ix] || hotPixelMask[iy][ix];
    }
}
