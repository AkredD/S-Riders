package io.sriders.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;

import io.sriders.bridge.FilesClient;
import io.sriders.bridge.FilesProtocol;
import io.sriders.bridge.GattFilesTransport;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;
import java.util.zip.CRC32;

/** Foreground discovery and serialized transactions against one explicitly chosen bike computer. */
@SuppressLint("MissingPermission") // Each new operation checks its runtime permissions.
final class S510DeviceLink implements AutoCloseable {
    private static final long SCAN_SECONDS = 8;
    private static final int MAX_PEERS = 24;

    enum Folder {
        RIDES(FilesProtocol.Folder.ACTIVITIES, LocalLibrary.Kind.RIDE),
        ROUTES(FilesProtocol.Folder.COURSES, LocalLibrary.Kind.ROUTE),
        WORKOUTS(FilesProtocol.Folder.WORKOUTS, LocalLibrary.Kind.WORKOUT);

        final FilesProtocol.Folder wire;
        final LocalLibrary.Kind kind;

        Folder(FilesProtocol.Folder wire, LocalLibrary.Kind kind) {
            this.wire = wire;
            this.kind = kind;
        }
    }

    record Peer(BluetoothDevice device, String name, String address, boolean bonded) {}

    /** A catalogue row belongs to the device and connection that produced it. */
    static final class RemoteFile {
        private final Session session;
        private final Folder folder;
        private final FilesProtocol.Entry wire;

        private RemoteFile(Session session, Folder folder, FilesProtocol.Entry wire) {
            this.session = session;
            this.folder = folder;
            this.wire = wire;
        }

        Folder folder() {
            return folder;
        }

        String name() {
            return switch (folder) {
                case RIDES -> wire.key + ".fit";
                case WORKOUTS -> wire.key.substring(0, 8) + "-" + slot() + ".fit";
                case ROUTES -> "S510-" + slot();
            };
        }

        String slot() {
            return folder == Folder.WORKOUTS ? wire.key.substring(8) : wire.key;
        }

        int sizeBytes() {
            return wire.sizeBytes;
        }

        String mirrorKey() {
            return folder.name() + ":" + wire.key + ":" + wire.check + ":" + wire.sizeBytes;
        }

        String sha256() {
            return wire.sha256;
        }

        boolean generatedWorkoutName(byte[] verifiedFit) {
            return folder == Folder.WORKOUTS && wire.sizeBytes == verifiedFit.length
                    && wire.check == workoutNameCheck(verifiedFit);
        }

        LocalDate day() {
            if (folder != Folder.WORKOUTS) return null;
            try {
                return LocalDate.parse(wire.key.substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE);
            } catch (java.time.DateTimeException invalid) {
                return null;
            }
        }
    }

    enum Reason { BLUETOOTH_OFF, UNAVAILABLE, PERMISSION, LINK_LOST, FILE_UNSUPPORTED, STALE_CATALOGUE, NAME_COLLISION }

    @FunctionalInterface
    interface Decision {
        boolean allowed() throws IOException;
    }

    @FunctionalInterface
    interface TransferProgress {
        void update(int bytes, int total);
    }

    static final class LinkException extends IOException {
        private static final long serialVersionUID = 1L;
        private final Reason reason;

        LinkException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        Reason reason() {
            return reason;
        }
    }

    private final Context context;
    private final LocalLibrary library;
    private final Object lifecycle = new Object();
    private final ReentrantLock operations = new ReentrantLock(true);
    private volatile Session active;
    private Scan activeScan;
    private boolean closed;

    S510DeviceLink(Context context) {
        this.context = context.getApplicationContext();
        library = new LocalLibrary(this.context);
    }

    static String[] requiredPermissions() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    static boolean supports(LocalLibrary.Entry entry) {
        if (entry == null || entry.archived) return false;
        if (entry.kind == LocalLibrary.Kind.ROUTE) {
            return entry.format == LocalLibrary.Format.GPX || (entry.format == LocalLibrary.Format.FIT
                    && entry.sizeBytes <= FilesProtocol.MAX_COURSE_BYTES);
        }
        if (entry.kind != LocalLibrary.Kind.WORKOUT) return false;
        return switch (entry.format) {
            case FIT -> entry.sizeBytes <= FilesProtocol.MAX_WORKOUT_BYTES;
            case ZWO, ERG, MRC -> true;
            default -> false;
        };
    }

    Peer remembered(String address) {
        if (address == null) return null;
        try {
            for (BluetoothDevice device : adapter().getBondedDevices()) {
                if (address.equalsIgnoreCase(device.getAddress())) return peer(device, device.getName());
            }
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
        return null;
    }

    List<Peer> scan() throws IOException {
        lockOperations();
        try {
            BluetoothAdapter adapter = adapter();
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) throw failure(Reason.BLUETOOTH_OFF, "Bluetooth is off.");
            Scan pending = new Scan();
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                String name = device.getName();
                if (isS510Name(name)) pending.add(peer(device, name));
            }
            synchronized (lifecycle) {
                ensureOpen();
                activeScan = pending;
                try {
                    // The unit may put its name or Files UUID in the separate scan response.
                    scanner.startScan(null, new ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), pending);
                } catch (RuntimeException error) {
                    activeScan = null;
                    throw error;
                }
            }
            try {
                pending.done.await(SCAN_SECONDS, TimeUnit.SECONDS);
                synchronized (lifecycle) {
                    ensureOpen();
                    if (activeScan != pending) throw interrupted();
                }
                return pending.results();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw interrupted();
            } finally {
                synchronized (lifecycle) {
                    if (activeScan == pending) activeScan = null;
                }
                try {
                    scanner.stopScan(pending);
                } catch (RuntimeException ignored) {
                    // The adapter can turn off or lose permission before stopScan.
                }
            }
        } catch (SecurityException denied) {
            throw failure(Reason.PERMISSION, "Bluetooth permission was denied.");
        } catch (IllegalStateException unavailable) {
            throw failure(Reason.BLUETOOTH_OFF, "Bluetooth is unavailable for scanning.");
        } finally {
            operations.unlock();
        }
    }

    void connect(Peer peer) throws IOException {
        lockOperations();
        try {
            adapter();
            Session next = new Session(context, peer);
            Session previous;
            synchronized (lifecycle) {
                ensureOpen();
                previous = active;
                active = next;
            }
            if (previous != null) previous.transport.close();
            try {
                next.transport.connect(peer.device());
                requireSame(next);
            } catch (IOException | RuntimeException error) {
                retire(next);
                throw error;
            }
        } finally {
            operations.unlock();
        }
    }

    boolean isConnected() {
        Session session = active;
        return session != null && session.transport.isReady();
    }

    void disconnect() {
        stop(false);
    }

    @Override public void close() {
        stop(true);
    }

    List<RemoteFile> list(Folder folder, IntConsumer progressed) throws IOException {
        lockOperations();
        try {
            Session session = connectedSession();
            List<RemoteFile> result = new ArrayList<>();
            session.hashCatalogues.remove(folder);
            List<FilesProtocol.Entry> entries = null;
            if (folder != Folder.RIDES && !session.legacyCatalogue) {
                try {
                    entries = session.files.listWithHashes(folder.wire, progressed);
                    session.hashCatalogues.put(folder, new ArrayList<>(entries));
                } catch (FilesClient.StatusException rejected) {
                    if (rejected.status != FilesProtocol.Status.BAD_REQUEST || rejected.count != 0) throw rejected;
                    session.legacyCatalogue = true;
                }
            }
            if (entries == null) entries = session.files.list(folder.wire);
            for (FilesProtocol.Entry entry : entries) {
                result.add(new RemoteFile(session, folder, entry));
            }
            requireSame(session);
            return result;
        } finally {
            operations.unlock();
        }
    }

    /** A checked copy on the bike computer is left alone. All new writes must pass read-back. */
    boolean send(LocalLibrary.Entry entry, LocalDate day, TransferProgress progress) throws IOException {
        lockOperations();
        try {
            Session session = connectedSession();
            if (!supports(entry)) throw failure(Reason.FILE_UNSUPPORTED, "This file cannot be sent to the S510.");
            LocalLibrary.Entry current = library.find(entry.id);
            if (!supports(current)) throw failure(Reason.FILE_UNSUPPORTED, "The selected file is no longer available.");
            File source = library.originalFile(current.id);
            if (source == null) throw failure(Reason.FILE_UNSUPPORTED, "The selected file is no longer available.");
            boolean workout = current.kind == LocalLibrary.Kind.WORKOUT;
            byte[] fit = outgoingFile(current, source, workout);
            IntConsumer sent = bytes -> progress.update(bytes, fit.length);
            boolean saved = workout ? sendWorkout(session, day, fit, sent) : sendCourse(session, current, fit, sent);
            requireSame(session);
            return saved;
        } finally {
            operations.unlock();
        }
    }

    boolean generatedWorkoutName(RemoteFile file, LocalLibrary.Entry entry) throws IOException {
        File source = library.originalFile(entry.id);
        if (source == null) throw failure(Reason.STALE_CATALOGUE, "The workout was removed during synchronization.");
        return file.generatedWorkoutName(outgoingFile(entry, source, true));
    }

    private static byte[] outgoingFile(LocalLibrary.Entry entry, File source, boolean workout) throws IOException {
        return entry.format == LocalLibrary.Format.FIT
                ? readBounded(source, workout ? FilesProtocol.MAX_WORKOUT_BYTES : FilesProtocol.MAX_COURSE_BYTES)
                : LocalLibrary.convertForS510(entry, source.toPath());
    }

    byte[] mirrorRead(RemoteFile file, IntConsumer progressed) throws IOException {
        lockOperations();
        try {
            Session session = linkedSession(file);
            byte[] data = readWithReconnect(session, file.wire, progressed);
            requireSame(session);
            return data;
        } finally {
            operations.unlock();
        }
    }

    String mirrorDigest(LocalLibrary.Entry entry) throws IOException {
        return library.deviceEncodingDigest(entry);
    }

    /** Publishes exactly the verified bytes already read for this connection, without another download. */
    LocalLibrary.ImportResult mirrorReceive(RemoteFile file, byte[] data) throws IOException {
        lockOperations();
        try {
            Session session = linkedSession(file);
            if (data.length != file.sizeBytes()) {
                throw failure(Reason.STALE_CATALOGUE, "The S510 file length changed before import.");
            }
            String name = file.name();
            if (file.folder() == Folder.ROUTES) name += hasFitSignature(data) ? ".fit" : ".gpx";
            requireSame(session);
            return library.importDeviceFile(new ByteArrayInputStream(data), name, file.folder.kind, file.day());
        } finally {
            operations.unlock();
        }
    }

    /** A current, unique slot and exact content are required immediately before a deletion. */
    boolean deleteMirror(RemoteFile file, String sha256, Decision decision) throws IOException {
        lockOperations();
        try {
            return deleteVerified(linkedSession(file), file, sha256, decision);
        } finally {
            operations.unlock();
        }
    }

    private boolean deleteVerified(Session session, RemoteFile file, String sha256, Decision decision)
            throws IOException {
        if (file.folder() == Folder.RIDES) {
            throw failure(Reason.FILE_UNSUPPORTED, "Recorded rides cannot be deleted.");
        }
        List<FilesProtocol.Entry> catalog = session.files.list(file.folder().wire);
        FilesProtocol.Entry target = sameEntry(catalog, file.wire, true);
        if (!hex(digest(session.files.read(target))).equals(sha256)) {
            throw failure(Reason.STALE_CATALOGUE, "The selected S510 file changed before deletion.");
        }
        if (!decision.allowed()) return false;
        requireSame(session);
        session.files.deleteFile(target);
        List<FilesProtocol.Entry> snapshot = session.hashCatalogues.get(file.folder());
        if (snapshot != null) snapshot.removeIf(entry -> entry.key.equals(target.key));
        for (FilesProtocol.Entry entry : session.files.list(file.folder().wire)) {
            if (sameFolderSignature(entry, target)) {
                throw failure(Reason.STALE_CATALOGUE, "The deletion could not be verified. Reload S510 files.");
            }
        }
        requireSame(session);
        return true;
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(Character.forDigit((value >>> 4) & 15, 16));
            text.append(Character.forDigit(value & 15, 16));
        }
        return text.toString();
    }

    private static boolean sendCourse(Session session, LocalLibrary.Entry course, byte[] fit, IntConsumer sent)
            throws IOException {
        FilesClient client = session.files;
        List<FilesProtocol.Entry> verified = session.hashCatalogues.get(Folder.ROUTES);
        List<FilesProtocol.Entry> existing = verified == null ? client.list(FilesProtocol.Folder.COURSES) : verified;
        String hash = verified == null ? null : hex(digest(fit));
        for (FilesProtocol.Entry entry : existing) {
            if (entry.sizeBytes == fit.length && matchesContent(client, entry, fit, hash)) return false;
        }
        String cleaned = S510FitCourse.asciiName(course.title).replaceAll("[^A-Za-z0-9]", "");
        String prefix = (cleaned + "RT").substring(0, 2).toUpperCase(Locale.ROOT);
        for (int attempt = 0; attempt < 8; attempt++) {
            String name = prefix + course.id.substring(attempt * 6, attempt * 6 + 6).toUpperCase(Locale.ROOT);
            boolean occupied = false;
            for (FilesProtocol.Entry entry : existing) {
                if (entry.check == FilesProtocol.nameCheck(name + ".fit", entry.sizeBytes)) {
                    occupied = true;
                    break;
                }
            }
            if (!occupied) {
                FilesProtocol.Entry newEntry = client.writeCourse(name, fit, sent);
                if (verified != null) verified.add(newEntry.withSha256(hash));
                return true;
            }
        }
        throw failure(Reason.NAME_COLLISION, "No unique S510 route name was available.");
    }

    private static boolean sendWorkout(Session session, LocalDate day, byte[] fit, IntConsumer sent)
            throws IOException {
        if (day == null || day.getYear() < 1 || day.getYear() > 9999) {
            throw failure(Reason.FILE_UNSUPPORTED, "Choose a valid date for the S510 workout.");
        }
        FilesClient client = session.files;
        List<FilesProtocol.Entry> verified = session.hashCatalogues.get(Folder.WORKOUTS);
        List<FilesProtocol.Entry> existing = verified == null ? client.list(FilesProtocol.Folder.WORKOUTS) : verified;
        int check = workoutNameCheck(fit);
        String date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
        String hash = verified == null ? null : hex(digest(fit));
        for (FilesProtocol.Entry entry : existing) {
            if (entry.key.startsWith(date) && entry.sizeBytes == fit.length
                    && (hash != null || entry.check == check) && matchesContent(client, entry, fit, hash)) return false;
        }
        FilesProtocol.Entry newEntry = client.writeWorkout(day, fit, sent);
        if (verified != null) verified.add(newEntry.withSha256(hash));
        return true;
    }

    private static boolean matchesContent(FilesClient client, FilesProtocol.Entry entry, byte[] fit, String hash)
            throws IOException {
        return hash != null ? hash.equals(entry.sha256) : Arrays.equals(fit, client.read(entry));
    }

    private static int workoutNameCheck(byte[] fit) {
        CRC32 crc = new CRC32();
        crc.update(fit);
        return FilesProtocol.nameCheck(String.format(Locale.ROOT, "%08X.fit", crc.getValue()), fit.length);
    }

    private byte[] readWithReconnect(Session session, FilesProtocol.Entry entry, IntConsumer progressed) throws IOException {
        FilesClient.Download download = session.files.startRead(entry);
        try {
            return session.files.read(download, progressed);
        } catch (GattFilesTransport.DisconnectedException | SocketTimeoutException first) {
            requireSame(session);
            if (Thread.currentThread().isInterrupted()) throw interrupted();
            session.hashCatalogues.clear();
            session.transport.connectBonded(session.peer.device());
            requireSame(session);
            // A non-activity slot can change between links. Never resume against another catalogue row.
            sameEntry(session.files.list(entry.folder), entry, entry.folder != FilesProtocol.Folder.ACTIVITIES);
            return session.files.read(download, progressed);
        }
    }

    private static boolean signatureMatches(FilesProtocol.Entry actual, FilesProtocol.Entry expected) {
        return actual.check == expected.check && actual.sizeBytes == expected.sizeBytes;
    }

    private static boolean sameFolderSignature(FilesProtocol.Entry actual, FilesProtocol.Entry expected) {
        return signatureMatches(actual, expected) && (expected.folder != FilesProtocol.Folder.WORKOUTS
                || actual.key.regionMatches(0, expected.key, 0, 8));
    }

    private static FilesProtocol.Entry sameEntry(List<FilesProtocol.Entry> catalog, FilesProtocol.Entry target,
            boolean requireUniqueSignature) throws IOException {
        FilesProtocol.Entry match = null;
        int signatures = 0;
        for (FilesProtocol.Entry entry : catalog) {
            if (sameFolderSignature(entry, target)) {
                signatures++;
                if (entry.key.equals(target.key)) match = entry;
            }
        }
        if (match == null || (requireUniqueSignature && signatures != 1)) {
            throw failure(Reason.STALE_CATALOGUE, "The S510 list changed or the selected entry is ambiguous.");
        }
        return match;
    }

    private BluetoothAdapter adapter() throws IOException {
        for (String permission : requiredPermissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                throw failure(Reason.PERMISSION, "Bluetooth permission was denied.");
            }
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) throw failure(Reason.UNAVAILABLE, "This phone has no Bluetooth adapter.");
        if (!adapter.isEnabled()) throw failure(Reason.BLUETOOTH_OFF, "Bluetooth is off.");
        return adapter;
    }

    private Session connectedSession() throws IOException {
        Session current = active;
        if (current == null || !current.transport.isReady()) {
            throw failure(Reason.LINK_LOST, "Connect to the S510 before transferring files.");
        }
        return current;
    }

    private Session linkedSession(RemoteFile file) throws IOException {
        Session current = connectedSession();
        if (file == null || file.session != current) {
            throw failure(Reason.STALE_CATALOGUE, "Reload the S510 list after reconnecting.");
        }
        return current;
    }

    private void requireSame(Session expected) throws IOException {
        if (active != expected) throw failure(Reason.LINK_LOST, "The S510 connection was closed.");
    }

    private void ensureOpen() throws IOException {
        if (closed) throw failure(Reason.LINK_LOST, "The S510 connection was closed.");
    }

    private void retire(Session failed) {
        synchronized (lifecycle) {
            if (active == failed) active = null;
        }
        failed.transport.close();
    }

    private void stop(boolean terminal) {
        Session previous;
        synchronized (lifecycle) {
            if (terminal) closed = true;
            if (activeScan != null) activeScan.done.countDown();
            activeScan = null;
            previous = active;
            active = null;
        }
        if (previous != null) previous.transport.close();
    }

    private static boolean hasFitSignature(byte[] bytes) {
        return bytes.length >= 12 && bytes[8] == '.' && bytes[9] == 'F' && bytes[10] == 'I' && bytes[11] == 'T';
    }

    private static byte[] readBounded(File source, int maximum) throws IOException {
        try (InputStream input = Files.newInputStream(source.toPath())) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1;) {
                LocalLibrary.checkInterrupted();
                if (count > maximum - bytes.size()) {
                    throw failure(Reason.FILE_UNSUPPORTED, "The file exceeds the S510 size limit.");
                }
                bytes.write(buffer, 0, count);
            }
            if (bytes.size() == 0) throw failure(Reason.FILE_UNSUPPORTED, "The selected file is empty.");
            return bytes.toByteArray();
        }
    }

    private void lockOperations() throws InterruptedIOException {
        try {
            operations.lockInterruptibly();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    private static InterruptedIOException interrupted() {
        return new InterruptedIOException("S510 action cancelled.");
    }

    private static LinkException failure(Reason reason, String message) {
        return new LinkException(reason, message);
    }

    private static Peer peer(BluetoothDevice device, String name) {
        return new Peer(device, name == null || name.trim().isEmpty() ? "Bryton Rider S510" : name,
                device.getAddress(), device.getBondState() == BluetoothDevice.BOND_BONDED);
    }

    private static boolean isS510Name(String name) {
        return "S510".equalsIgnoreCase(name) || "RiderS510".equalsIgnoreCase(name)
                || "Rider S510".equalsIgnoreCase(name) || "Bryton Rider S510".equalsIgnoreCase(name);
    }

    private static final class Session {
        final Map<Folder,List<FilesProtocol.Entry>> hashCatalogues = new EnumMap<>(Folder.class);
        boolean legacyCatalogue;
        final Peer peer;
        final GattFilesTransport transport;
        final FilesClient files;

        Session(Context context, Peer peer) {
            this.peer = peer;
            transport = new GattFilesTransport(context);
            files = new FilesClient(transport);
        }
    }

    private static final class Scan extends ScanCallback {
        private static final ParcelUuid FILES_SERVICE = new ParcelUuid(GattFilesTransport.SERVICE_UUID);
        final CountDownLatch done = new CountDownLatch(1);
        private final Map<String, Peer> devices = new LinkedHashMap<>();
        private int error;

        synchronized void add(Peer candidate) {
            if (devices.containsKey(candidate.address()) || devices.size() < MAX_PEERS) {
                devices.put(candidate.address(), candidate);
            }
        }

        synchronized List<Peer> results() throws IOException {
            if (error != 0 && devices.isEmpty()) throw new IOException("Bluetooth scan failed (" + error + ").");
            return new ArrayList<>(devices.values());
        }

        @Override public void onScanResult(int callbackType, ScanResult result) {
            ScanRecord record = result.getScanRecord();
            if (record == null) return;
            String name = record.getDeviceName();
            List<ParcelUuid> services = record.getServiceUuids();
            if (!isS510Name(name) && (services == null || !services.contains(FILES_SERVICE))) return;
            try {
                BluetoothDevice device = result.getDevice();
                add(peer(device, isS510Name(name) ? name : device.getName()));
            } catch (SecurityException revoked) {
                onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
            }
        }

        @Override public synchronized void onScanFailed(int code) {
            error = code;
            done.countDown();
        }
    }
}
