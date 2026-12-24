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

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the fixed-camera screening pass on synthetic rotating star fields.
 */
public class CameraScreeningTest {

    /**
     * Screening recovers the known motion model, star shape, hot pixels and foreground presence.
     */
    @Test
    public void screeningLearnsMotionShapeAndMasks() {
        CameraScreeningResult result = SyntheticFixedCamera.screening(new CameraSettings());
        List<SegmentModel> segments = result.segments();
        assertEquals(1, segments.size());
        SegmentModel seg = segments.get(0);
        assertEquals(0, seg.firstFrameIndex);
        assertEquals(SyntheticFixedCamera.FRAME_COUNT - 1, seg.lastFrameIndex);
        assertNotNull("motion model should be fitted", seg.motionModel);
        assertTrue("focal length should be near 1500 px: " + seg.motionModel.focalLengthPx(),
                Math.abs(seg.motionModel.focalLengthPx() - 1500.0) < 80.0);
        assertTrue("fit RMS should be small: " + seg.motionModel.fitRmsPx, seg.motionModel.fitRmsPx < 0.5);
        assertTrue("time check should agree with fixed camera: " + seg.motionModel.measuredRateRatio,
                Math.abs(seg.motionModel.measuredRateRatio - 1.0) < 0.08);
        assertTrue("shape samples should be collected", seg.starShapeModel.totalSamples() > 0);
        double typical = seg.starShapeModel.typicalMajorFwhm(200, 150, seg.width, seg.height);
        assertTrue("typical star FWHM should be near 2.35 px: " + typical, typical > 1.5 && typical < 3.5);

        // Most of the frame is sky; a sparse moving star field must not become foreground.
        int fg = 0;
        for (boolean[] row : seg.foregroundMask) {
            for (boolean v : row) if (v) fg++;
        }
        double fraction = fg / (double) (seg.width * seg.height);
        assertTrue("foreground fraction should be small: " + fraction, fraction < 0.05);
    }

    /**
     * A static bright patch away from the local sky level is learned as foreground; a correctly
     * timed fixed-camera sequence keeps the time-check ratio near one without a warning.
     */
    @Test
    public void screeningLearnsStaticForeground() {
        CameraScreening screening = new CameraScreening(new CameraSettings());
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            short[][] pixels = SyntheticFixedCamera.baseFrame(k);
            for (int y = 52; y <= 68; y++) {
                for (int x = 52; x <= 68; x++) {
                    pixels[y][x] = (short) Math.min(30000, pixels[y][x] + 200);
                }
            }
            screening.accept(SyntheticFixedCamera.cameraFrame(k, pixels));
        }
        CameraScreeningResult result = screening.finish();
        SegmentModel seg = result.segments().get(0);
        assertTrue("static bright patch should be foreground", seg.isForeground(60, 60));
        int fg = 0;
        for (boolean[] row : seg.foregroundMask) for (boolean v : row) if (v) fg++;
        double fraction = fg / (double) (seg.width * seg.height);
        assertTrue("static patch foreground fraction should be modest: " + fraction, fraction < 0.08);
        assertNotNull("motion model should be fitted", seg.motionModel);
        assertTrue("fixed-camera timing should keep the rate ratio near one: "
                        + seg.motionModel.measuredRateRatio, Math.abs(seg.motionModel.measuredRateRatio - 1.0) < 0.05);
        assertTrue("no time-check warning expected: " + seg.motionModel.timeCheckMessage,
                seg.motionModel.timeCheckMessage.isEmpty());
    }

    /**
     * Pixels that brighten in a third of the frames are foreground when they form a piece, such as a moving branch,
     * and stay open sky when they are specks of one or two pixels, as where the stars of a crowded sky pass.
     */
    @Test
    public void specksOfChangingBrightnessStayOpenSky() {
        CameraScreening screening = new CameraScreening(new CameraSettings());
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            short[][] pixels = SyntheticFixedCamera.baseFrame(k);
            if (k % 3 == 0) {
                for (int y = 40; y < 280; y += 24) {
                    for (int x = 200; x < 380; x += 24) {
                        pixels[y][x] += 60;
                        pixels[y][x + 1] += 60;
                    }
                }
                for (int y = 100; y < 106; y++) for (int x = 60; x < 66; x++) pixels[y][x] += 60;
            }
            screening.accept(SyntheticFixedCamera.cameraFrame(k, pixels));
        }
        SegmentModel seg = screening.finish().segments().get(0);
        assertTrue("a moving branch is foreground", seg.isForeground(63, 103));
        assertTrue("the mask reaches beyond the branch", seg.isForeground(63, 115));
        int covered = 0, all = 0;
        for (int y = 40; y < 280; y++) {
            for (int x = 200; x < 380; x++) {
                all++;
                if (seg.isForeground(x, y)) covered++;
            }
        }
        assertTrue("specks must not cover the sky: " + covered + " of " + all, covered < 0.02 * all);
        assertTrue("the specks mark crowded sky", seg.crowdedMask[160][300]);
        assertFalse("elsewhere the sky is quiet", seg.crowdedMask[200][100]);
    }

    /** A user-excluded rectangle is included exactly in the segment foreground mask. */
    @Test
    public void screeningAppliesUserExcludedAreas() {
        CameraSettings settings = new CameraSettings();
        settings.excludedAreas = new int[][]{{60, 70, 30, 20}};
        CameraScreeningResult result = SyntheticFixedCamera.screening(settings);
        SegmentModel seg = result.segments().get(0);
        assertTrue("inside excluded rectangle should be foreground", seg.isForeground(70, 80));
        assertTrue("rectangle corner should be foreground", seg.isForeground(89, 89));
        assertTrue("outside excluded rectangle should not be foreground", !seg.isForeground(50, 50));
    }

    /**
     * A bright cloud-like frame gets the sky-level condition flag and a persistent bright pixel
     * is placed in the hot-pixel mask.
     */
    @Test
    public void screeningFlagsCloudFrameAndLearnsHotPixel() {
        int hotX = 123;
        int hotY = 77;
        CameraScreening screening = new CameraScreening(new CameraSettings());
        for (int k = 0; k < SyntheticFixedCamera.FRAME_COUNT; k++) {
            short[][] pixels = SyntheticFixedCamera.baseFrame(k);
            SyntheticFixedCamera.addHotPixel(pixels, hotX, hotY, 90.0);
            if (k == 8) {
                for (int y = 0; y < SyntheticFixedCamera.HEIGHT; y++) {
                    for (int x = 0; x < SyntheticFixedCamera.WIDTH; x++) {
                        pixels[y][x] = (short) (pixels[y][x] + 200);
                    }
                }
            }
            screening.accept(SyntheticFixedCamera.cameraFrame(k, pixels));
        }
        CameraScreeningResult result = screening.finish();
        assertTrue("frame 8 sky spike should be flagged",
                result.hasCondition(8, ConditionFlag.SKY_LEVEL_HIGH));
        assertTrue("a normal frame should not be flagged",
                !result.hasCondition(3, ConditionFlag.SKY_LEVEL_HIGH) && !result.hasCondition(3, ConditionFlag.NOISE_HIGH));
        SegmentModel seg = result.segmentFor(0);
        assertTrue("persistent bright pixel should be hot", seg.hotPixelMask[hotY][hotX]);
        assertTrue("hot pixel should be excluded", seg.isExcluded(hotX, hotY));
    }
}
