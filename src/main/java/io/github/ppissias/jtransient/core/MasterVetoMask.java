/*
 * JTransient
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.model.CompactPixelList;
import io.github.ppissias.jtransient.model.DetectedObject;
import io.github.ppissias.jtransient.model.Pixel;
import io.github.ppissias.jtransient.execution.CancellationScope;

import java.util.List;

/**
 * The stationary-star veto mask: the footprints of the master stars, widened by half the star jitter radius (at
 * least one pixel). The pipeline and tools that preview the mask build it here, so both always agree.
 */
public final class MasterVetoMask {

    private MasterVetoMask() {
    }

    /** Radius in pixels by which each master-star footprint is widened. */
    public static int dilationRadius(double maxStarJitter) {
        return (int) Math.max(1, Math.round(maxStarJitter / 2.0));
    }

    /**
     * Builds the veto mask, indexed {@code [y][x]}.
     *
     * @param masterStars stars extracted from the master stack
     * @param sensorWidth image width
     * @param sensorHeight image height
     * @param maxStarJitter the configured star jitter radius
     */
    public static boolean[][] build(List<DetectedObject> masterStars,
                                    int sensorWidth,
                                    int sensorHeight,
                                    double maxStarJitter) {
        boolean[][] mask = new boolean[sensorHeight][sensorWidth];
        int radius = dilationRadius(maxStarJitter);
        for (DetectedObject star : masterStars) {
            CancellationScope.check();
            if (star.rawPixels == null) {
                continue;
            }
            if (star.rawPixels instanceof CompactPixelList compact) {
                int count = compact.size();
                for (int i = 0; i < count; i++) {
                    dilatePixel(mask, sensorWidth, sensorHeight, compact.xAt(i), compact.yAt(i), radius);
                }
            } else {
                for (Pixel p : star.rawPixels) {
                    dilatePixel(mask, sensorWidth, sensorHeight, p.x, p.y, radius);
                }
            }
        }
        return mask;
    }

    /** Marks the circular dilation neighbourhood of one star footprint pixel on {@code mask}. */
    private static void dilatePixel(boolean[][] mask, int sensorWidth, int sensorHeight, int px, int py, int radius) {
        int radiusSq = radius * radius;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                if (dx * dx + dy * dy <= radiusSq) {
                    int x = px + dx;
                    int y = py + dy;
                    if (x >= 0 && x < sensorWidth && y >= 0 && y < sensorHeight) {
                        mask[y][x] = true;
                    }
                }
            }
        }
    }

    /**
     * Share of an object's footprint that lies on a mask indexed {@code [y][x]}, from 0 to 1; 0 for an object
     * without footprint pixels. The veto and the searches that use a star mask all measure overlap here.
     */
    public static double overlapFraction(DetectedObject object, boolean[][] mask) {
        if (object.rawPixels == null || object.rawPixels.isEmpty()) {
            return 0.0;
        }
        int overlap = 0;
        if (object.rawPixels instanceof CompactPixelList compact) {
            int count = compact.size();
            for (int i = 0; i < count; i++) {
                CancellationScope.checkEvery64(i);
                int px = compact.xAt(i);
                int py = compact.yAt(i);
                if (py >= 0 && py < mask.length && px >= 0 && px < mask[py].length && mask[py][px]) {
                    overlap++;
                }
            }
            return (double) overlap / count;
        }
        int visited = 0;
        for (Pixel pixel : object.rawPixels) {
            CancellationScope.checkEvery64(visited++);
            if (pixel.y >= 0 && pixel.y < mask.length && pixel.x >= 0 && pixel.x < mask[pixel.y].length
                    && mask[pixel.y][pixel.x]) {
                overlap++;
            }
        }
        return (double) overlap / object.rawPixels.size();
    }

    /** Share of the image covered by the mask, from 0 to 1. */
    public static double coverage(boolean[][] mask) {
        long masked = 0;
        long total = 0;
        for (boolean[] row : mask) {
            for (boolean pixel : row) {
                if (pixel) {
                    masked++;
                }
            }
            total += row.length;
        }
        return total == 0 ? 0 : masked / (double) total;
    }
}
