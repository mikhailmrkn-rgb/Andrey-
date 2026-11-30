package app.andrey.companion;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.IBinder;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Set;

import app.andrey.core.Ball;
import app.andrey.core.Brain;
import app.andrey.core.World;

/** Andrey living on top of other apps: his window, the ball, the focus clock, speech bubbles and the menu. */
public final class OverlayService extends Service implements Choreographer.FrameCallback {
    static volatile OverlayService instance;
    /** Room for squash and stretch (and the head turning) without resizing the window. */
    private static final float SQUASH_ROOM = 1.16f;
    static final String ACT_HIDE = "hide", ACT_SHOW = "show", ACT_FOCUS = "focus", ACT_STOP_FOCUS = "stop_focus", ACT_QUIT = "quit";

    private WindowManager wm;
    private Sprites sprites;
    final Brain brain = new Brain(System.nanoTime());
    private Ball ball;
    private World world;
    private float scale;
    private boolean overlays, userHidden, fullscreenHidden, gameHidden, sawBars;
    private long lastNs;
    private double t;

    private CharacterView charView;
    private WindowManager.LayoutParams charLp;
    private String charFamily = "";
    /** Where the feet (anchor) sit inside Andrey's window; fixed per pose family so nothing jitters. */
    private float anchorInWinX, anchorInWinY;
    private BallView ballView;
    private WindowManager.LayoutParams ballLp;
    private ClockView clockView;
    private WindowManager.LayoutParams clockLp;
    private BubbleView bubble;
    private WindowManager.LayoutParams bubbleLp;
    private long bubbleUntil;
    private View menu;
    private View detector;

    private Runnable tapAction;
    private long tapDeadline;
    private double lastFocusCheck, lastScold;
    private String focusState = Focus.OFF;
    private int lastNotifiedMinute = -1;

    static void ensure(Context c) {
        start(c, new Intent(c, OverlayService.class));
    }

    static void send(Context c, String action) {
        start(c, new Intent(c, OverlayService.class).setAction(action));
    }

    /** Plain startService while the app is in front (no foreground deadline to miss); the service then promotes itself. */
    private static void start(Context c, Intent i) {
        try {
            c.startService(i);
        } catch (IllegalStateException background) {
            try {
                c.startForegroundService(i);
            } catch (Exception ignored) {
                // started from the background without a visible window: the next app launch starts it
            }
        }
    }

    // ================================================================ lifecycle
    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        startInForeground();
        wm = getSystemService(WindowManager.class);
        sprites = Sprites.get(this);
        brain.napAfterSeconds = App.prefs(this).napMinutes() * 60.0;
        setupWorld();
        if (Settings.canDrawOverlays(this)) addWindows();
        focusChanged();
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void startInForeground() {
        Notification n = notification();
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(1, n);
        } catch (Exception e) {
            try {
                startForeground(1, n);
            } catch (Exception e2) {
                // The phone refused a foreground service; Andrey still runs while his window is on screen.
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACT_QUIT.equals(a)) {
            App.prefs(this).edit().putBoolean("overlay_on", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACT_HIDE.equals(a)) setUserHidden(true);
        if (ACT_SHOW.equals(a)) setUserHidden(false);
        if (ACT_FOCUS.equals(a)) Focus.start(this, App.prefs(this).focusMinutes());
        if (ACT_STOP_FOCUS.equals(a)) Focus.stop(this);
        if (Settings.canDrawOverlays(this) && !overlays) addWindows();
        updateNotification();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Choreographer.getInstance().removeFrameCallback(this);
        removeWindows();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        setupWorld();
        if (brain.y > world.floorY) brain.place(Math.min(brain.x, world.width - 50), world.floorY - 10);
    }

    // ================================================================ geometry
    private void setupWorld() {
        int w, h, navBottom;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics m = wm.getMaximumWindowMetrics();
            Rect b = m.getBounds();
            w = b.width();
            h = b.height();
            navBottom = m.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom;
        } else {
            Display d = wm.getDefaultDisplay();
            Point real = new Point(), app = new Point();
            d.getRealSize(real);
            d.getSize(app);
            w = real.x;
            h = real.y;
            navBottom = Math.max(0, real.y - app.y - statusBarHeight());
        }
        float unit = Ui.dp(this, App.prefs(this).sizeDp());
        if (world == null) world = new World(w, h, h - navBottom, unit);
        world.width = w;
        world.height = h;
        world.floorY = h - navBottom;
        world.unit = unit;
        scale = unit / sprites.height;
        if (ball == null) {
            ball = new Ball(sprites.ball.getWidth() / 2f * scale);
            ball.x = w - ball.r - Ui.dp(this, 12);
            ball.y = world.floorY - ball.r;
        }
        ball.r = sprites.ball.getWidth() / 2f * scale;
        if (brain.y == 0 && brain.x == 0) brain.place(w * 0.3, world.floorY - unit * 2);
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private WindowManager.LayoutParams params(int w, int h, boolean touchable) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        if (!touchable) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0);
        if (Build.VERSION.SDK_INT >= 28) lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        return lp;
    }

    private void addWindows() {
        if (overlays) return;
        try {
            charView = new CharacterView(this);
            charLp = params(10, 10, true);
            wm.addView(charView, charLp);
            ballView = new BallView(this);
            int bs = (int) Math.ceil(ball.r * 2) + 6;
            ballLp = params(bs, bs, true);
            wm.addView(ballView, ballLp);
            // a 1-pixel, invisible, untouchable strip that tells us when another app goes full screen
            detector = new View(this);
            WindowManager.LayoutParams dlp = params(1, WindowManager.LayoutParams.MATCH_PARENT, false);
            dlp.alpha = 0f;
            detector.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    boolean bars = Build.VERSION.SDK_INT >= 30 ? insets.isVisible(WindowInsets.Type.statusBars())
                            : insets.getSystemWindowInsetTop() > 0;
                    if (bars) sawBars = true;
                    // only trust "no status bar" if this window has seen the bar before (some phones never report it)
                    fullscreenHidden = sawBars && !bars && App.prefs(OverlayService.this).hideFullscreen();
                    return insets;
                }
            });
            wm.addView(detector, dlp);
            overlays = true;
        } catch (Exception e) {
            removeWindows();
        }
    }

    private void removeWindows() {
        for (View v : new View[]{charView, ballView, clockView, bubble, menu, detector}) {
            if (v != null && v.isAttachedToWindow()) {
                try {
                    wm.removeView(v);
                } catch (Exception ignored) {
                }
            }
        }
        charView = null;
        ballView = null;
        clockView = null;
        bubble = null;
        menu = null;
        detector = null;
        overlays = false;
    }

    boolean visible() {
        return overlays && !userHidden && !fullscreenHidden && !gameHidden;
    }

    void setUserHidden(boolean h) {
        userHidden = h;
        App.prefs(this).edit().putBoolean("overlay_on", !h).apply();
        updateNotification();
    }

    // ================================================================ the loop
    @Override
    public void doFrame(long ns) {
        if (instance != this) return;
        double dt = lastNs == 0 ? 1 / 60.0 : Math.min(0.05, (ns - lastNs) / 1e9);
        lastNs = ns;
        t += dt;
        try {
            step(dt);
        } catch (Exception e) {
            // never let a drawing hiccup kill the loop
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void step(double dt) {
        if (t - lastFocusCheck > 1.0) {
            lastFocusCheck = t;
            focusTick();
        }
        boolean show = visible();
        brain.hide(!show);
        brain.tick(t, dt, world, ball);
        if (show) ball.step(dt, world);
        for (String e : brain.drainEvents()) onBrainEvent(e);
        if (tapAction != null && System.currentTimeMillis() > tapDeadline) runTap();
        if (!overlays) return;
        layoutCharacter(show);
        layoutBall(show && !brain.ballInSprite);
        layoutClock(show);
        layoutBubble(show);
    }

    private void onBrainEvent(String e) {
        switch (e) {
            case "tap":
                runTap();
                break;
            case "push":
                goHome();
                break;
            case "high_five":
                buzz(30);
                say("✋", 900);
                break;
            case "caught":
                buzz(15);
                break;
            default:
                break;
        }
    }

    private void layoutCharacter(boolean show) {
        if (charView == null) return;
        if (!show || brain.pose == null) {
            if (charView.getVisibility() != View.GONE) charView.setVisibility(View.GONE);
            return;
        }
        if (charView.getVisibility() != View.VISIBLE) charView.setVisibility(View.VISIBLE);
        // One window size per family of poses, with the feet at a fixed point inside it. The window only ever
        // moves with Andrey's feet, and the picture never shifts inside it, so late window moves can't shake him.
        String fam = Sprites.family(brain.pose);
        if (!fam.equals(charFamily)) {
            float[] e = sprites.extents(fam); // left, right, up, down from the feet, in sprite pixels
            float half = Math.max(e[0], e[1]) * scale * SQUASH_ROOM + 6;
            float up = e[2] * scale * SQUASH_ROOM + 6, down = e[3] * scale * SQUASH_ROOM + 6;
            charLp.width = (int) Math.ceil(half * 2);
            charLp.height = (int) Math.ceil(up + down);
            anchorInWinX = charLp.width / 2f;
            anchorInWinY = (float) Math.ceil(up);
            charFamily = fam;
        }
        int x = (int) Math.round(brain.x - anchorInWinX);
        int y = (int) Math.round(brain.y + brain.offsetY - anchorInWinY);
        if (x != charLp.x || y != charLp.y || charView.lastW != charLp.width || charView.lastH != charLp.height) {
            charLp.x = x;
            charLp.y = y;
            charView.lastW = charLp.width;
            charView.lastH = charLp.height;
            wm.updateViewLayout(charView, charLp);
        }
        charView.invalidate();
    }

    private void layoutBall(boolean show) {
        if (ballView == null) return;
        boolean v = show && App.prefs(this).p.getBoolean("ball", true);
        ballView.setVisibility(v ? View.VISIBLE : View.GONE);
        if (!v) return;
        int s = ballLp.width;
        int x = (int) Math.round(ball.x - s / 2.0), y = (int) Math.round(ball.y - s / 2.0);
        if (x != ballLp.x || y != ballLp.y) {
            ballLp.x = x;
            ballLp.y = y;
            wm.updateViewLayout(ballView, ballLp);
        }
        ballView.invalidate();
    }

    // ================================================================ chat, taps and speech
    void chatPanel(int x0, int x1, int top) {
        if (world == null) return;
        if (top < 0) {
            world.removePlatform("chat");
            return;
        }
        boolean fresh = world.platform("chat") == null;
        World.Platform p = world.setPlatform("chat", x0, x1, top);
        if (fresh && visible()) brain.climbOnto(p);
    }

    void setBusy(boolean b) {
        brain.busy = b;
        if (b && !ChatActivity.visible) say("💭", 60000);
        else if (!b && bubble != null && "💭".equals(bubble.text)) bubbleUntil = 0;
    }

    void wakeUp() {
        brain.wakeUp();
    }

    /** Andrey walks a step and taps, then the action runs. */
    void tapThen(Runnable action) {
        if (tapAction != null) runTap();
        tapAction = action;
        tapDeadline = System.currentTimeMillis() + 3500;
        if (!visible() || !brain.grounded) {
            runTap();
            return;
        }
        double dir = brain.x > world.width / 2 ? -1 : 1;
        brain.tapAt(brain.x + dir * world.unit * 0.5);
    }

    private void runTap() {
        Runnable r = tapAction;
        tapAction = null;
        if (r != null) {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        }
    }

    void say(String text, long ms) {
        if (!overlays) return;
        if (bubble == null) {
            bubble = new BubbleView(this);
            bubbleLp = params(10, 10, true);
            try {
                wm.addView(bubble, bubbleLp);
            } catch (Exception e) {
                bubble = null;
                return;
            }
        }
        bubble.setText(text, (int) Math.min(world.width * 0.7f, Ui.dp(this, 260)));
        bubbleLp.width = bubble.w;
        bubbleLp.height = bubble.h;
        bubbleUntil = System.currentTimeMillis() + ms;
        layoutBubble(visible());
        wm.updateViewLayout(bubble, bubbleLp);
    }

    private void layoutBubble(boolean show) {
        if (bubble == null) return;
        boolean v = show && System.currentTimeMillis() < bubbleUntil && brain.pose != null;
        bubble.setVisibility(v ? View.VISIBLE : View.GONE);
        if (!v) return;
        float[] head = sprites.headOffset(brain.pose, brain.frame);
        float headTop = (float) (brain.y + brain.offsetY + head[1] * scale - world.unit * 0.17);
        int x = Math.round((float) brain.x - bubble.w / 2f);
        x = Math.max(4, Math.min(x, (int) world.width - bubble.w - 4));
        int y = Math.round(headTop - bubble.h);
        y = Math.max(Ui.dp(this, 24), y);
        bubble.tailX = (float) brain.x - x;
        if (x != bubbleLp.x || y != bubbleLp.y) {
            bubbleLp.x = x;
            bubbleLp.y = y;
            wm.updateViewLayout(bubble, bubbleLp);
        }
    }

    private void openChat() {
        brain.wakeUp();
        startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void goHome() {
        App.prefs(this).addStat("pushes", 1);
        say(App.say("Back to work! 💪", "За работу! 💪"), 3000);
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
        }
    }

    private void buzz(int ms) {
        try {
            Vibrator v = getSystemService(Vibrator.class);
            if (v != null) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (Exception ignored) {
        }
    }

    // ================================================================ focus timer
    void focusChanged() {
        focusState = Focus.state(this);
        boolean focusing = Focus.FOCUS.equals(focusState);
        brain.focusNap = focusing;
        if (focusing) brain.interacted();
        if (!Focus.OFF.equals(focusState)) showClock();
        else hideClock();
        if (!focusing && brain.mode == Brain.Mode.NAP) brain.wakeUp();
        updateNotification();
    }

    private void focusTick() {
        String st = Focus.state(this);
        if (!st.equals(focusState)) focusChanged();
        if (Focus.OFF.equals(st)) {
            gameHidden = false;
            checkGames();
            return;
        }
        long left = Focus.endsAt(this) - System.currentTimeMillis();
        if (clockView != null) clockView.invalidate();
        int minute = (int) (left / 60000);
        if (minute != lastNotifiedMinute) {
            lastNotifiedMinute = minute;
            updateNotification();
        }
        if (left <= 0) {
            Prefs p = App.prefs(this);
            chime();
            if (Focus.FOCUS.equals(st)) {
                p.addStat("focus_minutes", p.p.getInt("focus_len", p.focusMinutes()));
                p.addStat("sessions", 1);
                p.edit().putString("focus_state", Focus.BREAK).putLong("focus_end", System.currentTimeMillis() + p.breakMinutes() * 60_000L).apply();
                focusChanged();
                brain.wakeUp();
                brain.wave(2.5);
                say(App.say("Time's up! 🎉 Take a " + p.breakMinutes() + "-minute break.", "Время вышло! 🎉 Перерыв " + p.breakMinutes() + " мин."), 6000);
            } else {
                p.edit().putString("focus_state", Focus.OFF).apply();
                focusChanged();
                say(App.say("Break's over! Another round?", "Перерыв окончен! Ещё раунд?"), 5000);
            }
            return;
        }
        if (Focus.FOCUS.equals(st)) watchDistractions();
    }

    private void watchDistractions() {
        String fg = Focus.foreground(this);
        if (fg == null || fg.equals(getPackageName())) return;
        Set<String> bad = App.prefs(this).distractions();
        if (!bad.contains(fg) || t - lastScold < 10) return;
        lastScold = t;
        boolean push = App.prefs(this).pushAway();
        if (!push) App.prefs(this).addStat("warnings", 1);
        if (!visible()) {
            if (push) goHome();
            return;
        }
        brain.scold(world.width / 2, push);
        say(push ? App.say("Hey! It's focus time 😤", "Эй! Сейчас время фокуса 😤")
                : App.say("Psst… that's not focus stuff 👀", "Пс-с… это не по работе 👀"), 3500);
    }

    private void checkGames() {
        if (!App.prefs(this).hideFullscreen() || t - lastScold < 0) return;
        String fg = Focus.foreground(this);
        gameHidden = Focus.isGame(this, fg);
    }

    private void chime() {
        if (!App.prefs(this).chime()) return;
        try {
            Ringtone r = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION));
            if (r != null) r.play();
        } catch (Exception ignored) {
        }
        buzz(120);
    }

    private void showClock() {
        if (!overlays || clockView != null) return;
        clockView = new ClockView(this);
        int w = Ui.dp(this, 92), h = Ui.dp(this, 40);
        clockLp = params(w, h, true);
        try {
            wm.addView(clockView, clockLp);
        } catch (Exception e) {
            clockView = null;
        }
    }

    private void hideClock() {
        if (clockView != null) {
            try {
                wm.removeView(clockView);
            } catch (Exception ignored) {
            }
            clockView = null;
        }
        brain.clockX = Double.NaN;
    }

    private void layoutClock(boolean show) {
        if (clockView == null) return;
        clockView.setVisibility(show ? View.VISIBLE : View.GONE);
        int x = Ui.dp(this, 14), y = (int) world.floorY - clockLp.height - Ui.dp(this, 2);
        brain.clockX = x + clockLp.width;
        if (x != clockLp.x || y != clockLp.y) {
            clockLp.x = x;
            clockLp.y = y;
            wm.updateViewLayout(clockView, clockLp);
        }
    }

    // ================================================================ notification
    private Notification notification() {
        PendingIntent chat = PendingIntent.getActivity(this, 1, new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent home = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        String st = Focus.state(this);
        Notification.Builder b = new Notification.Builder(this, App.CH_ANDREY)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.app_name))
                .setContentIntent(home)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, getString(R.string.chat), chat).build());
        if (Focus.OFF.equals(st)) {
            b.setContentText(getString(userHidden ? R.string.notif_hidden : R.string.notif_here));
            b.addAction(new Notification.Action.Builder(null, getString(R.string.focus_start_short), service(ACT_FOCUS, 3)).build());
        } else {
            b.setContentText(getString(Focus.FOCUS.equals(st) ? R.string.notif_focus : R.string.notif_break));
            b.setUsesChronometer(true).setChronometerCountDown(true).setWhen(Focus.endsAt(this)).setShowWhen(true);
            b.addAction(new Notification.Action.Builder(null, getString(R.string.focus_stop), service(ACT_STOP_FOCUS, 4)).build());
        }
        b.addAction(new Notification.Action.Builder(null, getString(userHidden ? R.string.show : R.string.hide),
                service(userHidden ? ACT_SHOW : ACT_HIDE, 5)).build());
        return b.build();
    }

    private PendingIntent service(String action, int code) {
        return PendingIntent.getService(this, code, new Intent(this, OverlayService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotification() {
        try {
            getSystemService(android.app.NotificationManager.class).notify(1, notification());
        } catch (Exception ignored) {
        }
    }

    // ================================================================ menu
    private void showMenu() {
        hideMenu();
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.round(Ui.panel(this), Ui.dp(this, 16)));
        box.setElevation(Ui.dp(this, 8));
        box.setPadding(Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));
        boolean focusing = !Focus.OFF.equals(Focus.state(this));
        addItem(box, "💬  " + getString(R.string.chat), new Runnable() { public void run() { openChat(); } });
        addItem(box, "⚽  " + getString(R.string.throw_ball), new Runnable() {
            public void run() {
                App.prefs(OverlayService.this).edit().putBoolean("ball", true).apply();
                ball.throwFrom(brain.x, brain.y - world.unit, (brain.x > world.width / 2 ? -1 : 1) * world.unit * 2.4, -world.unit * 3);
            }
        });
        addItem(box, focusing ? "⏹  " + getString(R.string.focus_stop) : "⏱  " + getString(R.string.focus_start, App.prefs(this).focusMinutes()),
                new Runnable() {
                    public void run() {
                        if (!Focus.OFF.equals(Focus.state(OverlayService.this))) Focus.stop(OverlayService.this);
                        else Focus.start(OverlayService.this, App.prefs(OverlayService.this).focusMinutes());
                    }
                });
        addItem(box, "👋  " + getString(R.string.wave), new Runnable() { public void run() { brain.wave(2); } });
        addItem(box, "⚙  " + getString(R.string.settings), new Runnable() {
            public void run() {
                startActivity(new Intent(OverlayService.this, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        });
        addItem(box, "🙈  " + getString(R.string.hide), new Runnable() { public void run() { setUserHidden(true); } });
        box.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_OUTSIDE) hideMenu();
                return false;
            }
        });
        box.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        WindowManager.LayoutParams lp = params(box.getMeasuredWidth(), box.getMeasuredHeight(), true);
        lp.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        lp.x = (int) Math.max(8, Math.min(brain.x - lp.width / 2.0, world.width - lp.width - 8));
        lp.y = (int) Math.max(Ui.dp(this, 30), brain.y - world.unit - lp.height);
        menu = box;
        try {
            wm.addView(box, lp);
        } catch (Exception e) {
            menu = null;
        }
    }

    private void addItem(LinearLayout box, String label, final Runnable r) {
        TextView t = Ui.label(this, label, 16, Ui.text(this), false);
        t.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 22), Ui.dp(this, 11));
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideMenu();
                r.run();
            }
        });
        box.addView(t);
    }

    private void hideMenu() {
        if (menu != null) {
            try {
                wm.removeView(menu);
            } catch (Exception ignored) {
            }
            menu = null;
        }
    }

    // ================================================================ views
    private final class CharacterView extends View {
        int lastW, lastH;
        private final float slop;
        private float downX, downY, grabX, grabY;
        private long downAt, lastTapAt;
        private boolean dragging, longPressed;
        private VelocityTracker vt;
        private final Runnable longPress = new Runnable() {
            public void run() {
                longPressed = true;
                buzz(20);
                showMenu();
            }
        };
        private final Runnable singleTap = new Runnable() {
            public void run() {
                openChat();
            }
        };

        CharacterView(Context c) {
            super(c);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            setContentDescription(getString(R.string.app_name));
        }

        @Override
        protected void onDraw(Canvas c) {
            // draw relative to the feet, not to where the window was asked to be
            if (brain.pose != null) {
                sprites.draw(c, brain, scale, (float) (brain.x - anchorInWinX), (float) (brain.y + brain.offsetY - anchorInWinY));
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float rx = e.getRawX(), ry = e.getRawY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = rx;
                    downY = ry;
                    downAt = System.currentTimeMillis();
                    dragging = false;
                    longPressed = false;
                    grabX = (float) brain.x - rx;
                    grabY = (float) brain.y - ry;
                    if (vt != null) vt.recycle();
                    vt = VelocityTracker.obtain();
                    vt.addMovement(e);
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                    brain.interacted();
                    brain.lookAt(rx, ry);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (vt != null) vt.addMovement(e);
                    if (!dragging && !longPressed && Math.hypot(rx - downX, ry - downY) > slop) {
                        dragging = true;
                        removeCallbacks(longPress);
                        hideMenu();
                        brain.startDrag(rx + grabX, ry + grabY);
                    }
                    if (dragging) brain.drag(rx + grabX, ry + grabY);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(longPress);
                    if (dragging) {
                        vt.addMovement(e);
                        vt.computeCurrentVelocity(1000);
                        brain.release(vt.getXVelocity(), vt.getYVelocity());
                        dragging = false;
                    } else if (!longPressed && e.getActionMasked() == MotionEvent.ACTION_UP) {
                        long now = System.currentTimeMillis();
                        if (now - lastTapAt < 300) {
                            removeCallbacks(singleTap);
                            brain.highFive();
                            lastTapAt = 0;
                        } else {
                            lastTapAt = now;
                            postDelayed(singleTap, 300);
                        }
                    }
                    if (vt != null) {
                        vt.recycle();
                        vt = null;
                    }
                    return true;
                default:
                    return true;
            }
        }
    }

    private final class BallView extends View {
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private VelocityTracker vt;
        private float offX, offY;

        BallView(Context c) {
            super(c);
            shadow.setColor(0x33000000);
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = getWidth();
            c.save();
            c.rotate((float) Math.toDegrees(ball.angle), s / 2, s / 2);
            RectF dst = new RectF(s / 2 - (float) ball.r, s / 2 - (float) ball.r, s / 2 + (float) ball.r, s / 2 + (float) ball.r);
            c.drawBitmap(sprites.ball, null, dst, paint);
            c.restore();
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float rx = e.getRawX(), ry = e.getRawY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (ball.heldByAndrey) return false;
                    ball.heldByUser = true;
                    offX = (float) ball.x - rx;
                    offY = (float) ball.y - ry;
                    vt = VelocityTracker.obtain();
                    vt.addMovement(e);
                    brain.interacted();
                    brain.wakeUp();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (vt != null) vt.addMovement(e);
                    ball.x = rx + offX;
                    ball.y = Math.min(ry + offY, world.floorY - ball.r);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    double vx = 0, vy = 0;
                    if (vt != null) {
                        vt.addMovement(e);
                        vt.computeCurrentVelocity(1000);
                        double cap = world.unit * 9;
                        vx = Math.max(-cap, Math.min(cap, vt.getXVelocity()));
                        vy = Math.max(-cap, Math.min(cap, vt.getYVelocity()));
                        vt.recycle();
                        vt = null;
                    }
                    ball.throwFrom(ball.x, ball.y, vx, vy);
                    return true;
                }
                default:
                    return true;
            }
        }
    }

    private final class ClockView extends View {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);

        ClockView(Context c) {
            super(c);
            text.setTextSize(Ui.dp(c, 17));
            text.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            text.setTextAlign(Paint.Align.CENTER);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Ui.dp(c, 3));
            ring.setStrokeCap(Paint.Cap.ROUND);
            setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    brain.interacted();
                    showMenu();
                }
            });
        }

        @Override
        protected void onDraw(Canvas c) {
            boolean focus = Focus.FOCUS.equals(Focus.state(getContext()));
            long left = Focus.endsAt(getContext()) - System.currentTimeMillis();
            float w = getWidth(), h = getHeight(), r = h / 2;
            bg.setColor(focus ? 0xEE1F2329 : 0xEE1E7A4C);
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, bg);
            int total = App.prefs(getContext()).p.getInt("focus_len", 25) * 60000;
            if (!focus) total = App.prefs(getContext()).breakMinutes() * 60000;
            float frac = Math.max(0, Math.min(1, left / (float) Math.max(1, total)));
            ring.setColor(focus ? 0xFFFF8A65 : 0xFFFFFFFF);
            float inset = Ui.dp(getContext(), 7);
            c.drawArc(new RectF(inset, inset, h - inset, h - inset), -90, 360 * frac, false, ring);
            text.setColor(Color.WHITE);
            c.drawText(Focus.clock(left), (w + h - inset) / 2, h / 2 - (text.descent() + text.ascent()) / 2, text);
        }
    }

    private final class BubbleView extends View {
        String text = "";
        int w, h;
        float tailX;
        private StaticLayout layout;
        private final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int pad, tail;

        BubbleView(Context c) {
            super(c);
            tp.setTextSize(Ui.dp(c, 15));
            tp.setColor(0xFF1C1F24);
            fill.setColor(0xFFFFFFFF);
            stroke.setColor(0x33000000);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Ui.dp(c, 1));
            pad = Ui.dp(c, 12);
            tail = Ui.dp(c, 9);
            setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    bubbleUntil = 0;
                    setVisibility(View.GONE);
                }
            });
        }

        void setText(String s, int maxW) {
            text = s;
            int tw = (int) Math.ceil(Math.min(maxW - 2 * pad, StaticLayout.getDesiredWidth(s, tp) + 1));
            layout = new StaticLayout(s, tp, Math.max(tw, Ui.dp(getContext(), 20)), Layout.Alignment.ALIGN_NORMAL, 1.1f, 0, false);
            w = layout.getWidth() + 2 * pad;
            h = layout.getHeight() + 2 * pad + tail;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (layout == null) return;
            float r = Ui.dp(getContext(), 14);
            RectF box = new RectF(1, 1, w - 1, h - tail - 1);
            android.graphics.Path p = new android.graphics.Path();
            p.addRoundRect(box, r, r, android.graphics.Path.Direction.CW);
            float tx = Math.max(r + tail, Math.min(tailX, w - r - tail));
            android.graphics.Path t = new android.graphics.Path();
            t.moveTo(tx - tail, box.bottom - 1);
            t.lineTo(tx, h - 1);
            t.lineTo(tx + tail, box.bottom - 1);
            t.close();
            p.op(t, android.graphics.Path.Op.UNION);
            c.drawPath(p, fill);
            c.drawPath(p, stroke);
            c.save();
            c.translate(pad, pad);
            layout.draw(c);
            c.restore();
        }
    }

    static boolean anyLaunchable(List<?> l) {
        return l != null && !l.isEmpty();
    }
}
