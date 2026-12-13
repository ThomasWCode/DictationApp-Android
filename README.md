# DictationApp for Android

Wispr Flow–style dictation for Android, ported from the [Windows DictationApp](https://github.com/ThomasWCode/DictationApp).
Tap into any text field and a small floating bubble appears at the edge of the screen, just above the keyboard. Tap
it (or hold it) and speak: your words are transcribed by AssemblyAI, cleaned up by Claude, and typed into the field.

- **The bubble**: a small circle that follows the keyboard, adjustable in size (50–160%) and idle opacity
  (20–100%). There is no full floating window on Android, only the bubble.
  - **Tap**: hands-free. The bubble becomes a pill with **✕** (discard), a live level meter, and **✓** (insert),
    with **→|** under the ✓ to insert a shortened version: what speaking added is cut, every detail kept.
  - **Hold**: push-to-talk; release to insert. Slide your finger away before releasing to discard.
  - **Drag**: it snaps to the nearest edge and remembers its height above the keyboard. Drop it on the
    **Hide 10 min** target at the bottom to snooze it.
  - Red while listening, breathing blue while finishing, grey when offline, an amber ring when cleanup was skipped.
  - Hidden in password, PIN, number and phone fields, and in any app you list.
- **Same pipeline and settings as Windows**: AssemblyAI Universal-3.5 Pro streaming with the personal dictionary
  as key terms; Claude Haiku 5.5 cleanup (None/Light/Medium/High) and tone (Neutral/Formal/Casual) with the same prompt, fallback
  chain and output validation; optional app rules per app package or website (none by default: every app follows your defaults until you
  add it, e.g. Gmail formal or WhatsApp casual).
- **For Decrastination's chat**: its mic asks DictationApp for the words, shown on DictationApp's own pill over the
  chat and handed back to it (see [features](docs/features.md#dictation-for-another-app)).
- **History**: searchable, with audio playback, Copy, Insert, Retry (failed dictations), Undo AI edit, Delete,
  retention settings and a cost estimate. **Correct last dictation** turns your fixes into dictionary terms.

Docs: [features](docs/features.md) · [implementation](docs/implementation.md) · [decisions](docs/decisions.md) ·
[manual test checklist](docs/manual-test-checklist.md)

## Install (debug APK, personal use)

The app is built as a debug APK and is not signed for the Play Store.

1. Build it on this computer (below) and install it over the installed app:
   ```powershell
   adb install -r app\build\outputs\apk\debug\app-debug.apk
   ```
   Copying the APK to the phone and opening it also works (allow "Install unknown apps" for your file manager).
2. Open **DictationApp**. The Home screen lists what is left to set up:
   - **AssemblyAI key** (Settings › API & models). **Anthropic key** is optional but needed for cleanup and tone.
   - **Microphone**: tap Allow.
   - **Bubble (accessibility service)**: tap Turn on, choose **DictationApp bubble** and switch it on.
     If the APK was installed from a file (not with adb), Android 13+ blocks this as a *restricted setting*:
     open **App info**, tap **⋮ › Allow restricted settings**, then switch the service on.
   - **Keep running** (optional): exempts the app from battery optimisation, which Samsung phones need so the
     bubble is not shut down in the background.
3. Tap the **Try it** field on the Home screen, then tap the bubble and speak.

Android restarts the accessibility service after a reboot on its own, so there is no autostart setting.

## Build

Requirements: JDK 17 (Android Studio's bundled JDK 21 also works) and the Android SDK with platform 35.

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.20.8-hotspot"
.\gradlew testDebugUnitTest      # JVM and Robolectric tests
.\gradlew assembleDebug          # app\build\outputs\apk\debug\app-debug.apk
```

Debug builds are signed with this computer's `~/.android/debug.keystore`, and Android installs an update only over
an app with the same signature. So build on this computer, or copy `debug.keystore` to a new computer before
building there. **Never uninstall** to get round a signature mismatch: uninstalling deletes the settings, the
Keystore key that decrypts the API keys, and the whole History. Keystores are kept out of the repository
(`.gitignore`), and CI does not publish APKs for the same reason.

To back up the settings and History first (the debug build allows `run-as`; `cmd /c` keeps PowerShell from
re-encoding the binary output):

```powershell
cmd /c "adb exec-out run-as com.thomaswcode.dictationapp tar c files databases > dictationapp-backup.tar"
```

The API keys in a backup are encrypted with a Keystore key that never leaves the phone, so after a reinstall they
have to be entered again.

Porting rule: this app and the Windows app share their core design line by line. A change to shared behaviour
(session lifecycle, cleanup, retry, history, settings, formatting) is made in both repositories in the same round,
each with its own regression test, and a deliberate difference is recorded in both `docs/decisions.md` files.

## Debug hooks (adb)

The debug build has an adb-only receiver (guarded by the `DUMP` permission, which only the adb shell holds):

```powershell
$pkg = "com.thomaswcode.dictationapp"
# Store keys without typing them on the phone: write them to the app's private files (never on the command line),
# then the app encrypts them into its settings and deletes the file
"{`"assemblyai`":`"$env:ASSEMBLYAI_API_KEY`",`"anthropic`":`"$env:ANTHROPIC_API_KEY`"}" | adb shell run-as $pkg sh -c 'cat > files/keys.json'
adb shell am broadcast -n $pkg/.debug.DebugReceiver -a $pkg.debug.SET_KEYS --ez file true
# Push a 16-bit WAV the app can read
adb push sample.wav /sdcard/Android/data/$pkg/files/sample.wav
# Stream it and log every turn (see Settings › About › Share today's log, or logcat -s DictationApp)
adb shell am broadcast -n $pkg/.debug.DebugReceiver -a $pkg.debug.STREAM_TEST --es path /sdcard/Android/data/$pkg/files/sample.wav
# Full dictation into whatever field has focus after 5 s (the Windows --simulate)
adb shell am broadcast -n $pkg/.debug.DebugReceiver -a $pkg.debug.SIMULATE --es path /sdcard/Android/data/$pkg/files/sample.wav --ei delay 5
# Log the focused field's structure to logcat (add --ez text true for its text, --eia probe 1,5 to test cursor moves)
adb shell am broadcast -n $pkg/.debug.DebugReceiver -a $pkg.debug.DUMP_FOCUS
# Log every window the service can see and how much of it (an app hiding its views shows a window with no tree)
adb shell am broadcast -n $pkg/.debug.DebugReceiver -a $pkg.debug.DUMP_WINDOWS
```

## Layout

```
app/src/main/java/com/thomaswcode/dictationapp/
  core/        pure Kotlin, no android.*: the port of DictationApp.Core (cleanup, transcription, dictionary,
               rules, history model, settings, session orchestrator)
  platform/    Android adapters: accessibility service + bridge, bubble overlay, AudioRecord capture,
               SQLite/FTS4 history, Keystore secrets, logging
  ui/          Jetpack Compose app: Home, History, Settings
app/src/debug/ adb test hooks
app/src/test/  JUnit + Robolectric tests (ported from the Windows test suite)
```
