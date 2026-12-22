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

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the per-tile sky levels and cloud patches of the fixed-camera screening.
 */
public class CloudPatchesTest {
    private static final int FRAMES = 40;

    /** Steady tiles with a little noise and enough stars; {@code change} alters them frame by frame. */
    private static List<FrameCondition> night(TileChange change, int starsInTile) {
        Random random = new Random(7);
        List<FrameCondition> out = new ArrayList<>();
        for (int i = 0; i < FRAMES; i++) {
            float[] sky = new float[CloudPatches.TILES];
            int[] stars = new int[CloudPatches.TILES];
            for (int t = 0; t < CloudPatches.TILES; t++) {
                sky[t] = (float) (100 + 3 * t + random.nextGaussian());
                stars[t] = t == 0 ? starsInTile : 20;
            }
            change.apply(i, sky);
            out.add(new FrameCondition(i, 1_000_000L + i * 30_000L, 100, 5, 900, null, sky, stars));
        }
        return out;
    }

    private interface TileChange {
        void apply(int frame, float[] sky);
    }

    private static List<SegmentModel> oneSegment() {
        return Collections.singletonList(new SegmentModel(0, FRAMES - 1, 800, 600, null, null,
                new boolean[600][800], new boolean[600][800]));
    }

    /** A tile that brightens for three frames is a cloud tile of exactly those frames. */
    @Test
    public void brighteningTileIsMarkedInItsFrames() {
        List<FrameCondition> marked = CloudPatches.mark(night((i, sky) -> {
            if (i >= 20 && i < 23) sky[13] += 30;
        }, 20), oneSegment());
        for (FrameCondition c : marked) {
            boolean cloudy = c.frameIndex >= 20 && c.frameIndex < 23;
            assertEquals("frame " + c.frameIndex, cloudy ? 1L << 13 : 0L, c.cloudTiles);
            assertEquals("frame " + c.frameIndex, cloudy, c.has(ConditionFlag.CLOUD_PATCH));
        }
    }

    /** A change the whole frame shares, as in twilight or haze, is left to the whole-frame flags. */
    @Test
    public void wholeFrameChangeIsNoPatch() {
        List<FrameCondition> marked = CloudPatches.mark(night((i, sky) -> {
            if (i >= 20 && i < 23) for (int t = 0; t < sky.length; t++) sky[t] += 30;
        }, 20), oneSegment());
        for (FrameCondition c : marked) assertEquals("frame " + c.frameIndex, 0L, c.cloudTiles);
    }

    /** A tile with few stars (ground, foreground or a dark corner) is never a cloud tile. */
    @Test
    public void tileWithoutStarsIsNotJudged() {
        List<FrameCondition> marked = CloudPatches.mark(night((i, sky) -> {
            if (i >= 20 && i < 23) sky[0] += 30;
        }, 2), oneSegment());
        for (FrameCondition c : marked) assertFalse("frame " + c.frameIndex, c.isCloudTile(0));
    }

    /** Segments too short to judge are returned unchanged. */
    @Test
    public void shortSegmentIsLeftAlone() {
        List<FrameCondition> conditions = night((i, sky) -> {
            if (i == 3) sky[13] += 30;
        }, 20).subList(0, CloudPatches.MIN_SEGMENT_FRAMES - 1);
        List<FrameCondition> marked = CloudPatches.mark(conditions, Collections.singletonList(
                new SegmentModel(0, conditions.size() - 1, 800, 600, null, null, new boolean[600][800],
                        new boolean[600][800])));
        for (FrameCondition c : marked) assertEquals(0L, c.cloudTiles);
    }

    /** The tile level ignores stars, and tiles and their rectangles agree. */
    @Test
    public void tileLevelIgnoresStarsAndTilesCoverTheFrame() {
        int width = 400, height = 300;
        short[][] pixels = new short[height][width];
        for (short[] row : pixels) Arrays.fill(row, (short) 100);
        for (int k = 0; k < 200; k++) pixels[(k * 37) % height][(k * 53) % width] = 4000;
        float[] sky = CloudPatches.tileSky(pixels, width, height);
        for (float v : sky) assertEquals(100.0, v, 1e-6);
        int[] covered = new int[CloudPatches.TILES];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int tile = CloudPatches.tileIndex(x, y, width, height);
                int[] r = CloudPatches.tileRect(tile, width, height);
                assertTrue(x >= r[0] && x < r[0] + r[2] && y >= r[1] && y < r[1] + r[3]);
                covered[tile]++;
            }
        }
        for (int count : covered) assertTrue(count > 0);
        assertEquals(-1, CloudPatches.tileIndex(width, 0, width, height));
    }

    /** Copies keep the tile measurements; setting cloud tiles sets the flag and clearing them removes it. */
    @Test
    public void copiesKeepTilesAndFlag() {
        FrameCondition c = night((i, sky) -> { }, 20).get(0);
        FrameCondition cloudy = c.withCloudTiles(1L << 5);
        assertTrue(cloudy.has(ConditionFlag.CLOUD_PATCH));
        assertTrue(cloudy.isCloudTile(5));
        FrameCondition flagged = cloudy.withFlags(java.util.EnumSet.of(ConditionFlag.NOISE_HIGH));
        assertEquals(1L << 5, flagged.cloudTiles);
        assertEquals(c.tileSky(7), flagged.tileSky(7), 0.0);
        assertFalse(cloudy.withCloudTiles(0L).has(ConditionFlag.CLOUD_PATCH));
    }
}
