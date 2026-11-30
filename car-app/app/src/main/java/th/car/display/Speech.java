package th.car.display;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * Speech in and out through the OpenAI audio API: Thai speech to text, and text to spoken Thai.
 * Each call tries the current model first and an older one if the account cannot use it.
 */
final class Speech {

    // The larger model first: it copes better with a noisy cabin. The others are fallbacks for accounts without it.
    private static final String[] LISTEN_MODELS = {"gpt-4o-transcribe", "gpt-4o-mini-transcribe", "whisper-1"};
    // Tells the model what kind of speech to expect, which steadies it when words are half lost in noise.
    private static final String HINT = "คำสั่งเสียงภาษาไทยจากคนขับรถ พูดกับผู้ช่วยในรถยนต์ เช่น นำทางไป ปั๊มน้ำมันใกล้สุด ข้างหน้ารถติดไหม เปิดเพลง ข้ามเพลง ตอนนี้กี่โมง";
    private static final String[] SPEAK_MODELS = {"gpt-4o-mini-tts", "tts-1"};

    static final class Failure extends Exception { Failure(String thaiReason) { super(thaiReason); } }

    private final String apiKey;

    Speech(String apiKey) { this.apiKey = apiKey; }

    /** WAV audio in, the words out. */
    String transcribe(byte[] wav) throws Exception { return transcribe(wav, ""); }

    /** names: places and words likely to be said on this drive (where the car is, where it is going, saved places). Hearing them once helps the recogniser spell them. */
    String transcribe(byte[] wav, String names) throws Exception {
        String hint = names == null || names.isEmpty() ? HINT : HINT + " ชื่อที่อาจพูดถึง: " + (names.length() > 380 ? names.substring(0, 380) : names);
        Http.Reply r = null;
        for (String model : LISTEN_MODELS) {
            String boundary = "----car" + System.nanoTime();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            field(body, boundary, "model", model);
            field(body, boundary, "language", "th");
            field(body, boundary, "response_format", "json");
            field(body, boundary, "prompt", hint);
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").getBytes(Http.UTF8));
            body.write(wav);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(Http.UTF8));
            r = Http.send("POST", "https://api.openai.com/v1/audio/transcriptions", new String[]{"Authorization", "Bearer " + apiKey},
                    "multipart/form-data; boundary=" + boundary, body.toByteArray(), 45000);
            if (r.ok()) return new JSONObject(r.text()).optString("text").trim();
            if (r.code != 400 && r.code != 404) break;        // only a model the account lacks is worth a second try
        }
        throw new Failure(reason(r, "ฟังเสียง"));
    }

    /** Text in, MP3 audio out, in a man's or a woman's voice. */
    byte[] speak(String text, boolean female) throws Exception {
        Http.Reply r = null;
        for (String model : SPEAK_MODELS) {
            JSONObject body = new JSONObject().put("model", model).put("voice", female ? "nova" : "onyx").put("input", text).put("response_format", "mp3");
            // The newer model takes direction in words; the older one ignores this field's absence.
            if (model.startsWith("gpt-4o")) body.put("instructions", "Speak Thai naturally and clearly, at a fast, energetic pace, noticeably quicker than normal conversation, with no long pauses.");
            r = Http.send("POST", "https://api.openai.com/v1/audio/speech", new String[]{"Authorization", "Bearer " + apiKey},
                    "application/json", body.toString().getBytes(Http.UTF8), 60000);
            if (r.ok() && r.body.length > 0) return r.body;
            if (r.code != 400 && r.code != 404) break;
        }
        throw new Failure(reason(r, "พูดตอบ"));
    }

    private static void field(ByteArrayOutputStream out, String boundary, String name, String value) throws Exception {
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n").getBytes(Http.UTF8));
    }

    private static String reason(Http.Reply r, String what) {
        if (r == null) return what + "ไม่ได้";
        if (r.code == 401 || r.code == 403) return "คีย์ OpenAI ใช้ไม่ได้ ตรวจคีย์ในตั้งค่า AI";
        if (r.code == 429) return "โควตา OpenAI หมดหรือใช้ถี่เกินไป";
        return what + "ไม่ได้ (" + r.code + ")";
    }
}
