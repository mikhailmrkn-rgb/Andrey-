package app.andrey.companion;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Process;

import java.util.Locale;

/** The focus timer (focus -> break -> off) and spotting distracting apps. */
final class Focus {
    static final String OFF = "off", FOCUS = "focus", BREAK = "break";

    private Focus() {}

    static String state(Context c) {
        return App.prefs(c).p.getString("focus_state", OFF);
    }

    static long endsAt(Context c) {
        return App.prefs(c).p.getLong("focus_end", 0);
    }

    static void start(Context c, int minutes) {
        App.prefs(c).edit().putString("focus_state", FOCUS).putLong("focus_end", System.currentTimeMillis() + minutes * 60_000L)
                .putLong("focus_start", System.currentTimeMillis()).putInt("focus_len", minutes).apply();
        OverlayService.ensure(c);
        notifyService();
    }

    private static void notifyService() {
        App.main.post(new Runnable() {
            public void run() {
                if (OverlayService.instance != null) OverlayService.instance.focusChanged();
            }
        });
    }

    static void stop(Context c) {
        Prefs p = App.prefs(c);
        if (FOCUS.equals(state(c))) {
            double mins = (System.currentTimeMillis() - p.p.getLong("focus_start", System.currentTimeMillis())) / 60000.0;
            if (mins > 0.5) p.addStat("focus_minutes", Math.floor(mins));
        }
        p.edit().putString("focus_state", OFF).apply();
        notifyService();
    }

    static String clock(long ms) {
        long s = Math.max(0, (ms + 999) / 1000);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    static String describe(Context c) {
        String st = state(c);
        long left = endsAt(c) - System.currentTimeMillis();
        org.json.JSONObject today = App.prefs(c).stats(Prefs.today());
        String stats = " Today: " + (int) today.optDouble("focus_minutes", 0) + " focus minutes, " + (int) today.optDouble("sessions", 0)
                + " sessions, " + (int) today.optDouble("pushes", 0) + " distractions pushed away.";
        if (FOCUS.equals(st)) return "Focus running, " + clock(left) + " left." + stats;
        if (BREAK.equals(st)) return "On a break, " + clock(left) + " left." + stats;
        return "The focus timer is off." + stats;
    }

    // ------------------------------------------------------------ usage access
    static boolean hasUsageAccess(Context c) {
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        int mode = Build.VERSION.SDK_INT >= 29
                ? ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName())
                : ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    static Intent usageAccessSettings() {
        return new Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static String lastForeground;

    /** The app in front right now (needs usage access), or null if unknown. */
    static String foreground(Context c) {
        if (!hasUsageAccess(c)) return null;
        UsageStatsManager um = c.getSystemService(UsageStatsManager.class);
        long now = System.currentTimeMillis();
        UsageEvents ev = um.queryEvents(now - 120_000, now);
        UsageEvents.Event e = new UsageEvents.Event();
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            if (e.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND) lastForeground = e.getPackageName();
        }
        return lastForeground;
    }

    static boolean isGame(Context c, String pkg) {
        if (pkg == null) return false;
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(pkg, 0);
            return ai.category == ApplicationInfo.CATEGORY_GAME || (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
        } catch (Exception e) {
            return false;
        }
    }
}
