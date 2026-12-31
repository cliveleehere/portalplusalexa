package local.portal.listener;

import android.app.*;
import android.accessibilityservice.AccessibilityService;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.*;
import android.os.*;
import android.util.Log;
import android.view.*;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;

public final class Listener extends Service {
    static final String TAG = "PortalListener", FALCON = "com.amazon.alexa.multimodal.falcon";
    static final String MIC = "android.permission.RECORD_AUDIO";
    static final String ALLOW_SHORT_WAKE = "allow_short_wake";
    static final String TRANSCRIBE_COMMAND = "transcribe_command";
    static final String COMMAND_WAIT = "command_wait_tenths";
    static final int MIN_COMMAND_WAIT = 10, MAX_COMMAND_WAIT = 80;
    static final int FRAMES_PER_SECOND = 10;
    static final String COMMAND_GRACE = "command_grace_tenths";
    static final int DEFAULT_GRACE = 9, MAX_GRACE = 30;
    static int graceTenths(Context context) {
        int value = context.getSharedPreferences("state", MODE_PRIVATE).getInt(COMMAND_GRACE, DEFAULT_GRACE);
        return Math.max(0, Math.min(MAX_GRACE, value));
    }
    static final String HOME = "com.immortal.launcher", SIM = FALCON + ".SIMActivity";
    static final String AFTER_ALEXA = "after_alexa_package", NO_RESPONSE_TIMEOUT = "no_response_timeout_seconds";
    static final int DEFAULT_NO_RESPONSE_TIMEOUT = 12, MIN_NO_RESPONSE_TIMEOUT = 3,
            MAX_NO_RESPONSE_TIMEOUT = 60;
    static final String WEATHER = "com.amazon.aria.AriaActivity";
    static final String CONTENT = "com.amazon.android.uamp.ui.ContentRendererActivity";
    static final String MODEL = "vosk-model-small-en-us-0.15";
    static native long[] open(String path);
    static native String feed(long handle, short[] samples, int count, boolean partial);
    static native void reset(long handle);
    static native void close(long handle);
    static volatile String status = "Starting";
    static Indicator indicator;
    static boolean capturingCommand;
    static long badgeUntil; // Brief wake confirmation only when Falcon takes the microphone.
    static volatile AlexaTextInput textInput;
    final Handler main = new Handler(Looper.getMainLooper());
    volatile boolean running, waiting;
    AudioManager audio;
    volatile int listenerSession;
    volatile long yieldMicUntil;
    final AudioManager.AudioRecordingCallback recordingChanges = new AudioManager.AudioRecordingCallback() {
        private boolean otherRecorderActive;

        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> recordings) {
            boolean active = hasOtherRecorder(recordings, listenerSession);
            if (active || otherRecorderActive) {
                // Falcon can open and close the mic between consecutive PCM reads.
                yieldMicUntil = SystemClock.elapsedRealtime() + 1000;
            }
            otherRecorderActive = active;
        }
    };
    PowerManager.WakeLock screenWake;
    String pendingRequest;
    long textDeadline;
    long lastDock;

    static boolean enabled(Context c) {
        return c.getSharedPreferences("state", 0).getBoolean("enabled", false)
                && c.checkSelfPermission(MIC) == PackageManager.PERMISSION_GRANTED;
    }
    static int noResponseTimeoutSeconds(Context c) {
        return Math.max(MIN_NO_RESPONSE_TIMEOUT, Math.min(MAX_NO_RESPONSE_TIMEOUT,
                c.getSharedPreferences("state", 0).getInt(NO_RESPONSE_TIMEOUT, DEFAULT_NO_RESPONSE_TIMEOUT)));
    }
    static int commandWaitTenths(Context c) {
        SharedPreferences prefs = c.getSharedPreferences("state", 0);
        int previousSeconds = prefs.getInt("command_wait_seconds", 3);
        return Math.max(MIN_COMMAND_WAIT, Math.min(MAX_COMMAND_WAIT,
                prefs.getInt(COMMAND_WAIT, previousSeconds * 10)));
    }
    static void start(Context c) {
        if (enabled(c)) c.startForegroundService(new Intent(c, Listener.class));
        else if (paused(c)) dock(c);
    }
    static boolean paused(Context c) {
        // An unconfigured installation is not an explicit pause.
        return !c.getSharedPreferences("state", 0).getBoolean("enabled", true);
    }
    public static class Boot extends BroadcastReceiver {
        public void onReceive(Context c, Intent i) { start(c); }
    }
    static TextView label(Activity a, String s, int size) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(0xff80ebd1);
        t.setGravity(Gravity.CENTER);
        return t;
    }
    static final String WAKE_VOLUME = "wake_volume";
    static final int DEFAULT_WAKE_VOLUME = 75;

    static class WakeSound {
        private final SoundPool pool = new SoundPool.Builder().setMaxStreams(1)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
        private int sample;

        WakeSound(Context context) {
            try (android.content.res.AssetFileDescriptor file = context.getAssets().openFd("soft_spring.wav")) {
                pool.setOnLoadCompleteListener((p, id, status) -> {
                    if (status == 0) sample = id;
                    else Log.w(TAG, "Wake sound decode failed: " + status);
                });
                pool.load(file, 1);
            } catch (IOException e) {
                Log.w(TAG, "Wake sound unavailable", e);
            }
        }

        void play(SharedPreferences prefs) {
            if (sample == 0 || !prefs.getBoolean(TRANSCRIBE_COMMAND, true)) return;
            float gain = prefs.getInt(WAKE_VOLUME, DEFAULT_WAKE_VOLUME) / 100f;
            if (gain > 0) pool.play(sample, gain, gain, 1, 0, 1f);
        }
        void release() { pool.release(); }
    }

    public static class Controls extends Activity {
        private WakeSound preview;
        @Override protected void onDestroy() {
            preview.release();
            super.onDestroy();
        }
        Button toggle;

        public void onCreate(Bundle state) {
            super.onCreate(state);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            LinearLayout row = new LinearLayout(this);
            row.setBackgroundColor(0xff101923);
            ScrollView scroll = new ScrollView(this);
            scroll.setFillViewport(true);
            scroll.addView(box);
            row.addView(new Space(this), new LinearLayout.LayoutParams(0, 0, 1));
            row.addView(scroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
            row.addView(new Space(this), new LinearLayout.LayoutParams(0, 0, 1));
            box.addView(label(this, "Portal Listener", 38));
            box.addView(label(this, "\nWake detection stays on this device. Amazon handles your request.\n", 21));
            toggle = new Button(this);
            toggle.setOnTouchListener((view, event) -> {
                if (enabled(this) || event.getActionMasked() != MotionEvent.ACTION_UP
                        || (event.getFlags() & MotionEvent.FLAG_WINDOW_IS_OBSCURED) == 0
                        || !view.isPressed()) return false;
                // Pausing must always work. Confirm a request to turn the mic back on
                // if the Portal's overlays make the initiating tap ambiguous.
                view.setPressed(false);
                confirmStartListening();
                return true;
            });
            toggle.setText(enabled(this) ? "Pause listening" : "Start listening");
            toggle.setOnClickListener(v -> {
                if (enabled(this)) setEnabled(false);
                else startListening();
            });
            box.addView(toggle);
            SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
            Switch shortWake = new Switch(this);
            shortWake.setText("Also wake on \"Alexa\" alone");
            shortWake.setChecked(prefs.getBoolean(ALLOW_SHORT_WAKE, true));
            shortWake.setOnCheckedChangeListener((button, checked) ->
                    prefs.edit().putBoolean(ALLOW_SHORT_WAKE, checked).apply());
            box.addView(shortWake);
            Switch transcribe = new Switch(this);
            transcribe.setText("Transcribe full command");
            transcribe.setChecked(prefs.getBoolean(TRANSCRIBE_COMMAND, true));
            box.addView(transcribe);
            TextView modeHint = label(this, commandModeHint(transcribe.isChecked()), 18);
            box.addView(modeHint);
            preview = new WakeSound(this);
            SeekBar volume = new SeekBar(this);
            volume.setMax(100);
            volume.setProgress(prefs.getInt(WAKE_VOLUME, DEFAULT_WAKE_VOLUME));
            volume.setContentDescription("Wake sound volume");
            volume.setMinimumHeight(Math.round(48 * getResources().getDisplayMetrics().density));
            TextView volumeLabel = label(this, "Wake sound volume: " + volume.getProgress() + "%", 18);
            volume.setEnabled(transcribe.isChecked());
            volumeLabel.setAlpha(transcribe.isChecked() ? 1f : 0.5f);
            volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    volumeLabel.setText("Wake sound volume: " + value + "%");
                    if (fromUser) prefs.edit().putInt(WAKE_VOLUME, value).apply();
                }
                public void onStartTrackingTouch(SeekBar bar) {}
                public void onStopTrackingTouch(SeekBar bar) { preview.play(prefs); }
            });
            box.addView(volumeLabel);
            box.addView(volume, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            Button commandWait = new Button(this);
            updateCommandWait(commandWait);
            commandWait.setEnabled(transcribe.isChecked());
            commandWait.setOnClickListener(v -> chooseCommandWait(commandWait));
            box.addView(commandWait);
            Button grace = new Button(this);
            Runnable refreshGrace = () -> {
                int value = graceTenths(this);
                grace.setText("Command grace period: " + formatTenths(value)
                        + (value == 10 ? " second" : " seconds"));
            };
            refreshGrace.run();
            grace.setEnabled(transcribe.isChecked());
            grace.setOnClickListener(v -> chooseSeconds("Command grace period (seconds)",
                    COMMAND_GRACE, 0, MAX_GRACE, graceTenths(this), refreshGrace));
            box.addView(grace);
            transcribe.setOnCheckedChangeListener((button, checked) -> {
                prefs.edit().putBoolean(TRANSCRIBE_COMMAND, checked).apply();
                modeHint.setText(commandModeHint(checked));
                commandWait.setEnabled(checked);
                grace.setEnabled(checked);
                volume.setEnabled(checked);
                volumeLabel.setAlpha(checked ? 1f : 0.5f);
            });
            Button destination = new Button(this);
            updateDestination(destination);
            destination.setOnClickListener(v -> chooseDestination(destination));
            Button noResponseTimeout = new Button(this);
            updateNoResponseTimeout(noResponseTimeout);
            noResponseTimeout.setOnClickListener(v -> chooseNoResponseTimeout(noResponseTimeout));
            box.addView(noResponseTimeout);
            box.addView(destination);
            Button reset = new Button(this);
            reset.setText("Reset second display to small");
            reset.setOnClickListener(v -> resetDisplay(reset));
            box.addView(reset);
            Button back = new Button(this);
            back.setText("Back to launcher");
            back.setOnClickListener(v -> finish());
            box.addView(back);
            setContentView(row);
        }
        @Override protected void onStart() {
            super.onStart();
            toggle.setText(enabled(this) ? "Pause listening" : "Start listening");
        }
        private static final String OVERLAY_KEY = "overlay_display_devices";
        private static final String SMALL_DISPLAY = "160x120/120";

        private void resetDisplay(Button button) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Display reset needs the one-time ADB permission. See setup instructions.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            String current = android.provider.Settings.Global.getString(getContentResolver(), OVERLAY_KEY);
            if (!android.text.TextUtils.isEmpty(current) && !SMALL_DISPLAY.equals(current)) {
                Toast.makeText(this, "Different display configuration found. Nothing changed.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            // Window scale is transient. Recreate just our overlay, then attach to its new display ID.
            button.setEnabled(false);
            Handler handler = new Handler(Looper.getMainLooper());
            int oldId = overlayId(this);
            if (indicator != null) indicator.finishAndRemoveTask();
            new Runnable() {
                boolean restoring;
                int attempts;
                @Override public void run() {
                    try {
                        if (!restoring) {
                            if (!android.provider.Settings.Global.putString(getContentResolver(), OVERLAY_KEY, "")) {
                                finishReset("Could not reset display");
                                return;
                            }
                            restoring = true;
                        } else if (android.text.TextUtils.isEmpty(
                                android.provider.Settings.Global.getString(getContentResolver(), OVERLAY_KEY))) {
                            if (overlayId(Controls.this) == -1 || attempts >= 15) {
                                if (!android.provider.Settings.Global.putString(getContentResolver(), OVERLAY_KEY, SMALL_DISPLAY)) {
                                    finishReset("Could not restore display. Tap reset to retry.");
                                    return;
                                }
                            }
                        } else {
                            int id = overlayId(Controls.this);
                            if (id != -1 && id != oldId) {
                                dock(Controls.this);
                                // Android always creates the window at (0,0). Wait for it to accept touch.
                                handler.postDelayed(() -> {
                                    AlexaTextInput input = textInput;
                                    if (input == null || overlayId(Controls.this) != id || !hasWindowFocus()
                                            && (indicator == null || !indicator.hasWindowFocus())) {
                                        finishReset("Display resized. Drag it to either edge manually.");
                                        return;
                                    }
                                    input.moveSmallDisplay(() -> finishReset("Second display reset to small"),
                                            () -> finishReset("Display resized. Drag it to either edge manually."));
                                }, 350);
                                return;
                            }
                        }
                        if (++attempts < 60) handler.postDelayed(this, 100);
                        else finishReset("Display unavailable. Tap reset to retry.");
                    } catch (SecurityException e) {
                        finishReset("Display reset permission unavailable");
                    }
                }
                void finishReset(String message) {
                    button.setEnabled(true);
                    Toast.makeText(Controls.this, message, Toast.LENGTH_LONG).show();
                }
            }.run();
        }

        private String commandModeHint(boolean transcribe) {
            return transcribe
                    ? "Say your command right away or after a short pause. The wake word alone does not open Falcon."
                    : "Say the wake word, then wait for Falcon’s cue before speaking.";
        }
        private void startListening() {
            if (checkSelfPermission(MIC) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{MIC}, 1);
            else setEnabled(true);
        }

        private void confirmStartListening() {
            AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Start listening?")
                    .setMessage("Portal Listener will listen for the Alexa wake word.")
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton("Start listening", (prompt, which) -> startListening())
                    .show();
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xff192632);
            background.setCornerRadius(24 * getResources().getDisplayMetrics().density);
            dialog.getWindow().setBackgroundDrawable(background);
            TextView message = dialog.findViewById(android.R.id.message);
            if (message != null) {
                message.setTextColor(0xfff0f5f8);
                message.setTextSize(22);
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(0xffd5e0e8);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xff80d4c5);
        }
        void updateDestination(Button button) {
            String target = getSharedPreferences("state", 0).getString(AFTER_ALEXA, HOME);
            String name = "Immortal (default)";
            if (!HOME.equals(target)) {
                PackageManager packages = getPackageManager();
                try {
                    name = packages.getApplicationLabel(packages.getApplicationInfo(target, 0)).toString();
                } catch (PackageManager.NameNotFoundException e) {
                    name = "Immortal (selected app unavailable)";
                }
            }
            button.setText("After Alexa: " + name);
        }
        void chooseDestination(Button button) {
            PackageManager packages = getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            Map<String, String> names = new HashMap<>();
            for (ResolveInfo app : packages.queryIntentActivities(launcher, 0)) {
                String target = app.activityInfo.packageName;
                if (FALCON.equals(target) || HOME.equals(target)) continue;
                names.put(target, packages.getApplicationLabel(app.activityInfo.applicationInfo).toString());
            }
            List<String> targets = new ArrayList<>(names.keySet());
            targets.sort(Comparator.<String, String>comparing(names::get, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Comparator.naturalOrder()));
            targets.add(0, HOME);
            String[] labels = new String[targets.size()];
            labels[0] = "Immortal (default)";
            for (int i = 1; i < targets.size(); i++) {
                String target = targets.get(i);
                labels[i] = names.get(target) + "\n" + target;
            }
            SharedPreferences prefs = getSharedPreferences("state", 0);
            AlertDialog picker = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Open after Alexa closes")
                    .setSingleChoiceItems(labels, targets.indexOf(prefs.getString(AFTER_ALEXA, HOME)),
                            (dialog, which) -> {
                                prefs.edit().putString(AFTER_ALEXA, targets.get(which)).apply();
                                updateDestination(button);
                                dialog.dismiss();
                            })
                    .setNegativeButton(android.R.string.cancel, null).show();
            // Portal firmware can supply a white dialog background even for a dark theme.
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xff101923);
            background.setCornerRadius(24 * getResources().getDisplayMetrics().density);
            picker.getWindow().setBackgroundDrawable(background);
        }
        void updateCommandWait(Button button) {
            int tenths = commandWaitTenths(this);
            button.setText("Wait after wake word: " + formatTenths(tenths)
                    + (tenths == 10 ? " second" : " seconds"));
        }
        static String formatTenths(int tenths) {
            return (tenths / 10) + "." + (tenths % 10);
        }
        void chooseCommandWait(Button button) {
            chooseSeconds("Wait for command (seconds)", COMMAND_WAIT, MIN_COMMAND_WAIT,
                    MAX_COMMAND_WAIT, commandWaitTenths(this), () -> updateCommandWait(button));
        }
        void updateNoResponseTimeout(Button button) {
            button.setText("Silence timeout: " + noResponseTimeoutSeconds(this) + " seconds");
        }
        void chooseNoResponseTimeout(Button button) {
            chooseSeconds("Return if Alexa is silent", NO_RESPONSE_TIMEOUT, MIN_NO_RESPONSE_TIMEOUT,
                    MAX_NO_RESPONSE_TIMEOUT, noResponseTimeoutSeconds(this), () -> updateNoResponseTimeout(button));
        }
        void chooseSeconds(String title, String key, int min, int max, int current, Runnable refresh) {
            NumberPicker seconds = new NumberPicker(this);
            seconds.setMinValue(min);
            seconds.setMaxValue(max);
            if (COMMAND_WAIT.equals(key) || COMMAND_GRACE.equals(key)) {
                String[] labels = new String[max - min + 1];
                for (int i = min; i <= max; i++) labels[i - min] = formatTenths(i);
                seconds.setDisplayedValues(labels);
                seconds.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            }
            seconds.setValue(current);
            AlertDialog picker = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(title)
                    .setView(seconds)
                    .setPositiveButton("Save", (dialog, which) -> {
                        seconds.clearFocus();
                        getSharedPreferences("state", 0).edit().putInt(key, seconds.getValue()).apply();
                        refresh.run();
                    })
                    .setNegativeButton(android.R.string.cancel, null).show();
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xff101923);
            background.setCornerRadius(24 * getResources().getDisplayMetrics().density);
            picker.getWindow().setBackgroundDrawable(background);
        }
        public void onRequestPermissionsResult(int code, String[] p, int[] results) {
            if (code == 1 && results.length > 0 && results[0] == 0) setEnabled(true);
        }
        void setEnabled(boolean on) {
            getSharedPreferences("state", 0).edit().putBoolean("enabled", on).apply();
            if (on) start(this);
            else {
                stopService(new Intent(this, Listener.class));
                if (indicator == null) dock(this);
            }
            if (indicator != null) indicator.updateBadge();
            toggle.setText(on ? "Pause listening" : "Start listening");
        }
    }
    public static class Indicator extends Activity {
        private static final long SHIFT_INTERVAL_MS = 60_000;
        private static final int GRID_SIZE = 10;
        private static final int POSITION_COUNT = GRID_SIZE * GRID_SIZE;
        MicBadge badge;
        TextView pauseLabel;
        FrameLayout frame;
        private final Random random = new Random();
        private int position = random.nextInt(POSITION_COUNT);
        private float jitterX = random.nextFloat(), jitterY = random.nextFloat();
        // Both displays use the same opaque artwork, independent of the system icon theme.
        static class MicBadge extends View {
            private final android.graphics.Paint ink = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            MicBadge(Context context) {
                super(context);
                setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                canvas.scale(getWidth() / 64f, getHeight() / 64f);
                ink.setStyle(android.graphics.Paint.Style.FILL);
                ink.setColor(0xff062822);
                canvas.drawCircle(32, 32, 32, ink);
                ink.setColor(0xffcafff2);
                canvas.drawCircle(32, 32, 30, ink);
                ink.setColor(0xff35ffcf);
                canvas.drawCircle(32, 32, 28, ink);
                ink.setColor(0xff062822);
                canvas.drawRoundRect(25, 12, 39, 37, 7, 7, ink);
                ink.setStrokeWidth(4);
                ink.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                ink.setStyle(android.graphics.Paint.Style.STROKE);
                canvas.drawArc(18, 16, 46, 44, 0, 180, false, ink);
                canvas.drawLine(32, 44, 32, 51, ink);
                canvas.drawLine(25, 51, 39, 51, ink);
            }
        }

        private final Runnable shiftIndicator = new Runnable() {
            @Override public void run() {
                position = (position + 1 + random.nextInt(POSITION_COUNT - 1)) % POSITION_COUNT;
                jitterX = random.nextFloat();
                jitterY = random.nextFloat();
                positionBadge();
                badge.postDelayed(this, SHIFT_INTERVAL_MS);
            }
        };

        @Override public void onCreate(Bundle state) {
            super.onCreate(state);
            frame = new FrameLayout(this) {
                @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                    super.onLayout(changed, left, top, right, bottom);
                    positionBadge();
                }
            };
            frame.setBackgroundColor(0xff000000);
            frame.setPadding(dp(4), dp(4), dp(4), dp(4));
            badge = new MicBadge(this);
            frame.addView(badge, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP | Gravity.LEFT));
            pauseLabel = label(this, "Paused", 18);
            frame.addView(pauseLabel, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
            setContentView(frame);
            indicator = this;
            updateBadge();
        }

        @Override protected void onStart() {
            super.onStart();
            badge.postDelayed(shiftIndicator, SHIFT_INTERVAL_MS);
        }

        @Override protected void onStop() {
            badge.removeCallbacks(shiftIndicator);
            super.onStop();
        }

        @Override public void onDestroy() {
            badge.removeCallbacks(hideBadge);
            if (indicator == this && textInput != null) textInput.hideMic();
            if (indicator == this) indicator = null;
            super.onDestroy();
        }

        private final Runnable hideBadge = this::updateBadge;

        private void updateBadge() {
            badge.removeCallbacks(hideBadge);
            boolean isPaused = paused(this);
            pauseLabel.setVisibility(isPaused ? View.VISIBLE : View.INVISIBLE);
            if (isPaused) {
                capturingCommand = false;
                badgeUntil = 0;
            }
            long remaining = badgeUntil - SystemClock.uptimeMillis();
            boolean visible = capturingCommand || remaining > 0;
            if (!capturingCommand && remaining > 0) badge.postDelayed(hideBadge, remaining);
            // Android composites the simulated display at 80% opacity. Prefer the
            // primary display, retaining the in-activity badge if unavailable.
            AlexaTextInput input = textInput;
            boolean onPrimary = visible && input != null && input.showMic();
            if (!visible && input != null) input.hideMic();
            badge.setVisibility(visible && !onPrimary ? View.VISIBLE : View.INVISIBLE);
            positionBadge();
        }

        private int dp(int size) {
            return Math.round(size * getResources().getDisplayMetrics().density);
        }

        private void positionBadge() {
            View content = pauseLabel.getVisibility() == View.VISIBLE ? pauseLabel : badge;
            int travelX = Math.max(0, frame.getWidth() - frame.getPaddingRight() - content.getRight());
            int travelY = Math.max(0, frame.getHeight() - frame.getPaddingBottom() - content.getBottom());
            content.setTranslationX(travelX * (position % GRID_SIZE + jitterX) / GRID_SIZE);
            content.setTranslationY(travelY * (position / GRID_SIZE + jitterY) / GRID_SIZE);
        }
    }

    public static class AlexaTextInput extends AccessibilityService {
        // Only invoked immediately after a user-requested reset. The Portal creates
        // the 160x120 overlay at half scale, with its center at (40,30).
        void moveSmallDisplay(Runnable success, Runnable failure) {
            android.graphics.Point screen = new android.graphics.Point();
            getSystemService(WindowManager.class).getDefaultDisplay().getRealSize(screen);
            Random random = new Random();
            int y = screen.y / 4 + random.nextInt(screen.y / 2);
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(40, 30);
            path.lineTo(random.nextBoolean() ? 1 : screen.x - 2, y);
            android.accessibilityservice.GestureDescription gesture =
                    new android.accessibilityservice.GestureDescription.Builder()
                            .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(
                                    path, 0, 400)).build();
            if (!dispatchGesture(gesture, new GestureResultCallback() {
                @Override public void onCompleted(android.accessibilityservice.GestureDescription g) {
                    success.run();
                }
                @Override public void onCancelled(android.accessibilityservice.GestureDescription g) {
                    failure.run();
                }
            }, null)) failure.run();
        }

        private View mic;
        private final Random micRandom = new Random();
        private int lastMicSlot = -1;
        boolean showMic() {
            if (mic != null) return true;
            int size = Math.round(48 * getResources().getDisplayMetrics().density);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(size, size,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    android.graphics.PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.RIGHT;
            // Pick a different 48dp cell each time, not just a few pixels of jitter.
            final int columns = 3, slots = columns * 2;
            int slot = micRandom.nextInt(lastMicSlot < 0 ? slots : slots - 1);
            if (lastMicSlot >= 0 && slot >= lastMicSlot) slot++;
            params.x = size / 2 + (slot % columns) * size;
            params.y = size / 2 + (slot / columns) * size;
            View view = new Indicator.MicBadge(this);
            try {
                getSystemService(WindowManager.class).addView(view, params);
                mic = view;
                lastMicSlot = slot;
                return true;
            } catch (WindowManager.BadTokenException | SecurityException e) {
                Log.w(TAG, "Using simulated display for microphone badge", e);
                return false;
            }
        }
        void hideMic() {
            if (mic == null) return;
            getSystemService(WindowManager.class).removeViewImmediate(mic);
            mic = null;
        }
        @Override protected void onServiceConnected() {
            textInput = this;
            if (indicator != null) indicator.updateBadge();
        }
        @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
        @Override public void onInterrupt() {}
        @Override public void onDestroy() {
            hideMic();
            if (textInput == this) textInput = null;
            if (indicator != null) indicator.updateBadge();
            super.onDestroy();
        }

        String sendFailure;
        boolean send(String request) {
            sendFailure = "no active window";
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            try {
                sendFailure = "Falcon not focused";
                if (root.getPackageName() == null || !FALCON.contentEquals(root.getPackageName())) return false;
                return sendFrom(root, request);
            } finally {
                root.recycle();
            }
        }

        private boolean sendFrom(AccessibilityNodeInfo root, String request) {
            List<AccessibilityNodeInfo> fields = root.findAccessibilityNodeInfosByViewId(FALCON + ":id/message");
            List<AccessibilityNodeInfo> buttons = root.findAccessibilityNodeInfosByViewId(FALCON + ":id/send_button");
            try {
                sendFailure = "message or send control missing";
                if (fields.size() != 1 || buttons.size() != 1) return false;
                AccessibilityNodeInfo field = fields.get(0), button = buttons.get(0);
                sendFailure = "controls not ready";
                if (!field.isEditable() || !field.isVisibleToUser() || !button.isVisibleToUser()
                        || !button.isClickable()) return false;
                CharSequence existing = field.isShowingHintText() ? "" : field.getText();
                Bundle arguments = new Bundle();
                arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, request);
                sendFailure = "text entry failed";
                if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) return false;
                sendFailure = "send not ready";
                if (button.refresh() && button.isEnabled() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                // Restore the original field contents if Send wasn't invoked.
                arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        existing == null ? "" : existing);
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
                return false;
            } finally {
                for (AccessibilityNodeInfo node : fields) node.recycle();
                for (AccessibilityNodeInfo node : buttons) node.recycle();
            }
        }
    }

    private WakeSound wakeSound;
    void confirmWake(boolean transcribing) {
        if (!running || paused(this)) return;
        capturingCommand = transcribing;
        badgeUntil = transcribing ? 0 : SystemClock.uptimeMillis() + 1500;
        if (indicator != null) indicator.updateBadge();
        wakeSound.play(getSharedPreferences("state", MODE_PRIVATE));
    }

    void show(String s) {
        if (s.equals(status)) return;
        status = s;
        Log.i(TAG, s);
    }
    // Portal firmware silences recorders without a visible activity.
    static int overlayId(Context context) {
        for (Display d : context.getSystemService(DisplayManager.class).getDisplays()) {
            if (!d.getName().equals("Overlay #1") || d.getMode().getPhysicalWidth() != 160
                    || d.getMode().getPhysicalHeight() != 120) continue;
            return d.getDisplayId();
        }
        return -1;
    }
    static void dock(Context context) {
        int id = overlayId(context);
        if (id == -1) {
            Log.w(TAG, "Display missing");
            return;
        }
        context.startActivity(new Intent(context, Indicator.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle());
    }
    final BroadcastReceiver done = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) { finishTurn(); }
    };
    public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("wake","Wake listener",NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this,"wake").setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Portal Listener").setContentText("Local wake detection enabled")
                .setOngoing(true).build());
        audio = getSystemService(AudioManager.class);
        wakeSound = new WakeSound(this);
        audio.registerAudioRecordingCallback(recordingChanges, main);
        registerReceiver(done, new IntentFilter(FALCON + ".TURN_DONE"), "amazon.speech.permission.END_LISTEN_STATE", main);
        if (!enabled(this)) { stopSelf(); return; }
        running = true;
        dock(this);
        new Thread(this::listen, "WakeAudio").start();
    }
    public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }
    public IBinder onBind(Intent i) { return null; }
    public void onDestroy() {
        running = false;
        capturingCommand = false;
        badgeUntil = 0;
        main.removeCallbacksAndMessages(null);
        wakeSound.release();
        audio.unregisterAudioRecordingCallback(recordingChanges);
        releaseScreenWake();
        unregisterReceiver(done);
        if (indicator != null) {
            if (paused(this)) indicator.updateBadge();
            else indicator.finishAndRemoveTask();
        }
        super.onDestroy();
    }
    boolean signed(String name, String hex) {
        byte[] digest = new byte[32];
        for (int i=0; i<32; i++) digest[i]=(byte)Integer.parseInt(hex.substring(2*i,2*i+2),16);
        return getPackageManager().hasSigningCertificate(name,digest,PackageManager.CERT_INPUT_SHA256);
    }
    final Runnable timeout = this::finishTurn;
    final Runnable deliverRequest = this::deliverRequest;
    final Runnable noResponseTimeout = this::finishNoResponse;
    long activityCursor, presentationDeadline;
    boolean sawPresentation, returnedToSim;
    String foregroundFalconActivity;
    final Runnable checkPresentation = this::checkPresentation;

    void finishNoResponse() {
        checkPresentation(true);
    }

    void checkPresentation() {
        checkPresentation(false);
    }

    void stopCheckingPresentation() {
        main.removeCallbacks(checkPresentation);
        main.removeCallbacks(noResponseTimeout);
        sawPresentation = returnedToSim = false;
        foregroundFalconActivity = null;
    }

    void checkPresentation(boolean silenceExpired) {
        main.removeCallbacks(checkPresentation);
        AppOpsManager ops = getSystemService(AppOpsManager.class);
        if (!running || ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), getPackageName()) != AppOpsManager.MODE_ALLOWED) {
            stopCheckingPresentation();
            return;
        }
        long now = System.currentTimeMillis();
        UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(activityCursor, now);
        activityCursor = now;
        if (events == null) {
            stopCheckingPresentation();
            return;
        }
        boolean returnHome = returnedToSim;
        UsageEvents.Event event = new UsageEvents.Event();
        while (events.getNextEvent(event)) {
            String name = event.getClassName();
            if (Indicator.class.getName().equals(name)) continue;
            if (event.getEventType() == UsageEvents.Event.MOVE_TO_BACKGROUND
                    && FALCON.equals(event.getPackageName())
                    && Objects.equals(foregroundFalconActivity, name)) {
                foregroundFalconActivity = null;
                returnedToSim = false;
            }
            if (event.getEventType() != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
            if (!FALCON.equals(event.getPackageName())) {
                stopCheckingPresentation();
                return;
            }
            foregroundFalconActivity = name;
            if (WEATHER.equals(name) || CONTENT.equals(name)) sawPresentation = true;
            if (sawPresentation) main.removeCallbacks(noResponseTimeout);
            returnedToSim = sawPresentation && SIM.equals(name);
            // Let any replacement fullscreen activity take focus before going home.
            returnHome = false;
        }
        if (SIM.equals(foregroundFalconActivity)
                && ((returnHome && returnedToSim) || (silenceExpired && !sawPresentation))) {
            stopCheckingPresentation();
            openAfterAlexa();
            return;
        }
        if (sawPresentation || SystemClock.elapsedRealtime() < presentationDeadline)
            main.postDelayed(checkPresentation, 750);
    }

    void openAfterAlexa() {
        String target = getSharedPreferences("state", 0).getString(AFTER_ALEXA, HOME);
        if (!HOME.equals(target) && launchDestination(getPackageManager().getLaunchIntentForPackage(target)))
            return;
        if (signed(HOME,"1b8f8cac3fef73ed69e100758ed3b828a30fe72c2030506720cdf6a9ff5750b3"))
            launchDestination(new Intent().setClassName(HOME, HOME + ".HomeActivity"));
    }

    boolean launchDestination(Intent intent) {
        if (intent == null) return false;
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "Post-Alexa app unavailable", e);
            return false;
        }
    }

    void finishTurn() {
        if (!waiting) return;
        main.removeCallbacks(timeout);
        main.removeCallbacks(deliverRequest);
        pendingRequest = null;
        releaseScreenWake();
        // Speech can finish while Alexa is still showing a fullscreen response.
        waiting = false;
    }

    boolean screenReady() {
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        return getSystemService(PowerManager.class).isInteractive()
                && display != null && display.getState() == Display.STATE_ON;
    }

    void releaseScreenWake() {
        if (screenWake != null) {
            if (screenWake.isHeld()) screenWake.release();
            screenWake = null;
        }
    }

    @SuppressWarnings("deprecation") // Android 9 needs ACQUIRE_CAUSES_WAKEUP to wake from a service.
    void handoff(String request) {
        if (!running || !waiting) return;
        pendingRequest = request;
        if (screenReady()) {
            launchAlexa(450);
            return;
        }
        screenWake = getSystemService(PowerManager.class).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                getPackageName() + ":AlexaHandoff");
        screenWake.setReferenceCounted(false);
        screenWake.acquire(5000);
        awaitScreen(SystemClock.uptimeMillis() + 4000);
    }

    void awaitScreen(long deadline) {
        if (!running || !waiting || screenWake == null) return;
        if (screenReady()) {
            // Immortal opens its photo frame just after screen-on. Let it settle
            // before launching Falcon, keeping the same 900 ms typed handoff delay.
            if (pendingRequest != null && !pendingRequest.isEmpty())
                main.postDelayed(() -> launchAlexa(450), 450);
            else launchAlexa(900);
        } else if (SystemClock.uptimeMillis() < deadline) {
            main.postDelayed(() -> awaitScreen(deadline), 100);
        } else {
            Log.w(TAG, "Display did not wake for Alexa");
            finishTurn();
        }
    }

    void launchAlexa(long listenDelay) {
        if (!running || !waiting || audio.getMode()!=AudioManager.MODE_NORMAL || audio.isMicrophoneMute()
                || !signed(FALCON,"1e08a903aef9c3a721510b64ec764d01d3d094eb954161b62544ea8f187b5953")) {
            finishTurn();
            return;
        }
        try {
            // A follow-up wake can happen while the existing response is still open.
            boolean responseInProgress = sawPresentation;
            if (!responseInProgress) {
                stopCheckingPresentation();
                activityCursor = System.currentTimeMillis();
            }
            startActivity(new Intent().setClassName(FALCON,SIM).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            main.removeCallbacks(checkPresentation);
            int silenceSeconds = noResponseTimeoutSeconds(this);
            presentationDeadline = SystemClock.elapsedRealtime() + Math.max(30, silenceSeconds) * 1000L;
            main.postDelayed(checkPresentation, 750);
            main.postDelayed(timeout,12000);
            if (!responseInProgress)
                main.postDelayed(noResponseTimeout, silenceSeconds * 1000L);
            if (pendingRequest.isEmpty() && !getSharedPreferences("state", 0).getBoolean(TRANSCRIBE_COMMAND, true)) {
                deliverRequest();
            } else {
                textDeadline = SystemClock.uptimeMillis() + listenDelay + 2400;
                main.postDelayed(deliverRequest, listenDelay);
            }
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG,"Alexa unavailable",e);
            finishTurn();
        }
    }

    void deliverRequest() {
        if (!waiting || !running) return;
        if (audio.getMode() != AudioManager.MODE_NORMAL || audio.isMicrophoneMute()) {
            finishTurn();
            return;
        }
        AlexaTextInput input = textInput;
        if (input != null && pendingRequest != null && !pendingRequest.isEmpty()) {
            if (input.send(pendingRequest)) {
                Log.i(TAG, "Sent typed request");
                // Typed requests don't need Falcon to take the microphone.
                // Keep presentation tracking, but re-arm wake detection now.
                finishTurn();
                return;
            }
            if (SystemClock.uptimeMillis() < textDeadline) {
                main.postDelayed(deliverRequest, 100);
                return;
            }
            Log.w(TAG, "Falcon text entry failed: " + input.sendFailure + "; using microphone");
        }
        pendingRequest = null;
        sendBroadcast(new Intent(FALCON + ".LISTEN").setClassName(FALCON, FALCON + ".ExtListenReceiver"));
    }
    String model() throws IOException {
        File dir = new File(getFilesDir(),MODEL);
        File ready = new File(dir,"ready");
        if (!ready.exists()) {
            try (ZipInputStream zip = new ZipInputStream(getAssets().open("model.zip"))) {
                byte[] buf = new byte[65536];
                ZipEntry e;
                while ((e=zip.getNextEntry())!=null) {
                    if (e.isDirectory()) continue;
                    File out = new File(getFilesDir(),e.getName());
                    if (!out.getCanonicalPath().startsWith(dir.getCanonicalPath()+"/")) throw new IOException("Invalid path");
                    out.getParentFile().mkdirs();
                    try (FileOutputStream f = new FileOutputStream(out)) {
                        int n;
                        while ((n=zip.read(buf))>0) f.write(buf,0,n);
                    }
                }
            }
            ready.createNewFile();
        }
        return dir.getAbsolutePath();
    }
    // Vosk word times are relative to the decoder stream, not the current AudioRecord.
    private long wakeSamples;
    private long lastRejectionMs = -1000;

    private int wakeTail(String result, boolean allowShortWake, int buffered) throws JSONException {
        JSONObject json = new JSONObject(result);
        boolean partial = json.has("partial");
        JSONArray words = json.optJSONArray(partial ? "partial_result" : "result");
        if (words == null) return -1;
        for (int i = 0; i < words.length(); i++) {
            JSONObject wake = words.getJSONObject(i);
            if (!"alexa".equals(wake.optString("word"))) continue;
            boolean hey = i > 0 && "hey".equals(words.getJSONObject(i - 1).optString("word"));
            int prefix = hey ? i - 1 : i;
            double confidence = wake.optDouble("conf", 0);
            String rejection = null;
            if (!hey && !allowShortWake) rejection = "hey required";
            else if (prefix > 0 && !(prefix == 1 && "[unk]".equals(words.getJSONObject(0).optString("word"))))
                rejection = "unexpected prefix";
            else if (!(confidence >= 0.75)) rejection = "low confidence";
            if (rejection != null) {
                long now = SystemClock.elapsedRealtime();
                if (!partial || now - lastRejectionMs >= 1000) {
                    Log.i(TAG, "Wake candidate rejected: " + rejection + ", confidence=" + confidence);
                    lastRejectionMs = now;
                }
                continue;
            }
            // Keep words spoken during detection latency, not the wake phrase or earlier speech.
            long tail = wakeSamples - Math.round(wake.optDouble("end", -1) * 16000);
            if (tail < 0 || tail > buffered) {
                Log.w(TAG, "Wake timing outside buffer; using live audio");
                tail = 0;
            }
            Log.i(TAG, "Wake accepted: confidence=" + confidence + ", bufferedMs=" + tail / 16);
            return (int) tail;
        }
        return -1;
    }
    boolean occupied(AudioRecord own) {
        if (audio.getMode()!=AudioManager.MODE_NORMAL || audio.isMicrophoneMute()) return true;
        if (SystemClock.elapsedRealtime() < yieldMicUntil) return true;
        return hasOtherRecorder(audio.getActiveRecordingConfigurations(),
                own == null ? 0 : listenerSession);
    }

    boolean hasOtherRecorder(List<AudioRecordingConfiguration> recordings, int ownSession) {
        boolean seen = false;
        for (AudioRecordingConfiguration r : recordings) {
            if (ownSession == 0 || seen || r.getClientAudioSource()!=MediaRecorder.AudioSource.VOICE_RECOGNITION)
                return true;
            // Some firmware hides session IDs. Allow at most one matching recording.
            int session = r.getClientAudioSessionId();
            if (session > 0 && session != ownSession) return true;
            seen = true;
        }
        return false;
    }
    void listen() {
        long decoder=0, speech=0;
        try {
            System.loadLibrary("listener");
            long[] handles = open(model());
            if (handles == null) throw new IOException("Model unavailable");
            decoder = handles[0];
            speech = handles[1];
            if (decoder==0) throw new IOException("Model unavailable");
            while (running) {
                if (waiting || occupied(null)) {
                    if (!waiting) show("Mic busy");
                    SystemClock.sleep(400);
                    continue;
                }
                String request = null;
                try { request = capture(decoder, speech); }
                catch (RuntimeException | JSONException e) { Log.w(TAG,"Retrying input: " + e.getClass().getSimpleName()); }
                reset(decoder);
                if (running && request != null) {
                    show("Alexa");
                    waiting=true;
                    String capturedRequest = request;
                    main.post(() -> handoff(capturedRequest));
                    while (running && waiting) SystemClock.sleep(100);
                    SystemClock.sleep(1100);
                } else SystemClock.sleep(1200);
            }
        } catch (IOException | UnsatisfiedLinkError e) {
            Log.e(TAG,"Initialization failed",e);
            stopSelf();
        } finally {
            if (decoder != 0) close(decoder);
            if (speech != 0) close(speech);
        }
    }
    // Null skips handoff. Only microphone mode returns an empty request.
    String capture(long decoder, long speech) throws JSONException {
        SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
        int mono=AudioFormat.CHANNEL_IN_MONO, pcm=AudioFormat.ENCODING_PCM_16BIT;
        // Two seconds of 16 kHz mono PCM16 while Vosk processes the pre-wake audio.
        AudioRecord recorder=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,mono,pcm,
                Math.max(2 * 16000 * 2,AudioRecord.getMinBufferSize(16000,mono,pcm)*2));
        try {
            listenerSession = recorder.getAudioSessionId();
            recorder.startRecording();
            if (recorder.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING) return null;
            short[] samples=new short[16000 / FRAMES_PER_SECOND];
            short[] recent = new short[48000];
            int buffered = 0;
            int silent=0, frames=0;
            show("Listening");
            while (running) {
                if (SystemClock.elapsedRealtime() < yieldMicUntil || (++frames%4==0 && occupied(recorder))) {
                    show("Mic busy");
                    return null;
                }
                int count=recorder.read(samples,0,samples.length);
                if (count<=0) return null;
                if (SystemClock.elapsedRealtime() < yieldMicUntil) return null;
                silent+=count;
                for (int i=0;i<count;i++) if (samples[i]!=0) { silent=0; break; }
                if (silent>=80000) {
                    show("Retrying");
                    if (SystemClock.elapsedRealtime()-lastDock>30000) {
                        lastDock=SystemClock.elapsedRealtime();
                        main.post(() -> dock(this));
                    }
                    return null;
                }
                // Keep the audio from before detection so fast command words aren't lost.
                int retained = Math.min(buffered, recent.length - count);
                System.arraycopy(recent, buffered - retained, recent, 0, retained);
                System.arraycopy(samples, 0, recent, retained, count);
                buffered = retained + count;
                wakeSamples += count;
                String result = feed(decoder, samples, count, true);
                int tail = result == null ? -1 : wakeTail(result, prefs.getBoolean(ALLOW_SHORT_WAKE, true), buffered);
                if (tail >= 0) {
                    boolean transcribing = prefs.getBoolean(TRANSCRIBE_COMMAND, true);
                    main.post(() -> confirmWake(transcribing));
                    if (!transcribing) return "";
                    String command;
                    try {
                        System.arraycopy(recent, buffered - tail, recent, 0, tail);
                        command = transcribe(recorder, speech, recent, tail, samples);
                    } catch (JSONException | RuntimeException e) {
                        // JSON exception messages may contain the recognition result.
                        Log.w(TAG, "Command capture ended: " + e.getClass().getSimpleName());
                        return null;
                    } finally {
                        // End the badge on every exit, including silence, mic loss and decoder errors.
                        main.post(() -> {
                            if (!running) return;
                            capturingCommand = false;
                            if (indicator != null) indicator.updateBadge();
                        });
                    }
                    if (command != null) return command;
                    // Re-arm immediately without replaying the previous wake or reopening the mic.
                    reset(decoder);
                    buffered = 0;
                    silent = 0;
                }
            }
            return null;
        } finally {
            recorder.release();
        }
    }

    private static final int MAX_COMMAND_FRAMES = 10 * FRAMES_PER_SECOND;

    private String endCapture(long start, String reason, String command) {
        Log.i(TAG, "Command capture ended: " + reason + ", elapsedMs="
                + (SystemClock.elapsedRealtime() - start));
        return command;
    }

    String transcribe(AudioRecord recorder, long speech, short[] recent, int buffered, short[] samples)
            throws JSONException {
        long start = SystemClock.elapsedRealtime();
        Log.i(TAG, "Command capture started");
        if (speech == 0) return endCapture(start, "decoder unavailable", null);
        reset(speech);
        String result = buffered == 0 ? null : feed(speech, recent, buffered, true);
        final int graceFrames = graceTenths(this) * FRAMES_PER_SECOND / 10;
        int commandStartFrame = -1;
        long commandStartTime = 0;
        boolean segmentStarted = false;
        int deadline = commandWaitTenths(this) * FRAMES_PER_SECOND / 10;
        StringBuilder command = new StringBuilder();
        for (int frames = 0; ; frames++) {
            if (!running) return endCapture(start, "listener stopped", null);
            if (SystemClock.elapsedRealtime() < yieldMicUntil)
                return endCapture(start, "microphone yielded", null);
            if (frames % 4 == 0 && occupied(recorder))
                return endCapture(start, "microphone unavailable", null);
            if (result != null) {
                JSONObject decoded = new JSONObject(result);
                if (decoded.has("partial")) {
                    String partial = decoded.optString("partial").trim();
                    if (command.length() == 0 && partial.matches("hey|(?:hey )?alexa")) partial = "";
                    segmentStarted |= !partial.isEmpty();
                } else {
                    String text = decoded.optString("text").trim();
                    segmentStarted = false;
                    if (command.length() == 0 && text.matches("(?:hey )?alexa(?: .*)?")) {
                        text = text.replaceFirst("^(?:hey )?alexa *", "");
                        if (text.isEmpty()) commandStartFrame = -1;
                        deadline = frames + commandWaitTenths(this) * FRAMES_PER_SECOND / 10;
                    }
                    if (!text.isEmpty()) {
                        // A Vosk endpoint may just be a pause in a longer command.
                        if (command.length() > 0) command.append(' ');
                        command.append(text);
                        deadline = frames + graceFrames;
                        Log.i(TAG, "Command segment finalized; waiting for continuation");
                    }
                }
            }
            if (commandStartFrame < 0 && (segmentStarted || command.length() > 0)) {
                commandStartFrame = frames;
                commandStartTime = SystemClock.elapsedRealtime();
                Log.i(TAG, "Command speech detected, waitMs=" + (commandStartTime - start));
            }
            if (!segmentStarted && frames >= deadline) {
                if (command.length() == 0) return endCapture(start, "wake wait expired", null);
                return endCapture(start, "continuation window closed", command.toString());
            }
            if (commandStartFrame >= 0 && (frames - commandStartFrame >= MAX_COMMAND_FRAMES
                    || SystemClock.elapsedRealtime() - commandStartTime >= 10000)) {
                // Never submit a known-incomplete command while another segment is in progress.
                if (command.length() > 0 && !segmentStarted)
                    return endCapture(start, "capture limit after final segment", command.toString());
                return endCapture(start, "capture limit without complete command", null);
            }
            int count = recorder.read(samples, 0, samples.length);
            if (count <= 0) return endCapture(start, "audio read failed: " + count, null);
            if (SystemClock.elapsedRealtime() < yieldMicUntil)
                return endCapture(start, "microphone yielded", null);
            result = feed(speech, samples, count, !segmentStarted);
        }
    }
}
