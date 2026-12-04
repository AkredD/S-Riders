package io.sriders.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.HttpsURLConnection;

/** Mock calendar and transport checks. Uses Android's JsonReader API and never opens a real connection. */
public final class IntervalsIntegrationTest {
    private static final String MOCK_KEY = "synthetic-intervals-key";
    private static final LocalDate FROM = LocalDate.of(2026, 11, 6);
    private static final LocalDate TO = FROM.plusDays(2);
    private static final String CALENDAR = """
            [
              {"category":"WORKOUT","type":"Ride","id":100,"start_date_local":"2026-11-08T23:30:00","name":"Late ride"},
              {"category":"NOTE","type":"Ride","id":101,"start_date_local":"2026-11-06T08:00:00","name":"Note"},
              {"category":"WORKOUT","type":"Run","id":102,"start_date_local":"2026-11-06T08:00:00","name":"Run"},
              {"category":"WORKOUT","type":"VirtualRide","id":103,"start_date_local":"2026-11-06T00:01:00+09:00",
                "name":"  Rodillo  ","workout_doc":{"steps":[{"duration":300}]}},
              {"category":"WORKOUT","type":"GravelRide","id":104,"start_date_local":"2026-11-09T08:00:00","name":"Beyond"},
              {"category":"WORKOUT","type":"Ride","id":100,"start_date_local":"2026-11-08T20:00:00","name":"Duplicate"},
              {"category":"WORKOUT","type":"Ride","id":"not an id","start_date_local":"2026-11-07","name":"Bad ID"}
            ]
            """;

    public static void main(String[] args) throws Exception {
        validatesBeforeSaving();
        calendarAndDownload();
        rideHistoryAndOriginals();
        failedRequestsCloseAndDoNotForward();
        sizeAndInterruption();
        concurrentDisconnectWins();
        System.out.println("Intervals.icu mocked integration checks passed");
    }

    private static void validatesBeforeSaving() throws Exception {
        Store store = new Store();
        Requests requests = new Requests();
        IntervalsIntegration integration = new IntervalsIntegration(store, requests);
        Response rejected = requests.enqueue(403, "unused");
        expect(IntervalsIntegration.AuthenticationException.class, () -> integration.configure(MOCK_KEY));
        check(rejected.disconnected && !store.exists(), "invalid credentials are not stored");
        Response wrongFormat = requests.enqueue(200, "{}");
        expect(IOException.class, () -> integration.configure(MOCK_KEY));
        check(wrongFormat.disconnected && !store.exists(), "calendar response must be an array");
        Response accepted = requests.enqueue(200, "[]");
        integration.configure("  " + MOCK_KEY + "  ");
        check(accepted.disconnected && integration.isConfigured() && MOCK_KEY.equals(store.value), "valid key saved after a calendar response");
        check(accepted.url.getQuery().contains("category=WORKOUT"), "validation requests a read-only workout calendar");
        Response replacementDenied = requests.enqueue(401, "unused");
        expect(IntervalsIntegration.AuthenticationException.class, () -> integration.configure("rejected-other-key"));
        check(replacementDenied.disconnected && MOCK_KEY.equals(store.value), "failed replacement leaves the prior key usable");
        expect(IntervalsIntegration.AuthenticationException.class, () -> integration.configure("local key with spaces"));
        check(requests.pending.isEmpty(), "invalid local key never opens a connection");
        integration.disconnect();
        check(!integration.isConfigured(), "disconnect removes configured credentials");
    }

    private static void calendarAndDownload() throws Exception {
        Store store = new Store(MOCK_KEY);
        Requests requests = new Requests();
        IntervalsIntegration integration = new IntervalsIntegration(store, requests);
        Response listing = requests.enqueue(200, CALENDAR);
        List<IntervalsIntegration.Workout> workouts = integration.workouts(FROM, TO);
        check(workouts.size() == 2 && workouts.get(0).id == 103 && workouts.get(1).id == 100, "cycling only, deduplicated and sorted");
        check(workouts.get(0).day.equals(FROM) && workouts.get(1).day.equals(TO), "keeps athlete's local day and inclusive range");
        check(workouts.get(0).title.equals("Rodillo"), "calendar title normalized");
        check(listing.url.toString().equals("https://intervals.icu/api/v1/athlete/0/events?category=WORKOUT&oldest=2026-11-06&newest=2026-11-08"),
                "calendar URL uses authorized athlete and exact dates");
        byte[] fixture = fitMarker();
        Response file = requests.enqueue(200, fixture);
        InputStream downloaded = integration.download(workouts.get(0));
        check(file.disconnected && file.streamClosed, "download fully consumes and closes the HTTPS request");
        check(file.url.getPath().equals("/api/v1/athlete/0/events/103/download.fit"), "official event download endpoint");
        check(Arrays.equals(downloaded.readAllBytes(), fixture), "downloaded bytes kept exactly");
        downloaded.close();
        for (int status : new int[]{404, 410, 204}) {
            Response missing = requests.enqueue(status, "");
            expect(IntervalsIntegration.WorkoutUnavailableException.class, () -> integration.download(workouts.get(0)));
            check(missing.disconnected, "unavailable event connection closes");
        }
        Response malformed = requests.enqueue(200, "not a FIT file");
        expect(IOException.class, () -> integration.download(workouts.get(0)));
        check(malformed.disconnected, "unexpected file bytes refused");
        Response limited = requests.enqueue(429, "");
        expect(IntervalsIntegration.RateLimitException.class, () -> integration.download(workouts.get(0)));
        check(limited.disconnected && !limited.streamOpened, "rate limit stops the request without download or retry");
    }

    private static void failedRequestsCloseAndDoNotForward() throws Exception {
        Store store = new Store(MOCK_KEY);
        Requests requests = new Requests();
        IntervalsIntegration integration = new IntervalsIntegration(store, requests);
        Response redirect = requests.enqueue(302, "");
        redirect.location = "https://example.test/record";
        expect(IOException.class, () -> integration.workouts(FROM, TO));
        check(redirect.disconnected && requests.opened == 1, "redirect is terminal and does not open a second connection");
        String basic = "Basic " + Base64.getEncoder().encodeToString(("API_KEY:" + MOCK_KEY).getBytes(StandardCharsets.US_ASCII));
        check(basic.equals(redirect.authorization), "personal Basic authentication goes only to intended peer");
        Response otherHost = requests.enqueue(200, "[]");
        otherHost.overrideHost = new URL("https://example.test/api/v1/athlete/0/events");
        expect(IOException.class, () -> integration.workouts(FROM, TO));
        check(otherHost.getRequestProperty("Authorization") == null && otherHost.disconnected, "outside host never receives an auth header");
        for (int status : new int[]{401, 403}) {
            Response denied = requests.enqueue(status, "");
            expect(IntervalsIntegration.AuthenticationException.class, () -> integration.workouts(FROM, TO));
            check(denied.disconnected, "denied calendar connection closes");
        }
    }

    private static void rideHistoryAndOriginals() throws Exception {
        Store store = new Store(MOCK_KEY);
        Requests requests = new Requests();
        IntervalsIntegration integration = new IntervalsIntegration(store, requests);
        Response history = requests.enqueue(200, """
                [
                  {"id":"i100","type":"Ride","file_type":"fit","name":"Enduro","start_date_local":"2026-11-06T00:01:00+09:00"},
                  {"id":"i200","type":"VirtualRide","file_type":"FIT.GZ","name":"  Base  ","start_date_local":"2026-11-08T23:59:00"},
                  {"id":"i300","type":"Run","file_type":"fit","start_date_local":"2026-11-07"},
                  {"id":"i400","type":"Ride","file_type":"tcx","start_date_local":"2026-11-07"},
                  {"id":"1234","type":"Ride","start_date_local":"2026-11-07"},
                  {"id":"i405/file","type":"Ride","start_date_local":"2026-11-07"},
                  {"id":"i100","type":"Ride","file_type":"fit","name":"Repeated","start_date_local":"2026-11-06"},
                  {"id":"i406","type":"Ride","file_type":"fit","start_date_local":"2026-11-09"}
                ]
                """);
        List<IntervalsIntegration.Ride> rides = integration.rides(FROM, TO);
        check(history.url.toString().equals("https://intervals.icu/api/v1/athlete/0/activities?oldest=2026-11-06&newest=2026-11-08"),
                "history uses the personal activities endpoint and local date range");
        check(rides.size() == 2 && rides.get(0).id.equals("i200") && rides.get(0).title.equals("Base")
                && rides.get(0).day.equals(TO) && rides.get(1).day.equals(FROM), "cycling FIT history keeps the original local day and filters unusable rows");
        byte[] original = fitMarker();
        Response gzipped = requests.enqueue(200, gzip(original, 0));
        gzipped.encoding = "gzip";
        try (InputStream downloaded = integration.downloadRide(rides.get(0))) {
            check(gzipped.streamClosed && gzipped.disconnected, "original gzip is read and connection closed before import");
            check(gzipped.url.getPath().equals("/api/v1/activity/i200/file"), "activity original endpoint avoids regenerated FIT");
            check(Arrays.equals(downloaded.readAllBytes(), original), "gzip framing does not change original FIT bytes");
        }
        Response bare = requests.enqueue(200, original);
        try (InputStream downloaded = integration.downloadRide(rides.get(1))) {
            check(bare.disconnected && Arrays.equals(downloaded.readAllBytes(), original), "bare original also retained exactly");
        }
        requests.enqueue(200, gzip("<tcx/>".getBytes(StandardCharsets.UTF_8), 0));
        expect(IntervalsIntegration.RideUnavailableException.class, () -> integration.downloadRide(rides.get(0)));
        for (int status : new int[]{404, 410, 204}) {
            requests.enqueue(status, "");
            expect(IntervalsIntegration.RideUnavailableException.class, () -> integration.downloadRide(rides.get(0)));
        }
        Response bomb = requests.enqueue(200, gzip(original, LocalLibrary.MAX_FILE_BYTES));
        try {
            integration.downloadRide(rides.get(0));
            throw new AssertionError("Expected the inflated original size to be checked");
        } catch (IOException expected) {
            check(expected.getMessage().contains("size limit") && bomb.disconnected, "gzip decompression enforces ride size cap");
        }
    }

    private static byte[] gzip(byte[] bytes, int suffixBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(bytes);
            byte[] zero = new byte[8192];
            while (suffixBytes > 0) {
                int count = Math.min(suffixBytes, zero.length);
                gzip.write(zero, 0, count);
                suffixBytes -= count;
            }
        }
        return output.toByteArray();
    }

    private static void sizeAndInterruption() throws Exception {
        Requests requests = new Requests();
        IntervalsIntegration integration = new IntervalsIntegration(new Store(MOCK_KEY), requests);
        requests.enqueue(200, CALENDAR);
        IntervalsIntegration.Workout workout = integration.workouts(FROM, TO).get(0);
        Response oversizeHeader = requests.enqueue(200, fitMarker());
        oversizeHeader.length = 1024L * 1024 + 1;
        expect(IOException.class, () -> integration.download(workout));
        check(oversizeHeader.disconnected && !oversizeHeader.streamOpened, "too-large declared length refuses before body read");
        Response oversizeBody = requests.enqueue(200, new byte[1024 * 1024 + 1]);
        oversizeBody.length = -1;
        expect(IOException.class, () -> integration.download(workout));
        check(oversizeBody.disconnected && oversizeBody.streamClosed, "undeclared body has the same size bound");
        Response truncated = requests.enqueue(200, fitMarker());
        truncated.length++;
        expect(IOException.class, () -> integration.download(workout));
        check(truncated.disconnected && truncated.streamClosed, "truncated body is not imported");
        int before = requests.opened;
        Thread.currentThread().interrupt();
        try {
            expect(java.io.InterruptedIOException.class, () -> integration.download(workout));
            check(requests.opened == before && Thread.currentThread().isInterrupted(), "interruption precedes request and remains set");
        } finally {
            Thread.interrupted();
        }
    }

    private static void concurrentDisconnectWins() throws Exception {
        Store store = new Store();
        Requests requests = new Requests();
        IntervalsIntegration integration = new IntervalsIntegration(store, requests);
        Response delayed = requests.enqueue(200, "[]");
        delayed.onStatus = integration::disconnect;
        expect(IOException.class, () -> integration.configure(MOCK_KEY));
        check(!integration.isConfigured() && delayed.disconnected, "late connection validation cannot restore a disconnected key");
    }

    private static byte[] fitMarker() {
        byte[] bytes = new byte[14];
        bytes[0] = 12;
        bytes[8] = '.';
        bytes[9] = 'F';
        bytes[10] = 'I';
        bytes[11] = 'T';
        return bytes;
    }

    private static <T extends IOException> void expect(Class<T> expected, Work work) throws IOException {
        try {
            work.run();
        } catch (IOException error) {
            if (expected.isInstance(error)) {
                return;
            }
            throw error;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    private static void check(boolean passed, String label) {
        if (!passed) {
            throw new AssertionError(label);
        }
    }

    @FunctionalInterface
    private interface Work {
        void run() throws IOException;
    }

    private static final class Store implements IntervalsIntegration.Credentials {
        private String value;

        Store() {}

        Store(String key) {
            value = key;
        }

        @Override public boolean exists() { return value != null; }

        @Override public String read() throws IOException {
            if (!exists()) {
                throw new IOException("No configured key");
            }
            return value;
        }

        @Override public void store(String key) { value = key; }
        @Override public void clear() { value = null; }
    }

    private static final class Requests implements IntervalsIntegration.ConnectionFactory {
        final Deque<Response> pending = new ArrayDeque<>();
        int opened;

        Response enqueue(int status, String body) throws IOException {
            return enqueue(status, body.getBytes(StandardCharsets.UTF_8));
        }

        Response enqueue(int status, byte[] body) throws IOException {
            Response response = new Response(status, body);
            pending.add(response);
            return response;
        }

        @Override public HttpsURLConnection open(URL url) {
            opened++;
            Response next = pending.removeFirst();
            next.url = url;
            return next;
        }
    }

    private static final class Response extends HttpsURLConnection {
        final int status;
        final byte[] body;
        URL url;
        URL overrideHost;
        long length;
        String location;
        String encoding;
        String authorization;
        boolean disconnected;
        boolean streamOpened;
        boolean streamClosed;
        Work onStatus;

        Response(int status, byte[] body) throws IOException {
            super(new URL("https://intervals.icu/"));
            this.status = status;
            this.body = body;
            this.length = body.length;
        }

        @Override public URL getURL() { return overrideHost == null ? url : overrideHost; }
        @Override public String getCipherSuite() { return "mock"; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public void disconnect() { disconnected = true; }
        @Override public long getContentLengthLong() { return length; }

        @Override public int getResponseCode() throws IOException {
            check(!getInstanceFollowRedirects() && !getUseCaches(), "per-request redirects and caching disabled");
            check(getReadTimeout() > 0 && getConnectTimeout() > 0, "timeouts are set before connect");
            check(getRequestMethod().equals("GET"), "only read-only requests sent");
            authorization = getRequestProperty("Authorization");
            if (onStatus != null) {
                onStatus.run();
            }
            return status;
        }

        @Override public String getHeaderField(String name) {
            if ("Location".equalsIgnoreCase(name)) {
                return location;
            }
            return "Content-Encoding".equalsIgnoreCase(name) ? encoding : null;
        }

        @Override public InputStream getInputStream() {
            streamOpened = true;
            return new ByteArrayInputStream(body) {
                @Override public void close() {
                    streamClosed = true;
                }
            };
        }
    }
}
