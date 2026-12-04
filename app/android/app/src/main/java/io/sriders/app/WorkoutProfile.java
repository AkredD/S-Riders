package io.sriders.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Expected power and timing from the structured workout file. */
final class WorkoutProfile {
    static final WorkoutProfile EMPTY = new WorkoutProfile(Collections.emptyList(), false);
    private static final int MAX_INTERVALS = 4096;

    record Interval(long seconds, double startPower, double endPower, boolean percent, boolean ramp) {
        boolean hasPower() {
            return Double.isFinite(startPower) && Double.isFinite(endPower);
        }
    }

    final List<Interval> intervals;
    final boolean complete;

    private WorkoutProfile(List<Interval> intervals, boolean complete) {
        this.intervals = Collections.unmodifiableList(new ArrayList<>(intervals));
        this.complete = complete;
    }

    static final class Builder {
        private final List<Interval> intervals = new ArrayList<>();
        private final List<Integer> fitOffsets = new ArrayList<>();
        private boolean complete = true;

        void add(long seconds, double startPower, double endPower, boolean percent, boolean ramp) {
            if (seconds <= 0 || intervals.size() == MAX_INTERVALS) complete = false;
            if (complete) intervals.add(new Interval(seconds, startPower, endPower, percent, ramp));
        }

        void beginFitStep() {
            if (fitOffsets.size() == MAX_INTERVALS) complete = false;
            if (complete) fitOffsets.add(intervals.size());
        }

        void repeatFit(long index, int count) {
            if (!complete) return;
            if (index < 0 || index >= fitOffsets.size() - 1) {
                complete = false;
                return;
            }
            repeat(fitOffsets.get((int) index), count);
        }

        void repeatLast(int size, int count) {
            if (complete) repeat(intervals.size() - size, count);
        }

        private void repeat(int start, int count) {
            int end = intervals.size();
            if (start < 0 || start >= end || count < 1) {
                complete = false;
                return;
            }
            for (int repetition = 1; repetition < count && complete; repetition++) {
                for (int i = start; i < end && complete; i++) {
                    if (intervals.size() == MAX_INTERVALS) complete = false;
                    else intervals.add(intervals.get(i));
                }
            }
        }

        void unknownDuration() {
            complete = false;
        }

        WorkoutProfile build() {
            return intervals.isEmpty() ? EMPTY : new WorkoutProfile(intervals, complete);
        }
    }
}
