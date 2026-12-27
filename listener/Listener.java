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
    static Listener activeListener;
    static volatile AlexaTextInput textInput;
    final Handler main = new Handler(Looper.getMainLooper());
    volatile boolean running, waiting, capturing;
    volatile boolean hearingSound;
    long lastAudibleFrame;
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
    static void start(Context c) {
        if (enabled(c)) c.startForegroundService(new Intent(c, Listener.class));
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
    public static class Controls extends Activity {
        Button toggle;

        public void onCreate(Bundle state) {
            super.onCreate(state);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.setBackgroundColor(0xff101923);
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
            transcribe.setOnCheckedChangeListener((button, checked) -> {
                prefs.edit().putBoolean(TRANSCRIBE_COMMAND, checked).apply();
                modeHint.setText(commandModeHint(checked));
            });
            Button destination = new Button(this);
            updateDestination(destination);
            destination.setOnClickListener(v -> chooseDestination(destination));
            box.addView(destination);
            Button noResponseTimeout = new Button(this);
            updateNoResponseTimeout(noResponseTimeout);
            noResponseTimeout.setOnClickListener(v -> chooseNoResponseTimeout(noResponseTimeout));
            box.addView(noResponseTimeout);
            Button back = new Button(this);
            back.setText("Back to launcher");
            back.setOnClickListener(v -> finish());
            box.addView(back);
            setContentView(box);
        }
        @Override protected void onStart() {
            super.onStart();
            toggle.setText(enabled(this) ? "Pause listening" : "Start listening");
        }
        private String commandModeHint(boolean transcribe) {
            return transcribe
                    ? "Say the wake word and command together. The text is sent to Falcon."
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
        void updateNoResponseTimeout(Button button) {
            button.setText("Silence timeout: " + noResponseTimeoutSeconds(this) + " seconds");
        }
        void chooseNoResponseTimeout(Button button) {
            NumberPicker seconds = new NumberPicker(this);
            seconds.setMinValue(MIN_NO_RESPONSE_TIMEOUT);
            seconds.setMaxValue(MAX_NO_RESPONSE_TIMEOUT);
            seconds.setValue(noResponseTimeoutSeconds(this));
            AlertDialog picker = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Return if Alexa is silent")
                    .setView(seconds)
                    .setPositiveButton("Save", (dialog, which) -> {
                        getSharedPreferences("state", 0).edit()
                                .putInt(NO_RESPONSE_TIMEOUT, seconds.getValue()).apply();
                        updateNoResponseTimeout(button);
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
            else stopService(new Intent(this, Listener.class));
            toggle.setText(on ? "Pause listening" : "Start listening");
        }
    }
    public static class Indicator extends Activity {
        private static final long SHIFT_INTERVAL_MS = 60_000;
        private static final int GRID_SIZE = 10;
        private static final int POSITION_COUNT = GRID_SIZE * GRID_SIZE;
        TextView text;
        ImageView badge;
        LinearLayout contents;
        FrameLayout frame;
        private final Random random = new Random();
        private int position = random.nextInt(POSITION_COUNT);
        private float jitterX = random.nextFloat(), jitterY = random.nextFloat();
        boolean badgeVisible;

        private final Runnable shiftIndicator = new Runnable() {
            @Override public void run() {
                position = (position + 1 + random.nextInt(POSITION_COUNT - 1)) % POSITION_COUNT;
                jitterX = random.nextFloat();
                jitterY = random.nextFloat();
                positionContents();
                contents.postDelayed(this, SHIFT_INTERVAL_MS);
            }
        };

        @Override public void onCreate(Bundle state) {
            super.onCreate(state);
            frame = new FrameLayout(this) {
                @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                    super.onLayout(changed, left, top, right, bottom);
                    positionContents();
                }
            };
            frame.setBackgroundColor(0xff000000);
            frame.setPadding(dp(4), dp(4), dp(4), dp(4));
            contents = new LinearLayout(this);
            contents.setOrientation(LinearLayout.VERTICAL);
            contents.setGravity(Gravity.CENTER_HORIZONTAL);
            text = label(this, status, 14);
            text.setTextColor(0xff49796e);
            contents.addView(text);

            badge = new ImageView(this);
            badge.setImageResource(android.R.drawable.ic_btn_speak_now);
            badge.setAlpha(0f);
            badge.setColorFilter(0xff91ddcf);
            badge.setPadding(dp(5), dp(5), dp(5), dp(5));
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            GradientDrawable background = new GradientDrawable();
            background.setShape(GradientDrawable.OVAL);
            background.setColor(0xd9222c2b);
            background.setStroke(dp(1), 0xff487970);
            badge.setBackground(background);
            contents.addView(badge, new LinearLayout.LayoutParams(dp(42), dp(42)));

            frame.addView(contents, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
            setContentView(frame);
            indicator = this;
            refreshListeningBadge();
        }

        @Override protected void onStart() {
            super.onStart();
            contents.postDelayed(shiftIndicator, SHIFT_INTERVAL_MS);
        }

        @Override protected void onStop() {
            contents.removeCallbacks(shiftIndicator);
            super.onStop();
        }

        @Override public void onDestroy() {
            badge.animate().cancel();
            if (indicator == this) indicator = null;
            super.onDestroy();
        }

        private void setListeningBadge(boolean visible) {
            if (badgeVisible == visible) return;
            badgeVisible = visible;
            badge.animate().alpha(visible ? 0.78f : 0f)
                    .setDuration(visible ? 160 : 280).start();
        }

        private int dp(int size) {
            return Math.round(size * getResources().getDisplayMetrics().density);
        }

        private void positionContents() {
            int travelX = Math.max(0, frame.getWidth() - frame.getPaddingRight() - contents.getRight());
            int travelY = Math.max(0, frame.getHeight() - frame.getPaddingBottom() - contents.getBottom());
            contents.setTranslationX(travelX * (position % GRID_SIZE + jitterX) / GRID_SIZE);
            contents.setTranslationY(travelY * (position / GRID_SIZE + jitterY) / GRID_SIZE);
        }
    }

    public static class AlexaTextInput extends AccessibilityService {
        @Override protected void onServiceConnected() {
            textInput = this;
        }
        @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
        @Override public void onInterrupt() {}
        @Override public void onDestroy() {
            if (textInput == this) textInput = null;
            super.onDestroy();
        }

        boolean send(String request) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            try {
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
                if (fields.size() != 1 || buttons.size() != 1) return false;
                AccessibilityNodeInfo field = fields.get(0), button = buttons.get(0);
                if (!field.isEditable() || !field.isVisibleToUser() || !button.isVisibleToUser()
                        || !button.isEnabled() || !button.isClickable()) return false;
                CharSequence existing = field.isShowingHintText() ? "" : field.getText();
                Bundle arguments = new Bundle();
                arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, request);
                if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) return false;
                if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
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

    static void refreshListeningBadge() {
        if (indicator == null) return;
        Listener listener = activeListener;
        indicator.setListeningBadge(listener != null && listener.capturing && listener.hearingSound);
    }

    // Meter the same PCM frames we already read; this doesn't affect recognition.
    void meterSpeech(short[] samples, int count) {
        if (textInput == null) return;
        long energy = 0;
        for (int i = 0; i < count; i++) energy += samples[i] * samples[i];
        long now = SystemClock.uptimeMillis();
        if (energy >= 250L * 250 * count) lastAudibleFrame = now;
        // Stay steady through brief gaps between words instead of pulsing syllable by syllable.
        boolean audible = lastAudibleFrame != 0 && now - lastAudibleFrame < 350;
        if (audible == hearingSound) return;
        hearingSound = audible;
        main.post(Listener::refreshListeningBadge);
    }
    void show(String s) {
        if (s.equals(status)) return;
        status = s;
        Log.i(TAG, s);
        main.post(() -> { if (indicator != null) indicator.text.setText(s); });
    }
    // Portal firmware silences recorders without a visible activity.
    void dock() {
        for (Display d : getSystemService(DisplayManager.class).getDisplays()) {
            if (!d.getName().equals("Overlay #1") || d.getMode().getPhysicalWidth() != 160
                    || d.getMode().getPhysicalHeight() != 120) continue;
            startActivity(new Intent(this, Indicator.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    ActivityOptions.makeBasic().setLaunchDisplayId(d.getDisplayId()).toBundle());
            return;
        }
        show("Display missing");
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
        audio.registerAudioRecordingCallback(recordingChanges, main);
        registerReceiver(done, new IntentFilter(FALCON + ".TURN_DONE"), "amazon.speech.permission.END_LISTEN_STATE", main);
        if (!enabled(this)) { stopSelf(); return; }
        running = true;
        activeListener = this;
        dock();
        new Thread(this::listen, "WakeAudio").start();
    }
    public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }
    public IBinder onBind(Intent i) { return null; }
    public void onDestroy() {
        running = false;
        if (activeListener == this) activeListener = null;
        main.removeCallbacksAndMessages(null);
        audio.unregisterAudioRecordingCallback(recordingChanges);
        refreshListeningBadge();
        releaseScreenWake();
        unregisterReceiver(done);
        if (indicator != null) indicator.finishAndRemoveTask();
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
            // Falcon needs extra time to resume after the display wakes.
            launchAlexa(900);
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
            textDeadline = SystemClock.uptimeMillis() + listenDelay + 1400;
            main.postDelayed(deliverRequest, listenDelay);
            main.postDelayed(timeout,12000);
            if (!responseInProgress)
                main.postDelayed(noResponseTimeout, silenceSeconds * 1000L);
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
            Log.w(TAG, "Falcon text field unavailable; using microphone");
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
    static boolean match(String result, boolean allowShortWake) throws JSONException {
        JSONObject json = new JSONObject(result);
        JSONArray words = json.optJSONArray(json.has("partial") ? "partial_result" : "result");
        if (words == null || words.length() == 0) return false;
        // Match only the opening words, even if the command has already started.
        JSONObject wake = words.getJSONObject(0);
        if ("hey".equals(wake.optString("word")) && words.length() >= 2) {
            wake = words.getJSONObject(1);
        } else if (!allowShortWake) {
            return false;
        }
        return "alexa".equals(wake.optString("word")) && wake.optDouble("conf", 0) >= 0.75;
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
                catch (RuntimeException | JSONException e) { Log.w(TAG,"Retrying input",e); }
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
    // Null means no wake, an empty string means wake without a typed request.
    String capture(long decoder, long speech) throws JSONException {
        SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
        int mono=AudioFormat.CHANNEL_IN_MONO, pcm=AudioFormat.ENCODING_PCM_16BIT;
        AudioRecord recorder=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,mono,pcm,
                Math.max(16000,AudioRecord.getMinBufferSize(16000,mono,pcm)*2));
        try {
            listenerSession = recorder.getAudioSessionId();
            recorder.startRecording();
            if (recorder.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING) return null;
            capturing = true;
            main.post(Listener::refreshListeningBadge);
            short[] samples=new short[1600];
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
                meterSpeech(samples, count);
                silent+=count;
                for (int i=0;i<count;i++) if (samples[i]!=0) { silent=0; break; }
                if (silent>=80000) {
                    show("Retrying");
                    if (SystemClock.elapsedRealtime()-lastDock>30000) {
                        lastDock=SystemClock.elapsedRealtime();
                        main.post(this::dock);
                    }
                    return null;
                }
                // Keep the audio from before detection so fast command words aren't lost.
                int retained = Math.min(buffered, recent.length - count);
                System.arraycopy(recent, buffered - retained, recent, 0, retained);
                System.arraycopy(samples, 0, recent, retained, count);
                buffered = retained + count;
                String result = feed(decoder, samples, count, true);
                if (result != null && match(result, prefs.getBoolean(ALLOW_SHORT_WAKE, true))) {
                    if (!prefs.getBoolean(TRANSCRIBE_COMMAND, true) || speech == 0 || textInput == null)
                        return "";
                    return transcribe(recorder, speech, recent, buffered, samples);
                }
            }
            return null;
        } finally {
            capturing = false;
            hearingSound = false;
            lastAudibleFrame = 0;
            recorder.release();
            main.post(Listener::refreshListeningBadge);
        }
    }

    String transcribe(AudioRecord recorder, long speech, short[] recent, int buffered, short[] samples)
            throws JSONException {
        reset(speech);
        String result = feed(speech, recent, buffered, false);
        boolean wakeOnly = false;
        boolean commandStarted = false;
        int commandStartDeadline = 0;
        for (int frames = 0; frames <= 100; frames++) {
            if (result != null) {
                JSONObject decoded = new JSONObject(result);
                if (decoded.has("partial")) {
                    commandStarted |= !decoded.optString("partial").trim().isEmpty();
                } else {
                    String text = decoded.optString("text").trim();
                    if (text.matches("(?:hey )?alexa .+"))
                        return text.replaceFirst("^(?:hey )?alexa +", "");
                    if (!wakeOnly && text.matches("(?:hey )?alexa")) {
                        // Vosk can end the first segment during a pause after the wake word.
                        // Keep the mic for the next segment instead of starting Falcon mid-command.
                        wakeOnly = true;
                        commandStartDeadline = frames + 16;
                    } else if (wakeOnly && !text.isEmpty()) {
                        return text;
                    } else if (!text.isEmpty()) {
                        Log.i(TAG, "No typed command after wake; using microphone");
                        return "";
                    } else {
                        commandStarted = false;
                    }
                }
            }
            if (frames == 100 || (wakeOnly && !commandStarted && frames >= commandStartDeadline))
                break;
            if (!running || SystemClock.elapsedRealtime() < yieldMicUntil
                    || (frames % 4 == 0 && occupied(recorder))) return null;
            int count = recorder.read(samples, 0, samples.length);
            if (count <= 0) return "";
            if (SystemClock.elapsedRealtime() < yieldMicUntil) return null;
            meterSpeech(samples, count);
            result = feed(speech, samples, count, wakeOnly && !commandStarted);
        }
        Log.i(TAG, "Typed capture timed out; using microphone");
        return "";
    }
}
