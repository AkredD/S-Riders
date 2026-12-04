package io.sriders.app;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** Duration on the horizontal axis, with power curves and target bands when those are available. */
final class WorkoutProfileView extends View {
    private final Ui ui;
    private final WorkoutProfile profile;
    private final boolean compact;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path();
    private final long totalSeconds;
    private final double powerCeiling;
    private final int units;

    WorkoutProfileView(Ui ui, WorkoutProfile profile, boolean compact) {
        super(ui.context);
        this.ui = ui;
        this.profile = profile;
        this.compact = compact;
        long seconds = 0;
        double maximum = 0;
        int seenUnits = 0;
        for (WorkoutProfile.Interval interval : profile.intervals) {
            seconds += interval.seconds();
            if (interval.hasPower()) {
                maximum = Math.max(maximum, Math.max(interval.startPower(), interval.endPower()));
                seenUnits |= interval.percent() ? 1 : 2;
            }
        }
        units = seenUnits;
        totalSeconds = seconds;
        powerCeiling = Math.max(maximum, units == 1 ? 100 : 1);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    long durationSeconds() {
        return totalSeconds;
    }

    int scaleLabel() {
        if (units == 1) return R.string.workout_profile_ftp;
        if (units == 2) return R.string.workout_profile_watts;
        return R.string.workout_profile_time;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (totalSeconds == 0) return;
        float left = ui.dp(1);
        float right = getWidth() - left;
        float top = ui.dp(compact ? 2 : 7);
        float bottom = getHeight() - ui.dp(compact ? 2 : 5);
        if (right <= left || bottom <= top) return;
        paint.setColor(ui.line);
        paint.setStrokeWidth(ui.dp(1));
        if (!compact) {
            for (int line = 1; line <= 3; line++) {
                float y = top + (bottom - top) * line / 4f;
                canvas.drawLine(left, y, right, y, paint);
            }
        }

        long elapsed = 0;
        for (WorkoutProfile.Interval interval : profile.intervals) {
            float start = left + (right - left) * elapsed / totalSeconds;
            elapsed += interval.seconds();
            float end = left + (right - left) * elapsed / totalSeconds;
            if (end - start > ui.dp(3)) end -= ui.dp(1);
            boolean showPower = (units == 1 || units == 2) && interval.hasPower();
            if (showPower && !interval.ramp() && interval.startPower() != interval.endPower()) {
                double low = Math.min(interval.startPower(), interval.endPower());
                double high = Math.max(interval.startPower(), interval.endPower());
                int color = intervalColor((low + high) / 2);
                fill(canvas, start, end, bottom, height(high, top, bottom), height(high, top, bottom),
                        (color & 0x00ffffff) | 0x44000000);
                float base = height(low, top, bottom);
                fill(canvas, start, end, bottom, base, base, color);
            } else if (showPower) {
                fill(canvas, start, end, bottom, height(interval.startPower(), top, bottom),
                        height(interval.endPower(), top, bottom),
                        intervalColor((interval.startPower() + interval.endPower()) / 2));
            } else {
                float y = bottom - (bottom - top) * 0.16f;
                fill(canvas, start, end, bottom, y, y, ui.muted);
            }
        }
        paint.setColor(ui.line);
        canvas.drawLine(left, bottom, right, bottom, paint);
    }

    private float height(double power, float top, float bottom) {
        return bottom - Math.max(ui.dp(1), (float) ((bottom - top) * power / powerCeiling));
    }

    private int intervalColor(double midpoint) {
        if (units != 1) return ui.accent;
        if (midpoint < 55) return ui.dark ? 0xff88a9be : 0xff557b94;
        if (midpoint < 76) return ui.accent;
        if (midpoint < 91) return ui.dark ? 0xffcbb174 : 0xff997329;
        if (midpoint < 106) return ui.dark ? 0xffe6a079 : 0xffad5b32;
        return ui.dark ? 0xffe599a6 : 0xffab5268;
    }

    private void fill(Canvas canvas, float left, float right, float bottom, float from, float to, int color) {
        shape.rewind();
        shape.moveTo(left, bottom);
        shape.lineTo(left, from);
        shape.lineTo(right, to);
        shape.lineTo(right, bottom);
        shape.close();
        paint.setColor(color);
        canvas.drawPath(shape, paint);
    }
}
