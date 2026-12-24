/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.fixedcamera;

import io.github.ppissias.jtransient.execution.CancellationScope;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

/**
 * Screening pass of the fixed-camera analysis: reads monochrome frames one at a time in time
 * order and learns the conditions timeline, star motion, local star shape, hot-pixel map and
 * foreground mask of each segment.
 *
 * <p>Frames are borrowed during {@link #accept(CameraFrame)}; the screening pass keeps only a
 * bounded reservoir of sampled frames plus small per-frame star lists, and a caller must keep a
 * borrowed pixel array alive until {@link #finish()} (afterwards no frame is retained). Memory is
 * bounded by the reservoir size and the number of bright stars kept per frame. Reservoir frames
 * are normalized by scalar sky for the static median and hot pixels, and by a 64-pixel tile sky
 * for foreground occupancy, so sky changes and twilight gradients through a long night do not
 * turn the sky into foreground. Call {@link #finish()} once at the end; a screening instance is
 * used once.</p>
 */
public final class CameraScreening {
    private final CameraSettings settings;
    private final long startedAtMillis = System.currentTimeMillis();
    private final List<FrameCondition> conditions = new ArrayList<>();
    private final List<SegmentModel> segments = new ArrayList<>();
    private final ArrayDeque<Double> recentSky = new ArrayDeque<>();
    private final ArrayDeque<Double> recentNoise = new ArrayDeque<>();
    private final ArrayDeque<Double> recentStarCount = new ArrayDeque<>();
    private SegmentData current;
    private boolean finished;

    private static final int CONDITION_WINDOW = 21;
    private static final int STAR_BORDER = 12;
    private static final double FOREGROUND_OCCUPANCY = 0.25;
    /** Smaller pieces of changing brightness are taken for stars crossing a pixel, not for foreground. */
    private static final int MIN_FOREGROUND_PIECE_PX = 6;
    private static final double HOT_SIGMA = 8.0;

    /** One measured star patch sample used to learn the local star shape. */
    private static final class ShapeSample {
        final double x;
        final double y;
        final double fwhmMajor;
        final double fwhmMinor;
        final double elongation;

        ShapeSample(double x, double y, double fwhmMajor, double fwhmMinor, double elongation) {
            this.x = x;
            this.y = y;
            this.fwhmMajor = fwhmMajor;
            this.fwhmMinor = fwhmMinor;
            this.elongation = elongation;
        }
    }

    /** One reservoir frame with the scalar sky level used to normalise it during finalisation. */
    private static final class ReservoirFrame {
        final short[][] pixels;
        final double skyMedian;

        ReservoirFrame(short[][] pixels, double skyMedian) {
            this.pixels = pixels;
            this.skyMedian = skyMedian;
        }
    }

    /** Result of detecting bright stars in one frame. */
    private static final class StarDetection {
        final List<DetectedStar> stars;
        final List<ShapeSample> shapes;
        final int totalPeaks;
        final int[] tileStars;

        StarDetection(List<DetectedStar> stars, List<ShapeSample> shapes, int totalPeaks, int[] tileStars) {
            this.stars = stars;
            this.shapes = shapes;
            this.totalPeaks = totalPeaks;
            this.tileStars = tileStars;
        }
    }

    /** Mutable accumulation state of the segment currently being screened. */
    private static final class SegmentData {
        int firstFrameIndex = -1;
        int lastFrameIndex = -1;
        int width;
        int height;
        long lastTimestampMillis = -1;
        long lastExposureMillis = -1;
        final List<StarFrame> starFrames = new ArrayList<>();
        final List<ShapeSample> shapeSamples = new ArrayList<>();
        final List<Double> noiseSamples = new ArrayList<>();
        final List<Double> skyLevels = new ArrayList<>();
        final List<ReservoirFrame> reservoir = new ArrayList<>();
        final List<Double> recentGaps = new ArrayList<>();
        int reservoirCounter;
        int reservoirStride = 1;
    }

    /**
     * Creates a screening pass with default settings.
     */
    public CameraScreening() {
        this(new CameraSettings());
    }

    /**
     * Creates a screening pass capturing a copy of the supplied settings.
     *
     * @param settings settings to copy
     */
    public CameraScreening(CameraSettings settings) {
        this.settings = settings == null ? new CameraSettings() : settings.copy();
    }

    /**
     * Accepts the next frame in time order.
     *
     * @param frame borrowed frame; not modified
     */
    public void accept(CameraFrame frame) {
        if (finished) throw new IllegalStateException("screening already finished");
        if (frame == null) throw new IllegalArgumentException("frame must not be null");
        if (current != null && startsNewSegment(frame)) {
            finalizeCurrentSegment();
        }
        if (current == null) {
            current = new SegmentData();
            current.width = frame.width;
            current.height = frame.height;
            current.firstFrameIndex = frame.frameIndex;
        }

        double[] stats = frameSkyAndNoise(frame.pixels);
        double skyMedian = stats[0];
        double skyNoise = stats[1];
        StarDetection detection = detectStars(frame, skyNoise);

        EnumSet<ConditionFlag> flags = EnumSet.noneOf(ConditionFlag.class);
        double medSky = medianDeque(recentSky, skyMedian);
        if (recentSky.size() >= 3 && skyMedian > settings.skyHighFactor * medSky) {
            flags.add(ConditionFlag.SKY_LEVEL_HIGH);
        }
        double medNoise = medianDeque(recentNoise, skyNoise);
        if (recentNoise.size() >= 3 && skyNoise > settings.noiseHighFactor * medNoise) {
            flags.add(ConditionFlag.NOISE_HIGH);
        }
        double medStars = medianDeque(recentStarCount, detection.totalPeaks);
        if (recentStarCount.size() >= 3 && medStars > 0 && detection.totalPeaks < settings.starCountDropFactor * medStars) {
            flags.add(ConditionFlag.STAR_COUNT_DROP);
        }
        pushBounded(recentSky, skyMedian);
        pushBounded(recentNoise, skyNoise);
        pushBounded(recentStarCount, detection.totalPeaks);

        conditions.add(new FrameCondition(frame.frameIndex, frame.timestampMillis, skyMedian, skyNoise,
                detection.totalPeaks, flags, CloudPatches.tileSky(frame.pixels, frame.width, frame.height),
                detection.tileStars));

        current.lastFrameIndex = frame.frameIndex;
        current.lastTimestampMillis = frame.timestampMillis;
        if (frame.exposureMillis > 0) current.lastExposureMillis = frame.exposureMillis;
        current.starFrames.add(new StarFrame(frame.frameIndex, frame.timestampMillis, detection.stars));
        current.shapeSamples.addAll(detection.shapes);
        current.noiseSamples.add(skyNoise);
        addToReservoir(current, frame.pixels, skyMedian);
    }

    /**
     * Finishes screening and returns the conditions timeline and learned segment models.
     *
     * @return screening result
     */
    public CameraScreeningResult finish() {
        if (!finished) {
            if (current != null) finalizeCurrentSegment();
            List<FrameCondition> marked = CloudPatches.mark(conditions, segments);
            conditions.clear();
            conditions.addAll(marked);
            finished = true;
        }
        return new CameraScreeningResult(conditions, segments, System.currentTimeMillis() - startedAtMillis);
    }

    /** Returns whether a frame starts a new segment by size, exposure or a long time gap. */
    private boolean startsNewSegment(CameraFrame frame) {
        if (frame.width != current.width || frame.height != current.height) return true;
        if (frame.exposureMillis > 0 && current.lastExposureMillis > 0) {
            double diff = Math.abs(frame.exposureMillis - current.lastExposureMillis) / (double) current.lastExposureMillis;
            if (diff > 0.05) return true;
        }
        if (frame.timestampMillis > 0 && current.lastTimestampMillis > 0) {
            double gap = (frame.timestampMillis - current.lastTimestampMillis) / 1000.0;
            if (gap <= 0) return false;
            if (current.recentGaps.size() >= 2) {
                double[] gaps = new double[current.recentGaps.size()];
                for (int i = 0; i < gaps.length; i++) gaps[i] = current.recentGaps.get(i);
                Arrays.sort(gaps);
                double medianGap = gaps[gaps.length / 2];
                if (gap > Math.max(5.0 * medianGap, 30.0)) return true;
            }
            current.recentGaps.add(gap);
            if (current.recentGaps.size() > 10) current.recentGaps.remove(0);
        }
        return false;
    }

    /** Adds a frame to the bounded uniform reservoir using decimation when full. */
    private void addToReservoir(SegmentData data, short[][] pixels, double skyMedian) {
        if (data.reservoirCounter % data.reservoirStride == 0) {
            data.reservoir.add(new ReservoirFrame(pixels, skyMedian));
            data.skyLevels.add(skyMedian);
        }
        data.reservoirCounter++;
        if (data.reservoir.size() > Math.max(3, settings.screeningReservoirFrames)) {
            List<ReservoirFrame> thinned = new ArrayList<>();
            List<Double> thinnedSkies = new ArrayList<>();
            for (int i = 0; i < data.reservoir.size(); i += 2) {
                thinned.add(data.reservoir.get(i));
                thinnedSkies.add(data.skyLevels.get(i));
            }
            data.reservoir.clear();
            data.reservoir.addAll(thinned);
            data.skyLevels.clear();
            data.skyLevels.addAll(thinnedSkies);
            data.reservoirStride *= 2;
        }
    }

    /** Finalizes the accumulated segment and appends its model. */
    private void finalizeCurrentSegment() {
        SegmentData data = current;
        current = null;
        if (data == null || data.firstFrameIndex < 0 || data.reservoir.isEmpty()) return;
        int width = data.width;
        int height = data.height;
        int n = data.reservoir.size();
        double noise = medianOf(data.noiseSamples);
        if (!(noise > 1e-6)) noise = 1.0;

        // Static and hot-pixel median: normalise each reservoir frame by its scalar sky level so
        // slow sky changes through the night do not bias the temporal median.
        double referenceSky = medianOf(data.skyLevels);
        int[] offsets = new int[n];
        for (int i = 0; i < n; i++) offsets[i] = (int) Math.round(data.skyLevels.get(i) - referenceSky);
        // Occupancy foreground: subtract each frame's own coarse local sky (64 px tile medians),
        // so twilight gradients and broad cloud brightness do not turn sky regions into foreground;
        // static foliage is handled separately by the static foreground mask below.
        final int tile = 64;
        int gridW = (width + tile - 1) / tile;
        int gridH = (height + tile - 1) / tile;
        double[][][] meshes = new double[n][gridH][gridW];
        for (int i = 0; i < n; i++) {
            meshes[i] = coarseSkyMesh(data.reservoir.get(i).pixels, width, height, tile);
        }
        short[][] medianImage = new short[height][width];
        boolean[][] rawForeground = new boolean[height][width];
        double highThreshold = 5.0 * noise;
        int[] values = new int[n];
        int[] localValues = new int[n];
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            int ty = y / tile;
            for (int x = 0; x < width; x++) {
                int tx = x / tile;
                for (int i = 0; i < n; i++) {
                    short[][] pixels = data.reservoir.get(i).pixels;
                    values[i] = pixels[y][x] - offsets[i];
                    localValues[i] = (int) Math.round(pixels[y][x] - meshes[i][ty][tx]);
                }
                Arrays.sort(values, 0, n);
                int med = (n & 1) == 1 ? values[n / 2] : (int) Math.round(0.5 * (values[n / 2 - 1] + values[n / 2]));
                medianImage[y][x] = (short) clampShort(med);
                if (n >= 5) {
                    Arrays.sort(localValues, 0, n);
                    int localMed = (n & 1) == 1 ? localValues[n / 2]
                            : (int) Math.round(0.5 * (localValues[n / 2 - 1] + localValues[n / 2]));
                    int high = 0;
                    int low = 0;
                    for (int i = 0; i < n; i++) {
                        if (localValues[i] > localMed + highThreshold) high++;
                        else if (localValues[i] < localMed - highThreshold) low++;
                    }
                    if (high > FOREGROUND_OCCUPANCY * n || low > FOREGROUND_OCCUPANCY * n) {
                        rawForeground[y][x] = true;
                    }
                }
            }
        }

        // Static foreground: larger areas of the temporal median that differ from the local sky level.
        double[][] largeLocal = MaskOps.boxBlur(medianImage, 25);
        double staticThreshold = Math.max(6.0 * noise, 8.0);
        boolean[][] rawStatic = new boolean[height][width];
        for (int y = 0; y < height; y++) {
            CancellationScope.check();
            for (int x = 0; x < width; x++) {
                if (Math.abs(medianImage[y][x] - largeLocal[y][x]) > staticThreshold) {
                    rawStatic[y][x] = true;
                }
            }
        }
        rawStatic = keepLargeComponents(rawStatic, 40);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (rawStatic[y][x]) rawForeground[y][x] = true;
            }
        }
        // In a crowded sky many pixels see a star in a quarter of the frames. They are specks of a pixel or two;
        // grown like real foreground they would cover the Milky Way. They mark crowded sky instead.
        int growth = Math.max(0, settings.foregroundDilationPx);
        boolean[][] crowdedMask = MaskOps.dilate(MaskOps.close(rawForeground, 2), growth);
        rawForeground = keepLargeComponents(rawForeground, MIN_FOREGROUND_PIECE_PX);

        // Hot pixels: isolated pixels standing above their local median-image surroundings.
        double[][] local = MaskOps.boxBlur(medianImage, 3);
        boolean[][] rawHot = new boolean[height][width];
        for (int y = 1; y < height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                if (rawForeground[y][x]) continue;
                double dev = medianImage[y][x] - local[y][x];
                if (dev <= HOT_SIGMA * noise) continue;
                boolean localMax = true;
                for (int dy = -1; dy <= 1 && localMax; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if ((dx != 0 || dy != 0) && medianImage[y + dy][x + dx] > medianImage[y][x]) {
                            localMax = false;
                            break;
                        }
                    }
                }
                if (localMax) rawHot[y][x] = true;
            }
        }
        boolean[][] hotMask = MaskOps.dilate(rawHot, 1);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (rawHot[y][x]) rawForeground[y][x] = false;
            }
        }
        boolean[][] foregroundMask = MaskOps.dilate(MaskOps.close(rawForeground, 2), growth);
        // User-excluded rectangles apply exactly, without dilation.
        if (settings.excludedAreas != null) {
            for (int[] r : settings.excludedAreas) {
                if (r == null || r.length < 4) continue;
                int x0 = Math.max(0, r[0]);
                int y0 = Math.max(0, r[1]);
                int x1 = Math.min(width, r[0] + r[2]);
                int y1 = Math.min(height, r[1] + r[3]);
                for (int yy = y0; yy < y1; yy++) {
                    for (int xx = x0; xx < x1; xx++) foregroundMask[yy][xx] = true;
                }
            }
        }

        // Star shape model from samples outside the masks.
        @SuppressWarnings("unchecked")
        List<Double>[] major = new List[StarShapeModel.GRID * StarShapeModel.GRID];
        @SuppressWarnings("unchecked")
        List<Double>[] minor = new List[StarShapeModel.GRID * StarShapeModel.GRID];
        @SuppressWarnings("unchecked")
        List<Double>[] elong = new List[StarShapeModel.GRID * StarShapeModel.GRID];
        for (int r = 0; r < major.length; r++) {
            major[r] = new ArrayList<>();
            minor[r] = new ArrayList<>();
            elong[r] = new ArrayList<>();
        }
        List<Double> globalMajor = new ArrayList<>();
        List<Double> globalMinor = new ArrayList<>();
        List<Double> globalElong = new ArrayList<>();
        for (ShapeSample s : data.shapeSamples) {
            int ix = (int) Math.round(s.x);
            int iy = (int) Math.round(s.y);
            if (ix < 0 || iy < 0 || ix >= width || iy >= height) continue;
            if (foregroundMask[iy][ix] || hotMask[iy][ix]) continue;
            int gx = Math.max(0, Math.min(StarShapeModel.GRID - 1, (int) Math.floor(s.x * StarShapeModel.GRID / width)));
            int gy = Math.max(0, Math.min(StarShapeModel.GRID - 1, (int) Math.floor(s.y * StarShapeModel.GRID / height)));
            int r = gy * StarShapeModel.GRID + gx;
            major[r].add(s.fwhmMajor);
            minor[r].add(s.fwhmMinor);
            elong[r].add(s.elongation);
            globalMajor.add(s.fwhmMajor);
            globalMinor.add(s.fwhmMinor);
            globalElong.add(s.elongation);
        }
        StarShapeModel shapeModel = new StarShapeModel(major, minor, elong, globalMajor, globalMinor, globalElong);

        MotionModel motion = MotionFitter.fit(width, height, data.starFrames, foregroundMask, hotMask, settings);
        segments.add(new SegmentModel(data.firstFrameIndex, data.lastFrameIndex, width, height, motion, shapeModel,
                hotMask, foregroundMask, crowdedMask));
    }

    /** Returns per-tile sky medians of a frame on a square tile grid. */
    private static double[][] coarseSkyMesh(short[][] pixels, int width, int height, int tile) {
        int gridW = (width + tile - 1) / tile;
        int gridH = (height + tile - 1) / tile;
        double[][] mesh = new double[gridH][gridW];
        int[] sample = new int[((tile + 1) / 2) * ((tile + 1) / 2)];
        for (int gy = 0; gy < gridH; gy++) {
            for (int gx = 0; gx < gridW; gx++) {
                int x0 = gx * tile, x1 = Math.min(width, x0 + tile);
                int y0 = gy * tile, y1 = Math.min(height, y0 + tile);
                int count = 0;
                for (int y = y0; y < y1; y += 2) {
                    for (int x = x0; x < x1; x += 2) {
                        if (count < sample.length) sample[count++] = pixels[y][x];
                    }
                }
                if (count == 0) {
                    mesh[gy][gx] = 0;
                    continue;
                }
                Arrays.sort(sample, 0, count);
                mesh[gy][gx] = (count & 1) == 1 ? sample[count / 2]
                        : 0.5 * (sample[count / 2 - 1] + sample[count / 2]);
            }
        }
        return mesh;
    }

    /** Keeps 8-connected components of a raw mask whose pixel area is at least minArea. */
    private static boolean[][] keepLargeComponents(boolean[][] raw, int minArea) {
        int h = raw.length;
        int w = raw[0].length;
        boolean[][] out = new boolean[h][w];
        boolean[][] seen = new boolean[h][w];
        int[] stack = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (!raw[y][x] || seen[y][x]) continue;
                int count = 0;
                stack[count++] = y * w + x;
                seen[y][x] = true;
                int cursor = 0;
                while (cursor < count) {
                    int idx = stack[cursor++];
                    int cy = idx / w;
                    int cx = idx % w;
                    for (int dy = -1; dy <= 1; dy++) {
                        int ny = cy + dy;
                        if (ny < 0 || ny >= h) continue;
                        for (int dx = -1; dx <= 1; dx++) {
                            int nx = cx + dx;
                            if (nx < 0 || nx >= w) continue;
                            if (raw[ny][nx] && !seen[ny][nx]) {
                                seen[ny][nx] = true;
                                stack[count++] = ny * w + nx;
                            }
                        }
                    }
                }
                if (count >= minArea) {
                    for (int i = 0; i < count; i++) {
                        int idx = stack[i];
                        out[idx / w][idx % w] = true;
                    }
                }
            }
        }
        return out;
    }

    /** Clamps a value to the signed-short range. */
    private static int clampShort(int v) {
        return v > 32767 ? 32767 : (v < -32768 ? -32768 : v);
    }

    /** Measures the sky median and a robust noise estimate from one frame. */
    private static double[] frameSkyAndNoise(short[][] pixels) {
        int h = pixels.length;
        int w = pixels[0].length;
        int[] hist = new int[65536];
        long total = 0;
        for (int y = 0; y < h; y++) {
            short[] row = pixels[y];
            for (int x = 0; x < w; x++) {
                hist[row[x] + 32768]++;
                total++;
            }
        }
        long half = total / 2;
        long cum = 0;
        int median = 0;
        for (int i = 0; i < hist.length; i++) {
            cum += hist[i];
            if (cum > half) {
                median = i - 32768;
                break;
            }
        }
        int[] dHist = new int[65536];
        long dTotal = 0;
        for (int y = 0; y < h; y++) {
            short[] row = pixels[y];
            for (int x = 0; x + 1 < w; x++) {
                int d = Math.abs((int) row[x + 1] - (int) row[x]);
                dHist[d]++;
                dTotal++;
            }
        }
        long dHalf = dTotal / 2;
        long dCum = 0;
        int dMedian = 0;
        for (int i = 0; i < dHist.length; i++) {
            dCum += dHist[i];
            if (dCum > dHalf) {
                dMedian = i;
                break;
            }
        }
        double noise = 1.4826 * dMedian / Math.sqrt(2.0);
        if (noise < 1e-6) {
            double p16 = histogramPercentile(hist, 0.16);
            double p84 = histogramPercentile(hist, 0.84);
            noise = Math.max(1e-6, (p84 - p16) / 2.0);
        }
        return new double[]{median, noise};
    }

    /** Returns a histogram percentile in stored pixel units. */
    private static double histogramPercentile(int[] hist, double q) {
        long total = 0;
        for (int v : hist) total += v;
        long target = (long) (q * total);
        long cum = 0;
        for (int i = 0; i < hist.length; i++) {
            cum += hist[i];
            if (cum >= target) return i - 32768;
        }
        return hist.length - 1 - 32768;
    }

    /** Detects bright point stars and collects star shape samples from one frame. */
    private StarDetection detectStars(CameraFrame frame, double noise) {
        short[][] pixels = frame.pixels;
        int h = frame.height;
        int w = frame.width;
        double[][] background = MaskOps.boxBlur(pixels, 8);
        double[][] hp = new double[h][w];
        for (int y = 0; y < h; y++) {
            CancellationScope.check();
            for (int x = 0; x < w; x++) hp[y][x] = pixels[y][x] - background[y][x];
        }
        double[][] sm = MaskOps.smooth3x3(hp);
        double threshold = Math.max(settings.starDetectionSigma * noise, 1e-6);
        double[] pxList = new double[2048];
        double[] pyList = new double[2048];
        double[] peakList = new double[2048];
        int candidateCount = 0;
        for (int y = STAR_BORDER; y < h - STAR_BORDER; y++) {
            CancellationScope.check();
            for (int x = STAR_BORDER; x < w - STAR_BORDER; x++) {
                double v = sm[y][x];
                if (v <= threshold) continue;
                boolean isMax = true;
                for (int dy = -3; dy <= 3 && isMax; dy++) {
                    for (int dx = -3; dx <= 3; dx++) {
                        if ((dx != 0 || dy != 0) && sm[y + dy][x + dx] > v) {
                            isMax = false;
                            break;
                        }
                    }
                }
                if (!isMax) continue;
                if (candidateCount == pxList.length) {
                    int cap = pxList.length * 2;
                    pxList = Arrays.copyOf(pxList, cap);
                    pyList = Arrays.copyOf(pyList, cap);
                    peakList = Arrays.copyOf(peakList, cap);
                }
                pxList[candidateCount] = x;
                pyList[candidateCount] = y;
                peakList[candidateCount] = v;
                candidateCount++;
            }
        }
        final double[] peaks = peakList;
        Integer[] order = new Integer[candidateCount];
        for (int i = 0; i < candidateCount; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(peaks[b], peaks[a]));
        int keep = Math.min(candidateCount, Math.max(1, settings.maxStarsPerFrame));
        List<DetectedStar> stars = new ArrayList<>(keep);
        List<ShapeSample> shapes = new ArrayList<>(keep);
        // When brighter peaks exceed the cap, spread the selection over a spatial grid so bright
        // foreground foliage and stationary hot pixels cannot fill every slot and starve open sky.
        final int grid = 8;
        int quota = Math.max(1, (int) Math.ceil(keep / (double) (grid * grid)));
        int[] cellCount = new int[grid * grid];
        for (int k = 0; k < candidateCount && stars.size() < keep; k++) {
            int idx = order[k];
            int x = (int) pxList[idx];
            int y = (int) pyList[idx];
            if (candidateCount > keep) {
                int cx = Math.min(grid - 1, Math.max(0, x * grid / w));
                int cy = Math.min(grid - 1, Math.max(0, y * grid / h));
                int cell = cy * grid + cx;
                if (cellCount[cell] >= quota) continue;
                cellCount[cell]++;
            }
            double sum = 0, sx = 0, sy = 0;
            for (int dy = -2; dy <= 2; dy++) {
                for (int dx = -2; dx <= 2; dx++) {
                    double weight = Math.max(0, hp[y + dy][x + dx]);
                    sum += weight;
                    sx += weight * dx;
                    sy += weight * dy;
                }
            }
            if (sum <= 0) continue;
            double cx = x + sx / sum;
            double cy = y + sy / sum;
            if (Math.abs(cx - x) > 1.5 || Math.abs(cy - y) > 1.5) continue;
            double shape[] = patchShape(hp, x, y, noise);
            double fwhmMajor = shape == null ? Double.NaN : shape[0];
            stars.add(new DetectedStar(cx, cy, peakList[idx], fwhmMajor));
            if (shape != null) {
                shapes.add(new ShapeSample(cx, cy, shape[0], shape[1], shape[2]));
            }
        }
        return new StarDetection(stars, shapes, candidateCount,
                CloudPatches.tileStars(pxList, pyList, candidateCount, w, h));
    }

    /**
     * Measures major/minor FWHM and elongation of a star from an 11x11 high-pass patch.
     * Returns null when the patch has no positive weight.
     */
    private static double[] patchShape(double[][] hp, int x, int y, double noise) {
        int h = hp.length;
        int w = hp[0].length;
        if (x < 6 || y < 6 || x >= w - 6 || y >= h - 6) return null;
        double pmax = 0;
        for (int dy = -5; dy <= 5; dy++) {
            for (int dx = -5; dx <= 5; dx++) {
                double v = hp[y + dy][x + dx];
                if (v > pmax) pmax = v;
            }
        }
        if (!(pmax > 0)) return null;
        double threshold = Math.max(0.08 * pmax, 2.0 * noise);
        double tot = 0, mx = 0, my = 0;
        for (int dy = -5; dy <= 5; dy++) {
            for (int dx = -5; dx <= 5; dx++) {
                double wgt = Math.max(0, hp[y + dy][x + dx] - threshold);
                tot += wgt;
                mx += wgt * dx;
                my += wgt * dy;
            }
        }
        if (tot <= 0) return null;
        mx /= tot;
        my /= tot;
        double cxx = 0, cyy = 0, cxy = 0;
        for (int dy = -5; dy <= 5; dy++) {
            for (int dx = -5; dx <= 5; dx++) {
                double wgt = Math.max(0, hp[y + dy][x + dx] - threshold);
                double ux = dx - mx;
                double uy = dy - my;
                cxx += wgt * ux * ux;
                cyy += wgt * uy * uy;
                cxy += wgt * ux * uy;
            }
        }
        cxx /= tot;
        cyy /= tot;
        cxy /= tot;
        double tr = cxx + cyy;
        double det = cxx * cyy - cxy * cxy;
        double disc = Math.sqrt(Math.max(0, tr * tr / 4 - det));
        double lambda1 = Math.max(0.0, tr / 2 + disc);
        double lambda2 = Math.max(0.0, tr / 2 - disc);
        double sMajor = Math.sqrt(lambda1);
        double sMinor = Math.sqrt(lambda2);
        if (!(sMajor > 0)) return null;
        double fwhmMajor = 2.3548 * sMajor;
        double fwhmMinor = 2.3548 * sMinor;
        double elongation = sMajor / Math.max(sMinor, 1e-6);
        return new double[]{fwhmMajor, fwhmMinor, elongation};
    }

    /** Pushes a value into a bounded deque, dropping the oldest when full. */
    private static void pushBounded(ArrayDeque<Double> deque, double value) {
        deque.addLast(value);
        while (deque.size() > CONDITION_WINDOW) deque.removeFirst();
    }

    /** Returns the median of a deque, or the fallback when empty. */
    private static double medianDeque(ArrayDeque<Double> deque, double fallback) {
        if (deque.isEmpty()) return fallback;
        double[] a = new double[deque.size()];
        int i = 0;
        for (double v : deque) a[i++] = v;
        Arrays.sort(a);
        int n = a.length;
        return (n & 1) == 1 ? a[n / 2] : 0.5 * (a[n / 2 - 1] + a[n / 2]);
    }

    /** Returns the median of a list of double values, or 0 when empty. */
    private static double medianOf(List<Double> values) {
        if (values.isEmpty()) return 0;
        double[] a = new double[values.size()];
        for (int i = 0; i < a.length; i++) a[i] = values.get(i);
        Arrays.sort(a);
        int n = a.length;
        return (n & 1) == 1 ? a[n / 2] : 0.5 * (a[n / 2 - 1] + a[n / 2]);
    }
}
