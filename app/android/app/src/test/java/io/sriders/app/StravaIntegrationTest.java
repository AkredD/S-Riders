package io.sriders.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Synthetic OAuth, real IPv4 loopback, synthetic provider responses. No account or public network required. */
public final class StravaIntegrationTest {
    private static final String CLIENT = "12345";
    private static final String SECRET = "synthetic-local-only";
    private static final String ID = "9123456789012345678";

    public static void main(String[] args) throws Exception {
        routeLinks();
        callbackAndExchange();
        reportsTokenExchangeFailureAfterBrowserReturn();
        declinedAndCancelled();
        paginationAndRefresh();
        invalidRefresh();
        System.out.println("Strava synthetic OAuth and route checks passed.");
    }

    private static void routeLinks() throws Exception {
        check(ID.equals(StravaIntegration.routeIdFromUrl("https://www.strava.com/routes/" + ID + "?src=share#map")));
        check(ID.equals(StravaIntegration.routeIdFromUrl("https://strava.com/routes/" + ID + "/")));
        for (String input : new String[] {"http://strava.com/routes/123", "https://strava.com.example/routes/123",
                "https://strava.com@other.example/routes/123", "https://strava.com:444/routes/123",
                "https://strava.com/%72outes/123", "https://www.strava.com/routes/-1", "https://strava.app.link/example",
                "https://www.strava.com/routes/123/export_gpx", "https://www.strava.com/routes/9999999999999999999"}) {
            expect(IOException.class, () -> StravaIntegration.routeIdFromUrl(input));
        }
    }

    private static void callbackAndExchange() throws Exception {
        Memory store = new Memory();
        AtomicInteger calls = new AtomicInteger();
        StravaIntegration api = new StravaIntegration(store, (url, bearer, form, limit) -> {
            check("www.strava.com".equals(url.getHost()) && "https".equals(url.getProtocol()));
            switch (calls.incrementAndGet()) {
                case 1:
                    check("/oauth/token".equals(url.getPath()) && bearer == null);
                    check(form.contains("code=sample-code") && form.contains("client_secret=" + SECRET));
                    return bytes(tokenResponse("access", "refresh", 4_000_000_000L));
                case 2:
                    check("/api/v3/athlete".equals(url.getPath()) && "Bearer access".equals(bearer) && form == null);
                    return bytes("{\"id\":141}");
                case 3:
                    String basic = "Basic " + java.util.Base64.getEncoder().encodeToString(bytes(CLIENT + ":" + SECRET));
                    check("/oauth/revoke".equals(url.getPath()) && basic.equals(bearer));
                    check("token=refresh&token_type_hint=refresh_token".equals(form));
                    throw new IOException("Synthetic offline");
                default: throw new AssertionError("Unexpected provider request.");
            }
        });
        StravaIntegration.Authorization login = api.beginAuthorization(CLIENT, SECRET);
        check(!login.browserUrl.contains(SECRET));
        URI browser = URI.create(login.browserUrl);
        URI redirect = URI.create(query(browser, "redirect_uri"));
        check("127.0.0.1".equals(redirect.getHost()) && redirect.getPort() > 0);
        String state = query(browser, "state");
        check(state.length() >= 32);
        FutureTask<Void> work = start(api, login);
        check(callback(redirect, "state=wrong&code=sample-code&scope=read", null).startsWith("HTTP/1.1 400"));
        check(callback(redirect, "state=" + state + "&state=" + state + "&code=x&scope=read", null).startsWith("HTTP/1.1 400"));
        check(callback(redirect, "state=" + state + "&code=x&scope=read", "unrelated.invalid").startsWith("HTTP/1.1 400"));
        check(calls.get() == 0 && !store.exists());
        String result = callback(redirect, "state=" + state + "&code=sample-code&scope=read%2Cread_all", null);
        check(result.startsWith("HTTP/1.1 200") && result.contains("scheme=sriders;package=io.sriders.app")
                && !result.contains(state) && !result.contains("sample-code") && !result.contains(SECRET));
        work.get(5, TimeUnit.SECONDS);
        check(store.exists() && "141".equals(store.load().athleteId) && calls.get() == 2);
        expect(IOException.class, () -> api.finishAuthorization(login));
        api.disconnect();
        check(!store.exists() && calls.get() == 3);
    }

    private static void reportsTokenExchangeFailureAfterBrowserReturn() throws Exception {
        Memory store = new Memory();
        StravaIntegration api = new StravaIntegration(store, (u, b, f, l) -> bytes("{}"));
        StravaIntegration.Authorization login = api.beginAuthorization(CLIENT, SECRET);
        URI browser = URI.create(login.browserUrl);
        URI redirect = URI.create(query(browser, "redirect_uri"));
        FutureTask<Void> job = start(api, login);
        check(callback(redirect, "state=" + query(browser, "state") + "&code=sample-code&scope=read", null)
                .contains("Open S-Riders"));
        try {
            job.get(5, TimeUnit.SECONDS);
            throw new AssertionError("Expected a token exchange failure.");
        } catch (ExecutionException error) {
            check(error.getCause() instanceof StravaIntegration.AuthorizationFailure failure
                    && failure.step == StravaIntegration.AuthorizationStep.TOKEN_EXCHANGE && !store.exists());
        }
    }

    private static void declinedAndCancelled() throws Exception {
        StravaIntegration api = new StravaIntegration(new Memory(), (u, b, f, l) -> { throw new AssertionError(); });
        StravaIntegration.Authorization first = api.beginAuthorization(CLIENT, SECRET);
        URI firstUrl = URI.create(first.browserUrl);
        FutureTask<Void> work = start(api, first);
        callback(URI.create(query(firstUrl, "redirect_uri")), "state=" + query(firstUrl, "state") + "&error=access_denied", null);
        expectWorker(StravaIntegration.AuthorizationDeniedException.class, work);
        StravaIntegration.Authorization second = api.beginAuthorization(CLIENT, SECRET);
        check(!query(firstUrl, "state").equals(query(URI.create(second.browserUrl), "state")));
        FutureTask<Void> next = start(api, second);
        second.close();
        expectWorker(StravaIntegration.AuthorizationDeniedException.class, next);
    }

    private static void paginationAndRefresh() throws Exception {
        Memory store = new Memory();
        store.save(new StravaIntegration.Tokens(CLIENT, SECRET, "expired", "old-refresh", 1, "141"));
        StringBuilder page = new StringBuilder("[");
        for (int i = 1; i <= 100; i++) {
            if (i > 1) page.append(',');
            page.append("{\"id\":").append(i).append(",\"name\":\"Route\"}");
        }
        page.append(']');
        AtomicInteger calls = new AtomicInteger();
        StravaIntegration api = new StravaIntegration(store, (url, bearer, form, limit) -> {
            switch (calls.incrementAndGet()) {
                case 1:
                    check("/oauth/token".equals(url.getPath()) && form.contains("refresh_token=old-refresh") && bearer == null);
                    return bytes(tokenResponse("fresh", "rotated", 4_000_000_000L));
                case 2:
                    check("/api/v3/athletes/141/routes".equals(url.getPath()) && "page=1&per_page=100".equals(url.getQuery()));
                    check("Bearer fresh".equals(bearer) && form == null);
                    return bytes(page.toString());
                case 3:
                    check("page=2&per_page=100".equals(url.getQuery()));
                    return bytes("[{\"id\":7},{\"id_str\":\"" + ID + "\",\"name\":\"Last route\"}]");
                case 4:
                    check(("/api/v3/routes/" + ID + "/export_gpx").equals(url.getPath()));
                    return bytes("<gpx/>");
                case 5: throw new StravaIntegration.RouteUnavailableException();
                case 6: throw new StravaIntegration.RateLimitException();
                default: throw new AssertionError("Unexpected provider request.");
            }
        });
        List<StravaIntegration.Route> routes = api.routes();
        check(routes.size() == 101 && ID.equals(routes.get(100).id) && "Last route".equals(routes.get(100).name));
        check("rotated".equals(store.load().refresh));
        try (InputStream input = api.download(ID)) { check("<gpx/>".equals(read(input))); }
        expect(StravaIntegration.RouteUnavailableException.class, () -> api.download(ID));
        expect(StravaIntegration.RateLimitException.class, api::routes);
        check(api.isConfigured());
    }

    private static void invalidRefresh() throws Exception {
        Memory store = new Memory();
        store.save(new StravaIntegration.Tokens(CLIENT, SECRET, "old", "revoked", 4_000_000_000L, "141"));
        AtomicInteger calls = new AtomicInteger();
        StravaIntegration api = new StravaIntegration(store, (url, b, form, l) -> {
            if (calls.incrementAndGet() == 1) check(url.getPath().endsWith("/export_gpx"));
            else check("/oauth/token".equals(url.getPath()) && form.contains("refresh_token=revoked"));
            throw new StravaIntegration.AuthenticationException();
        });
        expect(StravaIntegration.AuthenticationException.class, () -> api.download(ID));
        check(calls.get() == 2 && !api.isConfigured());
    }

    private static String tokenResponse(String access, String refresh, long expires) {
        return "{\"access_token\":\"" + access + "\",\"refresh_token\":\"" + refresh + "\",\"expires_at\":" + expires + "}";
    }

    private static FutureTask<Void> start(StravaIntegration api, StravaIntegration.Authorization auth) {
        FutureTask<Void> work = new FutureTask<>(() -> { api.finishAuthorization(auth); return null; });
        Thread thread = new Thread(work, "synthetic-strava-callback");
        thread.setDaemon(true);
        thread.start();
        return work;
    }

    private static String callback(URI redirect, String query, String hostOverride) throws IOException {
        String host = hostOverride == null ? redirect.getHost() + ":" + redirect.getPort() : hostOverride;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(redirect.getHost(), redirect.getPort()), 2000);
            socket.setSoTimeout(2500);
            String get = "GET " + redirect.getPath() + "?" + query + " HTTP/1.1\r\nHost: " + host + "\r\n\r\n";
            socket.getOutputStream().write(bytes(get));
            return read(socket.getInputStream());
        }
    }

    private static String query(URI uri, String name) throws IOException {
        for (String pair : uri.getRawQuery().split("&")) {
            if (pair.startsWith(name + "=")) return URLDecoder.decode(pair.substring(name.length() + 1), "UTF-8");
        }
        throw new AssertionError("Missing browser query parameter.");
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int count;
        while ((count = input.read(buffer)) != -1) out.write(buffer, 0, count);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static void check(boolean result) { if (!result) throw new AssertionError("Unexpected Strava fixture result."); }

    private static void expect(Class<? extends IOException> type, Work action) throws Exception {
        try { action.run(); }
        catch (IOException error) { if (type.isInstance(error)) return; throw error; }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void expectWorker(Class<? extends IOException> type, FutureTask<Void> job) throws Exception {
        try { job.get(5, TimeUnit.SECONDS); }
        catch (ExecutionException error) { if (type.isInstance(error.getCause())) return; throw error; }
        throw new AssertionError("Expected worker error.");
    }

    private interface Work { void run() throws IOException; }

    private static final class Memory implements StravaIntegration.Store {
        private StravaIntegration.Tokens data;
        public boolean exists() { return data != null; }
        public StravaIntegration.Tokens load() throws IOException {
            if (data == null) throw new StravaIntegration.AuthenticationException();
            return data;
        }
        public void save(StravaIntegration.Tokens data) { this.data = data; }
        public void clear() { data = null; }
    }
}
