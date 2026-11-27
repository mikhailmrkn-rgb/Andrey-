package app.andrey.companion;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.net.HttpURLConnection;
import java.net.URL;

import app.andrey.core.Keys;

/** Pasting, saving and checking the Claude API key. */
final class KeySetup {
    interface Done {
        void done();
    }

    private KeySetup() {}

    static String clipboardText(Context c) {
        try {
            ClipboardManager cm = c.getSystemService(ClipboardManager.class);
            ClipData cd = cm == null ? null : cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return "";
            CharSequence t = cd.getItemAt(0).coerceToText(c);
            return t == null ? "" : t.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** "📋 Paste API key": take the key from the clipboard, save it, check it. */
    static void pasteFromClipboard(Activity a, Done done) {
        String key = Keys.find(clipboardText(a));
        if (key == null) {
            Toast.makeText(a, R.string.no_key_in_clipboard, Toast.LENGTH_LONG).show();
            return;
        }
        save(a, key, done);
    }

    /** Save a key found in text the user typed or pasted. Returns false if there was no key in it. */
    static boolean saveIfKey(Activity a, String text, Done done) {
        String key = Keys.find(text);
        if (key == null) return false;
        save(a, key, done);
        return true;
    }

    static void save(final Activity a, final String key, final Done done) {
        try {
            Secret.saveApiKey(a, key);
        } catch (Exception e) {
            Toast.makeText(a, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        Prefs p = App.prefs(a);
        p.edit().putString("provider", "claude").putString("key_hint", Keys.mask(key)).putString("key_status", "checking").apply();
        Toast.makeText(a, R.string.key_saved_checking, Toast.LENGTH_SHORT).show();
        if (done != null) done.done();
        new Thread(new Runnable() {
            public void run() {
                final String status = check(key);
                App.prefs(a).edit().putString("key_status", status).apply();
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        int msg = status.equals("ok") ? R.string.key_works : status.equals("bad") ? R.string.key_bad : R.string.key_unchecked;
                        Toast.makeText(a, msg, Toast.LENGTH_LONG).show();
                        if (done != null) done.done();
                    }
                });
            }
        }).start();
    }

    /** Ask the Models API (free, no tokens used) whether the key works: "ok", "bad" or "unknown". */
    static String check(String key) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.anthropic.com/v1/models?limit=1").openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestProperty("x-api-key", key);
            c.setRequestProperty("anthropic-version", "2026-10-21");
            int code = c.getResponseCode();
            c.disconnect();
            if (code == 200) return "ok";
            if (code == 401 || code == 403) return "bad";
            return "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** One line about the saved key, for Settings and the chat. */
    static String status(Context c) {
        if (!Secret.hasApiKey(c)) return c.getString(R.string.key_status_none);
        Prefs p = App.prefs(c);
        String hint = p.p.getString("key_hint", "sk-ant-…");
        switch (p.p.getString("key_status", "unknown")) {
            case "ok": return c.getString(R.string.key_status_ok, hint);
            case "bad": return c.getString(R.string.key_status_bad, hint);
            default: return c.getString(R.string.key_status_saved, hint);
        }
    }

    static boolean needed(Context c) {
        return App.prefs(c).provider().equals("claude") && !Secret.hasApiKey(c);
    }

    static void openConsole(Context c) {
        c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://console.anthropic.com/settings/keys")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
