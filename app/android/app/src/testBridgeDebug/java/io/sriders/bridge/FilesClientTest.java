package io.sriders.bridge;

import static io.sriders.bridge.FilesProtocol.Entry;
import static io.sriders.bridge.FilesProtocol.Folder;
import static io.sriders.bridge.FilesProtocol.ProtocolException;
import static io.sriders.bridge.FilesProtocol.Status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Random;
import java.util.zip.CRC32;

/** Standalone JDK 17 checks with a scripted S510 file service. */
public final class FilesClientTest {
    private static final String ACTIVITY_KEY = "261104123456";
    private static final int WINDOW = 4096;

    public static void main(String[] args) throws Exception {
        codecCommands();
        transportEnvelope();
        listingValidation();
        reconnectResumesConfirmedOffset();
        busyNeedsAnOkEnd();
        invalidReadWindows();
        writesAndReadBack();
        writeRefusalsAndAmbiguity();
        structuredFrameFuzz();
        System.out.println("S510 file-service JVM checks passed");
    }

    private static void codecCommands() throws Exception {
        byte[] source = fit(540, 14);
        int size = source.length;
        check(Arrays.equals(FilesProtocol.list(254, Folder.ACTIVITIES), new byte[]{4, (byte) 254, 0}), "LIST command");
        byte[] ride = FilesProtocol.read(255, new Entry(Folder.ACTIVITIES, ACTIVITY_KEY, 0, size), 33);
        check(ride.length == 20 && ride[7] == 12 && u32(ride, 3) == 33, "READ activity key wire layout");
        byte[] course = FilesProtocol.read(0, new Entry(Folder.COURSES, "09", 0xFE12, size), 16);
        check(Arrays.equals(course, new byte[]{5, 0, 2, 16, 0, 0, 0, 2, '0', '9', 18, (byte) 254}), "READ course check wire layout");
        byte[] workout = FilesProtocol.beginWorkout(3, "20261108", size, 0xA1B2C3D4L);
        check(workout.length == 19 && u32(workout, 11) == size && u32(workout, 15) == 0xA1B2C3D4L, "WRITE_BEGIN workout byte order");
        check(FilesProtocol.wholeFit(source) && FilesProtocol.wholeFit(fit(540, 12))
                && FilesProtocol.wholeFit(fit(540, 24)), "FIT base and extended headers");
        byte[] extended = fit(540, 24);
        extended[20] ^= 0x40;
        setCrc(extended, extended.length - 2);
        check(!FilesProtocol.wholeFit(extended), "extended header checksum independently checked");
        byte[] bad = source.clone();
        bad[0] = '<';
        check(!FilesProtocol.isTextCourse(bad) && !FilesProtocol.wholeFit(bad), "broken FIT cannot masquerade as GPX");
        for (String invalid : List.of("PlanTripX", " NUL", "NUL", "a.fit", "café", "COM8", "a/b")) {
            expect(IllegalArgumentException.class, () -> FilesProtocol.validateCourseName(invalid));
        }
        FilesProtocol.validateCourseName("PlanTrip");
    }

    private static void transportEnvelope() throws Exception {
        check(HttpFilesTransport.decodeFrames(new byte[0]).isEmpty(), "empty HTTP replies carry no notifications");
        byte[] notification = new byte[244];
        notification[0] = (byte) 0x82;
        notification[243] = 9;
        byte[] envelope = new byte[2 + notification.length + 2 + 7];
        put(envelope, 0, notification.length, 2);
        System.arraycopy(notification, 0, envelope, 2, notification.length);
        put(envelope, 246, 7, 2);
        System.arraycopy(end(2, Status.OK, 242), 0, envelope, 248, 7);
        List<byte[]> decoded = HttpFilesTransport.decodeFrames(envelope);
        check(decoded.size() == 2 && Arrays.equals(notification, decoded.get(0)) && decoded.get(1).length == 7,
                "HTTP framing preserves a 244-byte notification and its END");
        expect(IOException.class, () -> HttpFilesTransport.decodeFrames(new byte[]{1}));
        expect(IOException.class, () -> HttpFilesTransport.decodeFrames(new byte[]{0, 0}));
        expect(IOException.class, () -> HttpFilesTransport.decodeFrames(Arrays.copyOf(envelope, envelope.length - 1)));
        byte[] oversized = new byte[247];
        put(oversized, 0, 245, 2);
        expect(IOException.class, () -> HttpFilesTransport.decodeFrames(oversized));
    }

    private static void listingValidation() throws Exception {
        byte[] sample = fit(77, 12);
        FakeUnit unit = new FakeUnit();
        unit.files.add(new Stored(Folder.ACTIVITIES, ACTIVITY_KEY, 0, sample));
        FilesClient client = new FilesClient(unit, 5000, 0);
        List<Entry> list = client.list(Folder.ACTIVITIES);
        check(list.size() == 1 && list.get(0).key.equals(ACTIVITY_KEY) && list.get(0).sizeBytes == sample.length, "activity catalogue");
        for (int i = 0; i < 260; i++) {
            check(client.list(Folder.WORKOUTS).isEmpty(), "sequence wraps across empty lists");
        }

        expect(ProtocolException.class, () -> clientFor(seq -> List.of(end(seq, Status.OK, 1))).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(new byte[245])).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(new byte[]{(byte) 0x83, (byte) seq, 0})).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(new byte[]{(byte) 0x83, (byte) seq, 8, 0, 0, 0, 0})).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(entry(seq, Folder.ACTIVITIES,
                "26110412345A", 0, 77))).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(entry(seq, Folder.ACTIVITIES,
                ACTIVITY_KEY, 0, 0xFFFFFFFFL))).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(entry(seq, Folder.ACTIVITIES,
                ACTIVITY_KEY, 0, 0))).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(end(seq, Status.OK, 0), end(seq, Status.OK, 0))).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(entry(seq, Folder.ACTIVITIES, ACTIVITY_KEY, 0, 77),
                entry(seq, Folder.ACTIVITIES, ACTIVITY_KEY, 0, 77))).list(Folder.ACTIVITIES));
        expect(ProtocolException.class, () -> clientFor(seq -> {
            List<byte[]> excess = new ArrayList<>();
            for (int i = 0; i <= FilesProtocol.MAX_ENTRIES; i++) {
                excess.add(entry(seq, Folder.ACTIVITIES, String.format(Locale.ROOT, "%012d", i), 0, 77));
            }
            return excess;
        }).list(Folder.ACTIVITIES));
        FilesClient.BusyException busy = expect(FilesClient.BusyException.class,
                () -> clientFor(seq -> List.of(end(seq, Status.BUSY, 0))).list(Folder.ACTIVITIES));
        check(busy.status == Status.BUSY, "BUSY status is distinct");
        expect(SocketTimeoutException.class, () -> new FilesClient(scripted(seq -> List.of()), 5, 1).list(Folder.ACTIVITIES));
    }

    private static void reconnectResumesConfirmedOffset() throws Exception {
        byte[] source = fit(9127, 24);
        FakeUnit unit = new FakeUnit();
        unit.files.add(new Stored(Folder.ACTIVITIES, ACTIVITY_KEY, 0, source));
        FilesClient client = new FilesClient(unit);
        FilesClient.Download download = client.startRead(client.list(Folder.ACTIVITIES).get(0));
        check(!client.readNext(download) && download.receivedBytes() == WINDOW, "first window confirmed");
        unit.disconnectAfterFirstChunk = true;
        expect(IOException.class, () -> client.readNext(download));
        check(download.receivedBytes() == WINDOW, "unconfirmed chunk discarded");
        unit.reconnect();
        check(Arrays.equals(source, client.read(download)), "read bytes unchanged after reconnect");
        check(unit.readOffsets.equals(List.of(0, WINDOW, WINDOW, 2 * WINDOW)), "READ reissued at confirmed offset");
        byte[] result = client.read(download);
        result[0] = 0;
        check(Arrays.equals(source, client.read(download)), "completed download remains immutable");
    }

    private static void busyNeedsAnOkEnd() throws Exception {
        byte[] source = fit(7500, 14);
        FakeUnit unit = new FakeUnit();
        unit.files.add(new Stored(Folder.COURSES, "25", 1432, source));
        FilesClient client = new FilesClient(unit);
        FilesClient.Download download = client.startRead(client.list(Folder.COURSES).get(0));
        unit.nextReadStatus = Status.BUSY;
        expect(FilesClient.BusyException.class, () -> client.readNext(download));
        check(download.receivedBytes() == WINDOW, "BUSY can confirm exactly counted partial bytes");
        unit.nextReadStatus = Status.BUSY;
        expect(FilesClient.BusyException.class, () -> client.read(download));
        check(download.receivedBytes() == source.length, "BUSY may report full count");
        unit.nextReadStatus = Status.BUSY;
        expect(FilesClient.BusyException.class, () -> client.read(download));
        check(Arrays.equals(source, client.read(download)), "EOF READ waited for OK before returning bytes");
        check(unit.readOffsets.equals(List.of(0, WINDOW, source.length, source.length)), "BUSY at EOF requires confirmation");
    }

    private static void invalidReadWindows() throws Exception {
        Entry listed = new Entry(Folder.ACTIVITIES, ACTIVITY_KEY, 0, 90);
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(end(seq, Status.OK, 0))).read(listed));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(chunk(seq, new byte[0]))).read(listed));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(chunk(seq, new byte[91]))).read(listed));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(chunk(seq, new byte[10]), end(seq, Status.OK, 9))).read(listed));
        expect(ProtocolException.class, () -> clientFor(seq -> List.of(chunk(seq, new byte[10]), end(seq, Status.BUSY, 9))).read(listed));
        byte[] broken = fit(90, 14);
        broken[broken.length - 1] ^= 1;
        FilesClient corrupt = clientFor(seq -> List.of(chunk(seq, broken), end(seq, Status.OK, broken.length)));
        FilesClient.Download state = corrupt.startRead(listed);
        expect(ProtocolException.class, () -> corrupt.read(state));
        check(state.receivedBytes() == 0, "bad final checksum rolls back all bytes");
        Entry gpx = new Entry(Folder.COURSES, "03", 0xF123, 10);
        byte[] xml = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, ' ', '<', 'g', 'p', 'x', '/', '>'};
        check(Arrays.equals(xml, clientFor(seq -> List.of(chunk(seq, xml), end(seq, Status.OK, xml.length))).read(gpx)),
                "course GPX transfer stays available");
    }

    private static void writesAndReadBack() throws Exception {
        FakeUnit unit = new FakeUnit();
        FilesClient client = new FilesClient(unit);
        byte[] course = fit(7040, 14);
        Entry stored = client.writeCourse("PlanTrip", course);
        check(stored.folder == Folder.COURSES && stored.sizeBytes == course.length, "course read-back matched exact published entry");
        check(unit.longestWriteFrame == 20 && unit.writeChunks > 400, "default 20-byte Control with 14-byte writes");
        byte[] workout = fit(222, 14);
        LocalDate day = LocalDate.of(2026, 11, 8);
        Entry dated = client.writeWorkout(day, workout);
        check(dated.key.equals("2026110800") && dated.folder == Folder.WORKOUTS, "workout read-back uses requested date");
        check(Arrays.equals(course, client.read(stored)) && Arrays.equals(workout, client.read(dated)), "both original FIT files round trip");
    }

    private static void writeRefusalsAndAmbiguity() throws Exception {
        byte[] source = fit(100, 14);
        FakeUnit unit = new FakeUnit();
        FilesClient client = new FilesClient(unit);
        byte[] broken = source.clone();
        broken[97] ^= 2;
        expect(ProtocolException.class, () -> client.writeCourse("PlanTrip", broken));
        check(unit.writeChunks == 0 && unit.files.isEmpty(), "invalid FIT causes no writes");

        unit.refuseData = true;
        FilesClient.StatusException refused = expect(FilesClient.StatusException.class,
                () -> client.writeCourse("PlanTrip", source));
        check(refused.status == Status.CARD_ERROR && unit.files.isEmpty(), "WRITE_DATA refusal survives deferred delivery");
        unit.refuseData = false;
        unit.wrongWriteEndCount = true;
        expect(ProtocolException.class, () -> client.writeCourse("PlanTrip", source));
        unit.wrongWriteEndCount = false;
        unit.corruptSavedCourse = true;
        expect(ProtocolException.class, () -> client.writeCourse("PlanTrip", source));
        check(unit.files.size() == 1, "read-back failure does not issue deletion or rewrite");
    }

    private static void structuredFrameFuzz() throws Exception {
        Random random = new Random(510);
        int accepted = 0;
        int refused = 0;
        for (int i = 0; i < 300; i++) {
            Folder folder = Folder.values()[random.nextInt(3)];
            String key = switch (folder) {
                case ACTIVITIES -> ACTIVITY_KEY;
                case WORKOUTS -> "2026110805";
                case COURSES -> "13";
            };
            int check = folder == Folder.ACTIVITIES ? 0 : random.nextInt(65536);
            int length = 1 + random.nextInt(8192);
            boolean valid = i % 2 == 0;
            FilesClient client = clientFor(seq -> {
                byte[] entry = entry(seq, folder, key, check, length);
                if (!valid) {
                    switch (random.nextInt(3)) {
                        case 0 -> entry[2] ^= 32;
                        case 1 -> entry[3] = 'x';
                        default -> entry = Arrays.copyOf(entry, entry.length - 1);
                    }
                }
                return List.of(entry, end(seq, Status.OK, 1));
            });
            try {
                Entry listed = client.list(folder).get(0);
                check(valid && listed.key.equals(key) && listed.check == check && listed.sizeBytes == length, "fuzz valid entry");
                accepted++;
            } catch (ProtocolException exception) {
                check(!valid, "fuzz rejected only structurally changed entries");
                refused++;
            }
        }
        check(accepted == 150 && refused == 150, "structured fuzz reaches both outcomes");
    }

    private static FilesClient clientFor(Reply frames) {
        return new FilesClient(scripted(frames));
    }

    private static FilesTransport scripted(Reply frames) {
        return new FilesTransport() {
            @Override public List<byte[]> writeControl(byte[] command) {
                return frames.forSequence(command[1] & 255);
            }

            @Override public List<byte[]> poll() {
                return Collections.emptyList();
            }
        };
    }

    private static byte[] fit(int total, int header) {
        byte[] bytes = new byte[total];
        bytes[0] = (byte) header;
        bytes[1] = 0x20;
        put(bytes, 4, total - header - 2L, 4);
        System.arraycopy(".FIT".getBytes(StandardCharsets.US_ASCII), 0, bytes, 8, 4);
        for (int i = header; i < total - 2; i++) {
            bytes[i] = (byte) ((i * 17) & 255);
        }
        if (header != 12) {
            setCrc(bytes, header - 2);
        }
        setCrc(bytes, total - 2);
        return bytes;
    }

    private static void setCrc(byte[] bytes, int position) {
        int value = 0;
        for (int i = 0; i < position; i++) {
            value ^= bytes[i] & 255;
            for (int bit = 0; bit < 8; bit++) {
                int next = value & 1;
                value >>>= 1;
                if (next != 0) {
                    value ^= 0xA001;
                }
            }
        }
        put(bytes, position, value, 2);
    }

    private static long u32(byte[] bytes, int at) {
        return (bytes[at] & 255) + ((bytes[at + 1] & 255L) << 8)
                + ((bytes[at + 2] & 255L) << 16) + ((bytes[at + 3] & 255L) << 24);
    }

    private static void put(byte[] bytes, int at, long value, int width) {
        for (int i = 0; i < width; i++) {
            bytes[at + i] = (byte) (value >>> (i * 8));
        }
    }

    private static byte[] end(int seq, Status status, long count) {
        byte[] reply = {(byte) 0x83, (byte) seq, (byte) status.ordinal(), 0, 0, 0, 0};
        put(reply, 3, count, 4);
        return reply;
    }

    private static byte[] chunk(int seq, byte[] payload) {
        byte[] reply = new byte[payload.length + 2];
        reply[0] = (byte) 0x82;
        reply[1] = (byte) seq;
        System.arraycopy(payload, 0, reply, 2, payload.length);
        return reply;
    }

    private static byte[] entry(int seq, Folder folder, String key, int check, long size) {
        byte[] name = key.getBytes(StandardCharsets.US_ASCII);
        int checkBytes = folder == Folder.ACTIVITIES ? 0 : 2;
        byte[] reply = new byte[7 + name.length + checkBytes];
        reply[0] = (byte) 0x84;
        reply[1] = (byte) seq;
        reply[2] = (byte) name.length;
        System.arraycopy(name, 0, reply, 3, name.length);
        put(reply, 3 + name.length, check, checkBytes);
        put(reply, 3 + name.length + checkBytes, size, 4);
        return reply;
    }

    private static void check(boolean valid, String message) {
        if (!valid) {
            throw new AssertionError(message);
        }
    }

    private static <T extends Throwable> T expect(Class<T> expected, Checked action) throws Exception {
        try {
            action.run();
        } catch (Throwable actual) {
            if (expected.isInstance(actual)) {
                return expected.cast(actual);
            }
            throw actual;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    @FunctionalInterface
    private interface Checked {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface Reply {
        List<byte[]> forSequence(int seq);
    }

    private record Stored(Folder folder, String key, int check, byte[] bytes) {}

    private static final class FakeUnit implements FilesTransport {
        final List<Stored> files = new ArrayList<>();
        final List<Integer> readOffsets = new ArrayList<>();
        final Deque<byte[]> pending = new ArrayDeque<>();
        boolean disconnectAfterFirstChunk;
        boolean disconnected;
        boolean refuseData;
        boolean wrongWriteEndCount;
        boolean corruptSavedCourse;
        Status nextReadStatus = Status.OK;
        ByteArrayOutputStream writing;
        Folder writeFolder;
        String writeName;
        String writeDay;
        int writeSize;
        int writeChunks;
        int longestWriteFrame;
        long writeCrc;

        @Override public List<byte[]> writeControl(byte[] command) throws IOException {
            if (disconnected) {
                throw new IOException("link offline");
            }
            int opcode = command[0] & 255;
            int seq = command[1] & 255;
            switch (opcode) {
                case 4:
                    Folder folder = Folder.values()[command[2] & 255];
                    int count = 0;
                    pending.add(end((seq - 1) & 255, Status.OK, 17));
                    for (Stored stored : files) {
                        if (stored.folder == folder) {
                            pending.add(entry(seq, folder, stored.key, stored.check, stored.bytes.length));
                            count++;
                        }
                    }
                    pending.add(end(seq, Status.OK, count));
                    return List.of();
                case 5:
                    return receiveRead(command, seq);
                case 6:
                    return receiveBegin(command, seq);
                case 7:
                    return receiveData(command, seq);
                case 8:
                    return receiveEnd(seq);
                default:
                    throw new AssertionError("Unexpected Control opcode " + opcode);
            }
        }

        private List<byte[]> receiveRead(byte[] command, int seq) {
            Folder folder = Folder.values()[command[2] & 255];
            int offset = (int) u32(command, 3);
            readOffsets.add(offset);
            int keyLength = command[7] & 255;
            String key = new String(command, 8, keyLength, StandardCharsets.US_ASCII);
            int check = folder == Folder.ACTIVITIES ? 0
                    : (command[8 + keyLength] & 255) | ((command[9 + keyLength] & 255) << 8);
            Stored file = files.stream().filter(x -> x.folder == folder && x.key.equals(key) && x.check == check).findFirst().orElseThrow();
            assert command.length == 8 + keyLength + (folder == Folder.ACTIVITIES ? 0 : 2);
            int length = Math.min(file.bytes.length - offset, WINDOW);
            for (int cursor = offset; cursor < offset + length; cursor += 242) {
                pending.add(chunk(seq, Arrays.copyOfRange(file.bytes, cursor, Math.min(cursor + 242, offset + length))));
            }
            pending.add(end(seq, nextReadStatus, length));
            nextReadStatus = Status.OK;
            if (disconnectAfterFirstChunk) {
                disconnectAfterFirstChunk = false;
                disconnected = true;
                return List.of(Objects.requireNonNull(pending.poll()));
            }
            return List.of();
        }

        private List<byte[]> receiveBegin(byte[] command, int seq) {
            writing = new ByteArrayOutputStream();
            writeFolder = Folder.values()[command[2] & 255];
            if (writeFolder == Folder.COURSES) {
                writeName = new String(command, 12, command[11] & 255, StandardCharsets.US_ASCII) + ".fit";
                writeSize = (int) u32(command, 3);
                writeCrc = u32(command, 7);
            } else {
                writeDay = new String(command, 3, 8, StandardCharsets.US_ASCII);
                writeSize = (int) u32(command, 11);
                writeCrc = u32(command, 15);
                writeName = String.format(Locale.ROOT, "%08X.fit", writeCrc);
            }
            return List.of(end(seq, Status.OK, 0));
        }

        private List<byte[]> receiveData(byte[] command, int seq) {
            longestWriteFrame = Math.max(longestWriteFrame, command.length);
            writeChunks++;
            check(command.length > 6 && command.length <= 20, "WRITE_DATA default frame bound");
            check(u32(command, 2) == writing.size(), "WRITE_DATA contiguous offset");
            writing.write(command, 6, command.length - 6);
            if (refuseData && pending.isEmpty()) {
                pending.add(end(seq, Status.CARD_ERROR, writing.size()));
            }
            return List.of();
        }

        private List<byte[]> receiveEnd(int seq) {
            if (refuseData) {
                pending.add(end(seq, Status.BAD_REQUEST, 0));
                return List.of();
            }
            byte[] written = writing.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(written, 0, written.length);
            check(written.length == writeSize && crc.getValue() == writeCrc, "written CRC32 and size match WRITE_BEGIN");
            if (wrongWriteEndCount) {
                return List.of(end(seq, Status.OK, written.length - 1));
            }
            if (corruptSavedCourse) {
                written[written.length - 3] ^= 0x11;
                setCrc(written, written.length - 2);
            }
            String key = writeFolder == Folder.COURSES ? "00" : writeDay + "00";
            files.add(new Stored(writeFolder, key, FilesProtocol.nameCheck(writeName, written.length), written));
            return List.of(end(seq, Status.OK, written.length));
        }

        @Override public List<byte[]> poll() throws IOException {
            if (disconnected) {
                throw new IOException("link offline");
            }
            return pending.isEmpty() ? List.of() : List.of(pending.removeFirst());
        }

        void reconnect() {
            pending.clear();
            disconnected = false;
        }
    }
}
