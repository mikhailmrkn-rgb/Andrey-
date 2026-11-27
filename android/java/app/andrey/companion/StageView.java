package app.andrey.companion;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;

import app.andrey.core.Ball;
import app.andrey.core.Brain;
import app.andrey.core.World;

/** Andrey inside the app's home screen: same brain and pictures as on the desktop. */
final class StageView extends View implements Choreographer.FrameCallback {
    private final Sprites sprites;
    private final Brain brain = new Brain(System.nanoTime());
    private World world;
    private Ball ball;
    private float scale;
    private long lastNs;
    private double t;
    private boolean running;
    private final Paint floor = new Paint(Paint.ANTI_ALIAS_FLAG), ballPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private float downX, downY, grabX, grabY;
    private boolean dragging, onBall;
    private long lastTap;
    private VelocityTracker vt;
    private final float slop;

    StageView(Context c) {
        super(c);
        sprites = Sprites.get(c);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        brain.napAfterSeconds = 90;
        setContentDescription(c.getString(R.string.app_name));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float unit = Math.min(h * 0.62f, Ui.dp(getContext(), 190));
        float floorY = h - Ui.dp(getContext(), 18);
        if (world == null) {
            world = new World(w, h, floorY, unit);
            brain.place(w * 0.35, floorY - unit * 0.6);
            ball = new Ball(1);
        }
        world.width = w;
        world.height = h;
        world.floorY = floorY;
        world.unit = unit;
        scale = unit / sprites.height;
        ball.r = sprites.ball.getWidth() / 2f * scale;
        if (ball.x == 0) {
            ball.x = w - ball.r - Ui.dp(getContext(), 10);
            ball.y = floorY - ball.r;
        }
        floor.setShader(new LinearGradient(0, floorY, 0, h, Ui.alpha(Ui.accent(getContext()), 0.35f), 0, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        running = true;
        lastNs = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
        super.onDetachedFromWindow();
    }

    void pause(boolean p) {
        if (p) {
            running = false;
            Choreographer.getInstance().removeFrameCallback(this);
        } else if (!running && isAttachedToWindow()) {
            running = true;
            lastNs = 0;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long ns) {
        if (!running) return;
        double dt = lastNs == 0 ? 1 / 60.0 : Math.min(0.05, (ns - lastNs) / 1e9);
        lastNs = ns;
        t += dt;
        if (world != null) {
            brain.tick(t, dt, world, ball);
            ball.step(dt, world);
            brain.drainEvents();
            invalidate();
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (world == null) return;
        c.drawRect(0, (float) world.floorY - Ui.dp(getContext(), 2), getWidth(), getHeight(), floor);
        sprites.draw(c, brain, scale, 0, 0);
        if (!brain.ballInSprite) {
            c.save();
            c.rotate((float) Math.toDegrees(ball.angle), (float) ball.x, (float) ball.y);
            c.drawBitmap(sprites.ball, null, new RectF((float) (ball.x - ball.r), (float) (ball.y - ball.r),
                    (float) (ball.x + ball.r), (float) (ball.y + ball.r)), ballPaint);
            c.restore();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (world == null) return false;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = x;
                downY = y;
                dragging = false;
                vt = VelocityTracker.obtain();
                vt.addMovement(e);
                onBall = !ball.heldByAndrey && Math.hypot(x - ball.x, y - ball.y) < ball.r * 1.8;
                if (onBall) {
                    ball.heldByUser = true;
                    grabX = (float) ball.x - x;
                    grabY = (float) ball.y - y;
                } else {
                    grabX = (float) brain.x - x;
                    grabY = (float) brain.y - y;
                }
                brain.interacted();
                brain.lookAt(x, y);
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                vt.addMovement(e);
                if (onBall) {
                    ball.x = x + grabX;
                    ball.y = Math.min(y + grabY, world.floorY - ball.r);
                    return true;
                }
                brain.lookAt(x, y);
                if (!dragging && Math.hypot(x - downX, y - downY) > slop && near(downX, downY)) {
                    dragging = true;
                    brain.startDrag(x + grabX, y + grabY);
                }
                if (dragging) brain.drag(x + grabX, y + grabY);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                vt.addMovement(e);
                vt.computeCurrentVelocity(1000);
                if (onBall) {
                    ball.throwFrom(ball.x, ball.y, vt.getXVelocity(), vt.getYVelocity());
                } else if (dragging) {
                    brain.release(vt.getXVelocity(), vt.getYVelocity());
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP && near(x, y)) {
                    long now = System.currentTimeMillis();
                    if (now - lastTap < 300) {
                        removeCallbacks(openChat);
                        brain.highFive();
                        lastTap = 0;
                    } else {
                        lastTap = now;
                        postDelayed(openChat, 300);
                    }
                }
                vt.recycle();
                vt = null;
                onBall = false;
                dragging = false;
                return true;
            default:
                return true;
        }
    }

    private boolean near(float x, float y) {
        float[] r = sprites.bounds(brain, scale);
        return x >= r[0] - 20 && x <= r[0] + r[2] + 20 && y >= r[1] - 20 && y <= r[1] + r[3] + 20;
    }

    private final Runnable openChat = new Runnable() {
        public void run() {
            brain.wakeUp();
            getContext().startActivity(new Intent(getContext(), ChatActivity.class));
        }
    };
}
