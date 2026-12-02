package app.andrey.companion;

import android.app.ActivityManager;
import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.andrey.core.Downloads;

/**
 * The AI that runs on the phone: Qwen3.5 (GGUF) downloaded once from Hugging Face, served by a
 * llama.cpp server that ships inside the app (lib/arm64-v8a/libllamaserver.so), on 127.0.0.1.
 */
final class LocalAi {
    static final int PORT = 18733;
    static final String BASE = "http://127.0.0.1:" + PORT;
    private static final long IDLE_MS = 20 * 60_000L;

    static final class Model {
        final String id, name, size;
        final String[] repos;

        Model(String id, String name, String size, String... repos) {
            this.id = id;
            this.name = name;
            this.size = size;
            this.repos = repos;
        }
    }

    static final Model[] MODELS = {
            new Model("qwen3.5-4b", "Qwen3.5 4B", "about 3.3 GB",
                    "unsloth/Qwen3.5-4B-GGUF", "Qwen/Qwen3.5-4B-GGUF", "ggml-org/Qwen3.5-4B-GGUF",
                    "bartowski/Qwen_Qwen3.5-4B-GGUF", "lmstudio-community/Qwen3.5-4B-GGUF"),
            new Model("qwen3.5-2b", "Qwen3.5 2B", "about 1.9 GB",
                    "unsloth/Qwen3.5-2B-GGUF", "Qwen/Qwen3.5-2B-GGUF", "ggml-org/Qwen3.5-2B-GGUF",
                    "bartowski/Qwen_Qwen3.5-2B-GGUF", "lmstudio-community/Qwen3.5-2B-GGUF"),
    };

    private LocalAi() {}

    static Model model(Context c) {
        String id = App.prefs(c).p.getString("local_model", MODELS[0].id);
        for (Model m : MODELS) if (m.id.equals(id)) return m;
        return MODELS[0];
    }

    static File dir(Context c, Model m) {
        File d = new File(c.getExternalFilesDir(null), "models/" + m.id);
        d.mkdirs();
        return d;
    }

    // ================================================================ what to download
    /** {repo, model, model_size, model_sha, mmproj, mmproj_size, mmproj_sha} saved after asking Hugging Face. */
    static JSONObject plan(Context c, Model m) {
        try {
            String s = App.prefs(c).p.getString("local_plan_" + m.id, null);
            return s == null ? null : new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** Ask Hugging Face which files a repo has; pick the Q4_K_M model and the picture projector. */
    static JSONObject resolve(Context c, Model m, String onlyRepo) throws IOException {
        String custom = App.prefs(c).p.getString("local_repo", "").trim();
        List<String> repos = new ArrayList<>();
        if (onlyRepo != null) repos.add(onlyRepo);
        else {
            if (!custom.isEmpty()) repos.add(custom);
            for (String r : m.repos) repos.add(r);
        }
        StringBuilder tried = new StringBuilder();
        for (String repo : repos) {
            try {
                JSONObject info = new JSONObject(Tools.httpGet("https://huggingface.co/api/models/" + repo + "?blobs=true", 4_000_000));
                Object gated = info.opt("gated");
                if (gated != null && !Boolean.FALSE.equals(gated) && !"false".equals(String.valueOf(gated))) {
                    tried.append(repo).append(" (needs a login) ");
                    continue;
                }
                JSONArray sib = info.getJSONArray("siblings");
                JSONObject best = null, proj = null;
                int projRank = 99;
                for (int i = 0; i < sib.length(); i++) {
                    JSONObject f = sib.getJSONObject(i);
                    String low = f.getString("rfilename").toLowerCase(Locale.ROOT);
                    if (!low.endsWith(".gguf")) continue;
                    if (low.contains("mmproj")) {
                        int rank = low.contains("f16") && !low.contains("bf16") ? 0 : low.contains("q8_0") ? 1 : low.contains("bf16") ? 2 : 3;
                        if (rank < projRank) { projRank = rank; proj = f; }
                    } else if (low.contains("q4_k_m") && (best == null || low.length() < best.getString("rfilename").length())) {
                        best = f;
                    }
                }
                if (best == null) {
                    tried.append(repo).append(" (no Q4_K_M file) ");
                    continue;
                }
                JSONObject plan = new JSONObject().put("repo", repo).put("model", best.getString("rfilename"))
                        .put("model_size", size(best)).put("model_sha", sha(best));
                if (proj != null) plan.put("mmproj", proj.getString("rfilename")).put("mmproj_size", size(proj)).put("mmproj_sha", sha(proj));
                App.prefs(c).edit().putString("local_plan_" + m.id, plan.toString()).apply();
                return plan;
            } catch (Exception e) {
                tried.append(repo).append(" (").append(e.getMessage()).append(") ");
            }
        }
        throw new IOException("Couldn't find " + m.name + " on Hugging Face. Tried: " + tried.toString().trim());
    }

    private static long size(JSONObject f) {
        JSONObject lfs = f.optJSONObject("lfs");
        return lfs != null && lfs.optLong("size") > 0 ? lfs.optLong("size") : f.optLong("size", 0);
    }

    private static String sha(JSONObject f) {
        JSONObject lfs = f.optJSONObject("lfs");
        return lfs == null ? "" : lfs.optString("sha256", "");
    }

    // ================================================================ downloading
    static final class Progress {
        long done, total;
        boolean running, failed, ready, paused, checking;
        String message = "";

        int percent() {
            return total <= 0 ? 0 : (int) Math.min(100, done * 100 / total);
        }
    }

    /** Where a finished file lives (the server reads it from here). */
    static File file(Context c, Model m, String name) {
        return name == null || name.isEmpty() ? null : new File(dir(c, m), new File(name).getName());
    }

    /** Where Android's downloader writes it first; it's checked before it moves next to the others. */
    static File dlFile(Context c, Model m, String name) {
        return new File(new File(dir(c, m), "dl"), new File(name).getName());
    }

    /** Same file, same spelling (/sdcard vs /storage/emulated/0 and the like). */
    static String canon(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return f.getAbsolutePath();
        }
    }

    private static String marker(File f) {
        return f.length() + ":" + f.lastModified();
    }

    /** The final file is there, the right size, and its fingerprint was checked. */
    private static boolean finalOk(Context c, File f, long size) {
        return f != null && f.exists() && (size <= 0 || f.length() == size)
                && marker(f).equals(App.prefs(c).p.getString("ok_" + f.getAbsolutePath(), ""));
    }

    private static List<Downloads.Want> wants(Context c, Model m, JSONObject plan) {
        List<Downloads.Want> out = new ArrayList<>();
        if (plan == null) return out;
        for (String key : new String[]{"model", "mmproj"}) {
            String name = plan.optString(key, "");
            if (name.isEmpty()) continue;
            long size = plan.optLong(key + "_size");
            File fin = file(c, m, name);
            out.add(new Downloads.Want(name, size, canon(fin), canon(dlFile(c, m, name)), finalOk(c, fin, size)));
        }
        return out;
    }

    /** All of this app's download jobs, with where they write. */
    private static List<Downloads.Job> jobs(Context c) {
        List<Downloads.Job> out = new ArrayList<>();
        DownloadManager dm = c.getSystemService(DownloadManager.class);
        try (Cursor cur = dm.query(new DownloadManager.Query())) {
            while (cur != null && cur.moveToNext()) {
                long id = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
                String path = App.prefs(c).p.getString("job_" + id, null);
                String lu = cur.getString(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI));
                if (lu != null && lu.startsWith("file:")) path = Uri.parse(lu).getPath();
                if (path == null) continue;
                path = canon(new File(path));
                File f = new File(path);
                Downloads.Job j = new Downloads.Job(id, cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)), path,
                        cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)), f.exists() ? f.length() : -1);
                j.reason = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
                out.add(j);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static boolean ready(Context c) {
        Model m = model(c);
        List<Downloads.Want> ws = wants(c, m, plan(c, m));
        if (ws.isEmpty()) return false;
        // the model itself is enough to chat; the picture part can still be on its way
        for (Downloads.Want w : ws) if (!w.name.toLowerCase(Locale.ROOT).contains("mmproj") && !w.finalOk) return false;
        return true;
    }

    static boolean canSee(Context c) {
        Model m = model(c);
        JSONObject p = plan(c, m);
        if (p == null || !p.has("mmproj")) return false;
        return finalOk(c, file(c, m, p.optString("mmproj")), p.optLong("mmproj_size"));
    }

    static boolean downloading(Context c) {
        Progress p = progress(c);
        return p.running || p.paused || p.checking;
    }

    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static volatile boolean checking;
    private static volatile long checkDone, checkTotal;

    /** Start (or carry on with) the one-time download. */
    static void download(final Context c, final Runnable onError) {
        // the user asked: start fresh counts of automatic retries
        android.content.SharedPreferences.Editor e = App.prefs(c).edit().remove("local_error");
        for (String k : App.prefs(c).p.getAll().keySet()) if (k.startsWith("attempts_")) e.remove(k);
        e.apply();
        reconcileAsync(c, true, onError);
    }

    /** Bring the downloads up to date in the background (finish, check, tidy up). Safe to call often. */
    static void reconcileAsync(final Context c, final boolean wantDownload, final Runnable onError) {
        // one at a time: a check of a 3 GB file takes a while and the screen asks every second
        if (busy.get() && !wantDownload) return;
        busy.set(true);
        worker.submit(new Runnable() {
            public void run() {
                try {
                    reconcile(c.getApplicationContext(), wantDownload);
                } catch (Exception e) {
                    App.prefs(c).edit().putString("local_error", e.getMessage()).apply();
                    if (onError != null) App.main.post(onError);
                } finally {
                    busy.set(false);
                }
            }
        });
    }

    private static final java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean();

    private static synchronized void reconcile(Context c, boolean wantDownload) throws Exception {
        Model m = model(c);
        JSONObject plan = plan(c, m);
        if (plan == null) {
            if (!wantDownload) return;
            plan = resolve(c, m, null);
        } else if (plan.optString("model_sha", "").isEmpty()) {
            // made by an older version: fetch the fingerprints so the files can be checked
            try {
                plan = resolve(c, m, plan.getString("repo"));
            } catch (Exception ignored) {
            }
        }
        List<Downloads.Want> ws = wants(c, m, plan);
        Downloads.Plan p = Downloads.decide(ws, jobs(c), wantDownload);
        DownloadManager dm = c.getSystemService(DownloadManager.class);
        // 1. finished files: check them and move them into place
        boolean retry = false;
        for (String[] chk : p.check) {
            long id = Long.parseLong(chk[0]);
            File from = new File(chk[1]), to = new File(chk[2]);
            String key = chk[3].equals(plan.optString("model")) ? "model" : "mmproj";
            String want = plan.optString(key + "_sha", "");
            boolean good;
            if (Downloads.SIZE.equals(chk[4])) {
                good = true; // Android's downloader finished it and the size is exact
            } else if (!want.isEmpty()) {
                good = want.equalsIgnoreCase(sha256(from));
            } else if (id >= 0) {
                good = true; // every byte arrived and there's no fingerprint to compare with
            } else {
                continue; // a file from an older version and no fingerprint yet: leave it, try again later
            }
            if (good) {
                if (!from.getAbsolutePath().equals(to.getAbsolutePath())) {
                    if (to.exists()) to.delete();
                    to.getParentFile().mkdirs();
                    if (!from.renameTo(to)) throw new IOException("Couldn't move " + from.getName() + " into place");
                }
                App.prefs(c).edit().putString("ok_" + to.getAbsolutePath(), marker(to)).apply();
                if (id >= 0) {
                    if (to.getAbsolutePath().equals(from.getAbsolutePath())) forget(dm, id, to);
                    else dm.remove(id); // its file has moved, so nothing is deleted
                }
            } else {
                // damaged: throw it away and fetch it again, but only a couple of times by itself
                if (id >= 0) dm.remove(id);
                from.delete();
                int tries = App.prefs(c).p.getInt("attempts_" + chk[3], 0);
                if (tries < 2) {
                    App.prefs(c).edit().putString("local_error", c.getString(R.string.local_damaged)).apply();
                    retry = true;
                } else {
                    App.prefs(c).edit().putString("local_error", c.getString(R.string.local_keeps_failing)).apply();
                }
            }
        }
        if (retry && !wantDownload) {
            reconcile(c, true);
            return;
        }
        // 2. tidy up duplicates and leftovers
        for (long id : p.remove) dm.remove(id);
        for (long id : p.forget) {
            for (Downloads.Job j : jobs(c)) if (j.id == id) forget(dm, id, new File(j.path));
        }
        for (String path : p.deleteFiles) new File(path).delete();
        // 3. start what's missing (never a second copy of a running download)
        boolean mobile = App.prefs(c).p.getBoolean("local_mobile_data", false);
        for (Downloads.Want w : p.enqueue) {
            File dest = new File(w.dlPath);
            dest.getParentFile().mkdirs();
            Uri src = Uri.parse("https://huggingface.co/" + plan.getString("repo") + "/resolve/main/" + Uri.encode(w.name, "/") + "?download=true");
            DownloadManager.Request r = new DownloadManager.Request(src)
                    .setTitle("Andrey: " + m.name + (w.name.toLowerCase(Locale.ROOT).contains("mmproj") ? " (pictures)" : ""))
                    .setDescription(c.getString(R.string.local_dl_desc))
                    .setDestinationInExternalFilesDir(c, null, "models/" + m.id + "/dl/" + dest.getName())
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setAllowedOverRoaming(false)
                    .setAllowedNetworkTypes(mobile ? DownloadManager.Request.NETWORK_WIFI | DownloadManager.Request.NETWORK_MOBILE
                            : DownloadManager.Request.NETWORK_WIFI);
            r.setAllowedOverMetered(mobile);
            if (wantDownload && w.size > 0) {
                StatFs st = new StatFs(dir(c, m).getAbsolutePath());
                if (st.getAvailableBytes() < w.size + 300_000_000L) {
                    throw new IOException(String.format(Locale.US, "Not enough free space: need %.1f GB, the phone has %.1f GB free.",
                            w.size / 1e9, st.getAvailableBytes() / 1e9));
                }
            }
            long id = dm.enqueue(r);
            App.prefs(c).edit().putString("job_" + id, canon(dest))
                    .putInt("attempts_" + w.name, App.prefs(c).p.getInt("attempts_" + w.name, 0) + 1).apply();
        }
        if (Downloads.decide(wants(c, m, plan), jobs(c), false).ready) App.prefs(c).edit().remove("local_error").apply();
    }

    /** Remove a download job but keep its (finished) file: Android deletes a job's file when the job goes. */
    private static void forget(DownloadManager dm, long id, File keep) {
        File aside = new File(keep.getParentFile(), keep.getName() + ".keep");
        boolean moved = keep.exists() && keep.renameTo(aside);
        try {
            dm.remove(id);
        } finally {
            if (moved) aside.renameTo(keep);
        }
    }

    private static String sha256(File f) throws Exception {
        checking = true;
        checkDone = 0;
        checkTotal = f.length();
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
                checkDone += n;
            }
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(String.format(Locale.US, "%02x", x));
            return b.toString();
        } finally {
            checking = false;
        }
    }

    /** Quick look for the screen: nothing heavy happens here. */
    static Progress progress(Context c) {
        Progress out = new Progress();
        Model m = model(c);
        JSONObject plan = plan(c, m);
        String err = App.prefs(c).p.getString("local_error", null);
        Downloads.Plan p = Downloads.decide(wants(c, m, plan), jobs(c), false);
        out.done = p.done;
        out.total = p.total;
        out.running = p.active;
        out.paused = p.paused;
        out.ready = p.ready;
        out.checking = checking || !p.check.isEmpty();
        if (checking && checkTotal > 0) out.message = c.getString(R.string.local_checking_pct, (int) (checkDone * 100 / checkTotal));
        else if (out.checking) out.message = c.getString(R.string.local_checking);
        else if (p.paused) out.message = c.getString(R.string.local_wait_wifi);
        if (p.failed) {
            out.failed = true;
            out.message = c.getString(R.string.local_failed, p.failReason);
        } else if (err != null && !p.ready && !p.active) {
            out.failed = true;
            out.message = err;
        }
        // finished files that still need their fingerprint check, or leftovers to clear: do it now
        if (!p.check.isEmpty() || !p.remove.isEmpty() || !p.forget.isEmpty()) reconcileAsync(c, false, null);
        return out;
    }

    static void cancel(Context c) {
        DownloadManager dm = c.getSystemService(DownloadManager.class);
        Model m = model(c);
        for (Downloads.Job j : jobs(c)) {
            if (j.path == null || !j.path.contains("/models/")) continue;
            File f = new File(j.path);
            // keep files that are already finished and checked
            if (finalOk(c, f, f.length()) || App.prefs(c).p.contains("ok_" + j.path)) forget(dm, j.id, f);
            else dm.remove(j.id);
        }
        File[] left = new File(dir(c, m), "dl").listFiles();
        if (left != null) for (File f : left) f.delete();
        App.prefs(c).edit().remove("local_error").apply();
    }

    static void delete(Context c) {
        stop();
        cancel(c);
        Model m = model(c);
        File[] fs = dir(c, m).listFiles();
        if (fs != null) for (File f : fs) if (f.isFile()) f.delete();
        App.prefs(c).edit().remove("local_plan_" + m.id).apply();
    }

    static String sizeText(long bytes) {
        return String.format(Locale.US, "%.1f GB", bytes / 1e9);
    }

    static long ramBytes(Context c) {
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(mi);
        return mi.totalMem;
    }

    // ================================================================ the server process
    private static Process proc;
    private static boolean procVision;
    private static volatile long lastUse;
    private static boolean idleCheckScheduled;

    interface Status {
        void step(String s);
    }

    /** True if the phone's CPU has the dot-product instructions the fast build uses. */
    static boolean hasDotprod() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("Features") && line.contains("asimddp")) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    static File binary(Context c) {
        String dir = c.getApplicationInfo().nativeLibraryDir;
        File fast = new File(dir, "libllamaserver.so"), base = new File(dir, "libllamaserver_base.so");
        if (hasDotprod() && fast.exists()) return fast;
        return base.exists() ? base : fast;
    }

    static boolean supported(Context c) {
        return binary(c).exists();
    }

    /** The command line that starts the server: thinking off (it made answers take many minutes), pictures only when needed. */
    static List<String> command(Context c, boolean vision) {
        Model m = model(c);
        JSONObject plan = plan(c, m);
        if (plan == null) plan = new JSONObject();
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(2, Math.min(4, cores / 2));
        List<String> cmd = new ArrayList<>();
        cmd.add(binary(c).getAbsolutePath());
        cmd.add("-m");
        cmd.add(file(c, m, plan.optString("model")).getAbsolutePath());
        if (vision) {
            cmd.add("--mmproj");
            cmd.add(file(c, m, plan.optString("mmproj")).getAbsolutePath());
        }
        String[] rest = {"--host", "127.0.0.1", "--port", String.valueOf(PORT), "--ctx-size", "8192", "--threads", String.valueOf(threads),
                "--jinja", "--reasoning", "off", "--parallel", "1", "--no-webui", "--alias", m.id};
        for (String s : rest) cmd.add(s);
        return cmd;
    }

    /**
     * Start the server if it's asleep. {@code vision}: the chat has pictures, so load the picture part too
     * (it takes a lot of memory, so it's only loaded when needed).
     */
    static synchronized void ensureRunning(Context c, Status status, boolean vision) throws IOException {
        lastUse = System.currentTimeMillis();
        scheduleIdleCheck();
        vision = vision && canSee(c);
        if (proc != null && alive(proc) && (procVision || !vision) && health() == 200) return;
        if (!supported(c)) throw new IOException(c.getString(R.string.local_unsupported));
        if (!ready(c)) throw new IOException(c.getString(R.string.local_not_ready));
        Model m = model(c);
        stop();
        if (status != null) status.step("🧠 " + c.getString(R.string.local_waking, m.name));
        File log = new File(c.getCacheDir(), "llama-server.log");
        ProcessBuilder pb = new ProcessBuilder(command(c, vision)).redirectErrorStream(true).redirectOutput(log);
        pb.environment().put("HOME", c.getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
        proc = pb.start();
        procVision = vision;
        warmed = null;
        long deadline = System.currentTimeMillis() + 240_000;
        while (System.currentTimeMillis() < deadline) {
            if (!alive(proc)) throw new IOException(c.getString(R.string.local_crashed) + "\n" + tail(log, 6));
            if (health() == 200) {
                lastUse = System.currentTimeMillis();
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                throw new IOException("interrupted");
            }
        }
        stop();
        throw new IOException(c.getString(R.string.local_too_slow) + "\n" + tail(log, 6));
    }

    private static volatile boolean warming;
    private static volatile String warmed; // the instructions already read by the running server

    static boolean warming() {
        return warming;
    }

    /**
     * Wake the server and have it read the long instructions (Andrey's prompt and the tool list, ~2,500
     * tokens) before the first message, so the first answer doesn't wait for them. The server keeps what it
     * has read, and the real request picks up from there.
     */
    static void prewarm(final Context c, final JSONObject chatBody) {
        if (warming || !supported(c) || !ready(c)) return;
        final String key = chatBody.toString();
        if (key.equals(warmed) && running()) return;
        warming = true;
        new Thread(new Runnable() {
            public void run() {
                begin();
                try {
                    ensureRunning(c, null, false);
                    // render the prompt with the server's own template, keep only the part before the user's message
                    JSONObject r = new JSONObject(post("/apply-template", chatBody.toString(), 60_000));
                    String prompt = r.getString("prompt");
                    int cut = prompt.lastIndexOf("<|im_start|>user");
                    if (cut <= 0) return;
                    post("/completion", new JSONObject().put("prompt", prompt.substring(0, cut)).put("n_predict", 0)
                            .put("cache_prompt", true).toString(), 600_000);
                    warmed = key;
                } catch (Exception ignored) {
                    // only a head start: the real request does all of this anyway
                } finally {
                    end();
                    warming = false;
                }
            }
        }, "andrey-warmup").start();
    }

    private static String post(String path, String body, int timeoutMs) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(BASE + path).openConnection();
        h.setRequestMethod("POST");
        h.setDoOutput(true);
        h.setConnectTimeout(5000);
        h.setReadTimeout(timeoutMs);
        h.setRequestProperty("content-type", "application/json");
        byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        h.setFixedLengthStreamingMode(b.length);
        try (java.io.OutputStream o = h.getOutputStream()) {
            o.write(b);
        }
        if (h.getResponseCode() >= 400) throw new IOException("HTTP " + h.getResponseCode());
        try (java.io.InputStream in = h.getInputStream()) {
            return new String(app.andrey.core.Office.readAll(in), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            h.disconnect();
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();

    /** A request to the server starts / ends: the server is never put to sleep in between. */
    static void begin() {
        inFlight.incrementAndGet();
        lastUse = System.currentTimeMillis();
    }

    static void end() {
        inFlight.decrementAndGet();
        lastUse = System.currentTimeMillis();
    }

    /** True if the server was running and has stopped by itself (Android closed it, or it crashed). */
    static synchronized boolean died() {
        return proc != null && !alive(proc);
    }

    static void touch() {
        lastUse = System.currentTimeMillis();
    }

    static synchronized void stop() {
        if (proc != null) {
            proc.destroy();
            proc = null;
        }
    }

    static boolean running() {
        return proc != null && alive(proc);
    }

    private static void scheduleIdleCheck() {
        if (idleCheckScheduled) return;
        idleCheckScheduled = true;
        App.main.postDelayed(new Runnable() {
            public void run() {
                if (proc != null && inFlight.get() == 0 && System.currentTimeMillis() - lastUse > IDLE_MS) stop(); // free the phone's memory
                if (proc != null) App.main.postDelayed(this, 60_000);
                else idleCheckScheduled = false;
            }
        }, 60_000);
    }

    private static boolean alive(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static int health() {
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(BASE + "/health").openConnection();
            h.setConnectTimeout(800);
            h.setReadTimeout(1500);
            int code = h.getResponseCode();
            h.disconnect();
            return code;
        } catch (Exception e) {
            return -1;
        }
    }

    static String tail(File f, int lines) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            List<String> all = new ArrayList<>();
            String l;
            while ((l = r.readLine()) != null) {
                all.add(l);
                if (all.size() > lines) all.remove(0);
            }
            StringBuilder b = new StringBuilder();
            for (String s : all) b.append(s).append('\n');
            return b.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }
}
