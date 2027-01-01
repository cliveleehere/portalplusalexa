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
    static final String CUSTOM_COMMAND = "custom_command.";

    static String commandPhrase(String text) {
        return text.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    static Map<String, String> launcherApps(Context context) {
        PackageManager packages = context.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, String> apps = new HashMap<>();
        for (ResolveInfo app : packages.queryIntentActivities(launcher, 0)) {
            apps.put(app.activityInfo.packageName,
                    packages.getApplicationLabel(app.activityInfo.applicationInfo).toString());
        }
        return apps;
    }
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
    static final String CAPTIONS = "live_captions", CAPTION_SIZE = "caption_size",
            CAPTION_SECONDS = "caption_seconds";
    static final String[] CAPTION_SIZES = {"Small", "Medium", "Large"};
    static int captionSize(SharedPreferences prefs) {
        return Math.max(0, Math.min(2, prefs.getInt(CAPTION_SIZE, 1)));
    }
    static int captionSeconds(SharedPreferences prefs) {
        return Math.max(0, Math.min(5, prefs.getInt(CAPTION_SECONDS, 2)));
    }
    static final int DEFAULT_WAKE_VOLUME = 75;
    static final String PLAYBACK_VOLUME = "playback_volume";
    static final int DEFAULT_PLAYBACK_VOLUME = 15;

    // Audio focus alone cannot request a specific attenuation on Android 9.
    // Serialize capture cleanup with service shutdown; never restore twice.
    private int originalVolume, duckedVolume = -1;
    private synchronized void lowerPlayback(SharedPreferences prefs) {
        int percent = prefs.getInt(PLAYBACK_VOLUME, DEFAULT_PLAYBACK_VOLUME);
        if (!running || percent >= 100 || duckedVolume >= 0) return;
        try {
            if (!audio.isMusicActive() || audio.isVolumeFixed() || audio.isBluetoothA2dpOn()
                    || audio.isWiredHeadsetOn() || audio.getMode() != AudioManager.MODE_NORMAL) return;
            originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            int target = percent <= 0 ? 0 : Math.max(1, Math.round(originalVolume * percent / 100f));
            if (target >= originalVolume) return;
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            duckedVolume = target;
            Log.i(TAG, "Playback ducked: " + originalVolume + " -> " + target);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot lower playback", e);
        }
    }

    private synchronized void restorePlayback() {
        if (duckedVolume < 0) return;
        try {
            if (!audio.isBluetoothA2dpOn() && !audio.isWiredHeadsetOn()
                    && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == duckedVolume) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0);
                Log.i(TAG, "Playback restored: " + originalVolume);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot restore playback", e);
        } finally {
            duckedVolume = -1;
        }
    }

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

    static final String PROFILE = "wake_features_v1", MODE = "wake_detector_v2";
    static final String WEIGHTED = "combined_weighted", BALANCE = "combined_personal_percent";
    static int balance(SharedPreferences prefs) {
        return Math.max(20, Math.min(80, prefs.getInt(BALANCE, 60)));
    }
    static String balanceLabel(int personal) {
        return "Standard " + (100 - personal) + "% · Personal " + personal + "%";
    }
    static final int STANDARD = 0, PERSONAL = 1, COMBINED = 2;
    static final String[] DETECTORS = {"Standard · Vosk", "Personal", "Combined"};
    static volatile VoiceBank bank;
    static final String USE_FILTERS = "use_false_filters", LAST_BLOCK = "filter_block_time_";
    private WakeProfile.MatchOrder matchOrder;

    private static long[] blockTimes(SharedPreferences prefs, WakeProfile filters) {
        long[] times = new long[filters.added.size()];
        for (int i = 0; i < times.length; i++)
            times[i] = prefs.getLong(LAST_BLOCK + filters.added.get(i), 0);
        return times;
    }

    private boolean blockedByFilter(float[][] sample, boolean testing) {
        SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
        if (!prefs.getBoolean(USE_FILTERS, true)) return false;
        WakeProfile filters = bank.feedback;
        if (matchOrder == null || matchOrder.filters != filters)
            matchOrder = new WakeProfile.MatchOrder(filters, blockTimes(prefs, filters));
        long id = matchOrder.match(sample, !testing);
        if (id == 0 || filters != bank.feedback) return false;
        if (!testing) {
            long time = System.currentTimeMillis();
            main.post(() -> {
                if (!bank.feedback.added.contains(id)) return;
                prefs.edit().putLong(LAST_BLOCK + id, time).apply();
                if (visibleControls != null) visibleControls.refreshFilters();
            });
        }
        return true;
    }

    static int detector(SharedPreferences prefs) {
        int mode = prefs.getInt(MODE, STANDARD);
        return mode >= PERSONAL && mode <= COMBINED && bank.ready()
                && prefs.getBoolean(ALLOW_SHORT_WAKE, true) ? mode : STANDARD;
    }
    static volatile WakeEvent currentWake;
    // Main-thread only. Keep just one fingerprint, never the service or the command.
    static LastWake lastWake;
    static Controls visibleControls;
    static final class LastWake {
        final long time = System.currentTimeMillis();
        final float[][] features;
        final String source;
        LastWake(float[][] features, String source) {
            this.features = features;
            this.source = source;
        }

        String unavailable(WakeProfile p) {
            if (features == null) return "Wake audio too short, quiet or outside the buffer to train";
            // add/undo retain the same feature arrays for the lifetime of this process.
            if (p.negative.contains(features)) return "Marked as false";
            if (p.negative.size() >= WakeProfile.FILTER_LIMIT) return "Filters full · delete a false wake first";
            return null;
        }
    }

    static class WakeEvent {
        final LastWake sample;
        final Listener service;
        volatile boolean cancelled, handedOff;
        WakeEvent(Listener service, float[][] features, String source) {
            this.service = service;
            sample = new LastWake(features, source);
        }
    }

    static synchronized VoiceBank loadProfile(Context context) {
        if (bank == null) {
            try {
                SharedPreferences prefs = context.getSharedPreferences("state", 0);
                bank = VoiceBank.decode(prefs.getString(PROFILE, ""));
                // Older installs retained just the most recent live block.
                long id = prefs.getLong("last_filter_id", 0);
                if (id != 0) {
                    SharedPreferences.Editor migration = prefs.edit()
                            .remove("last_filter_id").remove("last_filter_time");
                    if (bank.feedback.added.contains(id))
                        migration.putLong(LAST_BLOCK + id, prefs.getLong("last_filter_time", 0));
                    migration.apply();
                }
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Invalid training data; using standard wake detection");
                bank = new VoiceBank();
            }
        }
        return bank;
    }

    static synchronized void saveProfile(Context context, VoiceBank updated) {
        SharedPreferences.Editor editor = context.getSharedPreferences("state", 0).edit();
        editor.putString(PROFILE, updated.encode());
        if (bank.feedback != updated.feedback)
            for (long id : bank.feedback.added)
                if (!updated.feedback.added.contains(id)) editor.remove(LAST_BLOCK + id);
        if (!updated.ready()) editor.putInt(MODE, STANDARD);
        editor.apply();
        bank = updated;
        if (visibleControls != null) visibleControls.refreshDetector();
        if (visibleControls != null) visibleControls.refreshLastWake();
    }

    private static String reportFalseWake(Context context, LastWake sample) {
        if (sample == null || sample != lastWake) return "Last wake changed · check the time and try again";
        WakeProfile previous = loadProfile(context).feedback;
        String problem = sample.unavailable(previous);
        if (problem != null) return problem;
        if (previous.isDuplicate(sample.features)) return "A nearly identical filter is already saved";
        saveProfile(context, bank.feedback(previous.add(sample.features, true)));
        return "False wake saved · see Manage false wakes";
    }

    static void bindFeedback(View view) {
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        view.setContentDescription("Cancel wake. Hold to report a false wake.");
        view.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    float x = event.getX() - v.getWidth()/2f;
                    float y = event.getY() - v.getHeight()/2f;
                    if (x*x + y*y > v.getWidth()*v.getWidth()/4f) return true;
                    WakeEvent pressed = currentWake;
                    if (pressed == null) return false;
                    pressed.cancelled = true;
                    if (textInput != null) textInput.hideCaption();
                    // Keep this view attached through the long-press gesture.
                    badgeUntil = SystemClock.uptimeMillis() + ViewConfiguration.getLongPressTimeout() + 500;
                    if (!pressed.handedOff && pressed.service.waiting) pressed.service.finishTurn();
                    if (indicator != null) indicator.updateBadge();
                }
                return false;
            }
        });
        view.setOnClickListener(v -> feedback(v, false));
        view.setOnLongClickListener(v -> { feedback(v, true); return true; });
    }

    private static void feedback(View view, boolean learn) {
        WakeEvent wake = currentWake;
        if (wake == null) return;
        wake.cancelled = true;
        if (textInput != null) textInput.hideCaption();
        if (!wake.handedOff && wake.service.waiting) wake.service.finishTurn();
        Context context = view.getContext();
        String message = wake.handedOff ? "Already handed off to Falcon" : "Wake cancelled";
        if (learn) message = reportFalseWake(context, wake.sample);
        badgeUntil = 0;
        capturingCommand = false;
        if (indicator != null) indicator.updateBadge();
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
    }

    static final String GUARD = "ignore_reply_audio";
    volatile long responseGuardUntil;
    static final String VAD = "voice_activity";
    static final String SOFTWARE_NS = "software_noise_level";
    static int noiseLevel(SharedPreferences prefs) {
        return Math.max(0, Math.min(3, prefs.getInt(SOFTWARE_NS, 2)));
    }
    static final int MINT = 0xff35ffcf, BLUE = 0xff64c5ff, AMBER = 0xffffc256;
    static int badgeColor = MINT;
    private int lastColor = MINT;
    private final SpeechLab.Voice voice = new SpeechLab.Voice();
    static volatile int noiseFloor = -60;
    static volatile String filterStatus = "No active recorder";
    static volatile Benchmark benchmark;

    private void color(int value) {
        if (value == lastColor) return;
        lastColor = value;
        main.post(() -> {
            if (!running || !capturingCommand) return;
            badgeColor = value;
            if (indicator != null) indicator.badge.invalidate();
            if (textInput != null && textInput.mic != null) textInput.mic.invalidate();
            if (textInput != null && textInput.captionWake == currentWake && currentWake != null
                    && textInput.caption != null) textInput.caption.setTextColor(value);
        });
    }

    private static SpeechLab.Suppressor createFilter(int level) {
        SpeechLab.Suppressor filter = new SpeechLab.Suppressor(level);
        filterStatus = "Software noise suppression: " + SpeechLab.Suppressor.LEVELS[level];
        Log.i(TAG, filterStatus);
        return filter;
    }

    // The UI requests trials; the existing recording thread owns all DSP and counters.
    static class Benchmark {
        static final int TRAIN = 1, WAKE = 2, CONTROL = 3;
        final SpeechLab.Score vosk = new SpeechLab.Score(), personal = new SpeechLab.Score();
        volatile int request;
        volatile boolean ready;
        int selected = -1;
        PersonalDetector matcher, weightedMatcher;
        SpeechLab.Weighted fusion;
        final SpeechLab.Score weightedScore = new SpeechLab.Score();
        int weightedHit;
        long weightedCpu;
        boolean enrolling;
        final SpeechLab.Score combined = new SpeechLab.Score();
        final short[] trialAudio = new short[48000];
        int trialSize, combinedHit;
        volatile String message = "Waiting for listener…";
        volatile String summary = "";
        SpeechLab.Keyword keyword;
        int frames, voskHit, personalHit, voiced;
        long voskCpu, personalCpu;
        double floor;

        void abort() {
            keyword = null;
            Arrays.fill(trialAudio, (short)0);
            ready = false;
            message = "Recorder interrupted. Retry when listening resumes.";
            request = 0;
        }

        void frame(Listener owner, long decoder, short[] pcm, int count, SharedPreferences prefs)
                throws JSONException {
            int mode = request;
            if (mode == -1) return; // waiting for the main thread to store the example
            if (mode == 0) {
                if (!ready) {
                    message = "Ready · tap a button to start";
                    ready = true;
                }
                return;
            }
            if (keyword == null) {
                reset(decoder);
                owner.voice.clearSpeech();
                keyword = new SpeechLab.Keyword();
                frames = voiced = trialSize = 0;
                combinedHit = -1;
                matcher = mode == TRAIN || !bank.ready() || !prefs.getBoolean(ALLOW_SHORT_WAKE, true)
                        ? null : new PersonalDetector(bank, selected, sample -> owner.blockedByFilter(sample, true));
                fusion = matcher == null ? null : new SpeechLab.Weighted(balance(prefs), sensitivity(prefs).percent);
                weightedMatcher = fusion == null ? null : new PersonalDetector(bank, selected,
                        sample -> owner.blockedByFilter(sample, true), fusion);
                weightedHit = -1;
                weightedCpu = 0;
                voskHit = personalHit = -1;
                personalCpu = voskCpu = 0;
                floor = noiseFloor;
            }
            frames++;
            message = (enrolling ? "Say Alexa once" : mode == CONTROL ? "No wake word" : "Say the wake phrase once")
                    + " · " + (31 - frames) / 10.0 + " s";
            long before = Debug.threadCpuTimeNanos();
            if (mode == TRAIN) keyword.add(pcm, count, floor);
            else if (matcher != null && matcher.feed(pcm, count, floor) != null && personalHit < 0)
                personalHit = frames * 100;
            personalCpu += Debug.threadCpuTimeNanos() - before;
            if (owner.voice.process(pcm, count, false)) voiced++;
            if (mode != TRAIN) {
                before = Debug.threadCpuTimeNanos();
                System.arraycopy(pcm, 0, trialAudio, trialSize, count);
                trialSize += count;
                owner.wakeSamples += count;
                String json = feed(decoder, pcm, count, true);
                long decodeCpu = Debug.threadCpuTimeNanos() - before;
                if (json != null && owner.wakeTail(json, prefs.getBoolean(ALLOW_SHORT_WAKE, true),
                        trialSize, sensitivity(prefs).percent, true, trialAudio, COMBINED, null) >= 0) {
                    if (voskHit < 0) voskHit = frames * 100;
                    if (owner.combinedVoskHit && combinedHit < 0) combinedHit = frames * 100;
                }
                if (personalHit >= 0 && combinedHit < 0) combinedHit = personalHit;
                voskCpu += Debug.threadCpuTimeNanos() - before;
                if (fusion != null) {
                    before = Debug.threadCpuTimeNanos();
                    fusion.advance(count);
                    boolean hit = json != null && owner.wakeTail(json, true, trialSize, fusion.sensitivity,
                            true, trialAudio, COMBINED, fusion) >= 0;
                    if (!hit) hit = weightedMatcher.feed(pcm, count, floor) != null;
                    if (hit && weightedHit < 0) weightedHit = frames * 100;
                    weightedCpu += decodeCpu + Debug.threadCpuTimeNanos() - before;
                }
            }
            if (frames < 30) return;
            if (mode == TRAIN) {
                request = -1;
                final float[][] sample = keyword.template();
                keyword = null;
                owner.main.post(() -> {
                    if (benchmark != this || request != -1) return;
                    if (sample == null) message = "Try again · say Alexa clearly once in a quieter room";
                    else {
                        WakeProfile data = bank.people.get(selected).examples;
                        saveProfile(owner, bank.examples(selected, data.add(sample, false)));
                        message = "Saved · try another distance";
                    }
                    request = 0;
                });
                return;
            } else {
                vosk.add(mode == WAKE, voskHit, voskCpu);
                personal.add(mode == WAKE, personalHit, personalCpu);
                combined.add(mode == WAKE, combinedHit, voskCpu + personalCpu);
                if (fusion != null) weightedScore.add(mode == WAKE, weightedHit, weightedCpu);
                message = (mode == WAKE ? "Wake" : "Control") + " · Vosk " + hit(voskHit)
                        + (matcher == null ? "" : " · Personal " + hit(personalHit)) + " · VAD " + voiced * 100 + " ms";
                summary = vosk.report("Standard") + (matcher == null ? "\nPersonal and Combined unavailable"
                        : "\n" + personal.report("Personal") + "\n" + combined.report("Combined · Classic")
                        + "\n" + weightedScore.report("Weighted " + (100-fusion.personalPercent) + "/" + fusion.personalPercent));
                Arrays.fill(trialAudio, (short)0);
                Log.i(TAG, "Benchmark " + message + " threshold=" + sensitivity(prefs).percent
                        + " floor=" + (int)floor + " dBFS " + filterStatus + " " + summary.replace('\n', ' '));
            }
            keyword = null;
            request = 0;
        }
        String hit(int ms) { return ms < 0 ? "no trigger" : ms + " ms"; }
    }


    enum Sensitivity {
        CONSERVATIVE("Conservative", 85), NORMAL("Normal", 75),
        SENSITIVE("Sensitive", 65), VERY_SENSITIVE("Very sensitive", 55);

        final String label;
        final int percent;
        Sensitivity(String name, int percent) {
            this.percent = percent;
            label = name + " (" + percent + "%)";
        }
        static Sensitivity fromPercent(int percent) {
            switch (percent) {
                case 85: return CONSERVATIVE;
                case 65: return SENSITIVE;
                case 55: return VERY_SENSITIVE;
                default: return NORMAL;
            }
        }
    }
    static final String WAKE_THRESHOLD = "wake_threshold_percent";
    static Sensitivity sensitivity(SharedPreferences prefs) {
        return Sensitivity.fromPercent(prefs.getInt(WAKE_THRESHOLD, Sensitivity.NORMAL.percent));
    }

    // Session-only measurements. Never retain samples or recognized text here.
    static class Diagnostics {
        static volatile boolean meterOpen;
        static volatile int level;
        static volatile long lastLevelMs;
        static volatile String accepted = "—", rejected = "—", ended = "—";
        static volatile int acceptedCount, rejectedCount;
        static volatile long speechDelay = -1;
        static volatile int heldMs;
        static volatile String phase;

        static void measure(short[] samples, int count) {
            if (!meterOpen || count <= 0) return;
            long sum = 0;
            for (int i = 0; i < count; i++) sum += samples[i] * samples[i];
            level = (int) Math.round(10 * Math.log10(Math.max(1.0, (double) sum / count) / 1073741824.0));
            lastLevelMs = SystemClock.elapsedRealtime();
        }
        static String score(double confidence) {
            return String.format(Locale.US, "%.1f%%", confidence * 100);
        }
    }

    public static class Controls extends Activity {
        private AlertDialog labDialog;

        private Switch setting(SharedPreferences prefs, String key, String title, boolean fallback) {
            Switch option = new Switch(this);
            option.setText(title);
            option.setTextColor(0xffe3faf6);
            option.setTextSize(18);
            option.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
            option.setChecked(prefs.getBoolean(key, fallback));
            option.setOnCheckedChangeListener((v, checked) ->
                    prefs.edit().putBoolean(key, checked).apply());
            return option;
        }

        private void showCaptions(SharedPreferences prefs, Button opener) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(24), dp(8), dp(24), dp(12));
            Switch enabled = setting(prefs, CAPTIONS, "Show live transcription", true);
            box.addView(enabled);
            box.addView(label(this, "Words may change as you speak. Tap the live banner to cancel. "
                    + "Requires Portal Listener typed requests in Accessibility.", 16));
            Button size = new Button(this), duration = new Button(this), previewCaption = new Button(this);
            box.addView(size);
            box.addView(duration);
            box.addView(previewCaption);
            Runnable refresh = () -> {
                boolean on = enabled.isChecked();
                opener.setText("Live transcription: " + (on ? "On" : "Off"));
                size.setText("Text size: " + CAPTION_SIZES[captionSize(prefs)]);
                int seconds = captionSeconds(prefs);
                duration.setText("Final text: " + (seconds == 0 ? "Hidden" : seconds + (seconds == 1 ? " second" : " seconds")));
                size.setEnabled(on);
                duration.setEnabled(on);
                previewCaption.setEnabled(on);
            };
            enabled.setOnCheckedChangeListener((button, on) -> {
                prefs.edit().putBoolean(CAPTIONS, on).apply();
                if (!on && textInput != null) textInput.hideCaption();
                refresh.run();
            });
            size.setOnClickListener(v -> profileDialog().setTitle("Text size")
                    .setSingleChoiceItems(CAPTION_SIZES, captionSize(prefs), (dialog, value) -> {
                        prefs.edit().putInt(CAPTION_SIZE, value).apply();
                        refresh.run();
                        dialog.dismiss();
                    }).show());
            duration.setOnClickListener(v -> chooseSeconds("Final text display (seconds)", CAPTION_SECONDS,
                    0, 5, captionSeconds(prefs), refresh));
            previewCaption.setText("Preview banner");
            previewCaption.setOnClickListener(v -> {
                if (textInput == null) Toast.makeText(this, "Enable Portal Listener typed requests in Accessibility",
                        Toast.LENGTH_LONG).show();
                else if (!capturingCommand) textInput.previewCaption(prefs);
            });
            refresh.run();
            profileDialog().setTitle("Live transcription").setView(box).setPositiveButton("Done", null).show();
        }

        private void showAudioSettings(SharedPreferences prefs) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad/2, pad, pad);
            Switch vad = setting(prefs, VAD, "Voice activity after wake", true);
            vad.setEnabled(prefs.getBoolean(TRANSCRIBE_COMMAND, true));
            box.addView(vad);
            Button suppression = new Button(this);
            Runnable refresh = () -> suppression.setText("Software noise suppression: "
                    + SpeechLab.Suppressor.LEVELS[noiseLevel(prefs)]);
            refresh.run();
            suppression.setOnClickListener(v -> profileDialog().setTitle("Software noise suppression")
                    .setSingleChoiceItems(SpeechLab.Suppressor.LEVELS, noiseLevel(prefs), (dialog, level) -> {
                        prefs.edit().putInt(SOFTWARE_NS, level).apply();
                        refresh.run();
                        dialog.dismiss();
                    }).show());
            box.addView(suppression);
            box.addView(label(this, "Reduces steady background noise. Try Low or Off if quiet words are missed.", 17));
            box.addView(setting(prefs, GUARD, "Ignore speech playback during replies", false));
            box.addView(label(this, "Voice activity helps keep a command open through pauses. "
                    + "Ignoring reply playback can prevent you from interrupting Alexa.", 17));
            ScrollView scroll = new ScrollView(this);
            scroll.addView(box);
            AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Speech and noise").setView(scroll).setPositiveButton("Done", null).show();
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff101923));
        }

        // Portal firmware can supply a white window behind the dark theme's white list text.
        private AlertDialog.Builder profileDialog() {
            return new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert) {
                @Override public AlertDialog show() {
                    AlertDialog dialog = super.show();
                    dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff101923));
                    return dialog;
                }
            };
        }

        private Button detectorButton, sensitivityButton, balanceButton;
        private int selectedPerson;

        private boolean detectorAvailable(SharedPreferences prefs) {
            return bank.ready() && prefs.getBoolean(ALLOW_SHORT_WAKE, true);
        }

        void refreshDetector() {
            SharedPreferences prefs = getSharedPreferences("state", 0);
            int mode = detector(prefs);
            detectorButton.setText("Detector: " + DETECTORS[mode]);
            balanceButton.setVisibility(mode == COMBINED ? View.VISIBLE : View.GONE);
            balanceButton.setText(prefs.getBoolean(WEIGHTED, false)
                    ? "Combined balance: Weighted · " + balanceLabel(balance(prefs)) : "Combined balance: Classic");
            sensitivityButton.setEnabled(mode != PERSONAL);
        }

        private void chooseBalance(SharedPreferences prefs) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(24), dp(12), dp(24), dp(12));
            Switch weighted = new Switch(this);
            weighted.setText("Use weighted detection");
            weighted.setTextSize(19);
            weighted.setMinHeight(dp(48));
            weighted.setChecked(prefs.getBoolean(WEIGHTED, false));
            box.addView(weighted);
            box.addView(label(this, "Classic accepts the first qualifying match. Weighted lets a strong match "
                    + "trigger alone or two nearby, weaker matches agree. False wake filters still apply.", 17));
            TextView split = label(this, "", 21), hint = label(this, "", 16);
            split.setPadding(0, dp(18), 0, 0);
            box.addView(split);
            SeekBar slider = new SeekBar(this);
            slider.setMax(12);
            slider.setProgress((balance(prefs) - 20) / 5);
            slider.setMinimumHeight(dp(48));
            box.addView(slider);
            box.addView(hint);
            Button reset = new Button(this);
            reset.setText("Reset to 50 / 50");
            reset.setOnClickListener(v -> slider.setProgress(6));
            box.addView(reset);
            Runnable refresh = () -> {
                int personal = 20 + slider.getProgress() * 5;
                boolean on = weighted.isChecked();
                String balance = balanceLabel(personal);
                split.setText(balance);
                split.setAlpha(on ? 1f : .5f);
                slider.setContentDescription("Detector preference: " + balance);
                slider.setEnabled(on);
                reset.setEnabled(on && personal != 50);
                hint.setText(!on ? "Classic is selected. Turn on Weighted to adjust the balance."
                        : (personal == 50 ? "Balanced preference." : personal > 50
                        ? "Favors trained voices." : "Favors Standard for guests.")
                        + " Percentages adjust thresholds, not confidence scores.");
            };
            weighted.setOnCheckedChangeListener((v, checked) -> refresh.run());
            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(SeekBar bar, int value, boolean user) { refresh.run(); }
                public void onStartTrackingTouch(SeekBar bar) {}
                public void onStopTrackingTouch(SeekBar bar) {}
            });
            refresh.run();
            ScrollView scroll = new ScrollView(this);
            scroll.addView(box);
            profileDialog().setTitle("Combined detector balance").setView(scroll)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save", (d, which) -> {
                        prefs.edit().putBoolean(WEIGHTED, weighted.isChecked())
                                .putInt(BALANCE, 20 + slider.getProgress() * 5).apply();
                        refreshDetector();
                    }).show();
        }

        private void chooseDetector(SharedPreferences prefs) {
            String[] options = {"Standard · Vosk only", "Personal · saved voices only",
                    "Combined · Classic or Weighted"};
            profileDialog().setTitle("Wake detector")
                    .setSingleChoiceItems(options, detector(prefs), (d, index) -> {
                        d.dismiss();
                        if (index != STANDARD && !detectorAvailable(prefs)) {
                            Toast.makeText(this, !prefs.getBoolean(ALLOW_SHORT_WAKE, true)
                                    ? "Enable Alexa alone first. Only Vosk verifies Hey."
                                    : "Record at least two examples for one enabled profile first.",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        prefs.edit().putInt(MODE, index).apply();
                        refreshDetector();
                    }).setNegativeButton("Cancel", null).show();
        }

        private void editName(boolean adding) {
            EditText input = new EditText(this);
            input.setSingleLine();
            input.setTextColor(0xffe3faf6);
            input.setHintTextColor(0xffa8c5d5);
            input.setHint("Profile name");
            if (!adding) input.setText(bank.people.get(selectedPerson).name);
            AlertDialog dialog = profileDialog().setTitle(adding ? "Add profile" : "Rename profile")
                    .setView(input).setPositiveButton("Save", null).setNegativeButton("Cancel", null).show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                int index = adding ? bank.people.size() : selectedPerson;
                VoiceBank.Person current = bank.people.get(selectedPerson);
                try {
                    VoiceBank updated = bank.update(index, input.getText().toString(),
                            adding || current.enabled, adding ? new WakeProfile() : current.examples);
                    selectedPerson = index;
                    saveProfile(this, updated);
                    dialog.dismiss();
                } catch (IllegalArgumentException error) {
                    input.setError(error.getMessage());
                }
            });
        }

        private void showTraining(SharedPreferences prefs) {
            Benchmark session = new Benchmark();
            session.enrolling = true;
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(22), dp(12), dp(22), dp(12));
            Button select = new Button(this), add = new Button(this), rename = new Button(this);
            Button toggleVoice = new Button(this), delete = new Button(this);
            select.setOnClickListener(v -> {
                String[] names = new String[bank.people.size()];
                for (int i = 0; i < names.length; i++) {
                    VoiceBank.Person p = bank.people.get(i);
                    names[i] = p.name + " · " + p.examples.positive.size() + (p.enabled ? "" : " · disabled");
                }
                profileDialog().setTitle("Choose profile to edit")
                        .setItems(names, (d,i) -> {
                            selectedPerson = i;
                            session.message = "Ready to record";
                        }).show();
            });
            box.addView(select);
            LinearLayout actions = new LinearLayout(this);
            add.setText("Add profile");
            rename.setText("Rename");
            delete.setText("Delete profile");
            add.setOnClickListener(v -> editName(true));
            rename.setOnClickListener(v -> editName(false));
            toggleVoice.setOnClickListener(v -> {
                VoiceBank.Person p = bank.people.get(selectedPerson);
                saveProfile(this, bank.update(selectedPerson, p.name, !p.enabled, p.examples));
            });
            delete.setOnClickListener(v -> profileDialog()
                    .setMessage("Delete " + bank.people.get(selectedPerson).name + " and its voice examples?")
                    .setNegativeButton("Cancel", null).setPositiveButton("Delete", (d,i) -> {
                        VoiceBank updated = bank.remove(selectedPerson);
                        selectedPerson = 0;
                        saveProfile(this, updated);
                        session.message = "Profile deleted";
                    }).show());
            Button[] tools = {add, rename, toggleVoice, delete};
            for (Button tool : tools)
                actions.addView(tool, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            box.addView(actions);
            TextView counts = label(this, "", 20);
            box.addView(counts);
            box.addView(label(this, "Record just “Alexa” once per example. Try 5–10 at different distances."
                    + " Two matches from the same enabled profile are required. Only acoustic features are saved."
                    + " Falcon is suspended here.", 16));
            TextView prompt = label(this, "", 18);
            box.addView(prompt);
            Button record = new Button(this);
            record.setText("Record Alexa · 3 seconds");
            box.addView(record);
            record.setOnClickListener(v -> {
                if (session.request != 0 || !session.ready) return;
                session.selected = selectedPerson;
                session.message = "Starting…";
                session.request = Benchmark.TRAIN;
            });
            TextView report = label(this, "", 16);
            box.addView(report);
            Button undoVoice = new Button(this), reset = new Button(this);
            undoVoice.setText("Undo last voice example");
            reset.setText("Clear this profile’s voice examples");
            undoVoice.setOnClickListener(v -> saveProfile(this, bank.examples(selectedPerson,
                    bank.people.get(selectedPerson).examples.undo(false))));
            reset.setOnClickListener(v -> profileDialog()
                    .setMessage("Clear voice examples for " + bank.people.get(selectedPerson).name
                            + "? Other profiles and shared false wakes will be kept.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete", (d, which) -> {
                        saveProfile(this, bank.examples(selectedPerson, new WakeProfile()));
                        session.message = "Voice examples cleared";
                    }).show());
            box.addView(undoVoice);
            box.addView(reset);
            ScrollView scroll = new ScrollView(this);
            scroll.addView(box);
            labDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Train wake word").setView(scroll).setPositiveButton("Done", null).create();
            Runnable refresh = new Runnable() {
                public void run() {
                    VoiceBank.Person p = bank.people.get(selectedPerson);
                    int n = p.examples.positive.size();
                    boolean busy = session.request != 0;
                    boolean available = enabled(Controls.this) && session.ready && "Listening".equals(status);
                    select.setText("Profile: " + p.name + " · tap to switch");
                    toggleVoice.setText(p.enabled ? "Disable" : "Enable");
                    select.setEnabled(!busy);
                    for (Button tool : tools) tool.setEnabled(!busy);
                    add.setEnabled(!busy && bank.people.size() < VoiceBank.LIMIT);
                    counts.setText("Voice examples: " + n + " / " + WakeProfile.LIMIT);
                    prompt.setText(!enabled(Controls.this) ? "Start listening to record examples"
                            : !available ? "Waiting for microphone…" : session.message);
                    record.setEnabled(!busy && available && n < WakeProfile.LIMIT);
                    undoVoice.setEnabled(!busy && n > 0);
                    reset.setEnabled(!busy && n > 0);
                    report.setText((!p.enabled ? "Profile disabled" : n < 2 ? "Need " + (2-n) + " more to match"
                            : "Profile ready") + " · Current detector: " + DETECTORS[detector(prefs)]
                            + "\nSelect your detector under Wake detection. Profiles do not verify identity.");
                    box.postDelayed(this, 200);
                }
            };
            labDialog.setOnDismissListener(d -> {
                if (benchmark == session) benchmark = null;
                box.removeCallbacks(refresh);
                labDialog = null;
            });
            benchmark = session;
            labDialog.show();
            labDialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff101923));
            refresh.run();
        }


        private void showBenchmark(SharedPreferences prefs) {
            if (!enabled(this) || capturingCommand || Diagnostics.phase != null || !"Listening".equals(status)) {
                Toast.makeText(this, "Start listening and wait for the current request to finish.", Toast.LENGTH_LONG).show();
                return;
            }
            if (detectorAvailable(prefs) && bank.people.size() > 1) {
                List<String> names = new ArrayList<>();
                List<Integer> indexes = new ArrayList<>();
                names.add("All enabled profiles");
                indexes.add(-1);
                for (int i = 0; i < bank.people.size(); i++) {
                    VoiceBank.Person p = bank.people.get(i);
                    if (p.ready()) { names.add(p.name); indexes.add(i); }
                }
                profileDialog().setTitle("Test against saved profiles")
                        .setItems(names.toArray(new String[0]), (d,i) ->
                                runBenchmark(prefs, indexes.get(i), names.get(i))).show();
            } else runBenchmark(prefs, -1, "All enabled profiles");
        }

        private void runBenchmark(SharedPreferences prefs, int index, String name) {
            Benchmark session = new Benchmark();
            session.selected = index;
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad/2, pad, pad/2);
            String phrase = prefs.getBoolean(ALLOW_SHORT_WAKE, true) ? "Alexa" : "Hey Alexa";
            box.addView(label(this, (detectorAvailable(prefs) ? name :
                    (!prefs.getBoolean(ALLOW_SHORT_WAKE, true) ? "Standard only · enable Alexa alone to test profiles"
                            : "Standard only · record two examples for one enabled profile"))
                    + "\nTest wake: say “" + phrase + "” once. Test no wake: talk without the phrase or play room noise."
                    + " Each test lasts 3 seconds. Falcon stays off.", 17));
            TextView prompt = label(this, "", 20);
            box.addView(prompt);
            Button[] buttons = new Button[2];
            String[] titles = {"Test wake", "Test no wake"};
            for (int i = 0; i < buttons.length; i++) {
                final int mode = i == 0 ? Benchmark.WAKE : Benchmark.CONTROL;
                Button b = buttons[i] = new Button(this);
                b.setText(titles[i]);
                b.setOnClickListener(v -> {
                    if (session.request == 0) {
                        session.message = "Starting…";
                        session.request = mode;
                    }
                });
                box.addView(b);
            }
            TextView results = label(this, "", 17);
            box.addView(results);
            box.addView(label(this, "Times include your reaction. Classic and Weighted share the same Vosk audio."
                    + " Closing clears scores, not your profiles.", 15));
            ScrollView scroll = new ScrollView(this);
            scroll.addView(box);
            labDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Test wake detection · " + sensitivity(prefs).label)
                    .setView(scroll).setPositiveButton("End test", null).create();
            Runnable refresh = new Runnable() {
                public void run() {
                    boolean ready = session.ready && session.request == 0 && "Listening".equals(status);
                    for (Button button : buttons) button.setEnabled(ready);
                    prompt.setText("Listening".equals(status) ? session.message : status);
                    results.setText(session.summary);
                    box.postDelayed(this, 100);
                }
            };
            labDialog.setOnDismissListener(d -> {
                if (benchmark == session) benchmark = null;
                box.removeCallbacks(refresh);
                labDialog = null;
            });
            benchmark = session;
            labDialog.show();
            labDialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff101923));
            refresh.run();
        }


        private AlertDialog diagnosticsDialog;

        private void chooseSensitivity(Button button, SharedPreferences prefs) {
            Sensitivity[] options = Sensitivity.values();
            String[] labels = new String[options.length];
            for (int i = 0; i < options.length; i++) labels[i] = options[i].label;
            AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Wake sensitivity · Lower thresholds may cause false wakes")
                    .setSingleChoiceItems(labels, sensitivity(prefs).ordinal(), (d, index) -> {
                        Sensitivity selected = options[index];
                        prefs.edit().putInt(WAKE_THRESHOLD, selected.percent).apply();
                        button.setText("Wake sensitivity: " + selected.label);
                        d.dismiss();
                    }).setNegativeButton("Cancel", null).show();
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff101923));
        }

        private void showDiagnostics(SharedPreferences prefs) {
            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            panel.setPadding(pad, pad / 2, pad, pad / 2);
            TextView state = label(this, "", 20);
            TextView details = label(this, "", 18);
            state.setGravity(Gravity.START);
            details.setGravity(Gravity.START);
            details.setLineSpacing(6, 1f);
            ProgressBar meter = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            meter.setMax(90);
            meter.setProgressTintList(android.content.res.ColorStateList.valueOf(0xff35ffcf));
            panel.addView(state);
            panel.addView(meter, ViewGroup.LayoutParams.MATCH_PARENT, pad);
            panel.addView(details);
            ScrollView scroll = new ScrollView(this);
            scroll.addView(panel);
            diagnosticsDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Listener diagnostics").setView(scroll)
                    .setNeutralButton("Test wake detection", (dialog, which) -> showBenchmark(prefs))
                    .setPositiveButton("Close", null).create();
            Runnable refresh = new Runnable() {
                public void run() {
                    boolean active = enabled(Controls.this);
                    boolean fresh = active && Diagnostics.lastLevelMs != 0
                            && SystemClock.elapsedRealtime() - Diagnostics.lastLevelMs < 600;
                    String phase = Diagnostics.phase;
                    String current = !active ? "Paused" : phase == null ? status : phase;
                    int db = Diagnostics.level;
                    state.setText(current + "    ·    Mic: " + (fresh ? db + " dBFS" : "—"));
                    meter.setProgress(fresh ? db + 90 : 0);
                    long delay = Diagnostics.speechDelay;
                    details.setText("Threshold: " + sensitivity(prefs).label
                            + "\nNoise floor: " + (fresh ? noiseFloor + " dBFS" : "—")
                            + "\n" + filterStatus
                            + "\nAccepted (" + Diagnostics.acceptedCount + "): " + Diagnostics.accepted
                            + "\nRejected (" + Diagnostics.rejectedCount + "): " + Diagnostics.rejected
                            + "\nWake to first command words: " + (delay < 0 ? "—" : delay + " ms")
                            + "\nExtra wait for voice: " + Diagnostics.heldMs + " ms"
                            + "\nDetector: " + DETECTORS[detector(prefs)]
                            + (detector(prefs) != COMBINED ? "" : prefs.getBoolean(WEIGHTED, false)
                            ? " · Weighted · " + balanceLabel(balance(prefs))
                            + "\nPersonal distance: lower is closer. — means no supporting match."
                            : " · Classic")
                            + "\nLast capture: " + Diagnostics.ended
                            + "\n\nThis session only. No audio or text saved."
                            + "\nUnrecognized wakes cannot be counted.");
                    panel.postDelayed(this, 200);
                }
            };
            diagnosticsDialog.setOnDismissListener(d -> {
                Diagnostics.meterOpen = false;
                panel.removeCallbacks(refresh);
                diagnosticsDialog = null;
            });
            diagnosticsDialog.show();
            diagnosticsDialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff101923));
            Diagnostics.meterOpen = true;
            refresh.run();
        }

        @Override protected void onStop() {
            if (visibleControls == this) visibleControls = null;
            if (diagnosticsDialog != null) diagnosticsDialog.dismiss();
            if (labDialog != null) labDialog.dismiss();
            super.onStop();
        }
        private WakeSound preview;
        @Override protected void onDestroy() {
            preview.release();
            super.onDestroy();
        }
        Button toggle, report, manageFilters;
        private Runnable renderFilters;

        void refreshFilters() {
            manageFilters.setText("Manage false wakes · " + bank.feedback.negative.size()
                    + "/" + WakeProfile.FILTER_LIMIT);
            if (renderFilters != null) renderFilters.run();
        }

        private String filterDate(long time) {
            return time < 0 ? "Saved before timestamps"
                    : android.text.format.DateFormat.format("MMM d, yyyy · HH:mm:ss", time).toString();
        }

        private void showFilters(SharedPreferences prefs) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(20), dp(8), dp(20), dp(12));
            box.addView(setting(prefs, USE_FILTERS, "Use false wake filters", true));
            box.addView(label(this, "Shared across all profiles. Personal and Combined use these filters. "
                    + "Standard saves reports but never blocks wakes with them.", 16));
            TextView count = label(this, "", 18);
            box.addView(count);
            ProgressBar capacity = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            capacity.setMax(WakeProfile.FILTER_LIMIT);
            box.addView(capacity);
            Button undo = new Button(this), clear = new Button(this);
            undo.setText("Undo last false wake");
            clear.setText("Clear all false wakes");
            box.addView(undo);
            box.addView(clear);
            LinearLayout rows = new LinearLayout(this);
            rows.setOrientation(LinearLayout.VERTICAL);
            box.addView(rows);
            ScrollView scroll = new ScrollView(this);
            scroll.addView(box);
            renderFilters = new Runnable() {
                WakeProfile displayed;
                long[] displayedTimes;
                @Override public void run() {
                    WakeProfile filters = bank.feedback;
                    int n = filters.added.size();
                    long[] times = blockTimes(prefs, filters);
                    if (filters == displayed && Arrays.equals(displayedTimes, times)) return;
                    displayed = filters;
                    displayedTimes = times;
                    List<Integer> order = WakeProfile.byLastBlock(times);
                    int last = n > 0 && times[order.get(0)] > 0 ? order.get(0) : -1;
                    count.setText(n + " / " + WakeProfile.FILTER_LIMIT + " saved"
                            + (n == 0 ? "" : "\nNewest: " + filterDate(filters.added.get(n-1)))
                            + (last < 0 ? "\nNo recorded blocks" : "\nSorted by last block · most recent first"));
                    capacity.setProgress(n);
                    undo.setEnabled(n > 0);
                    clear.setEnabled(n > 0);
                    undo.setOnClickListener(v -> saveProfile(Controls.this, bank.feedback(filters.undo(true))));
                    clear.setOnClickListener(v -> profileDialog().setTitle("Clear " + n + " false wake filters?")
                            .setMessage("Voice profiles and wake sensitivity will be kept.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Clear filters", (d, which) -> {
                                if (bank.feedback == filters) saveProfile(Controls.this, bank.feedback(new WakeProfile()));
                                else Toast.makeText(Controls.this, "Filters changed · try again", Toast.LENGTH_SHORT).show();
                            }).show());
                    rows.removeAllViews();
                    for (int index : order) {
                        long id = filters.added.get(index);
                        String name = id < 0 ? "Legacy filter #" + (-id) : "Filter #" + (index + 1);
                        String detail = name + " · " + filters.negative.get(index).length * 20
                                + " ms\n" + (id < 0 ? filterDate(id) : "Added: " + filterDate(id))
                                + "\n" + (times[index] == 0 ? "No recorded block"
                                : (index == last ? "Most recent block: " : "Last block: ") + filterDate(times[index]));
                        LinearLayout row = new LinearLayout(Controls.this);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setPadding(dp(8), dp(10), dp(8), dp(10));
                        if (index == last) row.setBackgroundColor(0xff154c45);
                        row.addView(label(Controls.this, detail, 16), new LinearLayout.LayoutParams(0, -2, 1));
                        Button delete = new Button(Controls.this);
                        delete.setText("Delete");
                        delete.setContentDescription("Delete " + name);
                        delete.setOnClickListener(v -> profileDialog().setTitle("Delete " + name + "?")
                                .setMessage(filterDate(id) + "\nOnly this shared filter will be removed.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Delete", (d, which) ->
                                        saveProfile(Controls.this, bank.feedback(bank.feedback.removeFilter(id)))).show());
                        row.addView(delete);
                        rows.addView(row);
                    }
                }
            };
            refreshFilters();
            AlertDialog dialog = profileDialog().setTitle("False wake filters").setView(scroll)
                    .setPositiveButton("Done", null).show();
            dialog.setOnDismissListener(d -> renderFilters = null);
        }
        TextView lastWakeLabel;

        void refreshLastWake() {
            LastWake sample = lastWake;
            refreshFilters();
            String reason = sample == null ? "Waiting for the first wake since app start" : sample.unavailable(loadProfile(this).feedback);
            String time = sample == null ? "" : "Last wake: " +
                    android.text.format.DateFormat.format("MMM d, HH:mm:ss", sample.time)
                    + " · " + sample.source;
            lastWakeLabel.setText(reason == null ? time : time.isEmpty() ? reason : time + " · " + reason);
            report.setEnabled(reason == null);
            report.setOnClickListener(v -> {
                String message = reportFalseWake(this, sample);
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            });
        }

        private int dp(int value) {
            return Math.round(value * getResources().getDisplayMetrics().density);
        }

        private LinearLayout column(LinearLayout parent, boolean wide) {
            LinearLayout column = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(dp(8), 0, dp(8), 0);
            parent.addView(column, new LinearLayout.LayoutParams(wide ? 0 : ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, wide ? 1 : 0));
            return column;
        }

        private LinearLayout section(LinearLayout parent, String title) {
            LinearLayout group = new LinearLayout(this);
            group.setOrientation(LinearLayout.VERTICAL);
            group.setPadding(dp(20), dp(16), dp(20), dp(16));
            android.graphics.drawable.GradientDrawable panel = new android.graphics.drawable.GradientDrawable();
            panel.setColor(0xff1b2937);
            panel.setCornerRadius(dp(16));
            group.setBackground(panel);
            TextView heading = label(this, title, 22);
            heading.setGravity(Gravity.START);
            heading.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            heading.setAccessibilityHeading(true);
            heading.setPadding(dp(4), 0, 0, dp(8));
            group.addView(heading);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(16);
            parent.addView(group, params);
            return group;
        }

        public void onCreate(Bundle state) {
            super.onCreate(state);
            int width = getResources().getConfiguration().screenWidthDp;
            boolean wide = width >= 960;
            ScrollView scroll = new ScrollView(this);
            scroll.setBackgroundColor(0xff101923);
            LinearLayout page = new LinearLayout(this);
            page.setOrientation(LinearLayout.VERTICAL);
            int inset = dp(Math.max(8, (width - 1160) / 2));
            page.setPadding(inset, dp(24), inset, dp(24));
            scroll.addView(page);
            page.addView(label(this, "Portal Listener", 36));
            TextView subtitle = label(this, "Wake detection stays on this device. Amazon handles your request.", 18);
            subtitle.setTextColor(0xffc2d3e1);
            page.addView(subtitle);
            LinearLayout columns = new LinearLayout(this);
            columns.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            page.addView(columns);
            LinearLayout left = column(columns, wide);
            LinearLayout right = column(columns, wide);
            LinearLayout listening = section(left, "Listening & feedback");
            LinearLayout wake = section(left, "Wake detection");
            LinearLayout tests = section(left, "Testing & diagnostics");
            LinearLayout commands = section(right, "Command capture");
            LinearLayout response = section(right, "Alexa response");
            LinearLayout display = section(right, "Display & navigation");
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
            listening.addView(toggle);
            lastWakeLabel = label(this, "", 17);
            listening.addView(lastWakeLabel);
            report = new Button(this);
            report.setText("Mark last wake as false");
            listening.addView(report);
            manageFilters = new Button(this);
            manageFilters.setOnClickListener(v -> showFilters(getSharedPreferences("state", MODE_PRIVATE)));
            listening.addView(manageFilters);
            listening.addView(label(this,
                    "False-wake reports help block similar sounds in Personal and Combined modes only. Standard mode saves reports but doesn't use them.", 16));
            SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
            loadProfile(this);
            detectorButton = new Button(this);
            detectorButton.setOnClickListener(v -> chooseDetector(prefs));
            wake.addView(detectorButton);
            balanceButton = new Button(this);
            balanceButton.setOnClickListener(v -> chooseBalance(prefs));
            wake.addView(balanceButton);
            Switch shortWake = new Switch(this);
            shortWake.setText("Also wake on \"Alexa\" alone");
            shortWake.setChecked(prefs.getBoolean(ALLOW_SHORT_WAKE, true));
            shortWake.setOnCheckedChangeListener((button, checked) -> {
                SharedPreferences.Editor editor = prefs.edit().putBoolean(ALLOW_SHORT_WAKE, checked);
                if (!checked) editor.putInt(MODE, STANDARD);
                editor.apply();
                refreshDetector();
            });
            shortWake.setMinimumHeight(dp(48));
            wake.addView(shortWake);
            sensitivityButton = new Button(this);
            sensitivityButton.setText("Wake sensitivity: " + sensitivity(prefs).label);
            sensitivityButton.setOnClickListener(v -> chooseSensitivity(sensitivityButton, prefs));
            wake.addView(sensitivityButton);
            Button train = new Button(this);
            train.setText("Train wake word · profiles");
            train.setOnClickListener(v -> showTraining(prefs));
            wake.addView(train);
            Switch transcribe = new Switch(this);
            transcribe.setText("Transcribe full command");
            transcribe.setChecked(prefs.getBoolean(TRANSCRIBE_COMMAND, true));
            transcribe.setMinimumHeight(dp(48));
            commands.addView(transcribe);
            TextView modeHint = label(this, commandModeHint(transcribe.isChecked()), 18);
            modeHint.setTextColor(0xffc2d3e1);
            modeHint.setPadding(0, 0, 0, dp(12));
            commands.addView(modeHint);
            Button captions = new Button(this);
            captions.setText("Live transcription: " + (prefs.getBoolean(CAPTIONS, true) ? "On" : "Off"));
            captions.setEnabled(transcribe.isChecked());
            captions.setOnClickListener(v -> showCaptions(prefs, captions));
            commands.addView(captions);
            preview = new WakeSound(this);
            Runnable refreshCue = volumeSlider(commands, prefs, transcribe, "Wake sound volume",
                    WAKE_VOLUME, DEFAULT_WAKE_VOLUME);
            Runnable refreshPlayback = volumeSlider(commands, prefs, transcribe,
                    "Playback volume while listening", PLAYBACK_VOLUME, DEFAULT_PLAYBACK_VOLUME);
            Button commandWait = new Button(this);
            updateCommandWait(commandWait);
            commandWait.setEnabled(transcribe.isChecked());
            commandWait.setOnClickListener(v -> chooseCommandWait(commandWait));
            commands.addView(commandWait);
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
            commands.addView(grace);
            Button customCommands = new Button(this);
            customCommands.setText("Custom commands");
            customCommands.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff243646));
            customCommands.setTextColor(0xfff0f5f8);
            customCommands.setOnClickListener(v -> showCustomCommands());
            commands.addView(customCommands);
            transcribe.setOnCheckedChangeListener((button, checked) -> {
                prefs.edit().putBoolean(TRANSCRIBE_COMMAND, checked).apply();
                modeHint.setText(commandModeHint(checked));
                captions.setEnabled(checked);
                if (!checked && textInput != null) textInput.hideCaption();
                commandWait.setEnabled(checked);
                grace.setEnabled(checked);
                refreshCue.run();
                refreshPlayback.run();
            });
            Button destination = new Button(this);
            updateDestination(destination);
            destination.setOnClickListener(v -> chooseDestination(destination));
            Button noResponseTimeout = new Button(this);
            updateNoResponseTimeout(noResponseTimeout);
            noResponseTimeout.setOnClickListener(v -> chooseNoResponseTimeout(noResponseTimeout));
            response.addView(noResponseTimeout);
            response.addView(destination);
            Button reset = new Button(this);
            reset.setText("Reset second display to small");
            reset.setOnClickListener(v -> resetDisplay(reset));
            display.addView(reset);
            Button diagnostics = new Button(this);
            diagnostics.setText("Listener diagnostics");
            diagnostics.setOnClickListener(v -> showDiagnostics(prefs));
            Button processing = new Button(this);
            processing.setText("Speech and noise");
            processing.setOnClickListener(v -> showAudioSettings(prefs));
            wake.addView(processing);
            tests.addView(diagnostics);
            Button back = new Button(this);
            back.setText("Back to launcher");
            back.setOnClickListener(v -> finish());
            display.addView(back);
            setContentView(scroll);
        }
        @Override protected void onStart() {
            super.onStart();
            visibleControls = this;
            refreshDetector();
            refreshLastWake();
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
        void showCustomCommands() {
            SharedPreferences prefs = getSharedPreferences("state", 0);
            Map<String, String> apps = launcherApps(this);
            SortedSet<String> phrases = new TreeSet<>();
            phrases.add("calendar");
            for (String key : prefs.getAll().keySet()) {
                if (key.startsWith(CUSTOM_COMMAND)) phrases.add(key.substring(CUSTOM_COMMAND.length()));
            }
            List<String> entries = new ArrayList<>(phrases);
            String[] labels = new String[entries.size()];
            for (int i = 0; i < entries.size(); i++) {
                String phrase = entries.get(i);
                String target = prefs.getString(CUSTOM_COMMAND + phrase, null);
                labels[i] = phrase + " → " + (target == null ? "PortalHub" : apps.getOrDefault(target, target));
            }
            showCommandDialog(new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Custom commands")
                    .setItems(labels, (dialog, which) -> editCustomCommand(entries.get(which)))
                    .setPositiveButton("Add command", (dialog, which) -> editCustomCommand(null))
                    .setNegativeButton(android.R.string.cancel, null));
        }

        private AlertDialog showCommandDialog(AlertDialog.Builder builder) {
            AlertDialog dialog = builder.show();
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xff101923);
            background.setCornerRadius(24 * getResources().getDisplayMetrics().density);
            dialog.getWindow().setBackgroundDrawable(background);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xff80d4c5);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(0xffd5e0e8);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(0xffd5e0e8);
            return dialog;
        }

        void editCustomCommand(String existing) {
            SharedPreferences prefs = getSharedPreferences("state", 0);
            AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert);
            if (existing != null) {
                builder.setTitle(existing)
                        .setPositiveButton("Choose app", (dialog, which) -> chooseCommandApp(existing))
                        .setNeutralButton(existing.equals("calendar") ? "Reset" : "Remove", (dialog, which) -> {
                            prefs.edit().remove(CUSTOM_COMMAND + existing).apply();
                            showCustomCommands();
                        });
            } else {
                EditText input = new EditText(builder.getContext());
                input.setSingleLine(true);
                input.setHint("Spoken phrase");
                builder.setTitle("Add command").setView(input)
                        .setPositiveButton("Choose app", null);
                AlertDialog dialog = showCommandDialog(builder.setNegativeButton(android.R.string.cancel, null));
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                    String phrase = commandPhrase(input.getText().toString());
                    if (phrase.isEmpty() || phrase.equals("nevermind") || phrase.equals("never mind")
                            || phrase.equals("calendar") || prefs.contains(CUSTOM_COMMAND + phrase)) {
                        input.setError("Enter a new phrase that isn't reserved or already in use");
                        return;
                    }
                    dialog.dismiss();
                    chooseCommandApp(phrase);
                });
                return;
            }
            showCommandDialog(builder.setNegativeButton(android.R.string.cancel, null));
        }

        void chooseCommandApp(String phrase) {
            Map<String, String> apps = launcherApps(this);
            List<String> targets = new ArrayList<>(apps.keySet());
            targets.sort(Comparator.<String, String>comparing(apps::get, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Comparator.naturalOrder()));
            String[] labels = new String[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                String target = targets.get(i);
                labels[i] = apps.get(target) + "\n" + target;
            }
            showCommandDialog(new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Open app for “" + phrase + "”")
                    .setItems(labels, (dialog, which) -> {
                        getSharedPreferences("state", 0).edit()
                                .putString(CUSTOM_COMMAND + phrase, targets.get(which)).apply();
                        showCustomCommands();
                    })
                    .setNegativeButton(android.R.string.cancel, null));
        }

        void chooseDestination(Button button) {
            Map<String, String> names = launcherApps(this);
            names.remove(FALCON);
            names.remove(HOME);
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
        Runnable volumeSlider(LinearLayout commands, SharedPreferences prefs, Switch transcribe,
                String title, String key, int fallback) {
            SeekBar volume = new SeekBar(this);
            volume.setMax(100);
            volume.setProgress(prefs.getInt(key, fallback));
            volume.setContentDescription(title);
            volume.setMinimumHeight(Math.round(48 * getResources().getDisplayMetrics().density));
            TextView volumeLabel = label(this, title + ": " + volume.getProgress() + "%", 18);
            Runnable refresh = () -> {
                volume.setEnabled(transcribe.isChecked());
                volumeLabel.setAlpha(transcribe.isChecked() ? 1f : 0.5f);
            };
            refresh.run();
            volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    volumeLabel.setText(title + ": " + value + "%");
                    if (fromUser) prefs.edit().putInt(key, value).apply();
                }
                public void onStartTrackingTouch(SeekBar bar) {}
                public void onStopTrackingTouch(SeekBar bar) { if (WAKE_VOLUME.equals(key)) preview.play(prefs); }
            });
            commands.addView(volumeLabel);
            commands.addView(volume, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            return refresh;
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
            chooseSeconds("Wait after wake word (seconds)", COMMAND_WAIT, MIN_COMMAND_WAIT,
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
            String explanation = null;
            if (COMMAND_WAIT.equals(key)) {
                explanation = "How long Listener waits for your first words after “Alexa.” You can speak right away."
                        + "\n\nIncrease this if you pause after “Alexa” and Listener stops before you start. "
                        + "If it hears no command, it sends nothing."
                        + "\n\nDefault: 3.0 seconds. The separate 10-second command limit starts with your first recognized words.";
            } else if (COMMAND_GRACE.equals(key)) {
                explanation = "Extra time to keep speaking after Listener thinks you’ve finished."
                        + "\n\nFor “turn on the lights … in the kitchen,” increase this if Listener misses “in the kitchen.” "
                        + "Shorten it for a quicker response."
                        + "\n\nDefault: 0.9 seconds. At 0.0, there’s no fixed extra wait, but detected speech can still keep the mic open.";
            }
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
                    .setMessage(explanation)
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
                ink.setColor(badgeColor);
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
            bindFeedback(badge);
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
            if (!visible) {
                currentWake = null;
                if (input != null) input.hideMic();
            }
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

        // Main thread only. The banner belongs to one wake, not to the Falcon turn.
        private TextView caption;
        private int captionWidth;
        private WakeEvent captionWake;
        private WindowManager.LayoutParams captionParams;
        private final Runnable dismissCaption = this::hideCaption;

        void hideCaption() {
            if (caption == null) return;
            caption.removeCallbacks(dismissCaption);
            caption.setText("");
            getSystemService(WindowManager.class).removeViewImmediate(caption);
            caption = null;
            captionWake = null;
            captionParams = null;
        }

        void startCaption(SharedPreferences prefs, WakeEvent wake) {
            hideCaption();
            if (!prefs.getBoolean(CAPTIONS, true)) return;
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            float dp = metrics.density;
            int pad = Math.round(24 * dp);
            int width = Math.min(Math.round(metrics.widthPixels * .72f),
                    metrics.widthPixels - Math.round(352 * dp));
            if (width < 220 * dp) width = Math.round(metrics.widthPixels * .72f);
            TextView view = new TextView(this);
            captionWidth = width;
            view.setMaxWidth(width);
            view.setMinWidth(Math.min(width, Math.round(260 * dp)));
            view.setMinHeight(Math.round(56 * dp));
            view.setPadding(pad, pad / 2, pad, pad / 2);
            view.setTextSize(24 + 8 * captionSize(prefs));
            view.setGravity(Gravity.CENTER);
            view.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
            view.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);
            view.setMaxLines(2);
            view.setTextColor(MINT);
            view.setText("Listening…");
            GradientDrawable background = new GradientDrawable();
            background.setCornerRadius(22 * dp);
            background.setColor(0xeb101923);
            background.setStroke(Math.max(1, Math.round(dp)), 0x66557788);
            view.setBackground(background);
            view.setElevation(6 * dp);
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
            if (wake != null) {
                flags |= WindowManager.LayoutParams.FLAG_SECURE;
                view.setOnClickListener(v -> {
                    if (currentWake == wake && capturingCommand) feedback(v, false);
                });
            } else view.setOnClickListener(v -> hideCaption());
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags,
                    android.graphics.PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            params.y = Math.round(20 * dp);
            try {
                getSystemService(WindowManager.class).addView(view, params);
                caption = view;
                captionParams = params;
                captionWake = wake;
            } catch (WindowManager.BadTokenException | SecurityException e) {
                Log.w(TAG, "Live transcription overlay unavailable");
            }
        }

        void captionWords(String words) {
            if (words.isEmpty()) words = "Listening…";
            int padding = caption.getPaddingLeft() + caption.getPaddingRight();
            int desired = (int)Math.ceil(caption.getPaint().measureText(words)) + padding + 2;
            // Resize the overlay itself: Android can otherwise rewrap at the previous partial's width.
            int width = Math.min(captionWidth, Math.max(caption.getMinWidth(), desired));
            if (desired > width) {
                android.text.StaticLayout layout = android.text.StaticLayout.Builder
                        .obtain(words, 0, words.length(), caption.getPaint(), width - padding)
                        .setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE)
                        .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE).build();
                words = words.substring(layout.getLineStart(Math.max(0, layout.getLineCount() - 2)));
            }
            caption.setText(words);
            if (captionParams.width != width) {
                captionParams.width = width;
                getSystemService(WindowManager.class).updateViewLayout(caption, captionParams);
            }
        }

        void finishCaption(WakeEvent wake, String command, int seconds) {
            if (caption == null || captionWake != wake) return;
            if (command == null || (wake != null && wake.cancelled) || seconds == 0) {
                hideCaption();
                return;
            }
            captionWake = null;
            caption.setOnClickListener(null);
            captionParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            getSystemService(WindowManager.class).updateViewLayout(caption, captionParams);
            caption.setTextColor(0xffffffff);
            captionWords(command);
            TextView view = caption;
            view.postDelayed(() -> {
                if (caption == view) view.animate().alpha(0f).setDuration(180).start();
            }, seconds * 1000L - 180);
            view.postDelayed(dismissCaption, seconds * 1000L);
        }

        void previewCaption(SharedPreferences prefs) {
            startCaption(prefs, null);
            if (caption == null) return;
            TextView view = caption;
            String[] phrases = {"what’s the weather", "what’s the weather in New York",
                    "what’s the weather in New York tomorrow"};
            for (int i = 0; i < phrases.length; i++) {
                String phrase = phrases[i];
                view.postDelayed(() -> {
                    if (caption != view) return;
                    view.setTextColor(BLUE);
                    captionWords(phrase);
                }, (i + 1) * 600L);
            }
            view.postDelayed(() -> { if (caption == view) view.setTextColor(AMBER); }, 2500);
            view.postDelayed(() -> {
                if (caption == view) finishCaption(null, phrases[2], captionSeconds(prefs));
            }, 3100);
        }

        private View mic;
        private final Random micRandom = new Random();
        private int lastMicSlot = -1;
        boolean showMic() {
            if (mic != null) return true;
            int size = Math.round(48 * getResources().getDisplayMetrics().density);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(size, size,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    android.graphics.PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.RIGHT;
            // Pick a different 48dp cell each time, not just a few pixels of jitter.
            final int columns = 3, slots = columns * 2;
            int slot = micRandom.nextInt(lastMicSlot < 0 ? slots : slots - 1);
            if (lastMicSlot >= 0 && slot >= lastMicSlot) slot++;
            params.x = size / 2 + (slot % columns) * size;
            params.y = size / 2 + (slot / columns) * size;
            View view = new Indicator.MicBadge(this);
            bindFeedback(view);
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
            hideCaption();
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
    private volatile WakeEvent detected;
    private boolean combinedVoskHit;

    void confirmWake(boolean transcribing, WakeEvent event) {
        if (!running || paused(this)) return;
        currentWake = event;
        lastWake = event.sample;
        if (visibleControls != null) visibleControls.refreshLastWake();
        badgeColor = MINT;
        capturingCommand = transcribing;
        badgeUntil = transcribing ? 0 : SystemClock.uptimeMillis() + 1500;
        if (textInput != null) {
            if (transcribing) textInput.startCaption(getSharedPreferences("state", MODE_PRIVATE), event);
            else textInput.hideCaption();
        }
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
        public void onReceive(Context c, Intent i) { responseGuardUntil = 0; finishTurn(); }
    };
    public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("wake","Wake listener",NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this,"wake").setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Portal Listener").setContentText("Local wake detection enabled")
                .setOngoing(true).build());
        loadProfile(this);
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
        if (textInput != null) textInput.hideCaption();
        restorePlayback();
        currentWake = null;
        detected = null;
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
            Log.w(TAG, "Destination app unavailable", e);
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
        WakeEvent event = detected;
        if (benchmark != null || (event != null && event.cancelled)) { finishTurn(); return; }
        String phrase = commandPhrase(request);
        if (phrase.equals("nevermind") || phrase.equals("never mind")) {
            finishTurn();
            return;
        }
        String target = getSharedPreferences("state", MODE_PRIVATE).getString(CUSTOM_COMMAND + phrase, null);
        boolean local = target != null || phrase.equals("calendar");
        if (local && target == null) {
            target = launcherApps(this).entrySet().stream()
                    .filter(app -> app.getValue().replaceAll("\\s+", "").equalsIgnoreCase("PortalHub"))
                    .map(Map.Entry::getKey).sorted().findFirst().orElse(null);
        }
        Intent destination = target == null ? null : getPackageManager().getLaunchIntentForPackage(target);
        if (local && destination == null) {
            Log.w(TAG, "Custom command app unavailable");
            finishTurn();
            return;
        }
        if (!local) show("Alexa");
        pendingRequest = request;
        if (screenReady()) {
            if (local) openCommandApp(destination);
            else launchAlexa(450);
            return;
        }
        screenWake = getSystemService(PowerManager.class).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                getPackageName() + ":CommandHandoff");
        screenWake.setReferenceCounted(false);
        screenWake.acquire(5000);
        awaitScreen(SystemClock.uptimeMillis() + 4000, destination);
    }

    void openCommandApp(Intent destination) {
        if (!running || !waiting) return;
        launchDestination(destination);
        finishTurn();
    }

    void awaitScreen(long deadline, Intent destination) {
        if (!running || !waiting || screenWake == null) return;
        if (screenReady()) {
            // Immortal opens its photo frame just after screen-on. Let it settle
            // before launching Falcon, keeping the same 900 ms typed handoff delay.
            if (destination != null)
                main.postDelayed(() -> openCommandApp(destination), 450);
            else if (pendingRequest != null && !pendingRequest.isEmpty())
                main.postDelayed(() -> launchAlexa(450), 450);
            else launchAlexa(900);
        } else if (SystemClock.uptimeMillis() < deadline) {
            main.postDelayed(() -> awaitScreen(deadline, destination), 100);
        } else {
            Log.w(TAG, "Display did not wake for command");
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
                responseGuardUntil = SystemClock.elapsedRealtime() + 30000;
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
        responseGuardUntil = SystemClock.elapsedRealtime() + 30000;
        if (currentWake != null) currentWake.handedOff = true;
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

    private int wakeTail(String result, boolean allowShortWake, int buffered, int threshold, boolean testing,
                         short[] recent, int mode, SpeechLab.Weighted fusion) throws JSONException {
        combinedVoskHit = false;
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
            boolean standard = fusion == null ? confidence >= threshold / 100.0 : fusion.candidate(confidence);
            if (rejection == null && !standard) rejection = "low confidence";
            float[][] features = null;
            if (rejection == null) {
                features = WakeProfile.fingerprint(recent, buffered, wakeSamples,
                        wake.optDouble("start", -1), wake.optDouble("end", -1));
                boolean blocked = mode == COMBINED && blockedByFilter(features, testing);
                if (testing && fusion == null) {
                    // Standard ignores shared filters; Classic honors them.
                    combinedVoskHit = !blocked;
                    return 0;
                }
                if (blocked) rejection = "false-wake match";
                else if (fusion != null) {
                    double end = wake.optDouble("end", -1);
                    long remaining = wakeSamples - Math.round(end * 16000);
                    int offset = end >= 0 && remaining >= 0 && remaining <= buffered ? (int)remaining : -1;
                    if (!fusion.vosk(confidence, offset)) rejection = fusion.describe(true, false);
                }
                if (testing && rejection == null) return 0;
            }
            if (rejection != null) {
                long now = SystemClock.elapsedRealtime();
                if (!testing && (!partial || now - lastRejectionMs >= 1000)) {
                    Log.i(TAG, "Wake candidate rejected: " + rejection + ", confidence=" + confidence);
                    Diagnostics.rejected = Diagnostics.score(confidence) + " · " + rejection
                            + (partial ? " (partial)" : "");
                    Diagnostics.rejectedCount++;
                    lastRejectionMs = now;
                }
                continue;
            }
            detected = new WakeEvent(this, features, fusion != null && fusion.agreement ? "Vosk + Personal" : "Vosk");
            // Keep words spoken during detection latency, not the wake phrase or earlier speech.
            long tail = wakeSamples - Math.round(wake.optDouble("end", -1) * 16000);
            if (tail < 0 || tail > buffered) {
                Log.w(TAG, "Wake timing outside buffer; using live audio");
                tail = 0;
            }
            Log.i(TAG, "Wake accepted: confidence=" + confidence + ", bufferedMs=" + tail / 16
                    + ", wordMs=" + Math.round(1000 * (wake.optDouble("end", -1) - wake.optDouble("start", -1)))
                    + ", feedbackFrames=" + (features == null ? 0 : features.length));
            Diagnostics.accepted = (fusion == null ? "Vosk · " + Diagnostics.score(confidence)
                    : fusion.describe(true, true)) + " · " + tail / 16 + " ms buffered";
            Diagnostics.acceptedCount++;
            Diagnostics.speechDelay = -1;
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
                if (running && request != null && benchmark == null) {
                    waiting=true;
                    String capturedRequest = request;
                    main.post(() -> handoff(capturedRequest));
                    while (running && waiting) SystemClock.sleep(100);
                    detected = null;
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
        Benchmark activeTest = null;
        PersonalDetector matcher = null;
        SpeechLab.Weighted fusion = null;
        int lastMode = -1;
        boolean blockingPlayback = false;
        try {
            listenerSession = recorder.getAudioSessionId();
            SpeechLab.Suppressor filter = createFilter(noiseLevel(prefs));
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
                Diagnostics.measure(samples, count);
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
                if (frames % 5 == 0) {
                    int level = noiseLevel(prefs);
                    if (level != filter.level) filter = createFilter(level);
                }
                Benchmark test = benchmark;
                filter.process(samples, count, test == null || test.request == 0);
                if (test != activeTest) {
                    reset(decoder);
                    voice.clearSpeech();
                    buffered = 0;
                    activeTest = test;
                    if (test == null) continue; // discard the last test frame
                }
                if (test != null && test.request != 0) {
                    test.frame(this, decoder, samples, count, prefs);
                    continue;
                }
                voice.process(samples, count, true);
                noiseFloor = (int)Math.round(voice.floor);
                if (test != null) {
                    test.frame(this, decoder, samples, count, prefs);
                    continue;
                }
                if (frames % 2 == 0) {
                    boolean pause = false;
                    if (SystemClock.elapsedRealtime() < responseGuardUntil && prefs.getBoolean(GUARD, false)) {
                        for (AudioPlaybackConfiguration player : audio.getActivePlaybackConfigurations()) {
                            if (player.getAudioAttributes().getContentType() == AudioAttributes.CONTENT_TYPE_SPEECH) {
                                pause = true;
                                break;
                            }
                        }
                    }
                    if (pause != blockingPlayback) {
                        blockingPlayback = pause;
                        reset(decoder);
                        buffered = 0;
                        show(pause ? "Ignoring reply audio" : "Listening");
                    }
                }
                if (blockingPlayback) continue;
                int mode = detector(prefs);
                int personal = mode == COMBINED && prefs.getBoolean(WEIGHTED, false) ? balance(prefs) : 0;
                int threshold = sensitivity(prefs).percent;
                if (mode != lastMode || (matcher != null && matcher.bank != bank)
                        || personal != (fusion == null ? 0 : fusion.personalPercent)
                        || (fusion != null && fusion.sensitivity != threshold)) {
                    reset(decoder);
                    lastMode = mode;
                    buffered = 0;
                }
                if (buffered == 0) {
                    fusion = personal == 0 ? null : new SpeechLab.Weighted(personal, threshold);
                    matcher = mode == STANDARD ? null
                            : new PersonalDetector(bank, -1, sample -> blockedByFilter(sample, false), fusion);
                }
                if (fusion != null) fusion.advance(count);
                // Keep the audio from before detection so fast command words aren't lost.
                int retained = Math.min(buffered, recent.length - count);
                System.arraycopy(recent, buffered - retained, recent, 0, retained);
                System.arraycopy(samples, 0, recent, retained, count);
                buffered = retained + count;
                int tail = -1;
                if (mode != PERSONAL) {
                    wakeSamples += count;
                    String result = feed(decoder, samples, count, true);
                    if (result != null) tail = wakeTail(result, prefs.getBoolean(ALLOW_SHORT_WAKE, true),
                            buffered, threshold, false, recent, mode, fusion);
                }
                if (tail < 0 && matcher != null) {
                    float[][] match = matcher.feed(samples, count, voice.floor);
                    if (match != null) {
                        tail = Math.min(buffered, matcher.tail);
                        detected = new WakeEvent(this, match, "Profile: " + matcher.matchedProfile
                                + (fusion != null && fusion.agreement ? " + Vosk" : ""));
                        Diagnostics.accepted = detected.sample.source + " · "
                                + (fusion == null ? "" : fusion.describe(false, true) + " · ")
                                + tail / 16 + " ms buffered";
                        Diagnostics.acceptedCount++;
                        Diagnostics.speechDelay = -1;
                        Log.i(TAG, "Wake accepted: personal, bufferedMs=" + tail / 16);
                    }
                }
                if (tail >= 0 && benchmark == null) {
                    lastColor = MINT;
                    boolean transcribing = prefs.getBoolean(TRANSCRIBE_COMMAND, true);
                    WakeEvent event = detected;
                    if (transcribing) lowerPlayback(prefs);
                    main.post(() -> {
                        confirmWake(transcribing, event);
                        if (!transcribing) main.postDelayed(() -> {
                            if (currentWake == event) currentWake = null;
                            if (detected == event) detected = null;
                        }, 2600);
                    });
                    if (!transcribing) return "";
                    String command = null;
                    try {
                        System.arraycopy(recent, buffered - tail, recent, 0, tail);
                        Diagnostics.phase = "Waiting for command";
                        command = transcribe(recorder, speech, recent, tail, samples, filter, event);
                    } catch (JSONException | RuntimeException e) {
                        // JSON exception messages may contain the recognition result.
                        Diagnostics.ended = e.getClass().getSimpleName();
                        Log.w(TAG, "Command capture ended: " + e.getClass().getSimpleName());
                        return null;
                    } finally {
                        restorePlayback();
                        Diagnostics.phase = null;
                        String finalWords = command;
                        // End the badge on every exit, including silence, mic loss and decoder errors.
                        main.post(() -> {
                            if (!running) return;
                            if (textInput != null) textInput.finishCaption(event, finalWords, captionSeconds(prefs));
                            capturingCommand = false;
                            if (indicator != null) indicator.updateBadge();
                            else currentWake = null;
                            if (detected == event && !event.cancelled) detected = null;
                            if (event.cancelled) main.postDelayed(() -> {
                                if (detected == event) detected = null;
                                if (currentWake == event) currentWake = null;
                            }, 2000);
                        });
                    }
                    if (command != null && !event.cancelled) return command;
                    if (event.cancelled) {
                        // Do not replace a held badge with another wake while reporting feedback.
                        while (running && currentWake == event) {
                            int discarded = recorder.read(samples, 0, samples.length);
                            if (discarded <= 0) return null;
                            filter.process(samples, discarded, false);
                            if (SystemClock.elapsedRealtime() < yieldMicUntil) return null;
                        }
                        if (detected == event) detected = null;
                    }
                    // Re-arm immediately without replaying the previous wake or reopening the mic.
                    reset(decoder);
                    buffered = 0;
                    silent = 0;
                }
            }
            return null;
        } finally {
            if (activeTest != null) activeTest.abort();
            filterStatus = "No active recorder";
            recorder.release();
        }
    }

    private static final int MAX_COMMAND_FRAMES = 10 * FRAMES_PER_SECOND;

    private String endCapture(long start, String reason, String command) {
        Diagnostics.ended = reason + " · " + (SystemClock.elapsedRealtime() - start) + " ms";
        Log.i(TAG, "Command capture ended: " + reason + ", elapsedMs="
                + (SystemClock.elapsedRealtime() - start) + ", vadHoldMs=" + Diagnostics.heldMs);
        return command;
    }

    String transcribe(AudioRecord recorder, long speech, short[] recent, int buffered, short[] samples,
            SpeechLab.Suppressor filter, WakeEvent event)
            throws JSONException {
        long start = SystemClock.elapsedRealtime();
        Diagnostics.heldMs = 0;
        Log.i(TAG, "Command capture started");
        if (speech == 0) return endCapture(start, "decoder unavailable", null);
        reset(speech);
        String result = buffered == 0 ? null : feed(speech, recent, buffered, true);
        SharedPreferences settings = getSharedPreferences("state", MODE_PRIVATE);
        boolean vad = settings.getBoolean(VAD, true);
        boolean live = textInput != null && settings.getBoolean(CAPTIONS, true);
        String previousWords = "";
        boolean cue = settings.getInt(WAKE_VOLUME, DEFAULT_WAKE_VOLUME) > 0;
        Log.i(TAG, "Capture settings: vad=" + vad + ", floorDb=" + noiseFloor
                + ", graceMs=" + graceTenths(this) * 100 + ", waitMs=" + commandWaitTenths(this) * 100);
        voice.clearSpeech();
        int voiceUntil = -1;
        boolean talking = false;
        final int graceFrames = graceTenths(this) * FRAMES_PER_SECOND / 10;
        int commandStartFrame = -1;
        long commandStartTime = 0;
        boolean segmentStarted = false;
        int deadline = commandWaitTenths(this) * FRAMES_PER_SECOND / 10;
        StringBuilder command = new StringBuilder();
        for (int frames = 0; ; frames++) {
            if (!running) return endCapture(start, "listener stopped", null);
            if (detected != null && detected.cancelled) return endCapture(start, "cancelled by user", null);
            if (benchmark != null) return endCapture(start, "benchmark opened", null);
            if (SystemClock.elapsedRealtime() < yieldMicUntil)
                return endCapture(start, "microphone yielded", null);
            if (frames % 4 == 0 && occupied(recorder))
                return endCapture(start, "microphone unavailable", null);
            if (result != null) {
                JSONObject decoded = new JSONObject(result);
                String partial = "";
                if (decoded.has("partial")) {
                    partial = decoded.optString("partial").trim();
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
                if (live) {
                    String words = SpeechLab.caption(command.toString(), partial);
                    if (!words.equals(previousWords)) {
                        previousWords = words;
                        main.post(() -> {
                            if (running && !event.cancelled && currentWake == event && textInput != null
                                    && textInput.captionWake == event) textInput.captionWords(words);
                        });
                    }
                }
            }
            if (commandStartFrame < 0 && (segmentStarted || command.length() > 0)) {
                commandStartFrame = frames;
                commandStartTime = SystemClock.elapsedRealtime();
                Diagnostics.speechDelay = commandStartTime - start;
                Log.i(TAG, "Command speech detected, waitMs=" + (commandStartTime - start));
            }
            boolean holding = frames < voiceUntil;
            if (holding && !segmentStarted && frames >= deadline) Diagnostics.heldMs += 100;
            boolean speaking = talking || (!vad && segmentStarted);
            boolean gap = !speaking && (holding || segmentStarted || command.length() > 0);
            color(speaking ? BLUE : gap ? AMBER : MINT);
            Diagnostics.phase = speaking ? "Speech detected" : gap ? "Waiting for continuation" : "Waiting for command";
            if (!segmentStarted && !holding && frames >= deadline) {
                if (command.length() == 0) return endCapture(start, "wake wait expired", null);
                return endCapture(start, "continuation window closed", command.toString());
            }
            if (commandStartFrame < 0 && frames >= 8 * FRAMES_PER_SECOND + MAX_COMMAND_FRAMES)
                return endCapture(start, "activity without recognized words", null);
            if (commandStartFrame >= 0 && (frames - commandStartFrame >= MAX_COMMAND_FRAMES
                    || SystemClock.elapsedRealtime() - commandStartTime >= 10000)) {
                // Never submit a known-incomplete command while another segment is in progress.
                if (command.length() > 0 && !segmentStarted && !talking)
                    return endCapture(start, "capture limit after final segment", command.toString());
                return endCapture(start, "capture limit without complete command", null);
            }
            int count = recorder.read(samples, 0, samples.length);
            if (count <= 0) return endCapture(start, "audio read failed: " + count, null);
            if (SystemClock.elapsedRealtime() < yieldMicUntil)
                return endCapture(start, "microphone yielded", null);
            Diagnostics.measure(samples, count);
            filter.process(samples, count, false);
            // Ignore the cue for activity decisions only. Never discard command audio.
            talking = vad && (!cue || frames >= 5) && voice.process(samples, count, false);
            if (talking) voiceUntil = frames + 7; // allow a partial result to catch up
            result = feed(speech, samples, count, live || !segmentStarted);
        }
    }
}
