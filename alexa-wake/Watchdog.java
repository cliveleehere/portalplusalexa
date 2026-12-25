package local.portal.alexawake;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.util.List;

/** Observe recording metadata only. Android 9 does not identify the recorder to us. */
public final class Watchdog extends Service {
    private static final String TAG = "HeyWatch";
    private final Handler handler = new Handler();
    private AudioManager audio;
    private long lastStart, emptySince, cooldown;
    private boolean active, armed, attempted;
    private int rebuilds;
    private final AudioManager.AudioRecordingCallback changes = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            observe(configs);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("health", "Hey recovery", NotificationManager.IMPORTANCE_LOW));
        startForeground(7, new Notification.Builder(this, "health")
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setContentTitle("Hey recovery active")
                .setContentText("Watching microphone session status, not recording audio")
                .setOngoing(true).build());
        audio = getSystemService(AudioManager.class);
        audio.registerAudioRecordingCallback(changes, handler);
        cooldown = SystemClock.elapsedRealtime() + 30000;
        Log.i(TAG, "Native monitor started");
        check();
    }

    private void check() {
        observe(audio.getActiveRecordingConfigurations());
        handler.postDelayed(this::check, 10000);
    }

    private void observe(List<AudioRecordingConfiguration> configs) {
        long now = SystemClock.elapsedRealtime();
        boolean recognition = configs.size() == 1 &&
                configs.get(0).getClientAudioSource() == MediaRecorder.AudioSource.VOICE_RECOGNITION;
        if (Wake.busy || audio.getMode() != AudioManager.MODE_NORMAL ||
                audio.isMicrophoneMute() || (!configs.isEmpty() && !recognition)) {
            active = false;
            lastStart = emptySince = rebuilds = 0;
            return;
        }
        if (recognition) {
            emptySince = 0;
            if (!active) {
                // On this Portal Hey retries a silenced input every four seconds.
                long gap = now - lastStart;
                rebuilds = lastStart != 0 && gap >= 3200 && gap <= 5700 ? rebuilds + 1 : 0;
                lastStart = now;
                active = true;
                if (!armed) Log.i(TAG, "Recognition session detected");
                armed = true;
            }
            if (now - lastStart > 20000) {
                attempted = false;
                rebuilds = 0;
            }
            if (rebuilds < 4) return;
        } else {
            active = false;
            if (emptySince == 0) emptySince = now;
            if (!armed || now - emptySince < 35000) return;
        }
        if (attempted || now < cooldown || !getSystemService(PowerManager.class).isInteractive()) return;
        try {
            ApplicationInfo app = getPackageManager().getApplicationInfo("com.millennium", 0);
            if (!app.enabled || (app.flags & ApplicationInfo.FLAG_STOPPED) != 0 ||
                getPackageManager().checkPermission("android.permission.RECORD_AUDIO", app.packageName)
                    != PackageManager.PERMISSION_GRANTED) return;
            attempted = true;
            cooldown = now + 60000;
            if (Wake.dock(this)) Log.i(TAG, recognition ? "Redocked after retries" : "Redocked after idle");
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "Hey unavailable", e);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) { return START_STICKY; }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        audio.unregisterAudioRecordingCallback(changes);
        super.onDestroy();
    }
}
