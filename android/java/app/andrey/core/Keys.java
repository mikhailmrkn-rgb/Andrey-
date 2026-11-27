package app.andrey.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Spotting a Claude API key in pasted text (so it gets saved, never sent to the AI). */
public final class Keys {
    private static final Pattern KEY = Pattern.compile("sk-ant-[A-Za-z0-9_\\-]{20,}");

    private Keys() {}

    /** The first Claude API key in the text, or null. Copes with quotes and stray line breaks. */
    public static String find(String text) {
        if (text == null) return null;
        Matcher m = KEY.matcher(text);
        if (!m.find()) return null;
        StringBuilder key = new StringBuilder(m.group());
        // a key wrapped onto the next line(s) when it was copied: full keys are about 108 characters
        Matcher more = CONTINUATION.matcher(text);
        int at = m.end();
        while (key.length() < FULL_LENGTH && more.find(at) && more.start() == at) {
            key.append(more.group(1));
            at = more.end();
        }
        return key.toString();
    }

    private static final int FULL_LENGTH = 100;
    private static final Pattern CONTINUATION = Pattern.compile("[ \\t]*\\r?\\n[ \\t]*([A-Za-z0-9_\\-]+)");

    /** "sk-ant-…wxyz": safe to show on screen. */
    public static String mask(String key) {
        if (key == null || key.length() < 12) return "sk-ant-…";
        return "sk-ant-…" + key.substring(key.length() - 4);
    }
}
