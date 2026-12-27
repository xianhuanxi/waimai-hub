package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.data.Prefs;

/**
 * 常驻导航条（竖屏在底部，横屏是左侧竖栏）。
 *
 * ⚠️ 5.6.0 起它**不再属于某个页面**：整个 App 只有一份壳（StoreWebActivity），
 * 订单 / 消息 / 设置都是壳里的面板，切页只切可见性。
 * 于是底栏永远钉在屏幕同一个位置、同一个高度、同一套 padding ——
 * 不会跟着页面一起「跳一下」，也不会每换一页重画一遍（这是之前看着眼晕的根因）。
 *
 * 当前所在那一格：淡强调底 + 强调色字（横屏竖栏额外加粗）。
 * 角标画在格内同一个 TextView 上，不叠 View、不改布局层级。
 *
 * 5.8.2：
 *  · 转向键从「横屏 / 竖屏」两个字换成图标（{@link RotateGlyph}），**和齿轮同宽**；
 *    省下的宽度自动分给店铺 / 订单 / 消息三格，它们因此变宽（字也更好点）。
 *  · 图标方向跟设置里的「向左 / 向右横屏」走，右边习惯的人看到的是镜像；
 *    **横着的时候取反**：那时候按下去是回竖屏，转过来了自然要往反方向转。
 */
final class NavBar extends LinearLayout {

    /** 底栏高（dp）。齿轮格宽 = 高 - 上下内边距，保证是正方形 */
    static final int H_DP = 56;

    /** 横屏左栏宽（dp）：一格里放得下一个汉字，剩下的让给页面。店铺管理页也用它 */
    static final int RAIL_DP = 46;

    /** 转向图标画多大（dp）。比格子的 46 小一圈，留出呼吸位 */
    private static final int GLYPH_DP = 22;

    static final int TAB_STORE = 0;
    static final int TAB_ORDERS = 1;
    static final int TAB_MSG = 2;
    static final int TAB_SETTINGS = 3;

    interface Listener {
        void onTab(int tab);
    }

    private final Activity host;
    private final Listener listener;
    private final boolean vertical;

    private final TextView storeTab, orderTab, msgTab, gearTab;
    /** 转向键：一个容器 + Material 描边图标，不是文字 */
    private final FrameLayout rotateCell;
    private final ImageView rotateIcon;

    private int current = TAB_STORE;

    /**
     * ⚠️ 底色**必须每格一份**，不能全栏共用同一个实例。
     *
     * 曾经为了「只建一次」，四个格子共用同一个 GradientDrawable，结果底栏染色错位：
     * 同一份 Drawable 挂在多个 View 上时，硬件加速会按它第一次被记录时的 bounds 复用，
     * 于是三格白底都只画出 139px（真机实测），右边空出一截底色 —— 看着就像染色卡住了。
     * 现在每格各建一对，只在切页时换引用，仍然不会每帧重画。
     */
    private final java.util.IdentityHashMap<TextView, GradientDrawable[]> skins =
            new java.util.IdentityHashMap<>();

    private GradientDrawable[] skinOf(TextView t) {
        return skins.get(t);
    }

    NavBar(Activity host, Listener listener, boolean vertical) {
        super(host);
        this.host = host;
        this.listener = listener;
        this.vertical = vertical;

        setBackgroundColor(UiKit.BAR_BG);
        float size = vertical ? 13 : 14;
        if (vertical) {
            setOrientation(VERTICAL);
            setPadding(dp(3), dp(4), dp(3), dp(4));
        } else {
            setOrientation(HORIZONTAL);
            setPadding(dp(4), dp(5), dp(4), dp(5));
            setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(H_DP)));
        }
        storeTab = cell("店铺", TAB_STORE, size);
        orderTab = cell("订单", TAB_ORDERS, size);
        msgTab = cell("消息", TAB_MSG, size);
        rotateIcon = new ImageView(host);
        rotateIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        rotateCell = iconCell(rotateIcon);
        gearTab = cell("\u2699\uFE0E", TAB_SETTINGS, vertical ? 19 : 20);

        addView(storeTab);
        addView(orderTab);
        addView(msgTab);
        addView(rotateCell);
        addView(gearTab);

        paint();
        refresh();
    }

    /** 一格的公共外形与点击。key < 0 = 「横屏/竖屏」这个纯动作键（已改用 iconCell）。 */
    private TextView cell(String label, int key, float size) {
        TextView t = new TextView(host);
        t.setText(label);
        t.setTextSize(size);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        GradientDrawable[] pair = {
                UiKit.round(host, UiKit.CARD, 10),
                UiKit.round(host, 0xFFFBEEEA, 10)
        };
        skins.put(t, pair);
        t.setBackground(pair[0]);
        t.setTextColor(UiKit.TEXT);
        t.setOnClickListener(v -> {
            if (listener != null) listener.onTab(key);
        });
        t.setLayoutParams(cellLp(key));
        return t;
    }

    /** 转向键：外框和别的格一样，里面放图标。它永远不是「当前页」，所以只用一种底色。 */
    private FrameLayout iconCell(ImageView icon) {
        FrameLayout f = new FrameLayout(host);
        f.setBackground(UiKit.round(host, UiKit.CARD, 10));
        f.addView(icon, new FrameLayout.LayoutParams(
                dp(GLYPH_DP), dp(GLYPH_DP), Gravity.CENTER));
        f.setOnClickListener(v -> {
            Orientation.toggle(host);
            /* 转完方向 applyOrientationUi 会把两边栏位换掉，图标方向同步一次 */
            host.getWindow().getDecorView().post(this::refresh);
        });
        f.setLayoutParams(cellLp(-1));
        return f;
    }

    /**
     * 格子的宽高规则。
     *  · 竖栏（横屏）：一律占满宽、等分高；
     *  · 底栏（竖屏）：齿轮和转向键是**正方形固定宽**，其余三格等分剩下的宽度 ——
     *    转向键从文字改成图标后省下的一份，就自动变成了另外三格变宽。
     */
    private LinearLayout.LayoutParams cellLp(int key) {
        if (vertical) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1);
            lp.topMargin = dp(3);
            return lp;
        }
        if (key == TAB_SETTINGS || key < 0) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    dp(H_DP - 10), LinearLayout.LayoutParams.MATCH_PARENT);
            lp.leftMargin = dp(3);
            lp.rightMargin = dp(3);
            return lp;
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        return lp;
    }

    /** 当前格高亮。切面板时调用，只改颜色/字重，不动布局。 */
    void setCurrent(int tab) {
        if (tab == current) return;
        current = tab;
        paint();
    }

    int current() {
        return current;
    }

    private void paint() {
        tone(storeTab, current == TAB_STORE, false);
        tone(orderTab, current == TAB_ORDERS, false);
        tone(msgTab, current == TAB_MSG, false);
        tone(gearTab, current == TAB_SETTINGS, true);
    }

    private void tone(TextView t, boolean active, boolean gear) {
        if (t == null) return;
        GradientDrawable[] pair = skinOf(t);
        if (pair != null) t.setBackground(active ? pair[1] : pair[0]);
        t.setTextColor(active ? UiKit.ACCENT : UiKit.TEXT);
        t.setTypeface(!gear && active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    /**
     * 角标 + 转向图标方向。数据一变（采集入库 / 看过列表）就喊一次。
     *
     * 5.6.4 起订单/消息是**全天汇总**，角标自然也是全店合计 ——
     * 底栏不再关心「现在在哪家店」，列表页和店里看到的是同一组数字。
     */
    void refresh() {
        if (rotateIcon != null) {
            /* 图标画的是「按下去会往哪边转」，不是「当前横屏方向」。
               竖屏：按设置方向转到横屏（向右横屏 → 顺时针图标）。
               横屏：按下去是回竖屏，跟来的时候正好相反 ——
                     右转来的，回竖屏得左转；左转来的，回竖屏得右转。
               所以横着的时候把图标取反，这就是用户说的「横屏图标都反了」。 */
            boolean right = Prefs.orientDir(host) == Prefs.DIR_RIGHT;
            if (vertical) right = !right;
            rotateIcon.setImageResource(right
                    ? R.drawable.ic_rotate_right : R.drawable.ic_rotate_left);
        }
        int no = 0, nm = 0;
        try (Db d = new Db(host)) {
            no = d.orderUnreadAll();
            nm = d.msgUnreadAll(7);
        } catch (Throwable ignored) {}
        setLabel(orderTab, "订单", no);
        setLabel(msgTab, "消息", nm);
    }

    /**
     * 角标画在同一个 TextView 里（小一号 + 强调色），不叠 View、不改布局层级。
     * 竖栏只有 46dp 宽，横排写不下，所以横屏时数字另起一行。
     *
     * 字重不在这里动：当前格加粗是 paint() 定的，setText 不会清掉它。
     */
    private void setLabel(TextView t, String label, int badge) {
        if (t == null) return;
        if (badge <= 0) {
            t.setSingleLine(true);
            t.setText(label);
            return;
        }
        String num = badge > 99 ? "99+" : String.valueOf(badge);
        SpannableString ss = new SpannableString(vertical ? label + "\n" + num : label + " " + num);
        int s = label.length() + 1;
        ss.setSpan(new RelativeSizeSpan(vertical ? 0.85f : 0.78f), s, ss.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(UiKit.ACCENT), s, ss.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        t.setSingleLine(!vertical);
        t.setText(ss);
    }

    private int dp(int v) {
        return UiKit.dp(host, v);
    }
}
