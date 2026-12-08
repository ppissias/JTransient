/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.engine;

import io.github.ppissias.jtransient.model.DetectedObject;
import io.github.ppissias.jtransient.model.Pixel;
import io.github.ppissias.jtransient.model.Track;
import io.github.ppissias.jtransient.compute.CoarseBackendFactory;
import io.github.ppissias.jtransient.compute.ComputeOptions;
import io.github.ppissias.jtransient.execution.DiagnosticContext;

import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.config.DetectionConfigRules;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.FrameIdentity;
import io.github.ppissias.jtransient.execution.OperationContext;
import io.github.ppissias.jtransient.execution.StageId;
import io.github.ppissias.jtransient.execution.WorkerPool;
import io.github.ppissias.jtransient.core.CoarseWorkloadEstimate;
import io.github.ppissias.jtransient.core.CommonMotionRejector;
import io.github.ppissias.jtransient.core.DataArea;
import io.github.ppissias.jtransient.core.FrameCoverage;
import io.github.ppissias.jtransient.core.FramePixelAccess;
import io.github.ppissias.jtransient.core.FaintMoverCandidate;
import io.github.ppissias.jtransient.core.FaintMoverSearch;
import io.github.ppissias.jtransient.core.FaintStreakSearch;
import io.github.ppissias.jtransient.core.FrameDriftAnalyzer;
import io.github.ppissias.jtransient.core.FrameRegistration;
import io.github.ppissias.jtransient.core.MasterReferenceAnalyzer;
import io.github.ppissias.jtransient.core.MasterMapGenerator;
import io.github.ppissias.jtransient.core.ResidualTransientAnalysis;
import io.github.ppissias.jtransient.core.ResidualTransientAnalyzer;
import io.github.ppissias.jtransient.core.SlowMoverAnalysis;
import io.github.ppissias.jtransient.core.SlowMoverAnalyzer;
import io.github.ppissias.jtransient.core.SlowMoverCandidateResult;
import io.github.ppissias.jtransient.core.SourceExtractor;
import io.github.ppissias.jtransient.core.TrackLinker;
import io.github.ppissias.jtransient.photometry.VariableStarAnalysis;
import io.github.ppissias.jtransient.photometry.VariableStarAnalyzer;
import io.github.ppissias.jtransient.quality.FrameQualityAnalyzer;
import io.github.ppissias.jtransient.quality.RegistrationCheck;
import io.github.ppissias.jtransient.quality.SessionEvaluator;
import io.github.ppissias.jtransient.quality.SkyStructure;
import io.github.ppissias.jtransient.quality.TransparencyCheck;
import io.github.ppissias.jtransient.telemetry.FaintMoverSearchTelemetry;
import io.github.ppissias.jtransient.telemetry.PipelineTelemetry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Orchestrates the full JTransient processing pipeline from extraction through track linking.
 *
 * <p>An engine owns its worker threads and runs one operation at a time. Reuse the same instance sequentially when
 * practical and call {@link #shutdown()} when no longer needed. To cancel an operation, run it inside a
 * {@link io.github.ppissias.jtransient.execution.CancellationScope}.</p>
 *
 * <p>Every entry point checks its input first and throws {@link io.github.ppissias.jtransient.execution.OperationFailedException}, retaining validation causes and naming the frames, when
 * the list is empty, the frames differ in size or share a sequence index, some frames have a timestamp and others
 * don't ({@code -1}), some have an exposure time and others don't, the exposure times differ by more than 2 % (at
 * least 0.1 s), or a supplied master stack has another size. A timestamp of 0 is a real time.</p>
 *
 * <p>{@link #runPipeline} stops after quality control when it keeps fewer than {@link #MIN_KEPT_FRAMES} frames, and
 * returns a completed result marked {@link PipelineResult#tooFewFrames}, not a failure.</p>
 */
public class JTransientEngine implements AutoCloseable {

    /**
     * The fewest frames quality control must keep for {@link #runPipeline} to go on to the stacks, tracking, slow
     * movers, residual analysis and photometry; the tracker needs as many for a point track. With fewer, the run stops
     * after quality control ({@link PipelineResult#tooFewFrames}).
     */
    public static final int MIN_KEPT_FRAMES = 3;

    /** Phase label shared by the progress and live-image updates. */
    static final String FAINT_STREAK_PHASE = "Faint streak search";

    /**
     * A frame is rejected when leaving it out would enlarge the area where every frame has image data by at least
     * this share of the frame: it is shifted far from the others, and keeping it would cost every other frame that
     * much sky. The worst frame of the reference datasets costs 1.8 %.
     */
    static final double MAX_SINGLE_FRAME_AREA_LOSS = 0.05;

    private final WorkerPool workers;
    private final ComputeOptions computeOptions;
    private boolean running;
    private boolean closed;

    /**
     * Runs one operation at a time on this engine's workers. Cancellation comes from the caller's
     * {@link CancellationScope}; diagnostics from the caller's {@link DiagnosticContext}.
     */
    private <Result> Result executeOperation(Callable<Result> operation) {
        synchronized (this) {
            ensureOpen();
            if (running) {
                throw new IllegalStateException("JTransientEngine already has an operation in progress.");
            }
            running = true;
        }
        try (WorkerPool.Scope workerScope = workers.open();
             DiagnosticContext.Scope diagnosticScope = DiagnosticContext.openDefaults()) {
            CancellationScope.check();
            Result result = OperationContext.execute(StageId.OPERATION, operation);
            CancellationScope.check();
            return result;
        } finally {
            synchronized (this) {
                running = false;
            }
        }
    }

    /**
     * Creates an engine with one worker thread per available processor and CPU-only compute options.
     */
    public JTransientEngine() {
        this(Runtime.getRuntime().availableProcessors(), ComputeOptions.cpuOnly());
    }

    /**
     * Creates an engine with one worker thread per available processor and the supplied compute options for the
     * faint-mover coarse pass.
     *
     * @param compute OpenCL/CPU compute options; null selects CPU-only defaults
     */
    public JTransientEngine(ComputeOptions compute) {
        this(Runtime.getRuntime().availableProcessors(), compute);
    }

    /** Creates an engine with at most {@code maxWorkers} worker threads; tests use one for a deterministic order. */
    JTransientEngine(int maxWorkers) {
        this(maxWorkers, ComputeOptions.cpuOnly());
    }

    /** Creates an engine with explicit worker cap and compute options. */
    JTransientEngine(int maxWorkers, ComputeOptions compute) {
        this.workers = new WorkerPool(maxWorkers);
        this.computeOptions = compute == null ? ComputeOptions.cpuOnly() : compute;
    }


    /** Copies only the list structure; null is left for the existing named input-validation failure. */
    private static List<ImageFrame> copyFrameList(List<ImageFrame> inputFrames) {
        return inputFrames == null ? null : new ArrayList<>(inputFrames);
    }


    /** Rejects work after {@link #close()}. */
    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("JTransientEngine has been closed.");
        }
    }

    /** Limits parallel full-frame work by the frame count and size. */
    private void limitWorkToFrames(List<ImageFrame> frames) {
        ensureOpen();
        long largestFramePixels = 1L;
        for (ImageFrame frame : frames) {
            largestFramePixels = Math.max(largestFramePixels,
                    (long) frame.pixelData.length * frame.pixelData[0].length);
        }
        workers.limitWork(frames.size(), largestFramePixels);
    }

    /** Reads one original input position. Calls may repeat and run concurrently; return stable, read-only pixels. */
    @FunctionalInterface
    public interface FrameLoader {
        /** Loads the same identity, dimensions, clock and pixels each time until the operation returns. */
        ImageFrame load(int inputPosition) throws Exception;

        /**
         * Reads {@code rowCount} consecutive rows starting at {@code startRow} of {@code inputPosition} without
         * forcing a full-frame load when the backing store supports partial reads. Defaults to slicing {@link #load}.
         */
        default short[][] loadRows(int inputPosition, int startRow, int rowCount) throws Exception {
            short[][] full = load(inputPosition).pixelData;
            short[][] slice = new short[rowCount][];
            System.arraycopy(full, startRow, slice, 0, rowCount);
            return slice;
        }

        /**
         * Optional lifecycle notification emitted right after quality control selects the kept input positions;
         * rejected positions will not be requested again by this run.
         */
        default void onFramesSelected(int[] keptInputPositions) {
        }

        /**
         * Optional hint returning the caller's currently resident frame pixel bytes, or {@code -1} when unknown.
         */
        default long residentFrameBytes() {
            return -1L;
        }
    }

    /**
     * Evaluates precisely the pipeline's frame-quality and common-area rejection rules, without transient extraction,
     * stacks, linking or photometry. List order is captured; descriptors/pixels are borrowed read-only until return.
     * The result is detached. The same input validation, cancellation and single-operation rules as runPipeline apply.
     */
    public FrameQualityResult evaluateFrameQuality(List<ImageFrame> inputFrames, DetectionConfig config,
                                                  TransientEngineProgressListener listener) {
        return evaluateFrameQuality(inputFrames, config, listener, List.of());
    }

    /**
     * {@link #evaluateFrameQuality(List, DetectionConfig, TransientEngineProgressListener)} that leaves
     * {@code excludedAreas} out, as {@link #runPipeline(List, DetectionConfig, TransientEngineProgressListener,
     * short[][], PipelineStageObserver, List)} does with the same areas: registration is measured on the whole frames,
     * quality without the areas. The frames stay read-only; each one is measured on a copy with the areas filled.
     *
     * @param excludedAreas rectangles in the frames' pixel coordinates; null or empty for none
     */
    public FrameQualityResult evaluateFrameQuality(List<ImageFrame> inputFrames, DetectionConfig config,
                                                  TransientEngineProgressListener listener,
                                                  List<ExcludedArea> excludedAreas) {
        List<ImageFrame> frames = copyFrameList(inputFrames);
        ExcludedPixels excluded = new ExcludedPixels(excludedAreas);
        return executeOperation(() -> {
            DetectionConfig captured = OperationContext.compute(StageId.INPUT_VALIDATION, null,
                    () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.MASTER_STACK));
            OperationContext.run(StageId.INPUT_VALIDATION, null, () -> InputRules.checkPipelineInput(frames, null));
            return evaluateQualityInternal(frames.size(), frames::get, captured, listener, excluded);
        });
    }

    /**
     * Bounded-memory quality assessment for all inputs. The first pass validates matrices/metadata and measures
     * registration coverage; the second measures quality against the same session area used by detection. Only
     * coverage arrays and scalar measurements survive a read. The loader must supply stable images, and support
     * concurrent independent reads during the second pass. Loader failures retain their cause in operation diagnostics.
     */
    public FrameQualityResult evaluateFrameQuality(int frameCount, FrameLoader loader, DetectionConfig config,
                                                  TransientEngineProgressListener listener) {
        return evaluateFrameQuality(frameCount, loader, config, listener, List.of());
    }

    /**
     * {@link #evaluateFrameQuality(int, FrameLoader, DetectionConfig, TransientEngineProgressListener)} that leaves
     * {@code excludedAreas} out, as detection does with the same areas: registration is measured on the whole frames,
     * quality without the areas. Loaded images stay read-only; each one is measured on a copy with the areas filled,
     * so the second pass holds two images per worker.
     *
     * @param excludedAreas rectangles in the frames' pixel coordinates; null or empty for none
     */
    public FrameQualityResult evaluateFrameQuality(int frameCount, FrameLoader loader, DetectionConfig config,
                                                  TransientEngineProgressListener listener,
                                                  List<ExcludedArea> excludedAreas) {
        ExcludedPixels excluded = new ExcludedPixels(excludedAreas);
        return executeOperation(() -> {
            DetectionConfig captured = OperationContext.compute(StageId.INPUT_VALIDATION, null,
                    () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.MASTER_STACK));
            OperationContext.run(StageId.INPUT_VALIDATION, null, () -> {
                if (frameCount < 1) throw new IllegalArgumentException("No frames to process.");
                Objects.requireNonNull(loader, "loader");
            });
            return evaluateQualityInternal(frameCount, loader, captured, listener, excluded);
        });
    }

    /**
     * One frame measured by the front end: its scalar identity, its quality measurement (changed in place by the frame
     * selection), its registration, and its extracted sources when the caller asked for them. Owns no image buffer.
     */
    private record MeasuredFrame(InputRules.FrameFacts facts, FrameQualityAnalyzer.FrameMetrics metrics,
                                 FrameRegistration registration, SourceExtractor.ExtractionResult extraction) { }

    /**
     * The registration of a session's frames: their checked identities in sequence order, the drift analysis, the
     * area where quality is measured (every registered frame has data there, less the excluded areas), and each
     * frame's registration by sequence index.
     */
    record SessionRegistration(List<InputRules.FrameFacts> facts, FrameDriftAnalyzer.DriftAnalysisResult drift,
                                       QualityArea quality, Map<Integer, FrameRegistration> registrations) { }

    /** Told after each frame of a front-end pass, for the caller's own progress text; calls arrive in order. */
    @FunctionalInterface
    interface FrameStep {
        void done(int completed, int total);
    }

    /** A caller's own work on a frame of the second pass, on the pixels as detection sees them. */
    @FunctionalInterface
    private interface FrameWork {
        SourceExtractor.ExtractionResult apply(ImageFrame frame, short[][] pixels) throws Exception;
    }

    /**
     * First pass of the front end that detection, the master stack and quality control share. Reads every frame
     * once through {@code loader} (a frame in memory, or one read when asked), checks it, and measures its
     * registration from its own borders, before any excluded area is filled. Then applies the session's input
     * rules and builds the quality area without {@code excluded}. Keeps no pixels.
     */
    static SessionRegistration registerSession(int frameCount, FrameLoader loader, ExcludedPixels excluded,
                                                       PipelineTelemetry telemetry, FrameStep step) throws Exception {
        List<InputRules.FrameFacts> facts = new ArrayList<>(frameCount);
        List<Pixel> driftPoints = new ArrayList<>();
        List<Integer> failedRegistrations = new ArrayList<>();
        List<FrameCoverage> coverages = new ArrayList<>();
        // A frame the caller left out keeps its registration (for its own record) but does not shape the session's
        // drift, padding or quality area.
        List<FrameCoverage> sessionCoverages = new ArrayList<>();
        List<Integer> leftOut = new ArrayList<>();
        int maxPadding = 0;
        for (int i = 0; i < frameCount; i++) {
            CancellationScope.check();
            int position = i;
            ImageFrame frame = OperationContext.call(StageId.INPUT_VALIDATION, new FrameIdentity(i, null),
                    () -> loader.load(position));
            InputRules.FrameFacts checked = OperationContext.compute(StageId.INPUT_VALIDATION, null,
                    () -> InputRules.checkFrame(frame, position));
            facts.add(checked);
            FrameDriftAnalyzer.DriftAnalysisResult measured = OperationContext.compute(StageId.REGISTRATION,
                    new FrameIdentity(frame.sequenceIndex, frame.filename),
                    () -> FrameDriftAnalyzer.analyze(List.of(frame)));
            coverages.addAll(measured.frameCoverages);
            if (frame.excluded) {
                leftOut.add(frame.sequenceIndex);
            } else {
                driftPoints.addAll(measured.driftPoints);
                failedRegistrations.addAll(measured.failedRegistrationFrames);
                sessionCoverages.addAll(measured.frameCoverages);
                maxPadding = Math.max(maxPadding, measured.maxPaddingPixels);
            }
            if (step != null) step.done(i + 1, frameCount);
        }
        OperationContext.run(StageId.INPUT_VALIDATION, null, () -> InputRules.checkFacts(facts));
        facts.sort(Comparator.comparingInt(InputRules.FrameFacts::sequenceIndex));
        driftPoints.sort(Comparator.comparingDouble(point -> point.value));
        failedRegistrations.sort(Integer::compareTo);
        coverages.sort(Comparator.comparingInt(FrameCoverage::getSequenceIndex));
        var drift = new FrameDriftAnalyzer.DriftAnalysisResult(driftPoints, maxPadding, failedRegistrations, coverages);
        telemetry.driftExcludedFrames.addAll(drift.failedRegistrationFrames);
        leftOut.sort(Integer::compareTo);
        telemetry.userExcludedFrames.addAll(leftOut);
        if (DiagnosticContext.enabled() && !drift.failedRegistrationFrames.isEmpty()) {
            DiagnosticContext.println("DEBUG: Dither Diagnostics left out blank or failed-registration frames "
                    + "(less than half the pixels valid): " + drift.failedRegistrationFrames);
        }
        if (DiagnosticContext.enabled() && drift.maxPaddingPixels > 0) {
            DiagnosticContext.println("DEBUG: Dither Diagnostics found registration padding up to "
                    + drift.maxPaddingPixels + " px.");
        }
        sessionCoverages.sort(Comparator.comparingInt(FrameCoverage::getSequenceIndex));
        QualityArea quality = qualityArea(sessionCoverages, telemetry).excluding(excluded.rectangles());
        return new SessionRegistration(facts, drift, quality, registrationsBySequence(drift));
    }

    /**
     * Second pass of the shared front end: on the operation's workers, reads each frame again, confirms it is the
     * frame the first pass saw, measures its quality in the session's quality area and does the caller's
     * {@code work} on it, if any. The measurements come back in sequence order.
     *
     * @param unfilled excluded areas the frames read here do not hold as fill yet: each frame is then measured on a
     *                 filled copy and stays untouched. Empty when the caller filled its frames in place.
     * @param work extra work on each frame, such as source extraction; null for none
     */
    private static List<MeasuredFrame> measureFrames(SessionRegistration session, FrameLoader loader,
                                                     DetectionConfig config, ExcludedPixels unfilled, FrameWork work,
                                                     FrameStep step) throws Exception {
        int total = session.facts().size();
        AtomicInteger completed = new AtomicInteger();
        List<Callable<MeasuredFrame>> tasks = new ArrayList<>();
        for (InputRules.FrameFacts expected : session.facts()) {
            tasks.add(() -> OperationContext.call(StageId.FRAME_QUALITY,
                    new FrameIdentity(expected.sequenceIndex(), expected.filename()), () -> {
                        CancellationScope.check();
                        ImageFrame frame = loader.load(expected.inputPosition());
                        InputRules.FrameFacts actual = InputRules.checkFrame(frame, expected.inputPosition());
                        if (!expected.equals(actual)) throw new IllegalArgumentException("Frame changed between quality passes: "
                                + expected.filename());
                        short[][] pixels = unfilled.paintedCopy(frame.pixelData);
                        SourceExtractor.ExtractionResult extraction = work == null ? null : work.apply(frame, pixels);
                        FrameQualityAnalyzer.FrameMetrics metrics = OperationContext.compute(StageId.FRAME_QUALITY, null,
                                () -> FrameQualityAnalyzer.evaluateFrame(pixels, config, session.quality().area));
                        metrics.filename = frame.filename;
                        metrics.skyTiles = SkyStructure.tileMap(pixels, session.quality().area, metrics.backgroundMedian);
                        synchronized (completed) { // keeps the reported progress in order across threads
                            int count = completed.incrementAndGet();
                            if (step != null) step.done(count, total);
                        }
                        return new MeasuredFrame(expected, metrics, session.registrations().get(expected.sequenceIndex()),
                                extraction);
                    }));
        }
        List<MeasuredFrame> measured = new ArrayList<>(WorkerPool.invokeAll(tasks));
        measured.sort(Comparator.comparingInt(frame -> frame.facts().sequenceIndex()));
        return measured;
    }

    /**
     * The frames of {@code frames} that a detection run of them keeps, in sequence order: the shared front end and
     * frame selection, without source extraction. The calibrated tuner measures on these. The frames stay read-only;
     * with excluded areas each is measured on a filled copy. Runs on the caller's workers and operation.
     *
     * @param telemetry receives the quality measurements and the rejected frames with their reasons
     */
    static List<ImageFrame> framesDetectionKeeps(List<ImageFrame> frames, DetectionConfig config,
                                                 List<ExcludedArea> excludedAreas, PipelineTelemetry telemetry) throws Exception {
        List<ImageFrame> ordered = new ArrayList<>(frames);
        ordered.sort(Comparator.comparingInt(frame -> frame.sequenceIndex));
        ExcludedPixels excluded = new ExcludedPixels(excludedAreas);
        telemetry.totalFramesLoaded = ordered.size();
        SessionRegistration session = registerSession(ordered.size(), ordered::get, excluded, telemetry, null);
        List<MeasuredFrame> measured = measureFrames(session, ordered::get, config, excluded, null, null);
        selectAndRecordQuality(measured, telemetry, session.drift().frameCoverages, session.quality(), config);
        List<ImageFrame> kept = new ArrayList<>();
        for (MeasuredFrame frame : measured) {
            if (!frame.metrics().isRejected) kept.add(ordered.get(frame.facts().inputPosition()));
        }
        return kept;
    }

    /**
     * Quality control alone: the shared front end and frame selection, reading frames through the loader so that
     * only a few are in memory, and measuring each on a filled copy so the caller's pixels stay read-only.
     */
    private FrameQualityResult evaluateQualityInternal(int frameCount, FrameLoader loader, DetectionConfig config,
                                                       TransientEngineProgressListener listener,
                                                       ExcludedPixels excludedPixels) throws Exception {
        PipelineTelemetry telemetry = new PipelineTelemetry();
        telemetry.totalFramesLoaded = frameCount;
        SessionRegistration session = registerSession(frameCount, loader, excludedPixels, telemetry, (done, total) -> {
            if (listener != null) OperationContext.notify(listener::onProgressUpdate, done * 30 / total,
                    "Checking registration and coverage " + done + " of " + total);
        });
        InputRules.FrameFacts first = session.facts().get(0);
        workers.limitWork(frameCount, (long) first.width() * first.height() * (excludedPixels.isEmpty() ? 1 : 2));
        List<MeasuredFrame> measured = measureFrames(session, loader, config, excludedPixels, null, (done, total) -> {
            if (listener != null) OperationContext.notify(listener::onProgressUpdate, 30 + done * 60 / total,
                    "Measuring frame quality " + done + " of " + total);
        });
        if (listener != null) OperationContext.notify(listener::onProgressUpdate, 95, "Applying session quality thresholds...");
        selectAndRecordQuality(measured, telemetry, session.drift().frameCoverages, session.quality(), config);
        if (listener != null) OperationContext.notify(listener::onProgressUpdate, 100, "Quality control complete");
        return FrameQualityResult.capture(telemetry, session.registrations());
    }

    /**
     * Generates the Master Stack independently so it can be reused across iterative pipeline runs.
     * Highly optimized: Skips transient extraction and only runs quality analysis to drop outliers.
     *
     * <p>A private list copy is ordered by {@link ImageFrame#sequenceIndex}; caller order is preserved.
     * Frame descriptors and pixel buffers remain borrowed, not cloned.</p>
     *
     * @param inputFrames frames to evaluate and stack
     * @param config pipeline configuration
     * @param listener optional progress listener
     * @return median master stack built from the retained frames
     * @throws io.github.ppissias.jtransient.execution.OperationFailedException if frame evaluation or stack generation fails
     */
    public short[][] generateMasterStack(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener) {
        return generateMasterStackWithDetails(inputFrames, config, listener).masterStack;
    }

    /** A master stack and the frames it was built from. */
    public static final class MasterStackResult {
        /** Median master stack of the kept frames. */
        public final short[][] masterStack;
        /** Sequence indices of the frames in the stack. */
        public final List<Integer> keptFrames;
        /** Frames left out, with the reason, as in the pipeline telemetry. */
        public final List<PipelineTelemetry.FrameRejectionStat> rejectedFrames;

        MasterStackResult(short[][] masterStack, List<Integer> keptFrames, List<PipelineTelemetry.FrameRejectionStat> rejectedFrames) {
            this.masterStack = masterStack;
            this.keptFrames = keptFrames;
            this.rejectedFrames = rejectedFrames;
        }
    }

    /**
     * Builds the master stack exactly as the pipeline does: the same drift analysis, quality metrics and frame
     * selection ({@link #rejectUnusableFrames}), then the median of the kept frames. The caller's configuration is
     * not changed.
     */
    public MasterStackResult generateMasterStackWithDetails(List<ImageFrame> inputFrames, DetectionConfig config,
                                                            TransientEngineProgressListener listener) {
        return generateMasterStackWithDetails(inputFrames, config, listener, List.of());
    }

    /**
     * {@link #generateMasterStackWithDetails(List, DetectionConfig, TransientEngineProgressListener)} that leaves
     * {@code excludedAreas} out, as {@link #runPipeline(List, DetectionConfig, TransientEngineProgressListener,
     * short[][], PipelineStageObserver, List)} does: the frame selection measures quality without them, and the stack
     * holds registration fill (0 ADU) inside them. The borrowed frames are filled during the call and restored before
     * it returns, as in that run.
     *
     * @param excludedAreas rectangles in the frames' pixel coordinates; null or empty for none
     */
    public MasterStackResult generateMasterStackWithDetails(List<ImageFrame> inputFrames, DetectionConfig config,
                                                            TransientEngineProgressListener listener,
                                                            List<ExcludedArea> excludedAreas) {
        List<ImageFrame> operationFrames = copyFrameList(inputFrames);
        ExcludedPixels excluded = new ExcludedPixels(excludedAreas);
        return executeOperation(() -> {
            try {
                return generateMasterStackWithDetailsInternal(operationFrames,
                        OperationContext.compute(StageId.INPUT_VALIDATION, null, () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.MASTER_STACK)),
                        listener, excluded);
            } finally {
                excluded.restore();
            }
        });
    }

    private MasterStackResult generateMasterStackWithDetailsInternal(List<ImageFrame> inputFrames, DetectionConfig config,
                                                            TransientEngineProgressListener listener,
                                                            ExcludedPixels excluded) throws Exception {
        ensureOpen();
        OperationContext.run(StageId.INPUT_VALIDATION, null, () -> InputRules.checkPipelineInput(inputFrames, null));
        limitWorkToFrames(inputFrames);
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 0, "Evaluating frames for Master Stack...");
        }

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n--- JTRANSIENT: PRE-COMPUTING MASTER STACK ---");
        }

        PipelineTelemetry telemetry = new PipelineTelemetry();
        inputFrames.sort(Comparator.comparingInt(f -> f.sequenceIndex));
        // The pipeline's front end without source extraction: registration from the whole frames, then the excluded
        // areas become fill, quality is measured and the frames are selected.
        SessionRegistration session = registerSession(inputFrames.size(), inputFrames::get, excluded, telemetry, null);
        for (ImageFrame frame : inputFrames) {
            excluded.paint(frame.pixelData);
        }
        List<MeasuredFrame> measured = measureFrames(session, inputFrames::get, config, ExcludedPixels.NONE, null,
                (done, total) -> {
                    if (listener != null) {
                        int progress = (int) ((done / (double) total) * 50.0);
                        OperationContext.notify(listener::onProgressUpdate, progress, "Evaluating frame " + done + " of " + total);
                    }
                });

        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 55, "Filtering outlier frames...");
        }

        selectAndRecordQuality(measured, telemetry, session.drift().frameCoverages, session.quality(), config);

        List<ImageFrame> cleanFrames = new ArrayList<>();
        List<Integer> keptFrames = new ArrayList<>();
        for (MeasuredFrame frame : measured) {
            if (!frame.metrics().isRejected) {
                cleanFrames.add(inputFrames.get(frame.facts().inputPosition()));
                keptFrames.add(frame.facts().sequenceIndex());
            }
        }
        List<PipelineTelemetry.FrameRejectionStat> rejectedFrames = new ArrayList<>(telemetry.rejectedFrames);

        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 60, "Stacking " + cleanFrames.size() + " clean frames...");
        }

        return new MasterStackResult(OperationContext.compute(StageId.MEDIAN_STACK, null, () -> MasterMapGenerator.createMedianMasterStack(cleanFrames)), keptFrames, rejectedFrames);
    }

    /**
     * Entry point for the JTransient library.
     * Convenience wrapper that calculates the master stack automatically.
     *
     * <p>A private list copy is ordered by {@link ImageFrame#sequenceIndex}; caller order is preserved.
     * Frame descriptors and pixel buffers remain borrowed, not cloned.</p>
     *
     * @param inputFrames frames to process
     * @param config pipeline configuration
     * @param listener optional progress listener
     * @return full pipeline output bundle
     * @throws io.github.ppissias.jtransient.execution.OperationFailedException if extraction, stacking, tracking, or residual analysis fails
     */
    public PipelineResult runPipeline(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener) {
        return runPipeline(inputFrames, config, listener, null);
    }

    /**
     * Runs the pipeline up to detecting the transients (extracted objects) for all frames and does no further processing.
     * Generates a median master stack automatically to apply the Veto Mask.
     *
     * <p>A private list copy is ordered by {@link ImageFrame#sequenceIndex}; caller order is preserved.
     * Frame descriptors and pixel buffers remain borrowed, not cloned.</p>
     *
     * @param inputFrames frames to process
     * @param config pipeline configuration
     * @param listener optional progress listener
     * @return per-frame transient exports after the stationary-star veto
     * @throws io.github.ppissias.jtransient.execution.OperationFailedException if extraction, master-stack generation, or vetoing fails
     */
    public List<FrameTransients> detectTransients(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener) {
        return detectTransients(inputFrames, config, listener, null);
    }

    /**
     * Runs the pipeline up to detecting the transients for all frames and does no further processing.
     * Uses the provided master stack to successfully apply the Veto Mask.
     *
     * <p>A private list copy is ordered by {@link ImageFrame#sequenceIndex}; caller order is preserved.
     * Frame descriptors and pixel buffers remain borrowed, not cloned.</p>
     *
     * @param inputFrames frames to process
     * @param config pipeline configuration
     * @param listener optional progress listener
     * @param providedMasterStack optional precomputed median master stack
     * @return per-frame transient exports after the stationary-star veto
     * @throws io.github.ppissias.jtransient.execution.OperationFailedException if extraction or vetoing fails
     */
    public List<FrameTransients> detectTransients(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener, short[][] providedMasterStack) {
        List<ImageFrame> operationFrames = copyFrameList(inputFrames);
        return executeOperation(() -> detectTransientsInternal(operationFrames,
                OperationContext.compute(StageId.INPUT_VALIDATION, null, () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.TRANSIENTS)), listener, providedMasterStack,
                List.of())).frames();
    }

    /**
     * Runs the same transient detection and also keeps the frame selection, master stars and star mask, so one frame
     * can be re-detected later without building the reference again.
     */
    public TransientInspection inspectTransients(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener) {
        return inspectTransients(inputFrames, config, listener, List.of());
    }

    /**
     * {@link #inspectTransients(List, DetectionConfig, TransientEngineProgressListener)} that leaves
     * {@code excludedAreas} out, as {@link #runPipeline(List, DetectionConfig, TransientEngineProgressListener,
     * short[][], PipelineStageObserver, List)} does. The borrowed frames are filled during the call and restored before
     * it returns; the reference keeps the areas, so {@link #redetectFrame} measures a filled copy of its frame.
     *
     * @param excludedAreas rectangles in the frames' pixel coordinates; null or empty for none
     */
    public TransientInspection inspectTransients(List<ImageFrame> inputFrames, DetectionConfig config,
                                                 TransientEngineProgressListener listener,
                                                 List<ExcludedArea> excludedAreas) {
        List<ImageFrame> operationFrames = copyFrameList(inputFrames);
        List<ExcludedArea> areas = excludedAreas == null ? List.of() : List.copyOf(excludedAreas);
        return executeOperation(() -> detectTransientsInternal(operationFrames,
                OperationContext.compute(StageId.INPUT_VALIDATION, null, () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.TRANSIENTS)), listener, null,
                areas));
    }

    /**
     * Re-detects one kept frame with new per-frame settings against a reference from {@link #inspectTransients}.
     * The master stack and star mask are not rebuilt.
     */
    public FrameTransients redetectFrame(TransientReference reference, int keptIndex, DetectionConfig config) {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(config, "config");
        ImageFrame frame = reference.keptFrames().get(keptIndex);
        return executeOperation(() -> redetectFrameInternal(reference, frame,
                OperationContext.compute(StageId.INPUT_VALIDATION, null, () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.TRANSIENTS))));
    }

    private FrameTransients redetectFrameInternal(TransientReference reference, ImageFrame frame, DetectionConfig config) {
        ensureOpen();
        // The inspection restored its frames; the areas it left out are filled again, in a copy.
        short[][] pixels = new ExcludedPixels(reference.excludedAreas()).paintedCopy(frame.pixelData);
        SourceExtractor.ExtractionResult extracted = extractFrame(frame, pixels, config, reference.backgroundArea(),
                reference.searchArea());
        if (reference.sessionArea() != null) {
            extracted.objects.removeIf(object -> !SourceExtractor.isInside(object, reference.sessionArea()));
        }
        int height = frame.pixelData.length;
        int width = frame.pixelData[0].length;
        TrackLinker.TransientsFilterResult filtered = OperationContext.compute(StageId.TRANSIENT_VETO, null, () -> TrackLinker.filterTransients(
                List.of(extracted.objects), reference.masterStars(), config, null, width, height, reference.starMask()));
        return new FrameTransients(frame.filename, filtered.allTransients.get(0), extracted);
    }

    /**
     * The per-frame source extraction of detection and of a frame re-detection: the sources of {@code pixels} (the
     * frame as detection sees it) with the per-frame settings, the sky measured in {@code backgroundArea}, each
     * source stamped with its frame's identity and time.
     */
    private static SourceExtractor.ExtractionResult extractFrame(ImageFrame frame, short[][] pixels, DetectionConfig config,
                                                                DataArea backgroundArea, DataArea searchArea) {
        SourceExtractor.ExtractionResult extracted = OperationContext.compute(StageId.FRAME_EXTRACTION, null,
                () -> SourceExtractor.extractSources(pixels, config.detectionSigmaMultiplier, config.minDetectionPixels,
                        config, backgroundArea, searchArea));
        for (DetectedObject object : extracted.objects) {
            object.sourceFrameIndex = frame.sequenceIndex;
            object.sourceFilename = frame.filename;
            object.timestamp = frame.timestamp;
            object.exposureDuration = frame.exposureDuration;
        }
        return extracted;
    }

    private TransientInspection detectTransientsInternal(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener, short[][] providedMasterStack,
                                                         List<ExcludedArea> excludedAreas) throws Exception {
        ExcludedPixels excluded = new ExcludedPixels(excludedAreas);
        try {
            return detectTransientsInternal(inputFrames, config, listener, providedMasterStack, excluded);
        } finally {
            excluded.restore();
        }
    }

    private TransientInspection detectTransientsInternal(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener, short[][] providedMasterStack,
                                                         ExcludedPixels excluded) throws Exception {
        ensureOpen();
        OperationContext.run(StageId.INPUT_VALIDATION, null, () -> InputRules.checkPipelineInput(inputFrames, providedMasterStack));
        ExtractedFramesContext context = extractSourcesFromFrames(inputFrames, config, listener, null, excluded);
        excluded.paint(providedMasterStack);

        if (providedMasterStack != null) {
            if (listener != null) OperationContext.notify(listener::onProgressUpdate, 45, "Using pre-computed Master Stack for Veto Mask...");
        } else {
            if (listener != null) OperationContext.notify(listener::onProgressUpdate, 45, "Generating Median Master Stack for Veto Mask...");
        }

        if (listener != null) OperationContext.notify(listener::onProgressUpdate, 48, "Extracting Master Star Map...");

        MasterReferenceAnalyzer.MasterReferenceAnalysis masterReference = OperationContext.compute(StageId.MASTER_REFERENCE, null, () -> MasterReferenceAnalyzer.analyze(
                context.cleanFrames,
                providedMasterStack,
                config,
                excluded.rectangles()
        ));
        short[][] masterStackData = masterReference.masterStackData;
        List<DetectedObject> masterStars = masterReference.masterStars;
        int sensorHeight = masterReference.sensorHeight;
        int sensorWidth = masterReference.sensorWidth;

        TransientEngineProgressListener proxyListener;
        if (listener != null) {
            proxyListener = (percentage, message) -> OperationContext.notify(listener::onProgressUpdate, 60 + (int) (percentage * 0.40), message); // Scale 0-100 to 60-100
        } else {
            proxyListener = null;
        }

        List<List<DetectedObject>> cleanFramesObjects = new ArrayList<>();
        for (SourceExtractor.ExtractionResult extRes : context.cleanFramesData) {
            cleanFramesObjects.add(extRes.objects);
        }

        TrackLinker.TransientsFilterResult filterResult = OperationContext.compute(StageId.TRANSIENT_VETO, null, () -> TrackLinker.filterTransients(
                cleanFramesObjects, masterStars, config, proxyListener, sensorWidth, sensorHeight));
        context.labelTrackerFrames(filterResult.telemetry);
        
        if (listener != null) OperationContext.notify(listener::onProgressUpdate, 100, "Transient Extraction Complete!");

        List<FrameTransients> finalResult = new ArrayList<>();
        for (int i = 0; i < context.cleanFrames.size(); i++) {
            finalResult.add(new FrameTransients(
                    context.cleanFrames.get(i).filename,
                    filterResult.allTransients.get(i),
                    context.cleanFramesData.get(i)
            ));
        }
        TransientReference reference = new TransientReference(
                context.cleanFrames,
                context.backgroundArea,
                context.searchArea,
                context.dataArea,
                masterStars,
                filterResult.masterVetoMask,
                config.masterSigmaMultiplier,
                config.masterGrowSigmaMultiplier,
                config.masterMinDetectionPixels,
                config.maxStarJitter,
                excluded.areas());
        return new TransientInspection(reference, finalResult);
    }

    /**
     * Does exactly the same processing as the first phases of runPipeline up to detecting the transients,
     * returning the full context so it can be reused by runPipeline.
     *
     * @param inputFrames frames to process
     * @param config pipeline configuration
     * @param listener optional progress listener
     * @return extraction context reused by the full pipeline and transient-only path
     */
    private ExtractedFramesContext extractSourcesFromFrames(List<ImageFrame> inputFrames, DetectionConfig config,
                                                             TransientEngineProgressListener listener,
                                                             PipelineStageObserver observer,
                                                             ExcludedPixels excluded) throws Exception {
        long startNanos = System.nanoTime();
        limitWorkToFrames(inputFrames);
        PipelineTelemetry telemetry = new PipelineTelemetry();
        telemetry.totalFramesLoaded = inputFrames.size();

        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 0, "Initializing pipeline...");
        }

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n--- JTRANSIENT: PHASE 1 (Extraction) ---");
        }
        notifyStarted(observer, "Source extraction");

        // =================================================================
        // --- NEW: DITHER & DRIFT DIAGNOSTICS ---
        // =================================================================
        long stageStartedNanos = System.nanoTime();
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 0, "Analyzing sequence dither and corner drift...");
        }
        // Ensure input frames are sorted chronologically before processing
        inputFrames.sort(Comparator.comparingInt(f -> f.sequenceIndex));
        SessionRegistration session = registerSession(inputFrames.size(), inputFrames::get, excluded, telemetry,
                (done, total) -> {
                    if (wantsLiveUpdate(observer)) {
                        notifyLive(observer, new LiveSnapshot("Frame registration", inputFrames.get(done - 1).sequenceIndex,
                                "Measuring drift and registration · frame " + done + " of " + total, null, null));
                    }
                });
        // Excluded areas become fill only now, so the registration above still sees each frame's own borders.
        for (ImageFrame frame : inputFrames) {
            excluded.paint(frame.pixelData);
        }
        List<Pixel> driftPoints = new ArrayList<>(session.drift().driftPoints);
        QualityArea quality = session.quality();
        Map<Integer, FrameRegistration> registrations = session.registrations();
        telemetry.recordStage(PipelineTelemetry.Stage.DRIFT_ANALYSIS, stageStartedNanos);
        stageStartedNanos = System.nanoTime();

        // Objects are kept up to the image edge here; after quality control only those inside the area where every
        // kept frame has image data remain.
        DataArea wholeFrame = DataArea.fullFrame(inputFrames.get(0).pixelData[0].length, inputFrames.get(0).pixelData.length);

        // The shared second pass, with source extraction as this caller's work on each frame.
        List<MeasuredFrame> measured = measureFrames(session, inputFrames::get, config, ExcludedPixels.NONE, (frame, pixels) -> {
            SourceExtractor.ExtractionResult extResult = extractFrame(frame, pixels, config, quality.area, wholeFrame);
            List<DetectedObject> objectsInFrame = extResult.objects;
            if (wantsLiveUpdate(observer)) {
                int shown = Math.min(32, objectsInFrame.size());
                double[] xs = new double[shown];
                double[] ys = new double[shown];
                int total = objectsInFrame.size();
                for (int i = 0; i < shown; i++) {
                    int index = (int) ((long) i * total / shown);
                    DetectedObject obj = objectsInFrame.get(index);
                    xs[i] = obj.x;
                    ys[i] = obj.y;
                }
                notifyLive(observer, new LiveSnapshot("Source extraction", frame.sequenceIndex,
                        "Source extraction · frame " + (frame.sequenceIndex + 1) + " · "
                                + objectsInFrame.size() + " sources · provisional", xs, ys));
            }
            return extResult;
        }, (done, total) -> {
            // Mapping Phase 1 to 0-40% of the total bar
            if (listener != null) {
                int progress = (int) ((done / (double) total) * 40.0);
                OperationContext.notify(listener::onProgressUpdate, progress, "Extracting features from frame " + done + " of " + total);
            }
        });

        List<PreparedFrame> completedResults = new ArrayList<>();
        for (MeasuredFrame frame : measured) {
            completedResults.add(new PreparedFrame(inputFrames.get(frame.facts().inputPosition()), frame.extraction(),
                    frame.metrics(), frame.registration()));
        }

        // Unpack results & update Telemetry
        for (PreparedFrame result : completedResults) {
            telemetry.totalRawObjectsExtracted += result.extractionResult().objects.size();
            PipelineTelemetry.FrameExtractionStat stat = new PipelineTelemetry.FrameExtractionStat();
            stat.frameIndex = result.frame().sequenceIndex;
            stat.filename = result.metrics().filename;
            stat.objectCount = result.extractionResult().objects.size();
            if (result.extractionResult().backgroundMetrics != null) {
                stat.bgMedian = result.extractionResult().backgroundMetrics.median;
                stat.bgSigma = result.extractionResult().backgroundMetrics.sigma;
            }
            stat.seedThreshold = result.extractionResult().seedThreshold;
            stat.growThreshold = result.extractionResult().growThreshold;
            telemetry.frameExtractionStats.add(stat);
        }

        telemetry.recordStage(PipelineTelemetry.Stage.SOURCE_EXTRACTION, stageStartedNanos);
        stageStartedNanos = System.nanoTime();
        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n--- JTRANSIENT: PHASE 2 & 3 (Quality Filter) ---");
        }

        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 42, "Filtering outlier frames...");
        }

        DataArea selected = selectAndRecordQuality(measured, telemetry,
                session.drift().frameCoverages, quality, config);
        DataArea dataArea = selected == null ? null : selected.excluding(excluded.rectangles());
        List<PreparedFrame> retainedFrames = PreparedFrame.retained(completedResults);
        List<SourceExtractor.ExtractionResult> cleanFramesData = retainedFrames.stream()
                .map(PreparedFrame::extractionResult).toList();
        if (dataArea != null) {
            // Outside this area some kept frame has no data, so the median stack and the star mask are wrong there.
            for (SourceExtractor.ExtractionResult frameData : cleanFramesData) {
                frameData.objects.removeIf(object -> !SourceExtractor.isInside(object, dataArea));
            }
        }
        telemetry.recordStage(PipelineTelemetry.Stage.QUALITY_FILTERING, stageStartedNanos);
        return new ExtractedFramesContext(
                retainedFrames,
                telemetry,
                startNanos,
                driftPoints,
                dataArea,
                quality.area,
                wholeFrame,
                registrations
        );
    }

    /** Applies the same rejection priorities and copies the same scalar telemetry for detection and QC-only runs. */
    private static DataArea selectAndRecordQuality(List<MeasuredFrame> measured, PipelineTelemetry telemetry,
                                                   List<FrameCoverage> coverages, QualityArea quality,
                                                   DetectionConfig config) {
        SessionEvaluator.SessionThresholds sessionThresholds = OperationContext.compute(StageId.FRAME_SELECTION, null,
                () -> rejectUnusableFrames(measured, telemetry.driftExcludedFrames, quality.coverageOutliers, config));
        telemetry.qualityThresholds.available = sessionThresholds.available;
        telemetry.qualityThresholds.medianStarCount = sessionThresholds.medianStarCount;
        telemetry.qualityThresholds.minAllowedStarCount = sessionThresholds.minAllowedStarCount;
        telemetry.qualityThresholds.maxAllowedFwhm = sessionThresholds.maxAllowedFwhm;
        telemetry.qualityThresholds.maxAllowedEccentricity = sessionThresholds.maxAllowedEccentricity;
        telemetry.qualityThresholds.maxAllowedBrightStarEccentricity = sessionThresholds.maxAllowedBrightStarEccentricity;
        // After the other rules, so that their rejected frames stay out of the reference and the neighbours.
        if (!measured.isEmpty()) {
            InputRules.FrameFacts first = measured.get(0).facts();
            RegistrationCheck.Result registration = OperationContext.compute(StageId.FRAME_SELECTION, null,
                    () -> RegistrationCheck.evaluate(measured.stream().map(MeasuredFrame::metrics).toList(),
                            first.width(), first.height(), config));
            recordRegistrationCheck(registration, telemetry.registrationCheck);
            boolean[] rejected = new boolean[measured.size()];
            for (int i = 0; i < rejected.length; i++) rejected[i] = measured.get(i).metrics().isRejected;
            TransparencyCheck.Result transparency = OperationContext.compute(StageId.FRAME_SELECTION, null,
                    () -> TransparencyCheck.evaluate(measured.stream()
                            .map(frame -> frame.extraction() == null ? null : frame.extraction().objects).toList(), rejected));
            recordTransparencyCheck(transparency, measured, telemetry.transparencyCheck);
        }

        // Uneven sky: a flag against the kept frames' typical sky; nothing is rejected for it.
        boolean[] keptForSky = new boolean[measured.size()];
        for (int i = 0; i < measured.size(); i++) keptForSky[i] = !measured.get(i).metrics().isRejected;
        double[] skyStructure = SkyStructure.structure(measured.stream().map(frame -> frame.facts().excluded() ? null
                : frame.metrics().skyTiles).toList(), keptForSky);
        double skyLimit = SkyStructure.limit(skyStructure, keptForSky);
        telemetry.qualityThresholds.skyStructureLimit = skyLimit;

        for (int i = 0; i < measured.size(); i++) {
            MeasuredFrame prepared = measured.get(i);
            FrameQualityAnalyzer.FrameMetrics metrics = prepared.metrics();
            PipelineTelemetry.FrameQualityStat qualityStat = new PipelineTelemetry.FrameQualityStat();
            qualityStat.excluded = prepared.facts().excluded();
            qualityStat.skyStructure = skyStructure[i];
            qualityStat.unevenSky = Double.isFinite(skyLimit) && skyStructure[i] > skyLimit;
            qualityStat.frameIndex = prepared.facts().sequenceIndex();
            qualityStat.filename = metrics.filename;
            qualityStat.backgroundMedian = metrics.backgroundMedian;
            qualityStat.backgroundNoise = metrics.backgroundNoise;
            qualityStat.medianFWHM = metrics.medianFWHM;
            qualityStat.medianEccentricity = metrics.medianEccentricity;
            qualityStat.brightStarMedianEccentricity = metrics.brightStarMedianEccentricity;
            qualityStat.starCount = metrics.starCount;
            qualityStat.usableShapeStarCount = metrics.usableShapeStarCount;
            qualityStat.brightStarShapeStarCount = metrics.brightStarShapeStarCount;
            qualityStat.fwhmStarCount = metrics.fwhmStarCount;
            qualityStat.rejected = metrics.isRejected;
            qualityStat.rejectionReason = metrics.rejectionReason;
            telemetry.frameQualityStats.add(qualityStat);

            if (metrics.isRejected) {
                telemetry.totalFramesRejected++;
                PipelineTelemetry.FrameRejectionStat rejStat = new PipelineTelemetry.FrameRejectionStat();
                rejStat.frameIndex = prepared.facts().sequenceIndex();
                rejStat.filename = metrics.filename;
                rejStat.reason = metrics.rejectionReason;
                rejStat.medianEccentricity = metrics.medianEccentricity;
                rejStat.brightStarMedianEccentricity = metrics.brightStarMedianEccentricity;
                rejStat.brightStarShapeStarCount = metrics.brightStarShapeStarCount;
                telemetry.rejectedFrames.add(rejStat);
            } else {
                telemetry.totalFramesKept++;
            }
        }

        FaintStreakSearch.Width starWidth = FaintStreakSearch.width(measured.stream().map(MeasuredFrame::metrics)
                .filter(metrics -> !metrics.isRejected).toList(), config);
        telemetry.starWidth.fwhmPixels = starWidth.fwhm();
        telemetry.starWidth.source = starWidth.source.name();
        telemetry.starWidth.frames = starWidth.frames;
        telemetry.starWidth.stars = starWidth.stars;
        return sessionDataArea(coverages, measured.stream().filter(frame -> !frame.metrics().isRejected).toList(), telemetry);
    }

    /** Copies the registration check's result into its telemetry record. */
    private static void recordRegistrationCheck(RegistrationCheck.Result result,
                                                PipelineTelemetry.RegistrationCheckTelemetry target) {
        target.available = result.available;
        target.reason = result.reason;
        target.fwhmPixels = result.fwhmPixels;
        target.framesMeasured = result.framesMeasured;
        target.referenceStars = result.referenceStars;
        target.framesRejected = result.framesRejected;
        target.largestKeptJumpFwhm = result.largestKeptJumpFwhm;
        target.overallCreepFwhm = result.overallCreepFwhm;
        target.creepLimitFwhm = result.creepLimitFwhm;
        target.zones = RegistrationCheck.ZONES;
        target.width = result.width;
        target.height = result.height;
        target.zoneCreepFwhm = new double[RegistrationCheck.ZONES * RegistrationCheck.ZONES];
        target.zoneStars = new int[RegistrationCheck.ZONES * RegistrationCheck.ZONES];
        for (int row = 0; row < RegistrationCheck.ZONES; row++) {
            for (int column = 0; column < RegistrationCheck.ZONES; column++) {
                target.zoneCreepFwhm[row * RegistrationCheck.ZONES + column] = result.zoneCreepFwhm[row][column];
                target.zoneStars[row * RegistrationCheck.ZONES + column] = result.zoneStars[row][column];
            }
        }
    }

    /** Copies the transparency check's result into its telemetry record. */
    private static void recordTransparencyCheck(TransparencyCheck.Result result, List<MeasuredFrame> measured,
                                                PipelineTelemetry.TransparencyCheckTelemetry target) {
        target.available = result.available;
        target.reason = result.reason;
        target.referenceStars = result.referenceStars;
        target.framesMeasured = result.framesMeasured;
        target.lossLimitMagnitudes = TransparencyCheck.LOSS_LIMIT_MAGNITUDES;
        if (!result.available) return;
        for (int i = 0; i < measured.size(); i++) {
            double loss = result.lossMagnitudes[i];
            if (Double.isNaN(loss)) continue;
            PipelineTelemetry.FrameTransparencyStat stat = new PipelineTelemetry.FrameTransparencyStat();
            stat.frameIndex = measured.get(i).facts().sequenceIndex();
            stat.filename = measured.get(i).metrics().filename;
            stat.tooFewStars = Double.isInfinite(loss);
            stat.lossMagnitudes = stat.tooFewStars ? Double.NaN : loss;
            stat.flagged = loss > TransparencyCheck.LOSS_LIMIT_MAGNITUDES;
            if (stat.flagged) target.framesFlagged++;
            if (!stat.tooFewStars && !(loss <= target.largestLossMagnitudes)) target.largestLossMagnitudes = loss;
            target.frames.add(stat);
        }
    }

    private static Map<Integer, FrameRegistration> registrationsBySequence(FrameDriftAnalyzer.DriftAnalysisResult drift) {
        Map<Integer, FrameRegistration> bySequence = new HashMap<>();
        for (FrameRegistration registration : drift.frameRegistrations) {
            bySequence.put(registration.sequenceIndex, registration);
        }
        return bySequence;
    }

    /**
     * The frame selection of the quality stage, shared by the full pipeline and {@link #generateMasterStack}: marks
     * the session outliers (quality settings), the blank or failed-registration frames found by the drift analysis,
     * and the frames that alone shrink the common data area a lot, as rejected. The last two reasons take precedence:
     * they are the cause when such a frame also fails the session statistics.
     *
     * @param preparedFrames associated preparation products, sorted by original sequence index; metrics updated in place
     * @param driftExcludedFrames sequence indices of blank or failed-registration frames
     * @param coverageOutliers rejection reasons of the frames that alone shrink the common data area, by sequence index
     * @return the session thresholds used for the outlier rejection
     */
    private static SessionEvaluator.SessionThresholds rejectUnusableFrames(List<MeasuredFrame> preparedFrames,
                                                                          Collection<Integer> driftExcludedFrames,
                                                                          Map<Integer, String> coverageOutliers,
                                                                          DetectionConfig config) {
        // The frames the caller left out do not count towards the session's statistics.
        List<FrameQualityAnalyzer.FrameMetrics> sessionMetrics = preparedFrames.stream()
                .filter(frame -> !frame.facts().excluded()).map(MeasuredFrame::metrics).toList();
        SessionEvaluator.SessionThresholds thresholds = SessionEvaluator.rejectOutlierFrames(sessionMetrics, config);
        for (MeasuredFrame prepared : preparedFrames) {
            FrameQualityAnalyzer.FrameMetrics metrics = prepared.metrics();
            int sequenceIndex = prepared.facts().sequenceIndex();
            if (prepared.facts().excluded()) {
                metrics.isRejected = true;
                metrics.rejectionReason = ImageFrame.EXCLUDED_REASON;
            } else if (driftExcludedFrames.contains(sequenceIndex)) {
                // A partly blank frame can keep enough stars to pass the session statistics, but its sky does
                // not match the other frames.
                metrics.isRejected = true;
                metrics.rejectionReason = "Blank or failed registration (less than half of the pixels hold image data)";
            } else if (coverageOutliers.containsKey(sequenceIndex)) {
                metrics.isRejected = true;
                metrics.rejectionReason = coverageOutliers.get(sequenceIndex);
            }
        }
        return thresholds;
    }

    /** The area where every registered frame has image data, and the frames rejected for shrinking it a lot. */
    static final class QualityArea {
        /** Where the sky and the quality metrics are measured; null when no frame passed the drift analysis. */
        final DataArea area;
        /** Rejection reasons by sequence index. */
        final Map<Integer, String> coverageOutliers;

        private QualityArea(DataArea area, Map<Integer, String> coverageOutliers) {
            this.area = area;
            this.coverageOutliers = coverageOutliers;
        }

        /** The same area without the excluded rectangles, each {first column, first row, width, height}. */
        QualityArea excluding(List<int[]> rectangles) {
            return area == null || rectangles.isEmpty() ? this
                    : new QualityArea(area.excluding(rectangles), coverageOutliers);
        }
    }

    /**
     * The area where every registered frame has image data. A frame that alone shrinks it by at least
     * {@link #MAX_SINGLE_FRAME_AREA_LOSS} of the frame is left out and rejected, one at a time and at most a tenth of
     * the frames; a group of frames shifted together is the session's real coverage and stays.
     *
     * @param coverages coverage of every frame that passed the drift analysis
     */
    private static QualityArea qualityArea(List<FrameCoverage> coverages, PipelineTelemetry telemetry) {
        List<FrameCoverage> frames = new ArrayList<>(coverages);
        Map<Integer, String> outliers = new LinkedHashMap<>();
        int maxOutliers = Math.max(1, frames.size() / 10);
        while (frames.size() > 2 && outliers.size() < maxOutliers) {
            List<DataArea.FrameLimit> limits = DataArea.limitingFrames(frames);
            if (limits.isEmpty() || limits.get(0).gainedFraction < MAX_SINGLE_FRAME_AREA_LOSS) {
                break;
            }
            DataArea.FrameLimit worst = limits.get(0);
            outliers.put(worst.sequenceIndex, String.format(Locale.US,
                    "Shifted away from the other frames (without it, every frame has image data on %.1f %% more of the frame)",
                    100 * worst.gainedFraction));
            frames.removeIf(frame -> frame.getSequenceIndex() == worst.sequenceIndex);
        }
        DataArea area = frames.isEmpty() ? null : DataArea.of(frames);
        telemetry.qualityAreaFraction = area == null ? Double.NaN : area.getFraction();
        return new QualityArea(area, outliers);
    }

    /**
     * The area where every kept frame holds image data, and the kept frames that limit it, recorded in the telemetry.
     *
     * @param coverages coverage of every frame that passed the drift analysis
     * @param keptFrames the frames kept by quality control
     * @return the area, or null when no frame was kept
     */
    private static DataArea sessionDataArea(List<FrameCoverage> coverages, List<MeasuredFrame> keptFrames,
                                            PipelineTelemetry telemetry) {
        Map<Integer, FrameCoverage> bySequence = new HashMap<>();
        for (FrameCoverage coverage : coverages) {
            bySequence.put(coverage.getSequenceIndex(), coverage);
        }
        Map<Integer, String> names = new HashMap<>();
        List<FrameCoverage> kept = new ArrayList<>();
        for (MeasuredFrame frame : keptFrames) {
            FrameCoverage coverage = bySequence.get(frame.facts().sequenceIndex());
            if (coverage != null) {
                kept.add(coverage);
                names.put(frame.facts().sequenceIndex(), frame.facts().filename());
            }
        }
        if (kept.isEmpty()) {
            return null;
        }
        DataArea area = DataArea.of(kept);
        telemetry.dataAreaFraction = area.getFraction();
        for (DataArea.FrameLimit limit : DataArea.limitingFrames(kept)) {
            PipelineTelemetry.DataAreaFrameStat stat = new PipelineTelemetry.DataAreaFrameStat();
            stat.frameIndex = limit.sequenceIndex;
            stat.filename = names.get(limit.sequenceIndex);
            stat.gainedFraction = limit.gainedFraction;
            telemetry.dataAreaLimitingFrames.add(stat);
        }
        return area;
    }

    /**
     * Entry point for the JTransient library.
     * Allows passing a pre-computed master stack to bypass the heavy stacking phase during iterative runs.
     *
     * <p>A private list copy is ordered by {@link ImageFrame#sequenceIndex}; caller order is preserved.
     * Frame descriptors and pixel buffers remain borrowed, not cloned.</p>
     *
     * @param inputFrames frames to process
     * @param config pipeline configuration
     * @param listener optional progress listener
     * @param providedMasterStack optional precomputed median master stack
     * @return full pipeline output bundle
     * @throws io.github.ppissias.jtransient.execution.OperationFailedException if extraction, tracking, or residual analysis fails
     */
    public PipelineResult runPipeline(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener, short[][] providedMasterStack) {
        return runPipeline(inputFrames, config, listener, providedMasterStack, null);
    }

    /**
     * {@link #runPipeline(List, DetectionConfig, TransientEngineProgressListener, short[][])} that also hands each
     * finished stage to {@code observer}, for example to show findings while the run continues. The observer cannot
     * change the result: it gets the run's products to read, and its exceptions are reported and ignored.
     *
     * @param observer called on this thread once per finished stage, in order; null for none
     */
    public PipelineResult runPipeline(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener,
                                      short[][] providedMasterStack, PipelineStageObserver observer) {
        return runPipeline(inputFrames, config, listener, providedMasterStack, observer, List.of());
    }

    /**
     * {@link #runPipeline(List, DetectionConfig, TransientEngineProgressListener, short[][], PipelineStageObserver)}
     * that leaves {@code excludedAreas} out of detection: every stage treats their pixels as having no data in every
     * frame, as registration fill. The frames' registration is measured from their borders first, so excluded edge
     * strips do not hide the dither. During the run the engine writes the fill level into these areas of the borrowed
     * frames and of {@code providedMasterStack}, and writes the original values back before returning, also on failure
     * or cancellation; it keeps a copy of the excluded pixels only.
     *
     * @param excludedAreas rectangles in the frames' pixel coordinates; null or empty for none
     */
    public PipelineResult runPipeline(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener,
                                      short[][] providedMasterStack, PipelineStageObserver observer,
                                      List<ExcludedArea> excludedAreas) {
        List<ImageFrame> operationFrames = copyFrameList(inputFrames);
        List<ExcludedArea> areas = excludedAreas == null ? List.of() : List.copyOf(excludedAreas);
        return executeOperation(() -> runPipelineInternal(operationFrames,
                OperationContext.compute(StageId.INPUT_VALIDATION, null, () -> DetectionConfigRules.snapshot(config, DetectionConfigRules.Operation.PIPELINE,
                        operationFrames != null && operationFrames.stream().anyMatch(frame -> frame != null && frame.timestamp != -1L)
                                ? DetectionConfigRules.Timing.AVAILABLE : DetectionConfigRules.Timing.MISSING)),
                listener, providedMasterStack, observer, areas));
    }

    /**
     * Bounded-memory full pipeline reading frames through {@code loader}, matching {@link #runPipeline(List,
     * DetectionConfig, TransientEngineProgressListener, short[][], PipelineStageObserver, List)} bit-identically.
     *
     * <p>The loader must supply stable, read-only frames until this call returns and support concurrent reads during
     * parallel stages. Excluded areas are painted on read-only copies of intersecting rows rather than mutating caller
     * buffers in place. Once quality control selects the kept frames, {@link FrameLoader#onFramesSelected} is notified
     * so rejected frames can be released before stacking, faint-mover search and photometry run.</p>
     */
    public PipelineResult runPipeline(int frameCount, FrameLoader loader, DetectionConfig config,
                                      TransientEngineProgressListener listener, short[][] providedMasterStack,
                                      PipelineStageObserver observer, List<ExcludedArea> excludedAreas) {
        List<ExcludedArea> areas = excludedAreas == null ? List.of() : List.copyOf(excludedAreas);
        return executeOperation(() -> runPipelineFromLoader(frameCount, loader, config, listener,
                providedMasterStack, observer, new ExcludedPixels(areas)));
    }

    /** Hands a finished stage to the observer; its failure is reported through the diagnostics and ignored. */
    /**
     * Runs the faint-streak search over the kept frames. A worker holds one frame's smoothed 16-bit copy (2 bytes per
     * pixel), the extraction's pixel marks (1 byte per pixel) and the footprints of that frame's objects of at least
     * {@code streakMinPixels} (a few bytes per pixel on dense fields), about a third of the normal extraction task the
     * pool budgets at 16 bytes per pixel; the limit counts half its pixels, and the run's limit is estimated again
     * afterwards from the frames and the heap then in use.
     */
    private FaintStreakSearch.Result searchFaintStreaks(ExtractedFramesContext context, FramePixelAccess pixelAccess,
                                                        int sensorWidth, int sensorHeight, short[][] masterStackData,
                                                        DetectionConfig config, TransientEngineProgressListener listener,
                                                        PipelineStageObserver observer) throws Exception {
        List<ImageFrame> keptFrames = context.cleanFrames;
        long largestFramePixels = Math.max(1L, (long) sensorWidth * sensorHeight);
        List<SourceExtractor.BackgroundMetrics> keptSky = new ArrayList<>();
        for (SourceExtractor.ExtractionResult extraction : context.cleanFramesData) {
            keptSky.add(extraction.backgroundMetrics);
        }
        int faintWorkers = workers.limitWork(keptFrames.size(), Math.max(1L, largestFramePixels / 2));
        if (DiagnosticContext.enabled()) {
            Runtime runtime = Runtime.getRuntime();
            DiagnosticContext.printf("DEBUG: Faint streak search -> %d workers (heap used %d MB of %d MB)%n", faintWorkers,
                    (runtime.totalMemory() - runtime.freeMemory()) >> 20, runtime.maxMemory() >> 20);
        }
        try {
            return OperationContext.call(StageId.FAINT_STREAK_SEARCH, null, () -> FaintStreakSearch.search(keptFrames,
                    pixelAccess, context.cleanFrameMetrics, keptSky, masterStackData, context.backgroundArea,
                    context.dataArea, config, faintStreakFrameUpdates(keptFrames.size(), listener, observer)));
        } finally {
            workers.limitWork(keptFrames.size(), largestFramePixels);
        }
    }

    /** Serializes faint-streak frame counts and copies a bounded set of centroids when a picture is requested. */
    private static BiConsumer<Integer, List<DetectedObject>> faintStreakFrameUpdates(int total,
                                                TransientEngineProgressListener listener, PipelineStageObserver observer) {
        if (listener == null && observer == null) return null;
        AtomicInteger completed = new AtomicInteger();
        return (frame, streaks) -> {
            synchronized (completed) {
                String caption = FAINT_STREAK_PHASE + " · searched " + completed.incrementAndGet() + " of " + total + " frames";
                if (listener != null) OperationContext.notify(listener::onProgressUpdate, 49, caption);
                if (wantsLiveUpdate(observer)) {
                    int count = Math.min(16, streaks.size());
                    double[] xs = new double[count];
                    double[] ys = new double[count];
                    for (int i = 0; i < count; i++) {
                        xs[i] = streaks.get(i).x;
                        ys[i] = streaks.get(i).y;
                    }
                    notifyLive(observer, new LiveSnapshot(FAINT_STREAK_PHASE, frame,
                            caption + "\nFrame " + (frame + 1) + " · " + streaks.size() + " provisional streak candidates", xs, ys));
                }
            }
        };
    }

    /** Whether a failure is the run's cancellation (or an interruption), anywhere in its causes. */
    private static boolean cancelled(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof java.util.concurrent.CancellationException || t instanceof InterruptedException) return true;
        }
        return Thread.currentThread().isInterrupted();
    }

    /** The run's settings for one faint-mover search: the same settings with that search's mode. */
    private static DetectionConfig searchConfig(DetectionConfig config, int mode) {
        DetectionConfig search = config.clone();
        search.faintMoverMode = mode;
        return search;
    }

    /**
     * Runs one faint-mover search over the kept frames, with the run's streaks masked: the normal streak detections,
     * the faint-streak search's candidates and the streak tracks' detections. Accounts explicitly for caller-retained
     * frames and upstream pipeline products before admitting the search or choosing worker counts.
     */
    private FaintMoverSearch.Result searchFaintMovers(List<ImageFrame> keptFrames,
                                                      FramePixelAccess pixelAccess,
                                                      List<FrameQualityAnalyzer.FrameMetrics> cleanFrameMetrics,
                                                      DataArea dataArea,
                                                      Map<Integer, FrameRegistration> frameRegistrations,
                                                      short[][] masterStackData,
                                                      TrackLinker.TrackingResult trackResult,
                                                      List<List<DetectedObject>> streaks,
                                                      long retainedHeapBytes,
                                                      DetectionConfig config,
                                                      TransientEngineProgressListener listener,
                                                      PipelineStageObserver observer) throws Exception {
        FaintMoverSearch.Input input = new FaintMoverSearch.Input();
        input.frames = keptFrames;
        input.pixelAccess = pixelAccess;
        input.frameMetrics = cleanFrameMetrics;
        input.masterStack = masterStackData;
        input.dataArea = dataArea;
        input.registrations = frameRegistrations;
        input.streaks = streaks;
        input.tracks = trackResult.tracks;
        input.observer = observer;
        input.retainedHeapBytes = retainedHeapBytes;
        if (listener != null) {
            input.progress = (percentage, message) -> OperationContext.notify(listener::onProgressUpdate, 92 + percentage / 100, message);
        }
        CoarseWorkloadEstimate workload = FaintMoverSearch.estimateWorkload(input, config);
        int cpuWorkerBudget = 1;
        if (workload.eligible()) {
            int approxTiles = Math.max(1, ((workload.imageWidth() + 511) / 512) * ((workload.imageHeight() + 511) / 512));
            long approxTileBytes = (long) Math.max(1, workload.coarsePlanePixels()) * 4L * Math.max(1, workload.frames());
            cpuWorkerBudget = workers.limitWork(approxTiles, Math.max(1L, approxTileBytes / 16));
        }
        CoarseBackendFactory.Selected selected = CoarseBackendFactory.select(computeOptions, config, workload,
                cpuWorkerBudget);
        input.compute = selected.coreSelection();
        // The automatic fastest motion's time estimate needs the workers the search will get: what limitWork below
        // gives for a tile size, with the heap in use measured once, after one garbage collection when memory limits;
        // and the workers themselves, to time the first pass on all of them at once. limitWork is set again for the
        // search after the plan.
        input.workers = new FaintMoverSearch.Workers() {
            private long usedHeap = -1;
            private boolean collected;

            @Override
            public int maxWorkers() {
                return workers.maxWorkers();
            }

            @Override
            public <T> List<T> invokeAll(List<java.util.concurrent.Callable<T>> tasks) throws java.util.concurrent.ExecutionException {
                workers.limitWork(tasks.size(), 1L);
                return WorkerPool.invokeAll(tasks);
            }

            @Override
            public int workers(int tiles, long bytesPerTile) {
                Runtime runtime = Runtime.getRuntime();
                if (usedHeap < 0) {
                    usedHeap = runtime.totalMemory() - runtime.freeMemory();
                }
                int estimate = workers.estimateWorkers(tiles, Math.max(1L, bytesPerTile / 16), usedHeap);
                if (estimate < Math.min(tiles, workers.maxWorkers()) && !collected) {
                    collected = true;
                    System.gc();
                    usedHeap = runtime.totalMemory() - runtime.freeMemory();
                    estimate = workers.estimateWorkers(tiles, Math.max(1L, bytesPerTile / 16), usedHeap);
                }
                return estimate;
            }
        };
        try {
            FaintMoverSearch.Plan plan = FaintMoverSearch.plan(input, config);
            if (plan.skippedReason == null) {
                int tileWorkCap = plan.accelerated ? Math.min(FaintMoverSearch.MAX_GPU_WORKERS, plan.tileCount) : plan.tileCount;
                if (!FaintMoverSearch.trailSearch(config)) {
                    tileWorkCap = Math.min(tileWorkCap, plan.pointWorkerCap);
                }
                int moverWorkers = workers.limitWork(Math.max(1, tileWorkCap), Math.max(1L, plan.bytesPerTile / 16));
                if (DiagnosticContext.enabled()) {
                    DiagnosticContext.printf("DEBUG: Faint-mover search -> %d tiles, %d workers (%s: %s)%n",
                            plan.tileCount, moverWorkers, selected.selection().path(), selected.selection().reason());
                }
            }
            return OperationContext.call(StageId.FAINT_MOVER_SEARCH, null, () -> FaintMoverSearch.search(plan));
        } finally {
            selected.backend().close();
        }
    }

    /** Collects streak detections from normal extraction, faint-streak search and streak tracks for faint-mover masking. */
    private static List<List<DetectedObject>> collectFaintMoverStreaks(List<ImageFrame> keptFrames,
                                                                       List<SourceExtractor.ExtractionResult> cleanFramesData,
                                                                       FaintStreakSearch.Result faintStreaks,
                                                                       TrackLinker.TrackingResult trackResult) {
        Map<Integer, Integer> keptIndex = new HashMap<>();
        List<List<DetectedObject>> streaks = new ArrayList<>(keptFrames.size());
        for (int i = 0; i < keptFrames.size(); i++) {
            keptIndex.put(keptFrames.get(i).sequenceIndex, i);
            List<DetectedObject> frameStreaks = new ArrayList<>();
            for (DetectedObject object : cleanFramesData.get(i).objects) {
                if (object.isStreak) {
                    frameStreaks.add(object);
                }
            }
            if (faintStreaks != null && i < faintStreaks.candidates.size()) {
                frameStreaks.addAll(faintStreaks.candidates.get(i));
            }
            streaks.add(frameStreaks);
        }
        for (Track track : trackResult.tracks) {
            if (track.isStreakTrack) {
                for (DetectedObject point : track.points) {
                    Integer index = keptIndex.get(point.sourceFrameIndex);
                    if (index != null) {
                        streaks.get(index).add(point);
                    }
                }
            }
        }
        return streaks;
    }

    /** Retains only per-frame detections that can trigger photometry crossing flags so fainter footprints can be freed. */
    private static List<List<DetectedObject>> filterCrossingDetections(List<List<DetectedObject>> cleanFramesObjects) {
        List<List<DetectedObject>> filtered = new ArrayList<>(cleanFramesObjects.size());
        for (List<DetectedObject> frameObjects : cleanFramesObjects) {
            List<DetectedObject> kept = new ArrayList<>();
            for (DetectedObject object : frameObjects) {
                if (object.peakSigma >= VariableStarAnalyzer.CROSSING_PEAK_SIGMA || object.isStreak) {
                    kept.add(object);
                }
            }
            filtered.add(kept);
        }
        return filtered;
    }

    /** Exact pixel bytes retained across the loaded frame list, without copying pixels. */
    private static long frameListPixelBytes(List<ImageFrame> frames) {
        long bytes = 0L;
        if (frames == null) return 0L;
        for (ImageFrame frame : frames) {
            if (frame != null && frame.pixelData != null && frame.pixelData.length > 0 && frame.pixelData[0] != null) {
                bytes += (long) frame.pixelData.length * frame.pixelData[0].length * Short.BYTES;
            }
        }
        return bytes;
    }

    /** Exact bytes of retained pipeline stacks and masks live alongside faint-mover search (aliases counted once). */
    private static long pipelineProductBytes(short[][] masterStackData, short[][] maximumStackData,
                                             boolean[][] slowMoverMedianVetoMask, boolean[][] trackingVetoMask) {
        long bytes = 0L;
        bytes += shortMatrixBytes(masterStackData);
        if (maximumStackData != masterStackData) {
            bytes += shortMatrixBytes(maximumStackData);
        }
        bytes += booleanMatrixBytes(slowMoverMedianVetoMask);
        if (trackingVetoMask != slowMoverMedianVetoMask) {
            bytes += booleanMatrixBytes(trackingVetoMask);
        }
        return bytes;
    }

    /** Byte size of one {@code short[][]} image matrix, or 0 when null. */
    private static long shortMatrixBytes(short[][] matrix) {
        return matrix == null || matrix.length == 0 || matrix[0] == null ? 0L
                : (long) matrix.length * matrix[0].length * Short.BYTES;
    }

    /** Byte size of one {@code boolean[][]} mask matrix, or 0 when null. */
    private static long booleanMatrixBytes(boolean[][] matrix) {
        return matrix == null || matrix.length == 0 || matrix[0] == null ? 0L
                : (long) matrix.length * matrix[0].length;
    }

    private static void notifyObserver(PipelineStageObserver observer, PipelineStage stage) {
        try {
            observer.stageFinished(stage);
        } catch (RuntimeException failure) {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("DEBUG: The pipeline stage observer failed; the run continues: " + failure);
            }
        }
    }

    /** Tells the observer a long stage is starting. A failure does not change the run. */
    private static void notifyStarted(PipelineStageObserver observer, String stage) {
        if (observer == null) {
            return;
        }
        try {
            observer.stageStarted(stage);
        } catch (RuntimeException failure) {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("DEBUG: The pipeline stage observer failed; the run continues: " + failure);
            }
        }
    }

    /** Hands the observer the finished median reference before its stars are found. A failure does not change the run. */
    private static void notifyReferenceBuilt(PipelineStageObserver observer, short[][] median) {
        if (observer == null || median == null) {
            return;
        }
        try {
            observer.referenceBuilt(median);
        } catch (RuntimeException failure) {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("DEBUG: The pipeline stage observer failed; the run continues: " + failure);
            }
        }
    }

    /** Asks whether one in-stage snapshot is wanted. A failure means no snapshot. */
    private static boolean wantsLiveUpdate(PipelineStageObserver observer) {
        if (observer == null) {
            return false;
        }
        try {
            return observer.wantsUpdate();
        } catch (RuntimeException failure) {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("DEBUG: The pipeline stage observer failed; the run continues: " + failure);
            }
            return false;
        }
    }

    /** Hands over a snapshot that was built only because {@link #wantsLiveUpdate} returned true. */
    private static void notifyLive(PipelineStageObserver observer, LiveSnapshot snapshot) {
        if (observer == null || snapshot == null) {
            return;
        }
        try {
            observer.liveUpdate(snapshot);
        } catch (RuntimeException failure) {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("DEBUG: The pipeline stage observer failed; the run continues: " + failure);
            }
        }
    }

    private PipelineResult runPipelineInternal(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener,
                                               short[][] providedMasterStack, PipelineStageObserver observer,
                                               List<ExcludedArea> excludedAreas) throws Exception {
        ExcludedPixels excluded = new ExcludedPixels(excludedAreas);
        try {
            return runPipelineInternal(inputFrames, config, listener, providedMasterStack, observer, excluded);
        } finally {
            excluded.restore();
        }
    }

    /** Runs the full pipeline reading frames on demand through {@code loader} with paint-on-read excluded areas. */
    private PipelineResult runPipelineFromLoader(int frameCount, FrameLoader loader, DetectionConfig rawConfig,
                                                 TransientEngineProgressListener listener, short[][] providedMasterStack,
                                                 PipelineStageObserver observer, ExcludedPixels excluded) throws Exception {
        ensureOpen();
        OperationContext.run(StageId.INPUT_VALIDATION, null, () -> {
            if (frameCount < 1) throw new IllegalArgumentException("No frames to process.");
            Objects.requireNonNull(loader, "loader");
        });
        long startNanos = System.nanoTime();
        PipelineTelemetry telemetry = new PipelineTelemetry();
        telemetry.totalFramesLoaded = frameCount;

        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 0, "Initializing pipeline...");
        }
        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n--- JTRANSIENT: PHASE 1 (Extraction) ---");
        }
        notifyStarted(observer, "Source extraction");
        long stageStartedNanos = System.nanoTime();
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 0, "Analyzing sequence dither and corner drift...");
        }
        SessionRegistration session = registerSession(frameCount, loader, excluded, telemetry, (done, total) -> {
            if (wantsLiveUpdate(observer)) {
                notifyLive(observer, new LiveSnapshot("Frame registration", done - 1,
                        "Measuring drift and registration · frame " + done + " of " + total, null, null));
            }
        });
        InputRules.FrameFacts first = session.facts().get(0);
        int width = first.width();
        int height = first.height();
        if (providedMasterStack != null) {
            OperationContext.run(StageId.INPUT_VALIDATION, null, () -> {
                if (providedMasterStack.length != height || providedMasterStack[0] == null
                        || providedMasterStack[0].length != width) {
                    throw new IllegalArgumentException("Provided master stack dimensions do not match input frames.");
                }
            });
        }
        boolean hasTiming = session.facts().stream().anyMatch(f -> f.timestamp() != -1L);
        DetectionConfig config = OperationContext.compute(StageId.INPUT_VALIDATION, null,
                () -> DetectionConfigRules.snapshot(rawConfig, DetectionConfigRules.Operation.PIPELINE,
                        hasTiming ? DetectionConfigRules.Timing.AVAILABLE : DetectionConfigRules.Timing.MISSING));

        workers.limitWork(frameCount, (long) width * height * (excluded.isEmpty() ? 1 : 2));
        List<Pixel> driftPoints = new ArrayList<>(session.drift().driftPoints);
        QualityArea quality = session.quality();
        Map<Integer, FrameRegistration> registrations = session.registrations();
        telemetry.recordStage(PipelineTelemetry.Stage.DRIFT_ANALYSIS, stageStartedNanos);
        stageStartedNanos = System.nanoTime();

        DataArea wholeFrame = DataArea.fullFrame(width, height);
        List<MeasuredFrame> measured = measureFrames(session, loader, config, excluded, (frame, pixels) -> {
            SourceExtractor.ExtractionResult extResult = extractFrame(frame, pixels, config, quality.area, wholeFrame);
            List<DetectedObject> objectsInFrame = extResult.objects;
            if (wantsLiveUpdate(observer)) {
                int shown = Math.min(32, objectsInFrame.size());
                double[] xs = new double[shown];
                double[] ys = new double[shown];
                int total = objectsInFrame.size();
                for (int i = 0; i < shown; i++) {
                    int index = (int) ((long) i * total / shown);
                    DetectedObject obj = objectsInFrame.get(index);
                    xs[i] = obj.x;
                    ys[i] = obj.y;
                }
                notifyLive(observer, new LiveSnapshot("Source extraction", frame.sequenceIndex,
                        "Source extraction · frame " + (frame.sequenceIndex + 1) + " · "
                                + objectsInFrame.size() + " sources · provisional", xs, ys));
            }
            return extResult;
        }, (done, total) -> {
            if (listener != null) {
                int progress = (int) ((done / (double) total) * 40.0);
                OperationContext.notify(listener::onProgressUpdate, progress, "Extracting features from frame " + done + " of " + total);
            }
        });

        for (MeasuredFrame result : measured) {
            telemetry.totalRawObjectsExtracted += result.extraction().objects.size();
            PipelineTelemetry.FrameExtractionStat stat = new PipelineTelemetry.FrameExtractionStat();
            stat.frameIndex = result.facts().sequenceIndex();
            stat.filename = result.metrics().filename;
            stat.objectCount = result.extraction().objects.size();
            if (result.extraction().backgroundMetrics != null) {
                stat.bgMedian = result.extraction().backgroundMetrics.median;
                stat.bgSigma = result.extraction().backgroundMetrics.sigma;
            }
            stat.seedThreshold = result.extraction().seedThreshold;
            stat.growThreshold = result.extraction().growThreshold;
            telemetry.frameExtractionStats.add(stat);
        }
        telemetry.recordStage(PipelineTelemetry.Stage.SOURCE_EXTRACTION, stageStartedNanos);
        stageStartedNanos = System.nanoTime();
        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n--- JTRANSIENT: PHASE 2 & 3 (Quality Filter) ---");
        }
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 42, "Filtering outlier frames...");
        }
        DataArea selected = selectAndRecordQuality(measured, telemetry, session.drift().frameCoverages, quality, config);
        DataArea dataArea = selected == null ? null : selected.excluding(excluded.rectangles());

        List<PreparedFrame> retainedFrames = new ArrayList<>();
        List<InputRules.FrameFacts> keptFacts = new ArrayList<>();
        for (MeasuredFrame mf : measured) {
            if (!mf.metrics().isRejected) {
                InputRules.FrameFacts f = mf.facts();
                ImageFrame metadataOnly = new ImageFrame(f.sequenceIndex(), f.filename(), null,
                        f.timestamp(), f.exposureDuration(), f.excluded());
                retainedFrames.add(new PreparedFrame(metadataOnly, mf.extraction(), mf.metrics(), mf.registration()));
                keptFacts.add(f);
            }
        }
        int[] keptPositions = new int[keptFacts.size()];
        for (int i = 0; i < keptFacts.size(); i++) {
            keptPositions[i] = keptFacts.get(i).inputPosition();
        }
        loader.onFramesSelected(keptPositions);

        if (dataArea != null) {
            for (PreparedFrame pf : retainedFrames) {
                pf.extractionResult().objects.removeIf(object -> !SourceExtractor.isInside(object, dataArea));
            }
        }
        telemetry.recordStage(PipelineTelemetry.Stage.QUALITY_FILTERING, stageStartedNanos);
        ExtractedFramesContext context = new ExtractedFramesContext(retainedFrames, telemetry, startNanos,
                driftPoints, dataArea, quality.area, wholeFrame, registrations);
        if (context.cleanFrames.size() < MIN_KEPT_FRAMES) {
            return tooFewFramesResult(context, listener);
        }

        FramePixelAccess pixelAccess = loaderPixelAccess(keptFacts, loader, excluded);
        short[][] masterInput = providedMasterStack != null ? excluded.paintedCopy(providedMasterStack) : null;
        return runPipelineFromContext(context, pixelAccess, loader, null, width, height, config, listener,
                masterInput, observer, excluded);
    }

    /** Wraps {@code loader} for kept frames, validating frame identity and masking excluded areas without mutating caller rows. */
    private static FramePixelAccess loaderPixelAccess(List<InputRules.FrameFacts> keptFacts, FrameLoader loader,
                                                      ExcludedPixels excluded) {
        return new FramePixelAccess() {
            @Override
            public int frameCount() {
                return keptFacts.size();
            }

            @Override
            public short[][] pixels(int index) {
                CancellationScope.check();
                InputRules.FrameFacts expected = keptFacts.get(index);
                try {
                    ImageFrame frame = loader.load(expected.inputPosition());
                    InputRules.FrameFacts actual = InputRules.checkFrame(frame, expected.inputPosition());
                    if (!expected.equals(actual)) {
                        throw new IllegalArgumentException("Frame changed during pipeline execution: " + expected.filename());
                    }
                    return excluded.paintedCopy(frame.pixelData);
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new IllegalStateException("Failed to load frame " + expected.filename(), failure);
                }
            }

            @Override
            public short[][] rows(int index, int startRow, int rowCount) {
                CancellationScope.check();
                InputRules.FrameFacts expected = keptFacts.get(index);
                try {
                    short[][] rows = loader.loadRows(expected.inputPosition(), startRow, rowCount);
                    return excluded.paintedRowsCopy(rows, startRow);
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new IllegalStateException("Failed to load rows of frame " + expected.filename(), failure);
                }
            }
        };
    }

    private PipelineResult runPipelineInternal(List<ImageFrame> inputFrames, DetectionConfig config, TransientEngineProgressListener listener,
                                               short[][] providedMasterStack, PipelineStageObserver observer,
                                               ExcludedPixels excluded) throws Exception {
        ensureOpen();
        OperationContext.run(StageId.INPUT_VALIDATION, null, () -> InputRules.checkPipelineInput(inputFrames, providedMasterStack));
        ExtractedFramesContext context = extractSourcesFromFrames(inputFrames, config, listener, observer, excluded);
        excluded.paint(providedMasterStack);
        if (context.cleanFrames.size() < MIN_KEPT_FRAMES) {
            return tooFewFramesResult(context, listener);
        }
        int width = context.cleanFrames.get(0).pixelData[0].length;
        int height = context.cleanFrames.get(0).pixelData.length;
        return runPipelineFromContext(context, FramePixelAccess.of(context.cleanFrames), null, inputFrames,
                width, height, config, listener, providedMasterStack, observer, excluded);
    }

    /** Shared Phases 0–5 orchestration for both resident frame lists and bounded-memory {@link FrameLoader} runs. */
    private PipelineResult runPipelineFromContext(ExtractedFramesContext context, FramePixelAccess pixelAccess,
                                                  FrameLoader loader, List<ImageFrame> residentInputFrames,
                                                  int frameWidth, int frameHeight, DetectionConfig config,
                                                  TransientEngineProgressListener listener, short[][] providedMasterStack,
                                                  PipelineStageObserver observer, ExcludedPixels excluded) throws Exception {
        long stageStartedNanos = System.nanoTime();
        PipelineTelemetry telemetry = context.telemetry;
        List<SourceExtractor.ExtractionResult> cleanFramesData = context.cleanFramesData;
        List<ImageFrame> cleanFrames = context.cleanFrames;

        // =================================================================
        // PHASE 0 (Generate Deep Master Star Map)
        // =================================================================
        if (providedMasterStack != null) {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("\n--- JTRANSIENT: PHASE 0 (Using Pre-Computed Master Stack) ---");
            }
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 45, "Using pre-computed Master Stack...");
            }
        } else {
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("\n--- JTRANSIENT: PHASE 0 (Master Map Generation) ---");
            }
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 45, "Generating Median Master Stack...");
            }
        }

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.printf("DEBUG: Master Map Config -> Master Sigma: %.2f | Master Grow: %.2f | Master MinPix: %d%n",
                    config.masterSigmaMultiplier, MasterReferenceAnalyzer.effectiveMasterGrowSigma(config), config.masterMinDetectionPixels);
        }

        notifyStarted(observer, "Frame selection and reference");
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 48, "Extracting Master Star Map...");
        }

        // In loader mode, stream median and maximum stacks together in one bounded-memory row-band pass.
        short[][][] streamedStacks = new short[1][][];
        MasterReferenceAnalyzer.MasterReferenceAnalysis masterReference = OperationContext.compute(StageId.MASTER_REFERENCE, null, () -> {
            short[][] median;
            if (loader != null) {
                MasterMapGenerator.StackedMasters stacked = OperationContext.compute(StageId.MEDIAN_STACK, null,
                        () -> MasterMapGenerator.createMasterStacks(frameWidth, frameHeight, pixelAccess,
                                providedMasterStack == null, true));
                median = providedMasterStack != null ? providedMasterStack : stacked.median();
                streamedStacks[0] = stacked.maximum();
            } else {
                median = providedMasterStack != null ? providedMasterStack
                        : OperationContext.compute(StageId.MEDIAN_STACK, null, () -> MasterMapGenerator.createMedianMasterStack(cleanFrames));
            }
            notifyReferenceBuilt(observer, median);
            return MasterReferenceAnalyzer.analyzeFromMasterStack(median, config, excluded.rectangles());
        });
        short[][] masterStackData = masterReference.masterStackData;
        List<DetectedObject> masterStars = masterReference.masterStars;
        int sensorHeight = masterReference.sensorHeight;
        int sensorWidth = masterReference.sensorWidth;

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("DEBUG: Master Stack generated. Found " + masterStars.size() + " deep stationary objects.");
        }

        // =================================================================
        // PHASE 0.5 (Maximum-Stack Slow-Mover Candidate Detection)
        // =================================================================

        telemetry.recordStage(PipelineTelemetry.Stage.MASTER_REFERENCE, stageStartedNanos);
        if (observer != null) {
            notifyObserver(observer, new PipelineStage.MasterReference(masterStackData, masterStars));
        }
        // Build once for both the detector and PipelineResult.maximumStackData.
        stageStartedNanos = System.nanoTime();
        short[][] maximumStackData = streamedStacks[0] != null ? streamedStacks[0]
                : OperationContext.compute(StageId.MAXIMUM_STACK, null, () -> MasterMapGenerator.createMaximumMasterStack(cleanFrames));
        telemetry.recordStage(PipelineTelemetry.Stage.MAXIMUM_STACK, stageStartedNanos);
        SlowMoverAnalysis slowMoverAnalysis = SlowMoverAnalysis.empty();
        short[][] slowMoverStackData = null;
        boolean[][] slowMoverMedianVetoMask = null;
        List<DetectedObject> slowMoverCandidates = new ArrayList<>();
        PipelineTelemetry.SlowMoverTelemetry smTelemetry = null;

        if (config.enableSlowMoverDetection) {
            notifyStarted(observer, "Slow movers");
            stageStartedNanos = System.nanoTime();
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("\n--- JTRANSIENT: PHASE 0.5 (Slow Mover Detection) ---");
            }
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 49, "Analyzing Maximum Stack for Slow Movers...");
            }

            slowMoverAnalysis = OperationContext.compute(StageId.SLOW_MOVERS, null, () -> SlowMoverAnalyzer.analyze(
                    maximumStackData,
                    masterStackData,
                    cleanFrames,
                    pixelAccess,
                    config,
                    context.dataArea
            ));
            slowMoverStackData = slowMoverAnalysis.slowMoverStackData;
            slowMoverMedianVetoMask = slowMoverAnalysis.medianVetoMask;
            slowMoverCandidates = new ArrayList<>(slowMoverAnalysis.candidates.size());
            for (SlowMoverCandidateResult candidate : slowMoverAnalysis.candidates) {
                slowMoverCandidates.add(candidate.object);
            }
            smTelemetry = slowMoverAnalysis.telemetry.toLegacyTelemetry(slowMoverAnalysis.candidates);

            if (DiagnosticContext.enabled()) {
                DiagnosticContext.printf(
                        "DEBUG: Slow Mover Shape -> Axis Ratio: %.2f-%.2f | Min Fill: %.2f | Avg Accepted Axis Ratio: %.2f%n",
                        smTelemetry.minAxisRatioThreshold,
                        smTelemetry.maxAxisRatioThreshold,
                        smTelemetry.minFillFactorThreshold,
                        smTelemetry.avgCandidateAxisRatio
                );
                DiagnosticContext.printf(
                        "DEBUG: Slow Mover Filters -> Raw: %d | LowPixels: %d | LowAxis: %d | HighAxis: %d | LowFill: %d | MaskStage: %d | LowMedianOverlap: %d | HighMedianOverlap: %d | Final: %d%n",
                        smTelemetry.rawCandidatesExtracted,
                        smTelemetry.rejectedBelowMinPixels,
                        smTelemetry.rejectedBelowMinAxisRatio,
                        smTelemetry.rejectedAboveMaxAxisRatio,
                        smTelemetry.rejectedLowFillFactor,
                        smTelemetry.evaluatedAgainstMedianMask,
                        smTelemetry.rejectedLowMedianSupport,
                        smTelemetry.rejectedHighMedianSupport,
                        smTelemetry.candidatesDetected
                );
                DiagnosticContext.printf(
                        "DEBUG: Slow Mover Mask -> MinOverlap: %.3f | MaxOverlap: %.3f | AvgOverlap: %.3f | AvgEstimatedMotion: %.2f px%n",
                        smTelemetry.medianSupportOverlapThreshold,
                        smTelemetry.medianSupportMaxOverlapThreshold,
                        smTelemetry.avgMedianMaskOverlap,
                        smTelemetry.avgEstimatedMotionPixels
                );
                if (!smTelemetry.candidateMedianSupportOverlaps.isEmpty()) {
                    DiagnosticContext.printf(
                            "DEBUG: Accepted Slow Mover Overlaps -> %s%n",
                            formatOverlapPercentages(smTelemetry.candidateMedianSupportOverlaps)
                    );
                }
            }
        }

        if (config.enableSlowMoverDetection) {
            telemetry.recordStage(PipelineTelemetry.Stage.SLOW_MOVERS, stageStartedNanos);
        }
        if (observer != null) {
            notifyObserver(observer, new PipelineStage.SlowMovers(config.enableSlowMoverDetection, maximumStackData,
                    slowMoverAnalysis.candidates));
        }

        // =================================================================
        // PHASE 0.75 (Faint Streak Search)
        // =================================================================
        FaintStreakSearch.Result faintStreaks = null;
        if (config.enableFaintStreakSearch) {
            notifyStarted(observer, FAINT_STREAK_PHASE);
            stageStartedNanos = System.nanoTime();
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 49, "Searching for faint streaks...");
            }
            faintStreaks = searchFaintStreaks(context, pixelAccess, sensorWidth, sensorHeight, masterStackData, config, listener, observer);
            telemetry.recordStage(PipelineTelemetry.Stage.FAINT_STREAK_SEARCH, stageStartedNanos);
            telemetry.faintStreakSearchTelemetry = faintStreaks.telemetry;
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.printf("DEBUG: Faint streak search -> sigma %.2f px, %d streak-shaped, %d after star mask%n",
                        faintStreaks.telemetry.smoothingSigma, faintStreaks.telemetry.extractedStreaks,
                        faintStreaks.telemetry.extractedStreaks - faintStreaks.telemetry.removedByStarMask);
            }
        }

        FaintStreakSearch.Result faintStreakResult = faintStreaks;

        // =================================================================
        // PHASE 4 (Track Linking)
        // =================================================================
        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("\n--- JTRANSIENT: PHASE 4 (Track Linking) ---");
        }

        // --- THE PROXY LISTENER ---
        // We pass a synthetic listener to the Linker. It maps the Linker's 0-100% to the Engine's 50-90% range;
        // residual analysis and photometry follow, so the progress never goes back.
        TransientEngineProgressListener trackingProxyListener;
        if (listener != null) {
            trackingProxyListener = (percentage, message) -> {
                int scaledProgress = 50 + (int) (percentage * 0.4);
                OperationContext.notify(listener::onProgressUpdate, scaledProgress, message);
            };
        } else {
            trackingProxyListener = null;
        }

        List<List<DetectedObject>> cleanFramesObjects = new ArrayList<>();
        for (SourceExtractor.ExtractionResult extRes : cleanFramesData) {
            cleanFramesObjects.add(extRes.objects);
        }

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("DEBUG: TrackLinker input frame timing summary:");
            for (int i = 0; i < cleanFrames.size(); i++) {
                ImageFrame frame = cleanFrames.get(i);
                int objectCount = cleanFramesData.get(i).objects.size();
                DiagnosticContext.printf(
                        "   Frame %d [%s] -> timestamp=%d exposure=%d detectedObjects=%d%n",
                        frame.sequenceIndex,
                        frame.filename,
                        frame.timestamp,
                        frame.exposureDuration,
                        objectCount
                );
            }
        }

        stageStartedNanos = System.nanoTime();
        notifyStarted(observer, "Tracking");
        TrackLinker.TrackingResult trackResult = OperationContext.compute(StageId.TRACKING, null, () -> TrackLinker.findMovingObjects(
                cleanFramesObjects,
                masterStars,
                config,
                trackingProxyListener,
                sensorWidth,
                sensorHeight,
                context.frameRegistrations,
                observer,
                faintStreakResult
        ));
        context.labelTrackerFrames(trackResult.telemetry);

        telemetry.recordStage(PipelineTelemetry.Stage.TRACKING, stageStartedNanos);
        // Map the track results back to our main telemetry object
        telemetry.totalMasterStarsIdentified = masterStars.size();
        telemetry.totalTracksFound = trackResult.tracks.size();
        telemetry.totalAnomaliesFound = trackResult.anomalies.size();
        telemetry.trackerTelemetry = trackResult.telemetry;
        telemetry.slowMoverTelemetry = smTelemetry;
        if (observer != null) {
            notifyObserver(observer, new PipelineStage.Tracking(trackResult.tracks, trackResult.anomalies, trackResult.masterVetoMask));
        }

        List<ResidualTransientAnalysis.CommonMotionGroup> commonMotionGroups = List.of();
        if (config.enableCommonMotionRejection) {
            stageStartedNanos = System.nanoTime();
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 92, "Filtering common-motion transients...");
            }
            commonMotionGroups = OperationContext.compute(StageId.COMMON_MOTION, null,
                    () -> CommonMotionRejector.reject(trackResult.unclassifiedTransients, config));
            telemetry.recordStage(PipelineTelemetry.Stage.COMMON_MOTION, stageStartedNanos);
        }
        if (observer != null) {
            notifyObserver(observer, new PipelineStage.CommonMotion(config.enableCommonMotionRejection, commonMotionGroups));
        }
        ResidualTransientAnalysis residual = ResidualTransientAnalysis.empty();
        if (config.enableResidualTransientAnalysis) {
            notifyStarted(observer, "Residual analysis");
            stageStartedNanos = System.nanoTime();
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 92, "Analyzing residual transients...");
            }
            residual = OperationContext.compute(StageId.RESIDUAL_ANALYSIS, null, () -> ResidualTransientAnalyzer.analyze(trackResult.unclassifiedTransients, config));
            telemetry.recordStage(PipelineTelemetry.Stage.RESIDUAL_ANALYSIS, stageStartedNanos);
        }
        if (observer != null) {
            notifyObserver(observer, new PipelineStage.ResidualAnalysis(config.enableResidualTransientAnalysis, residual));
        }
        ResidualTransientAnalysis residualTransientAnalysis = new ResidualTransientAnalysis(
                residual.localRescueCandidates, residual.localActivityClusters, commonMotionGroups);

        // Release full extraction footprints that downstream stages do not need before faint-mover search allocates.
        List<FrameQualityAnalyzer.FrameMetrics> cleanFrameMetrics = context.cleanFrameMetrics;
        DataArea sessionDataArea = context.dataArea;
        Map<Integer, FrameRegistration> frameRegistrations = context.frameRegistrations;
        List<Pixel> driftPoints = context.driftPoints;
        long pipelineStartNanos = context.startNanos;
        List<List<DetectedObject>> faintMoverStreaks = (config.runsPointFaintMoverSearch() || config.runsTrailedFaintMoverSearch())
                ? collectFaintMoverStreaks(cleanFrames, cleanFramesData, faintStreakResult, trackResult)
                : List.of();
        List<List<DetectedObject>> photometryDetections = config.enableVariableStarDetection
                ? filterCrossingDetections(cleanFramesObjects)
                : null;
        cleanFramesObjects.clear();
        context.releaseExtractionResults();
        cleanFramesData = List.of();
        faintStreaks = null;

        // =================================================================
        // PHASE 4.8 (Faint-Mover Search, experimental)
        // =================================================================
        // The point-like search, then the short-trail search, each with its own mode, candidates and telemetry, on the
        // same kept frames and upstream results. With both, a trail search that fails leaves the point result.
        List<FaintMoverCandidate> faintMoverCandidates = List.of();
        List<FaintMoverCandidate> trailedFaintMoverCandidates = List.of();
        if (config.runsPointFaintMoverSearch() || config.runsTrailedFaintMoverSearch()) {
            long frameBytes = loader != null && loader.residentFrameBytes() >= 0L
                    ? loader.residentFrameBytes()
                    : frameListPixelBytes(residentInputFrames != null ? residentInputFrames : cleanFrames);
            long retainedBeforeFaint = frameBytes
                    + pipelineProductBytes(masterStackData, maximumStackData, slowMoverMedianVetoMask, trackResult.masterVetoMask);
            notifyStarted(observer, "Faint-mover search");
            stageStartedNanos = System.nanoTime();
            if (config.runsPointFaintMoverSearch()) {
                if (listener != null) {
                    OperationContext.notify(listener::onProgressUpdate, 92, "Searching for faint movers...");
                }
                FaintMoverSearch.Result faintMovers = searchFaintMovers(cleanFrames, pixelAccess, cleanFrameMetrics, sessionDataArea,
                        frameRegistrations, masterStackData, trackResult, faintMoverStreaks, retainedBeforeFaint,
                        searchConfig(config, DetectionConfig.FAINT_MOVERS_POINT), listener, observer);
                faintMoverCandidates = faintMovers.candidates;
                telemetry.faintMoverSearchTelemetry = faintMovers.telemetry;
            }
            if (config.runsTrailedFaintMoverSearch()) {
                if (listener != null) {
                    OperationContext.notify(listener::onProgressUpdate, 92, "Searching for trailed faint movers...");
                }
                long pointReviewBytes = telemetry.faintMoverSearchTelemetry != null
                        ? Math.max(0L, telemetry.faintMoverSearchTelemetry.diagnosticBytes) : 0L;
                try {
                    FaintMoverSearch.Result trailed = searchFaintMovers(cleanFrames, pixelAccess, cleanFrameMetrics, sessionDataArea,
                            frameRegistrations, masterStackData, trackResult, faintMoverStreaks,
                            retainedBeforeFaint + pointReviewBytes,
                            searchConfig(config, DetectionConfig.FAINT_MOVERS_TRAIL), listener, observer);
                    trailedFaintMoverCandidates = trailed.candidates;
                    telemetry.trailedFaintMoverSearchTelemetry = trailed.telemetry;
                } catch (Exception failure) {
                    if (!config.runsPointFaintMoverSearch() || cancelled(failure)) throw failure;
                    FaintMoverSearchTelemetry failed = new FaintMoverSearchTelemetry();
                    failed.trailScoring = true;
                    failed.skippedReason = "failed: " + (failure.getMessage() != null ? failure.getMessage()
                            : failure.getClass().getSimpleName());
                    telemetry.trailedFaintMoverSearchTelemetry = failed;
                    if (DiagnosticContext.enabled()) {
                        DiagnosticContext.println("Trailed faint-mover search failed; the point search's result stands: " + failure);
                    }
                }
            }
            telemetry.recordStage(PipelineTelemetry.Stage.FAINT_MOVER_SEARCH, stageStartedNanos);
        }

        // =================================================================
        // PHASE 5 (Variable-Star Photometry)
        // =================================================================
        VariableStarAnalysis variableStarAnalysis = VariableStarAnalysis.empty();
        if (config.enableVariableStarDetection) {
            notifyStarted(observer, "Photometry");
            stageStartedNanos = System.nanoTime();
            if (DiagnosticContext.enabled()) {
                DiagnosticContext.println("\n--- JTRANSIENT: PHASE 5 (Variable-Star Photometry) ---");
            }
            if (listener != null) {
                OperationContext.notify(listener::onProgressUpdate, 93, "Measuring stationary-star photometry...");
            }
            VariableStarAnalyzer.Input photometryInput = new VariableStarAnalyzer.Input();
            photometryInput.frames = cleanFrames;
            photometryInput.pixelAccess = pixelAccess;
            photometryInput.frameMetrics = cleanFrameMetrics;
            photometryInput.frameDetections = photometryDetections;
            photometryInput.masterStars = masterStars;
            photometryInput.masterStack = masterStackData;
            photometryInput.masterStarMask = trackResult.masterVetoMask;
            photometryInput.tracks = trackResult.tracks;
            photometryInput.slowMoverCandidates = slowMoverCandidates;
            photometryInput.dataArea = sessionDataArea;
            photometryInput.frameRegistrations = frameRegistrations;
            if (listener != null) {
                // Photometry 0-100% maps to 93-99%.
                photometryInput.progress = (percentage, message) -> OperationContext.notify(listener::onProgressUpdate, 93 + (int) (percentage * 0.06), message);
            }
            photometryInput.liveView = observer;
            variableStarAnalysis = OperationContext.call(StageId.PHOTOMETRY, null, () -> VariableStarAnalyzer.analyze(photometryInput, config));
            telemetry.photometryTelemetry = variableStarAnalysis.telemetry;
            telemetry.recordStage(PipelineTelemetry.Stage.PHOTOMETRY, stageStartedNanos);
        }
        if (observer != null) {
            notifyObserver(observer, new PipelineStage.Photometry(config.enableVariableStarDetection, variableStarAnalysis));
        }

        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 100, "Processing Complete!");
        }

        // --- FINAL POST-PROCESSING ---
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 100, "Maximum Stack generation complete.");
        }

        telemetry.processingTimeMs = (System.nanoTime() - pipelineStartNanos) / 1_000_000L;
        return PipelineResult.builder()
                .tracks(trackResult.tracks)
                .telemetry(telemetry)
                .masterStackData(masterStackData)
                .masterStars(masterStars)
                .slowMoverAnalysis(slowMoverAnalysis)
                .slowMoverStackData(slowMoverStackData)
                .slowMoverMedianVetoMask(slowMoverMedianVetoMask)
                .slowMoverCandidates(slowMoverCandidates)
                .anomalies(trackResult.anomalies)
                .allTransients(trackResult.allTransients)
                .unclassifiedTransients(trackResult.unclassifiedTransients)
                .residualTransientAnalysis(residualTransientAnalysis)
                .masterVetoMask(trackResult.masterVetoMask)
                .driftPoints(driftPoints)
                .maximumStackData(maximumStackData)
                .variableStarAnalysis(variableStarAnalysis)
                .dataArea(sessionDataArea)
                .cameraFixedGroups(trackResult.cameraFixedGroups)
                .faintMoverCandidates(faintMoverCandidates)
                .trailedFaintMoverCandidates(trailedFaintMoverCandidates)
                .build();
    }

    /**
     * The result of a run that stops after quality control because fewer than {@link #MIN_KEPT_FRAMES} frames were
     * kept: the extraction and quality-control telemetry, the drift points and the data area of the kept frames. No
     * later stage runs, so the lists are empty, the stacks and masks are null and the observer hears no stage.
     */
    private static PipelineResult tooFewFramesResult(ExtractedFramesContext context, TransientEngineProgressListener listener) {
        PipelineTelemetry telemetry = context.telemetry;
        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println("DEBUG: Quality control kept " + telemetry.totalFramesKept + " of " + telemetry.totalFramesLoaded
                    + " frames; at least " + MIN_KEPT_FRAMES + " are needed. The run stops here.");
        }
        if (listener != null) {
            OperationContext.notify(listener::onProgressUpdate, 100, "Only " + telemetry.totalFramesKept + " of the "
                    + MIN_KEPT_FRAMES + " frames needed passed quality control; stopping.");
        }
        telemetry.processingTimeMs = (System.nanoTime() - context.startNanos) / 1_000_000L;
        return PipelineResult.builder()
                .tooFewFrames(true)
                .tracks(List.of())
                .telemetry(telemetry)
                .masterStars(List.of())
                .slowMoverCandidates(List.of())
                .anomalies(List.of())
                .allTransients(List.of())
                .unclassifiedTransients(List.of())
                .residualTransientAnalysis(ResidualTransientAnalysis.empty())
                .driftPoints(context.driftPoints)
                .dataArea(context.dataArea)
                .build();
    }

    /**
     * Closes an idle engine and waits for its worker threads to end. An active operation must first be cancelled and
     * awaited; closing during an operation is rejected.
     */
    public void shutdown() {
        synchronized (this) {
            if (running) {
                throw new IllegalStateException("Cancel and await the active operation before closing JTransientEngine.");
            }
            closed = true;
        }
        workers.close();
    }

    @Override
    public void close() {
        shutdown();
    }

    /**
     * Formats overlap fractions as percentages for the debug report.
     */
    private static String formatOverlapPercentages(List<Double> overlaps) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < overlaps.size(); i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(String.format("%.1f%%", overlaps.get(i) * 100.0));
        }
        builder.append(']');
        return builder.toString();
    }
}
