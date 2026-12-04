package io.sriders.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.TextView;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.Future;

/** Fixed route viewport with a network basemap and a self-contained offline preview. */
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
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path track = new Path();
    private final RectF tileBounds = new RectF();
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
    private Viewport online;
    private List<TopographicTiles.Tile> tiles;
    private Future<?> pending;
    private int generation;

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

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getWidth() > 0 && getHeight() > 0) loadTiles();
    }

    @Override protected void onDetachedFromWindow() {
        cancelLoad();
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        setOffline();
        if (isAttachedToWindow()) loadTiles();
    }

    private void cancelLoad() {
        generation++;
        if (pending != null) pending.cancel(true);
        pending = null;
    }

    private void setOffline() {
        tiles = null;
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

    private void loadTiles() {
        cancelLoad();
        if (points.isEmpty() || !canUseMercator || getWidth() <= 0 || getHeight() <= 0) return;
        Viewport viewport = new Viewport();
        if (viewport.count() == 0 || viewport.count() > TopographicTiles.MAX_VIEW_TILES) return;
        int request = generation;
        Context app = getContext().getApplicationContext();
        pending = TopographicTiles.IO.submit(() -> {
            try {
                List<TopographicTiles.Tile> loaded = TopographicTiles.load(app, viewport.zoom,
                        viewport.left, viewport.top, viewport.right, viewport.bottom);
                post(() -> {
                    if (generation != request || !isAttachedToWindow()) return;
                    online = viewport;
                    tiles = loaded;
                    scale = scaleY = viewport.scale;
                    west = viewport.west;
                    north = viewport.north;
                    layOutTrack();
                    label.setText(R.string.route_map_credit);
                    invalidate();
                });
            } catch (IOException | RuntimeException ignored) {
                // The offline track remains visible with attribution for the bundled map, if present.
            }
        });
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
        if (tiles != null) {
            for (TopographicTiles.Tile tile : tiles) {
                float left = (float) ((tile.x / online.world - west) * scale);
                float top = (float) ((tile.y / online.world - north) * scale);
                float span = (float) (scale / online.world);
                tileBounds.set(left, top, left + span, top + span);
                canvas.drawBitmap(tile.bitmap, null, tileBounds, paint);
            }
        } else if (terrain != null) {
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
        boolean basemap = tiles != null || terrain != null;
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

    private final class Viewport {
        final int zoom;
        final double world;
        final double scale;
        final double west;
        final double north;
        final int left, top, right, bottom;

        Viewport() {
            double desired = fitScale();
            double tileSize = ui.dp(256);
            zoom = Math.max(0, Math.min(TopographicTiles.MAX_ZOOM, (int) Math.floor(Math.log(desired / tileSize) / Math.log(2))));
            world = 1 << zoom;
            scale = Math.min(desired, tileSize * world * 4);
            west = (minX + maxX - getWidth() / scale) / 2;
            north = (minY + maxY - getHeight() / scale) / 2;
            left = (int) Math.floor(west * world);
            top = Math.max(0, (int) Math.floor(north * world));
            right = (int) Math.ceil((west + getWidth() / scale) * world) - 1;
            bottom = Math.min((int) world - 1, (int) Math.ceil((north + getHeight() / scale) * world) - 1);
        }

        long count() {
            return Math.max(0, right - left + 1L) * Math.max(0, bottom - top + 1L);
        }
    }
}
