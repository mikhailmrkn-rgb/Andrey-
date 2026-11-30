package app.andrey.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * What Andrey is doing and how Andrey moves. Plain Java so it runs (and is tested) without a screen.
 * Positions are the feet ("anchor") in screen pixels; y grows downwards.
 */
public final class Brain {
    public enum Mode { IDLE, WALK, RUN, SIT, DOZE, NAP, PEEK, WAVE, HIGH_FIVE, DRAGGED, AIR, CROSSED, PUSH, TAP, CHASE, HOLD, CARRY, CLIMB, HIDDEN }

    // ---- body
    public double x, y, vx, vy;
    public boolean grounded;
    public World.Platform on;
    public int facing = 1;
    public double squash = 1, squashV;

    // ---- output for the renderer
    public String pose = "idle";
    public int frame;
    public boolean flip;
    public boolean blink;
    /** Extra downward offset (peeking up from below the floor). */
    public double offsetY;
    /** Where the head should look, in screen pixels (NaN: straight ahead). */
    public double lookX = Double.NaN, lookY = Double.NaN;
    /** True while the ball is drawn in Andrey's hands by the sprite itself. */
    public boolean ballInSprite;

    // ---- state
    public Mode mode = Mode.AIR;
    private Mode after = Mode.IDLE;
    private double modeT, until, targetX, frameAcc, nextDecision, blinkAt, blinkEnd;
    private World.Platform targetPlatform;
    private int peekPhase;
    public double lastInteraction;
    public double now;
    private final Random rng;
    private final List<String> events = new ArrayList<>();

    // ---- settings
    public double napAfterSeconds = 180;
    public boolean focusNap;          // during a focus session: nap beside the clock
    public double clockX = Double.NaN;
    public boolean busy;              // chat is thinking: stand and watch
    public boolean ballEnabled = true;

    public Brain(long seed) {
        rng = new Random(seed);
    }

    // =============================================================== inputs
    public void place(double x, double y) {
        this.x = x;
        this.y = y;
        vx = vy = 0;
        grounded = false;
        on = null;
        set(Mode.AIR);
    }

    public void interacted() {
        lastInteraction = now;
    }

    public void lookAt(double lx, double ly) {
        lookX = lx;
        lookY = ly;
    }

    public void startDrag(double fx, double fy) {
        interacted();
        set(Mode.DRAGGED);
        grounded = false;
        on = null;
        x = fx;
        y = fy;
        pose = "jump";
        frame = 0;
        flip = false;
    }

    public void drag(double fx, double fy) {
        if (mode != Mode.DRAGGED) return;
        x = fx;
        y = fy;
        lookAt(fx, fy - 200);
    }

    /** Let go with a fling velocity (px/s). */
    public void release(double fvx, double fvy) {
        if (mode != Mode.DRAGGED) return;
        double cap = 4.5 * unitCache;
        vx = clamp(fvx, -cap, cap);
        vy = clamp(fvy, -cap, cap);
        set(Mode.AIR);
        after = Mode.IDLE;
    }

    public void highFive() {
        interacted();
        if (!grounded) return;
        set(Mode.HIGH_FIVE);
        until = now + 1.3;
        emit("high_five");
    }

    public void wave(double seconds) {
        if (!grounded || mode == Mode.DRAGGED) return;
        set(Mode.WAVE);
        until = now + seconds;
    }

    public void wakeUp() {
        interacted();
        if (mode == Mode.NAP || mode == Mode.DOZE || mode == Mode.SIT || mode == Mode.PEEK) {
            if (mode == Mode.PEEK) popUp();
            else set(Mode.IDLE);
            nextDecision = now + 2;
        }
    }

    /** Focus guard: walk to x, cross arms, then push (or just tell off). */
    public void scold(double atX, boolean push) {
        interacted();
        after = push ? Mode.PUSH : Mode.IDLE;
        if (mode == Mode.PEEK) popUp();
        targetX = atX;
        afterArrive = Mode.CROSSED;
        if (grounded) set(Mode.RUN);
        else pendingScold = true;
    }

    private boolean pendingScold;

    /** A little show before opening something for the user. */
    public void tapAt(double atX) {
        if (!grounded || mode == Mode.DRAGGED) return;
        targetX = atX;
        set(Mode.WALK);
        afterArrive = Mode.TAP;
    }

    public void hide(boolean hidden) {
        if (hidden && mode != Mode.HIDDEN) set(Mode.HIDDEN);
        else if (!hidden && mode == Mode.HIDDEN) set(grounded ? Mode.IDLE : Mode.AIR);
    }

    /** Climb onto a platform (e.g. the chat box) at roughly x. */
    public void climbOnto(World.Platform p) {
        if (p == null || on == p) return;
        targetPlatform = p;
        if (grounded && mode != Mode.DRAGGED && mode != Mode.HIDDEN) {
            if (mode == Mode.PEEK) popUp();
            set(Mode.CLIMB);
        }
    }

    public List<String> drainEvents() {
        List<String> out = new ArrayList<>(events);
        events.clear();
        return out;
    }

    // =============================================================== tick
    private Mode afterArrive = Mode.IDLE;
    private double unitCache = 300;

    public void tick(double t, double dt, World w, Ball ball) {
        now = t;
        unitCache = w.unit;
        dt = Math.min(dt, 0.05);
        double H = w.unit;
        double g = 7.0 * H;
        offsetY = 0;
        ballInSprite = false;
        if (mode == Mode.HIDDEN) {
            pose = null;
            return;
        }
        updateBlink();
        // squash & stretch spring
        squashV += (-(squash - 1) * 260 - squashV * 18) * dt;
        squash += squashV * dt;

        // ride / fall off moving platforms
        if (grounded) {
            if (on != null) {
                if (on.removed) {
                    fall();
                } else {
                    x += on.dx;
                    y = on.y;
                    if (x < on.x0 - 0.15 * H || x > on.x1 + 0.15 * H) fall();
                }
            } else {
                y = w.floorY;
            }
        }
        for (World.Platform p : w.platforms) { p.dx = 0; p.dy = 0; }

        if (ball != null && ballEnabled) watchBall(w, ball);

        switch (mode) {
            case DRAGGED:
                pose = "jump";
                frame = 0;
                flip = false;
                break;
            case AIR:
                physics(dt, w, g);
                pose = (ball != null && wantsBall(ball) && ball.y < y - 0.7 * H) ? "reach_up" : "jump";
                flip = vx < -1;
                break;
            case IDLE:
                pose = "idle";
                flip = false;
                if (on == null && targetPlatform != null && !targetPlatform.removed) { set(Mode.CLIMB); break; }
                if (now >= nextDecision) decide(w, ball);
                break;
            case WALK:
            case RUN:
            case CARRY:
                move(dt, w, ball);
                break;
            case CLIMB:
                climb(dt, w, g);
                break;
            case SIT:
                pose = "sit";
                flip = false;
                frame = (int) (modeT / 0.45) % 4;
                if (now >= until) set(Mode.IDLE);
                else if (now - lastInteraction > 60 && modeT > 25) set(Mode.DOZE);
                break;
            case DOZE:
                pose = "doze";
                frame = 0;
                if (now >= until) set(Mode.IDLE);
                break;
            case NAP:
                pose = "nap";
                frame = (int) (modeT / 1.6) % 2;
                if (!focusNap && now - lastInteraction < 1) set(Mode.IDLE);
                break;
            case PEEK:
                peek(dt, w);
                break;
            case WAVE:
                pose = "wave";
                frame = (int) (modeT * 10); // the renderer wraps it round the 8 wave frames
                if (now >= until) set(Mode.IDLE);
                break;
            case HIGH_FIVE:
                pose = "high_five";
                frame = 0;
                if (now >= until) set(Mode.IDLE);
                break;
            case CROSSED:
                pose = "arms_crossed";
                frame = 0;
                if (now >= until) {
                    if (after == Mode.PUSH) {
                        set(Mode.PUSH);
                        until = now + 0.7;
                        emit("push");
                    } else {
                        set(Mode.IDLE);
                    }
                    after = Mode.IDLE;
                }
                break;
            case PUSH:
            case TAP:
                pose = "tap";
                frame = 0;
                if (now >= until) set(Mode.IDLE);
                break;
            case CHASE:
                chase(dt, w, ball, g);
                break;
            case HOLD:
                pose = "hold_ball";
                frame = 0;
                ballInSprite = true;
                if (ball != null) holdBall(ball, w);
                if (now >= until) {
                    targetX = clamp(Double.isNaN(ball == null ? Double.NaN : ball.thrownFromX) ? x : ball.thrownFromX, 0.3 * H, w.width - 0.3 * H);
                    set(Mode.CARRY);
                }
                break;
            default:
                break;
        }
        modeT += dt;
    }

    // =============================================================== behaviours
    private void decide(World w, Ball ball) {
        double H = w.unit;
        if (busy) { nextDecision = now + 1; return; }
        if (focusNap) {
            double cx = Double.isNaN(clockX) ? x : clockX + 0.55 * H;
            if (Math.abs(cx - x) > 0.1 * H) walkTo(cx, Mode.NAP, false);
            else set(Mode.NAP);
            return;
        }
        if (now - lastInteraction > napAfterSeconds) {
            set(Mode.NAP);
            return;
        }
        double r = rng.nextDouble();
        double lo = (on != null ? on.x0 : 0) + 0.3 * H, hi = (on != null ? on.x1 : w.width) - 0.3 * H;
        if (hi < lo) { lo = hi = (lo + hi) / 2; }
        if (r < 0.42) {
            walkTo(lo + rng.nextDouble() * (hi - lo), Mode.IDLE, rng.nextDouble() < 0.15);
        } else if (r < 0.58) {
            set(Mode.SIT);
            until = now + 8 + rng.nextDouble() * 14;
        } else if (r < 0.68 && on == null) {
            walkTo(lo + rng.nextDouble() * (hi - lo), Mode.PEEK, false);
        } else if (r < 0.73) {
            wave(1.6);
        } else {
            nextDecision = now + 2 + rng.nextDouble() * 4;
            idleGlance(w);
        }
    }

    private void idleGlance(World w) {
        if (rng.nextDouble() < 0.5) {
            lookAt(x + (rng.nextDouble() - 0.5) * w.unit * 3, y - w.unit * (0.4 + rng.nextDouble()));
        } else {
            lookX = lookY = Double.NaN;
        }
    }

    private void walkTo(double tx, Mode then, boolean run) {
        targetX = tx;
        afterArrive = then;
        set(run ? Mode.RUN : Mode.WALK);
    }

    private void move(double dt, World w, Ball ball) {
        double H = w.unit;
        boolean running = mode == Mode.RUN;
        double speed = (running ? 2.3 : 0.95) * H;
        double d = targetX - x;
        facing = d >= 0 ? 1 : -1;
        double step = Math.min(Math.abs(d), speed * dt);
        x += facing * step;
        // stay on the platform we stand on
        if (on != null) x = clamp(x, on.x0 + 0.05 * H, on.x1 - 0.05 * H);
        x = clamp(x, 0.15 * H, w.width - 0.15 * H);
        frameAcc += step;
        double stride = (running ? 0.95 : 0.62) * H; // one full cycle of frames
        int n = running ? 6 : 8;
        frame = (int) (frameAcc / (stride / n)) % n;
        pose = running ? "run" : "walk";
        flip = facing < 0;
        if (mode == Mode.CARRY && ball != null) carryBall(ball, w);
        if (Math.abs(targetX - x) < 2 || step < 1e-6 && Math.abs(d) > 2 && atEdge(w)) {
            arrive(w, ball);
        }
    }

    private boolean atEdge(World w) {
        return on != null && (x <= on.x0 + 0.06 * w.unit || x >= on.x1 - 0.06 * w.unit);
    }

    private void arrive(World w, Ball ball) {
        if (mode == Mode.CARRY && ball != null) {
            ball.heldByAndrey = false;
            ball.x = x + facing * 0.3 * w.unit;
            ball.y = y - ball.r - 1;
            ball.vx = facing * 0.2 * w.unit;
            ball.vy = 0;
            ball.everThrown = false;
            emit("ball_returned");
            wave(1.8);
            return;
        }
        Mode next = afterArrive;
        afterArrive = Mode.IDLE;
        switch (next) {
            case PEEK:
                set(Mode.PEEK);
                peekPhase = 0;
                break;
            case SIT:
                set(Mode.SIT);
                until = now + 10 + rng.nextDouble() * 10;
                break;
            case NAP:
                set(Mode.NAP);
                break;
            case CROSSED:
                set(Mode.CROSSED);
                until = now + 1.8;
                facing = 1;
                break;
            case TAP:
                set(Mode.TAP);
                until = now + 0.7;
                emit("tap");
                break;
            case CLIMB:
                set(Mode.CLIMB);
                break;
            default:
                set(Mode.IDLE);
                nextDecision = now + 1.5 + rng.nextDouble() * 4;
        }
    }

    private void peek(double dt, World w) {
        double H = w.unit;
        pose = "peek";
        flip = false;
        // phase 0: duck below the edge, 1: rise up to peek, 2: watch, 3: duck again, 4: pop up
        double hideDepth = 0.45 * H;
        switch (peekPhase) {
            case 0:
                offsetY = hideDepth;
                if (modeT > 0.4) { peekPhase = 1; modeT = 0; }
                break;
            case 1:
                offsetY = hideDepth * (1 - ease(Math.min(1, modeT / 0.7)));
                if (modeT >= 0.7) { peekPhase = 2; modeT = 0; until = now + 3 + rng.nextDouble() * 4; }
                break;
            case 2:
                offsetY = 0;
                if (now >= until) { peekPhase = 3; modeT = 0; }
                break;
            case 3:
                offsetY = hideDepth * ease(Math.min(1, modeT / 0.4));
                if (modeT >= 0.4) popUp();
                break;
            default:
                popUp();
        }
        y = w.floorY;
    }

    private void popUp() {
        // jump back up from below the floor
        set(Mode.AIR);
        grounded = false;
        on = null;
        vy = -3.6 * unitCache;
        vx = 0;
        squash = 1.12;
    }

    private void climb(double dt, World w, double g) {
        World.Platform p = targetPlatform;
        if (p == null || p.removed) { targetPlatform = null; set(Mode.IDLE); return; }
        double H = w.unit;
        if (p.y >= y - 2) { // it is level with or below us: nothing to climb
            targetPlatform = null;
            set(Mode.IDLE);
            return;
        }
        double landX = clamp(x, p.x0 + 0.3 * H, p.x1 - 0.3 * H);
        boolean under = x > p.x0 + 0.1 * H && x < p.x1 - 0.1 * H;
        // standing under a narrow box: step out to its side first, then jump on
        if (under && p.x1 - p.x0 < w.width * 0.7) {
            double side = (x - p.x0 < p.x1 - x) ? p.x0 - 0.45 * H : p.x1 + 0.45 * H;
            if (side > 0.2 * H && side < w.width - 0.2 * H) {
                targetX = side;
                afterArrive = Mode.CLIMB;
                set(Mode.RUN);
                return;
            }
        }
        jumpTo(landX, p.y, g, H);
        targetPlatform = null;
    }

    /** Ballistic jump that lands at (tx, ty). */
    private void jumpTo(double tx, double ty, double g, double H) {
        double rise = Math.max(0, y - ty) + 0.35 * H;
        double v0 = Math.sqrt(2 * g * rise);
        double tUp = v0 / g;
        double tDown = Math.sqrt(2 * Math.max(0.0, rise - Math.max(0, y - ty)) / g);
        double T = tUp + tDown;
        vy = -v0;
        vx = (tx - x) / Math.max(T, 0.2);
        facing = vx >= 0 ? 1 : -1;
        grounded = false;
        on = null;
        squash = 0.88;
        set(Mode.AIR);
    }

    private void physics(double dt, World w, double g) {
        double H = w.unit;
        double py = y;
        vy += g * dt;
        x += vx * dt;
        y += vy * dt;
        if (x < 0.15 * H) { x = 0.15 * H; vx = Math.abs(vx) * 0.4; }
        if (x > w.width - 0.15 * H) { x = w.width - 0.15 * H; vx = -Math.abs(vx) * 0.4; }
        if (y - H < -0.2 * H && vy < 0) { vy = 0; }
        if (vy >= 0) {
            World.Platform p = w.landingBetween(x, py, y);
            if (p != null) { land(p, p.y); return; }
            if (y >= w.floorY) land(null, w.floorY);
        }
    }

    private void land(World.Platform p, double gy) {
        double impact = Math.min(1, vy / (5.0 * unitCache));
        y = gy;
        on = p;
        grounded = true;
        vy = 0;
        vx = 0;
        squash = 1 - 0.22 * impact;
        squashV = 0;
        emit("landed");
        if (pendingScold) { pendingScold = false; set(Mode.RUN); return; }
        if (after == Mode.CHASE) { set(Mode.CHASE); after = Mode.IDLE; return; }
        set(Mode.IDLE);
        nextDecision = now + 0.8;
    }

    private void fall() {
        grounded = false;
        on = null;
        vx = 0;
        vy = 0;
        if (mode != Mode.DRAGGED && mode != Mode.HIDDEN) set(Mode.AIR);
    }

    // =============================================================== the ball
    private boolean wantsBall(Ball b) {
        return b.free() && b.everThrown && !focusNap;
    }

    private void watchBall(World w, Ball b) {
        if (b.heldByUser) {
            if (mode == Mode.IDLE || mode == Mode.SIT || mode == Mode.CHASE) lookAt(b.x, b.y);
            return;
        }
        if (wantsBall(b)) {
            lookAt(b.x, b.y);
            if (grounded && (mode == Mode.IDLE || mode == Mode.WALK || mode == Mode.SIT || mode == Mode.DOZE
                    || mode == Mode.NAP || mode == Mode.WAVE)) {
                interacted();
                set(Mode.CHASE);
            }
            if (mode == Mode.PEEK) popUp();
        }
    }

    private void chase(double dt, World w, Ball b, double g) {
        double H = w.unit;
        if (b == null || !wantsBall(b)) { set(Mode.IDLE); return; }
        // try to catch
        double hx = x + 0.08 * H, hy = y - 0.55 * H;
        if (Math.abs(b.x - hx) < 0.32 * H && b.y > y - 1.15 * H && b.y < y + 0.05 * H) {
            b.heldByAndrey = true;
            b.everThrown = true;
            emit("caught");
            set(Mode.HOLD);
            until = now + 0.7;
            holdBall(b, w);
            return;
        }
        // jump for it when it's falling just overhead
        if (grounded && Math.abs(b.x - x) < 0.45 * H && b.y < y - 1.1 * H && b.y > y - 2.6 * H && b.vy > -2 * H) {
            double rise = (y - 0.9 * H) - b.y;
            vy = -Math.sqrt(2 * g * Math.max(rise, 0.3 * H));
            vx = (b.x - x) * 1.5;
            grounded = false;
            on = null;
            squash = 0.9;
            set(Mode.AIR);
            after = Mode.CHASE;
            return;
        }
        // run under it (lead a moving ball a little)
        double lead = clamp(b.vx * 0.25, -1.5 * H, 1.5 * H);
        double tx = clamp(b.x + lead, 0.2 * H, w.width - 0.2 * H);
        double d = tx - x;
        facing = d >= 0 ? 1 : -1;
        double speed = 2.4 * H;
        double step = Math.min(Math.abs(d), speed * dt);
        x += facing * step;
        if (on != null && (x < on.x0 || x > on.x1)) fall();
        frameAcc += step;
        if (step > 0.5) {
            pose = "run";
            frame = (int) (frameAcc / (0.95 * H / 6)) % 6;
            flip = facing < 0;
        } else {
            pose = b.y < y - H ? "reach_up" : "idle";
            frame = 0;
            flip = false;
        }
    }

    private void holdBall(Ball b, World w) {
        b.heldByAndrey = true;
        b.x = x + 0.08 * w.unit;
        b.y = y - 0.52 * w.unit;
        b.vx = b.vy = 0;
    }

    private void carryBall(Ball b, World w) {
        b.heldByAndrey = true;
        b.x = x + facing * 0.24 * w.unit;
        b.y = y - 0.5 * w.unit;
        b.vx = b.vy = 0;
    }

    // =============================================================== helpers
    private void set(Mode m) {
        if (m != mode) {
            mode = m;
            modeT = 0;
        }
        if (m == Mode.IDLE && nextDecision < now) nextDecision = now + 1.5 + rng.nextDouble() * 3;
    }

    private void updateBlink() {
        if (now >= blinkAt) {
            blinkEnd = now + 0.13;
            blinkAt = now + 2.5 + rng.nextDouble() * 4;
        }
        blink = now < blinkEnd;
    }

    private void emit(String e) {
        events.add(e);
    }

    private static double ease(double t) {
        return t * t * (3 - 2 * t);
    }

    static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
