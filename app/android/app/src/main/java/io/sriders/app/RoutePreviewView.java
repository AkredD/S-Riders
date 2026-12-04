package io.sriders.app;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.view.View;
import java.util.List;

/** An offline track sketch and profile drawn from imported points. */
final class RoutePreviewView extends View {
    enum Mode { TRACK, ELEVATION }

    // EPSG:3857 bounds of the bundled Valsaín image. Projection: https://proj.org/operations/projections/webmerc.html
    private static final double WEB_MERCATOR_RADIUS = 6378137;
    private static final double WEST = -452482;
    private static final double EAST = -442082;
    private static final double SOUTH = 4990327;
    private static final double NORTH = 4996927;

    private final Ui ui;
    private final List<LocalLibrary.Point> points;
    private final Mode mode;
    private final Drawable terrain;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path graph = new Path();
    private final Path isolated = new Path();
    private float startX = Float.NaN;
    private float startY = Float.NaN;
    private float endX = Float.NaN;
    private float endY = Float.NaN;

    RoutePreviewView(Ui ui, List<LocalLibrary.Point> points, Mode mode, boolean covered, CharSequence description) {
        super(ui.context);
        this.ui = ui;
        this.points = points;
        this.mode = mode;
        terrain = covered ? getContext().getDrawable(R.drawable.terrain_valsain) : null;
        setBackground(ui.background(ui.card, ui.line, 8));
        setClipToOutline(true);
        setContentDescription(description);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    static boolean hasTerrain(LocalLibrary.Entry entry) {
        if (entry.points.isEmpty()) return false;
        if (Double.isFinite(entry.minLatitude) && Double.isFinite(entry.maxLatitude)
                && Double.isFinite(entry.minLongitude) && Double.isFinite(entry.maxLongitude)) {
            return worldX(entry.minLongitude) >= WEST && worldX(entry.maxLongitude) <= EAST
                    && worldY(entry.minLatitude) >= SOUTH && worldY(entry.maxLatitude) <= NORTH;
        }
        // Earlier metadata has no full bounds. Only an unsampled track can establish coverage.
        if (entry.points.size() != entry.pointCount) return false;
        for (LocalLibrary.Point point : entry.points) {
            double x = worldX(point.longitude);
            double y = worldY(point.latitude);
            if (!(x >= WEST && x <= EAST && y >= SOUTH && y <= NORTH)) return false;
        }
        return true;
    }

    private static double worldX(double longitude) {
        return WEB_MERCATOR_RADIUS * Math.toRadians(longitude);
    }

    private static double worldY(double latitude) {
        return WEB_MERCATOR_RADIUS * Math.log(Math.tan(Math.PI / 4 + Math.toRadians(latitude) / 2));
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        if (terrain == null) {
            super.onMeasure(widthSpec, heightSpec);
            return;
        }
        int width = Math.min(MeasureSpec.getSize(widthSpec), ui.dp(458));
        setMeasuredDimension(width, Math.round(width * 457f / 720));
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        graph.reset();
        isolated.reset();
        startX = Float.NaN;
        endX = Float.NaN;
        if (points.isEmpty()) return;

        double[] x = new double[points.size()];
        double[] y = new double[points.size()];
        if (terrain != null) {
            terrain.setBounds(0, 0, width, height);
            for (int i = 0; i < points.size(); i++) {
                LocalLibrary.Point point = points.get(i);
                x[i] = worldX(point.longitude);
                y[i] = worldY(point.latitude);
            }
            layOutGraph(x, y, (WEST + EAST) / 2, (SOUTH + NORTH) / 2,
                    width / (EAST - WEST), height / (NORTH - SOUTH));
            return;
        }
        project(x, y);
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < x.length; i++) {
            if (!Double.isFinite(y[i])) continue;
            minX = Math.min(minX, x[i]);
            maxX = Math.max(maxX, x[i]);
            minY = Math.min(minY, y[i]);
            maxY = Math.max(maxY, y[i]);
        }
        if (!Double.isFinite(minY)) return;

        double spanX = Math.max(maxX - minX, 1e-8);
        double spanY = Math.max(maxY - minY, mode == Mode.TRACK ? 1e-8 : 10);
        int inset = ui.dp(16);
        double scaleX = Math.max(1, width - inset * 2) / spanX;
        double scaleY = Math.max(1, height - inset * 2) / spanY;
        if (mode == Mode.TRACK) scaleX = scaleY = Math.min(scaleX, scaleY);
        layOutGraph(x, y, (minX + maxX) / 2, (minY + maxY) / 2, scaleX, scaleY);
    }

    private void layOutGraph(double[] x, double[] y, double centerX, double centerY, double scaleX, double scaleY) {
        boolean connected = false;
        for (int i = 0; i < x.length; i++) {
            if (!Double.isFinite(y[i])) {
                connected = false;
                continue;
            }
            float px = (float) (getWidth() / 2.0 + (x[i] - centerX) * scaleX);
            float py = (float) (getHeight() / 2.0 - (y[i] - centerY) * scaleY);
            if (connected && !points.get(i).segmentStart) {
                graph.lineTo(px, py);
            } else {
                graph.moveTo(px, py);
                if (i + 1 == x.length || points.get(i + 1).segmentStart || !Double.isFinite(y[i + 1])) {
                    isolated.addCircle(px, py, ui.dp(2), Path.Direction.CW);
                }
            }
            if (!Float.isFinite(startX)) {
                startX = px;
                startY = py;
            }
            endX = px;
            endY = py;
            connected = true;
        }
    }

    private void project(double[] x, double[] y) {
        LocalLibrary.Point first = points.get(0);
        double latitude = first.latitude;
        double longitude = first.longitude;
        double offsetLongitude = 0;
        double distance = 0;
        double averageLatitude = 0;
        for (LocalLibrary.Point point : points) averageLatitude += point.latitude;
        double latitudeScale = Math.max(1e-6, Math.cos(Math.toRadians(averageLatitude / points.size())));
        for (int i = 0; i < points.size(); i++) {
            LocalLibrary.Point point = points.get(i);
            double deltaLongitude = Math.IEEEremainder(point.longitude - longitude, 360);
            offsetLongitude += deltaLongitude;
            if (mode == Mode.TRACK) {
                x[i] = offsetLongitude * latitudeScale;
                y[i] = point.latitude;
            } else {
                if (!point.segmentStart) {
                    double angle = Math.toRadians((point.latitude + latitude) / 2);
                    distance += Math.hypot(deltaLongitude * Math.cos(angle), point.latitude - latitude);
                }
                x[i] = distance;
                y[i] = point.elevationMeters;
            }
            latitude = point.latitude;
            longitude = point.longitude;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int inset = ui.dp(16);
        int width = getWidth() - inset * 2;
        int height = getHeight() - inset * 2;
        if (width <= 0 || height <= 0) return;
        if (terrain != null) {
            terrain.draw(canvas);
        } else {
            paint.setColor(ui.line);
            paint.setStrokeWidth(Math.max(1, ui.dp(1)));
            for (int i = 0; i <= 4; i++) {
                float y = inset + i * height / 4f;
                canvas.drawLine(inset, y, inset + width, y, paint);
                if (mode == Mode.TRACK) {
                    float x = inset + i * width / 4f;
                    canvas.drawLine(x, inset, x, inset + height, paint);
                }
            }
        }
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        if (terrain != null) {
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(ui.dp(5.5f));
            canvas.drawPath(graph, paint);
        }
        int trackColor = terrain == null ? ui.accent : 0xff196b4c;
        paint.setColor(trackColor);
        paint.setStrokeWidth(ui.dp(mode == Mode.TRACK ? 3f : 2.5f));
        canvas.drawPath(graph, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawPath(isolated, paint);
        if (mode == Mode.TRACK && Float.isFinite(startX) && Float.isFinite(endX)) {
            canvas.drawCircle(endX, endY, ui.dp(3.5f), paint);
            canvas.drawCircle(startX, startY, ui.dp(5.5f), paint);
            paint.setColor(terrain == null ? ui.card : Color.WHITE);
            canvas.drawCircle(startX, startY, ui.dp(2.5f), paint);
        }
    }
}
