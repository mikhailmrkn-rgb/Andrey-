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
    /** {repo, modelFile, modelSize, mmprojFile, mmprojSize} saved after asking Hugging Face. */
    static JSONObject plan(Context c, Model m) {
        try {
            String s = App.prefs(c).p.getString("local_plan_" + m.id, null);
            return s == null ? null : new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** Ask Hugging Face which files a repo has; pick the Q4_K_M model and the picture projector. */
    static JSONObject resolve(Context c, Model m) throws IOException {
        String custom = App.prefs(c).p.getString("local_repo", "").trim();
        List<String> repos = new ArrayList<>();
        if (!custom.isEmpty()) repos.add(custom);
        for (String r : m.repos) repos.add(r);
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
                String best = null, proj = null;
                long bestSize = 0, projSize = 0;
                int projRank = 99;
                for (int i = 0; i < sib.length(); i++) {
                    JSONObject f = sib.getJSONObject(i);
                    String n = f.getString("rfilename");
                    String low = n.toLowerCase(Locale.ROOT);
                    long size = f.optLong("size", 0);
                    if (!low.endsWith(".gguf")) continue;
                    if (low.contains("mmproj")) {
                        int rank = low.contains("f16") && !low.contains("bf16") ? 0 : low.contains("q8_0") ? 1 : low.contains("bf16") ? 2 : 3;
                        if (rank < projRank) { projRank = rank; proj = n; projSize = size; }
                    } else if (low.contains("q4_k_m") && (best == null || n.length() < best.length())) {
                        best = n;
                        bestSize = size;
                    }
                }
                if (best == null) {
                    tried.append(repo).append(" (no Q4_K_M file) ");
                    continue;
                }
                JSONObject plan = new JSONObject().put("repo", repo).put("model", best).put("model_size", bestSize);
                if (proj != null) plan.put("mmproj", proj).put("mmproj_size", projSize);
                App.prefs(c).edit().putString("local_plan_" + m.id, plan.toString()).apply();
                return plan;
            } catch (Exception e) {
                tried.append(repo).append(" (").append(e.getMessage()).append(") ");
            }
        }
        throw new IOException("Couldn't find " + m.name + " on Hugging Face. Tried: " + tried.toString().trim());
    }

    // ================================================================ downloading
    static final class Progress {
        long done, total;
        boolean running, failed, ready, paused;
        String message = "";

        int percent() {
            return total <= 0 ? 0 : (int) Math.min(100, done * 100 / total);
        }
    }

    static File file(Context c, Model m, String name) {
        return name == null ? null : new File(dir(c, m), new File(name).getName());
    }

    static boolean ready(Context c) {
        Model m = model(c);
        JSONObject p = plan(c, m);
        if (p == null) return false;
        File f = file(c, m, p.optString("model"));
        return f != null && f.exists() && (p.optLong("model_size") <= 0 || f.length() == p.optLong("model_size"))
                && !downloading(c);
    }

    static boolean canSee(Context c) {
        Model m = model(c);
        JSONObject p = plan(c, m);
        if (p == null || !p.has("mmproj")) return false;
        File f = file(c, m, p.optString("mmproj"));
        return f != null && f.exists() && (p.optLong("mmproj_size") <= 0 || f.length() == p.optLong("mmproj_size"));
    }

    static boolean downloading(Context c) {
        Progress p = progress(c);
        return p.running || p.paused;
    }

    /** Start (or carry on with) the one-time download. Runs the Hugging Face lookup on a background thread. */
    static void download(final Context c, final Runnable onError) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    Model m = model(c);
                    App.prefs(c).edit().remove("local_error").apply();
                    JSONObject p = plan(c, m);
                    if (p == null) p = resolve(c, m);
                    long need = 0;
                    List<String[]> files = new ArrayList<>();
                    files.add(new String[]{p.getString("model"), String.valueOf(p.optLong("model_size"))});
                    if (p.has("mmproj")) files.add(new String[]{p.getString("mmproj"), String.valueOf(p.optLong("mmproj_size"))});
                    for (String[] f : files) {
                        File local = file(c, m, f[0]);
                        if (!local.exists() || local.length() != Long.parseLong(f[1])) need += Long.parseLong(f[1]);
                    }
                    StatFs st = new StatFs(dir(c, m).getAbsolutePath());
                    if (need > 0 && st.getAvailableBytes() < need + 300_000_000L) {
                        throw new IOException(String.format(Locale.US, "Not enough free space: need %.1f GB, the phone has %.1f GB free.",
                                need / 1e9, st.getAvailableBytes() / 1e9));
                    }
                    DownloadManager dm = c.getSystemService(DownloadManager.class);
                    JSONArray ids = new JSONArray();
                    boolean mobile = App.prefs(c).p.getBoolean("local_mobile_data", false);
                    for (String[] f : files) {
                        File local = file(c, m, f[0]);
                        if (local.exists() && local.length() == Long.parseLong(f[1])) continue;
                        if (local.exists()) local.delete();
                        Uri src = Uri.parse("https://huggingface.co/" + p.getString("repo") + "/resolve/main/" + Uri.encode(f[0], "/") + "?download=true");
                        DownloadManager.Request r = new DownloadManager.Request(src)
                                .setTitle("Andrey: " + m.name + (f[0].toLowerCase(Locale.ROOT).contains("mmproj") ? " (pictures)" : ""))
                                .setDescription(c.getString(R.string.local_dl_desc))
                                .setDestinationInExternalFilesDir(c, null, "models/" + m.id + "/" + local.getName())
                                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                                .setAllowedOverRoaming(false)
                                .setAllowedNetworkTypes(mobile ? DownloadManager.Request.NETWORK_WIFI | DownloadManager.Request.NETWORK_MOBILE
                                        : DownloadManager.Request.NETWORK_WIFI);
                        r.setAllowedOverMetered(mobile);
                        ids.put(dm.enqueue(r));
                    }
                    App.prefs(c).edit().putString("local_downloads", ids.toString()).apply();
                } catch (Exception e) {
                    App.prefs(c).edit().putString("local_error", e.getMessage()).apply();
                    if (onError != null) App.main.post(onError);
                }
            }
        }).start();
    }

    static Progress progress(Context c) {
        Progress out = new Progress();
        Model m = model(c);
        JSONObject plan = plan(c, m);
        String err = App.prefs(c).p.getString("local_error", null);
        if (err != null) {
            out.failed = true;
            out.message = err;
        }
        try {
            JSONArray ids = new JSONArray(App.prefs(c).p.getString("local_downloads", "[]"));
            if (plan != null) {
                out.total = plan.optLong("model_size") + plan.optLong("mmproj_size");
                File f1 = file(c, m, plan.optString("model")), f2 = file(c, m, plan.optString("mmproj", null));
                if (f1 != null && f1.exists() && f1.length() == plan.optLong("model_size")) out.done += f1.length();
                if (f2 != null && f2.exists() && f2.length() == plan.optLong("mmproj_size")) out.done += f2.length();
            }
            if (ids.length() > 0) {
                DownloadManager dm = c.getSystemService(DownloadManager.class);
                long[] q = new long[ids.length()];
                for (int i = 0; i < q.length; i++) q[i] = ids.getLong(i);
                try (Cursor cur = dm.query(new DownloadManager.Query().setFilterById(q))) {
                    while (cur != null && cur.moveToNext()) {
                        int status = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        long so = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        int reason = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
                        if (status == DownloadManager.STATUS_SUCCESSFUL) continue; // counted from the file above
                        out.done += Math.max(0, so);
                        if (status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING) out.running = true;
                        if (status == DownloadManager.STATUS_PAUSED) {
                            out.paused = true;
                            out.message = reason == DownloadManager.PAUSED_QUEUED_FOR_WIFI || reason == DownloadManager.PAUSED_WAITING_FOR_NETWORK
                                    ? c.getString(R.string.local_wait_wifi) : c.getString(R.string.local_paused);
                        }
                        if (status == DownloadManager.STATUS_FAILED) {
                            out.failed = true;
                            out.message = c.getString(R.string.local_failed, reason);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        out.ready = !out.running && !out.paused && plan != null && file(c, m, plan.optString("model")).exists()
                && file(c, m, plan.optString("model")).length() == plan.optLong("model_size");
        return out;
    }

    static void cancel(Context c) {
        try {
            JSONArray ids = new JSONArray(App.prefs(c).p.getString("local_downloads", "[]"));
            DownloadManager dm = c.getSystemService(DownloadManager.class);
            for (int i = 0; i < ids.length(); i++) dm.remove(ids.getLong(i));
        } catch (Exception ignored) {
        }
        App.prefs(c).edit().remove("local_downloads").remove("local_error").apply();
    }

    static void delete(Context c) {
        stop();
        cancel(c);
        Model m = model(c);
        File[] fs = dir(c, m).listFiles();
        if (fs != null) for (File f : fs) f.delete();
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

    static synchronized void ensureRunning(Context c, Status status) throws IOException {
        lastUse = System.currentTimeMillis();
        scheduleIdleCheck();
        if (proc != null && alive(proc) && health() == 200) return;
        if (!supported(c)) throw new IOException(c.getString(R.string.local_unsupported));
        if (!ready(c)) throw new IOException(c.getString(R.string.local_not_ready));
        Model m = model(c);
        JSONObject plan = plan(c, m);
        stop();
        status.step("🧠 " + c.getString(R.string.local_waking, m.name));
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(2, Math.min(4, cores / 2));
        List<String> cmd = new ArrayList<>();
        cmd.add(binary(c).getAbsolutePath());
        cmd.add("-m");
        cmd.add(file(c, m, plan.optString("model")).getAbsolutePath());
        if (canSee(c)) {
            cmd.add("--mmproj");
            cmd.add(file(c, m, plan.optString("mmproj")).getAbsolutePath());
        }
        String[] rest = {"--host", "127.0.0.1", "--port", String.valueOf(PORT), "--ctx-size", "8192", "--threads", String.valueOf(threads),
                "--jinja", "--reasoning-budget", "0", "--parallel", "1", "--no-webui", "--alias", m.id};
        for (String s : rest) cmd.add(s);
        File log = new File(c.getCacheDir(), "llama-server.log");
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log);
        pb.environment().put("HOME", c.getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
        proc = pb.start();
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
                if (proc != null && System.currentTimeMillis() - lastUse > IDLE_MS) stop(); // free the phone's memory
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
