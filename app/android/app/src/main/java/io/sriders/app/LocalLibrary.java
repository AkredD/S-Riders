package io.sriders.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Private originals and the metadata needed to locate, preview and archive them offline. */
public final class LocalLibrary {
    static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    static final int MAX_PREVIEW_POINTS = 768;
    static final int MAX_WORKOUT_PREVIEW = 16;
    private static final String ORIGINAL = "original";
    private static final String METADATA = "entry-v1";
    private static final String ARCHIVED = "archived";
    private static final String READY = "ready-sha256";
    private static final int METADATA_VERSION = 1;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern STAGING = Pattern.compile("\\.import-[0-9]{1,20}");
    // Activities and the sharing provider can use independent instances in the app process.
    private static final Object STORAGE_LOCK = new Object();
    private static final Set<Path> RECOVERED_DIRECTORIES = new HashSet<>();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public enum Kind { RIDE, ROUTE, WORKOUT }

    public enum Format {
        FIT("application/vnd.ant.fit"), GPX("application/gpx+xml"),
        ZWO("application/xml"), ERG("text/plain"), MRC("text/plain");

        public final String mimeType;

        Format(String mimeType) {
            this.mimeType = mimeType;
        }
    }

    public enum ImportError { EMPTY, TOO_LARGE, UNSUPPORTED_FORMAT, MALFORMED_FILE, WRONG_KIND }

    public enum WorkoutStepType { WARMUP, COOLDOWN, ACTIVE, RECOVERY, OPEN, REPEAT, OTHER }

    /** A file the library could read, but could not import. */
    public static final class ImportException extends IOException {
        private static final long serialVersionUID = 1L;
        public final ImportError reason;

        ImportException(ImportError reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    public static final class Point {
        public final double latitude;
        public final double longitude;
        /** NaN when the source has no elevation for this point. */
        public final double elevationMeters;
        public final boolean segmentStart;

        Point(double latitude, double longitude, double elevationMeters, boolean segmentStart) {
            this.latitude = latitude;
            this.longitude = longitude;
            this.elevationMeters = elevationMeters;
            this.segmentStart = segmentStart;
        }
    }

    public static final class WorkoutStep {
        public final WorkoutStepType type;
        /** -1 when completion does not depend on a fixed time. */
        public final long durationSeconds;
        /** NaN when the source has no explicit power target. */
        public final double powerLow;
        public final double powerHigh;
        public final boolean powerPercent;
        public final int repeatCount;

        WorkoutStep(WorkoutStepType type, long durationSeconds, double powerLow, double powerHigh,
                    boolean powerPercent, int repeatCount) {
            this.type = type;
            this.durationSeconds = durationSeconds;
            this.powerLow = powerLow;
            this.powerHigh = powerHigh;
            this.powerPercent = powerPercent;
            this.repeatCount = repeatCount;
        }
    }

    public static final class Entry {
        public final String id;
        public final String displayName;
        public final String title;
        public final Kind kind;
        public final Format format;
        public final String mimeType;
        public final long sizeBytes;
        public final long importedAtMillis;
        public final boolean archived;
        /** NaN when the distance or ascent is unavailable. */
        public final double distanceMeters;
        public final double ascentMeters;
        /** -1 when the duration or activity start is unavailable. */
        public final long durationSeconds;
        public final long activityAtMillis;
        /** Full number of eligible coordinates, independent of preview sampling. */
        public final int pointCount;
        /** Full track bounds in WGS84, or NaN when unavailable. */
        public final double minLatitude;
        public final double maxLatitude;
        public final double minLongitude;
        public final double maxLongitude;
        /** Bounded preview for find and import results. */
        public final List<Point> points;
        /** Number of steps represented by the workout, or zero when unknown. */
        public final int workoutStepCount;
        public final List<WorkoutStep> workoutSteps;

        private Entry(String id, String displayName, String title, Kind kind, Format format,
                      long sizeBytes, long importedAtMillis, boolean archived, double distanceMeters,
                      double ascentMeters, long durationSeconds, long activityAtMillis, int pointCount,
                      List<Point> points, double minLatitude, double maxLatitude, double minLongitude,
                      double maxLongitude, int workoutStepCount, List<WorkoutStep> workoutSteps) {
            this.id = id;
            this.displayName = displayName;
            this.title = title;
            this.kind = kind;
            this.format = format;
            mimeType = format.mimeType;
            this.sizeBytes = sizeBytes;
            this.importedAtMillis = importedAtMillis;
            this.archived = archived;
            this.distanceMeters = distanceMeters;
            this.ascentMeters = ascentMeters;
            this.durationSeconds = durationSeconds;
            this.activityAtMillis = activityAtMillis;
            this.pointCount = pointCount;
            this.points = Collections.unmodifiableList(points);
            this.minLatitude = minLatitude;
            this.maxLatitude = maxLatitude;
            this.minLongitude = minLongitude;
            this.maxLongitude = maxLongitude;
            this.workoutStepCount = workoutStepCount;
            this.workoutSteps = Collections.unmodifiableList(workoutSteps);
        }
    }

    public static final class ImportResult {
        public final Entry entry;
        public final boolean duplicate;

        private ImportResult(Entry entry, boolean duplicate) {
            this.entry = entry;
            this.duplicate = duplicate;
        }
    }

    @FunctionalInterface
    interface DirectorySync {
        void sync(Path directory) throws IOException;
    }

    private final Path directory;
    private final DirectorySync directorySync;

    public LocalLibrary(Context context) {
        this(new File(context.getNoBackupFilesDir(), "local-library").toPath(), LocalLibrary::syncDirectory);
    }

    LocalLibrary(Path directory, DirectorySync directorySync) {
        this.directory = directory.toAbsolutePath().normalize();
        this.directorySync = directorySync;
    }

    /** Both active and archived entries, newest import first. Load a preview with find. */
    public List<Entry> list() throws IOException {
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            File[] files = directory.toFile().listFiles((parent, name) -> ID.matcher(name).matches());
            if (files == null) {
                throw new IOException("Could not read the local library.");
            }
            List<Entry> entries = new ArrayList<>(files.length);
            for (File file : files) {
                checkInterrupted();
                entries.add(readEntry(file.toPath(), false));
            }
            entries.sort(Comparator.comparingLong((Entry entry) -> entry.importedAtMillis)
                    .reversed().thenComparing(entry -> entry.id));
            return Collections.unmodifiableList(entries);
        }
    }

    /** Returns the entry and its preview, or null if the ID is absent. */
    public Entry find(String id) throws IOException {
        synchronized (STORAGE_LOCK) {
            Path path = entryPath(id);
            if (path == null) {
                return null;
            }
            ensureDirectory();
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? readEntry(path, true) : null;
        }
    }

    /** Returns the private original of an existing entry, for read-only access. */
    public File originalFile(String id) throws IOException {
        synchronized (STORAGE_LOCK) {
            Path path = entryPath(id);
            if (path == null) {
                return null;
            }
            ensureDirectory();
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            readEntry(path, false);
            return path.resolve(ORIGINAL).toFile();
        }
    }

    /** Marks an entry archived or restored and returns its updated preview. */
    public Entry setArchived(String id, boolean archived) throws IOException {
        synchronized (STORAGE_LOCK) {
            Path path = entryPath(id);
            if (path == null) {
                throw new IOException("The file is no longer in the library.");
            }
            ensureDirectory();
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("The file is no longer in the library.");
            }
            Entry before = readEntry(path, true);
            if (before.archived == archived) {
                return before;
            }
            Path marker = path.resolve(ARCHIVED);
            if (archived) {
                Files.createFile(marker);
            } else {
                Files.delete(marker);
            }
            directorySync.sync(path);
            return readEntry(path, true);
        }
    }

    /** Imports a caller-owned stream. A null expected kind accepts any supported file type. */
    public ImportResult importFile(InputStream source, String displayName, Kind expectedKind) throws IOException {
        return importFile(source, displayName, expectedKind, false);
    }

    /** Imports a caller-owned stream, optionally limiting the picker to FIT and GPX content. */
    public ImportResult importFile(InputStream source, String displayName, Kind expectedKind, boolean fitOrGpxOnly)
            throws IOException {
        synchronized (STORAGE_LOCK) {
            checkInterrupted();
            ensureDirectory();
        }
        Path staging = Files.createTempDirectory(directory, ".import-");
        boolean published = false;
        try {
            MessageDigest digest = sha256();
            Path original = staging.resolve(ORIGINAL);
            long size = copy(source, original, digest);
            String id = hex(digest.digest());
            Path target = directory.resolve(id);
            synchronized (STORAGE_LOCK) {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return duplicate(target, expectedKind, fitOrGpxOnly, size);
                }
            }
            String name = safeFileName(displayName);
            FileImport.Parsed parsed = FileImport.parse(original, size, name);
            checkImportType(parsed.kind, parsed.format, expectedKind, fitOrGpxOnly);
            checkInterrupted();
            if (name.isEmpty()) {
                name = "Import." + parsed.format.name().toLowerCase(Locale.ROOT);
            }
            String title = FileImport.cleanTitle(parsed.title);
            if (title.isEmpty()) {
                int extension = name.lastIndexOf('.');
                title = extension > 0 ? name.substring(0, extension) : name;
            }
            Entry entry = new Entry(id, name, title, parsed.kind, parsed.format, size,
                    System.currentTimeMillis(), false, parsed.distanceMeters, parsed.ascentMeters,
                    parsed.durationSeconds, parsed.activityAtMillis, parsed.pointCount, parsed.points,
                    parsed.minLatitude, parsed.maxLatitude, parsed.minLongitude, parsed.maxLongitude,
                    parsed.workoutStepCount, parsed.workoutSteps);
            writeEntry(staging.resolve(METADATA), entry);
            writeReady(staging.resolve(READY), id);
            directorySync.sync(staging);
            synchronized (STORAGE_LOCK) {
                checkInterrupted();
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return duplicate(target, expectedKind, fitOrGpxOnly, size);
                }
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
                published = true;
                directorySync.sync(directory);
            }
            return new ImportResult(entry, false);
        } finally {
            if (!published) {
                // Only discard this call's unpublished copy. Committed originals are immutable.
                discardStaging(staging);
            }
        }
    }

    private ImportResult duplicate(Path target, Kind expectedKind, boolean fitOrGpxOnly, long size) throws IOException {
        checkInterrupted();
        Entry existing = readEntry(target, true);
        if (existing.sizeBytes != size || !existing.id.equals(hashOriginal(target.resolve(ORIGINAL)))) {
            throw new IOException("The existing original failed its integrity check.");
        }
        checkImportType(existing.kind, existing.format, expectedKind, fitOrGpxOnly);
        directorySync.sync(directory);
        return new ImportResult(existing, true);
    }

    private Path entryPath(String id) {
        return id != null && ID.matcher(id).matches() ? directory.resolve(id) : null;
    }

    private void ensureDirectory() throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directory);
            directorySync.sync(directory.getParent());
        }
        if (!RECOVERED_DIRECTORIES.contains(directory)) {
            recoverStaging();
            RECOVERED_DIRECTORIES.add(directory);
        }
    }

    private void recoverStaging() throws IOException {
        // The first caller scans before any import in this process can create an active staging directory.
        File[] stages = directory.toFile().listFiles((parent, name) -> STAGING.matcher(name).matches());
        if (stages == null) {
            throw new IOException("Could not check the local library for interrupted imports.");
        }
        for (File file : stages) {
            checkInterrupted();
            Path stage = file.toPath();
            if (!Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path ready = stage.resolve(READY);
            boolean readyMissing = Files.notExists(ready, LinkOption.NOFOLLOW_LINKS);
            Path original = stage.resolve(ORIGINAL);
            Path metadata = stage.resolve(METADATA);
            if (readyMissing && Files.notExists(metadata, LinkOption.NOFOLLOW_LINKS)) {
                discardStaging(stage);
                continue;
            }
            if (!readyMissing && (!Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS) || Files.size(ready) > 64)) {
                continue;
            }
            if (!Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Entry recovered;
            try {
                recovered = readEntry(stage, true);
            } catch (IOException exception) {
                // Preserve both files when a supposedly complete stage cannot be read.
                continue;
            }
            String id = hashOriginal(original);
            String expectedId = readyMissing ? "" : new String(Files.readAllBytes(ready), StandardCharsets.US_ASCII);
            if (!(id.equals(expectedId) || (expectedId.length() < 64 && id.startsWith(expectedId)))) {
                continue;
            }
            Path target = directory.resolve(id);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Entry existing = readEntry(target, false);
                    if (existing.sizeBytes == recovered.sizeBytes && id.equals(hashOriginal(target.resolve(ORIGINAL)))) {
                        discardStaging(stage);
                    }
                } catch (IOException exception) {
                    checkInterrupted();
                    // The ill-defined committed entry and the intact staging copy both remain recoverable.
                }
            } else {
                directorySync.sync(stage);
                Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
                directorySync.sync(directory);
            }
        }
    }

    private static String hashOriginal(Path path) throws IOException {
        MessageDigest digest = sha256();
        long length = 0;
        byte[] buffer = new byte[32 * 1024];
        try (InputStream input = Files.newInputStream(path)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                checkInterrupted();
                length += count;
                if (length > MAX_FILE_BYTES) {
                    throw new IOException("A local original is too large.");
                }
                digest.update(buffer, 0, count);
            }
        }
        return hex(digest.digest());
    }

    private static void writeReady(Path path, String id) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(path.toFile())) {
            stream.write(id.getBytes(StandardCharsets.US_ASCII));
            stream.getFD().sync();
        }
    }

    private static long copy(InputStream source, Path target, MessageDigest digest) throws IOException {
        long size = 0;
        byte[] buffer = new byte[32 * 1024];
        try (FileOutputStream stream = new FileOutputStream(target.toFile());
             BufferedOutputStream output = new BufferedOutputStream(stream)) {
            while (true) {
                checkInterrupted();
                int length = source.read(buffer, 0, (int) Math.min(buffer.length, MAX_FILE_BYTES + 1L - size));
                if (length == 0) {
                    int next = source.read();
                    if (next != -1) {
                        buffer[0] = (byte) next;
                        length = 1;
                    } else {
                        length = -1;
                    }
                }
                checkInterrupted();
                if (length < 0) {
                    break;
                }
                size += length;
                if (size > MAX_FILE_BYTES) {
                    throw new ImportException(ImportError.TOO_LARGE, "The file is over 16 MiB.");
                }
                output.write(buffer, 0, length);
                digest.update(buffer, 0, length);
            }
            if (size == 0) {
                throw new ImportException(ImportError.EMPTY, "This file is empty.");
            }
            output.flush();
            stream.getFD().sync();
        }
        return size;
    }

    private static void writeEntry(Path path, Entry entry) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(path.toFile());
             DataOutputStream output = new DataOutputStream(new BufferedOutputStream(stream))) {
            output.writeInt(METADATA_VERSION);
            output.writeUTF(entry.displayName);
            output.writeUTF(entry.title);
            output.writeUTF(entry.kind.name());
            output.writeUTF(entry.format.name());
            output.writeLong(entry.sizeBytes);
            output.writeLong(entry.importedAtMillis);
            output.writeDouble(entry.distanceMeters);
            output.writeDouble(entry.ascentMeters);
            output.writeLong(entry.durationSeconds);
            output.writeLong(entry.activityAtMillis);
            output.writeInt(entry.pointCount);
            output.writeInt(entry.points.size());
            for (Point point : entry.points) {
                output.writeDouble(point.latitude);
                output.writeDouble(point.longitude);
                output.writeDouble(point.elevationMeters);
                output.writeBoolean(point.segmentStart);
            }
            if (entry.workoutStepCount > 0) {
                output.writeByte(1); // optional workout metadata extension version
                output.writeInt(entry.workoutStepCount);
                output.writeInt(entry.workoutSteps.size());
                for (WorkoutStep step : entry.workoutSteps) {
                    output.writeUTF(step.type.name());
                    output.writeLong(step.durationSeconds);
                    output.writeDouble(step.powerLow);
                    output.writeDouble(step.powerHigh);
                    output.writeBoolean(step.powerPercent);
                    output.writeInt(step.repeatCount);
                }
            } else if (entry.pointCount > 0 && Double.isFinite(entry.minLatitude)) {
                output.writeByte(2); // full track bounds extension
                output.writeDouble(entry.minLatitude);
                output.writeDouble(entry.maxLatitude);
                output.writeDouble(entry.minLongitude);
                output.writeDouble(entry.maxLongitude);
            }
            output.flush();
            stream.getFD().sync();
        }
    }

    private static Entry readEntry(Path path, boolean includePreview) throws IOException {
        Path original = path.resolve(ORIGINAL);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path.resolve(METADATA), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("A local original is unavailable.");
        }
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(
                new FileInputStream(path.resolve(METADATA).toFile())))) {
            if (input.readInt() != METADATA_VERSION) {
                throw new IOException("A local file has unsupported metadata.");
            }
            String name = input.readUTF();
            String title = input.readUTF();
            Kind kind = Kind.valueOf(input.readUTF());
            Format format = Format.valueOf(input.readUTF());
            long size = input.readLong();
            long imported = input.readLong();
            double distance = input.readDouble();
            double ascent = input.readDouble();
            long duration = input.readLong();
            long activity = input.readLong();
            int pointCount = input.readInt();
            int previewCount = input.readInt();
            if (size < 1 || size > MAX_FILE_BYTES || size != Files.size(original) || previewCount < 0
                    || previewCount > MAX_PREVIEW_POINTS || previewCount > pointCount) {
                throw new IOException("A local file failed its size check.");
            }
            List<Point> points = includePreview ? new ArrayList<>(previewCount) : Collections.emptyList();
            if (includePreview) {
                for (int i = 0; i < previewCount; i++) {
                    points.add(new Point(input.readDouble(), input.readDouble(), input.readDouble(), input.readBoolean()));
                }
            } else if (input.skipBytes(previewCount * 25) != previewCount * 25) {
                throw new IOException("A local file has incomplete track metadata.");
            }
            int stepCount = 0;
            List<WorkoutStep> steps = Collections.emptyList();
            double minLatitude = Double.NaN;
            double maxLatitude = Double.NaN;
            double minLongitude = Double.NaN;
            double maxLongitude = Double.NaN;
            int extension = input.read();
            if (extension == 1 && kind == Kind.WORKOUT) {
                stepCount = input.readInt();
                int previewSize = input.readInt();
                if (previewSize < 0 || previewSize > MAX_WORKOUT_PREVIEW || previewSize > stepCount) {
                    throw new IOException("A local workout has an invalid step count.");
                }
                if (includePreview) {
                    steps = new ArrayList<>(previewSize);
                    for (int i = 0; i < previewSize; i++) {
                        steps.add(new WorkoutStep(WorkoutStepType.valueOf(input.readUTF()), input.readLong(),
                                input.readDouble(), input.readDouble(), input.readBoolean(), input.readInt()));
                    }
                    if (input.read() != -1) {
                        throw new IOException("A local workout has trailing metadata.");
                    }
                }
            } else if (extension == 2 && pointCount > 0) {
                minLatitude = input.readDouble();
                maxLatitude = input.readDouble();
                minLongitude = input.readDouble();
                maxLongitude = input.readDouble();
                if (!(minLatitude >= -90 && maxLatitude <= 90 && minLatitude <= maxLatitude
                        && minLongitude >= -180 && maxLongitude <= 180 && minLongitude <= maxLongitude)
                        || input.read() != -1) {
                    throw new IOException("A local file has invalid track bounds.");
                }
            } else if (extension != -1) {
                throw new IOException("A local file has an unsupported metadata extension.");
            }
            return new Entry(path.getFileName().toString(), name, title, kind, format, size, imported,
                    Files.isRegularFile(path.resolve(ARCHIVED), LinkOption.NOFOLLOW_LINKS), distance, ascent,
                    duration, activity, pointCount, points, minLatitude, maxLatitude, minLongitude, maxLongitude,
                    stepCount, steps);
        } catch (IllegalArgumentException exception) {
            throw new IOException("A local file has invalid metadata.", exception);
        }
    }

    private static void checkImportType(Kind kind, Format format, Kind expectedKind, boolean fitOrGpxOnly)
            throws ImportException {
        if (fitOrGpxOnly && format != Format.FIT && format != Format.GPX) {
            throw new ImportException(ImportError.UNSUPPORTED_FORMAT, "Choose a FIT or GPX file here.");
        }
        if (expectedKind != null && kind != expectedKind) {
            throw new ImportException(ImportError.WRONG_KIND, "This is a " + kind.name().toLowerCase(Locale.ROOT)
                    + " file. This import accepts " + expectedKind.name().toLowerCase(Locale.ROOT) + " files.");
        }
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Import interrupted.");
        }
    }

    private static String safeFileName(String input) {
        if (input == null) {
            return "";
        }
        int slash = Math.max(input.lastIndexOf('/'), input.lastIndexOf('\\'));
        String name = FileImport.cleanTitle(input.substring(slash + 1));
        return name.equals(".") || name.equals("..") ? "" : name;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    private static String hex(byte[] value) {
        char[] result = new char[value.length * 2];
        for (int i = 0; i < value.length; i++) {
            result[2 * i] = HEX[(value[i] & 0xFF) >>> 4];
            result[2 * i + 1] = HEX[value[i] & 0xF];
        }
        return new String(result);
    }

    private static void syncDirectory(Path directory) throws IOException {
        try {
            FileDescriptor fd = Os.open(directory.toString(), OsConstants.O_RDONLY, 0);
            try {
                Os.fsync(fd);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException exception) {
            throw new IOException("Could not sync the local library.", exception);
        }
    }

    private static void discardStaging(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve(READY));
            Files.deleteIfExists(directory.resolve(METADATA));
            Files.deleteIfExists(directory.resolve(ORIGINAL));
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // A failed cleanup leaves an unpublished directory for app-private storage recovery.
        }
    }
}
