package io.sriders.app;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.TextView;
import java.util.List;

/** Fixed offline route preview while the cycling basemap loads or is unavailable. */
final class RoutePreviewView extends View {
    // EPSG:3857 bounds of the bundled Valsaín image. https://proj.org/operations/projections/webmerc.html
    private static final double WORLD_METERS = 2 * Math.PI * 6378137;
    private static final double WEST = .5 - 452482 / WORLD_METERS;
    private static final double EAST = .5 - 442082 / WORLD_METERS;
    private static final double NORTH = .5 - 4996927 / WORLD_METERS;
    private static final double SOUTH = .5 - 4990327 / WORLD_METERS;
    private static final double MERCATOR_LATITUDE = 85.05112878;

    private final Ui ui;
    private final TextView label;
    private final List<LocalLibrary.Point> points;
    private final Drawable terrain;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path track = new Path();
    private final double[] x;
    private final double[] y;
    private final boolean canUseMercator;
    private double minX = Double.POSITIVE_INFINITY;
    private double minY = Double.POSITIVE_INFINITY;
    private double maxX = Double.NEGATIVE_INFINITY;
    private double maxY = Double.NEGATIVE_INFINITY;
    private double scale;
    private double north;
    private double west;
    private double scaleY;
    private float startX, startY, endX, endY;

    RoutePreviewView(Ui ui, LocalLibrary.Entry entry, TextView label) {
        super(ui.context);
        this.ui = ui;
        this.label = label;
        points = entry.points;
        x = new double[points.size()];
        y = new double[points.size()];
        canUseMercator = canProject(entry);
        project(entry);
        terrain = canUseMercator && hasTerrain(entry) ? getContext().getDrawable(R.drawable.terrain_valsain) : null;
        setBackground(ui.background(ui.card, ui.line, 8));
        setClipToOutline(true);
        setContentDescription(getContext().getText(R.string.route_preview_desc));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    private static boolean canProject(LocalLibrary.Entry entry) {
        if (entry.minLatitude < -MERCATOR_LATITUDE || entry.maxLatitude > MERCATOR_LATITUDE) return false;
        for (LocalLibrary.Point point : entry.points) {
            if (Math.abs(point.latitude) > MERCATOR_LATITUDE) return false;
        }
        return true;
    }

    private static double tileY(double latitude) {
        return .5 - Math.log(Math.tan(Math.PI / 4 + Math.toRadians(latitude) / 2)) / (2 * Math.PI);
    }

    private void project(LocalLibrary.Entry entry) {
        if (points.isEmpty()) return;
        double longitude = points.get(0).longitude;
        double offset = .5 + longitude / 360;
        for (int i = 0; i < points.size(); i++) {
            LocalLibrary.Point point = points.get(i);
            offset += Math.IEEEremainder(point.longitude - longitude, 360) / 360;
            x[i] = offset;
            y[i] = canUseMercator ? tileY(point.latitude) : .5 - point.latitude / 360;
            minX = Math.min(minX, x[i]);
            maxX = Math.max(maxX, x[i]);
            minY = Math.min(minY, y[i]);
            maxY = Math.max(maxY, y[i]);
            longitude = point.longitude;
        }
        if (canUseMercator && Double.isFinite(entry.minLatitude) && Double.isFinite(entry.maxLatitude)) {
            minY = Math.min(minY, tileY(entry.maxLatitude));
            maxY = Math.max(maxY, tileY(entry.minLatitude));
        }
        if (Double.isFinite(entry.minLongitude) && entry.maxLongitude - entry.minLongitude <= 180) {
            double rawMin = .5 + entry.minLongitude / 360;
            double rawMax = .5 + entry.maxLongitude / 360;
            double wrap = Math.rint((minX + maxX - rawMin - rawMax) / 2);
            minX = Math.min(minX, rawMin + wrap);
            maxX = Math.max(maxX, rawMax + wrap);
        }
    }

    private boolean hasTerrain(LocalLibrary.Entry entry) {
        boolean fullBounds = Double.isFinite(entry.minLatitude) && Double.isFinite(entry.maxLatitude)
                && Double.isFinite(entry.minLongitude) && Double.isFinite(entry.maxLongitude);
        return (fullBounds || points.size() == entry.pointCount)
                && minX >= WEST && maxX <= EAST && minY >= NORTH && maxY <= SOUTH;
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        setOffline();
    }

    private void setOffline() {
        if (terrain != null) {
            float resize = Math.min(getWidth() / 720f, getHeight() / 457f);
            int width = Math.round(720 * resize);
            int height = Math.round(457 * resize);
            int left = (getWidth() - width) / 2;
            int top = (getHeight() - height) / 2;
            terrain.setBounds(left, top, left + width, top + height);
            scale = width / (EAST - WEST);
            scaleY = height / (SOUTH - NORTH);
            west = WEST - left / Math.max(scale, 1);
            north = NORTH - top / Math.max(scaleY, 1);
        } else {
            scale = scaleY = fitScale();
            west = (minX + maxX - getWidth() / scale) / 2;
            north = (minY + maxY - getHeight() / scale) / 2;
        }
        layOutTrack();
        label.setText(terrain == null ? getContext().getText(R.string.route_map_offline)
                : getContext().getString(R.string.route_map_offline_terrain, getContext().getText(R.string.terrain_credit)));
        invalidate();
    }

    private double fitScale() {
        return Math.max(1, Math.min(Math.max(1, getWidth() - ui.dp(32)) / Math.max(maxX - minX, 1e-8),
                Math.max(1, getHeight() - ui.dp(32)) / Math.max(maxY - minY, 1e-8)));
    }

    private void layOutTrack() {
        track.reset();
        for (int i = 0; i < points.size(); i++) {
            float px = (float) ((x[i] - west) * scale);
            float py = (float) ((y[i] - north) * scaleY);
            if (i == 0 || points.get(i).segmentStart) track.moveTo(px, py);
            else track.lineTo(px, py);
            if (i == 0) {
                startX = px;
                startY = py;
            }
            endX = px;
            endY = py;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (terrain != null) {
            terrain.draw(canvas);
        } else {
            paint.setColor(ui.line);
            paint.setStrokeWidth(Math.max(1, ui.dp(1)));
            for (int i = 1; i < 5; i++) {
                float row = getHeight() * i / 5f;
                float column = getWidth() * i / 5f;
                canvas.drawLine(0, row, getWidth(), row, paint);
                canvas.drawLine(column, 0, column, getHeight(), paint);
            }
        }
        if (points.isEmpty()) return;
        boolean basemap = terrain != null;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        if (basemap) {
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(ui.dp(6));
            canvas.drawPath(track, paint);
        }
        int trackColor = basemap ? 0xff195c48 : ui.accent;
        paint.setColor(trackColor);
        paint.setStrokeWidth(ui.dp(3));
        canvas.drawPath(track, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(basemap ? Color.WHITE : ui.card);
        canvas.drawCircle(endX, endY, ui.dp(5), paint);
        canvas.drawCircle(startX, startY, ui.dp(5), paint);
        paint.setColor(trackColor);
        canvas.drawCircle(endX, endY, ui.dp(3), paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(ui.dp(2));
        canvas.drawCircle(startX, startY, ui.dp(3), paint);
        paint.setStyle(Paint.Style.FILL);
    }

}
