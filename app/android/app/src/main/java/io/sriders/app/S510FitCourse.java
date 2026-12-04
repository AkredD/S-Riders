package io.sriders.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.List;

import io.sriders.app.LocalLibrary.Point;

/** FIT Course equivalent of the route writer in app/core/src/route.rs. */
final class S510FitCourse {
    static final int MAX_POINTS = 4096;
    private static final long BASE_TIME = 1_100_000_000;
    private static final int HEADER_SIZE = 14;
    private static final int MAX_FIT_STRING = 20;
    private static final int ENUM = 0;
    private static final int U16 = 0x84;
    private static final int S32 = 0x85;
    private static final int U32 = 0x86;
    private static final int STRING = 7;

    private S510FitCourse() {}

    static byte[] encode(Path source, long size, String title) throws IOException {
        FileImport.Parsed route = FileImport.courseGeometry(source, size, MAX_POINTS);
        List<Point> points = route.points;
        if (route.format != LocalLibrary.Format.GPX || points.size() < 2) {
            throw new IOException("The GPX needs at least two connected route points.");
        }
        double[] distances = distances(points);
        double metres = distances[distances.length - 1];
        long seconds = secondsAt(metres);
        if (metres <= 1 || seconds > 0xFFFFFFFEL / 1000) {
            throw new IOException("The GPX route length is outside the S510 course limits.");
        }
        int stop = (int) (BASE_TIME + seconds);

        ByteBuffer data = ByteBuffer.allocate(240 + points.size() * 19).order(ByteOrder.LITTLE_ENDIAN);
        define(data, 0, 0, 0, 1, ENUM, 1, 2, U16, 2, 2, U16, 4, 4, U32);
        data.put((byte) 0).put((byte) 6).putShort((short) 255).putShort((short) 0).putInt((int) BASE_TIME);

        define(data, 1, 31, 4, 1, ENUM, 5, MAX_FIT_STRING + 1, STRING);
        data.put((byte) 1).put((byte) 2).put(courseTitle(title));

        define(data, 2, 19, 253, 4, U32, 2, 4, U32, 3, 4, S32, 4, 4, S32, 5, 4, S32, 6, 4, S32,
                7, 4, U32, 8, 4, U32, 9, 4, U32);
        data.put((byte) 2).putInt(stop).putInt((int) BASE_TIME);
        position(data, points.get(0));
        position(data, points.get(points.size() - 1));
        int durationMillis = (int) (seconds * 1000);
        data.putInt(durationMillis).putInt(durationMillis).putInt((int) Math.round(metres * 100));

        define(data, 3, 21, 253, 4, U32, 0, 1, ENUM, 1, 1, ENUM);
        data.put((byte) 3).putInt((int) BASE_TIME).put((byte) 0).put((byte) 0);

        define(data, 4, 20, 253, 4, U32, 0, 4, S32, 1, 4, S32, 2, 2, U16, 5, 4, U32);
        for (int i = 0; i < points.size(); i++) {
            LocalLibrary.checkInterrupted();
            Point point = points.get(i);
            data.put((byte) 4).putInt((int) (BASE_TIME + secondsAt(distances[i])));
            position(data, point);
            long altitude = Math.round((point.elevationMeters + 500) * 5);
            int encodedAltitude = Double.isFinite(point.elevationMeters) && altitude >= 0 && altitude < 0xFFFF
                    ? (int) altitude : 0xFFFF;
            data.putShort((short) encodedAltitude).putInt((int) Math.round(distances[i] * 100));
        }
        data.put((byte) 3).putInt(stop).put((byte) 0).put((byte) 9);

        return wrap(data);
    }

    static byte[] wrap(ByteBuffer data) {
        ByteBuffer fit = ByteBuffer.allocate(HEADER_SIZE + data.position() + 2).order(ByteOrder.LITTLE_ENDIAN);
        fit.put((byte) HEADER_SIZE).put((byte) 0x20).putShort((short) 0x085C).putInt(data.position());
        fit.put((byte) '.').put((byte) 'F').put((byte) 'I').put((byte) 'T');
        fit.putShort((short) crc(fit.array(), fit.position()));
        data.flip();
        fit.put(data);
        fit.putShort((short) crc(fit.array(), fit.position()));
        return fit.array();
    }

    private static double[] distances(List<Point> points) throws IOException {
        double[] distances = new double[points.size()];
        for (int i = 1; i < points.size(); i++) {
            Point previous = points.get(i - 1);
            Point next = points.get(i);
            double step = FileImport.Track.distance(previous.latitude, previous.longitude, next.latitude, next.longitude);
            if (next.segmentStart && step > 1000) {
                throw new IOException("The GPX has separate tracks. Split it before sending it to the S510.");
            }
            distances[i] = distances[i - 1] + step;
        }
        return distances;
    }

    static String asciiName(String input) {
        return Normalizer.normalize(input, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "")
                .replaceAll("[^A-Za-z0-9 _-]+", " ").replaceAll(" +", " ").trim();
    }

    private static byte[] courseTitle(String title) {
        String cleaned = asciiName(title);
        if (cleaned.isEmpty()) cleaned = "Route";
        byte[] source = cleaned.getBytes(StandardCharsets.US_ASCII);
        byte[] field = new byte[MAX_FIT_STRING + 1];
        System.arraycopy(source, 0, field, 0, Math.min(source.length, MAX_FIT_STRING));
        return field;
    }

    private static long secondsAt(double metres) {
        return Math.round(metres * 18 / 100);
    }

    private static void position(ByteBuffer data, Point point) {
        data.putInt(semicircles(point.latitude)).putInt(semicircles(point.longitude));
    }

    private static int semicircles(double degrees) {
        return (int) Math.min(Math.round(degrees * (1L << 31) / 180), Integer.MAX_VALUE - 1L);
    }

    static void define(ByteBuffer data, int local, int global, int... fields) {
        data.put((byte) (0x40 | local)).putShort((short) 0).putShort((short) global).put((byte) (fields.length / 3));
        for (int field : fields) data.put((byte) field);
    }

    private static int crc(byte[] bytes, int size) {
        int value = 0;
        for (int i = 0; i < size; i++) {
            value ^= Byte.toUnsignedInt(bytes[i]);
            for (int bit = 0; bit < 8; bit++) {
                value = (value >>> 1) ^ ((value & 1) == 0 ? 0 : 0xA001);
            }
        }
        return value;
    }
}
