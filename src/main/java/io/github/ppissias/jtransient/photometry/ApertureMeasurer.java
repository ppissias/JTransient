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

import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.config.DetectionConfig;
import io.github.ppissias.jtransient.config.PhotometryGeometry;
import io.github.ppissias.jtransient.core.DataArea;
import io.github.ppissias.jtransient.core.PixelEncoding;

import java.util.Arrays;
import java.util.List;

/**
 * Forced aperture photometry of the selected stars on one frame.
 *
 * <p>The frame FWHM is measured here from second moments of bright stars, because the extraction
 * FWHM uses sqrt(lambda1 + lambda2) and reads about sqrt(2) too large for round stars. Every star is
 * then measured in five apertures at once (0.7, 1.0, main, 2.0 and 2.5 x FWHM), so the concentration
 * index for check B, the main photometry flux and the aperture-consistency gate all come from the
 * same pass. The sky is a sigma-clipped median of an annulus with the pixels of master stars masked out.
 * Every aperture gets its own sky-noise magnitude error from the same formula, so a light curve measured
 * in another aperture than the main one carries that aperture's errors. The formula treats pixels as
 * independent; apertures on blank sky measure how much noisier a real aperture is on this frame
 * ({@link FrameMeasurement#skyNoiseFactor}), and the errors reported with the light curves include that
 * factor.</p>
 */
final class ApertureMeasurer {

    /** Aperture indices in {@link FrameMeasurement#flux}. */
    static final int R_CI_INNER = 0;
    static final int R_SMALL = 1;
    static final int R_MAIN = 2;
    static final int R_LARGE = 3;
    static final int R_CI_OUTER = 4;
    static final int RADIUS_COUNT = 5;
    /**
     * Inner concentration radius in FWHM. A Gaussian's concentration index is most sensitive to
     * broadening near 0.6 FWHM; at 1.0 FWHM the aperture already holds 94% of the flux and the
     * index barely moves.
     */
    static final double CI_INNER_FWHM_FACTOR = PhotometryGeometry.CONCENTRATION_INNER_FACTOR;
    static final double CI_OUTER_FWHM_FACTOR = PhotometryGeometry.LARGEST_COMPARISON_FACTOR;

    /** Stars used to measure the registration offset and FWHM, skipping the brightest (possibly saturated) tenth. */
    private static final int SHAPE_STARS = 50;
    private static final int MIN_SHAPE_STARS = 5;
    /** Moment window radius in units of the extraction FWHM. */
    private static final double MOMENT_WINDOW_FACTOR = 1.5;
    /** Fewest usable sky pixels for a sky estimate. */
    private static final int MIN_SKY_PIXELS = 10;
    /** An annulus with more floor pixels than this share is treated as void padding. */
    private static final double MAX_FLOOR_SHARE_IN_ANNULUS = 0.5;
    private static final int SUPERSAMPLE = 5;
    /** Blank-sky positions form a grid of this many positions along each side of the frame. */
    private static final int BLANK_GRID = 32;
    /** Fewest blank-sky apertures for a frame's sky-noise factors. */
    static final int MIN_BLANK_APERTURES = 50;
    /** A blank-sky position is rejected when a pixel inside its largest aperture is this many sky sigmas above the sky. */
    private static final double BLANK_SOURCE_SIGMA = 5.0;

    /** Estimates bytes allocated by one frame measurement, excluding its borrowed image and mask. */
    static long measurementScratchBytes(int starCount, double[] frameFwhm, DetectionConfig config) {
        double largestFwhm = Arrays.stream(frameFwhm).max().orElse(1.0);
        // The light used for the refined second moments lies inside this window.
        double momentWindow = Math.max(3.0, MOMENT_WINDOW_FACTOR * largestFwhm);
        double outerRadius = PhotometryGeometry.resolve(config, 2.355 * momentWindow).annulusOuterRadius();
        long annulusPixels = (long) Math.min(Integer.MAX_VALUE, Math.PI * outerRadius * outerRadius + 64);
        long starBytes = ((2L * RADIUS_COUNT + 3) * Double.BYTES + Integer.BYTES) * starCount;
        long blankSkyBytes = 2L * RADIUS_COUNT * BLANK_GRID * BLANK_GRID * Double.BYTES;
        return starBytes + blankSkyBytes + 4L * annulusPixels * Double.BYTES;
    }

    /** Measurements of every selected star on one frame. */
    static final class FrameMeasurement {
        double fwhm;
        final double[] radii = new double[RADIUS_COUNT];
        /** Background-subtracted flux per aperture and star. */
        final double[][] flux;
        final double[] sky;
        /**
         * Sky-noise magnitude error per aperture and star, NaN when that aperture's flux is not positive.
         * Check B and the SNR cut use the main aperture's row.
         */
        final double[][] magError;
        final int[] flags;
        double offsetX;
        double offsetY;
        double registrationSpread = Double.NaN;
        double floorClippedFraction = Double.NaN;
        double skyMedian = Double.NaN;
        /**
         * Noise of sky-subtracted apertures on blank sky over the noise the sky-noise formula predicts for them,
         * per aperture, at least 1; NaN when too few blank positions were found. Registration interpolates the
         * frames, so neighbouring pixels share noise, which the formula leaves out.
         */
        final double[] skyNoiseFactor = new double[RADIUS_COUNT];
        /** Blank-sky apertures the factors came from. */
        int blankApertures;

        FrameMeasurement(double fwhm, int starCount) {
            this.fwhm = fwhm;
            this.flux = new double[RADIUS_COUNT][starCount];
            this.sky = new double[starCount];
            this.magError = new double[RADIUS_COUNT][starCount];
            this.flags = new int[starCount];
            for (int r = 0; r < RADIUS_COUNT; r++) {
                CancellationScope.check();
                Arrays.fill(flux[r], Double.NaN);
                Arrays.fill(magError[r], Double.NaN);
            }
            Arrays.fill(sky, Double.NaN);
            Arrays.fill(skyNoiseFactor, Double.NaN);
        }

        /**
         * Error reported with a light curve and used by the post-aperture SNR cut: the sky-noise error of aperture
         * {@code r} times its sky-noise factor on this frame (none when the factor is unknown). Check B and the
         * pre-ensemble main-aperture SNR cut use {@link #magError} itself.
         */
        double reportedMagError(int r, int star) {
            double factor = skyNoiseFactor[r];
            return magError[r][star] * (Double.isFinite(factor) ? factor : 1.0);
        }

        /** Instrumental magnitude in aperture {@code r}, or NaN when the flux is not positive. */
        double mag(int r, int star) {
            double f = flux[r][star];
            return f > 0 ? -2.5 * Math.log10(f) : Double.NaN;
        }

        /** Concentration index: flux in 0.7 x FWHM divided by flux in 2.5 x FWHM. */
        double concentration(int star) {
            double inner = flux[R_CI_INNER][star];
            double outer = flux[R_CI_OUTER][star];
            return (inner > 0 && outer > 0) ? inner / outer : Double.NaN;
        }
    }

    private ApertureMeasurer() {
    }

    /**
     * Measures all stars on one frame.
     *
     * @param pixels frame pixels in signed-short storage
     * @param extractionFwhm frame FWHM from the quality analysis, used to size the moment window and as a fallback
     * @param stars selected stars, brightest first
     * @param otherStarMask pixels belonging to master stars (excluded from sky), may be null
     * @param saturationThreshold peak level (shifted domain) at or above which a measurement is saturated
     * @param config pipeline configuration
     */
    static FrameMeasurement measure(short[][] pixels,
                                    double extractionFwhm,
                                    List<PhotometryStarSelector.Star> stars,
                                    boolean[][] otherStarMask,
                                    double saturationThreshold,
                                    DetectionConfig config) {
        int n = stars.size();
        FrameMeasurement m = new FrameMeasurement(extractionFwhm, n);
        PhotometryGeometry guide = PhotometryGeometry.resolve(config, extractionFwhm);
        measureShapeAndOffset(pixels, stars, extractionFwhm, guide.annulusInnerRadius(), guide.annulusOuterRadius(), otherStarMask, m);

        double fwhm = m.fwhm;
        PhotometryGeometry geometry = PhotometryGeometry.resolve(config, fwhm);
        m.radii[R_CI_INNER] = geometry.concentrationInnerRadius();
        m.radii[R_SMALL] = geometry.smallRadius();
        m.radii[R_MAIN] = geometry.mainRadius();
        m.radii[R_LARGE] = geometry.largeRadius();
        m.radii[R_CI_OUTER] = geometry.concentrationOuterRadius();
        double maxApertureRadius = geometry.largestApertureRadius();
        double innerRadius = geometry.annulusInnerRadius();
        double outerRadius = geometry.annulusOuterRadius();

        double[] floorShares = new double[n];
        Arrays.fill(floorShares, Double.NaN);
        double[] skyBuffer = new double[(int) (Math.PI * outerRadius * outerRadius) + 64];

        for (int i = 0; i < n; i++) {
            CancellationScope.check();
            PhotometryStarSelector.Star star = stars.get(i);
            double cx = star.x + m.offsetX;
            double cy = star.y + m.offsetY;

            Aperture aperture = measureAperture(pixels, cx, cy, m.radii, R_MAIN, innerRadius, outerRadius,
                    maxApertureRadius, otherStarMask, saturationThreshold, skyBuffer);
            floorShares[i] = aperture.floorShare();
            m.flags[i] |= aperture.flags();
            if (aperture.sums() == null) {
                continue;
            }
            m.sky[i] = aperture.sky();
            for (int r = 0; r < RADIUS_COUNT; r++) {
                CancellationScope.check();
                m.flux[r][i] = aperture.sums()[r];
            }
            for (int r = 0; r < RADIUS_COUNT; r++) {
                if (aperture.sums()[r] > 0) {
                    m.magError[r][i] = 1.0857 * aperture.fluxSigma(r) / aperture.sums()[r];
                }
            }
        }

        m.floorClippedFraction = PhotometryMath.median(floorShares);
        m.skyMedian = PhotometryMath.median(m.sky);
        measureBlankSky(pixels, otherStarMask, innerRadius, outerRadius, maxApertureRadius, m);
        return m;
    }

    /**
     * Measures the sky-noise factors of a frame on apertures placed on blank sky. The positions form a fixed
     * {@link #BLANK_GRID} x {@link #BLANK_GRID} grid; a position counts when its annulus gives a sky estimate as
     * a star's would, and its largest aperture lies inside the image, free of master-star pixels, registration
     * fill and anything {@link #BLANK_SOURCE_SIGMA} sky sigmas above the sky. Each aperture's factor is the robust
     * spread of its sky-subtracted sums over the median spread the sky-noise formula predicts for them, at least 1.
     */
    private static void measureBlankSky(short[][] pixels, boolean[][] otherStarMask, double innerRadius,
                                        double outerRadius, double maxApertureRadius, FrameMeasurement m) {
        int height = pixels.length;
        int width = pixels[0].length;
        double[][] sums = new double[RADIUS_COUNT][BLANK_GRID * BLANK_GRID];
        double[][] predicted = new double[RADIUS_COUNT][BLANK_GRID * BLANK_GRID];
        double[] skyBuffer = new double[(int) (Math.PI * outerRadius * outerRadius) + 64];
        double[] sum = new double[RADIUS_COUNT];
        double[] area = new double[RADIUS_COUNT];
        int ro = (int) Math.ceil(outerRadius);
        int ra = (int) Math.ceil(maxApertureRadius + 1);
        double inner2 = innerRadius * innerRadius;
        double outer2 = outerRadius * outerRadius;
        int accepted = 0;
        for (int gy = 0; gy < BLANK_GRID; gy++) {
            for (int gx = 0; gx < BLANK_GRID; gx++) {
                CancellationScope.check();
                double cx = (gx + 0.5) * width / BLANK_GRID;
                double cy = (gy + 0.5) * height / BLANK_GRID;
                if (!insideImage(pixels, cx, cy, outerRadius)) {
                    continue;
                }
                int x0 = (int) Math.round(cx);
                int y0 = (int) Math.round(cy);
                int skyCount = 0;
                int floorCount = 0;
                int annulusCount = 0;
                for (int y = y0 - ro; y <= y0 + ro; y++) {
                    for (int x = x0 - ro; x <= x0 + ro; x++) {
                        double d2 = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                        if (d2 < inner2 || d2 > outer2) {
                            continue;
                        }
                        int v = PixelEncoding.toShiftedPositiveInt(pixels[y][x]);
                        annulusCount++;
                        if (v == 0) {
                            floorCount++;
                        }
                        if ((otherStarMask == null || !otherStarMask[y][x]) && skyCount < skyBuffer.length) {
                            skyBuffer[skyCount++] = v;
                        }
                    }
                }
                if (annulusCount == 0 || (double) floorCount / annulusCount > MAX_FLOOR_SHARE_IN_ANNULUS) {
                    continue;
                }
                double[] skyStats = clippedMedianAndSigma(skyBuffer, skyCount);
                if (skyStats == null || !(skyStats[1] > 0)) {
                    continue;
                }
                double sky = skyStats[0];
                double skySigma = skyStats[1];
                Arrays.fill(sum, 0);
                Arrays.fill(area, 0);
                boolean blank = true;
                for (int y = y0 - ra; y <= y0 + ra && blank; y++) {
                    for (int x = x0 - ra; x <= x0 + ra; x++) {
                        double d = Math.sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy));
                        if (d > maxApertureRadius + 1) {
                            continue;
                        }
                        int v = PixelEncoding.toShiftedPositiveInt(pixels[y][x]);
                        if (d <= maxApertureRadius && ((otherStarMask != null && otherStarMask[y][x])
                                || v <= DataArea.FILL_LEVEL || v > sky + BLANK_SOURCE_SIGMA * skySigma)) {
                            blank = false;
                            break;
                        }
                        for (int r = 0; r < RADIUS_COUNT; r++) {
                            double w = pixelWeight(x - cx, y - cy, d, m.radii[r]);
                            if (w > 0) {
                                sum[r] += w * (v - sky);
                                area[r] += w;
                            }
                        }
                    }
                }
                if (!blank) {
                    continue;
                }
                for (int r = 0; r < RADIUS_COUNT; r++) {
                    sums[r][accepted] = sum[r];
                    predicted[r][accepted] = skySigma * Math.sqrt(area[r] * (1.0 + area[r] / skyStats[2]));
                }
                accepted++;
            }
        }
        m.blankApertures = accepted;
        if (accepted < MIN_BLANK_APERTURES) {
            return;
        }
        for (int r = 0; r < RADIUS_COUNT; r++) {
            double spread = PhotometryMath.robustSigma(sums[r], accepted);
            double expected = PhotometryMath.median(predicted[r], accepted);
            m.skyNoiseFactor[r] = spread > 0 && expected > 0 ? Math.max(1.0, spread / expected) : Double.NaN;
        }
    }

    /**
     * Measures centroids and second moments of bright (but not the brightest) stars. Stores the median
     * offset from the master positions, the robust spread around it, and the median FWHM
     * {@code 2.355 * sqrt((Mxx + Myy) / 2)}. Keeps the extraction FWHM when too few stars are usable.
     */
    private static void measureShapeAndOffset(short[][] pixels,
                                              List<PhotometryStarSelector.Star> stars,
                                              double extractionFwhm,
                                              double innerRadius,
                                              double outerRadius,
                                              boolean[][] otherStarMask,
                                              FrameMeasurement m) {
        int first = stars.size() / 10;
        int last = Math.min(stars.size(), first + SHAPE_STARS);
        int count = Math.max(0, last - first);
        double[] dxs = new double[count];
        double[] dys = new double[count];
        double[] fwhms = new double[count];
        int found = 0;
        double window = Math.max(3.0, MOMENT_WINDOW_FACTOR * extractionFwhm);
        double[] skyBuffer = new double[(int) (Math.PI * outerRadius * outerRadius) + 64];
        for (int k = first; k < last; k++) {
            CancellationScope.check();
            PhotometryStarSelector.Star star = stars.get(k);
            if (!insideImage(pixels, star.x, star.y, outerRadius)) {
                continue;
            }
            int x0 = (int) Math.round(star.x);
            int y0 = (int) Math.round(star.y);
            int ro = (int) Math.ceil(outerRadius);
            int skyCount = 0;
            for (int y = y0 - ro; y <= y0 + ro; y++) {
                CancellationScope.check();
                for (int x = x0 - ro; x <= x0 + ro; x++) {
                    double d = Math.hypot(x - star.x, y - star.y);
                    if (d >= innerRadius && d <= outerRadius
                            && (otherStarMask == null || !otherStarMask[y][x])
                            && skyCount < skyBuffer.length) {
                        skyBuffer[skyCount++] = PixelEncoding.toShiftedPositiveInt(pixels[y][x]);
                    }
                }
            }
            double[] skyStats = clippedMedianAndSigma(skyBuffer, skyCount);
            if (skyStats == null) {
                continue;
            }
            int rw = (int) Math.ceil(window);
            double sw = 0;
            double sx = 0;
            double sy = 0;
            double sxx = 0;
            double syy = 0;
            for (int y = y0 - rw; y <= y0 + rw; y++) {
                CancellationScope.check();
                for (int x = x0 - rw; x <= x0 + rw; x++) {
                    if (Math.hypot(x - star.x, y - star.y) > window) {
                        continue;
                    }
                    double s = PixelEncoding.toShiftedPositiveInt(pixels[y][x]) - skyStats[0];
                    sw += s;
                    sx += s * x;
                    sy += s * y;
                    sxx += s * x * x;
                    syy += s * y * y;
                }
            }
            if (sw <= 0) {
                continue;
            }
            double cx = sx / sw;
            double cy = sy / sw;
            double variance = 0.5 * ((sxx / sw - cx * cx) + (syy / sw - cy * cy));
            dxs[found] = cx - star.x;
            dys[found] = cy - star.y;
            fwhms[found] = variance > 0 ? 2.355 * Math.sqrt(variance) : Double.NaN;
            found++;
        }
        if (found < MIN_SHAPE_STARS) {
            m.offsetX = 0;
            m.offsetY = 0;
            return;
        }
        double mdx = PhotometryMath.median(dxs, found);
        double mdy = PhotometryMath.median(dys, found);
        double[] distances = new double[found];
        for (int i = 0; i < found; i++) {
            CancellationScope.check();
            distances[i] = Math.hypot(dxs[i] - mdx, dys[i] - mdy);
        }
        m.offsetX = mdx;
        m.offsetY = mdy;
        m.registrationSpread = PhotometryMath.MAD_TO_SIGMA * PhotometryMath.median(distances, found);
        double measured = PhotometryMath.median(fwhms, found);
        if (Double.isFinite(measured) && measured > 0.5) {
            m.fwhm = measured;
        }
    }

    /**
     * One position's forced aperture measurement: the sky level and noise from a sigma-clipped annulus (pixels of
     * {@code otherStarMask} left out), and sky-subtracted sums with sub-pixel weights in every radius. {@code sums} is
     * null when the position is too near the edge or its annulus is mostly void, which {@code flags} then says.
     *
     * @param flags          {@link PhotometryFlags#EDGE_OR_VOID}, {@link PhotometryFlags#SATURATED} (peak in the main
     *                       radius at or above {@code saturationThreshold}) and {@link PhotometryFlags#BAD_FLUX} (main
     *                       sum not positive)
     * @param floorShare     share of annulus pixels at the zero floor, NaN when the annulus was not read
     * @param areas          the weighted pixel count of each radius
     * @param skySample      the clipped sky sample's size, which sets the sky level's own error
     */
    record Aperture(double[] sums, double[] areas, double sky, double skySigma, double skySample, double floorShare, int flags) {
        /** The flux error of radius {@code r} from the sky noise, including the sky level's own error. */
        double fluxSigma(int r) {
            return skySigma * Math.sqrt(areas[r] * (1.0 + areas[r] / skySample));
        }
    }

    /**
     * Measures one position in every radius of {@code radii}; {@code mainRadius} is the index whose aperture is checked
     * for saturation, void pixels and a positive sum. {@code skyBuffer} is scratch space of at least the annulus area.
     * Shared by the comparison-star photometry and {@link MovingObjectPhotometry}.
     */
    static Aperture measureAperture(short[][] pixels, double cx, double cy, double[] radii, int mainRadius,
                                    double innerRadius, double outerRadius, double maxApertureRadius,
                                    boolean[][] otherStarMask, double saturationThreshold, double[] skyBuffer) {
        if (!insideImage(pixels, cx, cy, outerRadius)) {
            return new Aperture(null, null, Double.NaN, Double.NaN, Double.NaN, Double.NaN, PhotometryFlags.EDGE_OR_VOID);
        }
        // --- Sky annulus ---
        int skyCount = 0;
        int floorCount = 0;
        int annulusCount = 0;
        int ro = (int) Math.ceil(outerRadius);
        int x0 = (int) Math.round(cx);
        int y0 = (int) Math.round(cy);
        for (int y = y0 - ro; y <= y0 + ro; y++) {
            CancellationScope.check();
            for (int x = x0 - ro; x <= x0 + ro; x++) {
                double d = Math.hypot(x - cx, y - cy);
                if (d < innerRadius || d > outerRadius) {
                    continue;
                }
                int v = PixelEncoding.toShiftedPositiveInt(pixels[y][x]);
                annulusCount++;
                if (v == 0) {
                    floorCount++;
                }
                if (otherStarMask != null && otherStarMask[y][x]) {
                    continue;
                }
                if (skyCount < skyBuffer.length) {
                    skyBuffer[skyCount++] = v;
                }
            }
        }
        double floorShare = annulusCount > 0 ? (double) floorCount / annulusCount : Double.NaN;
        double[] skyStats = clippedMedianAndSigma(skyBuffer, skyCount);
        if (skyStats == null || floorShare > MAX_FLOOR_SHARE_IN_ANNULUS) {
            return new Aperture(null, null, Double.NaN, Double.NaN, Double.NaN, floorShare, PhotometryFlags.EDGE_OR_VOID);
        }
        double sky = skyStats[0];
        double skySigma = skyStats[1];
        // The sky level and noise come from the clipped sample; its size, not the annulus's, sets their error.
        double skySample = skyStats[2];

        // --- Apertures with sub-pixel weights ---
        double[] sums = new double[radii.length];
        double[] areas = new double[radii.length];
        int peak = 0;
        boolean voidPixel = false;
        int ra = (int) Math.ceil(maxApertureRadius + 1);
        for (int y = y0 - ra; y <= y0 + ra; y++) {
            CancellationScope.check();
            for (int x = x0 - ra; x <= x0 + ra; x++) {
                double d = Math.hypot(x - cx, y - cy);
                if (d > maxApertureRadius + 1) {
                    continue;
                }
                int v = PixelEncoding.toShiftedPositiveInt(pixels[y][x]);
                double signal = v - sky;
                for (int r = 0; r < radii.length; r++) {
                    double w = pixelWeight(x - cx, y - cy, d, radii[r]);
                    if (w > 0) {
                        sums[r] += w * signal;
                        areas[r] += w;
                    }
                }
                if (d <= radii[mainRadius]) {
                    peak = Math.max(peak, v);
                    // Registration fill or a dead pixel. A darkness test relative to the sky would also catch
                    // ordinary noise when the sky is only a few sigma above zero.
                    if (v <= DataArea.FILL_LEVEL) {
                        voidPixel = true;
                    }
                }
            }
        }
        int flags = 0;
        if (voidPixel) {
            flags |= PhotometryFlags.EDGE_OR_VOID;
        }
        if (peak >= saturationThreshold) {
            flags |= PhotometryFlags.SATURATED;
        }
        if (!(sums[mainRadius] > 0)) {
            flags |= PhotometryFlags.BAD_FLUX;
        }
        return new Aperture(sums, areas, sky, skySigma, skySample, floorShare, flags);
    }

    /**
     * Fraction of the pixel centred at (dx, dy) from the aperture centre that lies inside radius r.
     */
    static double pixelWeight(double dx, double dy, double distance, double r) {
        if (distance <= r - 0.75) {
            return 1.0;
        }
        if (distance >= r + 0.75) {
            return 0.0;
        }
        int inside = 0;
        double r2 = r * r;
        for (int sy = 0; sy < SUPERSAMPLE; sy++) {
            CancellationScope.check();
            double py = dy - 0.5 + (sy + 0.5) / SUPERSAMPLE;
            for (int sx = 0; sx < SUPERSAMPLE; sx++) {
                CancellationScope.check();
                double px = dx - 0.5 + (sx + 0.5) / SUPERSAMPLE;
                if (px * px + py * py <= r2) {
                    inside++;
                }
            }
        }
        return inside / (double) (SUPERSAMPLE * SUPERSAMPLE);
    }

    /**
     * Three-pass 3-sigma clipped median and robust sigma of the first {@code count} values, with the number of
     * values they were computed from: the sample after the earlier passes' clipping, not after the last pass's.
     *
     * @return {@code [median, sigma, sample count]}, or null when too few values remain
     */
    static double[] clippedMedianAndSigma(double[] values, int count) {
        if (count < MIN_SKY_PIXELS) {
            return null;
        }
        double[] work = Arrays.copyOf(values, count);
        double[] scratch = new double[count];
        int n = count;
        int used = count;
        double median = Double.NaN;
        double sigma = Double.NaN;
        for (int iter = 0; iter < 3; iter++) {
            CancellationScope.check();
            // Linear-time selection; this runs once per star and frame, so sorting would dominate.
            used = n;
            System.arraycopy(work, 0, scratch, 0, n);
            median = PhotometryMath.medianInPlace(scratch, n);
            for (int i = 0; i < n; i++) {
                CancellationScope.check();
                scratch[i] = Math.abs(work[i] - median);
            }
            sigma = PhotometryMath.MAD_TO_SIGMA * PhotometryMath.medianInPlace(scratch, n);
            if (!(sigma > 0)) {
                break;
            }
            int kept = 0;
            for (int i = 0; i < n; i++) {
                CancellationScope.check();
                if (Math.abs(work[i] - median) <= 3.0 * sigma) {
                    work[kept++] = work[i];
                }
            }
            if (kept == n || kept < MIN_SKY_PIXELS) {
                break;
            }
            n = kept;
        }
        if (!Double.isFinite(median)) {
            return null;
        }
        return new double[]{median, Double.isFinite(sigma) ? sigma : 0.0, used};
    }

    private static boolean insideImage(short[][] pixels, double cx, double cy, double radius) {
        return cx - radius - 1 >= 0 && cy - radius - 1 >= 0
                && cx + radius + 1 < pixels[0].length && cy + radius + 1 < pixels.length;
    }
}
