package io.github.ppissias.jtransient.gpu;

import io.github.ppissias.jtransient.core.CoarseBackendException;
import io.github.ppissias.jtransient.core.CoarseControl;
import io.github.ppissias.jtransient.core.TrailedCoarseSearch;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.DiagnosticContext;
import org.jocl.CLException;
import org.jocl.Pointer;
import org.jocl.cl_kernel;
import org.jocl.cl_mem;
import org.jocl.cl_program;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

import static org.jocl.CL.*;

/** Shares a device-resident exposure cube, in one or more buffers, across the experimental trail search. */
final class OpenClTrailedSearch implements TrailedCoarseSearch {
    private static final int BATCH = 24;
    private final OpenClContextManager context;
    private final Cube cube;
    private final double[][] velocities;
    private final double exposure;
    private final double fwhm;
    private final cl_mem[] frames;
    private final int planesPerBank;
    private cl_program program;
    private cl_kernel stack;
    private cl_kernel filter;
    private cl_mem coverage;

    /** Uploads the shared cube once. A device with insufficient room gets the Java fallback. */
    OpenClTrailedSearch(OpenClContextManager context, Cube cube, double[][] velocities, double exposure, double fwhm)
            throws CoarseBackendException {
        this(context, cube, velocities, exposure, fwhm, context.device().maxMemAllocBytes());
    }

    /** Opens a resident search with an optional smaller per-buffer cap for parity and memory tests. */
    OpenClTrailedSearch(OpenClContextManager context, Cube cube, double[][] velocities, double exposure, double fwhm,
                        long maxBankBytes) throws CoarseBackendException {
        this.context = context;
        this.cube = cube;
        this.velocities = velocities;
        this.exposure = exposure;
        this.fwhm = fwhm;
        long planeBytes = (long) cube.width() * cube.height() * Float.BYTES;
        long bytes = planeBytes * cube.planes().length;
        if (bytes > context.device().globalMemBytes() / 3) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "The shared trail cube exceeds this OpenCL device's memory budget");
        }
        long cap = Math.min(maxBankBytes, context.device().maxMemAllocBytes());
        if (planeBytes > cap) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "One trail exposure plane exceeds this OpenCL device's allocation limit");
        }
        int limit = (int) Math.min(cube.planes().length, cap / planeBytes);
        int banks = 1 + (cube.planes().length - 1) / limit;
        if (banks > OpenClMemoryPlan.MAX_BANKS) {
            throw new CoarseBackendException(CoarseBackendException.Kind.OUT_OF_MEMORY,
                    "The shared trail cube needs " + banks + " OpenCL buffers (limit " + OpenClMemoryPlan.MAX_BANKS + ")");
        }
        planesPerBank = 1 + (cube.planes().length - 1) / banks;
        frames = new cl_mem[banks];
        context.lock().lock();
        try {
            program = clCreateProgramWithSource(context.context(), 1, new String[]{source()}, null, null);
            clBuildProgram(program, 0, null, "-cl-std=CL1.2 -DTRAIL_BANKS=" + banks, null, null);
            stack = clCreateKernel(program, "shift_stack", null);
            filter = clCreateKernel(program, "line_peaks", null);
            coverage = clCreateBuffer(context.context(), CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                    cube.coverage().length, Pointer.to(cube.coverage()), null);
            uploadFrames(planeBytes);
            DiagnosticContext.printf("DEBUG: OpenCL trail cube -> %d resident buffers, %d bytes of exposure pixels%n", banks, bytes);
        } catch (CLException | IOException failure) {
            close();
            throw new CoarseBackendException(CoarseBackendException.Kind.BUILD, "Could not open the OpenCL trail search: "
                    + failure.getMessage(), failure);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            context.lock().unlock();
        }
    }

    /** Allocates the resident banks and copies each borrowed plane once in exposure order. */
    private void uploadFrames(long planeBytes) {
        for (int b = 0; b < frames.length; b++) {
            CancellationScope.check();
            int start = b * planesPerBank;
            int count = Math.min(planesPerBank, cube.planes().length - start);
            frames[b] = clCreateBuffer(context.context(), CL_MEM_READ_ONLY, planeBytes * count, null, null);
            for (int i = 0; i < count; i++) {
                CancellationScope.check();
                clEnqueueWriteBuffer(context.queue(), frames[b], CL_TRUE, planeBytes * i, planeBytes,
                        Pointer.to(cube.planes()[start + i]), 0, null, null);
            }
        }
    }

    /** Returns a buffer for a kernel argument, aliasing the first bank for slots compiled out. */
    private cl_mem bank(int index) {
        return index < frames.length ? frames[index] : frames[0];
    }

    /** Loads the OpenCL 1.2 source bundled with this library. */
    private static String source() throws IOException {
        try (var stream = OpenClTrailedSearch.class.getResourceAsStream("trailed_search.cl")) {
            if (stream == null) throw new IOException("Missing trailed_search.cl");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Scores one tile in bounded velocity launches and returns only its winning motions and scores. */
    @Override public boolean search(Tile tile, CoarseControl control) throws CoarseBackendException {
        try {
            while (!context.lock().tryLock(20, TimeUnit.MILLISECONDS)) {
                control.checkCancelled();
                if (control.pastDeadline()) return false;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Interrupted waiting for trail search device");
        }
        cl_mem[] work = new cl_mem[5];
        try {
            int n = cube.planes().length, size = tile.width() * tile.height();
            int pad = TrailedCoarseSearch.padding(fwhm, cube.bin());
            int stride = tile.width() + 2 * pad, area = stride * (tile.height() + 2 * pad);
            long[] bytes = {2L * BATCH * n * Integer.BYTES, 4L * BATCH * Float.BYTES,
                    (long) area * BATCH * Float.BYTES, (long) size * Float.BYTES, (long) size * Integer.BYTES};
            for (int i = 0; i < work.length; i++) work[i] = clCreateBuffer(context.context(), CL_MEM_READ_WRITE, bytes[i], null, null);
            var queue = context.queue();
            clEnqueueFillBuffer(queue, work[3], Pointer.to(new float[]{Float.NEGATIVE_INFINITY}), Float.BYTES, 0, bytes[3], 0, null, null);
            clEnqueueFillBuffer(queue, work[4], Pointer.to(new int[]{0}), Integer.BYTES, 0, bytes[4], 0, null, null);
            int[] shifts = new int[2 * BATCH * n];
            float[] lines = new float[4 * BATCH];
            setArgs(stack, bank(0), bank(1), bank(2), bank(3), coverage, work[0], n, planesPerBank,
                    cube.width(), cube.height(), tile.x() - pad, tile.y() - pad, stride, area, work[2]);
            for (int from = 0; from < velocities.length; from += BATCH) {
                control.checkCancelled();
                if (control.pastDeadline()) return false;
                if (from % (BATCH * 10) == 0) control.progress(from, velocities.length, from);
                int count = Math.min(BATCH, velocities.length - from);
                describeBatch(from, count, shifts, lines);
                clEnqueueWriteBuffer(queue, work[0], CL_TRUE, 0, 2L * count * n * Integer.BYTES, Pointer.to(shifts), 0, null, null);
                clEnqueueWriteBuffer(queue, work[1], CL_TRUE, 0, 4L * count * Float.BYTES, Pointer.to(lines), 0, null, null);
                clEnqueueNDRangeKernel(queue, stack, 2, null, new long[]{area, count}, null, 0, null, null);
                setArgs(filter, work[2], work[1], from, count, tile.width(), stride, area, pad, work[3], work[4]);
                clEnqueueNDRangeKernel(queue, filter, 1, null, new long[]{size}, null, 0, null, null);
            }
            clEnqueueReadBuffer(queue, work[3], CL_TRUE, 0, bytes[3], Pointer.to(tile.best()), 0, null, null);
            clEnqueueReadBuffer(queue, work[4], CL_TRUE, 0, bytes[4], Pointer.to(tile.motion()), 0, null, null);
            for (int p = 0; p < size; p++) {
                int i = (tile.y() + p / tile.width()) * cube.width() + tile.x() + p % tile.width();
                if (cube.centres()[i] == 0) tile.best()[p] = Float.NEGATIVE_INFINITY;
            }
            return !control.pastDeadline();
        } catch (CLException failure) {
            throw new CoarseBackendException(CoarseBackendException.Kind.LAUNCH, "OpenCL trail tile failed: "
                    + failure.getMessage(), failure);
        } finally {
            try {
                try { clFinish(context.queue()); } catch (CLException ignored) { /* The device may have failed. */ }
                for (cl_mem buf : work) if (buf != null) clReleaseMemObject(buf);
            } finally {
                context.lock().unlock();
            }
        }
    }

    /** Computes integer binned shifts and line parameters in original trial order. */
    private void describeBatch(int from, int count, int[] shifts, float[] lines) {
        int n = cube.planes().length;
        for (int m = 0; m < count; m++) {
            double vx = velocities[from + m][0], vy = velocities[from + m][1];
            for (int k = 0; k < n; k++) {
                int i = 2 * (m * n + k);
                shifts[i] = (int) Math.round(vx * cube.minutes()[k] / cube.bin());
                shifts[i + 1] = (int) Math.round(vy * cube.minutes()[k] / cube.bin());
            }
            Line line = Line.of(vx, vy, exposure, fwhm, cube.bin());
            int i = 4 * m;
            lines[i] = line.dx(); lines[i + 1] = line.dy(); lines[i + 2] = line.taps(); lines[i + 3] = line.scale();
        }
    }

    /** Sets the ordered OpenCL arguments for the two kernels. */
    private static void setArgs(cl_kernel kernel, Object... arguments) {
        for (int i = 0; i < arguments.length; i++) {
            if (arguments[i] instanceof cl_mem memory) clSetKernelArg(kernel, i, org.jocl.Sizeof.cl_mem, Pointer.to(memory));
            else clSetKernelArg(kernel, i, Integer.BYTES, Pointer.to(new int[]{(Integer) arguments[i]}));
        }
    }

    /** Releases the kernels and cube before the owning context closes. */
    @Override public void close() {
        context.lock().lock();
        try {
            for (int i = 0; i < frames.length; i++) {
                if (frames[i] != null) { clReleaseMemObject(frames[i]); frames[i] = null; }
            }
            if (coverage != null) { clReleaseMemObject(coverage); coverage = null; }
            if (stack != null) { clReleaseKernel(stack); stack = null; }
            if (filter != null) { clReleaseKernel(filter); filter = null; }
            if (program != null) { clReleaseProgram(program); program = null; }
        } finally {
            context.lock().unlock();
        }
    }
}
