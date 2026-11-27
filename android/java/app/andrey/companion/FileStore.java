package app.andrey.companion;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.webkit.MimeTypeMap;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Saves files to Documents/Andrey Files and opens them. */
final class FileStore {
    static final String FOLDER = "Andrey Files";

    private FileStore() {}

    static String mime(String name) {
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
        switch (ext) {
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "pdf": return "application/pdf";
            case "md": return "text/markdown";
            case "csv": return "text/csv";
            case "json": return "application/json";
            case "html": case "htm": return "text/html";
            case "txt": return "text/plain";
            default:
                String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                return m == null ? "application/octet-stream" : m;
        }
    }

    static String safeName(String name) {
        String n = name == null ? "file" : name.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]", " ").trim();
        if (n.isEmpty()) n = "file";
        return n.length() > 120 ? n.substring(0, 120) : n;
    }

    static boolean exists(Context c, String name) {
        if (Build.VERSION.SDK_INT >= 29) {
            try (Cursor cur = c.getContentResolver().query(MediaStore.Files.getContentUri("external"),
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{Environment.DIRECTORY_DOCUMENTS + "/" + FOLDER + "/", name}, null)) {
                return cur != null && cur.getCount() > 0;
            } catch (Exception e) {
                return false;
            }
        }
        return new File(legacyDir(), name).exists();
    }

    private static File legacyDir() {
        File d = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), FOLDER);
        d.mkdirs();
        return d;
    }

    /** Write bytes as Documents/Andrey Files/name; returns a content Uri anyone we share it with can open. */
    static Uri save(Context c, String name, byte[] data) throws Exception {
        name = safeName(name);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = c.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime(name));
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/" + FOLDER);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Files.getContentUri("external"), v);
            if (uri == null) throw new Exception("The phone refused to create " + name);
            try (OutputStream o = cr.openOutputStream(uri, "w")) {
                o.write(data);
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, v, null, null);
            return uri;
        }
        File f = new File(legacyDir(), name);
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(data);
        }
        final Uri[] out = new Uri[1];
        final CountDownLatch done = new CountDownLatch(1);
        MediaScannerConnection.scanFile(c, new String[]{f.getAbsolutePath()}, new String[]{mime(name)},
                new MediaScannerConnection.OnScanCompletedListener() {
                    public void onScanCompleted(String path, Uri uri) {
                        out[0] = uri;
                        done.countDown();
                    }
                });
        done.await(5, TimeUnit.SECONDS);
        if (out[0] == null) throw new Exception("Saved " + f + " but couldn't make a link to it");
        return out[0];
    }

    static void open(Context c, Uri uri, String name) {
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime(name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        Intent chooser = Intent.createChooser(i, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(chooser);
    }

    // ------------------------------------------------------------------ PDF
    /** A simple A4 PDF from Markdown-ish text (# headings, - bullets, |tables|). */
    static byte[] pdf(String title, String markdown) throws Exception {
        PdfDocument doc = new PdfDocument();
        int pw = 595, ph = 842, margin = 56;
        int width = pw - 2 * margin;
        TextPaint body = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        body.setTextSize(11.5f);
        body.setColor(Color.rgb(30, 30, 30));
        TextPaint h1 = new TextPaint(body), h2 = new TextPaint(body), mono = new TextPaint(body), ttl = new TextPaint(body);
        h1.setTextSize(20); h1.setTypeface(Typeface.DEFAULT_BOLD); h1.setColor(Color.rgb(31, 56, 100));
        h2.setTextSize(15); h2.setTypeface(Typeface.DEFAULT_BOLD); h2.setColor(Color.rgb(47, 84, 150));
        ttl.setTextSize(26); ttl.setTypeface(Typeface.DEFAULT_BOLD); ttl.setColor(Color.rgb(31, 56, 100));
        mono.setTypeface(Typeface.MONOSPACE); mono.setTextSize(10);
        int[] page = {0};
        float[] y = {margin};
        PdfDocument.Page[] cur = {null};
        java.util.List<Object[]> blocks = new java.util.ArrayList<>();
        if (title != null && !title.trim().isEmpty() && !markdown.trim().startsWith("# ")) blocks.add(new Object[]{ttl, title.trim(), 0f});
        for (String raw : markdown.replace("\r\n", "\n").split("\n")) {
            String t = raw.trim();
            if (t.isEmpty()) { blocks.add(new Object[]{null, "", 6f}); continue; }
            if (t.matches("\\|[\\s:|-]+\\|")) continue;
            if (t.startsWith("### ")) blocks.add(new Object[]{h2, t.substring(4), 0f});
            else if (t.startsWith("## ")) blocks.add(new Object[]{h2, t.substring(3), 0f});
            else if (t.startsWith("# ")) blocks.add(new Object[]{h1, t.substring(2), 0f});
            else if (t.startsWith("- ") || t.startsWith("* ")) blocks.add(new Object[]{body, "•  " + t.substring(2), 14f});
            else if (t.startsWith("|")) blocks.add(new Object[]{mono, t.replaceAll("^\\||\\|$", "").replace("|", "  │  ").trim(), 0f});
            else blocks.add(new Object[]{body, t, 0f});
        }
        for (Object[] b : blocks) {
            TextPaint p = (TextPaint) b[0];
            String text = ((String) b[1]).replace("**", "");
            float indent = (Float) b[2];
            if (p == null) { y[0] += indent; continue; }
            StaticLayout l = new StaticLayout(text, p, (int) (width - indent), Layout.Alignment.ALIGN_NORMAL, 1.15f, 0, false);
            float before = p == h1 || p == ttl ? 14 : p == h2 ? 10 : 2;
            if (cur[0] == null || y[0] + before + l.getHeight() > ph - margin) {
                if (cur[0] != null) doc.finishPage(cur[0]);
                page[0]++;
                cur[0] = doc.startPage(new PdfDocument.PageInfo.Builder(pw, ph, page[0]).create());
                y[0] = margin;
            } else y[0] += before;
            Canvas cv = cur[0].getCanvas();
            cv.save();
            cv.translate(margin + (indent > 0 ? 6 : 0), y[0]);
            l.draw(cv);
            cv.restore();
            y[0] += l.getHeight() + 4;
        }
        if (cur[0] == null) cur[0] = doc.startPage(new PdfDocument.PageInfo.Builder(pw, ph, 1).create());
        doc.finishPage(cur[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        doc.writeTo(out);
        doc.close();
        return out.toByteArray();
    }
}
