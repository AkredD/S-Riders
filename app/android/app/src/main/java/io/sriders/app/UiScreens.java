package io.sriders.app;

import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static io.sriders.app.LocalLibrary.Entry;
import static io.sriders.app.LocalLibrary.Kind;
import static io.sriders.app.LocalLibrary.ScheduledWorkout;
import static io.sriders.app.LocalLibrary.WorkoutStep;
import static io.sriders.app.UiSession.Page;
import static io.sriders.app.UiSession.RouteCleanup;
import static io.sriders.app.UiSession.Screen;
import static io.sriders.app.UiSession.Scope;
import static io.sriders.app.UiSession.Tab;

/** Presentation of the local library and app preferences. */
final class UiScreens {
    private final MainActivity activity;
    private final UiSession session;
    private final Ui ui;
    private final Locale locale;
    private final boolean spacious;

    UiScreens(MainActivity activity, UiSession session, Ui ui) {
        this.activity = activity;
        this.session = session;
        this.ui = ui;
        locale = activity.getResources().getConfiguration().getLocales().get(0);
        spacious = activity.getResources().getConfiguration().screenWidthDp >= 360
                && activity.getResources().getConfiguration().fontScale <= 1.3f;
    }

    CharSequence paneTitle() {
        Page page = session.page();
        if (page == null) return text(session.tab.label);
        if (page.screen == Screen.DETAIL) {
            ScheduledWorkout scheduled = session.detailSchedule();
            if (scheduled != null && !scheduled.title.isEmpty()) return scheduled.title;
            return session.detail == null ? text(session.tab.label) : session.detail.title;
        }
        return text(page.screen.label);
    }

    void render(LinearLayout content) {
        Page page = session.page();
        if (page == null) {
            switch (session.tab) {
                case TODAY: today(content); return;
                case SETTINGS: settings(content); return;
                default: library(content, session.tab); return;
            }
        }
        backLink(content);
        if (page.screen == Screen.DETAIL) {
            details(content);
            return;
        }
        title(content, text(page.screen.label));
        status(content);
        switch (page.screen) {
            case ARCHIVE: archive(content); break;
            case STORAGE: storage(content); break;
            case DEVICES: devices(content); break;
            case INTEGRATIONS: integrations(content); break;
            case ABOUT: about(content); break;
            case PICK_ROUTE: planPicker(content, Kind.ROUTE); break;
            case PICK_WORKOUT: planPicker(content, Kind.WORKOUT); break;
            case MANAGE_ROUTES: managePlannedFiles(content, Kind.ROUTE); break;
            case MANAGE_WORKOUTS: managePlannedFiles(content, Kind.WORKOUT); break;
            default: break;
        }
    }

    private void today(LinearLayout content) {
        LinearLayout heading = spacious ? ui.row() : ui.column();
        heading.setGravity(Gravity.BOTTOM);
        heading.addView(ui.heading(text(R.string.tab_today), 36), new LinearLayout.LayoutParams(
                spacious ? 0 : -1, -2, spacious ? 1 : 0));
        TextView date = ui.label(date(System.currentTimeMillis(), "EEE MMM d"), 14, ui.muted, false);
        if (spacious) date.setPadding(ui.dp(8), 0, 0, ui.dp(4));
        heading.addView(date, new LinearLayout.LayoutParams(-2, -2));
        content.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 9);
        ui.divider(content);
        ui.gap(content, 16);
        status(content);
        if (session.lowStorage()) {
            ui.entry(content, text(R.string.storage_low), text(R.string.storage), Ui.Icon.STORAGE, false,
                    () -> session.open(Screen.STORAGE));
            ui.gap(content, 14);
        }
        if (activity.deviceLibrary().storageFull()) {
            ui.entry(content, text(R.string.s510_full), text(R.string.route_manage_title), Ui.Icon.STORAGE, false,
                    () -> session.open(Screen.MANAGE_ROUTES));
            ui.gap(content, 14);
        }

        LocalDate today = LocalDate.now();
        boolean hasPlannedWorkouts = todayWorkouts(content, today);
        todayRides(content, today);

        section(content, R.string.ride_plan);
        LinearLayout plan = ui.panel();
        plan.setPadding(ui.dp(14), ui.dp(1), ui.dp(14), ui.dp(1));
        planRow(plan, Kind.ROUTE, R.string.route, Ui.Icon.ROUTES, Screen.PICK_ROUTE);
        if (hasPlannedWorkouts) {
            ui.entry(plan, text(R.string.choose_workout), null, Ui.Icon.WORKOUTS, false,
                    () -> session.open(Screen.PICK_WORKOUT));
        } else {
            planRow(plan, Kind.WORKOUT, R.string.workout, Ui.Icon.WORKOUTS, Screen.PICK_WORKOUT);
        }
        ui.entry(plan, text(R.string.s510_sync), null, Ui.Icon.DEVICES, false, activity::openS510);
        ui.entry(plan, text(R.string.import_action), text(R.string.import_choices), Ui.Icon.STORAGE,
                false, () -> activity.chooseImportSource(Scope.TODAY));
        plan.removeViewAt(plan.getChildCount() - 1);
        content.addView(plan, new LinearLayout.LayoutParams(-1, -2));
    }

    private boolean todayWorkouts(LinearLayout content, LocalDate today) {
        Entry selectedWorkout = session.selected(Kind.WORKOUT);
        LinearLayout planned = ui.panel();
        planned.setPadding(ui.dp(14), ui.dp(1), ui.dp(14), ui.dp(1));
        boolean selectedOnCalendar = false;
        for (ScheduledWorkout workout : session.schedule) {
            Entry entry = session.entry(workout.entryId);
            if (!workout.day.equals(today) || entry == null || entry.archived) continue;
            plannedWorkout(planned, scheduledTitle(workout, entry), entry, summary(entry, scheduledSource(workout)),
                    () -> session.openScheduled(workout));
            if (selectedWorkout != null && selectedWorkout.id.equals(entry.id)) selectedOnCalendar = true;
        }
        if (selectedWorkout != null && !selectedOnCalendar) {
            plannedWorkout(planned, selectedWorkout.title, selectedWorkout, summary(selectedWorkout),
                    () -> session.openDetails(selectedWorkout.id));
        }
        if (planned.getChildCount() == 0) return false;
        addTodaySection(content, planned, R.string.today_planned_workouts);
        return true;
    }

    private void plannedWorkout(LinearLayout panel, String title, Entry entry, String metadata, Runnable click) {
        WorkoutProfile profile = session.workoutProfile(entry);
        View chart = profile == null || profile.intervals.isEmpty() ? null : new WorkoutProfileView(ui, profile, true);
        if (chart != null && !profile.complete) metadata += " · " + text(R.string.workout_profile_partial);
        View row = ui.entryView(title, metadata, Ui.Icon.WORKOUTS, false, chart, click);
        panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
        ui.divider(panel);
    }

    private void todayRides(LinearLayout content, LocalDate today) {
        List<Entry> rides = items(Kind.RIDE, false);
        rides.removeIf(entry -> !today.equals(recordedDay(entry)));
        if (rides.isEmpty()) return;
        rides.sort(Comparator.comparingLong((Entry entry) -> entry.activityAtMillis).reversed());
        LinearLayout completed = ui.panel();
        completed.setPadding(ui.dp(14), ui.dp(1), ui.dp(14), ui.dp(1));
        for (Entry ride : rides) {
            StringBuilder facts = new StringBuilder();
            if (Double.isFinite(ride.distanceMeters)) appendDetail(facts, kilometers(ride.distanceMeters));
            if (ride.durationSeconds >= 0) appendDetail(facts, duration(ride.durationSeconds));
            ui.entry(completed, ride.title, facts.length() == 0 ? null : facts, Ui.Icon.RIDES, false,
                    () -> session.openDetails(ride.id));
        }
        addTodaySection(content, completed, R.string.today_completed_rides);
    }

    private void addTodaySection(LinearLayout content, LinearLayout panel, int heading) {
        section(content, heading);
        panel.removeViewAt(panel.getChildCount() - 1);
        content.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 16);
    }

    private void planRow(LinearLayout parent, Kind kind, int label, Ui.Icon icon, Screen picker) {
        Entry current = session.selected(kind);
        ui.entry(parent, text(label), current == null ? text(R.string.none_selected) : current.title, icon,
                false, () -> session.open(picker));
    }

    private void library(LinearLayout content, Tab tab) {
        TextView location = ui.label(text(R.string.on_phone), 12, ui.muted, true);
        content.addView(location);
        boolean showManage = (tab == Tab.ROUTES || tab == Tab.WORKOUTS)
                && session.entries.stream().anyMatch(entry -> entry.kind == tab.kind);
        boolean inlineAdd = activity.getResources().getConfiguration().fontScale <= 1.3f
                && (!showManage || (spacious && (tab != Tab.WORKOUTS
                || activity.getResources().getConfiguration().screenWidthDp >= 385)));
        LinearLayout heading = inlineAdd ? ui.row() : ui.column();
        TextView label = ui.heading(text(tab.label), 35);
        heading.addView(label, new LinearLayout.LayoutParams(inlineAdd ? 0 : -1, -2, inlineAdd ? 1 : 0));
        if (showManage) {
            Button manage = ui.action(text(R.string.route_manage), false, () -> session.openCleanup(tab.kind));
            LinearLayout.LayoutParams manageParams = new LinearLayout.LayoutParams(-2, -2);
            if (inlineAdd) manageParams.setMarginStart(ui.dp(9));
            else manageParams.topMargin = ui.dp(6);
            heading.addView(manage, manageParams);
        }
        Button add = ui.action("+ " + text(R.string.add), true, () -> activity.chooseImportSource(Scope.forKind(tab.kind)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        if (inlineAdd) params.setMarginStart(ui.dp(9));
        else params.topMargin = ui.dp(6);
        heading.addView(add, params);
        content.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 14);
        status(content);
        List<Entry> active = items(tab.kind, false);
        if (!active.isEmpty()) {
            if (tab == Tab.WORKOUTS) workoutLibrary(content, active);
            else if (tab == Tab.ROUTES) datedLibrary(content, active, false);
            else datedLibrary(content, active, true);
        } else if (!session.loadingLibrary && !session.libraryFailed) {
            libraryEmpty(content, tab);
        }
    }

    private void managePlannedFiles(LinearLayout content, Kind kind) {
        if (session.loadingLibrary || session.libraryFailed) return;
        boolean archived = session.managingArchivedRoutes;
        List<Entry> routes = items(kind, archived);
        Set<String> selected = session.selectedCleanupFiles(kind);
        boolean busy = session.saving > 0;

        LinearLayout filters = ui.row();
        addRouteManageButton(filters, text(R.string.route_manage_saved), !archived, !busy,
                () -> session.manageArchivedRoutes(false));
        addRouteManageButton(filters, text(R.string.route_manage_archived), archived, !busy,
                () -> session.manageArchivedRoutes(true));
        content.addView(filters);
        ui.gap(content, 12);
        if (routes.isEmpty()) {
            int message = kind == Kind.ROUTE
                    ? (archived ? R.string.route_manage_no_archived : R.string.routes_empty_title)
                    : (archived ? R.string.workout_manage_no_archived : R.string.workouts_empty_title);
            body(content, text(message));
            return;
        }

        LinearLayout selection = ui.panel();
        LinearLayout selectionHeading = ui.row();
        TextView count = ui.label(activity.getString(R.string.route_manage_selected, selected.size()), 15, ui.text, true);
        selectionHeading.addView(count, new LinearLayout.LayoutParams(0, -2, 1));
        boolean allSelected = selected.size() == routes.size();
        Button selectAll = ui.action(text(allSelected ? R.string.route_manage_clear : R.string.route_manage_all), false,
                () -> session.selectCleanupFiles(kind, !allSelected));
        selectAll.setEnabled(!busy);
        selectionHeading.addView(selectAll, new LinearLayout.LayoutParams(-2, -2));
        selection.addView(selectionHeading);
        ui.gap(selection, 6);

        LinearLayout operations = ui.row();
        boolean hasSelection = !selected.isEmpty() && !busy;
        addRouteManageButton(operations, text(archived ? R.string.route_manage_restore : R.string.archive),
                false, hasSelection, () -> session.cleanPlannedFiles(kind,
                        archived ? RouteCleanup.RESTORE : RouteCleanup.ARCHIVE, selected));
        Button delete = addRouteManageButton(operations, text(R.string.route_manage_delete), false, hasSelection,
                () -> confirmPlannedRemoval(kind, selected));
        if (hasSelection) delete.setTextColor(ui.warn);
        selection.addView(operations);
        content.addView(selection);
        ui.gap(content, 12);

        for (Entry route : routes) {
            LinearLayout row = ui.row();
            row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.setMinimumHeight(ui.dp(56));
            row.setPaddingRelative(0, ui.dp(4), ui.dp(4), ui.dp(4));
            boolean checked = selected.contains(route.id);
            row.setBackground(ui.interactive(checked ? ui.active : Color.TRANSPARENT, Color.TRANSPARENT, 4));
            String metadata = summary(route) + " · " + fileSize(route.sizeBytes);
            CheckBox check = new CheckBox(activity);
            check.setButtonTintList(ColorStateList.valueOf(checked ? ui.accent : ui.muted));
            check.setChecked(checked);
            check.setContentDescription(route.title + "\n" + metadata);
            check.setEnabled(!busy);
            check.setOnClickListener(view -> session.toggleCleanupRoute(route.id));
            row.addView(check, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            LinearLayout labels = ui.column();
            labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            labels.addView(ui.label(route.title, 16, ui.text, true));
            labels.addView(ui.label(metadata, 13, ui.muted, false));
            row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
            row.setOnClickListener(view -> check.performClick());
            row.setEnabled(!busy);
            content.addView(row);
            ui.divider(content);
        }
    }

    private Button addRouteManageButton(LinearLayout row, CharSequence label, boolean primary, boolean enabled,
            Runnable click) {
        Button button = ui.action(label, primary, click);
        button.setEnabled(enabled);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() != 0) params.setMarginStart(ui.dp(8));
        row.addView(button, params);
        return button;
    }

    private void confirmPlannedRemoval(Kind kind, Set<String> selected) {
        int message = kind == Kind.ROUTE ? R.plurals.route_manage_delete_confirm : R.plurals.workout_manage_delete_confirm;
        AlertDialog confirm = new AlertDialog.Builder(activity, ui.dark
                ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle(R.string.route_manage_delete_title)
                .setMessage(activity.getResources().getQuantityString(message,
                        selected.size(), selected.size()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.route_manage_delete, (dialog, which) -> session.cleanPlannedFiles(kind, RouteCleanup.DELETE, selected))
                .show();
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.warn);
    }

    private void workoutLibrary(LinearLayout content, List<Entry> active) {
        LocalDate today = LocalDate.now();
        List<ScheduledWorkout> upcoming = new ArrayList<>();
        List<ScheduledWorkout> earlier = new ArrayList<>();
        Set<String> scheduledIds = new HashSet<>();
        for (ScheduledWorkout workout : session.schedule) {
            Entry entry = session.entry(workout.entryId);
            if (entry == null || entry.archived) continue;
            scheduledIds.add(entry.id);
            (workout.day.isBefore(today) ? earlier : upcoming).add(workout);
        }
        upcoming.sort(Comparator.comparing(workout -> workout.day));
        earlier.sort(Comparator.comparing((ScheduledWorkout workout) -> workout.day).reversed());
        workoutDates(content, upcoming);
        if (!earlier.isEmpty()) {
            if (!upcoming.isEmpty()) ui.gap(content, 14);
            section(content, R.string.schedule_earlier);
            workoutDates(content, earlier);
        }
        boolean templateHeading = false;
        for (Entry entry : active) {
            if (scheduledIds.contains(entry.id)) continue;
            if (!templateHeading) {
                if (!upcoming.isEmpty() || !earlier.isEmpty()) ui.gap(content, 14);
                section(content, R.string.schedule_undated);
                ui.divider(content);
                templateHeading = true;
            }
            entry(content, entry);
        }
    }

    private void workoutDates(LinearLayout content, List<ScheduledWorkout> workouts) {
        LocalDate previous = null;
        for (ScheduledWorkout workout : workouts) {
            if (!workout.day.equals(previous)) {
                if (previous != null) ui.gap(content, 12);
                dateHeading(content, workout.day);
                previous = workout.day;
            }
            Entry entry = session.entry(workout.entryId);
            ui.entry(content, scheduledTitle(workout, entry), summary(entry, scheduledSource(workout)), null, false,
                    () -> session.openScheduled(workout));
        }
    }

    private void datedLibrary(LinearLayout content, List<Entry> active, boolean rides) {
        if (rides) active.sort(Comparator.comparing((Entry entry) -> entryDay(entry, true)).reversed());
        else active.sort(Comparator.comparingLong((Entry entry) -> entry.importedAtMillis).reversed());
        LocalDate previous = null;
        for (Entry entry : active) {
            LocalDate day = entryDay(entry, rides);
            if (!day.equals(previous)) {
                if (previous != null) ui.gap(content, 12);
                dateHeading(content, day);
                previous = day;
            }
            entry(content, entry);
        }
    }

    private LocalDate entryDay(Entry entry, boolean rides) {
        LocalDate day = rides ? recordedDay(entry) : null;
        return day == null ? localDay(entry.importedAtMillis) : day;
    }

    private static LocalDate recordedDay(Entry ride) {
        if (ride.recordedDay != null) return ride.recordedDay;
        return ride.activityAtMillis > 0 ? localDay(ride.activityAtMillis) : null;
    }

    private static LocalDate localDay(long timestamp) {
        return Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    private void dateHeading(LinearLayout content, LocalDate day) {
        content.addView(ui.label(calendarLabel(day), 14, ui.muted, true));
        ui.gap(content, 5);
        ui.divider(content);
    }

    private String scheduledTitle(ScheduledWorkout workout, Entry entry) {
        return workout.title.isEmpty() ? entry.title : workout.title;
    }

    private void libraryEmpty(LinearLayout content, Tab tab) {
        switch (tab) {
            case RIDES: empty(content, tab.icon, R.string.rides_empty_title, R.string.rides_empty_body); break;
            case ROUTES: empty(content, tab.icon, R.string.routes_empty_title, R.string.routes_empty_body); break;
            case WORKOUTS: empty(content, tab.icon, R.string.workouts_empty_title, R.string.workouts_empty_body); break;
            default: break;
        }
    }

    private void planPicker(LinearLayout content, Kind kind) {
        List<Entry> active = items(kind, false);
        Entry current = session.selected(kind);
        if (current != null) {
            ui.entry(content, text(R.string.view_details), current.title, UiSession.Tab.forKind(kind).icon,
                    false, () -> session.openDetails(current.id));
            ui.gap(content, 8);
            ui.entry(content, text(R.string.none_selected), null, null, false,
                    () -> session.choose(kind, null, true));
            ui.gap(content, 9);
        }
        if (active.isEmpty() && !session.loadingLibrary && !session.libraryFailed) {
            libraryEmpty(content, Tab.forKind(kind));
            ui.gap(content, 12);
            action(content, text(R.string.add), true, () -> activity.chooseImportSource(Scope.forKind(kind)));
        } else {
            String selected = session.selection(kind);
            for (Entry entry : active) {
                boolean chosen = entry.id.equals(selected);
                CharSequence summary = chosen ? text(R.string.selected) : summary(entry);
                ui.entry(content, entry.title, summary, null, chosen, () -> session.choose(kind, entry.id, true));
            }
        }
    }

    private void settings(LinearLayout content) {
        title(content, text(R.string.tab_settings));
        status(content);
        ui.entry(content, text(R.string.devices), text(R.string.s510_title), Ui.Icon.DEVICES,
                false, activity::openS510);
        ui.entry(content, text(R.string.integrations), "Strava · Intervals.icu", Ui.Icon.INTEGRATIONS,
                false, () -> session.open(Screen.INTEGRATIONS));
        ui.entry(content, text(R.string.storage), text(R.string.storage_row), Ui.Icon.STORAGE, false, () -> {
            session.open(Screen.STORAGE);
            session.refreshSpace();
        });
        ui.entry(content, text(R.string.archive), text(R.string.archive_row), Ui.Icon.ARCHIVE,
                false, () -> session.open(Screen.ARCHIVE));
        ui.gap(content, 17);
        section(content, R.string.preferences);
        LinearLayout preferences = ui.panel();
        preferences(preferences, R.string.language, UiSession.LANGUAGE,
                new int[]{R.string.language_en, R.string.language_es}, new String[]{"en", "es"},
                "es".equals(locale.getLanguage()) ? "es" : "en");
        ui.gap(preferences, 15);
        preferences(preferences, R.string.appearance, UiSession.APPEARANCE,
                new int[]{R.string.system, R.string.light, R.string.dark},
                new String[]{UiSession.SYSTEM, "light", "dark"}, UiSession.SYSTEM);
        content.addView(preferences, new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 11);
        ui.entry(content, text(R.string.about), text(R.string.app_name), Ui.Icon.ABOUT,
                false, () -> session.open(Screen.ABOUT));
    }

    private void preferences(LinearLayout content, int label, String key, int[] titles, String[] values,
            String fallback) {
        TextView groupLabel = ui.label(text(label), 15, ui.text, true);
        content.addView(groupLabel);
        ui.gap(content, 7);
        String selected = session.preferences.getString(key, fallback);
        RadioGroup group = new RadioGroup(activity);
        group.setId(View.generateViewId());
        groupLabel.setLabelFor(group.getId());
        Configuration config = activity.getResources().getConfiguration();
        boolean horizontal = config.screenWidthDp >= 340 && config.fontScale <= 1.3f;
        group.setOrientation(horizontal ? RadioGroup.HORIZONTAL : RadioGroup.VERTICAL);
        group.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        group.setBackground(ui.background(ui.surface, ui.line, 10));
        int checkedId = View.NO_ID;
        for (int i = 0; i < titles.length; i++) {
            String value = values[i];
            boolean checked = value.equals(selected);
            RadioButton button = new RadioButton(activity);
            button.setId(View.generateViewId());
            button.setText(text(titles[i]));
            button.setAllCaps(false);
            button.setTextColor(checked ? ui.text : ui.muted);
            button.setTextSize(14);
            button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            button.setGravity(Gravity.CENTER);
            button.setButtonDrawable((Drawable) null);
            button.setMinimumHeight(ui.dp(48));
            button.setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(8));
            button.setBackground(ui.interactive(checked ? ui.active : Color.TRANSPARENT,
                    checked ? ui.accent : Color.TRANSPARENT, 7));
            RadioGroup.LayoutParams params = new RadioGroup.LayoutParams(horizontal ? 0 : -1, -2,
                    horizontal ? 1 : 0);
            if (i > 0) {
                if (horizontal) params.setMarginStart(ui.dp(3));
                else params.topMargin = ui.dp(3);
            }
            group.addView(button, params);
            if (checked) checkedId = button.getId();
            button.setOnClickListener(v -> activity.changePreference(key, value));
        }
        group.check(checkedId);
        content.addView(group, new LinearLayout.LayoutParams(-1, -2));
    }

    private void archive(LinearLayout content) {
        if (session.loadingLibrary || session.libraryFailed) return;
        boolean any = false;
        for (Tab tab : new Tab[]{Tab.ROUTES, Tab.WORKOUTS, Tab.RIDES}) {
            List<Entry> archived = items(tab.kind, true);
            if (archived.isEmpty()) continue;
            any = true;
            section(content, tab.label);
            ui.divider(content);
            for (Entry entry : archived) entry(content, entry);
            ui.gap(content, 16);
        }
        if (any) body(content, text(R.string.archive_help));
        else empty(content, Ui.Icon.ARCHIVE, R.string.archive_empty_title, R.string.archive_empty_body);
    }

    private void storage(LinearLayout content) {
        if (session.lowStorage()) message(content, text(R.string.storage_low), true);
        LinearLayout phone = ui.panel();
        phone.addView(ui.heading(text(R.string.storage_total), 17));
        if (session.availableBytes >= 0 && session.totalBytes > 0) {
            phone.addView(ui.label(fileSize(session.availableBytes), 30, ui.text, true));
            phone.addView(ui.label(text(R.string.storage_available), 13, ui.muted, false));
            ProgressBar meter = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
            meter.setMax(1000);
            meter.setProgress((int) Math.round(1000.0 * (session.totalBytes - session.availableBytes) / session.totalBytes));
            meter.setProgressTintList(ColorStateList.valueOf(ui.accent));
            meter.setProgressBackgroundTintList(ColorStateList.valueOf(ui.line));
            meter.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            ui.gap(phone, 5);
            phone.addView(meter, new LinearLayout.LayoutParams(-1, ui.dp(10)));
            ui.gap(phone, 4);
            phone.addView(ui.label(fileSize(session.totalBytes), 13, ui.muted, false));
        } else if (!session.loadingLibrary) {
            body(phone, text(R.string.unknown));
        }
        content.addView(phone);
        if (session.loadingLibrary || session.libraryFailed) return;
        ui.gap(content, 10);
        long bytes = 0;
        int archived = 0;
        for (Entry entry : session.entries) {
            bytes += entry.sizeBytes;
            if (entry.archived) archived++;
        }
        LinearLayout imported = ui.panel();
        imported.addView(ui.heading(text(R.string.storage_local), 17));
        imported.addView(ui.label(fileSize(bytes), 30, ui.text, true));
        body(imported, text(R.string.storage_local_body));
        content.addView(imported);
        ui.gap(content, 10);
        metricRow(content, metric(R.string.storage_count, number(session.entries.size(), 0)),
                metric(R.string.storage_archived, number(archived, 0)));
    }

    private void devices(LinearLayout content) {
        ui.entry(content, text(R.string.s510_sync), null, Ui.Icon.DEVICES, false, activity::openS510);
    }

    private void integrations(LinearLayout content) {
        LinearLayout strava = ui.panel();
        strava.addView(ui.heading(text(R.string.strava), 17));
        body(strava, text(R.string.strava_body));
        ui.gap(strava, 10);
        if (session.stravaConfigured) {
            strava.addView(ui.label(text(R.string.strava_connected), 14, ui.accent, true));
            ui.gap(strava, 7);
        } else {
            Button connect = action(strava, text(R.string.strava_connect), true, activity::promptStravaConnection);
            connect.setEnabled(!session.stravaBusy);
            ui.gap(strava, 7);
        }
        if (session.canCancelStravaLogin()) {
            action(strava, text(R.string.strava_cancel_login), false, session::cancelStravaLogin);
            ui.gap(strava, 7);
        }
        if (session.stravaConfigured) {
            Button disconnect = action(strava, text(R.string.strava_disconnect), false, session::disconnectStrava);
            disconnect.setEnabled(!session.stravaBusy);
        }
        content.addView(strava);

        ui.gap(content, 10);
        LinearLayout intervals = ui.panel();
        intervals.addView(ui.heading(text(R.string.intervals), 17));
        if (!session.intervalsConfigured) body(intervals, text(R.string.intervals_body));
        ui.gap(intervals, 10);
        if (session.intervalsConfigured) {
            intervals.addView(ui.label(text(R.string.intervals_connected), 14, ui.accent, true));
            ui.gap(intervals, 7);
            Button disconnect = action(intervals, text(R.string.intervals_disconnect), false, session::disconnectIntervals);
            disconnect.setEnabled(!session.intervalsBusy);
        } else {
            Button connect = action(intervals, text(R.string.intervals_connect), true, activity::promptIntervalsKey);
            connect.setEnabled(!session.intervalsBusy);
        }
        content.addView(intervals);
    }

    private void about(LinearLayout content) {
        LinearLayout panel = ui.panel();
        LinearLayout brand = ui.row();
        ui.addIcon(brand, Ui.Icon.BRAND, ui.accent, 24, 6);
        TextView wordmark = ui.label(text(R.string.app_name), 24, ui.text, true);
        wordmark.setTypeface(activity.getResources().getFont(R.font.barlow_semicondensed_bold));
        brand.addView(wordmark);
        panel.addView(brand);
        ui.gap(panel, 9);
        panel.addView(ui.heading(text(R.string.about_title), 18));
        ui.gap(panel, 5);
        body(panel, activity.getString(R.string.alpha_version, activity.versionName()));
        ui.gap(panel, 8);
        body(panel, text(R.string.about_body));
        content.addView(panel);
        ui.gap(content, 12);
        body(content, text(R.string.terrain_credit));
        body(content, text(R.string.font_credit));
    }

    private void details(LinearLayout content) {
        Entry entry = session.detail;
        if (entry == null) {
            title(content, paneTitle());
            status(content);
            if (session.loadingDetail) body(content, text(R.string.loading));
            else if (session.detailFailed) body(content, text(R.string.file_unavailable));
            return;
        }
        ScheduledWorkout scheduled = session.detailSchedule();
        CharSequence subtitle = entry.kind == Kind.RIDE
                ? entry.format.name() + " · " + text(Tab.RIDES.label) : entrySource(entry);
        if (scheduled != null) subtitle = calendarLabel(scheduled.day) + " · " + scheduledSource(scheduled);
        content.addView(ui.label(subtitle, 13, ui.muted, true));
        title(content, scheduled == null ? entry.title : scheduledTitle(scheduled, entry));
        status(content);
        if (entry.archived) {
            body(content, text(R.string.archived_on_phone));
            ui.gap(content, 8);
        }
        routePlots(content, entry);
        if (entry.kind == Kind.WORKOUT) workoutProfile(content, entry);
        detailsMetrics(content, entry);
        if (entry.kind != Kind.ROUTE) {
            ui.gap(content, 10);
            body(content, text(R.string.original_file));
            content.addView(ui.label(entry.displayName, 15, ui.text, true));
        } else if (entry.stravaRouteId != null) {
            ui.gap(content, 10);
            action(content, text(R.string.strava_view_route), false, () -> activity.openStravaRoute(entry.stravaRouteId));
        }
        ui.gap(content, 16);
        if (entry.kind == Kind.RIDE && entry.format == LocalLibrary.Format.FIT) {
            action(content, text(R.string.share_file), true, () -> activity.shareRide(entry));
            ui.gap(content, 8);
        } else if (!entry.archived) {
            boolean used = entry.id.equals(session.selection(entry.kind));
            action(content, text(used ? R.string.remove_from_plan : R.string.use_in_plan), true,
                    () -> session.choose(entry.kind, used ? null : entry.id, false));
            ui.gap(content, 8);
        }
        Button archive = action(content, text(entry.archived ? R.string.restore_file : R.string.archive_file),
                false, () -> session.archive(entry));
        archive.setEnabled(session.saving == 0);
        if (entry.kind == Kind.WORKOUT) workoutOverview(content, entry);
    }

    private void workoutProfile(LinearLayout content, Entry entry) {
        WorkoutProfile profile = session.workoutProfile(entry);
        if (profile == null || profile.intervals.isEmpty()) return;
        section(content, R.string.workout_profile);
        LinearLayout panel = ui.panel();
        WorkoutProfileView chart = new WorkoutProfileView(ui, profile, false);
        panel.addView(chart, new LinearLayout.LayoutParams(-1, ui.dp(108)));
        LinearLayout legend = ui.row();
        CharSequence scale = text(chart.scaleLabel());
        if (!profile.complete) scale = scale + " · " + text(R.string.workout_profile_partial);
        legend.addView(ui.label(scale, 12, ui.muted, false), new LinearLayout.LayoutParams(0, -2, 1));
        legend.addView(ui.label(duration(chart.durationSeconds()), 12, ui.muted, true));
        panel.addView(legend, new LinearLayout.LayoutParams(-1, -2));
        content.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 12);
    }

    private void workoutOverview(LinearLayout content, Entry entry) {
        if (entry.workoutSteps.isEmpty()) return;
        ui.gap(content, 18);
        section(content, R.string.workout_steps);
        LinearLayout steps = ui.panel();
        for (int i = 0; i < entry.workoutSteps.size(); i++) {
            WorkoutStep step = entry.workoutSteps.get(i);
            if (i > 0) {
                ui.gap(steps, 7);
                ui.divider(steps);
                ui.gap(steps, 7);
            }
            steps.addView(ui.label(text(workoutType(step)), 15, ui.text, true));
            StringBuilder metadata = new StringBuilder();
            if (step.durationSeconds >= 0) metadata.append(duration(step.durationSeconds));
            if (step.repeatCount > 0) {
                appendDetail(metadata, activity.getString(R.string.workout_repeats, step.repeatCount));
            }
            if (Double.isFinite(step.powerLow)) {
                String low = number(step.powerLow, 1);
                String range = low;
                if (Double.isFinite(step.powerHigh) && step.powerHigh != step.powerLow) {
                    range = activity.getString(R.string.target_range, low, number(step.powerHigh, 1));
                }
                appendDetail(metadata, activity.getString(step.powerPercent ? R.string.target_ftp
                        : R.string.target_watts, range));
            }
            if (metadata.length() != 0) body(steps, metadata);
        }
        content.addView(steps, new LinearLayout.LayoutParams(-1, -2));
        if (entry.workoutStepCount > entry.workoutSteps.size()) {
            ui.gap(content, 5);
            body(content, activity.getString(R.string.workout_preview_count, entry.workoutSteps.size(),
                    entry.workoutStepCount));
        }
    }

    private static int workoutType(WorkoutStep step) {
        switch (step.type) {
            case WARMUP: return R.string.workout_warmup;
            case COOLDOWN: return R.string.workout_cooldown;
            case ACTIVE: return R.string.workout_active;
            case RECOVERY: return R.string.workout_recovery;
            case OPEN: return R.string.workout_open;
            case REPEAT: return R.string.workout_repeat;
            default: return R.string.workout_other;
        }
    }

    private static void appendDetail(StringBuilder metadata, String detail) {
        if (metadata.length() != 0) metadata.append(" · ");
        metadata.append(detail);
    }

    private void detailsMetrics(LinearLayout content, Entry entry) {
        ArrayList<View> metrics = new ArrayList<>();
        if (Double.isFinite(entry.distanceMeters)) metrics.add(metric(R.string.distance, kilometers(entry.distanceMeters)));
        if (Double.isFinite(entry.ascentMeters)) metrics.add(metric(R.string.ascent, meters(entry.ascentMeters)));
        if (entry.kind == Kind.ROUTE) {
            if (Double.isFinite(entry.descentMeters)) metrics.add(metric(R.string.descent, meters(entry.descentMeters)));
        } else {
            if (entry.durationSeconds >= 0) metrics.add(metric(R.string.duration, duration(entry.durationSeconds)));
            if (entry.workoutStepCount > 0) metrics.add(metric(R.string.workout_steps, number(entry.workoutStepCount, 0)));
            if (entry.kind == Kind.RIDE && (entry.recordedDay != null || entry.activityAtMillis > 0)) {
                metrics.add(metric(R.string.recorded, calendarDate(entryDay(entry, true))));
            }
            metrics.add(metric(R.string.size, fileSize(entry.sizeBytes)));
        }
        for (int i = 0; i < metrics.size(); i += 2) {
            metricRow(content, metrics.get(i), i + 1 < metrics.size() ? metrics.get(i + 1) : null);
            if (i + 2 < metrics.size()) ui.gap(content, 7);
        }
    }

    private void routePlots(LinearLayout content, Entry entry) {
        if (entry.kind == Kind.WORKOUT) return;
        if (entry.points.isEmpty()) {
            body(content, text(R.string.track_unavailable));
            ui.gap(content, 10);
            return;
        }
        section(content, R.string.route_preview);
        TextView attribution = ui.label("", 12, ui.muted, false);
        attribution.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        CyclingRouteMap track = new CyclingRouteMap(ui, entry, attribution, () -> activity.openRouteMap(entry.id));
        content.addView(track, new LinearLayout.LayoutParams(-1, ui.dp(208)));
        ui.gap(content, 3);
        content.addView(attribution);
        ui.gap(content, 13);

        section(content, R.string.elevation);
        ElevationProfileView elevation = new ElevationProfileView(ui, entry);
        if (elevation.available()) {
            content.addView(elevation, new LinearLayout.LayoutParams(-1, ui.dp(156)));
            ui.gap(content, 3);
            content.addView(ui.label(text(R.string.elevation_legend), 12, ui.muted, false));
        } else {
            body(content, text(R.string.elevation_unavailable));
        }
        ui.gap(content, 13);
    }

    private void status(LinearLayout content) {
        if (session.notice != null) {
            UiSession.Notice notice = session.notice;
            message(content, activity.getString(notice.text, notice.arguments), notice.warning);
        }
        if (session.importing > 0) message(content, text(R.string.importing), false);
        if (session.intervalsBusy) message(content, text(R.string.intervals_busy), false);
        if (session.stravaBusy) message(content, text(R.string.strava_busy), false);
        if (session.saving > 0) message(content, text(R.string.saving), false);
        if (session.loadingLibrary) message(content, text(R.string.loading), false);
        if (session.libraryFailed) {
            message(content, text(R.string.load_error), true);
            action(content, text(R.string.retry), false, session::reload);
            ui.gap(content, 12);
        }
    }

    private void message(LinearLayout content, CharSequence copy, boolean warning) {
        TextView label = ui.label(copy, 14, warning ? ui.warn : ui.text, true);
        label.setPadding(ui.dp(11), ui.dp(8), ui.dp(11), ui.dp(8));
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        label.setBackground(ui.background(ui.card, warning ? ui.warn : ui.line, 7));
        content.addView(label, new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 9);
    }

    private void title(LinearLayout content, CharSequence value) {
        content.addView(ui.heading(value, 34), new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 12);
    }

    private void section(LinearLayout content, int resource) {
        content.addView(ui.heading(text(resource), 17), new LinearLayout.LayoutParams(-1, -2));
        ui.gap(content, 5);
    }

    private void backLink(LinearLayout content) {
        Button back = ui.action("‹  " + text(R.string.back), false, session::back);
        back.setTextColor(ui.accent);
        back.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        back.setPadding(ui.dp(2), 0, ui.dp(13), 0);
        back.setBackground(ui.interactive(Color.TRANSPARENT, Color.TRANSPARENT, 6));
        content.addView(back, new LinearLayout.LayoutParams(-2, -2));
        ui.gap(content, 3);
    }

    private Button action(LinearLayout content, CharSequence label, boolean primary, Runnable click) {
        Button button = ui.action(label, primary, click);
        content.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    private void empty(LinearLayout content, Ui.Icon icon, int title, int message) {
        LinearLayout panel = ui.panel();
        panel.addView(ui.icon(icon, ui.accent), new LinearLayout.LayoutParams(ui.dp(26), ui.dp(26)));
        ui.gap(panel, 7);
        panel.addView(ui.heading(text(title), 18));
        ui.gap(panel, 4);
        body(panel, text(message));
        content.addView(panel, new LinearLayout.LayoutParams(-1, -2));
    }

    private void body(LinearLayout content, CharSequence value) {
        content.addView(ui.label(value, 14, ui.muted, false));
    }

    private void entry(LinearLayout content, Entry entry) {
        ui.entry(content, entry.title, summary(entry), null, false, () -> session.openDetails(entry.id));
    }

    private String summary(Entry entry) {
        return summary(entry, entry.kind == Kind.RIDE ? entry.format.name() : entrySource(entry));
    }

    private String summary(Entry entry, CharSequence source) {
        StringBuilder text = new StringBuilder(source);
        if (Double.isFinite(entry.distanceMeters)) text.append(" · ").append(kilometers(entry.distanceMeters));
        if (entry.kind != Kind.ROUTE && entry.durationSeconds >= 0) {
            text.append(" · ").append(duration(entry.durationSeconds));
        }
        S510SyncController.LibraryState device = activity.deviceLibrary();
        if (device.paired() && entry.kind != Kind.RIDE && !entry.archived) {
            int state = device.onDevice().contains(entry.id) ? R.string.s510_on_device
                    : device.verified() ? R.string.s510_not_synced : R.string.s510_pending_sync;
            text.append(" · ").append(text(state));
        }
        return text.toString();
    }

    private String scheduledSource(ScheduledWorkout workout) {
        return text(workout.eventId < 0 ? R.string.s510_title : R.string.intervals);
    }

    private CharSequence entrySource(Entry entry) {
        if (entry.stravaRouteId != null) return text(R.string.strava);
        if (entry.intervalsWorkout) return text(R.string.intervals);
        if (entry.deviceSource) return text(R.string.s510_title);
        return text(R.string.source_file);
    }

    private List<Entry> items(Kind kind, boolean archived) {
        ArrayList<Entry> result = new ArrayList<>();
        for (Entry entry : session.entries) {
            if (entry.kind == kind && entry.archived == archived) result.add(entry);
        }
        return result;
    }

    private View metric(int title, CharSequence value) {
        LinearLayout tile = ui.panel();
        tile.addView(ui.label(text(title), 13, ui.muted, false));
        TextView numberView = ui.label(value, 24, ui.text, true);
        numberView.setTypeface(activity.getResources().getFont(R.font.barlow_semicondensed_bold));
        tile.addView(numberView);
        return tile;
    }

    private void metricRow(LinearLayout content, View first, View second) {
        if (spacious && second != null) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.TOP);
            row.addView(first, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams secondParams = new LinearLayout.LayoutParams(0, -2, 1);
            secondParams.setMarginStart(ui.dp(8));
            row.addView(second, secondParams);
            content.addView(row, new LinearLayout.LayoutParams(-1, -2));
        } else {
            content.addView(first, new LinearLayout.LayoutParams(-1, -2));
            if (second != null) {
                ui.gap(content, 7);
                content.addView(second, new LinearLayout.LayoutParams(-1, -2));
            }
        }
    }

    private String text(int resource) {
        return activity.getString(resource);
    }

    private String date(long timestamp, String skeleton) {
        return new SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(new Date(timestamp));
    }

    private String calendarDate(LocalDate day) {
        return DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(day);
    }

    private String calendarLabel(LocalDate day) {
        LocalDate today = LocalDate.now();
        String date = calendarDate(day);
        if (day.equals(today)) return activity.getString(R.string.schedule_date, text(R.string.tab_today), date);
        if (day.equals(today.plusDays(1))) return activity.getString(R.string.schedule_date, text(R.string.schedule_tomorrow), date);
        return date;
    }

    private String fileSize(long bytes) {
        return Formatter.formatFileSize(activity, bytes);
    }

    private String number(double value, int fractionDigits) {
        NumberFormat format = NumberFormat.getNumberInstance(locale);
        format.setMaximumFractionDigits(fractionDigits);
        return format.format(value);
    }

    private String kilometers(double meters) {
        return activity.getString(R.string.value_km, number(meters / 1000, 2));
    }

    private String meters(double meters) {
        return activity.getString(R.string.value_m, number(meters, 0));
    }

    private String duration(long seconds) {
        if (seconds >= 3600) return activity.getString(R.string.value_hms, seconds / 3600, seconds / 60 % 60);
        if (seconds >= 60) return activity.getString(R.string.value_ms, seconds / 60, seconds % 60);
        return activity.getString(R.string.value_s, seconds);
    }
}
