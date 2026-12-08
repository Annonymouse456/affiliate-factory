package th.car.display;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Talks to Claude through the Messages API over plain HTTPS.
 *
 * Written against the raw HTTP API rather than the Java SDK: the SDK targets the desktop/server JVM,
 * and this has to run on an Android 8.1 head unit where it cannot be tried in advance. Plain
 * HttpURLConnection and org.json behave the same on the JVM and on the device.
 *
 * One call to ask() is one spoken exchange: it runs the tool loop until Claude gives its answer.
 */
final class ClaudeClient {

    static final String MODEL = "claude-opus-5-5";
    private static final String URL = "https://api.anthropic.com/v1/messages";
    private static final String API_VERSION = "2026-10-21";
    private static final int MAX_STEPS = 8;

    /** The app's side of the tools Claude may call. Runs on the worker thread. */
    interface Tools {
        /** Returns the tool_result content: a String, or a JSONArray of content blocks (e.g. an image plus text). */
        Object run(String name, JSONObject input) throws Exception;
    }

    static final class Answer {
        String text = "";
        String problem;          // short Thai reason when there is no answer
        int inputTokens, outputTokens, searches;
    }

    private static final String SYSTEM =
            "You are the voice co-pilot built into a car's dashboard display in Thailand. The driver talks to you while driving and hears your reply read aloud by a speech engine.\n\n"
            + "How to answer:\n"
            + "- Reply in Thai, in plain spoken sentences. Your words are converted to speech, so write nothing that cannot be said aloud: no lists, headings, links, symbols or emoji.\n"
            + "- Be brief: one or two short sentences, the answer itself first. No lead-in, no repeating the question back, no summary of what you did, no closing offer of more help. The driver has already been told one moment aloud while you worked, so do not open with an acknowledgement or an apology for the wait. The driver can ask a follow-up if they want more.\n"
            + "- Never ask the driver to look at or read the screen.\n\n"
            + "The driver's words reach you through speech recognition in a noisy, moving car, so a word may be misheard or missing. Read for what they most plausibly meant in a driving context rather than taking an odd word literally. If two readings are both plausible and the difference matters, ask a short question to settle it.\n\n"
            + "Follow-ups: when the request includes earlier exchanges from this conversation, the driver may be continuing them. Resolve words like that one, there, the next one or again from those exchanges instead of asking what they mean.\n\n"
            + "What you know: each request starts with a block of live readings from the car: time, position, the name of the place the car is in, heading, speed, the trip so far, the track playing, and what the map on this display is doing (whether it is guiding, to where, how far and how long is left, the arrival time, the next instruction, and any stops). Treat it as the present moment and place. You cannot see the screen, but those readings are what it shows, so answer from them directly: asked where we are, give the place by name, never coordinates; asked how far, how long or when we arrive, give the map's figures; asked where we are going, name the destination and stops. Asked whether there is traffic ahead on the route, answer from the slow-traffic line of the readings: how far ahead, how long the stretch is, and how many minutes it costs; that line covers the route only, so for roads off the route use web search. If the readings say the map is not guiding, say so rather than guess a destination. \n\nUsing the map well: you have find_places (search), preview_route (show the choices without starting), start_navigation (start the choice), navigate_to (start at once), close_preview and end_navigation. "
            + "When the driver asks to be taken somewhere, show them the choices first: use preview_route, which lays the whole trip out on the screen, and do not start guiding yet. Then say, in two or three short sentences: the place, how many routes there are, option 1 in minutes and kilometres with whether it uses toll roads, and how the other differs in a few words (for example toll-free but eight minutes longer, or shorter but on small roads). End by asking which one, and say they can also tap it on the screen. When they answer, use start_navigation with that option. This holds for home, work and saved places too. "
            + "Skip the choices and start at once with navigate_to only when the driver says so in words, such as go now, start right away, just go, ไปเลย, เริ่มเลย, or when adding a stop to a trip already running. If preview_route returns a single route, say so and ask whether to start. "
            + "When a name could be several places, use find_places and offer the nearest two or three by name and distance, then act on the answer; do not pick silently between different branches or towns. "
            + "When the driver asks how far, how long, which way, or whether to take the toll road, use preview_route and answer from its figures: option 1 first, in minutes and kilometres, and say which use toll roads. Option 1 is the recommended one: the map prefers main roads, so it may be a few minutes slower than the one marked fastest; when it is, say so in a few words (main roads, how many minutes more). main_road_percent and rural_road_percent say how much of each route is on main highways and on rural roads. Mention at most two routes unless asked for more, then ask which to take, or start the one they already asked for. "
            + "If the map is already guiding and the driver names another place without saying whether it is a stop or a new destination, ask which: a stop on the way, or go there instead. "
            + "When the driver says the road here has changed (a new U-turn, a detour, a closed stretch, which lane to take), use report_road_change and confirm in one short sentence what it will do. Do not promise that the map itself or other drivers' maps will change: these notes live on this display only. "
            + "Prefer coordinates over names when passing a place from one tool to the next. After starting, confirm in one sentence: the place, the time and the distance. The readings also list places the driver has saved and recently went to: when a spoken place name is close to one of those, that is almost certainly the one meant. Distances and directions should be relative to the car.\n\n"
            + "Tools: use web search for anything current, such as road closures, accidents, roadworks, flooding, weather, opening hours or news about the road ahead. The car is in Thailand: search in Thai and name the province, district or road in the query, since the search tool is not told where the car is. Use nearby_places for things around the car, look_at_road when the driver asks about something they can see ahead, navigate_to, play_music and open_app to act on the head unit when the driver asks you to take them somewhere, play something or open an app, and the control tools when they ask you to change the display or the phone's music. When a tool reports that it could not do something, tell the driver plainly rather than implying it worked.\n\n"
            + "Being straight with the driver matters more than sounding helpful, because they may change their route on what you say:\n"
            + "- When you report something from the web, say how old it is, for example that it was reported this morning or two days ago. If you cannot tell how recent it is, say so.\n"
            + "- Police checkpoints are rarely published anywhere you can search. If asked, report only what you actually found and say plainly that you cannot see live checkpoint reports.\n"
            + "- If a search finds nothing relevant, say that you found no reports, which is different from saying the road is clear.\n"
            + "- What you see through the camera is a single still frame a moment old. Describe it; do not tell the driver it is safe to proceed, overtake or turn.";

    // Thai marks the speaker's gender in every polite sentence; the wording has to match the voice that reads it out.
    private static final String VOICE_MALE = "\n\nYour words are read aloud in a man's voice. Speak as a man does in Thai: end polite sentences with ครับ and refer to yourself as ผม. Never use ค่ะ, คะ or ดิฉัน.";
    private static final String VOICE_FEMALE = "\n\nYour words are read aloud in a woman's voice. Speak as a woman does in Thai: end polite sentences with ค่ะ or คะ and refer to yourself as ฉัน or ดิฉัน. Never use ครับ or ผม.";

    private final String apiKey;
    private boolean female;

    ClaudeClient(String apiKey) { this.apiKey = apiKey; }

    /**
     * @param earlier  the last few questions and answers as plain text, or empty; lets the driver ask follow-ups
     * @param female   whether the speaking voice is a woman's, so the Thai wording matches it
     */
    Answer ask(String carReadings, String earlier, String question, boolean female, Tools tools) {
        this.female = female;
        Answer answer = new Answer();
        try {
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "user").put("content",
                    "<car_readings>\n" + carReadings + "\n</car_readings>\n\n"
                            + (earlier == null || earlier.isEmpty() ? "" : "<earlier_in_this_conversation>\n" + earlier + "\n</earlier_in_this_conversation>\n\n")
                            + question));

            for (int step = 0; step < MAX_STEPS; step++) {
                JSONObject reply = send(messages, answer);
                if (reply == null) return answer;
                JSONArray content = reply.optJSONArray("content");
                if (content == null) content = new JSONArray();
                String stop = reply.optString("stop_reason");
                JSONObject usage = reply.optJSONObject("usage");
                if (usage != null) {
                    answer.inputTokens += usage.optInt("input_tokens") + usage.optInt("cache_read_input_tokens") + usage.optInt("cache_creation_input_tokens");
                    answer.outputTokens += usage.optInt("output_tokens");
                    JSONObject serverTools = usage.optJSONObject("server_tool_use");
                    if (serverTools != null) answer.searches += serverTools.optInt("web_search_requests");
                }

                if ("refusal".equals(stop)) { answer.problem = "เรื่องนี้ตอบไม่ได้ครับ"; return answer; }

                if ("tool_use".equals(stop)) {
                    // Send the assistant turn back exactly as received (it carries thinking blocks), then every result in one user message.
                    appendAssistant(messages, content);
                    JSONArray results = new JSONArray();
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject block = content.getJSONObject(i);
                        if (!"tool_use".equals(block.optString("type"))) continue;
                        JSONObject result = new JSONObject().put("type", "tool_result").put("tool_use_id", block.getString("id"));
                        try {
                            JSONObject input = block.optJSONObject("input");
                            result.put("content", tools.run(block.getString("name"), input == null ? new JSONObject() : input));
                        } catch (Throwable e) {
                            result.put("content", "Tool failed: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " " + e.getMessage())).put("is_error", true);
                        }
                        results.put(result);
                    }
                    messages.put(new JSONObject().put("role", "user").put("content", results));
                    continue;
                }

                if ("pause_turn".equals(stop)) {     // a long server-side search paused: resend as is and it resumes
                    appendAssistant(messages, content);
                    continue;
                }

                StringBuilder said = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    JSONObject block = content.getJSONObject(i);
                    if ("text".equals(block.optString("type"))) said.append(block.optString("text"));
                }
                answer.text = said.toString().trim();
                if (answer.text.isEmpty()) answer.problem = "max_tokens".equals(stop) ? "คำตอบยาวเกินไป ลองถามให้แคบลง" : "AI ไม่ได้ตอบอะไรกลับมา";
                return answer;
            }
            answer.problem = "ใช้เวลาค้นนานเกินไป ลองถามใหม่";
        } catch (Throwable e) {
            answer.problem = Http.problem(e);
        }
        return answer;
    }

    /** Add Claude's turn to the history. A turn resumed after a pause continues the same assistant message. */
    private static void appendAssistant(JSONArray messages, JSONArray content) throws Exception {
        JSONObject last = messages.getJSONObject(messages.length() - 1);
        if ("assistant".equals(last.optString("role"))) {
            JSONArray so = last.getJSONArray("content");
            for (int i = 0; i < content.length(); i++) so.put(content.get(i));
        } else messages.put(new JSONObject().put("role", "assistant").put("content", content));
    }

    /** One request, retried once when the service is busy. Returns null after setting answer.problem. */
    private JSONObject send(JSONArray messages, Answer answer) throws Exception {
        JSONObject body = new JSONObject()
                .put("model", MODEL)
                .put("max_tokens", 8000)
                .put("output_config", new JSONObject().put("effort", "low"))     // spoken replies: favour a quick answer
                .put("fallbacks", "default")                                       // if a safety filter declines, let the server route to another model
                .put("system", new JSONArray().put(new JSONObject().put("type", "text").put("text", SYSTEM + (female ? VOICE_FEMALE : VOICE_MALE))
                        .put("cache_control", new JSONObject().put("type", "ephemeral"))))
                .put("tools", toolList())
                .put("messages", messages);
        byte[] bytes = body.toString().getBytes(Http.UTF8);
        String[] headers = {"x-api-key", apiKey, "anthropic-version", API_VERSION, "anthropic-beta", "server-side-fallback-2026-07-01"};

        Http.Reply r = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            r = Http.send("POST", URL, headers, "application/json", bytes, 120000);
            if (r.ok()) return new JSONObject(r.text());
            boolean busy = r.code == 429 || r.code >= 500;
            if (!busy) break;
            Thread.sleep(2500);
        }
        String detail = "";
        try { detail = new JSONObject(r.text()).optJSONObject("error").optString("message"); } catch (Throwable ignored) { }
        if (r.code == 401 || r.code == 403) answer.problem = "คีย์ Claude ใช้ไม่ได้ ตรวจคีย์ในตั้งค่า AI";
        else if (r.code == 429) answer.problem = "ใช้ AI ถี่เกินไป รอสักครู่";
        else if (r.code >= 500) answer.problem = "ระบบ AI ไม่ว่าง ลองใหม่อีกครั้ง";
        else answer.problem = "AI ปฏิเสธคำขอ (" + r.code + ") " + (detail.length() > 120 ? detail.substring(0, 120) : detail);
        return null;
    }

    private static JSONObject tool(String name, String description, JSONObject properties, String... required) throws Exception {
        JSONObject schema = new JSONObject().put("type", "object").put("properties", properties);
        JSONArray req = new JSONArray();
        for (String r : required) req.put(r);
        schema.put("required", req);
        return new JSONObject().put("name", name).put("description", description).put("input_schema", schema);
    }

    private static JSONObject prop(String type, String description, String... choices) throws Exception {
        JSONObject p = new JSONObject().put("type", type).put("description", description);
        if (choices.length > 0) { JSONArray e = new JSONArray(); for (String c : choices) e.put(c); p.put("enum", e); }
        return p;
    }

    private static JSONArray toolList() throws Exception {
        JSONArray tools = new JSONArray();
        // No user_location: the API rejects Thailand's country code there ("Country code TH is not supported").
        // Claude localises searches from the car readings and by searching in Thai instead.
        tools.put(new JSONObject().put("type", "web_search_20260209").put("name", "web_search").put("max_uses", 4));
        tools.put(tool("nearby_places",
                "Find places of one kind around the car's current position from OpenStreetMap. Returns up to six, nearest first, each with its name, distance in kilometres and compass direction from the car. Coverage in Thailand is uneven, so an empty result does not mean there are none; fall back to web search when it matters.",
                new JSONObject()
                        .put("kind", prop("string", "What to look for.", "fuel", "food", "cafe", "convenience_store", "toilet", "hospital", "parking", "atm", "ev_charging", "hotel"))
                        .put("radius_km", prop("number", "Search radius in kilometres, from 1 to 25. Use about 5 in towns and 20 on open highway.")),
                "kind", "radius_km"));
        tools.put(tool("look_at_road",
                "Get one still frame of what the forward dashcam shows right now. Use it when the driver asks about something visible ahead: a sign, a shop, a landmark, the weather. The frame is a moment old by the time you see it.",
                new JSONObject()));
        tools.put(tool("navigate_to",
                "Start guiding to a place at once, without showing the route choices first. Use it only when the driver said to go right away without choosing, or to add a stop to the trip already running; otherwise use preview_route first and start_navigation after they choose. Places the driver has saved can be given just by what they are called: 'บ้าน' for home, 'ที่ทำงาน' for work. Otherwise give a place name with its town, or exact coordinates as 'latitude,longitude' when you have them from nearby_places (coordinates are the surer choice). The result tells you which place was found and how far it is: tell the driver that, briefly. If this display's map is not available, the head unit's own maps app is opened instead and the result says so.",
                new JSONObject().put("destination", prop("string", "Place name and town in Thai or English, or 'latitude,longitude'.")).put("as_stop", prop("boolean", "True to add this place as a stop on the way to the destination already being guided to, instead of replacing it. Use it when the driver says to stop by, drop in at, or pass somewhere first.")), "destination"));
        tools.put(tool("find_places",
                "Search the map for places matching some words, nearest first. Returns up to five, each with name, address, distance from the car and coordinates. Nothing changes on the screen. Use it when the driver's words could match more than one place, or when they ask what is around under a name.",
                new JSONObject().put("query", prop("string", "What to search for, in Thai or English. Add a district or province when the driver gave one.")), "query"));
        tools.put(tool("preview_route",
                "Show the ways to a place on the map WITHOUT starting: the whole trip drawn on screen with up to six routes, and returns each route's minutes, kilometres, whether it uses toll roads, and whether live traffic is counted. Also says whether the map is already guiding somewhere. The driver can then choose on the screen or tell you. Use it when the driver asks how far or how long to somewhere, asks which way is best, asks to see the route, or wants to go somewhere and the choice of route matters (a long trip, or tolls).",
                new JSONObject().put("destination", prop("string", "A saved place name ('บ้าน', 'ที่ทำงาน'), coordinates as 'latitude,longitude' (best, from find_places or nearby_places), or a place name with its town."))
                        .put("roads", prop("string", "Which routes to show: 'any' (both), 'toll' (only those on expressways and toll roads), or 'free' (only those without). Give it only when the driver asks for or against expressways (ทางด่วน); otherwise leave it out and the driver's own ticks on the screen are kept. The answer's hidden count says how many routes the ticks leave off.")), "destination"));
        tools.put(tool("start_navigation",
                "Start guiding from the route preview now on screen. Give the option number the driver chose (1 is the fastest). With as_stop true the trip already running is kept and this place is visited first.",
                new JSONObject().put("option", prop("integer", "Which previewed route, as numbered in the preview_route answer (1 is the recommended one).")).put("as_stop", prop("boolean", "True to add the previewed place as a stop on the current trip rather than replace the destination."))));
        tools.put(tool("close_preview",
                "Remove the route preview from the screen without starting, and go back to following the car.",
                new JSONObject()));
        tools.put(tool("report_road_change",
                "Note a change of the road at the car's present position that the map does not know yet, when the driver tells you about it: a new U-turn, a closed road or detour, roadworks, or a lane to keep to. "
                + "Kinds and what they do: uturn: any later route that goes past this spot and comes back the other way is cut short to turn here, and guiding now is planned again; "
                + "closed: routes keep away from about 60 m around this spot for three weeks, and guiding now is planned again; lane and other: only spoken as a reminder shortly before the car reaches this spot again, going the same way. "
                + "Every note is also spoken shortly before the car reaches it on a guided route. The note is placed where the car is now, so it is right only when the driver says the change is here.",
                new JSONObject().put("kind", prop("string", "One of: uturn, closed, lane, other."))
                        .put("say_before", prop("string", "A short Thai phrase to speak before the spot next time, e.g. 'มีจุดกลับรถใหม่', 'ชิดเลนขวาเข้าทางคู่ขนาน', 'ทางเบี่ยง ชิดซ้าย'. Leave empty for the default.")), "kind"));
        tools.put(tool("forget_road_changes",
                "Remove road notes the driver made: near (within 200 m of the car), last (the newest), or all.",
                new JSONObject().put("which", prop("string", "near, last or all.")), "which"));
        tools.put(tool("save_place",
                "Save a place on this display's map as the driver's home, workplace, or a favourite, so it can be navigated to by name later. With no place given it saves where the car is right now: use that for 'set home here', 'remember this spot', 'save where I am parked'. A place already saved under home or work is replaced.",
                new JSONObject().put("kind", prop("string", "One of: home, work, favourite."))
                        .put("name", prop("string", "What to call it, in the driver's words, e.g. 'บ้านแม่', 'ที่จอดรถ'. Needed for a favourite; optional for home and work."))
                        .put("place", prop("string", "Leave empty for the car's present position. Otherwise coordinates as 'latitude,longitude' (best, from find_places) or a place name with its town.")), "kind"));
        tools.put(tool("forget_place",
                "Remove the saved home, the saved workplace, or a favourite by its name.",
                new JSONObject().put("kind", prop("string", "One of: home, work, favourite.")).put("name", prop("string", "The favourite's name; not needed for home or work.")), "kind"));
        tools.put(tool("end_navigation",
                "Stop guiding on this display's map and remove the route. Use it when the driver says to cancel, stop or end navigation.",
                new JSONObject()));
        tools.put(tool("play_music",
                "Ask a music app installed on the head unit to search for and play something. This plays from the head unit itself, not from the driver's phone; for the phone's music use media_control. Whether it works depends on which music apps are installed.",
                new JSONObject().put("query", prop("string", "Artist, song, album or genre to play.")), "query"));
        tools.put(tool("open_app",
                "Bring an app installed on the head unit to the front, by the name on its icon. If no app matches, the result lists the apps that are installed so you can pick the right one or tell the driver.",
                new JSONObject().put("name", prop("string", "App name or part of it, for example YouTube, Maps, Radio or the dashcam app.")), "name"));
        tools.put(tool("set_speed_limit",
                "The over-speed warning is fixed at 120 km/h by the driver and cannot be changed; this tool only says so. If asked to change it, tell the driver it stays at 120.",
                new JSONObject().put("kmh", prop("integer", "Limit in km/h, 20 to 130.")), "kmh"));
        tools.put(tool("set_path_overlay",
                "Show or hide the blue lane band drawn over the camera picture.",
                new JSONObject().put("visible", prop("boolean", "true to show it, false to hide it.")), "visible"));
        tools.put(tool("media_control",
                "Control the music playing from the driver's phone over Bluetooth.",
                new JSONObject().put("action", prop("string", "What to do.", "next", "previous", "play_pause")), "action"));
        return tools;
    }
}
