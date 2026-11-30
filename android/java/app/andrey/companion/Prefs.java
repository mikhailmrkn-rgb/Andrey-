package app.andrey.companion;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** All settings and the daily focus stats. */
final class Prefs {
    static final String[] DEFAULT_DISTRACTIONS = {
            "com.google.android.youtube", "com.instagram.android", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
            "com.reddit.frontpage", "com.twitter.android", "com.facebook.katana", "com.snapchat.android",
            "com.netflix.mediaclient", "tv.twitch.android.app", "com.vkontakte.android", "com.pinterest"
    };
    static final String[] MODELS = {"claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5"};
    static final String[] MODEL_NAMES = {"Claude Opus 5.5 (best)", "Claude Sonnet 5.5 (faster)", "Claude Haiku 5.5 (fastest, cheapest)"};

    final SharedPreferences p;

    Prefs(Context c) {
        p = c.getSharedPreferences("andrey", Context.MODE_PRIVATE);
    }

    /** "phone" (Qwen3.5 on the phone, the default), "claude" or "server" (llama-server on a PC). */
    String provider() { return p.getString("provider", "phone"); }
    String model() { return p.getString("model", MODELS[0]); }
    boolean webSearch() { return p.getBoolean("web_search", true); }
    String serverUrl() { return p.getString("server_url", ""); }
    String serverModel() { return p.getString("server_model", ""); }
    int sizeDp() { return p.getInt("size_dp", 150); }
    int napMinutes() { return p.getInt("nap_minutes", 3); }
    boolean showActions() { return p.getBoolean("show_actions", true); }
    String pronouns() { return p.getString("pronouns", ""); }              // "", "he", "she", "they"
    int focusMinutes() { return p.getInt("focus_minutes", 25); }
    int breakMinutes() { return p.getInt("break_minutes", 5); }
    boolean pushAway() { return p.getBoolean("push_away", true); }
    boolean chime() { return p.getBoolean("chime", true); }
    boolean hideFullscreen() { return p.getBoolean("hide_fullscreen", true); }
    boolean overlayWanted() { return p.getBoolean("overlay_on", false); }

    Set<String> distractions() {
        String s = p.getString("distractions", null);
        if (s == null) return new LinkedHashSet<>(Arrays.asList(DEFAULT_DISTRACTIONS));
        Set<String> out = new LinkedHashSet<>();
        for (String line : s.split("[\\s,;]+")) if (!line.trim().isEmpty()) out.add(line.trim());
        return out;
    }

    void setDistractions(Set<String> pkgs) {
        StringBuilder b = new StringBuilder();
        for (String x : pkgs) b.append(x).append('\n');
        p.edit().putString("distractions", b.toString().trim()).apply();
    }

    SharedPreferences.Editor edit() {
        return p.edit();
    }

    // ------------------------------------------------------------- daily stats
    static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    JSONObject stats(String day) {
        try {
            return new JSONObject(p.getString("stats_" + day, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    void addStat(String key, double amount) {
        String day = today();
        JSONObject s = stats(day);
        try {
            s.put(key, s.optDouble(key, 0) + amount);
        } catch (Exception ignored) {
        }
        p.edit().putString("stats_" + day, s.toString()).apply();
    }
}
