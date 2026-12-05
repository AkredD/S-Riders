package io.sriders.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Host test for the archive that Android imports. Optional argument checks a local real package privately. */
public final class S510MapArchiveTest {
    private static final String PACK = "OSM14_23_45.PAK";
    private static final byte[] ATTRIBUTION = "Map data by OpenStreetMap contributors".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws IOException {
        Path cache = Files.createTempDirectory("sriders-map-test-");
        try {
            for (String parent : new String[]{"", "osm/", "Rustfw/Maps/osm/"}) {
                try (S510MapArchive archive = S510MapArchive.extract(new ByteArrayInputStream(archive(parent)), cache.toFile())) {
                    var entries = archive.entries();
                    check(entries.size() == 2, "extract only map files and attribution");
                    check(entries.get(0).name().equals("ATTRIB.TXT"), "copy attribution first");
                    var pack = entries.get(1);
                    check(Arrays.equals(pack.digest(), S510MapArchive.sha256().digest(pack())), "preserve each byte");
                }
            }
            reject("unexpected file", cache, zip("ATTRIB.TXT", ATTRIBUTION, "ride.fit", pack()));
            reject("missing attribution", cache, zip(PACK, pack()));
            reject("mismatched block", cache, zip("ATTRIB.TXT", ATTRIBUTION, "OSM14_24_45.PAK", pack()));
            reject("duplicate block", cache, zip("ATTRIB.TXT", ATTRIBUTION, PACK, pack(), "osm/" + PACK, pack()));
            reject("traversal", cache, zip("ATTRIB.TXT", ATTRIBUTION, "../" + PACK, pack()));
            reject("oversized metadata", cache, zip("ATTRIB.TXT", new byte[16385], PACK, pack()));
            byte[] wrongIndex = pack();
            ByteBuffer.wrap(wrongIndex).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 5);
            reject("invalid tile index", cache, zip("ATTRIB.TXT", ATTRIBUTION, PACK, wrongIndex));
            byte[] cut = archive("");
            reject("truncated entry", cache, Arrays.copyOf(cut, 61));
            reject("missing ZIP footer after complete entries", cache, Arrays.copyOf(cut, cut.length - 22));
            if (args.length == 1) {
                try (InputStream source = Files.newInputStream(Path.of(args[0]));
                        S510MapArchive archive = S510MapArchive.extract(source, cache.toFile())) {
                    long bytes = archive.entries().stream().mapToLong(S510MapArchive.Entry::size).sum();
                    System.out.printf("Verified local map package: %d packs, %d bytes%n", archive.entries().size() - 1, bytes);
                }
            }
            System.out.println("S510 map archive tests passed");
        } finally {
            Files.delete(cache);
        }
    }

    private static byte[] archive(String parent) throws IOException {
        return zip("__MACOSX/._test", new byte[]{1, 2, 3}, parent + "._" + PACK, new byte[]{4},
                parent + ".DS_Store", new byte[]{5}, parent + "ATTRIB.TXT", ATTRIBUTION, parent + PACK, pack());
    }

    private static byte[] zip(Object... namesAndBytes) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(data)) {
            for (int i = 0; i < namesAndBytes.length; i += 2) {
                zip.putNextEntry(new ZipEntry((String) namesAndBytes[i]));
                zip.write((byte[]) namesAndBytes[i + 1]);
                zip.closeEntry();
            }
        }
        return data.toByteArray();
    }

    private static byte[] pack() {
        ByteBuffer data = ByteBuffer.allocate(4116).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x504d534f).putShort((short) 1).put((byte) 14).put((byte) 16).putInt(23 * 16).putInt(45 * 16);
        data.putInt(4112).putInt(4).putInt(4116).putInt(0);
        return data.array();
    }

    private static void reject(String name, Path cache, byte[] bytes) throws IOException {
        try (S510MapArchive archive = S510MapArchive.extract(new ByteArrayInputStream(bytes), cache.toFile())) {
            throw new AssertionError("accepted " + name + ": " + archive.entries().size() + " entries");
        } catch (IOException expected) {
            File[] temporary = cache.toFile().listFiles();
            check(temporary != null && temporary.length == 0, "removed staged data after " + name);
        }
    }

    private static void check(boolean passed, String name) {
        if (!passed) throw new AssertionError(name);
    }
}
