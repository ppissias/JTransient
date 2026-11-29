package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.model.DetectedObject;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

import static io.github.ppissias.jtransient.core.FaintMoverSearch.*;

/** Owns one trail search's shared masks and exposure normalization, in native image coordinates. */
final class TrailedResiduals {
    private final Plan plan;
    private final int width;
    private final int height;
    private final boolean[] outside;
    private final boolean[] bad;
    private final double[][] spreads;
    private NativeWork nativeWork;

    /** Borrows the plan's frames and reference without changing them. */
    TrailedResiduals(Plan plan) {
        this.plan = plan;
        height = plan.input.masterStack.length;
        width = plan.input.masterStack[0].length;
        boolean[] fill = new boolean[width * height];
        var area = plan.input.dataArea;
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            for (int x = 0; x < width; x++) fill[y * width + x] = area != null && !area.contains(x, y);
        }
        for (var frame : plan.frames) {
            for (int y = 0; y < height; y++) {
                CancellationScope.check();
                short[] row = frame.pixelData[y];
                for (int x = 0; x < width; x++) fill[y * width + x] |= row[x] <= DataArea.FILL_THRESHOLD;
            }
        }
        outside = grow(fill, width, height, FILL_GROW);
        bad = grow(starCores(plan.input.masterStack, 0, 0, width, height, fill), width, height, STAR_CORE_GROW);
        for (int i = 0; i < bad.length; i++) bad[i] |= outside[i];
        spreads = new double[plan.frames.size()][];
    }

    /** Prepares each native plane once and retains only its spatially binned residuals. */
    TrailedCoarseSearch.Cube cube(long deadline) {
        int bin = plan.coarseBin;
        int cw = (width + bin - 1) / bin, ch = (height + bin - 1) / bin;
        byte[] coverage = new byte[cw * ch];
        byte[] centres = new byte[cw * ch];
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            for (int x = 0; x < width; x++) {
                int i = y * width + x, c = y / bin * cw + x / bin;
                if (!outside[i]) coverage[c] = 1;
                if (!bad[i]) centres[c] = 1;
            }
        }
        float[][] planes = new float[spreads.length][];
        float[] raw = new float[width * height];
        float[] scratch = new float[raw.length];
        float[] line = new float[Math.max(width, height)];
        float[] weights = boxWeights(bad, width, height, line);
        for (int k = 0; k < planes.length; k++) {
            CancellationScope.check();
            if (System.nanoTime() >= deadline) return null;
            read(k, 0, 0, width, height, raw);
            spreads[k] = residualSpread(raw, bad);
            prepare(k, 0, 0, width, height, raw, bad, scratch, weights, line, new BitSet());
            float[] plane = new float[cw * ch];
            float scale = 1f / (bin * bin);
            for (int y = 0; y < height; y++) {
                CancellationScope.check();
                for (int x = 0; x < width; x++) plane[y / bin * cw + x / bin] += raw[y * width + x] * scale;
            }
            planes[k] = plane;
        }
        return new TrailedCoarseSearch.Cube(planes, coverage, centres, cw, ch, bin, plan.minutes);
    }

    /** A candidate-local native plane and its support mask. Coordinates are in registered pixels. */
    static final class Patch {
        final float[] values;
        final boolean[] bad;
        final int side;
        int x;
        int y;

        /** Allocates one reusable native patch for an exposure. */
        Patch(int side) {
            this.side = side;
            this.values = new float[side * side];
            this.bad = new boolean[values.length];
        }

        /** Returns a native residual at the nearest pixel, or NaN outside usable data. */
        float sample(double px, double py) {
            int u = (int) Math.round(px) - x, v = (int) Math.round(py) - y;
            if (u < 0 || v < 0 || u >= side || v >= side || bad[v * side + u]) return Float.NaN;
            return values[v * side + u];
        }
    }

    /** Reused native preparation and output buffers for one candidate at a time. */
    private record NativeWork(Patch[] patches, int radius, int halo, int side, float[] raw, boolean[] mask,
                              float[] scratch, float[] weights, float[] line, BitSet streak) { }

    /** Allocates the fixed-size candidate workspace once; a subsequent candidate overwrites it. */
    Patch[] preparePatches(double x, double y, double vx, double vy, int radius) {
        if (nativeWork == null) {
            int halo = BACKGROUND_BOX / 2 + plan.kernel.length / 2;
            int side = 2 * (radius + halo) + 1, length = side * side;
            Patch[] patches = new Patch[plan.frames.size()];
            for (int k = 0; k < patches.length; k++) patches[k] = new Patch(2 * radius + 1);
            nativeWork = new NativeWork(patches, radius, halo, side, new float[length], new boolean[length],
                    new float[length], new float[length], new float[side], new BitSet());
        }
        for (int k = 0; k < nativeWork.patches.length; k++) {
            CancellationScope.check();
            patch(k, x + vx * plan.minutes[k], y + vy * plan.minutes[k], nativeWork);
        }
        return nativeWork.patches;
    }

    /** Rebuilds a small native region with the same normalization and spatial-filter support as the cube. */
    private void patch(int frame, double cx, double cy, NativeWork work) {
        int halo = work.halo, side = work.side, radius = work.radius;
        int x0 = (int) Math.round(cx) - radius - halo, y0 = (int) Math.round(cy) - radius - halo;
        float[] raw = work.raw;
        boolean[] mask = work.mask;
        Arrays.fill(raw, 0f);
        Arrays.fill(mask, true);
        int start = Math.max(0, x0), end = Math.min(width, x0 + side);
        if (start < end) {
            for (int y = Math.max(0, y0); y < Math.min(height, y0 + side); y++) {
                System.arraycopy(bad, y * width + start, mask, (y - y0) * side + start - x0, end - start);
            }
        }
        read(frame, x0, y0, side, side, raw);
        work.streak.clear();
        boxWeights(mask, side, side, work.line, work.weights);
        prepare(frame, x0, y0, side, side, raw, mask, work.scratch, work.weights, work.line, work.streak);
        Patch patch = work.patches[frame];
        int inner = patch.side;
        patch.x = x0 + halo;
        patch.y = y0 + halo;
        for (int y = 0; y < inner; y++) {
            int row = (y + halo) * side + halo;
            System.arraycopy(raw, row, patch.values, y * inner, inner);
            for (int x = 0; x < inner; x++) patch.bad[y * inner + x] = mask[row + x] || work.streak.get(row + x);
        }
    }

    /** Writes raw frame-minus-reference residuals in ADU into the caller's array. */
    private void read(int frame, int x0, int y0, int w, int h, float[] raw) {
        short[][] image = plan.frames.get(frame).pixelData;
        for (int y = 0; y < h; y++) {
            CancellationScope.check();
            int yy = y + y0;
            if (yy < 0 || yy >= height) continue;
            short[] ref = plan.input.masterStack[yy], current = image[yy];
            for (int xx = Math.max(0, x0); xx < Math.min(x0 + w, width); xx++) {
                raw[y * w + xx - x0] = current[xx] - ref[xx];
            }
        }
    }

    /** Normalizes, applies the exposure's streak veto, and PSF-filters an owned rectangle. */
    private void prepare(int frame, int x, int y, int w, int h, float[] raw, boolean[] mask, float[] scratch,
                         float[] weights, float[] line, BitSet streak) {
        double[] scale = spreads[frame];
        normalise(raw, mask, w, h, scratch, weights, line, scale[0], scale[1]);
        int index = plan.frameIndex[frame];
        var streaks = plan.input.streaks;
        List<DetectedObject> veto = streaks != null && index < streaks.size()
                ? streaks.get(index) : null;
        if (veto != null && !veto.isEmpty()) maskStreaks(raw, veto, x, y, w, h, plan.fwhm * STREAK_MASK_FWHM, streak);
        filter(raw, w, h, plan.kernel, scratch);
    }
}
