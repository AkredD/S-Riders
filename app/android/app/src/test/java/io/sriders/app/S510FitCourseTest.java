package io.sriders.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Standalone JDK check of the course encoder and its relationship to the phone's FIT importer. */
public final class S510FitCourseTest {
    public static void main(String[] args) throws Exception {
        Path gpx = Files.createTempFile("s510-course-", ".gpx");
        Path fit = Files.createTempFile("s510-course-", ".fit");
        try {
            longCourse(gpx, fit);
            separateTracks(gpx);
        } finally {
            Files.deleteIfExists(fit);
            Files.deleteIfExists(gpx);
        }
        System.out.println("S510 course conversion checks passed");
    }

    private static void longCourse(Path gpx, Path fit) throws IOException {
        StringBuilder xml = new StringBuilder("<gpx><trk><trkseg>");
        for (int i = 0; i < 5000; i++) {
            xml.append("<trkpt lat='39.5' lon='").append(-0.4 + i * 0.00005)
                    .append("'><ele>").append(i / 10).append("</ele></trkpt>");
        }
        xml.append("</trkseg></trk></gpx>");
        Files.write(gpx, xml.toString().getBytes(StandardCharsets.UTF_8));
        byte[] encoded = S510FitCourse.encode(gpx, Files.size(gpx), "Camí de la platja");
        Files.write(fit, encoded);
        FileImport.Parsed decoded = FitImport.parse(fit, encoded.length);
        require(decoded.kind == LocalLibrary.Kind.ROUTE, "reopened as a FIT Course");
        require(decoded.pointCount > LocalLibrary.MAX_PREVIEW_POINTS
                && decoded.pointCount <= S510FitCourse.MAX_POINTS, "preserved detail beyond the gallery preview");
        require(Math.abs(decoded.points.get(0).longitude - -0.4) < 0.00001
                && Math.abs(decoded.points.get(decoded.points.size() - 1).longitude - -0.15005) < 0.00001,
                "preserved both endpoints");
        require("Cami de la platja".equals(decoded.title), "preserved a readable title");
    }

    private static void separateTracks(Path gpx) throws IOException {
        Files.write(gpx, """
                <gpx><trk>
                <trkseg><trkpt lat='39' lon='-0.4'/><trkpt lat='39.001' lon='-0.4'/></trkseg>
                <trkseg><trkpt lat='39.1' lon='-0.4'/><trkpt lat='39.101' lon='-0.4'/></trkseg>
                </trk></gpx>
                """.getBytes(StandardCharsets.UTF_8));
        try {
            S510FitCourse.encode(gpx, Files.size(gpx), "Separate");
            throw new AssertionError("A gap between separate tracks was converted into a course");
        } catch (IOException expected) {
            require(expected.getMessage().contains("separate tracks"), "reported the actual course gap");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
