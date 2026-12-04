package io.sriders.bridge;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Callback and queue state for one connection. The transport serializes access on its monitor. */
final class GattSession {
    enum Operation { CONNECT, DISCOVER, MTU, SUBSCRIBE, WRITE }

    static final int DEFAULT_MTU = 23;
    static final int MAX_ATT_MTU = 517;
    static final int NOTIFICATION_LIMIT = 1024;
    private static final int BATCH_LIMIT = 128;
    private static final int ATT_OVERHEAD = 3;

    private final ArrayDeque<byte[]> notifications = new ArrayDeque<>();
    private Operation awaiting;
    private Integer result;
    private boolean subscribed;
    private boolean ready;
    private int mtu = DEFAULT_MTU;
    private IOException failure;

    void begin(Operation operation) {
        if (failure != null || awaiting != null || (operation == Operation.WRITE && !ready)) {
            throw new IllegalStateException("Invalid S510 GATT operation state.");
        }
        awaiting = operation;
    }

    boolean awaiting(Operation operation) {
        return failure == null && awaiting == operation && result == null;
    }

    boolean acknowledge(Operation operation, int status) {
        if (!awaiting(operation)) {
            return false;
        }
        result = status;
        if (operation == Operation.SUBSCRIBE && status == 0) {
            subscribed = true;
        }
        return true;
    }

    boolean hasResult() {
        return result != null;
    }

    int takeResult() {
        int status = result;
        result = null;
        awaiting = null;
        return status;
    }

    void confirmMtu(int value, int status) {
        if (failure == null && status == 0 && value >= DEFAULT_MTU && value <= MAX_ATT_MTU) {
            mtu = value;
        }
    }

    int mtu() {
        return mtu;
    }

    int frameLimit() {
        return Math.min(mtu - ATT_OVERHEAD, FilesProtocol.MAX_DATA_FRAME);
    }

    void activate() {
        if (failure != null || !subscribed || awaiting != null) {
            throw new IllegalStateException("S510 Data subscription has not completed.");
        }
        ready = true;
    }

    boolean ready() {
        return ready;
    }

    void append(byte[] value) throws IOException {
        if (!ready) {
            return;
        }
        if (value == null || value.length < 2 || value.length > frameLimit()) {
            throw new FilesProtocol.ProtocolException("S510 sent a Data notification outside the negotiated frame limit.");
        }
        if (notifications.size() >= NOTIFICATION_LIMIT) {
            throw new IOException("S510 Data notification queue overflowed. Reconnect before retrying.");
        }
        notifications.addLast(value.clone());
    }

    List<byte[]> drain() {
        if (notifications.isEmpty()) {
            return Collections.emptyList();
        }
        int count = Math.min(BATCH_LIMIT, notifications.size());
        List<byte[]> batch = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            batch.add(notifications.removeFirst());
        }
        return Collections.unmodifiableList(batch);
    }

    void fail(IOException exception) {
        failure = exception;
        ready = false;
        subscribed = false;
        awaiting = null;
        result = null;
        notifications.clear();
    }

    IOException failure() {
        return failure;
    }
}
