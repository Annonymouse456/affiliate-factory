package th.car.display;

import android.app.SearchManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.provider.MediaStore;
import android.content.SharedPreferences;
import android.location.Location;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The voice co-pilot: listen to a question, ask Claude with the car's live readings, speak the answer.
 *
 * Claude does the thinking, web search and looking at the camera picture; OpenAI turns Thai speech
 * into text and the answer back into speech. Keys are typed in on the head unit and kept in the
 * app's private storage; they are never part of the app file.
 */
final class Assistant {

    enum State { IDLE, LISTENING, THINKING, SPEAKING }

    /** What the co-pilot can read from, and do to, the car display. Called on the worker thread. */
    interface Car {
        String readings();                 // plain-text snapshot: position, road, speed, trip, time, music
        Location place();                  // null when there is no GPS fix
        void setLimit(int kmh);
        void setPath(boolean visible);
        boolean endGuide();                // stop guiding on the built-in map; false when it was not guiding
        String mapCall(String script);     // run one of the map page's car.* calls; its JSON answer, or null with no map
        String mapJson();                  // the map's last account of the place and the trip, or null
        String names();                    // place names likely to be spoken on this drive, for the speech recogniser
        String guide(String destination);  // draw the way on the built-in map; the map's JSON answer, or null when there is no map
        void hideOverlay(boolean hidden);  // so a screen frame shows the camera, not our card
    }

    interface Listener { void changed(State state, String line); }

    private static final Assistant ONE = new Assistant();
    static Assistant get() { return ONE; }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile State state = State.IDLE;
    private volatile Recorder recorder;
    private volatile MediaPlayer player;
    private Listener listener;

    // Short memory for follow-up questions: the last few exchanges, forgotten ten minutes after the last one.
    private static final long REMEMBER_MS = 10 * 60 * 1000;
    private final java.util.ArrayList<String[]> recent = new java.util.ArrayList<>();
    private long lastExchange;

    private synchronized String earlier() {
        if (android.os.SystemClock.elapsedRealtime() - lastExchange > REMEMBER_MS) recent.clear();
        StringBuilder s = new StringBuilder();
        for (String[] e : recent) s.append("Driver: ").append(e[0]).append("\nYou: ").append(e[1]).append("\n");
        return s.toString().trim();
    }

    private synchronized void remember(String question, String answer) {
        if (android.os.SystemClock.elapsedRealtime() - lastExchange > REMEMBER_MS) recent.clear();
        recent.add(new String[]{question, answer});
        while (recent.size() > 4) recent.remove(0);
        lastExchange = android.os.SystemClock.elapsedRealtime();
    }

    static boolean femaleVoice(Context c) { return App.prefs(c).getBoolean("aiFemale", false) || sessionFemale; }
    static volatile boolean sessionFemale;
    private Car car;
    private Context app;

    void attach(Context c, Car car, Listener listener) { this.app = c.getApplicationContext(); this.car = car; this.listener = listener; warmAck(); }
    void detach(Listener l) { if (listener == l) { listener = null; car = null; } }
    boolean attached() { return listener != null; }
    /** One more pair of ears for the same answers, without unhooking the display that is already listening. */
    void alsoTell(Listener extra) { this.extra = extra; }
    private volatile Listener extra;
    State state() { return state; }

    // Keys also live in memory, so the co-pilot still works for this run on a head unit that cannot save them.
    static volatile String sessionClaudeKey = "", sessionOpenAiKey = "";
    static String claudeKey(Context c) { String k = App.prefs(c).getString("claudeKey", "").trim(); if (k.isEmpty()) k = sessionClaudeKey; return k.isEmpty() ? App.spareKey(c, "claudeKey") : k; }
    static String openAiKey(Context c) { String k = App.prefs(c).getString("openaiKey", "").trim(); if (k.isEmpty()) k = sessionOpenAiKey; return k.isEmpty() ? App.spareKey(c, "openaiKey") : k; }

    private volatile boolean hadMusic;      // the phone's music was playing when the co-pilot started; it must be playing again when it finishes
    private final Runnable musicBack = new Runnable() {
        @Override public void run() {
            // Some head units pause the phone when another app speaks and then never start it again. Ask for it, once things have settled.
            if (hadMusic && state == State.IDLE && !CallWatch.inCall) { hadMusic = false; NowPlaying.get().resume(); }
        }
    };

    /** Draw the way to a place on the display's map: "lat,lon", "lat,lon|name" or words to search for. The map's JSON answer, or null with no map. Blocking. */
    String guideTo(String destination) { Car c = car; return c == null ? null : c.guide(destination); }
    boolean endGuide() { Car c = car; return c != null && c.endGuide(); }
    /** What the map last said about the place and the trip, as JSON text; null when there is no map. */
    String mapJson() { Car c = car; return c == null ? null : c.mapJson(); }

    private void show(final State s, final String line) {
        if (state == State.IDLE && s != State.IDLE) { ui.removeCallbacks(musicBack); if (!hadMusic) hadMusic = Boolean.TRUE.equals(NowPlaying.get().playing); }
        if (s == State.IDLE) { ui.removeCallbacks(musicBack); ui.postDelayed(musicBack, 1500); }
        state = s;
        ui.post(new Runnable() { @Override public void run() { if (listener != null) listener.changed(s, line); Listener x = extra; if (x != null) x.changed(s, line); } });
    }

    /** The one button: start listening; while listening, finish the question; while speaking, be quiet. */
    void tap() {
        if (app == null) return;
        if (CallWatch.inCall) { show(State.IDLE, "กำลังมีสายโทรศัพท์อยู่ ถาม AI ได้หลังวางสาย"); return; }
        if (NavVoice.get().quiet()) hadMusic = true;      // a turn instruction was cut short for the question; it had paused the music, which is still owed its restart
        if (state == State.LISTENING) { Recorder r = recorder; if (r != null) r.stop(); return; }
        if (state == State.SPEAKING) { stopSpeaking(); show(State.IDLE, null); return; }
        if (state != State.IDLE) return;
        if (claudeKey(app).isEmpty()) { show(State.IDLE, "ยังไม่ได้ใส่คีย์ Claude: เปิดแอปจอขับขี่ แล้วกด ตั้งค่า AI"); return; }
        if (openAiKey(app).isEmpty()) { show(State.IDLE, "ยังไม่ได้ใส่คีย์ OpenAI สำหรับฟังและพูด: กด ตั้งค่า AI ในแอปจอขับขี่"); return; }
        show(State.LISTENING, "กำลังฟัง… พูดได้เลย");
        worker.execute(new Runnable() { @Override public void run() { listenAndAnswer(); } });
    }

    private volatile java.util.concurrent.CountDownLatch waiting;
    private volatile String waitedAnswer;

    /** Ask a typed question, speak the answer in the car, and also return it. For questions sent from the phone. Blocking. */
    String askAndWait(String question, long timeoutMs) {
        if (app == null) return "จอขับขี่ยังไม่ได้เปิดจอซ้อน";
        if (state != State.IDLE) return "ผู้ช่วยกำลังตอบคำถามอื่นอยู่ ลองใหม่อีกครั้ง";
        if (claudeKey(app).isEmpty()) return "ยังไม่ได้ใส่คีย์ Claude บนจอรถ";
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        waitedAnswer = null;
        waiting = latch;
        askText(question, true);
        try { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        waiting = null;
        return waitedAnswer == null ? "รอคำตอบนานเกินไป" : waitedAnswer;
    }

    /** A call is coming in: stop talking and stop listening at once. */
    void quiet() {
        NavVoice.get().quiet();
        Recorder r = recorder;
        if (r != null) r.stop();
        speakTurn++;
        if (state == State.SPEAKING) { stopSpeaking(); show(State.IDLE, null); }
    }

    /** A question that is already text: the typed test, and the automatic road briefing. */
    void askText(final String question, final boolean aloud) {
        if (app == null || state != State.IDLE) return;
        if (CallWatch.inCall && aloud) return;                    // no briefings or phone questions spoken over a call
        if (claudeKey(app).isEmpty()) { show(State.IDLE, "ยังไม่ได้ใส่คีย์ Claude"); return; }
        show(State.THINKING, "กำลังคิด…");
        worker.execute(new Runnable() { @Override public void run() { answer(question, aloud && !openAiKey(app).isEmpty()); } });
    }

    private void listenAndAnswer() {
        AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        try {
            // Ask the music to pause while the microphone is open, or it is transcribed along with the question.
            audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
            Thread.sleep(250);
            recorder = new Recorder();
            byte[] wav = recorder.record(app);
            recorder = null;
            if (wav == null) { audio.abandonAudioFocus(null); show(State.IDLE, "ไม่ได้ยินเสียงพูด ลองกดแล้วพูดอีกครั้ง"); return; }
            show(State.THINKING, "กำลังฟังคำถาม…");
            Car hear = car;
            String question = new Speech(openAiKey(app)).transcribe(wav, hear == null ? "" : hear.names());
            if (question.isEmpty()) { audio.abandonAudioFocus(null); show(State.IDLE, "ฟังไม่ออก ลองพูดอีกครั้ง"); return; }
            show(State.THINKING, "ถาม: " + question);
            acknowledge();                   // say "one moment" at once, so the driver knows the question was heard while the answer is worked out
            answer(question, true);
        } catch (Speech.Failure e) {
            audio.abandonAudioFocus(null);
            show(State.IDLE, e.getMessage());
        } catch (Throwable e) {
            recorder = null;
            audio.abandonAudioFocus(null);
            show(State.IDLE, e instanceof IllegalStateException ? e.getMessage() : Http.problem(e));
        }
    }

    private void answer(String question, boolean aloud) {
        AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        try {
            final Car c = car;
            String readings = c == null ? "ไม่มีข้อมูลจากรถในขณะนี้" : c.readings();
            boolean briefing = question.startsWith("Check for anything on the road ahead");      // the automatic briefing is not part of the conversation
            ClaudeClient.Answer a = new ClaudeClient(claudeKey(app)).ask(readings, briefing ? "" : earlier(), question, femaleVoice(app), new ClaudeClient.Tools() {
                @Override public Object run(String name, JSONObject input) throws Exception { return tool(name, input, c); }
            });
            count(a);
            java.util.concurrent.CountDownLatch latch = waiting;
            if (latch != null) { waitedAnswer = a.problem != null ? a.problem : a.text; latch.countDown(); }
            if (a.problem == null && !briefing) remember(question, a.text);
            if (a.problem != null) { audio.abandonAudioFocus(null); show(State.IDLE, a.problem); return; }
            if (!aloud) { audio.abandonAudioFocus(null); show(State.IDLE, a.text); return; }
            if (CallWatch.inCall) { audio.abandonAudioFocus(null); show(State.IDLE, a.text); return; }      // a call began while thinking: show, do not speak
            java.util.concurrent.CountDownLatch said = ackEnd;       // let "one moment" finish before the answer starts
            if (said != null) { try { said.await(4, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { } }
            endAck();
            show(State.SPEAKING, a.text);
            speak(a.text, audio);
        } catch (Throwable e) {
            stopSpeaking();
            show(State.IDLE, Http.problem(e));
        }
    }

    /** Read the answer aloud. If speech fails the written answer stays on the card, with the reason. */
    private volatile int speakTurn;         // changes whenever speaking is stopped, so a voice still being fetched knows it is no longer wanted

    private void speak(final String text, AudioManager audio) {
        try {
            final int turn = speakTurn;
            final byte[] mp3 = new Speech(openAiKey(app)).speak(text, femaleVoice(app));
            if (turn != speakTurn || CallWatch.inCall) { audio.abandonAudioFocus(null); if (state == State.SPEAKING) show(State.IDLE, text); return; }      // stopped, or a call began, while the voice was on its way
            audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            MediaPlayer p = new MediaPlayer();
            player = p;
            p.setAudioStreamType(AudioManager.STREAM_MUSIC);
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                // Played straight from memory: this head unit cannot write files in the app's own folder.
                p.setDataSource(new android.media.MediaDataSource() {
                    @Override public int readAt(long position, byte[] buffer, int offset, int size) {
                        if (position >= mp3.length) return -1;
                        int n = (int) Math.min(size, mp3.length - position);
                        System.arraycopy(mp3, (int) position, buffer, offset, n);
                        return n;
                    }
                    @Override public long getSize() { return mp3.length; }
                    @Override public void close() { }
                });
            } else {
                File dir = app.getExternalCacheDir() != null ? app.getExternalCacheDir() : app.getCacheDir();
                File file = new File(dir, "answer.mp3");
                FileOutputStream out = new FileOutputStream(file);
                out.write(mp3);
                out.close();
                p.setDataSource(file.getAbsolutePath());
            }
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() { @Override public void onCompletion(MediaPlayer mp) { stopSpeaking(); show(State.IDLE, text); } });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() { @Override public boolean onError(MediaPlayer mp, int what, int extra) { stopSpeaking(); show(State.IDLE, text + "\n(เล่นเสียงตอบไม่ได้ รหัส " + what + ")"); return true; } });
            p.prepare();
            p.start();
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                try { p.setPlaybackParams(p.getPlaybackParams().setSpeed(1.5f)); } catch (Throwable ignored) { }      // brisker than the voice's own pace
            }
        } catch (Speech.Failure e) {
            stopSpeaking();
            show(State.IDLE, text + "\n(พูดตอบไม่ได้: " + e.getMessage() + ")");
        } catch (Throwable e) {
            stopSpeaking();
            show(State.IDLE, text + "\n(พูดตอบไม่ได้: " + Http.problem(e) + ")");
        }
    }

    // ------------------------------------------------------------------ "one moment": spoken as soon as the question is understood

    private static final String[] ACK = {"ขอเช็กสักครู่", "รอสักครู่นะ", "สักครู่", "ขอดูให้สักครู่"};
    private final java.util.Map<String, byte[]> ackSound = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();      // fetched once, then instant
    private volatile MediaPlayer ackPlayer;
    private volatile java.util.concurrent.CountDownLatch ackEnd;
    private int ackTurn;

    private String ackText(int n, boolean female) { return ACK[n % ACK.length] + (female ? "ค่ะ" : "ครับ"); }

    /** Fetch the short phrases ahead of time, so the first one is ready the moment it is wanted. */
    private void warmAck() {
        new Thread(new Runnable() { @Override public void run() {
            try {
                String key = openAiKey(app);
                if (key.isEmpty()) return;
                boolean female = femaleVoice(app);
                for (int i = 0; i < ACK.length; i++) { String t = ackText(i, female); if (!ackSound.containsKey(t)) ackSound.put(t, new Speech(key).speak(t, female)); }
            } catch (Throwable ignored) { }
        } }).start();
    }

    private void acknowledge() {
        if (android.os.Build.VERSION.SDK_INT < 23 || CallWatch.inCall) return;
        final boolean female = femaleVoice(app);
        final String text = ackText(ackTurn++, female);
        final java.util.concurrent.CountDownLatch end = new java.util.concurrent.CountDownLatch(1);
        final int turn = speakTurn;
        ackEnd = end;
        new Thread(new Runnable() { @Override public void run() {
            try {
                byte[] sound = ackSound.get(text);
                if (sound == null) { sound = new Speech(openAiKey(app)).speak(text, female); ackSound.put(text, sound); }
                if (turn != speakTurn || CallWatch.inCall || state != State.THINKING) { end.countDown(); return; }      // answered or cancelled before the phrase was ready
                final byte[] mp3 = sound;
                MediaPlayer p = new MediaPlayer();
                p.setAudioStreamType(AudioManager.STREAM_MUSIC);
                p.setDataSource(new android.media.MediaDataSource() {
                    @Override public int readAt(long position, byte[] buffer, int offset, int size) {
                        if (position >= mp3.length) return -1;
                        int n = (int) Math.min(size, mp3.length - position);
                        System.arraycopy(mp3, (int) position, buffer, offset, n);
                        return n;
                    }
                    @Override public long getSize() { return mp3.length; }
                    @Override public void close() { }
                });
                p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() { @Override public void onCompletion(MediaPlayer mp) { end.countDown(); } });
                p.setOnErrorListener(new MediaPlayer.OnErrorListener() { @Override public boolean onError(MediaPlayer mp, int what, int extra) { end.countDown(); return true; } });
                p.prepare();
                ackPlayer = p;
                p.start();
                try { p.setPlaybackParams(p.getPlaybackParams().setSpeed(1.4f)); } catch (Throwable ignored) { }
            } catch (Throwable e) { end.countDown(); }
        } }).start();
    }

    private void endAck() {
        MediaPlayer p = ackPlayer;
        ackPlayer = null;
        java.util.concurrent.CountDownLatch end = ackEnd;
        ackEnd = null;
        if (end != null) end.countDown();
        try { if (p != null) { p.stop(); p.release(); } } catch (Throwable ignored) { }
    }

    private void stopSpeaking() {
        speakTurn++;
        endAck();
        MediaPlayer p = player;
        player = null;
        try { if (p != null) { p.stop(); p.release(); } } catch (Throwable ignored) { }
        try { ((AudioManager) app.getSystemService(Context.AUDIO_SERVICE)).abandonAudioFocus(null); } catch (Throwable ignored) { }
    }

    /** Running totals, shown in the AI settings so spending is visible. */
    private void count(ClaudeClient.Answer a) {
        SharedPreferences p = App.prefs(app);
        p.edit().putInt("aiAsks", p.getInt("aiAsks", 0) + 1).putLong("aiIn", p.getLong("aiIn", 0) + a.inputTokens)
                .putLong("aiOut", p.getLong("aiOut", 0) + a.outputTokens).putInt("aiSearches", p.getInt("aiSearches", 0) + a.searches).apply();
    }

    static String usage(Context c) {
        SharedPreferences p = App.prefs(c);
        long in = p.getLong("aiIn", 0), out = p.getLong("aiOut", 0);
        // Claude Opus 5.5 list price: $4 per million input tokens, $20 per million output tokens. Web searches and speech are billed on top.
        double dollars = in / 1e6 * 4 + out / 1e6 * 20;
        return String.format(Locale.US, "ถาม Claude ไปแล้ว %d ครั้ง · ค้นเว็บ %d ครั้ง · ประมาณ $%.2f (ไม่รวมค่าค้นเว็บและค่าเสียงของ OpenAI)", p.getInt("aiAsks", 0), p.getInt("aiSearches", 0), dollars);
    }

    // ------------------------------------------------------------------ acting on other apps on the head unit

    private boolean installed(String pkg) {
        try { app.getPackageManager().getPackageInfo(pkg, 0); return true; } catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private String navigate(String destination, boolean asStop) {
        if (destination.isEmpty()) return "No destination was given.";
        try {                              // first choice: the map built into this display
            String answer = car == null ? null : car.guide((asStop ? "+" : "") + destination);
            if (answer != null) {
                org.json.JSONObject j = new org.json.JSONObject(answer);
                if (j.optBoolean("ok") && j.optBoolean("stop")) return "Added as a stop on the way: " + j.optString("name") + ". The route now goes there first and then on to " + j.optString("then")
                        + ". Whole trip " + j.optDouble("km") + " km, about " + j.optInt("minutes") + " minutes.";
                if (j.optBoolean("ok")) return "The route is now drawn on the display's own map, with the next turn shown at the top of the map. Destination found: " + j.optString("name")
                        + ". Distance " + j.optDouble("km") + " km, about " + j.optInt("minutes") + " minutes" + (j.optBoolean("traffic") ? " with current traffic" : " without traffic data")
                        + ". The map shows turns but does not speak them. If the place found is not what the driver meant, say so and try a more exact name.";
                if (j.optString("why").contains("gps")) return "There is no GPS position yet, so a route cannot be planned. Ask the driver to wait for the GPS signal.";
            }
        } catch (Throwable ignored) { }
        try {
            Intent go;
            if (installed("com.google.android.apps.maps")) {
                go = new Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(destination))).setPackage("com.google.android.apps.maps");
            } else {
                go = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(destination)));
                if (go.resolveActivity(app.getPackageManager()) == null) return "No maps app is installed on the head unit, so navigation could not be started.";
            }
            app.startActivity(go.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return "The maps app was opened with this destination. It may take a moment to load, and it needs internet to find the route.";
        } catch (Throwable e) { return "The maps app could not be opened: " + e.getClass().getSimpleName(); }
    }

    private String playMusic(String query) {
        if (query.isEmpty()) return "Nothing to search for was given.";
        String[] players = {"com.google.android.apps.youtube.music", "com.spotify.music", "com.google.android.youtube"};
        for (String pkg : players) {
            if (!installed(pkg)) continue;
            try {
                Intent play = new Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
                        .putExtra(SearchManager.QUERY, query).putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (play.resolveActivity(app.getPackageManager()) == null) continue;
                app.startActivity(play);
                return "Asked " + pkg + " to play this. It was not confirmed that playback started.";
            } catch (Throwable ignored) { }
        }
        return "No music app on the head unit accepted the request. YouTube Music or Spotify would need to be installed on the head unit itself.";
    }

    private String openApp(String wanted) {
        try {
            PackageManager pm = app.getPackageManager();
            Intent launchers = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            String want = wanted.toLowerCase(Locale.US);
            StringBuilder names = new StringBuilder();
            ResolveInfo close = null;
            for (ResolveInfo info : pm.queryIntentActivities(launchers, 0)) {
                if (info.activityInfo == null) continue;
                String label = String.valueOf(info.loadLabel(pm));
                if (names.length() < 700) names.append(names.length() > 0 ? ", " : "").append(label);
                String low = label.toLowerCase(Locale.US);
                if (!want.isEmpty() && low.equals(want)) { close = info; break; }
                if (close == null && !want.isEmpty() && (low.contains(want) || info.activityInfo.packageName.toLowerCase(Locale.US).contains(want))) close = info;
            }
            if (close == null) return "No installed app matches that name. Installed apps: " + names;
            app.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .setComponent(new ComponentName(close.activityInfo.packageName, close.activityInfo.name)));
            return "Opened " + close.loadLabel(pm) + ".";
        } catch (Throwable e) { return "The app could not be opened: " + e.getClass().getSimpleName(); }
    }

    // ------------------------------------------------------------------ tools Claude can call

    private Object tool(String name, JSONObject input, Car c) throws Exception {
        if ("media_control".equals(name)) {
            String action = input.optString("action");
            int key = "next".equals(action) ? KeyEvent.KEYCODE_MEDIA_NEXT : "previous".equals(action) ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            NowPlaying.get().press(key);
            hadMusic = false;                // the driver has just taken charge of the music: do not start it again afterwards
            return "Sent " + action + " to the phone.";
        }
        if ("find_places".equals(name) || "preview_route".equals(name) || "start_navigation".equals(name) || "close_preview".equals(name)) {
            if (c == null) return "The display overlay is not running.";
            String script = "find_places".equals(name) ? "car.search(" + JSONObject.quote(input.optString("query").trim()) + ")"
                    : "preview_route".equals(name) ? "car.preview(" + JSONObject.quote(input.optString("destination").trim()) + "," + JSONObject.quote(input.optString("roads").trim()) + ")"
                    : "start_navigation".equals(name) ? "car.begin(" + input.optInt("option", 0) + "," + (input.optBoolean("as_stop") ? "true" : "false") + ")"
                    : "car.dismiss()";
            String answer = c.mapCall(script);
            if (answer == null) return "The map on this display is not running, so this could not be done.";
            JSONObject j = new JSONObject(answer);
            if (!j.optBoolean("ok")) {
                String why = j.optString("why");
                return why.contains("gps") ? "There is no GPS position yet, so routes cannot be planned. Ask the driver to wait for the signal."
                        : why.startsWith("place") || why.contains("not found") ? "No place by that name was found. Try other words, add the district or province, or ask the driver to say it again."
                        : why.contains("nothing is being previewed") ? "No route is being previewed. Use preview_route first, or navigate_to to start directly."
                        : "The map could not do that (" + why + "). The head unit may have no internet.";
            }
            return "Map answered: " + j.toString();
        }
        if ("report_road_change".equals(name) || "forget_road_changes".equals(name)) {
            if (c == null) return "The display overlay is not running.";
            String script = "report_road_change".equals(name)
                    ? "car.noteRoad(" + JSONObject.quote(input.optString("kind").trim()) + "," + JSONObject.quote(input.optString("say_before").trim()) + ")"
                    : "car.forgetRoad(" + JSONObject.quote(input.optString("which", "near").trim()) + ")";
            String answer = c.mapCall(script);
            if (answer == null) return "The map on this display is not running, so this could not be done.";
            JSONObject j = new JSONObject(answer);
            if (!j.optBoolean("ok")) return "There is no GPS position yet, so the place cannot be noted. Ask the driver to wait for the signal.";
            if ("forget_road_changes".equals(name)) return "Removed " + j.optInt("removed") + " note(s); " + j.optInt("left") + " left.";
            return "Noted at the car's position: " + j.toString();
        }
        if ("save_place".equals(name) || "forget_place".equals(name)) {
            if (c == null) return "The display overlay is not running.";
            String kind = input.optString("kind");
            String slot = "home".equals(kind) ? "home" : "work".equals(kind) ? "work" : "fav";
            String script = "save_place".equals(name)
                    ? "car.remember('" + slot + "'," + JSONObject.quote(input.optString("name").trim()) + "," + JSONObject.quote(input.optString("place").trim()) + ")"
                    : "car.forget('" + slot + "'," + JSONObject.quote(input.optString("name").trim()) + ")";
            String answer = c.mapCall(script);
            if (answer == null) return "The map on this display is not running, so this could not be done.";
            JSONObject j = new JSONObject(answer);
            if (!j.optBoolean("ok")) {
                String why = j.optString("why");
                return why.contains("gps") ? "There is no GPS position yet, so the car's place cannot be saved. Ask the driver to wait for the signal."
                        : "No place by that name was found. Try other words, or use find_places and pass its coordinates.";
            }
            if ("forget_place".equals(name)) return j.optBoolean("was") ? "Removed." : "There was nothing saved under that.";
            return "Saved: " + j.toString();
        }
        if ("end_navigation".equals(name)) return c == null ? "The display overlay is not running." : c.endGuide() ? "Guiding has been stopped and the route removed from the map." : "The map was not guiding anywhere.";
        if ("navigate_to".equals(name)) return navigate(input.optString("destination").trim(), input.optBoolean("as_stop"));
        if ("play_music".equals(name)) return playMusic(input.optString("query").trim());
        if ("open_app".equals(name)) return openApp(input.optString("name").trim());
        if (c == null) return "The display overlay is not running, so this cannot be done right now.";
        if ("set_speed_limit".equals(name)) {
            int kmh = input.optInt("kmh", -1);
            if (kmh < 20 || kmh > 130) return "Not set: the limit must be between 20 and 130 km/h.";
            c.setLimit(kmh);
            return "The over-speed warning is now set at " + kmh + " km/h.";
        }
        if ("set_path_overlay".equals(name)) {
            c.setPath(input.optBoolean("visible", true));
            return input.optBoolean("visible", true) ? "The lane band is shown." : "The lane band is hidden.";
        }
        if ("look_at_road".equals(name)) {
            if (!ScreenGrab.ready()) return "The driver has not allowed screen capture yet. They can turn it on under AI settings in the app while parked.";
            c.hideOverlay(true);
            String jpeg;
            try { Thread.sleep(350); jpeg = ScreenGrab.jpegBase64(app); } finally { c.hideOverlay(false); }
            if (jpeg == null) return "No picture could be captured from the screen.";
            return new JSONArray()
                    .put(new JSONObject().put("type", "image").put("source", new JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", jpeg)))
                    .put(new JSONObject().put("type", "text").put("text", "The head unit's screen a moment ago. It normally shows the forward dashcam, with the dashcam app's own buttons and timestamp drawn over the picture."));
        }
        if ("nearby_places".equals(name)) {
            Location at = c.place();
            if (at == null) return "There is no GPS fix, so the car's position is unknown.";
            return RoadInfo.nearby(at, input.optString("kind"), input.optDouble("radius_km", 5));
        }
        return "Unknown tool.";
    }
}
