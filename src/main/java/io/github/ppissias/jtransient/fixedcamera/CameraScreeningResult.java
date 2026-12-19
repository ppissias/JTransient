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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Result of the fixed-camera screening pass: condition timeline, segments with their learned
 * sky models, and lookup helpers used by the detection pass.
 */
public final class CameraScreeningResult {
    private final List<FrameCondition> conditions;
    private final List<SegmentModel> segments;
    private final Map<Integer, FrameCondition> conditionByFrame = new HashMap<>();
    private final Map<Integer, SegmentModel> segmentByFrame = new HashMap<>();
    /** Wall-clock screening time in milliseconds (diagnostic only). */
    public final long screeningMillis;

    /**
     * Creates a screening result.
     *
     * @param conditions per-frame condition records, in frame order
     * @param segments learned segment models, in chronological order
     * @param screeningMillis elapsed screening time in milliseconds
     */
    public CameraScreeningResult(List<FrameCondition> conditions, List<SegmentModel> segments, long screeningMillis) {
        this.conditions = Collections.unmodifiableList(new ArrayList<>(conditions));
        this.segments = Collections.unmodifiableList(new ArrayList<>(segments));
        this.screeningMillis = screeningMillis;
        for (FrameCondition c : conditions) {
            conditionByFrame.put(c.frameIndex, c);
        }
        for (SegmentModel s : segments) {
            for (int i = s.firstFrameIndex; i <= s.lastFrameIndex; i++) {
                segmentByFrame.put(i, s);
            }
        }
    }

    /**
     * Returns the per-frame condition records.
     *
     * @return unmodifiable list in frame order
     */
    public List<FrameCondition> conditions() {
        return conditions;
    }

    /**
     * Returns the learned segments.
     *
     * @return unmodifiable list in chronological order
     */
    public List<SegmentModel> segments() {
        return segments;
    }

    /**
     * Returns the condition record for a frame, or null when the frame was not screened.
     *
     * @param frameIndex frame sequence index
     * @return condition record or null
     */
    public FrameCondition conditionFor(int frameIndex) {
        return conditionByFrame.get(frameIndex);
    }

    /**
     * Returns the segment model containing a frame, or null when none covers it.
     *
     * @param frameIndex frame sequence index
     * @return segment model or null
     */
    public SegmentModel segmentFor(int frameIndex) {
        return segmentByFrame.get(frameIndex);
    }

    /**
     * Returns whether a frame carries the given condition flag.
     *
     * @param frameIndex frame sequence index
     * @param flag flag to check
     * @return true when the flag is present
     */
    public boolean hasCondition(int frameIndex, ConditionFlag flag) {
        FrameCondition c = conditionByFrame.get(frameIndex);
        return c != null && c.has(flag);
    }
}
