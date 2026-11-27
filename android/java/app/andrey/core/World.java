package app.andrey.core;

import java.util.ArrayList;
import java.util.List;

/** The screen as Andrey sees it: a floor, walls, and platforms to stand on. Units are pixels. */
public final class World {
    public double width, height;
    /** Top of the navigation bar: the "taskbar" Andrey walks on. */
    public double floorY;
    /** Andrey's standing height in pixels; speeds and jumps scale with it. */
    public double unit = 300;
    public final List<Platform> platforms = new ArrayList<>();

    public World(double width, double height, double floorY, double unit) {
        this.width = width;
        this.height = height;
        this.floorY = floorY;
        this.unit = unit;
    }

    public Platform platform(String id) {
        for (Platform p : platforms) if (p.id.equals(id)) return p;
        return null;
    }

    /** Add or move a platform; remembers how far it moved so riders move with it. */
    public Platform setPlatform(String id, double x0, double x1, double y) {
        Platform p = platform(id);
        if (p == null) {
            p = new Platform(id, x0, x1, y);
            platforms.add(p);
        } else {
            p.dx += (x0 - p.x0);
            p.dy += (y - p.y);
            p.x0 = x0;
            p.x1 = x1;
            p.y = y;
        }
        return p;
    }

    public void removePlatform(String id) {
        Platform p = platform(id);
        if (p != null) {
            p.removed = true;
            platforms.remove(p);
        }
    }

    /** The surface a falling point lands on between y0 and y1 (inclusive), or null for none but the floor. */
    public Platform landingBetween(double x, double y0, double y1) {
        Platform best = null;
        for (Platform p : platforms) {
            if (x < p.x0 || x > p.x1) continue;
            if (p.y >= y0 - 0.5 && p.y <= y1 + 0.5 && (best == null || p.y < best.y)) best = p;
        }
        return best;
    }

    public static final class Platform {
        public final String id;
        public double x0, x1, y;
        public double dx, dy;
        public boolean removed;

        public Platform(String id, double x0, double x1, double y) {
            this.id = id;
            this.x0 = x0;
            this.x1 = x1;
            this.y = y;
        }

        public double centerX() {
            return (x0 + x1) / 2;
        }
    }
}
