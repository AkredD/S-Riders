package io.sriders.app;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;

/** Pairing and status for the automatic S510 file mirror. */
public final class S510Activity extends Activity {
    private static final int REQUEST_PERMISSIONS = 701;
    private static final int REQUEST_ENABLE = 702;
    private Ui ui;
    private S510SyncController sync;
    private LinearLayout content;
    private boolean started;
    private boolean scanOnStart;
    private final Runnable redraw = this::render;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(MainActivity.displayContext(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ui = new Ui(this, dark);
        sync = S510SyncController.get(this);
        ScrollView root = new ScrollView(this);
        root.setVerticalScrollBarEnabled(false);
        root.setBackgroundColor(ui.surface);
        content = new Ui.MaxWidthColumn(this, ui.dp(680));
        content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24));
        root.addView(content, new ScrollView.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));
        setContentView(root);
        MainActivity.fitSystemBars(getWindow(), root, dark);
        root.requestApplyInsets();
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        sync.start(redraw);
        if (scanOnStart) {
            scanOnStart = false;
            requestScan();
        }
    }

    @Override protected void onStop() {
        started = false;
        sync.stop(redraw);
        super.onStop();
    }

    private void render() {
        if (isFinishing() || isDestroyed()) return;
        content.removeAllViews();
        content.addView(ui.action(getText(R.string.back), false, this::finish), new LinearLayout.LayoutParams(-2, -2));
        ui.gap(content, 9);
        content.addView(ui.heading(getText(R.string.s510_title), 31));
        ui.gap(content, 12);

        String connectedName = sync.connectedName();
        LinearLayout panel = ui.panel();
        int disconnectedTitle = sync.remembered() ? R.string.s510_waiting_device : R.string.s510_disconnected;
        panel.addView(ui.heading(connectedName == null ? getText(disconnectedTitle) : connectedName, 19));
        ui.gap(panel, 5);
        int description = connectedName == null && !sync.remembered() ? R.string.s510_pair_hint : R.string.s510_auto_hint;
        panel.addView(ui.label(getText(description), 14, ui.muted, false));
        if (connectedName != null) {
            ui.gap(panel, 7);
            panel.addView(ui.label(getText(R.string.s510_connected), 14, ui.accent, true));
        }
        ui.gap(panel, 10);
        if (sync.remembered()) {
            panel.addView(ui.action(getText(R.string.s510_disconnect), false, sync::disconnect),
                    new LinearLayout.LayoutParams(-1, -2));
        } else {
            Button scan = ui.action(getText(R.string.s510_scan), true, this::requestScan);
            scan.setEnabled(!sync.busy());
            panel.addView(scan, new LinearLayout.LayoutParams(-1, -2));
        }
        content.addView(panel);

        ui.gap(content, 12);
        ui.entry(content, getText(R.string.s510_maps_title), getText(R.string.s510_maps_subtitle), Ui.Icon.DEVICES,
                false, () -> startActivity(new Intent(this, S510OfflineMapsActivity.class)));

        S510SyncController.Notice notice = sync.notice();
        if (notice != null) {
            ui.gap(content, 12);
            LinearLayout status = ui.panel();
            Object[] arguments = notice.arguments();
            if (notice.text() == R.string.s510_sync_progress || notice.text() == R.string.s510_sync_catalogue
                    || notice.text() == R.string.s510_sync_catalogue_progress
                    || notice.text() == R.string.s510_sync_download || notice.text() == R.string.s510_sync_upload) {
                arguments = arguments.clone();
                arguments[0] = getText((Integer) arguments[0]);
            }
            status.addView(ui.label(getString(notice.text(), arguments), 14,
                    notice.warning() ? ui.warn : ui.text, false));
            if (sync.libraryState().storageFull() && notice.text() != R.string.s510_full) {
                ui.gap(status, 5);
                status.addView(ui.label(getText(R.string.s510_full), 14, ui.warn, false));
            }
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            if (sync.busy()) {
                ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                progress.setIndeterminate(true);
                progress.setIndeterminateTintList(ColorStateList.valueOf(ui.accent));
                status.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(12)));
            }
            content.addView(status);
        }

        if (!sync.remembered() && !sync.discovered().isEmpty()) {
            ui.gap(content, 15);
            content.addView(ui.heading(getText(R.string.s510_nearby), 17));
            for (S510DeviceLink.Peer peer : sync.discovered()) {
                ui.entry(content, peer.name(), getText(peer.bonded() ? R.string.s510_paired : R.string.s510_pair),
                        Ui.Icon.DEVICES, false, () -> sync.pair(peer));
            }
        }
    }

    private BluetoothAdapter bluetooth() {
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    private void requestScan() {
        if (sync.busy()) return;
        if (!sync.hasPermissions()) {
            requestPermissions(S510DeviceLink.requiredPermissions(), REQUEST_PERMISSIONS);
            return;
        }
        BluetoothAdapter adapter = bluetooth();
        if (adapter == null) {
            sync.show(R.string.s510_no_bluetooth, true);
        } else if (!adapter.isEnabled()) {
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQUEST_ENABLE);
            } catch (ActivityNotFoundException | SecurityException error) {
                sync.show(R.string.s510_bluetooth_off, true);
            }
        } else {
            if (started) sync.scan();
            else scanOnStart = true;
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != REQUEST_PERMISSIONS) return;
        if (sync.hasPermissions()) requestScan();
        else sync.show(R.string.s510_permission, true);
    }

    @Override protected void onActivityResult(int code, int resultCode, Intent data) {
        super.onActivityResult(code, resultCode, data);
        if (code != REQUEST_ENABLE) return;
        BluetoothAdapter adapter = bluetooth();
        if (resultCode == RESULT_OK && adapter != null && adapter.isEnabled()) requestScan();
        else sync.show(R.string.s510_bluetooth_off, true);
    }
}
