package io.sriders.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.OpenableColumns;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.sriders.app.LocalLibrary.Kind;

/** Retained navigation and local I/O state for the Android screens. */
final class UiSession {
    enum Tab {
        TODAY(R.string.tab_today, Ui.Icon.TODAY, null),
        RIDES(R.string.tab_rides, Ui.Icon.RIDES, Kind.RIDE),
        ROUTES(R.string.tab_routes, Ui.Icon.ROUTES, Kind.ROUTE),
        WORKOUTS(R.string.tab_workouts, Ui.Icon.WORKOUTS, Kind.WORKOUT),
        SETTINGS(R.string.tab_settings, Ui.Icon.SETTINGS, null);

        final int label;
        final Ui.Icon icon;
        final Kind kind;

        Tab(int label, Ui.Icon icon, Kind kind) {
            this.label = label;
            this.icon = icon;
            this.kind = kind;
        }

        static Tab forKind(Kind kind) {
            switch (kind) {
                case RIDE: return RIDES;
                case ROUTE: return ROUTES;
                case WORKOUT: return WORKOUTS;
            }
            throw new IllegalArgumentException();
        }
    }

    enum Screen {
        ARCHIVE(R.string.archive), STORAGE(R.string.storage), DEVICES(R.string.devices),
        INTEGRATIONS(R.string.integrations), ABOUT(R.string.about),
        PICK_ROUTE(R.string.choose_route), PICK_WORKOUT(R.string.choose_workout), DETAIL(0);

        final int label;

        Screen(int label) {
            this.label = label;
        }
    }

    enum Scope {
        TODAY(null), ROUTES(Kind.ROUTE), WORKOUTS(Kind.WORKOUT), INBOUND(null);

        final Kind kind;

        Scope(Kind kind) {
            this.kind = kind;
        }
    }

    static final class Page {
        final Screen screen;
        final String id;

        Page(Screen screen, String id) {
            this.screen = screen;
            this.id = id;
        }
    }

    static final class Notice {
        final boolean warning;
        final int text;
        final Object[] arguments;

        Notice(boolean warning, int text, Object... arguments) {
            this.warning = warning;
            this.text = text;
            this.arguments = arguments;
        }
    }

    static final String PREFERENCES = "display";
    static final String LANGUAGE = "language";
    static final String APPEARANCE = "appearance";
    static final String SYSTEM = "system";
    private static final String ROUTE_PLAN = "plan.route";
    private static final String WORKOUT_PLAN = "plan.workout";
    private static final long LOW_STORAGE_BYTES = 512L * 1024 * 1024;
    private static final int INTERVALS_LOOKAHEAD_DAYS = 14;
    private static final int MAX_CONSECUTIVE_DOWNLOAD_ERRORS = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService LOCAL_IO = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "sriders-library"));
    private static final ExecutorService INTEGRATION_IO = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "sriders-integrations"));

    // The request can outlive an Activity. Only the foreground session receives its result.
    private static UiSession foregroundIntervalsSession;
    private static boolean intervalsRunning;
    private static int intervalsLibraryRevision;
    private static Notice deferredIntervalsNotice;

    final SharedPreferences preferences;
    final ArrayDeque<Page> pages = new ArrayDeque<>();
    Tab tab = Tab.TODAY;
    List<LocalLibrary.Entry> entries = Collections.emptyList();
    LocalLibrary.Entry detail;
    long availableBytes = -1;
    long totalBytes = -1;
    boolean loadingLibrary;
    boolean libraryFailed;
    boolean loadingDetail;
    boolean detailFailed;
    int importing;
    int saving;
    boolean intervalsConfigured;
    boolean intervalsBusy;
    Notice notice;
    Runnable onChange;

    private final Context context;
    private final IntervalsIntegration intervals;
    private int seenIntervalsLibraryRevision = intervalsLibraryRevision;
    private LocalLibrary library;

    UiSession(Context appContext, Bundle state) {
        context = appContext;
        preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        intervals = new IntervalsIntegration(appContext);
        intervalsConfigured = intervals.isConfigured();
        intervalsBusy = intervalsRunning;
        if (state != null) {
            tab = Tab.valueOf(state.getString("tab", Tab.TODAY.name()));
            ArrayList<String> screens = state.getStringArrayList("screens");
            ArrayList<String> ids = state.getStringArrayList("pageIds");
            if (screens != null && ids != null && screens.size() == ids.size()) {
                for (int i = 0; i < screens.size(); i++) {
                    pages.addLast(new Page(Screen.valueOf(screens.get(i)), ids.get(i)));
                }
            }
        }
    }

    void start() {
        reload();
        Page page = page();
        if (page != null && page.screen == Screen.DETAIL) fetchDetail(page);
    }

    void save(Bundle state) {
        state.putString("tab", tab.name());
        ArrayList<String> screens = new ArrayList<>();
        ArrayList<String> ids = new ArrayList<>();
        for (Page page : pages) {
            screens.add(page.screen.name());
            ids.add(page.id);
        }
        state.putStringArrayList("screens", screens);
        state.putStringArrayList("pageIds", ids);
    }

    Page page() {
        return pages.peekLast();
    }

    void selectTab(Tab target) {
        if (tab == target && pages.isEmpty()) return;
        tab = target;
        pages.clear();
        detail = null;
        notice = null;
        changed();
    }

    boolean canGoBack() {
        return !pages.isEmpty() || tab != Tab.TODAY;
    }

    void back() {
        if (pages.pollLast() == null) tab = Tab.TODAY;
        detail = null;
        notice = null;
        changed();
    }

    void open(Screen screen) {
        pages.addLast(new Page(screen, null));
        notice = null;
        changed();
    }

    void openDetails(String id) {
        Page page = new Page(Screen.DETAIL, id);
        pages.addLast(page);
        notice = null;
        detail = null;
        fetchDetail(page);
    }

    String selection(Kind kind) {
        return preferences.getString(kind == Kind.ROUTE ? ROUTE_PLAN : WORKOUT_PLAN, null);
    }

    LocalLibrary.Entry selected(Kind kind) {
        String id = selection(kind);
        for (LocalLibrary.Entry entry : entries) {
            if (entry.kind == kind && !entry.archived && entry.id.equals(id)) return entry;
        }
        return null;
    }

    void choose(Kind kind, String id, boolean returnToToday) {
        String preference = kind == Kind.ROUTE ? ROUTE_PLAN : WORKOUT_PLAN;
        preferences.edit().putString(preference, id).apply();
        if (returnToToday) pages.clear();
        notice = new Notice(false, id == null ? R.string.removed_from_plan
                : kind == Kind.ROUTE ? R.string.set_route : R.string.set_workout);
        changed();
    }

    void report(boolean warning, int text, Object... arguments) {
        notice = new Notice(warning, text, arguments);
        changed();
    }

    void reload() {
        loadingLibrary = true;
        libraryFailed = false;
        changed();
        LOCAL_IO.execute(() -> {
            readEntries();
            readSpace();
            MAIN.post(() -> {
                loadingLibrary = false;
                changed();
            });
        });
    }

    void refreshSpace() {
        LOCAL_IO.execute(this::readSpace);
    }

    void resumeIntegrations() {
        foregroundIntervalsSession = this;
        intervalsBusy = intervalsRunning;
        intervalsConfigured = intervals.isConfigured();
        if (deferredIntervalsNotice != null) {
            notice = deferredIntervalsNotice;
            deferredIntervalsNotice = null;
        }
        if (seenIntervalsLibraryRevision != intervalsLibraryRevision) refreshAfterIntervalsImport();
        else changed();
    }

    void pauseIntegrations() {
        if (foregroundIntervalsSession == this) foregroundIntervalsSession = null;
    }

    boolean lowStorage() {
        return availableBytes >= 0 && availableBytes < LOW_STORAGE_BYTES;
    }

    private void readEntries() {
        try {
            List<LocalLibrary.Entry> data = localLibrary().list();
            MAIN.post(() -> {
                entries = data;
                libraryFailed = false;
                changed();
            });
        } catch (IOException | RuntimeException error) {
            MAIN.post(() -> {
                libraryFailed = true;
                changed();
            });
        }
    }

    private void readSpace() {
        try {
            StatFs stats = new StatFs(context.getFilesDir().getAbsolutePath());
            long available = stats.getAvailableBytes();
            long total = stats.getTotalBytes();
            MAIN.post(() -> updateSpace(available, total));
        } catch (IllegalArgumentException ignored) {
            MAIN.post(() -> updateSpace(-1, -1));
        }
    }

    private void updateSpace(long available, long total) {
        boolean wasLow = lowStorage();
        availableBytes = available;
        totalBytes = total;
        Page page = page();
        if ((page != null && page.screen == Screen.STORAGE)
                || (page == null && tab == Tab.TODAY && wasLow != lowStorage())) changed();
    }

    private void fetchDetail(Page page) {
        loadingDetail = true;
        detailFailed = false;
        changed();
        LOCAL_IO.execute(() -> {
            LocalLibrary.Entry entry = null;
            try {
                entry = localLibrary().find(page.id);
            } catch (IOException | RuntimeException ignored) {
                // The detail screen shows an unavailable state if a stored item cannot be read.
            }
            LocalLibrary.Entry result = entry;
            MAIN.post(() -> {
                if (page() != page) return;
                detail = result;
                loadingDetail = false;
                detailFailed = result == null;
                changed();
            });
        });
    }

    void archive(LocalLibrary.Entry entry) {
        if (saving > 0) return;
        saving++;
        notice = null;
        changed();
        LOCAL_IO.execute(() -> {
            try {
                LocalLibrary.Entry updated = localLibrary().setArchived(entry.id, !entry.archived);
                if (updated == null) throw new IOException();
                // Read the next list before publishing the archive action, so both views agree.
                readEntries();
                MAIN.post(() -> {
                    saving--;
                    if (detail != null && updated.id.equals(detail.id)) detail = updated;
                    if (updated.archived && updated.kind != Kind.RIDE
                            && updated.id.equals(selection(updated.kind))) {
                        preferences.edit().remove(updated.kind == Kind.ROUTE ? ROUTE_PLAN : WORKOUT_PLAN).apply();
                    }
                    report(false, updated.archived ? R.string.archived : R.string.restored, updated.title);
                });
            } catch (IOException | RuntimeException error) {
                MAIN.post(() -> {
                    saving--;
                    report(true, R.string.save_error);
                });
            }
        });
    }

    void importFrom(Uri uri, Scope scope) {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null) {
            report(true, R.string.open_document_error);
            return;
        }
        importing++;
        notice = null;
        changed();
        LOCAL_IO.execute(() -> {
            ContentResolver resolver = context.getContentResolver();
            try {
                String name = fileName(resolver, uri);
                InputStream source = resolver.openInputStream(uri);
                if (source == null) throw new IOException();
                LocalLibrary.ImportResult result;
                try {
                    result = localLibrary().importFile(source, name, scope.kind, scope == Scope.TODAY);
                } finally {
                    try {
                        source.close();
                    } catch (IOException | RuntimeException ignored) {
                        // The verified local copy is independent of closing the provider's stream.
                    }
                }
                readEntries();
                readSpace();
                MAIN.post(() -> onImported(result));
            } catch (LocalLibrary.ImportException error) {
                MAIN.post(() -> onImportError(errorText(error, scope)));
            } catch (IOException | RuntimeException error) {
                MAIN.post(() -> onImportError(R.string.read_file_error));
            }
        });
    }

    private void onImported(LocalLibrary.ImportResult result) {
        importing--;
        LocalLibrary.Entry entry = result.entry;
        tab = Tab.forKind(entry.kind);
        pages.clear();
        pages.addLast(new Page(Screen.DETAIL, entry.id));
        detail = entry;
        loadingDetail = false;
        detailFailed = false;
        report(false, result.duplicate ? R.string.duplicate : R.string.imported, entry.title);
    }

    private void onImportError(int text) {
        importing--;
        report(true, text);
    }

    void connectIntervals(String apiKey) {
        runIntervals(() -> {
            intervals.configure(apiKey);
            finishIntervals(false, R.string.intervals_connected_success);
        });
    }

    void disconnectIntervals() {
        if (!intervalsConfigured) return;
        runIntervals(() -> {
            intervals.disconnect();
            finishIntervals(false, R.string.intervals_disconnected_success);
        });
    }

    void importIntervalsWorkouts() {
        if (!intervalsConfigured) return;
        runIntervals(() -> {
            LocalDate today = LocalDate.now();
            List<IntervalsIntegration.Workout> workouts = intervals.workouts(today,
                    today.plusDays(INTERVALS_LOOKAHEAD_DAYS - 1));
            if (workouts.isEmpty()) {
                finishIntervals(false, R.string.intervals_no_workouts);
                return;
            }
            LocalLibrary destination = new LocalLibrary(context);
            int added = 0;
            int skipped = 0;
            int failures = 0;
            int consecutiveFailures = 0;
            try {
                for (IntervalsIntegration.Workout workout : workouts) {
                    try (InputStream source = intervals.download(workout)) {
                        String name = workout.day + " " + FileImport.cleanTitle(workout.title) + ".fit";
                        LocalLibrary.ImportResult result = destination.importFile(source, name, Kind.WORKOUT, false);
                        if (result.duplicate) skipped++;
                        else added++;
                        consecutiveFailures = 0;
                    } catch (IntervalsIntegration.WorkoutUnavailableException unavailable) {
                        skipped++;
                        consecutiveFailures = 0;
                    } catch (IntervalsIntegration.AuthenticationException expired) {
                        throw expired;
                    } catch (IntervalsIntegration.RateLimitException limited) {
                        finishIntervals(true, R.string.intervals_import_paused, added);
                        return;
                    } catch (IOException error) {
                        failures++;
                        if (++consecutiveFailures >= MAX_CONSECUTIVE_DOWNLOAD_ERRORS) {
                            finishIntervals(true, R.string.intervals_import_paused, added);
                            return;
                        }
                    }
                }
            } finally {
                if (added > 0) MAIN.post(UiSession::intervalsLibraryChanged);
            }
            finishIntervals(failures > 0, R.string.intervals_imported, added, skipped, failures);
        });
    }

    private void runIntervals(IntervalsAction action) {
        if (intervalsRunning) return;
        intervalsRunning = true;
        intervalsBusy = true;
        notice = null;
        changed();
        INTEGRATION_IO.execute(() -> {
            try {
                action.run();
            } catch (IntervalsIntegration.AuthenticationException error) {
                finishIntervals(true, R.string.intervals_auth_error);
            } catch (IntervalsIntegration.RateLimitException limited) {
                finishIntervals(true, R.string.intervals_rate_limit);
            } catch (IOException | RuntimeException error) {
                finishIntervals(true, R.string.intervals_request_error);
            }
        });
    }

    private static void finishIntervals(boolean warning, int message, Object... arguments) {
        MAIN.post(() -> {
            intervalsRunning = false;
            UiSession current = foregroundIntervalsSession;
            if (current != null) {
                current.intervalsBusy = false;
                current.intervalsConfigured = current.intervals.isConfigured();
                current.report(warning, message, arguments);
            } else {
                deferredIntervalsNotice = new Notice(warning, message, arguments);
            }
        });
    }

    private static void intervalsLibraryChanged() {
        intervalsLibraryRevision++;
        UiSession current = foregroundIntervalsSession;
        if (current != null) current.refreshAfterIntervalsImport();
    }

    private void refreshAfterIntervalsImport() {
        seenIntervalsLibraryRevision = intervalsLibraryRevision;
        reload();
    }

    private interface IntervalsAction {
        void run() throws IOException;
    }

    private static int errorText(LocalLibrary.ImportException failure, Scope scope) {
        switch (failure.reason) {
            case EMPTY: return R.string.import_empty;
            case TOO_LARGE: return R.string.import_too_large;
            case UNSUPPORTED_FORMAT: return scope == Scope.TODAY ? R.string.import_today_kind : R.string.import_unsupported;
            case MALFORMED_FILE: return R.string.import_malformed;
            case WRONG_KIND: return R.string.import_wrong_kind;
        }
        return R.string.read_file_error;
    }

    private String fileName(ContentResolver resolver, Uri uri) {
        String name = null;
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) name = cursor.getString(column);
            }
        } catch (RuntimeException ignored) {
            // Some share providers expose the stream without a queryable display name.
        }
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) name = "import";
        if (hasImportExtension(name)) return name;
        String extension = null;
        try {
            extension = mimeExtension(resolver.getType(uri));
        } catch (RuntimeException ignored) {
            // FIT and GPX can be recognized by content even without provider metadata.
        }
        return extension == null ? name : name + extension;
    }

    // Called only on the disk executor because Android may create the private directory here.
    private LocalLibrary localLibrary() {
        if (library == null) library = new LocalLibrary(context);
        return library;
    }

    private static boolean hasImportExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".fit") || lower.endsWith(".gpx") || lower.endsWith(".zwo")
                || lower.endsWith(".erg") || lower.endsWith(".mrc");
    }

    private static String mimeExtension(String mime) {
        if (mime == null) return null;
        switch (mime.toLowerCase(Locale.ROOT)) {
            case "application/gpx+xml":
            case "application/gpx": return ".gpx";
            case "application/vnd.ant.fit":
            case "application/fit":
            case "application/x-fit": return ".fit";
            case "application/x-zwo": return ".zwo";
            case "application/x-erg": return ".erg";
            case "application/x-mrc": return ".mrc";
            default: return null;
        }
    }

    private void changed() {
        if (onChange != null) onChange.run();
    }
}
