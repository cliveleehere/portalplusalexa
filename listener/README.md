# Portal Listener

Independent local wake detection for this first-generation Portal+ (Android 9, arm64). Say **Alexa** or **Hey Alexa**, then ask your question. With transcription off, wait for the Alexa cue first. Open **Portal Listener** in Immortal to pause or resume. The preference survives reboot. Boot initialization can take about a minute.

Listener uses microphone, foreground service and boot permissions, plus Android’s audio settings permission to temporarily lower media volume. It has no internet permission. It processes 16 kHz mono samples in memory, does not save recordings or transcripts, and releases the microphone before invoking the installed Amazon Falcon client. Amazon handles the request under your Alexa account settings. False activations are possible. Use the device privacy switch to mute.

## Wake words and commands

Turn off **Also wake on "Alexa" alone** to require **Hey Alexa**. Both wake phrases are enabled by default. Changes take effect on the next wake and survive reboot.

- **Transcribe full command on (default):** Say the command with the wake phrase or pause briefly. If Listener recognizes only the wake phrase, it waits for a command, then resumes listening without opening Falcon. With **Portal Listener typed requests** enabled in Android Accessibility, recognized commands go to Falcon’s **Send a message to Alexa** field. If text entry is unavailable after a command is recognized, Falcon can open its microphone instead.
- **Transcribe full command off:** The wake phrase opens Falcon immediately. Wait for Alexa’s cue before speaking.
- **Wait after wake word** gives you time to start a command. In “Alexa … turn on the lights,” it covers the pause after “Alexa.” You can speak immediately. Increase it if Listener closes too soon, or shorten it to return to listening sooner after an accidental wake. Choose 1.0–8.0 seconds in 0.1-second steps (default 3.0). If no command is recognized, nothing is sent.
- **Command grace period** gives you time to continue after the recognizer thinks you’ve finished. In “turn on the lights … in the kitchen,” increase it if the last part gets cut off. Shorten it for a quicker response. Choose 0.0–3.0 seconds in 0.1-second steps (default 0.9). At 0.0 there’s no fixed extra wait, but voice activity can still keep the mic open.
- **Wake sound volume** controls the Soft Spring cue (default 75%). Release the slider to preview it. Set it to 0% to mute the cue without changing system volume. Both the slider and the wait setting are disabled when transcription is off.
- **Playback volume while listening** defaults to 15% of the current Android media volume setting. With transcription on, Listener lowers active media after wake detection and restores it when capture ends, including cancellation and timeout. It leaves manual volume changes alone if the level differs at restore time. Set 100% to disable or 0% to mute. Positive values round to the nearest volume step (minimum one if not muted). Bluetooth A2DP and wired headsets are skipped. This does not cancel echo or help detect the initial wake word. A force-stop during capture can leave media volume low.

Both timing controls are disabled when transcription is off. Neither changes the 10-second command limit, which starts with the first recognized command words and does not restart after a pause. Diagnostic logs report wake candidate confidence, timing, stop reasons and text-entry failures, not spoken words or audio.

## Live transcription

With **Transcribe full command** on and **Portal Listener typed requests** connected in Android Accessibility, Listener shows a top-center banner after the wake word. Anyone looking at the screen can read your command. Open **Command capture → Live transcription** to turn the banner off (on by default), choose Small, Medium (default) or Large text, or try **Preview banner** with sample text. The preview does not send a request.

The banner follows the mic colors: mint while waiting, blue during speech and amber during pauses. Provisional words can change as you speak. Only the newest two lines are shown, but earlier words remain part of the command. Tap the live banner to cancel, or hold the mic badge to report a false wake.

The final recognized text appears in white for 2 seconds by default. Set **Final text** to 0–5 seconds; 0 hides the final text. This display does not delay the command or confirm that Alexa received it. Final text cannot be tapped to cancel. Listener does not save the transcript or write it to diagnostic logs.

## Custom voice commands

With **Transcribe full command** enabled, say the wake word followed by:

- **Nevermind** (or **never mind**): dismiss the command without opening an app or sending it to Alexa.
- **Calendar**: open the installed app named **PortalHub** (also matches **Portal Hub**). If its launcher name differs, select it manually.

Under **Command capture → Custom commands**, choose **Add command**, enter the full spoken phrase, and select an installed app. Tap an existing command to change its app or remove it; **Calendar** can be reset to PortalHub. Matching ignores case and extra whitespace but requires the whole phrase. Commands without a match still go to Alexa. If a matched app is unavailable, the command stays local.

## Wake sensitivity and diagnostics

**Wake sensitivity** controls the Vosk branch in Standard and Combined. It is disabled in Personal. Normal (75%) preserves the original setting. Try Sensitive (65%) or Very sensitive (55%) for missed wakes, or Conservative (85%) for fewer false activations. The choice is saved immediately and does not change the requirement for “Hey” if short wakes are off.

**Listener diagnostics** shows a live RMS mic level in dBFS (closer to zero is louder), wake scores, buffered audio duration, time from wake to first recognized command words, and the previous capture duration and stop reason. The meter uses the existing recording stream only while the panel is open. A dash means there is no recent reading. Opening the panel never starts listening.

Counts are in memory for this app process. Rejections count candidate events, not distinct attempts: partial results are rate-limited and may later become accepted. A wake that never produces an Alexa candidate cannot be counted. No audio or recognized text is stored by diagnostics.

## Speech and noise

**Voice activity after wake** is on by default in transcription mode. A local detector compares short frames with the recent noise floor and checks for speech-like periodicity. It can extend a wait while recognition catches up, but cannot trigger a wake or submit a command by itself. Background voices can extend a wait. The first half second of live audio after an audible cue is ignored for activity decisions only, not transcription. The 10-second command limit still applies. A zero grace period removes the fixed delay but does not override active speech.

**Software noise suppression** offers Off, Low, Medium (default) and High. It learns steady background noise by frequency while idle and holds that estimate during command capture and active trials. It works locally on wake detection, training and transcription. It adds 16 ms of delay when enabled. Try Low or Off if quiet words are missed. The live mic meter measures input before this filter; the idle noise floor reflects the filtered stream.

**Ignore speech playback during replies** optionally suppresses new wakes while Android reports speech playback after a handoff, until turn completion or 30 seconds. This can block interruptions and other apps’ speech; untagged audio may still get through.

## Train wake word and report false wakes

Open **Wake detection → Train wake word · profiles**. Previous examples appear under **Household**. Rename it if the examples are yours, or disable it and create separate profiles if several people used it. Use **Add profile** for each person and tap the profile name to switch who you are editing. Selecting a profile does not disable the others. You can rename, disable, re-enable or delete a profile without removing other people's examples.

With listening on, tap **Record Alexa** and say just “Alexa” once in three seconds. Try 5–10 examples per person at different distances. Use a quiet room: enrollment checks duration, not the word spoken. Normal wake actions are suspended while training. Two close matches within the same enabled profile are required; samples from different profiles do not count together. This is not speaker authentication.

Choose **Detector** under **Wake detection**:
- **Standard · Vosk** (default, including upgrades): use the Vosk wake grammar alone. Feedback is saved but does not change Standard decisions.
- **Personal**: continuously match the microphone stream against enabled profiles locally, independently of Vosk wake recognition. Vosk still transcribes commands if enabled.
- **Combined**: run both detectors. Classic accepts the first qualifying result; Weighted adjusts how much evidence each detector needs. This can catch misses but can also introduce more false triggers and costs more CPU. Shared false-wake examples can veto similar matches in Personal and both branches of Combined.

Personal and Combined require at least two recordings in one enabled profile and **Also wake on "Alexa" alone**. Requiring “Hey” switches back to Standard because the saved examples contain “Alexa” only. Removing the last eligible profile also restores Standard. Re-select your preferred detector after restoring eligibility.

**Across the room?** Open Portal Listener, check the last wake time below the listening button, and tap **Mark last wake as false**. This saves the same negative example as holding the mic, without cancelling a request. The app keeps only the fingerprint and time of the latest accepted wake in memory until another wake replaces it or the app process ends. Benchmarks and rejected candidates do not replace it. A wake can only be marked once; **Undo last false wake** makes it available again if it is still the latest.

**Tap the visible mic** to cancel a pending request without learning. **Hold it** to cancel and save the detected wake sound as a negative example. These gestures use the main-screen accessibility badge; a request already sent to Falcon cannot be recalled, especially with transcription off. If wake timing is missing or too short, the app cannot save feedback. Check the confirmation message.

The **Last wake** line shows the detector that accepted the wake. In Weighted mode it also names the other detector when both agreed.

**Train wake word** manages up to eight named profiles with 20 voice examples each. **Undo last voice example** and **Clear this profile’s voice examples** affect only the selected profile. Neither removes shared filters.

## Combined detector balance

Under **Wake detection**, select **Combined** and tap **Combined balance**. Classic is the default, including after an upgrade. Enable **Use weighted detection**, drag toward Standard for guests or Personal for trained voices, then tap **Save**. Each side ranges from 20% to 80% in five-point steps. The initial split is 40% Standard / 60% Personal. **Reset to 50 / 50** balances preferences; switch Weighted off to return to Classic.

The percentages adjust thresholds rather than averaging unlike scores. Higher Vosk confidence is better; lower Personal acoustic distance is better. At Normal sensitivity and the initial split, Vosk can trigger alone at 79% confidence or higher, and Personal can trigger alone below 0.250 distance. Strong matches do not wait for the other detector.

Two borderline matches can also trigger if observed within 500 ms and their wake endpoints are within 400 ms of each other. Each must meet its own relaxed threshold (eight percentage points below the Vosk solo threshold, or 0.032 above the Personal distance limit). Filtered candidates do not contribute evidence. These settings are experimental, not calibrated probabilities. **Listener diagnostics** shows the split and whether the accepted match was solo or by agreement. A dash means no supporting score was used.

## Manage false wakes

Open **Listening & feedback → Manage false wakes** to see up to 100 filters shared by all profiles. The highlighted filter blocked a live wake candidate most recently. Other filters follow in order of last block, then filters with no recorded block appear newest saved first.

Each entry shows the sample duration, when it was saved and its last recorded block. Legacy filters without a creation date keep their original order relative to one another until they block a wake. Upgrades preserve the last block recorded by the previous version but cannot reconstruct earlier activity.

- **Delete** removes one filter after confirmation. **Undo last false wake** removes the newest saved filter, not necessarily the one highlighted.
- **Clear all false wakes** preserves profiles and sensitivity. Turn **Use false wake filters** off to bypass filtering without deleting anything. Standard mode never uses these filters.
- Listener skips near-duplicate reports. No filters expire or get replaced automatically. At capacity, remove a filter before reporting another wake.

Listener stores acoustic features and timing metadata in private preferences, not recordings or transcripts. Treat voice fingerprints as personal data.

### How filter matching works

Listener checks filters only after a detector finds a wake candidate. It skips incompatible durations and tries recently triggered filters first. During dynamic time warping (DTW), it stops comparing a filter once the remaining frames cannot bring the score below the rejection threshold. If several filters match, only the first gets credit. Tests, training and duplicate checks do not update priority or block times.

Synthetic tests on a first-generation Portal+ measured these median times for one 40-frame candidate against 100 filters:

| Scenario | Reference scan | Optimized scan |
| --- | ---: | ---: |
| No match, equal durations | 7.88 ms | 1.77 ms |
| No match, mixed durations | 2.58 ms | 0.60 ms |

A repeated match at the front of the optimized list took 0.081 ms. These timings measure filter checks, not total wake latency. The optimized matcher returned the same filter ID or no-match result as the reference in 1,000 randomized comparisons.

## Compare wake detectors

Open **Listener diagnostics → Test wake detection** while listening. Choose all enabled profiles or a single eligible profile when prompted. This does not change the live detector or enroll new samples. With no eligible profiles or “Hey” required, only Standard is scored. The existing microphone is used; Falcon handoff is suspended until the test closes.

1. Tap **Test wake** and say the displayed phrase once. Tap **Test no wake** for conversation or room noise without that phrase. Each trial lasts three seconds. Repeat at least ten times per type and condition; try different distances and TV noise.
2. Standard, Personal, Classic and Weighted use the same audio. Weighted uses the saved split even when Classic is active. Compare misses, false triggers, mean time to hit from trial start (including reaction time, in 100 ms steps), and recording-thread CPU time per trial. Standard timing includes checking feedback for Classic. Both Combined estimates include shared Vosk decoding and their respective profile matching, so don't add the rows together. VAD estimates speech activity, not recognition accuracy. Short trials do not measure false wakes per hour.
3. Note results before closing. **End test** discards scores and resumes your selected detector. Profiles and feedback are unchanged.

For a live log over USB, run:

    adb logcat -v time -s PortalListener:I

Filter for **Benchmark** to see trial labels, hit times, activity duration, threshold, noise floor and cumulative scores. For command timing, close the benchmark and repeat normal commands with **Voice activity after wake** on and off. Compare **Capture settings**, **Command speech detected**, **Command capture ended** (including **vadHoldMs**, additional audio time held solely by activity detection), and **Sent typed request**. A successful handoff does not verify transcription accuracy. The app does not log command text, recordings or the template.

For synthetic checks from the listener directory with a JDK on PATH:

    javac -encoding UTF-8 -d "$env:TEMP" SpeechLab.java WakeProfile.java VoiceBank.java PersonalDetector.java tests/SpeechLabTest.java tests/WakeProfileTest.java
    java -cp "$env:TEMP" local.portal.listener.SpeechLabTest
    java -cp "$env:TEMP" local.portal.listener.WakeProfileTest

Append `bench` to the last command to include synthetic filter timings. Results reflect the machine running the test, not the connected Portal+.

## Microphone and display

The firmware requires a visible activity for microphone access. Listener uses a small simulated display (`160x120/120`) that stays black while listening and shows **Paused** when paused.

With transcription on, the solid badge appears only after wake detection: mint while waiting, blue for speech activity, amber while checking for continuation. With voice activity off, blue follows recognition instead. It disappears when capture finishes, times out, or is interrupted. With transcription off, the badge confirms the wake for 1.5 seconds; Falcon handles listening. With the accessibility service connected, it chooses one of six positions at the upper right of the main screen without repeating the last position. Only the visible badge accepts feedback taps. Otherwise it appears on the translucent simulated display, where its position shifts once a minute.

Listener waits when the microphone is muted, another recorder is active before capture, or Android reports a call. It retries failed or silent inputs and resets the recognizer between sessions. It does not reboot the device, override mute, or force-stop other apps.

## Build and install

If Android's Accessibility settings don't list the service, use ADB to append `local.portal.listener/local.portal.listener.Listener$AlexaTextInput` to the colon-separated `enabled_accessibility_services` secure setting, preserving existing entries. Accessibility must also be enabled (`accessibility_enabled` set to `1`). Removing that entry also disables the main-screen badge and automatic display positioning.

Use Windows PowerShell with Android Studio JBR, SDK platform 37, Build Tools 36.0.0 and NDK 30.0.16248370. Check the paths in [build.ps1](build.ps1). The device needs Immortal and Amazon Falcon. Falcon's signing certificate is pinned in [Listener.java](Listener.java).

From this directory, download the dependencies below into a new `vendor` directory. Save the Android AAR as **vosk.aar** and the zipped model as **model.zip** without extracting it. The build checks both SHA-256 hashes.

Use your own PKCS12 signing key at **%LOCALAPPDATA%\PortalAlexaWake\signing.p12**. For a first build, create the directory and key only if you do not already have one:

    New-Item -ItemType Directory -Force "$env:LOCALAPPDATA\PortalAlexaWake"
    & 'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe' -genkeypair -storetype PKCS12 -keystore "$env:LOCALAPPDATA\PortalAlexaWake\signing.p12" -alias listener -keyalg RSA -keysize 3072 -validity 10000

Run **.\build.ps1** to produce **PortalListener.apk**. The signer prompts for the password unless the existing Windows-protected pass.dpapi file is present. Keep your key private and backed up; updates require the same signing key.

Dependencies: [Vosk Android 0.3.47](https://repo.maven.apache.org/maven2/com/alphacephei/vosk-android/0.3.47/) and [vosk-model-small-en-us-0.15](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip), Alpha Cephei, Apache License 2.0. See [Vosk source](https://github.com/alphacep/vosk-api) and [license](https://www.apache.org/licenses/LICENSE-2.0).

## Device setup

The signed APK already includes the recognizer and model. From this directory, with only this Portal connected, check the display configuration before installing:

    adb shell settings get global overlay_display_devices
    adb install -r PortalListener.apk
    adb shell appops set local.portal.listener GET_USAGE_STATS allow

Optional: to enable **Reset second display to small**, grant the app secure settings write access once:

    adb shell pm grant local.portal.listener android.permission.WRITE_SECURE_SETTINGS

The button recreates the 160x120/120 simulated display at half scale (80×60), then reattaches the indicator. With the typed requests accessibility service connected, a short drag moves the new window to a random left or right edge position in the middle half of the screen. Otherwise, drag the window manually. This briefly interrupts the indicator but preserves the listening preference. Other display configurations are left alone.

Usage access lets Portal Listener detect when an Alexa fullscreen response closes and Alexa returns to its listening screen. The listener checks activity transitions during its own Alexa handoff and does not save them. Without usage access, wake detection still works, but no app opens automatically after the response closes.

In **Portal Listener**, tap **After Alexa** and choose an installed app. The selection survives reboot. **Immortal (default)** preserves the original behavior and is also used if the selected app can't be opened. Finishing a spoken response alone doesn't trigger a switch; the fullscreen response must close.

Tap **Silence timeout** to set how long Alexa can remain without a fullscreen response before Portal Listener opens the selected destination. The timeout is configurable from 3 to 60 seconds and defaults to 12 seconds. It requires usage access and won't switch apps if you leave Alexa first.

If the display setting is missing (`null`), restore it with `adb shell settings put global overlay_display_devices 160x120/120`. Do not replace an unrelated existing display configuration. If Hey or the legacy apps are installed, stop any USB watchers and disable the installed legacy components before starting the listener. Skip commands for absent packages:

    adb shell pm disable-user --user 0 local.portal.alexawake
    adb shell pm disable-user --user 0 local.portal.dockhey
    adb shell pm disable-user --user 0 com.millennium
    adb shell pm enable local.portal.listener

Open Portal Listener in Immortal. If the button says **Pause listening**, it is already enabled. Otherwise select **Start listening** and allow microphone access. The small display stays black while listening. Say “Hey Alexa” and look for the microphone badge to confirm wake detection. Unplug USB once setup is complete.

## Restore the prior setup

Pause Portal Listener first. To switch back via USB, run:

    adb shell pm disable-user --user 0 local.portal.listener
    adb shell pm enable com.millennium
    adb shell pm enable local.portal.alexawake
    adb shell pm enable local.portal.dockhey
    adb reboot

Do not run both listeners at once. The older USB monitoring scripts are not needed.
