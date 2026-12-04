package io.sriders.app;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.text.SpannableString;
import android.text.method.LinkMovementMethod;
import android.text.style.URLSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.maplibre.android.MapLibre;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdate;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapLibreMapOptions;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.Layer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.FeatureCollection;
import org.maplibre.geojson.LineString;
import org.maplibre.geojson.MultiLineString;
import org.maplibre.geojson.Point;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.maplibre.android.style.expressions.Expression.eq;
import static org.maplibre.android.style.expressions.Expression.get;
import static org.maplibre.android.style.expressions.Expression.literal;
import static org.maplibre.android.style.layers.Property.NONE;
import static org.maplibre.android.style.layers.Property.LINE_CAP_ROUND;
import static org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND;
import static org.maplibre.android.style.layers.PropertyFactory.backgroundColor;
import static org.maplibre.android.style.layers.PropertyFactory.circleColor;
import static org.maplibre.android.style.layers.PropertyFactory.circleRadius;
import static org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor;
import static org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth;
import static org.maplibre.android.style.layers.PropertyFactory.hillshadeExaggeration;
import static org.maplibre.android.style.layers.PropertyFactory.lineCap;
import static org.maplibre.android.style.layers.PropertyFactory.lineColor;
import static org.maplibre.android.style.layers.PropertyFactory.lineDasharray;
import static org.maplibre.android.style.layers.PropertyFactory.lineJoin;
import static org.maplibre.android.style.layers.PropertyFactory.lineWidth;
import static org.maplibre.android.style.layers.PropertyFactory.visibility;

/** Local GPX/FIT geometry rendered over Maptoolkit's cycling vector tiles. */
final class CyclingRouteMap extends FrameLayout {
    private static final String STYLE = "https://styles.maptoolkit.org/cycling.json";
    private static final String TRACK = "sriders-track";
    private static final String GAPS = "sriders-track-gaps";
    private static final String MARKERS = "sriders-endpoints";
    private static final int ROUTE_COLOR = 0xff126653;
    private static final double MAX_LATITUDE = 85.05112878;
    private static final double MIN_MATCH_ZOOM = 12;
    private static final List<String> CYCLING_WAYS = Arrays.asList("trunk", "primary", "secondary", "tertiary",
            "minor", "path", "service", "track", "network");
    private static final ExecutorService RIDE_MAP_IO = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "sriders-ride-map"));

    private final Ui ui;
    private final boolean interactive;
    private final TextView fallbackCaption;
    private final RoutePreviewView fallback;
    private final View attribution;
    private final Geometry geometry;
    private final String rideId;
    private MapView mapView;
    private MapLibreMap map;
    private boolean running;
    private boolean styleReady;
    private boolean cameraIdle = true;
    private boolean rendered;
    private List<LocalLibrary.Point> ridePoints;
    private RenderedRide recordedTrace;
    private Future<?> readRide;
    private Future<?> matchRoads;
    private CameraPosition matchedCamera;

    CyclingRouteMap(Ui ui, LocalLibrary.Entry entry, TextView fallbackCaption, Runnable openFullMap) {
        super(ui.context);
        this.ui = ui;
        interactive = openFullMap == null;
        this.fallbackCaption = fallbackCaption;
        geometry = new Geometry(entry);
        rideId = entry.kind == LocalLibrary.Kind.RIDE && entry.format == LocalLibrary.Format.FIT ? entry.id : null;
        setBackground(ui.background(ui.card, ui.line, 8));
        setClipToOutline(true);
        fallback = new RoutePreviewView(ui, entry, fallbackCaption);
        addView(fallback, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        if (openFullMap != null) {
            fallback.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            View open = new View(ui.context);
            open.setContentDescription(getContext().getText(R.string.route_map_fullscreen));
            open.setFocusable(true);
            open.setBackground(ui.interactive(Color.TRANSPARENT, Color.TRANSPARENT, 8));
            open.setOnClickListener(view -> openFullMap.run());
            addView(open, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }
        attribution = createAttribution();
        attribution.setVisibility(GONE);
        LayoutParams credits = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        credits.setMargins(ui.dp(6), 0, ui.dp(6), ui.dp(6));
        addView(attribution, credits);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!geometry.projectable) return;
        try {
            MapLibre.getInstance(getContext().getApplicationContext());
            MapLibreMapOptions options = MapLibreMapOptions.createFromAttributes(getContext())
                    .textureMode(true).logoEnabled(false).attributionEnabled(false).compassEnabled(false);
            MapView created = new MapView(getContext(), options);
            if (!interactive) created.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            mapView = created;
            created.onCreate(null);
            addView(created, 0, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            updateRendering();
            created.addOnDidFinishRenderingFrameListener((fully, encodingTime, renderingTime) -> {
                if (mapView == created && styleReady && fully) {
                    fallback.setVisibility(INVISIBLE);
                    fallbackCaption.setVisibility(GONE);
                    attribution.setVisibility(VISIBLE);
                    rendered = true;
                    matchVisibleRoads(created);
                }
            });
            created.addOnDidFailLoadingMapListener(error -> {
                if (mapView == created) showFallback();
            });
            created.getMapAsync(ready -> {
                if (mapView != created) return;
                map = ready;
                ready.setMaxZoomPreference(19);
                ready.getUiSettings().setAllGesturesEnabled(interactive);
                ready.getUiSettings().setRotateGesturesEnabled(false);
                ready.getUiSettings().setTiltGesturesEnabled(false);
                fitRoute();
                if (rideId != null) {
                    ready.addOnCameraMoveStartedListener(reason -> {
                        cameraIdle = false;
                        rendered = false;
                    });
                    ready.addOnCameraIdleListener(() -> {
                        cameraIdle = true;
                        matchVisibleRoads(created);
                    });
                    if (ridePoints == null) readRideTrace(created);
                }
                ready.setStyle(STYLE, style -> {
                    if (mapView != created) return;
                    configureStyle(style);
                    styleReady = true;
                    if (recordedTrace != null) showRideTrace(style, recordedTrace);
                });
            });
        } catch (RuntimeException | LinkageError unavailable) {
            Log.w("SRidersMap", "Vector map unavailable.");
            releaseMap();
            showFallback();
        }
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        updateRendering();
    }

    @Override protected void onDetachedFromWindow() {
        releaseMap();
        super.onDetachedFromWindow();
    }

    private void updateRendering() {
        if (mapView == null) return;
        boolean visible = getWindowVisibility() == VISIBLE && isAttachedToWindow();
        if (visible && !running) {
            mapView.onStart();
            mapView.onResume();
            running = true;
        } else if (!visible && running) {
            mapView.onPause();
            mapView.onStop();
            running = false;
        }
    }

    private void releaseMap() {
        MapView previous = mapView;
        if (previous == null) return;
        mapView = null;
        map = null;
        styleReady = false;
        cameraIdle = true;
        rendered = false;
        matchedCamera = null;
        if (readRide != null) readRide.cancel(true);
        if (matchRoads != null) matchRoads.cancel(true);
        if (running) {
            previous.onPause();
            previous.onStop();
            running = false;
        }
        previous.onDestroy();
        removeView(previous);
    }

    private void showFallback() {
        fallback.setVisibility(VISIBLE);
        fallbackCaption.setVisibility(VISIBLE);
        attribution.setVisibility(GONE);
    }

    private void readRideTrace(MapView view) {
        readRide = RIDE_MAP_IO.submit(() -> {
            try {
                File original = new LocalLibrary(ui.context.getApplicationContext()).originalFile(rideId);
                if (original == null) return;
                FileImport.Parsed decoded = FitImport.parseRideMap(original.toPath(), original.length());
                if (decoded.kind != LocalLibrary.Kind.RIDE || decoded.points.size() < 2) return;
                RenderedRide trace = new RenderedRide(RideMapMatch.align(decoded.points, Collections.emptyList(), 0));
                post(() -> {
                    if (mapView != view) return;
                    ridePoints = decoded.points;
                    recordedTrace = trace;
                    if (styleReady && map != null) showRideTrace(map.getStyle(), trace);
                    matchVisibleRoads(view);
                });
            } catch (IOException | RuntimeException ignored) {
                // The stored preview remains available when the original cannot be read.
            }
        });
    }

    private void matchVisibleRoads(MapView view) {
        if (mapView != view || map == null || !styleReady || !rendered || !cameraIdle || ridePoints == null) return;
        CameraPosition camera = map.getCameraPosition();
        if (camera.target == null || camera.zoom < MIN_MATCH_ZOOM || camera.equals(matchedCamera)) return;
        Style style = map.getStyle();
        if (style == null) return;
        if (!(style.getSource("mtk") instanceof VectorSource source)) return;
        List<Feature> visibleRoads = source.querySourceFeatures(new String[]{"road"}, null);
        if (visibleRoads.isEmpty()) return;
        matchedCamera = camera;
        if (matchRoads != null) matchRoads.cancel(true);
        List<LocalLibrary.Point> points = ridePoints;
        matchRoads = RIDE_MAP_IO.submit(() -> {
            List<List<RideMapMatch.Position>> roads = roadGeometry(visibleRoads);
            RideMapMatch.Trace trace = RideMapMatch.align(points, roads, camera.target.getLatitude());
            if (Thread.currentThread().isInterrupted()) return;
            RenderedRide aligned = trace.matchedLinks() > 0 ? new RenderedRide(trace) : null;
            post(() -> {
                if (mapView == view && cameraIdle && camera.equals(map.getCameraPosition())) {
                    showRideTrace(style, aligned == null ? recordedTrace : aligned);
                    if (trace.matchedLinks() > 0) Log.d("SRidersMap", "Matched ride sections to visible roads.");
                }
            });
        });
    }

    private static List<List<RideMapMatch.Position>> roadGeometry(List<Feature> features) {
        List<List<RideMapMatch.Position>> roads = new ArrayList<>();
        int vertices = 0;
        for (Feature feature : features) {
            if (!feature.hasNonNullValueForProperty("type")
                    || !CYCLING_WAYS.contains(feature.getStringProperty("type"))
                    || (feature.hasNonNullValueForProperty("bicycle") && "no".equals(feature.getStringProperty("bicycle")))) {
                continue;
            }
            List<LineString> ways;
            if (feature.geometry() instanceof LineString line) ways = Collections.singletonList(line);
            else if (feature.geometry() instanceof MultiLineString lines) ways = lines.lineStrings();
            else continue;
            for (LineString way : ways) {
                List<RideMapMatch.Position> road = new ArrayList<>();
                for (Point point : way.coordinates()) {
                    road.add(new RideMapMatch.Position(point.latitude(), point.longitude()));
                }
                if (road.size() > 1) {
                    vertices += road.size();
                    if (vertices > 60000) return roads;
                    roads.add(road);
                }
            }
        }
        return roads;
    }

    private static void showRideTrace(Style style, RenderedRide trace) {
        if (style == null) return;
        GeoJsonSource track = style.getSourceAs(TRACK);
        GeoJsonSource gaps = style.getSourceAs(GAPS);
        if (track != null) track.setGeoJson(trace.lines());
        if (gaps != null) gaps.setGeoJson(trace.gaps());
    }

    private record RenderedRide(FeatureCollection lines, FeatureCollection gaps) {
        RenderedRide(RideMapMatch.Trace trace) {
            this(rideLines(trace.lines()), rideLines(trace.gaps()));
        }
    }

    private static FeatureCollection rideLines(List<List<RideMapMatch.Position>> lines) {
        List<Feature> features = new ArrayList<>();
        for (List<RideMapMatch.Position> line : lines) {
            List<Point> coordinates = new ArrayList<>(line.size());
            for (RideMapMatch.Position point : line) coordinates.add(Point.fromLngLat(point.longitude(), point.latitude()));
            features.add(Feature.fromGeometry(LineString.fromLngLats(coordinates)));
        }
        return FeatureCollection.fromFeatures(features);
    }

    private void fitRoute() {
        if (map == null) return;
        int inset = ui.dp(interactive ? 44 : 25);
        CameraUpdate position = geometry.pointOnly
                ? CameraUpdateFactory.newLatLngZoom(geometry.center, 16)
                : CameraUpdateFactory.newLatLngBounds(geometry.bounds, inset, inset, inset,
                        inset + ui.dp(interactive ? 28 : 10));
        map.moveCamera(position);
    }

    private void configureStyle(Style style) {
        for (Layer layer : style.getLayers()) {
            String id = layer.getId();
            if (id.startsWith("poi_generic_label_") || id.startsWith("relief_contour_")
                    || id.equals("building_num_label")) layer.setProperties(visibility(NONE));
        }
        Layer background = style.getLayer("background");
        if (background != null) background.setProperties(backgroundColor(0xfff5f4ed));
        Layer shade = style.getLayer("relief_hillshade_gentle");
        if (shade != null) shade.setProperties(hillshadeExaggeration(0.20f));

        if (rideId != null) {
            style.addSource(new GeoJsonSource(GAPS, FeatureCollection.fromFeatures(Collections.<Feature>emptyList())));
            style.addLayer(new LineLayer("sriders-ride-gaps", GAPS).withProperties(
                    lineColor(0xff55756f), lineWidth(2.5f), lineDasharray(new Float[]{2f, 2f})));
        }
        style.addSource(new GeoJsonSource(TRACK, geometry.lines));
        style.addLayer(new LineLayer("sriders-track-outline", TRACK).withProperties(
                lineColor(Color.WHITE), lineWidth(6.5f), lineCap(LINE_CAP_ROUND), lineJoin(LINE_JOIN_ROUND)));
        style.addLayer(new LineLayer("sriders-track-line", TRACK).withProperties(
                lineColor(ROUTE_COLOR), lineWidth(3.8f), lineCap(LINE_CAP_ROUND), lineJoin(LINE_JOIN_ROUND)));
        style.addSource(new GeoJsonSource(MARKERS, geometry.markers));
        style.addLayer(new CircleLayer("sriders-start", MARKERS).withFilter(eq(get("kind"), literal("start")))
                .withProperties(circleColor(Color.WHITE), circleRadius(5.5f), circleStrokeWidth(2f),
                        circleStrokeColor(ROUTE_COLOR)));
        style.addLayer(new CircleLayer("sriders-finish", MARKERS).withFilter(eq(get("kind"), literal("finish")))
                .withProperties(circleColor(ROUTE_COLOR), circleRadius(4.5f), circleStrokeWidth(2f),
                        circleStrokeColor(Color.WHITE)));
    }

    private View createAttribution() {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.BOTTOM);
        ImageView logo = new ImageView(getContext());
        logo.setImageResource(R.drawable.maptoolkit_attribution);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setContentDescription("Maptoolkit");
        logo.setOnClickListener(v -> {
            try {
                getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.maptoolkit.org/")));
            } catch (ActivityNotFoundException ignored) {
                // Attribution remains visible on devices without a browser.
            }
        });
        row.addView(logo, new LinearLayout.LayoutParams(ui.dp(76), ui.dp(24)));
        row.addView(new View(getContext()), new LinearLayout.LayoutParams(0, 0, 1));
        TextView copyright = ui.label("", 10, 0xff183c34, false);
        SpannableString links = new SpannableString("© Maptoolkit © Openstreetmap");
        links.setSpan(new URLSpan("https://www.maptoolkit.com/copyright/"), 2, 12, 0);
        links.setSpan(new URLSpan("https://www.openstreetmap.org/copyright"), 15, links.length(), 0);
        copyright.setText(links);
        copyright.setLinkTextColor(0xff183c34);
        copyright.setMovementMethod(LinkMovementMethod.getInstance());
        copyright.setPadding(ui.dp(5), ui.dp(3), ui.dp(5), ui.dp(3));
        copyright.setBackground(ui.background(0xecffffff, 0x00000000, 4));
        row.addView(copyright, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        return row;
    }

    private static final class Geometry {
        final FeatureCollection lines;
        final FeatureCollection markers;
        final LatLng center;
        final LatLngBounds bounds;
        final boolean projectable;
        final boolean pointOnly;

        Geometry(LocalLibrary.Entry entry) {
            List<Feature> segments = new ArrayList<>();
            List<Point> current = new ArrayList<>();
            List<Feature> endpoints = new ArrayList<>(2);
            double north = -90, south = 90, west = 180, east = -180;
            boolean usable = !entry.points.isEmpty();
            for (LocalLibrary.Point position : entry.points) {
                if (Math.abs(position.latitude) > MAX_LATITUDE) usable = false;
                if (position.segmentStart && !current.isEmpty()) {
                    appendLine(segments, current);
                    current = new ArrayList<>();
                }
                current.add(Point.fromLngLat(position.longitude, position.latitude));
                north = Math.max(north, position.latitude);
                south = Math.min(south, position.latitude);
                east = Math.max(east, position.longitude);
                west = Math.min(west, position.longitude);
            }
            appendLine(segments, current);
            if (Double.isFinite(entry.minLatitude) && Double.isFinite(entry.maxLatitude)) {
                north = Math.max(north, entry.maxLatitude);
                south = Math.min(south, entry.minLatitude);
            }
            if (Double.isFinite(entry.minLongitude) && Double.isFinite(entry.maxLongitude)) {
                east = Math.max(east, entry.maxLongitude);
                west = Math.min(west, entry.minLongitude);
            }
            // The offline projection unwraps tracks that cross the antimeridian.
            projectable = usable && east - west <= 180 && north <= MAX_LATITUDE && south >= -MAX_LATITUDE;
            pointOnly = north == south && east == west;
            center = new LatLng((north + south) / 2, (west + east) / 2);
            bounds = projectable ? LatLngBounds.from(north, east, south, west) : null;
            if (!entry.points.isEmpty()) {
                mark(endpoints, entry.points.get(0), "start");
                if (entry.points.size() > 1) mark(endpoints, entry.points.get(entry.points.size() - 1), "finish");
            }
            lines = FeatureCollection.fromFeatures(segments);
            markers = FeatureCollection.fromFeatures(endpoints);
        }

        private static void appendLine(List<Feature> segments, List<Point> current) {
            if (current.size() > 1) segments.add(Feature.fromGeometry(LineString.fromLngLats(current)));
        }

        private static void mark(List<Feature> features, LocalLibrary.Point point, String kind) {
            Feature marker = Feature.fromGeometry(Point.fromLngLat(point.longitude, point.latitude));
            marker.addStringProperty("kind", kind);
            features.add(marker);
        }
    }
}
