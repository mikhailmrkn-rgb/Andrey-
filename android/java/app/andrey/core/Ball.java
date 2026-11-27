package app.andrey.core;

/** A bouncy ball: bounces off the screen edges, the floor and platform tops. */
public final class Ball {
    public double x, y, vx, vy, r;
    public double angle; // for drawing the spin
    public boolean heldByUser, heldByAndrey;
    /** Where it was thrown from: Andrey brings it back here. */
    public double thrownFromX = Double.NaN, thrownFromY = Double.NaN;
    public boolean everThrown;

    public static final double RESTITUTION = 0.72;

    public Ball(double r) {
        this.r = r;
    }

    public boolean free() {
        return !heldByUser && !heldByAndrey;
    }

    public boolean resting() {
        return free() && Math.abs(vx) < 1 && Math.abs(vy) < 1;
    }

    public void throwFrom(double x, double y, double vx, double vy) {
        this.x = x;
        this.y = y;
        this.vx = vx;
        this.vy = vy;
        heldByUser = false;
        heldByAndrey = false;
        thrownFromX = x;
        thrownFromY = y;
        everThrown = true;
    }

    public void step(double dt, World w) {
        if (!free()) {
            vx = 0;
            vy = 0;
            return;
        }
        double g = gravity(w);
        double py = y;
        vy += g * dt;
        x += vx * dt;
        y += vy * dt;
        angle += vx * dt / Math.max(r, 1);
        if (x - r < 0) {
            x = r;
            vx = Math.abs(vx) * RESTITUTION;
        } else if (x + r > w.width) {
            x = w.width - r;
            vx = -Math.abs(vx) * RESTITUTION;
        }
        if (y - r < 0) {
            y = r;
            vy = Math.abs(vy) * RESTITUTION;
        }
        double ground = w.floorY;
        if (vy >= 0) {
            World.Platform p = w.landingBetween(x, py + r, y + r);
            if (p != null) ground = p.y;
        }
        if (y + r >= ground && vy >= 0) {
            y = ground - r;
            if (vy > g * 0.06) {
                vy = -vy * RESTITUTION;
            } else {
                vy = 0;
            }
            vx *= Math.max(0, 1 - 2.2 * dt); // rolling friction
            if (Math.abs(vx) < r * 0.2) vx = 0;
        }
    }

    public static double gravity(World w) {
        return 7.0 * w.unit;
    }
}
