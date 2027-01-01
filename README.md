# Alexa wake detection for Portal+

Use **[Portal Listener](listener/README.md)** on a first-generation Portal+ running Android 9 (arm64). It recognizes “Alexa” and “Hey Alexa” locally, and hands requests to the installed Amazon Falcon client. It does not replace Alexa or provide an Amazon account.

1. Check the [requirements and build instructions](listener/README.md#build-and-install). APKs and model files are not included in Git.
2. Follow the [device setup](listener/README.md#device-setup), including the display check and disabling any older wake components.
3. Open **Portal Listener** in Immortal, select **Start listening**, and grant microphone access. If the button already says **Pause listening**, detection is enabled.

## Ask Alexa

Say **Alexa** or **Hey Alexa**. The mic badge appears after wake detection: mint while waiting, blue during speech and amber during pauses. With transcription off, it briefly confirms wake detection before Falcon takes over.

- **Transcribe full command on (default):** Enable **Portal Listener typed requests** in Android Accessibility. Say “Alexa, what’s the weather?” or pause after “Alexa” and listen for the Soft Spring cue. Listener transcribes locally and sends the command to Falcon. **If no command is recognized, Falcon stays closed** and listening resumes.
- **Transcribe full command off:** The wake phrase opens Falcon immediately. Wait for Alexa’s own cue before speaking. Portal Listener does not play Soft Spring in this mode.

Under **Command capture**, choose the setting that matches where you pause:

- **Before your command:** Increase **Wait after wake word** if Listener stops while you’re thinking after “Alexa” (1.0–8.0 seconds, default 3.0). You can speak immediately. The separate 10-second command limit starts with your first recognized words.
- **During your command:** Increase **Command grace period** if “turn on the lights … in the kitchen” gets cut off after “lights” (0.0–3.0 seconds, default 0.9). Shorten it for a faster response.

**Wake sound volume** defaults to 75%. Release the slider to preview the sound, or set it to 0% to mute it without changing system volume.

**Wake sensitivity** defaults to Normal (75%). Open [Listener diagnostics](listener/README.md#wake-sensitivity-and-diagnostics) to check mic levels, wake scores and command timing before changing sensitivity.

[Listener diagnostics → Test wake detection](listener/README.md#compare-wake-detectors) compares Standard (Vosk), Personal, Combined Classic and Combined Weighted on the same audio without sending test requests to Falcon.

[Train wake word](listener/README.md#train-wake-word-and-report-false-wakes) saves local acoustic examples. Start with five recordings of “Alexa” per named profile. Choose Standard for Vosk alone (default), Personal for independent profile matching, or Combined for both. Tap the mic to cancel a pending request, or hold to report a false wake. If the mic has disappeared, check the timestamp and tap **Mark last wake as false** on the main screen.

### Combined detector balance

Select **Combined**, then open **Combined balance**. Classic (default) accepts the first qualifying match. Turn on **Use weighted detection** to favor Standard for guests or Personal for trained voices. The slider starts at **40% Standard / 60% Personal**. These are preferences, not accuracy estimates. A strong match can trigger immediately; two weaker matches can [agree on the same wake](listener/README.md#combined-detector-balance).

### False wake filters

**Personal** and **Combined** can block sounds similar to previous false wakes. **Standard** saves reports but does not use them. All profiles share up to 100 filters, separate from the 20 voice examples per profile. Near-duplicate reports do not use another slot.

Open [Listening & feedback → Manage false wakes](listener/README.md#manage-false-wakes) to see which filter blocked a wake most recently. If Listener starts missing your wake word, turn off **Use false wake filters** to compare without losing data. You can delete one filter, undo the newest report, or clear all filters without affecting voice profiles.

## Speech and playback

- **Live transcription:** With full command transcription and **Portal Listener typed requests** enabled, a banner at the top of the screen shows what Listener hears. Tap it during capture to cancel. Under **Command capture → Live transcription**, preview the banner, change text size and final display time, or turn it off.
- **Steady background noise:** Under [Speech and noise](listener/README.md#speech-and-noise), **Software noise suppression** filters microphone audio locally for wake detection and transcription. Start with **Medium** (default). Try **High** for persistent fan noise, or **Low** or **Off** if Listener misses quiet words.
- **Music playing on the Portal+:** With transcription on, **Command capture → Playback volume while listening** lowers active media to **15%** of its current volume setting after the wake word is detected. Listener restores the volume when capture ends. Set **0%** to mute or **100%** to disable ducking. Ducking does not help Listener hear the initial wake word.
- **Alexa waking Listener during a reply:** Enable **Speech and noise → Ignore speech playback during replies**. This can also prevent you from interrupting Alexa. It blocks wakes during detected speech playback rather than cancelling echo.

## Second display

The small black window keeps the microphone available on this firmware. If it gets enlarged, tap **Reset second display to small** to restore it to 80 × 60 pixels. With the accessibility service connected, it moves to a random spot along the left or right edge, away from the corners. Reset requires a [one-time ADB permission](listener/README.md#device-setup).

Wake detection runs without USB. Amazon handles requests sent to Falcon. False activations are possible. Use **Pause listening** to stop detection or the hardware privacy switch to mute.

## Legacy: Alexa Wake

[Alexa Wake](alexa-wake/README.md) is retained for reference and rollback only. Do not install it alongside an active Portal Listener or run the old USB watchers during normal use.

## DISCLAIMER NOTICE
**THIS WAS 100% VIBECODED!! Use at your own risk. I assume no responsibility for any damage this may cause, either directly or indirectly.**
