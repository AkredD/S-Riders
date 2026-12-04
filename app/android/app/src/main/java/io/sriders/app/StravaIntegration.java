package io.sriders.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Personal developer application OAuth and read-only route API. Network methods run on a worker.
 * https://developers.strava.com/docs/authentication/ specifies the token flow and allowlisted loopback hosts.
 * https://developers.strava.com/docs/reference/#api-Routes specifies owned routes, pagination and GPX export.
 * https://www.rfc-editor.org/rfc/rfc8252#section-7.3 describes the ephemeral loopback redirect.
 */
final class StravaIntegration {
    private static final String ORIGIN = "https://www.strava.com";
    private static final String CALLBACK_PATH = "/sriders/strava";
    private static final int JSON_LIMIT = 2 * 1024 * 1024;
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 20;
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern ROUTE_PATH = Pattern.compile("/routes/([1-9][0-9]{0,18})/?");
    private static final Object LOCK = new Object();
    private static long generation;
    private final Store store;
    private final Transport transport;

    StravaIntegration(Context context) {
        this(new EncryptedStore(context.getNoBackupFilesDir().toPath()), StravaIntegration::send);
    }

    StravaIntegration(Store store, Transport transport) {
        this.store = store;
        this.transport = transport;
    }

    static final class AuthenticationException extends IOException {
        private static final long serialVersionUID = 1L;
        AuthenticationException() { super("Strava authorization is required."); }
    }

    static final class RateLimitException extends IOException {
        private static final long serialVersionUID = 1L;
        RateLimitException() { super("Strava rate limit reached. Try again later."); }
    }

    static final class RouteUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;
        RouteUnavailableException() { super("This Strava route is unavailable."); }
    }

    static final class AuthorizationDeniedException extends IOException {
        private static final long serialVersionUID = 1L;
        AuthorizationDeniedException() { super("Strava authorization was declined."); }
    }

    enum AuthorizationStep { CALLBACK, TOKEN_EXCHANGE, ATHLETE, LOCAL_STORAGE }

    static final class AuthorizationFailure extends IOException {
        private static final long serialVersionUID = 1L;
        final AuthorizationStep step;

        AuthorizationFailure(AuthorizationStep step, Exception failure) {
            super("Strava authorization failed.", failure);
            this.step = step;
        }

        int httpStatus() {
            return getCause() instanceof HttpFailure failure ? failure.status : 0;
        }
    }

    private static final class HttpFailure extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;

        HttpFailure(int status) {
            super("Unexpected Strava HTTP response.");
            this.status = status;
        }
    }

    static final class Route {
        final String id;
        final String name;

        Route(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    static String routeIdFromUrl(String value) throws IOException {
        try {
            URI url = URI.create(value == null ? "" : value.trim());
            String host = url.getHost();
            if ("https".equalsIgnoreCase(url.getScheme())
                    && ("www.strava.com".equalsIgnoreCase(host) || "strava.com".equalsIgnoreCase(host))
                    && url.getRawUserInfo() == null && (url.getPort() == -1 || url.getPort() == 443)) {
                Matcher match = ROUTE_PATH.matcher(url.getRawPath());
                if (match.matches()) return exactId(match.group(1));
            }
        } catch (IllegalArgumentException ignored) {
            // Report a fixed error so the supplied URL never enters a log or message.
        }
        throw new IOException("Enter the full HTTPS address of a Strava route.");
    }

    boolean isConfigured() { return store.exists(); }

    Authorization beginAuthorization(String clientId, String clientSecret) throws IOException {
        String id = exactId(clientId == null ? "" : clientId.trim());
        String secret = clientSecret == null ? "" : clientSecret.trim();
        if (!secret.matches("[A-Za-z0-9._~-]{1,256}")) throw new AuthenticationException();
        synchronized (LOCK) {
            return new Authorization(id, secret, ++generation);
        }
    }

    void finishAuthorization(Authorization authorization) throws IOException {
        synchronized (authorization) {
            if (authorization.claimed || authorization.closed) throw new AuthorizationDeniedException();
            authorization.claimed = true;
        }
        AuthorizationStep step = AuthorizationStep.CALLBACK;
        try (Authorization flow = authorization) {
            String code;
            try {
                code = flow.awaitCode();
            } catch (IOException error) {
                if (flow.closed || error instanceof SocketTimeoutException) throw new AuthorizationDeniedException();
                throw error;
            }
            flow.server.close();
            synchronized (LOCK) {
                if (flow.closed || generation != flow.generation) throw new AuthorizationDeniedException();
                step = AuthorizationStep.TOKEN_EXCHANGE;
                JSONObject json = tokenRequest(flow.clientId, flow.clientSecret, "authorization_code", "code", code);
                Tokens tokens = tokensFrom(json, flow.clientId, flow.clientSecret, null);
                if (tokens.athleteId.isEmpty()) {
                    step = AuthorizationStep.ATHLETE;
                    JSONObject athlete = object(request("/api/v3/athlete", tokens.access, null, JSON_LIMIT));
                    tokens.athleteId = exactId(athlete.optString("id", ""));
                }
                synchronized (flow) {
                    if (flow.closed) throw new AuthorizationDeniedException();
                    step = AuthorizationStep.LOCAL_STORAGE;
                    store.save(tokens);
                }
            }
        } catch (AuthorizationDeniedException | AuthenticationException | RateLimitException known) {
            throw known;
        } catch (IOException | RuntimeException error) {
            throw new AuthorizationFailure(step, error);
        }
    }

    List<Route> routes() throws IOException {
        Map<String, Route> result = new LinkedHashMap<>();
        Tokens account = activeTokens();
        for (int page = 1; page <= MAX_PAGES + 1; page++) {
            String path = "/api/v3/athletes/" + account.athleteId + "/routes?page=" + page + "&per_page=" + PAGE_SIZE;
            byte[] data = authorized(path, JSON_LIMIT, account.athleteId);
            try {
                JSONArray values = new JSONArray(new String(data, StandardCharsets.UTF_8));
                if (values.length() > PAGE_SIZE || (page > MAX_PAGES && values.length() > 0)) {
                    throw new IOException("Too many Strava routes to import at once.");
                }
                for (int i = 0; i < values.length(); i++) {
                    JSONObject row = values.getJSONObject(i);
                    String id = exactId(row.isNull("id_str") ? row.optString("id", "") : row.getString("id_str"));
                    result.put(id, new Route(id, FileImport.cleanTitle(row.isNull("name") ? "" : row.getString("name"))));
                }
                if (values.length() < PAGE_SIZE) return new ArrayList<>(result.values());
            } catch (JSONException error) {
                throw new IOException("Strava returned invalid route metadata.");
            }
        }
        throw new IOException("Too many Strava routes to import at once.");
    }

    InputStream download(String routeId) throws IOException {
        return new ByteArrayInputStream(authorized("/api/v3/routes/" + exactId(routeId) + "/export_gpx",
                LocalLibrary.MAX_FILE_BYTES, null));
    }

    /** Clear local credentials even if remote revocation is unavailable. Imported files remain owned by LocalLibrary. */
    void disconnect() throws IOException {
        synchronized (LOCK) {
            generation++;
            Tokens old = null;
            try {
                if (store.exists()) old = store.load();
            } catch (IOException unreadable) {
                // Owner can always discard an unreadable local credential.
            }
            store.clear();
            if (old != null) {
                try {
                    byte[] client = (old.clientId + ":" + old.secret).getBytes(StandardCharsets.US_ASCII);
                    try {
                        String basic = "Basic " + Base64.getEncoder().encodeToString(client);
                        transport.call(new URL(ORIGIN + "/oauth/revoke"), basic,
                                "token=" + encode(old.refresh) + "&token_type_hint=refresh_token", 65536);
                    } finally {
                        Arrays.fill(client, (byte) 0);
                    }
                } catch (IOException ignored) {
                    // Local disconnect is complete. Remote access can also be revoked in Strava settings.
                }
            }
        }
    }

    private byte[] authorized(String path, int limit, String expectedAthlete) throws IOException {
        Tokens account = activeTokens();
        if (expectedAthlete != null && !account.athleteId.equals(expectedAthlete)) throw new AuthenticationException();
        try {
            return request(path, account.access, null, limit);
        } catch (AuthenticationException first) {
            synchronized (LOCK) {
                Tokens current = store.load();
                if (!current.athleteId.equals(account.athleteId)) throw first;
                if (current.access.equals(account.access)) current = refresh(current);
                return request(path, current.access, null, limit);
            }
        }
    }

    private Tokens activeTokens() throws IOException {
        synchronized (LOCK) {
            Tokens tokens = store.load();
            return tokens.expiresAt <= System.currentTimeMillis() / 1000 + 60 ? refresh(tokens) : tokens;
        }
    }

    private Tokens refresh(Tokens old) throws IOException {
        try {
            JSONObject json = tokenRequest(old.clientId, old.secret, "refresh_token", "refresh_token", old.refresh);
            Tokens result = tokensFrom(json, old.clientId, old.secret, old.athleteId);
            store.save(result);
            return result;
        } catch (AuthenticationException invalid) {
            store.clear();
            throw invalid;
        }
    }

    private JSONObject tokenRequest(String client, String secret, String grant, String name, String value) throws IOException {
        String data = "client_id=" + encode(client) + "&client_secret=" + encode(secret) + "&grant_type=" + grant
                + "&" + name + "=" + encode(value);
        return object(request("/oauth/token", null, data, 65536));
    }

    private static Tokens tokensFrom(JSONObject json, String client, String secret, String defaultAthlete) throws IOException {
        JSONObject athlete = json.optJSONObject("athlete");
        String id = athlete == null ? defaultAthlete : exactId(athlete.optString("id", ""));
        String access = json.optString("access_token", "");
        String refresh = json.optString("refresh_token", "");
        long expiry = json.optLong("expires_at", 0);
        if (!token(access) || !token(refresh) || expiry <= 0 || (defaultAthlete != null && !defaultAthlete.equals(id))) {
            throw new IOException("Strava returned incomplete authorization data.");
        }
        return new Tokens(client, secret, access, refresh, expiry, id == null ? "" : id);
    }

    private byte[] request(String path, String bearer, String form, int limit) throws IOException {
        return transport.call(new URL(ORIGIN + path), bearer == null ? null : "Bearer " + bearer, form, limit);
    }

    private static boolean token(String text) { return !text.equals("null") && text.matches("[A-Za-z0-9._~-]{1,2048}"); }

    private static String exactId(String value) throws IOException {
        if (value == null || !ID.matcher(value).matches()) throw new IOException("Invalid Strava identifier.");
        try {
            Long.parseLong(value);
            return value;
        } catch (NumberFormatException ignored) {
            throw new IOException("Invalid Strava identifier.");
        }
    }

    private static String encode(String value) throws IOException { return URLEncoder.encode(value, "UTF-8"); }

    private static JSONObject object(byte[] data) throws IOException {
        try {
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (JSONException error) {
            throw new IOException("Strava returned invalid JSON.");
        }
    }

    interface Transport { byte[] call(URL url, String authorization, String form, int limit) throws IOException; }

    private static byte[] send(URL url, String authorization, String form, int limit) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (authorization != null) connection.setRequestProperty("Authorization", authorization);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            if (form != null) {
                byte[] body = form.getBytes(StandardCharsets.UTF_8);
                try {
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(body.length);
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    try (OutputStream out = connection.getOutputStream()) { out.write(body); }
                } finally {
                    Arrays.fill(body, (byte) 0);
                }
            }
            int status = connection.getResponseCode();
            if (status == 429) throw new RateLimitException();
            if (status == 401 || (status == 400 && "/oauth/token".equals(url.getPath()))) {
                throw new AuthenticationException();
            }
            if (url.getPath().endsWith("/export_gpx") && (status == 403 || status == 404 || status == 410)) {
                throw new RouteUnavailableException();
            }
            if (status < 200 || status >= 300) throw new HttpFailure(status);
            long size = connection.getContentLengthLong();
            if (size > limit) throw new IOException("Strava response is too large.");
            try (InputStream in = connection.getInputStream()) {
                byte[] data = bounded(in, limit, deadline);
                if (size >= 0 && data.length != size) throw new IOException("Strava response was incomplete.");
                return data;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] bounded(InputStream in, int limit, long deadline) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = in.read(buffer)) != -1) {
            if (System.nanoTime() >= deadline) throw new SocketTimeoutException("Strava request timed out.");
            if (count > limit - bytes.size()) throw new IOException("Strava response is too large.");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    /** In-memory, one-use authorization. The browser receives only the client ID, state, scopes and callback. */
    static final class Authorization implements Closeable {
        final String browserUrl;
        private final String clientId;
        private final String clientSecret;
        private final String state;
        private final long generation;
        private final ServerSocket server;
        private final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        private boolean claimed;
        private volatile boolean closed;

        private Authorization(String clientId, String clientSecret, long generation) throws IOException {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.generation = generation;
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            state = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            server = new ServerSocket();
            try {
                server.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 4);
                String redirect = "http://127.0.0.1:" + server.getLocalPort() + CALLBACK_PATH;
                browserUrl = ORIGIN + "/oauth/authorize?client_id=" + encode(clientId)
                        + "&redirect_uri=" + encode(redirect) + "&response_type=code&approval_prompt=auto"
                        + "&scope=read%2Cread_all&state=" + encode(state);
            } catch (IOException | RuntimeException error) {
                server.close();
                throw error;
            }
        }

        private String awaitCode() throws IOException {
            while (!closed) {
                server.setSoTimeout(remaining(deadline));
                try (Socket client = server.accept()) {
                    if (!client.getInetAddress().isLoopbackAddress()) continue;
                    long headerDeadline = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
                    String target;
                    try {
                        target = readTarget(client, headerDeadline, server.getLocalPort());
                    } catch (IOException ignored) {
                        continue; // Browsers sometimes open a speculative connection before sending the actual GET.
                    }
                    Map<String, String> params = callback(target);
                    String candidate = params.get("state");
                    boolean stateMatches = candidate != null && MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8),
                            candidate.getBytes(StandardCharsets.UTF_8));
                    String code = params.get("code");
                    boolean denied = params.containsKey("error") || !hasReadScope(params.get("scope"));
                    if (!stateMatches || (!denied && (code == null || !token(code)))) {
                        reply(client, false);
                        continue;
                    }
                    reply(client, true);
                    if (denied) throw new AuthorizationDeniedException();
                    return code;
                }
            }
            throw new IOException("Strava login was cancelled.");
        }

        private static int remaining(long deadline) throws SocketTimeoutException {
            long milliseconds = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (milliseconds <= 0) throw new SocketTimeoutException("Strava login timed out.");
            return (int) milliseconds;
        }

        private static String readTarget(Socket client, long deadline, int port) throws IOException {
            BufferedInputStream in = new BufferedInputStream(client.getInputStream());
            StringBuilder raw = new StringBuilder(256);
            while (raw.length() < 8192) {
                client.setSoTimeout(remaining(deadline));
                int next = in.read();
                if (next == -1 || next > 127 || next == 0) return "";
                raw.append((char) next);
                int length = raw.length();
                if (next == '\n' && length >= 4 && raw.substring(length - 4).equals("\r\n\r\n")) {
                    String[] lines = raw.toString().split("\r\n");
                    if (lines.length == 0) return "";
                    String[] request = lines[0].split(" ", -1);
                    if (request.length != 3 || !"GET".equals(request[0]) || !"HTTP/1.1".equals(request[2])) return "";
                    boolean host = false;
                    for (int i = 1; i < lines.length; i++) {
                        int colon = lines[i].indexOf(':');
                        if (colon <= 0) return "";
                        if (lines[i].substring(0, colon).equalsIgnoreCase("Host")) {
                            if (host || !lines[i].substring(colon + 1).trim().equals("127.0.0.1:" + port)) return "";
                            host = true;
                        }
                    }
                    return host ? request[1] : "";
                }
            }
            return "";
        }

        private static Map<String, String> callback(String target) {
            Map<String, String> values = new HashMap<>();
            try {
                URI uri = URI.create(target);
                if (uri.isAbsolute() || uri.getRawAuthority() != null || !CALLBACK_PATH.equals(uri.getRawPath())
                        || uri.getRawFragment() != null || uri.getRawQuery() == null) return values;
                for (String item : uri.getRawQuery().split("&")) {
                    int equals = item.indexOf('=');
                    if (equals < 1) return new HashMap<>();
                    String key = URLDecoder.decode(item.substring(0, equals), "UTF-8");
                    String value = URLDecoder.decode(item.substring(equals + 1), "UTF-8");
                    if (values.put(key, value) != null) return new HashMap<>();
                }
            } catch (IllegalArgumentException | IOException error) {
                values.clear();
            }
            return values;
        }

        private static boolean hasReadScope(String grants) {
            if (grants == null) return false;
            List<String> scopes = Arrays.asList(grants.split("[, ]+"));
            return scopes.contains("read") || scopes.contains("read_all");
        }

        private static void reply(Socket client, boolean accepted) {
            String message = accepted
                    ? "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width, initial-scale=1\">"
                        + "<title>S-Riders</title><h1>Strava returned to your phone</h1>"
                        + "<p>Open S-Riders to see the connection status.</p>"
                        + "<p><a href=\"intent://authorization/strava#Intent;scheme=sriders;package=io.sriders.app;end\">"
                        + "Open S-Riders</a></p>"
                    : "This callback was not accepted.";
            String response = "HTTP/1.1 " + (accepted ? "200 OK" : "400 Bad Request")
                    + "\r\nContent-Type: " + (accepted ? "text/html" : "text/plain") + "; charset=utf-8\r\nCache-Control: no-store\r\n"
                    + "Referrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\n"
                    + "Connection: close\r\nContent-Length: " + message.length() + "\r\n\r\n" + message;
            try {
                client.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
            } catch (IOException ignored) {
                // Browser navigation or a speculative connection may close before reading the response.
            }
        }

        @Override public synchronized void close() {
            closed = true;
            try { server.close(); } catch (IOException ignored) { /* Always mark the flow cancelled. */ }
        }
    }

    static final class Tokens {
        final String clientId;
        final String secret;
        final String access;
        final String refresh;
        final long expiresAt;
        String athleteId;

        Tokens(String clientId, String secret, String access, String refresh, long expiresAt, String athleteId) {
            this.clientId = clientId;
            this.secret = secret;
            this.access = access;
            this.refresh = refresh;
            this.expiresAt = expiresAt;
            this.athleteId = athleteId;
        }
    }

    interface Store {
        boolean exists();
        Tokens load() throws IOException;
        void save(Tokens tokens) throws IOException;
        void clear() throws IOException;
    }

    /** One atomic, authenticated credential envelope, held outside backups and keyed by Android Keystore. */
    private static final class EncryptedStore implements Store {
        private static final String ALIAS = "io.sriders.app.strava-oauth-v1";
        private static final String KEYSTORE = "AndroidKeyStore";
        private static final String CIPHER = "AES/GCM/NoPadding";
        private static final int IV_BYTES = 12;
        private final Path file;

        EncryptedStore(Path directory) { file = directory.resolve("strava-oauth-v1"); }

        @Override public boolean exists() { return Files.isRegularFile(file); }

        @Override public Tokens load() throws IOException {
            if (!exists()) throw new AuthenticationException();
            try (InputStream input = Files.newInputStream(file)) {
                byte[] blob = bounded(input, 12_288, Long.MAX_VALUE);
                if (blob.length <= IV_BYTES + 16) throw new IOException("Unreadable Strava credentials.");
                SecretKey key = (SecretKey) keyStore().getKey(ALIAS, null);
                if (key == null) throw new AuthenticationException();
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, blob, 0, IV_BYTES));
                cipher.updateAAD(ALIAS.getBytes(StandardCharsets.US_ASCII));
                byte[] plain = cipher.doFinal(blob, IV_BYTES, blob.length - IV_BYTES);
                try {
                    JSONObject json = object(plain);
                    return new Tokens(json.getString("client"), json.getString("secret"), json.getString("access"),
                            json.getString("refresh"), json.getLong("expires"), exactId(json.getString("athlete")));
                } finally {
                    Arrays.fill(plain, (byte) 0);
                }
            } catch (JSONException | GeneralSecurityException | java.security.ProviderException failure) {
                throw new IOException("The phone could not read its Strava credentials.");
            }
        }

        @Override public void save(Tokens t) throws IOException {
            try {
                SecretKey key = (SecretKey) keyStore().getKey(ALIAS, null);
                if (key == null) {
                    KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
                    generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT).setKeySize(256)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
                    key = generator.generateKey();
                }
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.ENCRYPT_MODE, key);
                cipher.updateAAD(ALIAS.getBytes(StandardCharsets.US_ASCII));
                byte[] iv = cipher.getIV();
                if (iv.length != IV_BYTES) throw new IOException("Unexpected Strava credential nonce.");
                byte[] plain = new JSONObject().put("client", t.clientId).put("secret", t.secret).put("access", t.access)
                        .put("refresh", t.refresh).put("expires", t.expiresAt).put("athlete", t.athleteId)
                        .toString().getBytes(StandardCharsets.UTF_8);
                byte[] encrypted;
                try { encrypted = cipher.doFinal(plain); } finally { Arrays.fill(plain, (byte) 0); }
                Path staging = Files.createTempFile(file.getParent(), ".strava-", ".tmp");
                try {
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(staging.toFile())) {
                        out.write(iv);
                        out.write(encrypted);
                        out.getFD().sync();
                    }
                    Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(staging);
                }
            } catch (JSONException | GeneralSecurityException | java.security.ProviderException failure) {
                throw new IOException("The phone could not save its Strava credentials.");
            }
        }

        @Override public void clear() throws IOException {
            Files.deleteIfExists(file);
            try {
                keyStore().deleteEntry(ALIAS);
            } catch (GeneralSecurityException | java.security.ProviderException failure) {
                throw new IOException("The phone could not remove its Strava encryption key.");
            }
        }

        private static KeyStore keyStore() throws GeneralSecurityException, IOException {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            return store;
        }
    }
}
