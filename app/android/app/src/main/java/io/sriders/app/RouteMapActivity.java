package io.sriders.app;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Full-screen, interactive map of an existing local route or ride. */
public final class RouteMapActivity extends Activity {
    static final String ENTRY_ID = "io.sriders.app.MAP_ENTRY_ID";
    private final ExecutorService loader = Executors.newSingleThreadExecutor(r -> new Thread(r, "sriders-map-file"));
    private final Runnable keepSyncActive = () -> {};
    private S510SyncController sync;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(MainActivity.displayContext(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        sync = S510SyncController.get(this);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Ui ui = new Ui(this, dark);
        LinearLayout root = ui.column();
        root.setBackgroundColor(ui.surface);
        setContentView(root);
        MainActivity.fitSystemBars(getWindow(), root, ui.dark);
        root.requestApplyInsets();

        TextView title = ui.heading(getText(R.string.route_map), 18);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPaddingRelative(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10));
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView status = ui.label(getText(R.string.loading), 15, ui.muted, false);
        body.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        TextView caption = ui.label("", 12, ui.muted, false);
        caption.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
        caption.setVisibility(View.GONE);
        root.addView(caption, new LinearLayout.LayoutParams(-1, -2));

        String id = getIntent().getStringExtra(ENTRY_ID);
        loader.execute(() -> {
            LocalLibrary.Entry entry = null;
            try {
                if (id != null) entry = new LocalLibrary(getApplicationContext()).find(id);
            } catch (IOException | RuntimeException ignored) {
                // The original file can become unavailable between opening the detail and the map.
            }
            LocalLibrary.Entry result = entry;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result == null || result.points.isEmpty()) {
                    status.setText(R.string.track_unavailable);
                    return;
                }
                title.setText(result.title);
                body.removeView(status);
                caption.setVisibility(View.VISIBLE);
                CyclingRouteMap map = new CyclingRouteMap(ui, result, caption, null);
                body.addView(map, new FrameLayout.LayoutParams(-1, -1));
            });
        });
    }

    @Override protected void onStart() {
        super.onStart();
        sync.start(keepSyncActive);
    }

    @Override protected void onStop() {
        sync.stop(keepSyncActive);
        super.onStop();
    }

    @Override protected void onDestroy() {
        loader.shutdownNow();
        super.onDestroy();
    }
}
