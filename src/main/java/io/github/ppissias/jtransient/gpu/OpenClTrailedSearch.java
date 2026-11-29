package io.github.ppissias.jtransient.gpu;

import io.github.ppissias.jtransient.core.CoarseBackendException;
import io.github.ppissias.jtransient.core.CoarseControl;
import io.github.ppissias.jtransient.core.TrailedCoarseSearch;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.DiagnosticContext;
import org.jocl.CLException;
import org.jocl.Pointer;
import org.jocl.cl_command_queue;
import org.jocl.cl_event;
import org.jocl.cl_kernel;
import org.jocl.cl_mem;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

import static org.jocl.CL.*;

/**
 * Shares a device-resident exposure cube (1–4 buffers with uncovered pixels encoded as {@code NaN}), Morton-blocked
 * shift tables and bounding boxes, precomputed line parameters, and reusable tile scratch buffers across the
 * experimental trail search.
 */
final class OpenClTrailedSearch implements TrailedCoarseSearch {
    private static final int WGX = 32;
    private static final int WGY = 8;
    private static final int MB = 16;
    private static final int MAX_BATCH_BLOCKS = 16; // 16 * 16 = 256 motions per batch
    private static final long MAX_STACKS_BYTES = 32L << 20;
    private static final long MAX_RESIDENT_TABLE_BYTES = 256L << 20;
    private static final int UPLOAD_BUFFER_BYTES = 4 << 20;
    private static final int SYNC_MOTIONS_STRIDE = 2048;

    private final OpenClContextManager context;
    private final Cube cube;
    private final double[][] velocities;
    private final int[] origMotion;
    private final double fwhm;
    private final boolean shortShifts;
    private final int shiftPairBytes;
    private final int totalBlocks;
    private final cl_mem[] frames;
    private final int planesPerBank;
    private final long availableWorkBytes;
    private final boolean residentTables;
    private final int tableChunkBlocks;
    private OpenClContextManager.TrailedKernels kernels;
    private cl_mem linesMem;
    private cl_mem origMotionMem;
    private cl_mem shiftsMem;
    private cl_mem boxesMem;
    private ByteBuffer shiftStaging;
    private ByteBuffer boxStaging;

    // Reusable per-tile buffers; grown lazily and released in close().
    private cl_mem stacksBuf;
    private long stacksCapacityBytes;
    private cl_mem bestBuf;
    private cl_mem motionBuf;
    private int pixelCapacity;

    /** Uploads the shared cube once. A device with insufficient room gets the Java fallback. */
    OpenClTrailedSearch(OpenClContextManager context, Cube cube, double[][] velocities, double exposure, double fwhm)
            throws CoarseBackendException {
        this(context, cube, velocities, exposure, fwhm, context.device().maxMemAllocBytes());
    }

    /** Opens a resident search with an optional smaller per-bank cap for parity and memory tests. */
    OpenClTrailedSearch(OpenClContextManager context, Cube cube, double[][] velocities, double exposure, double fwhm,
                        long maxBankBytes) throws CoarseBackendException {
        this.context = context;
        this.cube = cube;
        this.velocities = velocities;
        this.fwhm = fwhm;

        int n = cube.planes().length;
        int mCount = velocities.length;
        this.totalBlocks = mCount == 0 ? 0 : (mCount + MB - 1) / MB;
        long deviceMaxAlloc = context.device().maxMemAllocBytes();
        long budget = (long) (context.device().globalMemBytes() * OpenClMemoryPlan.MAX_VRAM_FRACTION);
        long planeBytes = (long) cube.width() * cube.height() * Float.BYTES;
        long cubeBytes = planeBytes * n;
        long linesBytes = 4L * Math.max(1, mCount) * Float.BYTES;
        long origBytes = (long) Math.max(1, mCount) * Integer.BYTES;

        long bankCap = Math.min(maxBankBytes, deviceMaxAlloc);
        if (planeBytes > bankCap) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "One trail exposure plane exceeds this OpenCL device's allocation limit");
        }
        int limit = (int) Math.min(n, bankCap / planeBytes);
        int banks = 1 + (n - 1) / limit;
        if (banks > OpenClMemoryPlan.MAX_BANKS) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "The shared trail cube needs " + banks + " OpenCL buffers (limit " + OpenClMemoryPlan.MAX_BANKS + ")");
        }
        if (linesBytes > deviceMaxAlloc || origBytes > deviceMaxAlloc) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "Trail search metadata exceeds this OpenCL device's allocation limit");
        }

        int maxAbsShift = maxAbsShift(velocities, cube.minutes(), cube.bin());
        this.shortShifts = maxAbsShift <= Short.MAX_VALUE;
        this.shiftPairBytes = shortShifts ? 2 * Short.BYTES : 2 * Integer.BYTES;
        long shiftBlockBytes = (long) n * MB * shiftPairBytes;
        long boxBlockBytes = (long) n * 4L * Integer.BYTES;
        long allShiftBytes = Math.max(shiftPairBytes, (long) Math.max(1, totalBlocks) * shiftBlockBytes);
        long allBoxBytes = Math.max(16L, (long) Math.max(1, totalBlocks) * boxBlockBytes);

        long minWorkBytes = 8L << 20;
        long staticWithoutTables = cubeBytes + linesBytes + origBytes;
        if (staticWithoutTables + minWorkBytes > budget) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "The shared trail cube exceeds this OpenCL device's memory budget");
        }

        long remaining = budget - staticWithoutTables;
        long allTableBytes = allShiftBytes + allBoxBytes;
        boolean canKeepAll = totalBlocks > 0
                && allShiftBytes <= deviceMaxAlloc
                && allBoxBytes <= deviceMaxAlloc
                && allTableBytes <= MAX_RESIDENT_TABLE_BYTES
                && allTableBytes + Math.min(MAX_STACKS_BYTES, remaining / 2) <= remaining;
        if (canKeepAll) {
            this.residentTables = true;
            this.tableChunkBlocks = totalBlocks;
        } else {
            this.residentTables = false;
            long perBlock = shiftBlockBytes + boxBlockBytes;
            long maxChunkBytes = Math.min(Math.min(deviceMaxAlloc, 16L << 20), Math.max(perBlock, remaining / 4));
            int chunk = perBlock <= 0 ? 1 : (int) Math.max(1L, Math.min(Math.max(1, totalBlocks), maxChunkBytes / perBlock));
            this.tableChunkBlocks = chunk;
        }
        long shiftBufBytes = Math.max(shiftPairBytes, (long) Math.max(1, tableChunkBlocks) * shiftBlockBytes);
        long boxBufBytes = Math.max(16L, (long) Math.max(1, tableChunkBlocks) * boxBlockBytes);
        if (shiftBufBytes > deviceMaxAlloc || boxBufBytes > deviceMaxAlloc
                || staticWithoutTables + shiftBufBytes + boxBufBytes + minWorkBytes > budget) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "The shared trail cube and shift tables exceed this OpenCL device's memory budget");
        }
        this.availableWorkBytes = budget - staticWithoutTables - shiftBufBytes - boxBufBytes;
        this.planesPerBank = 1 + (n - 1) / banks;
        this.frames = new cl_mem[banks];
        this.origMotion = computeMortonPermutation(velocities);

        context.lock().lock();
        try {
            if (context.isInvalidated()) {
                throw new CoarseBackendException(CoarseBackendException.Kind.DEVICE_LOST,
                        "OpenCL context was previously invalidated.");
            }
            kernels = context.trailedKernels(banks, shortShifts);
            linesMem = uploadLines(exposure);
            origMotionMem = clCreateBuffer(context.context(), CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                    origBytes, Pointer.to(mCount == 0 ? new int[]{0} : origMotion), null);
            shiftsMem = clCreateBuffer(context.context(), CL_MEM_READ_ONLY, shiftBufBytes, null, null);
            boxesMem = clCreateBuffer(context.context(), CL_MEM_READ_ONLY, boxBufBytes, null, null);
            if (residentTables) {
                uploadTableRange(0, totalBlocks);
            } else {
                shiftStaging = ByteBuffer.allocateDirect((int) shiftBufBytes).order(ByteOrder.nativeOrder());
                boxStaging = ByteBuffer.allocateDirect((int) boxBufBytes).order(ByteOrder.nativeOrder());
            }
            uploadFrames(planeBytes);
            DiagnosticContext.printf("DEBUG: OpenCL trail cube -> %d resident buffers, %d bytes of exposure pixels (%s, %s shifts, %s)%n",
                    banks, cubeBytes, kernels.hasBlocked() ? "blocked" : "simple",
                    shortShifts ? "16-bit" : "32-bit", residentTables ? "resident" : "chunked=" + tableChunkBlocks);
        } catch (CLException failure) {
            close();
            CoarseBackendException.Kind kind = OpenClCoarseSearch.classifyLaunchFailure(failure);
            if (kind == CoarseBackendException.Kind.DEVICE_LOST) {
                context.invalidate();
            }
            throw new CoarseBackendException(kind, "Could not open the OpenCL trail search: "
                    + failure.getMessage(), failure);
        } catch (CoarseBackendException failure) {
            close();
            throw failure;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            context.lock().unlock();
        }
    }

    /** Orders motions along a 2D Morton curve in velocity space so MB=8 blocks share tight local-memory windows. */
    private static int[] computeMortonPermutation(double[][] velocities) {
        int mCount = velocities.length;
        if (mCount == 0) return new int[0];
        double minVx = Double.POSITIVE_INFINITY, maxVx = Double.NEGATIVE_INFINITY;
        double minVy = Double.POSITIVE_INFINITY, maxVy = Double.NEGATIVE_INFINITY;
        for (double[] v : velocities) {
            if (v[0] < minVx) minVx = v[0];
            if (v[0] > maxVx) maxVx = v[0];
            if (v[1] < minVy) minVy = v[1];
            if (v[1] > maxVy) maxVy = v[1];
        }
        double spanX = Math.max(1e-9, maxVx - minVx);
        double spanY = Math.max(1e-9, maxVy - minVy);
        Integer[] order = new Integer[mCount];
        long[] keys = new long[mCount];
        for (int m = 0; m < mCount; m++) {
            order[m] = m;
            int qx = Math.min(65535, Math.max(0, (int) Math.round((velocities[m][0] - minVx) / spanX * 65535.0)));
            int qy = Math.min(65535, Math.max(0, (int) Math.round((velocities[m][1] - minVy) / spanY * 65535.0)));
            keys[m] = (morton16(qx, qy) << 32) | (m & 0xFFFF_FFFFL);
        }
        Arrays.sort(order, (a, b) -> Long.compareUnsigned(keys[a], keys[b]));
        int[] perm = new int[mCount];
        for (int i = 0; i < mCount; i++) perm[i] = order[i];
        return perm;
    }

    private static long morton16(int x, int y) {
        return part1By1(x) | (part1By1(y) << 1);
    }

    private static long part1By1(int v) {
        long x = v & 0xFFFFL;
        x = (x | (x << 8)) & 0x00FF00FFL;
        x = (x | (x << 4)) & 0x0F0F0F0FL;
        x = (x | (x << 2)) & 0x33333333L;
        x = (x | (x << 1)) & 0x55555555L;
        return x;
    }

    /** Upper bound on integer coarse shifts so 16-bit vs 32-bit shift packing is exact. */
    private static int maxAbsShift(double[][] velocities, double[] minutes, int bin) {
        double maxSpeed = 0;
        for (double[] v : velocities) {
            maxSpeed = Math.max(maxSpeed, Math.max(Math.abs(v[0]), Math.abs(v[1])));
        }
        double maxAbsMin = 0;
        for (double t : minutes) {
            maxAbsMin = Math.max(maxAbsMin, Math.abs(t));
        }
        double bound = Math.ceil(maxSpeed * maxAbsMin / bin) + 1.0;
        return bound >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) bound;
    }

    /** Precomputes and uploads all trial line-filter descriptors in Morton order once per search. */
    private cl_mem uploadLines(double exposure) {
        int mCount = Math.max(1, velocities.length);
        float[] lines = new float[4 * mCount];
        for (int p = 0; p < velocities.length; p++) {
            double[] v = velocities[origMotion[p]];
            Line line = Line.of(v[0], v[1], exposure, fwhm, cube.bin());
            int i = 4 * p;
            lines[i] = line.dx();
            lines[i + 1] = line.dy();
            lines[i + 2] = line.taps();
            lines[i + 3] = line.scale();
        }
        return clCreateBuffer(context.context(), CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                (long) lines.length * Float.BYTES, Pointer.to(lines), null);
    }

    /** Packs and uploads block-transposed shifts and bounding boxes for {@code [fromBlock .. fromBlock + blockCount)}. */
    private void uploadTableRange(int fromBlock, int blockCount) {
        int n = cube.planes().length;
        long shiftBlockBytes = (long) n * MB * shiftPairBytes;
        long boxBlockBytes = (long) n * 4L * Integer.BYTES;
        int sliceBlocks = residentTables
                ? Math.max(1, (int) Math.min(blockCount, Math.max(1L, UPLOAD_BUFFER_BYTES / Math.max(1L, shiftBlockBytes))))
                : blockCount;
        ByteBuffer sBuf = residentTables
                ? ByteBuffer.allocateDirect((int) (sliceBlocks * shiftBlockBytes)).order(ByteOrder.nativeOrder())
                : shiftStaging;
        ByteBuffer bBuf = residentTables
                ? ByteBuffer.allocateDirect((int) (sliceBlocks * boxBlockBytes)).order(ByteOrder.nativeOrder())
                : boxStaging;
        cl_command_queue queue = context.queue();
        double[] minutes = cube.minutes();
        int bin = cube.bin();
        int[] sx = new int[MB];
        int[] sy = new int[MB];
        for (int off = 0; off < blockCount; off += sliceBlocks) {
            CancellationScope.check();
            int len = Math.min(sliceBlocks, blockCount - off);
            sBuf.clear();
            bBuf.clear();
            for (int b = 0; b < len; b++) {
                int blk = fromBlock + off + b;
                int mBase = blk * MB;
                int nm = Math.min(MB, velocities.length - mBase);
                for (int k = 0; k < n; k++) {
                    double dt = minutes[k] / bin;
                    int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
                    int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
                    for (int j = 0; j < nm; j++) {
                        double[] v = velocities[origMotion[mBase + j]];
                        int dx = (int) Math.round(v[0] * dt);
                        int dy = (int) Math.round(v[1] * dt);
                        sx[j] = dx;
                        sy[j] = dy;
                        if (dx < minX) minX = dx;
                        if (dx > maxX) maxX = dx;
                        if (dy < minY) minY = dy;
                        if (dy > maxY) maxY = dy;
                    }
                    for (int j = 0; j < MB; j++) {
                        int dx = j < nm ? sx[j] : sx[0];
                        int dy = j < nm ? sy[j] : sy[0];
                        if (shortShifts) {
                            sBuf.putShort((short) dx);
                            sBuf.putShort((short) dy);
                        } else {
                            sBuf.putInt(dx);
                            sBuf.putInt(dy);
                        }
                    }
                    bBuf.putInt(minX);
                    bBuf.putInt(minY);
                    bBuf.putInt(maxX - minX);
                    bBuf.putInt(maxY - minY);
                }
            }
            sBuf.flip();
            bBuf.flip();
            long sDst = residentTables ? (long) (fromBlock + off) * shiftBlockBytes : 0L;
            long bDst = residentTables ? (long) (fromBlock + off) * boxBlockBytes : 0L;
            clEnqueueWriteBuffer(queue, shiftsMem, CL_TRUE, sDst, (long) len * shiftBlockBytes, Pointer.to(sBuf), 0, null, null);
            clEnqueueWriteBuffer(queue, boxesMem, CL_TRUE, bDst, (long) len * boxBlockBytes, Pointer.to(bBuf), 0, null, null);
        }
    }

    /** Allocates resident banks and uploads each plane once, encoding uncovered pixels as {@code NaN}. */
    private void uploadFrames(long planeBytes) {
        int pixels = cube.width() * cube.height();
        byte[] coverage = cube.coverage();
        ByteBuffer staging = ByteBuffer.allocateDirect((int) planeBytes).order(ByteOrder.nativeOrder());
        FloatBuffer view = staging.asFloatBuffer();
        float[] masked = new float[pixels];
        for (int b = 0; b < frames.length; b++) {
            CancellationScope.check();
            int start = b * planesPerBank;
            int count = Math.min(planesPerBank, cube.planes().length - start);
            frames[b] = clCreateBuffer(context.context(), CL_MEM_READ_ONLY, planeBytes * count, null, null);
            for (int i = 0; i < count; i++) {
                CancellationScope.check();
                float[] src = cube.planes()[start + i];
                for (int p = 0; p < pixels; p++) {
                    masked[p] = coverage[p] != 0 ? src[p] : Float.NaN;
                }
                view.clear();
                view.put(masked, 0, pixels);
                clEnqueueWriteBuffer(context.queue(), frames[b], CL_TRUE, planeBytes * i, planeBytes,
                        Pointer.to(staging), 0, null, null);
            }
        }
    }

    /** Returns a buffer for a kernel argument, aliasing the first bank for slots compiled out. */
    private cl_mem bank(int index) {
        return index < frames.length ? frames[index] : frames[0];
    }

    /** Ensures reusable tile buffers fit the current tile and batch size. Caller holds {@code context.lock()}. */
    private void ensureTileBuffers(long stacksBytes, int pixels) {
        if (stacksBuf == null || stacksCapacityBytes < stacksBytes) {
            if (stacksBuf != null) {
                clReleaseMemObject(stacksBuf);
                stacksBuf = null;
                stacksCapacityBytes = 0L;
            }
            stacksBuf = clCreateBuffer(context.context(), CL_MEM_READ_WRITE, stacksBytes, null, null);
            stacksCapacityBytes = stacksBytes;
        }
        if (bestBuf == null || pixelCapacity < pixels) {
            if (bestBuf != null) {
                clReleaseMemObject(bestBuf);
                bestBuf = null;
            }
            if (motionBuf != null) {
                clReleaseMemObject(motionBuf);
                motionBuf = null;
            }
            pixelCapacity = 0;
            bestBuf = clCreateBuffer(context.context(), CL_MEM_READ_WRITE, (long) pixels * Float.BYTES, null, null);
            motionBuf = clCreateBuffer(context.context(), CL_MEM_READ_WRITE, (long) pixels * Integer.BYTES, null, null);
            pixelCapacity = pixels;
        }
    }

    /** Scores one tile using Morton-blocked local-memory stacking and reusable tile device buffers. */
    @Override public boolean search(Tile tile, CoarseControl control) throws CoarseBackendException {
        if (velocities.length == 0 || tile.width() <= 0 || tile.height() <= 0) {
            return true;
        }
        try {
            while (!context.lock().tryLock(20, TimeUnit.MILLISECONDS)) {
                control.checkCancelled();
                if (control.pastDeadline()) return false;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Interrupted waiting for trail search device");
        }
        cl_event pendingSync = null;
        try {
            if (context.isInvalidated()) {
                throw new CoarseBackendException(CoarseBackendException.Kind.DEVICE_LOST,
                        "GPU stopped responding; finished on CPU");
            }
            control.checkCancelled();
            if (control.pastDeadline()) return false;

            int n = cube.planes().length, size = tile.width() * tile.height();
            int pad = TrailedCoarseSearch.padding(fwhm, cube.bin());
            int stride = tile.width() + 2 * pad;
            int rows = tile.height() + 2 * pad;
            int area = stride * rows;
            long outputBytes = (long) size * (Float.BYTES + Integer.BYTES);
            long stacksLimit = Math.min(MAX_STACKS_BYTES,
                    Math.min(context.device().maxMemAllocBytes(), Math.max((long) area * MB * Float.BYTES, availableWorkBytes - outputBytes)));
            long blockStackBytes = (long) area * MB * Float.BYTES;
            int batchBlocks = (int) Math.max(1L, Math.min(MAX_BATCH_BLOCKS,
                    Math.min(totalBlocks, Math.min(tableChunkBlocks, stacksLimit / blockStackBytes))));
            int batchMotions = Math.min(velocities.length, batchBlocks * MB);
            ensureTileBuffers((long) area * batchMotions * Float.BYTES, size);

            cl_command_queue queue = context.queue();
            clEnqueueFillBuffer(queue, bestBuf, Pointer.to(new float[]{Float.NEGATIVE_INFINITY}), Float.BYTES, 0,
                    (long) size * Float.BYTES, 0, null, null);
            clEnqueueFillBuffer(queue, motionBuf, Pointer.to(new int[]{0}), Integer.BYTES, 0,
                    (long) size * Integer.BYTES, 0, null, null);

            boolean useBlocked = kernels.hasBlocked();
            cl_kernel filter = kernels.linePeaks;
            setArgs(filter, stacksBuf, linesMem, origMotionMem, 0, 0, tile.width(), tile.height(), stride, area, pad, bestBuf, motionBuf);

            long gridX = roundUp(stride, WGX);
            long gridY = roundUp(rows, WGY);
            long[] localBlocked = new long[]{WGX, WGY, 1};
            long[] localSimple = new long[]{64, 1};
            long simpleGridX = roundUp(area, 64);
            long filterGridX = useBlocked ? roundUp(tile.width(), 16) : tile.width();
            long filterGridY = useBlocked ? roundUp(tile.height(), 16) : tile.height();
            long[] localFilter = useBlocked ? new long[]{16, 16} : null;

            cl_kernel stack;
            if (useBlocked) {
                stack = kernels.shiftStackBlocked;
                setArgs(stack, bank(0), bank(1), bank(2), bank(3), shiftsMem, boxesMem,
                        0, 0, velocities.length, n, planesPerBank,
                        cube.width(), cube.height(), tile.x() - pad, tile.y() - pad, stride, rows, area, stacksBuf);
            } else {
                stack = kernels.shiftStackSimple;
                setArgs(stack, bank(0), bank(1), bank(2), bank(3), shiftsMem,
                        0, 0, velocities.length, n, planesPerBank,
                        cube.width(), cube.height(), tile.x() - pad, tile.y() - pad, stride, area, stacksBuf);
            }

            int loadedChunkStart = -1;
            int sinceSync = 0;
            for (int blkFrom = 0; blkFrom < totalBlocks; ) {
                control.checkCancelled();
                if (control.pastDeadline()) {
                    return false;
                }
                int bCount = Math.min(batchBlocks, totalBlocks - blkFrom);
                int localBlockOffset;
                if (residentTables) {
                    localBlockOffset = blkFrom;
                } else {
                    int chunkStart = (blkFrom / tableChunkBlocks) * tableChunkBlocks;
                    if (chunkStart != loadedChunkStart) {
                        if (pendingSync != null) {
                            clWaitForEvents(1, new cl_event[]{pendingSync});
                            clReleaseEvent(pendingSync);
                            pendingSync = null;
                        }
                        uploadTableRange(chunkStart, Math.min(tableChunkBlocks, totalBlocks - chunkStart));
                        loadedChunkStart = chunkStart;
                    }
                    bCount = Math.min(bCount, chunkStart + tableChunkBlocks - blkFrom);
                    localBlockOffset = blkFrom - chunkStart;
                }
                int fromMotion = blkFrom * MB;
                int motionCount = Math.min(bCount * MB, velocities.length - fromMotion);

                if (useBlocked) {
                    clSetKernelArg(stack, 6, Integer.BYTES, Pointer.to(new int[]{localBlockOffset}));
                    clSetKernelArg(stack, 7, Integer.BYTES, Pointer.to(new int[]{blkFrom}));
                    clEnqueueNDRangeKernel(queue, stack, 3, null, new long[]{gridX, gridY, bCount}, localBlocked, 0, null, null);
                } else {
                    clSetKernelArg(stack, 5, Integer.BYTES, Pointer.to(new int[]{localBlockOffset}));
                    clSetKernelArg(stack, 6, Integer.BYTES, Pointer.to(new int[]{blkFrom}));
                    clEnqueueNDRangeKernel(queue, stack, 2, null, new long[]{simpleGridX, motionCount}, localSimple, 0, null, null);
                }

                clSetKernelArg(filter, 3, Integer.BYTES, Pointer.to(new int[]{fromMotion}));
                clSetKernelArg(filter, 4, Integer.BYTES, Pointer.to(new int[]{motionCount}));

                sinceSync += motionCount;
                if (sinceSync >= SYNC_MOTIONS_STRIDE || blkFrom + bCount >= totalBlocks) {
                    cl_event nextSync = new cl_event();
                    clEnqueueNDRangeKernel(queue, filter, 2, null, new long[]{filterGridX, filterGridY}, localFilter, 0, null, nextSync);
                    clFlush(queue);
                    if (pendingSync != null) {
                        clWaitForEvents(1, new cl_event[]{pendingSync});
                        clReleaseEvent(pendingSync);
                    }
                    pendingSync = nextSync;
                    sinceSync = 0;
                    control.progress(fromMotion + motionCount, velocities.length, origMotion[fromMotion]);
                } else {
                    clEnqueueNDRangeKernel(queue, filter, 2, null, new long[]{filterGridX, filterGridY}, localFilter, 0, null, null);
                }
                blkFrom += bCount;
            }
            if (pendingSync != null) {
                clWaitForEvents(1, new cl_event[]{pendingSync});
                clReleaseEvent(pendingSync);
                pendingSync = null;
            }
            if (control.pastDeadline()) return false;
            clEnqueueReadBuffer(queue, bestBuf, CL_TRUE, 0, (long) size * Float.BYTES, Pointer.to(tile.best()), 0, null, null);
            clEnqueueReadBuffer(queue, motionBuf, CL_TRUE, 0, (long) size * Integer.BYTES, Pointer.to(tile.motion()), 0, null, null);
            for (int p = 0; p < size; p++) {
                int i = (tile.y() + p / tile.width()) * cube.width() + tile.x() + p % tile.width();
                if (cube.centres()[i] == 0) tile.best()[p] = Float.NEGATIVE_INFINITY;
            }
            return !control.pastDeadline();
        } catch (CLException failure) {
            CoarseBackendException.Kind kind = OpenClCoarseSearch.classifyLaunchFailure(failure);
            if (kind == CoarseBackendException.Kind.DEVICE_LOST || kind == CoarseBackendException.Kind.LAUNCH) {
                context.invalidate();
            }
            throw new CoarseBackendException(kind, "OpenCL trail tile failed: " + failure.getMessage(), failure);
        } finally {
            try {
                if (pendingSync != null) {
                    try { clReleaseEvent(pendingSync); } catch (CLException ignored) { /* Context may have failed. */ }
                }
            } finally {
                context.lock().unlock();
            }
        }
    }

    private static long roundUp(int value, int multiple) {
        return ((long) (value + multiple - 1) / multiple) * multiple;
    }

    /** Sets the ordered OpenCL arguments for the two kernels. */
    private static void setArgs(cl_kernel kernel, Object... arguments) {
        for (int i = 0; i < arguments.length; i++) {
            if (arguments[i] instanceof cl_mem memory) clSetKernelArg(kernel, i, org.jocl.Sizeof.cl_mem, Pointer.to(memory));
            else clSetKernelArg(kernel, i, Integer.BYTES, Pointer.to(new int[]{(Integer) arguments[i]}));
        }
    }

    /** Releases run-owned buffers before the owning context closes; kernels remain cached on the context. */
    @Override public void close() {
        context.lock().lock();
        try {
            try { clFinish(context.queue()); } catch (CLException ignored) { /* The device may have failed. */ }
            for (int i = 0; i < frames.length; i++) {
                if (frames[i] != null) { clReleaseMemObject(frames[i]); frames[i] = null; }
            }
            if (linesMem != null) { clReleaseMemObject(linesMem); linesMem = null; }
            if (origMotionMem != null) { clReleaseMemObject(origMotionMem); origMotionMem = null; }
            if (shiftsMem != null) { clReleaseMemObject(shiftsMem); shiftsMem = null; }
            if (boxesMem != null) { clReleaseMemObject(boxesMem); boxesMem = null; }
            if (stacksBuf != null) { clReleaseMemObject(stacksBuf); stacksBuf = null; stacksCapacityBytes = 0L; }
            if (bestBuf != null) { clReleaseMemObject(bestBuf); bestBuf = null; }
            if (motionBuf != null) { clReleaseMemObject(motionBuf); motionBuf = null; pixelCapacity = 0; }
            shiftStaging = null;
            boxStaging = null;
        } finally {
            context.lock().unlock();
        }
    }
}
