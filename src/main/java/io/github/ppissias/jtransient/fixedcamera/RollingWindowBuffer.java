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

import java.util.ArrayList;
import java.util.List;

/**
 * Rolling frame buffer of the fixed-camera detector: keeps pending target frames and a bounded
 * set of past background-grid frames, so memory does not grow with the frame cadence.
 *
 * <p>Frames are marked as grid frames when they are the first frame in a fixed time bucket of
 * {@code totalWindow / maxWindowFrames} seconds. All frames stay in the buffer while they are
 * pending targets (the forward half of the rolling window, because each needs its centred
 * median). Once processed, a non-grid frame is kept only while it is one of the last
 * {@code presenceNeighbourDistance} processed frames, for the neighbour presence test; a grid
 * frame stays while it can still serve as a past median frame for a pending target. The peak
 * count is therefore about {@code maxWindowFrames / 2} past grid frames plus the pending
 * half-window frames and a few past neighbours. At a 5 second cadence with a 180 second
 * half-window and 21 window frames, a simulation of 120 frames of 6000 x 4000 short pixels peaked
 * at 49 retained frames (2.35 GB of pixel arrays), against 73 frames in an unbounded window;
 * {@code RollingWindowBufferTest} pins the bound.</p>
 */
final class RollingWindowBuffer {
    /** One retained frame with its screening context and grid role. */
    static final class Entry {
        /** Borrowed frame descriptor. */
        final CameraFrame frame;
        /** Screening segment covering the frame. */
        final SegmentModel segment;
        /** Effective timestamp in milliseconds. */
        final long timeMillis;
        /** Scalar sky median of the frame. */
        final double skyMedian;
        /** Screening condition record, or null when unavailable. */
        final FrameCondition condition;
        /** True when the frame is retained as a past background-grid frame. */
        final boolean grid;

        /**
         * Creates an entry.
         *
         * @param frame borrowed frame
         * @param segment covering segment
         * @param timeMillis effective timestamp in milliseconds
         * @param skyMedian scalar sky median
         * @param condition condition record or null
         * @param grid whether the frame is a grid frame
         */
        Entry(CameraFrame frame, SegmentModel segment, long timeMillis, double skyMedian,
              FrameCondition condition, boolean grid) {
            this.frame = frame;
            this.segment = segment;
            this.timeMillis = timeMillis;
            this.skyMedian = skyMedian;
            this.condition = condition;
            this.grid = grid;
        }
    }

    private final List<Entry> entries = new ArrayList<>();
    private final long halfMillis;
    private final long gridPeriodMillis;
    private final int presenceNeighbourDistance;
    private int nextToProcess;
    private SegmentModel lastGridSegment;
    private long lastGridBucket = Long.MIN_VALUE;
    private boolean hasGrid;

    /**
     * Creates an empty buffer.
     *
     * @param halfWindowSeconds half-width of the rolling time window in seconds
     * @param maxWindowFrames maximum frames selected by the median window
     * @param presenceNeighbourDistance maximum frame-index distance searched by the presence test
     */
    RollingWindowBuffer(double halfWindowSeconds, int maxWindowFrames, int presenceNeighbourDistance) {
        this.halfMillis = Math.max(1L, Math.round(halfWindowSeconds * 1000.0));
        int frames = Math.max(1, maxWindowFrames);
        this.gridPeriodMillis = Math.max(1L, Math.round((2.0 * halfMillis) / frames));
        this.presenceNeighbourDistance = Math.max(0, presenceNeighbourDistance);
    }

    /**
     * Computes the half-window in milliseconds used by this buffer.
     *
     * @return half-window in milliseconds
     */
    long halfMillis() {
        return halfMillis;
    }

    /**
     * Adds a frame at the back of the buffer, marking it as a grid frame if it starts a new time
     * bucket or segment.
     *
     * @param frame borrowed frame
     * @param segment covering segment
     * @param timeMillis effective timestamp in milliseconds
     * @param skyMedian scalar sky median
     * @param condition condition record or null
     * @return the added entry
     */
    Entry add(CameraFrame frame, SegmentModel segment, long timeMillis, double skyMedian, FrameCondition condition) {
        long bucket = Math.floorDiv(timeMillis, gridPeriodMillis);
        boolean grid = !hasGrid || segment != lastGridSegment || bucket != lastGridBucket;
        if (grid) {
            hasGrid = true;
            lastGridSegment = segment;
            lastGridBucket = bucket;
        }
        Entry entry = new Entry(frame, segment, timeMillis, skyMedian, condition, grid);
        entries.add(entry);
        return entry;
    }

    /** Returns whether there is a pending target frame. */
    boolean hasPendingTarget() {
        return nextToProcess < entries.size();
    }

    /** Returns the next pending target, or null when there is none. */
    Entry nextPendingTarget() {
        return nextToProcess < entries.size() ? entries.get(nextToProcess) : null;
    }

    /** Returns the timestamp of the newest buffered frame, or Long.MIN_VALUE when empty. */
    long latestTimeMillis() {
        return entries.isEmpty() ? Long.MIN_VALUE : entries.get(entries.size() - 1).timeMillis;
    }

    /** Marks the next pending target as processed. */
    void markProcessed() {
        if (nextToProcess < entries.size()) nextToProcess++;
    }

    /**
     * Removes frames no pending target or coming target can need: processed non-grid frames outside
     * the past neighbour range, old grid frames, and frames left after the sequence is finished.
     */
    void trim() {
        if (entries.isEmpty()) return;
        boolean hasPending = nextToProcess < entries.size();
        long oldestNeededGrid;
        int earliestPendingFrame = Integer.MAX_VALUE;
        if (hasPending) {
            Entry earliestPending = entries.get(nextToProcess);
            oldestNeededGrid = earliestPending.timeMillis - halfMillis;
            earliestPendingFrame = earliestPending.frame.frameIndex;
        } else {
            long latest = entries.get(entries.size() - 1).timeMillis;
            oldestNeededGrid = latest - halfMillis;
        }
        List<Entry> kept = new ArrayList<>(entries.size());
        int removedProcessed = 0;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i >= nextToProcess) {
                kept.add(e);
                continue;
            }
            boolean keepGrid = e.grid && e.timeMillis >= oldestNeededGrid;
            boolean keepNeighbour = hasPending
                    && e.frame.frameIndex >= earliestPendingFrame - presenceNeighbourDistance;
            if (keepGrid || keepNeighbour) {
                kept.add(e);
            } else {
                removedProcessed++;
            }
        }
        entries.clear();
        entries.addAll(kept);
        nextToProcess -= removedProcessed;
    }

    /** Removes every entry after the sequence is finished. */
    void clear() {
        entries.clear();
        nextToProcess = 0;
    }

    /** Returns the number of retained frames. */
    int size() {
        return entries.size();
    }

    /** Returns a retained entry by list position. */
    Entry get(int index) {
        return entries.get(index);
    }

    /** Returns the entries in chronological order; not modified by callers. */
    List<Entry> entries() {
        return entries;
    }

    /** Returns whether a frame index is still retained. */
    boolean isRetained(int frameIndex) {
        for (Entry e : entries) {
            if (e.frame.frameIndex == frameIndex) return true;
        }
        return false;
    }

    /** Returns the retained frame indices in buffer order. */
    int[] retainedFrameIndices() {
        int[] out = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) out[i] = entries.get(i).frame.frameIndex;
        return out;
    }
}
