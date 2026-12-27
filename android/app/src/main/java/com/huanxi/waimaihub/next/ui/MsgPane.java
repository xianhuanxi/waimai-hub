package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.core.Chat;
import com.huanxi.waimaihub.next.data.AccountStore;
import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.platform.Platforms;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 「消息」面板（5.6.0 起是壳里的一层；5.6.5 起首页和进店后的壳共用这一份）。
 *
 * 会话从平台 IM 页的接口采集回来（见 Hook.parseChats），这里只读。
 * 口径：只显示**近 7 自然日**里有动静的会话，**不分店铺**，纯按最近消息倒序汇总。
 *
 * 5.6.6：点会话**不再直接跳平台**，改成就地展开预览（和订单详情同一套逻辑）：
 *   · 展开区第一行交代「平台 logo + 平台名 · 店铺名 · 顾客」，一眼知道是哪家店谁；
 *   · 聊天记录按条列出，顾客 / 客服分开标；图片、表情统一显示成 [图片]；
 *   · 底部「跳转消息管理页面」按钮，样式与订单页「去平台处理」一致；
 *   · 同时只展开一条，点另一条自动收起上一条；展开即视为已读（底栏角标立刻清）。
 *
 * 5.6.7：
 *  · **横版**：顶部标题条横贯，下面左概览栏 + 右会话列表；
 *  · **星标**：卡片右上角 ☆/★，点亮即长期保存（这条会话连同聊天明细都不受 7 天限制）。
 */
final class MsgPane {

    private static final int[] LOGO = {
            R.drawable.logo_meituan, R.drawable.logo_taobao, R.drawable.logo_jd
    };

    private final Shell shell;
    private final Activity act;
    private final LinearLayout root;

    private LinearLayout listBox;
    private TextView subTitle;
    private ScrollView scroller;
    private boolean landscape = false;
    /** 「店铺id|尾号」→ 顾客姓名（从订单台账拼出来；拼不到就空着走「顾客 7404」） */
    private Map<String, String> names = Collections.emptyMap();
    /** 店铺 id → 店铺名（会话里 store 为空时兜底） */
    private Map<String, String> stores = Collections.emptyMap();
    /** 店铺 id → 平台下标（会话表不存平台，按店铺反查） */
    private Map<String, Integer> plats = Collections.emptyMap();

    /* ===== 就地展开（5.6.6）===== */
    /** 当前展开的那条会话（acc|from）；空 = 全部收起 */
    private String expandedKey = "";
    /** 会话键 → 展开区容器（只用来收起上一条，不重绘整表） */
    private final Map<String, View> detailViews = new HashMap<>();
    /** 会话键 → 未读角标（展开标已读时只藏这一枚，不重画列表） */
    private final Map<String, TextView> badges = new HashMap<>();

    MsgPane(Shell shell, Activity act) {
        this.shell = shell;
        this.act = act;

        root = new LinearLayout(act);
        root.setBackgroundColor(UiKit.BG);
        root.setVisibility(View.GONE);

        scroller = new ScrollView(act);
        scroller.setFillViewport(true);
        listBox = new LinearLayout(act);
        listBox.setOrientation(LinearLayout.VERTICAL);
        /* 和订单页完全一致（两页来回切不能有跳脱感） */
        listBox.setPadding(dp(12), dp(8), dp(12), dp(16));
        scroller.addView(listBox, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        build();
    }

    /** 宿主转屏时调用：true = 横版（左概览 + 右列表）。重复调用无副作用。 */
    void applyOrientation(boolean land) {
        if (land == landscape && root.getChildCount() > 0) return;
        landscape = land;
        build();
        render();
    }

    /**
     * 5.6.8：横版同样不留左侧概览栏 —— 那一栏把列表挤窄，用户口径是「影响观感、删掉」。
     * 会话数 / 未读数已经写在标题下面那行副标题里，信息没丢。
     */
    private void build() {
        root.removeAllViews();
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(buildHeader());

        int sidePad = landscape ? dp(40) : dp(12);
        listBox.setPadding(sidePad, dp(landscape ? 10 : 10), sidePad, dp(16));
        detach(scroller);
        root.addView(scroller, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
    }

    private static void detach(View v) {
        if (v == null) return;
        ViewGroup p = (ViewGroup) v.getParent();
        if (p != null) p.removeView(v);
    }

    View view() {
        return root;
    }

    void refresh() {
        render();
        if (scroller != null) scroller.scrollTo(0, 0);
    }

    private View buildHeader() {
        LinearLayout h = new LinearLayout(act);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.setBackgroundColor(UiKit.BAR_BG);
        /* 左上角的「‹ 返回」已去掉（5.8.8）：底栏「店铺」和系统返回手势都能退一层，
           这里再摆一个返回键是重复入口，还把标题挤到中间。
           左边距 18 和「店铺管理」标题对齐，切页时标题不起伏。 */
        h.setPadding(dp(18), dp(10), dp(12), dp(10));

        LinearLayout titleBox = new LinearLayout(act);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = UiKit.tv(act, "消息", 16, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        subTitle = UiKit.tv(act, "全部店铺", 11, UiKit.SUB);
        titleBox.addView(title);
        titleBox.addView(subTitle);
        h.addView(titleBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        /* 5.6.8：和订单页一致，删掉「刷新 / 去平台」这两个单店页面动作。
           每条会话展开区里的「跳转消息管理页面」已经承担了跳转入口。 */
        return h;
    }

    private void render() {
        List<Chat> list = shell.db().chatsAll(7);
        names = shell.db().customerTailNames();
        stores = shell.db().storeNames();
        plats = platformIndex();
        int unread = 0;
        for (Chat c : list) if (c.unread > 0) unread++;
        java.util.List<String> bad = shell.db().authBadNames();
        String badTip = "";
        if (!bad.isEmpty()) {
            String first = bad.get(0);
            if (first.length() > 6) first = first.substring(0, 6);
            badTip = " · 未登录 " + bad.size() + " 家：" + first + (bad.size() > 1 ? " 等" : "");
        }
        subTitle.setText("全部店铺 · 近7天 " + list.size() + " 个会话"
                + (unread > 0 ? " · " + unread + " 未读" : "")
                + badTip);

        detailViews.clear();
        badges.clear();
        listBox.removeAllViews();
        if (list.isEmpty()) {
            listBox.addView(emptyCard());
            return;
        }
        for (Chat c : list) listBox.addView(chatCard(c, displayName(c)));
    }

    private View emptyCard() {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(20), dp(44), dp(20), dp(44));
        box.setBackground(UiKit.round(act, UiKit.CARD, 14));

        int bad = shell.db().authBadNames().size();
        TextView t1 = UiKit.tv(act, bad > 0 ? "这几家店登录已失效" : "还没有采集到会话", 15, UiKit.TEXT);
        t1.setTypeface(Typeface.DEFAULT_BOLD);
        t1.setGravity(Gravity.CENTER);
        box.addView(t1);

        TextView t2 = UiKit.tv(act, bad > 0
                ? bad + " 家店需要重新登录。进店扫码或输密码，\n登录后会话会自动同步过来。"
                : "消息页打开着的时候会自动采集会话。\n这里只做提醒，回复仍在平台页面里进行。", 12, UiKit.SUB);
        t2.setGravity(Gravity.CENTER);
        t2.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        box.addView(t2, lp);

        TextView go = UiKit.tv(act, "打开消息页", 13, 0xFFFFFFFF);
        go.setGravity(Gravity.CENTER);
        go.setPadding(dp(18), dp(8), dp(18), dp(8));
        go.setBackground(UiKit.round(act, UiKit.ACCENT, 9));
        go.setOnClickListener(v -> shell.openPlatform("msg"));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        glp.topMargin = dp(18);
        box.addView(go, glp);
        return box;
    }

    // ==================== 会话卡片 + 就地展开的预览 ====================

    private View chatCard(final Chat c, String name) {
        final String key = keyOf(c);
        boolean unread = c.unread > 0;

        /* 卡片结构与订单页 orderCard 完全同构（用户口径：消息页要和订单页一致）：
             左侧色条｜第一行 名字 + 未读标 + 星标｜第二行 logo + 平台·店铺 + 时间｜第三行 最新一句
           所以这里没有头像 —— 订单页也没有，两页左右切换时不会一页有头像一页没有。 */
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setBackground(UiKit.round(act, unread ? 0xFFFFFBF9 : UiKit.CARD, 12));

        View stripe = new View(act);
        stripe.setBackgroundColor(unread ? UiKit.ACCENT : 0xFFE8E2DA);
        card.addView(stripe, new LinearLayout.LayoutParams(
                dp(unread ? 4 : 3), LinearLayout.LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        card.addView(col, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(12), dp(11), dp(12), dp(11));

        /* 第一行：顾客名 ｜ 未读标 ｜ ☆ */
        LinearLayout r1 = new LinearLayout(act);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        TextView who = UiKit.tv(act, name, 15, UiKit.TEXT);
        who.setTypeface(Typeface.DEFAULT_BOLD);
        who.setSingleLine(true);
        who.setEllipsize(TextUtils.TruncateAt.END);
        r1.addView(who, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        /* 未读数改成订单页「退货申请」那种浅红小标签：不再压头像、不再占右列宽度，
           各卡第一行高度恒定，时间也就不会掉到第二行。 */
        if (unread) {
            TextView nb = UiKit.tv(act, "未读 " + (c.unread > 99 ? "99+" : c.unread),
                    10, 0xFFC0616B);
            nb.setSingleLine(true);
            nb.setPadding(dp(5), dp(1), dp(5), dp(1));
            nb.setBackground(UiKit.round(act, 0xFFFBEBEC, 4));
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            nlp.leftMargin = dp(6);
            nlp.rightMargin = dp(6);
            r1.addView(nb, nlp);
            badges.put(key, nb);
        }

        final TextView star = UiKit.tv(act, c.star ? "★" : "☆", 17,
                c.star ? UiKit.ACCENT : 0xFFC6BCB4);
        star.setGravity(Gravity.CENTER);
        star.setPadding(dp(8), 0, dp(2), 0);
        star.setOnClickListener(v -> toggleStar(c, star));
        r1.addView(star);
        head.addView(r1);

        /* 第二行：平台 logo ｜ 平台名 · 店铺名 ｜ 时间（右） */
        LinearLayout r2 = new LinearLayout(act);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        r2.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(act);
        logo.setImageResource(logoOf(c));
        int lsz = dp(15);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(lsz, lsz);
        llp.rightMargin = dp(5);
        r2.addView(logo, llp);

        String plat = platOf(c);
        String st = storeOf(c);
        TextView meta = UiKit.tv(act, st.isEmpty() ? plat : plat + " · " + st, 11.5f, UiKit.SUB);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        r2.addView(meta, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        String when = c.ts > 0 ? UiKit.shortAgo(c.ts)
                : (c.time == null || c.time.isEmpty() ? "" : c.time);
        TextView time = UiKit.tv(act, when, 11, UiKit.SUB);
        time.setSingleLine(true);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wlp.leftMargin = dp(8);
        r2.addView(time, wlp);

        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = dp(6);
        head.addView(r2, r2lp);

        /* 第三行：最新一句（订单页对应位置是「备注」行） */
        String preview = c.preview == null || c.preview.trim().isEmpty()
                ? "（无内容）" : Db.cleanLine(c.preview);
        TextView prev = UiKit.tv(act, preview, 12, unread ? 0xFF7A6E6A : UiKit.SUB);
        prev.setSingleLine(true);
        prev.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(5);
        head.addView(prev, plp);

        col.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        /* 展开区：初始 GONE，第一次点开才填内容（几十条会话不必先画一遍） */
        LinearLayout detail = new LinearLayout(act);
        detail.setOrientation(LinearLayout.VERTICAL);
        detail.setVisibility(View.GONE);
        col.addView(detail, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        detailViews.put(key, detail);
        if (key.equals(expandedKey)) {
            fillDetail(detail, c);
            detail.setVisibility(View.VISIBLE);
        }

        head.setOnClickListener(v -> toggle(c, detail, card));

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(8);
        card.setLayoutParams(clp);
        return card;
    }

    /** 星标开关：写库 + 改字形，不动列表顺序。 */
    private void toggleStar(Chat c, TextView star) {
        boolean now = !c.star;
        c.star = now;
        star.setText(now ? "★" : "☆");
        star.setTextColor(now ? UiKit.ACCENT : 0xFFC6BCB4);
        String acc = accOf(c);
        try { shell.db().setChatStar(acc, c.from, now); } catch (Throwable ignored) {}
        UiKit.toast(act, now ? "已收藏：这段会话 7 天后仍保留" : "已取消收藏");
        /* 星标会话的聊天明细不再按 7 天截断：已展开的那条就地补全 */
        if (now && keyOf(c).equals(expandedKey)) {
            View d = detailViews.get(expandedKey);
            if (d instanceof LinearLayout) {
                LinearLayout box = (LinearLayout) d;
                box.removeAllViews();
                fillDetail(box, c);
            }
        }
    }

    /**
     * 展开 / 收起。**同时只留一条**：点新的先把旧的 setGONE，
     * 不整表重建（重建会把滚动位置弹回顶部）。
     *
     * 展开就等于看过了：标已读 + 底栏角标立刻清 —— 点开那一瞬间用户已经在读内容了。
     */
    private void toggle(Chat c, LinearLayout detail, LinearLayout wrap) {
        final String key = keyOf(c);
        if (key.equals(expandedKey)) {
            detail.setVisibility(View.GONE);
            expandedKey = "";
            return;
        }
        View old = detailViews.get(expandedKey);
        if (old != null) old.setVisibility(View.GONE);

        if (detail.getChildCount() == 0) fillDetail(detail, c);
        detail.setVisibility(View.VISIBLE);
        expandedKey = key;

        String acc = accOf(c);
        if (!acc.isEmpty()) shell.db().markChatRead(acc, c.from);
        c.unread = 0;
        TextView b = badges.get(key);
        if (b != null) b.setVisibility(View.GONE);
        /* 已读：底色转白、左侧色条转灰（订单页看过之后也是这个样子） */
        wrap.setBackground(UiKit.round(act, UiKit.CARD, 12));
        View stripe = wrap.getChildAt(0);
        if (stripe != null) stripe.setBackgroundColor(0xFFE8E2DA);
        shell.refreshBadges();
    }

    /** 预览内容：门店行 + 聊天记录 + 「跳转消息管理页面」。 */
    private void fillDetail(LinearLayout box, Chat c) {
        final String acc = accOf(c);
        int padH = dp(12);
        box.setPadding(padH, 0, padH, dp(13));

        View line = new View(act);
        line.setBackgroundColor(UiKit.LINE);
        box.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        /* 1) 门店行：平台 logo + 平台名 · 店铺名 · 顾客（展开就要能看出是哪家店谁） */
        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(11), 0, dp(6));

        ImageView logo = new ImageView(act);
        logo.setImageResource(logoOf(c));
        int lsz = dp(16);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(lsz, lsz);
        llp.rightMargin = dp(6);
        head.addView(logo, llp);

        StringBuilder sb = new StringBuilder(platOf(c));
        String st = storeOf(c);
        if (!st.isEmpty()) sb.append(" · ").append(st);
        /* 这里不再重复顾客名：卡片第一行就是「R** · 姓名 · 尾号」，
           展开区第一行只交代「哪家店的会话」，和订单页详情同样的去重口径。 */
        TextView meta = UiKit.tv(act, sb.toString(), 12, UiKit.SUB);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(meta, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        box.addView(head);

        /* 2) 小标题 + 口径（只留最近一日；平台一次只回传最近一句） */
        LinearLayout cap = new LinearLayout(act);
        cap.setOrientation(LinearLayout.HORIZONTAL);
        cap.setGravity(Gravity.CENTER_VERTICAL);
        cap.setPadding(0, dp(4), 0, dp(3));

        TextView capTitle = UiKit.tv(act, "聊天记录", 13, UiKit.TEXT);
        capTitle.setTypeface(Typeface.DEFAULT_BOLD);
        cap.addView(capTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView capNote = UiKit.tv(act, c.star ? "已收藏 · 全部保留" : "近 7 天 · 打开平台页时持续补录",
                10.5f, c.star ? UiKit.ACCENT : UiKit.SUB);
        capNote.setSingleLine(true);
        cap.addView(capNote);
        box.addView(cap);

        /* 3) 逐条明细：顾客 / 客服分开标，图片统一 [图片] */
        List<String[]> lines = shell.db().chatLines(acc, c.from, c.star ? 0 : 7);
        if (lines == null || lines.isEmpty()) {
            String one = c.preview == null ? "" : Db.cleanLine(c.preview);
            if (!one.isEmpty()) {
                box.addView(lineRow(c.auto ? "a" : (c.mine ? "s" : "c"), one, c.ts));
                box.addView(hint("平台只回传了最近一句；更早的内容要在平台消息页打开着时才会补录。"));
            } else {
                box.addView(hint("平台还没回传这段会话的内容。"));
            }
        } else {
            /* 自动回复会被平台每轮重复回传，于是同一条文案在库里既有一条「我方发的」、
               又有一条被老版本误判成「顾客发的」（见 5.8.7 修的角色判定）。
               这里按文案去重：一句话只要我方的记录里出现过，顾客侧的同文案行就不再画 ——
               顾客不可能一字不差地复述商家的自动回复。
               相邻重复的我方行也一并合并（同一句欢迎语连发两次只留一条）。 */
            java.util.Set<String> mineTexts = new java.util.HashSet<>();
            for (String[] ln : lines) if (!"c".equals(ln[0])) mineTexts.add(ln[1]);

            String lastMine = null;
            for (String[] ln : lines) {
                boolean cust = "c".equals(ln[0]);
                if (cust && mineTexts.contains(ln[1])) continue;
                if (!cust && ln[1].equals(lastMine)) continue;
                lastMine = cust ? null : ln[1];
                box.addView(lineRow(ln[0], ln[1], numOf(ln[2])));
            }
        }

        /* 4) 底部按钮：和订单页「去平台处理」同一套样式（强调色实心、圆角 9、13sp 白字） */
        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        btns.setPadding(0, dp(12), 0, 0);

        TextView go = UiKit.tv(act, "跳转消息管理页面", 13, 0xFFFFFFFF);
        go.setGravity(Gravity.CENTER);
        go.setPadding(dp(14), dp(9), dp(14), dp(9));
        go.setBackground(UiKit.round(act, UiKit.ACCENT, 9));
        go.setOnClickListener(v -> shell.openPlatformOf(acc, "msg"));
        btns.addView(go, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        box.addView(btns);
    }

    /** 一条聊天记录：左「顾客 / 客服 / 自动」，中间内容（可换行），右时间。 */
    private View lineRow(String side, String text, long ts) {
        boolean customer = "c".equals(side);
        boolean auto = "a".equals(side);
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(4), 0, dp(4));

        /* 「自动」比「客服」再淡一档：一眼能看出这句不是客服手打的 */
        TextView tag = UiKit.tv(act, customer ? "顾客" : (auto ? "自动" : "客服"), 11,
                customer ? UiKit.ACCENT : (auto ? 0xFFA9A29C : UiKit.SUB));
        tag.setMinWidth(dp(30));
        tag.setPadding(0, dp(1), dp(6), 0);
        tag.setSingleLine(true);
        row.addView(tag);

        TextView body = UiKit.tv(act, text, 13, customer ? UiKit.TEXT : 0xFF8C807B);
        body.setLineSpacing(dp(2), 1f);
        row.addView(body, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView when = UiKit.tv(act, UiKit.shortAgo(ts), 10.5f, UiKit.SUB);
        when.setSingleLine(true);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wlp.leftMargin = dp(8);
        row.addView(when, wlp);
        return row;
    }

    private View hint(String s) {
        TextView t = UiKit.tv(act, s, 11, UiKit.SUB);
        t.setLineSpacing(dp(3), 1f);
        t.setPadding(0, dp(5), 0, dp(2));
        return t;
    }

    // ==================== 取值 ====================

    /** 店铺 id → 平台下标（会话表不存平台，按店铺反查；账号表是唯一真源）。 */
    private Map<String, Integer> platformIndex() {
        Map<String, Integer> out = new HashMap<>();
        try {
            for (String r : shell.db().accounts()) {
                String[] f = r.split("\\|");
                if (f.length < 3) continue;
                try { out.put(f[0], Integer.parseInt(f[2])); } catch (Exception ignored) {}
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private String platOf(Chat c) {
        Integer idx = plats.get(accOf(c));
        if (idx == null) {
            AccountStore.Account a = shell.account();
            idx = a == null ? 0 : a.platform;
        }
        return Platforms.NAMES[Math.max(0, Math.min(2, idx))];
    }

    private int logoOf(Chat c) {        Integer idx = plats.get(accOf(c));
        if (idx == null) {
            AccountStore.Account a = shell.account();
            idx = a == null ? 0 : a.platform;
        }
        return LOGO[Math.max(0, Math.min(LOGO.length - 1, idx))];
    }

    /**
     * 列表上显示的名字（2026-12-09 用户口径重定）。
     *
     * 客服是拿着「会话接待」页去回消息的，所以**第一位必须是平台那边的会话名**：
     *   美团内信给 c_name，形如「R**」——和客服工作台左侧列表一字不差。
     *
     * 规则：
     *   · 没下过单 → 只显示 R**（方便客服回平台里按名字找人）；
     *   · 下过单   → 后面缀上订单里的姓名 + 手机尾号：`R** · 景(先生) · 5303`；
     *   · 平台没给会话名（淘宝/京东 IM）→ 有订单姓名就用「姓名 · 尾号」，否则退回原文。
     */
    private String displayName(Chat c) {
        String tail = c.tail == null ? "" : c.tail.trim();
        /* 姓名按「店铺|尾号」取：不同店的顾客可能撞尾号，不能混着用 */
        String real = tail.isEmpty() ? "" : names.get((c.acc == null ? "" : c.acc) + "|" + tail);
        real = real == null ? "" : real.trim();
        boolean ordered = c.orders > 0 || !real.isEmpty();

        String nick = c.nick == null ? "" : c.nick.trim();
        if (nick.isEmpty()) {
            if (!real.isEmpty()) return tail.isEmpty() ? real : real + " · " + tail;
            return c.from == null ? "" : c.from;
        }
        if (!ordered) return nick;

        StringBuilder sb = new StringBuilder(nick);
        if (!real.isEmpty()) sb.append(" · ").append(real);
        if (!tail.isEmpty()) sb.append(" · ").append(tail);
        return sb.toString();
    }

    /** 会话所属店铺名：库里 store → accounts 兜底 → 空（空就不画标签）。 */
    private String storeOf(Chat c) {
        String s = c.store == null ? "" : c.store.trim();
        if (!s.isEmpty()) return s;
        String n = stores.get(c.acc == null ? "" : c.acc);
        return n == null ? "" : n;
    }

    /** 会话归属店铺 id：库里 acc → 当前店兜底 → 空（老数据可能没落 account）。 */
    private String accOf(Chat c) {
        String acc = c.acc == null ? "" : c.acc;
        if (acc.isEmpty()) {
            AccountStore.Account a = shell.account();
            acc = a == null ? "" : a.id;
        }
        return acc;
    }

    /** 跨店唯一键（同一家店同一个人算一条）。 */
    private String keyOf(Chat c) {
        return accOf(c) + "|" + c.from;
    }

    private static long numOf(String s) {
        try { return Long.parseLong(s == null ? "" : s.trim()); } catch (Exception e) { return 0; }
    }


    private int dp(int v) {
        return UiKit.dp(act, v);
    }
}
