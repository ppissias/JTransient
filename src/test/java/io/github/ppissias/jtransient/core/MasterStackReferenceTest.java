package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.WorkerPool;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * Pins the median and maximum master stacks to the plain per-pixel definitions they replace: sort the pixel's values
 * from every frame and take the lower median, or take the largest. Covers odd and even frame counts, one and two
 * frames, widths that are not a multiple of either stack's column strip, constant columns, ties and both ends of the
 * 16-bit range.
 */
public class MasterStackReferenceTest {

    /** Random frames, with ties, constant columns and the extreme values, give the reference stacks exactly. */
    @Test
    public void stacksEqualTheSortedAndMaximumReference() {
        Random random = new Random(42);
        for (int numFrames : new int[]{1, 2, 3, 4, 7, 28, 33, 48, 115}) {
            for (int width : new int[]{1, 127, 128, 129, 300, 2100}) {
                List<ImageFrame> frames = frames(random, numFrames, width, 5);
                short[][] median;
                short[][] maximum;
                try (var pool = new WorkerPool(3); var scope = pool.open()) {
                    pool.limitWork(3, 1);
                    median = MasterMapGenerator.createMedianMasterStack(frames);
                    maximum = MasterMapGenerator.createMaximumMasterStack(frames);
                }
                for (int y = 0; y < 5; y++) {
                    String where = numFrames + " frames, width " + width + ", row " + y;
                    assertArrayEquals(where, referenceRow(frames, y, true), median[y]);
                    assertArrayEquals(where, referenceRow(frames, y, false), maximum[y]);
                }
            }
        }
    }

    /** Selection returns the value a sort would put at each index, and leaves the values outside its range alone. */
    @Test
    public void selectionMatchesSortingAtEveryIndex() {
        Random random = new Random(3);
        for (int n = 1; n <= 40; n++) {
            for (int trial = 0; trial < 20; trial++) {
                int[] values = new int[n];
                int range = trial % 3 == 0 ? 2 : 65536;
                for (int i = 0; i < n; i++) values[i] = random.nextInt(range);
                int[] sorted = values.clone();
                Arrays.sort(sorted);
                for (int k = 0; k < n; k++) {
                    int[] padded = new int[n + 4];
                    Arrays.fill(padded, -7);
                    System.arraycopy(values, 0, padded, 2, n);
                    assertEquals(sorted[k], MasterMapGenerator.selectInPlace(padded, 2, n, k));
                    for (int outside : new int[]{0, 1, n + 2, n + 3}) assertEquals(-7, padded[outside]);
                }
            }
        }
    }

    private static List<ImageFrame> frames(Random random, int numFrames, int width, int height) {
        List<ImageFrame> frames = new ArrayList<>();
        for (int i = 0; i < numFrames; i++) {
            short[][] pixels = new short[height][width];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int kind = (x + y) % 5;
                    int shifted = switch (kind) {
                        case 0 -> 1000;                                     // constant column
                        case 1 -> random.nextInt(4);                        // many ties
                        case 2 -> random.nextBoolean() ? 0 : 65535;         // both ends of the range
                        default -> random.nextInt(65536);
                    };
                    pixels[y][x] = PixelEncoding.fromShiftedPositiveInt(shifted);
                }
            }
            frames.add(new ImageFrame(i, "frame-" + i, pixels, -1, -1));
        }
        return frames;
    }

    private static short[] referenceRow(List<ImageFrame> frames, int y, boolean median) {
        int width = frames.get(0).pixelData[0].length;
        short[] row = new short[width];
        for (int x = 0; x < width; x++) {
            int[] values = new int[frames.size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = PixelEncoding.toShiftedPositiveInt(frames.get(i).pixelData[y][x]);
            }
            Arrays.sort(values);
            row[x] = PixelEncoding.fromShiftedPositiveInt(median ? values[(values.length - 1) / 2] : values[values.length - 1]);
        }
        return row;
    }
}
