package app.andrey.companion;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small helpers for building screens in code (light and dark). */
final class Ui {
    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static boolean dark(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    static int bg(Context c) { return dark(c) ? 0xFF15181D : 0xFFF6F7F9; }
    static int panel(Context c) { return dark(c) ? 0xFF1F232A : 0xFFFFFFFF; }
    static int text(Context c) { return dark(c) ? 0xFFE8EAED : 0xFF1C1F24; }
    static int sub(Context c) { return dark(c) ? 0xFF9AA3AE : 0xFF66707C; }
    static int accent(Context c) { return dark(c) ? 0xFF6FCF97 : 0xFF1E7A4C; }
    static int userBubble(Context c) { return dark(c) ? 0xFF24563C : 0xFFDDF2E6; }
    static int botBubble(Context c) { return dark(c) ? 0xFF2A2F37 : 0xFFF0F2F5; }
    static int line(Context c) { return dark(c) ? 0xFF2E333B : 0xFFE3E6EA; }

    static GradientDrawable round(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    static GradientDrawable roundTop(int color, float r) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        return d;
    }

    static TextView label(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    /** A rounded button with a ripple. */
    static TextView button(Context c, String s, int fill, int textColor, View.OnClickListener l) {
        TextView b = label(c, s, 15, textColor, true);
        b.setGravity(Gravity.CENTER);
        int p = dp(c, 12);
        b.setPadding(p + dp(c, 4), p, p + dp(c, 4), p);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), round(fill, dp(c, 14)), null));
        b.setOnClickListener(l);
        b.setClickable(true);
        return b;
    }

    /** Light Markdown: **bold**, `code`, # headings, - bullets. */
    static CharSequence markdown(String s) {
        SpannableStringBuilder b = new SpannableStringBuilder();
        String[] lines = s.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            boolean heading = false;
            Matcher h = Pattern.compile("^#{1,6}\\s+(.*)").matcher(line);
            if (h.find()) { line = h.group(1); heading = true; }
            line = line.replaceFirst("^(\\s*)[-*]\\s+", "$1• ");
            int start = b.length();
            inline(b, line);
            if (heading) b.setSpan(new StyleSpan(Typeface.BOLD), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (i < lines.length - 1) b.append('\n');
        }
        return b;
    }

    private static void inline(SpannableStringBuilder b, String s) {
        Matcher m = Pattern.compile("\\*\\*(.+?)\\*\\*|`([^`]+)`").matcher(s);
        int at = 0;
        while (m.find()) {
            b.append(s, at, m.start());
            int st = b.length();
            if (m.group(1) != null) {
                b.append(m.group(1));
                b.setSpan(new StyleSpan(Typeface.BOLD), st, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                b.append(m.group(2));
                b.setSpan(new TypefaceSpan("monospace"), st, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            at = m.end();
        }
        b.append(s.substring(at));
    }

    static int alpha(int color, float a) {
        return Color.argb(Math.round(255 * a), Color.red(color), Color.green(color), Color.blue(color));
    }
}
