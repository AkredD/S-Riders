package io.sriders.bridge;

import android.content.Context;
import android.util.AtomicFile;
import io.sriders.app.LocalLibrary;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.CRC32;

import static io.sriders.bridge.FilesProtocol.Entry;
import static io.sriders.bridge.FilesProtocol.Folder;

/** A fixed end-to-end file transfer check for the native S510 simulator. */
final class BridgeSmoke {
    static final int DEFAULT_PORT = 15104;
    static final String PORT_EXTRA = "io.sriders.bridge.PORT";
    private static final String FIXTURE_DIRECTORY = "s510-bridge/";
    private static final int MAX_FIXTURE_BYTES = 16 * 1024;
    private static final int RECORDING_TICKS = 25;

    private final Context context;
    private final SimulatorControls simulator;
    private final ReadCut transport;
    private final FilesClient client;
    private final Consumer<String> log;

    BridgeSmoke(Context context, int port, Consumer<String> log) {
        this.context = context;
        simulator = new SimulatorControls(port);
        transport = new ReadCut(new HttpFilesTransport(port));
        client = new FilesClient(transport);
        this.log = log;
    }

    void run() throws IOException {
        byte[] course = fixture("course.fit");
        byte[] workout = fixture("workout.fit");
        require("Main".equals(frame("restart")), "The simulator did not restart on Main");
        Map<String, Integer> baseline = activitySizes(client.list(Folder.ACTIVITIES));
        log.accept("LIST_IN(0) baseline: " + baseline.size() + " activities");
        log.accept("WRITE_DATA payload limit: " + FilesProtocol.WRITE_CHUNK_BYTES + " bytes");

        Entry courseEntry = client.writeCourse("PlanTrip", course);
        log.accept("Course WRITE and READ matched: " + digestLine(course) + crcLine(course));
        checkResumedCourse(courseEntry, course);

        Entry workoutEntry = client.writeWorkout(LocalDate.of(2026, 11, 8), workout);
        transport.link.disconnect();
        transport.link.reconnect();
        require(Arrays.equals(client.read(workoutEntry), workout), "Workout bytes differ after reconnect");
        log.accept("Workout WRITE and READ matched after reconnect: " + digestLine(workout) + crcLine(workout));

        recordOnSimulator();
        Entry activity = newActivity(baseline, client.list(Folder.ACTIVITIES));
        byte[] ride = client.read(activity);
        require(ride.length == activity.sizeBytes, "The saved ride size does not match LIST_IN(0)");
        log.accept("Saved ride READ: " + digestLine(ride));
        verifyLocalRide(ride);
    }

    private void checkResumedCourse(Entry entry, byte[] original) throws IOException {
        FilesClient.Download download = client.startRead(entry);
        require(!client.readNext(download), "Expected a slow-link READ window smaller than the course fixture");
        int offset = download.receivedBytes();
        require(offset > 0 && offset < original.length, "READ did not retain an incomplete checked window");
        transport.cutAt(offset);
        try {
            client.readNext(download);
            throw new IOException("READ unexpectedly completed across a planned disconnect");
        } catch (ReadDisconnected expected) {
            require(download.receivedBytes() == offset, "Interrupted READ changed the checked offset");
        }
        log.accept("Simulator disconnected during course READ at checked offset " + offset);
        transport.link.reconnect();
        byte[] readBack = client.read(download);
        require(transport.resumedAt(offset), "No resumed READ_IN used the retained offset");
        require(Arrays.equals(readBack, original), "Resumed course differs from the original");
        log.accept("Course READ resumed at offset " + offset + ": " + digestLine(readBack));
    }

    private void recordOnSimulator() throws IOException {
        require("Menu(Steps, 0)".equals(frame("tap 170 150")), "Today did not open the uploaded workout");
        require(frame("key start").startsWith("Ride("), "The simulator did not start recording");
        try {
            client.list(Folder.ACTIVITIES);
            throw new IOException("LIST_IN(0) succeeded while the simulator was recording");
        } catch (FilesClient.BusyException expected) {
            log.accept("LIST_IN(0): BUSY while the model records");
        }
        tickRecording();
        frame("key lap");
        tickRecording();
        frame("key start");
        frame("key start long");
        frame("key start");
        tickRecording();
    }

    private void tickRecording() throws IOException {
        for (int tick = 0; tick < RECORDING_TICKS; tick++) {
            checkInterrupted();
            transport.poll();
        }
    }

    private String frame(String command) throws IOException {
        checkInterrupted();
        return simulator.frame(command);
    }

    private static Map<String, Integer> activitySizes(List<Entry> entries) throws IOException {
        Map<String, Integer> byKey = new HashMap<>();
        for (Entry entry : entries) {
            require(byKey.put(entry.key, entry.sizeBytes) == null, "Duplicate activity key in LIST_IN(0)");
        }
        return byKey;
    }

    private static Entry newActivity(Map<String, Integer> baseline, List<Entry> current) throws IOException {
        Map<String, Integer> after = activitySizes(current);
        require(after.size() == baseline.size() + 1, "Expected one new activity after the save");
        for (Map.Entry<String, Integer> previous : baseline.entrySet()) {
            require(previous.getValue().equals(after.get(previous.getKey())), "A baseline activity changed");
        }
        for (Entry entry : current) {
            if (!baseline.containsKey(entry.key)) return entry;
        }
        throw new IOException("No new activity appeared after the save");
    }

    private void verifyLocalRide(byte[] ride) throws IOException {
        LocalLibrary library = new LocalLibrary(context);
        LocalLibrary.ImportResult saved = library.importFile(new ByteArrayInputStream(ride), "Simulator ride.fit",
                LocalLibrary.Kind.RIDE);
        LocalLibrary reopened = new LocalLibrary(context);
        LocalLibrary.Entry loaded = reopened.find(saved.entry.id);
        require(loaded != null && loaded.kind == LocalLibrary.Kind.RIDE && loaded.format == LocalLibrary.Format.FIT
                && loaded.sizeBytes == ride.length, "Reopened library did not contain the saved FIT ride");
        File original = reopened.originalFile(loaded.id);
        require(original != null, "Saved FIT ride has no original to reopen");
        try (InputStream stream = new FileInputStream(original)) {
            require(Arrays.equals(readBounded(stream, ride.length), ride), "Reopened FIT differs from received bytes");
        }
        writeEvidence(ride);
        log.accept("Android library saved and reloaded a valid FIT: " + digestLine(ride));
    }

    private void writeEvidence(byte[] ride) throws IOException {
        AtomicFile evidence = new AtomicFile(new File(context.getFilesDir(), "bridge-recorded.fit"));
        FileOutputStream stream = evidence.startWrite();
        try {
            stream.write(ride);
            checkInterrupted();
            evidence.finishWrite(stream);
        } catch (IOException | RuntimeException error) {
            evidence.failWrite(stream);
            throw error;
        }
        try (InputStream input = evidence.openRead()) {
            require(Arrays.equals(readBounded(input, ride.length), ride), "Saved smoke evidence differs from the FIT ride");
        }
    }

    private byte[] fixture(String name) throws IOException {
        try (InputStream stream = context.getAssets().open(FIXTURE_DIRECTORY + name)) {
            return readBounded(stream, MAX_FIXTURE_BYTES);
        }
    }

    private static byte[] readBounded(InputStream stream, int maximum) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int count; (count = stream.read(buffer)) != -1; ) {
            checkInterrupted();
            require(count <= maximum - result.size(), "The synthetic file exceeded the expected size");
            result.write(buffer, 0, count);
        }
        return result.toByteArray();
    }

    private static String digestLine(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value & 0xFF) >>> 4, 16));
                hex.append(Character.forDigit(value & 0x0F, 16));
            }
            return bytes.length + " bytes, SHA-256 " + hex;
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String crcLine(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return String.format(Locale.ROOT, ", CRC32 %08x", crc.getValue());
    }

    private static void require(boolean passed, String reason) throws IOException {
        if (!passed) throw new IOException(reason);
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Simulator check cancelled");
    }

    private static final class ReadDisconnected extends IOException {
        private static final long serialVersionUID = 1L;
    }

    /** Test-only link cut after the simulator actually accepted the second READ. */
    private static final class ReadCut implements FilesTransport {
        final HttpFilesTransport link;
        private int plannedOffset = -1;
        private boolean cut;
        private int resumedOffset = -1;

        ReadCut(HttpFilesTransport link) {
            this.link = link;
        }

        void cutAt(int offset) {
            plannedOffset = offset;
        }

        boolean resumedAt(int offset) {
            return resumedOffset == offset;
        }

        @Override public List<byte[]> writeControl(byte[] command) throws IOException {
            if (plannedOffset < 0 || resumedOffset >= 0 || command[0] != FilesProtocol.READ_IN) {
                return link.writeControl(command);
            }
            long offset = FilesProtocol.unsigned32(command, 3);
            require(offset == plannedOffset, "READ_IN did not use the checked offset");
            List<byte[]> frames = link.writeControl(command);
            if (!cut) {
                for (byte[] frame : frames) {
                    require(frame[0] != (byte) FilesProtocol.END, "READ finished before the simulator link cut");
                }
                link.disconnect();
                cut = true;
                throw new ReadDisconnected();
            }
            resumedOffset = plannedOffset;
            return frames;
        }

        @Override public List<byte[]> poll() throws IOException {
            return link.poll();
        }
    }
}
