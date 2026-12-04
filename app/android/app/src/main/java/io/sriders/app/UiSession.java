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
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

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
        PICK_ROUTE(R.string.choose_route), PICK_WORKOUT(R.string.choose_workout),
        MANAGE_ROUTES(R.string.route_manage_title), MANAGE_WORKOUTS(R.string.workout_manage_title), DETAIL(0);

        final int label;

        Screen(int label) {
            this.label = label;
        }
    }

    enum RouteCleanup {
        ARCHIVE(R.string.route_bulk_archived), RESTORE(R.string.route_bulk_restored),
        DELETE(R.string.route_bulk_deleted);

        final int result;

        RouteCleanup(int result) {
            this.result = result;
        }
    }

    enum Scope {
        TODAY(null), ROUTES(Kind.ROUTE), WORKOUTS(Kind.WORKOUT), RIDES(Kind.RIDE), INBOUND(null);

        final Kind kind;

        Scope(Kind kind) {
            this.kind = kind;
        }

        static Scope forKind(Kind kind) {
            switch (kind) {
                case ROUTE: return ROUTES;
                case WORKOUT: return WORKOUTS;
                case RIDE: return RIDES;
            }
            throw new IllegalArgumentException();
        }
    }

    static final class Page {
        final Screen screen;
        final String id;
        final long eventId;

        Page(Screen screen, String id) {
            this(screen, id, 0);
        }

        Page(Screen screen, String id, long eventId) {
            this.screen = screen;
            this.id = id;
            this.eventId = eventId;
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
    static final int INTERVALS_LOOKAHEAD_DAYS = 14;
    static final int INTERVALS_HISTORY_DAYS = 30;
    private static final int MAX_CONSECUTIVE_DOWNLOAD_ERRORS = 3;
    private static final long AUTO_IMPORT_INTERVAL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService LOCAL_IO = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "sriders-library"));
    private static final ExecutorService INTEGRATION_IO = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "sriders-integrations"));
    private static final ExecutorService STRAVA_IO = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "sriders-strava"));

    // The request can outlive an Activity. Only the foreground session receives its result.
    private static UiSession foregroundIntervalsSession;
    private static boolean intervalsRunning;
    private static boolean stravaRunning;
    private static volatile StravaIntegration.Authorization stravaAuthorization;
    private static long nextIntervalsAutoAttempt;
    private static long nextStravaAutoAttempt;
    private static int integrationLibraryRevision;
    private static Notice deferredIntegrationNotice;
    private static String pendingStravaRouteId;
    private final Runnable refreshIntegrations = this::refreshConnectedIntegrations;

    final SharedPreferences preferences;
    final ArrayDeque<Page> pages = new ArrayDeque<>();
    Tab tab = Tab.TODAY;
    List<LocalLibrary.Entry> entries = Collections.emptyList();
    List<LocalLibrary.ScheduledWorkout> schedule = Collections.emptyList();
    private Map<String, LocalLibrary.Entry> entriesById = Collections.emptyMap();
    private Set<String> s510LibraryState = Collections.emptySet();
    private final Map<String, WorkoutProfile> workoutProfiles = new HashMap<>();
    private final Set<String> loadingWorkoutProfiles = new HashSet<>();
    private final Set<String> routeCleanupSelection = new HashSet<>();
    boolean managingArchivedRoutes;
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
    boolean stravaConfigured;
    boolean stravaBusy;
    Notice notice;
    Runnable onChange;

    private final Context context;
    private final IntervalsIntegration intervals;
    private final StravaIntegration strava;
    private int seenIntegrationLibraryRevision = integrationLibraryRevision;
    private LocalLibrary library;

    UiSession(Context appContext, Bundle state) {
        context = appContext;
        preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        intervals = new IntervalsIntegration(appContext);
        strava = new StravaIntegration(appContext);
        intervalsConfigured = intervals.isConfigured();
        intervalsBusy = intervalsRunning;
        stravaConfigured = strava.isConfigured();
        stravaBusy = stravaRunning;
        if (state != null) {
            tab = Tab.valueOf(state.getString("tab", Tab.TODAY.name()));
            managingArchivedRoutes = state.getBoolean("managingArchivedRoutes");
            ArrayList<String> screens = state.getStringArrayList("screens");
            ArrayList<String> ids = state.getStringArrayList("pageIds");
            long[] eventIds = state.getLongArray("pageEventIds");
            if (screens != null && ids != null && screens.size() == ids.size()) {
                for (int i = 0; i < screens.size(); i++) {
                    long eventId = eventIds == null || i >= eventIds.length ? 0 : eventIds[i];
                    pages.addLast(new Page(Screen.valueOf(screens.get(i)), ids.get(i), eventId));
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
        state.putBoolean("managingArchivedRoutes", managingArchivedRoutes);
        ArrayList<String> screens = new ArrayList<>();
        ArrayList<String> ids = new ArrayList<>();
        long[] eventIds = new long[pages.size()];
        for (Page page : pages) {
            eventIds[screens.size()] = page.eventId;
            screens.add(page.screen.name());
            ids.add(page.id);
        }
        state.putStringArrayList("screens", screens);
        state.putStringArrayList("pageIds", ids);
        state.putLongArray("pageEventIds", eventIds);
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

    void openCleanup(Kind kind) {
        routeCleanupSelection.clear();
        managingArchivedRoutes = false;
        for (LocalLibrary.Entry entry : entries) {
            if (entry.kind != kind) continue;
            managingArchivedRoutes = entry.archived;
            if (!entry.archived) break;
        }
        open(kind == Kind.ROUTE ? Screen.MANAGE_ROUTES : Screen.MANAGE_WORKOUTS);
    }

    void manageArchivedRoutes(boolean archived) {
        if (saving > 0 || managingArchivedRoutes == archived) return;
        managingArchivedRoutes = archived;
        routeCleanupSelection.clear();
        notice = null;
        changed();
    }

    Set<String> selectedCleanupFiles(Kind kind) {
        Set<String> selected = new HashSet<>();
        for (String id : routeCleanupSelection) {
            LocalLibrary.Entry entry = entry(id);
            if (entry != null && entry.kind == kind && entry.archived == managingArchivedRoutes) selected.add(id);
        }
        return selected;
    }

    void toggleCleanupRoute(String id) {
        if (saving > 0) return;
        if (!routeCleanupSelection.add(id)) routeCleanupSelection.remove(id);
        changed();
    }

    void selectCleanupFiles(Kind kind, boolean all) {
        if (saving > 0) return;
        routeCleanupSelection.clear();
        if (all) {
            for (LocalLibrary.Entry entry : entries) {
                if (entry.kind == kind && entry.archived == managingArchivedRoutes) {
                    routeCleanupSelection.add(entry.id);
                }
            }
        }
        changed();
    }

    void cleanPlannedFiles(Kind kind, RouteCleanup operation, Set<String> selected) {
        Page requestPage = page();
        if (kind != Kind.ROUTE && kind != Kind.WORKOUT) return;
        Screen manage = kind == Kind.ROUTE ? Screen.MANAGE_ROUTES : Screen.MANAGE_WORKOUTS;
        if (requestPage == null || requestPage.screen != manage || saving > 0 || selected.isEmpty()) return;
        saving++;
        notice = null;
        changed();
        Set<String> ids = new HashSet<>(selected);
        LOCAL_IO.execute(() -> {
            Set<String> completed = new HashSet<>();
            for (String id : ids) {
                try {
                    if (operation == RouteCleanup.DELETE) localLibrary().deletePlannedFile(id, kind);
                    else localLibrary().setPlannedFileArchived(id, operation == RouteCleanup.ARCHIVE, kind);
                    completed.add(id);
                } catch (IOException | RuntimeException ignored) {
                    // Finish the other selected routes and keep this one selected for retry.
                }
            }
            readEntries();
            if (operation == RouteCleanup.DELETE) readSpace();
            MAIN.post(() -> {
                saving--;
                if (operation != RouteCleanup.RESTORE && completed.contains(selection(kind))) {
                    preferences.edit().remove(kind == Kind.ROUTE ? ROUTE_PLAN : WORKOUT_PLAN).apply();
                }
                if (page() == requestPage) {
                    routeCleanupSelection.removeAll(completed);
                    if (completed.size() == ids.size()) report(false, operation.result, completed.size());
                    else report(true, R.string.route_bulk_partial, completed.size(), ids.size());
                } else changed();
            });
        });
    }

    void showIntegrations() {
        Page current = page();
        if (tab == Tab.SETTINGS && current != null && current.screen == Screen.INTEGRATIONS) return;
        tab = Tab.SETTINGS;
        pages.clear();
        pages.addLast(new Page(Screen.INTEGRATIONS, null));
        detail = null;
        changed();
    }

    void openDetails(String id) {
        openDetails(id, 0);
    }

    void openScheduled(LocalLibrary.ScheduledWorkout workout) {
        openDetails(workout.entryId, workout.eventId);
    }

    private void openDetails(String id, long eventId) {
        Page page = new Page(Screen.DETAIL, id, eventId);
        pages.addLast(page);
        notice = null;
        detail = null;
        fetchDetail(page);
    }

    LocalLibrary.Entry entry(String id) {
        return entriesById.get(id);
    }

    WorkoutProfile workoutProfile(LocalLibrary.Entry entry) {
        WorkoutProfile cached = workoutProfiles.get(entry.id);
        if (cached != null) return cached;
        if (loadingWorkoutProfiles.add(entry.id)) {
            LOCAL_IO.execute(() -> {
                WorkoutProfile profile = WorkoutProfile.EMPTY;
                try {
                    File file = localLibrary().originalFile(entry.id);
                    if (file != null) profile = FileImport.workoutProfile(file.toPath(), entry.sizeBytes, entry.displayName);
                } catch (IOException | RuntimeException ignored) {
                    // The stored details still work when a profile cannot be drawn.
                }
                WorkoutProfile result = profile;
                MAIN.post(() -> {
                    workoutProfiles.put(entry.id, result);
                    loadingWorkoutProfiles.remove(entry.id);
                    if ((page() == null && tab == Tab.TODAY) || (detail != null && detail.id.equals(entry.id))) changed();
                });
            });
        }
        return null;
    }

    LocalLibrary.ScheduledWorkout detailSchedule() {
        Page page = page();
        if (page == null || page.eventId == 0) return null;
        for (LocalLibrary.ScheduledWorkout workout : schedule) {
            if (workout.eventId == page.eventId && workout.entryId.equals(page.id)) return workout;
        }
        return null;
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
        stravaBusy = stravaRunning;
        stravaConfigured = strava.isConfigured();
        if (deferredIntegrationNotice != null) {
            notice = deferredIntegrationNotice;
            deferredIntegrationNotice = null;
        }
        if (seenIntegrationLibraryRevision != integrationLibraryRevision) refreshAfterIntegrationImport();
        else changed();
        refreshConnectedIntegrations();
    }

    private void refreshConnectedIntegrations() {
        MAIN.removeCallbacks(refreshIntegrations);
        if (foregroundIntervalsSession != this) return;
        long now = SystemClock.elapsedRealtime();
        if (intervalsConfigured && !intervalsRunning && now >= nextIntervalsAutoAttempt) {
            importIntervalsWorkouts(true);
        }
        if (stravaConfigured && !stravaRunning) {
            if (pendingStravaRouteId != null) {
                String routeId = pendingStravaRouteId;
                pendingStravaRouteId = null;
                importOneStravaRoute(routeId);
            } else if (now >= nextStravaAutoAttempt) {
                importStravaRoutes(true);
            }
        }
        MAIN.postDelayed(refreshIntegrations, AUTO_IMPORT_INTERVAL_MS);
    }

    void pauseIntegrations() {
        MAIN.removeCallbacks(refreshIntegrations);
        if (foregroundIntervalsSession == this) foregroundIntervalsSession = null;
    }

    boolean lowStorage() {
        return availableBytes >= 0 && availableBytes < LOW_STORAGE_BYTES;
    }

    private void readEntries() {
        try {
            // Reading the calendar records the source on workouts imported by older builds.
            List<LocalLibrary.ScheduledWorkout> calendar = localLibrary().scheduledWorkouts();
            List<LocalLibrary.Entry> data = localLibrary().list();
            Map<String, LocalLibrary.Entry> index = new HashMap<>();
            Set<String> mirrorState = new HashSet<>();
            for (LocalLibrary.Entry entry : data) {
                index.put(entry.id, entry);
                if (entry.kind != Kind.RIDE) mirrorState.add(entry.id + ":" + entry.archived);
            }
            for (LocalLibrary.ScheduledWorkout workout : calendar) mirrorState.add(workout.entryId + ":" + workout.day);
            MAIN.post(() -> {
                entries = data;
                schedule = calendar;
                entriesById = index;
                libraryFailed = false;
                if (!mirrorState.equals(s510LibraryState)) {
                    s510LibraryState = mirrorState;
                    S510SyncController.libraryChanged();
                }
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
            MAIN.post(() -> {
                UiSession current = foregroundIntervalsSession;
                if (current != null) current.importIntervalsWorkouts(true);
            });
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
        importIntervalsWorkouts(false);
    }

    private void importIntervalsWorkouts(boolean automatic) {
        if (!intervalsConfigured) return;
        nextIntervalsAutoAttempt = SystemClock.elapsedRealtime() + AUTO_IMPORT_INTERVAL_MS;
        runIntervals(() -> {
            LocalDate today = LocalDate.now();
            LocalDate lastDay = today.plusDays(INTERVALS_LOOKAHEAD_DAYS - 1);
            List<IntervalsIntegration.Workout> workouts = intervals.workouts(today, lastDay);
            LocalLibrary destination = new LocalLibrary(context);
            Set<Long> listed = new HashSet<>();
            for (IntervalsIntegration.Workout workout : workouts) listed.add(workout.id);
            boolean libraryChanged = destination.reconcileScheduledWorkouts(today, lastDay, listed);
            if (workouts.isEmpty()) {
                if (libraryChanged) MAIN.post(UiSession::integrationLibraryChanged);
                finishIntervals(false, automatic ? 0 : R.string.intervals_no_workouts);
                return;
            }
            int added = 0;
            int skipped = 0;
            int failures = 0;
            int consecutiveFailures = 0;
            Map<Long, LocalLibrary.ScheduledWorkout> prior = new HashMap<>();
            for (LocalLibrary.ScheduledWorkout event : destination.scheduledWorkouts(true)) prior.put(event.eventId, event);
            try {
                for (IntervalsIntegration.Workout workout : workouts) {
                    LocalLibrary.ScheduledWorkout previous = prior.get(workout.id);
                    if (previous != null && (!previous.day.equals(workout.day) || !previous.title.equals(workout.title))) {
                        destination.recordScheduledWorkout(workout.id, workout.day, workout.title, previous.entryId);
                        libraryChanged = true;
                    }
                    try (InputStream source = intervals.download(workout)) {
                        String name = workout.day + " " + FileImport.cleanTitle(workout.title) + ".fit";
                        LocalLibrary.ImportResult result = destination.importIntervalsWorkout(source, name);
                        if (result == null) skipped++;
                        else {
                            if (result.duplicate) skipped++;
                            else added++;
                            if (previous == null || !previous.day.equals(workout.day)
                                    || !previous.title.equals(workout.title) || !previous.entryId.equals(result.entry.id)) {
                                destination.recordScheduledWorkout(workout.id, workout.day, workout.title, result.entry.id);
                                libraryChanged = true;
                            }
                        }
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
                if (libraryChanged) MAIN.post(UiSession::integrationLibraryChanged);
            }
            finishIntervals(failures > 0, automatic && failures == 0 ? 0 : R.string.intervals_imported,
                    added, skipped, failures);
        });
    }

    void importIntervalsRides() {
        if (!intervalsConfigured) return;
        runIntervals(() -> {
            LocalDate today = LocalDate.now();
            List<IntervalsIntegration.Ride> rides = intervals.rides(today.minusDays(INTERVALS_HISTORY_DAYS - 1), today);
            LocalLibrary destination = new LocalLibrary(context);
            Set<String> importedIds = new HashSet<>();
            for (LocalLibrary.Entry entry : destination.list()) {
                if (entry.intervalsRideId != null) importedIds.add(entry.intervalsRideId);
            }
            int added = 0;
            int skipped = 0;
            int failures = 0;
            int consecutiveFailures = 0;
            boolean libraryChanged = false;
            try {
                for (IntervalsIntegration.Ride ride : rides) {
                    if (importedIds.contains(ride.id)) {
                        skipped++;
                        continue;
                    }
                    try (InputStream source = intervals.downloadRide(ride)) {
                        LocalLibrary.ImportResult result = destination.importIntervalsRide(source, ride);
                        if (result.duplicate) skipped++;
                        else added++;
                        libraryChanged = true;
                        consecutiveFailures = 0;
                    } catch (IntervalsIntegration.RideUnavailableException unavailable) {
                        skipped++;
                        consecutiveFailures = 0;
                    } catch (IntervalsIntegration.AuthenticationException expired) {
                        throw expired;
                    } catch (IntervalsIntegration.RateLimitException limited) {
                        finishIntervals(true, R.string.history_import_paused, added);
                        return;
                    } catch (IOException error) {
                        failures++;
                        if (++consecutiveFailures >= MAX_CONSECUTIVE_DOWNLOAD_ERRORS) {
                            finishIntervals(true, R.string.history_import_paused, added);
                            return;
                        }
                    }
                }
            } finally {
                if (libraryChanged) MAIN.post(UiSession::integrationLibraryChanged);
            }
            finishIntervals(failures > 0, rides.isEmpty() ? R.string.history_empty : R.string.intervals_imported,
                    added, skipped, failures);
        });
    }

    void connectStrava(String clientId, String clientSecret, Predicate<String> openBrowser) {
        runStrava(() -> {
            try (StravaIntegration.Authorization authorization = strava.beginAuthorization(clientId, clientSecret)) {
                stravaAuthorization = authorization;
                MAIN.post(() -> {
                    UiSession current = foregroundIntervalsSession;
                    if (current != null) current.changed();
                    if (!openBrowser.test(authorization.browserUrl)) authorization.close();
                });
                strava.finishAuthorization(authorization);
            } finally {
                stravaAuthorization = null;
            }
            finishStrava(false, R.string.strava_connected_success);
            MAIN.post(() -> {
                UiSession current = foregroundIntervalsSession;
                if (current != null && !stravaRunning) current.importStravaRoutes(false);
            });
        });
    }

    boolean canCancelStravaLogin() {
        return stravaAuthorization != null;
    }

    void cancelStravaLogin() {
        StravaIntegration.Authorization authorization = stravaAuthorization;
        if (authorization != null) authorization.close();
    }

    void disconnectStrava() {
        if (!stravaConfigured) return;
        runStrava(() -> {
            strava.disconnect();
            finishStrava(false, R.string.strava_disconnected_success);
        });
    }

    void importStravaLink(String link) {
        final String routeId;
        try {
            routeId = StravaIntegration.routeIdFromUrl(link);
        } catch (IOException error) {
            report(true, R.string.strava_route_invalid);
            return;
        }
        if (!stravaConfigured) {
            pendingStravaRouteId = routeId;
            selectTab(Tab.SETTINGS);
            open(Screen.INTEGRATIONS);
            report(false, R.string.strava_connect_for_link);
            return;
        }
        importOneStravaRoute(routeId);
    }

    private void importOneStravaRoute(String routeId) {
        if (stravaRunning) {
            pendingStravaRouteId = routeId;
            return;
        }
        runStrava(() -> {
            LocalLibrary destination = new LocalLibrary(context);
            for (LocalLibrary.Entry entry : destination.list()) {
                if (entry.stravaRouteIds.contains(routeId)) {
                    if (entry.archived) {
                        destination.setRouteArchived(entry.id, false);
                        MAIN.post(UiSession::integrationLibraryChanged);
                    }
                    finishStravaWithRoute(entry.id, true);
                    return;
                }
            }
            try (InputStream source = strava.download(routeId)) {
                LocalLibrary.ImportResult imported = destination.importStravaRoute(source,
                        "Strava " + routeId + ".gpx", routeId);
                MAIN.post(UiSession::integrationLibraryChanged);
                finishStravaWithRoute(imported.entry.id, imported.duplicate);
            }
        });
    }

    void importStravaRoutes() {
        importStravaRoutes(false);
    }

    private void importStravaRoutes(boolean automatic) {
        if (!stravaConfigured) return;
        nextStravaAutoAttempt = SystemClock.elapsedRealtime() + AUTO_IMPORT_INTERVAL_MS;
        runStrava(() -> {
            List<StravaIntegration.Route> routes = strava.routes();
            LocalLibrary destination = new LocalLibrary(context);
            Set<String> importedIds = new HashSet<>();
            for (LocalLibrary.Entry entry : destination.list()) {
                importedIds.addAll(entry.stravaRouteIds);
            }
            int added = 0;
            int kept = 0;
            int excluded = 0;
            int errors = 0;
            int consecutiveFailures = 0;
            boolean libraryChanged = false;
            try {
                for (int i = routes.size() - 1; i >= 0; i--) {
                    StravaIntegration.Route route = routes.get(i);
                    if (!importedIds.add(route.id)) {
                        kept++;
                        continue;
                    }
                    if (destination.stravaRouteExcluded(route.id)) {
                        excluded++;
                        continue;
                    }
                    try (InputStream source = strava.download(route.id)) {
                        String name = FileImport.cleanTitle(route.name);
                        LocalLibrary.ImportResult result = destination.syncStravaRoute(source,
                                (name.isEmpty() ? "Strava " + route.id : name) + ".gpx", route.id);
                        if (result == null) excluded++;
                        else {
                            if (result.duplicate) kept++;
                            else added++;
                            libraryChanged = true;
                        }
                        consecutiveFailures = 0;
                    } catch (StravaIntegration.AuthenticationException expired) {
                        throw expired;
                    } catch (StravaIntegration.RateLimitException limited) {
                        finishStrava(true, R.string.strava_import_paused, added);
                        return;
                    } catch (StravaIntegration.RouteUnavailableException unavailable) {
                        errors++;
                        consecutiveFailures = 0;
                    } catch (IOException error) {
                        errors++;
                        if (++consecutiveFailures >= MAX_CONSECUTIVE_DOWNLOAD_ERRORS) {
                            finishStrava(true, R.string.strava_import_paused, added);
                            return;
                        }
                    }
                }
            } finally {
                if (libraryChanged) MAIN.post(UiSession::integrationLibraryChanged);
            }
            finishStrava(errors > 0, automatic && added == 0 && errors == 0 ? 0
                    : routes.isEmpty() ? R.string.strava_empty
                    : excluded > 0 ? R.string.strava_sync_with_excluded : R.string.strava_imported,
                    added, kept, errors, excluded);
        });
    }

    private void runStrava(IntegrationAction action) {
        if (stravaRunning) return;
        stravaRunning = true;
        stravaBusy = true;
        changed();
        STRAVA_IO.execute(() -> {
            try {
                action.run();
            } catch (StravaIntegration.AuthorizationFailure error) {
                Log.w("SRidersStrava", "Authorization step=" + error.step + " http=" + error.httpStatus()
                        + " kind=" + error.getCause().getClass().getSimpleName());
                int message = switch (error.step) {
                    case CALLBACK -> R.string.strava_callback_error;
                    case TOKEN_EXCHANGE -> R.string.strava_token_error;
                    case ATHLETE -> R.string.strava_profile_error;
                    case LOCAL_STORAGE -> R.string.strava_storage_error;
                };
                finishStrava(true, message);
            } catch (StravaIntegration.AuthorizationDeniedException error) {
                Log.w("SRidersStrava", "Authorization did not complete before cancellation or timeout.");
                finishStrava(true, R.string.strava_authorization_denied);
            } catch (StravaIntegration.AuthenticationException error) {
                Log.w("SRidersStrava", "Strava authentication rejected.");
                finishStrava(true, R.string.strava_auth_error);
            } catch (StravaIntegration.RateLimitException limited) {
                finishStrava(true, R.string.strava_rate_limit);
            } catch (StravaIntegration.RouteUnavailableException unavailable) {
                finishStrava(true, R.string.strava_route_unavailable);
            } catch (IOException | RuntimeException error) {
                finishStrava(true, R.string.strava_request_error);
            }
        });
    }

    private void finishStravaWithRoute(String entryId, boolean duplicate) {
        finishStrava(false, duplicate ? R.string.strava_route_exists : R.string.strava_route_imported);
        MAIN.post(() -> {
            UiSession current = foregroundIntervalsSession;
            if (current != null) {
                current.selectTab(Tab.ROUTES);
                current.openDetails(entryId);
            }
        });
    }

    private static void finishStrava(boolean warning, int message, Object... args) {
        MAIN.post(() -> {
            stravaRunning = false;
            UiSession current = foregroundIntervalsSession;
            if (current != null) {
                current.stravaBusy = false;
                current.stravaConfigured = current.strava.isConfigured();
            }
            deliverIntegrationResult(current, warning, message, args);
            if (!warning && current != null && pendingStravaRouteId != null && current.stravaConfigured) {
                String routeId = pendingStravaRouteId;
                pendingStravaRouteId = null;
                current.importOneStravaRoute(routeId);
            }
        });
    }

    private void runIntervals(IntegrationAction action) {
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
            }
            deliverIntegrationResult(current, warning, message, arguments);
        });
    }

    private static void deliverIntegrationResult(UiSession current, boolean warning, int message, Object... arguments) {
        if (current != null) {
            if (message == 0) current.changed();
            else current.report(warning, message, arguments);
        } else if (message != 0) {
            deferredIntegrationNotice = new Notice(warning, message, arguments);
        }
    }

    private static void integrationLibraryChanged() {
        integrationLibraryRevision++;
        S510SyncController.libraryChanged();
        UiSession current = foregroundIntervalsSession;
        if (current != null) current.refreshAfterIntegrationImport();
    }

    private void refreshAfterIntegrationImport() {
        seenIntegrationLibraryRevision = integrationLibraryRevision;
        reload();
    }

    private interface IntegrationAction {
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
