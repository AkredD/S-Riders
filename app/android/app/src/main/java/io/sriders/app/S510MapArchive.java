package io.sriders.app;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Validates S-Riders OSM packs on the phone before granting the package any writes to the S510. */
final class S510MapArchive implements AutoCloseable {
    static final String ATTRIBUTION = "ATTRIB.TXT";
    private static final long MIB = 1024L * 1024L;
    private static final long MAX_ARCHIVE_BYTES = 512 * MIB;
    private static final long MAX_PACK_BYTES = 64 * MIB;
    private static final long MAX_DIRECTORY_BYTES = 4 * MIB;
    private static final int MAX_ENTRIES = 4096;
    private static final int MAX_ATTRIBUTION_BYTES = 16 * 1024;
    private static final int BLOCK = 16;
    private static final int HEADER_BYTES = 16 + BLOCK * BLOCK * 16;
    private static final Pattern PACK_NAME = Pattern.compile("OSM([0-9]{1,2})_([0-9]{1,5})_([0-9]{1,5})\\.PAK");

    record Entry(String name, File file, long size, byte[] digest) {
        boolean pack() { return !ATTRIBUTION.equals(name); }
    }

    private final File folder;
    private final List<Entry> entries = new ArrayList<>();

    private S510MapArchive(File folder) { this.folder = folder; }

    List<Entry> entries() { return entries; }

    static S510MapArchive extract(InputStream source, File cache) throws IOException {
        S510MapArchive archive = new S510MapArchive(Files.createTempDirectory(cache.toPath(), "s510-maps-").toFile());
        boolean complete = false;
        try {
            File staged = new File(archive.folder, "archive.zip");
            try (OutputStream out = Files.newOutputStream(staged.toPath())) {
                copy(source, out, new byte[64 * 1024], MAX_ARCHIVE_BYTES);
            }
            int count = validateDirectory(staged);
            try (ZipFile zip = new ZipFile(staged)) {
                if (zip.size() != count) throw invalid();
                archive.read(zip);
            }
            Files.delete(staged.toPath());
            complete = true;
            return archive;
        } finally {
            if (!complete) archive.close();
        }
    }

    // Read the fixed footer before ZipFile opens the directory, bounding entry count and memory.
    // PKWARE APPNOTE §4.3.16, https://pkware.cachefly.net/webdocs/casestudies/APPNOTE.TXT
    private static int validateDirectory(File file) throws IOException {
        final int footerBytes = 22;
        try (RandomAccessFile zip = new RandomAccessFile(file, "r")) {
            int tailBytes = (int) Math.min(zip.length(), footerBytes + 0xffffL);
            byte[] tail = new byte[tailBytes];
            zip.seek(zip.length() - tailBytes);
            zip.readFully(tail);
            ByteBuffer footer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = tailBytes - footerBytes; i >= 0; i--) {
                if (footer.getInt(i) != 0x06054b50 || Short.toUnsignedInt(footer.getShort(i + 20)) != tailBytes - i - footerBytes) {
                    continue;
                }
                int count = Short.toUnsignedInt(footer.getShort(i + 10));
                int size = footer.getInt(i + 12);
                int offset = footer.getInt(i + 16);
                long end = zip.length() - tailBytes + i;
                if (footer.getInt(i + 4) == 0 && Short.toUnsignedInt(footer.getShort(i + 8)) == count
                        && count >= 2 && count <= MAX_ENTRIES && size > 0 && size <= MAX_DIRECTORY_BYTES
                        && offset > 0 && offset + (long) size == end) return count;
                throw invalid();
            }
        }
        throw invalid();
    }

    private void read(ZipFile zip) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        Set<String> names = new HashSet<>();
        long total = 0;
        var items = zip.entries();
        while (items.hasMoreElements()) {
            ZipEntry item = items.nextElement();
            String name = fileName(item);
            Matcher pack = PACK_NAME.matcher(name);
            boolean attribution = ATTRIBUTION.equals(name);
            if ((!name.isEmpty() && !attribution && !pack.matches()) || (!name.isEmpty() && !names.add(name))) {
                throw invalid();
            }
            long limit = Math.min(MAX_ARCHIVE_BYTES - total, attribution || name.isEmpty()
                    ? MAX_ATTRIBUTION_BYTES : MAX_PACK_BYTES);
            if (item.getSize() > limit) throw invalid();
            if (name.isEmpty()) {
                total += copyEntry(zip, item, null, buffer, limit);
                continue;
            }
            File file = new File(folder, name);
            MessageDigest digest = sha256();
            long bytes;
            try (OutputStream out = new DigestOutputStream(Files.newOutputStream(file.toPath()), digest)) {
                bytes = copyEntry(zip, item, out, buffer, limit);
            }
            total += bytes;
            if (attribution) {
                String license = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                if (!license.contains("OpenStreetMap")) throw invalid();
            } else {
                validatePack(file, pack);
            }
            entries.add(new Entry(name, file, bytes, digest.digest()));
        }
        if (entries.size() < 2 || !names.contains(ATTRIBUTION)) throw invalid();
        // Install the attribution first, so an unplug can never leave new packs without attribution.
        entries.sort(Comparator.comparing(Entry::name));
    }

    private static String fileName(ZipEntry item) throws IOException {
        String path = item.getName();
        if (path.length() > 200 || path.startsWith("/") || path.indexOf('\\') >= 0) throw invalid();
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw invalid();
        }
        if (item.isDirectory() || parts[0].equals("__MACOSX")) return "";
        String name = parts[parts.length - 1];
        if (name.startsWith("._") || name.equals(".DS_Store")) return "";
        String parent = path.substring(0, path.length() - name.length()).toLowerCase(Locale.ROOT);
        if (!parent.isEmpty() && !parent.equals("osm/") && !parent.equals("rustfw/maps/osm/")) throw invalid();
        return name;
    }

    // Matches src/storage/osm.rs and tools/map_pack.py version 1 (little endian).
    private static void validatePack(File file, Matcher name) throws IOException {
        int zoom = Integer.parseInt(name.group(1));
        int x0 = BLOCK * Integer.parseInt(name.group(2));
        int y0 = BLOCK * Integer.parseInt(name.group(3));
        if (zoom < 4 || zoom > 16 || x0 >= 1 << zoom || y0 >= 1 << zoom
                || !file.getName().equals("OSM" + zoom + "_" + (x0 / BLOCK) + "_" + (y0 / BLOCK) + ".PAK")) {
            throw invalid();
        }
        try (RandomAccessFile pack = new RandomAccessFile(file, "r")) {
            long size = pack.length();
            byte[] header = new byte[HEADER_BYTES];
            pack.readFully(header);
            ByteBuffer index = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            if (index.getInt() != 0x504d534f || index.getShort() != 1 || index.get() != zoom || index.get() != BLOCK
                    || index.getInt() != x0 || index.getInt() != y0) throw invalid();
            boolean hasTile = false;
            while (index.hasRemaining()) {
                int h = index.getInt();
                int hSize = index.getInt();
                int p = index.getInt();
                int pSize = index.getInt();
                if ((h | hSize | p | pSize) == 0) continue;
                if (!inBounds(h, hSize, size) || !inBounds(p, pSize, size) || hSize < 4
                        || p < h + hSize || pSize > 120_000 || pSize % 4 != 0) throw invalid();
                pack.seek(h);
                int features = Integer.reverseBytes(pack.readInt());
                if (features < 0 || features > 8000 || hSize != 4 + 10 * features) throw invalid();
                hasTile = true;
            }
            if (!hasTile) throw invalid();
        }
    }

    private static boolean inBounds(int offset, int length, long size) {
        return offset >= HEADER_BYTES && offset % 4 == 0 && length >= 0 && offset + (long) length <= size;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static long copy(InputStream in, OutputStream out, byte[] buffer, long limit) throws IOException {
        long size = 0;
        for (int n; (n = in.read(buffer)) != -1; ) {
            size += n;
            if (size > limit) throw invalid();
            if (out != null) out.write(buffer, 0, n);
        }
        return size;
    }

    private static long copyEntry(ZipFile zip, ZipEntry entry, OutputStream out, byte[] buffer, long limit)
            throws IOException {
        CRC32 crc = new CRC32();
        try (InputStream source = new CheckedInputStream(zip.getInputStream(entry), crc)) {
            long bytes = copy(source, out, buffer, Math.min(entry.getSize(), limit));
            if (bytes != entry.getSize() || crc.getValue() != entry.getCrc()) throw invalid();
            return bytes;
        }
    }

    private static IOException invalid() { return new IOException("Invalid S510 offline map package"); }

    @Override public void close() {
        File[] files = folder.listFiles();
        if (files != null) for (File file : files) file.delete();
        folder.delete();
    }

}
