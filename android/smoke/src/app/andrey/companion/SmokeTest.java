package app.andrey.companion;

import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;
import static org.junit.Assert.assertFalse;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 27, manifest = "app/AndroidManifest.xml", packageName = "app.andrey.companion")
public class SmokeTest {
    @org.junit.Before
    public void frames() {
        org.robolectric.shadows.ShadowChoreographer.setPostFrameCallbackDelay(16);
    }

    static List<TextView> texts(View v, List<TextView> out) {
        if (v instanceof TextView) out.add((TextView) v);
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) texts(((ViewGroup) v).getChildAt(i), out);
        return out;
    }

    static TextView find(View root, String contains) {
        for (TextView t : texts(root, new ArrayList<TextView>())) if (t.getText().toString().contains(contains)) return t;
        return null;
    }

    @Test
    public void homeScreenStartsAndOpensChat() {
        MainActivity a = Robolectric.setupActivity(MainActivity.class);
        View root = a.getWindow().getDecorView();
        assertNotNull(find(root, "Andrey"));
        // stage runs a few frames without trouble
        for (int i = 0; i < 120; i++) ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS);
        TextView chat = find(root, "Chat");
        assertNotNull(chat);
        chat.performClick();
        Intent next = Shadows.shadowOf(a).getNextStartedActivity();
        assertEquals(ChatActivity.class.getName(), next.getComponent().getClassName());
    }

    private static void provider(String p) {
        App.prefs(RuntimeEnvironment.application).edit().putString("provider", p).apply();
    }

    @Test
    public void chatWithoutKeyExplainsWhatToDo() throws Exception {
        provider("claude");
        ChatActivity c = Robolectric.setupActivity(ChatActivity.class);
        View root = c.getWindow().getDecorView();
        EditText input = null;
        for (TextView t : texts(root, new ArrayList<TextView>())) if (t instanceof EditText) input = (EditText) t;
        assertNotNull(input);
        input.setText("What is 23*47?");
        find(root, "➤").performClick();
        for (int i = 0; i < 50 && ChatSession.get(c).busy; i++) {
            Thread.sleep(50);
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS);
        }
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertNotNull("asks for the API key", find(root, "Claude API key"));
        assertNotNull(find(root, "What is 23*47?"));
    }

    @Test
    public void phoneAiExplainsWhenItCantRun() throws Exception {
        provider("phone");
        ChatActivity c = Robolectric.setupActivity(ChatActivity.class);
        ChatSession.get(c).reset();
        View root = c.getWindow().getDecorView();
        EditText input = null;
        for (TextView t : texts(root, new ArrayList<TextView>())) if (t instanceof EditText) input = (EditText) t;
        input.setText("hello");
        find(root, "➤").performClick();
        for (int i = 0; i < 50 && ChatSession.get(c).busy; i++) {
            Thread.sleep(50);
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS);
        }
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        // no llama-server binary in this test runtime, so it must say so instead of crashing
        assertNotNull(find(root, "on-phone AI"));
        LocalAi.Progress pr = LocalAi.progress(c);
        assertTrue(!pr.running && !LocalAi.ready(c));
    }

    @Test
    public void phoneAiAnswersWithoutLongThinking() throws Exception {
        android.content.Context c = RuntimeEnvironment.application;
        String key = "local_plan_" + LocalAi.model(c).id;
        App.prefs(c).edit().putString(key, new JSONObject().put("model", "Qwen3.5-4B-Q4_K_M.gguf").put("mmproj", "mmproj-F16.gguf").toString()).apply();
        // 1.1.2 used --reasoning-budget 0, which this llama-server ignores when the template opens the thinking
        // block itself: Qwen3.5 then "thought" for thousands of words before answering
        List<String> cmd = LocalAi.command(RuntimeEnvironment.application, false);
        int i = cmd.indexOf("--reasoning");
        assertTrue(i > 0 && cmd.get(i + 1).equals("off"));
        assertFalse(cmd.contains("--reasoning-budget"));
        // the picture part (lots of memory) only loads when the chat has pictures
        assertFalse(cmd.contains("--mmproj"));
        assertTrue(LocalAi.command(RuntimeEnvironment.application, true).contains("--mmproj"));
        App.prefs(c).edit().remove(key).apply();
    }

    @Test
    public void errorsNeverShowNull() {
        // a dropped connection often has no message at all; the chat used to show "null"
        String s = ChatSession.friendly(new java.io.EOFException());
        assertFalse(s, s.contains("null"));
        assertTrue(s, s.contains("EOFException"));
        assertEquals("⚠️ Server said 400", ChatSession.friendly(new java.io.IOException("Server said 400")));
    }

    private static String zerosSha(int n) throws Exception {
        StringBuilder b = new StringBuilder();
        for (byte x : java.security.MessageDigest.getInstance("SHA-256").digest(new byte[n])) b.append(String.format("%02x", x));
        return b.toString();
    }

    @Test
    public void finishedDownloadFromOldVersionBecomesReady() throws Exception {
        // the state 1.1.0 left behind: the files are complete at their final place, the old plan has no fingerprints
        android.content.Context c = RuntimeEnvironment.application;
        LocalAi.Model m = LocalAi.model(c);
        App.prefs(c).edit().putString("local_plan_" + m.id, new JSONObject().put("repo", "unsloth/Qwen3.5-4B-GGUF")
                .put("model", "Qwen3.5-4B-Q4_K_M.gguf").put("model_size", 5000).put("model_sha", zerosSha(5000))
                .put("mmproj", "mmproj-F16.gguf").put("mmproj_size", 700).put("mmproj_sha", zerosSha(700)).toString()).apply();
        for (String[] f : new String[][]{{"Qwen3.5-4B-Q4_K_M.gguf", "5000"}, {"mmproj-F16.gguf", "700"}}) {
            java.io.RandomAccessFile r = new java.io.RandomAccessFile(LocalAi.file(c, m, f[0]), "rw");
            r.setLength(Long.parseLong(f[1]));
            r.close();
        }
        assertFalse(LocalAi.ready(c));
        LocalAi.Progress pr = LocalAi.progress(c);      // full-length files without a job: check before trusting
        assertTrue(pr.checking);
        for (int i = 0; i < 200 && !LocalAi.ready(c); i++) {
            Thread.sleep(50);
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS);
        }
        assertTrue("finished on its own", LocalAi.ready(c));
        assertTrue(LocalAi.canSee(c));
        pr = LocalAi.progress(c);
        assertTrue(pr.ready);
        assertFalse(pr.running);
        LocalAi.delete(c);
    }

    @Test
    public void halfFileFromOldVersionIsNotTrusted() throws Exception {
        // a full-length file whose fingerprint doesn't match (half downloaded, space reserved): not ready, and
        // it's thrown away and fetched again at most a couple of times
        android.content.Context c = RuntimeEnvironment.application;
        LocalAi.Model m = LocalAi.model(c);
        App.prefs(c).edit().putString("local_plan_" + m.id, new JSONObject().put("repo", "unsloth/Qwen3.5-4B-GGUF")
                .put("model", "Qwen3.5-4B-Q4_K_M.gguf").put("model_size", 5000).put("model_sha", zerosSha(4999)).toString()).apply();
        java.io.RandomAccessFile r = new java.io.RandomAccessFile(LocalAi.file(c, m, "Qwen3.5-4B-Q4_K_M.gguf"), "rw");
        r.setLength(5000);
        r.close();
        LocalAi.progress(c);
        for (int i = 0; i < 60; i++) {
            Thread.sleep(50);
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS);
        }
        assertFalse(LocalAi.ready(c));
        assertFalse("the bad file is gone", LocalAi.file(c, m, "Qwen3.5-4B-Q4_K_M.gguf").exists());
        LocalAi.delete(c);
    }

    @Test
    public void settingsShowPhoneAi() {
        provider("phone");
        SettingsActivity s = Robolectric.setupActivity(SettingsActivity.class);
        assertNotNull(find(s.getWindow().getDecorView(), "Qwen3.5"));
    }

    @Test
    public void pastedKeyIsNeverSentToTheAi() throws Exception {
        provider("claude");
        ChatActivity c = Robolectric.setupActivity(ChatActivity.class);
        ChatSession.get(c).reset();
        View root = c.getWindow().getDecorView();
        assertNotNull("the paste-your-key banner shows", find(root, "Paste API key"));
        EditText input = null;
        for (TextView t : texts(root, new ArrayList<TextView>())) if (t instanceof EditText) input = (EditText) t;
        input.setText("sk-ant-api03-AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd");
        find(root, "➤").performClick();
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertTrue("no message was sent", ChatSession.get(c).msgs.isEmpty());
        assertEquals("", input.getText().toString());
    }

    @Test
    public void settingsOpen() {
        provider("claude");
        SettingsActivity s = Robolectric.setupActivity(SettingsActivity.class);
        assertNotNull(find(s.getWindow().getDecorView(), "Distracting apps"));
        assertNotNull(find(s.getWindow().getDecorView(), "Paste API key"));
    }

    @Test
    public void overlayServiceLivesAndLands() {
        ShadowSettings.setCanDrawOverlays(true);
        OverlayService s = Robolectric.setupService(OverlayService.class);
        assertNotNull(OverlayService.instance);
        for (int i = 0; i < 240; i++) ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS);
        assertTrue("Andrey lands on the floor", s.brain.grounded);
        s.say("Hello!", 2000);
        s.chatPanel(0, 1000, 900);
        for (int i = 0; i < 240; i++) ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS);
        s.chatPanel(-1, -1, -1);
        Focus.start(RuntimeEnvironment.application, 1);
        for (int i = 0; i < 120; i++) ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS);
        assertEquals(Focus.FOCUS, Focus.state(RuntimeEnvironment.application));
        Focus.stop(RuntimeEnvironment.application);
        s.onDestroy();
    }

    @Test
    public void toolsWork() throws Exception {
        Tools t = new Tools(RuntimeEnvironment.application);
        Tools.Result r = t.run("calculate", new JSONObject().put("expression", "23*47"));
        assertTrue(r.text, r.text.contains("1081"));
        assertTrue(t.run("calculate", new JSONObject()).error);
        assertTrue(t.run("open_app", new JSONObject().put("name", 5)).error);
        r = t.run("notes", new JSONObject().put("action", "add").put("text", "buy milk"));
        assertTrue(r.text, r.text.startsWith("Note saved"));
        r = t.run("notes", new JSONObject().put("action", "list"));
        assertTrue(r.text, r.text.contains("buy milk"));
        r = t.run("media_control", new JSONObject().put("action", "set_volume").put("percent", 50));
        assertTrue(r.text, r.text.startsWith("Done"));
        r = t.run("focus_timer", new JSONObject().put("action", "status"));
        assertTrue(r.text, r.text.contains("focus"));
        assertEquals(16, Tools.definitions(false).length());
        assertEquals(18, Tools.openAiDefinitions().length());
    }

    @Test
    public void spritesLoad() {
        Sprites sp = Sprites.get(RuntimeEnvironment.application);
        assertTrue(sp.poses.containsKey("walk"));
        assertEquals(8, sp.pose("walk").frames.length);
        assertEquals(21, sp.heads.size());
        assertEquals(21, sp.blinks.size());
        assertNotNull(sp.composed("idle", 0, 100, -50, true, false));
    }
}
