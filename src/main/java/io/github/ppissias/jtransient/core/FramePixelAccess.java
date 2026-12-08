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

import io.github.ppissias.jtransient.engine.ImageFrame;

import java.util.List;

/**
 * Read-only access to the pixel matrices of a session's kept frames, backed either by resident {@link ImageFrame}
 * buffers or by an on-demand loader. Implementations must return stable, bit-identical pixels for the same frame
 * index across repeated and concurrent reads, with any session excluded areas already masked to fill.
 */
public interface FramePixelAccess {
    /** Number of kept frames in sequence order. */
    int frameCount();

    /** Returns the full read-only pixel matrix of kept frame {@code index}. */
    short[][] pixels(int index);

    /**
     * Returns {@code rowCount} consecutive rows starting at {@code startRow} of kept frame {@code index}, read-only.
     * Defaults to slicing {@link #pixels(int)}.
     */
    default short[][] rows(int index, int startRow, int rowCount) {
        short[][] full = pixels(index);
        short[][] slice = new short[rowCount][];
        System.arraycopy(full, startRow, slice, 0, rowCount);
        return slice;
    }

    /** Wraps an in-memory frame list without copying pixel buffers. */
    static FramePixelAccess of(List<ImageFrame> frames) {
        return new FramePixelAccess() {
            @Override
            public int frameCount() {
                return frames.size();
            }

            @Override
            public short[][] pixels(int index) {
                return frames.get(index).pixelData;
            }
        };
    }
}
