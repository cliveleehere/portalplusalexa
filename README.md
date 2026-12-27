# Alexa wake detection for Portal+

Use **[Portal Listener](listener/README.md)** on a first-generation Portal+ running Android 9 (arm64). It recognizes “Alexa” and “Hey Alexa” locally, releases the microphone, then opens the installed Amazon Falcon client. It does not replace Alexa or provide an Amazon account.

1. Check the [requirements and build instructions](listener/README.md#build-and-install). APKs and model files are not included in Git.
2. Follow the [device setup](listener/README.md#device-setup), including the display check and disabling any older wake components.
3. Open **Portal Listener** in Immortal, select **Start listening**, and grant microphone access. Wait for **Listening**, say “Alexa”, then wait for the Alexa screen before speaking.

Wake detection runs without a USB connection. Amazon handles requests after activation, including false activations. Use **Pause listening** to stop detection or the hardware privacy switch to mute.

## Legacy: Alexa Wake

[Alexa Wake](alexa-wake/README.md) is retained for reference and rollback only. Do not install it alongside an active Portal Listener or run the old USB watchers during normal use.

## DISCLAIMER NOTICE
** THIS WAS 100% VIBECODED!! Use at your own risk. I assume no responsibility for any damage this may cause, either directly or indirectly. ** 
