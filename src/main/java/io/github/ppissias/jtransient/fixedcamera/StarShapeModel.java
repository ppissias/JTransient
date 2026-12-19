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

/**
 * Usual star shape learned in a three-by-three grid of image regions during screening.
 * Widths are FWHM from patch second moments in pixels; elongation is the major/minor width ratio.
 */
public final class StarShapeModel {
    /** Number of regions along each image axis. */
    public static final int GRID = 3;
    /** Per-region median major FWHM in pixels, indexed {@code [gy][gx]}; NaN when unmeasured. */
    private final double[][] medianMajorFwhm = new double[GRID][GRID];
    /** Per-region median minor FWHM in pixels. */
    private final double[][] medianMinorFwhm = new double[GRID][GRID];
    /** Per-region median elongation. */
    private final double[][] medianElongation = new double[GRID][GRID];
    /** Per-region sample count. */
    private final int[][] samples = new int[GRID][GRID];
    /** Global fallback median major FWHM in pixels. */
    private final double globalMajorFwhm;
    /** Global fallback median minor FWHM in pixels. */
    private final double globalMinorFwhm;
    /** Global fallback median elongation. */
    private final double globalElongation;
    /** Global sample count. */
    private final int globalSamples;

    /**
     * Creates a shape model from accumulated samples. Each list is indexed by region
     * {@code gy * GRID + gx}; empty regions fall back to the global median.
     *
     * @param majorSamples per-region major FWHM samples
     * @param minorSamples per-region minor FWHM samples
     * @param elongationSamples per-region elongation samples
     * @param globalMajor global major FWHM samples
     * @param globalMinor global minor FWHM samples
     * @param globalElong global elongation samples
     */
    StarShapeModel(java.util.List<Double>[] majorSamples, java.util.List<Double>[] minorSamples,
                   java.util.List<Double>[] elongationSamples, java.util.List<Double> globalMajor,
                   java.util.List<Double> globalMinor, java.util.List<Double> globalElong) {
        for (int r = 0; r < GRID * GRID; r++) {
            int gy = r / GRID;
            int gx = r % GRID;
            int n = majorSamples[r].size();
            samples[gy][gx] = n;
            if (n > 0) {
                medianMajorFwhm[gy][gx] = median(majorSamples[r]);
                medianMinorFwhm[gy][gx] = median(minorSamples[r]);
                medianElongation[gy][gx] = median(elongationSamples[r]);
            } else {
                medianMajorFwhm[gy][gx] = Double.NaN;
                medianMinorFwhm[gy][gx] = Double.NaN;
                medianElongation[gy][gx] = Double.NaN;
            }
        }
        globalSamples = globalMajor.size();
        globalMajorFwhm = globalSamples > 0 ? median(globalMajor) : 2.5;
        globalMinorFwhm = globalMajor.size() > 0 ? median(globalMinor) : 1.8;
        globalElongation = globalMajor.size() > 0 ? median(globalElong) : 1.4;
    }

    /** Computes the median of a non-empty list. */
    private static double median(java.util.List<Double> values) {
        double[] a = new double[values.size()];
        for (int i = 0; i < a.length; i++) a[i] = values.get(i);
        java.util.Arrays.sort(a);
        int n = a.length;
        return (n & 1) == 1 ? a[n / 2] : 0.5 * (a[n / 2 - 1] + a[n / 2]);
    }

    /**
     * Returns the region column for an x coordinate.
     *
     * @param x pixel x
     * @param width image width
     * @return region column 0..GRID-1
     */
    public int column(double x, int width) {
        int gx = (int) Math.floor(x * GRID / Math.max(1, width));
        return Math.max(0, Math.min(GRID - 1, gx));
    }

    /**
     * Returns the region row for a y coordinate.
     *
     * @param y pixel y
     * @param height image height
     * @return region row 0..GRID-1
     */
    public int row(double y, int height) {
        int gy = (int) Math.floor(y * GRID / Math.max(1, height));
        return Math.max(0, Math.min(GRID - 1, gy));
    }

    /**
     * Returns the typical star major FWHM in the region containing a point.
     *
     * @param x pixel x
     * @param y pixel y
     * @param width image width
     * @param height image height
     * @return median major FWHM in pixels
     */
    public double typicalMajorFwhm(double x, double y, int width, int height) {
        int gx = column(x, width);
        int gy = row(y, height);
        double v = medianMajorFwhm[gy][gx];
        return Double.isNaN(v) ? globalMajorFwhm : v;
    }

    /**
     * Returns the typical star minor FWHM in the region containing a point.
     *
     * @param x pixel x
     * @param y pixel y
     * @param width image width
     * @param height image height
     * @return median minor FWHM in pixels
     */
    public double typicalMinorFwhm(double x, double y, int width, int height) {
        int gx = column(x, width);
        int gy = row(y, height);
        double v = medianMinorFwhm[gy][gx];
        return Double.isNaN(v) ? globalMinorFwhm : v;
    }

    /**
     * Returns the typical star elongation in the region containing a point.
     *
     * @param x pixel x
     * @param y pixel y
     * @param width image width
     * @param height image height
     * @return median elongation
     */
    public double typicalElongation(double x, double y, int width, int height) {
        int gx = column(x, width);
        int gy = row(y, height);
        double v = medianElongation[gy][gx];
        return Double.isNaN(v) ? globalElongation : v;
    }

    /**
     * Returns the number of samples in the region containing a point.
     *
     * @param x pixel x
     * @param y pixel y
     * @param width image width
     * @param height image height
     * @return sample count in that region
     */
    public int regionSampleCount(double x, double y, int width, int height) {
        return samples[row(y, height)][column(x, width)];
    }

    /**
     * Returns the total number of star shape samples.
     *
     * @return sample count
     */
    public int totalSamples() {
        return globalSamples;
    }
}
