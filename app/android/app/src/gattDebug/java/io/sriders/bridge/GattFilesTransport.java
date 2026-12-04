package io.sriders.bridge;

import static io.sriders.bridge.GattSession.Operation;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Native S510 file-service transport. IDs and encrypted-bond requirement follow src/link/filesvc.rs.
 * Bluetooth operations are serialized according to https://developer.android.com/reference/android/bluetooth/BluetoothGatt.
 * Invoke connect, pair and transport operations on a worker; close also cancels a call already waiting.
 */
@SuppressLint("MissingPermission") // Runtime checks and SecurityException handling cover permission changes during a call.
public final class GattFilesTransport implements FilesTransport, AutoCloseable {
    public static final UUID SERVICE_UUID = UUID.fromString("aa3c0001-98d8-4772-99ed-dfb117c6746f");
    public static final UUID CONTROL_UUID = UUID.fromString("aa3c0002-98d8-4772-99ed-dfb117c6746f");
    public static final UUID DATA_UUID = UUID.fromString("aa3c0003-98d8-4772-99ed-dfb117c6746f");
    public static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int TARGET_MTU = FilesProtocol.MAX_DATA_FRAME + 3;
    private static final long BOND_TIMEOUT_MS = 60_000;
    private static final long BOND_START_MS = 5000;
    private static final long BOND_POLL_MS = 150;
    private static final long CONNECT_TIMEOUT_MS = 15_000;
    private static final long DISCOVERY_TIMEOUT_MS = 12_000;
    private static final long MTU_TIMEOUT_MS = 4000;
    private static final long SUBSCRIBE_TIMEOUT_MS = 8000;
    private static final long WRITE_TIMEOUT_MS = 5000;

    private final Context context;
    private final Object monitor = new Object();
    private final ReentrantLock operations = new ReentrantLock(true);
    private Connection active;
    private IOException lastFailure = new DisconnectedException("No S510 GATT connection.", -1);

    public GattFilesTransport(Context context) {
        Context app = Objects.requireNonNull(context, "context").getApplicationContext();
        this.context = app == null ? context : app;
    }

    /** The platform disconnected the current GATT or a caller closed it. */
    public static final class DisconnectedException extends IOException {
        private static final long serialVersionUID = 1L;
        public final int gattStatus;

        DisconnectedException(String message, int gattStatus) {
            super(message);
            this.gattStatus = gattStatus;
        }
    }

    /** Waits until Android confirms the bond with the selected device. */
    public void pair(BluetoothDevice device) throws IOException {
        Objects.requireNonNull(device, "device");
        lockOperations();
        try {
            Connection connection = replace(device);
            try {
                ensureBond(connection);
            } catch (SecurityException exception) {
                throw permissionError(exception);
            } finally {
                retire(connection, new DisconnectedException("Pairing finished without an open GATT connection.", -1));
            }
        } finally {
            operations.unlock();
        }
    }

    /** Opens a fresh LE GATT and waits until an encrypted peer subscription is ready for file commands. */
    public void connect(BluetoothDevice device) throws IOException {
        connect(device, true);
    }

    /** Opens the selected S510 only when Android already holds its bond. */
    public void connectBonded(BluetoothDevice device) throws IOException {
        connect(device, false);
    }

    private void connect(BluetoothDevice device, boolean allowPairing) throws IOException {
        Objects.requireNonNull(device, "device");
        lockOperations();
        Connection connection = null;
        try {
            connection = replace(device);
            if (allowPairing) {
                ensureBond(connection);
            } else {
                requireBonded(device);
            }
            try {
                open(connection, true);
            } catch (MtuTimeout timeout) {
                connection = reopenWithoutMtu(connection, timeout);
                open(connection, false);
            }
        } catch (SecurityException exception) {
            IOException error = permissionError(exception);
            retire(connection, error);
            throw error;
        } catch (IOException exception) {
            retire(connection, exception);
            throw exception;
        } finally {
            operations.unlock();
        }
    }

    /** The ATT MTU Android confirmed on the current session, or the default before confirmation. */
    public int negotiatedMtu() {
        synchronized (monitor) {
            return active == null ? GattSession.DEFAULT_MTU : active.state.mtu();
        }
    }

    /** Maximum byte length of a Control write or a Data notification on this S510 connection. */
    public int frameLimit() {
        synchronized (monitor) {
            return active == null ? FilesProtocol.DEFAULT_CONTROL_BYTES : active.state.frameLimit();
        }
    }

    public boolean isReady() {
        synchronized (monitor) {
            return active != null && active.state.ready();
        }
    }

    /** Exercises the platform disconnect callback without retiring the current test session locally. */
    void disconnectForSmoke() throws IOException {
        if (!GattSmoke.isEmulator()) {
            throw new IOException("The test disconnect requires an Android emulator.");
        }
        synchronized (monitor) {
            readyConnection().gatt.disconnect();
        }
    }

    @Override public List<byte[]> writeControl(byte[] command) throws IOException {
        Objects.requireNonNull(command, "command");
        lockOperations();
        Connection connection = null;
        try {
            synchronized (monitor) {
                connection = readyConnection();
                requireBonded(connection.device);
                int limit = connection.state.frameLimit();
                if (command.length < 1 || command.length > limit) {
                    throw new IllegalArgumentException("Control write must contain 1 to " + limit + " bytes.");
                }
                connection.state.begin(Operation.WRITE);
                submitControl(connection, command.clone());
            }
            checkStatus(awaitResult(connection, WRITE_TIMEOUT_MS, "Control write response"), "Control write");
            synchronized (monitor) {
                requireActive(connection);
                return connection.state.drain();
            }
        } catch (SecurityException exception) {
            IOException error = permissionError(exception);
            retire(connection, error);
            throw error;
        } catch (IOException exception) {
            // A failed or timed-out write cannot leave an ambiguous ATT request on a reusable link.
            retire(connection, exception);
            throw exception;
        } finally {
            operations.unlock();
        }
    }

    @Override public List<byte[]> poll() throws IOException {
        lockOperations();
        Connection connection = null;
        try {
            synchronized (monitor) {
                connection = readyConnection();
                requireBonded(connection.device);
                return connection.state.drain();
            }
        } catch (SecurityException exception) {
            IOException error = permissionError(exception);
            retire(connection, error);
            throw error;
        } catch (IOException exception) {
            retire(connection, exception);
            throw exception;
        } finally {
            operations.unlock();
        }
    }

    /** Closes the current generation. A later connect can reuse the transport. */
    @Override public void close() {
        Connection previous;
        synchronized (monitor) {
            previous = active;
            deactivate(previous, new DisconnectedException("S510 GATT connection closed.", -1));
        }
        release(previous);
    }

    private Connection replace(BluetoothDevice device) throws IOException {
        requirePermission();
        Connection next = new Connection(device);
        Connection previous;
        synchronized (monitor) {
            previous = active;
            deactivate(previous, new DisconnectedException("S510 GATT connection replaced.", -1));
            active = next;
        }
        release(previous);
        return next;
    }

    private Connection reopenWithoutMtu(Connection previous, IOException cause) throws IOException {
        Connection next = new Connection(previous.device);
        synchronized (monitor) {
            requireActive(previous);
            deactivate(previous, cause);
            active = next;
        }
        release(previous);
        return next;
    }

    private void ensureBond(Connection connection) throws IOException {
        long deadline = deadline(BOND_TIMEOUT_MS);
        long startDeadline = deadline(BOND_START_MS);
        boolean bonding;
        synchronized (monitor) {
            requireActive(connection);
            int state = connection.device.getBondState();
            if (state == BluetoothDevice.BOND_BONDED) {
                return;
            }
            bonding = state == BluetoothDevice.BOND_BONDING;
            if (!bonding && !connection.device.createBond()
                    && connection.device.getBondState() == BluetoothDevice.BOND_NONE) {
                throw new IOException("S510 pairing could not start. Open the bike computer's pairing screen and retry.");
            }
            while (true) {
                requireActive(connection);
                state = connection.device.getBondState();
                if (state == BluetoothDevice.BOND_BONDED) {
                    return;
                }
                if (state == BluetoothDevice.BOND_BONDING) {
                    bonding = true;
                } else if (bonding || remaining(startDeadline) <= 0) {
                    throw new IOException("Android did not complete pairing with the selected S510.");
                }
                long remaining = remaining(deadline);
                if (remaining <= 0) {
                    throw new SocketTimeoutException("Timed out waiting for Android to finish pairing with the S510.");
                }
                waitForSignal(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(BOND_POLL_MS)));
            }
        }
    }

    private void open(Connection connection, boolean requestMtu) throws IOException {
        synchronized (monitor) {
            requireActive(connection);
            requireBonded(connection.device);
            connection.thread = new HandlerThread("sriders-s510-gatt");
            connection.thread.start();
            connection.state.begin(Operation.CONNECT);
            connection.gatt = connection.device.connectGatt(context, false, new Callback(connection), BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK, new Handler(connection.thread.getLooper()));
            if (connection.gatt == null) {
                throw new IOException("Android could not start the S510 GATT connection.");
            }
        }
        checkStatus(awaitResult(connection, CONNECT_TIMEOUT_MS, "connection"), "connection");
        synchronized (monitor) {
            requireActive(connection);
            connection.state.begin(Operation.DISCOVER);
            if (!connection.gatt.discoverServices()) {
                throw new IOException("Android could not start S510 GATT service discovery.");
            }
        }
        checkStatus(awaitResult(connection, DISCOVERY_TIMEOUT_MS, "service discovery"), "service discovery");
        discoverCharacteristics(connection);
        if (requestMtu) {
            negotiateMtu(connection);
        }
        synchronized (monitor) {
            requireActive(connection);
            requireBonded(connection.device);
            if (!connection.gatt.setCharacteristicNotification(connection.data, true)) {
                throw new IOException("Android could not enable S510 Data notifications locally.");
            }
            connection.state.begin(Operation.SUBSCRIBE);
            submitSubscription(connection);
        }
        checkStatus(awaitResult(connection, SUBSCRIBE_TIMEOUT_MS, "Data CCCD write response"), "Data CCCD write");
        synchronized (monitor) {
            requireActive(connection);
            requireBonded(connection.device);
            connection.state.activate();
        }
    }

    private void discoverCharacteristics(Connection connection) throws IOException {
        synchronized (monitor) {
            requireActive(connection);
            BluetoothGattService service = connection.gatt.getService(SERVICE_UUID);
            if (service == null) {
                throw new IOException("The selected device does not offer the S510 file service.");
            }
            connection.control = service.getCharacteristic(CONTROL_UUID);
            connection.data = service.getCharacteristic(DATA_UUID);
            if (connection.control == null || (connection.control.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                throw new IOException("S510 Control does not support writes with response.");
            }
            if (connection.data == null || (connection.data.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
                throw new IOException("S510 Data does not support notifications.");
            }
            connection.cccd = connection.data.getDescriptor(CCCD_UUID);
            if (connection.cccd == null) {
                throw new IOException("S510 Data is missing its client configuration descriptor.");
            }
        }
    }

    private void negotiateMtu(Connection connection) throws IOException {
        synchronized (monitor) {
            requireActive(connection);
            if (connection.state.mtu() > GattSession.DEFAULT_MTU) {
                // Android can already have reported a negotiated MTU on this connection.
                return;
            }
            connection.state.begin(Operation.MTU);
            if (!connection.gatt.requestMtu(TARGET_MTU)) {
                // No request is outstanding. The default 23-byte MTU remains usable.
                connection.state.acknowledge(Operation.MTU, -1);
            }
        }
        try {
            awaitResult(connection, MTU_TIMEOUT_MS, "MTU exchange");
        } catch (SocketTimeoutException timeout) {
            // Retire this GATT before falling back so a pending operation cannot race discovery or CCCD.
            throw new MtuTimeout(timeout);
        }
    }

    @SuppressWarnings("deprecation")
    private static void submitSubscription(Connection connection) throws IOException {
        byte[] enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE.clone();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSubmit(connection.gatt.writeDescriptor(connection.cccd, enable), "Data CCCD write");
        } else if (!connection.cccd.setValue(enable) || !connection.gatt.writeDescriptor(connection.cccd)) {
            throw new IOException("Android rejected the S510 Data CCCD write.");
        }
    }

    @SuppressWarnings("deprecation")
    private static void submitControl(Connection connection, byte[] command) throws IOException {
        int type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSubmit(connection.gatt.writeCharacteristic(connection.control, command, type), "Control write");
        } else {
            connection.control.setWriteType(type);
            if (!connection.control.setValue(command) || !connection.gatt.writeCharacteristic(connection.control)) {
                throw new IOException("Android rejected the S510 Control write.");
            }
        }
    }

    private void requireBonded(BluetoothDevice device) throws IOException {
        requirePermission();
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
            throw new IOException("Android has no bond with the selected S510.");
        }
    }

    private void requirePermission() throws IOException {
        checkInterrupted();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            throw permissionError(null);
        }
    }

    private Connection readyConnection() throws IOException {
        if (active == null) {
            throw lastFailure;
        }
        if (!active.state.ready()) {
            throw new IOException("S510 GATT is waiting for its Data subscription.");
        }
        return active;
    }

    private void requireActive(Connection connection) throws IOException {
        checkInterrupted();
        if (active != connection) {
            IOException error = connection.state.failure();
            throw error == null ? lastFailure : error;
        }
    }

    private int awaitResult(Connection connection, long timeoutMs, String operation) throws IOException {
        long deadline = deadline(timeoutMs);
        synchronized (monitor) {
            while (true) {
                requireActive(connection);
                if (connection.state.hasResult()) {
                    return connection.state.takeResult();
                }
                long remaining = remaining(deadline);
                if (remaining <= 0) {
                    throw new SocketTimeoutException("Timed out waiting for S510 " + operation + ".");
                }
                waitForSignal(remaining);
            }
        }
    }

    private void retire(Connection connection, IOException cause) {
        synchronized (monitor) {
            if (connection == null || active != connection) {
                return;
            }
            deactivate(connection, cause);
        }
        release(connection);
    }

    private void deactivate(Connection connection, IOException cause) {
        if (connection != null) {
            connection.state.fail(cause);
        }
        active = null;
        lastFailure = cause;
        monitor.notifyAll();
    }

    private static void release(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            if (connection.gatt != null) {
                try {
                    connection.gatt.disconnect();
                } finally {
                    connection.gatt.close();
                }
            }
        } catch (SecurityException ignored) {
            // Android can revoke Bluetooth permission before disposal. The local generation is already invalid.
        } finally {
            if (connection.thread != null) {
                connection.thread.quitSafely();
            }
        }
    }

    private void lockOperations() throws InterruptedIOException {
        try {
            operations.lockInterruptibly();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw interrupted();
        }
    }

    private void waitForSignal(long nanos) throws InterruptedIOException {
        try {
            TimeUnit.NANOSECONDS.timedWait(monitor, nanos);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    private static InterruptedIOException interrupted() {
        return new InterruptedIOException("S510 GATT operation interrupted.");
    }

    private static long deadline(long milliseconds) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
    }

    private static long remaining(long deadline) {
        return deadline - System.nanoTime();
    }

    private static IOException permissionError(SecurityException exception) {
        return new IOException("Bluetooth connection permission is required for the selected S510.", exception);
    }

    private static void checkSubmit(int status, String operation) throws IOException {
        if (status == BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION) {
            throw permissionError(null);
        }
        if (status == BluetoothStatusCodes.ERROR_DEVICE_NOT_BONDED) {
            throw new IOException("Android has no bond with the selected S510.");
        }
        if (status != BluetoothStatusCodes.SUCCESS) {
            throw new IOException("Android rejected S510 " + operation + " with status " + status + ".");
        }
    }

    private static void checkStatus(int status, String operation) throws IOException {
        if (status == BluetoothGatt.GATT_CONNECTION_TIMEOUT) {
            throw new DisconnectedException("The S510 GATT link timed out during " + operation + ".", status);
        }
        if (status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION || status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION) {
            throw new IOException("S510 requires encrypted access through Android's Bluetooth bond.");
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            throw new IOException("S510 " + operation + " failed with GATT status " + status + ".");
        }
    }

    private static final class Connection {
        final BluetoothDevice device;
        final GattSession state = new GattSession();
        HandlerThread thread;
        BluetoothGatt gatt;
        BluetoothGattCharacteristic control;
        BluetoothGattCharacteristic data;
        BluetoothGattDescriptor cccd;

        Connection(BluetoothDevice device) {
            this.device = device;
        }
    }

    private static final class MtuTimeout extends IOException {
        private static final long serialVersionUID = 1L;

        MtuTimeout(SocketTimeoutException timeout) {
            super(timeout.getMessage(), timeout);
        }
    }

    private final class Callback extends BluetoothGattCallback {
        private final Connection connection;

        Callback(Connection connection) {
            this.connection = connection;
        }

        private boolean current(BluetoothGatt gatt) {
            return active == connection && connection.gatt == gatt;
        }

        private void acknowledge(Operation operation, int status) {
            if (connection.state.acknowledge(operation, status)) {
                monitor.notifyAll();
            }
        }

        @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            synchronized (monitor) {
                if (!current(gatt)) {
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    acknowledge(Operation.CONNECT, status);
                    return;
                }
                if (newState != BluetoothProfile.STATE_DISCONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    return;
                }
            }
            retire(connection, new DisconnectedException("S510 GATT disconnected with status " + status + ".", status));
        }

        @Override public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            synchronized (monitor) {
                if (current(gatt)) {
                    acknowledge(Operation.DISCOVER, status);
                }
            }
        }

        @Override public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            synchronized (monitor) {
                if (current(gatt)) {
                    connection.state.confirmMtu(mtu, status);
                    acknowledge(Operation.MTU, status);
                }
            }
        }

        @Override public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            synchronized (monitor) {
                if (current(gatt) && descriptor == connection.cccd) {
                    acknowledge(Operation.SUBSCRIBE, status);
                }
            }
        }

        @Override public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            synchronized (monitor) {
                if (current(gatt) && characteristic == connection.control) {
                    acknowledge(Operation.WRITE, status);
                }
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            receive(gatt, characteristic, value);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            receive(gatt, characteristic, characteristic.getValue());
        }

        private void receive(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            synchronized (monitor) {
                if (!current(gatt) || characteristic != connection.data) {
                    return;
                }
                try {
                    connection.state.append(value);
                    return;
                } catch (IOException exception) {
                    deactivate(connection, exception);
                }
            }
            release(connection);
        }

        @Override public void onServiceChanged(BluetoothGatt gatt) {
            synchronized (monitor) {
                if (!current(gatt)) {
                    return;
                }
            }
            retire(connection, new IOException("The S510 GATT service changed. Reconnect before retrying."));
        }
    }
}
