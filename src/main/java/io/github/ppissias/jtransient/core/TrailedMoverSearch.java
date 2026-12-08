package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.OperationContext;
import io.github.ppissias.jtransient.execution.WorkerPool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.ppissias.jtransient.core.FaintMoverSearch.*;

/** Experimental search for short trails, with a shared coarse cube and bounded, candidate-local native refinement. */
final class TrailedMoverSearch {
    static final int TILE = 192;
    static final long COARSE_WORK_BYTES = 8L << 20;

    /** Coarse position in native pixels and its scored velocity trial. */
    private record Seed(double x, double y, double vx, double vy, float score) { }

    /** A native estimate for one constant trajectory, in pixels and pixels per minute. */
    private record Fit(double x, double y, double vx, double vy, double score) { }

    /** Deterministic per-seed refinement outcome merged on the owning thread. */
    private record SeedOutcome(Peak peak, int belowScore, int rejectedSplitHalf, int rejectedFewFrames,
                               int rejectedStationary, int followingCamera, boolean completed) { }

    /** Converts a finite seconds limit to nanoseconds, saturating instead of overflowing {@code System.nanoTime()}. */
    static long limitNanos(double limitSeconds) {
        if (!(limitSeconds > 0)) return 0L;
        if (limitSeconds >= Long.MAX_VALUE / 1e9) return Long.MAX_VALUE;
        return (long) (limitSeconds * 1e9);
    }

    /** Whether elapsed time since {@code startedNanos} has reached {@code limitNanos}, without wraparound overflow. */
    static boolean pastLimit(long startedNanos, long limitNanos) {
        return limitNanos != Long.MAX_VALUE && System.nanoTime() - startedNanos >= limitNanos;
    }

    /** Runs the separate trail mode, selects surviving candidates, and attaches bounded per-frame replay evidence. */
    static List<FaintMoverCandidate> searchAndSelect(Plan plan) throws ExecutionException {
        long limitNanos = limitNanos(plan.timeLimitSeconds);
        List<Peak> peaks = new ArrayList<>();
        long start = System.nanoTime();
        notice(plan, 0, "Preparing shared trail residuals");
        TrailedResiduals source = new TrailedResiduals(plan);
        TrailedCoarseSearch.Cube cube = source.cube(plan.startedNanos, limitNanos);
        plan.telemetry.prepMs = (System.nanoTime() - start) / 1_000_000L;
        if (cube == null) {
            plan.telemetry.truncated = true;
            return List.of();
        }
        double exposure = plan.telemetry.exposureMinutes;
        TrailedCoarseSearch backend = open(plan, cube, exposure);
        int patchRadius = nativePatchRadius(plan.fwhm);
        long workBytes = source.nativeWorkBytes(patchRadius);
        ConcurrentLinkedQueue<TrailedResiduals.NativeWork> workPool = new ConcurrentLinkedQueue<>();
        try {
            for (int[] bounds : plan.tiles) {
                CancellationScope.check();
                if (pastLimit(plan.startedNanos, limitNanos)) break;
                int w = (bounds[2] + cube.bin() - 1) / cube.bin();
                int h = (bounds[3] + cube.bin() - 1) / cube.bin();
                var tile = new TrailedCoarseSearch.Tile(bounds[0] / cube.bin(), bounds[1] / cube.bin(), w, h,
                        new float[w * h], new int[w * h]);
                long begin = System.nanoTime();
                double noise = noise(plan, cube, tile);
                if (noise > 0) {
                    var control = control(plan, limitNanos, bounds);
                    boolean complete;
                    try {
                        complete = backend.search(tile, control);
                    } catch (CoarseBackendException failure) {
                        backend.close();
                        backend = fallback(plan, cube, exposure, failure);
                        try {
                            complete = backend.search(tile, control);
                        } catch (CoarseBackendException unexpected) {
                            throw new IllegalStateException(unexpected);
                        }
                    }
                    if (!complete) break;
                    plan.telemetry.coarseMs += (System.nanoTime() - begin) / 1_000_000L;
                    long refinement = System.nanoTime();
                    List<Seed> tileSeeds = seeds(plan, cube, tile, noise);
                    List<Peak> found = new ArrayList<>();
                    boolean refined = refineSeeds(plan, source, cube, tileSeeds, noise, patchRadius, workBytes,
                            workPool, limitNanos, found);
                    if (!refined) break;
                    peaks.addAll(found);
                    plan.telemetry.refineMs += (System.nanoTime() - refinement) / 1_000_000L;
                    plan.telemetry.searchedPixels += (long) bounds[2] * bounds[3];
                }
                plan.telemetry.tilesSearched++;
                notice(plan, 15 + 85 * plan.telemetry.tilesSearched / plan.tileCount,
                        "Trail search: " + plan.telemetry.tilesSearched + " of " + plan.tileCount + " tiles");
            }
        } finally {
            workPool.clear();
            backend.close();
            backend = null;
        }
        // Release the coarse cube before candidate selection and native diagnostic replay.
        cube = null;
        plan.telemetry.truncated = plan.telemetry.tilesSearched < plan.tileCount;
        long[] remainingBudget = {REVIEW_BUDGET_BYTES};
        TrailedResiduals.NativeWork[] diagWork = {null};
        return FaintMoverSearch.select(plan, peaks, peak -> diagnostics(plan, source, peak, remainingBudget, diagWork));
    }

    /**
     * Builds bounded per-frame native residual cutouts and half-session score maps for one surviving trail candidate.
     */
    private static FaintMoverDiagnostics diagnostics(Plan plan, TrailedResiduals source, Peak peak,
                                                     long[] remainingBudget, TrailedResiduals.NativeWork[] sharedWork) {
        int n = plan.frames.size();
        int scoreX = (int) Math.round(peak.x);
        int scoreY = (int) Math.round(peak.y);
        int[] sampleXs = new int[n];
        int[] sampleYs = new int[n];
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (int k = 0; k < n; k++) {
            int sx = (int) Math.round(peak.x + peak.vx * plan.minutes[k]);
            int sy = (int) Math.round(peak.y + peak.vy * plan.minutes[k]);
            sampleXs[k] = sx;
            sampleYs[k] = sy;
            if (sx < minX) minX = sx;
            if (sx > maxX) maxX = sx;
            if (sy < minY) minY = sy;
            if (sy > maxY) maxY = sy;
        }
        int context = FaintMoverDiagnostics.CONTEXT;
        int imageWidth = plan.input.masterStack[0].length;
        int imageHeight = plan.input.masterStack.length;
        int x = Math.max(0, minX - context);
        int y = Math.max(0, minY - context);
        int endX = Math.min(imageWidth, maxX + context + 1);
        int endY = Math.min(imageHeight, maxY + context + 1);
        int w = endX - x;
        int h = endY - y;
        boolean follow = !FaintMoverDiagnostics.fixedRectangleFits(w, h, n);
        if (follow) {
            w = h = FaintMoverDiagnostics.FOLLOWING_SIDE;
            x = sampleXs[0] - context;
            y = sampleYs[0] - context;
        }
        long bytes = 4L * n * w * h;
        if (bytes <= 0 || bytes > REVIEW_BUDGET_BYTES) {
            return FaintMoverDiagnostics.unavailable("review pixels exceed the 64 MiB review-pixel budget");
        }
        if (bytes > remainingBudget[0]) {
            return FaintMoverDiagnostics.unavailable("64 MiB review-pixel budget exceeded");
        }
        remainingBudget[0] -= bytes;

        if (sharedWork[0] == null) {
            sharedWork[0] = source.createNativeWork(nativePatchRadius(plan.fwhm));
        }
        TrailedResiduals.NativeWork work = sharedWork[0];
        var patches = source.preparePatches(peak.x, peak.y, peak.vx, peak.vy, work);
        var lines = lines(plan, peak.vx, peak.vy);
        double[] values = work.values;
        measure(plan, patches, lines, peak.x, peak.y, peak.vx, peak.vy, values);

        List<FaintMoverDiagnostics.Frame> frames = new ArrayList<>(n);
        for (int k = 0; k < n; k++) {
            CancellationScope.check();
            int ox = follow ? sampleXs[k] - context : x;
            int oy = follow ? sampleYs[k] - context : y;
            float[] pixels = source.prepareResidualRectangle(k, ox, oy, w, h);
            boolean unmasked = Double.isFinite(values[k]);
            float signal = unmasked ? (float) values[k] : 0f;
            var frame = plan.frames.get(k);
            long mid = frame.timestamp + Math.max(0L, frame.exposureDuration) / 2;
            frames.add(new FaintMoverDiagnostics.Frame(frame.sequenceIndex, mid, sampleXs[k], sampleYs[k],
                    ox, oy, unmasked, signal, pixels));
        }

        double nativeNoise = peak.location.noise();
        int half = n / 2;
        int minFirst = Math.max(MIN_HALF_FRAMES, (int) Math.ceil(half * MIN_HALF_COVERAGE));
        int minSecond = Math.max(MIN_HALF_FRAMES, (int) Math.ceil((n - half) * MIN_HALF_COVERAGE));
        float[][] firstHalf = Double.isFinite(peak.firstHalf)
                ? halfScoreCutout(plan, patches, lines, peak, values, 0, half, nativeNoise, minFirst) : null;
        float[][] secondHalf = Double.isFinite(peak.secondHalf)
                ? halfScoreCutout(plan, patches, lines, peak, values, half, n, nativeNoise, minSecond) : null;
        return new FaintMoverDiagnostics(null, x, y, w, h, follow, scoreX, scoreY, frames, firstHalf, secondHalf);
    }

    /** Computes one time-ordered half-session score cutout on the same score scale as {@code peak.cutout}. */
    private static float[][] halfScoreCutout(Plan plan, TrailedResiduals.Patch[] patches,
                                             TrailedCoarseSearch.Line[] lines, Peak peak, double[] values,
                                             int from, int to, double nativeNoise, int needed) {
        int r = CUTOUT / 2;
        float[][] image = new float[CUTOUT][CUTOUT];
        for (int dy = -r; dy <= r; dy++) {
            CancellationScope.check();
            for (int dx = -r; dx <= r; dx++) {
                measure(plan, patches, lines, peak.x + dx, peak.y + dy, peak.vx, peak.vy, values);
                double s = score(values, plan.timeOrder, from, to, nativeNoise, needed);
                image[dy + r][dx + r] = Double.isFinite(s) ? (float) s : 0f;
            }
        }
        return image;
    }

    /** Refines one tile's coarse seeds in parallel using reusable worker-local workspaces, merging in seed order. */
    private static boolean refineSeeds(Plan plan, TrailedResiduals source, TrailedCoarseSearch.Cube cube,
                                       List<Seed> seeds, double noise, int patchRadius, long workBytes,
                                       ConcurrentLinkedQueue<TrailedResiduals.NativeWork> workPool,
                                       long limitNanos, List<Peak> found) throws ExecutionException {
        if (seeds.isEmpty()) return true;
        int workers = Math.max(1, WorkerPool.scratchParallelism(seeds.size(), workBytes));
        if (workers <= 1 || seeds.size() == 1) {
            TrailedResiduals.NativeWork work = workPool.poll();
            if (work == null) work = source.createNativeWork(patchRadius);
            try {
                for (Seed seed : seeds) {
                    CancellationScope.check();
                    if (pastLimit(plan.startedNanos, limitNanos)) return false;
                    SeedOutcome outcome = refine(plan, source, cube, seed, noise, work);
                    mergeOutcome(plan, outcome, found);
                }
                return true;
            } finally {
                workPool.offer(work);
            }
        }
        AtomicBoolean timedOut = new AtomicBoolean();
        List<Callable<SeedOutcome>> tasks = new ArrayList<>(seeds.size());
        for (Seed seed : seeds) {
            tasks.add(() -> {
                CancellationScope.check();
                if (timedOut.get() || pastLimit(plan.startedNanos, limitNanos)) {
                    timedOut.set(true);
                    return new SeedOutcome(null, 0, 0, 0, 0, 0, false);
                }
                TrailedResiduals.NativeWork work = workPool.poll();
                if (work == null) work = source.createNativeWork(patchRadius);
                try {
                    return refine(plan, source, cube, seed, noise, work);
                } finally {
                    workPool.offer(work);
                }
            });
        }
        List<SeedOutcome> outcomes = WorkerPool.invokeAllWithScratch(tasks, workBytes);
        for (SeedOutcome outcome : outcomes) {
            if (!outcome.completed) return false;
            mergeOutcome(plan, outcome, found);
        }
        return !timedOut.get();
    }

    /** Applies one seed's counters and optional surviving peak in deterministic seed order. */
    private static void mergeOutcome(Plan plan, SeedOutcome outcome, List<Peak> found) {
        plan.telemetry.refinedPeaks++;
        plan.telemetry.belowScore += outcome.belowScore;
        plan.telemetry.rejectedSplitHalf += outcome.rejectedSplitHalf;
        plan.telemetry.rejectedFewFrames += outcome.rejectedFewFrames;
        plan.telemetry.rejectedStationary += outcome.rejectedStationary;
        plan.telemetry.followingCamera += outcome.followingCamera;
        if (outcome.peak != null) found.add(outcome.peak);
    }

    /** Opens the selected backend using the run's measured exposure and stellar width. */
    private static TrailedCoarseSearch open(Plan plan, TrailedCoarseSearch.Cube cube, double exposure) {
        try {
            return plan.initialBackend.openTrailed(cube, plan.motions, exposure, plan.fwhm);
        } catch (CoarseBackendException failure) {
            return fallback(plan, cube, exposure, failure);
        }
    }

    /** Restarts the current tile on Java if accelerated execution fails. */
    private static TrailedCoarseSearch fallback(Plan plan, TrailedCoarseSearch.Cube cube, double exposure,
                                                 CoarseBackendException failure) {
        plan.telemetry.coarsePath = "Java";
        plan.telemetry.coarseReason = failure.getMessage();
        plan.telemetry.cpuFallbackTiles++;
        return TrailedCoarseSearch.java(cube, plan.motions, exposure, plan.fwhm);
    }

    /**
     * Forwards progress with phase-local percentages and joined cancellation, and offers the observer a picture of the
     * tile being searched.
     */
    private static CoarseControl control(Plan plan, long limitNanos, int[] bounds) {
        return new CoarseControl() {
            @Override public boolean pastDeadline() { return pastLimit(plan.startedNanos, limitNanos); }
            @Override public void checkCancelled() { CancellationScope.check(); }
            @Override public void progress(long done, long total, int motion) {
                int percent = 15 + (int) (85.0 * (plan.telemetry.tilesSearched + done / (double) total) / plan.tileCount);
                String message = "Trail search: tile " + (plan.telemetry.tilesSearched + 1) + " of " + plan.tileCount
                        + ", " + done + " of " + total + " motions";
                notice(plan, percent, message);
                picture(plan, bounds, motion, "Trailed faint-mover search · " + percent + " % · " + message.substring(14));
            }
        };
    }

    /**
     * When the observer wants one, the frame whose residuals were just prepared for the trail search; nothing is built
     * otherwise, and an observer failure never changes the search. Called from the preparation's workers.
     */
    static void preparationPicture(Plan plan, int frame, int prepared) {
        var observer = plan.input.observer;
        if (observer == null) return;
        try {
            if (!observer.wantsUpdate()) return;
            observer.liveUpdate(new io.github.ppissias.jtransient.engine.LiveSnapshot("Trailed faint-mover preparation",
                    plan.frames.get(frame).sequenceIndex, "Trailed faint-mover search · preparing the frames' residuals · "
                    + prepared + " of " + plan.frames.size(), null, null));
        } catch (RuntimeException ignored) {
            if (io.github.ppissias.jtransient.execution.DiagnosticContext.enabled())
                io.github.ppissias.jtransient.execution.DiagnosticContext.println(
                        "DEBUG: A trailed-search work preview failed; the search continues: " + ignored);
        }
    }

    /**
     * When the observer wants one, the tile being searched and a trial motion over the session on the session's middle
     * frame, as the point search shows; nothing is built otherwise, and an observer failure never changes the search.
     */
    private static void picture(Plan plan, int[] bounds, int motion, String caption) {
        var observer = plan.input.observer;
        if (observer == null || bounds == null || plan.frames.isEmpty()) return;
        try {
            if (!observer.wantsUpdate()) return;
            boolean known = motion >= 0 && motion < plan.motions.length;
            double vx = known ? plan.motions[motion][0] : 0, vy = known ? plan.motions[motion][1] : 0;
            double cx = bounds[0] + bounds[2] / 2.0, cy = bounds[1] + bounds[3] / 2.0;
            double first = plan.minutes[0], last = plan.minutes[plan.minutes.length - 1];
            int frame = plan.frames.get(plan.frames.size() / 2).sequenceIndex;
            observer.liveUpdate(new io.github.ppissias.jtransient.engine.LiveSnapshot("Faint-mover search", frame,
                    caption + "\nExample source frame " + (frame + 1) + "; "
                            + (known ? "trial motion, not a retained candidate" : "search area"),
                    new double[]{bounds[0], bounds[0] + bounds[2], cx + vx * first, cx + vx * last},
                    new double[]{bounds[1], bounds[1] + bounds[3], cy + vy * first, cy + vy * last}));
        } catch (RuntimeException ignored) {
            if (io.github.ppissias.jtransient.execution.DiagnosticContext.enabled())
                io.github.ppissias.jtransient.execution.DiagnosticContext.println(
                        "DEBUG: A trailed-search work preview failed; the search continues: " + ignored);
        }
    }

    /** Sends an optional progress update without retaining any pixels. */
    private static void notice(Plan plan, int percent, String message) {
        if (plan.input.progress != null) OperationContext.notify(plan.input.progress::onProgressUpdate, percent, message);
    }

    /** Estimates the noise of single-pixel trial stacks on a repeatable sample of the tile. */
    private static double noise(Plan plan, TrailedCoarseSearch.Cube cube, TrailedCoarseSearch.Tile tile) {
        int n = cube.planes().length, samples = 768;
        float[] scores = new float[samples];
        int count = 0;
        for (int i = 0; i < samples; i++) {
            CancellationScope.checkEvery64(i);
            int pixel = (int) ((long) tile.width() * tile.height() * i / samples);
            int x = tile.x() + pixel % tile.width(), y = tile.y() + pixel / tile.width();
            if (cube.centres()[y * cube.width() + x] == 0) continue;
            double[] motion = plan.motions[(int) ((long) i * 7919 % plan.motions.length)];
            int available = 0;
            float sum = 0;
            for (int k = 0; k < n; k++) {
                double dt = cube.minutes()[k] / cube.bin();
                float value = sample(cube, k, x + motion[0] * dt, y + motion[1] * dt);
                if (Float.isFinite(value)) { sum += value; available++; }
            }
            if (available * 2 >= n) scores[count++] = sum / (float) Math.sqrt(available);
        }
        return count >= 20 ? centreAndSpread(scores, count)[1] : 0;
    }

    /** Reads an in-field binned residual or NaN when that pixel has no coverage. */
    private static float sample(TrailedCoarseSearch.Cube cube, int k, double x, double y) {
        int u = (int) Math.round(x), v = (int) Math.round(y);
        if (u < 0 || v < 0 || u >= cube.width() || v >= cube.height()) return Float.NaN;
        int i = v * cube.width() + u;
        return cube.coverage()[i] == 0 ? Float.NaN : cube.planes()[k][i];
    }

    /** Extracts coarse local maxima and their winning velocity in descending score order. */
    private static List<Seed> seeds(Plan plan, TrailedCoarseSearch.Cube cube, TrailedCoarseSearch.Tile tile, double noise) {
        float[] maxima = maxFilter(tile.best(), tile.width(), tile.height(), Math.max(1, PEAK_RADIUS / cube.bin()));
        double threshold = noise * COARSE_KEEP_FRACTION * plan.config.faintMoverMinScore;
        List<Seed> seeds = new ArrayList<>();
        double mid = (cube.bin() - 1) * 0.5;
        for (int p = 0; p < maxima.length; p++) {
            if (tile.best()[p] < threshold || tile.best()[p] != maxima[p]) continue;
            double[] v = plan.motions[tile.motion()[p]];
            seeds.add(new Seed((tile.x() + p % tile.width()) * cube.bin() + mid,
                    (tile.y() + p / tile.width()) * cube.bin() + mid, v[0], v[1], tile.best()[p]));
        }
        seeds.sort(Comparator.comparingDouble(Seed::score).reversed());
        return seeds;
    }

    /**
     * Exact ratio of native-pixel to {@code bin x bin}-averaged noise spread for Gaussian-PSF-filtered residuals.
     * Prevents native refinement scores from being inflated when coarse noise is measured on a 2x2-binned cube.
     */
    static double nativeToCoarseNoiseRatio(double fwhm, int bin) {
        if (bin <= 1 || !(fwhm > 0)) return 1.0;
        double sigma = fwhm / 2.3548;
        double rho = Math.exp(-1.0 / (4.0 * sigma * sigma));
        return 2.0 / (1.0 + rho);
    }

    /** Rebuilds the native residuals along one candidate, then fits and checks its trajectory. */
    private static SeedOutcome refine(Plan plan, TrailedResiduals source, TrailedCoarseSearch.Cube cube, Seed seed,
                                      double noise, TrailedResiduals.NativeWork work) {
        int n = plan.frames.size();
        double nativeNoise = noise * nativeToCoarseNoiseRatio(plan.fwhm, cube.bin());
        var patches = source.preparePatches(seed.x, seed.y, seed.vx, seed.vy, work);
        double[] values = work.values;
        Fit best = new Fit(seed.x, seed.y, seed.vx, seed.vy, Double.NEGATIVE_INFINITY);
        double seedSpeed = Math.hypot(seed.vx, seed.vy);
        double ux = seedSpeed > 0 ? seed.vx / seedSpeed : 1.0;
        double uy = seedSpeed > 0 ? seed.vy / seedSpeed : 0.0;
        double radialStep = FaintMoverSearch.trailRadialStep(seedSpeed, plan.coarseStep,
                plan.telemetry.exposureMinutes, plan.fwhm);
        double[][] steps = radialStep > 1.5 * plan.coarseStep
                ? new double[][]{{radialStep * 0.5, plan.coarseStep * 0.5},
                        {Math.max(plan.fineStep, radialStep * 0.25), plan.fineStep},
                        {plan.fineStep, plan.fineStep}}
                : new double[][]{{radialStep * 0.5, plan.coarseStep * 0.5}, {plan.fineStep, plan.fineStep}};
        for (double[] stepPair : steps) {
            double stepPar = stepPair[0], stepPerp = stepPair[1];
            Fit centre = best;
            for (int iPerp = -1; iPerp <= 1; iPerp++) {
                for (int iPar = -1; iPar <= 1; iPar++) {
                    double vx = centre.vx + iPar * stepPar * ux - iPerp * stepPerp * uy;
                    double vy = centre.vy + iPar * stepPar * uy + iPerp * stepPerp * ux;
                    double speed = Math.hypot(vx, vy);
                    if (speed < plan.telemetry.minSpeedPixelsPerMinute || speed > plan.maxSpeed + 1e-9) continue;
                    var lines = lines(plan, vx, vy);
                    for (int y = -1; y <= 1; y++) {
                        for (int x = -1; x <= 1; x++) {
                            double cx = centre.x + x, cy = centre.y + y;
                            measure(plan, patches, lines, cx, cy, vx, vy, values);
                            double score = score(values, plan.timeOrder, 0, n, nativeNoise, (n + 1) / 2);
                            if (score > best.score) best = new Fit(cx, cy, vx, vy, score);
                        }
                    }
                }
            }
        }
        if (best.score < plan.config.faintMoverMinScore) return new SeedOutcome(null, 1, 0, 0, 0, 0, true);
        var lines = lines(plan, best.vx, best.vy);
        measure(plan, patches, lines, best.x, best.y, best.vx, best.vy, values);
        int a = n / 2;
        double first = score(values, plan.timeOrder, 0, a, nativeNoise, Math.max(MIN_HALF_FRAMES, (int) Math.ceil(a * MIN_HALF_COVERAGE)));
        double second = score(values, plan.timeOrder, a, n, nativeNoise, Math.max(MIN_HALF_FRAMES, (int) Math.ceil((n - a) * MIN_HALF_COVERAGE)));
        if (Double.isNaN(first) && Double.isNaN(second) || first < MIN_HALF_SCORE || second < MIN_HALF_SCORE) {
            return new SeedOutcome(null, 0, 1, 0, 0, 0, true);
        }
        if (plan.config.enableFaintMoverFrameLimit) {
            double[] valid = Arrays.stream(values).filter(Double::isFinite).sorted().toArray();
            double cap = valid[valid.length / 2] + FRAME_LIMIT_SIGMA * nativeNoise;
            double sum = 0;
            for (double value : valid) sum += Math.min(cap, value);
            if (sum / (Math.sqrt(valid.length) * nativeNoise) < plan.config.faintMoverMinScore) {
                return new SeedOutcome(null, 0, 0, 1, 0, 0, true);
            }
        }
        double stationary = comparison(plan, cube, best, noise, false);
        if (best.score - stationary < MIN_MOTION_MARGIN) return new SeedOutcome(null, 0, 0, 0, 1, 0, true);
        double camera = comparison(plan, cube, best, noise, true);
        if (best.score - camera < MIN_MOTION_MARGIN || camera >= MAX_CAMERA_SHARE * best.score) {
            return new SeedOutcome(null, 0, 0, 0, 0, 1, true);
        }
        int r = CUTOUT / 2;
        float[][] cutout = new float[CUTOUT][CUTOUT];
        for (int y = -r; y <= r; y++) {
            CancellationScope.check();
            for (int x = -r; x <= r; x++) {
                measure(plan, patches, lines, best.x + x, best.y + y, best.vx, best.vy, values);
                cutout[y + r][x + r] = (float) score(values, plan.timeOrder, 0, n, nativeNoise, (n + 1) / 2);
            }
        }
        Peak peak = new Peak(best.x, best.y, best.vx, best.vy, best.score, first, second, stationary, camera, cutout,
                new PeakLocation(0, 0, 0, 0, (int) Math.round(best.x), (int) Math.round(best.y), nativeNoise));
        return new SeedOutcome(peak, 0, 0, 0, 0, 0, true);
    }

    /** Native radius covering the longest supported trail, the fit displacement and the score cutout. */
    static int nativePatchRadius(double fwhm) {
        return (int) Math.ceil(6 * fwhm) + CUTOUT / 2 + REFINE_RADIUS + 2;
    }

    /** Builds one native line template per exposure duration. */
    private static TrailedCoarseSearch.Line[] lines(Plan plan, double vx, double vy) {
        var lines = new TrailedCoarseSearch.Line[plan.frames.size()];
        for (int k = 0; k < lines.length; k++) {
            lines[k] = TrailedCoarseSearch.Line.of(vx, vy, plan.frames.get(k).exposureDuration / 60000.0, plan.fwhm, 1);
        }
        return lines;
    }

    /** Measures the exposure-specific line in native residual pixels, ignoring masked samples. */
    private static void measure(Plan plan, TrailedResiduals.Patch[] patches, TrailedCoarseSearch.Line[] lines,
                                double x, double y, double vx, double vy, double[] values) {
        for (int k = 0; k < patches.length; k++) {
            double cx = x + vx * plan.minutes[k], cy = y + vy * plan.minutes[k];
            var line = lines[k];
            double sum = 0;
            int count = 0;
            for (int i = 0; i < line.taps(); i++) {
                double s = i - (line.taps() - 1) * 0.5;
                float signal = patches[k].sample(cx + s * line.dx(), cy + s * line.dy());
                if (Float.isFinite(signal)) { sum += signal; count++; }
            }
            values[k] = count * 2 >= line.taps() ? sum * line.scale() : Double.NaN;
        }
    }

    /** Combines the available per-exposure line scores on the supplied time subset. */
    private static double score(double[] values, int[] order, int from, int to, double noise, int needed) {
        double sum = 0;
        int count = 0;
        for (int i = from; i < to; i++) {
            double value = values[order[i]];
            if (Double.isFinite(value)) { sum += value; count++; }
        }
        return count >= needed ? sum / (noise * Math.sqrt(count)) : Double.NaN;
    }

    /** Scores stationary and camera-fixed alternatives on the same shared coarse residuals. */
    private static double comparison(Plan plan, TrailedCoarseSearch.Cube cube, Fit fit, double noise, boolean camera) {
        int n = plan.frames.size();
        FrameRegistration[] registrations = new FrameRegistration[n];
        double[] u = new double[n], v = new double[n];
        int count = 0;
        if (camera) {
            if (plan.input.registrations == null) return Double.NEGATIVE_INFINITY;
            for (int k = 0; k < n; k++) {
                var reg = plan.input.registrations.get(plan.frames.get(k).sequenceIndex);
                if (reg == null || !reg.usable) continue;
                registrations[k] = reg;
                double[] p = reg.toCamera(fit.x + fit.vx * plan.minutes[k], fit.y + fit.vy * plan.minutes[k]);
                u[count] = p[0]; v[count++] = p[1];
            }
            if (count * 2 < n) return Double.NEGATIVE_INFINITY;
            Arrays.sort(u, 0, count);
            Arrays.sort(v, 0, count);
        }
        double centreX = camera ? u[count / 2] : fit.x, centreY = camera ? v[count / 2] : fit.y;
        double best = Double.NEGATIVE_INFINITY;
        var line = TrailedCoarseSearch.Line.of(fit.vx, fit.vy, plan.telemetry.exposureMinutes, plan.fwhm, cube.bin());
        for (int dy = -STATIONARY_RADIUS; dy <= STATIONARY_RADIUS; dy += cube.bin()) {
            for (int dx = -STATIONARY_RADIUS; dx <= STATIONARY_RADIUS; dx += cube.bin()) {
                double sum = 0;
                int supported = 0;
                for (int k = 0; k < n; k++) {
                    if (camera && registrations[k] == null) continue;
                    double x = centreX + dx, y = centreY + dy;
                    if (camera) {
                        double[] p = registrations[k].toFrame(x, y);
                        x = p[0]; y = p[1];
                    }
                    double signal = 0;
                    int taps = 0;
                    for (int i = 0; i < line.taps(); i++) {
                        double t = i - (line.taps() - 1) * 0.5;
                        float value = sample(cube, k, x / cube.bin() + line.dx() * t, y / cube.bin() + line.dy() * t);
                        if (Float.isFinite(value)) { signal += value; taps++; }
                    }
                    if (taps * 2 >= line.taps()) { sum += signal * line.scale(); supported++; }
                }
                if (supported * 2 >= n) best = Math.max(best, sum / (noise * Math.sqrt(supported)));
            }
        }
        return best;
    }
}
