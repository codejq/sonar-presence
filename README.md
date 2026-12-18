# Sonar Presence

An Android app that uses the phone's own speaker and microphone as an active sonar to tell whether a person is in the room right now, moving or sitting still. No extra hardware, no camera, no heartbeat sensing.

The phone plays a quiet, repeating near-ultrasonic chirp (18 to 22 kHz by default), records the echoes, turns them into a range-time map of what changes in the room, and a small neural network classifies each 2.7 second window as **empty**, **still person** or **moving person**.

> Status: research prototype. The model shipped in the app is a placeholder trained only on simulated echoes. It will not be reliable in a real room until you record your own sessions and retrain (about 30 minutes of recording, steps below).

## How it works

| Step | Where | What |
|---|---|---|
| 1. Transmit | C++ (Oboe) | Linear chirp 18 to 22 kHz, 10 ms long, repeated every 2048 samples (42.7 ms at 48 kHz). Maximum range 7.3 m. |
| 2. Capture | C++ (Oboe) | Microphone in Unprocessed mode at the same rate, lock-free ring buffer, float32 WAV. |
| 3. Echo profile | Kotlin `EchoProcessor` | Matched filter per chirp period (FFT), band-limited envelope, aligned on the direct speaker-to-mic path so clock drift and latency do not matter. |
| 4. Features | Kotlin `FeatureExtractor` | 64 periods x 128 range bins (0.23 to 3.9 m). The window mean is removed, so walls and furniture cancel and only motion and breathing remain. Values are in dB relative to the window median, so no empty-room calibration is needed. |
| 5. Classify | Kotlin `CnnModel` | 4-layer CNN (about 20k weights) in pure Kotlin, loaded from a small `.spnn` file. A new result every 8 periods (about 0.34 s), smoothed, with hysteresis for the person / no person decision. |

The same signal processing exists in Python (`python/sonar`) for training. Golden test data checks that the Kotlin code gives the same numbers as Python.

## Repository layout

```
android/              Android Studio project
  app/                the app: UI, foreground service, recording, live detection
    src/main/cpp/     Oboe audio engine (C++), JNI bridge
  dsp/                pure Kotlin/JVM library: chirp, echo processing, features, CNN, device check
python/
  sonar/              signal processing, features, simulator, model export
  scripts/            train.py, plot_session.py, simulate_sessions.py, export_golden.py
  tests/              pytest
models/               trained placeholder model (.keras, .tflite, .spnn) and training report
```

## Build the app

Needs Android Studio (Ladybug or newer) with Android SDK 35, NDK (any recent version, side-by-side) and CMake 3.22.1, all installable from the SDK Manager.

1. Open the `android` folder in Android Studio and let Gradle sync. Oboe 1.9.0 comes from Maven Central as a prefab package, so nothing else to download.
2. Plug in a phone (Android 8.0 or newer) and press Run. Or from a terminal: `cd android && ./gradlew :app:assembleDebug`, the APK is in `app/build/outputs/apk/debug/`.
3. Run the pure Kotlin tests (no phone needed): `./gradlew :dsp:test :web:test`.

No Android Studio? Every push to `main` builds the app in GitHub Actions: open the repository's **Actions** tab, pick the latest green **Android** run and download the `android-<number>` artifact. It holds `app-debug.apk` (install this one), `app-release.apk` and the AAB.

Without signing secrets the release build is signed with the debug key so it installs directly. CI signs it with the app's upload key (see Releases below).

## Use the app

The app has one main screen and three small ones (English and Arabic).

1. **Home.** Press **Start**. The big card says *Room is empty*, *Someone is here* (still) or *Someone is moving*, with how sure the model is. Press **Stop** to end. Tick **Save this session to Recordings** to keep what it heard. *Show echo view* opens the live range-time map for the curious.
2. **Record** (for training). Pick what will be in the room (empty, someone still, someone moving), pick a length (30 s to 5 min) and press **Start recording**. A countdown gives you time to leave the room or take your place.
3. **Recordings.** Every recording with its type, date and length. Open one to see an echo picture and what the model detected over time, play it, rename it, change its type, share it (zip for training, or the WAV alone) or delete it. The share button at the top zips everything.
4. **Settings.** Browser access, sound check, loudness, language, countdown, and the signal settings under *Advanced*.

The first time, the home screen shows a short guide, and it offers to turn the media volume up when it is low.

Tips:
- Put the phone on a stable surface, speaker and mic facing the room, and do not touch it while it runs.
- Some people, especially children, and most pets can hear 18 kHz. Run the sound check and keep the loudness low.
- Moving the phone or the furniture changes the echoes. The feature design removes static echoes, but a retrain with data from your room is still the biggest improvement.

## Browser access (built-in web server)

Settings > **Browser access** starts a small web server in the app (off by default). The app shows an address such as `http://192.168.1.20:8080` and a 6-digit PIN. Open the address in a browser on a computer or another phone on the same Wi-Fi (or the phone's hotspot) and enter the PIN. The page shows the live result and a short history, starts and stops the sonar, records labelled sessions, and lists recordings with zip and WAV downloads, delete, and *Download all*.

- Protection: PIN login with a random session cookie (HttpOnly, SameSite=Strict); after 5 wrong PINs the login locks for 1 minute, doubling each time up to 15 minutes. **New PIN** logs every browser out. Every change needs a custom header that other web sites cannot send, and recording names are checked so a request cannot reach other files.
- It is plain HTTP on your local network, so use it on a network you trust. Nothing goes through the internet.
- While it is on, the app keeps a notification with the address (and a button to turn it off) and keeps the phone's CPU and Wi-Fi awake, which uses more battery.
- The port (default 8080) can be changed in Settings.
- The server code is a separate pure Kotlin module (`android/web`) with its own tests.

API, for scripts (all `/api` routes except login need the `sonar_session` cookie; POSTs need the header `X-Sonar: 1`):

| Method and path | What |
|---|---|
| `POST /api/login` (`pin=…`) | log in, sets the cookie |
| `GET /api/status` | live state: `state` (`idle`, `starting`, `countdown`, `empty`, `still`, `moving`, `no_model`), probabilities, volume, errors |
| `POST /api/start` (`mode=live`, optional `save=1`; or `mode=record`, `label=empty`/`still`/`moving`, `duration=60`) | start |
| `POST /api/stop` | stop |
| `GET /api/recordings` | list |
| `GET /api/recordings/<id>.zip`, `GET /api/recordings/<id>/rx.wav` | download |
| `POST /api/recordings/<id>/delete` | delete |
| `GET /api/export.zip` | all recordings |

## Record training data

Each recording is a folder in `Android/data/com.quantumbilling.sonarpresence/files/sessions/<date>_<label>/` with:

| File | Content |
|---|---|
| `metadata.json` | label, title, room, phone position, signal settings, device model, audio stream info, dropout counters |
| `tx_reference.wav` | one period of the transmitted chirp (float32) |
| `rx.wav` | microphone recording (float32, mono) |
| `timing.csv` | output and input timestamps, for checking latency |
| `detections.csv` | what the current model said during the recording |

A good first data set, per room and phone position:
- **empty**: 10 recordings of 60 s, room empty, door closed (use the countdown to leave).
- **still**: 10 recordings of 60 s, one person sitting or lying at different places and distances, breathing normally.
- **moving**: 10 recordings of 60 s, one person walking, standing up, gesturing.

Use the share button on the Recordings screen (or *Download all* in the browser page) to get them on your computer, then unzip into a folder, for example `data/`. The zip has the recording folders under `sessions/`. Sessions saved from the home screen are labelled *unlabeled* until you change their type; training skips them.

## Train your own model

```
cd python
pip install -r requirements.txt
python scripts/train.py --sessions ../data --out ../models --assets ../android/app/src/main/assets
```

- Splits by recording, not by window, so the validation score is honest. Read `models/training_report.txt`.
- Add `--synthetic 50` to mix in simulated sessions when you have little real data.
- Recordings must use the default 48 kHz and 2048-sample period (the defaults in the app).

To try a new model without rebuilding the app:

```
adb push models/presence_model.spnn /sdcard/Android/data/com.quantumbilling.sonarpresence/files/models/presence_model.spnn
```

The app prefers that file over the built-in one on the next start.

After changing feature code, run `python scripts/export_golden.py` and `./gradlew :dsp:test` to keep Python and Kotlin in step.

## Look at a recording

```
python scripts/plot_session.py ../data/20261212_101500_still \
    --baseline ../data/20261212_100000_empty --model ../models/presence_model.spnn --out still.png
```

Shows the static echo profile, the moving-target range-time map, the difference from an empty-room recording and the model's output over time. To try the tools without a phone: `python scripts/simulate_sessions.py --out /tmp/sim`.

## What has been tested and what has not

Tested:
- Python: 16 unit tests (signal, matched filter, alignment, features, simulator, file format).
- Kotlin DSP: 7 tests. Echo profiles, features and model output match Python on golden data (errors below 1e-3).
- Web server: 10 tests (request parsing, PIN lockout, login and header checks, recording names, a real socket round trip).
- The full Gradle build runs in GitHub Actions on every push and produces a debug APK.
- Placeholder model: 97.7% on simulated validation data (97.9% for person vs empty). This only shows the pipeline learns; simulated echoes are much cleaner than a real room.
- C++ audio engine: compiled and run against a mock of the Oboe API (ring buffer, WAV writer, start and stop).
- App Kotlin code: compiled against the Android 15 framework.

Not tested yet:
- Running on a real phone (the screens and the browser page have only been tried on an emulator, whose microphone hears no real echoes).
- Detection accuracy in a real room.

## Known limits

- Range is about 0.2 to 4 m from the phone. Through walls: no.
- A fan, curtains in a draught or a pet will look like movement.
- A person who is completely still and far away gives a very weak breathing echo. Expect misses there until the model is trained on real data.
- Phone audio stacks vary. Some phones filter or limit high frequencies even in Unprocessed mode, which the device check will show.

## License

MIT, see `LICENSE`.

## Releases and Google Play

The app is on Google Play as **Sonar Presence (Experimental)**, package `com.quantumbilling.sonarpresence`, published by Quantum Billing, LLC.

`.github/workflows/android.yml` builds a signed AAB and APK on every push to `main`, runs the DSP tests and checks that the native libraries are aligned for 16 KB memory pages. To publish a new version to Google Play (production), push a tag:

```
git tag v0.2.0 && git push origin v0.2.0
```

The tag becomes the version name and the run number the version code. A manual run of the workflow can also publish (tick `publish`) or capture store screenshots on an emulator (tick `screenshots`).

Repository secrets: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEYSTORE_TYPE` (upload key) and `GOOGLE_PLAY_JSON_KEY` (Play service account).

Privacy policy: https://codejq.github.io/sonar-presence/privacy.html
