package com.youwei.padmidi;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * 一个大方块鼓垫：按下发 Note On，抬起/取消发 Note Off，长按弹出编辑框。
 */
public class PadView extends View {

    public interface Listener {
        void onPadDown(PadView pad, int velocity);

        void onPadUp(PadView pad);

        void onPadLongPress(PadView pad);
    }

    /** 默认触发力度 */
    private static final int VELOCITY = 110;

    private String label;
    private int note;
    private int color;
    private int currentIndex;
    private Listener listener;

    private boolean active;
    private boolean longPressFired;
    private boolean highlighted;

    private final RectF rect = new RectF();
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint notePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            longPressFired = true;
            if (listener != null) listener.onPadUp(PadView.this);
            if (listener != null) listener.onPadLongPress(PadView.this);
        }
    };

    public PadView(Context context) {
        super(context);
        setClickable(true);
        titlePaint.setTypeface(Typeface.DEFAULT_BOLD);
        titlePaint.setTextAlign(Paint.Align.CENTER);
        notePaint.setTextAlign(Paint.Align.CENTER);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public void setPad(String label, int note, int color) {
        this.label = label;
        this.note = note;
        this.color = color;
        invalidate();
    }

    public void setHighlighted(boolean b) {
        if (highlighted != b) {
            highlighted = b;
            invalidate();
        }
    }

    public void setCurrentIndex(int index) {
        this.currentIndex = index;
    }

    public int getCurrentIndex() {
        return currentIndex;
    }

    public String getLabel() {
        return label;
    }

    public int getNote() {
        return note;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        boolean empty = (label == null);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (empty) return true; // 空位：只当拖放目标，不发声不震动
                active = true;
                longPressFired = false;
                invalidate();
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                if (listener != null) listener.onPadDown(this, VELOCITY);
                removeCallbacks(longPressRunnable);
                postDelayed(longPressRunnable, 700);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPressRunnable);
                active = false;
                invalidate();
                if (listener != null && !longPressFired) listener.onPadUp(this);
                return true;
        }
        return super.onTouchEvent(e);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(longPressRunnable);
        super.onDetachedFromWindow();
    }

    private static int lighten(int c, float f) {
        int r = (int) (Color.red(c) + (255 - Color.red(c)) * f);
        int g = (int) (Color.green(c) + (255 - Color.green(c)) * f);
        int b = (int) (Color.blue(c) + (255 - Color.blue(c)) * f);
        return Color.rgb(r, g, b);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) return;
        float m = Math.min(w, h);
        float radius = m * 0.13f;
        rect.set(0, 0, w, h);
        if (label == null) {
            // 空位：深色占位，拖拽经过/悬停时高亮
            bgPaint.setColor(highlighted ? 0xFF34343F : 0xFF17171D);
            canvas.drawRoundRect(rect, radius, radius, bgPaint);
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(m * (highlighted ? 0.05f : 0.02f));
            border.setColor(highlighted ? Color.WHITE : 0x22FFFFFF);
            canvas.drawRoundRect(rect, radius, radius, border);
            return;
        }
        bgPaint.setColor(active || highlighted ? lighten(color, 0.45f) : color);
        canvas.drawRoundRect(rect, radius, radius, bgPaint);

        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(m * (highlighted ? 0.05f : 0.02f));
        border.setColor(active || highlighted ? Color.WHITE : 0x33FFFFFF);
        canvas.drawRoundRect(rect, radius, radius, border);

        titlePaint.setTextSize(m * 0.135f);
        titlePaint.setColor(Color.WHITE);
        canvas.drawText(label == null ? "" : label, w / 2f, h * 0.47f, titlePaint);

        notePaint.setTextSize(m * 0.095f);
        notePaint.setColor(0xCCFFFFFF);
        canvas.drawText("#" + note, w / 2f, h * 0.70f, notePaint);
    }
}
