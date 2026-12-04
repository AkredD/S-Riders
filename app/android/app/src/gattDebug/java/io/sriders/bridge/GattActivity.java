package io.sriders.bridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.sriders.app.R;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** Foreground discovery and read-only GATT diagnostics for a selected Rider S510. */
public final class GattActivity extends Activity {
    private static final String LOG_TAG = "SRidersGatt";
    private static final String AUTORUN_EXTRA = "io.sriders.gatt.AUTORUN";
    private static final String RUN_ID_EXTRA = "io.sriders.gatt.RUN_ID";
    private static final int REQUEST_BLUETOOTH = 804;
    private static final long SCAN_MILLIS = 15000;
    private static final int MAX_CANDIDATES = 24;
    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9_-]{1,48}");
    private static final Pattern BLUETOOTH_ADDRESS = Pattern.compile("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}");
    private static final int NAVY = 0xff151e27;
    private static final int PANEL = 0xff212d37;
    private static final int RULE = 0xff455864;
    private static final int INK = 0xffedf1f4;
    private static final int MUTED = 0xffbac6ce;
    private static final int BLUE = 0xffa4cee9;
    private static final int RED = 0xffffb29f;

    private Run run;
    private Runnable render;
    private Button start;
    private TextView status;
    private TextView terminal;
    private LinearLayout choices;
    private List<Candidate> renderedChoices = new ArrayList<>();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        run = (Run) getLastNonConfigurationInstance();
        boolean fresh = run == null;
        if (fresh) {
            Intent intent = getIntent();
            String requestedId = intent.getStringExtra(RUN_ID_EXTRA);
            String id = requestedId != null && SAFE_RUN_ID.matcher(requestedId).matches() ? requestedId : "manual";
            run = new Run(getApplicationContext(), id);
        }
        buildScreen();
        render = this::renderState;
        run.listener = render;
        renderState();
        if (fresh && state == null && getIntent().getBooleanExtra(AUTORUN_EXTRA, false)) begin(true);
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return run;
    }

    @Override protected void onStop() {
        if (!isChangingConfigurations() && run.phase == Phase.SCANNING) run.endScan(true);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (run.listener == render) run.listener = null;
        if (!isChangingConfigurations()) run.close();
        super.onDestroy();
    }

    private void begin(boolean automatic) {
        run.begin(automatic);
        if (automatic && !GattSmoke.isEmulator()) {
            run.finish(Phase.AUTO_BLOCKED, "FAIL Automatic GATT check requires an Android emulator");
        } else if (hasPermissions(this)) {
            run.startScan();
        } else {
            run.setPhase(Phase.PERMISSION);
            requestPermissions(requiredPermissions(), REQUEST_BLUETOOTH);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != REQUEST_BLUETOOTH || run.phase != Phase.PERMISSION) return;
        if (hasPermissions(this)) {
            run.startScan();
        } else {
            run.finish(Build.VERSION.SDK_INT >= 31 ? Phase.NEARBY_DENIED : Phase.LOCATION_DENIED,
                    "FAIL Scan permission denied");
        }
    }

    private static String[] requiredPermissions() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private static boolean hasPermissions(Context context) {
        for (String permission : requiredPermissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void buildScreen() {
        ScrollView root = new ScrollView(this);
        root.setFillViewport(true);
        root.setBackgroundColor(NAVY);
        if (Build.VERSION.SDK_INT >= 29) root.setForceDarkAllowed(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int side = dp(getResources().getConfiguration().screenWidthDp >= 600 ? 30 : 20);
        body.setPadding(side, dp(22), side, dp(24));
        root.addView(body, new ScrollView.LayoutParams(-1, -2));
        setContentView(root);
        fitSystemBars(root);

        TextView title = label(getText(R.string.gatt_title), 32, INK);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        body.addView(title);
        gap(body, 5);
        body.addView(label(getText(R.string.gatt_description), 15, MUTED));
        gap(body, 18);

        start = button(getText(R.string.gatt_scan), true, () -> {
            if (run.phase == Phase.SCANNING) run.endScan(true);
            else begin(false);
        });
        body.addView(start, new LinearLayout.LayoutParams(-1, -2));
        gap(body, 15);
        status = label("", 17, MUTED);
        status.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status);
        choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.VERTICAL);
        body.addView(choices);
        gap(body, 8);
        terminal = label("", 13, INK);
        terminal.setTypeface(Typeface.MONOSPACE);
        terminal.setTextIsSelectable(true);
        terminal.setBackground(shape(PANEL, RULE));
        terminal.setPadding(dp(12), dp(10), dp(12), dp(10));
        body.addView(terminal, new LinearLayout.LayoutParams(-1, -2));
    }

    private void fitSystemBars(View root) {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) window.setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        root.requestApplyInsets();
    }

    private void renderState() {
        boolean canScan = run.phase != Phase.PERMISSION && run.phase != Phase.CONNECTING;
        start.setEnabled(canScan);
        start.setAlpha(canScan ? 1f : .58f);
        start.setText(run.phase == Phase.SCANNING ? R.string.gatt_stop_scan : R.string.gatt_scan);
        status.setText(run.phase.label);
        status.setTextColor(run.phase == Phase.PASSED ? BLUE : run.phase.error ? RED : MUTED);
        terminal.setText(run.output.length() == 0 ? getText(R.string.gatt_output_empty) : run.output.toString());

        List<Candidate> current = new ArrayList<>();
        if (!run.automatic && (run.phase == Phase.SCANNING || run.phase == Phase.CHOOSE)) {
            current.addAll(run.candidates.values());
        }
        if (current.equals(renderedChoices)) return;
        renderedChoices = current;
        choices.removeAllViews();
        for (Candidate candidate : current) {
            CharSequence name = candidate.name == null ? getText(R.string.gatt_files_peer) : candidate.name;
            gap(choices, 7);
            Button choose = button(getString(R.string.gatt_pick_device, name, candidate.signal), false,
                    () -> run.connect(candidate));
            choices.addView(choose, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private Button button(CharSequence text, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(primary ? 0xff14212c : INK);
        button.setTextSize(15);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setPadding(dp(13), dp(10), dp(13), dp(10));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x30414d59),
                shape(primary ? BLUE : PANEL, primary ? BLUE : RULE), null));
        button.setOnClickListener(v -> click.run());
        return button;
    }

    private TextView label(CharSequence text, int size, int color) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private void gap(LinearLayout parent, int size) {
        parent.addView(new View(this), new LinearLayout.LayoutParams(-1, dp(size)));
    }

    private int dp(int size) {
        return Math.round(getResources().getDisplayMetrics().density * size);
    }

    private GradientDrawable shape(int color, int border) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setStroke(dp(1), border);
        background.setCornerRadius(dp(7));
        return background;
    }

    private enum Phase {
        READY(R.string.gatt_ready, false), PERMISSION(R.string.gatt_permission, false),
        NEARBY_DENIED(R.string.gatt_nearby_denied, true), LOCATION_DENIED(R.string.gatt_location_denied, true),
        AUTO_BLOCKED(R.string.gatt_auto_blocked, true), NO_BLUETOOTH(R.string.gatt_no_bluetooth, true),
        BLUETOOTH_OFF(R.string.gatt_bluetooth_off, true), SCANNING(R.string.gatt_scanning, false),
        CHOOSE(R.string.gatt_choose, false), NO_DEVICES(R.string.gatt_no_devices, true),
        CONNECTING(R.string.gatt_connecting, false), PASSED(R.string.gatt_passed, false), FAILED(R.string.gatt_failed, true),
        BOND_REQUIRED(R.string.gatt_bond_required, true), BUSY(R.string.gatt_busy, true);

        final int label;
        final boolean error;

        Phase(int label, boolean error) {
            this.label = label;
            this.error = error;
        }
    }

    private static final class Candidate {
        final BluetoothDevice device;
        final int signal;
        final String name;
        final boolean filesAdvertised;

        Candidate(BluetoothDevice device, int signal, String name, boolean filesAdvertised) {
            this.device = device;
            this.signal = signal;
            this.name = name;
            this.filesAdvertised = filesAdvertised;
        }
    }

    private static final class Run {
        private static final ParcelUuid FILES_SERVICE = new ParcelUuid(GattFilesTransport.SERVICE_UUID);
        final Context context;
        final String id;
        final StringBuilder output = new StringBuilder();
        final Handler main = new Handler(Looper.getMainLooper());
        final ExecutorService worker = Executors.newSingleThreadExecutor(task -> new Thread(task, "s510-gatt"));
        final Map<BluetoothDevice, Candidate> candidates = new LinkedHashMap<>();
        final Runnable scanTimeout = () -> endScan(false);
        Phase phase = Phase.READY;
        boolean automatic;
        Runnable listener;

        private BluetoothLeScanner scanner;
        private ScanCallback activeScan;
        private boolean closed;

        Run(Context context, String id) {
            this.context = context;
            this.id = id;
        }

        void begin(boolean automatic) {
            stopScanner();
            candidates.clear();
            this.automatic = automatic;
            output.setLength(0);
            publish(automatic ? "BEGIN synthetic" : "BEGIN manual catalogue");
        }

        @SuppressLint("MissingPermission") // Runtime SCAN and CONNECT are checked immediately before using the adapter.
        void startScan() {
            if (closed) return;
            if (!hasPermissions(context)) {
                finish(Build.VERSION.SDK_INT >= 31 ? Phase.NEARBY_DENIED : Phase.LOCATION_DENIED,
                        "FAIL Scan permission denied");
                return;
            }
            try {
                BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
                if (adapter == null) {
                    finish(Phase.NO_BLUETOOTH, "FAIL No Bluetooth adapter available");
                    return;
                }
                scanner = adapter.getBluetoothLeScanner();
                if (scanner == null) {
                    finish(Phase.BLUETOOTH_OFF, "FAIL Bluetooth is turned off");
                    return;
                }
                activeScan = new ScanCallback() {
                    @Override public void onScanResult(int callbackType, ScanResult result) {
                        main.post(() -> {
                            if (activeScan == this) found(result);
                        });
                    }

                    @Override public void onScanFailed(int errorCode) {
                        main.post(() -> {
                            if (activeScan == this) {
                                stopScanner();
                                finish(Phase.FAILED, "FAIL Bluetooth scan error " + errorCode);
                            }
                        });
                    }
                };
                ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                // The firmware advertises S510 by name. Some peers put the UUID and name in separate packets.
                scanner.startScan(null, settings, activeScan);
                setPhase(Phase.SCANNING);
                main.postDelayed(scanTimeout, SCAN_MILLIS);
            } catch (RuntimeException error) {
                stopScanner();
                finish(Phase.FAILED, failureLine(error));
            }
        }

        private void found(ScanResult result) {
            ScanRecord record = result.getScanRecord();
            if (record == null) return;
            String name = record.getDeviceName();
            List<ParcelUuid> services = record.getServiceUuids();
            boolean files = services != null && services.contains(FILES_SERVICE);
            boolean named = automatic ? GattSmoke.TEST_NAME.equals(name) : isS510Name(name);
            BluetoothDevice device = result.getDevice();
            Candidate previous = candidates.get(device);
            if (previous == null && ((!named && !files) || candidates.size() >= MAX_CANDIDATES)) return;
            String knownName = named ? name : previous == null ? null : previous.name;
            boolean knownFiles = files || (previous != null && previous.filesAdvertised);
            if (previous != null && Objects.equals(knownName, previous.name) && knownFiles == previous.filesAdvertised) return;
            Candidate candidate = new Candidate(device, result.getRssi(), knownName, knownFiles);
            candidates.put(device, candidate);
            if (automatic && GattSmoke.TEST_NAME.equals(candidate.name) && candidate.filesAdvertised) {
                connect(candidate);
            } else if (!automatic) {
                changed();
            }
        }

        private static boolean isS510Name(String name) {
            return "S510".equalsIgnoreCase(name) || "Rider S510".equalsIgnoreCase(name)
                    || "Bryton Rider S510".equalsIgnoreCase(name);
        }

        void endScan(boolean cancelled) {
            stopScanner();
            if (!automatic && !candidates.isEmpty()) {
                setPhase(Phase.CHOOSE);
            } else if (cancelled) {
                finish(Phase.READY, "FAIL Bluetooth scan stopped");
            } else {
                finish(Phase.NO_DEVICES, automatic ? "FAIL Synthetic Files advertiser not found" : "FAIL No S510 found");
            }
        }

        @SuppressLint("MissingPermission") // stopScan can race permission revocation; the scan is bounded even then.
        private void stopScanner() {
            main.removeCallbacks(scanTimeout);
            ScanCallback scan = activeScan;
            BluetoothLeScanner current = scanner;
            activeScan = null;
            scanner = null;
            if (scan != null && current != null) {
                try {
                    current.stopScan(scan);
                } catch (RuntimeException ignored) {
                    // The platform may already have stopped scanning or revoked the permission.
                }
            }
        }

        void connect(Candidate candidate) {
            if (phase != Phase.SCANNING && phase != Phase.CHOOSE) return;
            boolean synthetic = automatic;
            if (synthetic && (!GattSmoke.isEmulator() || !GattSmoke.TEST_NAME.equals(candidate.name)
                    || !candidate.filesAdvertised)) return;
            stopScanner();
            candidates.clear();
            setPhase(Phase.CONNECTING);
            if (synthetic) publish("Selected S510-Test advertising the Files service UUID");
            worker.execute(() -> {
                try {
                    if (synthetic) GattSmoke.synthetic(context, candidate.device, this::fromWorker);
                    else GattSmoke.catalogue(context, candidate.device, this::fromWorker);
                    main.post(() -> finish(Phase.PASSED, "PASS"));
                } catch (GattSmoke.BondRequiredException error) {
                    main.post(() -> finish(Phase.BOND_REQUIRED, failureLine(error)));
                } catch (FilesClient.BusyException error) {
                    main.post(() -> finish(Phase.BUSY, "FAIL S510 file service returned BUSY"));
                } catch (IOException | RuntimeException error) {
                    main.post(() -> finish(Phase.FAILED, failureLine(error)));
                }
            });
        }

        void setPhase(Phase phase) {
            this.phase = phase;
            changed();
        }

        void finish(Phase phase, String line) {
            if (closed) return;
            this.phase = phase;
            candidates.clear();
            publish(line);
        }

        void close() {
            closed = true;
            stopScanner();
            candidates.clear();
            worker.shutdownNow();
        }

        private void fromWorker(String line) {
            main.post(() -> {
                if (!closed) publish(line);
            });
        }

        private void publish(String line) {
            Log.i(LOG_TAG, id + " " + line);
            if (output.length() > 0) output.append('\n');
            output.append(line);
            changed();
        }

        private void changed() {
            if (listener != null) listener.run();
        }

        private static String failureLine(Throwable error) {
            String reason = error.getMessage();
            if (reason == null || reason.isEmpty()) return "FAIL " + error.getClass().getSimpleName();
            String safe = BLUETOOTH_ADDRESS.matcher(reason).replaceAll("[device]").replace('\n', ' ').replace('\r', ' ');
            return "FAIL " + error.getClass().getSimpleName() + " " + safe;
        }
    }
}
