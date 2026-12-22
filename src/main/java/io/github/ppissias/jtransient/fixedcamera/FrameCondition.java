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
     * Cloud tiles of this frame: bit {@code row * CloudPatches.COLUMNS + column} is set for a tile whose sky
     * departed from its running level ({@link CloudPatches}); 0 when none or not measured.
     */
    public final long cloudTiles;
    private final float[] tileSky;
    private final int[] tileStars;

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
        this(frameIndex, timestampMillis, skyMedian, skyNoise, starCount, flags, null, null, 0L);
    }

    /**
     * Creates a frame condition record with per-tile sky levels and star counts.
     *
     * @param frameIndex frame sequence index
     * @param timestampMillis capture time or -1
     * @param skyMedian measured sky median
     * @param skyNoise measured noise
     * @param starCount detected stars
     * @param flags condition flags, copied into an unmodifiable set
     * @param tileSky sky level of each of the {@link CloudPatches#TILES} tiles, or null; copied
     * @param tileStars star peaks in each tile, or null; copied
     */
    public FrameCondition(int frameIndex, long timestampMillis, double skyMedian, double skyNoise, int starCount,
                          EnumSet<ConditionFlag> flags, float[] tileSky, int[] tileStars) {
        this(frameIndex, timestampMillis, skyMedian, skyNoise, starCount, flags, tileSky, tileStars, 0L);
    }

    private FrameCondition(int frameIndex, long timestampMillis, double skyMedian, double skyNoise, int starCount,
                           EnumSet<ConditionFlag> flags, float[] tileSky, int[] tileStars, long cloudTiles) {
        this.frameIndex = frameIndex;
        this.timestampMillis = timestampMillis;
        this.skyMedian = skyMedian;
        this.skyNoise = skyNoise;
        this.starCount = starCount;
        this.flags = flags == null || flags.isEmpty() ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(flags));
        if (tileSky != null && tileSky.length != CloudPatches.TILES
                || tileStars != null && tileStars.length != CloudPatches.TILES) {
            throw new IllegalArgumentException("tile arrays must have " + CloudPatches.TILES + " entries");
        }
        this.tileSky = tileSky == null || tileStars == null ? null : tileSky.clone();
        this.tileStars = tileSky == null || tileStars == null ? null : tileStars.clone();
        this.cloudTiles = cloudTiles;
    }

    /**
     * Returns a copy with other condition flags, keeping the measurements and cloud tiles.
     *
     * @param newFlags flags of the copy
     * @return new frame condition
     */
    public FrameCondition withFlags(EnumSet<ConditionFlag> newFlags) {
        return new FrameCondition(frameIndex, timestampMillis, skyMedian, skyNoise, starCount, newFlags, tileSky,
                tileStars, cloudTiles);
    }

    /**
     * Returns a copy with other cloud tiles, with {@link ConditionFlag#CLOUD_PATCH} set when any tile is
     * given and cleared otherwise.
     *
     * @param tiles cloud-tile bits as in {@link #cloudTiles}
     * @return new frame condition
     */
    public FrameCondition withCloudTiles(long tiles) {
        EnumSet<ConditionFlag> newFlags = flags.isEmpty() ? EnumSet.noneOf(ConditionFlag.class) : EnumSet.copyOf(flags);
        if (tiles != 0L) newFlags.add(ConditionFlag.CLOUD_PATCH);
        else newFlags.remove(ConditionFlag.CLOUD_PATCH);
        return new FrameCondition(frameIndex, timestampMillis, skyMedian, skyNoise, starCount, newFlags, tileSky,
                tileStars, tiles);
    }

    /** Returns whether per-tile sky levels and star counts were measured. */
    public boolean hasTiles() {
        return tileSky != null;
    }

    /**
     * Returns a tile's sky level.
     *
     * @param tile tile index {@code row * CloudPatches.COLUMNS + column}
     * @return level in stored pixel units, or NaN when not measured
     */
    public double tileSky(int tile) {
        return tileSky == null ? Double.NaN : tileSky[tile];
    }

    /**
     * Returns the number of screening star peaks in a tile.
     *
     * @param tile tile index {@code row * CloudPatches.COLUMNS + column}
     * @return peaks, or 0 when not measured
     */
    public int tileStars(int tile) {
        return tileStars == null ? 0 : tileStars[tile];
    }

    /**
     * Returns whether a tile is a cloud tile of this frame.
     *
     * @param tile tile index {@code row * CloudPatches.COLUMNS + column}, or -1
     * @return true when the tile's bit is set in {@link #cloudTiles}
     */
    public boolean isCloudTile(int tile) {
        return tile >= 0 && tile < CloudPatches.TILES && (cloudTiles & (1L << tile)) != 0L;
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
