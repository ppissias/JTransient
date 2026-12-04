package io.github.ppissias.jtransient.quality;

import io.github.ppissias.jtransient.config.DetectionConfig;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for session-level frame rejection.
 */
public class SessionEvaluatorTest {

    /**
     * Verifies that the dedicated bright-star eccentricity gate can reject a frame whose
     * general eccentricity still looks normal because only the brighter stars are trailed.
     */
    @Test
    public void rejectOutlierFramesRejectsBrightStarEccentricitySpike() {
        DetectionConfig config = new DetectionConfig();
        config.minFramesForAnalysis = 3;
        config.eccentricitySigmaDeviation = 3.0;
        config.brightStarEccentricitySigmaDeviation = 3.0;
        config.minEccentricityEnvelope = 0.10;
        config.minBrightStarEccentricityEnvelope = 0.10;
        config.enableBrightStarEccentricityFilter = true;

        List<FrameQualityAnalyzer.FrameMetrics> sessionMetrics = new ArrayList<>();
        sessionMetrics.add(createMetrics("frame-0", 3.0, 1.12, 1.18));
        sessionMetrics.add(createMetrics("frame-1", 3.0, 1.11, 1.20));
        sessionMetrics.add(createMetrics("frame-2", 3.0, 1.13, 1.19));
        sessionMetrics.add(createMetrics("frame-3", 3.0, 1.12, 2.10));
        sessionMetrics.add(createMetrics("frame-4", 3.0, 1.10, 1.17));

        SessionEvaluator.SessionThresholds thresholds = SessionEvaluator.rejectOutlierFrames(sessionMetrics, config);

        assertFalse(sessionMetrics.get(0).isRejected);
        assertFalse(sessionMetrics.get(1).isRejected);
        assertFalse(sessionMetrics.get(2).isRejected);
        assertTrue(sessionMetrics.get(3).isRejected);
        assertEquals("Bright-star eccentricity spiked (Tracking error/Wind)", sessionMetrics.get(3).rejectionReason);
        assertFalse(sessionMetrics.get(4).isRejected);

        assertTrue(thresholds.available);
        assertEquals(100.0, thresholds.medianStarCount, 1.0e-6);
        assertEquals(60.0, thresholds.minAllowedStarCount, 1.0e-6);
        assertEquals(3.5, thresholds.maxAllowedFwhm, 1.0e-6);
        assertEquals(1.22, thresholds.maxAllowedEccentricity, 1.0e-6);
        assertEquals(1.29, thresholds.maxAllowedBrightStarEccentricity, 1.0e-6);
    }

    /**
     * The sky level alone rejects nothing: a frame whose sky is far brighter than the rest (twilight, moonlight) is
     * kept while its star count shows it reaches as deep, and rejected for its stars when it does not.
     */
    @Test
    public void rejectOutlierFramesIgnoresTheSkyLevelAlone() {
        DetectionConfig config = new DetectionConfig();
        config.minFramesForAnalysis = 3;
        List<FrameQualityAnalyzer.FrameMetrics> sessionMetrics = new ArrayList<>();
        for (int i = 0; i < 6; i++) sessionMetrics.add(createMetrics("frame-" + i, 3.0, 1.12, 1.18));
        sessionMetrics.get(2).backgroundMedian = 5000.0;
        sessionMetrics.get(4).backgroundMedian = 9000.0;
        sessionMetrics.get(4).starCount = 40;

        SessionEvaluator.rejectOutlierFrames(sessionMetrics, config);

        assertFalse("bright but as deep", sessionMetrics.get(2).isRejected);
        assertTrue(sessionMetrics.get(4).isRejected);
        assertEquals(SessionEvaluator.STAR_COUNT_REASON, sessionMetrics.get(4).rejectionReason);
    }

    /**
     * The star-count limit is a share of the median, whatever the spread: a steady session keeps frames that lost a
     * tenth of their stars, and a session with changing seeing still rejects a frame that lost most of them.
     */
    @Test
    public void rejectOutlierFramesUsesAShareOfTheMedianStarCount() {
        DetectionConfig config = new DetectionConfig();
        config.minFramesForAnalysis = 3;
        int[] steadyCounts = {383, 382, 382, 382, 383, 383, 383, 340, 200};
        List<FrameQualityAnalyzer.FrameMetrics> steady = withStars(steadyCounts);
        SessionEvaluator.SessionThresholds thresholds = SessionEvaluator.rejectOutlierFrames(steady, config);
        assertEquals(382 * 0.6, thresholds.minAllowedStarCount, 1.0e-9);
        for (int i = 0; i < 8; i++) assertFalse("frame " + i, steady.get(i).isRejected);
        assertTrue(steady.get(8).isRejected);
        assertEquals(SessionEvaluator.STAR_COUNT_REASON, steady.get(8).rejectionReason);

        int[] variedCounts = {2600, 1400, 3800, 2100, 3300, 2600, 1700, 3000, 700};
        List<FrameQualityAnalyzer.FrameMetrics> varied = withStars(variedCounts);
        SessionEvaluator.SessionThresholds wide = SessionEvaluator.rejectOutlierFrames(varied, config);
        assertEquals(2600 * 0.6, wide.minAllowedStarCount, 1.0e-9);
        assertTrue("a quarter of the median stars", varied.get(8).isRejected);
        assertTrue("about half of the median stars", varied.get(1).isRejected);
        assertFalse(varied.get(6).isRejected);

        config.minStarCountFraction = 0;
        List<FrameQualityAnalyzer.FrameMetrics> off = withStars(variedCounts);
        SessionEvaluator.rejectOutlierFrames(off, config);
        assertTrue("0 turns the rule off", off.stream().noneMatch(m -> m.isRejected));
    }

    private static List<FrameQualityAnalyzer.FrameMetrics> withStars(int[] counts) {
        List<FrameQualityAnalyzer.FrameMetrics> frames = new ArrayList<>();
        for (int i = 0; i < counts.length; i++) {
            FrameQualityAnalyzer.FrameMetrics metrics = createMetrics("frame-" + i, 3.0, 1.12, 1.18);
            metrics.starCount = counts[i];
            frames.add(metrics);
        }
        return frames;
    }

    private static FrameQualityAnalyzer.FrameMetrics createMetrics(String filename,
                                                                   double fwhm,
                                                                   double eccentricity,
                                                                   double brightStarEccentricity) {
        FrameQualityAnalyzer.FrameMetrics metrics = new FrameQualityAnalyzer.FrameMetrics();
        metrics.filename = filename;
        metrics.backgroundMedian = 1000.0;
        metrics.backgroundNoise = 10.0;
        metrics.medianFWHM = fwhm;
        metrics.medianEccentricity = eccentricity;
        metrics.brightStarMedianEccentricity = brightStarEccentricity;
        metrics.starCount = 100;
        metrics.usableShapeStarCount = 80;
        metrics.brightStarShapeStarCount = 12;
        metrics.fwhmStarCount = 70;
        return metrics;
    }
}
