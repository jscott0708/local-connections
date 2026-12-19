# Building and installing (plain steps)

You need a Windows, Mac or Linux computer with **Android Studio** (free). This is the one-time build; the Kompakt itself never goes online.

## 1. Open the project
1. Install Android Studio from developer.android.com/studio.
2. Choose **Open**, pick the `ims-run-logger` folder. Wait for "Gradle sync" to finish (the first time it downloads Android's build tools from Google; that is the build computer going online, not the phone).
3. If Android Studio asks to install an SDK platform ("Android 14 / API 34"), say yes.
4. If it shows red errors in a `.kt` file, copy the message and send it to me. The Android part has never been compiled before.

## 2. Check the Kompakt first (5 minutes)
On the Kompakt: Settings > About. Write down the Android version. Tell me the number so I can set `minSdk` in `app/build.gradle.kts` (it is 31 now). Try turning on Offline+ and check that Wi-Fi and Bluetooth can still be switched on.

## 3. Make a signing key (once)
In a terminal (the `keytool` program comes with Android Studio's Java):
```
keytool -genkeypair -v -keystore ims-run-logger.jks -alias imsrun -keyalg RSA -keysize 2048 -validity 10000
```
Keep the `.jks` file and the passwords **outside the project folder** (for example in your notes). Then create a file named `keystore.properties` in the project's top folder (it is ignored by git and must not be shared):
```
storeFile=/full/path/to/ims-run-logger.jks
storePassword=...
keyAlias=imsrun
keyPassword=...
```

## 4. Build
- Test version: menu **Build > Build Bundle(s) / APK(s) > Build APK(s)**. File: `app/build/outputs/apk/debug/app-debug.apk`.
- Real version: **Build > Generate Signed App Bundle / APK > APK > release**. File: `app/build/outputs/apk/release/app-release.apk`.
- Run the automatic tests: right-click `app/src/test` > Run Tests.

## 5. Put it on the Kompakt
Pick whichever your Kompakt allows (this is a TODO-VERIFY):
- **Mudita Center:** connect the phone by USB, open Mudita Center, and look for a way to install an app file (APK). If you cannot find one, use the second way.
- **adb:** on the Kompakt turn on Developer options (tap the build number 7 times in About), turn on USB debugging, connect by USB, then run `adb install app-release.apk`.
After installing, open **IMS Run Logger** and allow Bluetooth when asked. When it asks about running in the background, choose Allow.

## 6. First set-up
1. Settings > **Pick Polar H10**: wet the strap, put it on, pick it in the list.
2. Settings > **Pick Stryd**: walk a few steps with the Stryd on your shoe. Make sure your watch is not connected to it over Bluetooth at the same time.
3. Settings > type the IMS PIN, check the server address (`192.168.1.190:8765`), choose miles or km, then **Save settings**.
4. In your router, reserve `192.168.1.190` for the ClawBox so the address never changes.

## 7. Before race day
Do the phone tests in `BUILD-PLAN.md` section 10, in order. Do not trust the app at a race until the 36-hour test has passed.
