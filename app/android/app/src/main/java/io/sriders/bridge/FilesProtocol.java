package io.sriders.bridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** S510 file-service framing, as defined in src/link/filesvc.rs and src/app/filesvc.rs. */
public final class FilesProtocol {
    public static final int MAX_DATA_FRAME = 244;
    public static final int MAX_ENTRIES = 4096;
    public static final int MAX_RIDE_BYTES = 16 * 1024 * 1024;
    public static final int MAX_WORKOUT_BYTES = 8192;
    public static final int MAX_COURSE_BYTES = 1024 * 1024;
    public static final int DEFAULT_CONTROL_BYTES = 20;
    public static final int COURSE_NAME_MAX = DEFAULT_CONTROL_BYTES - 12;
    static final int WRITE_DATA_HEADER = 6;
    static final int MAX_READ_WINDOW = 32 * 1024;
    static final int LIST_IN = 0x04;
    static final int READ_IN = 0x05;
    static final int WRITE_BEGIN = 0x06;
    static final int WRITE_DATA = 0x07;
    static final int WRITE_END = 0x08;
    static final int DELETE = 0x09;
    static final int LIST_WITH_HASHES = 0x0C;
    static final int CHUNK = 0x82;
    static final int END = 0x83;
    static final int ENTRY_IN = 0x84;
    static final int DIGEST = 0x86;
    static final int SHA256_BYTES = 32;
    private static final int DIGEST_HEADER = 3;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final Pattern COURSE_NAME = Pattern.compile("[A-Za-z0-9 _-]{1," + COURSE_NAME_MAX + "}");
    private static final Pattern DEVICE_NAME = Pattern.compile("CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9]");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");
    private static final int[] FIT_CRC = fitCrcTable();

    private FilesProtocol() {}

    public enum Folder {
        ACTIVITIES(0, 12, 0, MAX_RIDE_BYTES),
        WORKOUTS(1, 10, 2, MAX_WORKOUT_BYTES),
        COURSES(2, 2, 2, MAX_COURSE_BYTES);

        public final int wireValue;
        final int keyLength;
        final int checkLength;
        final int maxBytes;

        Folder(int wireValue, int keyLength, int checkLength, int maxBytes) {
            this.wireValue = wireValue;
            this.keyLength = keyLength;
            this.checkLength = checkLength;
            this.maxBytes = maxBytes;
        }
    }

    public enum Status {
        OK, NOT_FOUND, BUSY, BAD_REQUEST, CARD_ERROR, READ_ONLY, MISMATCH, FULL;

        private static final Status[] VALUES = values();

        static Status decode(int code) throws ProtocolException {
            if (code >= VALUES.length) {
                throw new ProtocolException("Unrecognized S510 response status " + code + ".");
            }
            return VALUES[code];
        }
    }

    /** One immutable catalogue entry. Checks select the exact course or calendar file known to the listing. */
    public static final class Entry {
        public final Folder folder;
        public final String key;
        public final int check;
        public final int sizeBytes;
        /** Lowercase SHA-256 of the entire file, or null in an ordinary catalogue. */
        public final String sha256;

        Entry(Folder folder, String key, int check, int sizeBytes) {
            this(folder, key, check, sizeBytes, null);
        }

        private Entry(Folder folder, String key, int check, int sizeBytes, String sha256) {
            this.folder = folder;
            this.key = key;
            this.check = check;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
        }

        /** Returns the same row with the lowercase SHA-256 of its independently verified file bytes. */
        public Entry withSha256(String value) {
            if (value == null || !SHA256_HEX.matcher(value).matches()) {
                throw new IllegalArgumentException("Expected a lowercase SHA-256 digest.");
            }
            return new Entry(folder, key, check, sizeBytes, value);
        }

        Entry withHash(byte[] digest) {
            char[] hex = new char[SHA256_BYTES * 2];
            for (int i = 0; i < SHA256_BYTES; i++) {
                int value = unsigned(digest[i]);
                hex[i * 2] = HEX[value >>> 4];
                hex[i * 2 + 1] = HEX[value & 15];
            }
            return new Entry(folder, key, check, sizeBytes, new String(hex));
        }
    }

    public static final class ProtocolException extends IOException {
        private static final long serialVersionUID = 1L;

        ProtocolException(String message) {
            super(message);
        }
    }

    static final class End {
        final Status status;
        final long count;

        End(Status status, long count) {
            this.status = status;
            this.count = count;
        }
    }

    static byte[] list(int sequence, Folder folder) {
        return new byte[]{(byte) LIST_IN, (byte) sequence, (byte) folder.wireValue};
    }

    static byte[] listWithHashes(int sequence, Folder folder) {
        if (folder == Folder.ACTIVITIES) {
            throw new IllegalArgumentException("S510 hash catalogues are only available for routes and workouts.");
        }
        return new byte[]{(byte) LIST_WITH_HASHES, (byte) sequence, (byte) folder.wireValue};
    }

    static byte[] read(int sequence, Entry entry, int offset) {
        if (offset < 0 || offset > entry.sizeBytes) {
            throw new IllegalArgumentException("Read offset is outside the listed file.");
        }
        Folder folder = entry.folder;
        byte[] frame = new byte[8 + folder.keyLength + folder.checkLength];
        frame[0] = (byte) READ_IN;
        frame[1] = (byte) sequence;
        frame[2] = (byte) folder.wireValue;
        put32(frame, 3, offset);
        frame[7] = (byte) folder.keyLength;
        byte[] key = entry.key.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(key, 0, frame, 8, key.length);
        if (folder.checkLength != 0) {
            int at = 8 + folder.keyLength;
            frame[at] = (byte) entry.check;
            frame[at + 1] = (byte) (entry.check >>> 8);
        }
        return frame;
    }

    static String workoutDay(LocalDate day) {
        Objects.requireNonNull(day, "day");
        if (day.getYear() < 1 || day.getYear() > 9999) {
            throw new IllegalArgumentException("Workout date must have a four-digit year.");
        }
        return day.format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    static void validateCourseName(String name) {
        if (name == null || !COURSE_NAME.matcher(name).matches() || name.charAt(0) == ' '
                || name.charAt(name.length() - 1) == ' ' || DEVICE_NAME.matcher(name.toUpperCase(Locale.ROOT)).matches()) {
            throw new IllegalArgumentException("S510 course names use 1 to 8 ASCII letters, digits, spaces, hyphens or underscores.");
        }
    }

    static byte[] beginWorkout(int sequence, String day, int size, long crc) {
        byte[] frame = new byte[19];
        frame[0] = (byte) WRITE_BEGIN;
        frame[1] = (byte) sequence;
        frame[2] = (byte) Folder.WORKOUTS.wireValue;
        byte[] dayBytes = day.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(dayBytes, 0, frame, 3, dayBytes.length);
        put32(frame, 11, size);
        put32(frame, 15, crc);
        return frame;
    }

    static byte[] beginCourse(int sequence, String name, int size, long crc) {
        byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
        byte[] frame = new byte[12 + nameBytes.length];
        frame[0] = (byte) WRITE_BEGIN;
        frame[1] = (byte) sequence;
        frame[2] = (byte) Folder.COURSES.wireValue;
        put32(frame, 3, size);
        put32(frame, 7, crc);
        frame[11] = (byte) nameBytes.length;
        System.arraycopy(nameBytes, 0, frame, 12, nameBytes.length);
        return frame;
    }

    static byte[] writeData(int sequence, byte[] input, int offset, int length) {
        if (offset < 0 || length < 1 || length > MAX_DATA_FRAME - WRITE_DATA_HEADER
                || offset > input.length - length) {
            throw new IllegalArgumentException("The S510 write chunk is out of bounds.");
        }
        byte[] frame = new byte[WRITE_DATA_HEADER + length];
        frame[0] = (byte) WRITE_DATA;
        frame[1] = (byte) sequence;
        put32(frame, 2, offset);
        System.arraycopy(input, offset, frame, WRITE_DATA_HEADER, length);
        return frame;
    }

    static byte[] writeEnd(int sequence) {
        return new byte[]{(byte) WRITE_END, (byte) sequence};
    }

    static byte[] deleteFile(int sequence, Entry entry) {
        if (entry.folder == Folder.ACTIVITIES) {
            throw new IllegalArgumentException("Recorded rides cannot be deleted.");
        }
        byte[] key = entry.key.getBytes(StandardCharsets.US_ASCII);
        byte[] frame = new byte[6 + key.length];
        frame[0] = (byte) DELETE;
        frame[1] = (byte) sequence;
        frame[2] = (byte) entry.folder.wireValue;
        frame[3] = (byte) key.length;
        System.arraycopy(key, 0, frame, 4, key.length);
        frame[4 + key.length] = (byte) entry.check;
        frame[5 + key.length] = (byte) (entry.check >>> 8);
        return frame;
    }

    static int sequence(byte[] frame) throws ProtocolException {
        if (frame == null || frame.length < 2 || frame.length > MAX_DATA_FRAME) {
            throw new ProtocolException("S510 Data frame length is invalid.");
        }
        return unsigned(frame[1]);
    }

    static Entry entry(byte[] frame, Folder folder) throws ProtocolException {
        int keyLength = folder.keyLength;
        int endOfKey = 3 + keyLength;
        if (frame.length != endOfKey + folder.checkLength + 4 || unsigned(frame[2]) != keyLength) {
            throw new ProtocolException("S510 catalogue entry has the wrong key or frame length.");
        }
        for (int i = 3; i < endOfKey; i++) {
            if (frame[i] < '0' || frame[i] > '9') {
                throw new ProtocolException("S510 catalogue key contains non-digit characters.");
            }
        }
        int check = folder.checkLength == 0 ? 0 : unsigned16(frame, endOfKey);
        long length = unsigned32(frame, endOfKey + folder.checkLength);
        if (length == 0 || length > folder.maxBytes) {
            throw new ProtocolException("S510 listed a file with an invalid size: " + length + " bytes.");
        }
        return new Entry(folder, new String(frame, 3, keyLength, StandardCharsets.US_ASCII), check, (int) length);
    }

    static int copyDigest(byte[] frame, byte[] digest, int offset) throws ProtocolException {
        int length = Math.min(DEFAULT_CONTROL_BYTES - DIGEST_HEADER, SHA256_BYTES - offset);
        if (unsigned(frame[0]) != DIGEST || frame.length != DIGEST_HEADER + length
                || unsigned(frame[2]) != offset) {
            throw new ProtocolException("S510 catalogue digest chunk is missing, out of order or the wrong length.");
        }
        System.arraycopy(frame, DIGEST_HEADER, digest, offset, length);
        return offset + length;
    }

    static End end(byte[] frame) throws ProtocolException {
        if (frame.length != 7) {
            throw new ProtocolException("S510 END frame length is invalid.");
        }
        return new End(Status.decode(unsigned(frame[2])), unsigned32(frame, 3));
    }

    static long unsigned32(byte[] frame, int offset) {
        return unsigned(frame[offset]) | ((long) unsigned(frame[offset + 1]) << 8)
                | ((long) unsigned(frame[offset + 2]) << 16) | ((long) unsigned(frame[offset + 3]) << 24);
    }

    static int unsigned(byte value) {
        return value & 0xFF;
    }

    private static int unsigned16(byte[] frame, int offset) {
        return unsigned(frame[offset]) | (unsigned(frame[offset + 1]) << 8);
    }

    private static void put32(byte[] frame, int offset, long value) {
        for (int i = 0; i < 4; i++) {
            frame[offset + i] = (byte) (value >>> (8 * i));
        }
    }

    public static int nameCheck(String name, int size) {
        byte[] bytes = name.getBytes(StandardCharsets.US_ASCII);
        byte[] sizeBytes = new byte[4];
        put32(sizeBytes, 0, size);
        return crc(crc(0, bytes, bytes.length), sizeBytes, sizeBytes.length);
    }

    /** Checks FIT framing and both checksums using https://developer.garmin.com/fit/protocol/. */
    static boolean wholeFit(byte[] bytes) {
        if (bytes.length < 14 || !hasFitSignature(bytes)) {
            return false;
        }
        int header = unsigned(bytes[0]);
        if ((header != 12 && header < 14) || header > bytes.length - 2
                || unsigned32(bytes, 4) != bytes.length - header - 2L) {
            return false;
        }
        if (header >= 14) {
            int headerCrc = unsigned16(bytes, header - 2);
            if (headerCrc != 0 && crc(0, bytes, header - 2) != headerCrc) {
                return false;
            }
        }
        return crc(0, bytes, bytes.length - 2) == unsigned16(bytes, bytes.length - 2);
    }

    static boolean isTextCourse(byte[] bytes) {
        if (hasFitSignature(bytes)) {
            return false;
        }
        int start = bytes.length >= 3 && unsigned(bytes[0]) == 0xEF && unsigned(bytes[1]) == 0xBB
                && unsigned(bytes[2]) == 0xBF ? 3 : 0;
        while (start < bytes.length && (bytes[start] == ' ' || bytes[start] == '\t'
                || bytes[start] == '\r' || bytes[start] == '\n')) {
            start++;
        }
        return start < bytes.length && (bytes[start] == '<' || bytes[start] == '{');
    }

    private static boolean hasFitSignature(byte[] bytes) {
        return bytes.length >= 12 && bytes[8] == '.' && bytes[9] == 'F' && bytes[10] == 'I' && bytes[11] == 'T';
    }

    private static int[] fitCrcTable() {
        int[] table = new int[256];
        for (int i = 0; i < table.length; i++) {
            int value = i;
            for (int bit = 0; bit < 8; bit++) {
                value = (value >>> 1) ^ ((value & 1) == 0 ? 0 : 0xA001);
            }
            table[i] = value;
        }
        return table;
    }

    private static int crc(int value, byte[] bytes, int length) {
        for (int i = 0; i < length; i++) {
            value = (value >>> 8) ^ FIT_CRC[(value ^ bytes[i]) & 0xFF];
        }
        return value;
    }
}
