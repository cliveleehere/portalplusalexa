# Alexa wake detection for Portal+

Use **[Portal Listener](listener/README.md)** on a first-generation Portal+ running Android 9 (arm64). It recognizes “Alexa” and “Hey Alexa” locally, and hands requests to the installed Amazon Falcon client. It does not replace Alexa or provide an Amazon account.

1. Check the [requirements and build instructions](listener/README.md#build-and-install). APKs and model files are not included in Git.
2. Follow the [device setup](listener/README.md#device-setup), including the display check and disabling any older wake components.
3. Open **Portal Listener** in Immortal, select **Start listening**, and grant microphone access. If the button already says **Pause listening**, detection is enabled.

## Ask Alexa

Say **Alexa** or **Hey Alexa**. The mint microphone badge stays visible while Portal Listener waits for and records your command. With transcription off, it briefly confirms wake detection before Falcon takes over.

- **Transcribe full command on (default):** Enable **Portal Listener typed requests** in Android Accessibility. Say “Alexa, what’s the weather?” or pause after “Alexa” and listen for the Soft Spring cue. Listener transcribes locally and sends the command to Falcon. **If no command is recognized, Falcon stays closed** and listening resumes.
- **Transcribe full command off:** The wake phrase opens Falcon immediately. Wait for Alexa’s own cue before speaking. Portal Listener does not play Soft Spring in this mode.

**Wait after wake word** defaults to 3 seconds (adjustable from 1 to 8 seconds). The 10-second speaking window starts with the first recognized command words. **Command grace period** adds 0.0–3.0 seconds after a segment to catch continued speech (default 0.9 seconds). **Wake sound volume** defaults to 75%. Release the slider to preview the sound, or set it to 0% to mute it without changing system volume.

## Second display

The small black window keeps the microphone available on this firmware. If it gets enlarged, tap **Reset second display to small** to restore it to 80 × 60 pixels. With the accessibility service connected, it moves to a random spot along the left or right edge, away from the corners. Reset requires a [one-time ADB permission](listener/README.md#device-setup).

Wake detection runs without USB. Amazon handles requests sent to Falcon. False activations are possible. Use **Pause listening** to stop detection or the hardware privacy switch to mute.

## Legacy: Alexa Wake

[Alexa Wake](alexa-wake/README.md) is retained for reference and rollback only. Do not install it alongside an active Portal Listener or run the old USB watchers during normal use.

## DISCLAIMER NOTICE
**THIS WAS 100% VIBECODED!! Use at your own risk. I assume no responsibility for any damage this may cause, either directly or indirectly.**
