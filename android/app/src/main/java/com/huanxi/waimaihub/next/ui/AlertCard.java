package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 提醒卡片（应用内对话框与锁屏弹窗共用一份外观）。
 *
 * 两个入口都想让用户「一眼知道是哪家店、出了什么事、点哪儿去处理」，
 * 所以结构固定：类型标签 → 店名（最大字）→ 平台 → 一句话 → 两个按钮。
 * 店名是全卡最醒目的东西：用户看到的第一个问题是「哪家店」。
 */
final class AlertCard {

    private AlertCard() {}

    /** 类型对应的强调色：订单暖橙、消息品牌粉、退货深红 */
    static int tint(String kind) {
        if ("order".equals(kind)) return 0xFFD08A5E;
        if ("refund".equals(kind)) return 0xFFB25B5B;
        return 0xFFC98B8B;
    }

    static String label(String kind, int n) {
        if ("order".equals(kind)) return n > 1 ? ("新订单 " + n + " 条") : "新订单";
        if ("refund".equals(kind)) return n > 1 ? ("退货申请 " + n + " 笔") : "退货申请";
        return n > 1 ? ("新消息 " + n + " 条") : "新消息";
    }

    /**
     * 卡片在容器里的布局参数：**必须给死宽度**。
     *
     * 5.8.13 的真机上这张卡是这样坏的：店名「京东秒送」显示成「京…」、
     * 正文被切一半、下面两个按钮整行不见了（只剩一个小圆点）。
     * 原因是外层用了 WRAP_CONTENT，而卡片内部的店名 / 正文 / 按钮行都是 MATCH_PARENT ——
     * 父级先「不知道自己多宽」，这些 MATCH_PARENT 子项在测量时就拿到 0 宽，
     * 于是 singleLine + ellipsize 的店名自动缩成一个字，按钮行宽度也是 0。
     *
     * 现在按「屏宽 − 两侧留白」算一个确定值（最宽 400dp，平板/横屏也不至于拉成一条），
     * 外部两处（前台对话框、锁屏弹窗）都用这份，外观只在这里定义一次。
     */
    static android.widget.FrameLayout.LayoutParams frame(Activity a) {
        int dp = UiKit.dp(a, 1);
        int w = a.getResources().getDisplayMetrics().widthPixels - 22 * dp * 2;
        int max = 400 * dp;
        if (w > max) w = max;
        int min = 200 * dp;
        if (w < min) w = min;
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                w, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        return lp;
    }

    /**
     * @param go      点「去看看」
     * @param dismiss 点「知道了」
     */
    static View build(Activity a, String plat, String store, String kind, int n,
                      String text, Runnable go, Runnable dismiss) {
        int dp = UiKit.dp(a, 1);
        int tint = tint(kind);

        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(20 * dp, 18 * dp, 20 * dp, 16 * dp);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(18 * dp);
        card.setBackground(bg);
        card.setElevation(8 * dp);

        /* ① 类型标签：小圆点 + 文字 */
        LinearLayout tag = new LinearLayout(a);
        tag.setOrientation(LinearLayout.HORIZONTAL);
        tag.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(a);
        GradientDrawable dg = new GradientDrawable();
        dg.setShape(GradientDrawable.OVAL);
        dg.setColor(tint);
        dot.setBackground(dg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(7 * dp, 7 * dp);
        dlp.rightMargin = 7 * dp;
        tag.addView(dot, dlp);
        TextView tagTv = UiKit.tv(a, label(kind, n), 12, tint);
        tagTv.setTypeface(Typeface.DEFAULT_BOLD);
        tag.addView(tagTv);
        card.addView(tag);

        /* ② 店名：整张卡的主角 */
        TextView name = UiKit.tv(a, store == null || store.isEmpty() ? plat : store, 21, UiKit.TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = 10 * dp;
        card.addView(name, nlp);

        /* ③ 平台（店名已经等于平台时就不重复） */
        String p = plat == null ? "" : plat;
        if (!p.isEmpty() && !p.equals(store)) {
            TextView sub = UiKit.tv(a, p, 12, UiKit.SUB);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.topMargin = 3 * dp;
            card.addView(sub, slp);
        }

        /* ④ 一句话 */
        if (text != null && !text.isEmpty()) {
            TextView body = UiKit.tv(a, text, 14, 0xFF6B5F5F);
            body.setLineSpacing(4 * dp, 1f);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.topMargin = 12 * dp;
            card.addView(body, blp);
        }

        /* ⑤ 两个按钮：「知道了」轻，「去看看」重（默认动作要显眼） */
        LinearLayout btns = new LinearLayout(a);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btlp.topMargin = 18 * dp;

        TextView cancel = pill(a, "知道了", 0x00000000, UiKit.SUB, 1);
        cancel.setOnClickListener(v -> { if (dismiss != null) dismiss.run(); });

        TextView ok = pill(a, "去看看", tint, 0xFFFFFFFF, 0);
        ok.setOnClickListener(v -> { if (go != null) go.run(); });

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.rightMargin = 10 * dp;
        btns.addView(cancel, clp);
        btns.addView(ok, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        card.addView(btns, btlp);

        return card;
    }

    private static TextView pill(Activity a, String s, int fill, int textColor, int strokeDp) {
        int dp = UiKit.dp(a, 1);
        TextView t = UiKit.tv(a, s, 14, textColor);
        t.setGravity(Gravity.CENTER);
        t.setPadding(18 * dp, 10 * dp, 18 * dp, 10 * dp);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(22 * dp);
        if (fill == 0x00000000) {
            g.setColor(0x00000000);
            g.setStroke(Math.max(1, strokeDp * dp / 2), 0xFFE2D9D5);
        } else {
            g.setColor(fill);
        }
        t.setBackground(g);
        t.setClickable(true);
        return t;
    }
}
