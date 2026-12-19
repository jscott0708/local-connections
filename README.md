# IMS Run Logger (Mudita Kompakt) — version 1.0, built from BUILD-PLAN.md (2026-12-19)

Records a run from a **Polar H10** (heart rate, every beat-to-beat interval) and a **Stryd** (pace, cadence, distance, power) with no cloud and no accounts. Saves a **.fit** file plus a raw backup on the phone, and copies new runs to the IMS server on the ClawBox when you are on home Wi-Fi. Optionally texts a split to chosen numbers during a run.

## Read this first: what is finished and what is not

| Part | State |
|---|---|
| Sensor parsers (heart rate, RR, Stryd speed/cadence/distance, power) | Written. **56 automatic tests pass** (`tools/run-core-tests.sh`). |
| Safety log (.raw.jsonl), recovery of a killed run | Written and tested (a log cut off mid-line still rebuilds into a valid .fit). |
| FIT file writer | Written and tested: decodes with my own strict decoder (header, both checksums, structure) and with a separate Python checker (`tools/fitcheck.py`). **Not yet checked with Garmin's FitCSVTool** — see item 1 below. |
| Split texts: message builder, split detection, retry queue | Written and tested. |
| Sync logic (login, upload, duplicates, partial uploads, 30-day cleanup) | Written and tested against a fake server. |
| Server inbox (`server/phone_inbox.py`) | Written. **14 tests pass** against a stand-in for the PIN gate. **Not yet added to your real `ims-server.py`** — I could not reach the ClawBox. Steps are in `server/SERVER-PATCH.md`. |
| IMS page import (`server/ims-page-snippet.js`) | Written, syntax-checked. The four lines that connect it to the page's own import functions are marked TODO-VERIFY because I have not seen the page. |
| Android app (Bluetooth, recording service, screens, sync worker, SMS) | **Written but never compiled or run.** This workspace has no Android SDK and no internet. Expect a few small compile errors on the first build in Android Studio; none of it has touched a real Kompakt, sensor or SIM. |

So: the logic that decides whether a run is *correct* is tested. The glue that talks to Android is not, and the phone tests in section 10 of the plan are all still to do.

## Things to check, in order

1. **Run Garmin's FitCSVTool (or the Garmin SDK decoder) on a FIT file.** Make a sample with `tools/run-core-tests.sh /tmp/fitsample` and open `/tmp/fitsample/sample.fit`. The plan's reference writer `Pods/ims-import/pod-parse.js` was validated against the Garmin SDK; compare my field numbers in `FitBuilder.kt` against it if FitCSVTool complains. Also open the sample in IMS.
2. Build the app on your computer (`docs/INSTALL.md`) and fix any compile errors (send them to me).
3. Do the phone checks in plan section 10, step 1 first (10 minutes indoors).
4. Patch the server and IMS page (`server/SERVER-PATCH.md`).

## TODO-VERIFY list (everything not proven on the real Kompakt)

| # | Item | Status |
|---|---|---|
| 1 | FIT files accepted by Garmin's tools and by IMS | open |
| 2 | Kompakt Android version / API level (`minSdk` is 31 in `app/build.gradle.kts` until you tell me) | open |
| 3 | Screen size and how the screens look on E-ink | open |
| 4 | Offline+ still allows Wi-Fi and Bluetooth | open |
| 5 | Third-party apps can use Bluetooth LE as a central on the Kompakt | open |
| 6 | Battery optimisation does not kill the recording service with the screen off | open |
| 7 | How to install: Mudita Center or `adb` | open |
| 8 | GPS works in Offline+ (only matters if you turn GPS on) | open |
| 9 | Stryd shows up in the scan list and connects over Bluetooth while your watch is also paired (pick-list shows every named Bluetooth device; no filter is used) | open |
| 10 | Whether a sideloaded app may send SMS on the Kompakt, and whether Offline+ can allow SMS but not data | open |
| 11 | Real ClawBox: patch applied, endpoints answer behind the real PIN gate, IMS page imports into the loaded athlete | open |
| 12 | 1-hour run, kill test, home sync, 4-hour battery test, 36-hour test (plan section 10) | open |
| 13 | Jelly Star (or other small phone) availability, Android version, 24–36 h battery | open |

## Where I differed from the plan, and why

- **Own FIT encoder, no Garmin jar.** I could not download the Garmin SDK here. The encoder is small (`FitWriter.kt`) and streams to disk. If you want the Garmin jar instead, drop it in `app/libs/` and tell me.
- **Texts count 160 *septets*, not characters.** In an SMS the `|` character counts as two. Your example text uses `|`, so the builder counts it as two and drops fields from the end of your list if the text would not fit in one SMS.
- **A killed app does not carry on recording.** If Android kills the app, the run stops, you lose at most 10 seconds, and the run is rebuilt as a .fit next time you open the app ("Recovered run from …"). It does not restart itself.
- **Race mode does not switch radios.** An app cannot turn cellular on or Wi-Fi off. Race mode just stops syncing; you set the radios in the phone's own settings (TODO-VERIFY item 10).
- **Home Wi-Fi name setting left out.** The app decides "am I home?" by whether the server answers within 3 seconds, which is more reliable and needs no location permission.
- **No contacts picker for text recipients.** You type the numbers (up to 5).
- **"Export all to USB folder"** makes one zip in `Android/data/org.ims.runlogger/files/export/` (visible over USB). The runs folder is already visible over USB too.
- **Slow screen refresh:** the running screen redraws every 3 seconds. A full E-ink refresh once a minute is not controlled by the app.
- **Heart-beat intervals** are saved in the log as whole milliseconds (rounded from the strap's 1/1024-second units, so up to half a millisecond off).
- **Raw log** skips the raw copy of heart-rate and speed/cadence packets (they are saved decoded); every other characteristic is saved raw, including all power packets.
- **Stryd in the FIT device list** uses the "development" manufacturer number because I do not know Stryd's official one. Total ascent is only written when GPS is on (3 m smoothing).
- **WorkManager** (plain AndroidX, no Google services) does the 15-minute sync. Android will not run it more often than every 15 minutes.

## Layout

```
app/src/main/java/org/ims/runlogger/core/   pure Kotlin logic (tested)
app/src/main/java/org/ims/runlogger/        Android layer (not compiled yet)
app/src/test/                               unit tests + a strict FIT decoder used by the tests
server/                                     phone_inbox.py, its test, IMS page snippet, SERVER-PATCH.md
tools/                                      run-core-tests.sh, fitcheck.py, ktc.sh
docs/INSTALL.md                             build and install steps
```

Run the logic tests without Android: `tools/run-core-tests.sh` (needs Java and a Gradle install; it uses the Kotlin compiler inside Gradle). With Android Studio the same tests run as normal unit tests.
Run the server tests: `python3 server/test_phone_inbox.py`.

## Privacy

The only network address the app is allowed to use is `192.168.1.190` (see `network_security_config.xml`); the manifest has no analytics, no Google services, no Firebase. If you change the server address in Settings to a different host, you must also change that file. Split texts go through the normal phone SMS service to the numbers you type; the GPS link (if you tick it) is plain text in the message.

## Open questions from the plan (section 12)

Still needed from you: Android version of the Kompakt, which computer builds the app, Stryd model(s), a fixed address for the ClawBox in the router, your IMS PIN (typed into the app, never in the code), miles or km (miles is the default), and who gets the split texts and on which device.
