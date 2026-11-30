package app.andrey.companion;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

/** Home screen: Andrey on a little stage, plus the big buttons. */
public final class MainActivity extends Activity {
    private StageView stage;
    private LinearLayout setup;
    private TextView overlayBtn, focusBtn, stats;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Ui.bg(this));
        getWindow().setNavigationBarColor(Ui.bg(this));
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.bg(this));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 18);
        col.setPadding(pad, Ui.dp(this, 20), pad, pad);
        sv.addView(col);

        col.addView(Ui.label(this, getString(R.string.app_name), 30, Ui.text(this), true));
        col.addView(Ui.label(this, getString(R.string.tagline), 15, Ui.sub(this), false));

        stage = new StageView(this);
        stage.setBackground(Ui.round(Ui.panel(this), Ui.dp(this, 22)));
        stage.setClipToOutline(true);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 290));
        slp.setMargins(0, Ui.dp(this, 16), 0, Ui.dp(this, 6));
        col.addView(stage, slp);
        TextView hint = Ui.label(this, getString(R.string.stage_hint), 13, Ui.sub(this), false);
        hint.setGravity(Gravity.CENTER);
        col.addView(hint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setup = new LinearLayout(this);
        setup.setOrientation(LinearLayout.VERTICAL);
        col.addView(setup);

        overlayBtn = big(col, "", Ui.accent(this), 0xFFFFFFFF, new View.OnClickListener() {
            public void onClick(View v) {
                toggleOverlay();
            }
        });
        big(col, "💬  " + getString(R.string.chat), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ChatActivity.class));
            }
        });
        focusBtn = big(col, "", Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
            public void onClick(View v) {
                if (Focus.OFF.equals(Focus.state(MainActivity.this))) {
                    Focus.start(MainActivity.this, App.prefs(MainActivity.this).focusMinutes());
                    if (Settings.canDrawOverlays(MainActivity.this)) moveTaskToBack(true);
                } else Focus.stop(MainActivity.this);
                refresh();
            }
        });
        big(col, "⚙  " + getString(R.string.settings), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        stats = Ui.label(this, "", 14, Ui.sub(this), false);
        stats.setPadding(Ui.dp(this, 4), Ui.dp(this, 14), Ui.dp(this, 4), 0);
        col.addView(stats);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    private TextView big(LinearLayout col, String text, int fill, int color, View.OnClickListener l) {
        TextView b = Ui.button(this, text, fill, color, l);
        b.setTextSize(17);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 10);
        col.addView(b, lp);
        return b;
    }

    @Override
    protected void onResume() {
        super.onResume();
        stage.pause(false);
        if (App.prefs(this).overlayWanted() && Settings.canDrawOverlays(this)) OverlayService.ensure(this);
        // the on-phone AI (Qwen3.5) downloads once, by itself, the first time the app opens (over Wi-Fi)
        Prefs p = App.prefs(this);
        LocalAi.reconcileAsync(this, false, null); // finish, check and tidy up any download already under way
        if (!p.p.getBoolean("local_auto_started", false) && LocalAi.supported(this) && !LocalAi.ready(this)) {
            p.edit().putBoolean("local_auto_started", true).apply();
            LocalAi.download(this, new Runnable() { public void run() { refresh(); } });
        }
        refresh();
        App.main.postDelayed(tick, 1000);
    }

    @Override
    protected void onPause() {
        stage.pause(true);
        App.main.removeCallbacks(tick);
        super.onPause();
    }

    private TextView localCard;
    private final Runnable tick = new Runnable() {
        public void run() {
            if (localCard != null) {
                LocalAi.Progress pr = LocalAi.progress(MainActivity.this);
                if ((pr.running || pr.paused || pr.checking) && !pr.ready) localCard.setText(localText(pr));
                else refresh();
            }
            App.main.postDelayed(this, 1000);
        }
    };

    private String localText(LocalAi.Progress pr) {
        LocalAi.Model m = LocalAi.model(this);
        if (pr.checking) return m.name + ": " + pr.message;
        return getString(R.string.local_card_dl, m.name, pr.percent(), LocalAi.sizeText(pr.done), LocalAi.sizeText(pr.total))
                + (pr.message.isEmpty() ? "" : " · " + pr.message);
    }

    private boolean overlayOn() {
        return OverlayService.instance != null && OverlayService.instance.visible();
    }

    private void toggleOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            App.prefs(this).edit().putBoolean("overlay_on", true).apply();
            return;
        }
        if (overlayOn()) {
            OverlayService.send(this, OverlayService.ACT_QUIT);
        } else {
            App.prefs(this).edit().putBoolean("overlay_on", true).apply();
            OverlayService.ensure(this);
            OverlayService.send(this, OverlayService.ACT_SHOW);
            moveTaskToBack(true);
        }
        overlayBtn.postDelayed(new Runnable() { public void run() { refresh(); } }, 400);
    }

    private void refresh() {
        overlayBtn.setText(overlayOn() ? "🙈  " + getString(R.string.overlay_off) : "🖥  " + getString(R.string.overlay_on));
        boolean focusing = !Focus.OFF.equals(Focus.state(this));
        focusBtn.setText(focusing ? "⏹  " + getString(R.string.focus_stop) : "⏱  " + getString(R.string.focus_start, App.prefs(this).focusMinutes()));
        JSONObject s = App.prefs(this).stats(Prefs.today());
        stats.setText(getString(R.string.stats_today, (int) s.optDouble("focus_minutes", 0), (int) s.optDouble("sessions", 0),
                (int) s.optDouble("pushes", 0)));
        setup.removeAllViews();
        localCard = null;
        if (LocalAi.supported(this)) {
            LocalAi.Progress pr = LocalAi.progress(this);
            if ((pr.running || pr.paused || pr.checking) && !pr.ready) {
                localCard = note(localText(pr), getString(R.string.local_cancel), new View.OnClickListener() {
                    public void onClick(View v) {
                        LocalAi.cancel(MainActivity.this);
                        refresh();
                    }
                });
            } else if (pr.failed) {
                note("⚠️ " + pr.message, getString(R.string.local_retry), new View.OnClickListener() {
                    public void onClick(View v) {
                        LocalAi.download(MainActivity.this, null);
                        v.postDelayed(new Runnable() { public void run() { refresh(); } }, 1500);
                    }
                });
            } else if (!LocalAi.ready(this) && App.prefs(this).provider().equals("phone")) {
                note(getString(R.string.local_card_none, LocalAi.model(this).name), getString(R.string.local_download, LocalAi.model(this).size),
                        new View.OnClickListener() {
                            public void onClick(View v) {
                                LocalAi.download(MainActivity.this, null);
                                v.postDelayed(new Runnable() { public void run() { refresh(); } }, 1500);
                            }
                        });
            }
        }
        if (!Settings.canDrawOverlays(this)) {
            note(getString(R.string.need_overlay), getString(R.string.allow), new View.OnClickListener() {
                public void onClick(View v) {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                }
            });
        }
        Prefs p = App.prefs(this);
        if (KeySetup.needed(this)) {
            note(getString(R.string.need_key), getString(R.string.paste_key), new View.OnClickListener() {
                public void onClick(View v) {
                    KeySetup.pasteFromClipboard(MainActivity.this, new KeySetup.Done() {
                        public void done() {
                            refresh();
                        }
                    });
                }
            });
        } else if (p.provider().equals("server") && p.serverUrl().isEmpty()) {
            note(getString(R.string.need_ai), getString(R.string.set_up), new View.OnClickListener() {
                public void onClick(View v) {
                    startActivity(new Intent(MainActivity.this, SettingsActivity.class));
                }
            });
        }
        if (!Focus.hasUsageAccess(this)) {
            note(getString(R.string.need_usage), getString(R.string.allow), new View.OnClickListener() {
                public void onClick(View v) {
                    startActivity(Focus.usageAccessSettings());
                }
            });
        }
    }

    private TextView note(String text, String action, View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Ui.round(Ui.alpha(Ui.accent(this), 0.12f), Ui.dp(this, 14)));
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10));
        TextView label = Ui.label(this, text, 14, Ui.text(this), false);
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView b = Ui.button(this, action, Ui.accent(this), 0xFFFFFFFF, l);
        b.setTextSize(14);
        row.addView(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 10);
        setup.addView(row, lp);
        return label;
    }
}
