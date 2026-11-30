package app.andrey.companion;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Settings: the AI, the character, the focus timer and permissions. */
public final class SettingsActivity extends Activity {
    private LinearLayout col;
    private Prefs p;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        p = App.prefs(this);
        getWindow().setStatusBarColor(Ui.bg(this));
        getWindow().setNavigationBarColor(Ui.bg(this));
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.bg(this));
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 18);
        col.setPadding(pad, Ui.dp(this, 20), pad, Ui.dp(this, 40));
        sv.addView(col);
        setContentView(sv);
        build();
    }

    private void build() {
        col.removeAllViews();
        col.addView(Ui.label(this, getString(R.string.settings), 28, Ui.text(this), true));

        // ---------------------------------------------------------------- AI
        section(getString(R.string.s_ai));
        final RadioGroup g = new RadioGroup(this);
        final RadioButton phone = radio(getString(R.string.s_provider_phone)), claude = radio(getString(R.string.s_provider_claude)),
                server = radio(getString(R.string.s_provider_server));
        g.addView(phone);
        g.addView(claude);
        g.addView(server);
        (p.provider().equals("server") ? server : p.provider().equals("phone") ? phone : claude).setChecked(true);
        g.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            public void onCheckedChanged(RadioGroup group, int id) {
                p.edit().putString("provider", id == server.getId() ? "server" : id == phone.getId() ? "phone" : "claude").apply();
                build();
            }
        });
        col.addView(g);
        if (p.provider().equals("phone")) {
            localSection();
        } else if (p.provider().equals("claude")) {
            label(KeySetup.status(this));
            final KeySetup.Done rebuild = new KeySetup.Done() {
                public void done() {
                    build();
                }
            };
            LinearLayout keyRow = new LinearLayout(this);
            keyRow.addView(Ui.button(this, getString(R.string.paste_key), Ui.accent(this), 0xFFFFFFFF, new View.OnClickListener() {
                public void onClick(View v) {
                    KeySetup.pasteFromClipboard(SettingsActivity.this, rebuild);
                }
            }));
            TextView getKey = Ui.button(this, getString(R.string.get_key), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
                public void onClick(View v) {
                    KeySetup.openConsole(SettingsActivity.this);
                }
            });
            LinearLayout.LayoutParams gk = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            gk.leftMargin = Ui.dp(this, 10);
            keyRow.addView(getKey, gk);
            col.addView(keyRow, wrap());
            help(getString(R.string.s_key_help));
            final EditText key = field(getString(R.string.s_key_type), "", true);
            col.addView(key);
            TextView save = Ui.button(this, getString(R.string.s_key_save), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
                public void onClick(View v) {
                    if (!KeySetup.saveIfKey(SettingsActivity.this, key.getText().toString(), rebuild)) {
                        Toast.makeText(SettingsActivity.this, R.string.not_a_key, Toast.LENGTH_LONG).show();
                    }
                }
            });
            col.addView(save, wrap());
            label(getString(R.string.s_model));
            RadioGroup mg = new RadioGroup(this);
            for (int i = 0; i < Prefs.MODELS.length; i++) {
                final String m = Prefs.MODELS[i];
                RadioButton rb = radio(Prefs.MODEL_NAMES[i]);
                mg.addView(rb);
                if (m.equals(p.model())) rb.setChecked(true);
                rb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton b, boolean on) {
                        if (on) p.edit().putString("model", m).apply();
                    }
                });
            }
            col.addView(mg);
            toggle(getString(R.string.s_web), "web_search", true);
        } else {
            help(getString(R.string.s_server_help));
            final EditText url = field("http://192.168.1.20:8080", p.serverUrl(), false);
            url.addTextChangedListener(saver("server_url"));
            col.addView(url);
            label(getString(R.string.s_server_model));
            EditText model = field("qwen3.5-4b", p.serverModel(), false);
            model.addTextChangedListener(saver("server_model"));
            col.addView(model);
        }

        // ---------------------------------------------------------------- Character
        section(getString(R.string.s_character));
        label(getString(R.string.s_size));
        final RadioGroup sg = new RadioGroup(this);
        sg.setOrientation(LinearLayout.HORIZONTAL);
        int[] sizes = {110, 150, 200};
        int[] names = {R.string.s_small, R.string.s_medium, R.string.s_large};
        for (int i = 0; i < 3; i++) {
            final int dp = sizes[i];
            RadioButton rb = radio(getString(names[i]));
            sg.addView(rb);
            if (p.sizeDp() == dp) rb.setChecked(true);
            rb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton b, boolean on) {
                    if (on) {
                        p.edit().putInt("size_dp", dp).apply();
                        restartOverlay();
                    }
                }
            });
        }
        col.addView(sg);
        number(getString(R.string.s_nap), "nap_minutes", p.napMinutes());
        toggle(getString(R.string.s_show_actions), "show_actions", true);
        toggle(getString(R.string.s_ball), "ball", true);
        toggle(getString(R.string.s_hide_fullscreen), "hide_fullscreen", true);
        label(getString(R.string.s_pronouns));
        RadioGroup pg = new RadioGroup(this);
        pg.setOrientation(LinearLayout.HORIZONTAL);
        String[] pr = {"", "he", "she", "they"};
        String[] prn = {getString(R.string.s_not_set), "he/him", "she/her", "they/them"};
        for (int i = 0; i < pr.length; i++) {
            final String v = pr[i];
            RadioButton rb = radio(prn[i]);
            pg.addView(rb);
            if (p.pronouns().equals(v)) rb.setChecked(true);
            rb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton b, boolean on) {
                    if (on) p.edit().putString("pronouns", v).apply();
                }
            });
        }
        col.addView(pg);

        // ---------------------------------------------------------------- Focus
        section(getString(R.string.s_focus));
        number(getString(R.string.s_focus_minutes), "focus_minutes", p.focusMinutes());
        number(getString(R.string.s_break_minutes), "break_minutes", p.breakMinutes());
        toggle(getString(R.string.s_push), "push_away", true);
        help(getString(R.string.s_push_help));
        toggle(getString(R.string.s_chime), "chime", true);
        label(getString(R.string.s_distractions));
        final EditText list = field("com.google.android.youtube", join(p.distractions()), false);
        list.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        list.setMinLines(3);
        list.setTextSize(13);
        list.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                p.edit().putString("distractions", s.toString()).apply();
            }
        });
        col.addView(list);
        col.addView(Ui.button(this, getString(R.string.s_pick_apps), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
            public void onClick(View v) {
                pickApps();
            }
        }), wrap());

        // ---------------------------------------------------------------- Permissions
        section(getString(R.string.s_permissions));
        perm(getString(R.string.p_overlay), Settings.canDrawOverlays(this),
                new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        perm(getString(R.string.p_usage), Focus.hasUsageAccess(this), Focus.usageAccessSettings());
        if (Build.VERSION.SDK_INT >= 33) {
            boolean ok = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            perm(getString(R.string.p_notifications), ok, new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        }
        perm(getString(R.string.p_battery), false, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));

        section(getString(R.string.s_about));
        help(getString(R.string.about_text));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (col != null) build();
        App.main.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        App.main.removeCallbacks(tick);
    }

    private TextView localStatus;
    private boolean lastReady, lastRunning;
    private final Runnable tick = new Runnable() {
        public void run() {
            if (localStatus != null) {
                LocalAi.Progress pr = LocalAi.progress(SettingsActivity.this);
                String before = localStatus.getText().toString(), now = localLine(pr);
                localStatus.setText(now);
                if (pr.ready != lastReady || pr.running != lastRunning) build();
            }
            App.main.postDelayed(this, 1000);
        }
    };

    private String localLine(LocalAi.Progress pr) {
        LocalAi.Model m = LocalAi.model(this);
        if (!LocalAi.supported(this)) return getString(R.string.local_unsupported);
        if (pr.ready) return getString(LocalAi.canSee(this) ? R.string.local_status_ready : R.string.local_status_ready_blind, m.name);
        if (pr.checking) return pr.message;
        if (pr.running || pr.paused)
            return getString(R.string.local_status_dl, pr.percent(), LocalAi.sizeText(pr.done), LocalAi.sizeText(pr.total))
                    + (pr.message.isEmpty() ? "" : "\n" + pr.message);
        if (pr.failed) return "⚠️ " + pr.message;
        if (LocalAi.ready(this)) return getString(LocalAi.canSee(this) ? R.string.local_status_ready : R.string.local_status_ready_blind, m.name);
        return getString(R.string.local_status_none, m.name, m.size);
    }

    /** "On this phone": pick 4B or 2B, download it once, see progress. */
    private void localSection() {
        help(getString(R.string.s_phone_help));
        label(getString(R.string.s_model));
        RadioGroup mg = new RadioGroup(this);
        for (final LocalAi.Model m : LocalAi.MODELS) {
            RadioButton rb = radio(m.name + " (" + m.size + ")" + (m == LocalAi.MODELS[0] ? " · " + getString(R.string.local_best) : " · " + getString(R.string.local_faster)));
            mg.addView(rb);
            if (m.id.equals(LocalAi.model(this).id)) rb.setChecked(true);
            rb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton b, boolean on) {
                    if (on && !m.id.equals(LocalAi.model(SettingsActivity.this).id)) {
                        LocalAi.stop();
                        p.edit().putString("local_model", m.id).apply();
                        build();
                    }
                }
            });
        }
        col.addView(mg);
        LocalAi.Progress first = LocalAi.progress(this);
        lastReady = first.ready;
        lastRunning = first.running;
        localStatus = Ui.label(this, localLine(first), 15, Ui.text(this), false);
        localStatus.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        col.addView(localStatus);
        LinearLayout row = new LinearLayout(this);
        LocalAi.Progress pr = LocalAi.progress(this);
        if (LocalAi.supported(this)) {
            if (pr.checking) {
                // nothing to press while the downloaded file is being checked
            } else if (pr.running || pr.paused) {
                row.addView(Ui.button(this, getString(R.string.local_cancel), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
                    public void onClick(View v) {
                        LocalAi.cancel(SettingsActivity.this);
                        build();
                    }
                }));
            } else if (!LocalAi.ready(this)) {
                row.addView(Ui.button(this, getString(R.string.local_download, LocalAi.model(this).size), Ui.accent(this), 0xFFFFFFFF, new View.OnClickListener() {
                    public void onClick(View v) {
                        LocalAi.download(SettingsActivity.this, new Runnable() { public void run() { build(); } });
                        v.postDelayed(new Runnable() { public void run() { build(); } }, 1500);
                    }
                }));
            } else {
                row.addView(Ui.button(this, getString(R.string.local_delete), Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
                    public void onClick(View v) {
                        new AlertDialog.Builder(SettingsActivity.this).setMessage(R.string.local_delete_q)
                                .setPositiveButton(R.string.yes, new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d, int w) {
                                        LocalAi.delete(SettingsActivity.this);
                                        build();
                                    }
                                }).setNegativeButton(R.string.no, null).show();
                    }
                }));
            }
        }
        col.addView(row, wrap());
        toggle(getString(R.string.local_mobile), "local_mobile_data", false);
        long ram = LocalAi.ramBytes(this);
        help(getString(R.string.local_ram, LocalAi.sizeText(ram)) + (ram < 6_000_000_000L ? " " + getString(R.string.local_ram_low) : ""));
        label(getString(R.string.local_repo));
        EditText repo = field("unsloth/Qwen3.5-4B-GGUF", p.p.getString("local_repo", ""), false);
        repo.addTextChangedListener(saver("local_repo"));
        col.addView(repo);
        help(getString(R.string.local_repo_help));
    }

    private void restartOverlay() {
        if (OverlayService.instance != null) {
            stopService(new Intent(this, OverlayService.class));
            col.postDelayed(new Runnable() {
                public void run() {
                    OverlayService.ensure(SettingsActivity.this);
                }
            }, 300);
        }
    }

    private void pickApps() {
        final List<Tools.AppEntry> apps = new Tools(this).launchableApps();
        Collections.sort(apps, new Comparator<Tools.AppEntry>() {
            public int compare(Tools.AppEntry a, Tools.AppEntry b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        final Set<String> chosen = new LinkedHashSet<>(p.distractions());
        String[] labels = new String[apps.size()];
        boolean[] checked = new boolean[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            labels[i] = apps.get(i).label;
            checked[i] = chosen.contains(apps.get(i).pkg);
        }
        new AlertDialog.Builder(this).setTitle(R.string.s_pick_apps)
                .setMultiChoiceItems(labels, checked, new DialogInterface.OnMultiChoiceClickListener() {
                    public void onClick(DialogInterface d, int which, boolean on) {
                        if (on) chosen.add(apps.get(which).pkg);
                        else chosen.remove(apps.get(which).pkg);
                    }
                })
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        p.setDistractions(chosen);
                        build();
                    }
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    // ---------------------------------------------------------------- building blocks
    private static String join(Set<String> s) {
        StringBuilder b = new StringBuilder();
        for (String x : s) b.append(x).append('\n');
        return b.toString().trim();
    }

    private LinearLayout.LayoutParams wrap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        return lp;
    }

    private void section(String s) {
        TextView t = Ui.label(this, s, 18, Ui.accent(this), true);
        t.setPadding(0, Ui.dp(this, 26), 0, Ui.dp(this, 4));
        col.addView(t);
    }

    private void label(String s) {
        TextView t = Ui.label(this, s, 15, Ui.text(this), false);
        t.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 2));
        col.addView(t);
    }

    private void help(String s) {
        TextView t = Ui.label(this, s, 13, Ui.sub(this), false);
        t.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        col.addView(t);
    }

    private RadioButton radio(String s) {
        RadioButton r = new RadioButton(this);
        r.setText(s);
        r.setTextColor(Ui.text(this));
        r.setTextSize(15);
        r.setId(View.generateViewId());
        return r;
    }

    private EditText field(String hint, String value, boolean secret) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setTextColor(Ui.text(this));
        e.setHintTextColor(Ui.sub(this));
        e.setSingleLine(!secret ? false : true);
        if (secret) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        else e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }

    private TextWatcher saver(final String key) {
        return new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                p.edit().putString(key, s.toString().trim()).apply();
            }
        };
    }

    private void toggle(String text, final String key, boolean def) {
        Switch s = new Switch(this);
        s.setText(text);
        s.setTextColor(Ui.text(this));
        s.setTextSize(15);
        s.setChecked(p.p.getBoolean(key, def));
        s.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        s.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean on) {
                p.edit().putBoolean(key, on).apply();
            }
        });
        col.addView(s);
    }

    private void number(String text, final String key, int value) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.label(this, text, 15, Ui.text(this), false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(value));
        e.setTextColor(Ui.text(this));
        e.setMinEms(3);
        e.setGravity(Gravity.CENTER);
        e.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                try {
                    int v = Integer.parseInt(s.toString().trim());
                    if (v > 0 && v < 1000) p.edit().putInt(key, v).apply();
                } catch (NumberFormatException ignored) {
                }
            }
        });
        row.addView(e);
        col.addView(row);
    }

    private void perm(String text, boolean ok, final Intent fix) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        row.addView(Ui.label(this, (ok ? "✅  " : "⬜  ") + text, 15, Ui.text(this), false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (!ok) {
            TextView b = Ui.button(this, getString(R.string.allow), Ui.accent(this), 0xFFFFFFFF, new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        startActivity(fix);
                    } catch (Exception e) {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                    }
                }
            });
            b.setTextSize(13);
            row.addView(b);
        }
        col.addView(row);
    }

    static List<String> list(Set<String> s) {
        return new ArrayList<>(s);
    }
}
