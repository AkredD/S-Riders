package io.sriders.bridge;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** The only screen in the debug-only simulator bridge. */
public final class BridgeActivity extends Activity {
    private static final String LOG_TAG = "SRidersBridge";
    private static final String AUTORUN_EXTRA = "io.sriders.bridge.AUTORUN";
    private static final String RUN_ID_EXTRA = "io.sriders.bridge.RUN_ID";
    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9_-]{1,48}");
    private static final int PAPER = 0xff191c1e;
    private static final int PANEL = 0xff222628;
    private static final int RULE = 0xff424a46;
    private static final int INK = 0xffedf0ee;
    private static final int MUTED = 0xffb8c2bd;
    private static final int GREEN = 0xffa4d0b4;
    private static final int RED = 0xffffb29f;

    private Run run;
    private Runnable render;
    private Button start;
    private TextView status;
    private TextView terminal;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        run = (Run) getLastNonConfigurationInstance();
        boolean fresh = run == null;
        if (fresh) {
            Intent intent = getIntent();
            String requestedId = intent.getStringExtra(RUN_ID_EXTRA);
            String id = requestedId != null && SAFE_RUN_ID.matcher(requestedId).matches() ? requestedId : "manual";
            run = new Run(getApplicationContext(), intent.getIntExtra(BridgeSmoke.PORT_EXTRA, BridgeSmoke.DEFAULT_PORT), id);
        }
        buildScreen();
        render = this::renderState;
        run.listener = render;
        renderState();
        if (fresh && state == null && getIntent().getBooleanExtra(AUTORUN_EXTRA, false)) run.start();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return run;
    }

    @Override protected void onDestroy() {
        if (run.listener == render) run.listener = null;
        if (!isChangingConfigurations()) run.worker.shutdownNow();
        super.onDestroy();
    }

    private void buildScreen() {
        ScrollView root = new ScrollView(this);
        root.setFillViewport(true);
        root.setBackgroundColor(PAPER);
        if (Build.VERSION.SDK_INT >= 29) root.setForceDarkAllowed(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int side = dp(getResources().getConfiguration().screenWidthDp >= 600 ? 30 : 20);
        body.setPadding(side, dp(22), side, dp(24));
        root.addView(body, new ScrollView.LayoutParams(-1, -2));
        setContentView(root);
        setInsets(root);

        TextView title = label(getText(R.string.bridge_title), 32, INK);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        body.addView(title);
        gap(body, 5);
        body.addView(label(getText(R.string.bridge_description), 15, MUTED));
        gap(body, 10);
        body.addView(label(getString(R.string.bridge_endpoint, run.port), 13, MUTED));
        gap(body, 19);

        start = new Button(this);
        start.setText(R.string.bridge_run);
        start.setAllCaps(false);
        start.setTextColor(0xff102018);
        start.setTextSize(15);
        start.setGravity(Gravity.CENTER);
        start.setMinHeight(dp(48));
        start.setPadding(dp(13), dp(10), dp(13), dp(10));
        start.setBackground(new RippleDrawable(ColorStateList.valueOf(0x29102018), shape(GREEN, GREEN), null));
        start.setOnClickListener(v -> run.start());
        body.addView(start, new LinearLayout.LayoutParams(-1, -2));
        gap(body, 16);

        status = label("", 17, MUTED);
        status.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status);
        gap(body, 7);
        terminal = label("", 13, INK);
        terminal.setTypeface(Typeface.MONOSPACE);
        terminal.setTextIsSelectable(true);
        terminal.setBackground(shape(PANEL, RULE));
        terminal.setPadding(dp(12), dp(10), dp(12), dp(10));
        body.addView(terminal, new LinearLayout.LayoutParams(-1, -2));
    }

    private void setInsets(View root) {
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
        start.setEnabled(run.phase != Phase.RUNNING);
        start.setAlpha(run.phase == Phase.RUNNING ? .58f : 1f);
        status.setText(run.phase.label);
        status.setTextColor(run.phase == Phase.PASSED ? GREEN : run.phase == Phase.FAILED ? RED : MUTED);
        terminal.setText(run.output.length() == 0 ? getText(R.string.bridge_output_empty) : run.output.toString());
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
        READY(R.string.bridge_ready), RUNNING(R.string.bridge_running),
        PASSED(R.string.bridge_passed), FAILED(R.string.bridge_failed);

        final int label;

        Phase(int label) {
            this.label = label;
        }
    }

    private static final class Run {
        final Context context;
        final int port;
        final String id;
        final StringBuilder output = new StringBuilder();
        final Handler main = new Handler(Looper.getMainLooper());
        final ExecutorService worker = Executors.newSingleThreadExecutor(task -> new Thread(task, "s510-bridge"));
        Phase phase = Phase.READY;
        Runnable listener;

        Run(Context context, int port, String id) {
            this.context = context;
            this.port = port;
            this.id = id;
        }

        void start() {
            if (phase == Phase.RUNNING) return;
            phase = Phase.RUNNING;
            output.setLength(0);
            publish("BEGIN port " + port);
            worker.execute(() -> {
                try {
                    new BridgeSmoke(context, port, line -> main.post(() -> publish(line))).run();
                    main.post(() -> finish(Phase.PASSED, "PASS"));
                } catch (IOException | RuntimeException error) {
                    String reason = error.getMessage();
                    String summary = "FAIL " + error.getClass().getSimpleName();
                    if (reason != null && !reason.isEmpty()) summary += " " + reason.replace('\n', ' ').replace('\r', ' ');
                    String finalSummary = summary;
                    main.post(() -> finish(Phase.FAILED, finalSummary));
                }
            });
        }

        private void finish(Phase result, String line) {
            phase = result;
            publish(line);
        }

        private void publish(String line) {
            Log.i(LOG_TAG, id + " " + line);
            if (output.length() > 0) output.append('\n');
            output.append(line);
            if (listener != null) listener.run();
        }
    }
}
