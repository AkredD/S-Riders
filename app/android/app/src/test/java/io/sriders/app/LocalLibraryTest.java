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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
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
            routeCleanup(temp.resolve("route-cleanup"));
            s510DeviceProvenance(temp.resolve("s510-file-import"));
            workoutFormats(library);
            fitTypes(library);
            workoutProfiles(temp);
            rideMapGeometry(temp.resolve("ride-map.fit"));
            scheduleAndOrigins(temp.resolve("schedule-and-origins"));
            reconcileSchedule(temp.resolve("reconcile-schedule"));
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
        closeTo(route.descentMeters, 0, 0.001, "GPX descent excludes the gap between segments");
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

    private static void routeCleanup(Path root) throws Exception {
        LocalLibrary library = open(root);
        byte[] source = utf8(GPX);
        LocalLibrary.Entry route = library.syncStravaRoute(new ByteArrayInputStream(source), "route.gpx", "111").entry;
        library.importStravaRoute(new ByteArrayInputStream(source), "same.gpx", "222");
        byte[] rideBytes = fit(4, false, 14);
        LocalLibrary.Entry ride = ingest(library, rideBytes, "ride.fit", Kind.RIDE).entry;
        LocalLibrary.Entry workout = ingest(library, utf8(ZWO), "workout.zwo", Kind.WORKOUT).entry;
        expect(ImportError.WRONG_KIND, () -> library.deleteRoute(ride.id));
        expect(ImportError.WRONG_KIND, () -> library.deleteRoute(workout.id));
        expect(ImportError.WRONG_KIND, () -> library.setRouteArchived(ride.id, true));

        library.setRouteArchived(route.id, true);
        check(library.find(route.id).archived && Files.exists(library.originalFile(route.id).toPath()),
                "archiving a route keeps its original");
        library.setRouteArchived(route.id, false);
        check(!library.find(route.id).archived, "route restore");

        // Simulate account sync that starts streaming before the route is deleted.
        InputStream downloading = new InputStream() {
            private final ByteArrayInputStream bytes = new ByteArrayInputStream(source);
            private boolean deleted;

            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                if (!deleted) {
                    library.deleteRoute(route.id);
                    deleted = true;
                }
                return bytes.read(buffer, offset, length);
            }

            @Override public int read() {
                return bytes.read();
            }
        };
        check(library.syncStravaRoute(downloading, "ongoing.gpx", "111") == null,
                "a completed deletion wins against an in-flight account sync");
        LocalLibrary reopened = open(root);
        check(reopened.find(route.id) == null && !Files.exists(root.resolve(route.id))
                && !Files.exists(root.resolve(".removed-route-" + route.id)), "route cleanup reclaims local files");
        check(reopened.stravaRouteExcluded("111") && reopened.stravaRouteExcluded("222")
                && !reopened.stravaRouteExcluded("333"), "every known Strava origin is durably excluded");
        check(reopened.syncStravaRoute(new ByteArrayInputStream(source), "skipped.gpx", "222") == null,
                "later account sync skips a deleted route");
        check(Arrays.equals(rideBytes, Files.readAllBytes(reopened.originalFile(ride.id).toPath()))
                && reopened.find(workout.id) != null, "ride and workout survive route cleanup");

        LocalLibrary.Entry added = reopened.importStravaRoute(new ByteArrayInputStream(source), "added.gpx", "111").entry;
        check(added.id.equals(route.id) && added.stravaRouteIds.equals(List.of("111")), "explicit link can re-add a route");
        Path removed = root.resolve(".removed-route-" + route.id);
        LocalLibrary interrupted = new LocalLibrary(root, path -> {
            if (path.equals(root) && Files.exists(removed)) throw new IOException("simulated cleanup interruption");
        });
        try {
            interrupted.deleteRoute(route.id);
            throw new AssertionError("cleanup interruption expected");
        } catch (IOException expected) {
            check(Files.isRegularFile(removed.resolve("original")), "cleanup retains bytes until the rename is durable");
        }

        Path afterRestart = Files.move(root, root.resolveSibling("reopened-cleanup"));
        Path preCleanupDownload = afterRestart.resolveSibling("pre-cleanup-download");
        LocalLibrary.Entry pending = open(preCleanupDownload)
                .syncStravaRoute(new ByteArrayInputStream(source), "pending.gpx", "111").entry;
        Files.move(preCleanupDownload.resolve(pending.id), afterRestart.resolve(".import-123"));
        Path unmarked = Files.createDirectory(afterRestart.resolve(".removed-route-" + ride.id));
        Files.write(unmarked.resolve("original"), rideBytes);
        LocalLibrary recovered = open(afterRestart);
        check(recovered.find(route.id) == null && !Files.exists(afterRestart.resolve(".removed-route-" + route.id))
                && !Files.exists(afterRestart.resolve(".import-123")), "restart reclaims the route without resurrecting an old sync");
        check(Files.isRegularFile(unmarked.resolve("original")) && recovered.find(ride.id) != null,
                "cleanup recovery leaves unrelated files and rides alone");
        Path empty = Files.createDirectory(afterRestart.resolve(".removed-route-" + route.id));
        recovered.importStravaRoute(new ByteArrayInputStream(source), "readded.gpx", "111");
        recovered.deleteRoute(route.id);
        check(Files.notExists(empty) && recovered.find(route.id) == null,
                "an empty directory left by a final cleanup interruption does not block a later deletion");
    }

    private static void s510DeviceProvenance(Path root) throws Exception {
        LocalLibrary library = open(root);
        byte[] workout = fit(5, false, 14);
        LocalDate first = LocalDate.of(2026, 12, 4);
        LocalLibrary.Entry received = library.importDeviceFile(new ByteArrayInputStream(workout), "s510.fit",
                Kind.WORKOUT, first).entry;
        check(library.importDeviceFile(new ByteArrayInputStream(workout), "next.fit", Kind.WORKOUT,
                first.plusDays(1)).duplicate, "an identical S510 workout keeps distinct calendar days");
        LocalLibrary reopened = open(root);
        check(reopened.find(received.id).deviceSource && !reopened.find(received.id).intervalsWorkout,
                "S510 workouts reopen with their own provenance");
        List<LocalLibrary.ScheduledWorkout> occurrences = reopened.scheduledWorkouts();
        check(occurrences.size() == 2 && occurrences.get(0).day.equals(first)
                && occurrences.get(0).eventId < 0 && occurrences.get(1).day.equals(first.plusDays(1)),
                "S510 dates survive across library instances");
        reopened.recordScheduledWorkout(801, first, "Intervals session", received.id);
        check(reopened.scheduledWorkouts().size() == 2 && reopened.scheduledWorkouts().get(0).eventId == 801,
                "an Intervals event takes precedence over the same file and S510 date");

        reopened.setPlannedFileArchived(received.id, true, Kind.WORKOUT);
        check(reopened.scheduledWorkouts().isEmpty() && reopened.mirrorRemovedEntries().contains(received.id),
                "archiving a workout hides all occurrences and marks it removed from mirrors");
        check(reopened.importDeviceFile(new ByteArrayInputStream(workout), "device.fit", Kind.WORKOUT, first) == null,
                "a verified device workout cannot revive an archive");
        reopened.setPlannedFileArchived(received.id, false, Kind.WORKOUT);
        check(reopened.scheduledWorkouts().size() == 2 && !reopened.mirrorRemovedEntries().contains(received.id),
                "restoring a workout reactivates calendar dates and the mirror");
        reopened.deletePlannedFile(received.id, Kind.WORKOUT);
        check(reopened.find(received.id) == null && reopened.scheduledWorkouts().isEmpty()
                && reopened.mirrorRemovedDigests(Kind.WORKOUT).contains(received.id),
                "deleting a workout hides deleted calendar links and keeps its digest");
        check(reopened.importIntervalsWorkout(new ByteArrayInputStream(workout), "intervals.fit") == null,
                "account sync cannot immediately reimport a deleted workout");
        check(ingest(reopened, workout, "explicit.fit", Kind.WORKOUT).entry.id.equals(received.id)
                && !reopened.mirrorRemovedDigests(Kind.WORKOUT).contains(received.id),
                "explicit file import permits adding a deleted workout again");

        byte[] gpx = utf8("<gpx><rte><rtept lat='39' lon='-0.1'/><rtept lat='39.02' lon='-0.1'/></rte></gpx>");
        LocalLibrary.Entry route = ingest(reopened, gpx, "short.gpx", Kind.ROUTE).entry;
        byte[] course = S510FitCourse.encode(reopened.originalFile(route.id).toPath(), route.sizeBytes, route.title);
        String wire = reopened.deviceEncodingDigest(route);
        reopened.deleteRoute(route.id);
        check(reopened.mirrorRemovedDigests(Kind.ROUTE).contains(wire)
                && reopened.importDeviceFile(new ByteArrayInputStream(course), "device.fit", Kind.ROUTE, null) == null,
                "deletion blocks an older S510 FIT copy of a GPX route");

        LocalLibrary.Entry zwo = ingest(reopened, utf8(ZWO), "timer.zwo", Kind.WORKOUT).entry;
        byte[] converted = LocalLibrary.convertForS510(zwo, reopened.originalFile(zwo.id).toPath());
        String convertedDigest = reopened.deviceEncodingDigest(zwo);
        check(convertedDigest.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(converted))),
                "supported text workouts use the exact same bytes for mirror identity and transfer");
        LocalDate externalDay = first.plusDays(2);
        check(reopened.recordDeviceWorkoutDay(zwo.id, externalDay)
                        && !reopened.recordDeviceWorkoutDay(zwo.id, externalDay),
                "an existing source workout can adopt a new S510 day exactly once");
        LocalLibrary afterReopen = open(root);
        List<LocalLibrary.ScheduledWorkout> linkedDays = afterReopen.scheduledWorkouts().stream()
                .filter(occurrence -> occurrence.entryId.equals(zwo.id)).toList();
        LocalLibrary.Entry reopenedWorkout = afterReopen.find(zwo.id);
        check(linkedDays.size() == 1 && linkedDays.get(0).day.equals(externalDay)
                        && !reopenedWorkout.deviceSource && reopenedWorkout.format == Format.ZWO,
                "the S510 day survives reopening and preserves the original and its file source");
        reopened.setPlannedFileArchived(zwo.id, true, Kind.WORKOUT);
        check(reopened.mirrorRemovedDigests(Kind.WORKOUT).contains(convertedDigest)
                && reopened.importDeviceFile(new ByteArrayInputStream(converted), "old.fit", Kind.WORKOUT, first) == null
                && !afterReopen.recordDeviceWorkoutDay(zwo.id, first),
                "an archived text workout blocks its converted FIT counterpart");
        reopened.deletePlannedFile(zwo.id, Kind.WORKOUT);
        check(reopened.mirrorRemovedDigests(Kind.WORKOUT).contains(convertedDigest)
                        && !afterReopen.recordDeviceWorkoutDay(zwo.id, first),
                "the text workout's wire digest survives permanent cleanup");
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
        closeTo(ride.descentMeters, 27, 0, "FIT session descent");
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

    private static void workoutProfiles(Path temp) throws Exception {
        Path zwo = temp.resolve("profile.zwo");
        Files.write(zwo, utf8(ZWO.replace("<FreeRide", "<Cooldown Duration=\"45\" PowerLow=\"0.7\" PowerHigh=\"0.4\"/><FreeRide")));
        WorkoutProfile structured = FileImport.workoutProfile(zwo, Files.size(zwo), "profile.zwo");
        check(structured.complete && structured.intervals.size() == 9
                && structured.intervals.stream().mapToLong(WorkoutProfile.Interval::seconds).sum() == 645,
                "ZWO profile expands every repetition and retains open timed steps");
        WorkoutProfile.Interval cooldown = structured.intervals.get(7);
        check(cooldown.ramp() && cooldown.startPower() > cooldown.endPower(), "descending ramp keeps its direction");
        check(!structured.intervals.get(8).hasPower(), "free ride has timing without a power target");

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        definition(body, 0, false, 0, 0, 1, 0);
        body.writeBytes(new byte[]{0, 5});
        definition(body, 1, false, 27, 1, 1, 0, 2, 4, 0x86, 3, 1, 0, 4, 4, 0x86, 5, 4, 0x86, 6, 4, 0x86);
        writeFitWorkoutStep(body, 0, 30000, 0, 55, 60);
        writeFitWorkoutStep(body, 0, 15000, 0, 90, 110);
        writeFitWorkoutStep(body, 6, 0, 3, 0, 0);
        writeFitWorkoutStep(body, 5, 0, 0, 0, 0);
        Path fit = temp.resolve("profile.fit");
        Files.write(fit, fitFile(body, 14));
        WorkoutProfile repeated = FileImport.workoutProfile(fit, Files.size(fit), "profile.fit");
        check(!repeated.complete && repeated.intervals.size() == 6
                && repeated.intervals.stream().mapToLong(WorkoutProfile.Interval::seconds).sum() == 135,
                "FIT repeats use the original start index, with a timed prefix before a manual lap");
        check(!repeated.intervals.get(1).ramp() && repeated.intervals.get(1).startPower() == 90
                && repeated.intervals.get(1).endPower() == 110, "FIT power range stays a band");
    }

    private static void writeFitWorkoutStep(ByteArrayOutputStream body, int type, long duration,
            int repeats, int low, int high) {
        body.write(1);
        body.write(type);
        value(body, duration, 4, false);
        body.write(4);
        value(body, repeats, 4, false);
        value(body, low, 4, false);
        value(body, high, 4, false);
    }

    private static void rideMapGeometry(Path fixture) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        definition(body, 0, false, 0, 0, 1, 0);
        body.writeBytes(new byte[]{0, 4});
        definition(body, 1, false, 20, 253, 4, 0x86, 0, 4, 0x85, 1, 4, 0x85);
        definition(body, 2, false, 21, 0, 1, 0, 1, 1, 0);
        for (int i = 0; i < 1000; i++) {
            if (i == 700) body.writeBytes(new byte[]{2, 0, 1, 2, 0, 0});
            body.write(1);
            value(body, ACTIVITY_START + i + (i >= 500 ? 25 : 0), 4, false);
            value(body, 10000000 + i * 10, 4, false);
            value(body, -5000000 + i * 20, 4, false);
        }
        byte[] bytes = fitFile(body, 14);
        Files.write(fixture, bytes);
        FileImport.Parsed preview = FitImport.parse(fixture, bytes.length);
        FileImport.Parsed dense = FitImport.parseRideMap(fixture, bytes.length);
        check(preview.points.size() <= LocalLibrary.MAX_PREVIEW_POINTS && dense.points.size() == 1000,
                "ride map preserves dense GPS samples without growing the persisted preview");
        check(dense.points.get(500).segmentStart && dense.points.get(700).segmentStart
                && !dense.points.get(499).segmentStart && !dense.points.get(699).segmentStart,
                "timestamp gaps and timer pauses break the displayed track");

        RideMapMatch.Position corner = positionAt(40, 0);
        List<RideMapMatch.Position> road = List.of(positionAt(0, 0), corner, positionAt(40, 55));
        List<LocalLibrary.Point> observations = List.of(fixAt(8, 2, true), fixAt(37, 35, false),
                fixAt(40, 45, true), fixAt(240, 50, false));
        RideMapMatch.Trace aligned = RideMapMatch.align(observations, List.of(road), 0);
        check(aligned.matchedLinks() == 1 && aligned.lines().get(0).stream().anyMatch(p ->
                Math.abs(p.longitude() - corner.longitude()) < 1e-8 && Math.abs(p.latitude()) < 1e-8),
                "map matching inserts the actual road corner");
        check(aligned.gaps().size() == 2 && aligned.gaps().stream().allMatch(gap -> gap.size() == 2),
                "explicit pause and long jump remain straight and separate");

        List<LocalLibrary.Point> parallelFixes = List.of(fixAt(10, 6, true), fixAt(25, 6, false));
        List<List<RideMapMatch.Position>> parallel = List.of(List.of(positionAt(0, 0), positionAt(50, 0)),
                List.of(positionAt(0, 12), positionAt(50, 12)));
        RideMapMatch.Trace uncertain = RideMapMatch.align(parallelFixes, parallel, 0);
        check(uncertain.matchedLinks() == 0 && uncertain.lines().get(0).equals(
                List.of(positionAt(10, 6), positionAt(25, 6))), "ambiguous parallel roads retain recorded GPS");
    }

    private static RideMapMatch.Position positionAt(double east, double north) {
        return new RideMapMatch.Position(north / 111195, east / 111195);
    }

    private static LocalLibrary.Point fixAt(double east, double north, boolean segmentStart) {
        RideMapMatch.Position position = positionAt(east, north);
        return new LocalLibrary.Point(position.latitude(), position.longitude(), Double.NaN, segmentStart);
    }

    private static void scheduleAndOrigins(Path root) throws Exception {
        LocalLibrary library = open(root);
        LocalDate firstDay = LocalDate.of(2026, 11, 6);
        LocalDate secondDay = firstDay.plusDays(2);
        byte[] workoutBytes = fit(5, false, 14);
        LocalLibrary.Entry priorWorkout = ingest(library, workoutBytes, "2026-11-06 Tempo.fit", Kind.WORKOUT).entry;
        check(library.scheduledWorkouts().isEmpty() && !priorWorkout.intervalsWorkout,
                "a date in a manual FIT filename does not imply an Intervals source");
        library.recordScheduledWorkout(101, secondDay, "Set Sat", priorWorkout.id);
        library.recordScheduledWorkout(100, firstDay, "Set Fri", priorWorkout.id);
        check(library.find(priorWorkout.id).intervalsWorkout, "linking the calendar records the Intervals source");
        Files.delete(root.resolve(priorWorkout.id).resolve("intervals-workout-v1"));
        LocalLibrary reopened = open(root);
        List<LocalLibrary.ScheduledWorkout> occurrences = reopened.scheduledWorkouts();
        check(reopened.find(priorWorkout.id).intervalsWorkout, "an older calendar record supplies the workout source");
        check(occurrences.size() == 2 && occurrences.get(0).eventId == 100 && occurrences.get(1).eventId == 101,
                "distinct persisted event IDs with identical original bytes");
        check(occurrences.get(0).day.equals(firstDay) && occurrences.get(1).day.equals(secondDay)
                && occurrences.get(0).entryId.equals(occurrences.get(1).entryId), "calendar occurrence dates are independent of FIT identity");
        library.setArchived(priorWorkout.id, true);
        check(reopened.scheduledWorkouts().isEmpty() && reopened.scheduledWorkouts(true).size() == 2
                && reopened.scheduledWorkouts(true).stream().allMatch(entry -> entry.archived), "archive hides occurrences, but leaves their links intact");
        reopened.recordScheduledWorkout(100, secondDay, "Moved and renamed", priorWorkout.id);
        check(reopened.scheduledWorkouts().isEmpty(), "resync metadata alone does not unarchive the original");
        library.setArchived(priorWorkout.id, false);
        check(reopened.scheduledWorkouts().get(0).title.equals("Moved and renamed")
                && reopened.scheduledWorkouts().get(0).day.equals(secondDay), "restore reflects date and title updates for a stable event ID");
        byte[] revisedBytes = fit(5, true, 14);
        LocalLibrary.Entry revision = ingest(library, revisedBytes, "updated.fit", Kind.WORKOUT).entry;
        reopened.recordScheduledWorkout(100, secondDay, "Updated FIT", revision.id);
        reopened.recordScheduledWorkout(100, secondDay, "Updated FIT", revision.id);
        check(library.scheduledWorkouts().size() == 2 && library.scheduledWorkouts().get(0).entryId.equals(revision.id)
                && library.scheduledWorkouts().get(1).entryId.equals(priorWorkout.id), "an event retry or update never duplicates its link");
        check(Arrays.equals(workoutBytes, Files.readAllBytes(library.originalFile(priorWorkout.id).toPath())), "updating schedule preserves earlier FIT bytes");

        byte[] sourceRoute = utf8(GPX.replace("<g:ele>100</g:ele>", "<g:ele>65</g:ele>"));
        LocalLibrary.Entry route = ingest(library, sourceRoute, "manual.gpx", Kind.ROUTE).entry;
        check(route.stravaRouteId == null, "manual import carries no Strava provenance");
        String firstRouteId = "9223372036854775807";
        String secondRouteId = "18446744073709551615";
        LocalLibrary.ImportResult fromStrava = library.importStravaRoute(new ByteArrayInputStream(sourceRoute), "remote.gpx", firstRouteId);
        check(fromStrava.duplicate && fromStrava.entry.id.equals(route.id) && fromStrava.entry.stravaRouteId.equals(firstRouteId),
                "Strava provenance is attached on byte dedupe without changing the route original");
        library.importStravaRoute(new ByteArrayInputStream(sourceRoute), "second-origin.gpx", secondRouteId);
        check(reopened.find(route.id).stravaRouteIds.equals(List.of(firstRouteId, secondRouteId)), "all known Strava origins survive reopen");
        closeTo(reopened.find(route.id).descentMeters, 25, 0.001, "GPX downhill accumulation excludes segment split");
        expect(ImportError.UNSUPPORTED_FORMAT,
                () -> library.importStravaRoute(new ByteArrayInputStream(fit(6, false, 14)), "course.fit", firstRouteId));

        byte[] rideBytes = fit(4, false, 14);
        LocalLibrary.Entry originalRide = ingest(library, rideBytes, "manual-ride.fit", Kind.RIDE).entry;
        LocalLibrary.ImportResult fromHistory = library.importIntervalsRide(new ByteArrayInputStream(rideBytes),
                new IntervalsIntegration.Ride("i9007199254740993", firstDay, "Intervalos de montaña"));
        LocalLibrary.Entry ride = reopened.find(originalRide.id);
        check(fromHistory.duplicate && ride.id.equals(originalRide.id) && ride.recordedDay.equals(firstDay)
                && ride.intervalsRideId.equals("i9007199254740993") && ride.title.equals("Intervalos de montaña"),
                "Intervals activity metadata adds original local date and title on byte dedupe");
        check(ride.displayName.equals("manual-ride.fit") && Arrays.equals(rideBytes, Files.readAllBytes(library.originalFile(ride.id).toPath())),
                "importing provider metadata preserves existing ride name on disk and exact original contents");
    }

    private static void reconcileSchedule(Path root) throws Exception {
        LocalLibrary library = open(root);
        LocalDate from = LocalDate.of(2026, 11, 6);
        LocalDate to = from.plusDays(2);
        check(!library.reconcileScheduledWorkouts(from, to, Set.of()), "a missing local schedule needs no reconciliation");
        byte[] vanishedBytes = fit(5, false, 14);
        byte[] archivedBytes = fit(5, true, 14);
        byte[] keptBytes = fit(5, false, 12);
        LocalLibrary.Entry vanished = ingest(library, vanishedBytes, "vanished.fit", Kind.WORKOUT).entry;
        LocalLibrary.Entry archived = ingest(library, archivedBytes, "archived.fit", Kind.WORKOUT).entry;
        LocalLibrary.Entry kept = ingest(library, keptBytes, "kept.fit", Kind.WORKOUT).entry;
        library.recordScheduledWorkout(100, from.minusDays(1), "Before", kept.id);
        library.recordScheduledWorkout(101, from, "Gone on first day", vanished.id);
        library.recordScheduledWorkout(102, from.plusDays(1), "Listed but no new download yet", kept.id);
        library.recordScheduledWorkout(103, to, "Gone while archived", archived.id);
        library.recordScheduledWorkout(104, to.plusDays(1), "After", kept.id);
        library.setArchived(archived.id, true);
        Files.delete(root.resolve(vanished.id).resolve("intervals-workout-v1"));

        check(library.reconcileScheduledWorkouts(from, to, Set.of(102L, 400L)), "reconciliation removed links at each inclusive boundary");
        LocalLibrary reopened = open(root);
        List<Long> remaining = new ArrayList<>();
        for (LocalLibrary.ScheduledWorkout event : reopened.scheduledWorkouts(true)) {
            remaining.add(event.eventId);
        }
        check(remaining.equals(List.of(100L, 102L, 104L)), "listed event and both outside dates survive reopen");
        check(reopened.find(vanished.id).intervalsWorkout && reopened.find(archived.id).intervalsWorkout,
                "a removed calendar link leaves the workout source on the original");
        check(Arrays.equals(vanishedBytes, Files.readAllBytes(reopened.originalFile(vanished.id).toPath()))
                && Arrays.equals(archivedBytes, Files.readAllBytes(reopened.originalFile(archived.id).toPath()))
                && reopened.find(archived.id).archived, "disappearing links leave the exact original bytes and archive marker");
        check(!reopened.reconcileScheduledWorkouts(from, to, Set.of(102L, 400L)), "retry is a no-op");
        check(reopened.reconcileScheduledWorkouts(from, to, Set.of()) && reopened.scheduledWorkouts().size() == 2,
                "an empty confirmed window clears only its stale links");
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
        Files.write(oldMetadata, Arrays.copyOf(oldData, oldData.length - 42));

        LocalLibrary recovered = open(root);
        check(recovered.find(staged.id).displayName.equals("recovered.gpx"), "first read recovers ready stage");
        check(Arrays.equals(source, Files.readAllBytes(recovered.originalFile(staged.id).toPath())), "ready bytes preserved");
        check(Double.isNaN(recovered.find(legacy.id).minLatitude), "legacy metadata without extension recovered");
        closeTo(recovered.find(legacy.id).descentMeters, 0, 0.001, "legacy detail gets descent from its original");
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

    static byte[] fit(int type, boolean big, int header) {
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
            definition(body, 3, big, 18, 2, 4, 0x86, 8, 4, 0x86, 9, 4, 0x86, 22, 2, 0x84, 23, 2, 0x84);
            body.write(3);
            value(body, ACTIVITY_START, 4, big);
            value(body, 123000, 4, big);
            value(body, 123456, 4, big);
            value(body, 14, 2, big);
            value(body, 27, 2, big);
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
        return fitFile(body, header);
    }

    private static byte[] fitFile(ByteArrayOutputStream body, int header) {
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
