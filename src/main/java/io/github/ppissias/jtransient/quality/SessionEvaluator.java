/*
 * SpacePixels
 *
 * Copyright (c)2020-2026, Petros Pissias.
 * See the LICENSE file included in this distribution.
 *
 * author: Petros Pissias <petrospis at gmail.com>
 *
 */
package io.github.ppissias.jtransient.quality;

import io.github.ppissias.jtransient.execution.DiagnosticContext;

import io.github.ppissias.jtransient.config.DetectionConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Rejects the frames of a session that would harm detection: frames that reach much less deep than the session's
 * typical frame (too few stars), and frames whose stars are blurred or elongated far beyond the session's robust spread.
 * The sky level alone is not a reason: each frame is measured against its own sky, and the depth a brighter sky costs
 * shows in the star count.
 */
public class SessionEvaluator {

    /**
     * Session-wide rejection thresholds derived from the robust baseline statistics.
     */
    /** The rejection reason of a frame with too few stars. */
    public static final String STAR_COUNT_REASON = "Star count too low (clouds, haze or twilight)";

    public static class SessionThresholds {
        public boolean available;
        /** The session's median star count, which {@link #minAllowedStarCount} is a share of. */
        public double medianStarCount = Double.NaN;
        public double minAllowedStarCount = Double.NaN;
        public double maxAllowedFwhm = Double.NaN;
        public double maxAllowedEccentricity = Double.NaN;
        public double maxAllowedBrightStarEccentricity = Double.NaN;
    }

    // =================================================================
    // CORE EVALUATION LOGIC
    // =================================================================

    /**
     * Flags frames with fewer stars than {@link DetectionConfig#minStarCountFraction} of the session's median star count,
     * and frames whose focus or elongation deviate too far from the session baseline.
     *
     * @param sessionMetrics per-frame metrics in chronological order
     * @param config configuration containing the rejection thresholds
     * @return session-wide threshold values applied during rejection
     */
    public static SessionThresholds rejectOutlierFrames(List<FrameQualityAnalyzer.FrameMetrics> sessionMetrics, DetectionConfig config) {
        SessionThresholds thresholds = new SessionThresholds();

        // Parameterized minimum frames check
        if (sessionMetrics.size() < config.minFramesForAnalysis) return thresholds;

        // 1. Extract the raw numbers into lists
        int count = sessionMetrics.size();
        List<Double> fwhmValues = new ArrayList<>(count);
        List<Double> starCounts = new ArrayList<>(count);
        List<Double> eccValues = new ArrayList<>(count);
        List<Double> brightEccValues = new ArrayList<>(count);

        for (FrameQualityAnalyzer.FrameMetrics m : sessionMetrics) {
            fwhmValues.add(m.medianFWHM);
            starCounts.add((double) m.starCount);
            eccValues.add(m.medianEccentricity);
            if (Double.isFinite(m.brightStarMedianEccentricity)) {
                brightEccValues.add(m.brightStarMedianEccentricity);
            }
        }

        // 2. Calculate the Session Medians and Sigma (MAD)
        // We pass the config down to the helper to access the zero fallback value
        double[] fwhmStats = calculateMedianAndSigma(fwhmValues, config);
        double[] starStats = calculateMedianAndSigma(starCounts, config);
        double[] eccStats = calculateMedianAndSigma(eccValues, config);
        double[] brightEccStats = brightEccValues.size() >= config.minFramesForAnalysis
                ? calculateMedianAndSigma(brightEccValues, config)
                : null;

        if (DiagnosticContext.enabled()) {
            DiagnosticContext.println(String.format(
                    "Session Baseline - FWHM: %.2f, Stars: %.0f, Eccentricity: %.2f, Bright-Star Eccentricity: %s",
                    fwhmStats[0],
                    starStats[0],
                    eccStats[0],
                    formatMetric(brightEccStats != null ? brightEccStats[0] : Double.NaN)
            ));
        }

        thresholds.available = true;
        // A share of the median, not of the spread: a steady session's small spread would reject frames that lost a
        // tenth of a magnitude, and a session with changing seeing would keep frames that lost most of their depth.
        thresholds.medianStarCount = starStats[0];
        thresholds.minAllowedStarCount = starStats[0] * config.minStarCountFraction;
        thresholds.maxAllowedFwhm = fwhmStats[0] + (config.fwhmSigmaDeviation * fwhmStats[1]);
        thresholds.maxAllowedEccentricity = eccStats[0] + (config.eccentricitySigmaDeviation * eccStats[1]);
        thresholds.maxAllowedBrightStarEccentricity = config.enableBrightStarEccentricityFilter && brightEccStats != null
                ? brightEccStats[0] + (config.brightStarEccentricitySigmaDeviation * brightEccStats[1])
                : Double.NaN;

        // Don't let the eccentricity envelope shrink tighter than the configured minimum.
        if (thresholds.maxAllowedEccentricity - eccStats[0] < config.minEccentricityEnvelope) {
            thresholds.maxAllowedEccentricity = eccStats[0] + config.minEccentricityEnvelope;
        }

        if (Double.isFinite(thresholds.maxAllowedBrightStarEccentricity)
                && thresholds.maxAllowedBrightStarEccentricity - brightEccStats[0] < config.minBrightStarEccentricityEnvelope) {
            thresholds.maxAllowedBrightStarEccentricity = brightEccStats[0] + config.minBrightStarEccentricityEnvelope;
        }

        // Don't let FWHM envelope shrink tighter than the configured minimum.
        if (thresholds.maxAllowedFwhm - fwhmStats[0] < config.minFwhmEnvelope) {
            thresholds.maxAllowedFwhm = fwhmStats[0] + config.minFwhmEnvelope;
        }

        // 3. Evaluate each frame against the global session baseline
        for (int i = 0; i < sessionMetrics.size(); i++) {
            FrameQualityAnalyzer.FrameMetrics m = sessionMetrics.get(i);

            // Stars: too few means the frame reaches much less deep (clouds, haze, twilight, bad seeing).
            if (m.starCount < thresholds.minAllowedStarCount) {
                if (DiagnosticContext.enabled()) {
                    DiagnosticContext.printf("DEBUG REJECT [Frame %d]: Stars %.0f < Min Threshold %.2f (Median: %.2f)%n",
                            i, (double)m.starCount, thresholds.minAllowedStarCount, starStats[0]);
                }
                reject(m, STAR_COUNT_REASON);
                continue;
            }

            // FWHM: We only care if it gets too high (blurry/bad focus/wind).
            if (m.medianFWHM > thresholds.maxAllowedFwhm) {
                if (DiagnosticContext.enabled()) {
                    DiagnosticContext.printf("DEBUG REJECT [Frame %d]: FWHM %.3f > Max Threshold %.3f (Median: %.3f, Sigma: %.4f)%n",
                            i, m.medianFWHM, thresholds.maxAllowedFwhm, fwhmStats[0], fwhmStats[1]);
                }
                reject(m, "FWHM spiked (Blurry image)");
                continue;
            }

            // Eccentricity: We only care if it gets too high (tracking error, mount bump, wind).
            if (m.medianEccentricity > thresholds.maxAllowedEccentricity) {
                if (DiagnosticContext.enabled()) {
                    DiagnosticContext.printf("DEBUG REJECT [Frame %d]: Eccentricity %.3f > Max Threshold %.3f (Median: %.3f, Sigma: %.4f)%n",
                            i, m.medianEccentricity, thresholds.maxAllowedEccentricity, eccStats[0], eccStats[1]);
                }
                reject(m, "Eccentricity spiked (Tracking error/Wind)");
                continue;
            }

            if (config.enableBrightStarEccentricityFilter
                    && Double.isFinite(thresholds.maxAllowedBrightStarEccentricity)
                    && Double.isFinite(m.brightStarMedianEccentricity)
                    && m.brightStarMedianEccentricity > thresholds.maxAllowedBrightStarEccentricity) {
                if (DiagnosticContext.enabled()) {
                    DiagnosticContext.printf(
                            "DEBUG REJECT [Frame %d]: Bright-Star Eccentricity %.3f > Max Threshold %.3f (Median: %.3f, Sigma: %.4f)%n",
                            i,
                            m.brightStarMedianEccentricity,
                            thresholds.maxAllowedBrightStarEccentricity,
                            brightEccStats[0],
                            brightEccStats[1]
                    );
                }
                reject(m, "Bright-star eccentricity spiked (Tracking error/Wind)");
                continue;
            }

        }

        return thresholds;
    }

    /**
     * Marks a frame metric record as rejected with the supplied reason.
     */
    private static void reject(FrameQualityAnalyzer.FrameMetrics m, String reason) {
        m.isRejected = true;
        m.rejectionReason = reason;
    }

    /**
     * Formats optional metrics for debug output.
     */
    private static String formatMetric(double value) {
        return Double.isFinite(value) ? String.format("%.2f", value) : "n/a";
    }

    /**
     * Calculates a robust median and sigma estimate using MAD scaling.
     *
     * @return a two-element array containing {@code [median, sigma]}
     */
    private static double[] calculateMedianAndSigma(List<Double> values, DetectionConfig config) {
        Collections.sort(values);
        double median = values.get(values.size() / 2);

        List<Double> deviations = new ArrayList<>();
        for (Double val : values) {
            deviations.add(Math.abs(val - median));
        }
        Collections.sort(deviations);
        double mad = deviations.get(deviations.size() / 2);

        // 1.4826 is the constant to convert Median Absolute Deviation (MAD) to standard deviation (Sigma)
        double sigma = 1.4826 * mad;

        // Prevent sigma from being 0 if all frames are identical using the config fallback
        if (sigma == 0.0) sigma = config.zeroSigmaFallback;

        return new double[]{median, sigma};
    }
}
