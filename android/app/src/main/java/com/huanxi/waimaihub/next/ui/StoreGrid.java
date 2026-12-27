package com.huanxi.waimaihub.next.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.data.AccountStore;
import com.huanxi.waimaihub.next.platform.Platforms;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 店铺宫格（首页那一层）。
 *
 * 版式：宫格永远是 12 位 —— 横屏 4 列 3 行、竖屏 2 列 6 行，格子按 12 等分精确铺满显示区。
 * 卡片上只留三样：平台 logo（左）、店名与平台名（右）—— 槽位/第几位这些内部编号一律不露。
 *
 * 交互（竖横屏一致）：
 *  · 点卡片 = 进这家店的平台页；
 *  · 长按卡片 = 这张卡进「编辑态」：右上角出现笔、右下角出现垃圾桶，
 *    同时手指不用抬就能直接拖着它换位置（松手即落库排序）；
 *  · 编辑态下点笔 = 改名，点垃圾桶 = 删除，点别处 / 返回 = 退出编辑态。
 *
 * ⚠️ 触摸全在 onInterceptTouchEvent 里截走自己处理，不给子 View 派发：
 * 拖动要跨卡片移动，如果让卡片自己消费事件，手指一离开原卡片就断了。
 * 因此卡片的点击、长按、拖动都在本类里按坐标判定，子 View 只负责画。
 */
final class StoreGrid extends ViewGroup {

    interface Callback {
        void onOpen(AccountStore.Account a);
        void onRename(String id);
        void onDelete(String id);
        /** 拖完之后的新顺序（店铺 id 列表），由宿主落库 */
        void onReorder(List<String> ids);
    }

    private static final int[] LOGO = {
            R.drawable.logo_meituan, R.drawable.logo_taobao, R.drawable.logo_jd
    };

    private static final int GAP_DP = 8;
    /** 宫格永远是 12 位（横屏 4×3 / 竖屏 2×6）：格子按 12 等分算，
     *  满店时正好铺满整块显示区，不足 12 家也保持同样的格子大小，不会忽大忽小。 */
    private static final int SLOTS = 12;

    private final Callback cb;
    private final List<AccountStore.Account> items = new ArrayList<>();
    private final Map<String, View> cardOf = new HashMap<>();
    /** 换位动画的起点（按 accountId 记），onLayout 末尾用掉 */
    private final Map<String, int[]> snapFrom = new HashMap<>();

    private boolean landscape;
    private int editIndex = -1;
    private int dragIndex = -1;
    private boolean dragging;

    private float downX, downY, grabX, grabY;
    /** 拖动过程中最后一次手指坐标：换位触发重排时靠它把卡片重新按回指下 */
    private float lastX, lastY;
    private int touchSlop;
    private long downAt;

    private int cellW, cellH, rows = 1, topInset;
    private final Rect tmp = new Rect();

    private final Runnable longPress = new Runnable() {
        @Override public void run() {
            int i = indexAt(downX, downY);
            if (i < 0) return;
            enterEdit(i);
            startDrag(i);
        }
    };

    StoreGrid(Context c, Callback cb) {
        super(c);
        this.cb = cb;
        setClipChildren(false);
        setClipToPadding(false);
        setClickable(true);
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
    }

    // ==================== 数据 ====================

    void setStores(List<AccountStore.Account> list) {
        items.clear();
        if (list != null) items.addAll(list);
        removeAllViews();
        cardOf.clear();
        editIndex = -1;
        dragIndex = -1;
        dragging = false;
        for (AccountStore.Account a : items) {
            View v = buildCard(a);
            cardOf.put(a.id, v);
            addView(v);
        }
        requestLayout();
        invalidate();
    }

    void setLandscape(boolean land) {
        if (landscape == land) return;
        landscape = land;
        exitEdit();
        requestLayout();
    }

    /** 有卡片处于编辑态时，宿主返回键先吃掉，只退出编辑态。 */
    boolean inEdit() {
        return editIndex >= 0;
    }

    void exitEdit() {
        if (editIndex < 0) return;
        editIndex = -1;
        for (int i = 0; i < getChildCount(); i++) tone(i, false);
    }

    private View card(AccountStore.Account a) {
        return a == null ? null : cardOf.get(a.id);
    }

    // ==================== 卡片 ====================

    private View buildCard(AccountStore.Account a) {
        Context c = getContext();
        FrameLayout card = new FrameLayout(c);
        card.setBackground(UiKit.roundStroke(c, UiKit.CARD, 0xFFF0EBE4, 14, 1));

        /* 5.8.5：改成「logo 在左、字在右」的横排 —— 12 格铺满后每格又矮又宽，
           竖排的 logo 上 / 字下会把卡片顶爆；横排一行放得下，读起来也更快。 */
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(6), dp(10), dp(6));

        ImageView logo = new ImageView(c);
        logo.setImageResource(LOGO[Math.max(0, Math.min(2, a.platform))]);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        row.addView(logo, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(c);
        name.setText(a.name);
        name.setTextSize(15);
        name.setTextColor(UiKit.TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setGravity(Gravity.START);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(name, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView plat = new TextView(c);
        plat.setText(Platforms.NAMES[Math.max(0, Math.min(2, a.platform))]);
        plat.setTextSize(11.5f);
        plat.setTextColor(UiKit.SUB);
        plat.setGravity(Gravity.START);
        plat.setSingleLine(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(3);
        col.addView(plat, plp);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        clp.leftMargin = dp(10);
        row.addView(col, clp);

        card.addView(row, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        /* 索引 1 = 笔（右上）、2 = 垃圾桶（右下）。两者平时都 GONE，只在该卡处于编辑态时出现。 */
        card.addView(iconBadge(R.drawable.ic_edit, UiKit.ACCENT),
                badgeLp(Gravity.TOP | Gravity.END, 5, 5));
        card.addView(iconBadge(R.drawable.ic_delete, 0xFFC0564F),
                badgeLp(Gravity.BOTTOM | Gravity.END, 5, 5));
        card.setOnClickListener(null);
        return card;
    }

    private View iconBadge(int res, int tint) {
        Context c = getContext();
        FrameLayout wrap = new FrameLayout(c);
        wrap.setBackground(UiKit.roundStroke(c, 0xFFFFFFFF, 0xFFEADFD8, 11, 1));
        wrap.setVisibility(View.GONE);
        ImageView im = new ImageView(c);
        im.setImageResource(res);
        im.setColorFilter(tint);
        im.setScaleType(ImageView.ScaleType.FIT_CENTER);
        wrap.addView(im, new FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER));
        return wrap;
    }

    private FrameLayout.LayoutParams badgeLp(int gravity, int mx, int my) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(30), dp(30), gravity);
        lp.leftMargin = dp(mx);
        lp.topMargin = dp(my);
        lp.rightMargin = dp(mx);
        lp.bottomMargin = dp(my);
        return lp;
    }

    /** 编辑态 = 边框变色 + 两个角标出现。 */
    private void tone(int viewIndex, boolean active) {
        if (viewIndex < 0 || viewIndex >= getChildCount()) return;
        View card = getChildAt(viewIndex);
        Context c = getContext();
        GradientDrawable bg = active
                ? UiKit.roundStroke(c, 0xFFFDF4F2, UiKit.ACCENT, 14, 1.5f)
                : UiKit.roundStroke(c, UiKit.CARD, 0xFFF0EBE4, 14, 1);
        card.setBackground(bg);
        if (card instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) card;
            if (g.getChildCount() >= 3) {
                g.getChildAt(1).setVisibility(active ? View.VISIBLE : View.GONE);
                g.getChildAt(2).setVisibility(active ? View.VISIBLE : View.GONE);
            }
        }
    }

    private void enterEdit(int index) {
        if (editIndex == index) return;
        int old = editIndex;
        editIndex = index;
        if (old >= 0) tone(viewIndex(old), false);
        tone(viewIndex(index), true);
    }

    /** 数据顺序里的下标 → 子 View 下标（View 顺序建好就不再变，靠 id 映射）。 */
    private int viewIndex(int dataIndex) {
        AccountStore.Account a = dataAt(dataIndex);
        View v = card(a);
        return v == null ? -1 : indexOfChild(v);
    }

    private AccountStore.Account dataAt(int i) {
        return (i >= 0 && i < items.size()) ? items.get(i) : null;
    }

    // ==================== 触摸 ====================

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = e.getX();
                downY = e.getY();
                downAt = System.currentTimeMillis();
                /* 编辑态下点笔/垃圾桶是「点」而不是「长按」：图标命中的位置不起长按 */
                if (iconHit(downX, downY) == 0) {
                    removeCallbacks(longPress);
                    postDelayed(longPress, 300);
                    dragIndex = indexAt(downX, downY);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (dragging) {
                    moveDrag(e.getX(), e.getY());
                } else if (Math.abs(e.getX() - downX) > touchSlop
                        || Math.abs(e.getY() - downY) > touchSlop) {
                    removeCallbacks(longPress);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(longPress);
                boolean cancelled = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                if (dragging) {
                    endDrag(!cancelled);
                } else if (!cancelled) {
                    tap(e.getX(), e.getY());
                }
                dragIndex = -1;
                return true;
            }
        }
        return true;
    }

    private void tap(float x, float y) {
        /* 划过一段距离再松手（想滑但没滑成）不算点击，免得误进店 */
        if (Math.abs(x - downX) > touchSlop || Math.abs(y - downY) > touchSlop) return;
        /* 编辑态：只认「笔 / 垃圾桶」，点别处（含别的卡片）先退出编辑态 */
        if (editIndex >= 0) {
            int hit = iconHit(x, y);
            AccountStore.Account a = dataAt(editIndex);
            if (hit == 1 && a != null) { cb.onRename(a.id); return; }
            if (hit == 2 && a != null) { cb.onDelete(a.id); return; }
            exitEdit();
            return;
        }
        int i = indexAt(x, y);
        AccountStore.Account a = dataAt(i);
        if (a != null) cb.onOpen(a);
    }

    /** 编辑态下，点是否落在当前那张卡的笔 / 垃圾桶上。 */
    private int iconHit(float x, float y) {
        if (editIndex < 0) return 0;
        View card = card(dataAt(editIndex));
        if (card == null || !(card instanceof ViewGroup)) return 0;
        ViewGroup g = (ViewGroup) card;
        if (g.getChildCount() < 3) return 0;
        if (hitChild(card, g.getChildAt(1), x, y)) return 1;
        if (hitChild(card, g.getChildAt(2), x, y)) return 2;
        return 0;
    }

    private boolean hitChild(View parent, View child, float x, float y) {
        if (child.getVisibility() != View.VISIBLE) return false;
        /* 角标只有 30dp，手指按不准；上下各放宽 6dp */
        float l = parent.getLeft() + child.getLeft() - dp(6);
        float t = parent.getTop() + child.getTop() - dp(6);
        return x >= l && x <= l + child.getWidth() + dp(12)
                && y >= t && y <= t + child.getHeight() + dp(12);
    }

    /** 严格命中：点不在任何格子里就是 -1（点在空白处 / 栏位旁边不该进店）。 */
    private int indexAt(float x, float y) {
        for (int i = 0; i < items.size(); i++) {
            rectOf(i, tmp);
            if (tmp.contains((int) x, (int) y)) return i;
        }
        return -1;
    }

    /** 拖动时的落点：允许落在缝里，取中心最近的那张（不然手一抖就换不了位）。 */
    private int nearestAt(float x, float y) {
        int best = -1;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < items.size(); i++) {
            rectOf(i, tmp);
            float dx = tmp.exactCenterX() - x, dy = tmp.exactCenterY() - y;
            float d = dx * dx + dy * dy;
            if (d < bestD) { bestD = d; best = i; }
        }
        return best;
    }

    // ==================== 拖动 ====================

    private void startDrag(int index) {
        View v = card(dataAt(index));
        if (v == null) return;
        dragging = true;
        dragIndex = index;
        grabX = downX - v.getLeft();
        grabY = downY - v.getTop();
        lastX = downX;
        lastY = downY;
        /* 抬起来只给 2dp 的 Z：够让它画在邻卡之上，又不会拖出一条明显的投影。
           之前用 elevation 10dp —— 卡片左右两侧会各甩出一条灰影，看着像被人挡了两条。
           这里不 bringToFront：那会重排子 View 顺序并触发一次 requestLayout，
           拖动每换一次位就重排一次，边界上容易闪出一条被裁的边。 */
        v.setTranslationZ(dp(2));
        v.animate().scaleX(1.03f).scaleY(1.03f).setDuration(110).start();
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
    }

    private void moveDrag(float x, float y) {
        View v = card(dataAt(dragIndex));
        if (v == null) return;
        lastX = x;
        lastY = y;
        v.setTranslationX(x - grabX - v.getLeft());
        v.setTranslationY(y - grabY - v.getTop());

        int target = nearestAt(x, y);
        if (target >= 0 && target != dragIndex) reorder(dragIndex, target);
    }

    /** 拖到哪就当场换到哪：别的卡片从原位滑过去，手感上像被顶开。 */
    private void reorder(int from, int to) {
        snapFrom.clear();
        for (AccountStore.Account a : items) {
            View v = card(a);
            if (v != null) snapFrom.put(a.id, new int[]{v.getLeft(), v.getTop()});
        }
        AccountStore.Account moved = items.remove(from);
        items.add(to, moved);
        dragIndex = to;
        /* 编辑态跟着那张卡走：换位之后下标全变了，不跟着改，笔和垃圾桶会指到别家店 */
        if (editIndex == from) editIndex = to;
        else if (from < editIndex && to >= editIndex) editIndex--;
        else if (from > editIndex && to <= editIndex) editIndex++;
        requestLayout();
    }

    private void endDrag(boolean persist) {
        View v = card(dataAt(dragIndex));
        dragging = false;
        if (v != null) {
            v.animate().scaleX(1f).scaleY(1f).setDuration(110).start();
            v.setTranslationZ(0);
            v.setTranslationX(0);
            v.setTranslationY(0);
        }
        if (persist && dragIndex >= 0) {
            List<String> ids = new ArrayList<>();
            for (AccountStore.Account a : items) ids.add(a.id);
            cb.onReorder(ids);
        }
        dragIndex = -1;
    }

    // ==================== 布局 ====================

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = MeasureSpec.getSize(hSpec);
        int cols = cols();
        /* 行数按 12 位固定（4 列 3 行 / 2 列 6 行）：格子大小只跟屏有关，
           不随店铺数量变化，满 12 家时正好把这块区域铺满。 */
        rows = Math.max(1, SLOTS / cols);

        int gap = dp(GAP_DP);
        int availW = Math.max(0, w - getPaddingLeft() - getPaddingRight());
        int availH = Math.max(0, h - getPaddingTop() - getPaddingBottom());
        cellW = Math.max(0, (availW - (cols - 1) * gap) / cols);
        cellH = Math.max(0, (availH - (rows - 1) * gap) / rows);
        /* 不再居中留白：整块区域从顶上第一格开始铺，多出来的几像素均摊在 gap 外沿 */
        topInset = 0;

        sizeCards();
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).measure(MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));
        }
        setMeasuredDimension(w, h);
    }

    /**
     * 格子被压矮时把 logo、内边距一起收小，否则「logo + 两行字」会顶出卡片。
     * 现在卡片是横排，横向余量很足，只按高度分两档就够。
     */
    private void sizeCards() {
        boolean tight = cellH < dp(88);
        int logo = dp(tight ? 32 : 42);
        int padH = dp(tight ? 8 : 12);
        int padV = dp(tight ? 4 : 6);
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            if (!(c instanceof ViewGroup)) continue;
            ViewGroup card = (ViewGroup) c;
            if (card.getChildCount() < 1) continue;
            View rowV = card.getChildAt(0);
            if (!(rowV instanceof LinearLayout)) continue;
            LinearLayout row = (LinearLayout) rowV;
            row.setPadding(padH, padV, dp(tight ? 7 : 10), padV);
            if (row.getChildCount() < 2) continue;
            View logoV = row.getChildAt(0);
            ViewGroup.LayoutParams lp = logoV.getLayoutParams();
            if (lp != null && lp.width != logo) {
                lp.width = logo;
                lp.height = logo;
                logoV.setLayoutParams(lp);
            }
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        for (int i = 0; i < items.size(); i++) {
            View v = card(items.get(i));
            if (v == null) continue;
            rectOf(i, tmp);
            v.layout(tmp.left, tmp.top, tmp.right, tmp.bottom);
        }
        /* 换位后让被顶开的卡片从原位滑过去（只在刚换过位置时有一次） */
        if (!snapFrom.isEmpty()) {
            for (int i = 0; i < items.size(); i++) {
                AccountStore.Account a = items.get(i);
                View v = card(a);
                int[] was = snapFrom.get(a.id);
                if (v == null || was == null || a.id.equals(idAt(dragIndex))) continue;
                int dx = was[0] - v.getLeft();
                int dy = was[1] - v.getTop();
                if (dx == 0 && dy == 0) continue;
                v.setTranslationX(dx);
                v.setTranslationY(dy);
                v.animate().translationX(0).translationY(0).setDuration(150).start();
            }
            snapFrom.clear();
        }
        /* 拖动中的那张：布局一跳，它的 left/top 就变了，得按手指位置重算偏移，否则会从指下甩出去 */
        if (dragging && dragIndex >= 0) {
            View v = card(dataAt(dragIndex));
            if (v != null) {
                v.setTranslationX(lastX - grabX - v.getLeft());
                v.setTranslationY(lastY - grabY - v.getTop());
            }
        }
    }

    private String idAt(int i) {
        AccountStore.Account a = dataAt(i);
        return a == null ? "" : a.id;
    }

    private int cols() {
        return landscape ? 4 : 2;
    }

    /** 第 i 个格子的矩形（不含滚动，整块都在可视区内）。 */
    private void rectOf(int i, Rect out) {
        int cols = cols();
        int gap = dp(GAP_DP);
        int col = i % cols;
        int row = i / cols;
        int left = getPaddingLeft() + col * (cellW + gap);
        int top = getPaddingTop() + topInset + row * (cellH + gap);
        out.set(left, top, left + cellW, top + cellH);
    }

    private int dp(int v) {
        return UiKit.dp(getContext(), v);
    }
}
