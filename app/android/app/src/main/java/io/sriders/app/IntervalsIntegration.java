package io.sriders.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.JsonReader;
import android.util.JsonToken;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.ProviderException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

/**
 * Read-only personal calendar access. Intervals.icu documents athlete 0, Basic authentication and event endpoints at
 * https://intervals.icu/api/v1/docs and https://forum.intervals.icu/t/api-access-to-intervals-icu/609.
 * Call network and credential-changing operations on a worker thread.
 */
final class IntervalsIntegration {
    private static final String HOST = "intervals.icu";
    private static final String EVENTS = "/api/v1/athlete/0/events";
    private static final String ACTIVITIES = "/api/v1/athlete/0/activities";
    private static final String ACTIVITY_FILE = "/api/v1/activity/";
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final long RESPONSE_TIMEOUT_MS = 20_000;
    private static final int MAX_CALENDAR_BYTES = 2 * 1024 * 1024;
    private static final int MAX_FIT_BYTES = 1024 * 1024;
    private static final int MAX_COMPRESSED_RIDE_BYTES = LocalLibrary.MAX_FILE_BYTES + 64 * 1024;
    private static final int MAX_EVENTS = 2048;
    private static final int MAX_API_KEY_LENGTH = 512;
    private static final Pattern RIDE_ID = Pattern.compile("i[0-9]{1,20}");
    private static final Object CREDENTIAL_LOCK = new Object();
    private static long credentialRevision;

    private final Credentials credentials;
    private final ConnectionFactory connectionFactory;

    IntervalsIntegration(Context app) {
        this(new AndroidCredentials(app.getNoBackupFilesDir().toPath()),
                url -> (HttpsURLConnection) url.openConnection());
    }

    IntervalsIntegration(Credentials credentials, ConnectionFactory connectionFactory) {
        this.credentials = credentials;
        this.connectionFactory = connectionFactory;
    }

    static final class Workout {
        final long id;
        final LocalDate day;
        final String title;

        private Workout(long id, LocalDate day, String title) {
            this.id = id;
            this.day = day;
            this.title = title;
        }
    }

    static final class Ride {
        final String id;
        final LocalDate day;
        final String title;

        Ride(String id, LocalDate day, String title) {
            if (!validRideId(id) || day == null || day.getYear() < 1 || day.getYear() > 9999) {
                throw new IllegalArgumentException("An Intervals ride needs a valid activity ID and a recorded date.");
            }
            this.id = id;
            this.day = day;
            this.title = FileImport.cleanTitle(title == null ? "" : title);
        }
    }

    static boolean validRideId(String id) {
        return id != null && RIDE_ID.matcher(id).matches();
    }

    static final class AuthenticationException extends IOException {
        private static final long serialVersionUID = 1L;

        private AuthenticationException(String message) {
            super(message);
        }
    }

    static final class WorkoutUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        private WorkoutUnavailableException() {
            super("Intervals.icu has no FIT workout file for this event.");
        }
    }

    static final class RideUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        private RideUnavailableException() {
            super("Intervals.icu has no original FIT file for this ride.");
        }
    }

    static final class RateLimitException extends IOException {
        private static final long serialVersionUID = 1L;

        private RateLimitException() {
            super("Intervals.icu is limiting requests. Try again later.");
        }
    }

    boolean isConfigured() {
        return credentials.exists();
    }

    void configure(String apiKey) throws IOException {
        String candidate = normalizeKey(apiKey);
        long revision;
        synchronized (CREDENTIAL_LOCK) {
            revision = credentialRevision;
        }
        LocalDate today = LocalDate.now();
        fetchCalendar(candidate, today, today);
        synchronized (CREDENTIAL_LOCK) {
            checkInterrupted();
            verifyRevision(revision);
            credentials.store(candidate);
            credentialRevision++;
        }
    }

    void disconnect() throws IOException {
        synchronized (CREDENTIAL_LOCK) {
            credentialRevision++;
            credentials.clear();
        }
    }

    /** Local calendar dates, both endpoints inclusive. */
    List<Workout> workouts(LocalDate from, LocalDate to) throws IOException {
        validateDateRange(from, to);
        AuthorizedKey key = authorization();
        List<Workout> workouts = fetchCalendar(key.value, from, to);
        verifyAuthorization(key);
        return workouts;
    }

    /** Downloads one event. The caller validates and imports the FIT with the local workout importer. */
    InputStream download(Workout workout) throws IOException {
        Objects.requireNonNull(workout, "workout");
        AuthorizedKey key = authorization();
        byte[] bytes = get(EVENTS + "/" + workout.id + "/download.fit", key.value, ResponseType.WORKOUT);
        verifyAuthorization(key);
        if (bytes.length == 0) {
            throw new WorkoutUnavailableException();
        }
        if (!hasFitSignature(bytes)) {
            throw new IOException("Intervals.icu returned an invalid FIT workout file.");
        }
        return new ByteArrayInputStream(bytes);
    }

    /** Returns cycling activities with a potentially available original FIT. Dates use the athlete's calendar. */
    List<Ride> rides(LocalDate from, LocalDate to) throws IOException {
        validateDateRange(from, to);
        AuthorizedKey key = authorization();
        String query = ACTIVITIES + dateParams(from, to);
        List<Ride> rides = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        for (ListedItem item : fetchItems(query, key.value, from, to)) {
            if (validRideId(item.id) && originalMayBeFit(item.fileType) && listed.add(item.id)) {
                rides.add(new Ride(item.id, item.day, item.title));
            }
        }
        verifyAuthorization(key);
        rides.sort(Comparator.comparing((Ride ride) -> ride.day).reversed().thenComparing(ride -> ride.id));
        return Collections.unmodifiableList(rides);
    }

    /** Unwraps the service's gzip envelope to recover the exact original FIT bytes. */
    InputStream downloadRide(Ride ride) throws IOException {
        Objects.requireNonNull(ride, "ride");
        AuthorizedKey key = authorization();
        // /fit-file regenerates the recording with edits; /file returns the source.
        // https://forum.intervals.icu/t/intervals-icu-api-integration-cookbook/80090
        byte[] bytes = get(ACTIVITY_FILE + ride.id + "/file", key.value, ResponseType.ORIGINAL);
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream original = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                bytes = readBounded(original, LocalLibrary.MAX_FILE_BYTES, 0);
            }
        }
        verifyAuthorization(key);
        if (bytes.length > LocalLibrary.MAX_FILE_BYTES) {
            throw new IOException("The Intervals.icu original FIT exceeds the local ride size limit.");
        }
        if (!hasFitSignature(bytes)) {
            throw new RideUnavailableException();
        }
        return new ByteArrayInputStream(bytes);
    }

    private static boolean hasFitSignature(byte[] bytes) {
        return bytes.length >= 14 && bytes[8] == '.' && bytes[9] == 'F' && bytes[10] == 'I' && bytes[11] == 'T';
    }

    private static boolean originalMayBeFit(String fileType) {
        return switch (fileType.toLowerCase(Locale.ROOT)) {
            case "", "fit", "fit.gz" -> true;
            default -> false;
        };
    }

    private static void validateDateRange(LocalDate from, LocalDate to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (to.isBefore(from) || from.getYear() < 1 || to.getYear() > 9999) {
            throw new IllegalArgumentException("Choose a valid Intervals.icu calendar date range.");
        }
    }

    private static String dateParams(LocalDate from, LocalDate to) {
        return "?oldest=" + from + "&newest=" + to;
    }

    private AuthorizedKey authorization() throws IOException {
        synchronized (CREDENTIAL_LOCK) {
            return new AuthorizedKey(credentials.read(), credentialRevision);
        }
    }

    private static void verifyAuthorization(AuthorizedKey key) throws IOException {
        synchronized (CREDENTIAL_LOCK) {
            checkInterrupted();
            verifyRevision(key.revision);
        }
    }

    private static void verifyRevision(long revision) throws IOException {
        if (credentialRevision != revision) {
            throw new IOException("The Intervals.icu connection changed. Try again with the current connection.");
        }
    }

    private List<Workout> fetchCalendar(String key, LocalDate from, LocalDate to) throws IOException {
        String query = EVENTS + "?category=WORKOUT&oldest=" + from + "&newest=" + to;
        List<Workout> workouts = new ArrayList<>();
        Set<Long> listed = new HashSet<>();
        for (ListedItem item : fetchItems(query, key, from, to)) {
            if (item.category.equals("WORKOUT")) {
                try {
                    long id = Long.parseLong(item.id);
                    if (id > 0 && listed.add(id)) {
                        workouts.add(new Workout(id, item.day, item.title));
                    }
                } catch (NumberFormatException exception) {
                    // This row cannot identify a calendar workout.
                }
            }
        }
        workouts.sort(Comparator.comparing((Workout workout) -> workout.day).thenComparingLong(workout -> workout.id));
        return Collections.unmodifiableList(workouts);
    }

    private List<ListedItem> fetchItems(String query, String key, LocalDate from, LocalDate to) throws IOException {
        byte[] response = get(query, key, ResponseType.LIST);
        List<ListedItem> items = new ArrayList<>();
        try (JsonReader events = new JsonReader(new InputStreamReader(new ByteArrayInputStream(response),
                StandardCharsets.UTF_8.newDecoder()))) {
            events.beginArray();
            for (int count = 0; events.hasNext(); count++) {
                checkInterrupted();
                if (count >= MAX_EVENTS) {
                    throw new IOException("Intervals.icu returned too many records. Choose a smaller date range.");
                }
                ListedItem item = readItem(events, from, to);
                if (item != null) {
                    items.add(item);
                }
            }
            events.endArray();
            if (events.peek() != JsonToken.END_DOCUMENT) {
                throw new IOException("Intervals.icu returned unreadable calendar data.");
            }
        } catch (IllegalStateException exception) {
            throw new IOException("Intervals.icu returned unreadable calendar data.", exception);
        }
        return items;
    }

    private record ListedItem(String id, LocalDate day, String title, String category, String fileType) {}

    private static ListedItem readItem(JsonReader event, LocalDate from, LocalDate to) throws IOException {
        event.beginObject();
        String category = "";
        String sport = "";
        String title = "";
        String date = "";
        String id = "";
        String fileType = "";
        while (event.hasNext()) {
            switch (event.nextName()) {
                case "category": category = text(event); break;
                case "type": sport = text(event); break;
                case "name": title = text(event); break;
                case "start_date_local": date = text(event); break;
                case "id": id = text(event); break;
                case "file_type": fileType = text(event); break;
                default: event.skipValue();
            }
        }
        event.endObject();
        if (!isCycling(sport) || id.isEmpty()) {
            return null;
        }
        try {
            if (date.length() < 10 || (date.length() > 10 && date.charAt(10) != 'T')) {
                return null;
            }
            LocalDate day = LocalDate.parse(date.substring(0, 10));
            if (day.isBefore(from) || day.isAfter(to)) {
                return null;
            }
            return new ListedItem(id, day, FileImport.cleanTitle(title), category, fileType);
        } catch (DateTimeParseException exception) {
            return null;
        }
    }

    private static String text(JsonReader reader) throws IOException {
        JsonToken token = reader.peek();
        if (token == JsonToken.STRING || token == JsonToken.NUMBER) {
            return reader.nextString();
        }
        reader.skipValue();
        return "";
    }

    private static boolean isCycling(String sport) {
        return switch (sport) {
            case "Ride", "VirtualRide", "GravelRide", "MountainBikeRide", "EBikeRide", "EMountainBikeRide",
                    "TrackRide", "Cyclocross", "Handcycle", "Velomobile" -> true;
            default -> false;
        };
    }

    private enum ResponseType {
        LIST(MAX_CALENDAR_BYTES), WORKOUT(MAX_FIT_BYTES), ORIGINAL(MAX_COMPRESSED_RIDE_BYTES);

        final int maxBytes;

        ResponseType(int maxBytes) {
            this.maxBytes = maxBytes;
        }
    }

    private byte[] get(String resource, String apiKey, ResponseType type) throws IOException {
        checkInterrupted();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RESPONSE_TIMEOUT_MS);
        URL url = new URL("https", HOST, resource);
        HttpsURLConnection connection = connectionFactory.open(url);
        try {
            URL actual = connection.getURL();
            if (!"https".equals(actual.getProtocol()) || !HOST.equals(actual.getHost())
                    || (actual.getPort() != -1 && actual.getPort() != 443) || actual.getUserInfo() != null) {
                throw new IOException("Refused to send the API key outside Intervals.icu.");
            }
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", type == ResponseType.LIST ? "application/json" : "application/octet-stream");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("Authorization", basicAuthorization(apiKey));
            int status = connection.getResponseCode();
            checkDeadline(deadline);
            if (status == HttpURLConnection.HTTP_UNAUTHORIZED || status == HttpURLConnection.HTTP_FORBIDDEN) {
                throw new AuthenticationException("Intervals.icu refused the API key. Check your key and calendar access.");
            }
            if (status == 429) {
                throw new RateLimitException();
            }
            if (status == HttpURLConnection.HTTP_NOT_FOUND || status == HttpURLConnection.HTTP_GONE
                    || status == HttpURLConnection.HTTP_NO_CONTENT) {
                if (type == ResponseType.WORKOUT) {
                    throw new WorkoutUnavailableException();
                }
                if (type == ResponseType.ORIGINAL) {
                    throw new RideUnavailableException();
                }
            }
            if (status >= 300 && status < 400) {
                throw new IOException("Intervals.icu redirected this request. The API key was not forwarded.");
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Intervals.icu returned HTTP " + status + ".");
            }
            String contentEncoding = connection.getContentEncoding();
            if (contentEncoding != null && !contentEncoding.equalsIgnoreCase("identity")
                    && !(type == ResponseType.ORIGINAL && contentEncoding.equalsIgnoreCase("gzip"))) {
                throw new IOException("Intervals.icu returned an unsupported content encoding.");
            }
            long length = connection.getContentLengthLong();
            if (length > type.maxBytes) {
                throw new IOException("Intervals.icu returned more data than this app can import.");
            }
            try (InputStream input = connection.getInputStream()) {
                byte[] result = readBounded(input, type.maxBytes, deadline);
                if (length >= 0 && result.length != length) {
                    throw new IOException("Intervals.icu returned an incomplete response.");
                }
                return result;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readBounded(InputStream input, int limit, long deadline) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(limit, 16 * 1024));
        byte[] buffer = new byte[8192];
        while (true) {
            checkDeadline(deadline);
            int count = input.read(buffer, 0, Math.min(buffer.length, limit + 1 - output.size()));
            if (count == 0) {
                int next = input.read();
                if (next != -1) {
                    buffer[0] = (byte) next;
                    count = 1;
                } else {
                    count = -1;
                }
            }
            checkDeadline(deadline);
            if (count < 0) {
                return output.toByteArray();
            }
            if (count > limit - output.size()) {
                throw new IOException("An Intervals.icu response exceeded its size limit.");
            }
            output.write(buffer, 0, count);
        }
    }

    private static void checkDeadline(long deadline) throws IOException {
        checkInterrupted();
        if (deadline != 0 && System.nanoTime() - deadline >= 0) {
            throw new SocketTimeoutException("Timed out waiting for Intervals.icu.");
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Intervals.icu operation interrupted.");
        }
    }

    private static String basicAuthorization(String apiKey) {
        byte[] bytes = ("API_KEY:" + apiKey).getBytes(StandardCharsets.US_ASCII);
        try {
            return "Basic " + Base64.getEncoder().encodeToString(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static String normalizeKey(String key) throws AuthenticationException {
        String candidate = key == null ? "" : key.trim();
        if (candidate.isEmpty() || candidate.length() > MAX_API_KEY_LENGTH) {
            throw new AuthenticationException("Enter a valid Intervals.icu API key.");
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c < '!' || c > '~') {
                throw new AuthenticationException("Enter a valid Intervals.icu API key.");
            }
        }
        return candidate;
    }

    @FunctionalInterface
    interface ConnectionFactory {
        HttpsURLConnection open(URL url) throws IOException;
    }

    interface Credentials {
        boolean exists();
        String read() throws IOException;
        void store(String key) throws IOException;
        void clear() throws IOException;
    }

    private static final class AuthorizedKey {
        final String value;
        final long revision;

        AuthorizedKey(String value, long revision) {
            this.value = value;
            this.revision = revision;
        }
    }

    /** Only authenticated ciphertext is written. The AES key is generated and retained by Android Keystore. */
    private static final class AndroidCredentials implements Credentials {
        private static final String KEYSTORE = "AndroidKeyStore";
        private static final String ALIAS = "io.sriders.app.intervals-credential-v1";
        private static final String CIPHER = "AES/GCM/NoPadding";
        private static final int IV_BYTES = 12;
        private static final int TAG_BYTES = 16;
        private static final int HEADER_BYTES = 1 + IV_BYTES;
        private static final int STORAGE_LIMIT = HEADER_BYTES + MAX_API_KEY_LENGTH + TAG_BYTES;
        private static final byte VERSION = 1;
        private static final byte[] ASSOCIATED_DATA = ALIAS.getBytes(StandardCharsets.US_ASCII);
        private final Path file;

        AndroidCredentials(Path directory) {
            file = directory.resolve("intervals-credential-v1");
        }

        @Override public boolean exists() {
            return Files.isRegularFile(file);
        }

        @Override public String read() throws IOException {
            if (!exists()) {
                throw new IOException("Connect Intervals.icu before reading its calendar.");
            }
            try (InputStream input = Files.newInputStream(file)) {
                byte[] stored = readBounded(input, STORAGE_LIMIT, 0);
                if (stored.length <= HEADER_BYTES + TAG_BYTES || stored[0] != VERSION) {
                    throw new IOException("The saved Intervals.icu key could not be read. Add the key again.");
                }
                Key key = keystore().getKey(ALIAS, null);
                if (!(key instanceof SecretKey)) {
                    throw new IOException("The saved Intervals.icu key is unavailable. Add the key again.");
                }
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, stored, 1, IV_BYTES));
                cipher.updateAAD(ASSOCIATED_DATA);
                byte[] clear = cipher.doFinal(stored, HEADER_BYTES, stored.length - HEADER_BYTES);
                try {
                    return normalizeKey(new String(clear, StandardCharsets.US_ASCII));
                } finally {
                    Arrays.fill(clear, (byte) 0);
                }
            } catch (GeneralSecurityException | ProviderException exception) {
                throw new IOException("Android could not unlock the saved Intervals.icu key. Add the key again.", exception);
            }
        }

        @Override public void store(String apiKey) throws IOException {
            try {
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.ENCRYPT_MODE, keyForEncryption());
                cipher.updateAAD(ASSOCIATED_DATA);
                byte[] iv = cipher.getIV();
                if (iv.length != IV_BYTES) {
                    throw new IOException("Android returned an unsupported encryption nonce for the Intervals.icu key.");
                }
                byte[] clear = apiKey.getBytes(StandardCharsets.US_ASCII);
                byte[] encrypted;
                try {
                    encrypted = cipher.doFinal(clear);
                } finally {
                    Arrays.fill(clear, (byte) 0);
                }
                Path staging = Files.createTempFile(file.getParent(), ".intervals-credential-", ".tmp");
                try {
                    try (FileOutputStream output = new FileOutputStream(staging.toFile())) {
                        output.write(VERSION);
                        output.write(iv);
                        output.write(encrypted);
                        output.getFD().sync();
                    }
                    Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(staging);
                }
            } catch (GeneralSecurityException | ProviderException exception) {
                throw new IOException("Android could not encrypt the Intervals.icu key.", exception);
            }
        }

        @Override public void clear() throws IOException {
            Files.deleteIfExists(file);
            try {
                keystore().deleteEntry(ALIAS);
            } catch (GeneralSecurityException | ProviderException exception) {
                throw new IOException("Android could not remove the Intervals.icu encryption key.", exception);
            }
        }

        private static SecretKey keyForEncryption() throws GeneralSecurityException, IOException {
            Key key = keystore().getKey(ALIAS, null);
            if (key instanceof SecretKey secret) {
                return secret;
            }
            // Android's provider creates a random GCM IV each time Cipher is initialized for encryption.
            // https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build());
            return generator.generateKey();
        }

        private static KeyStore keystore() throws GeneralSecurityException, IOException {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            return store;
        }
    }
}
