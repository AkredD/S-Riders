package io.sriders.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.LocaleList;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Entry point for the standalone Android app and its file intents. */
public final class MainActivity extends Activity {
    private static final int PICK_TODAY = 610;
    private static final int PICK_ROUTE = 611;
    private static final int PICK_WORKOUT = 612;
    private static final int PICK_RIDE = 613;
    private static final Pattern STRAVA_ROUTE_LINK = Pattern.compile(
            "(?i)https://(?:www\\.)?strava\\.com/routes/[0-9]+(?=\\s|[/?#.,)]|$)");

    private UiSession session;
    private Ui ui;
    private UiScreens screens;
    private FrameLayout contentHost;
    private LinearLayout navigation;
    private ScrollView scroll;
    private UiSession.Tab renderedTab;
    private UiSession.Page renderedPage;
    private boolean rail;
    private boolean backRegistered;
    private OnBackInvokedCallback backCallback;
    private Runnable renderCallback;
    private S510SyncController s510;
    private long knownS510Library;
    private S510SyncController.LibraryState knownS510State;
    private final Runnable observeS510 = this::onS510Changed;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(displayContext(base));
    }

    static Context displayContext(Context base) {
        SharedPreferences preferences = base.getSharedPreferences(UiSession.PREFERENCES, MODE_PRIVATE);
        String language = preferences.getString(UiSession.LANGUAGE, UiSession.SYSTEM);
        String appearance = preferences.getString(UiSession.APPEARANCE, UiSession.SYSTEM);
        Configuration configuration = new Configuration(base.getResources().getConfiguration());
        if ("light".equals(appearance) || "dark".equals(appearance)) {
            int nightMode = "dark".equals(appearance) ? Configuration.UI_MODE_NIGHT_YES
                    : Configuration.UI_MODE_NIGHT_NO;
            configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | nightMode;
        }
        Locale locale;
        if ("en".equals(language) || "es".equals(language)) {
            locale = Locale.forLanguageTag(language);
        } else {
            locale = configuration.getLocales().getFirstMatch(new String[]{"en", "es"});
            if (locale == null || (!"en".equals(locale.getLanguage()) && !"es".equals(locale.getLanguage()))) {
                locale = Locale.ENGLISH;
            }
        }
        configuration.setLocales(new LocaleList(locale));
        return base.createConfigurationContext(configuration);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        session = (UiSession) getLastNonConfigurationInstance();
        s510 = S510SyncController.get(this);
        knownS510Library = s510.libraryVersion();
        knownS510State = s510.libraryState();
        boolean newSession = session == null;
        if (newSession) session = new UiSession(getApplicationContext(), state);
        Configuration configuration = getResources().getConfiguration();
        String appearance = session.preferences.getString(UiSession.APPEARANCE, UiSession.SYSTEM);
        boolean systemDark = (configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        ui = new Ui(this, "dark".equals(appearance) || (UiSession.SYSTEM.equals(appearance) && systemDark));
        rail = configuration.screenWidthDp >= 520 && configuration.screenHeightDp < 480;
        screens = new UiScreens(this, session, ui);
        renderCallback = this::render;
        buildShell();
        session.onChange = renderCallback;
        if (newSession) session.start();
        else render();
        if (state != null && scroll != null) {
            ScrollView restored = scroll;
            restored.post(() -> restored.scrollTo(0, state.getInt("scrollY")));
        }
        if (state == null && newSession) consumeInboundIntent(getIntent());
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return session;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        session.save(state);
        if (scroll != null) state.putInt("scrollY", scroll.getScrollY());
    }

    @Override protected void onResume() {
        super.onResume();
        session.resumeIntegrations();
        if (!session.loadingLibrary) session.refreshSpace();
    }

    @Override protected void onStart() {
        super.onStart();
        s510.start(observeS510);
    }

    @Override protected void onStop() {
        s510.stop(observeS510);
        super.onStop();
    }

    private void onS510Changed() {
        long version = s510.libraryVersion();
        S510SyncController.LibraryState state = s510.libraryState();
        boolean statusChanged = !state.equals(knownS510State);
        knownS510State = state;
        if (version != knownS510Library) {
            knownS510Library = version;
            session.reload();
        } else if (statusChanged) render();
    }

    S510SyncController.LibraryState deviceLibrary() {
        return s510.libraryState();
    }

    @Override protected void onPause() {
        session.pauseIntegrations();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (session != null && session.onChange == renderCallback) session.onChange = null;
        if (Build.VERSION.SDK_INT >= 33 && backRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        consumeInboundIntent(intent);
    }

    private void consumeInboundIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && Uri.parse("sriders://authorization/strava").equals(intent.getData())) {
            session.showIntegrations();
            return;
        }
        if (!Intent.ACTION_VIEW.equals(action) && !Intent.ACTION_SEND.equals(action)) return;
        if (Intent.ACTION_SEND.equals(action) && "text/plain".equals(intent.getType())) {
            CharSequence shared = null;
            try {
                shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            } catch (RuntimeException ignored) {
                // Ignore malformed extras from a share target.
            }
            if (shared != null && shared.length() <= 8192) {
                Matcher link = STRAVA_ROUTE_LINK.matcher(shared);
                session.importStravaLink(link.find() ? link.group() : shared.toString());
            } else {
                session.report(true, R.string.strava_route_invalid);
            }
            return;
        }
        Uri uri = null;
        try {
            if (Intent.ACTION_VIEW.equals(action)) {
                uri = intent.getData();
            } else if (Build.VERSION.SDK_INT >= 33) {
                uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            } else {
                uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            }
            ClipData clip = intent.getClipData();
            if (uri == null && clip != null && clip.getItemCount() == 1) uri = clip.getItemAt(0).getUri();
        } catch (RuntimeException ignored) {
            // Treat an invalid external intent like a missing document.
        }
        session.importFrom(uri, UiSession.Scope.INBOUND);
    }

    void openPicker(UiSession.Scope scope) {
        if (session.importing > 0) return;
        int request;
        switch (scope) {
            case ROUTES: request = PICK_ROUTE; break;
            case WORKOUTS: request = PICK_WORKOUT; break;
            case RIDES: request = PICK_RIDE; break;
            default: request = PICK_TODAY; break;
        }
        // Document providers often report FIT and workout files as generic binary or text.
        // The local parser enforces the chosen scope after checking the actual file.
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(picker, request);
        } catch (ActivityNotFoundException error) {
            session.report(true, R.string.open_picker_error);
        }
    }

    void openStravaRoute(String routeId) {
        if (!openBrowser("https://www.strava.com/routes/" + routeId)) session.report(true, R.string.strava_open_error);
    }

    void openS510() {
        startActivity(new Intent(this, S510Activity.class));
    }

    void chooseImportSource(UiSession.Scope scope) {
        int title;
        int formats;
        switch (scope) {
            case TODAY: title = R.string.import_action; formats = R.string.import_phone_formats; break;
            case ROUTES: title = R.string.add_route; formats = R.string.import_route_formats; break;
            case WORKOUTS: title = R.string.add_workout; formats = R.string.import_workout_formats; break;
            case RIDES: title = R.string.add_ride; formats = R.string.import_ride_formats; break;
            default: throw new IllegalArgumentException();
        }
        Dialog dialog = new Dialog(this, ui.dark ? android.R.style.Theme_Material_Dialog_NoActionBar
                : android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = ui.column();
        panel.setBackground(ui.background(ui.card, ui.line, 16));
        panel.setPadding(ui.dp(16), ui.dp(15), ui.dp(16), ui.dp(14));
        panel.addView(ui.heading(getText(title), 25));
        ui.gap(panel, 13);
        addImportChoice(panel, dialog, R.string.import_file_source, getText(formats), Ui.Icon.STORAGE,
                session.importing == 0, () -> openPicker(scope));
        if (scope == UiSession.Scope.TODAY || scope == UiSession.Scope.ROUTES) {
            addImportChoice(panel, dialog, R.string.strava_import_link, getText(R.string.strava_link_choice),
                    Ui.Icon.ROUTES, true, this::promptStravaRouteLink);
        }
        if (scope == UiSession.Scope.ROUTES && session.stravaConfigured) {
            addImportChoice(panel, dialog, R.string.strava_sync, getText(R.string.strava_sync_choice),
                    Ui.Icon.INTEGRATIONS, !session.stravaBusy, session::importStravaRoutes);
        }
        if (scope == UiSession.Scope.WORKOUTS && session.intervalsConfigured) {
            addImportChoice(panel, dialog, R.string.intervals_sync,
                    getString(R.string.intervals_workout_choice, UiSession.INTERVALS_LOOKAHEAD_DAYS),
                    Ui.Icon.INTEGRATIONS, !session.intervalsBusy, session::importIntervalsWorkouts);
        }
        if (scope == UiSession.Scope.RIDES && session.intervalsConfigured) {
            addImportChoice(panel, dialog, R.string.intervals_ride_import,
                    getString(R.string.history_import, UiSession.INTERVALS_HISTORY_DAYS),
                    Ui.Icon.INTEGRATIONS, !session.intervalsBusy, session::importIntervalsRides);
        }
        ui.gap(panel, 4);
        Button cancel = ui.action(getText(android.R.string.cancel), false, dialog::dismiss);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(-2, -2);
        cancelParams.gravity = Gravity.END;
        panel.addView(cancel, cancelParams);

        ScrollView holder = new ScrollView(this);
        holder.setVerticalScrollBarEnabled(false);
        holder.addView(panel, new ScrollView.LayoutParams(-1, -2));
        dialog.setContentView(holder);
        dialog.setTitle(title);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        dialog.show();
        int width = Math.min(440, getResources().getConfiguration().screenWidthDp - 32);
        window.setLayout(ui.dp(width), LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private void addImportChoice(LinearLayout panel, Dialog dialog, int title, CharSequence detail, Ui.Icon icon,
            boolean available, Runnable action) {
        View row = ui.entryView(getText(title), detail, icon, false, () -> {
            dialog.dismiss();
            action.run();
        });
        row.setBackground(ui.interactive(ui.surface, ui.line, 10));
        row.setPaddingRelative(ui.dp(12), ui.dp(11), ui.dp(10), ui.dp(11));
        row.setMinimumHeight(ui.dp(64));
        row.setEnabled(available);
        if (!available) row.setAlpha(0.55f);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(8);
        panel.addView(row, params);
    }

    void openRouteMap(String entryId) {
        startActivity(new Intent(this, RouteMapActivity.class).putExtra(RouteMapActivity.ENTRY_ID, entryId));
    }

    private boolean openBrowser(String url) {
        if (isFinishing() || isDestroyed()) return false;
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
        view.setSelector(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER));
        try {
            startActivity(view);
            return true;
        } catch (ActivityNotFoundException error) {
            return false;
        }
    }

    void promptStravaConnection() {
        if (session.stravaBusy) return;
        AlertDialog.Builder builder = dialogBuilder();
        EditText clientId = dialogInput(builder, R.string.strava_client_id, InputType.TYPE_CLASS_NUMBER, 20);
        EditText secret = dialogInput(builder, R.string.strava_client_secret,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 256);
        LinearLayout form = dialogForm();
        form.addView(ui.label(getText(R.string.strava_setup_help), 14, ui.text, false));
        form.addView(clientId, new LinearLayout.LayoutParams(-1, -2));
        form.addView(secret, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = builder.setTitle(R.string.strava_connect).setView(form)
                .setNeutralButton(R.string.strava_api_settings, (window, which) -> {
                    if (!openBrowser("https://www.strava.com/settings/api")) {
                        session.report(true, R.string.strava_open_error);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.strava_connect, null)
                .create();
        dialog.setOnShowListener(window -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String id = clientId.getText().toString().trim();
            String value = secret.getText().toString().trim();
            if (id.isEmpty()) clientId.setError(getText(R.string.strava_client_id));
            else if (value.isEmpty()) secret.setError(getText(R.string.strava_client_secret));
            else {
                session.connectStrava(id, value, this::openBrowser);
                dialog.dismiss();
            }
        }));
        dialog.setOnDismissListener(window -> secret.getText().clear());
        dialog.show();
    }

    void promptStravaRouteLink() {
        AlertDialog.Builder builder = dialogBuilder();
        EditText link = dialogInput(builder, R.string.strava_link_hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 4096);
        LinearLayout form = dialogForm();
        form.addView(link, new LinearLayout.LayoutParams(-1, -2));
        builder.setTitle(R.string.strava_import_link).setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.import_action, (dialog, which) -> {
                    String address = link.getText().toString().trim();
                    if (!address.isEmpty()) session.importStravaLink(address);
                }).show();
    }

    private AlertDialog.Builder dialogBuilder() {
        return new AlertDialog.Builder(this, ui.dark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert);
    }

    private LinearLayout dialogForm() {
        LinearLayout form = ui.column();
        form.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
        return form;
    }

    private static EditText dialogInput(AlertDialog.Builder builder, int hint, int inputType, int maxLength) {
        EditText input = new EditText(builder.getContext());
        input.setHint(hint);
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_ACTION_DONE);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setFilters(new InputFilter[] { new InputFilter.LengthFilter(maxLength) });
        input.setSaveEnabled(false);
        return input;
    }

    void promptIntervalsKey() {
        if (session.intervalsBusy) return;
        AlertDialog.Builder builder = dialogBuilder();
        EditText key = dialogInput(builder, R.string.intervals_key_hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 512);
        LinearLayout form = dialogForm();
        form.addView(ui.label(getText(R.string.intervals_key_help), 14, ui.text, false));
        form.addView(key, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog prompt = builder.setTitle(R.string.intervals_key_title)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.intervals_connect, null)
                .create();
        prompt.setOnShowListener(dialog -> {
            Button confirm = prompt.getButton(AlertDialog.BUTTON_POSITIVE);
            confirm.setOnClickListener(v -> {
                String value = key.getText().toString().trim();
                if (value.isEmpty()) {
                    key.setError(getText(R.string.intervals_key_hint));
                    return;
                }
                session.connectIntervals(value);
                prompt.dismiss();
            });
        });
        prompt.setOnDismissListener(dialog -> key.getText().clear());
        prompt.show();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK) return;
        UiSession.Scope scope;
        switch (requestCode) {
            case PICK_TODAY: scope = UiSession.Scope.TODAY; break;
            case PICK_ROUTE: scope = UiSession.Scope.ROUTES; break;
            case PICK_WORKOUT: scope = UiSession.Scope.WORKOUTS; break;
            case PICK_RIDE: scope = UiSession.Scope.RIDES; break;
            default: return;
        }
        session.importFrom(data == null ? null : data.getData(), scope);
    }

    void shareRide(LocalLibrary.Entry entry) {
        if (entry.kind != LocalLibrary.Kind.RIDE || entry.format != LocalLibrary.Format.FIT) return;
        Uri uri = ShareProvider.uri(this, entry.id);
        Intent target = new Intent(Intent.ACTION_SEND).setType(entry.mimeType)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        target.setClipData(ClipData.newRawUri(entry.displayName, uri));
        try {
            startActivity(Intent.createChooser(target, getText(R.string.share_file)));
        } catch (ActivityNotFoundException | SecurityException error) {
            session.report(true, R.string.share_error);
        }
    }

    void changePreference(String key, String value) {
        if (Objects.equals(session.preferences.getString(key, UiSession.SYSTEM), value)) return;
        session.preferences.edit().putString(key, value).apply();
        recreate();
    }

    String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException impossible) {
            return "";
        }
    }

    @Override public void onBackPressed() {
        if (session.canGoBack()) session.back();
        else super.onBackPressed();
    }

    private void updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backRegistered == session.canGoBack()) return;
        if (backCallback == null) backCallback = session::back;
        if (session.canGoBack()) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        backRegistered = session.canGoBack();
    }

    private void buildShell() {
        LinearLayout root = ui.column();
        root.setBackgroundColor(ui.card);
        if (Build.VERSION.SDK_INT >= 29) root.setForceDarkAllowed(false);
        getWindow().setBackgroundDrawable(new ColorDrawable(ui.card));
        setContentView(root);
        fitSystemBars(getWindow(), root, ui.dark);
        root.requestApplyInsets();

        Ui.MaxWidthColumn headerContainer = new Ui.MaxWidthColumn(this, ui.dp(780));
        LinearLayout.LayoutParams headerParams = new LinearLayout.LayoutParams(-1, -2);
        headerParams.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(headerContainer, headerParams);
        LinearLayout header = ui.row();
        header.setPadding(ui.dp(19), ui.dp(7), ui.dp(19), ui.dp(7));
        header.setMinimumHeight(ui.dp(48));
        ui.addIcon(header, Ui.Icon.BRAND, ui.accent, 24, 6);
        TextView brand = ui.label(getText(R.string.app_name), 23, ui.text, true);
        brand.setTypeface(getResources().getFont(R.font.barlow_semicondensed_bold));
        brand.setMaxLines(1);
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        TextView local = ui.label(getText(R.string.local_mode), 12, ui.accent, true);
        local.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
        local.setBackground(ui.background(ui.control, ui.line, 6));
        Configuration configuration = getResources().getConfiguration();
        int width = Math.min(configuration.screenWidthDp, 780);
        boolean compactLargeText = width < 520 && configuration.fontScale > 1.45f;
        float brandWidth = brand.getPaint().measureText(brand.getText().toString());
        float badgeWidth = local.getPaint().measureText(local.getText().toString());
        if (!compactLargeText && brandWidth + badgeWidth <= ui.dp(width - 94)) {
            header.addView(local, new LinearLayout.LayoutParams(-2, -2));
        }
        headerContainer.addView(header, new LinearLayout.LayoutParams(-1, -2));
        ui.divider(root);

        LinearLayout body = rail ? ui.row() : ui.column();
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        contentHost = new FrameLayout(this);
        contentHost.setBackgroundColor(ui.surface);
        navigation = rail ? ui.column() : ui.row();
        navigation.setBackgroundColor(ui.card);
        if (rail) {
            ScrollView navScroll = new ScrollView(this);
            navScroll.setFillViewport(true);
            navScroll.setVerticalScrollBarEnabled(false);
            body.addView(navScroll, new LinearLayout.LayoutParams(ui.dp(116), -1));
            navScroll.addView(navigation, new ScrollView.LayoutParams(-1, -2));
            View rule = new View(this);
            rule.setBackgroundColor(ui.line);
            body.addView(rule, new LinearLayout.LayoutParams(ui.dp(1), -1));
            body.addView(contentHost, new LinearLayout.LayoutParams(0, -1, 1));
        } else {
            body.addView(contentHost, new LinearLayout.LayoutParams(-1, 0, 1));
            ui.divider(body);
            LinearLayout navigationContainer = ui.column();
            navigationContainer.setGravity(Gravity.CENTER_HORIZONTAL);
            body.addView(navigationContainer, new LinearLayout.LayoutParams(-1, -2));
            Ui.MaxWidthColumn maxNav = new Ui.MaxWidthColumn(this, ui.dp(680));
            maxNav.addView(navigation, new LinearLayout.LayoutParams(-1, -2));
            navigationContainer.addView(maxNav, new LinearLayout.LayoutParams(-1, -2));
            navigation.setGravity(Gravity.TOP);
        }
    }

    static void fitSystemBars(Window window, View root, boolean dark) {
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        int lightStatus = dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        int lightNav = dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        if (Build.VERSION.SDK_INT >= 29) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : bars, bars);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | lightStatus | lightNav);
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
    }

    private void render() {
        updateBackCallback();
        int position = renderedTab == session.tab && renderedPage == session.page() && scroll != null
                ? scroll.getScrollY() : 0;
        if (renderedTab != session.tab) renderNavigation();
        renderedTab = session.tab;
        renderedPage = session.page();
        ScrollView next = new ScrollView(this);
        next.setFillViewport(false);
        next.setClipToPadding(false);
        next.setVerticalScrollBarEnabled(false);
        Ui.MaxWidthColumn pageContent = new Ui.MaxWidthColumn(this, ui.dp(680));
        int gutter = ui.dp(getResources().getConfiguration().screenWidthDp < 360 ? 16 : 20);
        pageContent.setPadding(gutter, ui.dp(16), gutter, ui.dp(24));
        screens.render(pageContent);
        next.addView(pageContent, new ScrollView.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        if (Build.VERSION.SDK_INT >= 28) next.setAccessibilityPaneTitle(screens.paneTitle());
        contentHost.removeAllViews();
        contentHost.addView(next, new FrameLayout.LayoutParams(-1, -1));
        scroll = next;
        if (position != 0) next.post(() -> next.scrollTo(0, position));
    }

    private void renderNavigation() {
        navigation.removeAllViews();
        UiSession.Tab[] tabs = UiSession.Tab.values();
        boolean showLabels = navigationLabelsFit(tabs);
        for (UiSession.Tab tab : tabs) {
            boolean selected = session.tab == tab;
            Ui.NavigationItem item = new Ui.NavigationItem(this);
            item.setOrientation(rail ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setMinimumHeight(ui.dp(rail ? 48 : 59));
            item.setPadding(ui.dp(rail ? 5 : 2), ui.dp(4), ui.dp(rail ? 5 : 2), ui.dp(4));
            item.setSelected(selected);
            item.setFocusable(true);
            item.setBackground(ui.interactive(selected ? ui.active : ui.card, Color.TRANSPARENT, 0));
            item.setContentDescription(getText(tab.label));
            item.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            item.setOnClickListener(v -> session.selectTab(tab));
            ui.addIcon(item, tab.icon, selected ? ui.accent : ui.muted, 20, rail ? 5 : 0);
            if (showLabels) {
                TextView label = ui.label(getText(tab.label), 12, selected ? ui.text : ui.muted, selected);
                label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                label.setGravity(Gravity.CENTER);
                item.addView(label, new LinearLayout.LayoutParams(rail ? 0 : -1, -2, rail ? 1 : 0));
            } else {
                item.setTooltipText(getText(tab.label));
            }
            navigation.addView(item, new LinearLayout.LayoutParams(rail ? -1 : 0, rail ? -2 : -1, rail ? 0 : 1));
        }
    }

    private boolean navigationLabelsFit(UiSession.Tab[] tabs) {
        int width = Math.min(getResources().getConfiguration().screenWidthDp, 680);
        int labelWidth = rail ? ui.dp(81) : (ui.dp(width) / tabs.length) - ui.dp(6);
        TextView measure = ui.label("", 12, ui.text, true);
        for (UiSession.Tab tab : tabs) {
            if (measure.getPaint().measureText(getString(tab.label)) > labelWidth) return false;
        }
        return true;
    }
}
