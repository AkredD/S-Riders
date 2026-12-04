# S-Riders for Android

The standalone alpha runs on Android 8.0 and newer. It keeps ride files, routes, workouts, the ride plan and preferences on the phone. The Device and Integrations screens show the status of the local build.

## Open and build

Open `app/android` as a project in Android Studio, or install JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Set `ANDROID_HOME` to the SDK path.

```sh
cd app/android
./gradlew :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK uses the Android debug key for the build environment. Retain the same key to replace an installed test build and keep its library. The package is `io.sriders.app`.

## Try on the phone

- **Today → Import file** opens GPX and FIT. Android can also send those files to S-Riders from its file picker or Share menu.
- **Routes → Add** accepts GPX and FIT Course. **Workouts → Add** accepts FIT Workout, ZWO, ERG and MRC.
- Open a route or workout to add it to Today. Archive and restore items from Settings. For a ride, **Share FIT** opens the Android Sharesheet with the original file.

Each import keeps a private copy of the original. Archiving hides a record from active lists while retaining its file. Copies stay within the app's local storage. Export rides you want to keep before uninstalling.

[Screen and acceptance plan](ANDROID-PLAN.ru.md) · [Android Gradle Plugin compatibility](https://developer.android.com/build/releases/agp-8-9-0-release-notes)

## S510 simulator bridge

The separate `bridgeDebug` APK tests synthetic files on the native S510 model from an Android Emulator. It has its own application ID and its HTTP transport is confined to this build type. Run with the simulator already listening on the host's loopback interface.

```sh
./gradlew :app:assembleBridgeDebug :app:lintBridgeDebug
./bridge-smoke.sh emulator-5560 15104
```

The runner installs only the bridge APK, uses `adb reverse` for scene controls, and saves the smoke log and validated synthetic ride under `build/s510-bridge-results`. Control and Data values go to `10.0.2.2:15104`. See the [transport contract and acceptance matrix](S510-BRIDGE.ru.md).

## Assets

The bundled Valsaín raster is from [Mapa MTN España, IGN España](https://api-maps.ign.es/collections/mtn_rasterizado?f=html), under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Barlow Semi Condensed Bold is available under the [SIL Open Font License](app/src/main/assets/licences/barlow-ofl.txt).
