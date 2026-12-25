package local.portal.listener;

import android.app.*;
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
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;

public final class Listener extends Service {
    static final String TAG = "PortalListener", FALCON = "com.amazon.alexa.multimodal.falcon";
    static final String MIC = "android.permission.RECORD_AUDIO";
    static final String ALLOW_SHORT_WAKE = "allow_short_wake";
    static final String HOME = "com.immortal.launcher", SIM = FALCON + ".SIMActivity";
    static final String AFTER_ALEXA = "after_alexa_package", NO_RESPONSE_TIMEOUT = "no_response_timeout_seconds";
    static final int DEFAULT_NO_RESPONSE_TIMEOUT = 12, MIN_NO_RESPONSE_TIMEOUT = 3,
            MAX_NO_RESPONSE_TIMEOUT = 60;
    static final String WEATHER = "com.amazon.aria.AriaActivity";
    static final String CONTENT = "com.amazon.android.uamp.ui.ContentRendererActivity";
    static final String MODEL = "vosk-model-small-en-us-0.15";
    static native long open(String path);
    static native String feed(long handle, short[] samples, int count);
    static native void reset(long handle);
    static native void close(long handle);
    static volatile String status = "Starting";
    static Indicator indicator;
    final Handler main = new Handler(Looper.getMainLooper());
    volatile boolean running, waiting;
    AudioManager audio;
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
        public void onCreate(Bundle state) {
            super.onCreate(state);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.setBackgroundColor(0xff101923);
            box.addView(label(this, "Portal Listener", 38));
            box.addView(label(this, "\nSay \"Hey Alexa\" and pause for the cue.\n"
                    + "Wake detection stays on this device. Amazon handles your request.\n", 21));
            Button toggle = new Button(this) {
                @Override public boolean dispatchTouchEvent(MotionEvent event) {
                    int obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED
                            | MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED;
                    if ((event.getFlags() & obscured) == 0) return super.dispatchTouchEvent(event);
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    try {
                        super.dispatchTouchEvent(cancel);
                    } finally {
                        cancel.recycle();
                    }
                    return true;
                }
            };
            toggle.setText(enabled(this) ? "Pause listening" : "Start listening");
            toggle.setOnClickListener(v -> {
                if (checkSelfPermission(MIC) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[]{MIC}, 1);
                else setEnabled(!enabled(this));
            });
            box.addView(toggle);
            SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
            Switch shortWake = new Switch(this);
            shortWake.setText("Also wake on \"Alexa\" alone");
            shortWake.setChecked(prefs.getBoolean(ALLOW_SHORT_WAKE, true));
            shortWake.setOnCheckedChangeListener((button, checked) ->
                    prefs.edit().putBoolean(ALLOW_SHORT_WAKE, checked).apply());
            box.addView(shortWake);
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
            finish();
        }
    }
    public static class Indicator extends Activity {
        TextView text;
        public void onCreate(Bundle state) {
            super.onCreate(state);
            indicator = this;
            text = label(this, status, 20);
            text.setTextColor(0xff49796e);
            text.setBackgroundColor(0xff000000);
            setContentView(text);
        }
        public void onDestroy() {
            if (indicator == this) indicator = null;
            super.onDestroy();
        }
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
        registerReceiver(done, new IntentFilter(FALCON + ".TURN_DONE"), "amazon.speech.permission.END_LISTEN_STATE", main);
        if (!enabled(this)) { stopSelf(); return; }
        running = true;
        dock();
        new Thread(this::listen, "WakeAudio").start();
    }
    public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }
    public IBinder onBind(Intent i) { return null; }
    public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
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
        // Speech can finish while Alexa is still showing a fullscreen response.
        waiting = false;
    }
    void handoff() {
        if (!running || !waiting || audio.getMode()!=AudioManager.MODE_NORMAL || audio.isMicrophoneMute()
                || !signed(FALCON,"1e08a903aef9c3a721510b64ec764d01d3d094eb954161b62544ea8f187b5953")) {
            waiting=false;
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
            main.postDelayed(() -> {
                if (waiting && running && audio.getMode()==AudioManager.MODE_NORMAL && !audio.isMicrophoneMute())
                    sendBroadcast(new Intent(FALCON+".LISTEN").setClassName(FALCON,FALCON+".ExtListenReceiver"));
            },450);
            main.postDelayed(timeout,12000);
            if (!responseInProgress)
                main.postDelayed(noResponseTimeout, silenceSeconds * 1000L);
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG,"Alexa unavailable",e);
            waiting=false;
        }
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
        String text = json.optString("text").trim();
        if (!text.equals("hey alexa") && !(allowShortWake && text.equals("alexa"))) return false;
        JSONArray words = json.optJSONArray("result");
        if (words==null || words.length()==0) return false;
        JSONObject last = words.getJSONObject(words.length()-1);
        return last.optString("word").equals("alexa") && last.optDouble("conf",0)>=0.75;
    }
    boolean occupied(AudioRecord own) {
        if (audio.getMode()!=AudioManager.MODE_NORMAL || audio.isMicrophoneMute()) return true;
        boolean seen = false;
        for (AudioRecordingConfiguration r : audio.getActiveRecordingConfigurations()) {
            if (own == null || seen || r.getClientAudioSource()!=MediaRecorder.AudioSource.VOICE_RECOGNITION)
                return true;
            // Some firmware hides session IDs. Allow at most one matching recording.
            int session = r.getClientAudioSessionId();
            if (session > 0 && session != own.getAudioSessionId()) return true;
            seen = true;
        }
        return false;
    }
    void listen() {
        long decoder=0;
        try {
            System.loadLibrary("listener");
            decoder=open(model());
            if (decoder==0) throw new IOException("Model unavailable");
            while (running) {
                if (waiting || occupied(null)) {
                    if (!waiting) show("Mic busy");
                    SystemClock.sleep(400);
                    continue;
                }
                boolean hit=false;
                try { hit=capture(decoder); }
                catch (RuntimeException | JSONException e) { Log.w(TAG,"Retrying input",e); }
                reset(decoder);
                if (running && hit) {
                    show("Alexa");
                    waiting=true;
                    main.post(this::handoff);
                    while (running && waiting) SystemClock.sleep(100);
                    SystemClock.sleep(1100);
                } else SystemClock.sleep(1200);
            }
        } catch (IOException | UnsatisfiedLinkError e) {
            Log.e(TAG,"Initialization failed",e);
            stopSelf();
        } finally { if (decoder!=0) close(decoder); }
    }
    boolean capture(long decoder) throws JSONException {
        SharedPreferences prefs = getSharedPreferences("state", MODE_PRIVATE);
        int mono=AudioFormat.CHANNEL_IN_MONO, pcm=AudioFormat.ENCODING_PCM_16BIT;
        AudioRecord recorder=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,mono,pcm,
                Math.max(16000,AudioRecord.getMinBufferSize(16000,mono,pcm)*2));
        try {
            recorder.startRecording();
            if (recorder.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING) return false;
            short[] samples=new short[1600];
            int silent=0, frames=0;
            show("Listening");
            while (running) {
                if (++frames%4==0 && occupied(recorder)) { show("Mic busy"); return false; }
                int count=recorder.read(samples,0,samples.length);
                if (count<=0) return false;
                silent+=count;
                for (int i=0;i<count;i++) if (samples[i]!=0) { silent=0; break; }
                if (silent>=80000) {
                    show("Retrying");
                    if (SystemClock.elapsedRealtime()-lastDock>30000) {
                        lastDock=SystemClock.elapsedRealtime();
                        main.post(this::dock);
                    }
                    return false;
                }
                String result=feed(decoder,samples,count);
                if (result != null && match(result, prefs.getBoolean(ALLOW_SHORT_WAKE, true))) return true;
            }
            return false;
        } finally { recorder.release(); }
    }
}
