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

import io.github.ppissias.jtransient.execution.CancellationScope;

/**
 * The static field subtracted from frames through changing cloud, shared by the faint-mover search and the path
 * search. Each frame's residual starts as frame - a_k * median, with a_k the frame's transparency
 * ({@link FrameTransparency}). The frames' own estimate of the static field then replaces the median: per pixel, its
 * difference D from the median is the mean of (residual - centre_k) / a_k weighted by a_k^2 / sigma_k^2, first over
 * the frames within {@value #FIRST_CLIP} sigma_k of the median (D = 0), which no single bright frame moves, then over
 * those within {@value #CLIP} sigma_k of that estimate; each residual loses a_k * D.
 *
 * <p>The median scaled alone is not enough: its own noise, subtracted in proportion to a_k, becomes a pattern that
 * changes with the cloud. Clipping about the median first keeps a bright mover, which is far from it in a few frames,
 * out of D, so it leaves no ghost in the other frames.</p>
 */
final class StaticField {
    /** Clipping in the frames' noises: first about the median, then about the estimate. */
    static final double FIRST_CLIP = 5.0;
    static final double CLIP = 3.0;

    private StaticField() { }

    /** Each frame's weight a_k^2 / sigma_k^2, or 0 for a frame without a noise (no valid pixels). */
    static float[] weights(float[] a, float[] sigma) {
        float[] weight = new float[a.length];
        for (int k = 0; k < a.length; k++) weight[k] = sigma[k] > 0 ? a[k] * a[k] / (sigma[k] * sigma[k]) : 0f;
        return weight;
    }

    /**
     * Corrects the residuals at pixels {@code from} (inclusive) to {@code to} (exclusive) of each frame's array.
     * {@code bad} (or null) marks pixels left alone; NaN residuals are left out of the estimate and stay NaN.
     */
    static void refine(float[][] residuals, boolean[] bad, float[] centre, float[] sigma, float[] weight, float[] a,
                       int from, int to) {
        int n = residuals.length;
        for (int i = from; i < to; i++) {
            if (((i - from) & 0xfff) == 0) CancellationScope.check();
            if (bad != null && bad[i]) continue;
            double d0 = clippedMean(residuals, centre, sigma, weight, a, i, 0.0, FIRST_CLIP);
            if (Double.isNaN(d0)) continue;
            double d1 = clippedMean(residuals, centre, sigma, weight, a, i, d0, CLIP);
            float d = (float) (Double.isNaN(d1) ? d0 : d1);
            for (int k = 0; k < n; k++) residuals[k][i] -= a[k] * d;
        }
    }

    /** The weighted mean of (residual - centre) / a over frames within {@code clip} sigma of a * about; NaN when none is. */
    private static double clippedMean(float[][] residuals, float[] centre, float[] sigma, float[] weight, float[] a, int i,
                                      double about, double clip) {
        double sum = 0, sw = 0;
        for (int k = 0; k < residuals.length; k++) {
            float v = residuals[k][i];
            if (weight[k] == 0 || Float.isNaN(v)) continue;
            double dev = v - centre[k] - a[k] * about;
            if (Math.abs(dev) > clip * sigma[k]) continue;
            sum += weight[k] * (v - centre[k]) / a[k];
            sw += weight[k];
        }
        return sw > 0 ? sum / sw : Double.NaN;
    }
}
