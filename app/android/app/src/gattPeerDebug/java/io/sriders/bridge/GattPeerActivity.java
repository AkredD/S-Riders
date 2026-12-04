package io.sriders.bridge;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.UUID;

/** A synthetic Files peripheral for a second emulator, independent of the client and HTTP model. */
@SuppressLint("MissingPermission")
public final class GattPeerActivity extends Activity {
    private static final String TAG = "SRidersGattPeer";
    private static final String NAME = "S510-Test";
    private static final UUID SERVICE = UUID.fromString("aa3c0001-98d8-4772-99ed-dfb117c6746f");
    private static final UUID CONTROL = UUID.fromString("aa3c0002-98d8-4772-99ed-dfb117c6746f");
    private static final UUID DATA = UUID.fromString("aa3c0003-98d8-4772-99ed-dfb117c6746f");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int WINDOW_BYTES = 4096;
    private static final int NOTIFICATION_SPACING_MS = 25;
    private static final int ATT_DEFAULT_MTU = 23;
    private static final int COURSES = 2;
    private static final int OK = 0;
    private static final int BUSY = 2;
    private static final int BAD_REQUEST = 3;

    private final Object lock = new Object();
    private final Handler notificationHandler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<byte[]> notifications = new ArrayDeque<>();
    private BluetoothAdapter adapter;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattCharacteristic data;
    private BluetoothDevice central;
    private TextView statusView;
    private String previousName;
    private byte[] course;
    private byte[] key;
    private int mtu = ATT_DEFAULT_MTU;
    private boolean subscribed;
    private boolean sending;
    private boolean busyReturned;
    private boolean cutMade;
    private int connectionGeneration;

    private final AdvertiseCallback advertising = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            report("READY " + NAME);
        }

        @Override public void onStartFailure(int errorCode) {
            report("FAIL advertising " + errorCode);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        statusView = new TextView(this);
        statusView.setPadding(24, 110, 24, 24);
        statusView.setTextSize(20);
        setContentView(statusView);
        try {
            if (!("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
                    || !(Build.PRODUCT.startsWith("sdk_") || "sdk".equals(Build.PRODUCT))) {
                throw new IOException("The synthetic peripheral requires an Android emulator");
            }
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) throw new IOException("Bluetooth is disabled");
            previousName = adapter.getName();
            if (!adapter.setName(NAME)) throw new IOException("Cannot set the synthetic peer name");
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) throw new IOException("BLE advertising is unavailable");
            course = fixture();
            int check = FilesProtocol.nameCheck("PlanTrip.fit", course.length);
            key = new byte[] {2, '0', '1', (byte) check, (byte) (check >>> 8)};
            server = manager.openGattServer(this, callbacks);
            if (server == null) throw new IOException("Cannot open a GATT server");

            BluetoothGattService service = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic control = new BluetoothGattCharacteristic(CONTROL,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED);
            data = new BluetoothGattCharacteristic(DATA, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0);
            data.addDescriptor(new BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED | BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED));
            service.addCharacteristic(control);
            service.addCharacteristic(data);
            if (!server.addService(service)) throw new IOException("Cannot register the Files service");
        } catch (IOException | SecurityException error) {
            report("FAIL " + error.getMessage());
        }
    }

    private final BluetoothGattServerCallback callbacks = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            if (status != BluetoothGatt.GATT_SUCCESS || !SERVICE.equals(service.getUuid())) {
                report("FAIL service " + status);
                return;
            }
            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .build();
            AdvertiseData announcement = new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SERVICE)).build();
            AdvertiseData response = new AdvertiseData.Builder().setIncludeDeviceName(true).build();
            advertiser.startAdvertising(settings, announcement, response, advertising);
        }

        @Override public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            synchronized (lock) {
                if (server == null) return;
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (central != null && !central.equals(device)) {
                        server.cancelConnection(device);
                        return;
                    }
                    central = device;
                    connectionGeneration++;
                    mtu = ATT_DEFAULT_MTU;
                    report("CONNECTED");
                } else if (device.equals(central) && newState == BluetoothProfile.STATE_DISCONNECTED) {
                    subscribed = false;
                    notifications.clear();
                    sending = false;
                    central = null;
                    report("DISCONNECTED");
                }
            }
        }

        @Override public void onMtuChanged(BluetoothDevice device, int value) {
            synchronized (lock) {
                if (device.equals(central)) {
                    mtu = Math.max(ATT_DEFAULT_MTU, value);
                    report("MTU " + mtu);
                }
            }
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattDescriptor descriptor, boolean preparedWrite, boolean responseNeeded,
                int offset, byte[] value) {
            synchronized (lock) {
                if (server == null) return;
                boolean valid = device.equals(central) && !preparedWrite && offset == 0
                    && CCCD.equals(descriptor.getUuid())
                    && Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                if (responseNeeded) {
                    server.sendResponse(device, requestId, valid ? BluetoothGatt.GATT_SUCCESS
                        : BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null);
                }
                if (valid) {
                    subscribed = true;
                    report("CCCD enabled on encrypted link");
                }
            }
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattCharacteristic characteristic, boolean preparedWrite, boolean responseNeeded,
                int offset, byte[] value) {
            synchronized (lock) {
                if (server == null) return;
                boolean valid = device.equals(central) && !preparedWrite && offset == 0
                    && CONTROL.equals(characteristic.getUuid()) && subscribed && value.length >= 2;
                if (responseNeeded) {
                    server.sendResponse(device, requestId, valid ? BluetoothGatt.GATT_SUCCESS
                        : BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null);
                }
                if (valid) control(value);
            }
        }

        @Override public void onNotificationSent(BluetoothDevice device, int status) {
            synchronized (lock) {
                if (!device.equals(central)) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    sending = false;
                    report("FAIL notification " + status);
                    return;
                }
                int generation = connectionGeneration;
                notificationHandler.postDelayed(() -> {
                    synchronized (lock) {
                        if (generation == connectionGeneration && device.equals(central)) {
                            sending = false;
                            drain();
                        }
                    }
                }, NOTIFICATION_SPACING_MS);
            }
        }
    };

    private void control(byte[] command) {
        int opcode = command[0] & 0xff;
        byte sequence = command[1];
        if (opcode == FilesProtocol.LIST_IN && command.length == 3 && command[2] == COURSES) {
            if (!busyReturned) {
                busyReturned = true;
                notifications.add(end(sequence, BUSY, 0));
                report("LIST Courses returned BUSY");
            } else {
                notifications.add(ByteBuffer.allocate(2 + key.length + 4).order(ByteOrder.LITTLE_ENDIAN)
                    .put((byte) FilesProtocol.ENTRY_IN).put(sequence).put(key)
                    .putInt(course.length).array());
                notifications.add(end(sequence, OK, 1));
            }
        } else if (opcode == FilesProtocol.READ_IN && command.length == 7 + key.length && command[2] == COURSES
                && Arrays.equals(key, Arrays.copyOfRange(command, 7, command.length))) {
            long offset = FilesProtocol.unsigned32(command, 3);
            if (offset > course.length) {
                notifications.add(end(sequence, BAD_REQUEST, 0));
            } else if (offset == WINDOW_BYTES && !cutMade) {
                cutMade = true;
                report("DROP before Data at " + offset);
            } else {
                read(sequence, (int) offset);
            }
        } else {
            notifications.add(end(sequence, BAD_REQUEST, 0));
        }
        drain();
    }

    private void read(byte sequence, int offset) {
        int length = Math.min(WINDOW_BYTES, course.length - offset);
        int payload = Math.min(FilesProtocol.MAX_DATA_FRAME, mtu - 3) - 2;
        int maxChunkFrame = length == 0 ? 0 : Math.min(payload, length) + 2;
        report("READ offset " + offset + ", window " + length + ", max CHUNK frame " + maxChunkFrame);
        for (int cursor = offset; cursor < offset + length;) {
            int count = Math.min(payload, offset + length - cursor);
            byte[] frame = new byte[count + 2];
            frame[0] = (byte) FilesProtocol.CHUNK;
            frame[1] = sequence;
            System.arraycopy(course, cursor, frame, 2, count);
            notifications.add(frame);
            cursor += count;
        }
        notifications.add(end(sequence, OK, length));
    }

    private static byte[] end(byte sequence, int status, int count) {
        return ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .put((byte) FilesProtocol.END).put(sequence).put((byte) status).putInt(count).array();
    }

    @SuppressWarnings("deprecation")
    private void drain() {
        if (sending || !subscribed || central == null || notifications.isEmpty()) return;
        byte[] value = notifications.removeFirst();
        sending = true;
        boolean accepted;
        if (Build.VERSION.SDK_INT >= 33) {
            accepted = server.notifyCharacteristicChanged(central, data, false, value) == BluetoothStatusCodes.SUCCESS;
        } else {
            data.setValue(value);
            accepted = server.notifyCharacteristicChanged(central, data, false);
        }
        if (!accepted) {
            sending = false;
            notifications.clear();
            report("FAIL notification was rejected");
        }
    }

    private byte[] fixture() throws IOException {
        try (InputStream input = getAssets().open("s510-gatt/course.fit");
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (count > 7165 - output.size()) throw new IOException("Fixture is too large");
                output.write(buffer, 0, count);
            }
            if (output.size() != 7165) throw new IOException("Fixture is incomplete");
            return output.toByteArray();
        }
    }

    private void report(String text) {
        Log.i(TAG, text);
        runOnUiThread(() -> statusView.append(text + "\n"));
    }

    @Override protected void onDestroy() {
        synchronized (lock) {
            notificationHandler.removeCallbacksAndMessages(null);
            central = null;
            if (advertiser != null) advertiser.stopAdvertising(advertising);
            if (server != null) {
                server.close();
                server = null;
            }
            if (adapter != null && previousName != null && !NAME.equals(previousName)
                    && (Build.VERSION.SDK_INT < 31 || checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED)
                    && NAME.equals(adapter.getName())) {
                adapter.setName(previousName);
            }
        }
        super.onDestroy();
    }
}
