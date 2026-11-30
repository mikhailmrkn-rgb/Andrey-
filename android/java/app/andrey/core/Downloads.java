package app.andrey.core;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Decides what to do with the model downloads, from the files on disk and the download jobs Android
 * reports. The files are the truth: a file that has arrived in full (right size, right fingerprint)
 * counts as done even if its download job still says "running", and every file is counted once.
 */
public final class Downloads {
    // same values as android.app.DownloadManager.STATUS_*
    public static final int PENDING = 1, RUNNING = 2, PAUSED = 4, SUCCESSFUL = 8, FAILED = 16;

    public static final class Job {
        public long id;
        public int status;
        public String path;      // where this job writes
        public long bytes;       // bytes downloaded so far (as reported)
        public long fileLength;  // length of the file at path right now (-1 if missing)
        public int reason;

        public Job(long id, int status, String path, long bytes, long fileLength) {
            this.id = id;
            this.status = status;
            this.path = path;
            this.bytes = bytes;
            this.fileLength = fileLength;
        }
    }

    public static final class Want {
        public String name, finalPath, dlPath;
        public long size;
        public boolean finalOk;  // final file is there, the right size, and checked

        public Want(String name, long size, String finalPath, String dlPath, boolean finalOk) {
            this.name = name;
            this.size = size;
            this.finalPath = finalPath;
            this.dlPath = dlPath;
            this.finalOk = finalOk;
        }
    }

    public static final class Plan {
        /** Jobs to remove: Android may delete the file at their path. */
        public final List<Long> remove = new ArrayList<>();
        /** Jobs to remove while keeping the file at their path (it's a finished file we use). */
        public final List<Long> forget = new ArrayList<>();
        /** {jobId or -1, fromPath, toPath, wantName, SIZE or SHA}: a finished file to check and move into place. */
        public final List<String[]> check = new ArrayList<>();
        /** Files that need a (new) download. */
        public final List<Want> enqueue = new ArrayList<>();
        /** Leftover files to delete before downloading again. */
        public final List<String> deleteFiles = new ArrayList<>();
        public long done, total;
        public boolean active, paused, failed, ready;
        public int failReason;

        public int percent() {
            return total <= 0 ? 0 : (int) Math.min(100, done * 100 / total);
        }
    }

    private Downloads() {}

    /** Paths a job for this file might write to: the download path, the final path, or "name-1.gguf" style copies. */
    static boolean belongs(Want w, String path) {
        if (path == null) return false;
        if (path.equals(w.dlPath) || path.equals(w.finalPath)) return true;
        for (String p : new String[]{w.dlPath, w.finalPath}) {
            File f = new File(p);
            String dir = f.getParent(), name = f.getName();
            int dot = name.lastIndexOf('.');
            String base = dot < 0 ? name : name.substring(0, dot), ext = dot < 0 ? "" : name.substring(dot);
            File g = new File(path);
            if (dir != null && dir.equals(g.getParent()) && g.getName().toLowerCase(Locale.ROOT).matches(
                    java.util.regex.Pattern.quote(base.toLowerCase(Locale.ROOT)) + "(-\\d+|\\s?\\(\\d+\\))" + java.util.regex.Pattern.quote(ext.toLowerCase(Locale.ROOT)))) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param wantDownload true when the user asked to download (start what's missing);
     *                     false when only checking progress.
     *
     * Note: Android's downloader reserves the whole file on disk as soon as a download starts, so a
     * file's length says nothing about how much has arrived. Only the job's status and byte count do.
     */
    public static Plan decide(List<Want> wants, List<Job> jobs, boolean wantDownload) {
        Plan plan = new Plan();
        List<Job> unclaimed = new ArrayList<>(jobs);
        boolean allOk = !wants.isEmpty();
        for (Want w : wants) {
            plan.total += w.size;
            List<Job> mine = new ArrayList<>();
            for (Job j : jobs) if (belongs(w, j.path)) mine.add(j);
            unclaimed.removeAll(mine);

            if (w.finalOk) {
                plan.done += w.size;
                for (Job j : mine) (w.finalPath.equals(j.path) ? plan.forget : plan.remove).add(j.id);
                continue;
            }
            allOk = false;

            // finished downloads: the downloader says so (size check is enough), or it has every byte
            // but hasn't said so yet (then the fingerprint decides)
            Job complete = null;
            String mode = SIZE;
            for (Job j : mine) {
                if (j.status == SUCCESSFUL && (w.size <= 0 || j.fileLength == w.size)) {
                    complete = j;
                    mode = SIZE;
                    break;
                }
                boolean live = j.status == PENDING || j.status == RUNNING || j.status == PAUSED;
                if (live && w.size > 0 && j.bytes >= w.size && j.fileLength == w.size && complete == null) {
                    complete = j;
                    mode = SHA;
                }
            }
            if (complete != null) {
                plan.check.add(new String[]{String.valueOf(complete.id), complete.path, w.finalPath, w.name, mode});
                plan.done += w.size;
                for (Job j : mine) if (j != complete) (w.finalPath.equals(j.path) ? plan.forget : plan.remove).add(j.id);
                continue;
            }

            // still downloading: keep the job with the most bytes, drop duplicates
            Job keep = null;
            for (Job j : mine) {
                boolean live = j.status == PENDING || j.status == RUNNING || j.status == PAUSED;
                if (live && (keep == null || j.bytes > keep.bytes)) keep = j;
            }
            for (Job j : mine) if (j != keep) plan.remove.add(j.id);
            if (keep != null) {
                plan.active = true;
                if (keep.status == PAUSED) plan.paused = true;
                plan.done += Math.max(0, Math.min(w.size, keep.bytes));
                continue;
            }

            // a file with no download job: only its fingerprint can tell a finished file from a half one
            if (mine.isEmpty() && w.finalPath != null && w.size > 0 && new File(w.finalPath).length() == w.size) {
                plan.check.add(new String[]{"-1", w.finalPath, w.finalPath, w.name, SHA});
                continue;
            }

            // nothing usable: failed jobs are cleared; start again if asked
            for (Job j : mine) {
                if (j.status == FAILED) {
                    plan.failed = true;
                    plan.failReason = j.reason;
                }
            }
            if (wantDownload) {
                plan.failed = false;
                plan.enqueue.add(w);
                plan.deleteFiles.add(w.dlPath);
                if (!w.finalPath.equals(w.dlPath)) plan.deleteFiles.add(w.finalPath);
                plan.active = true;
            }
        }
        // jobs for files we don't want any more (another model, an old plan): clear them
        for (Job j : unclaimed) {
            if (j.path != null && j.path.contains("/models/") && j.status != SUCCESSFUL) plan.remove.add(j.id);
        }
        plan.ready = allOk && plan.check.isEmpty();
        if (plan.done > plan.total) plan.done = plan.total;
        if (plan.ready) {
            plan.active = false;
            plan.paused = false;
            plan.failed = false;
        }
        return plan;
    }

    /** How a finished file is checked: its size (the downloader confirmed it) or its SHA-256 fingerprint. */
    public static final String SIZE = "size", SHA = "sha";
}
