package io.sriders.app;

import static io.sriders.app.LocalLibrary.Format;
import static io.sriders.app.LocalLibrary.ImportError;
import static io.sriders.app.LocalLibrary.Kind;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/** Standalone JDK 17 checks. Optional arguments name repository-generated FIT fixtures to verify. */
public final class LocalLibraryTest {
    private static final long ACTIVITY_START = 1165680000L;
    private static final String GPX = """
            <?xml version="1.0"?>
            <g:gpx xmlns:g="http://www.topografix.com/GPX/1/1" xmlns:x="urn:extensions">
              <g:metadata><g:name>Ruta &amp; prueba</g:name><g:author><g:name>ignored</g:name></g:author></g:metadata>
              <g:rte><g:rtept lat="0" lon="0"/><g:rtept lat="0" lon="0.0001"/></g:rte>
              <g:trk><g:name>track</g:name><g:trkseg>
                <g:trkpt lat="0" lon="179.999"><g:ele>10</g:ele></g:trkpt>
                <g:trkpt lat="0" lon="-179.999"><g:ele>30</g:ele></g:trkpt>
              </g:trkseg><g:trkseg>
                <g:trkpt lat="20" lon="1"><g:ele>90</g:ele></g:trkpt>
                <g:trkpt lat="20.001" lon="1"><g:ele>100</g:ele></g:trkpt>
              </g:trkseg></g:trk>
            </g:gpx>
            """;
    private static final String ZWO = """
            <workout_file><name>Test intervals</name><workout>
              <Warmup Duration="300" PowerLow="0.4" PowerHigh="0.6"/>
              <IntervalsT Repeat="3" OnDuration="30" OffDuration="60" OnPower="1.2" OffPower="0.55"/>
              <FreeRide Duration="30"><textevent timeoffset="1" message="Go"/></FreeRide>
            </workout></workout_file>
            """;
    private static final String ERG = """
            [COURSE HEADER]
            FILE NAME = Tempo
            MINUTES WATTS
            [END COURSE HEADER]
            [COURSE DATA]
            0.0 160
            3.0 160
            3.0 200
            4.0 200
            [END COURSE DATA]
            """;

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("sriders-library-tests-");
        try {
            Path root = temp.resolve("library");
            LocalLibrary library = open(root);
            routeAndArchive(library, root);
            workoutFormats(library);
            fitTypes(library);
            failuresAndInterruption(library, root);
            concurrentDuplicate(root);
            atomicPublish(temp.resolve("durability"));
            startupRecovery(temp);
            structuredFuzz(library);
            realFixtures(library, args);
            System.out.println("LocalLibrary checks passed");
        } finally {
            try (Stream<Path> files = Files.walk(temp)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void routeAndArchive(LocalLibrary library, Path root) throws Exception {
        byte[] source = utf8(GPX);
        LocalLibrary.Entry route = ingest(library, source, "../../Salida.gpx", Kind.ROUTE).entry;
        check(route.format == Format.GPX && route.displayName.equals("Salida.gpx"), "GPX name and format");
        check(route.title.equals("Ruta & prueba") && route.pointCount == 4, "GPX title and selection");
        check(route.points.get(0).segmentStart && route.points.get(2).segmentStart, "GPX segment breaks");
        closeTo(route.distanceMeters, 333.585, 0.02, "GPX antimeridian and split distance");
        closeTo(route.ascentMeters, 30, 0.001, "GPX ascent");
        check(route.durationSeconds == -1 && route.activityAtMillis == -1, "GPX absent time");
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
        check(hash.equals(route.id), "stable SHA-256 identity");
        check(Arrays.equals(source, Files.readAllBytes(library.originalFile(route.id).toPath())), "original is exact");
        check(library.find("../.import") == null && library.originalFile("../.import") == null, "invalid ID");
        check(library.setArchived(route.id, true).archived, "archive");
        LocalLibrary reopened = open(root);
        check(reopened.find(route.id).archived && reopened.find(route.id).points.size() == 4, "archive after reopen");
        check(library.list().get(0).points.isEmpty(), "lightweight list");
        LocalLibrary.ImportResult duplicate = ingest(reopened, source, "renamed.fit", null);
        check(duplicate.duplicate && duplicate.entry.archived && duplicate.entry.id.equals(route.id), "archive dedupe");
        check(duplicate.entry.displayName.equals("Salida.gpx"), "first name retained");
        expect(ImportError.WRONG_KIND, () -> ingest(reopened, source, "renamed.fit", Kind.RIDE));
        check(!reopened.setArchived(route.id, false).archived && !library.find(route.id).archived, "restore");
        LocalLibrary.Entry distinct = ingest(reopened, utf8(GPX.replace("prueba", "otra")), "Salida.gpx", null).entry;
        check(!distinct.id.equals(route.id) && library.list().size() == 2, "same name distinct content");
        LocalLibrary.Entry utf16 = ingest(library, GPX.getBytes(StandardCharsets.UTF_16), "", null).entry;
        check(utf16.title.equals(route.title) && utf16.displayName.equals("Import.gpx"), "UTF-16 XML");
        StringBuilder many = new StringBuilder("<gpx><rte>");
        for (int i = 0; i < 2501; i++) {
            many.append("<rtept lat='0' lon='").append(i == 111 ? 0.3 : i / 10000.0).append("'/>");
        }
        many.append("</rte></gpx>");
        LocalLibrary.Entry sampled = ingest(library, utf8(many.toString()), "large.gpx", null).entry;
        check(sampled.pointCount == 2501 && sampled.points.size() <= LocalLibrary.MAX_PREVIEW_POINTS, "bounded preview");
        closeTo(sampled.points.get(sampled.points.size() - 1).longitude, 0.25, 0, "last coordinate retained");
        check(Double.isNaN(sampled.ascentMeters), "missing elevation is not zero");
        closeTo(sampled.distanceMeters, 92025.05, 0.05, "distance includes unsampled points");
        closeTo(library.find(sampled.id).maxLongitude, 0.3, 0, "bounds include unsampled point");
    }

    private static void workoutFormats(LocalLibrary library) throws Exception {
        LocalLibrary.Entry intervals = ingest(library, utf8(ZWO), "generic", Kind.WORKOUT).entry;
        check(intervals.format == Format.ZWO && intervals.durationSeconds == 600, "ZWO measures duration");
        check(intervals.title.equals("Test intervals") && intervals.points.isEmpty(), "ZWO title");
        check(intervals.workoutStepCount == 5 && intervals.workoutSteps.get(3).repeatCount == 3, "ZWO repeat overview");
        LocalLibrary.WorkoutStep warmup = library.find(intervals.id).workoutSteps.get(0);
        check(warmup.type == LocalLibrary.WorkoutStepType.WARMUP && warmup.durationSeconds == 300 && warmup.powerPercent,
                "persisted ZWO warmup overview");
        closeTo(warmup.powerLow, 40, 0, "ZWO warmup percent");
        LocalLibrary.Entry erg = ingest(library, utf8(ERG), "tempo.txt", Kind.WORKOUT).entry;
        check(erg.format == Format.ERG && erg.durationSeconds == 240 && erg.title.equals("Tempo"), "ERG structure");
        check(erg.workoutStepCount == 2 && !erg.workoutSteps.get(1).powerPercent, "ERG explicit watts");
        LocalLibrary.Entry mrc = ingest(library, utf8(ERG.replace("WATTS", "PERCENT")), "workout.erg", null).entry;
        check(mrc.format == Format.MRC && mrc.durationSeconds == 240, "MRC resolved by units");
        expect(ImportError.UNSUPPORTED_FORMAT, () -> library.importFile(new ByteArrayInputStream(utf8(ZWO)), "x", null, true));
        expect(ImportError.UNSUPPORTED_FORMAT, () -> library.importFile(new ByteArrayInputStream(utf8(ZWO + "\n")), "x", null, true));
    }

    private static void fitTypes(LocalLibrary library) throws Exception {
        LocalLibrary.Entry ride = ingest(library, fit(4, false, 14), "ride.fit", Kind.RIDE).entry;
        check(ride.format == Format.FIT && ride.pointCount == 2, "FIT Activity and two points");
        closeTo(ride.distanceMeters, 1234.56, 1e-6, "FIT session distance");
        closeTo(ride.ascentMeters, 14, 0, "FIT session ascent");
        check(ride.durationSeconds == 123 && ride.activityAtMillis == 631065600000L + ACTIVITY_START * 1000,
                "FIT timer and epoch");
        check(ride.points.get(0).elevationMeters == 100 && ride.points.get(1).elevationMeters == 110,
                "FIT elevations");
        LocalLibrary.Entry course = ingest(library, fit(6, true, 12), "course.bin", null).entry;
        check(course.kind == Kind.ROUTE && course.title.equals("Course") && course.pointCount == 2,
                "big-endian 12-byte-header FIT Course");
        check(course.points.get(0).longitude < 0 && course.points.get(1).longitude < 0, "signed FIT coordinates");
        LocalLibrary.Entry workout = ingest(library, fit(5, false, 14), "workout.fit", Kind.WORKOUT).entry;
        check(workout.kind == Kind.WORKOUT && workout.durationSeconds == 75 && workout.title.equals("Tempo"), "FIT Workout");
        check(workout.workoutStepCount == 1 && workout.workoutSteps.get(0).durationSeconds == 75, "FIT workout overview");
        expect(ImportError.WRONG_KIND, () -> ingest(library, fit(4, false, 14), "ride.fit", Kind.ROUTE));
        expect(ImportError.UNSUPPORTED_FORMAT, () -> ingest(library, fit(2, false, 14), "settings.fit", null));
    }

    private static void failuresAndInterruption(LocalLibrary library, Path root) throws Exception {
        int before = library.list().size();
        expect(ImportError.EMPTY, () -> ingest(library, new byte[0], "empty.fit", null));
        expect(ImportError.UNSUPPORTED_FORMAT, () -> ingest(library, utf8("unrelated text"), "other.txt", null));
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, utf8("<gpx><rte><rtept lat='91' lon='0'/></rte></gpx>"), "bad.gpx", null));
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, utf8("<gpx><wpt lat='0' lon='0'/></gpx>"), "waypoint.gpx", null));
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, utf8("<!DOCTYPE gpx [<!ENTITY x SYSTEM 'file:///etc/hosts'>]>"
                + "<gpx><metadata><name>&x;</name></metadata></gpx>"), "entity.gpx", null));
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, utf8("<!DOCTYPE gpx [<!ENTITY x 'internal'>]>"
                + "<gpx><metadata><name>&x;</name></metadata></gpx>"), "internal-entity.gpx", null));
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, utf8(ERG.replace("4.0 200", "2.0 200")), "tempo.erg", null));
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, utf8(ZWO.replace("1.2", "1e9999")), "invalid.zwo", null));
        byte[] corrupted = fit(4, true, 14);
        corrupted[corrupted.length - 1] ^= 1;
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, corrupted, "crc.fit", null));
        byte[] shortFit = Arrays.copyOf(corrupted, corrupted.length - 3);
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, shortFit, "short.fit", null));
        byte[] longFit = Arrays.copyOf(corrupted, corrupted.length + 2);
        expect(ImportError.MALFORMED_FILE, () -> ingest(library, longFit, "trailing.fit", null));
        try {
            library.importFile(new InputStream() {
                @Override public int read() {
                    Thread.currentThread().interrupt();
                    return 'x';
                }
            }, "interrupted.gpx", null);
            throw new AssertionError("expected interrupted import");
        } catch (InterruptedIOException expected) {
            check(Thread.interrupted(), "interrupt preserved");
        }
        expect(ImportError.TOO_LARGE, () -> library.importFile(new InputStream() {
            private int sent;
            @Override public int read() {
                throw new AssertionError("bulk reads expected");
            }
            @Override public int read(byte[] bytes, int offset, int length) {
                sent += length;
                check(sent <= LocalLibrary.MAX_FILE_BYTES + 1, "bounded bytes from provider");
                return length;
            }
        }, "large.fit", null));
        check(library.list().size() == before, "failed imports do not modify library");
        try (Stream<Path> files = Files.list(root)) {
            check(files.noneMatch(path -> path.getFileName().toString().startsWith(".import-")), "failed staging cleaned");
        }
    }

    private static void concurrentDuplicate(Path root) throws Exception {
        byte[] content = utf8(GPX.replace("prueba", "threaded"));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            List<Future<LocalLibrary.ImportResult>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                results.add(workers.submit(() -> {
                    start.await();
                    return ingest(open(root), content, "same.gpx", null);
                }));
            }
            start.countDown();
            int newEntries = 0;
            String id = null;
            for (Future<LocalLibrary.ImportResult> future : results) {
                LocalLibrary.ImportResult result = future.get();
                newEntries += result.duplicate ? 0 : 1;
                check(id == null || id.equals(result.entry.id), "concurrent ID agrees");
                id = result.entry.id;
            }
            check(newEntries == 1, "concurrent import publishes once");
        } finally {
            workers.shutdownNow();
        }
    }

    private static void atomicPublish(Path root) throws Exception {
        byte[] source = utf8(GPX);
        LocalLibrary beforeRename = new LocalLibrary(root, path -> {
            if (path.getFileName().toString().startsWith(".import-")) {
                throw new IOException("simulated staging sync failure");
            }
        });
        try {
            ingest(beforeRename, source, "route.gpx", null);
            throw new AssertionError("staging failure expected");
        } catch (IOException expected) {
            check(open(root).list().isEmpty(), "staging failure leaves no visible object");
        }
        LocalLibrary afterRename = new LocalLibrary(root, path -> {
            if (path.equals(root)) {
                throw new IOException("simulated directory sync failure");
            }
        });
        try {
            ingest(afterRename, source, "route.gpx", null);
            throw new AssertionError("directory failure expected");
        } catch (IOException expected) {
            LocalLibrary reopened = open(root);
            LocalLibrary.ImportResult retried = ingest(reopened, source, "route.gpx", null);
            check(retried.duplicate, "retry sees whole published object");
            check(Arrays.equals(source, Files.readAllBytes(reopened.originalFile(retried.entry.id).toPath())),
                    "published bytes survive sync failure");
        }
    }

    private static void startupRecovery(Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("recover"));
        Path good = temp.resolve("recovery-source");
        byte[] source = utf8(GPX);
        LocalLibrary.Entry staged = ingest(open(good), source, "recovered.gpx", null).entry;
        Files.move(good.resolve(staged.id), root.resolve(".import-123"));

        Path stale = Files.createDirectory(root.resolve(".import-456"));
        Files.write(stale.resolve("original"), new byte[]{1, 2, 3});
        Path unknown = Files.createDirectory(root.resolve(".import-unrecognized"));
        Path nonDirectory = root.resolve(".import-789");
        Files.createSymbolicLink(nonDirectory, unknown);

        byte[] legacyBytes = utf8(GPX.replace("prueba", "legacy"));
        LocalLibrary.Entry legacy = ingest(open(good), legacyBytes, "legacy.gpx", null).entry;
        Path oldStage = Files.move(good.resolve(legacy.id), root.resolve(".import-890"));
        Files.delete(oldStage.resolve("ready-sha256"));
        Path oldMetadata = oldStage.resolve("entry-v1");
        byte[] oldData = Files.readAllBytes(oldMetadata);
        Files.write(oldMetadata, Arrays.copyOf(oldData, oldData.length - 33));

        LocalLibrary recovered = open(root);
        check(recovered.find(staged.id).displayName.equals("recovered.gpx"), "first read recovers ready stage");
        check(Arrays.equals(source, Files.readAllBytes(recovered.originalFile(staged.id).toPath())), "ready bytes preserved");
        check(Double.isNaN(recovered.find(legacy.id).minLatitude), "legacy metadata without extension recovered");
        check(!Files.exists(stale) && !Files.exists(root.resolve(".import-123")), "startup clears abandoned staging");
        check(Files.isDirectory(unknown) && Files.isSymbolicLink(nonDirectory), "unrecognized paths preserved");
    }

    private static void structuredFuzz(LocalLibrary library) throws Exception {
        Random random = new Random(510);
        int malformed = 0;
        int accepted = 0;
        for (int i = 0; i < 150; i++) {
            byte[] data = fit(4 + random.nextInt(3), random.nextBoolean(), random.nextBoolean() ? 12 : 14);
            if (i % 3 == 0) {
                data[data.length - 1] ^= 1 + random.nextInt(255);
            } else if (i % 3 == 1) {
                int header = data[0];
                data[header + random.nextInt(data.length - header - 2)] ^= 1 + random.nextInt(255);
                updateCrc(data, data.length - 2);
            }
            try {
                ingest(library, data, "varied.fit", null);
                accepted++;
            } catch (LocalLibrary.ImportException expected) {
                malformed++;
            }
        }
        check(malformed >= 50 && accepted >= 50, "FIT fuzz reached valid and corrupt checksummed framing");
    }

    private static void realFixtures(LocalLibrary library, String[] paths) throws Exception {
        for (String name : paths) {
            Path path = Path.of(name);
            byte[] bytes = Files.readAllBytes(path);
            LocalLibrary.Entry imported = ingest(library, bytes, path.getFileName().toString(), null).entry;
            check(Arrays.equals(bytes, Files.readAllBytes(library.originalFile(imported.id).toPath())), "fixture byte round trip");
            System.out.printf("%s: %s (%d points, %s m, %d s)%n", path.getFileName(), imported.kind,
                    imported.pointCount, imported.distanceMeters, imported.durationSeconds);
        }
    }

    private static LocalLibrary open(Path root) {
        return new LocalLibrary(root, ignored -> {});
    }

    private static LocalLibrary.ImportResult ingest(LocalLibrary library, byte[] bytes, String name, Kind kind)
            throws IOException {
        return library.importFile(new ByteArrayInputStream(bytes), name, kind);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void expect(ImportError reason, CheckedRun operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("expected " + reason);
        } catch (LocalLibrary.ImportException exception) {
            check(exception.reason == reason, "expected " + reason + " but got " + exception.reason + ": " + exception.getMessage());
        }
    }

    private static void closeTo(double actual, double expected, double tolerance, String message) {
        check(Math.abs(actual - expected) <= tolerance, message + ": " + actual);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static byte[] fit(int type, boolean big, int header) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        definition(body, 0, big, 0, 0, 1, 0, 4, 4, 0x86);
        body.writeBytes(new byte[]{0, (byte) type});
        value(body, ACTIVITY_START, 4, big);
        if (type == 6) {
            definition(body, 1, big, 31, 5, 7, 7);
            body.write(1);
            body.writeBytes(new byte[]{'C', 'o', 'u', 'r', 's', 'e', 0});
        }
        if (type == 4 || type == 6) {
            definition(body, 2, big, 20, 253, 4, 0x86, 0, 4, 0x85, 1, 4, 0x85, 2, 2, 0x84, 5, 4, 0x86);
            for (int i = 0; i < 2; i++) {
                body.write(i == 0 ? 2 : 0x80 | (2 << 5) | (int) ((ACTIVITY_START + 12) & 31));
                value(body, ACTIVITY_START + i * 12, 4, big);
                value(body, 10_000_000 + i * 100_000, 4, big);
                value(body, -5_000_000L + i * 80_000L, 4, big);
                value(body, 3000 + i * 50, 2, big);
                value(body, i * 10000L, 4, big);
            }
        }
        if (type == 4) {
            definition(body, 3, big, 18, 2, 4, 0x86, 8, 4, 0x86, 9, 4, 0x86, 22, 2, 0x84);
            body.write(3);
            value(body, ACTIVITY_START, 4, big);
            value(body, 123000, 4, big);
            value(body, 123456, 4, big);
            value(body, 14, 2, big);
        }
        if (type == 5) {
            definition(body, 1, big, 26, 8, 6, 7, 6, 2, 0x84);
            body.write(1);
            body.writeBytes(new byte[]{'T', 'e', 'm', 'p', 'o', 0});
            value(body, 1, 2, big);
            definition(body, 2, big, 27, 1, 1, 0, 2, 4, 0x86);
            body.write(2);
            body.write(0);
            value(body, 75000, 4, big);
        }
        ByteArrayOutputStream fit = new ByteArrayOutputStream();
        fit.writeBytes(new byte[]{(byte) header, 0x20, 0, 0});
        value(fit, body.size(), 4, false);
        fit.writeBytes(utf8(".FIT"));
        if (header == 14) {
            fit.write(0);
            fit.write(0);
        }
        fit.writeBytes(body.toByteArray());
        fit.write(0);
        fit.write(0);
        byte[] bytes = fit.toByteArray();
        if (header == 14) {
            updateCrc(bytes, 12);
        }
        updateCrc(bytes, bytes.length - 2);
        return bytes;
    }

    private static void definition(ByteArrayOutputStream bytes, int local, boolean big, int global, int... fields) {
        bytes.write(0x40 | local);
        bytes.write(0);
        bytes.write(big ? 1 : 0);
        value(bytes, global, 2, big);
        bytes.write(fields.length / 3);
        for (int field : fields) {
            bytes.write(field);
        }
    }

    private static void value(ByteArrayOutputStream bytes, long value, int width, boolean big) {
        for (int i = 0; i < width; i++) {
            bytes.write((int) (value >>> (8 * (big ? width - 1 - i : i))));
        }
    }

    private static void updateCrc(byte[] bytes, int end) {
        int crc = 0;
        for (int i = 0; i < end; i++) {
            crc ^= bytes[i] & 255;
            for (int bit = 0; bit < 8; bit++) {
                int carry = crc & 1;
                crc >>>= 1;
                if (carry != 0) crc ^= 0xA001;
            }
        }
        bytes[end] = (byte) crc;
        bytes[end + 1] = (byte) (crc >>> 8);
    }

    @FunctionalInterface
    private interface CheckedRun {
        void run() throws Exception;
    }
}
