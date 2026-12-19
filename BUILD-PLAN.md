# IMS Run Logger for Mudita Kompakt — Build Plan

Hand this whole file to the builder (Claude). It is the spec. Version 1.0, 2026-12-19.

## 0. Goal in one paragraph
An Android app (APK) for Jacob's Mudita Kompakt (E-ink, Google-free Android) that records runs fully offline from a **Polar H10** (heart rate + RR intervals) and a **Stryd** footpod (pace, cadence, distance, power), shows live numbers on the E-ink screen, saves each run as a **.fit** file plus a raw backup on the phone, and — only when the phone is on the home network — uploads new runs to the **IMS server on the ClawBox** (http://192.168.1.190:8765), where IMS imports them into the athlete file automatically. No cloud, no accounts, no analytics, no internet. The phone stays in Offline+ mode with Bluetooth on during runs.

## 1. Hard rules
1. **Nothing leaves the phone except to 192.168.1.190:8765** on the local network. No other hosts, no telemetry, no crash reporting, no Google Play Services (the Kompakt has none).
2. **Never lose a run.** Write to disk continuously (flush at least every 10 s). A crash, a dead battery, or the app being killed must leave a readable file up to the last flush. Phone copies are deleted only after the server confirms the upload AND 30 days have passed (setting).
3. **Never overwrite athlete data on the server.** The app only uploads run files into an inbox; IMS does the importing.
4. **Plain English** in the app and docs. Jacob is a running coach, not an engineer.
5. Anything not verified on the real Kompakt is marked TODO-VERIFY in code and listed in the README.

## 2. Device facts (verify on the phone first, before writing code)
- Mudita Kompakt runs MuditaOS K (AOSP-based, de-Googled). **TODO-VERIFY:** exact Android version / API level (Settings → About), screen resolution, whether Offline+ allows Wi-Fi and Bluetooth, whether Bluetooth LE central mode works for third-party apps, battery-optimization behavior on background services.
- Install path: sideload via **Mudita Center** (USB) or `adb install` with developer mode. **TODO-VERIFY** which one Kompakt allows.
- Design for E-ink: black on white, large text, no animations, no gradients, minimal redraws (update the live screen at most every 2–5 s; full refresh at most once a minute).

Set `minSdk` = the Kompakt's API level (assume 31 until verified), `targetSdk` = 34. Kotlin, single-module Gradle project, no Google Play Services, no Firebase.

## 3. Sensors and Bluetooth (standard GATT only in v1)
App is a BLE central. Pair by scanning and picking the sensor once in Settings; store the MAC address; afterwards connect directly by address.

| Sensor | Service | Characteristic | What to parse |
|---|---|---|---|
| Polar H10 | Heart Rate 0x180D | Heart Rate Measurement 0x2A37 (notify) | flags bit0: HR uint8/uint16; bit3: energy expended present (skip 2 bytes); bit4: RR intervals present → list of uint16 in **1/1024 s** units (convert to ms). Keep every RR value. |
| Polar H10 | Battery 0x180F | 0x2A19 (read every 10 min) | battery % |
| Stryd | Running Speed and Cadence 0x1814 | RSC Measurement 0x2A53 (notify) | speed uint16 (1/256 m/s), cadence uint8 (steps/min), flags bit0 stride length uint16 (1/100 m), bit1 total distance uint32 (1/10 m), bit2 walking/running |
| Stryd | Cycling Power 0x1818 | Cycling Power Measurement 0x2A63 (notify) | flags uint16, instantaneous power sint16 (W); ignore other fields in v1 but log raw |
| Both | Device Information 0x180A | model, firmware, serial (read once) | write into FIT device_info |

- **Raw log everything:** additionally subscribe to every other notifiable characteristic on both sensors and store raw bytes + UUID + timestamp in the raw log (Stryd's extra metrics live in its own services; decode later). Failures to subscribe are logged, never fatal.
- **Connection limits:** H10 allows 2 simultaneous BLE connections. Stryd may allow only one; if Jacob's watch also uses BLE for Stryd the phone may fail to connect — app must show "Stryd busy: is another device connected?" (the watch can use ANT+ instead).
- **Reconnect:** on disconnect, retry with backoff (2 s, 5 s, 10 s, then every 30 s) for the whole run; log connect/disconnect events. Recording never stops because a sensor dropped.
- The H10 only transmits when worn with wet electrodes — note this in the help text.
- v2 (not now): Polar PMD service for H10 raw ECG (130 Hz) and chest accelerometer, using the open Polar BLE SDK (check its license first).

## 4. Recording
- **Foreground service** (`foregroundServiceType="connectedDevice"`, plus "location" only if GPS is enabled) with a persistent notification "Recording run — 1:23:45". Partial wake lock while recording. Ask the user once to exclude the app from battery optimization; explain why in plain words.
- **Start/Stop:** big Start button; Stop needs a long-press (no accidental stops). Optional auto-pause when speed = 0 for 10 s (setting, off by default). Lap button (records a lap).
- **Clock:** phone clock (UTC) for all timestamps; record monotonic time too (`SystemClock.elapsedRealtimeNanos`) so clock jumps don't corrupt the run.
- **GPS:** off by default (stealth/off-grid). Setting "Record GPS" uses plain `LocationManager` (no fused location). TODO-VERIFY Kompakt GPS works in Offline+.
- **Runs of 36+ hours** must work: memory use must stay flat (stream to disk, don't keep the run in RAM).

### Files on the phone (app-specific external storage, visible over USB)
`Android/data/<app id>/files/runs/`
- `YYYY-MM-DD_HHMMSS.raw.jsonl` — one JSON object per line, appended live: `{"t":<unix ms>,"m":<monotonic ms>,"k":"hr","bpm":152,"rr":[401,398]}`, `k` in hr | rsc | power | raw | battery | event | gps | lap. Flushed every 10 s. This is the safety copy.
- `YYYY-MM-DD_HHMMSS.fit` — written at Stop (and rebuilt from the .jsonl on next app start if the app died mid-run: "Recovered run from <date>").
- `sync-state.json` — which files the server has confirmed (name, size, sha256, confirmedAt).

## 5. FIT file (use the official Garmin FIT Java SDK — free FIT Protocol License; vendor the jar)
Messages, in order: file_id (type activity, manufacturer development, product name "IMS Kompakt"), device_info ×3 (phone, H10, Stryd with serial/firmware), event timer start, **record** every second, **hrv** messages (RR in seconds, up to 5 values per message, every RR kept in order), lap(s), event timer stop, session (sport running), activity.

Record fields (1 Hz, use the latest value within that second): timestamp, heart_rate, cadence (FIT running cadence = **strides/min = steps/2**, put the remainder in fractional_cadence), enhanced_speed (m/s), distance (m, Stryd total distance, made continuous across reconnects), power (W), position_lat/long + enhanced_altitude only if GPS on.
Session/lap: start time, total elapsed and timer time, total distance, avg/max HR, avg/max speed, avg power, avg cadence, total ascent only if GPS.
**Validate** every FIT in tests with Garmin's FitCSVTool (or the SDK decoder): zero errors, correct CRC. Reference encoder already in the repo: `/home/clawbox/IMS/Pods/ims-import/pod-parse.js` (minimal FIT writer, validated against the Garmin SDK).

## 6. Screen (E-ink)
- **Home:** "Start run" (huge), sensor status lines ("Heart: connected 98%", "Stryd: searching…"), unsynced runs count, last sync time.
- **Running:** 4 big fields: time, heart rate, pace (min/mi; setting km), power. Smaller: distance, cadence. Update every 2–5 s.
- **Runs list:** date, duration, distance, avg HR, synced ✓ / waiting.
- **Settings:** pick H10, pick Stryd, units, GPS on/off, auto-pause, server address (default 192.168.1.190:8765), IMS PIN, home Wi-Fi name (optional), keep-days after sync (30), "Sync now", "Export all to USB folder".

## 7. Sync to IMS (local network only)
**When:** after Stop, on app start, and every 15 min while the phone is on Wi-Fi (WorkManager periodic work, no GMS needed). Skip silently if not on Wi-Fi or the server doesn't answer within 3 s.
**Check reachability:** `GET http://192.168.1.190:8765/__fs/ping` with the session cookie → 200 means home.
**Login (existing server behavior):** `POST /__login`, form body `pin=<PIN>&next=/`, header `Host: 192.168.1.190:8765`. Success = 303 with `Set-Cookie: ims_auth=…` (valid 180 days). Store the cookie; re-login on 401. Wrong PINs are rate-limited by the server (5 tries, then a growing lock) — after one 401 on login, stop and show "Check the IMS PIN in Settings".
**Upload (new endpoint, see §8):** `PUT /__inbox/runs/<file name>` with headers `X-IMS: 1`, `X-IMS-Sha256: <hex>`, `Content-Type: application/octet-stream`, cookie. Upload the .fit and the .raw.jsonl. 204 = stored; 200 with `{"duplicate":true}` = already there (mark confirmed). Then mark confirmed in sync-state.json.
**Android cleartext:** HTTP to the LAN only — add `network_security_config.xml` permitting cleartext for 192.168.1.190 only. Permissions: INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE (and location only if SSID matching is used).

## 8. Server and IMS changes (ClawBox side)
Files: `/home/clawbox/IMS/IMS-Social/ims-server.py` (Python 3.10, ThreadingHTTPServer, restarted by a user systemd service when killed) and `/home/clawbox/IMS/IMS-Social/IMS-HistoryView-Clawbox.html` (single-file app, ~20 MB). **Before editing either, copy it** (`ims-server.py.bak-before-inbox-<date>`, `IMS-HistoryView-Clawbox (backup <date-time> before phone inbox).html`). Mark new code with `phone-inbox-v1`. After editing: `python3 -m py_compile`, extract and `node --check` the changed script blocks.

Server (all behind the existing PIN gate `_gate()`; PUT also requires `X-IMS: 1` like the existing handlers):
- `PUT /__inbox/runs/<name>`: name must match `^[\w .()-]{1,100}\.(fit|raw\.jsonl)$`; max 200 MB; verify X-IMS-Sha256; write atomically to `IMS-Social/inbox/runs/`; if a file with the same name and same hash exists → 200 `{"duplicate":true}`; same name, different hash → save as `<name> (2)` (never overwrite).
- `GET /__inbox/list` → JSON list of runs not yet imported (name, size, mtime).
- `GET /__inbox/file/<name>` → the bytes.
- `POST /__inbox/done` body `{"name": ...}` → move the .fit (and its .raw.jsonl) to `inbox/runs/imported/`.

IMS page: on load and every 5 min (only when served from the box, not file://): call `/__inbox/list`; for each new .fit, fetch it and import it into the **currently loaded athlete** through the existing FIT path (`analyzeFit(buf, fileName)` → `importFit(file, fitObj)`; see `wireFitDrop` around line 4997 for how a dropped file is handled today); save the athlete the normal way; then `/__inbox/done`. Show "2 new runs from the phone imported". If no athlete is loaded, show "2 runs from the phone are waiting — open the athlete" and import when one is opened. The athlete for phone runs is set once in IMS settings (default: Jacob).

## 9. Build and install
- Build machine: **TODO-DECIDE.** Android build tools (aapt2) are x86-64 only officially; the ClawBox is ARM64 Linux. Options: (a) Android Studio on Jacob's computer (preferred, simplest); (b) try ARM64 community build-tools on the ClawBox. No cloud build services.
- Produce a signed release APK (keystore stored locally, path and password in Jacob's notes, not in the repo) plus a debug APK.
- Install on the Kompakt via Mudita Center or adb. Write `docs/INSTALL.md` with screenshots-in-words steps.

## 10. Tests
Unit (JVM): HR 0x2A37 parser (8/16-bit HR, energy field, multiple RR), RSC 0x2A53 parser (all flag combos), CP 0x2A63 parser, cadence conversion, distance continuity across reconnect, FIT writer (decode with the Garmin SDK in tests), JSONL → FIT recovery, sync-state logic (duplicate, 401 re-login, partial upload).
Server: a Python test hitting the new endpoints on a spare port (IMS_PORT=8799) — upload, duplicate, conflict name, list, done.
On the phone (Jacob):
1. Pairing and live numbers indoors (wear the H10; walk around with the Stryd on a shoe) — 10 min.
2. 1-hour run, screen off, Offline+ on. Check the .fit opens in IMS with HR, RR, pace, cadence, power.
3. Kill test: start a run, force-stop the app, reopen → "Recovered run".
4. Home sync: come home, Wi-Fi on → run appears in IMS within 15 min.
5. Battery: a 4-hour recording, note % used; extrapolate to 36 h (target: ≤ 60 % for 36 h).
6. 36-hour test before relying on it at a race.

## 11. Acceptance (version 1 is done when)
- A real run records HR, every RR interval, pace, cadence, distance and power with the screen off and Offline+ on.
- The .fit decodes with zero errors in the Garmin SDK and imports into IMS correctly.
- Killing the app mid-run loses at most 10 s.
- Runs upload automatically at home and appear in the athlete in IMS; nothing is ever sent anywhere else.
- README lists every TODO-VERIFY item and its status.

## 14. Split texts (SMS) — added 2026-12-19
Send a text to chosen phone numbers every split during a run.
- **Settings → Split texts:** on/off; recipients (1–5 numbers, from contacts or typed); split by distance (1 mi default, 1 km, or custom like 2.5 mi or 1 loop = X mi) or by time (every N minutes); fields to include (checkboxes): split number, total distance, elapsed time, split time, split pace, average pace, current HR, split avg HR, split avg power, cadence, phone battery %, H10/Stryd battery %, GPS link (only if GPS on); "Send a test text" button.
- **Message:** plain text, kept under 160 characters (GSM-7 characters only, no emoji) so it is one SMS. Example: `Mi 37 | 6:12:05 | split 9:41 | HR 142 | 228W | ph 71%`. If the selected fields don't fit, drop the lowest fields in the user's order and show a warning in Settings.
- **Sending:** Android `SmsManager.sendTextMessage` with sent + delivered PendingIntents; permission `SEND_SMS` (runtime). Queue texts; if a send fails (no signal), retry every 2 min and send the newest pending split first, then a short catch-up ("Mi 35–36 missed: …"). Log every text (time, recipients, status) in the raw log and show the last status on the running screen ("Text mi 37 sent ✓").
- **Split source:** Stryd total distance (continuous across reconnects); GPS distance only if Stryd is missing and GPS is on.
- **Network note:** texting needs the cellular radio. Offline+ turns cellular off, so the app needs a **Race mode**: cellular on for SMS only (mobile data off, Wi-Fi off). TODO-VERIFY on the Kompakt: whether a sideloaded app may send SMS, and whether Offline+ can allow calls/SMS while blocking data. Carrier SMS charges apply.
- Tests: message builder (field selection, 160-char limit, units), split detection (custom distances, reconnect gaps, auto-pause), retry queue (offline → online), permission denied path.

## 15. Smaller device option (no Kompakt on race day)
The app must not depend on Kompakt-only features, so it can also run on a small Android phone. Keep the UI usable on a 3-inch screen (big Start/Stop, 4 fields). Candidate devices (TODO-VERIFY current availability, Android version, battery for 24–36 h with BLE + SMS):
- **Unihertz Jelly Star** (about 3-inch Android 13 phone, LTE, Bluetooth LE; small enough for a shorts pocket or a clip case) — same APK, no new code.
- **Custom clip-on hub (later, optional):** small cellular + BLE board (for example an ESP32-S3 board with an LTE Cat-1 modem such as SIMCom A7670SA, or a Nordic nRF9151 LTE-M board) in a printed case, recording H10 + Stryd and sending the split texts itself. Needs its own firmware; the BLE parsing, FIT and text rules in this plan apply unchanged. Not part of v1.

## 12. Open questions for Jacob (answer before or during the build)
1. Kompakt Android/MuditaOS version and whether Offline+ allows Wi-Fi (Settings → About; try it).
2. Which computer will build the app (Windows/Mac/Linux)?
3. Stryd model(s) to support in v1 (old Stryd, Stryd Duo, or both — Duo is two pods?).
4. Reserve 192.168.1.190 for the ClawBox in the router (fixed address).
5. The IMS PIN goes into the app's settings (stored on the phone only).
6. Units: miles (default) or km.
7. Split texts: who receives them, default split (1 mi?), which fields, and whether the race-day device is the Kompakt or a small phone (Jelly Star).

## 13. Milestones
1. Phone checks (§2) + project skeleton + BLE parsers with tests.
2. Recording service + JSONL + live screen; indoor test.
3. FIT writer + recovery; 1-hour run test.
4. Server inbox endpoints + IMS auto-import; home sync test.
5. Battery and 36-hour test; v1 done.
6. Split texts (§14) + Race mode; test with a 5-mile run texting Jacob's own number.
