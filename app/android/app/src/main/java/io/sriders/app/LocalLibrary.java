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
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Private originals and the metadata needed to locate, preview and archive them offline. */
public final class LocalLibrary {
    static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    static final int MAX_PREVIEW_POINTS = 768;
    static final int MAX_WORKOUT_PREVIEW = 16;
    private static final String ORIGINAL = "original";
    private static final String METADATA = "entry-v1";
    private static final String ORIGIN_METADATA = "origin-v1";
    private static final String SCHEDULE_DIRECTORY = "workout-schedule-v1";
    private static final String INTERVALS_WORKOUT_SOURCE = "intervals-workout-v1";
    private static final String ARCHIVED = "archived";
    private static final String READY = "ready-sha256";
    private static final String STRAVA_EXCLUSIONS = "strava-route-exclusions-v1";
    private static final String STRAVA_SYNC_STAGE = "strava-sync-stage-v1";
    private static final String DISCARDED_ROUTE_PREFIX = ".removed-route-";
    private static final String DISCARDED_WORKOUT_PREFIX = ".removed-workout-";
    private static final String ROUTE_REMOVAL = "route-removal-v1";
    private static final String WORKOUT_REMOVAL = "workout-removal-v1";
    private static final String MIRROR_REMOVALS = "mirror-removals-v1";
    private static final String AUTOMATIC_WORKOUT_STAGE = "auto-workout-stage-v1";
    private static final int METADATA_VERSION = 1;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern STAGING = Pattern.compile("\\.import-[0-9]{1,20}");
    private static final Pattern EVENT_FILE = Pattern.compile("[1-9][0-9]{0,18}\\.event");
    private static final Pattern STRAVA_ID = Pattern.compile("[1-9][0-9]{0,19}");
    private static final int MAX_STRAVA_ORIGINS = 128;
    private static final int MAX_DEVICE_WORKOUT_DAYS = 512;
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
        /** NaN when the distance or elevation change is unavailable. */
        public final double distanceMeters;
        public final double ascentMeters;
        public final double descentMeters;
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
        /** The first known Strava route origin, or null for a route without one. */
        public final String stravaRouteId;
        public final List<String> stravaRouteIds;
        public final boolean intervalsWorkout;
        public final boolean deviceSource;
        /** Source activity identifier and local recorded day, or null for files without that metadata. */
        public final String intervalsRideId;
        public final LocalDate recordedDay;
        private final Origin origin;

        private Entry(String id, String displayName, String title, Kind kind, Format format,
                      long sizeBytes, long importedAtMillis, boolean archived, double distanceMeters,
                      double ascentMeters, double descentMeters, long durationSeconds, long activityAtMillis, int pointCount,
                      List<Point> points, double minLatitude, double maxLatitude, double minLongitude,
                      double maxLongitude, int workoutStepCount, List<WorkoutStep> workoutSteps, Origin origin,
                      boolean intervalsWorkout) {
            this.id = id;
            this.displayName = displayName;
            this.title = origin.rideTitle.isEmpty() ? title : origin.rideTitle;
            this.kind = kind;
            this.format = format;
            mimeType = format.mimeType;
            this.sizeBytes = sizeBytes;
            this.importedAtMillis = importedAtMillis;
            this.archived = archived;
            this.distanceMeters = distanceMeters;
            this.ascentMeters = ascentMeters;
            this.descentMeters = descentMeters;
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
            this.origin = origin;
            this.stravaRouteIds = Collections.unmodifiableList(origin.stravaIds);
            this.stravaRouteId = stravaRouteIds.isEmpty() ? null : stravaRouteIds.get(0);
            this.intervalsWorkout = intervalsWorkout;
            this.deviceSource = origin.device;
            this.intervalsRideId = origin.rideId;
            this.recordedDay = origin.recordedDay;
        }
    }

    /** A calendar occurrence linked to one immutable FIT original. */
    public static final class ScheduledWorkout {
        public final long eventId;
        public final String entryId;
        public final String title;
        public final LocalDate day;
        public final boolean archived;

        private ScheduledWorkout(long eventId, String entryId, String title, LocalDate day, boolean archived) {
            this.eventId = eventId;
            this.entryId = entryId;
            this.title = title;
            this.day = day;
            this.archived = archived;
        }
    }

    private static final class Origin {
        static final Origin NONE = new Origin(Collections.emptyList(), null, null, "");
        final List<String> stravaIds;
        final String rideId;
        final LocalDate recordedDay;
        final String rideTitle;
        final boolean device;
        final List<LocalDate> deviceWorkoutDays;

        Origin(List<String> stravaIds, String rideId, LocalDate recordedDay, String rideTitle) {
            this(stravaIds, rideId, recordedDay, rideTitle, false, Collections.emptyList());
        }

        Origin(List<String> stravaIds, String rideId, LocalDate recordedDay, String rideTitle,
                boolean device, List<LocalDate> deviceWorkoutDays) {
            this.stravaIds = stravaIds;
            this.rideId = rideId;
            this.recordedDay = recordedDay;
            this.rideTitle = rideTitle;
            this.device = device;
            this.deviceWorkoutDays = deviceWorkoutDays;
        }

        Origin withImported(Origin incoming) throws IOException {
            if (!incoming.stravaIds.isEmpty()) {
                String routeId = incoming.stravaIds.get(0);
                if (stravaIds.contains(routeId)) {
                    return this;
                }
                if (stravaIds.size() >= MAX_STRAVA_ORIGINS) {
                    throw new IOException("Too many Strava routes refer to this local original.");
                }
                List<String> routes = new ArrayList<>(stravaIds);
                routes.add(routeId);
                return new Origin(routes, rideId, recordedDay, rideTitle, device, deviceWorkoutDays);
            }
            if (incoming.rideId != null && (rideId == null || rideId.equals(incoming.rideId))
                    && !(Objects.equals(rideId, incoming.rideId) && Objects.equals(recordedDay, incoming.recordedDay)
                    && rideTitle.equals(incoming.rideTitle))) {
                return new Origin(stravaIds, incoming.rideId, incoming.recordedDay, incoming.rideTitle,
                        device, deviceWorkoutDays);
            }
            if (incoming.device) {
                Origin withDay = incoming.deviceWorkoutDays.isEmpty()
                        ? this : withDeviceWorkoutDay(incoming.deviceWorkoutDays.get(0));
                return device ? withDay : new Origin(stravaIds, rideId, recordedDay, rideTitle,
                        true, withDay.deviceWorkoutDays);
            }
            return this;
        }

        Origin withDeviceWorkoutDay(LocalDate day) throws IOException {
            if (deviceWorkoutDays.contains(day)) return this;
            if (deviceWorkoutDays.size() >= MAX_DEVICE_WORKOUT_DAYS) {
                throw new IOException("Too many S510 workout dates.");
            }
            List<LocalDate> days = new ArrayList<>(deviceWorkoutDays);
            days.add(day);
            return new Origin(stravaIds, rideId, recordedDay, rideTitle, device, days);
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
        return setArchived(id, archived, null);
    }

    void setRouteArchived(String id, boolean archived) throws IOException {
        setArchived(id, archived, Kind.ROUTE);
    }

    void setPlannedFileArchived(String id, boolean archived, Kind kind) throws IOException {
        requirePlannedKind(kind);
        setArchived(id, archived, kind);
    }

    private Entry setArchived(String id, boolean archived, Kind kind) throws IOException {
        synchronized (STORAGE_LOCK) {
            Path path = entryPath(id);
            if (path == null) {
                throw new IOException("The file is no longer in the library.");
            }
            ensureDirectory();
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("The file is no longer in the library.");
            }
            Entry before = readEntry(path, kind == null);
            if (kind != null) checkImportType(before.kind, before.format, kind, false);
            if (archived && before.kind != Kind.RIDE) rememberMirrorRemoval(before, path);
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
            return readEntry(path, kind == null);
        }
    }

    /** Removes one positively identified route original from this phone. */
    void deleteRoute(String id) throws IOException {
        deletePlannedFile(id, Kind.ROUTE);
    }

    void deletePlannedFile(String id, Kind kind) throws IOException {
        requirePlannedKind(kind);
        synchronized (STORAGE_LOCK) {
            checkInterrupted();
            Path path = entryPath(id);
            if (path == null) throw new IOException("The route ID is invalid.");
            ensureDirectory();
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return;
            Entry entry = readEntry(path, false);
            checkImportType(entry.kind, entry.format, kind, false);
            if (kind == Kind.ROUTE) excludeStravaRoutes(entry.stravaRouteIds);
            rememberMirrorRemoval(entry, path);

            Path discarded = directory.resolve(discardedPrefix(kind) + id);
            if (Files.exists(discarded, LinkOption.NOFOLLOW_LINKS)) eraseDiscardedFile(discarded, id, kind);
            writeSidecar(path.resolve(removalProof(kind)), output -> output.writeUTF(id));
            Files.move(path, discarded, StandardCopyOption.ATOMIC_MOVE);
            directorySync.sync(directory);
            eraseDiscardedFile(discarded, id, kind);
        }
    }

    private static void requirePlannedKind(Kind kind) {
        if (kind != Kind.ROUTE && kind != Kind.WORKOUT) {
            throw new IllegalArgumentException("Only a route or workout can be removed.");
        }
    }

    private static String discardedPrefix(Kind kind) {
        return kind == Kind.ROUTE ? DISCARDED_ROUTE_PREFIX : DISCARDED_WORKOUT_PREFIX;
    }

    private static String removalProof(Kind kind) {
        return kind == Kind.ROUTE ? ROUTE_REMOVAL : WORKOUT_REMOVAL;
    }

    private Path mirrorRemovalDirectory(Kind kind) {
        return directory.resolve(MIRROR_REMOVALS).resolve(kind.name());
    }

    private void rememberMirrorRemoval(Entry entry, Path path) throws IOException {
        Path markers = mirrorRemovalDirectory(entry.kind);
        Path marker = markers.resolve(entry.id);
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            directorySync.sync(markers);
            return;
        }
        if (!Files.isDirectory(markers, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(markers);
            directorySync.sync(markers.getParent());
            directorySync.sync(directory);
        }
        String wireDigest = entry.id;
        if (entry.format != Format.FIT) {
            try {
                wireDigest = deviceEncodingDigest(entry, path);
            } catch (InterruptedIOException interrupted) {
                throw interrupted;
            } catch (IOException unsendable) {
                // A planned file can be unavailable for S510 encoding but still removable from the phone.
            }
        }
        String digest = wireDigest;
        writeSidecar(marker, out -> out.writeUTF(digest));
    }

    private boolean mirrorRemovalActive(String id) {
        Path path = directory.resolve(id);
        return !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || Files.isRegularFile(path.resolve(ARCHIVED), LinkOption.NOFOLLOW_LINKS);
    }

    Set<String> mirrorRemovedEntries() throws IOException {
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            Set<String> ids = new HashSet<>();
            collectMirrorRemovals(Kind.ROUTE, ids, false);
            collectMirrorRemovals(Kind.WORKOUT, ids, false);
            return ids;
        }
    }

    Set<String> mirrorRemovedDigests(Kind kind) throws IOException {
        requirePlannedKind(kind);
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            Set<String> digests = new HashSet<>();
            collectMirrorRemovals(kind, digests, true);
            return digests;
        }
    }

    private void collectMirrorRemovals(Kind kind, Set<String> ids, boolean includeWire) throws IOException {
        Path folder = mirrorRemovalDirectory(kind);
        if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        File[] markers = folder.toFile().listFiles((parent, name) -> ID.matcher(name).matches());
        if (markers == null) throw new IOException("Could not read the S510 removal records.");
        for (File marker : markers) {
            if (!mirrorRemovalActive(marker.getName())) continue;
            ids.add(marker.getName());
            if (includeWire) {
                try (DataInputStream input = openSidecar(marker.toPath())) {
                    String wire = input.readUTF();
                    if (!ID.matcher(wire).matches() || input.read() != -1) {
                        throw new IOException("An S510 removal digest is invalid.");
                    }
                    ids.add(wire);
                }
            }
        }
    }

    private boolean mirrorReplacementBlocked(Kind kind, String id) throws IOException {
        Set<String> digests = new HashSet<>();
        collectMirrorRemovals(kind, digests, true);
        return digests.contains(id);
    }

    String deviceEncodingDigest(Entry entry) throws IOException {
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            Path path = entryPath(entry.id);
            if (path == null || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("This file is no longer available.");
            }
            return deviceEncodingDigest(entry, path);
        }
    }

    private static String deviceEncodingDigest(Entry entry, Path path) throws IOException {
        requirePlannedKind(entry.kind);
        Path original = path.resolve(ORIGINAL);
        if (entry.format == Format.FIT) return hashOriginal(original);
        return hex(sha256().digest(convertForS510(entry, original)));
    }

    static byte[] convertForS510(Entry entry, Path original) throws IOException {
        if (entry.kind == Kind.ROUTE && entry.format == Format.GPX) {
            return S510FitCourse.encode(original, entry.sizeBytes, entry.title);
        }
        if (entry.kind == Kind.WORKOUT && (entry.format == Format.ZWO || entry.format == Format.ERG
                || entry.format == Format.MRC)) {
            return S510FitWorkout.encode(original, entry.sizeBytes, entry.title, entry.format);
        }
        throw new IOException("This file cannot be sent to the S510.");
    }

    boolean stravaRouteExcluded(String routeId) throws IOException {
        if (!validStravaId(routeId)) throw new IllegalArgumentException("Invalid Strava route ID.");
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            return isStravaRouteExcluded(routeId);
        }
    }

    private boolean isStravaRouteExcluded(String routeId) {
        return Files.exists(directory.resolve(STRAVA_EXCLUSIONS).resolve(routeId), LinkOption.NOFOLLOW_LINKS);
    }

    private void excludeStravaRoutes(List<String> routes) throws IOException {
        if (routes.isEmpty()) return;
        Path markers = directory.resolve(STRAVA_EXCLUSIONS);
        if (!Files.isDirectory(markers, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(markers);
        directorySync.sync(directory);
        for (String id : routes) {
            if (!isStravaRouteExcluded(id)) Files.createFile(markers.resolve(id));
        }
        directorySync.sync(markers);
    }

    private void eraseDiscardedFile(Path discarded, String id, Kind kind) throws IOException {
        Path authorization = discarded.resolve(removalProof(kind));
        if (!Files.isDirectory(discarded, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The removed file is not in a directory.");
        }
        if (Files.notExists(authorization, LinkOption.NOFOLLOW_LINKS)) {
            // A stop after removing the record can leave an empty cleanup directory.
            Files.delete(discarded);
            directorySync.sync(directory);
            return;
        }
        try (DataInputStream input = openSidecar(authorization)) {
            if (!id.equals(input.readUTF()) || input.read() != -1) {
                throw new IOException("The removed file has an invalid removal record.");
            }
        }
        Files.deleteIfExists(discarded.resolve(ORIGINAL));
        Files.deleteIfExists(discarded.resolve(READY));
        Files.deleteIfExists(discarded.resolve(ARCHIVED));
        if (kind == Kind.WORKOUT) Files.deleteIfExists(discarded.resolve(INTERVALS_WORKOUT_SOURCE));
        Files.deleteIfExists(discarded.resolve(STRAVA_SYNC_STAGE));
        Files.deleteIfExists(discarded.resolve(AUTOMATIC_WORKOUT_STAGE));
        Files.deleteIfExists(discarded.resolve(ORIGIN_METADATA));
        Files.deleteIfExists(discarded.resolve(METADATA));
        directorySync.sync(discarded);
        Files.delete(authorization);
        Files.delete(discarded);
        directorySync.sync(directory);
    }

    /** Lists scheduled occurrences whose linked originals are active. */
    public List<ScheduledWorkout> scheduledWorkouts() throws IOException {
        return scheduledWorkouts(false);
    }

    public List<ScheduledWorkout> scheduledWorkouts(boolean includeArchived) throws IOException {
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            File[] files = scheduleFiles(directory.resolve(SCHEDULE_DIRECTORY));
            List<ScheduledWorkout> workouts = new ArrayList<>(files.length);
            Map<String, Entry> linkedEntries = new HashMap<>();
            Set<String> occupiedDays = new HashSet<>();
            for (File file : files) {
                checkInterrupted();
                ScheduledWorkout workout = readScheduledWorkout(file.toPath());
                Entry entry = linkedEntries.get(workout.entryId);
                if (entry == null) {
                    if (Files.notExists(directory.resolve(workout.entryId), LinkOption.NOFOLLOW_LINKS)
                            && Files.isRegularFile(mirrorRemovalDirectory(Kind.WORKOUT).resolve(workout.entryId),
                                    LinkOption.NOFOLLOW_LINKS)) continue;
                    entry = markScheduledEntry(workout.entryId);
                    linkedEntries.put(workout.entryId, entry);
                }
                if (includeArchived || !entry.archived) {
                    workouts.add(new ScheduledWorkout(workout.eventId, workout.entryId, workout.title, workout.day, entry.archived));
                    occupiedDays.add(workout.entryId + ":" + workout.day);
                }
            }
            for (Entry entry : list()) {
                if (entry.kind != Kind.WORKOUT || (!includeArchived && entry.archived)) continue;
                for (LocalDate day : entry.origin.deviceWorkoutDays) {
                    String key = entry.id + ":" + day;
                    if (occupiedDays.add(key)) {
                        long id = Long.parseUnsignedLong(hex(sha256().digest(key.getBytes(StandardCharsets.US_ASCII)))
                                .substring(0, 16), 16) | Long.MIN_VALUE;
                        workouts.add(new ScheduledWorkout(id, entry.id, entry.title, day, entry.archived));
                    }
                }
            }
            workouts.sort(Comparator.comparing((ScheduledWorkout workout) -> workout.day)
                    .thenComparingLong(workout -> workout.eventId));
            return Collections.unmodifiableList(workouts);
        }
    }

    /** Adds a verified device occurrence to an existing active workout, retaining its original source. */
    boolean recordDeviceWorkoutDay(String supportedOriginalId, LocalDate day) throws IOException {
        if (day == null || day.getYear() < 1 || day.getYear() > 9999) {
            throw new IOException("An S510 workout has an invalid date.");
        }
        synchronized (STORAGE_LOCK) {
            Path path = entryPath(supportedOriginalId);
            if (path == null) return false;
            ensureDirectory();
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return false;
            Entry current = readEntry(path, false);
            if (current.archived || current.kind != Kind.WORKOUT) return false;
            Origin updated = current.origin.withDeviceWorkoutDay(day);
            if (updated == current.origin) return false;
            writeSidecar(path.resolve(ORIGIN_METADATA), output -> writeOrigin(output, updated));
            return true;
        }
    }

    /** Removes links to vanished events inside a successfully fetched inclusive window. */
    public boolean reconcileScheduledWorkouts(LocalDate from, LocalDate to, Set<Long> listed) throws IOException {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (to.isBefore(from)) {
            throw new IllegalArgumentException("Choose a valid calendar window to reconcile.");
        }
        Set<Long> present = new HashSet<>(Objects.requireNonNull(listed, "listed"));
        synchronized (STORAGE_LOCK) {
            ensureDirectory();
            Path schedule = directory.resolve(SCHEDULE_DIRECTORY);
            List<Path> stale = new ArrayList<>();
            for (File file : scheduleFiles(schedule)) {
                checkInterrupted();
                Path path = file.toPath();
                ScheduledWorkout workout = readScheduledWorkout(path);
                if (!workout.day.isBefore(from) && !workout.day.isAfter(to) && !present.contains(workout.eventId)) {
                    rememberIntervalsSource(entryPath(workout.entryId));
                    stale.add(path);
                }
            }
            checkInterrupted();
            boolean changed = false;
            try {
                for (Path path : stale) {
                    changed |= Files.deleteIfExists(path);
                }
            } finally {
                if (changed) {
                    directorySync.sync(schedule);
                }
            }
            return changed;
        }
    }

    private static File[] scheduleFiles(Path schedule) throws IOException {
        if (Files.notExists(schedule, LinkOption.NOFOLLOW_LINKS)) {
            return new File[0];
        }
        if (!Files.isDirectory(schedule, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Could not read the local workout schedule.");
        }
        File[] files = schedule.toFile().listFiles((parent, name) -> EVENT_FILE.matcher(name).matches());
        if (files == null) {
            throw new IOException("Could not read the local workout schedule.");
        }
        return files;
    }

    /** Records or moves an Intervals calendar occurrence after the FIT has been saved. */
    public ScheduledWorkout recordScheduledWorkout(long eventId, LocalDate day, String title, String entryId)
            throws IOException {
        if (eventId < 1 || day == null || day.getYear() < 1 || day.getYear() > 9999) {
            throw new IllegalArgumentException("An Intervals workout needs a positive event ID and a calendar date.");
        }
        synchronized (STORAGE_LOCK) {
            checkInterrupted();
            ensureDirectory();
            Entry entry = markScheduledEntry(entryId);
            String cleanedTitle = title == null ? "" : FileImport.cleanTitle(title);
            ScheduledWorkout workout = new ScheduledWorkout(eventId, entry.id,
                    cleanedTitle.isEmpty() ? entry.title : cleanedTitle, day, entry.archived);
            Path schedule = directory.resolve(SCHEDULE_DIRECTORY);
            if (!Files.isDirectory(schedule, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(schedule);
                directorySync.sync(directory);
            }
            Path record = schedule.resolve(eventId + ".event");
            if (Files.exists(record, LinkOption.NOFOLLOW_LINKS)) {
                ScheduledWorkout previous = readScheduledWorkout(record);
                if (!previous.entryId.equals(workout.entryId)) rememberIntervalsSource(entryPath(previous.entryId));
                if (previous.entryId.equals(workout.entryId) && previous.day.equals(workout.day)
                        && previous.title.equals(workout.title)) {
                    directorySync.sync(schedule);
                    return workout;
                }
            }
            writeSidecar(record, output -> {
                output.writeLong(workout.eventId);
                output.writeLong(workout.day.toEpochDay());
                output.writeUTF(workout.title);
                output.writeUTF(workout.entryId);
            });
            return workout;
        }
    }

    private Entry markScheduledEntry(String entryId) throws IOException {
        Path entryPath = entryPath(entryId);
        if (entryPath == null) {
            throw new IOException("A scheduled workout has no valid local FIT reference.");
        }
        Entry entry = readEntry(entryPath, false);
        if (entry.kind != Kind.WORKOUT || entry.format != Format.FIT) {
            throw new IOException("The calendar occurrence must refer to an imported FIT workout.");
        }
        if (!entry.intervalsWorkout) rememberIntervalsSource(entryPath);
        return entry;
    }

    private void rememberIntervalsSource(Path entry) throws IOException {
        Path marker = entry.resolve(INTERVALS_WORKOUT_SOURCE);
        // Keep the source if the calendar event later disappears or points to a different file.
        if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) && Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            writeSidecar(marker, output -> output.writeBoolean(true));
        }
    }

    private static ScheduledWorkout readScheduledWorkout(Path record) throws IOException {
        try (DataInputStream input = openSidecar(record)) {
            long eventId = input.readLong();
            LocalDate day = LocalDate.ofEpochDay(input.readLong());
            String title = input.readUTF();
            String entryId = input.readUTF();
            if (eventId < 1 || !record.getFileName().toString().equals(eventId + ".event")
                    || !ID.matcher(entryId).matches() || day.getYear() < 1 || day.getYear() > 9999
                    || input.read() != -1) {
                throw new IOException("A local workout schedule record is invalid.");
            }
            return new ScheduledWorkout(eventId, entryId, title, day, false);
        } catch (DateTimeException exception) {
            throw new IOException("A local workout has an invalid scheduled date.", exception);
        }
    }

    /** Imports a route and records its Strava origin, including when its GPX already exists locally. */
    public ImportResult importStravaRoute(InputStream source, String displayName, String stravaRouteId) throws IOException {
        return importStravaRoute(source, displayName, stravaRouteId, false);
    }

    /** Returns null if a phone cleanup excluded this route from account sync. */
    ImportResult syncStravaRoute(InputStream source, String displayName, String stravaRouteId) throws IOException {
        return importStravaRoute(source, displayName, stravaRouteId, true);
    }

    private ImportResult importStravaRoute(InputStream source, String displayName, String stravaRouteId, boolean sync)
            throws IOException {
        if (!validStravaId(stravaRouteId)) {
            throw new IllegalArgumentException("A Strava route needs a positive 64-bit decimal ID.");
        }
        Origin origin = new Origin(Collections.singletonList(stravaRouteId), null, null, "");
        return importFile(source, displayName, Kind.ROUTE, true, origin, sync ? stravaRouteId : null, false);
    }

    ImportResult importDeviceFile(InputStream source, String name, Kind kind, LocalDate day) throws IOException {
        if (kind == Kind.WORKOUT && (day == null || day.getYear() < 1 || day.getYear() > 9999)) {
            throw new IOException("An S510 workout has an invalid date.");
        }
        List<LocalDate> days = kind == Kind.WORKOUT ? Collections.singletonList(day) : Collections.emptyList();
        Origin origin = new Origin(Collections.emptyList(), null, null, "", true, days);
        return importFile(source, name, kind, true, origin, null, false);
    }

    ImportResult importIntervalsWorkout(InputStream source, String name) throws IOException {
        return importFile(source, name, Kind.WORKOUT, true, Origin.NONE, null, true);
    }

    /** Saves an original Intervals FIT activity and records its metadata separately. */
    ImportResult importIntervalsRide(InputStream source, IntervalsIntegration.Ride ride) throws IOException {
        Objects.requireNonNull(ride, "ride");
        Origin origin = new Origin(Collections.emptyList(), ride.id, ride.day, FileImport.cleanTitle(ride.title));
        String title = origin.rideTitle.isEmpty() ? ride.id : origin.rideTitle;
        if (title.length() > 170) {
            title = title.substring(0, 170);
        }
        title = title.replace('/', '_').replace('\\', '_');
        return importFile(source, ride.day + " " + title + ".fit", Kind.RIDE, true, origin);
    }

    /** Imports a caller-owned stream. A null expected kind accepts any supported file type. */
    public ImportResult importFile(InputStream source, String displayName, Kind expectedKind) throws IOException {
        return importFile(source, displayName, expectedKind, false);
    }

    /** Imports a caller-owned stream, optionally limiting the picker to FIT and GPX content. */
    public ImportResult importFile(InputStream source, String displayName, Kind expectedKind, boolean fitOrGpxOnly)
            throws IOException {
        return importFile(source, displayName, expectedKind, fitOrGpxOnly, Origin.NONE);
    }

    private ImportResult importFile(InputStream source, String displayName, Kind expectedKind, boolean fitOrGpxOnly,
                                    Origin origin) throws IOException {
        return importFile(source, displayName, expectedKind, fitOrGpxOnly, origin, null, false);
    }

    private ImportResult importFile(InputStream source, String displayName, Kind expectedKind, boolean fitOrGpxOnly,
                                    Origin origin, String syncRouteId, boolean automaticWorkout) throws IOException {
        boolean guardMirror = automaticWorkout || (origin.device && expectedKind != Kind.RIDE);
        synchronized (STORAGE_LOCK) {
            checkInterrupted();
            ensureDirectory();
            if (syncRouteId != null && isStravaRouteExcluded(syncRouteId)) return null;
        }
        Path staging = Files.createTempDirectory(directory, ".import-");
        boolean published = false;
        try {
            if (syncRouteId != null) Files.createFile(staging.resolve(STRAVA_SYNC_STAGE));
            if (automaticWorkout) Files.createFile(staging.resolve(AUTOMATIC_WORKOUT_STAGE));
            MessageDigest digest = sha256();
            Path original = staging.resolve(ORIGINAL);
            long size = copy(source, original, digest);
            String id = hex(digest.digest());
            Path target = directory.resolve(id);
            synchronized (STORAGE_LOCK) {
                if (syncRouteId != null && isStravaRouteExcluded(syncRouteId)) return null;
                if (guardMirror && mirrorReplacementBlocked(expectedKind, id)) return null;
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return duplicate(target, expectedKind, fitOrGpxOnly, size, origin);
                }
            }
            String name = safeFileName(displayName);
            FileImport.Parsed parsed = FileImport.parse(original, size, name);
            checkImportType(parsed.kind, parsed.format, expectedKind, fitOrGpxOnly);
            checkOriginFormat(parsed.format, origin);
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
                    System.currentTimeMillis(), false, parsed.distanceMeters, parsed.ascentMeters, parsed.descentMeters,
                    parsed.durationSeconds, parsed.activityAtMillis, parsed.pointCount, parsed.points,
                    parsed.minLatitude, parsed.maxLatitude, parsed.minLongitude, parsed.maxLongitude,
                    parsed.workoutStepCount, parsed.workoutSteps, origin, false);
            writeEntry(staging.resolve(METADATA), entry);
            if (origin != Origin.NONE) {
                writeSynced(staging.resolve(ORIGIN_METADATA), output -> writeOrigin(output, origin));
            }
            writeReady(staging.resolve(READY), id);
            directorySync.sync(staging);
            synchronized (STORAGE_LOCK) {
                checkInterrupted();
                if (syncRouteId != null && isStravaRouteExcluded(syncRouteId)) return null;
                if (guardMirror && mirrorReplacementBlocked(expectedKind, id)) return null;
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return duplicate(target, expectedKind, fitOrGpxOnly, size, origin);
                }
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
                published = true;
                directorySync.sync(directory);
            }
            return new ImportResult(entry, false);
        } finally {
            if (!published) {
                // Only discard this call's unpublished copy.
                discardStaging(staging);
            }
        }
    }

    private ImportResult duplicate(Path target, Kind expectedKind, boolean fitOrGpxOnly, long size, Origin origin)
            throws IOException {
        checkInterrupted();
        Entry existing = readEntry(target, true);
        if (existing.sizeBytes != size || !existing.id.equals(hashOriginal(target.resolve(ORIGINAL)))) {
            throw new IOException("The existing original failed its integrity check.");
        }
        checkImportType(existing.kind, existing.format, expectedKind, fitOrGpxOnly);
        checkOriginFormat(existing.format, origin);
        if (storeMergedOrigin(target, existing.origin, origin)) {
            existing = readEntry(target, true);
        }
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
            recoverDiscardedFiles(Kind.ROUTE);
            recoverDiscardedFiles(Kind.WORKOUT);
            recoverStaging();
            RECOVERED_DIRECTORIES.add(directory);
        }
    }

    private void recoverDiscardedFiles(Kind kind) throws IOException {
        String prefix = discardedPrefix(kind);
        File[] removed = directory.toFile().listFiles((parent, name) -> name.startsWith(prefix)
                && ID.matcher(name.substring(prefix.length())).matches());
        if (removed == null) throw new IOException("Could not check the local library for interrupted cleanup.");
        for (File file : removed) {
            checkInterrupted();
            try {
                directorySync.sync(directory);
                eraseDiscardedFile(file.toPath(), file.getName().substring(prefix.length()), kind);
            } catch (IOException unavailable) {
                // An unreadable or unrelated folder does not block access to the library.
            }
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
            if (Files.isRegularFile(stage.resolve(STRAVA_SYNC_STAGE), LinkOption.NOFOLLOW_LINKS)
                    && recovered.kind == Kind.ROUTE && recovered.stravaRouteIds.stream().anyMatch(this::isStravaRouteExcluded)) {
                discardStaging(stage);
                continue;
            }
            String id = hashOriginal(original);
            if (recovered.kind != Kind.RIDE && (recovered.deviceSource
                    || Files.isRegularFile(stage.resolve(AUTOMATIC_WORKOUT_STAGE), LinkOption.NOFOLLOW_LINKS))
                    && mirrorReplacementBlocked(recovered.kind, id)) {
                discardStaging(stage);
                continue;
            }
            String expectedId = readyMissing ? "" : new String(Files.readAllBytes(ready), StandardCharsets.US_ASCII);
            if (!(id.equals(expectedId) || (expectedId.length() < 64 && id.startsWith(expectedId)))) {
                continue;
            }
            Path target = directory.resolve(id);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Entry existing = readEntry(target, false);
                    if (existing.sizeBytes == recovered.sizeBytes && id.equals(hashOriginal(target.resolve(ORIGINAL)))) {
                        storeMergedOrigin(target, existing.origin, recovered.origin);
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
            } else if (entry.kind != Kind.WORKOUT) {
                output.writeByte(3); // descent and optional full track bounds
                output.writeDouble(entry.descentMeters);
                boolean hasBounds = entry.pointCount > 0 && Double.isFinite(entry.minLatitude);
                output.writeBoolean(hasBounds);
                if (hasBounds) {
                    output.writeDouble(entry.minLatitude);
                    output.writeDouble(entry.maxLatitude);
                    output.writeDouble(entry.minLongitude);
                    output.writeDouble(entry.maxLongitude);
                }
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
            double descent = Double.NaN;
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
            } else if ((extension == 2 && pointCount > 0) || (extension == 3 && kind != Kind.WORKOUT)) {
                boolean boundsPresent = true;
                if (extension == 3) {
                    descent = input.readDouble();
                    boundsPresent = input.readBoolean();
                    if (!(Double.isNaN(descent) || (Double.isFinite(descent) && descent >= 0))) {
                        throw new IOException("A local file has invalid elevation metadata.");
                    }
                }
                if (boundsPresent) {
                    minLatitude = input.readDouble();
                    maxLatitude = input.readDouble();
                    minLongitude = input.readDouble();
                    maxLongitude = input.readDouble();
                    if (!(pointCount > 0 && minLatitude >= -90 && maxLatitude <= 90 && minLatitude <= maxLatitude
                            && minLongitude >= -180 && maxLongitude <= 180 && minLongitude <= maxLongitude)) {
                        throw new IOException("A local file has invalid track bounds.");
                    }
                }
                if (input.read() != -1) {
                    throw new IOException("A local file has trailing track metadata.");
                }
            } else if (extension != -1) {
                throw new IOException("A local file has an unsupported metadata extension.");
            }
            if (includePreview && kind == Kind.ROUTE && extension != 3) {
                try {
                    descent = FileImport.parse(original, size, name).descentMeters;
                } catch (ImportException ignored) {
                    // Legacy metadata can still be displayed if its optional descent cannot be reconstructed.
                }
            }
            return new Entry(path.getFileName().toString(), name, title, kind, format, size, imported,
                    Files.isRegularFile(path.resolve(ARCHIVED), LinkOption.NOFOLLOW_LINKS), distance, ascent,
                    descent, duration, activity, pointCount, points, minLatitude, maxLatitude, minLongitude, maxLongitude,
                    stepCount, steps, readOrigin(path), kind == Kind.WORKOUT
                    && Files.isRegularFile(path.resolve(INTERVALS_WORKOUT_SOURCE), LinkOption.NOFOLLOW_LINKS));
        } catch (IllegalArgumentException exception) {
            throw new IOException("A local file has invalid metadata.", exception);
        }
    }

    private static boolean validStravaId(String id) {
        if (id == null || !STRAVA_ID.matcher(id).matches()) {
            return false;
        }
        try {
            Long.parseUnsignedLong(id);
            return true;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private static void checkOriginFormat(Format format, Origin origin) throws ImportException {
        if (!origin.stravaIds.isEmpty() && format != Format.GPX) {
            throw new ImportException(ImportError.UNSUPPORTED_FORMAT, "A Strava route must be a GPX file.");
        }
    }

    private boolean storeMergedOrigin(Path entry, Origin existing, Origin incoming) throws IOException {
        Origin merged = existing.withImported(incoming);
        if (merged == existing) {
            if (incoming != Origin.NONE) {
                directorySync.sync(entry);
            }
            return false;
        }
        writeSidecar(entry.resolve(ORIGIN_METADATA), output -> writeOrigin(output, merged));
        return true;
    }

    private static Origin readOrigin(Path entry) throws IOException {
        Path path = entry.resolve(ORIGIN_METADATA);
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Origin.NONE;
        }
        try (DataInputStream input = openSidecar(path)) {
            int count = input.readUnsignedShort();
            if (count > MAX_STRAVA_ORIGINS) {
                throw new IOException("A local original has too many route origins.");
            }
            List<String> routes = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String route = input.readUTF();
                if (!validStravaId(route) || routes.contains(route)) {
                    throw new IOException("A local original has an invalid Strava route ID.");
                }
                routes.add(route);
            }
            String ride = input.readUTF();
            LocalDate day = ride.isEmpty() ? null : LocalDate.ofEpochDay(input.readLong());
            String title = ride.isEmpty() ? "" : input.readUTF();
            if (!ride.isEmpty() && (!IntervalsIntegration.validRideId(ride) || day.getYear() < 1 || day.getYear() > 9999)) {
                throw new IOException("A local original has invalid activity metadata.");
            }
            int extension = input.read();
            if (extension == -1) return new Origin(routes, ride.isEmpty() ? null : ride, day, title);
            if (extension != 1 && extension != 2) throw new IOException("A local original has an unknown origin extension.");
            int daysCount = input.readUnsignedShort();
            if (daysCount > MAX_DEVICE_WORKOUT_DAYS) throw new IOException("Too many S510 workout dates.");
            List<LocalDate> days = new ArrayList<>(daysCount);
            for (int i = 0; i < daysCount; i++) {
                LocalDate workoutDay = LocalDate.ofEpochDay(input.readLong());
                if (workoutDay.getYear() < 1 || workoutDay.getYear() > 9999 || days.contains(workoutDay)) {
                    throw new IOException("A local S510 workout has an invalid date.");
                }
                days.add(workoutDay);
            }
            if (input.read() != -1) throw new IOException("A local original has trailing origin metadata.");
            return new Origin(routes, ride.isEmpty() ? null : ride, day, title, extension == 1, days);
        } catch (DateTimeException exception) {
            throw new IOException("A local original has an invalid recorded date.", exception);
        }
    }

    private static void writeOrigin(DataOutputStream output, Origin origin) throws IOException {
        output.writeShort(origin.stravaIds.size());
        for (String id : origin.stravaIds) {
            output.writeUTF(id);
        }
        output.writeUTF(origin.rideId == null ? "" : origin.rideId);
        if (origin.rideId != null) {
            output.writeLong(origin.recordedDay.toEpochDay());
            output.writeUTF(origin.rideTitle);
        }
        if (origin.device || !origin.deviceWorkoutDays.isEmpty()) {
            output.writeByte(origin.device ? 1 : 2);
            output.writeShort(origin.deviceWorkoutDays.size());
            for (LocalDate day : origin.deviceWorkoutDays) output.writeLong(day.toEpochDay());
        }
    }

    private static DataInputStream openSidecar(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 8192) {
            throw new IOException("A local metadata record is invalid.");
        }
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
    }

    @FunctionalInterface
    private interface SidecarWriter {
        void write(DataOutputStream output) throws IOException;
    }

    private void writeSidecar(Path path, SidecarWriter writer) throws IOException {
        Path parent = path.getParent();
        Path temporary = Files.createTempFile(parent, ".metadata-", ".tmp");
        try {
            writeSynced(temporary, writer);
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            directorySync.sync(parent);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeSynced(Path path, SidecarWriter writer) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(path.toFile());
             DataOutputStream output = new DataOutputStream(new BufferedOutputStream(stream))) {
            writer.write(output);
            output.flush();
            stream.getFD().sync();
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
            Files.deleteIfExists(directory.resolve(STRAVA_SYNC_STAGE));
            Files.deleteIfExists(directory.resolve(AUTOMATIC_WORKOUT_STAGE));
            Files.deleteIfExists(directory.resolve(ORIGIN_METADATA));
            Files.deleteIfExists(directory.resolve(METADATA));
            Files.deleteIfExists(directory.resolve(ORIGINAL));
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // A failed cleanup leaves an unpublished directory for app-private storage recovery.
        }
    }
}
