package io.sriders.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;

/** HTTP for the emulator-host simulator. Protocol code never calls this class. */
final class BridgeHttp {
    private static final String EMULATOR_HOST = "10.0.2.2";
    private static final String REVERSED_SCENE_HOST = "127.0.0.1";
    private final String host;
    private final int port;

    BridgeHttp(int port) {
        this(EMULATOR_HOST, port);
    }

    static BridgeHttp forScene(int port) {
        return new BridgeHttp(REVERSED_SCENE_HOST, port);
    }

    private BridgeHttp(String host, int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid simulator port");
        this.host = host;
        this.port = port;
    }

    Response post(String path, String simulatorHeader, byte[] request, int maxResponse) throws IOException {
        URL url = new URL("http", host, port, path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(10000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty(simulatorHeader, "1");
            connection.setRequestProperty("Content-Type", "application/octet-stream");
            connection.setRequestProperty("Connection", "close");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(request.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(request);
            }
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Simulator returned HTTP " + status + " for " + path);
            }
            int expected = connection.getContentLength();
            if (expected > maxResponse) throw new IOException("Simulator response exceeds limit");
            try (InputStream input = connection.getInputStream()) {
                byte[] body = readBounded(input, maxResponse);
                if (expected >= 0 && body.length != expected) throw new IOException("Short simulator response");
                return new Response(body, connection.getHeaderField("X-S510-Screen"));
            }
        } catch (IOException failure) {
            throw new IOException("Simulator " + path + ": " + failure.getMessage(), failure);
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (count > limit - result.size()) throw new IOException("Simulator response exceeds limit");
            result.write(buffer, 0, count);
        }
        return result.toByteArray();
    }

    static final class Response {
        final byte[] body;
        final String screen;

        Response(byte[] body, String screen) {
            this.body = body;
            this.screen = screen;
        }
    }
}
