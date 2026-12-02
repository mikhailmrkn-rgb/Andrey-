package app.andrey.companion;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.andrey.core.ClaudeStream;
import app.andrey.core.OpenAiStream;

/** One conversation with Andrey: the history, the AI calls and the tool loop. Survives the chat screen closing. */
final class ChatSession implements Tools.Listener {
    static final class Msg {
        final String role; // user, assistant
        final StringBuffer text = new StringBuffer();
        final List<String> steps = new CopyOnWriteArrayList<>();
        final List<String[]> files = new CopyOnWriteArrayList<>(); // {name, uri}
        final List<String> attachments = new CopyOnWriteArrayList<>();
        boolean streaming, error, thinking;
        volatile String status; // a line that changes in place, e.g. "getting ready: 40%"

        Msg(String role) {
            this.role = role;
        }
    }

    interface Listener {
        void changed();
    }

    private static ChatSession instance;
    final Context ctx;
    final List<Msg> msgs = new CopyOnWriteArrayList<>();
    final List<Listener> listeners = new CopyOnWriteArrayList<>();
    final Tools tools;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private JSONArray claude = new JSONArray();   // Claude Messages API history
    private JSONArray openai = new JSONArray();   // chat-completions history
    private boolean openaiHasPictures;              // that history holds pictures (the phone AI must load its picture part)
    private String historyProvider;
    private boolean serverToolsOff;
    volatile boolean busy;
    private volatile boolean cancelled;
    private Msg current;

    static synchronized ChatSession get(Context c) {
        if (instance == null) instance = new ChatSession(c.getApplicationContext());
        return instance;
    }

    private ChatSession(Context c) {
        ctx = c;
        tools = new Tools(c);
        tools.listener = this;
    }

    // ------------------------------------------------------------ UI side
    void changed() {
        App.main.post(new Runnable() {
            public void run() {
                for (Listener l : listeners) l.changed();
            }
        });
    }

    void reset() {
        if (busy) cancelled = true;
        msgs.clear();
        claude = new JSONArray();
        openai = new JSONArray();
        openaiHasPictures = false;
        tools.files.clear();
        changed();
    }

    void cancel() {
        if (busy) cancelled = true;
    }

    @Override
    public void fileMade(String name, Uri uri) {
        if (current != null) current.files.add(new String[]{name, uri.toString()});
        changed();
    }

    @Override
    public void status(String line) {
        if (current != null) current.steps.add(line);
        changed();
    }

    void send(final String text, final List<Attachment> atts) {
        if (busy) return;
        Msg u = new Msg("user");
        u.text.append(text);
        for (Attachment a : atts) u.attachments.add(a.label());
        msgs.add(u);
        final Msg a = new Msg("assistant");
        a.streaming = true;
        a.thinking = true;
        msgs.add(a);
        current = a;
        busy = true;
        cancelled = false;
        changed();
        overlayBusy(true);
        worker.submit(new Runnable() {
            public void run() {
                try {
                    String provider = App.prefs(ctx).provider();
                    if (historyProvider != null && !historyProvider.equals(provider)) {
                        claude = new JSONArray();
                        openai = new JSONArray();
                        openaiHasPictures = false;
                    }
                    historyProvider = provider;
                    for (Attachment at : atts) tools.addAttachment(at);
                    if (provider.equals("server") || provider.equals("phone")) runOpenAi(text, atts, a, provider.equals("phone"));
                    else runClaude(text, atts, a);
                } catch (Exception e) {
                    a.error = true;
                    if (a.text.length() > 0) a.text.append("\n\n");
                    a.text.append(friendly(e));
                    repairHistory();
                } finally {
                    a.streaming = false;
                    a.thinking = false;
                    busy = false;
                    current = null;
                    changed();
                    overlayBusy(false);
                    speakIfAway(a);
                }
            }
        });
    }

    private void overlayBusy(final boolean b) {
        App.main.post(new Runnable() {
            public void run() {
                if (OverlayService.instance != null) OverlayService.instance.setBusy(b);
            }
        });
    }

    private void speakIfAway(final Msg a) {
        if (ChatActivity.visible || a.error || a.text.length() == 0) return;
        App.main.post(new Runnable() {
            public void run() {
                OverlayService s = OverlayService.instance;
                if (s == null) return;
                String t = a.text.toString().replaceAll("[*#`]", "").trim();
                if (t.length() > 140) t = t.substring(0, 137).trim() + "…";
                s.say(t, 7000);
            }
        });
    }

    static String friendly(Exception e) {
        if (e instanceof ApiError) {
            ApiError a = (ApiError) e;
            if (a.code == 401 || a.code == 403) return App.say("⚠️ The Claude API key was rejected. Check it in Settings.", "⚠️ Ключ Claude API не подошёл. Проверьте его в настройках.");
            if (a.code == 429) return App.say("⚠️ Too many requests right now. Try again in a minute.", "⚠️ Слишком много запросов. Попробуйте через минуту.");
            if (a.code == 529 || a.code >= 500) return App.say("⚠️ The AI service is busy. Try again soon.", "⚠️ Сервис сейчас перегружен. Попробуйте чуть позже.");
            return "⚠️ " + a.getMessage();
        }
        if (e instanceof UnknownHostException) return App.say("⚠️ No internet connection?", "⚠️ Нет подключения к интернету?");
        if (e instanceof SocketTimeoutException) return App.say("⚠️ The answer took too long.", "⚠️ Ответ шёл слишком долго.");
        if (e instanceof java.net.ConnectException) return App.say("⚠️ Couldn't reach the server. Is it running and on the same Wi-Fi?", "⚠️ Сервер недоступен. Он запущен и в той же сети Wi-Fi?");
        if (e instanceof CancelledException) return App.say("(stopped)", "(остановлено)");
        String m = e.getMessage();
        if (m == null || m.trim().isEmpty() || m.trim().equals("null")) {
            return App.say("⚠️ Something went wrong (" + e.getClass().getSimpleName() + "). Please try again.",
                    "⚠️ Что-то пошло не так (" + e.getClass().getSimpleName() + "). Попробуйте ещё раз.");
        }
        return "⚠️ " + m;
    }

    static final class ApiError extends IOException {
        final int code;
        final String type;

        ApiError(int code, String type, String message) {
            super(message);
            this.code = code;
            this.type = type;
        }
    }

    static final class CancelledException extends IOException {
        CancelledException() {
            super("cancelled");
        }
    }

    // ------------------------------------------------------------ prompt
    String systemPrompt() {
        Prefs p = App.prefs(ctx);
        StringBuilder s = new StringBuilder();
        s.append("You are Andrey, a friendly little person who lives on the user's Android phone screen and helps out. ")
                .append("Talk like a warm, upbeat friend: short natural sentences, no corporate tone, the odd emoji is fine. ")
                .append("Always reply in the same language the user writes in. ")
                .append("Use your tools to actually do things on the phone: open apps and websites, search the web, check the weather, ")
                .append("set timers, alarms and reminders, run the focus timer, keep notes, use the clipboard, control music and volume, ")
                .append("and make or edit files (Word, Excel with real formulas, PowerPoint 16:9 with speaker notes, PDF, txt, md, csv, html, json). ")
                .append("Always use the calculate tool for arithmetic instead of working it out in your head. ")
                .append("When the user sends a picture (for example a photo of maths questions), read it carefully and answer every question in it, using calculate for the sums. ")
                .append("Files you make are saved in Documents/Andrey Files and the user sees them as links, so don't paste the whole file into the chat. ")
                .append("Never change the user's original files unless they clearly ask; edits are saved as a copy named 'name (edited)'. ")
                .append("Keep answers short for a phone screen unless the user asks for detail.");
        switch (p.pronouns()) {
            case "he": s.append(" You refer to yourself as he/him."); break;
            case "she": s.append(" You refer to yourself as she/her."); break;
            case "they": s.append(" You refer to yourself as they/them."); break;
            default: break;
        }
        return s.toString();
    }

    private static String timeNote() {
        return "[sent " + new SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH).format(new Date()) + "]";
    }

    // ------------------------------------------------------------ Claude
    private JSONArray claudeUserContent(String text, List<Attachment> atts) throws JSONException {
        JSONArray c = new JSONArray();
        for (Attachment a : atts) {
            switch (a.kind) {
                case IMAGE:
                    c.put(new JSONObject().put("type", "image").put("source", new JSONObject().put("type", "base64")
                            .put("media_type", "image/jpeg").put("data", a.jpegBase64)));
                    break;
                case PDF:
                    c.put(new JSONObject().put("type", "document").put("title", a.name).put("source", new JSONObject().put("type", "base64")
                            .put("media_type", "application/pdf").put("data", android.util.Base64.encodeToString(a.data, android.util.Base64.NO_WRAP))));
                    break;
                case TEXT:
                case OFFICE:
                    c.put(new JSONObject().put("type", "document").put("title", a.name).put("source", new JSONObject().put("type", "text")
                            .put("media_type", "text/plain").put("data", a.text + (a.truncated ? "\n[The file is longer; only the first part is included.]" : ""))));
                    break;
                default:
                    c.put(new JSONObject().put("type", "text").put("text", "(The user attached \"" + a.name + "\", a " + a.mime + " file that can't be read here.)"));
            }
        }
        String t = text.trim().isEmpty() ? "(see attachment)" : text;
        c.put(new JSONObject().put("type", "text").put("text", t));
        c.put(new JSONObject().put("type", "text").put("text", timeNote()));
        return c;
    }

    private void runClaude(String text, List<Attachment> atts, final Msg out) throws Exception {
        String key = Secret.apiKey(ctx);
        if (key == null) throw new IOException(App.say("Add your Claude API key in Settings first (or choose your own server).",
                "Сначала добавьте ключ Claude API в настройках (или выберите свой сервер)."));
        String model = App.prefs(ctx).model();
        claude.put(new JSONObject().put("role", "user").put("content", claudeUserContent(text, atts)));
        final int userIndex = claude.length() - 1;
        for (int round = 0; round < 16; round++) {
            if (cancelled) throw new CancelledException();
            if (round > 0 && out.text.length() > 0 && !out.text.toString().endsWith("\n\n")) {
                // text from before the tool calls stays; the next part starts on a new paragraph
            }
            final boolean[] startedText = {false};
            ClaudeStream s = new ClaudeStream(new ClaudeStream.Listener() {
                public void onText(String d) {
                    if (!startedText[0] && out.text.length() > 0 && !out.text.toString().endsWith("\n")) out.text.append("\n\n");
                    startedText[0] = true;
                    out.thinking = false;
                    out.text.append(d);
                    changed();
                }

                public void onThinking() {
                    out.thinking = true;
                    changed();
                }

                public void onToolInput(String name) {
                    out.thinking = true;
                    if (name.equals("web_search")) out.steps.add("🔎 " + App.say("searching the web", "ищу в интернете"));
                    else if (name.equals("web_fetch")) out.steps.add("📖 " + App.say("reading a page", "читаю страницу"));
                    changed();
                }
            });
            postClaude(key, model, s);
            if (s.error != null) throw new IOException(s.error);
            if ("refusal".equals(s.stopReason)) {
                // drop the unanswered question so the conversation can carry on
                if (claude.length() - 1 == userIndex) claude.remove(userIndex);
                out.text.setLength(0);
                out.text.append(App.say("Sorry, I can't help with that one.", "Извини, с этим я помочь не могу."));
                return;
            }
            JSONArray echo = s.echoContent();
            if (echo.length() > 0) claude.put(new JSONObject().put("role", "assistant").put("content", echo));
            if ("pause_turn".equals(s.stopReason)) continue;
            List<JSONObject> calls = s.toolCalls();
            if (calls.isEmpty()) return;
            JSONArray results = new JSONArray();
            boolean truncated = "max_tokens".equals(s.stopReason);
            for (JSONObject call : calls) {
                String id = call.getString("id"), name = call.getString("name");
                JSONObject r = new JSONObject().put("type", "tool_result").put("tool_use_id", id);
                if (truncated) {
                    r.put("is_error", true).put("content", "Your reply was cut off before this tool call was complete. Try again with less content in one call.");
                } else if (s.badInput(call)) {
                    r.put("is_error", true).put("content", new JSONObject().put("INVALID_JSON", s.rawInput(call)).toString());
                } else {
                    if (cancelled) throw new CancelledException();
                    Tools.Result tr = tools.run(name, call.getJSONObject("input"));
                    if (tr.blocks != null) {
                        JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", tr.text));
                        for (int i = 0; i < tr.blocks.length(); i++) content.put(tr.blocks.get(i));
                        r.put("content", content);
                    } else r.put("content", tr.text == null || tr.text.isEmpty() ? "done" : tr.text);
                    if (tr.error) r.put("is_error", true);
                }
                results.put(r);
            }
            claude.put(new JSONObject().put("role", "user").put("content", results));
            out.thinking = true;
            changed();
        }
    }

    private JSONObject claudeBody(String model, boolean serverTools) throws JSONException {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("max_tokens", 32000);
        body.put("stream", true);
        body.put("system", new JSONArray().put(new JSONObject().put("type", "text").put("text", systemPrompt())));
        body.put("output_config", new JSONObject().put("effort", "medium"));
        body.put("cache_control", new JSONObject().put("type", "ephemeral"));
        JSONArray t = Tools.definitions(false);
        for (int i = 0; i < t.length(); i++) t.getJSONObject(i).put("eager_input_streaming", true);
        boolean haiku = model.contains("haiku");
        if (serverTools && App.prefs(ctx).webSearch()) {
            t.put(new JSONObject().put("type", haiku ? "web_search_20250305" : "web_search_20260209").put("name", "web_search").put("max_uses", 5));
            if (!haiku) t.put(new JSONObject().put("type", "web_fetch_20260209").put("name", "web_fetch").put("max_uses", 5));
        }
        body.put("tools", t);
        if (!haiku) body.put("fallbacks", "default");
        body.put("messages", claude);
        return body;
    }

    private void postClaude(String key, String model, ClaudeStream s) throws Exception {
        int attempt = 0;
        while (true) {
            JSONObject body = claudeBody(model, !serverToolsOff);
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.anthropic.com/v1/messages").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(240000);
            c.setRequestProperty("content-type", "application/json");
            c.setRequestProperty("accept", "text/event-stream");
            c.setRequestProperty("x-api-key", key);
            c.setRequestProperty("anthropic-version", "2026-10-21");
            if (!model.contains("haiku")) c.setRequestProperty("anthropic-beta", "server-side-fallback-2026-07-01");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream o = c.getOutputStream()) {
                o.write(bytes);
            }
            int code = c.getResponseCode();
            if (code >= 400) {
                String err = readAll(c.getErrorStream());
                String type = "", msg = err;
                try {
                    JSONObject e = new JSONObject(err).getJSONObject("error");
                    type = e.optString("type");
                    msg = e.optString("message");
                } catch (Exception ignored) {
                }
                if (code == 400 && !serverToolsOff && (msg.contains("web_search") || msg.contains("web_fetch"))) {
                    serverToolsOff = true; // web tools aren't enabled for this account: carry on without them
                    continue;
                }
                boolean retry = code == 429 || code == 529 || code >= 500;
                String should = c.getHeaderField("x-should-retry");
                if ("false".equals(should)) retry = false;
                if (retry && attempt < 2) {
                    attempt++;
                    long wait = 2000L * attempt;
                    String ra = c.getHeaderField("retry-after");
                    try {
                        if (ra != null) wait = Math.min(20000, (long) (Double.parseDouble(ra) * 1000));
                    } catch (NumberFormatException ignored) {
                    }
                    Thread.sleep(wait);
                    continue;
                }
                throw new ApiError(code, type, msg.isEmpty() ? "HTTP " + code : msg);
            }
            readSse(c.getInputStream(), new SseHandler() {
                public void data(String d) throws JSONException {
                    s.onEvent(d);
                }
            });
            return;
        }
    }

    // ------------------------------------------------------------ your own server (llama-server)
    private void runOpenAi(String text, List<Attachment> atts, final Msg out, boolean phone) throws Exception {
        String base;
        boolean canSee = true;
        String modelName;
        if (phone) {
            // Qwen3.5 on this phone: start the bundled llama.cpp server if it's asleep
            boolean pictures = openaiHasPictures;
            for (Attachment a : atts) if (a.kind == Attachment.Kind.IMAGE || a.kind == Attachment.Kind.PDF) pictures = true;
            if (LocalAi.warming()) {
                out.steps.add("🧠 " + ctx.getString(R.string.local_waking, LocalAi.model(ctx).name));
                changed();
            }
            LocalAi.ensureRunning(ctx, new LocalAi.Status() {
                public void step(String s) {
                    if (!out.steps.contains(s)) out.steps.add(s);
                    changed();
                }
            }, pictures);
            base = LocalAi.BASE;
            canSee = LocalAi.canSee(ctx);
            modelName = LocalAi.model(ctx).id;
        } else {
            base = App.prefs(ctx).serverUrl().trim();
            if (base.isEmpty()) throw new IOException(App.say("Set your server's address in Settings first, e.g. http://192.168.1.20:8080",
                    "Сначала укажите адрес сервера в настройках, например http://192.168.1.20:8080"));
            if (!base.matches("(?i)^https?://.*")) base = "http://" + base;
            base = base.replaceAll("/+$", "").replaceAll("/v1$", "");
            modelName = App.prefs(ctx).serverModel().isEmpty() ? "local" : App.prefs(ctx).serverModel();
        }
        if (openai.length() == 0) openai.put(new JSONObject().put("role", "system").put("content", systemPrompt()));
        JSONArray parts = new JSONArray();
        StringBuilder docText = new StringBuilder();
        for (Attachment a : atts) {
            if (!canSee && (a.kind == Attachment.Kind.IMAGE || a.kind == Attachment.Kind.PDF)) {
                docText.append("(The user attached the picture or PDF \"").append(a.name)
                        .append("\", but the picture part of the model isn't downloaded, so you can't see it. Say so.)\n");
                continue;
            }
            switch (a.kind) {
                case IMAGE:
                    openaiHasPictures = true;
                    parts.put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/jpeg;base64," + a.jpegBase64)));
                    break;
                case PDF:
                    openaiHasPictures = true;
                    for (String p : a.pdfPages)
                        parts.put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/jpeg;base64," + p)));
                    docText.append("(Attached PDF \"").append(a.name).append("\": its pages are the pictures above.)\n");
                    break;
                case TEXT:
                case OFFICE:
                    docText.append("<file name=\"").append(a.name).append("\">\n").append(a.text).append("\n</file>\n");
                    break;
                default:
                    docText.append("(The user attached \"").append(a.name).append("\", which can't be read here.)\n");
            }
        }
        parts.put(new JSONObject().put("type", "text").put("text", docText + (text.trim().isEmpty() ? "(see attachment)" : text) + "\n" + timeNote()));
        openai.put(new JSONObject().put("role", "user").put("content", parts.length() == 1 ? parts.getJSONObject(0).getString("text") : parts));
        for (int round = 0; round < 12; round++) {
            if (cancelled) throw new CancelledException();
            final boolean[] started = {false};
            final OpenAiStream s = new OpenAiStream(new OpenAiStream.Listener() {
                public void onText(String d) {
                    if (!started[0] && out.text.length() > 0 && !out.text.toString().endsWith("\n")) out.text.append("\n\n");
                    started[0] = true;
                    out.thinking = false;
                    out.status = null;
                    out.text.append(d);
                    changed();
                }

                public void onThinking() {
                    if (!out.thinking) { out.thinking = true; changed(); }
                }

                public void onProgress(long done, long total) {
                    // the phone reads the question before it can answer: show how far it's got
                    if (total < 64) return;
                    out.status = done >= total ? null : App.say("⏳ Getting ready to answer: ", "⏳ Готовлю ответ: ") + (done * 100 / total) + "%";
                    changed();
                }
            });
            JSONObject body = new JSONObject().put("model", modelName)
                    .put("stream", true).put("messages", openai).put("tools", Tools.openAiDefinitions()).put("max_tokens", phone ? 3072 : 8192);
            if (phone) body.put("return_progress", true);
            if (phone) LocalAi.begin();
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/v1/chat/completions").openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(10000);
                c.setReadTimeout(300000);
                c.setRequestProperty("content-type", "application/json");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(bytes);
                }
                int code = c.getResponseCode();
                if (code >= 400) throw new ApiError(code, "", "Server said " + code + ": " + readAll(c.getErrorStream()));
                final boolean onPhone = phone;
                readSse(c.getInputStream(), new SseHandler() {
                    public void data(String d) throws JSONException {
                        if (onPhone) LocalAi.touch();
                        s.onEvent(d);
                    }
                });
            } catch (IOException e) {
                if (!phone || e instanceof CancelledException || e instanceof ApiError) throw e;
                // the phone's AI went away in the middle of an answer
                if (LocalAi.died()) throw new IOException(ctx.getString(R.string.local_died));
                if (e instanceof SocketTimeoutException) throw e;
                throw new IOException(ctx.getString(R.string.local_lost), e);
            } finally {
                if (phone) LocalAi.end();
                out.status = null;
            }
            if (s.error != null) throw new IOException(s.error);
            openai.put(s.message());
            List<JSONObject> calls = s.toolCalls();
            if (calls.isEmpty()) {
                if (out.text.length() == 0 && out.files.isEmpty()) {
                    // nothing came back (e.g. the answer ran out of room): say so rather than leave a blank
                    out.text.append(App.say("(I couldn't come up with an answer this time. Please ask again, maybe in other words.)",
                            "(На этот раз ответ не получился. Спросите ещё раз, можно другими словами.)"));
                }
                return;
            }
            for (JSONObject call : calls) {
                JSONObject f = call.getJSONObject("function");
                String result;
                JSONObject input;
                try {
                    String args = f.optString("arguments", "").trim();
                    input = args.isEmpty() ? new JSONObject() : new JSONObject(args);
                    Tools.Result tr = tools.run(f.getString("name"), input);
                    result = (tr.error ? "ERROR: " : "") + tr.text;
                } catch (JSONException e) {
                    result = "ERROR: arguments were not valid JSON: " + f.optString("arguments");
                }
                openai.put(new JSONObject().put("role", "tool").put("tool_call_id", call.getString("id")).put("content", result));
            }
            out.thinking = true;
            changed();
        }
    }

    /** The chat screen opened with the phone's AI chosen: wake it and let it read its instructions ahead of time. */
    void prewarmPhone() {
        try {
            if (!App.prefs(ctx).provider().equals("phone") || busy) return;
            JSONObject body = new JSONObject()
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "system").put("content", systemPrompt()))
                            .put(new JSONObject().put("role", "user").put("content", "x")))
                    .put("tools", Tools.openAiDefinitions());
            LocalAi.prewarm(ctx, body);
        } catch (JSONException ignored) {
        }
    }

    /** After a stop or an error, answer any tool calls left hanging so the next request is valid. */
    private void repairHistory() {
        try {
            if (claude.length() > 0) {
                JSONObject last = claude.getJSONObject(claude.length() - 1);
                if (last.getString("role").equals("assistant")) {
                    JSONArray content = last.getJSONArray("content"), results = new JSONArray();
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject b = content.getJSONObject(i);
                        if ("tool_use".equals(b.optString("type"))) results.put(new JSONObject().put("type", "tool_result")
                                .put("tool_use_id", b.getString("id")).put("is_error", true).put("content", "Stopped by the user."));
                    }
                    if (results.length() > 0) claude.put(new JSONObject().put("role", "user").put("content", results));
                }
            }
            if (openai.length() > 0) {
                JSONObject last = openai.getJSONObject(openai.length() - 1);
                JSONArray calls = last.optJSONArray("tool_calls");
                if (last.getString("role").equals("assistant") && calls != null) {
                    for (int i = 0; i < calls.length(); i++) openai.put(new JSONObject().put("role", "tool")
                            .put("tool_call_id", calls.getJSONObject(i).getString("id")).put("content", "Stopped by the user."));
                }
            }
        } catch (JSONException ignored) {
        }
    }

    // ------------------------------------------------------------ plumbing
    interface SseHandler {
        void data(String d) throws JSONException;
    }

    private void readSse(InputStream in, SseHandler h) throws IOException, JSONException {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            StringBuilder data = new StringBuilder();
            while ((line = r.readLine()) != null) {
                if (cancelled) throw new CancelledException();
                if (line.isEmpty()) {
                    if (data.length() > 0) {
                        h.data(data.toString());
                        data.setLength(0);
                    }
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) data.append('\n');
                    data.append(line.substring(5).trim());
                }
            }
            if (data.length() > 0) h.data(data.toString());
        }
    }

    static String readAll(InputStream in) {
        if (in == null) return "";
        try {
            return new String(app.andrey.core.Office.readAll(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}
