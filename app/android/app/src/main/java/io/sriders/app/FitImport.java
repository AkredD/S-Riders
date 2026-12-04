package io.sriders.app;

import static io.sriders.app.FileImport.malformed;
import static io.sriders.app.LocalLibrary.Format;
import static io.sriders.app.LocalLibrary.ImportError;
import static io.sriders.app.LocalLibrary.ImportException;
import static io.sriders.app.LocalLibrary.Kind;
import static io.sriders.app.LocalLibrary.WorkoutStepType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Garmin FIT file framing and CRC from https://developer.garmin.com/fit/protocol/.
 * Field IDs, types, scaling and the date-time floor follow the Garmin FIT SDK profile at
 * https://github.com/garmin/fit-python-sdk/blob/main/garmin_fit_sdk/profile.py.
 * Compressed timestamps use the accumulation in the FIT C SDK example-sdk/fit_convert.c.
 */
final class FitImport {
    private static final long GARMIN_EPOCH_MS = 631065600000L;
    private static final long FIT_ABSOLUTE_TIME_MIN = 0x10000000L;
    private static final double SEMICIRCLE_DEGREES = 180.0 / 2147483648.0;
    private static final int MAX_ALTITUDE_RAW = 65534;
    private static final int[] CRC = new int[256];
    private static final int FILE_ID = 0;
    private static final int SESSION = 18;
    private static final int LAP = 19;
    private static final int RECORD = 20;
    private static final int EVENT = 21;
    private static final int WORKOUT = 26;
    private static final int WORKOUT_STEP = 27;
    private static final int COURSE = 31;
    private static final int ACTIVITY = 34;
    private static final int TIMESTAMP = 253;
    private static final int ENUM = 0;
    private static final int UINT8 = 2;
    private static final int UINT16 = 4;
    private static final int SINT32 = 5;
    private static final int UINT32 = 6;
    private static final int STRING = 7;

    static {
        for (int i = 0; i < CRC.length; i++) {
            int value = i;
            for (int bit = 0; bit < 8; bit++) {
                value = (value >>> 1) ^ ((value & 1) != 0 ? 0xA001 : 0);
            }
            CRC[i] = value;
        }
    }

    private final byte[] bytes;
    private final int end;
    private final Definition[] definitions = new Definition[16];
    private final FileImport.Track track;
    private final boolean rideMap;
    private final WorkoutProfile.Builder profile;
    private final Totals sessions = new Totals();
    private final Totals laps = new Totals();
    private final FileImport.Parsed workout = new FileImport.Parsed(Kind.WORKOUT, Format.FIT);
    private final long[] workoutPrefixMillis = new long[500];
    private int position;
    private Kind kind;
    private String courseTitle = "";
    private String workoutTitle = "";
    private boolean courseMessage;
    private boolean activityMessage;
    private int records;
    private int workoutSteps;
    private long workoutMillis;
    private boolean workoutTimeKnown = true;
    private long workoutExpectedSteps = -1;
    private long lastTimestamp = -1;
    private long recordStart = -1;
    private long fileCreated = -1;
    private long sessionStart = -1;
    private long maxDistance = -1;
    private long activityTimer = -1;
    private long lastPositionTime = -1;

    private FitImport(byte[] bytes, int start, int end, boolean rideMap, WorkoutProfile.Builder profile) {
        this.bytes = bytes;
        this.position = start;
        this.end = end;
        this.rideMap = rideMap;
        this.profile = profile;
        track = new FileImport.Track(rideMap ? 32768 : LocalLibrary.MAX_PREVIEW_POINTS);
    }

    static FileImport.Parsed parse(Path path, long size) throws IOException {
        return parse(path, size, false, null);
    }

    static FileImport.Parsed parse(Path path, long size, WorkoutProfile.Builder profile) throws IOException {
        return parse(path, size, false, profile);
    }

    static FileImport.Parsed parseRideMap(Path path, long size) throws IOException {
        return parse(path, size, true, null);
    }

    private static FileImport.Parsed parse(Path path, long size, boolean rideMap,
            WorkoutProfile.Builder profile) throws IOException {
        LocalLibrary.checkInterrupted();
        if (size < 14 || size > LocalLibrary.MAX_FILE_BYTES) {
            throw malformed("The FIT file size is invalid.");
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length != size || bytes.length < 14 || bytes[8] != '.' || bytes[9] != 'F'
                || bytes[10] != 'I' || bytes[11] != 'T') {
            throw malformed("The FIT file header is invalid.");
        }
        int headerSize = unsigned(bytes[0]);
        if ((headerSize != 12 && headerSize < 14) || headerSize > bytes.length - 2
                || number(bytes, 4, 4, false) != bytes.length - headerSize - 2L) {
            throw malformed("The FIT file length does not match its header.");
        }
        if (headerSize >= 14) {
            // FIT header CRC is optional. Its reserved slot follows the header payload.
            long headerCrc = number(bytes, headerSize - 2, 2, false);
            if (headerCrc != 0 && crc(bytes, headerSize - 2) != headerCrc) {
                throw malformed("The FIT header checksum does not match.");
            }
        }
        int end = bytes.length - 2;
        if (crc(bytes, end) != number(bytes, end, 2, false)) {
            throw malformed("The FIT file checksum does not match.");
        }
        return new FitImport(bytes, headerSize, end, rideMap, profile).decode();
    }

    private FileImport.Parsed decode() throws IOException {
        int messages = 0;
        while (position < end) {
            if ((messages++ & 4095) == 0) {
                LocalLibrary.checkInterrupted();
            }
            int header = next();
            if ((header & 0x80) != 0) {
                data((header >>> 5) & 3, header & 31);
            } else if ((header & 0x40) != 0) {
                definition(header & 15, (header & 0x20) != 0);
            } else {
                data(header & 15, -1);
            }
        }
        if (kind == null) {
            throw malformed("The FIT file has no file type.");
        }
        FileImport.Parsed parsed = new FileImport.Parsed(kind, Format.FIT);
        switch (kind) {
            case RIDE:
                if (records == 0 && !activityMessage && sessions.count == 0) {
                    throw malformed("The FIT Activity has no activity data.");
                }
                parsed.setTrack(track);
                long start = sessionStart >= 0 ? sessionStart : recordStart >= 0 ? recordStart : fileCreated;
                parsed.activityAtMillis = start >= 0 ? GARMIN_EPOCH_MS + start * 1000 : -1;
                setTotals(parsed, sessions, activityTimer);
                break;
            case ROUTE:
                if (!courseMessage && records == 0) {
                    throw malformed("The FIT Course has no course data.");
                }
                parsed.title = courseTitle;
                parsed.setTrack(track);
                setTotals(parsed, laps, -1);
                break;
            case WORKOUT:
                if (workoutSteps == 0 || (workoutExpectedSteps >= 0 && workoutExpectedSteps != workoutSteps)) {
                    throw malformed("The FIT Workout does not have a complete set of steps.");
                }
                workout.title = workoutTitle;
                if (workoutTimeKnown) {
                    workout.durationSeconds = Math.round(workoutMillis / 1000.0);
                }
                return workout;
        }
        return parsed;
    }

    private void definition(int local, boolean developer) throws ImportException {
        require(5);
        position++; // reserved
        int architecture = next();
        if (architecture != 0 && architecture != 1) {
            throw malformed("The FIT message byte order is invalid.");
        }
        boolean big = architecture == 1;
        int global = (int) number(bytes, position, 2, big);
        position += 2;
        int fields = next();
        require(fields * 3);
        Definition definition = new Definition(global, big);
        int size = 0;
        for (int i = 0; i < fields; i++) {
            int id = next();
            int width = next();
            int type = next() & 31;
            definition.fields[id] = new Field(size, width, type);
            size += width;
        }
        if (developer) {
            int count = next();
            require(count * 3);
            for (int i = 0; i < count; i++) {
                position++;
                size += next();
                position++;
            }
        }
        definition.size = size;
        definitions[local] = definition;
    }

    private void data(int local, int timeOffset) throws ImportException {
        Definition definition = definitions[local];
        if (definition == null) {
            throw malformed("A FIT message has no definition.");
        }
        require(definition.size);
        long timestamp = uint32(definition, TIMESTAMP);
        if (timeOffset >= 0) {
            if (lastTimestamp >= 0) {
                timestamp = (lastTimestamp + ((timeOffset - (lastTimestamp & 31)) & 31)) & 0xFFFFFFFFL;
            } else {
                timestamp = -1;
            }
        }
        if (timestamp >= 0) {
            lastTimestamp = timestamp;
        }
        switch (definition.global) {
            case FILE_ID:
                readFileId(definition);
                break;
            case SESSION:
                sessions.add(uint32(definition, 9), uint32(definition, 8), uint32(definition, 7),
                        uint16(definition, 22), uint16(definition, 23));
                long start = absoluteTime(uint32(definition, 2));
                if (start >= 0 && (sessionStart < 0 || start < sessionStart)) {
                    sessionStart = start;
                }
                break;
            case LAP:
                laps.add(uint32(definition, 9), uint32(definition, 8), uint32(definition, 7),
                        uint16(definition, 21), uint16(definition, 22));
                break;
            case RECORD:
                readRecord(definition, timestamp);
                break;
            case EVENT:
                // FIT timer start, stop, stop_all, stop_disable and stop_disable_all.
                if (rideMap && enumValue(definition, 0) == 0) {
                    long type = enumValue(definition, 1);
                    if (type == 0 || type == 1 || type == 4 || type == 8 || type == 9) track.split();
                }
                break;
            case COURSE:
                courseMessage = true;
                if (courseTitle.isEmpty()) {
                    courseTitle = string(definition, 5);
                }
                break;
            case WORKOUT:
                if (workoutTitle.isEmpty()) {
                    workoutTitle = string(definition, 8);
                }
                workoutExpectedSteps = uint16(definition, 6);
                break;
            case WORKOUT_STEP:
                readWorkoutStep(definition);
                break;
            case ACTIVITY:
                activityMessage = true;
                activityTimer = uint32(definition, 0);
                break;
            default:
                break;
        }
        position += definition.size;
    }

    private void readFileId(Definition definition) throws ImportException {
        long type = enumValue(definition, 0);
        if (type < 0) {
            throw malformed("The FIT file identifier has no file type.");
        }
        Kind declared;
        if (type == 4) {
            declared = Kind.RIDE;
        } else if (type == 5) {
            declared = Kind.WORKOUT;
        } else if (type == 6) {
            declared = Kind.ROUTE;
        } else {
            throw new ImportException(ImportError.UNSUPPORTED_FORMAT, "This FIT file type is unsupported.");
        }
        if (kind != null && kind != declared) {
            throw malformed("The FIT file declares multiple file types.");
        }
        kind = declared;
        if (fileCreated < 0) {
            fileCreated = absoluteTime(uint32(definition, 4));
        }
    }

    private void readRecord(Definition definition, long timestamp) {
        records++;
        if (recordStart < 0) {
            recordStart = absoluteTime(timestamp);
        }
        maxDistance = Math.max(maxDistance, uint32(definition, 5));
        double latitude = coordinate(definition, 0);
        double longitude = coordinate(definition, 1);
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude) || Math.abs(latitude) > 90) {
            track.split();
            return;
        }
        long raw = uint32(definition, 78);
        if (raw < 0 || raw > MAX_ALTITUDE_RAW) {
            raw = uint16(definition, 2);
        }
        double altitude = raw >= 0 && raw <= MAX_ALTITUDE_RAW ? raw / 5.0 - 500 : Double.NaN;
        if (rideMap && lastPositionTime >= 0 && timestamp >= 0
                && (timestamp < lastPositionTime || timestamp - lastPositionTime >= 20)) {
            track.split();
        }
        lastPositionTime = timestamp;
        track.add(latitude, longitude, altitude);
    }

    private void readWorkoutStep(Definition definition) {
        int index = workoutSteps++;
        long lengthType = enumValue(definition, 1);
        long durationValue = uint32(definition, 2);
        long targetType = enumValue(definition, 3);
        long seconds = -1;
        int repeats = 0;
        WorkoutStepType type = workoutIntensity(enumValue(definition, 7));
        if (index < workoutPrefixMillis.length) {
            workoutPrefixMillis[index] = workoutMillis;
        }
        if ((lengthType == 0 || lengthType == 28) && durationValue >= 0) {
            seconds = Math.round(durationValue / 1000.0);
            addWorkoutTime(durationValue, 1);
        } else if (lengthType == 6) {
            type = WorkoutStepType.REPEAT;
            long count = uint32(definition, 4);
            if (count > 0 && count <= Integer.MAX_VALUE) {
                repeats = (int) count;
            }
            if (repeats > 0 && durationValue >= 0 && durationValue < index && index < workoutPrefixMillis.length) {
                addWorkoutTime(workoutMillis - workoutPrefixMillis[(int) durationValue], repeats - 1);
            } else {
                workoutTimeKnown = false;
            }
        } else {
            workoutTimeKnown = false;
            if (lengthType == 5 && type == WorkoutStepType.OTHER) {
                type = WorkoutStepType.OPEN;
            }
        }
        double low = Double.NaN;
        double high = Double.NaN;
        boolean percent = false;
        if ((profile != null || index < LocalLibrary.MAX_WORKOUT_PREVIEW) && type != WorkoutStepType.REPEAT
                && (targetType == 4 || (targetType >= 7 && targetType <= 10) || targetType == 245)) {
            long rawLow = uint32(definition, 5);
            long rawHigh = uint32(definition, 6);
            if (rawLow < 0 && rawHigh > 0) {
                rawLow = rawHigh;
            } else if (rawHigh < 0 && rawLow > 0) {
                rawHigh = rawLow;
            }
            if (rawLow >= 0 && rawHigh >= 0 && (rawLow > 0 || rawHigh > 0)) {
                if (targetType == 245 && rawLow >= 100000 && rawHigh >= 100000) {
                    low = rawLow - 100000;
                    high = rawHigh - 100000;
                    percent = true;
                } else if (targetType != 245 && rawLow <= 1000 && rawHigh <= 1000) {
                    low = rawLow;
                    high = rawHigh;
                    percent = true;
                } else if (targetType != 245 && rawLow > 1000 && rawHigh > 1000) {
                    low = rawLow - 1000;
                    high = rawHigh - 1000;
                }
            }
        }
        workout.addWorkoutStep(type, seconds, low, high, percent, repeats);
        if (profile != null) {
            profile.beginFitStep();
            if (lengthType == 6) profile.repeatFit(durationValue, repeats);
            else profile.add(seconds, low, high, percent, false);
        }
    }

    private void addWorkoutTime(long milliseconds, int repeats) {
        if (workoutTimeKnown) {
            try {
                workoutMillis = Math.addExact(workoutMillis, Math.multiplyExact(milliseconds, (long) repeats));
            } catch (ArithmeticException exception) {
                workoutTimeKnown = false;
            }
        }
    }

    private static WorkoutStepType workoutIntensity(long intensity) {
        if (intensity == 0 || intensity == 5) {
            return WorkoutStepType.ACTIVE;
        }
        if (intensity == 1 || intensity == 4) {
            return WorkoutStepType.RECOVERY;
        }
        if (intensity == 2) {
            return WorkoutStepType.WARMUP;
        }
        if (intensity == 3) {
            return WorkoutStepType.COOLDOWN;
        }
        return WorkoutStepType.OTHER;
    }

    private void setTotals(FileImport.Parsed parsed, Totals totals, long preferredTimer) {
        if (totals.complete(totals.distanceCount)) {
            parsed.distanceMeters = totals.distance / 100.0;
        } else if (maxDistance >= 0) {
            parsed.distanceMeters = maxDistance / 100.0;
        }
        if (totals.complete(totals.ascentCount)) {
            parsed.ascentMeters = totals.ascent;
        }
        if (totals.complete(totals.descentCount)) {
            parsed.descentMeters = totals.descent;
        }
        if (totals.complete(totals.timerCount)) {
            preferredTimer = totals.timer;
        } else if (preferredTimer < 0 && totals.complete(totals.elapsedCount)) {
            preferredTimer = totals.elapsed;
        }
        if (preferredTimer >= 0) {
            parsed.durationSeconds = Math.round(preferredTimer / 1000.0);
        }
    }

    private int next() throws ImportException {
        require(1);
        return unsigned(bytes[position++]);
    }

    private void require(int width) throws ImportException {
        if (width > end - position) {
            throw malformed("The FIT file has an incomplete message.");
        }
    }

    private long uint16(Definition definition, int id) {
        return numericField(definition, id, UINT16, 2, 0xFFFFL);
    }

    private long uint32(Definition definition, int id) {
        return numericField(definition, id, UINT32, 4, 0xFFFFFFFFL);
    }

    private long enumValue(Definition definition, int id) {
        Field field = definition.fields[id];
        int type = field != null && field.type == UINT8 ? UINT8 : ENUM;
        return numericField(definition, id, type, 1, 0xFFL);
    }

    private double coordinate(Definition definition, int id) {
        long value = numericField(definition, id, SINT32, 4, 0x7FFFFFFFL);
        return value == -1 ? Double.NaN : (int) value * SEMICIRCLE_DEGREES;
    }

    private long numericField(Definition definition, int id, int type, int width, long invalid) {
        Field field = definition.fields[id];
        if (field == null || field.width != width || field.type != type) {
            return -1;
        }
        long value = number(bytes, position + field.offset, width, definition.big);
        return value == invalid ? -1 : value;
    }

    private String string(Definition definition, int id) {
        Field field = definition.fields[id];
        if (field == null || field.type != STRING) {
            return "";
        }
        int start = position + field.offset;
        int length = 0;
        while (length < field.width && bytes[start + length] != 0) {
            length++;
        }
        return FileImport.cleanTitle(new String(bytes, start, length, StandardCharsets.UTF_8));
    }

    private static long absoluteTime(long time) {
        return time >= FIT_ABSOLUTE_TIME_MIN ? time : -1;
    }

    private static long number(byte[] bytes, int offset, int width, boolean big) {
        long value = 0;
        for (int i = 0; i < width; i++) {
            value |= (long) unsigned(bytes[offset + i]) << (8 * (big ? width - 1 - i : i));
        }
        return value;
    }

    private static int unsigned(byte value) {
        return value & 0xFF;
    }

    private static int crc(byte[] bytes, int end) throws IOException {
        int crc = 0;
        for (int i = 0; i < end; i++) {
            if ((i & 65535) == 0) {
                LocalLibrary.checkInterrupted();
            }
            crc = (crc >>> 8) ^ CRC[(crc ^ bytes[i]) & 0xFF];
        }
        return crc;
    }

    private static final class Definition {
        final int global;
        final boolean big;
        final Field[] fields = new Field[256];
        int size;

        Definition(int global, boolean big) {
            this.global = global;
            this.big = big;
        }
    }

    private static final class Field {
        final int offset;
        final int width;
        final int type;

        Field(int offset, int width, int type) {
            this.offset = offset;
            this.width = width;
            this.type = type;
        }
    }

    private static final class Totals {
        int count;
        long distance;
        long timer;
        long elapsed;
        long ascent;
        long descent;
        int distanceCount;
        int timerCount;
        int elapsedCount;
        int ascentCount;
        int descentCount;

        void add(long distance, long timer, long elapsed, long ascent, long descent) {
            count++;
            if (distance >= 0) {
                this.distance += distance;
                distanceCount++;
            }
            if (timer >= 0) {
                this.timer += timer;
                timerCount++;
            }
            if (elapsed >= 0) {
                this.elapsed += elapsed;
                elapsedCount++;
            }
            if (ascent >= 0) {
                this.ascent += ascent;
                ascentCount++;
            }
            if (descent >= 0) {
                this.descent += descent;
                descentCount++;
            }
        }

        boolean complete(int metricCount) {
            return count > 0 && metricCount == count;
        }
    }
}
