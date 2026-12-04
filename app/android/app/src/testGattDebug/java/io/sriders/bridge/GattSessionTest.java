package io.sriders.bridge;

import static io.sriders.bridge.GattSession.Operation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Standalone JDK checks of the state shared by Android callbacks and the transfer worker. */
public final class GattSessionTest {
    private GattSessionTest() {}

    public static void main(String[] args) throws Exception {
        subscriptionGatesControl();
        negotiatedMtuLimitsFrames();
        notificationsStayOrderedAndBounded();
        terminalFailuresClearPendingOperations();
        fuzzNotificationBatches();
        System.out.println("S510 GATT session JVM checks passed");
    }

    private static void subscriptionGatesControl() throws IOException {
        GattSession connection = new GattSession();
        expectIllegalState(() -> connection.begin(Operation.WRITE));
        connection.begin(Operation.CONNECT);
        expectIllegalState(() -> connection.begin(Operation.DISCOVER));
        check(!connection.acknowledge(Operation.SUBSCRIBE, 0), "out-of-order callback ignored");
        check(connection.acknowledge(Operation.CONNECT, 0), "connect callback accepted");
        check(!connection.acknowledge(Operation.CONNECT, 0), "duplicate connect callback ignored");
        check(connection.takeResult() == 0, "connect result preserved");
        expectIllegalState(connection::activate);
        connection.begin(Operation.SUBSCRIBE);
        check(connection.acknowledge(Operation.SUBSCRIBE, 15), "CCCD encryption error received");
        check(connection.takeResult() == 15, "CCCD status preserved");
        expectIllegalState(connection::activate);
        connection.append(new byte[]{1, 2});
        check(connection.drain().isEmpty(), "pre-subscription notifications never reach a command");
        connection.begin(Operation.SUBSCRIBE);
        check(connection.acknowledge(Operation.SUBSCRIBE, 0), "CCCD acknowledged");
        expectIllegalState(connection::activate);
        connection.takeResult();
        connection.activate();
        connection.begin(Operation.WRITE);
        connection.append(new byte[]{(byte) 0x83, 7, 0, 0, 0, 0, 0});
        check(connection.acknowledge(Operation.WRITE, 0) && connection.takeResult() == 0, "write acknowledgement kept separately");
        check(connection.drain().size() == 1, "Data that arrives before the write response is retained");
    }

    private static void negotiatedMtuLimitsFrames() throws IOException {
        GattSession connection = ready();
        check(connection.mtu() == 23 && connection.frameLimit() == 20, "default ATT and payload");
        connection.confirmMtu(247, 257);
        connection.confirmMtu(1, 0);
        connection.confirmMtu(518, 0);
        check(connection.mtu() == 23 && connection.frameLimit() == 20, "failed and invalid MTU callbacks stay at default");
        connection.append(new byte[20]);
        expectIo(() -> connection.append(new byte[21]));
        connection.confirmMtu(185, 0);
        check(connection.mtu() == 185 && connection.frameLimit() == 182, "uses the reported lower MTU");
        connection.confirmMtu(517, 0);
        check(connection.mtu() == 517 && connection.frameLimit() == 244, "caps actual Android 14 MTU at S510 protocol maximum");
        connection.append(new byte[244]);
        expectIo(() -> connection.append(new byte[245]));
        expectIo(() -> connection.append(new byte[1]));
        check(connection.drain().get(1).length == 244, "largest S510 Data payload retained");
    }

    private static void notificationsStayOrderedAndBounded() throws IOException {
        GattSession connection = ready();
        for (int i = 0; i < GattSession.NOTIFICATION_LIMIT; i++) {
            byte[] frame = {(byte) (i >>> 8), (byte) i};
            connection.append(frame);
            frame[0] = 100;
        }
        expectIo(() -> connection.append(new byte[2]));
        int expected = 0;
        List<byte[]> batch;
        while (!(batch = connection.drain()).isEmpty()) {
            check(batch.size() <= 128, "bounded delivery batches");
            for (byte[] frame : batch) {
                check(((frame[0] & 255) << 8 | frame[1] & 255) == expected++, "FIFO and copied callback values");
            }
        }
        check(expected == GattSession.NOTIFICATION_LIMIT, "overflow does not silently drop queued frames");
    }

    private static void terminalFailuresClearPendingOperations() throws IOException {
        GattSession old = ready();
        old.begin(Operation.WRITE);
        old.append(new byte[]{1, 2});
        IOException timeout = new IOException("link dropped");
        old.fail(timeout);
        check(old.failure() == timeout && !old.ready() && old.drain().isEmpty(), "terminal cause retained and queue discarded");
        check(!old.acknowledge(Operation.WRITE, 0) && !old.hasResult(), "late write cannot confirm retired GATT");
        old.confirmMtu(247, 0);
        old.append(new byte[]{3, 4});
        check(old.mtu() == 23 && old.drain().isEmpty(), "retired notifications and MTU are ignored");
        GattSession replacement = ready();
        check(replacement.mtu() == 23 && replacement.failure() == null && replacement.drain().isEmpty(), "fresh connection starts clean");
    }

    private static void fuzzNotificationBatches() throws IOException {
        Random random = new Random(510);
        int accepted = 0;
        int refused = 0;
        for (int seed = 0; seed < 100; seed++) {
            GattSession connection = ready();
            int mtu = 23 + random.nextInt(495);
            connection.confirmMtu(mtu, 0);
            List<byte[]> expected = new ArrayList<>();
            for (int item = 0; item < 20; item++) {
                byte[] frame = new byte[random.nextInt(250)];
                random.nextBytes(frame);
                if (frame.length < 2 || frame.length > Math.min(mtu - 3, 244)) {
                    expectIo(() -> connection.append(frame));
                    refused++;
                } else {
                    expected.add(frame);
                    connection.append(frame);
                    accepted++;
                }
            }
            List<byte[]> received = connection.drain();
            check(received.size() == expected.size(), "fuzz excludes only invalid frames");
            for (int i = 0; i < received.size(); i++) {
                check(java.util.Arrays.equals(received.get(i), expected.get(i)), "fuzz preserves notification order and values");
            }
        }
        check(accepted > 100 && refused > 100, "fuzz exercises valid and invalid frame lengths");
    }

    private static GattSession ready() {
        GattSession connection = new GattSession();
        connection.begin(Operation.SUBSCRIBE);
        connection.acknowledge(Operation.SUBSCRIBE, 0);
        connection.takeResult();
        connection.activate();
        return connection;
    }

    private static void expectIllegalState(Runnable action) {
        try {
            action.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("Expected an invalid GATT state to be refused");
    }

    private static void expectIo(IoAction action) throws IOException {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected an invalid GATT notification to be refused");
    }

    private static void check(boolean passed, String label) {
        if (!passed) {
            throw new AssertionError(label);
        }
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }
}
