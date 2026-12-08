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

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.core.SourceExtractor;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies {@link CompactPixelList}'s compact 16-bit and fallback 32-bit storage and bit-identical extraction
 * compatibility with {@link SourceExtractor}.
 */
public class CompactPixelListTest {

    /** 16-bit packed storage preserves coordinates and unsigned pixel values in [0, 65535]. */
    @Test
    public void compactShortStoragePreservesCoordinatesAndUnsignedValues() {
        int[] xs = {0, 123, 4096, 65535};
        int[] ys = {0, 456, 4168, 65535};
        int[] vals = {0, 1000, 32768, 65535};

        CompactPixelList list = CompactPixelList.copyOf(xs, ys, vals, xs.length);
        assertEquals(xs.length, list.size());
        assertFalse(list.isEmpty());

        for (int i = 0; i < xs.length; i++) {
            assertEquals(xs[i], list.xAt(i));
            assertEquals(ys[i], list.yAt(i));
            assertEquals(vals[i], list.valueAt(i));
            Pixel boxed = list.get(i);
            assertEquals(xs[i], boxed.x);
            assertEquals(ys[i], boxed.y);
            assertEquals(vals[i], boxed.value);
        }
    }

    /** Values or coordinates outside [0, 65535] transparently fall back to full 32-bit storage. */
    @Test
    public void fallsBackToIntStorageOutside16BitRange() {
        int[] xs = {-1, 70000, 10};
        int[] ys = {5, 12, 80000};
        int[] vals = {-32768, 100000, 42};

        CompactPixelList list = CompactPixelList.copyOf(xs, ys, vals, xs.length);
        assertEquals(3, list.size());
        for (int i = 0; i < xs.length; i++) {
            assertEquals(xs[i], list.xAt(i));
            assertEquals(ys[i], list.yAt(i));
            assertEquals(vals[i], list.valueAt(i));
            Pixel boxed = list.get(i);
            assertEquals(xs[i], boxed.x);
            assertEquals(ys[i], boxed.y);
            assertEquals(vals[i], boxed.value);
        }
    }

    /** Source extraction populates {@link CompactPixelList} footprints matching boxed {@link ArrayList} geometry. */
    @Test
    public void sourceExtractorProducesCompactRawPixelsMatchingBoxedAnalysis() {
        int width = 64;
        int height = 64;
        short[][] image = new short[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image[y][x] = (short) (-31768 + ((x + y) % 5));
            }
        }
        // Inject one elongated source.
        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                int intensity = 8000 - Math.abs(dx) * 800 - Math.abs(dy) * 1500;
                image[30 + dy][30 + dx] = (short) (-31768 + intensity);
            }
        }

        DetectionConfig config = new DetectionConfig();
        List<DetectedObject> objects = SourceExtractor.extractSources(image, 5.0, 4, config).objects;
        assertEquals(1, objects.size());
        DetectedObject compactObj = objects.get(0);
        assertTrue("Extracted rawPixels should use CompactPixelList", compactObj.rawPixels instanceof CompactPixelList);

        List<Pixel> boxedCopy = new ArrayList<>(compactObj.rawPixels);
        SourceExtractor.BackgroundMetrics bg = new SourceExtractor.BackgroundMetrics();
        bg.median = 1000.0;
        bg.sigma = 10.0;
        DetectedObject fromBoxed = SourceExtractor.analyzeShape(boxedCopy, bg, config);
        DetectedObject fromCompact = SourceExtractor.analyzeShape(compactObj.rawPixels, bg, config);

        assertEquals(fromBoxed.x, fromCompact.x, 0.0);
        assertEquals(fromBoxed.y, fromCompact.y, 0.0);
        assertEquals(fromBoxed.totalFlux, fromCompact.totalFlux, 0.0);
        assertEquals(fromBoxed.peakSigma, fromCompact.peakSigma, 0.0);
        assertEquals(fromBoxed.elongation, fromCompact.elongation, 0.0);
        assertEquals(fromBoxed.angle, fromCompact.angle, 0.0);
        assertEquals(fromBoxed.axisRatio, fromCompact.axisRatio, 0.0);
        assertEquals(fromBoxed.fillFactor, fromCompact.fillFactor, 0.0);
        assertEquals(fromBoxed.isStreak, fromCompact.isStreak);
    }
}
