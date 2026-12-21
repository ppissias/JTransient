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
 * The chance test for dots: how many matches like a given one a frame's point candidates would make by chance.
 *
 * <p>The candidates are taken as scattered at random, with the density found around the match: the larger of the
 * frame's mean density and the density in a square around the match, leaving out the match's own dots, because stray
 * dots often crowd one part of the sky. A line of k dots whose spacings are at most s, all within a band of
 * half-width w and with a fractional spacing tolerance t, is expected by chance
 * N&middot;&rho;&middot;&pi;&middot;(k&minus;1)&sup2;s&sup2;&middot;(8&middot;w&middot;t&middot;&rho;&middot;s)<sup>k&minus;2</sup>&nbsp;/&nbsp;2
 * times in the frame: any of the N candidates as the first dot, the last dot within (k&minus;1)s of it, each dot
 * between them in a box 2t&middot;s along and 4w across the line through the two (a band of half-width w that holds
 * both ends lies within 2w of that line), and each line counted once from each end. A dot joining a track is expected
 * by chance &rho;&middot;A times, A being the area of the window in which the track accepts a dot. A match is kept
 * when its expectation is below {@link #LIMIT}. The frame's edges, and the rule that a line has no other dots between
 * its dots, are left out, and the boxes are larger than the dots' true freedom; all of these only raise the
 * expectations, so the test errs towards calling a match chance.</p>
 */
final class ChanceAlignment {
    /** Chance matches that may be expected for a match to be kept: one in a hundred frames, or track links. */
    static final double LIMIT = 0.01;
    /** Smallest half-size, in pixels, of the square in which the density around a match is counted. */
    static final double MIN_LOCAL_HALF_SIZE_PX = 150.0;

    private final double[] x;
    private final double[] y;
    private final int width;
    private final int height;

    /**
     * Holds one frame's point candidates.
     *
     * @param x the candidates' x positions in pixels
     * @param y their y positions in pixels, the same length
     * @param width frame width in pixels
     * @param height frame height in pixels
     */
    ChanceAlignment(double[] x, double[] y, int width, int height) {
        if (x.length != y.length) throw new IllegalArgumentException("x and y must have the same length");
        this.x = x.clone();
        this.y = y.clone();
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
    }

    /**
     * Returns whether a line of dots is unlikely to be a chance alignment of the frame's candidates.
     *
     * @param centreX x of the line's centre in pixels
     * @param centreY y of the line's centre in pixels
     * @param halfLength farthest distance of a dot from the centre, in pixels
     * @param dots the dots on the line that count towards it
     * @param members the line's candidates, all of them among the frame's and inside the counting square
     * @param spacing the line's typical spacing in pixels
     * @param halfWidth how far from the line a dot may lie, in pixels
     * @param tolerance how far a spacing may differ from the typical one, as a fraction of it
     * @return true to keep the line
     */
    boolean keepsLine(double centreX, double centreY, double halfLength, int dots, int members, double spacing,
                      double halfWidth, double tolerance) {
        double halfSize = Math.max(MIN_LOCAL_HALF_SIZE_PX, halfLength + spacing);
        double density = densityAround(centreX, centreY, halfSize, members);
        return expectedLines(dots, spacing, halfWidth, tolerance, density) < LIMIT;
    }

    /**
     * Returns whether a trail found by the dotted-trail search is unlikely to be a chance alignment: its dots around
     * their centre, its spacing, and the search's band and spacing tolerance.
     *
     * @param x the frame's candidates' x positions, as given to the search
     * @param y their y positions
     * @param trail a trail the search found among them
     * @param tolerance the search's spacing tolerance
     * @return true to keep the trail
     */
    boolean keepsTrail(double[] x, double[] y, DottedTrailSearch.Trail trail, double tolerance) {
        // Dots closer along the line than the search checks count as one: the search takes them without a spacing.
        int first = trail.points[0];
        int last = trail.points[trail.points.length - 1];
        double length = Math.hypot(x[last] - x[first], y[last] - y[first]);
        double ux = length > 0 ? (x[last] - x[first]) / length : 1.0;
        double uy = length > 0 ? (y[last] - y[first]) / length : 0.0;
        int dots = 1;
        for (int q = 1; q < trail.points.length; q++) {
            int a = trail.points[q - 1];
            int b = trail.points[q];
            if (Math.abs((x[b] - x[a]) * ux + (y[b] - y[a]) * uy) >= DottedTrailSearch.MIN_DOT_GAP_PX) dots++;
        }
        double centreX = 0, centreY = 0;
        for (int p : trail.points) {
            centreX += x[p];
            centreY += y[p];
        }
        centreX /= trail.points.length;
        centreY /= trail.points.length;
        double halfLength = 0;
        for (int p : trail.points) halfLength = Math.max(halfLength, Math.hypot(x[p] - centreX, y[p] - centreY));
        return keepsLine(centreX, centreY, halfLength, dots, trail.points.length, trail.spacing,
                DottedTrailSearch.LINE_HALF_WIDTH_PX, tolerance);
    }

    /**
     * Returns whether a dot joining a track is unlikely to be a chance dot in the track's window.
     *
     * @param dotX x of the dot in pixels
     * @param dotY y of the dot in pixels
     * @param windowArea area of the window in which the track accepts a dot, in square pixels
     * @param windowReach how far the window reaches from the track's position, in pixels
     * @return true to let the dot join
     */
    boolean keepsDot(double dotX, double dotY, double windowArea, double windowReach) {
        double density = densityAround(dotX, dotY, Math.max(MIN_LOCAL_HALF_SIZE_PX, windowReach), 1);
        return density * windowArea < LIMIT;
    }

    /**
     * Chance lines expected in the frame with at least {@code dots} dots and spacings up to {@code spacing}.
     *
     * @param dots dots on the line, at least two
     * @param spacing largest spacing in pixels
     * @param halfWidth band half-width in pixels
     * @param tolerance spacing tolerance as a fraction of the spacing
     * @param density candidates per square pixel
     * @return the expected number of chance lines
     */
    double expectedLines(int dots, double spacing, double halfWidth, double tolerance, double density) {
        double perDot = 8.0 * halfWidth * tolerance * density * spacing;
        double reach = (dots - 1) * spacing;
        return x.length * density * Math.PI * reach * reach * Math.pow(perDot, dots - 2) / 2.0;
    }

    /**
     * Candidates per square pixel around a place: the larger of the frame's mean and the density in the square of the
     * given half-size around it, clipped to the frame, leaving out {@code own} candidates that belong to the match.
     *
     * @param centreX x of the place in pixels
     * @param centreY y of the place in pixels
     * @param halfSize half the side of the square in pixels
     * @param own candidates of the match itself, all inside the square
     * @return candidates per square pixel
     */
    double densityAround(double centreX, double centreY, double halfSize, int own) {
        double mean = x.length / ((double) width * height);
        double left = Math.max(0.0, centreX - halfSize);
        double right = Math.min(width, centreX + halfSize);
        double top = Math.max(0.0, centreY - halfSize);
        double bottom = Math.min(height, centreY + halfSize);
        double area = (right - left) * (bottom - top);
        if (!(area > 0)) return mean;
        int count = 0;
        for (int i = 0; i < x.length; i++) {
            if (x[i] >= left && x[i] < right && y[i] >= top && y[i] < bottom) count++;
        }
        return Math.max(mean, Math.max(0, count - own) / area);
    }
}
