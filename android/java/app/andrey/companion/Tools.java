package app.andrey.companion;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.andrey.core.Calc;
import app.andrey.core.Office;

/** The things Andrey can do on the phone, described for the AI and carried out here. */
final class Tools {
    /** What the tools need from the chat screen. */
    interface Ui {
        /** Ask the user yes/no; blocks until answered (false if no screen is showing). */
        boolean confirm(String title, String message);

        /** Let the user pick a file; blocks until picked (null if cancelled). */
        Uri pickFile();
    }

    /** Files Andrey knows about in this chat: attachments and files he made. */
    static final class FileRef {
        String name;
        Uri uri;
        byte[] data;
        boolean original; // the user's own file (attachment)
    }

    static final class Result {
        String text;
        boolean error;
        JSONArray blocks; // optional rich content (Claude: image blocks)

        static Result ok(String t) {
            Result r = new Result();
            r.text = t;
            return r;
        }

        static Result err(String t) {
            Result r = ok(t);
            r.error = true;
            return r;
        }
    }

    interface Listener {
        void fileMade(String name, Uri uri);

        void status(String line);
    }

    final Context ctx;
    final List<FileRef> files = new ArrayList<>();
    Ui ui;
    Listener listener;

    Tools(Context c) {
        ctx = c.getApplicationContext();
    }

    // ================================================================ definitions
    private static JSONObject tool(String name, String desc, String props, String... required) {
        try {
            JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":" + props + "}");
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            schema.put("required", req);
            return new JSONObject().put("name", name).put("description", desc).put("input_schema", schema);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    /** Tools in Claude's format. */
    static JSONArray definitions(boolean clientWebTools) {
        JSONArray t = new JSONArray();
        t.put(tool("open_app", "Open an app on the phone by its name (e.g. 'Camera', 'YouTube', 'Settings').",
                "{\"name\":{\"type\":\"string\",\"description\":\"App name as shown on the home screen\"}}", "name"));
        t.put(tool("open_website", "Open a website in the phone's browser.",
                "{\"url\":{\"type\":\"string\",\"description\":\"Address, e.g. wikipedia.org or https://...\"}}", "url"));
        t.put(tool("show_search_in_browser", "Show a web search in the phone's browser so the user can look through the results themselves.",
                "{\"query\":{\"type\":\"string\"}}", "query"));
        t.put(tool("get_weather", "Current weather and the next 3 days for a place.",
                "{\"place\":{\"type\":\"string\",\"description\":\"City or town, e.g. 'Leeds' or 'Moscow'\"}}", "place"));
        t.put(tool("calculate", "Exact calculator. Use it for ALL arithmetic instead of working it out yourself. "
                        + "Supports + - * / ^ % ( ), sqrt(), abs(), round(x; places), floor(), ceil(), factorial n!, pi, e, and 'x% of y'.",
                "{\"expression\":{\"type\":\"string\",\"description\":\"e.g. '23*47' or '(2.5+3)/7' or '15% of 80'\"}}", "expression"));
        t.put(tool("set_timer", "Start a countdown timer in the phone's clock app.",
                "{\"seconds\":{\"type\":\"integer\"},\"label\":{\"type\":\"string\"}}", "seconds"));
        t.put(tool("set_alarm", "Set an alarm in the phone's clock app (24-hour time).",
                "{\"hour\":{\"type\":\"integer\"},\"minute\":{\"type\":\"integer\"},\"label\":{\"type\":\"string\"}}", "hour", "minute"));
        t.put(tool("remind_me", "Show a reminder notification later. Give either in_minutes or at (HH:MM, 24-hour, today or tomorrow).",
                "{\"text\":{\"type\":\"string\"},\"in_minutes\":{\"type\":\"number\"},\"at\":{\"type\":\"string\"}}", "text"));
        t.put(tool("focus_timer", "Start, stop or check the focus timer. During focus, distracting apps get pushed away.",
                "{\"action\":{\"type\":\"string\",\"enum\":[\"start\",\"stop\",\"status\"]},\"minutes\":{\"type\":\"integer\"}}", "action"));
        t.put(tool("notes", "The user's notes: add one, list them all, or clear them.",
                "{\"action\":{\"type\":\"string\",\"enum\":[\"add\",\"list\",\"clear\"]},\"text\":{\"type\":\"string\"}}", "action"));
        t.put(tool("clipboard", "Read the clipboard, or copy text to it.",
                "{\"action\":{\"type\":\"string\",\"enum\":[\"read\",\"write\"]},\"text\":{\"type\":\"string\"}}", "action"));
        t.put(tool("media_control", "Control music/video playback and volume.",
                "{\"action\":{\"type\":\"string\",\"enum\":[\"play_pause\",\"next\",\"previous\",\"volume_up\",\"volume_down\",\"mute\",\"unmute\",\"set_volume\"]},"
                        + "\"percent\":{\"type\":\"integer\",\"description\":\"for set_volume, 0-100\"}}", "action"));
        t.put(tool("make_file", "Make a file in Documents/Andrey Files and show it to the user. The extension of name picks the type: "
                        + ".docx (Word: write content as Markdown with # headings, - bullets, 1. lists, | tables |, **bold**), "
                        + ".xlsx (Excel: give sheets; a cell starting with = is a real formula, e.g. =SUM(B2:B9)), "
                        + ".pptx (PowerPoint 16:9: give slides with title, bullets and speaker notes), "
                        + ".pdf (content as Markdown), or .txt .md .csv .html .json (content as-is).",
                "{\"name\":{\"type\":\"string\",\"description\":\"file name with extension\"},"
                        + "\"title\":{\"type\":\"string\"},"
                        + "\"content\":{\"type\":\"string\"},"
                        + "\"sheets\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"},"
                        + "\"rows\":{\"type\":\"array\",\"items\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}},\"required\":[\"rows\"]}},"
                        + "\"slides\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"title\":{\"type\":\"string\"},"
                        + "\"bullets\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"description\":\"start with two spaces per sub-level\"},"
                        + "\"notes\":{\"type\":\"string\"}},\"required\":[\"title\"]}}}", "name"));
        t.put(tool("edit_file", "Change a file the user attached (or one you made). The result is saved as a copy named 'name (edited)'. "
                        + "Only set in_place=true when the user clearly asks to change the original; they will be asked to confirm and a backup is kept. "
                        + "Ops: replace (find->replace), delete (find), append (text, Markdown for Word), set_cell (Excel: sheet, cell like B3, value; '=' for formulas).",
                "{\"file\":{\"type\":\"string\",\"description\":\"name of the attached file\"},"
                        + "\"edits\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{"
                        + "\"op\":{\"type\":\"string\",\"enum\":[\"replace\",\"delete\",\"append\",\"set_cell\"]},"
                        + "\"find\":{\"type\":\"string\"},\"replace\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"},"
                        + "\"sheet\":{\"type\":\"string\"},\"cell\":{\"type\":\"string\"},\"value\":{\"type\":\"string\"},"
                        + "\"all\":{\"type\":\"boolean\",\"description\":\"replace every match (default true)\"}},\"required\":[\"op\"]}},"
                        + "\"in_place\":{\"type\":\"boolean\"}}", "file", "edits"));
        t.put(tool("open_file", "Open a file from this chat (attached or made by you) in the app that handles it.",
                "{\"name\":{\"type\":\"string\"}}", "name"));
        t.put(tool("ask_for_file", "Ask the user to pick a file on the phone (documents, PDFs, pictures, spreadsheets...) so you can read it.",
                "{\"reason\":{\"type\":\"string\",\"description\":\"short reason shown to the user\"}}", "reason"));
        if (clientWebTools) {
            t.put(tool("web_search", "Search the web and get the top results (title, link, snippet).", "{\"query\":{\"type\":\"string\"}}", "query"));
            t.put(tool("read_web_page", "Read the text of a web page.", "{\"url\":{\"type\":\"string\"}}", "url"));
        }
        return t;
    }

    /** Same tools in the OpenAI / llama-server format. */
    static JSONArray openAiDefinitions() throws JSONException {
        JSONArray c = definitions(true), out = new JSONArray();
        for (int i = 0; i < c.length(); i++) {
            JSONObject t = c.getJSONObject(i);
            out.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                    .put("name", t.getString("name")).put("description", t.getString("description"))
                    .put("parameters", t.getJSONObject("input_schema"))));
        }
        return out;
    }

    /** Checks an input against its tool's schema (top-level required fields and types). Null if fine. */
    static String validate(String name, JSONObject input) {
        try {
            JSONArray all = definitions(true);
            for (int i = 0; i < all.length(); i++) {
                JSONObject t = all.getJSONObject(i);
                if (!t.getString("name").equals(name)) continue;
                JSONObject s = t.getJSONObject("input_schema");
                JSONArray req = s.getJSONArray("required");
                for (int k = 0; k < req.length(); k++) {
                    if (!input.has(req.getString(k)) || input.isNull(req.getString(k))) return "missing required field '" + req.getString(k) + "'";
                }
                JSONObject props = s.getJSONObject("properties");
                Iterator<String> it = input.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!props.has(k)) continue;
                    String type = props.getJSONObject(k).optString("type");
                    Object v = input.get(k);
                    boolean ok;
                    switch (type) {
                        case "string": ok = v instanceof String; break;
                        case "integer": ok = v instanceof Integer || v instanceof Long || (v instanceof Number && ((Number) v).doubleValue() == Math.rint(((Number) v).doubleValue())); break;
                        case "number": ok = v instanceof Number; break;
                        case "boolean": ok = v instanceof Boolean; break;
                        case "array": ok = v instanceof JSONArray; break;
                        case "object": ok = v instanceof JSONObject; break;
                        default: ok = true;
                    }
                    if (!ok && v != JSONObject.NULL) return "field '" + k + "' should be " + type;
                    JSONArray en = props.getJSONObject(k).optJSONArray("enum");
                    if (en != null && v instanceof String) {
                        boolean found = false;
                        for (int e = 0; e < en.length(); e++) if (en.getString(e).equals(v)) found = true;
                        if (!found) return "field '" + k + "' must be one of " + en;
                    }
                }
                return null;
            }
            return "unknown tool '" + name + "'";
        } catch (JSONException e) {
            return "invalid input: " + e.getMessage();
        }
    }

    // ================================================================ running
    Result run(String name, JSONObject in) {
        try {
            String problem = validate(name, in);
            if (problem != null) return Result.err(problem);
            switch (name) {
                case "open_app": return openApp(in.getString("name"));
                case "open_website": return openUrl(normalizeUrl(in.getString("url")), "Opened ");
                case "show_search_in_browser":
                    return openUrl("https://www.google.com/search?q=" + URLEncoder.encode(in.getString("query"), "UTF-8"), "Showing the search ");
                case "get_weather": return weather(in.getString("place"));
                case "calculate":
                    try {
                        return Result.ok(new JSONObject().put("expression", in.getString("expression"))
                                .put("result", Calc.evaluate(in.getString("expression"))).toString());
                    } catch (RuntimeException e) {
                        return Result.err("Couldn't calculate: " + e.getMessage());
                    }
                case "set_timer": return timer(in.getInt("seconds"), in.optString("label", ""));
                case "set_alarm": return alarm(in.getInt("hour"), in.getInt("minute"), in.optString("label", ""));
                case "remind_me": return remind(in);
                case "focus_timer": return focus(in.getString("action"), in.optInt("minutes", 0));
                case "notes": return notes(in.getString("action"), in.optString("text", ""));
                case "clipboard": return clipboard(in.getString("action"), in.optString("text", ""));
                case "media_control": return media(in.getString("action"), in.optInt("percent", -1));
                case "make_file": return makeFile(in);
                case "edit_file": return editFile(in);
                case "open_file": return openFile(in.getString("name"));
                case "ask_for_file": return askForFile(in.getString("reason"));
                case "web_search": return webSearch(in.getString("query"));
                case "read_web_page": return readPage(normalizeUrl(in.getString("url")));
                default: return Result.err("Unknown tool " + name);
            }
        } catch (Exception e) {
            return Result.err(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void status(String s) {
        if (listener != null) listener.status(s);
    }

    /** Let Andrey walk over and tap first (if he's on screen and that's switched on). */
    private void showTapThen(final Runnable action) {
        OverlayService s = OverlayService.instance;
        if (s != null && App.prefs(ctx).showActions() && s.visible()) {
            final CountDownLatch done = new CountDownLatch(1);
            final OverlayService svc = s;
            App.main.post(new Runnable() {
                public void run() {
                    svc.tapThen(new Runnable() {
                        public void run() {
                            try {
                                action.run();
                            } finally {
                                done.countDown();
                            }
                        }
                    });
                }
            });
            try {
                if (!done.await(5, TimeUnit.SECONDS)) action.run();
            } catch (InterruptedException ignored) {
            }
        } else {
            App.main.post(action);
        }
    }

    // ---------------------------------------------------------------- apps & web
    static final class AppEntry {
        String label, pkg;
        Intent launch;
    }

    List<AppEntry> launchableApps() {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<AppEntry> out = new ArrayList<>();
        for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            AppEntry e = new AppEntry();
            e.label = String.valueOf(ri.loadLabel(pm));
            e.pkg = ri.activityInfo.packageName;
            e.launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            out.add(e);
        }
        return out;
    }

    private Result openApp(String name) {
        String q = name.trim().toLowerCase(Locale.ROOT);
        if (q.equals("settings") || q.equals("настройки")) {
            final Intent i = new Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            showTapThen(new Runnable() { public void run() { ctx.startActivity(i); } });
            return Result.ok("Opened Settings");
        }
        AppEntry best = null;
        int bestScore = Integer.MAX_VALUE;
        for (AppEntry e : launchableApps()) {
            String l = e.label.toLowerCase(Locale.ROOT);
            int score;
            if (l.equals(q)) score = 0;
            else if (l.startsWith(q)) score = 1;
            else if (l.contains(q)) score = 2;
            else if (e.pkg.toLowerCase(Locale.ROOT).contains(q.replace(" ", ""))) score = 3;
            else {
                int d = distance(l, q);
                score = d <= Math.max(1, q.length() / 4) ? 4 + d : Integer.MAX_VALUE;
            }
            if (score < bestScore) { bestScore = score; best = e; }
        }
        if (best == null) return Result.err("No app called \"" + name + "\" is installed.");
        final AppEntry app = best;
        status("📱 " + app.label);
        showTapThen(new Runnable() { public void run() { ctx.startActivity(app.launch); } });
        return Result.ok("Opened " + app.label);
    }

    static int distance(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }

    static String normalizeUrl(String u) {
        u = u.trim();
        if (!u.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) u = "https://" + u;
        return u;
    }

    private Result openUrl(final String url, String verb) {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) return Result.err("Only web addresses (http/https) can be opened.");
        status("🌐 " + uri.getHost());
        final Intent i = new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        showTapThen(new Runnable() { public void run() { ctx.startActivity(i); } });
        return Result.ok(verb + url + " in the browser");
    }

    static String httpGet(String url, int maxBytes) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AndreyCompanion/1.0");
        c.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag() + ",en;q=0.8");
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) throw new Exception("HTTP " + code);
        byte[] buf = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int n;
        while ((n = in.read(buf)) > 0 && out.size() < maxBytes) out.write(buf, 0, n);
        in.close();
        if (code >= 400) throw new Exception("HTTP " + code);
        String charset = "UTF-8";
        String ct = c.getContentType();
        if (ct != null) {
            Matcher m = Pattern.compile("charset=([\\w-]+)").matcher(ct);
            if (m.find()) charset = m.group(1);
        }
        return new String(out.toByteArray(), charset);
    }

    private Result weather(String place) throws Exception {
        status("☁️ " + place);
        JSONObject geo = new JSONObject(httpGet("https://geocoding-api.open-meteo.com/v1/search?count=1&language="
                + (App.russian() ? "ru" : "en") + "&name=" + URLEncoder.encode(place, "UTF-8"), 200000));
        JSONArray res = geo.optJSONArray("results");
        if (res == null || res.length() == 0) return Result.err("Couldn't find a place called " + place);
        JSONObject g = res.getJSONObject(0);
        String url = "https://api.open-meteo.com/v1/forecast?latitude=" + g.getDouble("latitude") + "&longitude=" + g.getDouble("longitude")
                + "&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=3";
        JSONObject w = new JSONObject(httpGet(url, 200000));
        JSONObject cur = w.getJSONObject("current");
        JSONObject out = new JSONObject();
        out.put("place", g.optString("name") + ", " + g.optString("country"));
        out.put("now", new JSONObject().put("temperature_c", cur.opt("temperature_2m")).put("feels_like_c", cur.opt("apparent_temperature"))
                .put("humidity_percent", cur.opt("relative_humidity_2m")).put("wind_kmh", cur.opt("wind_speed_10m"))
                .put("precipitation_mm", cur.opt("precipitation")).put("sky", wmo(cur.optInt("weather_code"))));
        JSONObject d = w.getJSONObject("daily");
        JSONArray days = new JSONArray();
        for (int i = 0; i < d.getJSONArray("time").length(); i++) {
            days.put(new JSONObject().put("date", d.getJSONArray("time").getString(i))
                    .put("sky", wmo(d.getJSONArray("weather_code").optInt(i)))
                    .put("min_c", d.getJSONArray("temperature_2m_min").opt(i)).put("max_c", d.getJSONArray("temperature_2m_max").opt(i))
                    .put("rain_chance_percent", d.getJSONArray("precipitation_probability_max").opt(i)));
        }
        out.put("next_days", days);
        return Result.ok(out.toString());
    }

    static String wmo(int code) {
        if (code == 0) return "clear";
        if (code <= 2) return "partly cloudy";
        if (code == 3) return "overcast";
        if (code == 45 || code == 48) return "fog";
        if (code >= 51 && code <= 57) return "drizzle";
        if (code >= 61 && code <= 67) return "rain";
        if (code >= 71 && code <= 77) return "snow";
        if (code >= 80 && code <= 82) return "rain showers";
        if (code == 85 || code == 86) return "snow showers";
        if (code >= 95) return "thunderstorm";
        return "code " + code;
    }

    private Result webSearch(String q) throws Exception {
        status("🔎 " + q);
        String html = httpGet("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(q, "UTF-8"), 600000);
        Matcher m = Pattern.compile("<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?(?:class=\"result__snippet\"[^>]*>(.*?)</a>)?",
                Pattern.DOTALL).matcher(html);
        JSONArray out = new JSONArray();
        while (m.find() && out.length() < 6) {
            String link = Office.unesc(m.group(1));
            Matcher u = Pattern.compile("uddg=([^&]+)").matcher(link);
            if (u.find()) link = java.net.URLDecoder.decode(u.group(1), "UTF-8");
            out.put(new JSONObject().put("title", strip(m.group(2))).put("url", link).put("snippet", m.group(3) == null ? "" : strip(m.group(3))));
        }
        if (out.length() == 0) return Result.err("No results (the search site may be busy). You can use show_search_in_browser instead.");
        return Result.ok(out.toString());
    }

    private Result readPage(String url) throws Exception {
        status("📖 " + Uri.parse(url).getHost());
        String html = httpGet(url, 2_000_000);
        String text = html.replaceAll("(?is)<(script|style|noscript|svg)[^>]*>.*?</\\1>", " ")
                .replaceAll("(?i)<br\\s*/?>|</p>|</div>|</h[1-6]>|</li>|</tr>", "\n");
        text = strip(text).replaceAll("[ \\t]+", " ").replaceAll("\\n\\s*\\n+", "\n\n").trim();
        if (text.length() > 40000) text = text.substring(0, 40000) + "\n[page cut off here: it is longer]";
        return Result.ok(text);
    }

    static String strip(String html) {
        return Office.unesc(html.replaceAll("<[^>]+>", "")).trim();
    }

    // ---------------------------------------------------------------- clock things
    private Result timer(int seconds, String label) {
        final Intent i = new Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!label.isEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        if (i.resolveActivity(ctx.getPackageManager()) == null) return Result.err("There's no clock app that takes timers.");
        App.main.post(new Runnable() { public void run() { ctx.startActivity(i); } });
        return Result.ok("Timer set for " + seconds + " seconds");
    }

    private Result alarm(int h, int m, String label) {
        if (h < 0 || h > 23 || m < 0 || m > 59) return Result.err("Time must be 00:00-23:59");
        final Intent i = new Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!label.isEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        if (i.resolveActivity(ctx.getPackageManager()) == null) return Result.err("There's no clock app that takes alarms.");
        App.main.post(new Runnable() { public void run() { ctx.startActivity(i); } });
        return Result.ok(String.format(Locale.US, "Alarm set for %02d:%02d", h, m));
    }

    private Result remind(JSONObject in) throws Exception {
        long when;
        if (in.has("in_minutes")) when = System.currentTimeMillis() + (long) (in.getDouble("in_minutes") * 60000);
        else if (in.has("at")) {
            Matcher m = Pattern.compile("(\\d{1,2})[:.](\\d{2})").matcher(in.getString("at"));
            if (!m.find()) return Result.err("'at' should look like 18:30");
            Calendar c = Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY, Integer.parseInt(m.group(1)));
            c.set(Calendar.MINUTE, Integer.parseInt(m.group(2)));
            c.set(Calendar.SECOND, 0);
            if (c.getTimeInMillis() <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_MONTH, 1);
            when = c.getTimeInMillis();
        } else return Result.err("Give in_minutes or at");
        String text = in.getString("text");
        int id = (int) (SystemClock.elapsedRealtime() % 100000);
        Intent i = new Intent(ctx, ReminderReceiver.class).putExtra("text", text).putExtra("id", id);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        return Result.ok("Reminder set for " + new SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(new Date(when)) + ": " + text);
    }

    private Result focus(String action, int minutes) {
        switch (action) {
            case "start":
                Focus.start(ctx, minutes > 0 ? minutes : App.prefs(ctx).focusMinutes());
                return Result.ok("Focus timer started for " + (minutes > 0 ? minutes : App.prefs(ctx).focusMinutes()) + " minutes");
            case "stop":
                Focus.stop(ctx);
                return Result.ok("Focus timer stopped");
            default:
                return Result.ok(Focus.describe(ctx));
        }
    }

    // ---------------------------------------------------------------- notes, clipboard, media
    private Result notes(String action, String text) throws Exception {
        java.io.File f = new java.io.File(ctx.getFilesDir(), "notes.json");
        JSONArray notes = f.exists() ? new JSONArray(new String(Office.readAll(new java.io.FileInputStream(f)), StandardCharsets.UTF_8)) : new JSONArray();
        switch (action) {
            case "add":
                if (text.trim().isEmpty()) return Result.err("Nothing to add");
                notes.put(new JSONObject().put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date())).put("text", text.trim()));
                break;
            case "clear":
                notes = new JSONArray();
                break;
            default:
                return Result.ok(notes.length() == 0 ? "No notes yet." : notes.toString());
        }
        try (OutputStream o = new java.io.FileOutputStream(f)) {
            o.write(notes.toString().getBytes(StandardCharsets.UTF_8));
        }
        return Result.ok(action.equals("add") ? "Note saved (" + notes.length() + " notes)" : "Notes cleared");
    }

    private Result clipboard(final String action, final String text) throws Exception {
        final String[] out = new String[1];
        final CountDownLatch done = new CountDownLatch(1);
        App.main.post(new Runnable() {
            public void run() {
                try {
                    ClipboardManager cm = ctx.getSystemService(ClipboardManager.class);
                    if (action.equals("write")) {
                        cm.setPrimaryClip(ClipData.newPlainText("Andrey", text));
                        out[0] = "Copied to the clipboard";
                    } else {
                        ClipData cd = cm.getPrimaryClip();
                        out[0] = cd == null || cd.getItemCount() == 0 ? "" : String.valueOf(cd.getItemAt(0).coerceToText(ctx));
                    }
                } catch (Exception e) {
                    out[0] = null;
                } finally {
                    done.countDown();
                }
            }
        });
        done.await(5, TimeUnit.SECONDS);
        if (out[0] == null) return Result.err("The clipboard isn't available right now.");
        if (action.equals("read") && out[0].isEmpty()) return Result.ok("The clipboard is empty (or Android only lets the app read it while the chat is open).");
        return Result.ok(out[0]);
    }

    private Result media(String action, int percent) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        int key = 0;
        switch (action) {
            case "play_pause": key = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; break;
            case "next": key = KeyEvent.KEYCODE_MEDIA_NEXT; break;
            case "previous": key = KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;
            case "volume_up": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); break;
            case "volume_down": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); break;
            case "mute": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); break;
            case "unmute": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI); break;
            case "set_volume": {
                if (percent < 0 || percent > 100) return Result.err("percent must be 0-100");
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(max * percent / 100f), AudioManager.FLAG_SHOW_UI);
                break;
            }
            default: return Result.err("Unknown action");
        }
        if (key != 0) {
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
        }
        int vol = am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return Result.ok("Done (" + action + "), volume now " + vol + "%");
    }

    // ---------------------------------------------------------------- files
    private String uniqueName(String name) {
        if (!FileStore.exists(ctx, name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot), ext = dot < 0 ? "" : name.substring(dot);
        for (int k = 2; k < 100; k++) {
            String n = base + " (" + k + ")" + ext;
            if (!FileStore.exists(ctx, n)) return n;
        }
        return base + " " + System.currentTimeMillis() + ext;
    }

    private Result saveAndShow(String name, byte[] data, boolean open) throws Exception {
        final String n = uniqueName(FileStore.safeName(name));
        final Uri uri = FileStore.save(ctx, n, data);
        FileRef f = new FileRef();
        f.name = n;
        f.uri = uri;
        f.data = data;
        files.add(f);
        if (listener != null) listener.fileMade(n, uri);
        if (open) {
            App.main.postDelayed(new Runnable() {
                public void run() {
                    try {
                        FileStore.open(ctx, uri, n);
                    } catch (Exception ignored) {
                    }
                }
            }, 600);
        }
        return Result.ok(new JSONObject().put("saved_as", "Documents/" + FileStore.FOLDER + "/" + n)
                .put("note", "The file is shown to the user as a link and opened.").toString());
    }

    private Result makeFile(JSONObject in) throws Exception {
        String name = FileStore.safeName(in.getString("name"));
        String ext = Office.ext(name);
        String title = in.optString("title", name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name);
        String content = in.optString("content", "");
        byte[] data;
        status("📄 " + name);
        switch (ext) {
            case "docx":
                data = Office.docx(title, content);
                break;
            case "xlsx": {
                List<String> names = new ArrayList<>();
                List<List<List<String>>> sheets = new ArrayList<>();
                JSONArray sh = in.optJSONArray("sheets");
                if (sh != null) {
                    for (int i = 0; i < sh.length(); i++) {
                        JSONObject s = sh.getJSONObject(i);
                        names.add(s.optString("name", ""));
                        sheets.add(rows(s.getJSONArray("rows")));
                    }
                } else if (!content.isEmpty()) {
                    List<List<String>> rows = new ArrayList<>();
                    for (String line : content.split("\n")) {
                        List<String> r = new ArrayList<>();
                        for (String cell : line.split(line.contains("\t") ? "\t" : ",", -1)) r.add(cell.trim());
                        rows.add(r);
                    }
                    names.add("Sheet1");
                    sheets.add(rows);
                } else return Result.err("For .xlsx give sheets (rows of cells)");
                data = Office.xlsx(names, sheets);
                break;
            }
            case "pptx": {
                List<Office.Slide> slides = new ArrayList<>();
                JSONArray sl = in.optJSONArray("slides");
                if (sl == null || sl.length() == 0) return Result.err("For .pptx give slides (title, bullets, notes)");
                for (int i = 0; i < sl.length(); i++) {
                    JSONObject s = sl.getJSONObject(i);
                    Office.Slide o = new Office.Slide();
                    o.title = s.optString("title");
                    o.notes = s.optString("notes", "");
                    JSONArray b = s.optJSONArray("bullets");
                    if (b != null) for (int k = 0; k < b.length(); k++) o.bullets.add(b.getString(k));
                    slides.add(o);
                }
                data = Office.pptx(title, slides);
                break;
            }
            case "pdf":
                data = FileStore.pdf(title, content);
                break;
            case "txt": case "md": case "csv": case "html": case "htm": case "json": case "xml": case "tsv":
                data = content.getBytes(StandardCharsets.UTF_8);
                break;
            default:
                return Result.err("I can make .docx .xlsx .pptx .pdf .txt .md .csv .html .json files");
        }
        return saveAndShow(name, data, true);
    }

    private static List<List<String>> rows(JSONArray r) throws JSONException {
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < r.length(); i++) {
            JSONArray row = r.optJSONArray(i);
            List<String> cells = new ArrayList<>();
            if (row != null) for (int k = 0; k < row.length(); k++) cells.add(row.isNull(k) ? "" : String.valueOf(row.get(k)));
            out.add(cells);
        }
        return out;
    }

    FileRef findFile(String name) {
        String q = name.trim().toLowerCase(Locale.ROOT);
        for (int i = files.size() - 1; i >= 0; i--) if (files.get(i).name.toLowerCase(Locale.ROOT).equals(q)) return files.get(i);
        for (int i = files.size() - 1; i >= 0; i--) if (files.get(i).name.toLowerCase(Locale.ROOT).contains(q)) return files.get(i);
        return null;
    }

    void addAttachment(Attachment a) {
        if (a.uri == null || a.data == null) return;
        FileRef f = new FileRef();
        f.name = a.name;
        f.uri = a.uri;
        f.data = a.data;
        f.original = true;
        files.add(f);
    }

    private Result editFile(JSONObject in) throws Exception {
        FileRef f = findFile(in.getString("file"));
        if (f == null) return Result.err("There's no file called \"" + in.getString("file") + "\" in this chat. Ask the user to attach it.");
        String ext = Office.ext(f.name);
        if (ext.equals("pdf") || f.data == null) return Result.err("I can't edit " + ext + " files. I can make a new one instead.");
        JSONArray ea = in.getJSONArray("edits");
        List<Office.Edit> edits = new ArrayList<>();
        for (int i = 0; i < ea.length(); i++) {
            JSONObject e = ea.getJSONObject(i);
            Office.Edit o = new Office.Edit();
            o.op = e.getString("op");
            o.find = e.has("find") ? e.getString("find") : null;
            o.replace = e.has("replace") ? e.getString("replace") : null;
            o.text = e.has("text") ? e.getString("text") : null;
            o.sheet = e.has("sheet") ? e.getString("sheet") : null;
            o.cell = e.has("cell") ? e.getString("cell") : null;
            o.value = e.has("value") ? String.valueOf(e.get("value")) : null;
            o.all = e.optBoolean("all", true);
            if (o.op.equals("set_cell") && (o.cell == null || o.value == null)) return Result.err("set_cell needs cell and value");
            if ((o.op.equals("replace") || o.op.equals("delete")) && (o.find == null || o.find.isEmpty())) return Result.err(o.op + " needs find");
            edits.add(o);
        }
        Office.EditResult r = Office.edit(f.name, f.data, edits);
        boolean inPlace = in.optBoolean("in_place", false);
        if (inPlace) {
            if (ui == null || !ui.confirm(App.say("Change the original?", "Изменить оригинал?"),
                    App.say("Andrey wants to change \"" + f.name + "\" itself. A backup copy goes to Documents/Andrey Files first.",
                            "Андрей хочет изменить сам файл «" + f.name + "». Сначала резервная копия сохранится в Documents/Andrey Files."))) {
                return Result.err("The user said no to changing the original. Save a copy instead (in_place false).");
            }
            int dot = f.name.lastIndexOf('.');
            String backup = (dot < 0 ? f.name : f.name.substring(0, dot)) + " (backup)" + (dot < 0 ? "" : f.name.substring(dot));
            FileStore.save(ctx, uniqueName(backup), f.data);
            try (OutputStream o = ctx.getContentResolver().openOutputStream(f.uri, "wt")) {
                if (o == null) throw new Exception("no access");
                o.write(r.data);
            } catch (Exception e) {
                return Result.err("Android didn't allow writing to the original (" + e.getMessage() + "). The backup was saved; save a copy instead.");
            }
            f.data = r.data;
            return Result.ok(new JSONObject().put("changed", f.name).put("backup", backup).put("notes", new JSONArray(r.notes)).toString());
        }
        String name = Office.editedName(f.name, new java.util.function.Predicate<String>() {
            public boolean test(String n) { return FileStore.exists(ctx, n); }
        });
        Result saved = saveAndShow(name, r.data, true);
        if (!saved.error) saved.text = new JSONObject(saved.text).put("changes", new JSONArray(r.notes)).put("original_untouched", true).toString();
        return saved;
    }

    private Result openFile(String name) {
        final FileRef f = findFile(name);
        if (f == null) return Result.err("No file called " + name + " in this chat");
        App.main.post(new Runnable() { public void run() { FileStore.open(ctx, f.uri, f.name); } });
        return Result.ok("Opened " + f.name);
    }

    private Result askForFile(String reason) throws Exception {
        if (ui == null) return Result.err("The chat isn't open, so I can't show the file picker.");
        status("📎 " + reason);
        Uri uri = ui.pickFile();
        if (uri == null) return Result.err("The user didn't pick a file.");
        Attachment a = Attachment.read(ctx, uri);
        addAttachment(a);
        Result r = Result.ok("");
        switch (a.kind) {
            case TEXT:
            case OFFICE:
                r.text = "File \"" + a.name + "\":\n" + a.text + (a.truncated ? "\n[the file is longer; only the first part is shown]" : "");
                break;
            case IMAGE:
                r.text = "Picture \"" + a.name + "\"";
                r.blocks = new JSONArray().put(new JSONObject().put("type", "image").put("source", new JSONObject()
                        .put("type", "base64").put("media_type", "image/jpeg").put("data", a.jpegBase64)));
                break;
            case PDF: {
                r.text = "PDF \"" + a.name + "\" (" + a.pdfPages.size() + " page pictures)";
                JSONArray b = new JSONArray();
                for (String p : a.pdfPages) b.put(new JSONObject().put("type", "image").put("source", new JSONObject()
                        .put("type", "base64").put("media_type", "image/jpeg").put("data", p)));
                r.blocks = b;
                break;
            }
            default:
                r.text = "\"" + a.name + "\" is a " + a.mime + " file I can't read.";
        }
        return r;
    }
}
