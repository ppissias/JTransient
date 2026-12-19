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
 * Rigid sky-rotation model in camera pixels: focal length, principal point and the direction of the
 * celestial pole in camera coordinates. The rotation angle between two frames is the sidereal rate
 * times the time between them.
 *
 * <p>The model maps a star at pixel ({@code x}, {@code y}) in one frame to its position after
 * {@code dtSeconds}, using the signed-short pixel coordinate grid used by the rest of the code.</p>
 */
public final class MotionModel {
    /** Sidereal rotation rate in radians per second. */
    public static final double SIDEREAL_RATE_RAD_PER_SECOND = 7.292115e-5;

    /** Natural log of the focal length in pixels. */
    public final double logFocalLength;
    /** Principal point x in pixels. */
    public final double centerX;
    /** Principal point y in pixels. */
    public final double centerY;
    /** Pole direction angle alpha in radians (Rodrigues parameterization). */
    public final double poleAlpha;
    /** Pole direction angle beta in radians (Rodrigues parameterization). */
    public final double poleBeta;
    /** Fit RMS residual in pixels. */
    public final double fitRmsPx;
    /** Fit median residual in pixels. */
    public final double fitMedianPx;
    /** Number of matched star pairs used in the fit. */
    public final int fitMatches;
    /** Measured star rotation rate divided by the sidereal rate times the recorded interval. */
    public final double measuredRateRatio;
    /** Human-readable time-check message, or empty when the rate agrees with a fixed camera. */
    public final String timeCheckMessage;

    /**
     * Creates an immutable motion model.
     *
     * @param logFocalLength natural log of focal length in pixels
     * @param centerX principal point x
     * @param centerY principal point y
     * @param poleAlpha pole direction alpha in radians
     * @param poleBeta pole direction beta in radians
     * @param fitRmsPx fit RMS in pixels
     * @param fitMedianPx fit median in pixels
     * @param fitMatches number of matched pairs
     * @param measuredRateRatio measured rotation rate ratio
     * @param timeCheckMessage time-check message, empty if the rate agrees
     */
    public MotionModel(double logFocalLength, double centerX, double centerY, double poleAlpha, double poleBeta,
                       double fitRmsPx, double fitMedianPx, int fitMatches, double measuredRateRatio,
                       String timeCheckMessage) {
        this.logFocalLength = logFocalLength;
        this.centerX = centerX;
        this.centerY = centerY;
        this.poleAlpha = poleAlpha;
        this.poleBeta = poleBeta;
        this.fitRmsPx = fitRmsPx;
        this.fitMedianPx = fitMedianPx;
        this.fitMatches = fitMatches;
        this.measuredRateRatio = measuredRateRatio;
        this.timeCheckMessage = timeCheckMessage == null ? "" : timeCheckMessage;
    }

    /**
     * Returns the focal length in pixels.
     *
     * @return focal length in pixels
     */
    public double focalLengthPx() {
        return Math.exp(logFocalLength);
    }

    /**
     * Predicts the position of a star after {@code dtSeconds} at the sidereal rate.
     *
     * @param x start x in pixels
     * @param y start y in pixels
     * @param dtSeconds elapsed time in seconds (positive forward in time)
     * @return predicted pixel position {@code [x, y]}
     */
    public double[] predict(double x, double y, double dtSeconds) {
        return predictWithAngle(x, y, SIDEREAL_RATE_RAD_PER_SECOND * dtSeconds);
    }

    /**
     * Predicts the position of a star after a given rotation angle about the pole.
     *
     * @param x start x in pixels
     * @param y start y in pixels
     * @param angle rotation angle in radians
     * @return predicted pixel position {@code [x, y]}
     */
    public double[] predictWithAngle(double x, double y, double angle) {
        double f = focalLengthPx();
        double u = (x - centerX) / f;
        double v = (y - centerY) / f;
        double[] axis = poleAxis(poleAlpha, poleBeta);
        double[] rotated = rotate(u, v, 1.0, axis, angle);
        if (Math.abs(rotated[2]) < 1e-12) {
            return new double[]{centerX + f * rotated[0], centerY + f * rotated[1]};
        }
        return new double[]{centerX + f * rotated[0] / rotated[2], centerY + f * rotated[1] / rotated[2]};
    }

    /**
     * Builds a unit pole axis from alpha and beta.
     *
     * @param alpha pole alpha in radians
     * @param beta pole beta in radians
     * @return unit axis {@code [x, y, z]}
     */
    static double[] poleAxis(double alpha, double beta) {
        double sa = Math.sin(alpha);
        double[] p = {sa * Math.cos(beta), sa * Math.sin(beta), Math.cos(alpha)};
        double n = Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
        if (n > 0) {
            p[0] /= n;
            p[1] /= n;
            p[2] /= n;
        }
        return p;
    }

    /**
     * Rotates a 3-vector by Rodrigues' formula about a unit axis.
     *
     * @param x vector x
     * @param y vector y
     * @param z vector z
     * @param axis unit rotation axis
     * @param angle rotation angle in radians
     * @return rotated vector {@code [x, y, z]}
     */
    static double[] rotate(double x, double y, double z, double[] axis, double angle) {
        double sin = Math.sin(angle);
        double cos = Math.cos(angle);
        double dot = axis[0] * x + axis[1] * y + axis[2] * z;
        double cx = axis[1] * z - axis[2] * y;
        double cy = axis[2] * x - axis[0] * z;
        double cz = axis[0] * y - axis[1] * x;
        return new double[]{
                x * cos + cx * sin + axis[0] * dot * (1 - cos),
                y * cos + cy * sin + axis[1] * dot * (1 - cos),
                z * cos + cz * sin + axis[2] * dot * (1 - cos)
        };
    }
}
