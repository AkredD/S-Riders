package io.sriders.app;

import static io.sriders.app.LocalLibrary.Format;
import static io.sriders.app.LocalLibrary.ImportError;
import static io.sriders.app.LocalLibrary.ImportException;
import static io.sriders.app.LocalLibrary.Kind;
import static io.sriders.app.LocalLibrary.Point;
import static io.sriders.app.LocalLibrary.WorkoutStep;
import static io.sriders.app.LocalLibrary.WorkoutStepType;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

/**
 * Local imports. GPX structure and units follow https://www.topografix.com/GPX/1/1/.
 * Workout tags follow https://github.com/h4l/zwift-workout-file-reference. Power point lists follow
 * https://github.com/GoldenCheetah/GoldenCheetah/blob/master/src/FileIO/ErgFile.cpp and app/core/src/import.rs.
 * Android Expat's SAX lexical handler rejects every DTD, including internal entity declarations.
 */
final class FileImport {
    private static final long MAX_GPX_BYTES = 8L * 1024 * 1024;
    private static final long MAX_WORKOUT_BYTES = 1024 * 1024;
    private static final int MAX_WORKOUT_ITEMS = 500;
    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_XML_DEPTH = 48;
    private static final int MAX_TEXT_LINE = 8192;
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final Pattern WORKOUT_COLUMNS = Pattern.compile("[\\s,;]+");

    private FileImport() {}

    static final class Parsed {
        final Kind kind;
        final Format format;
        String title = "";
        double distanceMeters = Double.NaN;
        double ascentMeters = Double.NaN;
        double descentMeters = Double.NaN;
        long durationSeconds = -1;
        long activityAtMillis = -1;
        int pointCount;
        List<Point> points = Collections.emptyList();
        double minLatitude = Double.NaN;
        double maxLatitude = Double.NaN;
        double minLongitude = Double.NaN;
        double maxLongitude = Double.NaN;
        int workoutStepCount;
        final List<WorkoutStep> workoutSteps = new ArrayList<>();
        private final int workoutStepLimit;

        Parsed(Kind kind, Format format) {
            this(kind, format, LocalLibrary.MAX_WORKOUT_PREVIEW);
        }

        private Parsed(Kind kind, Format format, int workoutStepLimit) {
            this.kind = kind;
            this.format = format;
            this.workoutStepLimit = workoutStepLimit;
        }

        void setTrack(Track track) {
            distanceMeters = track.hasDistance ? track.distance : Double.NaN;
            ascentMeters = track.hasAscent ? track.ascent : Double.NaN;
            descentMeters = track.hasAscent ? track.descent : Double.NaN;
            pointCount = track.count;
            points = track.preview();
            if (pointCount > 0) {
                minLatitude = track.minLatitude;
                maxLatitude = track.maxLatitude;
                minLongitude = track.minLongitude;
                maxLongitude = track.maxLongitude;
            }
        }

        void addWorkoutStep(WorkoutStepType type, long seconds, double low, double high, boolean percent, int repeat) {
            workoutStepCount++;
            if (workoutSteps.size() < workoutStepLimit) {
                workoutSteps.add(new WorkoutStep(type, seconds, Math.min(low, high), Math.max(low, high), percent, repeat));
            }
        }
    }

    static Parsed parse(Path path, long size, String name) throws IOException {
        return parse(path, size, name, null);
    }

    static WorkoutProfile workoutProfile(Path path, long size, String name) throws IOException {
        WorkoutProfile.Builder profile = new WorkoutProfile.Builder();
        return parse(path, size, name, profile).kind == Kind.WORKOUT ? profile.build() : WorkoutProfile.EMPTY;
    }

    private static Parsed parse(Path path, long size, String name, WorkoutProfile.Builder profile) throws IOException {
        return parse(path, size, name, profile, LocalLibrary.MAX_WORKOUT_PREVIEW);
    }

    static Parsed workoutForDevice(Path path, long size, String name, int stepLimit) throws IOException {
        return parse(path, size, name, null, stepLimit);
    }

    private static Parsed parse(Path path, long size, String name, WorkoutProfile.Builder profile, int workoutStepLimit)
            throws IOException {
        byte[] prefix = new byte[12];
        int length = 0;
        try (InputStream input = open(path)) {
            while (length < prefix.length) {
                int next = input.read(prefix, length, prefix.length - length);
                if (next < 0) {
                    break;
                }
                length += next;
            }
        }
        if (length == 12 && prefix[8] == '.' && prefix[9] == 'F' && prefix[10] == 'I' && prefix[11] == 'T') {
            return FitImport.parse(path, size, profile);
        }
        String lowerName = name.toLowerCase(Locale.ROOT);
        boolean utf16 = length > 1 && ((prefix[0] == (byte) 0xFE && prefix[1] == (byte) 0xFF)
                || (prefix[0] == (byte) 0xFF && prefix[1] == (byte) 0xFE));
        boolean utf16Xml = length > 1 && ((prefix[0] == 0 && prefix[1] == '<') || (prefix[0] == '<' && prefix[1] == 0));
        Charset charset = utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8;
        int first = utf16Xml ? '<' : firstCharacter(path, charset);
        if (first == '<') {
            return xml(path, size, profile, LocalLibrary.MAX_PREVIEW_POINTS, workoutStepLimit);
        }
        if (first == '[' || first == '#' || first == ';' || lowerName.endsWith(".erg") || lowerName.endsWith(".mrc")) {
            return textWorkout(path, size, charset, lowerName, profile, workoutStepLimit);
        }
        if (lowerName.endsWith(".fit") || lowerName.endsWith(".gpx") || lowerName.endsWith(".zwo")) {
            throw malformed("The file contents do not match its format.");
        }
        throw unsupported();
    }

    private static int firstCharacter(Path path, Charset charset) throws IOException {
        try (BufferedReader input = textReader(path, charset)) {
            int value;
            int scanned = 0;
            do {
                if ((scanned++ & 4095) == 0) {
                    LocalLibrary.checkInterrupted();
                }
                value = input.read();
            } while (value == '\uFEFF' || Character.isWhitespace(value));
            return value;
        }
    }

    private static InputStream open(Path path) throws IOException {
        return new BufferedInputStream(Files.newInputStream(path));
    }

    private static BufferedReader textReader(Path path, Charset charset) throws IOException {
        return new BufferedReader(new InputStreamReader(open(path), charset));
    }

    static Parsed courseGeometry(Path path, long size, int trackLimit) throws IOException {
        return xml(path, size, null, trackLimit, LocalLibrary.MAX_WORKOUT_PREVIEW);
    }

    private static Parsed xml(Path path, long size, WorkoutProfile.Builder profile, int trackLimit, int workoutStepLimit)
            throws IOException {
        XmlImport handler = new XmlImport(size, profile, trackLimit, workoutStepLimit);
        try (InputStream input = open(path)) {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
            reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
            reader.setEntityResolver(handler);
            reader.setContentHandler(handler);
            reader.setErrorHandler(handler);
            reader.parse(new InputSource(input));
            return handler.result();
        } catch (ParserConfigurationException exception) {
            throw new IOException("Could not read XML on this device.", exception);
        } catch (SAXException exception) {
            if (exception.getException() instanceof IOException) {
                throw (IOException) exception.getException();
            }
            throw malformed("The XML file is invalid or contains a document type declaration.");
        }
    }

    private static final class XmlImport extends DefaultHandler2 {
        final long size;
        final WorkoutProfile.Builder profile;
        final String[] path = new String[MAX_XML_DEPTH + 1];
        final Track track;
        final Track route;
        Format format;
        String rootNamespace;
        int depth;
        int captureDepth;
        boolean captureElevation;
        final StringBuilder text = new StringBuilder();
        String metadataName = "";
        String trackName = "";
        String routeName = "";
        Track currentTrack;
        int pointDepth;
        double latitude;
        double longitude;
        double elevation;
        double zwoSeconds;
        boolean unknownWorkoutDuration;
        int steps;
        final Parsed zwo;

        XmlImport(long size, WorkoutProfile.Builder profile, int trackLimit, int workoutStepLimit) {
            this.size = size;
            this.profile = profile;
            zwo = new Parsed(Kind.WORKOUT, Format.ZWO, workoutStepLimit);
            track = new Track(trackLimit);
            route = new Track(trackLimit);
        }

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("XML document type declarations are disallowed");
        }

        @Override public void error(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override public void startElement(String uri, String localName, String qualifiedName, Attributes attributes)
                throws SAXException {
            try {
                LocalLibrary.checkInterrupted();
                if (++depth > MAX_XML_DEPTH) {
                    throw malformed("The XML file has too many nested elements.");
                }
                if (depth == 1) {
                    rootNamespace = uri;
                    if (localName.equals("gpx") && (uri.isEmpty() || uri.equals("http://www.topografix.com/GPX/1/1")
                            || uri.equals("http://www.topografix.com/GPX/1/0"))) {
                        format = Format.GPX;
                        limit(size, MAX_GPX_BYTES, "The GPX file is over 8 MiB.");
                    } else if (localName.equalsIgnoreCase("workout_file")) {
                        format = Format.ZWO;
                        limit(size, MAX_WORKOUT_BYTES, "The workout is over 1 MiB.");
                    } else {
                        throw unsupported();
                    }
                }
                String tag = uri.equals(rootNamespace) ? localName : "";
                path[depth] = tag;
                if (format == Format.GPX) {
                    gpxStart(tag, attributes);
                } else if (depth == 2 && tag.equalsIgnoreCase("name")) {
                    capture(false);
                } else if (depth == 3 && path[2].equalsIgnoreCase("workout") && !tag.isEmpty()) {
                    zwoStep(tag, attributes);
                }
            } catch (IOException exception) {
                throw new SAXException(exception);
            }
        }

        private void gpxStart(String tag, Attributes attributes) throws IOException {
            if (depth == 3 && path[2].equals("trk") && tag.equals("trkseg")) {
                track.split();
            } else if (depth == 2 && tag.equals("rte")) {
                route.split();
            } else if ((depth == 4 && path[2].equals("trk") && path[3].equals("trkseg") && tag.equals("trkpt"))
                    || (depth == 3 && path[2].equals("rte") && tag.equals("rtept"))) {
                currentTrack = depth == 4 ? track : route;
                pointDepth = depth;
                latitude = number(attributes.getValue("lat"), -90, 90, "Invalid GPX latitude.");
                longitude = number(attributes.getValue("lon"), -180, 180, "Invalid GPX longitude.");
                elevation = Double.NaN;
            } else if (pointDepth != 0 && depth == pointDepth + 1 && tag.equals("ele")) {
                capture(true);
            } else if (tag.equals("name") && (depth == 2 || (depth == 3
                    && (path[2].equals("metadata") || path[2].equals("trk") || path[2].equals("rte"))))) {
                capture(false);
            }
        }

        private void zwoStep(String tag, Attributes attrs) throws ImportException {
            double seconds;
            double low = Double.NaN;
            double high = Double.NaN;
            WorkoutStepType type = WorkoutStepType.ACTIVE;
            String step = tag.toLowerCase(Locale.ROOT);
            switch (step) {
                case "warmup": case "cooldown": case "ramp": case "rampup": case "rampdown":
                    low = attr(attrs, "PowerLow", 0, 10);
                    high = attr(attrs, "PowerHigh", 0, 10);
                    if (step.equals("warmup") || step.equals("rampup")) {
                        type = WorkoutStepType.WARMUP;
                    } else if (step.equals("cooldown") || step.equals("rampdown")) {
                        type = WorkoutStepType.COOLDOWN;
                    }
                    seconds = attr(attrs, "Duration", 0.001, 86400);
                    break;
                case "steadystate": case "solidstate":
                    low = high = attr(attrs, "Power", 0, 10);
                    seconds = attr(attrs, "Duration", 0.001, 86400);
                    break;
                case "freeride": case "maxeffort":
                    type = WorkoutStepType.OPEN;
                    seconds = attr(attrs, "Duration", 0.001, 86400);
                    break;
                case "intervalst":
                    double repeat = attribute(attrs, "Repeat") == null ? 1 : attr(attrs, "Repeat", 1, 1000);
                    if (repeat != Math.rint(repeat)) {
                        throw malformed("ZWO Repeat must be a whole number.");
                    }
                    double onPower = attr(attrs, "OnPower", 0, 10) * 100;
                    double offPower = attr(attrs, "OffPower", 0, 10) * 100;
                    double onSeconds = attr(attrs, "OnDuration", 0.001, 86400);
                    double offSeconds = attr(attrs, "OffDuration", 0.001, 86400);
                    zwo.addWorkoutStep(WorkoutStepType.ACTIVE, Math.round(onSeconds), onPower, onPower, true, 0);
                    zwo.addWorkoutStep(WorkoutStepType.RECOVERY, Math.round(offSeconds), offPower, offPower, true, 0);
                    if (repeat > 1) {
                        zwo.addWorkoutStep(WorkoutStepType.REPEAT, -1, Double.NaN, Double.NaN, false, (int) repeat);
                    }
                    if (profile != null) {
                        profile.add(Math.round(onSeconds), onPower, onPower, true, false);
                        profile.add(Math.round(offSeconds), offPower, offPower, true, false);
                        profile.repeatLast(2, (int) repeat);
                    }
                    recordZwoDuration(repeat * (onSeconds + offSeconds));
                    return;
                case "textevent":
                    return;
                default:
                    unknownWorkoutDuration = true;
                    zwo.addWorkoutStep(WorkoutStepType.OTHER, -1, Double.NaN, Double.NaN, false, 0);
                    if (profile != null) profile.unknownDuration();
                    return;
            }
            zwo.addWorkoutStep(type, Math.round(seconds), low * 100, high * 100, true, 0);
            if (profile != null) profile.add(Math.round(seconds), low * 100, high * 100, true, true);
            recordZwoDuration(seconds);
        }

        private void recordZwoDuration(double seconds) throws ImportException {
            if (++steps > MAX_WORKOUT_ITEMS || zwo.workoutStepCount > MAX_WORKOUT_ITEMS) {
                throw malformed("The workout has too many steps.");
            }
            zwoSeconds += seconds;
        }

        private void capture(boolean elevation) {
            captureDepth = depth;
            captureElevation = elevation;
            text.setLength(0);
        }

        @Override public void characters(char[] chars, int start, int count) throws SAXException {
            if (captureDepth == depth && captureDepth != 0) {
                int limit = captureElevation ? 64 : MAX_NAME_LENGTH * 2;
                if (captureElevation && count > limit - text.length()) {
                    throw new SAXException(malformed("Invalid GPX elevation."));
                }
                text.append(chars, start, Math.min(count, limit - text.length()));
            }
        }

        @Override public void endElement(String uri, String localName, String qualifiedName) throws SAXException {
            if (captureDepth == depth) {
                if (captureElevation) {
                    try {
                        elevation = number(text.toString(), -100000, 100000, "Invalid GPX elevation.");
                    } catch (ImportException exception) {
                        throw new SAXException(exception);
                    }
                } else {
                    String name = cleanTitle(text.toString());
                    if ((depth == 2 || path[2].equals("metadata")) && metadataName.isEmpty()) {
                        metadataName = name;
                    } else if (path[2].equals("trk") && trackName.isEmpty()) {
                        trackName = name;
                    } else if (path[2].equals("rte") && routeName.isEmpty()) {
                        routeName = name;
                    }
                }
                captureDepth = 0;
            }
            if (pointDepth == depth && currentTrack != null) {
                currentTrack.add(latitude, longitude, elevation);
                currentTrack = null;
                pointDepth = 0;
            }
            depth--;
        }

        Parsed result() throws ImportException {
            if (format == Format.ZWO) {
                if (steps == 0) {
                    throw malformed("The ZWO file has no supported workout steps.");
                }
                if (zwo.workoutStepCount > MAX_WORKOUT_ITEMS) {
                    throw malformed("The workout has too many steps.");
                }
                zwo.title = metadataName;
                zwo.durationSeconds = unknownWorkoutDuration ? -1 : Math.max(1, Math.round(zwoSeconds));
                return zwo;
            }
            Track selected = route.hasDistance && (!track.hasDistance || route.count > track.count) ? route : track;
            if (!selected.hasDistance) {
                throw malformed("The GPX file has no track or route with two connected points.");
            }
            Parsed result = new Parsed(Kind.ROUTE, Format.GPX);
            result.title = !metadataName.isEmpty() ? metadataName : selected == track ? trackName : routeName;
            result.setTrack(selected);
            return result;
        }
    }

    private static Parsed textWorkout(Path path, long size, Charset charset, String lowerName,
            WorkoutProfile.Builder profile, int workoutStepLimit) throws IOException {
        limit(size, MAX_WORKOUT_BYTES, "The workout is over 1 MiB.");
        String title = "";
        String description = "";
        Format columns = null;
        boolean started = false;
        boolean ended = false;
        double first = -1;
        double last = -1;
        double lastPower = Double.NaN;
        int points = 0;
        Parsed result = null;
        try (BufferedReader input = textReader(path, charset)) {
            String line;
            while ((line = input.readLine()) != null) {
                LocalLibrary.checkInterrupted();
                if (line.length() > MAX_TEXT_LINE) {
                    throw malformed("The workout has a line that is too long.");
                }
                line = line.replace("\uFEFF", "").trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                    continue;
                }
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.equals("[END COURSE DATA]")) {
                    ended = true;
                    break;
                }
                if (upper.equals("[COURSE DATA]") && !started) {
                    started = true;
                    Format format = columns != null ? columns : lowerName.endsWith(".mrc") ? Format.MRC : Format.ERG;
                    result = new Parsed(Kind.WORKOUT, format, workoutStepLimit);
                } else if (started) {
                    String[] parts = WORKOUT_COLUMNS.split(line, 3);
                    if (parts.length != 2 || ++points > MAX_WORKOUT_ITEMS) {
                        throw malformed("The workout has an invalid or excessive point list.");
                    }
                    double minutes = number(parts[0], 0, 1440, "Invalid workout time.");
                    double power = number(parts[1], 0, 100000, "Invalid workout power.");
                    if (minutes < last) {
                        throw malformed("Workout times must be in increasing order.");
                    }
                    if (first < 0) {
                        first = minutes;
                    } else {
                        long seconds = Math.round(minutes * 60) - Math.round(last * 60);
                        if (seconds > 0) {
                            result.addWorkoutStep(WorkoutStepType.ACTIVE, seconds, lastPower, power,
                                    result.format == Format.MRC, 0);
                            if (profile != null) profile.add(seconds, lastPower, power, result.format == Format.MRC, true);
                        }
                    }
                    last = minutes;
                    lastPower = power;
                } else if (upper.startsWith("MINUTES ") || upper.startsWith("MINUTES\t")) {
                    String unit = upper.substring("MINUTES".length()).trim();
                    if (unit.equals("PERCENT") || unit.equals("PERCENTAGE")) {
                        columns = Format.MRC;
                    } else if (unit.equals("WATTS")) {
                        columns = Format.ERG;
                    } else {
                        throw malformed("Use watts or percent for workout power.");
                    }
                } else {
                    int equals = line.indexOf('=');
                    if (equals > 0) {
                        String key = upper.substring(0, equals).trim();
                        if (key.equals("FILE NAME")) {
                            title = line.substring(equals + 1).trim();
                        } else if (key.equals("DESCRIPTION")) {
                            description = line.substring(equals + 1).trim();
                        }
                    }
                }
            }
        }
        if (!started) {
            throw unsupported();
        }
        if (!ended || points < 2 || Math.round(last * 60) <= Math.round(first * 60)) {
            throw malformed("The workout has no complete point list with a positive duration.");
        }
        result.title = title.isEmpty() ? description : title;
        result.durationSeconds = Math.round(last * 60) - Math.round(first * 60);
        return result;
    }

    private static String attribute(Attributes attrs, String name) {
        for (int i = 0; i < attrs.getLength(); i++) {
            if (attrs.getURI(i).isEmpty() && attrs.getLocalName(i).equalsIgnoreCase(name)) {
                return attrs.getValue(i);
            }
        }
        return null;
    }

    private static double attr(Attributes attrs, String key, double min, double max) throws ImportException {
        return number(attribute(attrs, key), min, max, "Invalid ZWO " + key + ".");
    }

    private static double number(String text, double min, double max, String message) throws ImportException {
        if (text == null || text.length() > 64 || !DECIMAL.matcher(text.trim()).matches()) {
            throw malformed(message);
        }
        double number = Double.parseDouble(text.trim());
        if (!Double.isFinite(number) || number < min || number > max) {
            throw malformed(message);
        }
        return number;
    }

    private static void limit(long size, long maximum, String message) throws ImportException {
        if (size > maximum) {
            throw new ImportException(ImportError.TOO_LARGE, message);
        }
    }

    static String cleanTitle(String input) {
        StringBuilder safe = new StringBuilder();
        for (int at = 0; at < input.length() && safe.length() < MAX_NAME_LENGTH; ) {
            int codePoint = input.codePointAt(at);
            at += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint)) {
                safe.append(' ');
            } else if (!Character.isISOControl(codePoint) && Character.getType(codePoint) != Character.FORMAT
                    && Character.getType(codePoint) != Character.SURROGATE) {
                safe.appendCodePoint(codePoint);
            }
        }
        return safe.toString().trim();
    }

    static ImportException malformed(String message) {
        return new ImportException(ImportError.MALFORMED_FILE, message);
    }

    static ImportException unsupported() {
        return new ImportException(ImportError.UNSUPPORTED_FORMAT, "Choose a FIT, GPX, ZWO, ERG or MRC file.");
    }

    /** Full-resolution statistics with bounded, progressively spaced preview points. */
    static final class Track {
        private final List<Sample> samples = new ArrayList<>();
        private final int sampleLimit;
        private int stride = 1;
        private int segment;
        private int previousSegment = -1;
        private double latitude;
        private double longitude;
        private double elevation;
        boolean hasDistance;
        boolean hasAscent;
        double distance;
        double ascent;
        double descent;
        int count;
        double minLatitude = 90;
        double maxLatitude = -90;
        double minLongitude = 180;
        double maxLongitude = -180;

        Track() {
            this(LocalLibrary.MAX_PREVIEW_POINTS);
        }

        Track(int sampleLimit) {
            this.sampleLimit = sampleLimit;
        }

        void split() {
            segment++;
        }

        void add(double lat, double lon, double ele) {
            minLatitude = Math.min(minLatitude, lat);
            maxLatitude = Math.max(maxLatitude, lat);
            minLongitude = Math.min(minLongitude, lon);
            maxLongitude = Math.max(maxLongitude, lon);
            if (previousSegment == segment) {
                distance += distance(latitude, longitude, lat, lon);
                hasDistance = true;
                if (Double.isFinite(elevation) && Double.isFinite(ele)) {
                    ascent += Math.max(0, ele - elevation);
                    descent += Math.max(0, elevation - ele);
                    hasAscent = true;
                }
            }
            if (count % stride == 0 && samples.size() >= sampleLimit) {
                int kept = 0;
                for (int i = 0; i < samples.size(); i += 2) {
                    samples.set(kept++, samples.get(i));
                }
                samples.subList(kept, samples.size()).clear();
                stride *= 2;
            }
            if (count % stride == 0) {
                samples.add(new Sample(lat, lon, ele, segment));
            }
            count++;
            previousSegment = segment;
            latitude = lat;
            longitude = lon;
            elevation = ele;
        }

        List<Point> preview() {
            List<Point> points = new ArrayList<>(samples.size() + 1);
            int lastSegment = -1;
            boolean appendLast = count > 0 && (count - 1) % stride != 0;
            int size = samples.size();
            if (appendLast && size == sampleLimit) {
                size--;
            }
            for (int i = 0; i < size; i++) {
                Sample sample = samples.get(i);
                points.add(new Point(sample.lat, sample.lon, sample.ele, sample.segment != lastSegment));
                lastSegment = sample.segment;
            }
            if (appendLast) {
                points.add(new Point(latitude, longitude, elevation, previousSegment != lastSegment));
            }
            return points;
        }

        static double distance(double lat, double lon, double nextLat, double nextLon) {
            double halfLat = Math.sin(Math.toRadians(nextLat - lat) / 2);
            double halfLon = Math.sin(Math.toRadians(nextLon - lon) / 2);
            double chord = halfLat * halfLat + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(nextLat))
                    * halfLon * halfLon;
            return 6371008.8 * 2 * Math.asin(Math.sqrt(Math.max(0, Math.min(1, chord))));
        }
    }

    private static final class Sample {
        final double lat;
        final double lon;
        final double ele;
        final int segment;

        Sample(double lat, double lon, double ele, int segment) {
            this.lat = lat;
            this.lon = lon;
            this.ele = ele;
            this.segment = segment;
        }
    }
}
