package com.huanxi.waimaihub.next.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * 底部「快速横移条」：细胶囊外框 + 框内三段。
 *
 * 形态（2026-12-08 第二次调整）：
 *  · 外框压薄到 18dp、描边 1.5dp，整体颜色压到很淡，不抢页面；
 *  · 框内是**三段**等宽短条，按当前进度点亮最接近的那一段；
 *  · 点某一段 → 直接跳到该档（左=最左 / 中=一半 / 右=最右）；
 *  · 按住横拖 → 连续移动，手指在框内的水平位置直接换算成进度，
 *    走完这个框（约 120dp）就等于走完整个可滚宽度 —— 比原来 1px:4px 的固定倍率灵一个量级；
 *  · 拖到框外也不会溢出：进度天然被 clamp 在 0..1；
 *  · 方向与滚动条一致：往右拖 = 看右边。
 *
 * 纯自绘，不依赖图片资源。
 */
public class ThumbBar extends View {

    public interface OnMoveListener {
        /** 用户把进度改到了 progress（0=最左，1=最右） */
        void onMove(float progress);
    }

    private static final float FRAME_W_DP = 132f;
    private static final float FRAME_H_DP = 18f;
    private static final float STROKE_DP = 1.5f;
    private static final float PAD_DP = 5f;
    private static final float SEG_H_DP = 7f;
    private static final float SEG_GAP_DP = 5f;
    /** 触摸热区高度：比画出来的外框高，手指好按，视觉上仍然只有一个细框 */
    private static final float TOUCH_H_DP = 34f;

    private static final int FRAME_COLOR = 0xFF9C908B;
    private static final int SEG_COLOR = 0xFF7A6E6A;
    /** 静默/按下时的整体透明度 —— 淡到不抢页面 */
    private static final float ALPHA_IDLE = 0.55f;
    private static final float ALPHA_TOUCH = 0.95f;

    private final float d;
    private final float frameW, frameH, stroke, pad, segW, segH, gap, innerW, touchH;

    private final Paint frameP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rf = new RectF();
    private final RectF rs = new RectF();

    private OnMoveListener listener;
    /** 0..1，当前页面横向进度 */
    private float progress = 0f;
    private boolean touching;
    private boolean moved;
    private float downX;

    public ThumbBar(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        frameW = FRAME_W_DP * d;
        frameH = FRAME_H_DP * d;
        stroke = STROKE_DP * d;
        pad = PAD_DP * d;
        segH = SEG_H_DP * d;
        gap = SEG_GAP_DP * d;
        touchH = TOUCH_H_DP * d;
        innerW = frameW - pad * 2f;
        segW = (innerW - gap * 2f) / 3f;

        frameP.setStyle(Paint.Style.STROKE);
        frameP.setStrokeWidth(stroke);
        frameP.setColor(FRAME_COLOR);
        segP.setStyle(Paint.Style.FILL);
        segP.setColor(SEG_COLOR);
        setAlpha(ALPHA_IDLE);
    }

    public void setOnMoveListener(OnMoveListener l) {
        listener = l;
    }

    /** 页面自己滚了（点链接、iframe 横向滚动）→ 把位置回写过来。只画，不回调，避免自激 */
    public void setProgressSilently(float p) {
        if (touching) return;           // 手感优先：拖动期间只认手指
        p = p < 0f ? 0f : (p > 1f ? 1f : p);
        if (Math.abs(p - progress) > 0.002f) {
            progress = p;
            invalidate();
        }
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(Math.round(frameW), Math.round(touchH));
    }

    @Override
    protected void onDraw(Canvas cv) {
        float top = (getHeight() - frameH) / 2f;
        rf.set(stroke / 2f, top + stroke / 2f, frameW - stroke / 2f, top + frameH - stroke / 2f);
        float rOut = (frameH - stroke) / 2f;
        cv.drawRoundRect(rf, rOut, rOut, frameP);

        int lit = litIndex();
        float sTop = (getHeight() - segH) / 2f;
        for (int i = 0; i < 3; i++) {
            float left = pad + i * (segW + gap);
            rs.set(left, sTop, left + segW, sTop + segH);
            segP.setAlpha(i == lit ? 255 : 90);
            cv.drawRoundRect(rs, segH / 2f, segH / 2f, segP);
        }
    }

    /** 当前进度落在哪一段（点亮那一段） */
    private int litIndex() {
        if (progress < 1f / 3f) return 0;
        if (progress < 2f / 3f) return 1;
        return 2;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                touching = true;
                moved = false;
                downX = x;
                setAlpha(ALPHA_TOUCH);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touching) {
                    if (!moved && Math.abs(x - downX) > 3 * d) moved = true;
                    if (moved) dragTo(x);
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (touching) {
                    /* 只有「几乎没动过」才算点段跳档，避免拖动后松手被吸回某一档 */
                    boolean tapped = !moved && Math.abs(x - downX) < 4 * d;
                    if (tapped) emit(segAt(x) / 2f);
                    performClick();
                }
                endTouch();
                return true;
            case MotionEvent.ACTION_CANCEL:
                endTouch();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP:
                /* 第二根手指落到条上：直接结束本次触摸，
                   否则手指走掉后 touching 会一直为 true，滑块从此不再跟随页面 */
                endTouch();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private void endTouch() {
        touching = false;
        setAlpha(ALPHA_IDLE);
        invalidate();
    }

    /** 手指落在第几段（间隙算到左边那段） */
    private int segAt(float x) {
        int i = (int) Math.floor((x - pad) / (segW + gap));
        if (i < 0) i = 0;
        if (i > 2) i = 2;
        return i;
    }

    /** 手指在框内的水平位置直接换算成进度：走完这个框 = 走完整个可滚宽度 */
    private void dragTo(float x) {
        float p = (x - pad) / innerW;
        if (p < 0f) p = 0f;
        if (p > 1f) p = 1f;
        emit(p);
    }

    private void emit(float p) {
        if (Math.abs(p - progress) < 0.0005f) return;
        progress = p;
        invalidate();
        if (listener != null) listener.onMove(p);
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }
}
