/*
 * SpacePixels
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
import io.github.ppissias.jtransient.execution.DiagnosticContext;

import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.config.DetectionConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Detects bright connected components in a single frame and derives their morphology.
 */
public class SourceExtractor {

    // --- OPTIMIZATION: Moved directional arrays to static constants to avoid reallocation ---
    private static final int[] DX = {-1, -1, -1, 0, 0, 1, 1, 1};
    private static final int[] DY = {-1, 0, 1, -1, 1, -1, 0, 1};

    // =================================================================
    // HELPER CLASSES
    // =================================================================



    /**
     * Oriented geometric measurements of a connected pixel footprint.
     * Parallel and perpendicular refer to the object's intensity-derived {@link DetectedObject#angle};
     * major and minor are those two extents sorted by size.
     */
    public static final class BlobGeometry {
        /** Full extent along the object's angle, including one pixel of width. */
        public final double parallelExtent;
        /** Full extent across the object's angle, including one pixel of width. */
        public final double perpendicularExtent;
        /** Larger of the parallel and perpendicular extents. */
        public final double majorExtent;
        /** Smaller of the parallel and perpendicular extents. */
        public final double minorExtent;
        /** Major extent divided by minor extent. */
        public final double axisRatio;
        /** Raw-pixel count divided by parallelExtent * perpendicularExtent. */
        public final double fillFactor;
        /** Minimum pixel projection along the object's angle, used for streak-profile bins. */
        public final double minParallel;

        private BlobGeometry(double parallelExtent, double perpendicularExtent, double fillFactor, double minParallel) {
            this.parallelExtent = parallelExtent;
            this.perpendicularExtent = perpendicularExtent;
            this.majorExtent = Math.max(parallelExtent, perpendicularExtent);
            this.minorExtent = Math.min(parallelExtent, perpendicularExtent);
            this.axisRatio = majorExtent / Math.max(1.0, minorExtent);
            this.fillFactor = fillFactor;
            this.minParallel = minParallel;
        }
    }

    /**
     * Background statistics derived from sigma-clipped histogram analysis.
     */
    public static class BackgroundMetrics {
        /** Estimated background median in shifted ADU space. */
        public double median;
        /** Estimated background sigma in shifted ADU space. */
        public double sigma;
        /** Detection threshold derived from the chosen sigma multiplier. */
        public double threshold;
    }

    /**
     * Bundles the extracted objects with the thresholds used to produce them.
     */
    public static class ExtractionResult {
        /** Objects that survived the blob and artifact filters. */
        public final List<DetectedObject> objects;
        /** Background model used by the extraction pass. */
        public final BackgroundMetrics backgroundMetrics;
        /** Seed threshold used to start blob growth. */
        public final double seedThreshold;
        /** Lower hysteresis threshold used while growing blobs. */
        public final double growThreshold;

        /**
         * Creates an immutable extraction result.
         */
        public ExtractionResult(List<DetectedObject> objects, BackgroundMetrics bg, double seedThreshold, double growThreshold) {
            this.objects = objects;
            this.backgroundMetrics = bg;
            this.seedThreshold = seedThreshold;
            this.growThreshold = growThreshold;
        }
    }

    // =================================================================
    // CORE EXTRACTION PIPELINE
    // =================================================================

    /**
     * Main method to run the detection pipeline on a single frame, keeping objects up to
     * {@link DataArea#MARGIN} px from the image edge. Allows overriding the primary thresholds.
     *
     * @param image input frame
     * @param sigmaMultiplier seed threshold multiplier used for this extraction pass
     * @param minPixels minimum footprint size required to keep an object
     * @param config pipeline configuration containing grow and artifact filters
     * @return extracted objects and background statistics
     */
    public static ExtractionResult extractSources(short[][] image, double sigmaMultiplier, int minPixels, DetectionConfig config) {
        return extractSources(image, sigmaMultiplier, minPixels, config, null);
    }

    /**
     * Runs the detection pipeline on a single frame, measuring the sky only inside the given area (the part of the
     * frame where every frame of the session has image data), so registration fill doesn't distort it. Objects are
     * kept up to {@link DataArea#MARGIN} px from the image edge.
     *
     * @param image input frame
     * @param sigmaMultiplier seed threshold multiplier used for this extraction pass
     * @param minPixels minimum footprint size required to keep an object
     * @param config pipeline configuration containing grow and artifact filters
     * @param backgroundArea where the sky is measured, or null for the whole frame
     * @return extracted objects and background statistics
     */
    public static ExtractionResult extractSources(short[][] image, double sigmaMultiplier, int minPixels, DetectionConfig config,
                                                  DataArea backgroundArea) {
        return extractSources(image, sigmaMultiplier, minPixels, config, backgroundArea, null);
    }

    /**
     * Runs the detection pipeline on a single frame, keeping only objects inside a search area: every pixel of a point
     * source, and the centroid of a streak (a trail may continue where only this frame has data).
     *
     * @param image input frame
     * @param sigmaMultiplier seed threshold multiplier used for this extraction pass
     * @param minPixels minimum footprint size required to keep an object
     * @param config pipeline configuration containing grow and artifact filters
     * @param backgroundArea where the sky is measured, or null for the whole frame
     * @param searchArea where objects are kept, or null for the whole frame less {@link DataArea#MARGIN} px
     * @return extracted objects and background statistics
     */
    public static ExtractionResult extractSources(short[][] image, double sigmaMultiplier, int minPixels, DetectionConfig config,
                                                  DataArea backgroundArea, DataArea searchArea) {
        int height = image.length;
        int width = image[0].length;

        // 1. Calculate Background
        BackgroundMetrics bg = calculateBackgroundSigmaClipped(image, width, height, sigmaMultiplier, config, backgroundArea);

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.printf("BACKGROUND STATS -> Median: %.2f | Sigma: %.2f | Seed Thresh: %.2f | Grow Thresh: %.2f%n",
                    bg.median, bg.sigma, bg.median + (bg.sigma * sigmaMultiplier), bg.median + (bg.sigma * config.growSigmaMultiplier));
            DiagnosticContext.printf("  -> Engine Config Applied [MinPix: %d | BaseSigma: %.2f | GrowSigma: %.2f]%n",
                    minPixels, sigmaMultiplier, config.growSigmaMultiplier);
        }

        double seedThreshold = bg.median + (bg.sigma * sigmaMultiplier);
        double growThreshold = bg.median + (bg.sigma * config.growSigmaMultiplier);
        DataArea area = searchArea != null ? searchArea : DataArea.fullFrame(width, height);

        // 2. Setup for BFS Blob Detection (primitive arrays reused across blobs to avoid boxed Pixel churn)
        List<DetectedObject> detectedObjects = new ArrayList<>();
        boolean[][] visited = new boolean[height][width];
        int[] blobX = new int[256];
        int[] blobY = new int[256];
        int[] blobVal = new int[256];

        // --- DEBUG TELEMETRY COUNTERS ---
        int statBfsTriggers = 0;
        int statRejectedNoise = 0;
        int statRejectedEdge = 0;

        // 3. Scan the image
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            for (int x = 0; x < width; x++) {
                CancellationScope.checkEvery64(x);

                int pixelValue = PixelEncoding.toShiftedPositiveInt(image[y][x]);

                if (pixelValue > seedThreshold && !visited[y][x]) {
                    statBfsTriggers++;

                    int head = 0;
                    int tail = 1;
                    blobX[0] = x;
                    blobY[0] = y;
                    blobVal[0] = pixelValue;
                    visited[y][x] = true;

                    // --- FAST BFS LOOP ---
                    while (head < tail) {
                        if ((head & 1023) == 0) {
                            CancellationScope.check();
                        }
                        int px = blobX[head];
                        int py = blobY[head];
                        head++;

                        for (int i = 0; i < 8; i++) {
                            int nx = px + DX[i];
                            int ny = py + DY[i];

                            if (nx >= 0 && nx < width && ny >= 0 && ny < height) {
                                if (!visited[ny][nx]) {
                                    int nValue = PixelEncoding.toShiftedPositiveInt(image[ny][nx]);
                                    if (nValue > growThreshold) {
                                        visited[ny][nx] = true;
                                        if (tail == blobX.length) {
                                            int nextCapacity = blobX.length * 2;
                                            blobX = Arrays.copyOf(blobX, nextCapacity);
                                            blobY = Arrays.copyOf(blobY, nextCapacity);
                                            blobVal = Arrays.copyOf(blobVal, nextCapacity);
                                        }
                                        blobX[tail] = nx;
                                        blobY[tail] = ny;
                                        blobVal[tail] = nValue;
                                        tail++;
                                    }
                                }
                            }
                        }
                    }

                    // 4. Centroiding and Filtering
                    if (tail >= minPixels) {
                        DetectedObject obj = analyzeShape(blobX, blobY, blobVal, tail, bg, config);

                        if (obj.isNoise) {
                            statRejectedNoise++;
                            continue;
                        }

                        if (!isInside(obj, blobX, blobY, tail, area)) {
                            statRejectedEdge++;
                            continue;
                        }

                        obj.rawPixels = CompactPixelList.copyOf(blobX, blobY, blobVal, tail);
                        obj.pixelArea = tail;
                        detectedObjects.add(obj);
                    } else {
                        statRejectedNoise++;
                    }
                }
            }
        }

        // --- PRINT FINAL FRAME TELEMETRY SUMMARY ---
        if (DiagnosticContext.enabled()) {
            DiagnosticContext.printf("  -> Extracted %d valid objects. [BFS Triggers: %d | Rejected Noise: %d | Outside Search Area: %d]%n",
                    detectedObjects.size(), statBfsTriggers, statRejectedNoise, statRejectedEdge);
        }

        return new ExtractionResult(detectedObjects, bg, seedThreshold, growThreshold);
    }

    /**
     * Whether an object lies inside an area: every pixel of a point source, the centroid of a streak.
     *
     * @param object detected object with its footprint
     * @param area where every frame has image data
     */
    public static boolean isInside(DetectedObject object, DataArea area) {
        if (object.isStreak || object.rawPixels == null) {
            return area.contains(object.x, object.y);
        }
        if (object.rawPixels instanceof CompactPixelList compact) {
            int count = compact.size();
            for (int i = 0; i < count; i++) {
                CancellationScope.checkEvery64(i);
                if (!area.contains(compact.xAt(i), compact.yAt(i))) {
                    return false;
                }
            }
            return true;
        }
        int visited = 0;
        for (Pixel pixel : object.rawPixels) {
            CancellationScope.checkEvery64(visited++);
            if (!area.contains(pixel.x, pixel.y)) {
                return false;
            }
        }
        return true;
    }

    /** Checks area containment directly on the primitive BFS coordinate buffers before compact list allocation. */
    private static boolean isInside(DetectedObject object, int[] xs, int[] ys, int count, DataArea area) {
        if (object.isStreak) {
            return area.contains(object.x, object.y);
        }
        for (int i = 0; i < count; i++) {
            CancellationScope.checkEvery64(i);
            if (!area.contains(xs[i], ys[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Fast Histogram-based background estimation using Iterative Sigma Clipping.
     *
     * @param image frame pixels to analyze
     * @param width frame width
     * @param height frame height
     * @param sigmaMultiplier multiplier used to derive the reported threshold
     * @param config configuration containing clipping settings
     * @return background median, sigma, and derived threshold
     */
    public static BackgroundMetrics calculateBackgroundSigmaClipped(short[][] image, int width, int height, double sigmaMultiplier, DetectionConfig config) {
        return calculateBackgroundSigmaClipped(image, width, height, sigmaMultiplier, config, null);
    }

    /**
     * Histogram-based background estimation using iterative sigma clipping, on the pixels inside an area only.
     *
     * @param area where the sky is measured, or null for the whole frame; an empty area also measures the whole frame
     * @see #calculateBackgroundSigmaClipped(short[][], int, int, double, DetectionConfig)
     */
    public static BackgroundMetrics calculateBackgroundSigmaClipped(short[][] image, int width, int height, double sigmaMultiplier,
                                                                    DetectionConfig config, DataArea area) {
        BackgroundMetrics metrics = new BackgroundMetrics();
        int[] histogram = new int[65536];

        boolean inArea = area != null && area.getPixelCount() > 0 && area.getWidth() == width && area.getHeight() == height;
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            int[] runs = inArea ? area.rowRuns(y) : new int[]{0, width - 1};
            for (int r = 0; r < runs.length; r += 2) {
                for (int x = runs[r]; x <= runs[r + 1]; x++) {
                    CancellationScope.checkEvery64(x);
                    int val = PixelEncoding.toShiftedPositiveInt(image[y][x]);
                    histogram[val]++;
                }
            }
        }

        int currentMinBin = 0;
        int currentMaxBin = 65535;
        double currentMedian = 0;
        double currentSigma = 0;

        for (int iter = 0; iter < config.bgClippingIterations; iter++) {
            CancellationScope.check();
            long count = 0;
            long validPixelCount = 0;

            for (int i = currentMinBin; i <= currentMaxBin; i++) {
                CancellationScope.checkEvery64(i);
                validPixelCount += histogram[i];
            }

            if (validPixelCount == 0) break;

            for (int i = currentMinBin; i <= currentMaxBin; i++) {
                CancellationScope.checkEvery64(i);
                count += histogram[i];
                if (count >= validPixelCount / 2) {
                    currentMedian = i;
                    break;
                }
            }

            double sumSqDiff = 0;
            for (int i = currentMinBin; i <= currentMaxBin; i++) {
                CancellationScope.checkEvery64(i);
                if (histogram[i] > 0) {
                    double diff = i - currentMedian;
                    sumSqDiff += (diff * diff) * histogram[i];
                }
            }
            currentSigma = Math.sqrt(sumSqDiff / validPixelCount);

            currentMinBin = (int) Math.max(0, Math.floor(currentMedian - (config.bgClippingFactor * currentSigma)));
            currentMaxBin = (int) Math.min(65535, Math.ceil(currentMedian + (config.bgClippingFactor * currentSigma)));
        }

        metrics.median = currentMedian;
        metrics.sigma = currentSigma;
        metrics.threshold = currentMedian + (currentSigma * sigmaMultiplier);

        return metrics;
    }

    /**
     * Calculates intensity moments and oriented raw-pixel geometry for a blob.
     *
     * @param blob extracted footprint pixels
     * @param bg background metrics used for intensity weighting
     * @param config configuration containing streak classification thresholds
     * @return analyzed object populated with morphology metrics
     */
    public static DetectedObject analyzeShape(List<Pixel> blob, BackgroundMetrics bg, DetectionConfig config) {
        DetectedObject obj = new DetectedObject(0, 0, 0, blob.size());

        // Calculate Peak Sigma for Anomaly Rescue
        double maxPixelValue = 0;
        int visited = 0;
        for (Pixel p : blob) {
            CancellationScope.checkEvery64(visited++);
            if (p.value > maxPixelValue) {
                maxPixelValue = p.value;
            }
        }
        obj.peakSigma = (maxPixelValue - bg.median) / bg.sigma;

        double m00 = 0;
        double m10 = 0;
        double m01 = 0;

        visited = 0;
        for (Pixel p : blob) {
            CancellationScope.checkEvery64(visited++);
            double intensity = p.value - bg.median;
            if (intensity <= 0) intensity = 1;

            m00 += intensity;
            m10 += p.x * intensity;
            m01 += p.y * intensity;
        }

        obj.x = m10 / m00;
        obj.y = m01 / m00;
        obj.totalFlux = m00;
        double sigmaFloor = Math.max(bg.sigma, 1.0e-6);
        obj.integratedSigma = m00 / (sigmaFloor * Math.sqrt(Math.max(blob.size(), 1)));

        double mu20 = 0, mu02 = 0, mu11 = 0;
        visited = 0;
        for (Pixel p : blob) {
            CancellationScope.checkEvery64(visited++);
            double intensity = p.value - bg.median;
            if (intensity <= 0) intensity = 1;

            double dx = p.x - obj.x;
            double dy = p.y - obj.y;

            mu20 += (dx * dx) * intensity;
            mu02 += (dy * dy) * intensity;
            mu11 += (dx * dy) * intensity;
        }

        return finalizeShape(obj, blob.size(), m00, mu20, mu02, mu11, blob, config, null, null);
    }

    /** Primitive-array equivalent of {@link #analyzeShape(List, BackgroundMetrics, DetectionConfig)} with identical math. */
    private static DetectedObject analyzeShape(int[] xs, int[] ys, int[] values, int count,
                                               BackgroundMetrics bg, DetectionConfig config) {
        DetectedObject obj = new DetectedObject(0, 0, 0, count);

        double maxPixelValue = 0;
        for (int i = 0; i < count; i++) {
            CancellationScope.checkEvery64(i);
            if (values[i] > maxPixelValue) {
                maxPixelValue = values[i];
            }
        }
        obj.peakSigma = (maxPixelValue - bg.median) / bg.sigma;

        double m00 = 0;
        double m10 = 0;
        double m01 = 0;
        for (int i = 0; i < count; i++) {
            CancellationScope.checkEvery64(i);
            double intensity = values[i] - bg.median;
            if (intensity <= 0) intensity = 1;

            m00 += intensity;
            m10 += xs[i] * intensity;
            m01 += ys[i] * intensity;
        }

        obj.x = m10 / m00;
        obj.y = m01 / m00;
        obj.totalFlux = m00;
        double sigmaFloor = Math.max(bg.sigma, 1.0e-6);
        obj.integratedSigma = m00 / (sigmaFloor * Math.sqrt(Math.max(count, 1)));

        double mu20 = 0, mu02 = 0, mu11 = 0;
        for (int i = 0; i < count; i++) {
            CancellationScope.checkEvery64(i);
            double intensity = values[i] - bg.median;
            if (intensity <= 0) intensity = 1;

            double dx = xs[i] - obj.x;
            double dy = ys[i] - obj.y;

            mu20 += (dx * dx) * intensity;
            mu02 += (dy * dy) * intensity;
            mu11 += (dx * dy) * intensity;
        }

        return finalizeShape(obj, count, m00, mu20, mu02, mu11, null, config, xs, ys);
    }

    /** Completes moment eigenvalues, orientation, oriented extent and streak classification from list or primitive arrays. */
    private static DetectedObject finalizeShape(DetectedObject obj, int count, double m00,
                                                double mu20, double mu02, double mu11,
                                                List<Pixel> blob, DetectionConfig config,
                                                int[] xs, int[] ys) {
        mu20 /= m00;
        mu02 /= m00;
        mu11 /= m00;

        double delta = Math.sqrt((mu20 - mu02) * (mu20 - mu02) + 4 * mu11 * mu11);
        double lambda1 = (mu20 + mu02 + delta) / 2.0;
        double lambda2 = (mu20 + mu02 - delta) / 2.0;

        if (lambda2 < 0.001) lambda2 = 0.001;
        if (lambda1 < 0.001) lambda1 = 0.001;

        obj.elongation = Math.sqrt(lambda1 / lambda2);
        obj.angle = 0.5 * Math.atan2(2 * mu11, mu20 - mu02);
        obj.pixelArea = count;
        BlobGeometry geometry = blob != null ? measureBlobGeometry(obj, blob) : measureBlobGeometry(obj, xs, ys, count);
        obj.majorExtent = geometry.majorExtent;
        obj.minorExtent = geometry.minorExtent;
        obj.axisRatio = geometry.axisRatio;
        obj.fillFactor = geometry.fillFactor;

        double sigmaSq = lambda1 + lambda2;
        obj.fwhm = 2.355 * Math.sqrt(sigmaSq);

        if (obj.elongation > config.streakMinElongation && count >= config.streakMinPixels) {
            obj.isStreak = true;
            obj.isNoise = false;
        } else {
            obj.isStreak = false;
            obj.isNoise = false;
        }

        return obj;
    }

    /**
     * Measures an object's raw-pixel footprint along and across its intensity-derived angle.
     *
     * @param obj object with an orientation and connected raw pixels
     * @return oriented extents, ratio, and fill factor; zero values when no raw pixels exist
     */
    public static BlobGeometry measureBlobGeometry(DetectedObject obj) {
        return measureBlobGeometry(obj, obj.rawPixels);
    }

    private static BlobGeometry measureBlobGeometry(DetectedObject obj, List<Pixel> pixels) {
        if (pixels == null || pixels.isEmpty()) {
            return new BlobGeometry(0.0, 0.0, 0.0, 0.0);
        }

        double directionX = Math.cos(obj.angle);
        double directionY = Math.sin(obj.angle);
        double minParallel = Double.POSITIVE_INFINITY;
        double maxParallel = Double.NEGATIVE_INFINITY;
        double minPerpendicular = Double.POSITIVE_INFINITY;
        double maxPerpendicular = Double.NEGATIVE_INFINITY;
        if (pixels instanceof CompactPixelList compact) {
            int count = compact.size();
            for (int i = 0; i < count; i++) {
                CancellationScope.checkEvery64(i);
                double offsetX = compact.xAt(i) - obj.x;
                double offsetY = compact.yAt(i) - obj.y;
                double parallel = offsetX * directionX + offsetY * directionY;
                double perpendicular = -offsetX * directionY + offsetY * directionX;
                minParallel = Math.min(minParallel, parallel);
                maxParallel = Math.max(maxParallel, parallel);
                minPerpendicular = Math.min(minPerpendicular, perpendicular);
                maxPerpendicular = Math.max(maxPerpendicular, perpendicular);
            }
        } else {
            int visited = 0;
            for (Pixel pixel : pixels) {
                CancellationScope.checkEvery64(visited++);
                double offsetX = pixel.x - obj.x;
                double offsetY = pixel.y - obj.y;
                double parallel = offsetX * directionX + offsetY * directionY;
                double perpendicular = -offsetX * directionY + offsetY * directionX;
                minParallel = Math.min(minParallel, parallel);
                maxParallel = Math.max(maxParallel, parallel);
                minPerpendicular = Math.min(minPerpendicular, perpendicular);
                maxPerpendicular = Math.max(maxPerpendicular, perpendicular);
            }
        }

        // The added pixel accounts for the width of the two extreme pixel centers.
        double parallelExtent = maxParallel - minParallel + 1.0;
        double perpendicularExtent = maxPerpendicular - minPerpendicular + 1.0;
        double fillFactor = pixels.size() / (parallelExtent * perpendicularExtent);
        return new BlobGeometry(parallelExtent, perpendicularExtent, fillFactor, minParallel);
    }

    /** Measures oriented extent directly on primitive BFS coordinate buffers without allocating {@link Pixel}s. */
    private static BlobGeometry measureBlobGeometry(DetectedObject obj, int[] xs, int[] ys, int count) {
        if (count <= 0) {
            return new BlobGeometry(0.0, 0.0, 0.0, 0.0);
        }
        double directionX = Math.cos(obj.angle);
        double directionY = Math.sin(obj.angle);
        double minParallel = Double.POSITIVE_INFINITY;
        double maxParallel = Double.NEGATIVE_INFINITY;
        double minPerpendicular = Double.POSITIVE_INFINITY;
        double maxPerpendicular = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            CancellationScope.checkEvery64(i);
            double offsetX = xs[i] - obj.x;
            double offsetY = ys[i] - obj.y;
            double parallel = offsetX * directionX + offsetY * directionY;
            double perpendicular = -offsetX * directionY + offsetY * directionX;
            minParallel = Math.min(minParallel, parallel);
            maxParallel = Math.max(maxParallel, parallel);
            minPerpendicular = Math.min(minPerpendicular, perpendicular);
            maxPerpendicular = Math.max(maxPerpendicular, perpendicular);
        }
        double parallelExtent = maxParallel - minParallel + 1.0;
        double perpendicularExtent = maxPerpendicular - minPerpendicular + 1.0;
        double fillFactor = count / (parallelExtent * perpendicularExtent);
        return new BlobGeometry(parallelExtent, perpendicularExtent, fillFactor, minParallel);
    }

    /**
     * Rejects short dumbbell / peanut streak footprints that are more consistent with two nearby stars
     * than with a continuously illuminated moving streak. This is shape-only and scale-aware.
     *
     * @param obj streak candidate to inspect
     * @return {@code true} when the footprint looks like a close binary-star pair
     */
    public static boolean isBinaryStarLikeStreakShape(DetectedObject obj) {
        if (obj.rawPixels == null || obj.rawPixels.size() < 10) return false;

        double dx = Math.cos(obj.angle);
        double dy = Math.sin(obj.angle);
        BlobGeometry geometry = measureBlobGeometry(obj);
        double minPar = geometry.minParallel;
        double length = geometry.parallelExtent;
        double width = geometry.perpendicularExtent;
        if (length < 6.0 || width < 2.0) return false;

        if (geometry.fillFactor < 0.35) return false;

        int bins = Math.max(6, Math.min(8, (int) Math.round(length)));
        double binSpan = Math.max(1.0, length / bins);
        int[] counts = new int[bins];
        double[] binMinPerp = new double[bins];
        double[] binMaxPerp = new double[bins];
        for (int i = 0; i < bins; i++) {
            CancellationScope.checkEvery64(i);
            binMinPerp[i] = Double.MAX_VALUE;
            binMaxPerp[i] = -Double.MAX_VALUE;
        }

        int visited = 0;
        for (Pixel p : obj.rawPixels) {
            CancellationScope.checkEvery64(visited++);
            double vx = p.x - obj.x;
            double vy = p.y - obj.y;
            double par = vx * dx + vy * dy;
            double perp = -vx * dy + vy * dx;

            int bin = (int) ((par - minPar) / binSpan);
            if (bin < 0) bin = 0;
            if (bin >= bins) bin = bins - 1;

            counts[bin]++;
            if (perp < binMinPerp[bin]) binMinPerp[bin] = perp;
            if (perp > binMaxPerp[bin]) binMaxPerp[bin] = perp;
        }

        int firstOccupied = -1;
        int lastOccupied = -1;
        for (int i = 0; i < bins; i++) {
            CancellationScope.checkEvery64(i);
            if (counts[i] > 0) {
                if (firstOccupied == -1) {
                    firstOccupied = i;
                }
                lastOccupied = i;
            }
        }

        if (firstOccupied == -1 || lastOccupied - firstOccupied < 4) {
            return false;
        }

        int span = lastOccupied - firstOccupied + 1;
        int middleStart = firstOccupied + (span / 3);
        int middleEnd = lastOccupied - (span / 3);
        int leftEnd = middleStart - 1;
        int rightStart = middleEnd + 1;
        if (leftEnd < firstOccupied || rightStart > lastOccupied) {
            return false;
        }

        int leftPeakCount = 0;
        int rightPeakCount = 0;
        double leftPeakWidth = 0.0;
        double rightPeakWidth = 0.0;
        int middleMinCount = Integer.MAX_VALUE;
        double middleMinWidth = Double.MAX_VALUE;

        for (int i = firstOccupied; i <= leftEnd; i++) {
            CancellationScope.checkEvery64(i);
            if (counts[i] > leftPeakCount) {
                leftPeakCount = counts[i];
            }
            if (counts[i] > 0) {
                double binWidth = binMaxPerp[i] - binMinPerp[i] + 1.0;
                if (binWidth > leftPeakWidth) {
                    leftPeakWidth = binWidth;
                }
            }
        }

        for (int i = rightStart; i <= lastOccupied; i++) {
            CancellationScope.checkEvery64(i);
            if (counts[i] > rightPeakCount) {
                rightPeakCount = counts[i];
            }
            if (counts[i] > 0) {
                double binWidth = binMaxPerp[i] - binMinPerp[i] + 1.0;
                if (binWidth > rightPeakWidth) {
                    rightPeakWidth = binWidth;
                }
            }
        }

        for (int i = middleStart; i <= middleEnd; i++) {
            CancellationScope.checkEvery64(i);
            middleMinCount = Math.min(middleMinCount, counts[i]);
            if (counts[i] > 0) {
                middleMinWidth = Math.min(middleMinWidth, binMaxPerp[i] - binMinPerp[i] + 1.0);
            } else {
                middleMinWidth = 0.0;
            }
        }

        if (leftPeakCount == 0 || rightPeakCount == 0) {
            return false;
        }

        int minPeakCount = Math.min(leftPeakCount, rightPeakCount);
        int maxPeakCount = Math.max(leftPeakCount, rightPeakCount);
        if (maxPeakCount > Math.max(4, minPeakCount * 2.8)) {
            return false;
        }

        double minPeakWidth = Math.min(leftPeakWidth, rightPeakWidth);
        double maxPeakWidth = Math.max(leftPeakWidth, rightPeakWidth);
        if (maxPeakWidth > Math.max(4.0, minPeakWidth * 2.8)) {
            return false;
        }

        boolean middleCountSuppressed = middleMinCount == 0 || middleMinCount < (minPeakCount * 0.55);
        boolean middleWidthSuppressed = middleMinWidth == 0.0 || middleMinWidth < (minPeakWidth * 0.72);

        return middleCountSuppressed && middleWidthSuppressed;
    }

}
