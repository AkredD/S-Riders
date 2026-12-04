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

## Assets

The bundled Valsaín raster is from [Mapa MTN España, IGN España](https://api-maps.ign.es/collections/mtn_rasterizado?f=html), under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Barlow Semi Condensed Bold is available under the [SIL Open Font License](app/src/main/assets/licences/barlow-ofl.txt).
