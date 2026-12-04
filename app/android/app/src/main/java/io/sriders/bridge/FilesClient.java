package io.sriders.bridge;

import static io.sriders.bridge.FilesProtocol.Entry;
import static io.sriders.bridge.FilesProtocol.Folder;
import static io.sriders.bridge.FilesProtocol.ProtocolException;
import static io.sriders.bridge.FilesProtocol.Status;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/** Blocking S510 file transfers for a worker thread. Connection lifecycle stays with the transport. */
public final class FilesClient {
    private static final long SILENCE_MS = 5_000;
    private static final long WRITE_END_SILENCE_MS = 30_000;
    private static final long MAX_RESPONSE_MS = 5 * 60_000;
    private static final int MAX_POLLS = 65_536;
    private static final int MAX_BATCH_FRAMES = FilesProtocol.MAX_ENTRIES + 1;
    private static final int MAX_READ_WINDOWS = FilesProtocol.MAX_RIDE_BYTES / 4096 + 1;
    private final FilesTransport transport;
    private final long silenceMillis;
    private final long pollPauseMillis;
    private int sequence;

    public FilesClient(FilesTransport transport) {
        this(transport, SILENCE_MS, 10);
    }

    FilesClient(FilesTransport transport, long silenceMillis, long pollPauseMillis) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.silenceMillis = silenceMillis;
        this.pollPauseMillis = pollPauseMillis;
    }

    public static class StatusException extends IOException {
        private static final long serialVersionUID = 1L;
        public final Status status;
        public final long count;

        StatusException(Status status, long count) {
            super("S510 responded " + status + ".");
            this.status = status;
            this.count = count;
        }
    }

    /** The unit is recording, saving, or exposing its storage to USB. */
    public static final class BusyException extends StatusException {
        private static final long serialVersionUID = 1L;

        BusyException(long count) {
            super(Status.BUSY, count);
        }
    }

    /** State of one read against one device, retaining only count-confirmed bytes across reconnect. */
    public static final class Download {
        public final Entry entry;
        private final byte[] bytes;
        private volatile int received;
        private int windows;
        private boolean complete;

        private Download(Entry entry) {
            this.entry = entry;
            this.bytes = new byte[entry.sizeBytes];
        }

        public int receivedBytes() {
            return received;
        }
    }

    /** Lists a device folder and checks the end count before exposing the catalogue. */
    public synchronized List<Entry> list(Folder folder) throws IOException {
        Objects.requireNonNull(folder, "folder");
        List<Entry> entries = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        FilesProtocol.End end = await(FilesProtocol.list(nextSequence(), folder), silenceMillis, -1, 0, frame -> {
            if (FilesProtocol.unsigned(frame[0]) != FilesProtocol.ENTRY_IN) {
                throw unexpected(frame);
            }
            if (entries.size() >= FilesProtocol.MAX_ENTRIES) {
                throw new ProtocolException("S510 catalogue exceeds the supported number of entries.");
            }
            Entry entry = FilesProtocol.entry(frame, folder);
            if (!keys.add(entry.key)) {
                throw new ProtocolException("S510 catalogue repeated a file key.");
            }
            entries.add(entry);
        });
        requireCount(end, entries.size());
        requireOk(end);
        return Collections.unmodifiableList(entries);
    }

    /** Makes resumable state for an entry returned by a device catalogue. */
    public Download startRead(Entry entry) {
        return new Download(Objects.requireNonNull(entry, "entry"));
    }

    public byte[] read(Entry entry) throws IOException {
        return read(startRead(entry));
    }

    /** Reads all remaining windows and returns a copy of the complete file. */
    public synchronized byte[] read(Download download) throws IOException {
        while (!readNext(download)) {
            // Each successful partial reply advances the confirmed offset.
        }
        synchronized (download) {
            return download.bytes.clone();
        }
    }

    /** Reads one window. Returns true only after the file reaches its announced size and passes validation. */
    public synchronized boolean readNext(Download download) throws IOException {
        Objects.requireNonNull(download, "download");
        synchronized (download) {
            if (download.complete) {
                return true;
            }
            if (download.windows >= MAX_READ_WINDOWS && download.received < download.bytes.length) {
                throw new ProtocolException("S510 file required too many read windows.");
            }
            int start = download.received;
            int maximum = Math.min(download.bytes.length - start, FilesProtocol.MAX_READ_WINDOW);
            Window window = new Window(download.bytes, start, maximum);
            FilesProtocol.End end = await(FilesProtocol.read(nextSequence(), download.entry, start),
                    silenceMillis, -1, 0, window::append);
            requireCount(end, window.copied);
            if (end.status == Status.OK || end.status == Status.BUSY) {
                int committed = start + window.copied;
                if (end.status == Status.OK && committed == download.bytes.length) {
                    // BUSY can confirm the byte count but only OK completes a read, including at EOF.
                    if (!validDownload(download)) {
                        download.received = 0;
                        download.windows = 0;
                        throw new ProtocolException("S510 file failed FIT framing or checksum validation.");
                    }
                    download.complete = true;
                } else if (end.status == Status.OK && window.copied == 0) {
                    throw new ProtocolException("S510 ended a read before the listed file size.");
                }
                if (window.copied > 0) {
                    download.windows++;
                }
                download.received = committed;
            }
            requireOk(end);
            return download.complete;
        }
    }

    /** Sends one FIT Course with its exact name, then verifies the saved bytes through the file service. */
    public synchronized Entry writeCourse(String name, byte[] fit) throws IOException {
        FilesProtocol.validateCourseName(name);
        byte[] source = writeSource(fit, Folder.COURSES);
        int seq = nextSequence();
        write(FilesProtocol.beginCourse(seq, name, source.length, crc32(source)), source);
        return verifyWrite(Folder.COURSES, name + ".fit", "", source);
    }

    /** Sends one FIT Workout to the chosen date, then verifies the saved bytes through the file service. */
    public synchronized Entry writeWorkout(LocalDate day, byte[] fit) throws IOException {
        String date = FilesProtocol.workoutDay(day);
        byte[] source = writeSource(fit, Folder.WORKOUTS);
        long crc = crc32(source);
        int seq = nextSequence();
        write(FilesProtocol.beginWorkout(seq, date, source.length, crc), source);
        return verifyWrite(Folder.WORKOUTS, String.format(Locale.ROOT, "%08X.fit", crc), date, source);
    }

    /** Removes the exact course named by its current slot and check. Activity deletion is not available. */
    public synchronized void deleteCourse(Entry entry) throws IOException {
        if (entry.folder != Folder.COURSES) throw new IllegalArgumentException("Only a course can be deleted here.");
        deleteFile(entry);
    }

    /** Removes the current checked course or workout. Callers must verify the full file identity before deletion. */
    public synchronized void deleteFile(Entry entry) throws IOException {
        FilesProtocol.End end = await(FilesProtocol.deleteFile(nextSequence(), entry), silenceMillis,
                -1, 0, FilesClient::rejectData);
        requireOk(end);
        requireCount(end, 1);
    }

    private void write(byte[] begin, byte[] source) throws IOException {
        int chunkCapacity = Math.min(transport.controlFrameLimit(), FilesProtocol.MAX_DATA_FRAME)
                - FilesProtocol.WRITE_DATA_HEADER;
        if (chunkCapacity < 1) {
            throw new ProtocolException("The Bluetooth link cannot carry an S510 write chunk.");
        }
        FilesProtocol.End response = await(begin, silenceMillis, -1, 0, FilesClient::rejectData);
        requireCount(response, 0);
        requireOk(response);
        int dataSequence = nextSequence();
        for (int offset = 0; offset < source.length; ) {
            checkInterrupted();
            int length = Math.min(chunkCapacity, source.length - offset);
            byte[] data = FilesProtocol.writeData(dataSequence, source, offset, length);
            for (byte[] reply : requireBatch(transport.writeControl(data))) {
                if (FilesProtocol.sequence(reply) == dataSequence) {
                    dataRefusal(reply, offset + length);
                }
            }
            offset += length;
        }
        FilesProtocol.End end = await(FilesProtocol.writeEnd(nextSequence()), WRITE_END_SILENCE_MS,
                dataSequence, source.length, FilesClient::rejectData);
        if (end.count > source.length) {
            throw new ProtocolException("S510 write reported more bytes than were sent.");
        }
        requireOk(end);
        requireCount(end, source.length);
    }

    private Entry verifyWrite(Folder folder, String filename, String keyPrefix, byte[] source) throws IOException {
        int check = FilesProtocol.nameCheck(filename, source.length);
        Entry match = null;
        for (Entry entry : list(folder)) {
            if (entry.check == check && entry.sizeBytes == source.length && entry.key.startsWith(keyPrefix)
                    && Arrays.equals(source, read(entry))) {
                if (match != null) {
                    throw new ProtocolException("S510 listed more than one matching saved file.");
                }
                match = entry;
            }
        }
        if (match == null) {
            throw new ProtocolException("The S510 reported a completed write, but the saved bytes could not be verified.");
        }
        return match;
    }

    private FilesProtocol.End await(byte[] command, long idleMillis, int dataSequence,
                                    int writeLength, FrameReceiver receiver) throws IOException {
        int activeSequence = FilesProtocol.unsigned(command[1]);
        checkInterrupted();
        long started = System.nanoTime();
        long lastFrame = started;
        List<byte[]> batch = transport.writeControl(command);
        for (int polls = 0; polls < MAX_POLLS; polls++) {
            checkInterrupted();
            long now = System.nanoTime();
            if (elapsedMillis(started, now) >= MAX_RESPONSE_MS || elapsedMillis(lastFrame, now) >= idleMillis) {
                throw new SocketTimeoutException("Timed out waiting for the S510 file service.");
            }
            boolean progressed = false;
            FilesProtocol.End end = null;
            for (byte[] frame : requireBatch(batch)) {
                int seq = FilesProtocol.sequence(frame);
                if (seq == dataSequence) {
                    dataRefusal(frame, writeLength);
                }
                if (seq != activeSequence) {
                    continue;
                }
                if (end != null) {
                    throw new ProtocolException("S510 returned a frame after END.");
                }
                progressed = true;
                if (FilesProtocol.unsigned(frame[0]) == FilesProtocol.END) {
                    end = FilesProtocol.end(frame);
                } else {
                    receiver.accept(frame);
                }
            }
            if (end != null) {
                return end;
            }
            if (progressed) {
                lastFrame = now;
            } else {
                pause();
            }
            batch = transport.poll();
        }
        throw new SocketTimeoutException("S510 response exceeded the supported number of polls.");
    }

    private void pause() throws InterruptedIOException {
        try {
            Thread.sleep(pollPauseMillis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("S510 transfer interrupted.");
        }
    }

    private static List<byte[]> requireBatch(List<byte[]> batch) throws ProtocolException {
        if (batch == null || batch.size() > MAX_BATCH_FRAMES) {
            throw new ProtocolException("S510 Data batch size is invalid.");
        }
        return batch;
    }

    private static void dataRefusal(byte[] frame, int writeLength) throws IOException {
        if (FilesProtocol.unsigned(frame[0]) != FilesProtocol.END) {
            throw unexpected(frame);
        }
        FilesProtocol.End end = FilesProtocol.end(frame);
        if (end.status == Status.OK || end.count > writeLength) {
            throw new ProtocolException("S510 returned an invalid WRITE_DATA response.");
        }
        requireOk(end);
    }

    private static void requireCount(FilesProtocol.End end, long received) throws ProtocolException {
        if (end.count != received) {
            throw new ProtocolException("S510 END count differs from the transferred length or entry count.");
        }
    }

    private static void requireOk(FilesProtocol.End end) throws StatusException {
        if (end.status == Status.BUSY) {
            throw new BusyException(end.count);
        }
        if (end.status != Status.OK) {
            throw new StatusException(end.status, end.count);
        }
    }

    private static void rejectData(byte[] frame) throws ProtocolException {
        throw unexpected(frame);
    }

    private static ProtocolException unexpected(byte[] frame) {
        return new ProtocolException("Unexpected S510 Data opcode " + FilesProtocol.unsigned(frame[0]) + ".");
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("S510 transfer interrupted.");
        }
    }

    private static byte[] writeSource(byte[] bytes, Folder folder) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > folder.maxBytes) {
            throw new IllegalArgumentException("The selected FIT exceeds the S510 file size limit or is empty.");
        }
        byte[] copy = bytes.clone();
        if (!FilesProtocol.wholeFit(copy)) {
            throw new ProtocolException("The selected FIT failed framing or checksum validation.");
        }
        return copy;
    }

    private static boolean validDownload(Download download) {
        return FilesProtocol.wholeFit(download.bytes)
                || (download.entry.folder == Folder.COURSES && FilesProtocol.isTextCourse(download.bytes));
    }

    private static long crc32(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length);
        return crc.getValue();
    }

    private static long elapsedMillis(long begin, long now) {
        return TimeUnit.NANOSECONDS.toMillis(now - begin);
    }

    private int nextSequence() {
        sequence = (sequence + 1) & 0xFF;
        return sequence;
    }

    @FunctionalInterface
    private interface FrameReceiver {
        void accept(byte[] frame) throws IOException;
    }

    private static final class Window {
        private final byte[] bytes;
        private final int start;
        private final int maximum;
        private int copied;

        Window(byte[] bytes, int start, int maximum) {
            this.bytes = bytes;
            this.start = start;
            this.maximum = maximum;
        }

        void append(byte[] frame) throws ProtocolException {
            if (FilesProtocol.unsigned(frame[0]) != FilesProtocol.CHUNK) {
                throw unexpected(frame);
            }
            int length = frame.length - 2;
            if (length <= 0 || length > maximum - copied) {
                throw new ProtocolException("S510 returned an empty or oversized file chunk.");
            }
            System.arraycopy(frame, 2, bytes, start + copied, length);
            copied += length;
        }
    }
}
