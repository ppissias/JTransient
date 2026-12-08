package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.model.DetectedObject;
import io.github.ppissias.jtransient.model.Pixel;
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.WorkerPool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

/**
 * Measures source persistence and positional clustering within one maximum-stack footprint.
 *
 * <p>For each usable original frame, a small aperture searches the candidate's raw-pixel
 * footprint for local-background-subtracted signal. Frame support is the percentage of usable
 * frames whose best aperture reaches the integrated signal-to-noise floor. Stationary likelihood
 * is the percentage of supported centroids in the largest cluster around one observed position.
 * These are screening heuristics, not a calibrated probability or proof of motion. The search
 * accepts any localized signal inside the footprint, so a persistent star there may dominate
 * the frame positions. A descriptive timed fit is exported for inspection, without affecting these gates.</p>
 *
 * <p>Frame support can have a numeric value with only one usable frame but is unavailable until
 * at least two frames are usable. Stationary likelihood is zero when unavailable. Callers must
 * check each availability flag before interpreting or applying a score.</p>
 */
final class SlowMoverFrameEvidence {
    /** Fixed integrated signal-to-noise floor for one frame to support a candidate. */
    private static final double MIN_APERTURE_SNR = 5.0;

    /** Usable frames whose strongest candidate-local aperture passes the signal floor. */
    final int supportedFrameCount;
    /** Frames containing the footprint, enough local sky samples, and no mostly void footprint. */
    final int usableFrameCount;
    /** At least two usable frames are required for a meaningful support percentage. */
    final boolean frameSupportAvailable;
    /** At least three supported frames must span half the retained sequence. */
    final boolean stationaryLikelihoodAvailable;
    /** {@code 100 * supportedFrameCount / usableFrameCount}, or zero without usable frames. */
    final double frameSupportPercentage;
    /** Largest stationary centroid cluster as a percentage of supported frames, or zero if unavailable. */
    final double stationaryLikelihoodPercentage;
    /** Copied supported centroids and a descriptive fit, never used by the acceptance gates. */
    final SlowMoverMotionEvidence motionEvidence;

    /** Stores the measured counts and derives the frame-support percentage and availability. */
    private SlowMoverFrameEvidence(int supportedFrameCount, int usableFrameCount,
                                   boolean stationaryLikelihoodAvailable, double stationaryLikelihoodPercentage,
                                   SlowMoverMotionEvidence motionEvidence) {
        this.supportedFrameCount = supportedFrameCount;
        this.usableFrameCount = usableFrameCount;
        this.frameSupportAvailable = usableFrameCount >= 2;
        this.stationaryLikelihoodAvailable = stationaryLikelihoodAvailable;
        this.frameSupportPercentage = usableFrameCount > 0
                ? 100.0 * supportedFrameCount / usableFrameCount : 0.0;
        this.stationaryLikelihoodPercentage = stationaryLikelihoodPercentage;
        this.motionEvidence = motionEvidence;
    }

    /** Returns a result with no measurable frame evidence. */
    static SlowMoverFrameEvidence unavailable() {
        return new SlowMoverFrameEvidence(0, 0, false, 0.0, SlowMoverMotionEvidence.unavailable());
    }

    /**
     * Measures a candidate against the aligned, quality-filtered frames that formed its maximum stack.
     *
     * <p>The search aperture radius is half the candidate's minor extent, limited to 1.5–4 pixels.
     * For each supported frame, positive flux inside its best aperture supplies a centroid. The
     * stationary score uses the largest group of centroids within a radius of one observed centroid;
     * that radius is the configured star jitter limited by half the minor extent, with a 0.75-pixel
     * floor. A stable star with one exceptional frame can therefore still score highly.</p>
     *
     * @param object maximum-stack object whose raw pixels constrain each frame search
     * @param frames original aligned frames retained by quality filtering, in sequence order
     * @param config void threshold and expected star-jitter scale
     * @return frame support and stationary-likelihood measurements with availability flags
     */
    static SlowMoverFrameEvidence measure(DetectedObject object,
                                          List<ImageFrame> frames,
                                          DetectionConfig config) {
        return measure(object, frames, frames == null ? null : FramePixelAccess.of(frames), config);
    }

    /** Measures per-frame slow-mover support reading pixels through {@code pixelAccess}. */
    static SlowMoverFrameEvidence measure(DetectedObject object,
                                          List<ImageFrame> frames,
                                          FramePixelAccess pixelAccess,
                                          DetectionConfig config) {
        if (object == null) {
            return unavailable();
        }
        return measureAll(List.of(object), frames, pixelAccess, config, 0, 0).get(0);
    }

    /**
     * Measures all mask-passing candidates in a single pass over the retained frames, reading each frame at most once
     * so bounded-memory runs never re-read frames per candidate. Results are returned in the exact order of
     * {@code objects}.
     */
    static List<SlowMoverFrameEvidence> measureAll(List<DetectedObject> objects,
                                                   List<ImageFrame> frames,
                                                   FramePixelAccess pixelAccess,
                                                   DetectionConfig config,
                                                   int imageWidth,
                                                   int imageHeight) {
        int candidateCount = objects == null ? 0 : objects.size();
        List<SlowMoverFrameEvidence> results = new ArrayList<>(candidateCount);
        if (candidateCount == 0) {
            return results;
        }
        FramePixelAccess access = pixelAccess != null
                ? pixelAccess
                : (frames == null ? null : FramePixelAccess.of(frames));
        if (frames == null || frames.isEmpty() || access == null) {
            for (int i = 0; i < candidateCount; i++) {
                results.add(unavailable());
            }
            return results;
        }

        CandidateSpec[] specs = new CandidateSpec[candidateCount];
        boolean anyValid = false;
        for (int i = 0; i < candidateCount; i++) {
            DetectedObject object = objects.get(i);
            if (object == null || object.rawPixels == null || object.rawPixels.isEmpty()) {
                continue;
            }
            specs[i] = CandidateSpec.from(object);
            anyValid = true;
        }
        if (!anyValid) {
            for (int i = 0; i < candidateCount; i++) {
                results.add(unavailable());
            }
            return results;
        }

        long frameBytes = (imageWidth > 0 && imageHeight > 0)
                ? (long) imageWidth * imageHeight * Short.BYTES
                : estimateFrameBytes(frames);
        List<Callable<FrameBatch>> tasks = new ArrayList<>(frames.size());
        for (int frameIndex = 0; frameIndex < frames.size(); frameIndex++) {
            int index = frameIndex;
            tasks.add(() -> evaluateFrame(index, frames.get(index), access, specs));
        }

        List<FrameBatch> batches;
        if (tasks.size() > 1 && frameBytes > 0L) {
            try {
                batches = WorkerPool.invokeAllWithScratch(tasks, frameBytes, 0L);
            } catch (ExecutionException failure) {
                throw new IllegalStateException("Slow-mover per-frame evidence failed.", failure.getCause());
            }
        } else {
            batches = new ArrayList<>(tasks.size());
            for (Callable<FrameBatch> task : tasks) {
                CancellationScope.check();
                try {
                    batches.add(task.call());
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new IllegalStateException("Slow-mover per-frame evidence failed.", failure);
                }
            }
        }

        for (int c = 0; c < candidateCount; c++) {
            CandidateSpec spec = specs[c];
            if (spec == null) {
                results.add(unavailable());
                continue;
            }
            int usable = 0;
            List<FrameMeasurement> supported = new ArrayList<>();
            for (int frameIndex = 0; frameIndex < batches.size(); frameIndex++) {
                FrameBatch batch = batches.get(frameIndex);
                if (batch == null || !batch.usable[c]) {
                    continue;
                }
                usable++;
                FrameMeasurement measurement = batch.measurements[c];
                if (measurement != null) {
                    supported.add(measurement);
                }
            }
            results.add(summarize(spec.object, frames, supported, usable, config));
        }
        return results;
    }

    /** Evaluates all mask-passing candidates against one frame, reading the frame's pixel matrix once. */
    private static FrameBatch evaluateFrame(int frameIndex,
                                            ImageFrame frame,
                                            FramePixelAccess access,
                                            CandidateSpec[] specs) {
        CancellationScope.check();
        short[][] pixels = frame == null ? null : access.pixels(frameIndex);
        if (frame == null || pixels == null || pixels.length == 0 || pixels[0].length == 0) {
            return null;
        }
        int height = pixels.length;
        int width = pixels[0].length;
        boolean[] usable = new boolean[specs.length];
        FrameMeasurement[] measurements = new FrameMeasurement[specs.length];
        for (int c = 0; c < specs.length; c++) {
            CandidateSpec spec = specs[c];
            if (spec == null || spec.minX < 0 || spec.minY < 0 || spec.maxY >= height || spec.maxX >= width) {
                continue;
            }
            LocalBackground background = estimateBackground(pixels, spec.minX, spec.maxX, spec.minY, spec.maxY,
                    spec.innerMargin, spec.outerMargin);
            if (background == null || isMostlyVoid(pixels, spec.object)) {
                continue;
            }
            usable[c] = true;
            FrameMeasurement measurement = findBestAperture(pixels, spec.object.rawPixels,
                    spec.apertureRadius, background, frameIndex);
            if (measurement != null && measurement.signalToNoise >= MIN_APERTURE_SNR) {
                measurements[c] = measurement;
            }
        }
        return new FrameBatch(usable, measurements);
    }

    /** Computes stationarity clustering and descriptive motion fit from one candidate's ordered frame measurements. */
    private static SlowMoverFrameEvidence summarize(DetectedObject object,
                                                    List<ImageFrame> frames,
                                                    List<FrameMeasurement> supported,
                                                    int usable,
                                                    DetectionConfig config) {
        boolean stationaryAvailable = supported.size() >= 3
                && supported.get(supported.size() - 1).frameIndex - supported.get(0).frameIndex
                >= (frames.size() - 1) / 2.0;
        double stationaryLikelihood = 0.0;
        if (stationaryAvailable) {
            double clusteringRadius = Math.max(0.75,
                    Math.min(Math.max(0.0, config.maxStarJitter), object.minorExtent / 2.0));
            int largestStationaryCluster = 0;
            for (FrameMeasurement center : supported) {
                int clusterSize = 0;
                for (FrameMeasurement measurement : supported) {
                    if (Math.hypot(center.x - measurement.x, center.y - measurement.y) <= clusteringRadius) {
                        clusterSize++;
                    }
                }
                largestStationaryCluster = Math.max(largestStationaryCluster, clusterSize);
            }
            stationaryLikelihood = 100.0 * largestStationaryCluster / supported.size();
        }

        List<SlowMoverMotionEvidence.Position> positions = new ArrayList<>(supported.size());
        for (FrameMeasurement measurement : supported) {
            ImageFrame frame = frames.get(measurement.frameIndex);
            positions.add(new SlowMoverMotionEvidence.Position(measurement.frameIndex, frame.sequenceIndex,
                    frame.timestamp, measurement.x, measurement.y, measurement.signalToNoise));
        }
        return new SlowMoverFrameEvidence(supported.size(), usable,
                stationaryAvailable, stationaryLikelihood, SlowMoverMotionEvidence.measure(positions, frames, object.angle));
    }

    /** Estimates one frame's 16-bit pixel array byte size from the first frame carrying resident pixels, or 0. */
    private static long estimateFrameBytes(List<ImageFrame> frames) {
        for (ImageFrame frame : frames) {
            if (frame != null && frame.pixelData != null && frame.pixelData.length > 0 && frame.pixelData[0] != null) {
                return (long) frame.pixelData.length * frame.pixelData[0].length * Short.BYTES;
            }
        }
        return 0L;
    }

    /**
     * Samples a local ring outside the candidate bounds and an inner exclusion margin.
     * Uses the ring median as sky level and scaled median absolute deviation as noise, with
     * a standard-deviation fallback and a one-ADU floor. Fewer than 16 samples make the
     * frame unusable for this candidate.
     */
    private static LocalBackground estimateBackground(short[][] image, int minX, int maxX, int minY, int maxY,
                                                       int innerMargin, int outerMargin) {
        int left = Math.max(0, minX - outerMargin);
        int right = Math.min(image[0].length - 1, maxX + outerMargin);
        int top = Math.max(0, minY - outerMargin);
        int bottom = Math.min(image.length - 1, maxY + outerMargin);
        int innerLeft = minX - innerMargin;
        int innerRight = maxX + innerMargin;
        int innerTop = minY - innerMargin;
        int innerBottom = maxY + innerMargin;
        int innerWidth = Math.max(0, Math.min(right, innerRight) - Math.max(left, innerLeft) + 1);
        int innerHeight = Math.max(0, Math.min(bottom, innerBottom) - Math.max(top, innerTop) + 1);
        int outerArea = (right - left + 1) * (bottom - top + 1);
        int[] values = new int[outerArea - innerWidth * innerHeight];
        int count = 0;
        for (int y = top; y <= bottom; y++) {
            for (int x = left; x <= right; x++) {
                if (x >= innerLeft && x <= innerRight && y >= innerTop && y <= innerBottom) {
                    continue;
                }
                values[count++] = PixelEncoding.toShiftedPositiveInt(image[y][x]);
            }
        }
        if (count < 16) {
            return null;
        }

        Arrays.sort(values, 0, count);
        double median = median(values, count);
        int[] deviations = new int[count];
        double squaredDeviationSum = 0.0;
        for (int index = 0; index < count; index++) {
            double deviation = values[index] - median;
            deviations[index] = (int) Math.round(Math.abs(deviation));
            squaredDeviationSum += deviation * deviation;
        }
        Arrays.sort(deviations);
        double sigma = Math.max(1.0, 1.4826 * median(deviations, count));
        if (sigma == 1.0) {
            sigma = Math.max(1.0, Math.sqrt(squaredDeviationSum / count));
        }
        return new LocalBackground(median, sigma);
    }

    /** Returns the median of the first {@code count} sorted integer samples. */
    private static double median(int[] sortedValues, int count) {
        return count % 2 == 0
                ? (sortedValues[count / 2 - 1] + sortedValues[count / 2]) / 2.0
                : sortedValues[count / 2];
    }

    /**
     * Excludes a frame when at least half the candidate footprint is at the fill level (registration padding). The
     * fill level is absolute, so a sky only a few sigma above zero doesn't count as padding.
     */
    private static boolean isMostlyVoid(short[][] image, DetectedObject object) {
        int voidPixels = 0;
        for (Pixel pixel : object.rawPixels) {
            if (PixelEncoding.toShiftedPositiveInt(image[pixel.y][pixel.x]) <= DataArea.FILL_LEVEL) {
                voidPixels++;
            }
        }
        return voidPixels * 2 >= object.rawPixels.size();
    }

    /**
     * Tries an aperture at every maximum-stack raw pixel and keeps the highest integrated SNR.
     * Signed background-subtracted flux determines SNR; positive excess alone weights the
     * centroid, so a negative noise pixel does not pull the reported position away from the source.
     */
    private static FrameMeasurement findBestAperture(short[][] image, List<Pixel> footprint,
                                                      double radius, LocalBackground background, int frameIndex) {
        int searchRadius = (int) Math.ceil(radius);
        double radiusSquared = radius * radius;
        double bestSignalToNoise = Double.NEGATIVE_INFINITY;
        FrameMeasurement best = null;
        for (Pixel center : footprint) {
            double signal = 0.0;
            double weightedX = 0.0;
            double weightedY = 0.0;
            double positiveSignal = 0.0;
            int count = 0;
            for (int y = Math.max(0, center.y - searchRadius);
                 y <= Math.min(image.length - 1, center.y + searchRadius); y++) {
                for (int x = Math.max(0, center.x - searchRadius);
                     x <= Math.min(image[0].length - 1, center.x + searchRadius); x++) {
                    int deltaX = x - center.x;
                    int deltaY = y - center.y;
                    if (deltaX * deltaX + deltaY * deltaY > radiusSquared) {
                        continue;
                    }
                    double excess = PixelEncoding.toShiftedPositiveInt(image[y][x]) - background.median;
                    signal += excess;
                    if (excess > 0.0) {
                        positiveSignal += excess;
                        weightedX += x * excess;
                        weightedY += y * excess;
                    }
                    count++;
                }
            }
            if (count == 0 || positiveSignal <= 0.0) {
                continue;
            }
            double signalToNoise = signal / (background.sigma * Math.sqrt(count));
            if (signalToNoise > bestSignalToNoise) {
                bestSignalToNoise = signalToNoise;
                best = new FrameMeasurement(frameIndex, weightedX / positiveSignal,
                        weightedY / positiveSignal, signalToNoise);
            }
        }
        return best;
    }

    /** Local sky level and noise in shifted-positive pixel units. */
    private static final class LocalBackground {
        private final double median;
        private final double sigma;

        private LocalBackground(double median, double sigma) {
            this.median = median;
            this.sigma = sigma;
        }
    }

    /** Precomputed bounding box and aperture parameters for one candidate evaluated across all frames. */
    private static final class CandidateSpec {
        private final DetectedObject object;
        private final int minX;
        private final int maxX;
        private final int minY;
        private final int maxY;
        private final double apertureRadius;
        private final int innerMargin;
        private final int outerMargin;

        private CandidateSpec(DetectedObject object, int minX, int maxX, int minY, int maxY,
                              double apertureRadius, int innerMargin, int outerMargin) {
            this.object = object;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.apertureRadius = apertureRadius;
            this.innerMargin = innerMargin;
            this.outerMargin = outerMargin;
        }

        /** Computes footprint bounds and aperture/ring margins for one candidate. */
        private static CandidateSpec from(DetectedObject object) {
            int minX = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int minY = Integer.MAX_VALUE;
            int maxY = Integer.MIN_VALUE;
            for (Pixel pixel : object.rawPixels) {
                minX = Math.min(minX, pixel.x);
                maxX = Math.max(maxX, pixel.x);
                minY = Math.min(minY, pixel.y);
                maxY = Math.max(maxY, pixel.y);
            }
            double apertureRadius = Math.max(1.5, Math.min(4.0, object.minorExtent / 2.0));
            int innerMargin = (int) Math.ceil(apertureRadius) + 1;
            int outerMargin = innerMargin + Math.max(4, (int) Math.ceil(object.minorExtent));
            return new CandidateSpec(object, minX, maxX, minY, maxY, apertureRadius, innerMargin, outerMargin);
        }
    }

    /** Per-frame evaluation outcomes across all mask-passing candidates. */
    private static final class FrameBatch {
        private final boolean[] usable;
        private final FrameMeasurement[] measurements;

        private FrameBatch(boolean[] usable, FrameMeasurement[] measurements) {
            this.usable = usable;
            this.measurements = measurements;
        }
    }

    /** Best candidate-local aperture position and signal strength in one original frame. */
    private static final class FrameMeasurement {
        private final int frameIndex;
        private final double x;
        private final double y;
        private final double signalToNoise;

        private FrameMeasurement(int frameIndex, double x, double y, double signalToNoise) {
            this.frameIndex = frameIndex;
            this.x = x;
            this.y = y;
            this.signalToNoise = signalToNoise;
        }
    }
}
