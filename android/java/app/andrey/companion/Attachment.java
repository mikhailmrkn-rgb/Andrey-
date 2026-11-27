package app.andrey.companion;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import app.andrey.core.Office;

/** A file the user attached: read once, then shown to the model as a picture, a PDF or text. */
final class Attachment {
    enum Kind { IMAGE, PDF, OFFICE, TEXT, OTHER }

    static final int MAX_CHARS = 300_000;

    final Uri uri;
    final String name, mime;
    final Kind kind;
    byte[] data;
    String text;            // extracted text (office/text)
    boolean truncated;
    String jpegBase64;      // images, downscaled
    List<String> pdfPages;  // PDF pages as JPEG base64 (for models that can't read PDFs)
    boolean writable;

    private Attachment(Uri uri, String name, String mime, Kind kind) {
        this.uri = uri;
        this.name = name;
        this.mime = mime;
        this.kind = kind;
    }

    static Attachment fromBitmap(Context c, Bitmap bm, String name) throws Exception {
        Attachment a = new Attachment(null, name, "image/jpeg", Kind.IMAGE);
        a.jpegBase64 = jpeg(scaleDown(bm, 1568));
        return a;
    }

    static Attachment read(Context c, Uri uri) throws Exception {
        ContentResolver cr = c.getContentResolver();
        String name = displayName(cr, uri);
        String mime = cr.getType(uri);
        if (mime == null || mime.equals("application/octet-stream")) mime = FileStore.mime(name);
        String ext = Office.ext(name);
        Kind kind;
        if (mime.startsWith("image/")) kind = Kind.IMAGE;
        else if (mime.equals("application/pdf") || ext.equals("pdf")) kind = Kind.PDF;
        else if (ext.equals("docx") || ext.equals("xlsx") || ext.equals("pptx")) kind = Kind.OFFICE;
        else if (mime.startsWith("text/") || isTextExt(ext) || mime.contains("json") || mime.contains("xml") || mime.contains("javascript")) kind = Kind.TEXT;
        else kind = Kind.OTHER;
        Attachment a = new Attachment(uri, name, mime, kind);
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new Exception("Couldn't open " + name);
            a.data = Office.readAll(in);
        }
        switch (kind) {
            case IMAGE: {
                Bitmap bm = BitmapFactory.decodeByteArray(a.data, 0, a.data.length);
                if (bm == null) throw new Exception(name + " isn't a picture the phone can read");
                bm = rotateForExif(a.data, bm);
                a.jpegBase64 = jpeg(scaleDown(bm, 1568));
                break;
            }
            case OFFICE:
                a.setText(Office.extractText(name, a.data));
                break;
            case TEXT:
                a.setText(new String(a.data, StandardCharsets.UTF_8));
                break;
            case PDF:
                a.pdfPages = renderPdf(c, a.data, 8);
                break;
            default:
                break;
        }
        return a;
    }

    private void setText(String t) {
        if (t.length() > MAX_CHARS) {
            text = t.substring(0, MAX_CHARS);
            truncated = true;
        } else text = t;
    }

    static boolean isTextExt(String ext) {
        switch (ext) {
            case "txt": case "md": case "csv": case "tsv": case "json": case "xml": case "html": case "htm": case "css": case "js":
            case "ts": case "py": case "java": case "kt": case "c": case "h": case "cpp": case "cs": case "go": case "rs": case "rb":
            case "php": case "sh": case "bat": case "ps1": case "yaml": case "yml": case "toml": case "ini": case "log": case "sql":
            case "srt": case "tex":
                return true;
            default:
                return false;
        }
    }

    static String displayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "file" : last;
    }

    static Bitmap scaleDown(Bitmap bm, int maxSide) {
        int w = bm.getWidth(), h = bm.getHeight();
        float s = Math.min(1f, maxSide / (float) Math.max(w, h));
        if (s >= 1f) return bm;
        return Bitmap.createScaledBitmap(bm, Math.round(w * s), Math.round(h * s), true);
    }

    static String jpeg(Bitmap bm) {
        Bitmap flat = Bitmap.createBitmap(bm.getWidth(), bm.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(flat);
        cv.drawColor(Color.WHITE);
        cv.drawBitmap(bm, 0, 0, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        flat.compress(Bitmap.CompressFormat.JPEG, 88, out);
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private static Bitmap rotateForExif(byte[] data, Bitmap bm) {
        try {
            ExifInterface ex = new ExifInterface(new java.io.ByteArrayInputStream(data));
            int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            int deg = o == ExifInterface.ORIENTATION_ROTATE_90 ? 90 : o == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                    : o == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
            if (deg == 0) return bm;
            Matrix m = new Matrix();
            m.postRotate(deg);
            return Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
        } catch (Exception e) {
            return bm;
        }
    }

    /** First pages of a PDF as pictures, for models that only read images. */
    static List<String> renderPdf(Context c, byte[] data, int maxPages) {
        List<String> out = new ArrayList<>();
        File tmp = null;
        try {
            tmp = File.createTempFile("att", ".pdf", c.getCacheDir());
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(data);
            }
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
                 PdfRenderer r = new PdfRenderer(fd)) {
                for (int i = 0; i < Math.min(maxPages, r.getPageCount()); i++) {
                    try (PdfRenderer.Page p = r.openPage(i)) {
                        float s = 1400f / Math.max(p.getWidth(), p.getHeight());
                        Bitmap bm = Bitmap.createBitmap(Math.round(p.getWidth() * s), Math.round(p.getHeight() * s), Bitmap.Config.ARGB_8888);
                        bm.eraseColor(Color.WHITE);
                        p.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        out.add(jpeg(bm));
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (tmp != null) tmp.delete();
        }
        return out;
    }

    String label() {
        switch (kind) {
            case IMAGE: return "🖼 " + name;
            case PDF: return "📕 " + name;
            case OFFICE: return "📄 " + name;
            case TEXT: return "📝 " + name;
            default: return "📎 " + name;
        }
    }
}
