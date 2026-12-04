package io.sriders.app;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import java.text.NumberFormat;
import java.util.List;

/** A distance-based profile drawn from the actual elevation samples in a track. */
final class ElevationProfileView extends View {
    private static final double EARTH_RADIUS_METERS = 6371008.8;
    private final Ui ui;
    private final List<LocalLibrary.Point> points;
    private final double[] distances;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path ridge = new Path();
    private final Path fill = new Path();
    private final NumberFormat number;
    private double minimum = Double.POSITIVE_INFINITY;
    private double maximum = Double.NEGATIVE_INFINITY;
    private double total;
    private int peak = -1;
    private int count;
    private int focused = -1;
    private float left, right, top, bottom;
    private float touchX = Float.NaN;
    private double axisMin, axisMax;

    ElevationProfileView(Ui ui, LocalLibrary.Entry entry) {
        super(ui.context);
        this.ui = ui;
        points = entry.points;
        distances = new double[points.size()];
        number = NumberFormat.getNumberInstance(getResources().getConfiguration().getLocales().get(0));
        measureRoute(entry.distanceMeters);
        setBackground(ui.background(ui.card, ui.line, 8));
        setClipToOutline(true);
        setFocusable(true);
        setClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (available()) setContentDescription(getContext().getString(R.string.elevation_profile_accessible,
                height(minimum), height(maximum), distance(total), distance(distances[peak])));
    }

    boolean available() {
        return count >= 2 && total > 0;
    }

    private void measureRoute(double knownDistance) {
        for (int i = 0; i < points.size(); i++) {
            LocalLibrary.Point point = points.get(i);
            if (i > 0 && !point.segmentStart) total += distanceBetween(points.get(i - 1), point);
            distances[i] = total;
            if (Double.isFinite(point.elevationMeters)) {
                count++;
                minimum = Math.min(minimum, point.elevationMeters);
                if (point.elevationMeters > maximum) {
                    maximum = point.elevationMeters;
                    peak = i;
                }
            }
        }
        if (total > 0 && Double.isFinite(knownDistance) && knownDistance > 0) {
            double ratio = knownDistance / total;
            for (int i = 0; i < distances.length; i++) distances[i] *= ratio;
            total = knownDistance;
        }
    }

    private static double distanceBetween(LocalLibrary.Point a, LocalLibrary.Point b) {
        double latitude = Math.toRadians(b.latitude - a.latitude);
        double longitude = Math.toRadians(Math.IEEEremainder(b.longitude - a.longitude, 360));
        double sinLatitude = Math.sin(latitude / 2);
        double sinLongitude = Math.sin(longitude / 2);
        double haversine = sinLatitude * sinLatitude + Math.cos(Math.toRadians(a.latitude))
                * Math.cos(Math.toRadians(b.latitude)) * sinLongitude * sinLongitude;
        return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(Math.max(0, Math.min(1, haversine))));
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (!available()) return;
        double padding = Math.max(2, (maximum - minimum) * .12);
        axisMin = Math.floor(minimum - padding);
        axisMax = Math.ceil(maximum + padding);
        paint.setTextSize(textSize());
        left = ui.dp(14) + Math.max(paint.measureText(height(axisMin)), paint.measureText(height(axisMax)));
        right = Math.max(left + 1, width - ui.dp(12));
        top = ui.dp(14) + paint.getTextSize() / 2;
        bottom = Math.max(top + 1, height - ui.dp(12) - paint.getTextSize());
        ridge.reset();
        fill.reset();
        boolean connected = false;
        float lastX = 0;
        for (int i = 0; i < points.size(); i++) {
            LocalLibrary.Point point = points.get(i);
            if (point.segmentStart || !Double.isFinite(point.elevationMeters)) {
                if (connected) closeFill(lastX);
                connected = false;
            }
            if (!Double.isFinite(point.elevationMeters)) continue;
            float x = x(i);
            float y = y(i);
            if (connected) {
                ridge.lineTo(x, y);
                fill.lineTo(x, y);
            } else {
                ridge.moveTo(x, y);
                fill.moveTo(x, bottom);
                fill.lineTo(x, y);
            }
            connected = true;
            lastX = x;
        }
        if (connected) closeFill(lastX);
    }

    private void closeFill(float x) {
        fill.lineTo(x, bottom);
        fill.close();
    }

    private float x(int i) {
        return left + (float) (distances[i] / total) * (right - left);
    }

    private float y(int i) {
        return bottom - (float) ((points.get(i).elevationMeters - axisMin) / (axisMax - axisMin)) * (bottom - top);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!available() || right <= left || bottom <= top) return;
        paint.setStrokeWidth(Math.max(1, ui.dp(1)));
        paint.setColor(ui.line);
        for (int i = 0; i <= 3; i++) {
            float y = top + (bottom - top) * i / 3;
            canvas.drawLine(left, y, right, y, paint);
        }
        canvas.drawLine(left, top, left, bottom, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(ui.dark ? 0x66e8bc5c : 0x558a650e);
        canvas.drawPath(fill, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(ui.dp(2));
        paint.setColor(ui.dark ? 0xffffce66 : 0xff775207);
        canvas.drawPath(ridge, paint);
        paint.setStyle(Paint.Style.FILL);
        marker(canvas, 0, false);
        marker(canvas, points.size() - 1, true);
        drawPeak(canvas);
        drawLabels(canvas);
        if (focused >= 0) drawFocus(canvas);
    }

    private void marker(Canvas canvas, int index, boolean finish) {
        if (!Double.isFinite(points.get(index).elevationMeters)) return;
        float x = x(index);
        float y = y(index);
        paint.setColor(ui.card);
        canvas.drawCircle(x, y, ui.dp(5), paint);
        paint.setColor(ui.accent);
        if (finish) canvas.drawRect(x - ui.dp(3), y - ui.dp(3), x + ui.dp(3), y + ui.dp(3), paint);
        else canvas.drawCircle(x, y, ui.dp(3), paint);
    }

    private void drawPeak(Canvas canvas) {
        float x = x(peak);
        float y = y(peak);
        if (peak == 0 || peak == points.size() - 1) y -= ui.dp(8);
        Path triangle = new Path();
        triangle.moveTo(x, y - ui.dp(7));
        triangle.lineTo(x - ui.dp(5), y + ui.dp(2));
        triangle.lineTo(x + ui.dp(5), y + ui.dp(2));
        triangle.close();
        paint.setColor(ui.dark ? 0xffffce66 : 0xff775207);
        canvas.drawPath(triangle, paint);
    }

    private void drawLabels(Canvas canvas) {
        paint.setColor(ui.muted);
        paint.setTextSize(textSize());
        paint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(height(axisMax), left - ui.dp(6), top + paint.getTextSize() / 3, paint);
        canvas.drawText(height(axisMin), left - ui.dp(6), bottom, paint);
        float baseline = getHeight() - ui.dp(8);
        canvas.drawText(distance(total), right, baseline, paint);
        paint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(distance(0), left, baseline, paint);
    }

    private void drawFocus(Canvas canvas) {
        float x = x(focused);
        float y = y(focused);
        paint.setColor(ui.text);
        paint.setStrokeWidth(ui.dp(1));
        canvas.drawLine(x, top, x, bottom, paint);
        canvas.drawCircle(x, y, ui.dp(3), paint);
        String value = getContext().getString(R.string.elevation_sample, height(points.get(focused).elevationMeters),
                distance(distances[focused]));
        float labelWidth = paint.measureText(value) + ui.dp(10);
        if (labelWidth >= getWidth() - ui.dp(12)) return;
        float labelX = Math.max(ui.dp(6), Math.min(x - labelWidth / 2, getWidth() - labelWidth - ui.dp(6)));
        paint.setColor(ui.surface);
        canvas.drawRoundRect(labelX, ui.dp(4), labelX + labelWidth, ui.dp(10) + paint.getTextSize(), ui.dp(4), ui.dp(4), paint);
        paint.setColor(ui.text);
        canvas.drawText(value, labelX + ui.dp(5), ui.dp(5) + paint.getTextSize(), paint);
    }

    private float textSize() {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11, getResources().getDisplayMetrics());
    }

    private String height(double meters) {
        number.setMaximumFractionDigits(0);
        return getContext().getString(R.string.value_m, number.format(meters));
    }

    private String distance(double meters) {
        if (total < 1000) return height(meters);
        number.setMaximumFractionDigits(1);
        return getContext().getString(R.string.value_km, number.format(meters / 1000));
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_UP) touchX = event.getX();
        return super.onTouchEvent(event);
    }

    @Override public boolean performClick() {
        super.performClick();
        if (!available()) return false;
        int selected = peak;
        if (Float.isFinite(touchX)) {
            for (int i = 0; i < points.size(); i++) {
                if (Double.isFinite(points.get(i).elevationMeters) && Math.abs(x(i) - touchX) < Math.abs(x(selected) - touchX)) {
                    selected = i;
                }
            }
        }
        touchX = Float.NaN;
        select(selected);
        return true;
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!available() || (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT)) {
            return super.onKeyDown(keyCode, event);
        }
        int direction = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
        int start = focused < 0 ? peak : focused + direction;
        for (int i = start; i >= 0 && i < points.size(); i += direction) {
            if (Double.isFinite(points.get(i).elevationMeters)) {
                select(i);
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void select(int point) {
        focused = point;
        String value = getContext().getString(R.string.elevation_sample, height(points.get(point).elevationMeters),
                distance(distances[point]));
        announceForAccessibility(value);
        invalidate();
    }
}
