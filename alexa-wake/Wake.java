package local.portal.alexawake;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.util.Log;
import android.app.ActivityOptions;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.content.pm.PackageManager;
import android.os.SystemClock;

public class Wake extends BroadcastReceiver {
    public static final class Short extends Wake {}
    private static final String FALCON = "com.amazon.alexa.multimodal.falcon";
    private static final String HEY = "com.millennium";
    private static final String HOME = "com.immortal.launcher";
    static boolean busy;
    private static long nextWake;

    // Trust the signing identities observed on this Portal, not package names alone.
    private static boolean trusted(Context context, String pkg) {
        String digest;
        switch (pkg) {
            case HEY: digest = "7fe7883592d47c4d55e4f176c52090fca2711c00fc4d53787636a2615b810f42"; break;
            case FALCON: digest = "1e08a903aef9c3a721510b64ec764d01d3d094eb954161b62544ea8f187b5953"; break;
            case HOME: digest = "1b8f8cac3fef73ed69e100758ed3b828a30fe72c2030506720cdf6a9ff5750b3"; break;
            default: return false;
        }
        byte[] hash = new byte[32];
        for (int i = 0; i < hash.length; i++)
            hash[i] = (byte) Integer.parseInt(digest.substring(i * 2, i * 2 + 2), 16);
        return context.getPackageManager().hasSigningCertificate(pkg, hash, PackageManager.CERT_INPUT_SHA256);
    }

    private static Display overlay(Context context) {
        for (Display d : context.getSystemService(DisplayManager.class).getDisplays()) {
            if (d.getName().equals("Overlay #1") && d.getMode().getPhysicalWidth() == 160
                    && d.getMode().getPhysicalHeight() == 120) return d;
        }
        return null;
    }

    private static Intent hey() {
        return new Intent().setClassName("com.millennium", "com.millennium.ui.HeyActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    static boolean dock(Context context) {
        Display display = overlay(context);
        if (display == null || !trusted(context, HEY)) return false;
        context.startActivity(hey(), ActivityOptions.makeBasic()
                .setLaunchDisplayId(display.getDisplayId()).toBundle());
        Log.i("AlexaWake", "Started Hey on secondary display");
        return true;
    }

    public static final class Expand extends android.app.Activity {
        @Override protected void onCreate(android.os.Bundle state) {
            super.onCreate(state);
            if (trusted(this, HEY)) startActivity(hey(), ActivityOptions.makeBasic()
                    .setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
            finish();
        }
    }

    public static final class Dock extends android.app.Activity {
        @Override protected void onCreate(android.os.Bundle state) {
            super.onCreate(state);
            if (!dock(this)) android.widget.Toast.makeText(this,
                    "Hey or its secondary display is unavailable", android.widget.Toast.LENGTH_LONG).show();
            finish();
        }
    }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (overlay(context) == null || !trusted(context, HEY)) return;
            context.startForegroundService(new Intent(context, Watchdog.class));
            if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
            // Hey caches its initial render dimensions for the life of its process.
            // Let the first frame render on the main panel before docking it.
            Context app = context.getApplicationContext();
            app.startActivity(hey(), ActivityOptions.makeBasic()
                    .setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
            PendingResult pending = goAsync();
            Handler handler = new Handler(app.getMainLooper());
            // Android 9 may ignore the new display for an already-resumed top task.
            handler.postDelayed(() -> {
                if (trusted(app, HOME) && !busy) {
                    app.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                            .setClassName(HOME, HOME + ".HomeActivity")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
            }, 5500);
            handler.postDelayed(() -> {
                try {
                    dock(app);
                } finally {
                    pending.finish();
                }
            }, 6500);
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (!"com.portal.wake.action.WAKE".equals(intent.getAction()) || busy
                || SystemClock.elapsedRealtime() < nextWake || !trusted(context, HEY)
                || !trusted(context, FALCON) || !trusted(context, HOME)) return;
        try {
            String expected = this instanceof Short ? "alexa_short" : "alexa";
            if (!expected.equals(intent.getStringExtra("com.portal.wake.extra.ID"))) return;
        } catch (RuntimeException malformed) {
            return;
        }
        // Aloha silences even foreground services without a visible activity.
        Context app = context.getApplicationContext();
        app.startActivity(new Intent().setClassName(FALCON, FALCON + ".SIMActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        busy = true;
        nextWake = SystemClock.elapsedRealtime() + 5000;
        Handler handler = new Handler(app.getMainLooper());
        PendingResult pending = goAsync();
        BroadcastReceiver done = new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent event) {
                handler.removeCallbacksAndMessages(null);
                app.unregisterReceiver(this);
                try {
                    app.startActivity(overlay(app) == null ? hey() :
                            new Intent().setClassName(HOME, HOME + ".HomeActivity")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } finally {
                    busy = false;
                    pending.finish();
                }
            }
        };
        app.registerReceiver(done, new IntentFilter(FALCON + ".TURN_DONE"),
                "amazon.speech.permission.END_LISTEN_STATE", handler);
        handler.postDelayed(() -> done.onReceive(app, null), 9000);
        handler.postDelayed(() -> {
            app.sendBroadcast(new Intent(FALCON + ".LISTEN")
                    .setClassName(FALCON, FALCON + ".ExtListenReceiver"));
            Log.i("AlexaWake", "Forwarded wake to Falcon");
        }, 450);
    }
}
