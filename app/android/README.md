# S-Riders for Android

S-Riders runs on Android 8.0 and newer. Open Today, Routes, Workouts and Settings without a bike computer. Ride files, the library, the ride plan and preferences stay on the phone. Bluetooth file exchange is available with compatible S-Riders firmware on the Rider S510.

## Open and build

Open `app/android` as a project in Android Studio, or install JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Set `ANDROID_HOME` to the SDK path.

```sh
cd app/android
./gradlew :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK uses the Android debug key for the build environment. Retain the same key to replace an installed test build and keep its library. The package is `io.sriders.app`.

## Try on the phone

- **Today → Import** opens the Android file picker for GPX or FIT, including Suunto exports, or lets you paste a Strava route link. Android can also send GPX and FIT files to S-Riders from its file picker or Share menu.
- **Routes → Add** accepts a Strava route link, GPX or FIT Course. **Workouts → Add** accepts FIT Workout, ZWO, ERG and MRC. **Rides → Add** accepts a FIT activity. Each library also offers its manual service import when that account is connected.
- Open a route or workout to add it to Today. Workout details show the timed profile alongside the step list. Today shows a compact profile for planned workouts and lists recorded rides from the current day. Archive and restore items from Settings. For a ride, **Share FIT** opens the Android Sharesheet with the original file.
- **Settings → Integrations → Strava** connects a personal Strava API application. Use `localhost` as the callback domain, enter its Client ID and Client Secret on the phone, and grant access in the browser. Tap **Open S-Riders** on the return page to see the connection status in Integrations. The app checks for newly available routes created by your account when it returns to the foreground. **Routes → Add → Sync Strava** checks immediately. Strava's on-device download status is outside the Routes API. [Strava API settings](https://www.strava.com/settings/api) · [Strava OAuth and localhost](https://developers.strava.com/docs/authentication/) · [Strava Routes API](https://developers.strava.com/docs/reference/#api-Routes-getRoutesByAthleteId)
- **Settings → Integrations → Intervals.icu** accepts the personal API key from Intervals.icu Developer Settings. **Workouts → Add → Sync Intervals.icu** reads today through 13 days ahead, links available cycling FIT workouts to their calendar dates, and skips existing copies. Today's calendar workouts also appear on Today. **Rides → Add → Import from Intervals.icu** saves available original FIT activities from the last 30 days. The key stays encrypted on the phone. Disconnecting removes the connection and keeps imported files. [Intervals.icu personal API access](https://www.intervals.icu/features/open-api/)
- Routes are grouped by their local import date, newest first. Route details use Maptoolkit cycling vector tiles with MapLibre, a distance-based elevation profile, and ascent and descent totals when the source supplies elevation. Tap a map preview to open the full map with pan and zoom. Map tiles come from Maptoolkit, and the app draws the stored route on the device. [Cycling basemap](https://www.maptoolkit.org/cycling) · [Maptoolkit attribution](https://docs.maptoolkit.org/attribution/)
- Ride maps read a denser track from the original FIT. At closer zoom levels, the phone aligns short sections to nearby connected roads from the visible map. GPS gaps and pauses appear as dashed straight lines. The original file and recorded statistics are preserved.
- **Routes → Manage routes** and **Workouts → Manage workouts** support selecting, archiving, restoring, and deleting multiple items. A deleted Strava route stays out of account sync. To add it again, import its Strava link from **Routes → Add**.

## Sync the Rider S510

Open **Phone → Pair** on the bike computer. In S-Riders, open **Today → Sync with S510** or **Settings → Devices**. Choose **Find S510**, grant the requested Android permission, select the bike computer, and confirm the system pairing if prompted.

S-Riders reconnects to the saved S510 when the app opens. Sync starts after connection and after changes to the library, including Strava imports, Intervals.icu calendar imports, and archives or deletions. The phone sends active GPX and FIT courses and FIT workouts. Timed ZWO, ERG and MRC workouts are converted to FIT within the S510's step limits. The phone imports verified files from the S510, including saved rides. Archiving or deleting a synced course or workout also removes its active copy from the S510. Restoring an archived file makes it available again on both devices.

Firmware with SHA-256 catalogues lets the phone match routes and dated workouts in either direction before transferring their files. New and changed files are read and validated, and deletions still require a fresh read of the exact target. Older S-Riders firmware uses the original catalogue and file verification. The sync page shows bytes as each file is sent or read.

Keep S-Riders open for automatic retries after a disconnect or while the S510 is busy recording or saving. The Routes and Workouts lists show which entries were verified on the bike computer. If the S510 reports full storage, Today offers a shortcut to route cleanup. Sending and removing files requires compatible S-Riders firmware with storage writes enabled.

Each import keeps a private copy of the original. Archiving hides a record from active lists while retaining its file. Copies stay within the app's local storage. Export rides you want to keep before uninstalling.

## Test Intervals.icu on Android

Run the mock HTTPS tests on an attached Android device or emulator from `app/android`. Set `ANDROID_SERIAL` if more than one device is attached. The tests use the device's JSON reader, synthetic responses and a test credential store.

```sh
(
    set -eu
    temp=$(mktemp -d)
    remote=/data/local/tmp/sriders-intervals-test-$$.jar
    trap 'adb shell rm -f "$remote" >/dev/null 2>&1 || true; rm -rf "$temp"' EXIT
    sdk_jar="$ANDROID_HOME/platforms/android-35/android.jar"
    src=app/src/main/java/io/sriders/app
    mkdir "$temp/classes"
    javac --release 17 -cp "$sdk_jar" -d "$temp/classes" \
        "$src/IntervalsIntegration.java" "$src/LocalLibrary.java" "$src/FileImport.java" "$src/FitImport.java" \
        "$src/WorkoutProfile.java" "$src/S510FitCourse.java" "$src/S510FitWorkout.java" \
        app/src/test/java/io/sriders/app/IntervalsIntegrationTest.java
    jar --create --file "$temp/classes.jar" -C "$temp/classes" .
    "$ANDROID_HOME/build-tools/35.0.0/d8" --min-api 26 --lib "$sdk_jar" \
        --output "$temp/tests.jar" "$temp/classes.jar"
    adb push "$temp/tests.jar" "$remote"
    adb shell chmod 444 "$remote"
    adb shell "CLASSPATH=$remote app_process /system/bin io.sriders.app.IntervalsIntegrationTest"
)
```

[Screen and acceptance plan](ANDROID-PLAN.ru.md) · [Android Gradle Plugin compatibility](https://developer.android.com/build/releases/agp-8-9-0-release-notes)

## Assets

The bundled Valsaín raster is from [Mapa MTN España, IGN España](https://api-maps.ign.es/collections/mtn_rasterizado?f=html), under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Barlow Semi Condensed Bold is available under the [SIL Open Font License](app/src/main/assets/licences/barlow-ofl.txt).
