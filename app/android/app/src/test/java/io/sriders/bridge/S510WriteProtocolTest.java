package io.sriders.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Standalone JDK checks for S510 file transfers and catalogue framing. */
public final class S510WriteProtocolTest {
    public static void main(String[] args) throws Exception {
        deletion();
        catalogueHashes();
        readProgress();
        int defaultChunks = sendAtMtu(20);
        int largerChunks = sendAtMtu(244);
        require(defaultChunks > largerChunks && largerChunks == 3, "negotiated frames reduce the number of writes");
        System.out.println("S510 file frame checks passed");
    }

    private static void catalogueHashes() throws IOException {
        byte sequence = 1;
        byte[] course = entry(sequence, "03", 0x4011, 200);
        byte[] workout = entry(sequence, "2026120405", 0x3210, 120);
        byte[] first = digest(sequence, 0, 17);
        byte[] second = digest(sequence, 17, 15);
        byte[] ok = end(sequence, FilesProtocol.Status.OK, 1);
        FilesProtocol.Folder courses = FilesProtocol.Folder.COURSES;
        FilesProtocol.Folder workouts = FilesProtocol.Folder.WORKOUTS;
        byte[] previousAbort = end((byte) 0, FilesProtocol.Status.BUSY, 1);
        List<FilesProtocol.Entry> received = catalogue(courses, List.of(previousAbort, course, first), List.of(second, ok))
                .listWithHashes(courses);
        require(received.size() == 1 && received.get(0).key.equals("03") && received.get(0).check == 0x4011
                        && received.get(0).sizeBytes == 200 && received.get(0).sha256.equals(
                        "e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"),
                "the two MTU-23 chunks bind the exact lowercase SHA-256 to their course row across batches");
        List<byte[]> large = new ArrayList<>();
        for (int i = 0; i < 1400; i++) {
            large.add(entry(sequence, String.format(Locale.ROOT, "202612%02d%02d", i / 100 + 1, i % 100), 0x3210, 120));
            large.add(first);
            large.add(second);
        }
        large.add(end(sequence, FilesProtocol.Status.OK, 1400));
        require(catalogue(workouts, large, List.of()).listWithHashes(workouts).size() == 1400,
                "the frame batch cap includes three frames per workout row");
        List<byte[]> partial = List.of(course, first, second, entry(sequence, "04", 0x4012, 201), first,
                end(sequence, FilesProtocol.Status.BUSY, 1));
        try {
            catalogue(courses, partial, List.of()).listWithHashes(courses);
            throw new AssertionError("BUSY must not expose a partial catalogue");
        } catch (FilesClient.BusyException busy) {
            require(busy.count == 1, "BUSY preserves the number of entirely emitted rows");
        }
        FilesClient legacy = new FilesClient(new FilesTransport() {
            @Override public List<byte[]> writeControl(byte[] command) {
                if (Arrays.equals(command, new byte[]{12, 1, 2})) {
                    return List.of(end((byte) 1, FilesProtocol.Status.BAD_REQUEST, 0));
                }
                require(Arrays.equals(command, new byte[]{4, 2, 2}), "legacy fallback retains the old opcode");
                return List.of(entry((byte) 2, "03", 0x4011, 200), end((byte) 2, FilesProtocol.Status.OK, 1));
            }
            @Override public List<byte[]> poll() { throw new AssertionError("unexpected poll"); }
        });
        try {
            legacy.listWithHashes(courses);
            throw new AssertionError("unsupported hash catalogue was silently accepted");
        } catch (FilesClient.StatusException unavailable) {
            require(unavailable.status == FilesProtocol.Status.BAD_REQUEST, "old firmware rejection is explicit");
        }
        FilesProtocol.Entry legacyCourse = legacy.list(courses).get(0);
        require(legacyCourse.sha256 == null, "ordinary catalogue rows have no digest");
        FilesProtocol.Entry enriched = legacyCourse.withSha256(received.get(0).sha256);
        require(enriched.folder == legacyCourse.folder && enriched.key.equals(legacyCourse.key)
                        && enriched.check == legacyCourse.check && enriched.sizeBytes == legacyCourse.sizeBytes
                        && enriched.sha256.equals(received.get(0).sha256) && legacyCourse.sha256 == null,
                "an exact verified write digest enriches a new copy of the row");
        try {
            legacyCourse.withSha256(received.get(0).sha256.toUpperCase(Locale.ROOT));
            throw new AssertionError("uppercase hash was accepted in a catalogue row");
        } catch (IllegalArgumentException expected) {
            // Entries always expose a canonical lowercase digest.
        }
        try {
            legacy.listWithHashes(FilesProtocol.Folder.ACTIVITIES);
            throw new AssertionError("activity hash catalogue was accepted");
        } catch (IllegalArgumentException expected) {
            // Rejected before I/O.
        }
        for (List<byte[]> bad : List.of(List.of(course, ok), List.of(course, first, ok),
                List.of(course, first, second, end(sequence, FilesProtocol.Status.OK, 0)),
                List.of(first, course, second, ok), List.of(course, second, first, ok),
                List.of(course, first, digest(sequence, 0, 15), ok),
                List.of(course, first, digest(sequence, 17, 16), ok),
                List.of(course, first, digest((byte) 2, 17, 15), ok),
                List.of(course, first, second, course, first, second, ok), List.of(workout, first, second, ok),
                List.of(course, end(sequence, FilesProtocol.Status.BAD_REQUEST, 0)),
                List.of(course, first, end(sequence, FilesProtocol.Status.BAD_REQUEST, 0)),
                List.of(course, first, second, end(sequence, FilesProtocol.Status.BAD_REQUEST, 1)),
                List.of(course, first, second, ok, second))) {
            try {
                catalogue(courses, bad, List.of()).listWithHashes(courses);
                throw new AssertionError("malformed hash catalogue was accepted");
            } catch (FilesProtocol.ProtocolException expected) {
                // Every bad catalogue is rejected before exposing its entries.
            }
        }
    }

    private static FilesClient catalogue(FilesProtocol.Folder folder, List<byte[]> initial, List<byte[]> remaining) {
        return new FilesClient(new FilesTransport() {
            @Override public List<byte[]> writeControl(byte[] command) {
                require(Arrays.equals(command, new byte[]{12, 1, (byte) folder.wireValue}),
                        "the opt-in opcode carries the exact folder and sequence");
                return initial;
            }
            @Override public List<byte[]> poll() {
                require(!remaining.isEmpty(), "unexpected poll");
                return remaining;
            }
        });
    }

    private static byte[] entry(byte sequence, String key, int check, int size) {
        byte[] ascii = key.getBytes(StandardCharsets.US_ASCII);
        byte[] result = new byte[9 + ascii.length];
        result[0] = (byte) 0x84;
        result[1] = sequence;
        result[2] = (byte) ascii.length;
        System.arraycopy(ascii, 0, result, 3, ascii.length);
        int at = 3 + ascii.length;
        result[at] = (byte) check;
        result[at + 1] = (byte) (check >>> 8);
        for (int i = 0; i < 4; i++) result[at + 2 + i] = (byte) (size >>> (i * 8));
        return result;
    }

    private static byte[] digest(byte sequence, int offset, int count) {
        byte[] result = new byte[3 + count];
        result[0] = (byte) 0x86;
        result[1] = sequence;
        result[2] = (byte) offset;
        for (int i = 0; i < count; i++) result[3 + i] = (byte) (224 + offset + i);
        return result;
    }

    private static void readProgress() throws IOException {
        byte[] fit = exampleFit(500);
        FilesClient client = new FilesClient(new FilesTransport() {
            @Override public List<byte[]> writeControl(byte[] command) {
                require(command[0] == 5, "progress uses ordinary READ windows");
                int start = (int) FilesProtocol.unsigned32(command, 3);
                require(start == 0 || start == 300, "the second window starts at the confirmed offset");
                int limit = Math.min(start + 300, fit.length);
                List<byte[]> frames = new ArrayList<>();
                for (int i = start; i < limit; i += 18) {
                    int count = Math.min(18, limit - i);
                    byte[] frame = new byte[count + 2];
                    frame[0] = (byte) 0x82;
                    frame[1] = command[1];
                    System.arraycopy(fit, i, frame, 2, count);
                    frames.add(frame);
                }
                frames.add(end(command[1], FilesProtocol.Status.OK, limit - start));
                return frames;
            }
            @Override public List<byte[]> poll() { throw new AssertionError("unexpected poll"); }
        });
        List<Integer> totals = new ArrayList<>();
        FilesClient.Download download = client.startRead(new FilesProtocol.Entry(
                FilesProtocol.Folder.COURSES, "03", 0x4011, fit.length));
        require(Arrays.equals(client.read(download, totals::add), fit), "the completed read remains byte exact");
        require(Arrays.equals(client.read(download, totals::add), fit) && totals.equals(List.of(300, fit.length)),
                "each completed window advances progress once, including final validated bytes");
    }

    private static void deletion() throws IOException {
        FilesProtocol.Entry course = new FilesProtocol.Entry(FilesProtocol.Folder.COURSES, "03", 0x4011, 200);
        byte[] expected = {9, 1, 2, 2, '0', '3', 0x11, 0x40};
        FilesClient client = new FilesClient(replyToDelete(expected, FilesProtocol.Status.OK));
        client.deleteCourse(course);
        FilesProtocol.Entry workout = new FilesProtocol.Entry(FilesProtocol.Folder.WORKOUTS, "2026120405", 0x3210, 120);
        byte[] expectedWorkout = {9, 1, 1, 10, '2', '0', '2', '6', '1', '2', '0', '4', '0', '5', 0x10, 0x32};
        new FilesClient(replyToDelete(expectedWorkout, FilesProtocol.Status.OK)).deleteFile(workout);
        try {
            new FilesClient(replyToDelete(expected, FilesProtocol.Status.BUSY)).deleteCourse(course);
            throw new AssertionError("BUSY must not authorize deletion");
        } catch (FilesClient.BusyException expectedBusy) {
            require(expectedBusy.count == 0, "BUSY did not delete a file");
        }
        try {
            client.deleteFile(new FilesProtocol.Entry(FilesProtocol.Folder.ACTIVITIES, "251212122436", 0, 200));
            throw new AssertionError("Activity deletion was accepted");
        } catch (IllegalArgumentException expectedRejection) {
            // Rejected before the fake transport sees a command.
        }
    }

    private static FilesTransport replyToDelete(byte[] expected, FilesProtocol.Status status) {
        return new FilesTransport() {
            @Override public List<byte[]> writeControl(byte[] command) {
                require(Arrays.equals(expected, command), "DELETE encodes the exact folder, slot and check");
                return List.of(end(command[1], status, status == FilesProtocol.Status.OK ? 1 : 0));
            }

            @Override public List<byte[]> poll() {
                throw new AssertionError("unexpected poll");
            }
        };
    }

    private static int sendAtMtu(int limit) throws IOException {
        byte[] fit = exampleFit(500);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        int[] chunks = {0};
        FilesTransport transport = new FilesTransport() {
            @Override public int controlFrameLimit() {
                return limit;
            }

            @Override public List<byte[]> writeControl(byte[] command) {
                require(command.length <= limit, "a command exceeded the negotiated frame");
                byte sequence = command[1];
                return switch (command[0]) {
                    case 6 -> List.of(end(sequence, FilesProtocol.Status.OK, 0));
                    case 7 -> {
                        require(FilesProtocol.unsigned32(command, 2) == received.size(), "write offset is contiguous");
                        received.write(command, 6, command.length - 6);
                        chunks[0]++;
                        yield List.of();
                    }
                    case 8 -> List.of(end(sequence, FilesProtocol.Status.OK, received.size()));
                    case 4 -> {
                        int check = FilesProtocol.nameCheck("COURSE.fit", fit.length);
                        byte[] entry = {(byte) 0x84, sequence, 2, '0', '0', (byte) check,
                                (byte) (check >>> 8), (byte) fit.length, (byte) (fit.length >>> 8), 0, 0};
                        yield List.of(entry, end(sequence, FilesProtocol.Status.OK, 1));
                    }
                    case 5 -> {
                        byte[] bytes = received.toByteArray();
                        java.util.ArrayList<byte[]> result = new java.util.ArrayList<>();
                        for (int start = 0; start < bytes.length; start += 18) {
                            int count = Math.min(18, bytes.length - start);
                            byte[] frame = new byte[count + 2];
                            frame[0] = (byte) 0x82;
                            frame[1] = sequence;
                            System.arraycopy(bytes, start, frame, 2, count);
                            result.add(frame);
                        }
                        result.add(end(sequence, FilesProtocol.Status.OK, bytes.length));
                        yield result;
                    }
                    default -> throw new AssertionError("unexpected command " + command[0]);
                };
            }

            @Override public List<byte[]> poll() {
                throw new AssertionError("unexpected poll");
            }
        };
        java.util.ArrayList<Integer> progress = new java.util.ArrayList<>();
        new FilesClient(transport).writeCourse("COURSE", fit, offset -> {
            require(offset == received.size(), "reported progress follows successful Control writes");
            progress.add(offset);
        });
        require(progress.size() == chunks[0] + 1 && progress.get(0) == 0
                        && progress.get(progress.size() - 1) == fit.length,
                "write progress covers the initial and final bytes");
        require(Arrays.equals(fit, received.toByteArray()), "verified FIT write stays byte-exact");
        return chunks[0];
    }

    private static byte[] exampleFit(int payload) {
        byte[] result = new byte[12 + payload + 2];
        result[0] = 12;
        result[4] = (byte) payload;
        result[5] = (byte) (payload >>> 8);
        result[8] = '.';
        result[9] = 'F';
        result[10] = 'I';
        result[11] = 'T';
        int crc = 0;
        for (int i = 0; i < result.length - 2; i++) {
            crc ^= Byte.toUnsignedInt(result[i]);
            for (int bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) == 1 ? 0xA001 : 0);
        }
        result[result.length - 2] = (byte) crc;
        result[result.length - 1] = (byte) (crc >>> 8);
        return result;
    }

    private static byte[] end(byte sequence, FilesProtocol.Status status, int count) {
        return new byte[]{(byte) 0x83, sequence, (byte) status.ordinal(), (byte) count,
                (byte) (count >>> 8), 0, 0};
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
