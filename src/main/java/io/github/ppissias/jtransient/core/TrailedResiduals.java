package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.WorkerPool;
import io.github.ppissias.jtransient.model.DetectedObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.ppissias.jtransient.core.FaintMoverSearch.*;

/** Owns one trail search's shared masks and exposure normalization, in native image coordinates. */
final class TrailedResiduals {
    private final Plan plan;
    private final int width;
    private final int height;
    private final boolean[] bad;
    private final double[][] spreads;
    /** Binned coarse masks built while {@code outside} is local and cleared once handed to the cube. */
    private byte[] coverage;
    private byte[] centres;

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
        for (int k = 0; k < plan.frames.size(); k++) {
            short[][] pixels = plan.framePixels(k);
            for (int y = 0; y < height; y++) {
                CancellationScope.check();
                short[] row = pixels[y];
                for (int x = 0; x < width; x++) fill[y * width + x] |= row[x] <= DataArea.FILL_THRESHOLD;
            }
        }
        boolean[] outside = grow(fill, width, height, FILL_GROW);
        bad = grow(starCores(plan.input.masterStack, 0, 0, width, height, fill), width, height, STAR_CORE_GROW);
        for (int i = 0; i < bad.length; i++) bad[i] |= outside[i];
        int bin = plan.coarseBin;
        int cw = (width + bin - 1) / bin, ch = (height + bin - 1) / bin;
        coverage = new byte[cw * ch];
        centres = new byte[cw * ch];
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            for (int x = 0; x < width; x++) {
                int i = y * width + x, c = y / bin * cw + x / bin;
                if (!outside[i]) coverage[c] = 1;
                if (!bad[i]) centres[c] = 1;
            }
        }
        spreads = new double[plan.frames.size()][];
    }

    /** Prepares each native plane once in parallel within heap limits and retains only its spatially binned residuals. */
    TrailedCoarseSearch.Cube cube(long startedNanos, long limitNanos) throws ExecutionException {
        int bin = plan.coarseBin;
        int cw = (width + bin - 1) / bin, ch = (height + bin - 1) / bin;
        byte[] cubeCoverage = coverage;
        byte[] cubeCentres = centres;
        coverage = null;
        centres = null;
        int frameCount = spreads.length;
        float[][] planes = new float[frameCount][];
        float[] weights = boxWeights(bad, width, height, new float[Math.max(width, height)]);
        long cubeBytes = (long) cw * ch * frameCount * Float.BYTES;
        long reservedBytes = cubeBytes + plan.trailOpenClHostBytes;
        long scratchBytes = 8L * width * height + 4L * Math.max(width, height) + 65_536L;
        int plannedWorkers = Math.max(1, plan.trailPrepWorkers);
        int workers = Math.min(plannedWorkers, Math.max(1, WorkerPool.scratchParallelism(frameCount, scratchBytes, reservedBytes)));
        AtomicBoolean timedOut = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger prepared = new java.util.concurrent.atomic.AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>(workers);
        for (int worker = 0; worker < workers; worker++) {
            int from = worker * frameCount / workers;
            int to = (worker + 1) * frameCount / workers;
            if (from >= to) continue;
            tasks.add(() -> {
                float[] raw = new float[width * height];
                float[] scratch = new float[raw.length];
                float[] line = new float[Math.max(width, height)];
                BitSet streak = new BitSet();
                float scale = 1f / (bin * bin);
                for (int k = from; k < to; k++) {
                    CancellationScope.check();
                    if (timedOut.get() || TrailedMoverSearch.pastLimit(startedNanos, limitNanos)) {
                        timedOut.set(true);
                        return null;
                    }
                    read(k, 0, 0, width, height, raw);
                    spreads[k] = residualSpread(raw, bad);
                    streak.clear();
                    prepare(k, 0, 0, width, height, raw, bad, scratch, weights, line, streak);
                    float[] plane = new float[cw * ch];
                    for (int y = 0; y < height; y++) {
                        CancellationScope.check();
                        int dstRow = (y / bin) * cw;
                        int srcRow = y * width;
                        for (int x = 0; x < width; x++) plane[dstRow + x / bin] += raw[srcRow + x] * scale;
                    }
                    planes[k] = plane;
                    TrailedMoverSearch.preparationPicture(plan, k, prepared.incrementAndGet());
                }
                return null;
            });
        }
        WorkerPool.invokeAllWithScratch(tasks, scratchBytes, reservedBytes);
        if (timedOut.get()) return null;
        return new TrailedCoarseSearch.Cube(planes, cubeCoverage, cubeCentres, cw, ch, bin, plan.minutes);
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

    /** Worker-owned native preparation and output buffers reused across candidates on one thread. */
    static final class NativeWork {
        final Patch[] patches;
        final int radius;
        final int halo;
        final int side;
        final float[] raw;
        final boolean[] mask;
        final float[] scratch;
        final float[] weights;
        final float[] line;
        final BitSet streak;
        final double[] values;

        /** Allocates private workspace for one worker's candidate refinement. */
        NativeWork(int frameCount, int radius, int halo) {
            this.radius = radius;
            this.halo = halo;
            this.side = 2 * (radius + halo) + 1;
            int length = side * side;
            this.patches = new Patch[frameCount];
            for (int k = 0; k < frameCount; k++) patches[k] = new Patch(2 * radius + 1);
            this.raw = new float[length];
            this.mask = new boolean[length];
            this.scratch = new float[length];
            this.weights = new float[length];
            this.line = new float[side];
            this.streak = new BitSet();
            this.values = new double[frameCount];
        }
    }

    /** Creates one worker-local native refinement workspace of the requested inner radius. */
    NativeWork createNativeWork(int radius) {
        int halo = BACKGROUND_BOX / 2 + plan.kernel.length / 2;
        return new NativeWork(plan.frames.size(), radius, halo);
    }

    /** Estimates private heap bytes needed by one {@link NativeWork} of this inner radius. */
    long nativeWorkBytes(int radius) {
        int halo = BACKGROUND_BOX / 2 + plan.kernel.length / 2;
        long innerSide = 2L * radius + 1;
        long side = 2L * (radius + halo) + 1;
        return plan.frames.size() * innerSide * innerSide * 5L + side * side * 13L + 65_536L;
    }

    /** Fills the caller's worker-local native patches along one provisional trajectory. */
    Patch[] preparePatches(double x, double y, double vx, double vy, NativeWork work) {
        for (int k = 0; k < work.patches.length; k++) {
            CancellationScope.check();
            patch(k, x + vx * plan.minutes[k], y + vy * plan.minutes[k], work);
        }
        return work.patches;
    }

    /**
     * Prepares one bounded native residual rectangle at {@code (ox, oy, w, h)} for diagnostic replay.
     * Pixels outside the image are written as {@code Float.NaN}.
     */
    float[] prepareResidualRectangle(int frame, int ox, int oy, int w, int h) {
        int halo = BACKGROUND_BOX / 2 + plan.kernel.length / 2;
        int pw = w + 2 * halo;
        int ph = h + 2 * halo;
        int x0 = ox - halo;
        int y0 = oy - halo;
        int len = pw * ph;
        float[] raw = new float[len];
        boolean[] mask = new boolean[len];
        Arrays.fill(mask, true);
        int start = Math.max(0, x0), end = Math.min(width, x0 + pw);
        if (start < end) {
            for (int y = Math.max(0, y0); y < Math.min(height, y0 + ph); y++) {
                System.arraycopy(bad, y * width + start, mask, (y - y0) * pw + start - x0, end - start);
            }
        }
        read(frame, x0, y0, pw, ph, raw);
        float[] scratch = new float[len];
        float[] weights = new float[len];
        float[] line = new float[Math.max(pw, ph)];
        BitSet streak = new BitSet();
        boxWeights(mask, pw, ph, line, weights);
        prepare(frame, x0, y0, pw, ph, raw, mask, scratch, weights, line, streak);
        float[] out = new float[w * h];
        Arrays.fill(out, Float.NaN);
        for (int row = 0; row < h; row++) {
            int gy = oy + row;
            if (gy < 0 || gy >= height) continue;
            int srcRow = (row + halo) * pw + halo;
            int dstRow = row * w;
            int fromX = Math.max(0, -ox);
            int toX = Math.min(w, width - ox);
            if (fromX < toX) {
                System.arraycopy(raw, srcRow + fromX, out, dstRow + fromX, toX - fromX);
            }
        }
        return out;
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
        int rowStart = Math.max(0, y0);
        int rowEnd = Math.min(height, y0 + h);
        if (rowStart >= rowEnd) {
            return;
        }
        short[][] rows = (rowStart == 0 && rowEnd == height)
                ? plan.framePixels(frame)
                : plan.frameRows(frame, rowStart, rowEnd - rowStart);
        int colStart = Math.max(0, x0);
        int colEnd = Math.min(x0 + w, width);
        for (int yy = rowStart; yy < rowEnd; yy++) {
            CancellationScope.check();
            int y = yy - y0;
            short[] ref = plan.input.masterStack[yy];
            short[] current = rows[yy - rowStart];
            int dstBase = y * w - x0;
            for (int xx = colStart; xx < colEnd; xx++) {
                raw[dstBase + xx] = current[xx] - ref[xx];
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
