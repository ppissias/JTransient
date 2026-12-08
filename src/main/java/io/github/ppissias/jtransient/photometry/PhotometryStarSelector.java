/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.photometry;

import io.github.ppissias.jtransient.model.DetectedObject;
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.config.PhotometryGeometry;
import io.github.ppissias.jtransient.core.DataArea;
import io.github.ppissias.jtransient.core.PixelEncoding;
import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.WorkerPool;
import io.github.ppissias.jtransient.telemetry.PipelineTelemetry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

/**
 * Picks the master stars that can be measured reliably and estimates the session saturation level.
 *
 * <p>Bright stars are deliberately kept: readiness check B needs them to find where linearity ends,
 * and the measurements of stars brighter than that limit are flagged per frame instead.</p>
 */
final class PhotometryStarSelector {

    /** A master star chosen for measurement. */
    static final class Star {
        final double x;
        final double y;
        final double flux;

        Star(double x, double y, double flux) {
            this.x = x;
            this.y = y;
            this.flux = flux;
        }
    }

    /** Spatial regions per axis used to spread the selected stars across the field. */
    private static final int SELECTION_GRID = 8;
    /** A neighbour at least this fraction of a star's flux, inside the inner annulus radius, makes the star crowded. */
    private static final double BRIGHT_NEIGHBOUR_FLUX_RATIO = 0.1;
    /** Extra margin, in pixels, for residual registration offsets. */
    private static final double OFFSET_ALLOWANCE_PIXELS = 2.0;
    /** Pixels within this fraction of a frame's maximum count towards a saturation pile-up. */
    private static final double PILE_UP_TOLERANCE = 0.001;
    /** Fewest pixels at the top of the histogram that make a pile-up. */
    private static final int PILE_UP_MIN_PIXELS = 5;
    /** Saturation level, as a fraction of the 16-bit maximum, when no frame shows a pile-up. */
    private static final double NO_PILE_UP_FRACTION = 0.95;

    private PhotometryStarSelector() {
    }

    /**
     * Selects isolated, point-like master stars away from edges and void padding.
     */
    static List<Star> select(List<DetectedObject> masterStars,
                             short[][] masterStack,
                             double sessionFwhm,
                             double saturationThreshold,
                             DetectionConfig config,
                             PipelineTelemetry.PhotometryTelemetry telemetry) {
        return select(masterStars, masterStack, sessionFwhm, saturationThreshold, config, telemetry, null);
    }

    /**
     * Selects isolated, point-like master stars whose aperture and sky ring lie inside the data area, so every
     * light curve has data in every kept frame. Without a data area, the whole frame less 3 px is used.
     *
     * @param masterStars stationary sources extracted from the master stack
     * @param masterStack median master stack
     * @param sessionFwhm median FWHM of the clean frames, in pixels
     * @param saturationThreshold peak level (shifted domain) at or above which a master star is treated as saturated
     * @param config pipeline configuration
     * @param telemetry receives the selection counters
     * @param dataArea where every kept frame has image data, or null for the whole frame
     * @return selected stars, brightest first
     */
    static List<Star> select(List<DetectedObject> masterStars,
                             short[][] masterStack,
                             double sessionFwhm,
                             double saturationThreshold,
                             DetectionConfig config,
                             PipelineTelemetry.PhotometryTelemetry telemetry,
                             DataArea dataArea) {
        int height = masterStack.length;
        int width = masterStack[0].length;
        PhotometryGeometry geometry = PhotometryGeometry.resolve(config, sessionFwhm);
        double outerRadius = geometry.annulusOuterRadius() + OFFSET_ALLOWANCE_PIXELS;
        double innerRadius = geometry.annulusInnerRadius();
        DataArea area = dataArea != null ? dataArea : DataArea.fullFrame(width, height);

        NeighbourIndex neighbours = new NeighbourIndex(masterStars, Math.max(4.0, innerRadius));
        double apertureRadius = geometry.mainRadius();
        double[] enclosed = enclosedFractionTable(sessionFwhm / 2.355, apertureRadius, innerRadius + apertureRadius);
        telemetry.masterStarsConsidered = masterStars.size();

        List<Star> survivors = new ArrayList<>();
        for (DetectedObject star : masterStars) {
            if (star.isStreak) {
                telemetry.starsRejectedStreak++;
                continue;
            }
            if (star.elongation > config.photometryMaxElongation) {
                telemetry.starsRejectedElongated++;
                continue;
            }
            if (!area.containsDisc(star.x, star.y, outerRadius)) {
                telemetry.starsRejectedEdgeOrVoid++;
                continue;
            }
            if (neighbours.isContaminated(star, sessionFwhm, innerRadius, enclosed)) {
                telemetry.starsRejectedCrowded++;
                continue;
            }
            if (masterPeak(masterStack, star.x, star.y) >= saturationThreshold) {
                telemetry.starsRejectedSaturated++;
                continue;
            }
            survivors.add(new Star(star.x, star.y, star.totalFlux));
        }

        List<Star> selected = spreadAcrossField(survivors, width, height, config.photometryMaxStars);
        telemetry.starsRejectedByCap = survivors.size() - selected.size();
        telemetry.starsSelected = selected.size();
        selected.sort(Comparator.comparingDouble((Star s) -> s.flux).reversed());
        return selected;
    }

    /**
     * Estimates the saturation level from the pile-up of clipped pixels at the top of each frame's
     * histogram. Frames without a pile-up do not vote; when no frame has one, 95% of the 16-bit
     * encoding maximum is used and check B remains the guard against roll-off below full well.
     *
     * @return saturation level in the shifted non-negative pixel domain
     */
    static double estimateSaturationLevel(List<ImageFrame> frames) {
        return estimateSaturationLevel(io.github.ppissias.jtransient.core.FramePixelAccess.of(frames));
    }

    /** Estimates session saturation level reading one frame at a time from {@code access}. */
    static double estimateSaturationLevel(io.github.ppissias.jtransient.core.FramePixelAccess access) {
        return estimateSaturationLevel(access, 0L);
    }

    /**
     * Estimates session saturation level reading each frame once from {@code access}. When {@code frameScratchBytes} is
     * positive and multiple frames are present, independent frames are scanned concurrently under
     * {@link WorkerPool#invokeAllWithScratch} so bounded-memory sessions avoid sequential disk reads.
     */
    static double estimateSaturationLevel(io.github.ppissias.jtransient.core.FramePixelAccess access,
                                          long frameScratchBytes) {
        int n = access.frameCount();
        double[] pileUps = new double[n];
        int found = 0;
        if (n > 1 && frameScratchBytes > 0L) {
            List<Callable<Double>> tasks = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                int index = i;
                tasks.add(() -> {
                    CancellationScope.check();
                    return pileUpLevel(access.pixels(index));
                });
            }
            List<Double> levels;
            try {
                levels = WorkerPool.invokeAllWithScratch(tasks, frameScratchBytes + 262_144L, 0L);
            } catch (ExecutionException failure) {
                throw new IllegalStateException("Saturation level estimation failed.", failure.getCause());
            }
            for (Double level : levels) {
                if (level != null && !Double.isNaN(level)) {
                    pileUps[found++] = level;
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                CancellationScope.check();
                double level = pileUpLevel(access.pixels(i));
                if (!Double.isNaN(level)) {
                    pileUps[found++] = level;
                }
            }
        }
        if (found == 0) {
            return NO_PILE_UP_FRACTION * 65535.0;
        }
        return PhotometryMath.median(pileUps, found);
    }

    /**
     * One frame's saturation level, as {@link #estimateSaturationLevel} finds it for a session: the top of the histogram
     * when clipped pixels pile up there, else 95% of the 16-bit maximum.
     */
    static double saturationLevel(short[][] pixels) {
        double level = pileUpLevel(pixels);
        return Double.isNaN(level) ? NO_PILE_UP_FRACTION * 65535.0 : level;
    }

    /** The frame's brightest level when at least {@code PILE_UP_MIN_PIXELS} pixels pile up at it, else NaN. */
    private static double pileUpLevel(short[][] pixels) {
        int[] histogram = new int[65536];
        int max = 0;
        for (short[] row : pixels) {
            for (short value : row) {
                int v = PixelEncoding.toShiftedPositiveInt(value);
                histogram[v]++;
                if (v > max) {
                    max = v;
                }
            }
        }
        int tolerance = Math.max(1, (int) Math.round(PILE_UP_TOLERANCE * max));
        int atTop = 0;
        for (int v = Math.max(0, max - tolerance); v <= max; v++) {
            atTop += histogram[v];
        }
        return atTop >= PILE_UP_MIN_PIXELS ? max : Double.NaN;
    }

    /**
     * Median of a regular pixel sample, in the shifted domain.
     */
    static double sampleMedian(short[][] image) {
        int height = image.length;
        int width = image[0].length;
        int step = Math.max(1, (int) Math.sqrt((double) width * height / 200_000.0));
        double[] sample = new double[((height + step - 1) / step) * ((width + step - 1) / step)];
        int n = 0;
        for (int y = 0; y < height; y += step) {
            for (int x = 0; x < width; x += step) {
                sample[n++] = PixelEncoding.toShiftedPositiveInt(image[y][x]);
            }
        }
        return PhotometryMath.median(sample, n);
    }

    /**
     * Keeps at most {@code maxStars}, spread over a grid of field regions and, inside each region,
     * over the whole brightness range: each region contributes its share of the cap, taken at evenly
     * spaced brightness ranks. Taking the brightest first would fill a rich field with stars close to
     * saturation and leave too few in the linear range.
     */
    private static List<Star> spreadAcrossField(List<Star> stars, int width, int height, int maxStars) {
        if (maxStars <= 0 || stars.size() <= maxStars) {
            return new ArrayList<>(stars);
        }
        List<List<Star>> regions = new ArrayList<>();
        for (int i = 0; i < SELECTION_GRID * SELECTION_GRID; i++) {
            regions.add(new ArrayList<>());
        }
        for (Star star : stars) {
            int gx = Math.min(SELECTION_GRID - 1, (int) (star.x * SELECTION_GRID / width));
            int gy = Math.min(SELECTION_GRID - 1, (int) (star.y * SELECTION_GRID / height));
            regions.get(gy * SELECTION_GRID + gx).add(star);
        }
        double fraction = maxStars / (double) stars.size();
        List<Star> selected = new ArrayList<>(maxStars);
        for (List<Star> region : regions) {
            region.sort(Comparator.comparingDouble((Star s) -> s.flux).reversed());
            int quota = (int) Math.round(region.size() * fraction);
            for (int k = 0; k < quota && selected.size() < maxStars; k++) {
                // Centre of the k-th of 'quota' equal rank intervals.
                int rank = (int) Math.floor((k + 0.5) * region.size() / quota);
                selected.add(region.get(Math.min(region.size() - 1, rank)));
            }
        }
        return selected;
    }

    /**
     * Highest master-stack value within one pixel of the star centre, in the shifted domain.
     */
    private static int masterPeak(short[][] image, double cx, double cy) {
        int x0 = (int) Math.round(cx);
        int y0 = (int) Math.round(cy);
        int peak = 0;
        for (int y = Math.max(0, y0 - 1); y <= Math.min(image.length - 1, y0 + 1); y++) {
            for (int x = Math.max(0, x0 - 1); x <= Math.min(image[0].length - 1, x0 + 1); x++) {
                peak = Math.max(peak, PixelEncoding.toShiftedPositiveInt(image[y][x]));
            }
        }
        return peak;
    }

    /** Largest share of a star's aperture light that its neighbours may add before it counts as crowded. */
    static final double MAX_APERTURE_CONTAMINATION = 0.02;
    private static final double ENCLOSED_TABLE_STEP = 0.05;

    /**
     * Fraction of a Gaussian star's light that falls inside a circular aperture centred {@code d} pixels away,
     * tabulated every {@link #ENCLOSED_TABLE_STEP} pixels from 0 to {@code maxDistance}.
     */
    static double[] enclosedFractionTable(double sigma, double apertureRadius, double maxDistance) {
        int n = (int) Math.ceil(maxDistance / ENCLOSED_TABLE_STEP) + 2;
        double[] table = new double[n];
        int radialSteps = 48;
        int angularSteps = 96;
        double dr = apertureRadius / radialSteps;
        double dt = 2 * Math.PI / angularSteps;
        double norm = 1.0 / (2 * Math.PI * sigma * sigma);
        for (int i = 0; i < n; i++) {
            double d = i * ENCLOSED_TABLE_STEP;
            double sum = 0;
            for (int ri = 0; ri < radialSteps; ri++) {
                double r = (ri + 0.5) * dr;
                for (int ti = 0; ti < angularSteps; ti++) {
                    double t = (ti + 0.5) * dt;
                    double dist2 = r * r + d * d - 2 * r * d * Math.cos(t);
                    sum += Math.exp(-dist2 / (2 * sigma * sigma)) * r;
                }
            }
            table[i] = norm * sum * dr * dt;
        }
        return table;
    }

    private static double enclosedAt(double[] table, double d) {
        int i = (int) Math.round(d / ENCLOSED_TABLE_STEP);
        return i < table.length ? table[i] : 0.0;
    }

    /**
     * Grid lookup of master stars for the crowding test.
     */
    private static final class NeighbourIndex {
        private final double cellSize;
        private final Map<Long, List<DetectedObject>> cells = new HashMap<>();

        NeighbourIndex(List<DetectedObject> stars, double cellSize) {
            this.cellSize = cellSize;
            for (DetectedObject star : stars) {
                cells.computeIfAbsent(key((int) Math.floor(star.x / cellSize), (int) Math.floor(star.y / cellSize)),
                        k -> new ArrayList<>()).add(star);
            }
        }

        /**
         * True when neighbours add more than {@link #MAX_APERTURE_CONTAMINATION} of the star's own aperture light, a
         * neighbour sits within one FWHM (centroids and apertures merge), or a neighbour of at least
         * {@link #BRIGHT_NEIGHBOUR_FLUX_RATIO} of the star's flux lies inside the sky annulus's inner radius.
         */
        boolean isContaminated(DetectedObject star, double fwhm, double innerRadius, double[] enclosed) {
            double searchRadius = (enclosed.length - 2) * ENCLOSED_TABLE_STEP;
            int span = (int) Math.ceil(searchRadius / cellSize);
            int cx = (int) Math.floor(star.x / cellSize);
            int cy = (int) Math.floor(star.y / cellSize);
            double own = star.totalFlux * enclosed[0];
            double added = 0;
            for (int gy = cy - span; gy <= cy + span; gy++) {
                for (int gx = cx - span; gx <= cx + span; gx++) {
                    List<DetectedObject> cell = cells.get(key(gx, gy));
                    if (cell == null) {
                        continue;
                    }
                    for (DetectedObject other : cell) {
                        if (other == star) {
                            continue;
                        }
                        double d = Math.hypot(other.x - star.x, other.y - star.y);
                        if (d < fwhm) {
                            return true;
                        }
                        if (d < innerRadius && other.totalFlux >= BRIGHT_NEIGHBOUR_FLUX_RATIO * star.totalFlux) {
                            return true;
                        }
                        if (d <= searchRadius) {
                            added += Math.max(0.0, other.totalFlux) * enclosedAt(enclosed, d);
                        }
                    }
                }
            }
            return !(own > 0) || added > MAX_APERTURE_CONTAMINATION * own;
        }

        private static long key(int gx, int gy) {
            return ((long) gx << 32) ^ (gy & 0xffffffffL);
        }
    }
}
