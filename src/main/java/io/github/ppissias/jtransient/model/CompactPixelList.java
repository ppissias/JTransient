/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.model;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;

/**
 * Compact, unmodifiable {@link List} of footprint {@link Pixel}s backed by packed primitive arrays.
 *
 * <p>When every coordinate and shifted intensity fits in an unsigned 16-bit integer ({@code 0..65535}), each pixel
 * occupies 6 bytes in a single {@code short[]} instead of a boxed {@link Pixel} object and reference (~28 bytes).
 * Coordinates or values outside that range fall back to a packed {@code int[]} (12 bytes per pixel) with no loss of
 * precision. Read-only accessors {@link #xAt}, {@link #yAt} and {@link #valueAt} allow internal stages to scan
 * footprints without allocating {@link Pixel} instances.</p>
 */
public final class CompactPixelList extends AbstractList<Pixel> implements RandomAccess {
    private static final int UNSIGNED_SHORT_MASK = 0xFFFF;
    private static final CompactPixelList EMPTY = new CompactPixelList(0, new short[0], null);

    private final int size;
    private final short[] packedShorts;
    private final int[] packedInts;

    /** Owns the already-copied primitive backing array (either {@code packedShorts} or {@code packedInts}). */
    private CompactPixelList(int size, short[] packedShorts, int[] packedInts) {
        this.size = size;
        this.packedShorts = packedShorts;
        this.packedInts = packedInts;
    }

    /**
     * Copies {@code count} pixels from parallel coordinate/value buffers into a compact immutable list.
     * Caller arrays are only read and may be reused immediately after this call returns.
     *
     * @param xs pixel X coordinates
     * @param ys pixel Y coordinates
     * @param values shifted pixel intensities
     * @param count number of valid entries at the front of each buffer
     * @return immutable compact pixel list preserving exact element order and values
     */
    public static CompactPixelList copyOf(int[] xs, int[] ys, int[] values, int count) {
        if (count <= 0) {
            return EMPTY;
        }
        boolean fitsShort = true;
        for (int i = 0; i < count; i++) {
            int x = xs[i];
            int y = ys[i];
            int v = values[i];
            if ((x | y | v) < 0 || x > UNSIGNED_SHORT_MASK || y > UNSIGNED_SHORT_MASK || v > UNSIGNED_SHORT_MASK) {
                fitsShort = false;
                break;
            }
        }
        if (fitsShort) {
            short[] packed = new short[count * 3];
            for (int i = 0, p = 0; i < count; i++, p += 3) {
                packed[p] = (short) xs[i];
                packed[p + 1] = (short) ys[i];
                packed[p + 2] = (short) values[i];
            }
            return new CompactPixelList(count, packed, null);
        }
        int[] packed = new int[count * 3];
        for (int i = 0, p = 0; i < count; i++, p += 3) {
            packed[p] = xs[i];
            packed[p + 1] = ys[i];
            packed[p + 2] = values[i];
        }
        return new CompactPixelList(count, null, packed);
    }

    /** Returns the number of pixels in this footprint. */
    @Override
    public int size() {
        return size;
    }

    /** Returns a newly materialized {@link Pixel} at {@code index}. */
    @Override
    public Pixel get(int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
        }
        int p = index * 3;
        if (packedShorts != null) {
            return new Pixel(
                    packedShorts[p] & UNSIGNED_SHORT_MASK,
                    packedShorts[p + 1] & UNSIGNED_SHORT_MASK,
                    packedShorts[p + 2] & UNSIGNED_SHORT_MASK
            );
        }
        return new Pixel(packedInts[p], packedInts[p + 1], packedInts[p + 2]);
    }

    /** Returns the X coordinate of the pixel at {@code index} without allocating a {@link Pixel}. */
    public int xAt(int index) {
        int p = index * 3;
        return packedShorts != null ? (packedShorts[p] & UNSIGNED_SHORT_MASK) : packedInts[p];
    }

    /** Returns the Y coordinate of the pixel at {@code index} without allocating a {@link Pixel}. */
    public int yAt(int index) {
        int p = index * 3 + 1;
        return packedShorts != null ? (packedShorts[p] & UNSIGNED_SHORT_MASK) : packedInts[p];
    }

    /** Returns the shifted intensity value of the pixel at {@code index} without allocating a {@link Pixel}. */
    public int valueAt(int index) {
        int p = index * 3 + 2;
        return packedShorts != null ? (packedShorts[p] & UNSIGNED_SHORT_MASK) : packedInts[p];
    }
}
