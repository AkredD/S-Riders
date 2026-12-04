package io.sriders.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A bounded cache and visible-viewport loader for https://planet.opentopomap.org/about#verwendung. */
final class TopographicTiles {
    static final ExecutorService IO = Executors.newSingleThreadExecutor(job -> new Thread(job, "sriders-map"));
    static final int MAX_ZOOM = 13;
    static final int MAX_VIEW_TILES = 8;
    private static final int MAX_CACHE_FILES = 32;
    private static final int MAX_TILE_BYTES = 384 * 1024;
    private static final long VIEWPORT_TIMEOUT_MS = 12000;
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private static final String TILE_BASE = "https://a.tile.opentopomap.org/";

    private TopographicTiles() {}

    static final class Tile {
        final int x;
        final int y;
        final Bitmap bitmap;

        Tile(int x, int y, Bitmap bitmap) {
            this.x = x;
            this.y = y;
            this.bitmap = bitmap;
        }
    }

    static List<Tile> load(Context context, int zoom, int left, int top, int right, int bottom) throws IOException {
        if ((right - left + 1L) * (bottom - top + 1L) > MAX_VIEW_TILES) throw new IOException("Map viewport too large");
        int world = 1 << zoom;
        File cache = new File(context.getCacheDir(), "opentopomap-v1");
        List<Tile> tiles = new ArrayList<>();
        long deadline = SystemClock.elapsedRealtime() + VIEWPORT_TIMEOUT_MS;
        for (int y = top; y <= bottom; y++) {
            for (int x = left; x <= right; x++) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Map closed");
                int wrappedX = Math.floorMod(x, world);
                File saved = new File(cache, zoom + "-" + wrappedX + "-" + y + ".png");
                Bitmap stored = cached(saved);
                if (stored != null && System.currentTimeMillis() - saved.lastModified() < MAX_AGE_MS) {
                    tiles.add(new Tile(x, y, stored));
                    continue;
                }
                try {
                    byte[] fresh = request(zoom, wrappedX, y, deadline);
                    Bitmap bitmap = decode(fresh);
                    if (bitmap == null) throw new IOException("Invalid map tile");
                    save(cache, saved, fresh);
                    tiles.add(new Tile(x, y, bitmap));
                } catch (IOException error) {
                    if (stored == null) throw error;
                    tiles.add(new Tile(x, y, stored));
                }
            }
        }
        return tiles;
    }

    private static Bitmap cached(File file) {
        if (file.length() <= 0 || file.length() > MAX_TILE_BYTES) return null;
        try {
            return decode(Files.readAllBytes(file.toPath()));
        } catch (IOException ignored) {
            return null;
        }
    }

    private static byte[] request(int zoom, int x, int y, long deadline) throws IOException {
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) throw new IOException("Map viewport timed out");
        int timeout = (int) Math.min(3500, remaining);
        URL url = new URL(TILE_BASE + zoom + "/" + x + "/" + y + ".png");
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(timeout);
        connection.setReadTimeout(timeout);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "S-Riders Android (OpenTopoMap route preview)");
        connection.setRequestProperty("Accept", "image/png");
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) throw new IOException("Map tile unavailable");
            String contentType = connection.getContentType();
            if (contentType == null || !contentType.startsWith("image/png")) throw new IOException("Unexpected tile format");
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted() || count > MAX_TILE_BYTES - bytes.size()
                            || SystemClock.elapsedRealtime() >= deadline) {
                        throw new IOException("Map tile too large, timed out or cancelled");
                    }
                    bytes.write(buffer, 0, count);
                }
                return bytes.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    private static Bitmap decode(byte[] encoded) {
        BitmapFactory.Options size = new BitmapFactory.Options();
        size.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(encoded, 0, encoded.length, size);
        if (size.outWidth != 256 || size.outHeight != 256) return null;
        return BitmapFactory.decodeByteArray(encoded, 0, encoded.length);
    }

    private static void save(File directory, File target, byte[] bytes) {
        try {
            if (!directory.exists() && !directory.mkdirs()) return;
            File temporary = File.createTempFile("tile-", ".tmp", directory);
            try {
                Files.write(temporary.toPath(), bytes);
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary.toPath());
            }
            File[] files = directory.listFiles((parent, name) -> name.endsWith(".png") || name.endsWith(".tmp"));
            if (files == null || files.length <= MAX_CACHE_FILES) return;
            Arrays.sort(files, Comparator.comparingLong(File::lastModified));
            for (int i = 0; i < files.length - MAX_CACHE_FILES; i++) Files.deleteIfExists(files[i].toPath());
        } catch (IOException ignored) {
            // Displaying an already validated tile does not require persistent caching.
        }
    }
}
