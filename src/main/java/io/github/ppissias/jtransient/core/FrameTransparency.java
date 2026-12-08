package io.github.ppissias.jtransient.core;

import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.CancellationScope;
import io.github.ppissias.jtransient.execution.WorkerPool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

/**
 * Each registered frame's transparency relative to a reference image (the median stack), from the aperture fluxes of
 * the reference's bright, unsaturated, isolated stars measured at the same pixels in the frame. A frame through thin
 * cloud shows about the same fraction of every star's flux, so the median of the ratios is the fraction of the static
 * field the frame shows. The faint-mover search scales and weights its residuals by it; SpacePixels' targeted recovery
 * does the same.
 */
public final class FrameTransparency {
    /** Most stars measured. */
    static final int MAX_STARS = 300;
    /** Fewest stars for a measurement; with fewer the reference's stars give no answer. */
    static final int MIN_STARS = 10;
    /** A star's peak above the sky, in the reference's sky noises. */
    static final double PEAK_SIGMA = 50;

    /** The stars of a reference image and their fluxes there, which frames are compared with. */
    public static final class Reference {
        private final List<int[]> stars;
        private final double[] fluxes;
        private final DataArea area;
        private final double ra;
        private final double rin;
        private final double rout;

        private Reference(List<int[]> stars, double[] fluxes, DataArea area, double ra, double rin, double rout) {
            this.stars = stars;
            this.fluxes = fluxes;
            this.area = area;
            this.ra = ra;
            this.rin = rin;
            this.rout = rout;
        }

        /** The stars measured. */
        public int stars() {
            return stars.size();
        }

        /**
         * The frame's transparency relative to the reference (1 = as the reference): the median ratio of the stars'
         * aperture fluxes; NaN when fewer than {@value #MIN_STARS} stars can be measured in the frame.
         */
        public double of(short[][] frame) {
            double[] ratios = new double[stars.size()];
            int n = 0;
            for (int j = 0; j < stars.size(); j++) {
                int[] s = stars.get(j);
                double f = flux(frame, area, s[0], s[1], ra, rin, rout);
                if (Double.isFinite(f)) ratios[n++] = f / fluxes[j];
            }
            if (n < MIN_STARS) return Double.NaN;
            Arrays.sort(ratios, 0, n);
            return n % 2 == 1 ? ratios[n / 2] : 0.5 * (ratios[n / 2 - 1] + ratios[n / 2]);
        }
    }

    private FrameTransparency() { }

    /** The transparency of each frame relative to the stack (1 = as the stack), or null when the stack has too few stars. */
    static double[] measure(List<ImageFrame> frames, short[][] master, DataArea area, double fwhm) {
        return measure(FramePixelAccess.of(frames), master, area, fwhm);
    }

    /** Measures each frame's transparency relative to the stack reading pixels one frame at a time from {@code access}. */
    static double[] measure(FramePixelAccess access, short[][] master, DataArea area, double fwhm) {
        Reference reference = reference(master, area, fwhm);
        if (reference == null) return null;
        int n = access.frameCount();
        double[] transparency = new double[n];
        long frameBytes = master.length > 0 && master[0] != null
                ? (long) master.length * master[0].length * Short.BYTES
                : 0L;
        if (n > 1 && frameBytes > 0L) {
            List<Callable<Double>> tasks = new ArrayList<>(n);
            for (int k = 0; k < n; k++) {
                int index = k;
                tasks.add(() -> {
                    CancellationScope.check();
                    return reference.of(access.pixels(index));
                });
            }
            List<Double> values;
            try {
                values = WorkerPool.invokeAllWithScratch(tasks, frameBytes, 0L);
            } catch (ExecutionException failure) {
                throw new IllegalStateException("Frame transparency measurement failed.", failure.getCause());
            }
            for (int k = 0; k < n; k++) {
                transparency[k] = values.get(k);
            }
        } else {
            for (int k = 0; k < n; k++) {
                CancellationScope.check();
                transparency[k] = reference.of(access.pixels(k));
            }
        }
        return transparency;
    }

    /**
     * The reference's stars: local maxima more than {@value #PEAK_SIGMA} sky noises above its sky and below half its
     * brightest value (a proxy for saturation), brightest first, each alone within two outer annulus radii, up to
     * {@value #MAX_STARS} with a positive flux. Null when fewer than {@value #MIN_STARS} qualify.
     *
     * @param image the reference, 16-bit signed as JTransient stores frames (value + 32768 is the ADU)
     * @param area where the image has data, or null for the whole image
     * @param fwhm the star width in pixels; the aperture has 1.5 widths, the sky annulus 3 to 5
     */
    public static Reference reference(short[][] image, DataArea area, double fwhm) {
        short[][] master = image;
        int height = master.length, width = master[0].length;
        double ra = Math.max(2.0, 1.5 * fwhm);
        double rin = Math.max(ra + 2, 3 * fwhm);
        double rout = rin + Math.max(3, 2 * fwhm);
        int edge = (int) Math.ceil(rout) + 1;

        // The reference's sky and its noise, and the brightest value (a proxy for saturation).
        float[] sample = new float[Math.min(200_000, width * height)];
        int stride = Math.max(1, (int) ((long) width * height / sample.length));
        int count = 0;
        float maxValue = 0;
        for (long i = 0; i < (long) width * height && count < sample.length; i += stride) {
            int y = (int) (i / width), x = (int) (i % width);
            if (!inside(area, master, x, y)) continue;
            sample[count++] = master[y][x] + 32768f;
        }
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            if (master[y][x] > DataArea.FILL_THRESHOLD) maxValue = Math.max(maxValue, master[y][x] + 32768f);
        }
        if (count < 1000) return null;
        double[] sky = FaintMoverSearch.centreAndSpread(sample, count);
        double threshold = sky[0] + PEAK_SIGMA * Math.max(sky[1], 1e-3);
        double saturation = 0.5 * maxValue;

        // Local maxima, brightest first, kept when isolated.
        List<int[]> peaks = new ArrayList<>();
        for (int y = edge; y < height - edge; y++) {
            short[] row = master[y];
            for (int x = edge; x < width - edge; x++) {
                float v = row[x] + 32768f;
                if (v < threshold || v > saturation) continue;
                boolean max = true;
                for (int dy = -1; dy <= 1 && max; dy++) for (int dx = -1; dx <= 1; dx++) {
                    if ((dx != 0 || dy != 0) && master[y + dy][x + dx] + 32768f > v) { max = false; break; }
                }
                if (max) peaks.add(new int[]{x, y, (int) v});
            }
        }
        peaks.sort((a, b) -> Integer.compare(b[2], a[2]));
        List<int[]> stars = new ArrayList<>();
        double separation = 2 * rout;
        for (int[] p : peaks) {
            if (stars.size() >= MAX_STARS * 2) break;
            boolean alone = true;
            for (int[] s : stars) {
                if (Math.hypot(s[0] - p[0], s[1] - p[1]) < separation) { alone = false; break; }
            }
            if (alone) stars.add(p);
        }
        // One brighter neighbour anywhere in the annulus is dealt with by the annulus median.
        double[] fluxes = new double[Math.min(stars.size(), MAX_STARS)];
        List<int[]> measured = new ArrayList<>();
        for (int[] s : stars) {
            if (measured.size() >= MAX_STARS) break;
            double f = flux(master, area, s[0], s[1], ra, rin, rout);
            if (f > 0) {
                fluxes[measured.size()] = f;
                measured.add(s);
            }
        }
        if (measured.size() < MIN_STARS) return null;
        return new Reference(measured, Arrays.copyOf(fluxes, measured.size()), area, ra, rin, rout);
    }

    private static boolean inside(DataArea area, short[][] image, int x, int y) {
        if (y < 0 || y >= image.length || x < 0 || x >= image[0].length) return false;
        if (area != null && (x < area.getRowStart(y) || x > area.getRowEnd(y))) return false;
        return image[y][x] > DataArea.FILL_THRESHOLD;
    }

    /** Aperture flux minus the annulus median times the aperture's pixels; NaN when any pixel lacks data. */
    private static double flux(short[][] image, DataArea area, int cx, int cy, double ra, double rin, double rout) {
        int r = (int) Math.ceil(rout);
        double sum = 0;
        int inAperture = 0;
        float[] ring = new float[(2 * r + 1) * (2 * r + 1)];
        int inRing = 0;
        for (int dy = -r; dy <= r; dy++) for (int dx = -r; dx <= r; dx++) {
            double d = Math.hypot(dx, dy);
            if (d > rout) continue;
            int x = cx + dx, y = cy + dy;
            if (d <= ra) {
                if (!inside(area, image, x, y)) return Double.NaN;
                sum += image[y][x] + 32768.0;
                inAperture++;
            } else if (d >= rin) {
                if (!inside(area, image, x, y)) return Double.NaN;
                ring[inRing++] = image[y][x] + 32768f;
            }
        }
        if (inRing < 8) return Double.NaN;
        Arrays.sort(ring, 0, inRing);
        double background = inRing % 2 == 1 ? ring[inRing / 2] : 0.5 * (ring[inRing / 2 - 1] + ring[inRing / 2]);
        return sum - inAperture * background;
    }
}
