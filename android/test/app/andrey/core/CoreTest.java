package app.andrey.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class CoreTest {
    // ------------------------------------------------------------------ calculator
    @Test
    public void calcIsExact() {
        assertEquals("1081", Calc.evaluate("23*47"));
        assertEquals("1081", Calc.evaluate("23 × 47"));
        assertEquals("0.3", Calc.evaluate("0.1 + 0.2"));
        assertEquals("1024", Calc.evaluate("2^10"));
        assertEquals("20", Calc.evaluate("(2+3)*4"));
        assertEquals("14", Calc.evaluate("2(3+4)"));
        assertEquals("30", Calc.evaluate("20% of 150"));
        assertEquals("-8", Calc.evaluate("-2^3"));
        assertEquals("12", Calc.evaluate("sqrt(144)"));
        assertEquals("120", Calc.evaluate("5!"));
        assertEquals("2500", Calc.evaluate("2 000 + 500"));
        assertEquals("3.14", Calc.evaluate("round(pi; 2)"));
        assertTrue(Calc.evaluate("1/3").startsWith("0.333333333333333333333333333333333"));
        assertTrue(Calc.evaluate("sqrt(2)").startsWith("1.41421356237309504880168872420969"));
        assertEquals("0.5", Calc.evaluate("2^-1"));
    }

    @Test
    public void calcReportsErrors() {
        for (String bad : new String[]{"1/0", "2+", "(1+2", "foo(3)", "1 $ 2"}) {
            try {
                Calc.evaluate(bad);
                fail("expected an error for " + bad);
            } catch (RuntimeException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ API keys
    @Test
    public void findsPastedKeys() {
        String k = "sk-ant-api03-AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcdEFGH";
        assertEquals(k, Keys.find(k));
        assertEquals(k, Keys.find("  \"" + k + "\"\n"));
        assertEquals(k, Keys.find("my key is " + k + " thanks"));
        assertEquals(k, Keys.find(k.substring(0, 30) + "\n" + k.substring(30)));
        assertEquals(null, Keys.find("what's the weather in Leeds?"));
        assertEquals(null, Keys.find("sk-ant-short"));
        assertEquals("sk-ant-…EFGH", Keys.mask(k));
    }

    // ------------------------------------------------------------------ model downloads
    private static java.io.File tmpFile(String dir, String name, long len) throws Exception {
        java.io.File d = new java.io.File(System.getProperty("java.io.tmpdir"), "dl-test-" + dir);
        d.mkdirs();
        java.io.File f = new java.io.File(d, name);
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "rw")) { r.setLength(len); }
        return f;
    }

    @Test
    public void reservedSpaceIsNotAFinishedFile() throws Exception {
        // Android reserves the whole file when a download starts: full length on disk, 30% actually here.
        // This must stay "downloading 30%" and must never be checked, deleted or restarted.
        java.io.File f = tmpFile("reserved", "model.gguf", 1000);
        String dir = f.getParent();
        Downloads.Want w = new Downloads.Want("model.gguf", 1000, dir + "/final/model.gguf", f.getPath(), false);
        Downloads.Plan p = Downloads.decide(Arrays.asList(w), Arrays.asList(new Downloads.Job(1, Downloads.RUNNING, f.getPath(), 300, 1000)), true);
        assertTrue(p.active);
        assertEquals(30, p.percent());
        assertTrue(p.check.isEmpty());
        assertTrue(p.remove.isEmpty());
        assertTrue(p.enqueue.isEmpty());
        // paused waiting for Wi-Fi: same
        p = Downloads.decide(Arrays.asList(w), Arrays.asList(new Downloads.Job(1, Downloads.PAUSED, f.getPath(), 300, 1000)), false);
        assertTrue(p.paused);
        assertTrue(p.check.isEmpty());
    }

    @Test
    public void finishedDownloadsAreCheckedTheRightWay() throws Exception {
        java.io.File f = tmpFile("finished", "model.gguf", 1000);
        String dir = f.getParent();
        Downloads.Want w = new Downloads.Want("model.gguf", 1000, dir + "/final-model.gguf", f.getPath(), false);
        // the downloader says it's done: a size check is enough
        Downloads.Plan p = Downloads.decide(Arrays.asList(w), Arrays.asList(new Downloads.Job(1, Downloads.SUCCESSFUL, f.getPath(), 1000, 1000)), false);
        assertEquals(1, p.check.size());
        assertEquals(Downloads.SIZE, p.check.get(0)[4]);
        assertEquals(dir + "/final-model.gguf", p.check.get(0)[2]);
        // every byte is here but the job still says "running": the fingerprint decides
        p = Downloads.decide(Arrays.asList(w), Arrays.asList(new Downloads.Job(1, Downloads.RUNNING, f.getPath(), 1000, 1000)), false);
        assertEquals(Downloads.SHA, p.check.get(0)[4]);
        assertEquals(100, p.percent());
        // a duplicate next to a finished job goes
        java.io.File dup = tmpFile("finished", "model-1.gguf", 1000);
        p = Downloads.decide(Arrays.asList(w), Arrays.asList(new Downloads.Job(1, Downloads.SUCCESSFUL, f.getPath(), 1000, 1000),
                new Downloads.Job(2, Downloads.RUNNING, dup.getPath(), 200, 1000)), false);
        assertTrue(p.remove.contains(2L));
        assertTrue(p.enqueue.isEmpty());
        // a full-size file with no job (left by an older version): only its fingerprint can tell
        java.io.File old = tmpFile("finished", "old.gguf", 500);
        Downloads.Want w2 = new Downloads.Want("old.gguf", 500, old.getPath(), dir + "/dl/old.gguf", false);
        p = Downloads.decide(Arrays.asList(w2), new ArrayList<Downloads.Job>(), false);
        assertEquals(Downloads.SHA, p.check.get(0)[4]);
        // once checked, it's ready and leftover jobs are forgotten without deleting the file
        w2.finalOk = true;
        p = Downloads.decide(Arrays.asList(w2), Arrays.asList(new Downloads.Job(9, Downloads.RUNNING, old.getPath(), 500, 500)), false);
        assertTrue(p.ready);
        assertTrue(p.forget.contains(9L));
        assertTrue(p.remove.isEmpty());
    }

    @Test
    public void duplicatesFailuresAndRestarts() throws Exception {
        java.io.File f = tmpFile("dups", "model.gguf", 1000);
        String dir = f.getParent();
        Downloads.Want w = new Downloads.Want("model.gguf", 1000, dir + "/final.gguf", f.getPath(), false);
        // two live jobs for one file: keep the one further along, never start a third
        Downloads.Plan p = Downloads.decide(Arrays.asList(w), Arrays.asList(new Downloads.Job(5, Downloads.RUNNING, f.getPath(), 400, 1000),
                new Downloads.Job(6, Downloads.PENDING, f.getPath(), 0, 1000)), true);
        assertEquals(Arrays.asList(6L), p.remove);
        assertTrue(p.enqueue.isEmpty());
        assertEquals(40, p.percent());
        // failed: report it; start again only when asked
        Downloads.Job failed = new Downloads.Job(7, Downloads.FAILED, f.getPath(), 400, 1000);
        failed.reason = 404;
        p = Downloads.decide(Arrays.asList(w), Arrays.asList(failed), false);
        assertTrue(p.failed);
        assertTrue(p.enqueue.isEmpty());
        p = Downloads.decide(Arrays.asList(w), Arrays.asList(failed), true);
        assertEquals(1, p.enqueue.size());
        assertTrue(p.remove.contains(7L));
    }

    // ------------------------------------------------------------------ physics
    private static World world() {
        return new World(1080, 2340, 2200, 300);
    }

    @Test
    public void ballBouncesAndRests() {
        World w = world();
        Ball b = new Ball(30);
        b.throwFrom(500, 800, 2500, -1500);
        double maxX = 0;
        for (int i = 0; i < 60 * 20; i++) {
            b.step(1 / 60.0, w);
            maxX = Math.max(maxX, b.x);
            assertTrue(b.x >= b.r - 1e-6 && b.x <= w.width - b.r + 1e-6);
            assertTrue(b.y <= w.floorY - b.r + 1e-6);
        }
        assertEquals(w.width - b.r, maxX, 1.0); // it reached the right wall and bounced
        assertTrue("ball should come to rest", b.resting());
        assertEquals(w.floorY - b.r, b.y, 0.5);
    }

    private static void run(Brain br, World w, Ball ball, double seconds, double[] clock) {
        for (int i = 0; i < seconds * 60; i++) {
            clock[0] += 1 / 60.0;
            br.tick(clock[0], 1 / 60.0, w, ball);
        }
    }

    @Test
    public void fallsAndLandsOnTheFloor() {
        World w = world();
        Brain br = new Brain(1);
        br.place(400, 300);
        double[] t = {0};
        run(br, w, null, 2, t);
        assertTrue(br.grounded);
        assertEquals(w.floorY, br.y, 0.01);
        assertTrue(br.drainEvents().contains("landed"));
    }

    @Test
    public void dragAndThrow() {
        World w = world();
        Brain br = new Brain(2);
        br.place(400, w.floorY);
        double[] t = {0};
        run(br, w, null, 1, t);
        br.startDrag(500, 900);
        br.drag(520, 880);
        assertEquals(Brain.Mode.DRAGGED, br.mode);
        assertEquals("jump", br.pose);
        br.release(800, -400);
        run(br, w, null, 3, t);
        assertTrue(br.grounded);
        assertTrue(br.x > 520);
    }

    @Test
    public void climbsOntoTheChatBoxAndFallsWhenItCloses() {
        World w = world();
        Brain br = new Brain(3);
        br.place(300, w.floorY);
        double[] t = {0};
        run(br, w, null, 1, t);
        World.Platform chat = w.setPlatform("chat", 0, w.width, 1500);
        br.climbOnto(chat);
        run(br, w, null, 4, t);
        assertTrue(br.grounded);
        assertEquals(chat, br.on);
        assertEquals(1500, br.y, 0.01);
        // the keyboard opens: the box moves up and Andrey rides along
        w.setPlatform("chat", 0, w.width, 1100);
        run(br, w, null, 0.2, t);
        assertEquals(1100, br.y, 0.01);
        w.removePlatform("chat");
        run(br, w, null, 3, t);
        assertEquals(w.floorY, br.y, 0.01);
        assertTrue(br.on == null);
    }

    @Test
    public void playsFetch() {
        World w = world();
        Brain br = new Brain(4);
        br.place(200, w.floorY);
        Ball ball = new Ball(28);
        double[] t = {0};
        run(br, w, ball, 1, t);
        br.interacted();
        ball.throwFrom(600, 1200, 900, -600); // thrown from x=600 by the user
        boolean caught = false, returned = false;
        for (int i = 0; i < 60 * 25 && !returned; i++) {
            t[0] += 1 / 60.0;
            ball.step(1 / 60.0, w);
            br.tick(t[0], 1 / 60.0, w, ball);
            for (String e : br.drainEvents()) {
                if (e.equals("caught")) caught = true;
                if (e.equals("ball_returned")) returned = true;
            }
        }
        assertTrue("Andrey catches the ball", caught);
        assertTrue("and brings it back", returned);
        assertEquals(600, br.x, 40);
        assertFalse(ball.heldByAndrey);
    }

    @Test
    public void scoldsAndPushes() {
        World w = world();
        Brain br = new Brain(5);
        br.place(200, w.floorY);
        double[] t = {0};
        run(br, w, null, 1, t);
        br.scold(700, true);
        boolean crossed = false, pushed = false;
        double pushX = -1;
        for (int i = 0; i < 60 * 8 && !pushed; i++) {
            t[0] += 1 / 60.0;
            br.tick(t[0], 1 / 60.0, w, null);
            if ("arms_crossed".equals(br.pose)) crossed = true;
            if (br.drainEvents().contains("push")) { pushed = true; pushX = br.x; }
        }
        assertTrue(crossed);
        assertTrue(pushed);
        assertEquals(700, pushX, 3);
    }

    @Test
    public void napsWhenLeftAlone() {
        World w = world();
        Brain br = new Brain(6);
        br.napAfterSeconds = 5;
        br.place(500, w.floorY);
        double[] t = {0};
        run(br, w, null, 30, t);
        assertEquals(Brain.Mode.NAP, br.mode);
        assertEquals("nap", br.pose);
        br.wakeUp();
        run(br, w, null, 0.1, t);
        assertTrue(br.mode != Brain.Mode.NAP);
    }

    @Test
    public void wandersAndUsesManyPoses() {
        World w = world();
        Brain br = new Brain(7);
        br.place(500, w.floorY);
        java.util.Set<String> poses = new java.util.HashSet<>();
        double[] t = {0};
        for (int i = 0; i < 60 * 150; i++) {
            t[0] += 1 / 60.0;
            if (i % 600 == 0) br.interacted(); // someone pokes him now and then
            br.tick(t[0], 1 / 60.0, w, null);
            if (br.pose != null) poses.add(br.pose);
            assertTrue(br.x > 0 && br.x < w.width);
        }
        assertTrue(poses.toString(), poses.containsAll(Arrays.asList("idle", "walk", "sit")));
        assertTrue(poses.toString(), poses.contains("peek") || poses.contains("wave") || poses.contains("run"));
    }

    // ------------------------------------------------------------------ office files
    private static File out(String name) {
        File d = new File(System.getProperty("andrey.testOut", System.getProperty("java.io.tmpdir")));
        d.mkdirs();
        return new File(d, name);
    }

    @Test
    public void wordRoundTrip() throws Exception {
        String md = "# Shopping list\n\nThings to buy **today**:\n\n- Milk\n- Bread\n1. First\n2. Second\n\n| Item | Price |\n|---|---|\n| Tea | 2.50 |";
        byte[] doc = Office.docx("Shopping", md);
        Files.write(out("list.docx").toPath(), doc);
        Map<String, byte[]> z = Office.unzip(doc);
        assertTrue(z.containsKey("word/document.xml"));
        String text = Office.extractText("list.docx", doc);
        assertTrue(text, text.contains("# Shopping list"));
        assertTrue(text, text.contains("- Milk"));
        assertTrue(text, text.contains("Tea"));
        List<Office.Edit> edits = new ArrayList<>();
        Office.Edit e = new Office.Edit();
        e.op = "replace"; e.find = "Milk"; e.replace = "Oat milk";
        edits.add(e);
        Office.Edit a = new Office.Edit();
        a.op = "append"; a.text = "## Notes\nDon't forget the eggs.";
        edits.add(a);
        Office.EditResult r = Office.edit("list.docx", doc, edits);
        Files.write(out("list (edited).docx").toPath(), r.data);
        String t2 = Office.extractText("x.docx", r.data);
        assertTrue(t2, t2.contains("Oat milk"));
        assertTrue(t2, t2.contains("Don't forget the eggs."));
        assertTrue(r.notes.toString(), r.notes.get(0).startsWith("Replaced 1x"));
    }

    @Test
    public void replaceAcrossRuns() {
        String xml = "<w:body><w:p><w:r><w:t>Hel</w:t></w:r><w:r><w:rPr><w:b/></w:rPr><w:t>lo world</w:t></w:r></w:p></w:body>";
        int[] hits = {0};
        String out = Office.replaceInParagraphs(xml, java.util.regex.Pattern.compile("<w:p[ >].*?</w:p>|<w:p/>", java.util.regex.Pattern.DOTALL),
                "w:t", "Hello", "Goodbye", true, hits);
        assertEquals(1, hits[0]);
        assertEquals("Goodbye world", Office.paraText(out));
    }

    @Test
    public void excelWithFormulas() throws Exception {
        List<List<String>> rows = new ArrayList<>();
        rows.add(Arrays.asList("Item", "Qty", "Price", "Total"));
        rows.add(Arrays.asList("Apples", "3", "0.5", "=B2*C2"));
        rows.add(Arrays.asList("Pears", "2", "0.75", "=B3*C3"));
        rows.add(Arrays.asList("Sum", "", "", "=SUM(D2:D3)"));
        byte[] x = Office.xlsx(Arrays.asList("Budget"), Arrays.asList(rows));
        Files.write(out("budget.xlsx").toPath(), x);
        String text = Office.extractText("budget.xlsx", x);
        assertTrue(text, text.contains("D4: =SUM(D2:D3)"));
        assertTrue(text, text.contains("A2: Apples"));
        List<Office.Edit> edits = new ArrayList<>();
        Office.Edit e = new Office.Edit();
        e.op = "set_cell"; e.sheet = "Budget"; e.cell = "B2"; e.value = "10";
        edits.add(e);
        Office.Edit f = new Office.Edit();
        f.op = "set_cell"; f.cell = "E1"; f.value = "Note";
        edits.add(f);
        Office.Edit g = new Office.Edit();
        g.op = "set_cell"; g.cell = "A7"; g.value = "=D4*2";
        edits.add(g);
        Office.EditResult r = Office.edit("budget.xlsx", x, edits);
        Files.write(out("budget (edited).xlsx").toPath(), r.data);
        String t2 = Office.extractText("budget.xlsx", r.data);
        assertTrue(t2, t2.contains("B2: 10"));
        assertTrue(t2, t2.contains("E1: Note"));
        assertTrue(t2, t2.contains("A7: =D4*2"));
    }

    @Test
    public void slidesWithNotes() throws Exception {
        List<Office.Slide> slides = new ArrayList<>();
        Office.Slide s1 = new Office.Slide();
        s1.title = "Our trip";
        s1.notes = "Say hello";
        slides.add(s1);
        Office.Slide s2 = new Office.Slide();
        s2.title = "Plan";
        s2.bullets = Arrays.asList("Day 1: museum", "  ticket at 10:00", "Day 2: beach");
        s2.notes = "Keep it short";
        slides.add(s2);
        byte[] p = Office.pptx("Trip", slides);
        Files.write(out("trip.pptx").toPath(), p);
        String text = Office.extractText("trip.pptx", p);
        assertTrue(text, text.contains("Day 1: museum"));
        assertTrue(text, text.contains("Speaker notes: Keep it short"));
        assertTrue(Office.str(Office.unzip(p).get("ppt/presentation.xml")).contains("cx=\"12192000\" cy=\"6858000\""));
    }

    @Test
    public void editedNames() {
        assertEquals("report (edited).docx", Office.editedName("report.docx", null));
        assertEquals("report (edited 2).docx", Office.editedName("report.docx", new java.util.function.Predicate<String>() {
            public boolean test(String n) { return n.equals("report (edited).docx"); }
        }));
    }

    // ------------------------------------------------------------------ streams
    @Test
    public void claudeStreamRebuildsBlocks() throws Exception {
        final StringBuilder shown = new StringBuilder();
        ClaudeStream s = new ClaudeStream(new ClaudeStream.Listener() {
            public void onText(String d) { shown.append(d); }
            public void onThinking() {}
            public void onToolInput(String n) {}
        });
        String[] events = {
            "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":5}}}",
            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}",
            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig==\"}}",
            "{\"type\":\"content_block_stop\",\"index\":0}",
            "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
            "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"Let me \"}}",
            "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"check.\"}}",
            "{\"type\":\"content_block_stop\",\"index\":1}",
            "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"calculate\",\"input\":{}}}",
            "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"expression\\\": \\\"23\"}}",
            "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"*47\\\"}\"}}",
            "{\"type\":\"content_block_stop\",\"index\":2}",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":30}}",
            "{\"type\":\"message_stop\"}"
        };
        for (String e : events) s.onEvent(e);
        assertEquals("Let me check.", shown.toString());
        assertEquals("tool_use", s.stopReason);
        List<JSONObject> calls = s.toolCalls();
        assertEquals(1, calls.size());
        assertEquals("23*47", calls.get(0).getJSONObject("input").getString("expression"));
        JSONArray echo = s.echoContent();
        assertEquals(3, echo.length());
        assertEquals("sig==", echo.getJSONObject(0).getString("signature"));
    }

    @Test
    public void claudeStreamHandlesFallbackBoundary() throws Exception {
        ClaudeStream s = new ClaudeStream(null);
        String[] events = {
            "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"model\":\"claude-opus-5-5\"}}",
            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"a\"}}",
            "{\"type\":\"content_block_stop\",\"index\":0}",
            "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"Partial \"}}",
            "{\"type\":\"content_block_stop\",\"index\":1}",
            "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_x\",\"name\":\"notes\",\"input\":{}}}",
            "{\"type\":\"content_block_stop\",\"index\":2}",
            "{\"type\":\"content_block_start\",\"index\":3,\"content_block\":{\"type\":\"fallback\",\"model\":\"claude-opus-4-8\"}}",
            "{\"type\":\"content_block_stop\",\"index\":3}",
            "{\"type\":\"content_block_start\",\"index\":4,\"content_block\":{\"type\":\"text\",\"text\":\"answer\"}}",
            "{\"type\":\"content_block_stop\",\"index\":4}",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}"
        };
        for (String e : events) s.onEvent(e);
        JSONArray echo = s.echoContent();
        // thinking and the unexecuted tool call before the boundary are left out; text and the boundary stay
        assertEquals(3, echo.length());
        assertEquals("text", echo.getJSONObject(0).getString("type"));
        assertEquals("fallback", echo.getJSONObject(1).getString("type"));
        assertEquals("answer", echo.getJSONObject(2).getString("text"));
        assertTrue(s.toolCalls().isEmpty());
        assertEquals("answer", s.text());
    }

    @Test
    public void claudeStreamFlagsBadToolJson() throws Exception {
        ClaudeStream s = new ClaudeStream(null);
        s.onEvent("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t\",\"name\":\"make_file\",\"input\":{}}}");
        s.onEvent("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"name\\\": \\\"a\"}}");
        s.onEvent("{\"type\":\"content_block_stop\",\"index\":0}");
        JSONObject call = s.toolCalls().get(0);
        assertTrue(s.badInput(call));
        assertEquals("{\"name\": \"a", s.rawInput(call));
        assertFalse(s.echoContent().getJSONObject(0).has("_raw_input"));
    }

    @Test
    public void openAiStreamToolCalls() throws Exception {
        OpenAiStream s = new OpenAiStream(null);
        s.onEvent("{\"choices\":[{\"delta\":{\"content\":\"Opening \"}}]}");
        s.onEvent("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"open_app\",\"arguments\":\"{\\\"na\"}}]}}]}");
        s.onEvent("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"me\\\":\\\"Notepad\\\"}\"}}]}}]}");
        s.onEvent("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}");
        s.onEvent("[DONE]");
        assertEquals("tool_calls", s.finishReason);
        JSONObject call = s.toolCalls().get(0);
        assertEquals("open_app", call.getJSONObject("function").getString("name"));
        assertEquals("Notepad", new JSONObject(call.getJSONObject("function").getString("arguments")).getString("name"));
        assertEquals("Opening ", s.message().getString("content"));
    }

    @Test
    public void openAiStreamPromptProgress() throws Exception {
        final long[] last = {-1, -1};
        final StringBuilder text = new StringBuilder();
        OpenAiStream s = new OpenAiStream(new OpenAiStream.Listener() {
            public void onText(String d) { text.append(d); }
            public void onThinking() { }
            public void onProgress(long done, long total) { last[0] = done; last[1] = total; }
        });
        // what llama-server sends with return_progress while it reads a long prompt (2454 tokens were cached)
        s.onEvent("{\"choices\":[{\"finish_reason\":null,\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null}}],\"prompt_progress\":{\"total\":3454,\"cache\":2454,\"processed\":2954,\"time_ms\":100}}");
        assertEquals(500, last[0]);
        assertEquals(1000, last[1]);
        assertEquals("", text.toString());
        s.onEvent("{\"choices\":[{\"finish_reason\":null,\"index\":0,\"delta\":{\"content\":\"Привет!\"}}]}");
        s.onEvent("{\"choices\":[{\"finish_reason\":\"stop\",\"index\":0,\"delta\":{}}]}");
        assertEquals("Привет!", text.toString());
        assertEquals("Привет!", s.message().getString("content"));
    }
}
