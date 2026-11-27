package app.andrey.companion;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Shows a reminder Andrey was asked to set. */
public final class ReminderReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String text = i.getStringExtra("text");
        int id = i.getIntExtra("id", 7);
        PendingIntent open = PendingIntent.getActivity(c, id, new Intent(c, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, App.CH_ALERTS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(c.getString(R.string.reminder_title))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build();
        c.getSystemService(NotificationManager.class).notify(1000 + id, n);
        if (OverlayService.instance != null) {
            OverlayService.instance.wakeUp();
            OverlayService.instance.say("⏰ " + text, 8000);
        }
    }
}
