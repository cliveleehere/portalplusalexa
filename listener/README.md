# Portal Listener

Independent local wake detection for this first-generation Portal+ (Android 9, arm64). Say **Alexa** or **Hey Alexa**, then ask your question. With transcription off, wait for the Alexa cue first. Open **Portal Listener** in Immortal to pause or resume. The preference survives reboot. Boot initialization can take about a minute.

The listener has microphone, foreground service and boot permissions, not internet access. It processes 16 kHz mono samples in memory, does not save recordings or transcripts, and releases the microphone before invoking the installed Amazon Falcon client. Amazon handles the request under your Alexa account settings. False activations are possible. Use the device privacy switch to mute.

The small visible indicator on Android's simulated display is required by this firmware. Its configuration is 160x120/120. When listening is paused, the display shows only **Paused**. While listening, it stays black until a wake phrase matches. Listener then shows a round mint microphone badge for 1.5 seconds and plays a quiet Android confirmation click. The badge position shifts once a minute to reduce image retention. While the microphone is muted, another recording is visible before capture, or Android reports a call, the listener waits. It retries failed or silent inputs and resets the recognizer between sessions. It does not reboot the device, override mute, or force-stop other apps.

## Build and install

In Portal Listener, turn off **Also wake on "Alexa" alone** to accept only **Hey Alexa**. Both phrases are enabled by default. The switch takes effect without restarting and the setting survives reboot.

In **Portal Listener**, use **Transcribe full command** to choose how requests are handed off. On (the default), say the wake phrase and request together or pause briefly. **Wait after wake word** sets how long Listener waits for the first recognized words after Vosk finalizes the wake phrase alone (1.0–8.0 seconds in 0.1-second steps, default 3.0). The setting is saved across restarts and disabled when transcription is off. The overall capture limit remains 10 seconds from wake detection. **Silence timeout** applies in both modes: it controls when Listener returns if Falcon does not respond. With **Portal Listener typed requests** accessibility enabled, the listener transcribes locally and sends the text using Falcon's **Send a message to Alexa** field. Falcon and Amazon then handle the submitted text. Off, the wake phrase opens Falcon's microphone without transcribing the command; wait for Alexa's cue before speaking. If transcription or the field is unavailable, the listener also falls back to Alexa's microphone. The switch takes effect on the next wake and survives reboot.

If Android's Accessibility settings don't list the service, use ADB to append `local.portal.listener/local.portal.listener.Listener$AlexaTextInput` to the colon-separated `enabled_accessibility_services` secure setting, preserving existing entries. Accessibility must also be enabled (`accessibility_enabled` set to `1`). To turn off only typed requests, remove that one entry.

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
