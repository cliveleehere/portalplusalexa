# Alexa Wake — legacy

For new installations, use [Portal Listener](../listener/README.md). None of the apps or scripts here are required for it.

This older integration relies on Hey. Its exported wake receivers require microphone permission but cannot establish that Hey sent a wake event. The package certificate checks verify installed apps, not the sender.

The USB watchers can force-stop Hey, and the PowerShell watcher can reboot the selected device with `-AllowReboot`. Stop any watchers before switching to Portal Listener. If maintaining an old setup, confirm the target with `adb devices -l` and set `ANDROID_SERIAL` explicitly.

[Rollback instructions](../listener/README.md#restore-the-prior-setup) apply only to devices with the legacy apps already installed.
