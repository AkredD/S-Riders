package io.sriders.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

import io.sriders.app.LocalLibrary.Entry;
import io.sriders.app.LocalLibrary.Kind;
import io.sriders.app.S510DeviceLink.Folder;
import io.sriders.app.S510DeviceLink.RemoteFile;
import io.sriders.bridge.FilesClient;
import io.sriders.bridge.FilesProtocol;
import io.sriders.bridge.GattFilesTransport;

/** Foreground, content-verified reconciliation of one phone library with one paired unit. */
final class S510Mirror {
    record Result(int sent, int imported, int removed, int pending, Set<String> onDevice, boolean storageFull, boolean libraryChanged) {
        Result {
            onDevice = Collections.unmodifiableSet(new HashSet<>(onDevice));
        }
    }

    interface Progress {
        /** Called on the sync worker as each folder is read or its phone files are sent. */
        void update(Folder folder, int completed, int total);
        default void catalogue(Folder folder, int received) {}
        default void download(Folder folder, int file, int files, int bytes, int totalBytes) {}
        default void upload(Folder folder, int file, int files, int bytes, int totalBytes) {}
    }

    private static final Progress NO_PROGRESS = (folder, completed, total) -> {};
    record Item(Folder folder, String key, String slot, LocalDate day, RemoteFile wire, String digest) {
        Item(Folder folder, String key, String slot, LocalDate day, RemoteFile wire) {
            this(folder, key, slot, day, wire, null);
        }
    }
    private record Content(Kind kind, String digest) {}
    private record Target(Content content, LocalDate day) {}
    private record Receipt(String digest, String original, LocalDate verified) {}

    interface Journal {
        String get(String key);
        void put(String key, String value) throws IOException;
        Set<String> workoutReceipts();
        void forget(String key) throws IOException;
    }

    interface Unit {
        List<Item> list(Folder folder) throws IOException;
        default List<Item> list(Folder folder, IntConsumer progressed) throws IOException {
            return list(folder);
        }
        byte[] read(Item item) throws IOException;
        default byte[] read(Item item, IntConsumer progressed) throws IOException {
            return read(item);
        }
        boolean generatedWorkoutName(Item item, byte[] bytes);
        default boolean generatedWorkoutName(Item item, Entry original) throws IOException {
            return false;
        }
        LocalLibrary.ImportResult receive(Item item, byte[] bytes) throws IOException;
        boolean delete(Item item, String sha, S510DeviceLink.Decision decision) throws IOException;
        String digest(Entry entry) throws IOException;
        boolean send(Entry entry, LocalDate day) throws IOException;
        default boolean send(Entry entry, LocalDate day, S510DeviceLink.TransferProgress progress) throws IOException {
            return send(entry, day);
        }
        boolean connected();
    }

    private final Context context;

    S510Mirror(Context context) {
        this.context = context.getApplicationContext();
    }

    Result sync(S510DeviceLink link, String address) throws IOException {
        return sync(link, address, NO_PROGRESS);
    }

    Result sync(S510DeviceLink link, String address, Progress progress) throws IOException {
        if (address == null || !address.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) {
            throw new IOException("Cannot identify the paired S510.");
        }
        SharedPreferences preferences = context.getSharedPreferences(
                "s510-mirror-v1-" + address.replace(":", "").toUpperCase(Locale.ROOT), Context.MODE_PRIVATE);
        Journal journal = new Journal() {
            public String get(String key) { return preferences.getString(key, null); }
            public Set<String> workoutReceipts() {
                Set<String> keys = new HashSet<>();
                for (String key : preferences.getAll().keySet()) if (key.startsWith("out/WORKOUT/")) keys.add(key);
                return keys;
            }
            public void forget(String key) throws IOException {
                if (get(key) != null && !preferences.edit().remove(key).commit()) {
                    throw new IOException("Cannot revoke the S510 workout receipt.");
                }
            }
            public void put(String key, String value) throws IOException {
                if (!value.equals(get(key)) && !preferences.edit().putString(key, value).commit()) {
                    throw new IOException("Cannot save the S510 transfer receipt.");
                }
            }
        };
        Unit unit = new Unit() {
            public List<Item> list(Folder folder) throws IOException { return list(folder, ignored -> {}); }
            public List<Item> list(Folder folder, IntConsumer progressed) throws IOException {
                List<Item> items = new ArrayList<>();
                for (RemoteFile file : link.list(folder, progressed)) {
                    items.add(new Item(folder, file.mirrorKey(), file.slot(), file.day(), file, file.sha256()));
                }
                return items;
            }
            public byte[] read(Item item) throws IOException { return read(item, ignored -> {}); }
            public byte[] read(Item item, IntConsumer progressed) throws IOException {
                return link.mirrorRead(item.wire, progressed);
            }
            public boolean generatedWorkoutName(Item item, byte[] bytes) { return item.wire.generatedWorkoutName(bytes); }
            public boolean generatedWorkoutName(Item item, Entry original) throws IOException {
                return link.generatedWorkoutName(item.wire, original);
            }
            public LocalLibrary.ImportResult receive(Item item, byte[] bytes) throws IOException {
                return link.mirrorReceive(item.wire, bytes);
            }
            public boolean delete(Item item, String sha, S510DeviceLink.Decision decision) throws IOException {
                return link.deleteMirror(item.wire, sha, decision);
            }
            public String digest(Entry entry) throws IOException { return link.mirrorDigest(entry); }
            public boolean send(Entry entry, LocalDate day) throws IOException {
                return send(entry, day, (bytes, total) -> {});
            }
            public boolean send(Entry entry, LocalDate day, S510DeviceLink.TransferProgress progress) throws IOException {
                return link.send(entry, day, progress);
            }
            public boolean connected() { return link.isConnected(); }
        };
        return new Pass(new LocalLibrary(context), unit, journal, LocalDate.now(), progress).run();
    }

    static Result sync(LocalLibrary library, Unit unit, Journal journal, LocalDate today) throws IOException {
        return new Pass(library, unit, journal, today, NO_PROGRESS).run();
    }

    private static final class Pass {
        final LocalLibrary library;
        final Unit unit;
        final Journal journal;
        final LocalDate today;
        final Progress progress;
        final Map<Content,Entry> active = new HashMap<>();
        final Map<String,Entry> originals = new LinkedHashMap<>();
        final Map<Content,Entry> archives = new HashMap<>();
        final Map<String,Set<LocalDate>> dates = new HashMap<>();
        final Map<Kind,Set<String>> removed = new EnumMap<>(Kind.class);
        final Set<Target> present = new HashSet<>();
        final Set<String> observedWorkouts = new HashSet<>();
        final Set<String> failed = new HashSet<>();
        int sent;
        int imported;
        int deleted;
        boolean storageFull;
        boolean metadataChanged;
        final Set<Kind> fullFolders = new HashSet<>();

        Pass(LocalLibrary library, Unit unit, Journal journal, LocalDate today, Progress progress) {
            this.library = library;
            this.unit = unit;
            this.journal = journal;
            this.today = today;
            this.progress = progress;
        }

        Result run() throws IOException {
            loadPhone();
            scan(Folder.ROUTES);
            if (scan(Folder.WORKOUTS)) {
                // A verified absence ends ownership. A later independent copy may have the
                // same bytes and date. An unreadable row is not evidence of absence.
                for (String key : journal.workoutReceipts()) {
                    if (!observedWorkouts.contains(key)) journal.forget(key);
                }
            }
            // Device imports can add dated workout occurrences. Use the resulting local calendar.
            reloadDates();
            List<Entry> uploads = new ArrayList<>(originals.values());
            uploads.sort(Comparator.comparingLong((Entry entry) -> entry.importedAtMillis).thenComparing(entry -> entry.id));
            Set<String> onDevice = new HashSet<>();
            for (Folder folder : new Folder[]{Folder.ROUTES, Folder.WORKOUTS}) {
                List<Entry> outgoing = new ArrayList<>();
                for (Entry entry : uploads) {
                    if (entry.kind == folder.kind && S510DeviceLink.supports(entry)) outgoing.add(entry);
                }
                progress.update(folder, 0, outgoing.size());
                int done = 0;
                for (Entry entry : outgoing) {
                    int file = done + 1;
                    if (sendDesired(entry, (bytes, total) -> progress.upload(folder, file, outgoing.size(), bytes, total))) {
                        onDevice.add(entry.id);
                    }
                    progress.update(folder, ++done, outgoing.size());
                }
            }
            scan(Folder.RIDES);
            return new Result(sent, imported, deleted, failed.size(), onDevice, storageFull, imported > 0 || metadataChanged);
        }

        boolean sendDesired(Entry entry, S510DeviceLink.TransferProgress progress) throws IOException {
            if (entry.kind != Kind.WORKOUT) return sendIfMissing(entry, null, progress);
            Set<LocalDate> days = dates.get(entry.id);
            if (days == null || days.isEmpty()) {
                // An Intervals event removed from the calendar should not be rescheduled for today.
                if (entry.intervalsWorkout) return false;
                days = Collections.singleton(defaultDay(entry));
            }
            boolean complete = true;
            for (LocalDate day : days) {
                if (!sendIfMissing(entry, day, progress)) complete = false;
            }
            return complete;
        }

        boolean scan(Folder folder) throws IOException {
            boolean complete = true;
            progress.catalogue(folder, 0);
            List<Item> items = new ArrayList<>(unit.list(folder, received -> progress.catalogue(folder, received)));
            // Directory keys are ordinals. Higher slots can disappear without shifting lower ones.
            items.sort(Comparator.comparing(Item::slot).reversed());
            progress.update(folder, 0, items.size());
            int processed = 0;
            for (Item item : items) {
                LocalLibrary.checkInterrupted();
                try {
                    reconcile(item, processed + 1, items.size());
                } catch (IOException problem) {
                    complete = false;
                    pending(item.folder + ":" + item.key, problem);
                }
                progress.update(folder, ++processed, items.size());
            }
            return complete;
        }

        void loadPhone() throws IOException {
            removed.put(Kind.ROUTE, library.mirrorRemovedDigests(Kind.ROUTE));
            removed.put(Kind.WORKOUT, library.mirrorRemovedDigests(Kind.WORKOUT));
            for (Entry entry : library.list()) {
                LocalLibrary.checkInterrupted();
                originals.put(entry.id, entry);
                if (entry.kind == Kind.RIDE) continue;
                if (entry.archived) {
                    archives.put(new Content(entry.kind, entry.id), entry);
                    // Older app releases recorded archive state without a mirror tombstone.
                    if (entry.format != LocalLibrary.Format.FIT) {
                        try {
                            archives.put(new Content(entry.kind, wireDigest(entry)), entry);
                        } catch (InterruptedIOException interrupted) {
                            throw interrupted;
                        } catch (IOException unsupportedCourse) {
                            // Its exact original GPX is still identifiable.
                        }
                    }
                    continue;
                }
                if (!S510DeviceLink.supports(entry)) {
                    failed.add(entry.id);
                    continue;
                }
                active.put(new Content(entry.kind, entry.id), entry);
                try {
                    active.put(new Content(entry.kind, wireDigest(entry)), entry);
                } catch (IOException problem) {
                    pending(entry.id, problem);
                }
            }
            reloadDates();
        }

        void reloadDates() throws IOException {
            dates.clear();
            for (LocalLibrary.ScheduledWorkout occurrence : library.scheduledWorkouts()) {
                dates.computeIfAbsent(occurrence.entryId, ignored -> new LinkedHashSet<>()).add(occurrence.day);
            }
        }

        String wireDigest(Entry entry) throws IOException {
            if (entry.format == LocalLibrary.Format.FIT) return entry.id;
            String key = "encoded-v1/" + entry.id + "/" + sha256(entry.title.getBytes(StandardCharsets.UTF_8));
            String cached = journal.get(key);
            if (cached != null) return cached;
            String digest = unit.digest(entry);
            journal.put(key, digest);
            return digest;
        }

        LocalDate defaultDay(Entry entry) throws IOException {
            String key = "workout-day/" + entry.id;
            String value = journal.get(key);
            if (value != null) return LocalDate.parse(value);
            journal.put(key, today.toString());
            return today;
        }

        void reconcile(Item item, int file, int files) throws IOException {
            String row = "row/" + item.folder + "/" + item.key;
            Receipt known = receipt(journal.get(row));
            boolean ride = item.folder == Folder.RIDES;
            Kind kind = item.folder.kind;
            // Rides are immutable by protocol. Courses and workouts can be replaced over USB
            // with another file of the same name/length, so periodically verify the full bytes.
            Entry cached = known == null ? null : originals.get(known.original);
            boolean ownedWorkout = known != null && item.folder == Folder.WORKOUTS && outgoing(kind, known.digest, item.day);
            if (item.digest == null && !ownedWorkout && known != null && cached != null
                    && (ride || (!cached.archived && today.equals(known.verified)))) {
                if (ride) return;
                if (active.containsKey(new Content(kind, known.digest)) && matchesSchedule(cached, item)) {
                    markPresent(cached, item.day);
                    return;
                }
            }
            byte[] bytes = item.digest == null ? read(item, file, files) : null;
            String sha = bytes == null ? item.digest : sha256(bytes);
            Content content = new Content(kind, sha);
            Entry local = active.get(content);
            boolean generated = item.folder == Folder.WORKOUTS && (bytes != null
                    ? unit.generatedWorkoutName(item, bytes)
                    : local != null && outgoing(kind, sha, item.day) && unit.generatedWorkoutName(item, local));
            if (generated) observeWorkout(item, sha);
            if (!ride && local != null && matchesSchedule(local, item)) {
                markPresent(local, item.day);
                remember(row, sha, local.id);
                return;
            }
            boolean calendarOwner = local != null && generated;
            if (!ride && shouldRemove(item, sha, local, known, calendarOwner)) {
                boolean changed = unit.delete(item, sha, () -> {
                    if (!shouldRemove(item, sha, local, known, calendarOwner)) return false;
                    // Revoke before the wire write. Even if the ACK is lost, this permission
                    // cannot later delete a replacement file. Archive tombstones remain retryable.
                    if (item.folder == Folder.WORKOUTS) journal.forget(outKey(kind, sha, item.day));
                    return true;
                });
                if (changed) deleted++;
                else failed.add(item.folder + ":" + item.key);
                return;
            }
            if (item.folder == Folder.WORKOUTS && local != null && item.day != null) {
                // A second external occurrence belongs to the original workout, including when
                // its original format differs from the unit's FIT encoding.
                if (library.recordDeviceWorkoutDay(local.id, item.day)) metadataChanged = true;
                markPresent(local, item.day);
                remember(row, sha, local.id);
                return;
            }

            if (bytes == null) {
                bytes = read(item, file, files);
                if (!sha.equals(sha256(bytes))) {
                    throw new CatalogueChangedException();
                }
            }
            LocalLibrary.ImportResult result = unit.receive(item, bytes);
            if (result == null) {
                // The phone archived/deleted this content during the read.
                failed.add(item.folder + ":" + item.key);
                return;
            }
            Entry received = result.entry;
            if (!result.duplicate) imported++;
            originals.put(received.id, received);
            if (!ride && !received.archived) {
                active.put(content, received);
                active.put(new Content(kind, received.id), received);
                markPresent(received, item.day);
            }
            remember(row, sha, received.id);
        }

        byte[] read(Item item, int file, int files) throws IOException {
            if (item.wire == null) return unit.read(item);
            int totalBytes = item.wire.sizeBytes();
            progress.download(item.folder, file, files, 0, totalBytes);
            return unit.read(item, bytes -> progress.download(item.folder, file, files, bytes, totalBytes));
        }

        boolean matchesSchedule(Entry entry, Item item) {
            if (item.folder != Folder.WORKOUTS) return true;
            Set<LocalDate> calendar = dates.get(entry.id);
            if (calendar != null && calendar.contains(item.day)) return true;
            // For unscheduled phone workouts, keep the original default day across app restarts.
            return !entry.intervalsWorkout && (calendar == null || calendar.isEmpty())
                    && item.day != null && item.day.toString().equals(journal.get("workout-day/" + entry.id));
        }

        void observeWorkout(Item item, String sha) {
            if (item.folder == Folder.WORKOUTS) observedWorkouts.add(outKey(Kind.WORKOUT, sha, item.day));
        }

        boolean shouldRemove(Item item, String sha, Entry local, Receipt prior, boolean calendarOwner) throws IOException {
            Kind kind = item.folder.kind;
            if (local != null) {
                // Only withdraw a no-longer-scheduled occurrence that this phone previously supplied.
                if (!calendarOwner || item.day == null || !outgoing(kind, sha, item.day)) return false;
                for (LocalLibrary.ScheduledWorkout current : library.scheduledWorkouts()) {
                    if (current.entryId.equals(local.id) && current.day.equals(item.day)) return false;
                }
                return true;
            }
            Entry archived = archives.get(new Content(kind, sha));
            boolean authorized = removed.get(kind).contains(sha) && library.mirrorRemovedDigests(kind).contains(sha);
            if (!authorized && archived != null) {
                Entry current = library.find(archived.id);
                authorized = current != null && current.archived;
            }
            if (!authorized && prior != null && prior.digest.equals(sha)) {
                authorized = library.mirrorRemovedEntries().contains(prior.original);
            }
            if (!authorized) return false;
            // A new source or restore can race a long Bluetooth read. A current active alias wins.
            for (Entry current : library.list()) {
                if (current.kind != kind || !S510DeviceLink.supports(current)) continue;
                if (current.id.equals(sha) || wireDigest(current).equals(sha)) return false;
            }
            return true;
        }

        boolean outgoing(Kind kind, String sha, LocalDate day) {
            return journal.get(outKey(kind, sha, day)) != null;
        }

        void markPresent(Entry entry, LocalDate day) throws IOException {
            present.add(new Target(new Content(entry.kind, wireDigest(entry)), day));
        }

        void remember(String row, String sha, String id) throws IOException {
            journal.put(row, sha + "/" + id + "/" + today);
        }

        boolean sendIfMissing(Entry entry, LocalDate day, S510DeviceLink.TransferProgress progress) throws IOException {
            LocalLibrary.checkInterrupted();
            if (failed.contains(entry.id)) return false;
            try {
                String sha = wireDigest(entry);
                Target target = new Target(new Content(entry.kind, sha), day);
                if (present.contains(target)) return true;
                if (fullFolders.contains(entry.kind)) {
                    failed.add(entry.id);
                    return false;
                }
                if (!S510DeviceLink.supports(library.find(entry.id))) return false;
                boolean copied = unit.send(entry, day, progress);
                // A pre-existing exact copy (or an unacknowledged write) does not establish
                // ownership. Only a verified new write authorizes calendar withdrawal.
                if (copied && entry.kind == Kind.WORKOUT) journal.put(outKey(entry.kind, sha, day), entry.id);
                present.add(target);
                if (copied) sent++;
                return true;
            } catch (IOException problem) {
                if (problem instanceof FilesClient.StatusException status && status.status == FilesProtocol.Status.FULL) {
                    storageFull = true;
                    fullFolders.add(entry.kind);
                }
                pending(entry.id, problem);
                return false;
            }
        }

        void pending(String id, IOException problem) throws IOException {
            if (problem instanceof CatalogueChangedException || problem instanceof FilesClient.BusyException
                    || problem instanceof InterruptedIOException
                    || problem instanceof GattFilesTransport.DisconnectedException || !unit.connected()) throw problem;
            failed.add(id);
        }
    }

    static final class CatalogueChangedException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static String outKey(Kind kind, String digest, LocalDate day) {
        return "out/" + kind + "/" + digest + "/" + (day == null ? "" : day.toString());
    }

    private static Receipt receipt(String value) {
        if (value == null) return null;
        String[] parts = value.split("/", -1);
        if (parts.length != 3 || !parts[0].matches("[a-f0-9]{64}") || !parts[1].matches("[a-f0-9]{64}")) return null;
        try {
            return new Receipt(parts[0], parts[1], LocalDate.parse(parts[2]));
        } catch (java.time.DateTimeException invalid) {
            return null;
        }
    }

    static String sha256(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder text = new StringBuilder(64);
            for (byte value : hash) {
                text.append(Character.forDigit((value >>> 4) & 15, 16));
                text.append(Character.forDigit(value & 15, 16));
            }
            return text.toString();
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
