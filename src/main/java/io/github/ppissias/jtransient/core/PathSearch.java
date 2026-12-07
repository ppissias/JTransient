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

import io.github.ppissias.jtransient.engine.ImageFrame;
import io.github.ppissias.jtransient.execution.CancellationScope;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Looks for an object along a known path, for example one predicted from its orbit in a session where it was not
 * detected (too few frames, too faint for a blind search). It is the faint-mover search narrowed to one path: the
 * frames are prepared exactly as the faint-mover search prepares a tile, and the path is scored as it scores a motion.
 *
 * <p>The caller gives one or more motions, each a path through the same frames with the offsets from it to search (an
 * {@link Area}): several when the possible orbits drift apart during the session, so that each is followed instead of
 * smeared. The searched positions are cut into pieces, and per place (the paths, and the same paths moved by each
 * control offset) and piece a region covering the piece's positions in every frame is cut from every frame. The per-pixel median of the cut-outs is the static sky, their per-pixel minimum the image the star
 * cores are found on (a slow object brightens the median of a short visit, not its minimum), and each frame's
 * transparency is measured on the full frames against the median of up to {@value #REFERENCE_FRAMES} of them
 * ({@link FrameTransparency}); as in the faint-mover search, the residuals allow for clouds only when the frames'
 * transparency spread is above the given limit. {@link FaintMoverSearch#prepareTile} then turns each frame into a weighted, normalised
 * and filtered residual: the frame minus the static sky scaled to its transparency and corrected by the frames
 * themselves ({@link StaticField}), minus its local background, divided by its noise, clipped, weighted by its
 * transparency over its noise, with star cores and fill masked, and filtered with a Gaussian of the star width.</p>
 *
 * <p>The path's score at an offset is the sum of the frames' residuals at their positions on the moved path over the
 * empirical noise of such sums: the robust spread of the same path shape stacked across the region, as the faint-mover
 * search measures a tile's noise. As in its few-frame check, no frame adds more than the path's typical frame plus
 * {@link FaintMoverSearch#FRAME_LIMIT_SIGMA} frame noises, so one residual in one frame cannot make a detection. The
 * best score over the motions and their whole-pixel offsets is the result, with a map of the best score at each place.</p>
 */
public final class PathSearch {
    /** Pixels from the frame border that are not searched. */
    static final int BORDER = 25;
    /** Frames, spread over the path, whose median is the reference for the frames' transparency. */
    static final int REFERENCE_FRAMES = 9;
    /** Pixels around the searched offsets where the path's noise is sampled. */
    static final int NOISE_REACH = 64;
    /** Most positions sampled for the noise. */
    static final int NOISE_SAMPLES = 20_000;
    /**
     * Fewest positions the noise is measured on: a piece that barely reaches usable pixels (beside the border or an
     * excluded area) would otherwise take its noise from a few correlated samples and turn noise into a peak.
     */
    static final int MIN_NOISE_SAMPLES = 200;

    /** Stateless. */
    private PathSearch() { }

    /** Gives a frame's pixels by its index, 16-bit signed as JTransient stores frames (value + 32768 is the ADU). */
    @FunctionalInterface
    public interface FrameSource {
        short[][] frame(int index) throws IOException;
    }

    /** The object's expected pixel position in one frame, given by the frame's index in the {@link FrameSource}. */
    public record Position(int frame, double x, double y) { }

    /**
     * The whole-pixel offsets from a path that are searched: an {@link Ellipse} (a circle is one) or a {@link Band}.
     * Offsets are in frame pixels, x to the right and y down, and the same offset applies to every frame of the path.
     */
    public sealed interface Area permits Ellipse, Band, Clipped {
        /** Whether an offset lies in the area. */
        boolean contains(int dx, int dy);

        /** The smallest box of whole-pixel offsets around the area: {minDx, minDy, maxDx, maxDy}. */
        int[] bounds();

        /** All offsets within {@code radius} pixels of the path. */
        static Area circle(double radius) {
            return new Ellipse(0, 0, radius, radius, 0);
        }

        /** This area's offsets within a box of offsets, {minDx, minDy, maxDx, maxDy}: for example those that keep the path on the frames. */
        default Area within(int minDx, int minDy, int maxDx, int maxDy) {
            return new Clipped(this, minDx, minDy, maxDx, maxDy);
        }
    }

    /** An area's offsets within a box of offsets (the box may leave it empty: then nothing is searched there). */
    public record Clipped(Area area, int minDx, int minDy, int maxDx, int maxDy) implements Area {
        public Clipped {
            if (area == null) throw new IllegalArgumentException("A clipped area needs an area.");
        }

        @Override public boolean contains(int dx, int dy) {
            return dx >= minDx && dx <= maxDx && dy >= minDy && dy <= maxDy && area.contains(dx, dy);
        }

        @Override public int[] bounds() {
            int[] b = area.bounds();
            return new int[]{Math.max(b[0], minDx), Math.max(b[1], minDy), Math.min(b[2], maxDx), Math.min(b[3], maxDy)};
        }
    }

    /**
     * An ellipse of offsets centred at ({@code cx}, {@code cy}), with semi-axes in pixels; {@code angleDegrees} turns
     * the major axis from the x axis towards the y axis.
     */
    public record Ellipse(double cx, double cy, double semiMajor, double semiMinor, double angleDegrees) implements Area {
        public Ellipse {
            if (!(semiMajor > 0) || !(semiMinor > 0)) throw new IllegalArgumentException("An ellipse needs positive semi-axes.");
        }

        @Override public boolean contains(int dx, int dy) {
            double a = Math.toRadians(angleDegrees), x = dx - cx, y = dy - cy;
            double u = x * Math.cos(a) + y * Math.sin(a), v = -x * Math.sin(a) + y * Math.cos(a);
            return (u * u) / (semiMajor * semiMajor) + (v * v) / (semiMinor * semiMinor) <= 1;
        }

        @Override public int[] bounds() {
            double a = Math.toRadians(angleDegrees), c = Math.cos(a), s = Math.sin(a);
            double ex = Math.sqrt(semiMajor * semiMajor * c * c + semiMinor * semiMinor * s * s);
            double ey = Math.sqrt(semiMajor * semiMajor * s * s + semiMinor * semiMinor * c * c);
            return new int[]{(int) Math.floor(cx - ex), (int) Math.floor(cy - ey), (int) Math.ceil(cx + ex), (int) Math.ceil(cy + ey)};
        }
    }

    /** The offsets within {@code halfWidth} pixels of the segment from ({@code x1}, {@code y1}) to ({@code x2}, {@code y2}). */
    public record Band(double x1, double y1, double x2, double y2, double halfWidth) implements Area {
        public Band {
            if (!(halfWidth > 0)) throw new IllegalArgumentException("A band needs a positive half width.");
        }

        @Override public boolean contains(int dx, int dy) {
            double vx = x2 - x1, vy = y2 - y1, length2 = vx * vx + vy * vy;
            double f = length2 == 0 ? 0 : Math.max(0, Math.min(1, ((dx - x1) * vx + (dy - y1) * vy) / length2));
            double ox = dx - (x1 + f * vx), oy = dy - (y1 + f * vy);
            return ox * ox + oy * oy <= halfWidth * halfWidth;
        }

        @Override public int[] bounds() {
            return new int[]{(int) Math.floor(Math.min(x1, x2) - halfWidth), (int) Math.floor(Math.min(y1, y2) - halfWidth),
                    (int) Math.ceil(Math.max(x1, x2) + halfWidth), (int) Math.ceil(Math.max(y1, y2) + halfWidth)};
        }
    }

    /**
     * One motion to follow: its predicted path (the same frames, in the same order, for every motion of a search) and
     * the offsets from it that are searched.
     */
    public record Motion(List<Position> path, Area area) {
        public Motion {
            path = List.copyOf(path);
        }
    }

    /**
     * The search at one place: which place ({@code control} -1 for the path, else the index of its control offset), the
     * motion (its index in the search's list) and the whole-pixel offset from its path with the best signal-to-noise,
     * and the frames with data there.
     */
    public record Probe(int control, int motion, double dx, double dy, double snr, int frames) { }

    /**
     * The best signal-to-noise over the motions at each searched place, as a grid of the positions in the middle frame
     * of the path relative to the first motion's position there: cell (i, j) is the offset ({@code minDx + i},
     * {@code minDy + j}); NaN where nothing was searched.
     */
    public record SignalMap(int minDx, int minDy, int width, int height, float[] snr) {
        /** The value at an offset, NaN outside the grid or where nothing was searched. */
        public float at(int dx, int dy) {
            int i = dx - minDx, j = dy - minDy;
            return i < 0 || j < 0 || i >= width || j >= height ? Float.NaN : snr[j * width + i];
        }

        /**
         * The highest value farther than {@code radius} pixels from an offset, NaN when nothing was searched there: the
         * best other peak of the same search, which says what noise reaches with about as many tries when no control
         * place fits beside a searched region that fills the frames.
         */
        public double peakAway(double dx, double dy, double radius) {
            double best = Double.NaN;
            for (int j = 0; j < height; j++) for (int i = 0; i < width; i++) {
                float v = snr[j * width + i];
                if (Float.isNaN(v) || Math.hypot(minDx + i - dx, minDy + j - dy) <= radius) continue;
                if (Double.isNaN(best) || v > best) best = v;
            }
            return best;
        }
    }

    /**
     * The search on the path and at the control places, with the path's {@link SignalMap} (null when the searched
     * places are too many to keep one). A control place without usable pixels has no probe: each probe names its
     * control offset. The path's probe is null when no offset could be scored.
     */
    public record Result(Probe path, List<Probe> controls, SignalMap map) {
        /** The highest control signal-to-noise, or NaN without controls. */
        public double controlMax() {
            return controls.stream().mapToDouble(Probe::snr).max().orElse(Double.NaN);
        }
    }

    /** The side, in pixels of the first frame, of the pieces the searched area is prepared in. */
    static final int PIECE = 256;
    /** Most cells kept in a {@link SignalMap}. */
    static final int MAP_CELLS = 16_000_000;

    /**
     * Searches the frames along one path, at the offsets within {@code radius} of it, and along the same path moved by
     * {@code controlOffsets}: {@link #search(FrameSource, List, double, List, List, double)} with one motion and a circle.
     */
    public static Result search(FrameSource frames, List<Position> predictions, double radius, double fwhm,
                                List<double[]> controlOffsets, List<int[]> excluded, double cloudSpread) throws IOException {
        return search(frames, List.of(new Motion(predictions, Area.circle(radius))), fwhm, controlOffsets, excluded, cloudSpread);
    }

    /**
     * Searches the frames along each motion's path at the offsets of its area, and the same at the control places, the
     * paths moved by {@code controlOffsets} (pixels, as {dx, dy} pairs), so that every control place is searched with
     * exactly the same offsets and motions as the path. The searched places are prepared in pieces of about
     * {@value #PIECE} px, each a faint-mover tile of its own; as many pieces as fit the memory budget (a quarter of the
     * heap) are cut from each frame as it is read, so the frames are read once when the cut-outs fit, and once per
     * batch of pieces when they do not. Cancelled through {@link CancellationScope}.
     *
     * @param motions the motions to follow: their paths list the same frames, at least three, since the median sky of
     *                fewer would keep the object
     * @param fwhm the stars' width, pixels
     * @param excluded areas left out, as {x, y, width, height} in frame pixels
     * @param cloudSpread the frames' transparency spread above which clouds are allowed for, as the faint-mover search's
     *                    {@link io.github.ppissias.jtransient.config.DetectionConfig#faintMoverCloudSpread}
     * @throws IllegalArgumentException with fewer than three frames on the paths, or paths of different frames
     * @throws IOException when the source cannot give a frame
     */
    public static Result search(FrameSource frames, List<Motion> motions, double fwhm, List<double[]> controlOffsets,
                                List<int[]> excluded, double cloudSpread) throws IOException {
        return search(frames, motions, fwhm, controlOffsets, excluded, cloudSpread,
                Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 4), PIECE);
    }

    /** As the public search, with the cut-outs of one batch limited to {@code budgetBytes} and pieces of {@code pieceSize} px. */
    static Result search(FrameSource frames, List<Motion> motions, double fwhm, List<double[]> controlOffsets,
                         List<int[]> excluded, double cloudSpread, long budgetBytes, int pieceSize) throws IOException {
        if (motions.isEmpty()) throw new IllegalArgumentException("A path search needs a motion to follow.");
        List<Position> first = motions.get(0).path();
        int n = first.size();
        if (n < 3) throw new IllegalArgumentException("A path search needs at least three frames on the path.");
        for (Motion m : motions) {
            if (m.path().size() != n) throw new IllegalArgumentException("The motions' paths must list the same frames.");
            for (int k = 0; k < n; k++) {
                if (m.path().get(k).frame() != first.get(k).frame()) throw new IllegalArgumentException("The motions' paths must list the same frames.");
            }
        }
        List<double[]> shifts = new ArrayList<>();
        shifts.add(new double[]{0, 0});
        shifts.addAll(controlOffsets);
        float[] kernel = FaintStreakSearch.kernel(fwhm / 2.3548);
        int margin = kernel.length + FaintMoverSearch.FILL_GROW;
        int places = shifts.size(), motionCount = motions.size(), mid = n / 2;

        // Per place and motion, the path's whole-pixel positions; an offset adds to every frame's position.
        int[][][] baseX = new int[places][motionCount][n], baseY = new int[places][motionCount][n];
        for (int p = 0; p < places; p++) for (int m = 0; m < motionCount; m++) for (int k = 0; k < n; k++) {
            Position q = motions.get(m).path().get(k);
            baseX[p][m][k] = (int) Math.round(q.x() + shifts.get(p)[0]);
            baseY[p][m][k] = (int) Math.round(q.y() + shifts.get(p)[1]);
        }
        // The pieces: a grid over the searched positions in the first frame (at the path's place), started at their corner.
        int anchorX0 = Integer.MAX_VALUE, anchorY0 = Integer.MAX_VALUE, anchorX1 = Integer.MIN_VALUE, anchorY1 = Integer.MIN_VALUE;
        for (int m = 0; m < motionCount; m++) {
            int[] b = motions.get(m).area().bounds();
            if (b[0] > b[2] || b[1] > b[3]) continue;
            anchorX0 = Math.min(anchorX0, baseX[0][m][0] + b[0]); anchorY0 = Math.min(anchorY0, baseY[0][m][0] + b[1]);
            anchorX1 = Math.max(anchorX1, baseX[0][m][0] + b[2]); anchorY1 = Math.max(anchorY1, baseY[0][m][0] + b[3]);
        }
        List<Piece> pieces = new ArrayList<>();
        for (int y = anchorY0; y <= anchorY1; y += pieceSize) for (int x = anchorX0; x <= anchorX1; x += pieceSize) {
            Piece piece = Piece.of(motions, baseX[0], baseY[0], x, y, Math.min(x + pieceSize - 1, anchorX1), Math.min(y + pieceSize - 1, anchorY1));
            if (piece != null) pieces.add(piece);
        }
        if (pieces.isEmpty()) return new Result(null, List.of(), null);
        // One job per place and piece, with its cut-out: the piece's positions over all frames, with the noise reach and the margin.
        List<Job> jobs = new ArrayList<>();
        for (int p = 0; p < places; p++) for (Piece piece : pieces) jobs.add(Job.of(p, piece, baseX[p], baseY[p], n, NOISE_REACH + margin));
        // The signal map over the positions in the middle frame, relative to the first motion's.
        SignalMap map = signalMap(motions, baseX[0], baseY[0], mid);

        FrameTransparency.Reference reference = transparencyReference(frames, first, fwhm);
        double[] transparency = null;
        Probe[] best = new Probe[places];
        int next = 0;
        while (next < jobs.size()) {
            // A batch: the next jobs whose cut-outs fit the budget together (at least one).
            int end = next;
            long bytes = 0;
            while (end < jobs.size() && (end == next || bytes + jobs.get(end).bytes(n) <= budgetBytes)) bytes += jobs.get(end++).bytes(n);
            short[][][][] cuts = new short[end - next][n][][];
            boolean measure = transparency == null;
            if (measure) transparency = new double[n];
            for (int k = 0; k < n; k++) {
                CancellationScope.check();
                short[][] pixels = frames.frame(first.get(k).frame());
                if (measure) transparency[k] = reference == null ? Double.NaN : reference.of(pixels);
                for (int j = next; j < end; j++) cuts[j - next][k] = crop(pixels, jobs.get(j).region(), excluded);
            }
            for (int j = next; j < end; j++) {
                Job job = jobs.get(j);
                Probe probe = probe(cuts[j - next], transparency, job, job.place() - 1, motions, baseX[job.place()], baseY[job.place()], fwhm, margin,
                        cloudSpread, job.place() == 0 ? map : null, mid, baseX[0][0][mid], baseY[0][0][mid]);
                cuts[j - next] = null;
                if (probe != null && (best[job.place()] == null || probe.snr() > best[job.place()].snr())) best[job.place()] = probe;
            }
            next = end;
        }
        List<Probe> controls = new ArrayList<>();
        for (int p = 1; p < places; p++) if (best[p] != null) controls.add(best[p]);
        return new Result(best[0], controls, map);
    }

    /**
     * A piece: the searched positions in the first frame within a box, given per motion as the box of offsets that
     * lead into it, {minDx, minDy, maxDx, maxDy} (null where none of the motion's offsets do).
     */
    private record Piece(int[][] offsetBoxes) {
        static Piece of(List<Motion> motions, int[][] baseX, int[][] baseY, int x0, int y0, int x1, int y1) {
            int[][] boxes = new int[motions.size()][];
            boolean any = false;
            for (int m = 0; m < motions.size(); m++) {
                Area area = motions.get(m).area();
                int[] b = area.bounds();
                int dx0 = Math.max(b[0], x0 - baseX[m][0]), dx1 = Math.min(b[2], x1 - baseX[m][0]);
                int dy0 = Math.max(b[1], y0 - baseY[m][0]), dy1 = Math.min(b[3], y1 - baseY[m][0]);
                int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
                for (int dy = dy0; dy <= dy1; dy++) for (int dx = dx0; dx <= dx1; dx++) {
                    if (!area.contains(dx, dy)) continue;
                    minX = Math.min(minX, dx); maxX = Math.max(maxX, dx);
                    minY = Math.min(minY, dy); maxY = Math.max(maxY, dy);
                }
                if (minX <= maxX) {
                    // The box lies within the piece's own range, so each offset belongs to one piece only.
                    boxes[m] = new int[]{minX, minY, maxX, maxY};
                    any = true;
                }
            }
            return any ? new Piece(boxes) : null;
        }
    }

    /** One place's piece and its cut-out {x, y, width, height} in frame pixels. */
    private record Job(int place, Piece piece, int[] region) {
        static Job of(int place, Piece piece, int[][] baseX, int[][] baseY, int frames, int reach) {
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
            for (int m = 0; m < piece.offsetBoxes().length; m++) {
                int[] box = piece.offsetBoxes()[m];
                if (box == null) continue;
                for (int k = 0; k < frames; k++) {
                    minX = Math.min(minX, baseX[m][k] + box[0]); maxX = Math.max(maxX, baseX[m][k] + box[2]);
                    minY = Math.min(minY, baseY[m][k] + box[1]); maxY = Math.max(maxY, baseY[m][k] + box[3]);
                }
            }
            int x0 = minX - reach, y0 = minY - reach;
            return new Job(place, piece, new int[]{x0, y0, maxX + reach - x0 + 1, maxY + reach - y0 + 1});
        }

        long bytes(int frames) {
            return 2L * region[2] * region[3] * frames;
        }
    }

    /** An empty signal map over all motions' offsets, or null when it would have more than {@value #MAP_CELLS} cells. */
    private static SignalMap signalMap(List<Motion> motions, int[][] baseX, int[][] baseY, int mid) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for (int m = 0; m < motions.size(); m++) {
            int[] b = motions.get(m).area().bounds();
            if (b[0] > b[2] || b[1] > b[3]) continue;
            int ox = baseX[m][mid] - baseX[0][mid], oy = baseY[m][mid] - baseY[0][mid];
            minX = Math.min(minX, ox + b[0]); maxX = Math.max(maxX, ox + b[2]);
            minY = Math.min(minY, oy + b[1]); maxY = Math.max(maxY, oy + b[3]);
        }
        if (minX > maxX) return null;
        long cells = (long) (maxX - minX + 1) * (maxY - minY + 1);
        if (cells > MAP_CELLS) return null;
        float[] snr = new float[(int) cells];
        Arrays.fill(snr, Float.NaN);
        return new SignalMap(minX, minY, maxX - minX + 1, maxY - minY + 1, snr);
    }

    /**
     * One place's piece: its cut-outs prepared as a faint-mover tile, then, for each motion, the best path score over
     * the offsets of the piece in its area, written into the map when one is given; null when no offset has three
     * frames with data.
     */
    private static Probe probe(short[][][] cut, double[] transparency, Job job, int control, List<Motion> motions, int[][] baseX, int[][] baseY,
                               double fwhm, int margin, double cloudSpread, SignalMap map, int mid, int mapX, int mapY) {
        int n = cut.length, height = cut[0].length, width = cut[0][0].length;
        int[] region = job.region();
        FaintMoverSearch.Input input = new FaintMoverSearch.Input();
        List<ImageFrame> frames = new ArrayList<>(n);
        for (int k = 0; k < n; k++) frames.add(new ImageFrame(k, "", cut[k], 0L, 0L));
        input.frames = frames;
        input.masterStack = new short[height][width];
        input.starReference = new short[height][width];
        medianAndMinimum(cut, input.masterStack, input.starReference);
        input.transparency = transparency;
        input.transparencyMeasured = true;
        input.cloudCorrection = FaintMoverSearch.cloudCorrection(FaintMoverSearch.transparencySpread(transparency), cloudSpread);
        FaintMoverSearch.Plan plan = FaintMoverSearch.regionPlan(input, fwhm, margin);
        int w = width - 2 * margin, h = height - 2 * margin;
        FaintMoverSearch.PreparedTile tile = FaintMoverSearch.prepareTile(plan, margin, margin, w, h, null, true);
        float[][] residuals = tile.residuals();
        boolean[] bad = tile.bad();
        boolean[] outside = tile.outside();

        Probe best = null;
        for (int m = 0; m < motions.size(); m++) {
            int[] box = job.piece().offsetBoxes()[m];
            if (box == null) continue;
            CancellationScope.check();
            // Each frame's position on the motion's path in the cut-out, and relative to the first frame.
            int[] px = new int[n], py = new int[n], sx = new int[n], sy = new int[n];
            for (int k = 0; k < n; k++) {
                px[k] = baseX[m][k] - region[0];
                py[k] = baseY[m][k] - region[1];
                sx[k] = px[k] - px[0];
                sy[k] = py[k] - py[0];
            }
            double noise = noise(residuals, outside, bad, width, height, margin, sx, sy);
            if (!(noise > 0)) continue;
            Area area = motions.get(m).area();
            int mapShiftX = baseX[m][mid] - mapX, mapShiftY = baseY[m][mid] - mapY;
            for (int dy = box[1]; dy <= box[3]; dy++) for (int dx = box[0]; dx <= box[2]; dx++) {
                if (!area.contains(dx, dy)) continue;
                int x = px[0] + dx, y = py[0] + dy;
                int used = 0;
                for (int k = 0; k < n; k++) {
                    int i = (y + sy[k]) * width + x + sx[k];
                    if (!bad[i]) used++;
                }
                if (used < 3) continue;
                // The faint-mover few-frame check takes tile coordinates: the cut-out less the margin.
                double score = FaintMoverSearch.frameLimitedScore(plan, residuals, bad, tile.streakMasks(), width,
                        x - margin, y - margin, sx, sy, noise);
                if (map != null) {
                    int i = dx + mapShiftX - map.minDx(), j = dy + mapShiftY - map.minDy();
                    float old = map.snr()[j * map.width() + i];
                    if (Float.isNaN(old) || score > old) map.snr()[j * map.width() + i] = (float) score;
                }
                if (best == null || score > best.snr()) best = new Probe(control, m, dx, dy, score, used);
            }
        }
        return best;
    }

    /**
     * The robust spread of the path shape's stack over the region, on the faint-mover search's scale: at evenly spread
     * positions whose first frame lies outside the masks, the sum over the frames over the root of the frames with data
     * times all frames (paths with fewer than half the frames on data left out), as {@link FaintMoverSearch#stackNoise}.
     */
    private static double noise(float[][] residuals, boolean[] outside, boolean[] bad, int width, int height, int margin,
                                int[] sx, int[] sy) {
        int n = residuals.length;
        int minSx = 0, maxSx = 0, minSy = 0, maxSy = 0;
        for (int k = 0; k < n; k++) {
            minSx = Math.min(minSx, sx[k]); maxSx = Math.max(maxSx, sx[k]);
            minSy = Math.min(minSy, sy[k]); maxSy = Math.max(maxSy, sy[k]);
        }
        int x0 = margin - minSx, x1 = width - margin - maxSx, y0 = margin - minSy, y1 = height - margin - maxSy;
        if (x1 <= x0 || y1 <= y0) return 0;
        long positions = (long) (x1 - x0) * (y1 - y0);
        int stride = (int) Math.max(1, positions / NOISE_SAMPLES);
        float[] sample = new float[(int) Math.min(NOISE_SAMPLES + 1, positions)];
        int count = 0;
        for (long j = 0; j < positions && count < sample.length; j += stride) {
            int x = x0 + (int) (j % (x1 - x0)), y = y0 + (int) (j / (x1 - x0));
            if (bad[y * width + x]) continue;
            float sum = 0f;
            int valid = 0;
            for (int k = 0; k < n; k++) {
                int i = (y + sy[k]) * width + x + sx[k];
                if (!outside[i]) valid++;
                sum += residuals[k][i];
            }
            if (2 * valid >= n) sample[count++] = (float) (sum / Math.sqrt((double) valid * n));
        }
        return count >= MIN_NOISE_SAMPLES ? FaintMoverSearch.centreAndSpread(sample, count)[1] : 0;
    }

    /** Per pixel, the median and the minimum of the cut-outs' data (fill where no frame has data). */
    private static void medianAndMinimum(short[][][] cut, short[][] median, short[][] minimum) {
        int n = cut.length, height = median.length, width = median[0].length;
        short[] values = new short[n];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int m = 0;
            for (short[][] frame : cut) {
                short v = frame[y][x];
                if (v > DataArea.FILL_THRESHOLD) values[m++] = v;
            }
            if (m == 0) {
                median[y][x] = Short.MIN_VALUE;
                minimum[y][x] = Short.MIN_VALUE;
                continue;
            }
            Arrays.sort(values, 0, m);
            median[y][x] = m % 2 == 1 ? values[m / 2] : (short) ((values[m / 2 - 1] + values[m / 2]) / 2);
            minimum[y][x] = values[0];
        }
    }

    /**
     * The stars the frames' transparency is measured on: those of the per-pixel median of up to
     * {@value #REFERENCE_FRAMES} frames spread over the path. Null when the median has too few stars; the frames then
     * count as equally transparent.
     */
    private static FrameTransparency.Reference transparencyReference(FrameSource source, List<Position> predictions,
                                                                     double fwhm) throws IOException {
        int n = predictions.size();
        int m = Math.min(REFERENCE_FRAMES, n);
        short[][][] frames = new short[m][][];
        for (int i = 0; i < m; i++) {
            CancellationScope.check();
            int k = m == 1 ? 0 : (int) Math.round((double) i * (n - 1) / (m - 1));
            frames[i] = source.frame(predictions.get(k).frame());
        }
        int height = frames[0].length, width = frames[0][0].length;
        short[][] median = new short[height][width];
        short[] values = new short[m];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                for (int i = 0; i < m; i++) values[i] = y < frames[i].length && x < frames[i][y].length ? frames[i][y][x] : Short.MIN_VALUE;
                Arrays.sort(values);
                median[y][x] = values[m / 2];
            }
        }
        return FrameTransparency.reference(median, null, fwhm);
    }

    /**
     * The frame's pixels in a region: fill (the lowest value) outside the frame, within {@value #BORDER} px of its
     * border, in its registration fill, or in an excluded area ({x, y, width, height}).
     */
    private static short[][] crop(short[][] pixels, int[] r, List<int[]> excluded) {
        short[][] out = new short[r[3]][r[2]];
        int height = pixels.length, width = pixels[0].length;
        for (int y = 0; y < r[3]; y++) for (int x = 0; x < r[2]; x++) {
            int fx = r[0] + x, fy = r[1] + y;
            short v = Short.MIN_VALUE;
            boolean masked = fx < BORDER || fy < BORDER || fx >= width - BORDER || fy >= height - BORDER;
            for (int[] e : excluded) masked |= fx >= e[0] && fy >= e[1] && fx < e[0] + e[2] && fy < e[1] + e[3];
            if (!masked) v = pixels[fy][fx];
            out[y][x] = v;
        }
        return out;
    }
}
