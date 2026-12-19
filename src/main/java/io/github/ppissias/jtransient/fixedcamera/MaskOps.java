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
 * Small array helpers shared by the fixed-camera screening and detection passes: box blur,
 * 3x3 smoothing and boolean morphology.
 */
final class MaskOps {
    private MaskOps() {
    }

    /**
     * Returns the mean of a square window of radius {@code radius} around each pixel, with
     * truncated windows at the borders.
     *
     * @param image input pixel matrix
     * @param radius window radius (0 returns a copy)
     * @return mean image
     */
    static double[][] boxBlur(short[][] image, int radius) {
        int h = image.length;
        int w = image[0].length;
        int[][] hsum = new int[h][w];
        for (int y = 0; y < h; y++) {
            int[] row = new int[w + 1];
            for (int x = 0; x < w; x++) row[x + 1] = row[x] + image[y][x];
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(w - 1, x + radius);
                hsum[y][x] = row[x1 + 1] - row[x0];
            }
        }
        double[][] out = new double[h][w];
        for (int x = 0; x < w; x++) {
            long[] col = new long[h + 1];
            for (int y = 0; y < h; y++) col[y + 1] = col[y] + hsum[y][x];
            for (int y = 0; y < h; y++) {
                int y0 = Math.max(0, y - radius);
                int y1 = Math.min(h - 1, y + radius);
                int count = (y1 - y0 + 1) * (Math.min(w - 1, x + radius) - Math.max(0, x - radius) + 1);
                out[y][x] = (col[y1 + 1] - col[y0]) / (double) count;
            }
        }
        return out;
    }

    /**
     * Applies a separable Gaussian blur to a double image with edge clamping.
     *
     * @param image input image
     * @param sigma Gaussian sigma in pixels
     * @return blurred image
     */
    static double[][] gaussianBlur(double[][] image, double sigma) {
        int h = image.length;
        int w = image[0].length;
        if (!(sigma > 0)) return image;
        int radius = Math.max(1, (int) Math.ceil(3.0 * sigma));
        double[] kernel = new double[2 * radius + 1];
        double sum = 0;
        for (int i = -radius; i <= radius; i++) {
            kernel[i + radius] = Math.exp(-(i * i) / (2.0 * sigma * sigma));
            sum += kernel[i + radius];
        }
        for (int i = 0; i < kernel.length; i++) kernel[i] /= sum;
        double[][] tmp = new double[h][w];
        for (int y = 0; y < h; y++) {
            double[] row = image[y];
            double[] dst = tmp[y];
            for (int x = 0; x < w; x++) {
                double v = 0;
                for (int k = -radius; k <= radius; k++) {
                    int xx = x + k;
                    if (xx < 0) xx = 0;
                    else if (xx >= w) xx = w - 1;
                    v += kernel[k + radius] * row[xx];
                }
                dst[x] = v;
            }
        }
        double[][] out = new double[h][w];
        for (int y = 0; y < h; y++) {
            double[] dst = out[y];
            for (int k = -radius; k <= radius; k++) {
                int yy = y + k;
                if (yy < 0) yy = 0;
                else if (yy >= h) yy = h - 1;
                double[] src = tmp[yy];
                double wgt = kernel[k + radius];
                for (int x = 0; x < w; x++) dst[x] += wgt * src[x];
            }
        }
        return out;
    }

    /**
     * Applies a separable [1,2,1] smoothing to a double image with edge clamping.
     *
     * @param a input image
     * @return smoothed copy
     */
    static double[][] smooth3x3(double[][] a) {
        int h = a.length;
        int w = a[0].length;
        double[][] tmp = new double[h][w];
        for (int y = 0; y < h; y++) {
            double[] row = a[y];
            double[] dst = tmp[y];
            for (int x = 0; x < w; x++) {
                double left = row[Math.max(0, x - 1)];
                double right = row[Math.min(w - 1, x + 1)];
                dst[x] = (left + 2 * row[x] + right) * 0.25;
            }
        }
        double[][] out = new double[h][w];
        for (int y = 0; y < h; y++) {
            double[] up = tmp[Math.max(0, y - 1)];
            double[] mid = tmp[y];
            double[] down = tmp[Math.min(h - 1, y + 1)];
            double[] dst = out[y];
            for (int x = 0; x < w; x++) {
                dst[x] = (up[x] + 2 * mid[x] + down[x]) * 0.25;
            }
        }
        return out;
    }

    /**
     * Dilates a boolean mask by a square structuring element of radius {@code r} (separable).
     *
     * @param mask input mask, not modified
     * @param r radius in pixels (0 returns a copy)
     * @return dilated mask
     */
    static boolean[][] dilate(boolean[][] mask, int r) {
        if (r <= 0) return copy(mask);
        int h = mask.length;
        int w = mask[0].length;
        boolean[][] tmp = new boolean[h][w];
        for (int y = 0; y < h; y++) {
            int[] prefix = new int[w + 1];
            for (int x = 0; x < w; x++) prefix[x + 1] = prefix[x] + (mask[y][x] ? 1 : 0);
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - r);
                int x1 = Math.min(w - 1, x + r);
                tmp[y][x] = prefix[x1 + 1] - prefix[x0] > 0;
            }
        }
        boolean[][] out = new boolean[h][w];
        for (int x = 0; x < w; x++) {
            int[] prefix = new int[h + 1];
            for (int y = 0; y < h; y++) prefix[y + 1] = prefix[y] + (tmp[y][x] ? 1 : 0);
            for (int y = 0; y < h; y++) {
                int y0 = Math.max(0, y - r);
                int y1 = Math.min(h - 1, y + r);
                out[y][x] = prefix[y1 + 1] - prefix[y0] > 0;
            }
        }
        return out;
    }

    /**
     * Erodes a boolean mask by a square structuring element of radius {@code r} (separable).
     * Pixels outside the frame are treated as false, so border pixels are eroded.
     *
     * @param mask input mask, not modified
     * @param r radius in pixels (0 returns a copy)
     * @return eroded mask
     */
    static boolean[][] erode(boolean[][] mask, int r) {
        if (r <= 0) return copy(mask);
        int h = mask.length;
        int w = mask[0].length;
        boolean[][] tmp = new boolean[h][w];
        for (int y = 0; y < h; y++) {
            int[] prefix = new int[w + 1];
            for (int x = 0; x < w; x++) prefix[x + 1] = prefix[x] + (mask[y][x] ? 0 : 1);
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - r);
                int x1 = Math.min(w - 1, x + r);
                int bad = prefix[x1 + 1] - prefix[x0];
                boolean bordersOk = x - r >= 0 && x + r < w;
                tmp[y][x] = bad == 0 && bordersOk;
            }
        }
        boolean[][] out = new boolean[h][w];
        for (int x = 0; x < w; x++) {
            int[] prefix = new int[h + 1];
            for (int y = 0; y < h; y++) prefix[y + 1] = prefix[y] + (tmp[y][x] ? 0 : 1);
            for (int y = 0; y < h; y++) {
                int y0 = Math.max(0, y - r);
                int y1 = Math.min(h - 1, y + r);
                int bad = prefix[y1 + 1] - prefix[y0];
                boolean bordersOk = y - r >= 0 && y + r < h;
                out[y][x] = bad == 0 && bordersOk;
            }
        }
        return out;
    }

    /**
     * Morphological closing: dilation followed by erosion of the same radius.
     *
     * @param mask input mask, not modified
     * @param r radius in pixels
     * @return closed mask
     */
    static boolean[][] close(boolean[][] mask, int r) {
        return erode(dilate(mask, r), r);
    }

    /**
     * Returns an independent copy of a mask.
     *
     * @param mask input mask
     * @return copy
     */
    static boolean[][] copy(boolean[][] mask) {
        boolean[][] out = new boolean[mask.length][];
        for (int y = 0; y < mask.length; y++) out[y] = mask[y].clone();
        return out;
    }
}
