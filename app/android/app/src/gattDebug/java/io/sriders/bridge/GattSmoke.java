package io.sriders.bridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static io.sriders.bridge.FilesProtocol.Entry;
import static io.sriders.bridge.FilesProtocol.Folder;

/** Read-only catalogue diagnostics and a deterministic emulator-only GATT check. */
final class GattSmoke {
    static final String TEST_NAME = "S510-Test";
    private static final String FIXTURE = "s510-gatt/course.fit";
    private static final int FIXTURE_SIZE = 7165;
    private static final int CHECKPOINT_BYTES = 4096;
    private static final long PEER_DISCONNECT_SETTLE_MS = 1500;

    private GattSmoke() {}

    static boolean isEmulator() {
        return ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
                && (Build.PRODUCT.startsWith("sdk_") || "sdk".equals(Build.PRODUCT));
    }

    @SuppressLint("MissingPermission") // Runtime CONNECT is checked here and again by the transport.
    static void catalogue(Context context, BluetoothDevice device, Consumer<String> log) throws IOException {
        if (Build.VERSION.SDK_INT >= 31
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Nearby devices permission is required");
        }
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) throw new BondRequiredException();
        try (GattFilesTransport transport = new GattFilesTransport(context)) {
            transport.connectBonded(device);
            logReady(transport, "GATT ready", log);
            FilesClient client = new FilesClient(transport);
            log.accept("LIST_IN(0) activities: " + client.list(Folder.ACTIVITIES).size());
            log.accept("LIST_IN(2) courses: " + client.list(Folder.COURSES).size());
            log.accept("LIST_IN(1) workouts: " + client.list(Folder.WORKOUTS).size());
        }
    }

    static void synthetic(Context context, BluetoothDevice device, Consumer<String> log) throws IOException {
        require(isEmulator(), "The automatic fixture check requires an Android emulator");
        byte[] expected = fixture(context);
        try (GattFilesTransport transport = new GattFilesTransport(context)) {
            transport.connect(device);
            logReady(transport, "GATT ready", log);
            ResumeObserver link = new ResumeObserver(transport);
            FilesClient client = new FilesClient(link);
            try {
                client.list(Folder.COURSES);
                throw new IOException("First LIST_IN(2) did not return BUSY");
            } catch (FilesClient.BusyException busy) {
                log.accept("LIST_IN(2): BUSY received from the GATT responder");
            }
            List<Entry> courses = client.list(Folder.COURSES);
            require(courses.size() == 1 && courses.get(0).sizeBytes == expected.length,
                    "Retry LIST_IN(2) did not return the expected fixture entry");
            log.accept("LIST_IN(2) retry: one " + expected.length + "-byte fixture");

            FilesClient.Download download = client.startRead(courses.get(0));
            require(!client.readNext(download) && download.receivedBytes() == CHECKPOINT_BYTES,
                    "The first READ_IN window did not establish the 4096-byte checkpoint");
            log.accept("READ_IN: confirmed offset " + download.receivedBytes());
            link.cutOnceAt(download.receivedBytes());
            try {
                client.readNext(download);
                throw new IOException("The second READ_IN did not lose its GATT connection");
            } catch (GattFilesTransport.DisconnectedException disconnected) {
                require(!transport.isReady(), "Transport stayed ready after GATT disconnected");
                require(download.receivedBytes() == CHECKPOINT_BYTES, "Link loss changed the confirmed offset");
                log.accept("GATT disconnected before confirming more data at offset " + download.receivedBytes()
                        + " (Android status " + disconnected.gattStatus + ")");
            }

            // Avoid reopening the connection before the test peripheral sees the underlying link close.
            try {
                Thread.sleep(PEER_DISCONNECT_SETTLE_MS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("GATT fixture check interrupted before reconnect");
            }
            transport.connect(device);
            logReady(transport, "GATT ready after reconnect", log);
            link.expectOffset(download.receivedBytes());
            byte[] received = client.read(download);
            require(link.observed && download.receivedBytes() == expected.length,
                    "Reconnected READ_IN did not use the retained offset");
            require(Arrays.equals(expected, received), "The downloaded FIT differs from the bundled fixture");
            log.accept("READ_IN resumed at offset " + CHECKPOINT_BYTES + ": " + received.length
                    + " bytes, SHA-256 " + sha256(received));
        }
    }

    private static void logReady(GattFilesTransport transport, String phase, Consumer<String> log) throws IOException {
        require(transport.isReady(), "GATT discovery and Data subscription did not complete");
        log.accept(phase + ": bonded, services discovered, Data subscribed, ATT MTU " + transport.negotiatedMtu()
                + ", frame limit " + transport.frameLimit());
    }

    private static byte[] fixture(Context context) throws IOException {
        try (InputStream input = context.getAssets().open(FIXTURE)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(FIXTURE_SIZE);
            byte[] buffer = new byte[2048];
            for (int count; (count = input.read(buffer)) != -1; ) {
                require(count <= FIXTURE_SIZE - bytes.size(), "Bundled course fixture is too large");
                bytes.write(buffer, 0, count);
            }
            require(bytes.size() == FIXTURE_SIZE, "Bundled course fixture has the wrong length");
            return bytes.toByteArray();
        }
    }

    private static String sha256(byte[] input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value & 0xFF) >>> 4, 16));
                hex.append(Character.forDigit(value & 0x0F, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void require(boolean valid, String reason) throws IOException {
        if (!valid) throw new IOException(reason);
    }

    static final class BondRequiredException extends IOException {
        private static final long serialVersionUID = 1L;

        BondRequiredException() {
            super("Manual diagnostics require an existing Android bond");
        }
    }

    private static final class ResumeObserver implements FilesTransport {
        private final GattFilesTransport transport;
        private int expectedOffset = -1;
        private int cutOffset = -1;
        private boolean observed;

        ResumeObserver(GattFilesTransport transport) {
            this.transport = transport;
        }

        void expectOffset(int offset) {
            expectedOffset = offset;
        }

        void cutOnceAt(int offset) {
            cutOffset = offset;
        }

        @Override public List<byte[]> writeControl(byte[] command) throws IOException {
            if (command[0] != FilesProtocol.READ_IN) return transport.writeControl(command);
            if (cutOffset >= 0) {
                require(FilesProtocol.unsigned32(command, 3) == cutOffset, "The test cut targeted the wrong offset");
                List<byte[]> result = transport.writeControl(command);
                cutOffset = -1;
                transport.disconnectForSmoke();
                return result;
            }
            if (expectedOffset < 0) return transport.writeControl(command);
            require(FilesProtocol.unsigned32(command, 3) == expectedOffset, "READ_IN did not reuse the confirmed offset");
            List<byte[]> result = transport.writeControl(command);
            observed = true;
            expectedOffset = -1;
            return result;
        }

        @Override public List<byte[]> poll() throws IOException {
            return transport.poll();
        }
    }
}
