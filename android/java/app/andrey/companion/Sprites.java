package app.andrey.companion;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import app.andrey.core.Brain;
import app.andrey.core.Office;

/**
 * The character's pictures (assets/sprites, made by tools/sprites/make_sprites.py) and how to draw them:
 * body frame + a head-turn patch that replaces the head region pixel for pixel, so there is no seam.
 */
final class Sprites {
    static final class Pose {
        Bitmap[] frames;
        float[][] anchors;
        int[][] head; // head rect per frame (x, y, w, h) or null
    }

    private static Sprites instance;

    final Map<String, Pose> poses = new HashMap<>();
    final Map<String, Bitmap> heads = new HashMap<>(), blinks = new HashMap<>();
    int[] yaws, pitches;
    Bitmap ball;
    float height; // standing height in sprite pixels

    private final LinkedHashMap<String, Bitmap> cache = new LinkedHashMap<String, Bitmap>(32, 0.75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
            return size() > 28;
        }
    };
    private final Paint replace = new Paint();
    private final Paint draw = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);

    static synchronized Sprites get(Context c) {
        if (instance == null) instance = new Sprites(c.getApplicationContext());
        return instance;
    }

    private Sprites(Context c) {
        replace.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        try {
            JSONObject m = new JSONObject(new String(Office.readAll(c.getAssets().open("sprites/manifest.json")), "UTF-8"));
            height = (float) m.optDouble("height", 420);
            JSONObject ps = m.getJSONObject("poses");
            java.util.Iterator<String> it = ps.keys();
            while (it.hasNext()) {
                String name = it.next();
                JSONObject p = ps.getJSONObject(name);
                JSONArray fr = p.getJSONArray("frames"), an = p.getJSONArray("anchors");
                JSONArray hr = p.optJSONArray("head_rect");
                Pose pose = new Pose();
                pose.frames = new Bitmap[fr.length()];
                pose.anchors = new float[fr.length()][2];
                if (hr != null) pose.head = new int[fr.length()][4];
                for (int i = 0; i < fr.length(); i++) {
                    pose.frames[i] = bitmap(c, "sprites/" + fr.getString(i));
                    pose.anchors[i][0] = (float) an.getJSONArray(i).getDouble(0);
                    pose.anchors[i][1] = (float) an.getJSONArray(i).getDouble(1);
                    if (hr != null) for (int k = 0; k < 4; k++) pose.head[i][k] = hr.getJSONArray(i).getInt(k);
                }
                poses.put(name, pose);
            }
            JSONObject h = m.getJSONObject("head");
            JSONArray y = h.getJSONArray("yaws"), pt = h.getJSONArray("pitches");
            yaws = new int[y.length()];
            for (int i = 0; i < y.length(); i++) yaws[i] = y.getInt(i);
            pitches = new int[pt.length()];
            for (int i = 0; i < pt.length(); i++) pitches[i] = pt.getInt(i);
            load(c, h.getJSONObject("files"), heads);
            if (h.has("blink")) load(c, h.getJSONObject("blink"), blinks);
            ball = bitmap(c, "sprites/" + m.optString("ball", "ball.png"));
        } catch (Exception e) {
            throw new RuntimeException("Character pictures are missing from the app: " + e, e);
        }
    }

    private static void load(Context c, JSONObject files, Map<String, Bitmap> into) throws Exception {
        java.util.Iterator<String> it = files.keys();
        while (it.hasNext()) {
            String k = it.next();
            into.put(k, bitmap(c, "sprites/" + files.getString(k)));
        }
    }

    private static Bitmap bitmap(Context c, String path) throws Exception {
        try (InputStream in = c.getAssets().open(path)) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            o.inPremultiplied = true;
            return BitmapFactory.decodeStream(in, null, o);
        }
    }

    /** Poses that share one window size (switching between them never resizes Andrey's window). */
    static String family(String pose) {
        if (pose == null) return "stand";
        switch (pose) {
            case "sit": case "doze": return "sit";
            case "nap": return "nap";
            case "peek": return "peek";
            default: return "stand";
        }
    }

    private final Map<String, float[]> extents = new HashMap<>();

    /** How far a pose family reaches from the feet: {left, right, up, down} in sprite pixels (either way round when flipped). */
    float[] extents(String fam) {
        float[] e = extents.get(fam);
        if (e != null) return e;
        e = new float[4];
        for (Map.Entry<String, Pose> en : poses.entrySet()) {
            if (!family(en.getKey()).equals(fam) || en.getKey().equals("hand_press")) continue;
            Pose p = en.getValue();
            for (int i = 0; i < p.frames.length; i++) {
                float ax = p.anchors[i][0], ay = p.anchors[i][1];
                float w = p.frames[i].getWidth(), h = p.frames[i].getHeight();
                e[0] = Math.max(e[0], Math.max(ax, w - ax));
                e[1] = e[0];
                e[2] = Math.max(e[2], ay);
                e[3] = Math.max(e[3], h - ay);
            }
        }
        extents.put(fam, e);
        return e;
    }

    Pose pose(String name) {
        Pose p = poses.get(name);
        return p != null ? p : poses.get("idle");
    }

    /** The frame to show: with the head turned towards (dx, dy) sprite pixels from the head, if this pose tracks. */
    Bitmap composed(String poseName, int frame, double dx, double dy, boolean look, boolean blink) {
        Pose p = pose(poseName);
        int i = Math.floorMod(frame, p.frames.length);
        Bitmap base = p.frames[i];
        if (p.head == null || (!look && !blink)) return base;
        int yaw = 0, pitch = 0;
        if (look) {
            double ya = Math.toDegrees(Math.atan2(dx, 260));
            double pa = -Math.toDegrees(Math.atan2(dy, 300));
            yaw = nearest(yaws, ya);
            pitch = nearest(pitches, pa);
        }
        String key = poseName + i + "|" + yaw + "," + pitch + (blink ? "b" : "");
        Bitmap c = cache.get(key);
        if (c != null) return c;
        Bitmap patch = (blink ? blinks : heads).get(yaw + "," + pitch);
        if (patch == null) patch = heads.get(yaw + "," + pitch);
        if (patch == null) return base;
        c = base.copy(Bitmap.Config.ARGB_8888, true);
        Canvas cv = new Canvas(c);
        int[] r = p.head[i];
        cv.drawBitmap(patch, r[0], r[1], replace);
        cache.put(key, c);
        return c;
    }

    private static int nearest(int[] options, double v) {
        int best = options[0];
        for (int o : options) if (Math.abs(o - v) < Math.abs(best - v)) best = o;
        return best;
    }

    /** Head centre of a pose frame, in sprite pixels relative to the anchor. */
    float[] headOffset(String poseName, int frame) {
        Pose p = pose(poseName);
        int i = Math.floorMod(frame, p.frames.length);
        if (p.head == null) return new float[]{0, -height * 0.85f};
        int[] r = p.head[i];
        return new float[]{r[0] + r[2] / 2f - p.anchors[i][0], r[1] + r[3] / 2f - p.anchors[i][1]};
    }

    /**
     * Where the brain's current picture goes and how big it is, in screen pixels:
     * {left, top, width, height}. scale = screen px per sprite px.
     */
    float[] bounds(Brain b, float scale) {
        Pose p = pose(b.pose);
        int i = Math.floorMod(b.frame, p.frames.length);
        Bitmap bm = p.frames[i];
        float sy = (float) b.squash, sx = (float) (1 / Math.sqrt(Math.max(0.5, b.squash)));
        float w = bm.getWidth() * scale * sx, h = bm.getHeight() * scale * sy;
        float ax = p.anchors[i][0], ay = p.anchors[i][1];
        if (b.flip) ax = bm.getWidth() - ax;
        float left = (float) b.x - ax * scale * sx;
        float top = (float) (b.y + b.offsetY) - ay * scale * sy;
        return new float[]{left, top, w, h};
    }

    /** Draw the brain's current picture; (ox, oy) is the canvas origin in screen pixels. */
    void draw(Canvas cv, Brain b, float scale, float ox, float oy) {
        if (b.pose == null) return;
        Pose p = pose(b.pose);
        int i = Math.floorMod(b.frame, p.frames.length);
        boolean look = !Double.isNaN(b.lookX);
        double dx = 0, dy = 0;
        if (look && p.head != null) {
            float[] ho = headOffset(b.pose, i);
            double hx = b.x + ho[0] * scale * (b.flip ? -1 : 1), hy = b.y + b.offsetY + ho[1] * scale;
            dx = (b.lookX - hx) / scale * (b.flip ? -1 : 1);
            dy = (b.lookY - hy) / scale;
        }
        Bitmap bm = composed(b.pose, i, dx, dy, look, b.blink);
        float[] r = bounds(b, scale);
        Matrix m = new Matrix();
        m.postScale(r[2] / bm.getWidth() * (b.flip ? -1 : 1), r[3] / bm.getHeight());
        m.postTranslate(r[0] - ox + (b.flip ? r[2] : 0), r[1] - oy);
        cv.drawBitmap(bm, m, draw);
    }
}
