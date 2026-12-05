package io.sriders.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Offline map selection and USB installation for the Rider S510. */
public final class S510OfflineMapsActivity extends Activity {
    private static final int PICK_ZIP = 741;
    private static final int PICK_S510 = 742;
    private static final String ZIP = "offline-map-zip";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private Uri zip;
    private Ui ui;
    private Button choose;
    private Button install;
    private TextView status;
    private ProgressBar progress;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(MainActivity.displayContext(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            String saved = state.getString(ZIP);
            if (saved != null) zip = Uri.parse(saved);
        }
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ui = new Ui(this, dark);
        ScrollView root = new ScrollView(this);
        root.setBackgroundColor(ui.surface);
        LinearLayout content = new Ui.MaxWidthColumn(this, ui.dp(680));
        content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24));
        root.addView(content, new ScrollView.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));
        content.addView(ui.action(getText(R.string.back), false, this::finish), new LinearLayout.LayoutParams(-2, -2));
        ui.gap(content, 9);
        content.addView(ui.heading(getText(R.string.s510_maps_title), 31));
        ui.gap(content, 12);
        LinearLayout panel = ui.panel();
        panel.addView(ui.label(getText(R.string.s510_maps_instructions), 15, ui.muted, false));
        ui.gap(panel, 12);
        choose = ui.action(getText(R.string.s510_maps_choose_zip), false, this::pickZip);
        install = ui.action(getText(R.string.s510_maps_install), true, this::pickS510);
        panel.addView(choose);
        ui.gap(panel, 6);
        panel.addView(install);
        ui.gap(panel, 8);
        status = ui.label("", 14, ui.muted, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        panel.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(12)));
        content.addView(panel);
        setContentView(root);
        MainActivity.fitSystemBars(getWindow(), root, dark);
        root.requestApplyInsets();
        setWorking(false);
        if (zip != null) show(getText(R.string.s510_maps_ready), false);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (zip != null) state.putString(ZIP, zip.toString());
    }

    private void pickZip() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES,
                        new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"})
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        pick(picker, PICK_ZIP);
    }

    private void pickS510() {
        if (zip == null) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        pick(picker, PICK_S510);
    }

    private void pick(Intent picker, int request) {
        try {
            startActivityForResult(picker, request);
        } catch (ActivityNotFoundException error) {
            show(getText(R.string.s510_maps_no_picker), true);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (request == PICK_ZIP) {
            zip = data.getData();
            setWorking(false);
            show(getText(R.string.s510_maps_ready), false);
        } else if (request == PICK_S510 && zip != null) {
            install(zip, data.getData());
        }
    }

    private void setWorking(boolean active) {
        choose.setEnabled(!active);
        install.setEnabled(!active && zip != null);
        progress.setVisibility(active ? View.VISIBLE : View.GONE);
        progress.setKeepScreenOn(active);
    }

    private void install(Uri input, Uri tree) {
        setWorking(true);
        show(getText(R.string.s510_maps_working), false);
        Context app = getApplicationContext();
        WORKER.execute(() -> {
            S510MapArchive archive;
            try (InputStream source = app.getContentResolver().openInputStream(input)) {
                if (source == null) throw new IOException("Could not open map ZIP");
                archive = S510MapArchive.extract(source, app.getCacheDir());
            } catch (IOException | RuntimeException error) {
                finishInstall(null, R.string.s510_maps_bad_zip);
                return;
            }
            try (archive) {
                S510MapStorage.Result result = new S510MapStorage(app.getContentResolver(), tree).install(archive);
                finishInstall(result, 0);
            } catch (S510MapStorage.WrongFolder error) {
                finishInstall(null, R.string.s510_maps_wrong_folder);
            } catch (IOException | RuntimeException error) {
                finishInstall(null, R.string.s510_maps_io_error);
            }
        });
    }

    private void finishInstall(S510MapStorage.Result result, int error) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            setWorking(false);
            if (error != 0) {
                show(getText(error), true);
                return;
            }
            StringBuilder details = new StringBuilder(getString(R.string.s510_maps_result, result.installed(),
                    Formatter.formatFileSize(this, result.bytes()), result.present()));
            if (result.conflicts() > 0) {
                details.append('\n').append(getResources().getQuantityString(R.plurals.s510_maps_conflicts,
                        result.conflicts(), result.conflicts()));
            }
            if (result.attributionConflict()) details.append('\n').append(getText(R.string.s510_maps_attribution_conflict));
            if (result.failed()) details.append('\n').append(getText(R.string.s510_maps_io_error));
            show(details, result.failed() || result.conflicts() > 0 || result.attributionConflict());
        });
    }

    private void show(CharSequence text, boolean warning) {
        status.setText(text);
        status.setTextColor(warning ? ui.warn : ui.muted);
    }
}
