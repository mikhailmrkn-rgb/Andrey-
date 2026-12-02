package app.andrey.companion;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.method.LinkMovementMethod;
import android.text.util.Linkify;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/** "Ask anything…": a chat panel at the bottom of the screen that Andrey stands on. */
public final class ChatActivity extends Activity implements ChatSession.Listener, Tools.Ui {
    static volatile boolean visible;
    private static final int PICK = 7, PICK_FOR_TOOL = 8;

    private ChatSession session;
    private LinearLayout panel, list, chips, keyBanner;
    private HorizontalScrollView chipScroll;
    private ScrollView scroll;
    private EditText input;
    private TextView send, subtitle;
    private final List<Attachment> pending = new ArrayList<>();
    private final Map<ChatSession.Msg, View> views = new HashMap<>();
    private final ViewTreeObserver.OnGlobalLayoutListener layoutWatcher = new ViewTreeObserver.OnGlobalLayoutListener() {
        public void onGlobalLayout() {
            reportPanel();
        }
    };

    // file picker for the AI's ask_for_file tool
    private CountDownLatch pickLatch;
    private Uri picked;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window w = getWindow();
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        session = ChatSession.get(this);
        session.tools.ui = this;
        build();
        handleShare(getIntent());
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 3);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShare(intent);
    }

    private void build() {
        final Context c = this;
        FrameLayout root = new FrameLayout(c);
        root.setFitsSystemWindows(true);
        root.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        root.setOnDragListener(new View.OnDragListener() {
            public boolean onDrag(View v, DragEvent e) {
                if (e.getAction() == DragEvent.ACTION_DRAG_STARTED) return true;
                if (e.getAction() == DragEvent.ACTION_DROP) {
                    requestDragAndDropPermissions(e);
                    ClipData cd = e.getClipData();
                    if (cd != null) attachClip(cd);
                    return true;
                }
                return true;
            }
        });

        panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.roundTop(Ui.panel(c), Ui.dp(c, 22)));
        panel.setElevation(Ui.dp(c, 12));
        panel.setClickable(true);
        int pad = Ui.dp(c, 14);
        panel.setPadding(pad, Ui.dp(c, 10), pad, Ui.dp(c, 10));
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(panel, plp);

        // header
        LinearLayout head = new LinearLayout(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView face = new ImageView(c);
        try {
            Sprites sp = Sprites.get(c);
            Bitmap h = sp.heads.get("0,0");
            if (h != null) face.setImageBitmap(h);
        } catch (Exception ignored) {
        }
        face.setScaleType(ImageView.ScaleType.CENTER_CROP);
        head.addView(face, new LinearLayout.LayoutParams(Ui.dp(c, 36), Ui.dp(c, 40)));
        LinearLayout names = new LinearLayout(c);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(Ui.dp(c, 10), 0, 0, 0);
        names.addView(Ui.label(c, getString(R.string.app_name), 17, Ui.text(c), true));
        subtitle = Ui.label(c, "", 12, Ui.sub(c), false);
        names.addView(subtitle);
        head.addView(names, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(iconButton("↺", getString(R.string.new_chat), new View.OnClickListener() {
            public void onClick(View v) {
                session.reset();
                views.clear();
                list.removeAllViews();
                render();
            }
        }));
        head.addView(iconButton("⚙", getString(R.string.settings), new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(ChatActivity.this, SettingsActivity.class));
            }
        }));
        head.addView(iconButton("✕", getString(R.string.close), new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        }));
        panel.addView(head);

        // "paste your API key" banner, shown until a key is saved
        keyBanner = new LinearLayout(c);
        keyBanner.setOrientation(LinearLayout.VERTICAL);
        keyBanner.setBackground(Ui.round(Ui.alpha(Ui.accent(c), 0.12f), Ui.dp(c, 14)));
        keyBanner.setPadding(Ui.dp(c, 12), Ui.dp(c, 10), Ui.dp(c, 12), Ui.dp(c, 10));
        keyBanner.addView(Ui.label(c, getString(R.string.need_key_chat), 14, Ui.text(c), false));
        LinearLayout kb = new LinearLayout(c);
        kb.setPadding(0, Ui.dp(c, 8), 0, 0);
        kb.addView(Ui.button(c, getString(R.string.paste_key), Ui.accent(c), 0xFFFFFFFF, new View.OnClickListener() {
            public void onClick(View v) {
                KeySetup.pasteFromClipboard(ChatActivity.this, keyChanged);
            }
        }));
        TextView gk = Ui.button(c, getString(R.string.get_key), Ui.botBubble(c), Ui.text(c), new View.OnClickListener() {
            public void onClick(View v) {
                KeySetup.openConsole(ChatActivity.this);
            }
        });
        LinearLayout.LayoutParams gkl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gkl.leftMargin = Ui.dp(c, 10);
        kb.addView(gk, gkl);
        keyBanner.addView(kb);
        LinearLayout.LayoutParams kbl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kbl.topMargin = Ui.dp(c, 8);
        panel.addView(keyBanner, kbl);

        // messages
        final int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.5f);
        scroll = new ScrollView(c) {
            @Override
            protected void onMeasure(int w, int h) {
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST));
            }
        };
        scroll.setFillViewport(false);
        list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 6));
        scroll.addView(list);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // attachment chips
        chipScroll = new HorizontalScrollView(c);
        chips = new LinearLayout(c);
        chipScroll.addView(chips);
        chipScroll.setVisibility(View.GONE);
        panel.addView(chipScroll);

        // input row
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(c, 6), 0, 0);
        row.addView(iconButton("📎", getString(R.string.attach), new View.OnClickListener() {
            public void onClick(View v) {
                pick(PICK);
            }
        }));
        input = new PasteAwareEditText(c);
        input.setHint(R.string.ask_anything);
        input.setTextColor(Ui.text(c));
        input.setHintTextColor(Ui.sub(c));
        input.setBackground(Ui.round(Ui.botBubble(c), Ui.dp(c, 20)));
        input.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10));
        input.setMaxLines(5);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        ilp.setMargins(Ui.dp(c, 4), 0, Ui.dp(c, 8), 0);
        row.addView(input, ilp);
        send = Ui.button(c, "➤", Ui.accent(c), 0xFFFFFFFF, new View.OnClickListener() {
            public void onClick(View v) {
                if (session.busy) session.cancel();
                else submit();
            }
        });
        row.addView(send, new LinearLayout.LayoutParams(Ui.dp(c, 48), Ui.dp(c, 48)));
        panel.addView(row);
        setContentView(root);
        panel.getViewTreeObserver().addOnGlobalLayoutListener(layoutWatcher);
    }

    private TextView iconButton(String icon, String desc, View.OnClickListener l) {
        TextView t = Ui.label(this, icon, 20, Ui.sub(this), false);
        t.setContentDescription(desc);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        t.setOnClickListener(l);
        t.setBackground(Ui.round(0, Ui.dp(this, 18)));
        return t;
    }

    private final KeySetup.Done keyChanged = new KeySetup.Done() {
        public void done() {
            keyBanner.setVisibility(KeySetup.needed(ChatActivity.this) ? View.VISIBLE : View.GONE);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        keyChanged.done();
        session.listeners.add(this);
        session.tools.ui = this;
        Prefs p = App.prefs(this);
        subtitle.setText(p.provider().equals("server") ? getString(R.string.on_your_server)
                : p.provider().equals("phone") ? getString(R.string.on_this_phone, LocalAi.model(this).name)
                : Prefs.MODEL_NAMES[Math.max(0, java.util.Arrays.asList(Prefs.MODELS).indexOf(p.model()))]);
        render();
        session.prewarmPhone(); // the phone's AI wakes up and reads its instructions while you type
        if (OverlayService.instance != null) OverlayService.instance.wakeUp();
        panel.post(new Runnable() {
            public void run() {
                reportPanel();
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
        session.listeners.remove(this);
        if (OverlayService.instance != null) OverlayService.instance.chatPanel(-1, -1, -1);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (OverlayService.instance != null) OverlayService.instance.chatPanel(-1, -1, -1);
        if (session.tools.ui == this) session.tools.ui = null;
    }

    @Override
    public void finish() {
        if (OverlayService.instance != null) OverlayService.instance.chatPanel(-1, -1, -1);
        super.finish();
    }

    private void reportPanel() {
        if (OverlayService.instance == null || !visible) return;
        int[] at = new int[2];
        panel.getLocationOnScreen(at);
        OverlayService.instance.chatPanel(at[0], at[0] + panel.getWidth(), at[1]);
    }

    // ------------------------------------------------------------ messages
    @Override
    public void changed() {
        render();
    }

    private void render() {
        send.setText(session.busy ? "■" : "➤");
        for (ChatSession.Msg m : session.msgs) {
            View v = views.get(m);
            if (v == null) {
                v = bubble(m);
                views.put(m, v);
                list.addView(v);
            }
            fill(v, m);
        }
        if (session.msgs.isEmpty() && list.getChildCount() == 0) {
            TextView hi = Ui.label(this, getString(R.string.hello), 15, Ui.sub(this), false);
            hi.setPadding(Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8));
            list.addView(hi);
        } else if (!session.msgs.isEmpty() && list.getChildCount() > views.size()) {
            list.removeViewAt(0); // the greeting
        }
        scroll.post(new Runnable() {
            public void run() {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private View bubble(ChatSession.Msg m) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        boolean user = m.role.equals("user");
        box.setBackground(Ui.round(user ? Ui.userBubble(this) : Ui.botBubble(this), Ui.dp(this, 16)));
        int p = Ui.dp(this, 12);
        box.setPadding(p, Ui.dp(this, 9), p, Ui.dp(this, 9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = user ? Gravity.END : Gravity.START;
        lp.setMargins(user ? Ui.dp(this, 48) : 0, Ui.dp(this, 4), user ? 0 : Ui.dp(this, 36), Ui.dp(this, 4));
        box.setLayoutParams(lp);
        return box;
    }

    private void fill(View v, final ChatSession.Msg m) {
        LinearLayout box = (LinearLayout) v;
        box.removeAllViews();
        for (String s : m.steps) box.addView(Ui.label(this, s, 12, Ui.sub(this), false));
        String status = m.status;
        if (status != null && m.streaming) box.addView(Ui.label(this, status, 12, Ui.sub(this), false));
        for (String a : m.attachments) box.addView(Ui.label(this, a, 13, Ui.sub(this), false));
        String text = m.text.toString();
        if (!text.isEmpty()) {
            TextView t = Ui.label(this, "", 15, m.error ? 0xFFD9534F : Ui.text(this), false);
            t.setText(m.role.equals("assistant") ? Ui.markdown(text) : text);
            t.setTextIsSelectable(true);
            Linkify.addLinks(t, Linkify.WEB_URLS);
            t.setMovementMethod(LinkMovementMethod.getInstance());
            box.addView(t);
        } else if (m.streaming) {
            box.addView(Ui.label(this, getString(R.string.thinking), 14, Ui.sub(this), false));
        }
        for (final String[] f : m.files) {
            TextView link = Ui.button(this, "📄 " + f[0], Ui.alpha(Ui.accent(this), 0.18f), Ui.accent(this), new View.OnClickListener() {
                public void onClick(View v) {
                    FileStore.open(ChatActivity.this, Uri.parse(f[1]), f[0]);
                }
            });
            link.setTextSize(14);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(this, 6);
            box.addView(link, lp);
        }
    }

    private void submit() {
        String text = input.getText().toString().trim();
        if (text.isEmpty() && pending.isEmpty()) return;
        // an API key typed or pasted into the chat is saved, never sent to the AI
        if (KeySetup.saveIfKey(this, text, keyChanged)) {
            input.setText("");
            return;
        }
        List<Attachment> atts = new ArrayList<>(pending);
        pending.clear();
        refreshChips();
        input.setText("");
        session.send(text, atts);
    }

    // ------------------------------------------------------------ attachments
    private void pick(int code) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, code == PICK)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, code);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK_FOR_TOOL) {
            picked = res == RESULT_OK && data != null ? data.getData() : null;
            if (pickLatch != null) pickLatch.countDown();
            return;
        }
        if (req != PICK || res != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        for (Uri u : uris) {
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            attach(u);
        }
    }

    private void attach(final Uri uri) {
        Executors.newSingleThreadExecutor().submit(new Runnable() {
            public void run() {
                try {
                    final Attachment a = Attachment.read(ChatActivity.this, uri);
                    runOnUiThread(new Runnable() {
                        public void run() {
                            pending.add(a);
                            refreshChips();
                            if (a.truncated) Toast.makeText(ChatActivity.this, getString(R.string.long_file, a.name), Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        public void run() {
                            Toast.makeText(ChatActivity.this, e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        });
    }

    private void attachClip(ClipData cd) {
        boolean any = false;
        for (int i = 0; i < cd.getItemCount(); i++) {
            Uri u = cd.getItemAt(i).getUri();
            if (u != null) {
                attach(u);
                any = true;
            }
        }
        if (!any && cd.getItemCount() > 0) {
            CharSequence t = cd.getItemAt(0).coerceToText(this);
            if (t != null) input.append(t);
        }
    }

    private void refreshChips() {
        chips.removeAllViews();
        for (final Attachment a : new ArrayList<>(pending)) {
            TextView chip = Ui.button(this, a.label() + "  ✕", Ui.botBubble(this), Ui.text(this), new View.OnClickListener() {
                public void onClick(View v) {
                    pending.remove(a);
                    refreshChips();
                }
            });
            chip.setTextSize(13);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, Ui.dp(this, 4), Ui.dp(this, 6), 0);
            chips.addView(chip, lp);
        }
        chipScroll.setVisibility(pending.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void handleShare(Intent i) {
        if (i == null) return;
        String act = i.getAction();
        if (Intent.ACTION_SEND.equals(act)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) attach(u);
            String t = i.getStringExtra(Intent.EXTRA_TEXT);
            if (t != null) input.append(t);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(act)) {
            ArrayList<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us != null) for (Uri u : us) attach(u);
        }
        String ask = i.getStringExtra("ask");
        if (ask != null) input.setText(ask);
    }

    /** Ctrl+V / long-press Paste of a copied picture or file attaches it; keyboards can insert pictures too. */
    private final class PasteAwareEditText extends EditText {
        PasteAwareEditText(Context c) {
            super(c);
        }

        @Override
        public boolean onTextContextMenuItem(int id) {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                if (KeySetup.saveIfKey(ChatActivity.this, KeySetup.clipboardText(ChatActivity.this), keyChanged)) return true;
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                ClipData cd = cm.getPrimaryClip();
                if (cd != null) {
                    for (int i = 0; i < cd.getItemCount(); i++) {
                        if (cd.getItemAt(i).getUri() != null && cd.getItemAt(i).getText() == null) {
                            attachClip(cd);
                            return true;
                        }
                    }
                }
            }
            return super.onTextContextMenuItem(id);
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo out) {
            InputConnection ic = super.onCreateInputConnection(out);
            if (ic == null) return null;
            out.contentMimeTypes = new String[]{"image/*"};
            return new InputConnectionWrapper(ic, false) {
                @Override
                public boolean commitContent(InputContentInfo info, int flags, Bundle opts) {
                    try {
                        if ((flags & InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) info.requestPermission();
                        attach(info.getContentUri());
                        return true;
                    } catch (Exception e) {
                        return false;
                    }
                }
            };
        }
    }

    // ------------------------------------------------------------ Tools.Ui
    @Override
    public boolean confirm(final String title, final String message) {
        final boolean[] answer = {false};
        final CountDownLatch done = new CountDownLatch(1);
        runOnUiThread(new Runnable() {
            public void run() {
                if (isFinishing()) { done.countDown(); return; }
                new AlertDialog.Builder(ChatActivity.this).setTitle(title).setMessage(message)
                        .setPositiveButton(R.string.yes, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) { answer[0] = true; }
                        })
                        .setNegativeButton(R.string.no, null)
                        .setOnDismissListener(new DialogInterface.OnDismissListener() {
                            public void onDismiss(DialogInterface d) { done.countDown(); }
                        }).show();
            }
        });
        try {
            done.await();
        } catch (InterruptedException e) {
            return false;
        }
        return answer[0];
    }

    @Override
    public Uri pickFile() {
        pickLatch = new CountDownLatch(1);
        picked = null;
        runOnUiThread(new Runnable() {
            public void run() {
                pick(PICK_FOR_TOOL);
            }
        });
        try {
            pickLatch.await(5, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException ignored) {
        }
        return picked;
    }

    static boolean hasClipUri(ClipDescription d) {
        return d != null && !d.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN);
    }
}
