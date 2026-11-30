package th.car.display;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;

/**
 * Turns a phone on the same Wi-Fi (the hotspot) into a remote control for the display: music keys
 * and volume, a destination or a stop for the map (typed, or a link shared from a maps app), and
 * questions for the co-pilot typed or dictated on the phone.
 *
 *   GET  /?c=CODE            the remote page (the QR code on the car's screen opens this)
 *   GET  /state?c=CODE       the track playing and what the map is doing, as JSON
 *   POST /do   c=CODE&a=…    one key of the remote: prev, play, next, volup, voldown, go (q, stop), home, work, endnav, ask (q)
 *   POST /ask  c=CODE&q=…    asks the question; the car speaks the answer and the reply body carries it as text
 *
 * The POST form is what an iOS Shortcut or any other automation can call. Runs while the display
 * overlay runs. Plain HTTP on the local network, guarded by the four-digit code.
 */
final class PhoneAsk {

    static final int PORT = 8766;

    private volatile ServerSocket server;
    private final java.util.concurrent.atomic.AtomicInteger busy = new java.util.concurrent.atomic.AtomicInteger();
    private int wrong;                      // wrong codes in a row
    private long lockedUntil;               // after several, nothing is accepted for a while: four digits must not be guessable by trying them all

    private synchronized boolean check(String given) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now < lockedUntil) return false;
        if (code.equals(given)) { wrong = 0; return true; }
        if (!given.isEmpty() && ++wrong >= 5) { wrong = 0; lockedUntil = now + 5 * 60 * 1000; }
        return false;
    }
    private synchronized boolean locked() { return android.os.SystemClock.elapsedRealtime() < lockedUntil; }
    private final String code;
    private final Context app;

    PhoneAsk(Context c, String code) { this.app = c.getApplicationContext(); this.code = code; }

    void start() {
        try {
            final ServerSocket s = new ServerSocket(PORT);
            server = s;
            new Thread(new Runnable() { @Override public void run() {
                while (server == s) {
                    try {
                        final Socket client = s.accept();
                        if (busy.get() >= 6) { try { client.close(); } catch (Throwable ignored) { } continue; }      // a handful at a time is plenty for one phone
                        busy.incrementAndGet();
                        new Thread(new Runnable() { @Override public void run() {       // one thread per request: an answer can take a while
                            try { serve(client); } catch (Throwable ignored) { } finally { busy.decrementAndGet(); try { client.close(); } catch (Throwable ignored) { } }
                        } }).start();
                    } catch (Throwable e) { if (server != s) break; }
                }
            } }, "phone-ask").start();
        } catch (Throwable ignored) { }      // port busy: the feature is simply unavailable this run
    }

    void stop() {
        ServerSocket s = server;
        server = null;
        try { if (s != null) s.close(); } catch (Throwable ignored) { }
    }

    private static String field(String form, String name) throws Exception {
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) return URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim();
        }
        return "";
    }

    private void serve(Socket client) throws Exception {
        client.setSoTimeout(10000);
        InputStream in = client.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        long deadline = android.os.SystemClock.elapsedRealtime() + 10000;       // for the whole request line and headers, not for each byte
        while (matched < 4 && head.size() < 16000) {
            if (android.os.SystemClock.elapsedRealtime() > deadline) return;
            int b = in.read();
            if (b < 0) break;
            head.write(b);
            matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        String headers = head.toString("ISO-8859-1");
        String first = headers.split("\r\n")[0];
        String path = first.split(" ").length > 1 ? first.split(" ")[1] : "/";
        int length = 0;
        for (String line : headers.split("\r\n")) if (line.toLowerCase().startsWith("content-length:")) length = Integer.parseInt(line.substring(15).trim());
        String form = path.contains("?") ? path.substring(path.indexOf('?') + 1) : "";
        if (first.startsWith("POST") && length > 0 && length < 20000) {
            byte[] body = new byte[length];
            int got = 0;
            while (got < length) { int n = in.read(body, got, length - got); if (n < 0) break; got += n; }
            form = new String(body, 0, got, "UTF-8");
        }
        boolean allowed = check(field(form, "c"));
        if (locked()) { reply(client, "text/plain; charset=utf-8", "ใส่รหัสผิดหลายครั้ง รอ 5 นาทีแล้วลองใหม่"); return; }
        String question = field(form, "q");

        if (path.startsWith("/ask")) {
            String answer = !allowed ? "รหัสไม่ถูกต้อง" : question.isEmpty() ? "ไม่มีคำถาม" : Assistant.get().askAndWait(question, 100000);
            reply(client, "text/plain; charset=utf-8", answer);
            return;
        }
        if (path.startsWith("/state")) {          // what the remote shows: the track, and what the map is doing
            reply(client, "application/json; charset=utf-8", allowed ? state() : "{\"ok\":false}");
            return;
        }
        if (path.startsWith("/do")) {             // one key of the remote
            reply(client, "text/plain; charset=utf-8", allowed ? act(field(form, "a"), field(form, "q"), !field(form, "stop").isEmpty()) : "รหัสไม่ถูกต้อง สแกน QR บนจอรถใหม่");
            return;
        }
        reply(client, "text/html; charset=utf-8", allowed ? REMOTE.replace("__CODE__", code) : GATE);
    }

    private String state() {
        try {
            org.json.JSONObject o = new org.json.JSONObject().put("ok", true);
            NowPlaying m = NowPlaying.get();
            o.put("title", m.title == null ? "" : m.title).put("artist", m.artist == null ? "" : m.artist).put("playing", Boolean.TRUE.equals(m.playing));
            String map = Assistant.get().mapJson();
            if (map != null) o.put("map", new org.json.JSONObject(map));
            return o.toString();
        } catch (Throwable e) { return "{\"ok\":true}"; }
    }

    /** Carry out one key of the remote and say, in a few words, what happened. */
    private String act(String what, String words, boolean asStop) {
        try {
            if ("prev".equals(what)) { NowPlaying.get().press(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS); return "เพลงก่อนหน้า"; }
            if ("next".equals(what)) { NowPlaying.get().press(android.view.KeyEvent.KEYCODE_MEDIA_NEXT); return "เพลงถัดไป"; }
            if ("play".equals(what)) { NowPlaying.get().press(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); return "เล่น / หยุด"; }
            if ("volup".equals(what) || "voldown".equals(what)) {
                android.media.AudioManager audio = (android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        "volup".equals(what) ? android.media.AudioManager.ADJUST_RAISE : android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI);
                return "เสียง " + audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) + " / " + audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            }
            if ("endnav".equals(what)) return Assistant.get().endGuide() ? "ยกเลิกนำทางแล้ว" : "ไม่ได้นำทางอยู่";
            if ("home".equals(what)) return sendPlace("บ้าน", asStop);
            if ("work".equals(what)) return sendPlace("ที่ทำงาน", asStop);
            if ("go".equals(what)) return words.isEmpty() ? "ยังไม่ได้พิมพ์หรือวางอะไร" : sendPlace(words, asStop);
            if ("ask".equals(what)) return words.isEmpty() ? "ยังไม่ได้พิมพ์คำถาม" : Assistant.get().askAndWait(words, 100000);
            return "ไม่รู้จักคำสั่งนี้";
        } catch (Throwable e) { return "ทำไม่ได้: " + Http.problem(e); }
    }

    private static final String STYLE = "<meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1,user-scalable=no'>"
            + "<style>*{box-sizing:border-box}body{font:17px/1.45 -apple-system,sans-serif;margin:0;padding:16px 14px 40px;background:#0b1016;color:#f1f5f8;-webkit-tap-highlight-color:transparent}"
            + "h2{font-size:15px;font-weight:600;color:#8fa0b3;margin:22px 4px 8px;letter-spacing:.02em}.c{background:#151d27;border-radius:18px;padding:14px}"
            + ".r{display:flex}.r button{flex:1;margin:0 4px}button{font:inherit;font-size:19px;color:#fff;background:#243244;border:0;border-radius:14px;padding:16px 6px;min-height:58px}"
            + "button:active{background:#3a5070}button.b{background:#1e55d6}button.x{background:#b3261e}button.big{font-size:26px}"
            + "textarea,input[type=text],input[type=tel]{width:100%;font:inherit;font-size:18px;padding:13px;border-radius:14px;border:1px solid #33455a;background:#0e141b;color:#fff;margin-bottom:10px}textarea{height:84px}"
            + "#t{font-size:19px;font-weight:600}#ar{color:#8fa0b3;margin-bottom:12px;min-height:22px}#m{color:#c9d5e2;margin-bottom:12px;min-height:22px}"
            + "#say{position:fixed;left:12px;right:12px;bottom:12px;background:#1e55d6;color:#fff;padding:13px 16px;border-radius:14px;display:none;box-shadow:0 4px 16px rgba(0,0,0,.5)}"
            + "label{display:block;margin:2px 4px 12px;color:#c9d5e2}label input{width:22px;height:22px;vertical-align:-4px;margin-right:8px}</style>";

    /** Shown when the page is opened without the code (typed address instead of the QR). */
    private static final String GATE = "<!doctype html><html lang=th><title>รีโมตรถ</title>" + STYLE
            + "<h2>รีโมตรถ</h2><div class=c><form method=get action='/'><input type=tel name=c maxlength=4 placeholder='รหัส 4 หลักบนจอรถ' required><button class=b style='width:100%'>เข้า</button></form></div></html>";

    /** The remote itself. One page; each key posts to /do and the top of each card is refreshed from /state. */
    private static final String REMOTE = "<!doctype html><html lang=th><title>รีโมตรถ</title>" + STYLE
            + "<h2>เพลง</h2><div class=c><div id=t>—</div><div id=ar></div>"
            + "<div class=r><button class=big onclick=\"go('prev')\">⏮</button><button class='big b' id=pp onclick=\"go('play')\">⏯</button><button class=big onclick=\"go('next')\">⏭</button></div>"
            + "<div class=r style='margin-top:8px'><button onclick=\"go('voldown')\">🔉 เบาลง</button><button onclick=\"go('volup')\">🔊 ดังขึ้น</button></div></div>"
            + "<h2>แผนที่</h2><div class=c><div id=m>—</div>"
            + "<textarea id=q placeholder='พิมพ์ชื่อสถานที่ หรือวางลิงก์ที่แชร์จาก Google Maps'></textarea>"
            + "<div class=r><button class=b onclick=\"place(0)\">นำทางไปที่นี่</button><button onclick=\"place(1)\">เพิ่มเป็นจุดแวะ</button></div>"
            + "<div class=r style='margin-top:8px'><button onclick=\"go('home')\">🏠 บ้าน</button><button onclick=\"go('work')\">🏢 ที่ทำงาน</button><button class=x onclick=\"go('endnav')\">ยกเลิก</button></div></div>"
            + "<h2>ถาม AI</h2><div class=c><textarea id=ask placeholder='พิมพ์ หรือแตะไมค์บนแป้นพิมพ์แล้วพูด รถจะตอบเป็นเสียง'></textarea><button class=b style='width:100%' onclick=\"ask()\">ถาม</button></div>"
            + "<div id=say></div>"
            + "<script>var C='__CODE__',hide;"
            + "function say(t){var s=document.getElementById('say');s.textContent=t;s.style.display='block';clearTimeout(hide);hide=setTimeout(function(){s.style.display='none'},6000)}"
            + "function post(b,done){var x=new XMLHttpRequest();x.open('POST','/do');x.setRequestHeader('Content-Type','application/x-www-form-urlencoded');"
            + "x.onload=function(){say(x.responseText);if(done)done();setTimeout(look,700)};x.onerror=function(){say('ติดต่อจอรถไม่ได้ ตรวจว่ามือถือกับจอรถอยู่ Wi-Fi เดียวกัน')};x.send('c='+C+'&'+b)}"
            + "function go(a){post('a='+a)}"
            + "function place(stop){var q=document.getElementById('q');if(!q.value.trim()){say('พิมพ์ชื่อสถานที่หรือวางลิงก์ก่อน');return}say('กำลังส่งไปที่แผนที่รถ…');post('a=go&q='+encodeURIComponent(q.value)+(stop?'&stop=1':''),function(){q.value=''})}"
            + "function ask(){var q=document.getElementById('ask');if(!q.value.trim())return;say('กำลังถาม… รถจะตอบเป็นเสียง');post('a=ask&q='+encodeURIComponent(q.value),function(){q.value=''})}"
            + "function look(){var x=new XMLHttpRequest();x.open('GET','/state?c='+C);x.onload=function(){try{var j=JSON.parse(x.responseText);if(!j.ok)return;"
            + "document.getElementById('t').textContent=j.title||'ยังไม่มีเพลง';document.getElementById('ar').textContent=j.artist||'';document.getElementById('pp').textContent=j.playing?'⏸':'▶';"
            + "var m=j.map,t='แผนที่ยังไม่ทำงาน';if(m){t=m.guiding?('กำลังไป '+m.to+'  ·  '+m.leftKm+' กม.  ·  ถึง '+m.arrive+(m.stops&&m.stops.length?'  ·  แวะ '+m.stops.join(', '):'')):('ยังไม่ได้นำทาง'+(m.where?'  ·  อยู่ที่ '+m.where:''))}"
            + "document.getElementById('m').textContent=t}catch(e){}};x.send()}"
            + "look();setInterval(look,4000);</script></html>";

    /** A place shared from a maps app on the phone: find where it is and start guiding there on the car's map. Returns words for the phone. */
    private String sendPlace(String shared, boolean asStop) {
        try {
            PlaceLink.Place p = PlaceLink.resolve(shared);
            String name = p.name.replace("|", " ").trim();
            String ask = p.exact ? String.format(java.util.Locale.US, "%.6f,%.6f", p.lat, p.lon) + (name.isEmpty() ? "" : "|" + name) : name;
            String answer = Assistant.get().guideTo((asStop ? "+" : "") + ask);
            if (answer == null) return "แผนที่บนจอรถยังไม่ทำงาน เปิดจอขับขี่ให้แสดงแผนที่ก่อน แล้วส่งอีกครั้ง";
            org.json.JSONObject j = new org.json.JSONObject(answer);
            if (j.optBoolean("ok")) return (j.optBoolean("stop") ? "เพิ่มจุดแวะแล้ว: " + j.optString("name") + " แล้วไปต่อ " + j.optString("then") + "  รวมระยะ " : "ส่งแล้ว: " + j.optString("name") + "  ระยะ ") + j.optDouble("km") + " กม. ประมาณ " + j.optInt("minutes") + " นาที"
                    + (p.exact ? "" : "  (ลิงก์ไม่มีพิกัด จึงค้นหาจากชื่อ ตรวจบนจอว่าถูกที่)");
            String why = j.optString("why");
            return why.contains("gps") ? "จอรถยังไม่มีสัญญาณ GPS จึงหาเส้นทางไม่ได้ รอสักครู่แล้วส่งอีกครั้ง"
                    : why.startsWith("place") ? "ค้นหาสถานที่นี้บนแผนที่รถไม่พบ: " + name : "หาเส้นทางไม่ได้ ตรวจอินเทอร์เน็ตของจอรถ";
        } catch (IllegalStateException e) {
            return e.getMessage();
        } catch (Throwable e) {
            return "เปิดลิงก์ไม่ได้: " + Http.problem(e);
        }
    }

    private static void reply(Socket client, String type, String text) throws Exception {
        byte[] out = text.getBytes("UTF-8");
        OutputStream os = client.getOutputStream();
        os.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: " + out.length + "\r\n\r\n").getBytes("ISO-8859-1"));
        os.write(out);
        os.flush();
    }
}
