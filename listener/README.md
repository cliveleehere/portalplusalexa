# Portal Listener

Independent local wake detection for this first-generation Portal+ (Android 9, arm64). Say **Alexa** or **Hey Alexa**, then ask your question. With transcription off, wait for the Alexa cue first. Open **Portal Listener** in Immortal to pause or resume. The preference survives reboot. Boot initialization can take about a minute.

The listener has microphone, foreground service and boot permissions, not internet access. It processes 16 kHz mono samples in memory, does not save recordings or transcripts, and releases the microphone before invoking the installed Amazon Falcon client. Amazon handles the request under your Alexa account settings. False activations are possible. Use the device privacy switch to mute.

## Wake words and commands

Turn off **Also wake on "Alexa" alone** to require **Hey Alexa**. Both wake phrases are enabled by default. Changes take effect on the next wake and survive reboot.

- **Transcribe full command on (default):** Say the command with the wake phrase or pause briefly. If Listener recognizes only the wake phrase, it waits for a command, then resumes listening without opening Falcon. With **Portal Listener typed requests** enabled in Android Accessibility, recognized commands go to Falcon’s **Send a message to Alexa** field. If text entry is unavailable after a command is recognized, Falcon can open its microphone instead.
- **Transcribe full command off:** The wake phrase opens Falcon immediately. Wait for Alexa’s cue before speaking.
- **Wait after wake word** controls how long Listener waits for the first recognized words after local wake detection. The wake detector accepts a leading unknown sound before the wake phrase and requires 0.75 confidence for Alexa. Its word timing separates the command from the wake phrase without asking the transcriber to recognize the wake phrase again. Choose 1.0–8.0 seconds in 0.1-second steps (default 3.0). The 10-second command limit starts when the recognizer first detects command words, not at wake detection. Continuing after a pause does not restart the timer.
- **Command grace period** sets how long to wait after the recognizer finalizes a segment. Choose 0.0–3.0 seconds in 0.1-second steps (default 0.9). A longer grace period accommodates pauses but delays sending; 0.0 sends immediately. The setting is saved and disabled when transcription is off. Diagnostic logs report wake candidate confidence, timing, stop reasons and text-entry failures, not spoken words or audio.
- **Wake sound volume** controls the Soft Spring cue (default 75%). Release the slider to preview it. Set it to 0% to mute the cue without changing system volume. Both the slider and the wait setting are disabled when transcription is off.

## Microphone and display

The firmware requires a visible activity for microphone access. Listener uses a small simulated display (`160x120/120`) that stays black while listening and shows **Paused** when paused.

With transcription on, the solid mint microphone badge stays visible from wake detection through the pause and command capture. It disappears when capture finishes, times out, or is interrupted. With transcription off, the badge confirms the wake for 1.5 seconds; Falcon handles listening. With the accessibility service connected, it chooses one of six positions at the upper right of the main screen without repeating the last position or intercepting taps. Otherwise it appears on the translucent simulated display, where its position shifts once a minute.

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

Open Portal Listener in Immortal. If the button says **Pause listening**, it is already enabled. Otherwise select **Start listening** and allow microphone access. The small display stays black while listening. Say “Hey Alexa” and look for the mint microphone badge to confirm wake detection. Unplug USB once setup is complete.

## Restore the prior setup

Pause Portal Listener first. To switch back via USB, run:

    adb shell pm disable-user --user 0 local.portal.listener
    adb shell pm enable com.millennium
    adb shell pm enable local.portal.alexawake
    adb shell pm enable local.portal.dockhey
    adb reboot

Do not run both listeners at once. The older USB monitoring scripts are not needed.
