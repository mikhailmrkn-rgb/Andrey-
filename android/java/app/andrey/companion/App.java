package app.andrey.companion;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.Locale;

public final class App extends Application {
    static final String CH_ANDREY = "andrey";
    static final String CH_ALERTS = "alerts";
    private static Prefs prefs;
    static final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel a = new NotificationChannel(CH_ANDREY, getString(R.string.channel_andrey), NotificationManager.IMPORTANCE_LOW);
        a.setShowBadge(false);
        nm.createNotificationChannel(a);
        NotificationChannel b = new NotificationChannel(CH_ALERTS, getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_HIGH);
        nm.createNotificationChannel(b);
    }

    static synchronized Prefs prefs(Context c) {
        if (prefs == null) prefs = new Prefs(c.getApplicationContext());
        return prefs;
    }

    static boolean russian() {
        return "ru".equals(Locale.getDefault().getLanguage());
    }

    /** Pick the English or Russian line for short speech bubbles. */
    static String say(String en, String ru) {
        return russian() ? ru : en;
    }
}
