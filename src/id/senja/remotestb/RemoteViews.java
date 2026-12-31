package id.senja.remotestb;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** Big circular D-pad like the Google TV remote: ring zones + center OK. */
final class DpadView extends View {
    interface Listener {
        void onZoneDown(int zone);
        void onZoneUp(int zone);
    }

    static final int UP = 0, DOWN = 1, LEFT = 2, RIGHT = 3, CENTER = 4;

    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chevron = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Listener listener;
    private int pressed = -1;

    DpadView(Context ctx) {
        super(ctx);
        bg.setColor(Color.rgb(0x1c, 0x1c, 0x1e));
        centerPaint.setColor(Color.rgb(0x55, 0x55, 0x58));
        chevron.setColor(Color.rgb(0x9a, 0x9a, 0x9e));
        chevron.setStyle(Paint.Style.STROKE);
        chevron.setStrokeCap(Paint.Cap.ROUND);
        chevron.setStrokeJoin(Paint.Join.ROUND);
    }

    void setListener(Listener l) {
        listener = l;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int size = Math.min(MeasureSpec.getSize(wSpec), MeasureSpec.getSize(hSpec));
        if (size == 0) size = MeasureSpec.getSize(wSpec);
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float r = Math.min(cx, cy);
        bg.setColor(pressed >= 0 && pressed != CENTER
                ? Color.rgb(0x2a, 0x2a, 0x2d) : Color.rgb(0x1c, 0x1c, 0x1e));
        c.drawCircle(cx, cy, r, bg);
        centerPaint.setColor(pressed == CENTER
                ? Color.rgb(0x8f, 0xe3, 0xa8) : Color.rgb(0x55, 0x55, 0x58));
        c.drawCircle(cx, cy, r * 0.34f, centerPaint);

        float d = r * 0.72f;      // chevron distance from center
        float s = r * 0.11f;      // chevron size
        chevron.setStrokeWidth(r * 0.045f);
        drawChevron(c, cx, cy - d, s, 0);
        drawChevron(c, cx, cy + d, s, 1);
        drawChevron(c, cx - d, cy, s, 2);
        drawChevron(c, cx + d, cy, s, 3);
    }

    private void drawChevron(Canvas c, float x, float y, float s, int dir) {
        Path p = new Path();
        switch (dir) {
            case 0: p.moveTo(x - s, y + s * 0.6f); p.lineTo(x, y - s * 0.6f); p.lineTo(x + s, y + s * 0.6f); break;
            case 1: p.moveTo(x - s, y - s * 0.6f); p.lineTo(x, y + s * 0.6f); p.lineTo(x + s, y - s * 0.6f); break;
            case 2: p.moveTo(x + s * 0.6f, y - s); p.lineTo(x - s * 0.6f, y); p.lineTo(x + s * 0.6f, y + s); break;
            default: p.moveTo(x - s * 0.6f, y - s); p.lineTo(x + s * 0.6f, y); p.lineTo(x - s * 0.6f, y + s); break;
        }
        c.drawPath(p, chevron);
    }

    private int zoneAt(float x, float y) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float dx = x - cx, dy = y - cy;
        float dist = (float) Math.hypot(dx, dy);
        float r = Math.min(cx, cy);
        if (dist > r) return -1;
        if (dist < r * 0.36f) return CENTER;
        if (Math.abs(dx) > Math.abs(dy)) return dx < 0 ? LEFT : RIGHT;
        return dy < 0 ? UP : DOWN;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = zoneAt(e.getX(), e.getY());
                if (pressed >= 0) {
                    invalidate();
                    if (listener != null) listener.onZoneDown(pressed);
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (pressed >= 0 && listener != null) listener.onZoneUp(pressed);
                pressed = -1;
                invalidate();
                return true;
            default:
                return true;
        }
    }
}

/** Round / pill button with a hand-drawn white icon, dark background. */
final class IconButton extends View {
    static final int POWER = 0, BACK = 1, HOME = 2, MIC = 3, MUTE = 4,
            VOL_DOWN = 5, VOL_UP = 6, CLOSE = 7, KEYBOARD = 8, PLAY_PAUSE = 9, REWIND = 10, FAST_FORWARD = 11;

    private final int type;
    private final boolean pill;
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean active; // e.g. mic recording

    IconButton(Context ctx, int type, boolean pill) {
        super(ctx);
        this.type = type;
        this.pill = pill;
        bg.setColor(Color.rgb(0x1c, 0x1c, 0x1e));
        icon.setColor(Color.WHITE);
        icon.setStyle(Paint.Style.STROKE);
        icon.setStrokeCap(Paint.Cap.ROUND);
        icon.setStrokeJoin(Paint.Join.ROUND);
        setClickable(true);
    }

    void setActive(boolean a) {
        active = a;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        bg.setColor(active ? Color.rgb(0x2e, 0x7d, 0x4f)
                : isPressed() ? Color.rgb(0x33, 0x33, 0x36) : Color.rgb(0x1c, 0x1c, 0x1e));
        if (pill) {
            float r = h / 2f;
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, bg);
        } else {
            c.drawCircle(cx, cy, Math.min(cx, cy), bg);
        }
        float s = Math.min(w, h) * 0.30f;
        icon.setStrokeWidth(Math.max(3f, s * 0.14f));
        icon.setStyle(Paint.Style.STROKE);
        Path p = new Path();
        switch (type) {
            case POWER:
                c.drawArc(new RectF(cx - s * 0.75f, cy - s * 0.75f, cx + s * 0.75f, cy + s * 0.75f),
                        -55, 290, false, icon);
                c.drawLine(cx, cy - s * 1.05f, cx, cy - s * 0.1f, icon);
                break;
            case CLOSE:
                c.drawLine(cx - s * 0.6f, cy - s * 0.6f, cx + s * 0.6f, cy + s * 0.6f, icon);
                c.drawLine(cx + s * 0.6f, cy - s * 0.6f, cx - s * 0.6f, cy + s * 0.6f, icon);
                break;
            case BACK:
                p.moveTo(cx + s * 0.8f, cy);
                p.lineTo(cx - s * 0.8f, cy);
                p.moveTo(cx - s * 0.25f, cy - s * 0.55f);
                p.lineTo(cx - s * 0.85f, cy);
                p.lineTo(cx - s * 0.25f, cy + s * 0.55f);
                c.drawPath(p, icon);
                break;
            case HOME:
                icon.setStyle(Paint.Style.FILL);
                p.moveTo(cx, cy - s * 0.95f);
                p.lineTo(cx + s * 0.95f, cy - s * 0.05f);
                p.lineTo(cx + s * 0.62f, cy - s * 0.05f);
                p.lineTo(cx + s * 0.62f, cy + s * 0.85f);
                p.lineTo(cx + s * 0.22f, cy + s * 0.85f);
                p.lineTo(cx + s * 0.22f, cy + s * 0.25f);
                p.lineTo(cx - s * 0.22f, cy + s * 0.25f);
                p.lineTo(cx - s * 0.22f, cy + s * 0.85f);
                p.lineTo(cx - s * 0.62f, cy + s * 0.85f);
                p.lineTo(cx - s * 0.62f, cy - s * 0.05f);
                p.lineTo(cx - s * 0.95f, cy - s * 0.05f);
                p.close();
                c.drawPath(p, icon);
                break;
            case MIC:
                icon.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(cx - s * 0.34f, cy - s * 1.0f, cx + s * 0.34f, cy + s * 0.25f),
                        s * 0.34f, s * 0.34f, icon);
                icon.setStyle(Paint.Style.STROKE);
                c.drawArc(new RectF(cx - s * 0.68f, cy - s * 0.45f, cx + s * 0.68f, cy + s * 0.75f),
                        15, 150, false, icon);
                c.drawLine(cx, cy + s * 0.72f, cx, cy + s * 1.05f, icon);
                break;
            case MUTE:
            case VOL_DOWN:
            case VOL_UP:
                icon.setStyle(Paint.Style.FILL);
                p.moveTo(cx - s * 0.95f, cy - s * 0.32f);
                p.lineTo(cx - s * 0.45f, cy - s * 0.32f);
                p.lineTo(cx + s * 0.05f, cy - s * 0.8f);
                p.lineTo(cx + s * 0.05f, cy + s * 0.8f);
                p.lineTo(cx - s * 0.45f, cy + s * 0.32f);
                p.lineTo(cx - s * 0.95f, cy + s * 0.32f);
                p.close();
                c.drawPath(p, icon);
                icon.setStyle(Paint.Style.STROKE);
                if (type == MUTE) {
                    c.drawLine(cx + s * 0.35f, cy - s * 0.45f, cx + s * 0.95f, cy + s * 0.45f, icon);
                    c.drawLine(cx + s * 0.95f, cy - s * 0.45f, cx + s * 0.35f, cy + s * 0.45f, icon);
                } else {
                    c.drawArc(new RectF(cx - s * 0.1f, cy - s * 0.55f, cx + s * 0.75f, cy + s * 0.55f),
                            -55, 110, false, icon);
                    if (type == VOL_UP) {
                        c.drawArc(new RectF(cx - s * 0.05f, cy - s * 0.9f, cx + s * 1.1f, cy + s * 0.9f),
                                -55, 110, false, icon);
                    }
                }
                break;
            case PLAY_PAUSE:
                icon.setStyle(Paint.Style.FILL);
                p.moveTo(cx - s * 0.95f, cy - s * 0.8f);
                p.lineTo(cx - s * 0.95f, cy + s * 0.8f);
                p.lineTo(cx - s * 0.05f, cy);
                p.close();
                c.drawPath(p, icon);
                c.drawRect(cx + s * 0.25f, cy - s * 0.8f, cx + s * 0.55f, cy + s * 0.8f, icon);
                c.drawRect(cx + s * 0.7f, cy - s * 0.8f, cx + s * 1.0f, cy + s * 0.8f, icon);
                break;
            case REWIND:
            case FAST_FORWARD:
                icon.setStyle(Paint.Style.FILL);
                float dir = type == REWIND ? -1f : 1f;
                for (int i = 0; i < 2; i++) {
                    float x0 = cx + dir * (i * s * 0.85f - s * 0.1f);
                    Path tri = new Path();
                    tri.moveTo(x0, cy - s * 0.8f);
                    tri.lineTo(x0, cy + s * 0.8f);
                    tri.lineTo(x0 + dir * s * 0.85f, cy);
                    tri.close();
                    c.drawPath(tri, icon);
                }
                break;
            case KEYBOARD:
                c.drawRoundRect(new RectF(cx - s * 1.1f, cy - s * 0.65f, cx + s * 1.1f, cy + s * 0.65f),
                        s * 0.2f, s * 0.2f, icon);
                icon.setStyle(Paint.Style.FILL);
                for (int row = 0; row < 2; row++) {
                    for (int col = 0; col < 5; col++) {
                        c.drawCircle(cx - s * 0.72f + col * s * 0.36f,
                                cy - s * 0.28f + row * s * 0.42f, s * 0.07f, icon);
                    }
                }
                c.drawRoundRect(new RectF(cx - s * 0.45f, cy + s * 0.32f, cx + s * 0.45f, cy + s * 0.48f),
                        s * 0.08f, s * 0.08f, icon);
                break;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        boolean handled = super.onTouchEvent(e);
        invalidate();
        return handled;
    }
}
