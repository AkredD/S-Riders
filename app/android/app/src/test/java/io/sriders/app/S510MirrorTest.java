package io.sriders.app;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.sriders.app.LocalLibrary.Entry;
import io.sriders.app.LocalLibrary.Kind;
import io.sriders.app.S510DeviceLink.Folder;
import io.sriders.app.S510Mirror.Item;
import io.sriders.bridge.FilesClient;
import io.sriders.bridge.FilesProtocol;
import io.sriders.bridge.FilesTransport;

/** Real local storage, fake file-service boundary. Run as a host JVM main like LocalLibraryTest. */
public final class S510MirrorTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 4);

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("sriders-mirror-");
        try {
            lifecycle(new LocalLibrary(temp.resolve("library"), ignored -> {}));
            race(new LocalLibrary(temp.resolve("race"), ignored -> {}));
            lostAck(new LocalLibrary(temp.resolve("lost-ack"), ignored -> {}));
            expiredOwnership(new LocalLibrary(temp.resolve("workout-replacements"), ignored -> {}));
            externalFilename(new LocalLibrary(temp.resolve("workout-names"), ignored -> {}));
            hashCatalogue(new LocalLibrary(temp.resolve("hash-catalogue"), ignored -> {}));
            System.out.println("S510MirrorTest PASS");
        } finally {
            try (java.util.stream.Stream<Path> files = Files.walk(temp)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static void hashCatalogue(LocalLibrary library) throws Exception {
        Device unit = new Device(library);
        unit.hashed = true;
        MemoryJournal journal = new MemoryJournal();
        for (int i = 1; i <= 51; i++) {
            byte[] course = gpx("Course " + i);
            library.importFile(stream(course), "course.gpx", Kind.ROUTE);
            unit.add(Folder.ROUTES, null, course);
        }
        byte[] fit = LocalLibraryTest.fit(5, false, 14);
        Entry workout = library.importFile(stream(fit), "plan.fit", Kind.WORKOUT).entry;
        library.recordScheduledWorkout(51, DAY, "Plan", workout.id);
        require(S510Mirror.sync(library, unit, journal, DAY).sent() == 1, "only new workout uploads");
        require(unit.fileReads == 0, "51 known routes require no READ");
        require(S510Mirror.sync(library, unit, journal.restart(), DAY.plusDays(1)).sent() == 0, "known hashes skip uploads");
        require(unit.fileReads == 0 && !journal.workoutReceipts().isEmpty(), "known owned workout keeps its receipt without READ");

        Item changed = unit.add(Folder.ROUTES, null, gpx("Unknown course"));
        unit.nextListedDigest = S510Mirror.sha256(gpx("Stale catalogue"));
        try {
            S510Mirror.sync(library, unit, journal, DAY);
            throw new AssertionError("different bytes must invalidate a hashed catalogue");
        } catch (S510Mirror.CatalogueChangedException expected) {
            require(unit.fileReads == 1 && library.find(S510Mirror.sha256(unit.rows.get(changed))) == null, "stale file not imported");
        }
        require(S510Mirror.sync(library, unit, journal, DAY).imported() == 1 && unit.fileReads == 2, "only changed file downloaded");
        library.setRouteArchived(S510Mirror.sha256(unit.rows.get(changed)), true);
        require(S510Mirror.sync(library, unit, journal, DAY).removed() == 1, "archive removes only matched file");
        require(unit.fileReads == 2 && unit.deleteReads == 1 && unit.count(Folder.ROUTES) == 51,
                "deletion performs a fresh read without a redundant preliminary download");
    }

    private static void lifecycle(LocalLibrary library) throws Exception {
        MemoryJournal journal = new MemoryJournal();
        Device unit = new Device(library);
        Entry route = library.importFile(stream(gpx("On phone")), "route.gpx", Kind.ROUTE).entry;
        byte[] workout = LocalLibraryTest.fit(5, false, 14);
        Entry workoutEntry = library.importFile(stream(workout), "plan.fit", Kind.WORKOUT).entry;
        library.recordScheduledWorkout(88, DAY.plusDays(2), "Plan", workoutEntry.id);
        byte[] ride = LocalLibraryTest.fit(4, false, 14);
        unit.add(Folder.RIDES, null, ride);
        byte[] foreign = gpx("From S510");
        unit.add(Folder.ROUTES, null, foreign);
        S510Mirror.Result first = S510Mirror.sync(library, unit, journal, DAY);
        require(first.equals(new S510Mirror.Result(2, 2, 0, 0, java.util.Set.of(route.id, workoutEntry.id, S510Mirror.sha256(foreign)), false, true)), "first bidirectional pass: " + first);
        require(unit.count(Folder.ROUTES) == 2 && unit.count(Folder.WORKOUTS) == 1, "uploads exactly once");
        require(unit.workoutDay().equals(DAY.plusDays(2)), "calendar date retained");
        Entry rideEntry = library.find(S510Mirror.sha256(ride));
        require(Arrays.equals(ride, Files.readAllBytes(library.originalFile(rideEntry.id).toPath())), "immutable ride original");

        S510Mirror.Result again = S510Mirror.sync(library, unit, journal.restart(), DAY);
        require(again.equals(new S510Mirror.Result(0, 0, 0, 0, first.onDevice(), false, false)), "restart idempotence");
        int rideReads = unit.rideReads;
        library.setRouteArchived(route.id, true);
        unit.failDeleteOnce = true;
        try {
            S510Mirror.sync(library, unit, journal, DAY);
            throw new AssertionError("BUSY must interrupt this pass");
        } catch (FilesClient.BusyException expected) {
            require(unit.count(Folder.ROUTES) == 2, "BUSY preserves the remote course");
        }
        S510Mirror.Result resumed = S510Mirror.sync(library, unit, journal.restart(), DAY);
        require(resumed.removed() == 1 && unit.count(Folder.ROUTES) == 1, "retry applies the retained archive intent");
        require(unit.contains(Folder.ROUTES, foreign), "unrelated imported GPX kept");
        library.setRouteArchived(route.id, false);
        require(S510Mirror.sync(library, unit, journal, DAY).sent() == 1, "restore uploads once");
        library.recordScheduledWorkout(88, DAY.plusDays(4), "Moved", workoutEntry.id);
        unit.unreadableWorkoutOnce = true;
        require(S510Mirror.sync(library, unit, journal, DAY).pending() == 1, "temporary unreadable row remains pending");
        S510Mirror.Result moved = S510Mirror.sync(library, unit, journal, DAY);
        require(moved.removed() == 1 && unit.workoutDay().equals(DAY.plusDays(4)),
                "only the previously supplied occurrence moves");
        library.deletePlannedFile(workoutEntry.id, Kind.WORKOUT);
        S510Mirror.Result deleted = S510Mirror.sync(library, unit, journal, DAY);
        require(deleted.removed() == 1 && unit.count(Folder.WORKOUTS) == 0, "local workout deletion propagated");
        require(unit.count(Folder.RIDES) == 1 && unit.rideReads == rideReads, "recorded ride never deleted or needlessly reread");
        require(Arrays.equals(ride, Files.readAllBytes(library.originalFile(rideEntry.id).toPath())), "ride remains intact");
    }

    private static void expiredOwnership(LocalLibrary library) throws Exception {
        Device unit = new Device(library);
        MemoryJournal journal = new MemoryJournal();
        byte[] fit = LocalLibraryTest.fit(5, false, 14);
        Entry plan = library.importFile(stream(fit), "weekly.fit", Kind.WORKOUT).entry;
        library.recordScheduledWorkout(77, DAY, "Plan", plan.id);
        S510Mirror.sync(library, unit, journal, DAY);
        library.recordScheduledWorkout(77, DAY.plusDays(1), "Plan", plan.id);
        S510Mirror.sync(library, unit, journal, DAY);
        require(!unit.hasDay(DAY), "old date was withdrawn");
        unit.add(Folder.WORKOUTS, DAY, fit);
        S510Mirror.sync(library, unit, journal, DAY);
        require(unit.hasDay(DAY), "confirmed DELETE revokes ownership over independently recreated identical occurrence");
        unit.rows.keySet().removeIf(item -> DAY.plusDays(1).equals(item.day()));
        library.reconcileScheduledWorkouts(DAY, DAY.plusDays(1), Collections.emptySet());
        S510Mirror.sync(library, unit, journal, DAY);
        unit.add(Folder.WORKOUTS, DAY.plusDays(1), fit);
        S510Mirror.sync(library, unit, journal, DAY);
        require(unit.hasDay(DAY.plusDays(1)), "absence in a complete catalogue revokes the old receipt too");
    }

    private static void externalFilename(LocalLibrary library) throws Exception {
        Device unit = new Device(library);
        MemoryJournal journal = new MemoryJournal();
        byte[] fit = LocalLibraryTest.fit(5, false, 14);
        Entry entry = library.importFile(stream(fit), "ftp.fit", Kind.WORKOUT).entry;
        library.recordScheduledWorkout(44, DAY, "FTP", entry.id);
        S510Mirror.sync(library, unit, journal, DAY);
        Item original = unit.list(Folder.WORKOUTS).get(0);
        Item otherName = unit.add(Folder.WORKOUTS, DAY, fit);
        unit.foreignNames.add(otherName);
        S510Mirror.sync(library, unit, journal, DAY);
        unit.rows.remove(original);
        S510Mirror.sync(library, unit, journal, DAY);
        require(journal.workoutReceipts().isEmpty(), "a cached externally named twin cannot renew ownership");
        library.reconcileScheduledWorkouts(DAY, DAY, Collections.emptySet());
        unit.add(Folder.WORKOUTS, DAY, fit);
        require(S510Mirror.sync(library, unit, journal, DAY).removed() == 0 && unit.count(Folder.WORKOUTS) == 2,
                "replacement and external sibling both survive cancellation");
    }

    private static void lostAck(LocalLibrary library) throws Exception {
        Device unit = new Device(library);
        MemoryJournal journal = new MemoryJournal();
        LocalDate planned = DAY.plusDays(3);
        Entry workout = library.importFile(stream(LocalLibraryTest.fit(5, false, 14)), "plan.fit", Kind.WORKOUT).entry;
        library.recordScheduledWorkout(91, planned, "Plan", workout.id);
        unit.disconnectAfterSaving = true;
        try {
            S510Mirror.sync(library, unit, journal, DAY);
            throw new AssertionError("lost response should interrupt the pass");
        } catch (InterruptedIOException expected) {
            require(unit.count(Folder.WORKOUTS) == 1, "the unit saved one copy before the link was lost");
        }
        library.reconcileScheduledWorkouts(planned, planned, Collections.emptySet());
        S510Mirror.Result retry = S510Mirror.sync(library, unit, journal.restart(), DAY);
        require(retry.removed() == 0 && retry.sent() == 0 && unit.count(Folder.WORKOUTS) == 1
                        && unit.workoutDay().equals(planned),
                "ambiguous provenance preserves the exact external occurrence without exporting a fallback today");
        require(library.find(workout.id) != null, "canceled workout original remains available on the phone");
    }

    private static void race(LocalLibrary library) throws Exception {
        Device unit = new Device(library);
        MemoryJournal journal = new MemoryJournal();
        byte[] original = gpx("Old course");
        byte[] replaced = gpx("New course");
        Item row = unit.add(Folder.ROUTES, null, original);
        S510Mirror.sync(library, unit, journal, DAY);
        library.deleteRoute(S510Mirror.sha256(original));
        unit.rows.put(row, replaced); // Same folder, slot, name-check and byte count.
        S510Mirror.Result pass = S510Mirror.sync(library, unit, journal.restart(), DAY);
        require(pass.imported() == 1 && pass.removed() == 0 && unit.contains(Folder.ROUTES, replaced),
                "changed bytes in a stale slot are imported, never deleted by receipt");
        byte[] remoteWorkout = LocalLibraryTest.fit(5, true, 14);
        unit.add(Folder.WORKOUTS, DAY.plusDays(8), remoteWorkout);
        S510Mirror.Result received = S510Mirror.sync(library, unit, journal, DAY);
        require(received.imported() == 1 && received.sent() == 0 && unit.count(Folder.WORKOUTS) == 1,
                "adopt the remote workout date instead of scheduling an extra copy for today");
    }

    private static final class MemoryJournal implements S510Mirror.Journal {
        final Map<String,String> rows = new HashMap<>();
        public String get(String key) { return rows.get(key); }
        public void put(String key, String value) { rows.put(key, value); }
        public java.util.Set<String> workoutReceipts() {
            java.util.Set<String> keys = new java.util.HashSet<>(rows.keySet());
            keys.removeIf(key -> !key.startsWith("out/WORKOUT/"));
            return keys;
        }
        public void forget(String key) { rows.remove(key); }
        MemoryJournal restart() {
            MemoryJournal reopened = new MemoryJournal();
            reopened.rows.putAll(rows);
            return reopened;
        }
    }

    private static final class Device implements S510Mirror.Unit {
        final LocalLibrary library;
        final Map<Item,byte[]> rows = new LinkedHashMap<>();
        final java.util.Set<Item> foreignNames = new java.util.HashSet<>();
        int next;
        int rideReads;
        int fileReads;
        int deleteReads;
        boolean hashed;
        String nextListedDigest;
        boolean failDeleteOnce;
        boolean disconnectAfterSaving;
        boolean unreadableWorkoutOnce;

        Device(LocalLibrary library) { this.library = library; }

        Item add(Folder folder, LocalDate day, byte[] content) {
            String key = Integer.toString(++next);
            Item row = new Item(folder, key, key, day, null);
            rows.put(row, content);
            return row;
        }

        public List<Item> list(Folder folder) {
            List<Item> result = new ArrayList<>();
            for (Item row : rows.keySet()) {
                if (row.folder() != folder) continue;
                if (!hashed || folder == Folder.RIDES) {
                    result.add(row);
                } else {
                    String digest = S510Mirror.sha256(rows.get(row));
                    if (nextListedDigest != null && row.key().equals(Integer.toString(next))) {
                        digest = nextListedDigest;
                        nextListedDigest = null;
                    }
                    result.add(new Item(row.folder(), row.key(), row.slot(), row.day(), null, digest));
                }
            }
            return result;
        }
        boolean hasDay(LocalDate day) { return rows.keySet().stream().anyMatch(item -> day.equals(item.day())); }
        public boolean generatedWorkoutName(Item item, byte[] bytes) { return !foreignNames.contains(row(item)); }
        public boolean generatedWorkoutName(Item item, Entry original) { return !foreignNames.contains(row(item)); }
        private Item row(Item item) { return new Item(item.folder(), item.key(), item.slot(), item.day(), null); }
        int count(Folder folder) { return list(folder).size(); }
        LocalDate workoutDay() { return list(Folder.WORKOUTS).get(0).day(); }
        boolean contains(Folder folder, byte[] data) {
            for (Item item : list(folder)) if (Arrays.equals(rows.get(row(item)), data)) return true;
            return false;
        }
        public byte[] read(Item item) throws IOException {
            if (item.folder() == Folder.WORKOUTS && unreadableWorkoutOnce) {
                unreadableWorkoutOnce = false;
                throw new IOException("temporary read failure");
            }
            if (item.folder() == Folder.RIDES) rideReads++;
            else fileReads++;
            return rows.get(row(item));
        }
        public LocalLibrary.ImportResult receive(Item item, byte[] bytes) throws IOException {
            return library.importDeviceFile(stream(bytes), "unit-file", item.folder().kind, item.day());
        }
        public boolean delete(Item item, String digest, S510DeviceLink.Decision decision) throws IOException {
            if (item.folder() == Folder.RIDES) throw new AssertionError("ride deletion attempted");
            if (failDeleteOnce) {
                failDeleteOnce = false;
                new FilesClient(new FilesTransport() {
                    public List<byte[]> writeControl(byte[] cmd) {
                        return Collections.singletonList(new byte[]{(byte) 0x83, cmd[1], 2, 0, 0, 0, 0});
                    }
                    public List<byte[]> poll() { return Collections.emptyList(); }
                }).list(FilesProtocol.Folder.COURSES);
                throw new AssertionError("BUSY was not surfaced");
            }
            deleteReads++;
            require(S510Mirror.sha256(rows.get(row(item))).equals(digest), "remote DELETE requires matching bytes");
            if (!decision.allowed()) return false;
            rows.remove(row(item));
            return true;
        }
        public String digest(Entry entry) throws IOException { return library.deviceEncodingDigest(entry); }
        public boolean send(Entry entry, LocalDate day) throws IOException {
            Path file = library.originalFile(entry.id).toPath();
            byte[] bytes = entry.format == LocalLibrary.Format.GPX
                    ? S510FitCourse.encode(file, entry.sizeBytes, entry.title) : Files.readAllBytes(file);
            Folder folder = entry.kind == Kind.ROUTE ? Folder.ROUTES : Folder.WORKOUTS;
            for (Item row : list(folder)) {
                if (java.util.Objects.equals(row.day(), day) && Arrays.equals(rows.get(row(row)), bytes)) return false;
            }
            add(folder, day, bytes);
            if (disconnectAfterSaving) {
                disconnectAfterSaving = false;
                throw new InterruptedIOException("lost final acknowledgement");
            }
            return true;
        }
        public boolean connected() { return true; }
    }

    private static byte[] gpx(String title) {
        String xml = "<gpx><trk><name>" + title + "</name><trkseg><trkpt lat='39' lon='1'/>"
                + "<trkpt lat='39.01' lon='1.01'/></trkseg></trk></gpx>";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    private static ByteArrayInputStream stream(byte[] bytes) { return new ByteArrayInputStream(bytes); }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
