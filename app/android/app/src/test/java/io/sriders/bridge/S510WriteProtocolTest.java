package io.sriders.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Standalone JDK checks for negotiated write chunks and guarded planned-file deletion. */
public final class S510WriteProtocolTest {
    public static void main(String[] args) throws Exception {
        deletion();
        int defaultChunks = sendAtMtu(20);
        int largerChunks = sendAtMtu(244);
        require(defaultChunks > largerChunks && largerChunks == 3, "negotiated frames reduce the number of writes");
        System.out.println("S510 write frame checks passed");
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
        new FilesClient(transport).writeCourse("COURSE", fit);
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
