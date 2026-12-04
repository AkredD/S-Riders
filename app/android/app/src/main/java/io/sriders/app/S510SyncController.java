package io.sriders.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import io.sriders.bridge.FilesClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.sriders.app.S510DeviceLink.Peer;

/** Owns the sole foreground S510 connection and coalesces changes into serialized mirror passes. */
final class S510SyncController {
    private static final long RETRY_MS = 15_000;
    private static final long REFRESH_MS = 60_000;
    private static S510SyncController instance;

    record Notice(int text, boolean warning, Object[] arguments) {}
    record LibraryState(boolean paired, boolean verified, Set<String> onDevice, boolean storageFull) {}

    private enum Job { NONE, SCAN, CONNECT, SYNC }

    private final Context context;
    private final S510DeviceLink link;
    private final S510Mirror mirror;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "sriders-s510-sync"));
    private final Set<Runnable> observers = new LinkedHashSet<>();
    private final Runnable idle = this::stopIfBackground;
    private final Runnable scheduled = this::request;
    private String address;
    private Peer peer;
    private List<Peer> discovered = Collections.emptyList();
    private Job job = Job.NONE;
    private Notice notice;
    private boolean requested;
    private boolean suspended;
    private volatile long epoch;
    private long libraryVersion;
    private LibraryState library = new LibraryState(false, false, Collections.emptySet(), false);

    private S510SyncController(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences("s510-file-sync", Context.MODE_PRIVATE);
        address = preferences.getString("last-device", null);
        if (address != null) library = new LibraryState(true, false, Collections.emptySet(), false);
        link = new S510DeviceLink(this.context);
        mirror = new S510Mirror(this.context);
    }

    static S510SyncController get(Context context) {
        if (instance == null) instance = new S510SyncController(context);
        return instance;
    }

    static void libraryChanged() {
        if (instance != null) instance.request();
    }

    void start(Runnable observer) {
        main.removeCallbacks(idle);
        boolean first = observers.isEmpty();
        observers.add(observer);
        if (first) request();
        observer.run();
    }

    void stop(Runnable observer) {
        observers.remove(observer);
        if (observers.isEmpty()) main.postDelayed(idle, 1_000);
    }

    private void stopIfBackground() {
        if (!observers.isEmpty()) return;
        main.removeCallbacks(scheduled);
        suspended = true;
        requested = false;
        peer = null;
        cancelLinkWork();
    }

    long libraryVersion() {
        return libraryVersion;
    }

    LibraryState libraryState() {
        return library;
    }

    Notice notice() {
        return notice;
    }

    List<Peer> discovered() {
        return discovered;
    }

    String connectedName() {
        return peer != null && link.isConnected() ? peer.name() : null;
    }

    boolean busy() {
        return job != Job.NONE;
    }

    boolean remembered() {
        return address != null;
    }

    boolean hasPermissions() {
        for (String permission : S510DeviceLink.requiredPermissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    void show(int text, boolean warning, Object... args) {
        notice = new Notice(text, warning, args);
        changed();
    }

    void scan() {
        if (busy() || observers.isEmpty()) return;
        suspended = false;
        job = Job.SCAN;
        main.removeCallbacks(scheduled);
        show(R.string.s510_scanning, false);
        long token = epoch;
        worker.execute(() -> {
            if (token != epoch) return;
            try {
                List<Peer> found = link.scan();
                main.post(() -> {
                    if (!finishJob(token)) return;
                    discovered = found;
                    notice = found.isEmpty() ? new Notice(R.string.s510_no_device, false, new Object[0]) : null;
                    changed();
                    if (requested) drive();
                });
            } catch (IOException | RuntimeException error) {
                reportFailure(token, error, false, false);
            }
        });
    }

    void pair(Peer choice) {
        if (busy() || observers.isEmpty()) return;
        suspended = false;
        connect(choice, choice.address(), true);
    }

    void disconnect() {
        requested = false;
        address = null;
        peer = null;
        discovered = Collections.emptyList();
        notice = null;
        library = new LibraryState(false, false, Collections.emptySet(), false);
        main.removeCallbacks(scheduled);
        preferences.edit().remove("last-device").apply();
        cancelLinkWork();
        changed();
    }

    private void cancelLinkWork() {
        epoch++;
        job = Job.NONE;
        link.disconnect();
        // Also close any stale worker that had started just as we cancelled.
        worker.execute(link::disconnect);
    }

    private void request() {
        if (observers.isEmpty() || address == null) return;
        suspended = false;
        requested = true;
        drive();
    }

    private void drive() {
        if (busy() || suspended || observers.isEmpty() || !requested || address == null) return;
        main.removeCallbacks(scheduled);
        if (!hasPermissions()) {
            requested = false;
            show(R.string.s510_permission, true);
            return;
        }
        if (peer == null || !link.isConnected()) {
            connect(null, address, false);
        } else {
            sync();
        }
    }

    private void connect(Peer choice, String target, boolean remember) {
        job = Job.CONNECT;
        main.removeCallbacks(scheduled);
        show(R.string.s510_connecting, false);
        long token = epoch;
        worker.execute(() -> {
            if (token != epoch) return;
            try {
                Peer known = choice == null ? link.remembered(target) : choice;
                if (known == null) {
                    main.post(() -> {
                        if (!finishJob(token)) return;
                        show(R.string.s510_waiting_device, false);
                        schedule(RETRY_MS);
                    });
                    return;
                }
                link.connect(known);
                main.post(() -> {
                    if (!finishJob(token)) return;
                    peer = known;
                    if (remember) {
                        address = known.address();
                        library = new LibraryState(true, false, Collections.emptySet(), false);
                        preferences.edit().putString("last-device", address).apply();
                    }
                    requested = true;
                    drive();
                });
            } catch (IOException | RuntimeException error) {
                reportFailure(token, error, !remember, false);
            }
        });
    }

    private void sync() {
        job = Job.SYNC;
        requested = false;
        show(R.string.s510_auto_syncing, false);
        long token = epoch;
        String device = address;
        worker.execute(() -> {
            if (token != epoch) return;
            try {
                S510Mirror.Result result = mirror.sync(link, device, new S510Mirror.Progress() {
                    private long lastUpdate;

                    @Override public void catalogue(S510DeviceLink.Folder folder, int received) {
                        if (received == 0) publish(R.string.s510_sync_catalogue, folder);
                        else if (SystemClock.elapsedRealtime() - lastUpdate >= 250) {
                            publish(R.string.s510_sync_catalogue_progress, folder, received);
                        }
                    }

                    @Override public void update(S510DeviceLink.Folder folder, int done, int total) {
                        if (total == 0) return;
                        if (done == 0 || done == total || SystemClock.elapsedRealtime() - lastUpdate >= 250) {
                            publish(R.string.s510_sync_progress, folder, done, total);
                        }
                    }

                    @Override public void download(S510DeviceLink.Folder folder, int file, int files, int bytes, int totalBytes) {
                        transfer(R.string.s510_sync_download, folder, file, files, bytes, totalBytes);
                    }

                    @Override public void upload(S510DeviceLink.Folder folder, int file, int files, int bytes, int totalBytes) {
                        transfer(R.string.s510_sync_upload, folder, file, files, bytes, totalBytes);
                    }

                    private void transfer(int message, S510DeviceLink.Folder folder, int file, int files, int bytes, int totalBytes) {
                        if (bytes == 0 || bytes == totalBytes || SystemClock.elapsedRealtime() - lastUpdate >= 250) {
                            int totalKiB = (totalBytes + 1023) / 1024;
                            int readKiB = bytes == totalBytes ? totalKiB : bytes / 1024;
                            publish(message, folder, file, files, readKiB, totalKiB);
                        }
                    }

                    private void publish(int message, S510DeviceLink.Folder folder, Object... values) {
                        lastUpdate = SystemClock.elapsedRealtime();
                        Object[] args = new Object[values.length + 1];
                        args[0] = switch (folder) {
                            case ROUTES -> R.string.tab_routes;
                            case WORKOUTS -> R.string.tab_workouts;
                            case RIDES -> R.string.tab_rides;
                        };
                        System.arraycopy(values, 0, args, 1, values.length);
                        main.post(() -> {
                            if (token == epoch && !suspended) show(message, false, args);
                        });
                    }
                });
                main.post(() -> {
                    if (token == epoch) {
                        library = new LibraryState(true, true, result.onDevice(), result.storageFull());
                    }
                    if (result.libraryChanged()) libraryVersion++;
                    if (!finishJob(token)) {
                        if (result.libraryChanged()) changed();
                        return;
                    }
                    show(R.string.s510_sync_result, result.pending() > 0, result.sent(), result.imported(),
                            result.removed(), result.pending());
                    if (requested) drive();
                    else schedule(REFRESH_MS);
                });
            } catch (IOException | RuntimeException error) {
                reportFailure(token, error, true, true);
            }
        });
    }

    private boolean finishJob(long token) {
        if (token != epoch) return false;
        job = Job.NONE;
        return !suspended;
    }

    private void reportFailure(long token, Exception error, boolean retry, boolean syncing) {
        main.post(() -> {
            // A completed download may already have been committed before the failure.
            if (syncing) libraryVersion++;
            if (!finishJob(token)) {
                if (syncing) changed();
                return;
            }
            if (!link.isConnected()) peer = null;
            show(errorLabel(error), true);
            if (retry && address != null) schedule(RETRY_MS);
        });
    }

    private int errorLabel(Exception error) {
        if (error instanceof S510Mirror.CatalogueChangedException) return R.string.s510_stale;
        if (error instanceof FilesClient.StatusException status) {
            return switch (status.status) {
                case BUSY -> R.string.s510_busy;
                case READ_ONLY -> R.string.s510_read_only;
                case FULL -> R.string.s510_full;
                case NOT_FOUND, MISMATCH -> R.string.s510_stale;
                default -> R.string.s510_retry;
            };
        }
        if (error instanceof S510DeviceLink.LinkException failure) {
            return switch (failure.reason()) {
                case BLUETOOTH_OFF -> R.string.s510_bluetooth_off;
                case PERMISSION -> R.string.s510_permission;
                case LINK_LOST -> R.string.s510_connection_lost;
                case FILE_UNSUPPORTED -> R.string.s510_unsupported;
                case STALE_CATALOGUE -> R.string.s510_stale;
                case NAME_COLLISION -> R.string.s510_conflict;
                case UNAVAILABLE -> R.string.s510_no_bluetooth;
            };
        }
        return link.isConnected() ? R.string.s510_retry : R.string.s510_connect_error;
    }

    private void schedule(long delay) {
        main.removeCallbacks(scheduled);
        if (!observers.isEmpty() && address != null) main.postDelayed(scheduled, delay);
    }

    private void changed() {
        for (Runnable observer : new ArrayList<>(observers)) observer.run();
    }
}
