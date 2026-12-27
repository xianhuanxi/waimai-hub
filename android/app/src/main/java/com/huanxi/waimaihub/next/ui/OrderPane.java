package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.core.Order;
import com.huanxi.waimaihub.next.core.Phone;
import com.huanxi.waimaihub.next.platform.Platforms;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「订单」面板（5.6.0 起是壳里的一层，不再是独立 Activity）。
 * 5.6.5 起**两处宿主共用**：首页（店铺管理页）和进店后的壳 —— 都是全天汇总，
 * 所以这一页不再需要「当前是哪家店」，宿主只需给一个 Db。
 *
 * 数据来自采集（店铺页 hook 平台订单接口 → 落库），这里只读不抓。
 * 口径统一成**近 7 自然日**：没有「全部」，因为更早的订单采集时就不落库了。
 *
 * 5.6.1 起详情不再弹窗，而是在卡片下方就地展开：同一时刻只展开一单，
 * 点另一单会自动把上一单收起来。这样边看单边对照列表，不用来回关窗。
 *
 * 5.6.4：**不分店铺**，所有店的订单汇总成一条时间线（用户口径：按时间顺序排），
 * 每家店在卡片第二行用「平台 · 店铺名」标出来。
 *
 * 5.6.7：
 *  · **横版**：顶部标题条横贯，下面左「时间范围 / 概览」控制栏 + 右订单列表；
 *  · **星标**：卡片右上角 ☆/★，点亮即长期保存，7 天窗口不再淘汰这一单。
 */
final class OrderPane {

    /** 每条 60 单，点「加载更多」再加 60 —— 近 7 天几百单也不会一次性 inflate 卡顿 */
    private static final int PAGE = 60;
    /** 预定单印章的红：正红，和站内其它红（售后 #C0616B 偏玫瑰）区分开，一眼是「章」。 */
    private static final int SEAL_RED = 0xFFE01B1B;

    private final Shell shell;
    private final Activity act;
    private final LinearLayout root;

    private int days = 7;                 // 5.6.8：不再给用户切时间范围，固定近 7 自然日
    private int shown = PAGE;

    /** 本次进入时仍是未读的订单号：本次高亮，稍后清角标 */
    private final Set<String> newNos = new HashSet<>();

    /** 当前展开的那一单（订单号）；空 = 全部收起 */
    private String expandedNo = "";
    /** 订单号 → 详情容器（只用来收起上一单，不重新 render） */
    private final Map<String, View> detailViews = new HashMap<>();

    /** 店铺 id → 店铺名（订单里 store 为空时兜底显示） */
    private Map<String, String> stores = new HashMap<>();

    private LinearLayout listBox;
    private ScrollView scroller;
    private TextView subTitle;
    private boolean landscape = false;

    OrderPane(Shell shell, Activity act) {
        this.shell = shell;
        this.act = act;

        root = new LinearLayout(act);
        root.setBackgroundColor(UiKit.BG);
        root.setVisibility(View.GONE);

        scroller = new ScrollView(act);
        scroller.setFillViewport(true);
        listBox = new LinearLayout(act);
        listBox.setOrientation(LinearLayout.VERTICAL);
        /* 左右/上下边距和消息页保持完全一致（用户口径：两页切换不能有跳脱感）。
           两页的 builder 里都从同一个常量取，改一处记得改另一处。 */
        listBox.setPadding(dp(12), dp(8), dp(12), dp(16));
        scroller.addView(listBox, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        build();
    }

    /** 宿主转屏时调用：true = 横版（左控制栏 + 右列表）。重复调用无副作用。 */
    void applyOrientation(boolean land) {
        if (land == landscape && root.getChildCount() > 0) return;
        landscape = land;
        build();
        render();
    }

    /**
     * 5.6.8：横版不再留左侧控制栏（时间筛选 + 概览 + 提示）。
     * 用户口径：那一条「影响观感、没什么用处」，横屏把宽度整条让给列表；
     * 列表左右留一点边距，避免卡片在宽屏上被拉成一整行。
     */
    private void build() {
        root.removeAllViews();
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(buildHeader());

        int sidePad = landscape ? dp(40) : dp(12);
        listBox.setPadding(sidePad, dp(landscape ? 10 : 8), sidePad, dp(16));
        detach(scroller);
        root.addView(scroller, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
    }

    /** 重建布局时把共用控件从旧父容器摘下来（否则 addView 会因「已有 parent」抛异常）。 */
    private static void detach(View v) {
        if (v == null) return;
        ViewGroup p = (ViewGroup) v.getParent();
        if (p != null) p.removeView(v);
    }

    View view() {
        return root;
    }

    /**
     * 每次切到这一页都调一次：先取未读快照（本次列表高亮用），再把角标清零。
     * 和微信一个口径 —— 看到列表就算看过了。
     */
    void refresh() {
        newNos.clear();
        for (Order o : shell.db().ordersAll(7)) {
            if (o.unread == 1) newNos.add(keyOf(o));
        }
        /* 看过汇总列表 = 全店的单都算看过了（角标一次清干净） */
        try { shell.db().markOrdersReadAll(); } catch (Throwable ignored) {}
        render();
        if (scroller != null) scroller.scrollTo(0, 0);
    }

    // ==================== 顶栏 ====================

    private View buildHeader() {
        LinearLayout h = new LinearLayout(act);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.setBackgroundColor(UiKit.BAR_BG);
        /* 左上角的「‹ 返回」已去掉（5.8.8）：底栏「店铺」和系统返回手势都能退一层。
           左边距 18 和「店铺管理」标题对齐，切页时标题不起伏。 */
        h.setPadding(dp(18), dp(10), dp(12), dp(10));

        LinearLayout titleBox = new LinearLayout(act);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = UiKit.tv(act, "订单", 16, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        subTitle = UiKit.tv(act, "全部店铺", 11, UiKit.SUB);
        titleBox.addView(title);
        titleBox.addView(subTitle);
        h.addView(titleBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        /* 5.6.8：顶栏不再放「刷新 / 去平台」。
           这一页是汇总台账，刷新是单店页面才有的动作；去平台要选哪家店，
           和「点开某一条再跳」是重复入口，用户口径：删掉。 */
        return h;
    }

    // ==================== 列表 ====================

    private void render() {
        /* 不再按状态筛选：状态只是平台那边的流程标记，这里只做「有单 / 新单」的台账。
           跨店汇总：ordersAll 已按下单时间倒序排好（未读不再置顶）。 */
        List<Order> list = shell.db().ordersAll(days);
        stores = shell.db().storeNames();
        listBox.removeAllViews();
        detailViews.clear();

        java.util.Set<String> accs = new java.util.HashSet<>();
        for (Order o : list) accs.add(o.acc);
        /* 诊断（2026-12-10）：用户报「某单点『去平台处理』一闪又回列表」。
           那条路径只可能是「进店页拿不到账号」→ 所以先把台账里每条单的账号
           跟现存店铺账号（storeNames）对一遍，缺账号的单会在这里点名。 */
        try {
            StringBuilder miss = new StringBuilder();
            for (Order o : list) {
                if (stores.get(o.acc) == null) {
                    if (miss.length() > 0) miss.append(" , ");
                    miss.append("[").append(o.acc).append("|").append(o.store).append("|").append(o.no).append("]");
                }
            }
            android.util.Log.d("wmord", "台账 " + list.size() + " 条 · 店铺 " + stores.size()
                    + " 家 · 缺账号单：" + (miss.length() == 0 ? "无" : miss));
        } catch (Throwable ignored) {}
        /* 登录失效的店，单已经藏起来了（Db.ordersAll 过滤）。
           必须说清是哪家，否则用户只知道「单少了」，也不知道该去登哪一家。 */
        java.util.List<String> bad = shell.db().authBadNames();
        String badTip = "";
        if (!bad.isEmpty()) {
            String first = bad.get(0);
            if (first.length() > 6) first = first.substring(0, 6);
            badTip = " · 未登录 " + bad.size() + " 家：" + first + (bad.size() > 1 ? " 等" : "");
        }
        String summary = "全部店铺 · " + (accs.size() > 1 ? accs.size() + " 家 · " : "")
                + list.size() + " 单"
                + (newNos.isEmpty() ? "" : " · 新 " + newNos.size())
                + badTip;
        subTitle.setText(summary);

        /* 转屏 / 回到本页时列表会重画：原来展开的那一单如果还在，就继续展开，
           不再「一转屏全部收起、还得再点一次」。不在了就自然收起。 */
        boolean stillThere = false;
        for (Order o : list) if (keyOf(o).equals(expandedNo)) { stillThere = true; break; }
        if (!stillThere) expandedNo = "";

        if (list.isEmpty()) {
            listBox.addView(emptyCard());
            return;
        }

        int n = Math.min(list.size(), shown);
        for (int i = 0; i < n; i++) listBox.addView(orderCard(list.get(i)));

        if (list.size() > n) {
            TextView more = UiKit.tv(act, "加载更多（还有 " + (list.size() - n) + " 单）", 13, UiKit.SUB);
            more.setGravity(Gravity.CENTER);
            more.setPadding(0, dp(12), 0, dp(12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            more.setLayoutParams(lp);
            more.setOnClickListener(v -> {
                shown += PAGE;
                render();
            });
            listBox.addView(more);
        }
    }

    private View emptyCard() {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(20), dp(44), dp(20), dp(44));
        box.setBackground(UiKit.round(act, UiKit.CARD, 14));

        /* 空列表有两种原因：真的没单，或者有单但那几家店登录失效被藏了。
           不区分的话，用户会以为「单丢了」。 */
        int bad = shell.db().authBadNames().size();
        TextView t1 = UiKit.tv(act, bad > 0 ? "这几家店登录已失效" : "还没有采集到订单",
                15, UiKit.TEXT);
        t1.setTypeface(Typeface.DEFAULT_BOLD);
        t1.setGravity(Gravity.CENTER);
        box.addView(t1);

        TextView t2 = UiKit.tv(act, bad > 0
                ? bad + " 家店需要重新登录。进店扫码或输密码，\n登录后订单会自动同步过来。"
                : "回到店铺页停留一会儿，页面自己会拉订单，\n抓到后这里立刻就能看到。", 12, UiKit.SUB);
        t2.setGravity(Gravity.CENTER);
        t2.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        box.addView(t2, lp);

        TextView go = UiKit.tv(act, "去店铺页", 13, 0xFFFFFFFF);
        go.setGravity(Gravity.CENTER);
        go.setPadding(dp(18), dp(8), dp(18), dp(8));
        go.setBackground(UiKit.round(act, UiKit.ACCENT, 9));
        go.setOnClickListener(v -> shell.showStore());
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        glp.topMargin = dp(18);
        box.addView(go, glp);
        return box;
    }

    // ==================== 卡片 + 就地展开的详情 ====================

    private View orderCard(final Order o) {
        boolean isNew = newNos.contains(keyOf(o));

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setBackground(UiKit.round(act, isNew ? 0xFFFFFBF9 : UiKit.CARD, 12));

        /* 左侧色条只区分「新单 / 已看过」，不再按平台状态上色：
           状态是平台内部流程，用户明确说不要在列表上标记。 */
        View stripe = new View(act);
        stripe.setBackgroundColor(isNew ? UiKit.ACCENT : 0xFFE8E2DA);
        card.addView(stripe, new LinearLayout.LayoutParams(
                dp(isNew ? 4 : 3), LinearLayout.LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        card.addView(col, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(12), dp(11), dp(12), dp(11));

        /* 第一行：顾客名称 + 手机尾号 ｜ 金额（预计收入） ｜ ☆ */
        LinearLayout r1 = new LinearLayout(act);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        TextView who = UiKit.tv(act, who(o) + tailSuffix(o), 15, UiKit.TEXT);
        who.setTypeface(Typeface.DEFAULT_BOLD);
        who.setSingleLine(true);
        who.setEllipsize(TextUtils.TruncateAt.END);
        r1.addView(who, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        /* 老客标识：平台给了「本店累计下单 N 次」才显示（N>1 才算回头客）。
           平台没给就空着 —— 不拿本地 7 天台账凑数，那个数会把人看成老客。 */
        if (o.times > 1) {
            TextView rep = UiKit.tv(act, "下单 " + o.times + " 次", 10, 0xFFB08968);
            rep.setSingleLine(true);
            rep.setPadding(dp(5), dp(1), dp(5), dp(1));
            rep.setBackground(UiKit.round(act, 0xFFF7EFE3, 4));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.leftMargin = dp(6);
            r1.addView(rep, rlp);
        }

        /* 退货/退款申请：平台判了售后就在姓名旁挂个红标，列表里一眼能挑出来 */
        if (o.refund) {
            TextView rf = UiKit.tv(act, "退货申请", 10, 0xFFC0616B);
            rf.setSingleLine(true);
            rf.setPadding(dp(5), dp(1), dp(5), dp(1));
            rf.setBackground(UiKit.round(act, 0xFFFBEBEC, 4));
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            flp.leftMargin = dp(6);
            flp.rightMargin = dp(6);
            r1.addView(rf, flp);
        }

        /* 金额回到第一行右侧（和 5.6.9 一样的排法），但显示的是**预计收入**：
           用户要点是「这单到手多少」，实付只在详情里作参照。
           平台没给预计收入时才退回实付，避免这一格空着。 */
        String cardAmount = income(o);
        if (cardAmount.isEmpty()) cardAmount = paid(o);
        TextView amount = UiKit.tv(act, cardAmount.isEmpty() ? "—" : cardAmount, 15, UiKit.ACCENT);
        amount.setTypeface(Typeface.DEFAULT_BOLD);
        amount.setSingleLine(true);
        r1.addView(amount);

        /* 星标：点亮 = 这条长期保存，7 天窗口不再淘汰它。
           单独一个可点 TextView，自己吃掉点击，不会连带把详情展开 */
        final TextView star = UiKit.tv(act, o.star ? "★" : "☆", 17,
                o.star ? UiKit.ACCENT : 0xFFC6BCB4);
        star.setGravity(Gravity.CENTER);
        star.setPadding(dp(8), 0, dp(2), 0);
        star.setOnClickListener(v -> toggleStar(o, star));
        r1.addView(star);
        head.addView(r1);

        /* 第二行：平台 logo ｜ 平台名 · 店铺名 · 订单序号 ｜ 下单时间（右） */
        LinearLayout r2 = new LinearLayout(act);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        r2.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(act);
        logo.setImageResource(logoOf(o));
        int lsz = dp(15);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(lsz, lsz);
        llp.rightMargin = dp(5);
        r2.addView(logo, llp);

        /* 第二行要一眼看出「这是哪家店的单」：平台名 · 店铺名 · #序号。
           店铺名优先用采集时存的 store，没有就用 accounts 里的店名兜底。 */
        String seq = " · " + seqText(o);
        String platName = o.plat == null ? "" : o.plat.trim();
        String storeName = storeName(o);
        String head2 = (platName.isEmpty() ? "" : platName + " · ") + storeName + seq;
        TextView meta = UiKit.tv(act, head2, 11.5f, UiKit.SUB);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        r2.addView(meta, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        /* 右侧不再标下单时间（用户口径 2026-12-10：简洁条目不要下单时间），
           改标**预计送达** —— 老板真正关心的是「这单几点要送到」。
           平台没给预计送达就空着，不拿下单时间凑数、也不编。 */
        String etaTxt = shortEta(o.eta);
        if (!etaTxt.isEmpty()) {
            TextView when = UiKit.tv(act, "预计 " + etaTxt, 11, 0xFF8C7B6B);
            when.setSingleLine(true);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wlp.leftMargin = dp(8);
            r2.addView(when, wlp);
        }

        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = dp(6);
        head.addView(r2, r2lp);

        if (o.note != null && !o.note.trim().isEmpty()) {
            TextView nt = UiKit.tv(act, "备注：" + o.note.trim(), 11, 0xFFB08968);
            nt.setMaxLines(2);
            nt.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(5);
            head.addView(nt, lp);
        }
        /* 预定单印章：盖在**头部区**中部，不是整张卡居中。
           为什么（2026-12-10 实测）：卡片展开后详情把整卡撑高三四倍，
           按整卡居中的印章会落到「商品明细」上，正好挡住商品名；
           挂在头部区就永远是「条目中部」，展开、收起都不动。 */
        if (o.reserve) {
            FrameLayout headWrap = new FrameLayout(act);
            headWrap.setClipChildren(false);
            headWrap.setClipToPadding(false);
            headWrap.addView(head, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

            /* 三字「预定单」+ 17sp + 大红色（用户口径 2026-12-10）：
               原来 13sp 的「预 定」偏小，扫一眼容易和金额旁边的红字混；加大到 17sp、
               正红 #E01B1B、描边 2dp、不透明度 .86，隔着半米也能认出来。 */
            TextView seal = UiKit.tv(act, "预定单", 17, SEAL_RED);
            seal.setTypeface(Typeface.DEFAULT_BOLD);
            seal.setLetterSpacing(0.1f);
            seal.setGravity(Gravity.CENTER);
            seal.setPadding(dp(13), dp(5), dp(13), dp(5));
            /* 空心描边章：透明底 + 2dp 红框，比实底更像素描的章，也不遮住下面的字 */
            android.graphics.drawable.GradientDrawable gd =
                    new android.graphics.drawable.GradientDrawable();
            gd.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            gd.setCornerRadius(dp(4));
            gd.setColor(0x00FFFFFF);
            gd.setStroke(Math.max(2, dp(2)), SEAL_RED);
            seal.setBackground(gd);
            seal.setAlpha(0.86f);
            seal.setRotation(-14f);
            seal.setClickable(false);
            seal.setFocusable(false);

            FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            slp.gravity = Gravity.CENTER;
            headWrap.addView(seal, slp);

            col.addView(headWrap, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        } else {
            col.addView(head, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout detail = new LinearLayout(act);
        detail.setOrientation(LinearLayout.VERTICAL);
        detail.setVisibility(View.GONE);
        col.addView(detail, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        detailViews.put(keyOf(o), detail);
        if (keyOf(o).equals(expandedNo)) {
            fillDetail(detail, o);
            detail.setVisibility(View.VISIBLE);
        }

        head.setOnClickListener(v -> toggleDetail(o, detail, card));

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(8);

        /* 预定单印章已在上面的头部区挂好（见 headWrap 那段），这里只负责卡片外边距。 */
        card.setLayoutParams(clp);
        return card;
    }

    /** 星标开关：写库 + 立刻改字形，不动列表顺序（收藏不改变时间线）。 */
    private void toggleStar(Order o, TextView star) {
        boolean now = !o.star;
        o.star = now;
        star.setText(now ? "★" : "☆");
        star.setTextColor(now ? UiKit.ACCENT : 0xFFC6BCB4);
        String acc = o.acc == null ? "" : o.acc;
        try { shell.db().setOrderStar(acc, o.no, now); } catch (Throwable ignored) {}
        UiKit.toast(act, now ? "已收藏：这一单 7 天后仍保留" : "已取消收藏");
    }

    /**
     * 展开 / 收起。**同时只留一个**：点新的先把旧的 setGONE，
     * 不整表重建（重建会把滚动位置弹回顶部，看着很难受）。
     */
    private void toggleDetail(Order o, LinearLayout detail, LinearLayout card) {
        if (keyOf(o).equals(expandedNo)) {
            detail.setVisibility(View.GONE);
            expandedNo = "";
            return;
        }
        View old = detailViews.get(expandedNo);
        if (old != null) old.setVisibility(View.GONE);

        if (detail.getChildCount() == 0) fillDetail(detail, o);
        detail.setVisibility(View.VISIBLE);
        expandedNo = keyOf(o);

        /* 展开后这张卡的顶被推到视口上方时，把它拉回可见区；其它情况不动，避免无谓跳动 */
        if (scroller != null) {
            scroller.post(() -> {
                int top = card.getTop() - dp(6);
                if (top > 0 && scroller.getScrollY() > top) scroller.smoothScrollTo(0, top);
            });
        }
    }

    /** 详情内容，按用户定的行序一笔一笔画。 */
    private void fillDetail(LinearLayout box, Order o) {
        int padH = dp(12);
        box.setPadding(padH, 0, padH, dp(13));

        View line = new View(act);
        line.setBackgroundColor(UiKit.LINE);
        box.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        /* 1) 订单序号：加大加粗，右侧挂状态 */
        LinearLayout r1 = new LinearLayout(act);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        r1.setPadding(0, dp(11), 0, dp(4));
        TextView seq = UiKit.tv(act, seqText(o), 20, UiKit.TEXT);
        seq.setTypeface(Typeface.DEFAULT_BOLD);
        r1.addView(seq, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        box.addView(r1);

        /* 2) 顾客行不画了：卡片第一行就是「姓名 · 手机尾号」，展开后又写一遍纯属重复。
           老客 / 售后仍然留 —— 卡片上是「下单 N 次」「退货申请」的小标签，
           这里有完整文案（累计次数、平台原样的售后状态），是补充而不是重复。 */

        /* 2b) 老客：平台给了累计次数才写这一行 */
        if (o.times > 1) box.addView(kv("老客", "本店累计下单 " + o.times + " 次"));

        /* 2c) 售后/退货：平台给了售后状态才写这一行（红色，和列表上的标签对应） */
        if (o.refund) {
            boolean hasText = o.refundText != null && !o.refundText.trim().isEmpty();
            box.addView(kvColored("售后", hasText ? o.refundText.trim() : "有退款 / 退货申请", 0xFFC0616B));
        }

        /* 2d) 订单号：卡片上只有序号/尾号，客服、骑手对单要的是完整号。
           点一下复制，省得手抄（京东 18 位、淘宝 19 位，看都看不清）。 */
        String fullNo = o.no == null ? "" : o.no.trim();
        if (!fullNo.isEmpty()) {
            View noRow = kv("订单号", fullNo);
            noRow.setOnClickListener(v -> {
                copy(fullNo);
                UiKit.toast(act, "订单号已复制");
            });
            box.addView(noRow);
        }

        /* 3) 下单时间（用户口径 2026-12-10）：简洁条目上不再显示下单时间，
           详情里补回来 —— 老板要核对「这单什么时候下的」时不用翻平台。
           用平台原文（美团 12-08 13:55、淘宝 2026-12-08 13:55:03），
           原文缺失才用采集时间兜底，绝不拿「几小时前」这种相对时间充数。 */
        String placed = o.time == null ? "" : o.time.trim();
        if (placed.isEmpty() && o.ts > 0) {
            placed = new java.text.SimpleDateFormat("MM-dd HH:mm",
                    java.util.Locale.CHINA).format(new java.util.Date(o.ts));
        }
        if (!placed.isEmpty()) box.addView(kv("下单时间", placed));

        /* 4) 预计送达（有时间才画一行）
           平台没给预计送达就整行不画，不拿下单时间凑数、也不编。
           平台把预计送达填成占位 0（真机实测），老数据里已经存进去了，再兜一层。 */
        String eta = o.eta == null ? "" : o.eta.trim();
        if (eta.matches("0+")) eta = "";
        if (!eta.isEmpty()) box.addView(kv("预计送达", eta));

        /* 4) 顾客实付 + 预计收入（两个金额分开标，不混成一个「金额」） */
        LinearLayout r4 = new LinearLayout(act);
        r4.setOrientation(LinearLayout.HORIZONTAL);
        r4.setGravity(Gravity.CENTER_VERTICAL);
        r4.setPadding(0, dp(5), 0, dp(5));
        r4.addView(kvLabel("金额"));
        String payTxt = paid(o);
        TextView pay = UiKit.tv(act, "实付 " + (payTxt.isEmpty() ? "—" : payTxt), 14, UiKit.ACCENT);
        pay.setTypeface(Typeface.DEFAULT_BOLD);
        r4.addView(pay);
        /* 预计收入不在这里重复：卡片右上角那个金额就是它。
           详情只补卡片上没有的「顾客实付」。 */
        box.addView(r4);

        /* 5) 「商品」两个字，单独一行当小标题 */
        TextView goods = UiKit.tv(act, "商品", 13, UiKit.TEXT);
        goods.setTypeface(Typeface.DEFAULT_BOLD);
        goods.setPadding(0, dp(10), 0, dp(3));
        box.addView(goods);

        /* 6) 商品明细：名称左对齐（可换行），数量右对齐 */
        List<String[]> lines = itemLines(o.items);
        if (lines.isEmpty()) {
            TextView none = UiKit.tv(act, "（平台没给商品明细）", 12.5f, UiKit.SUB);
            none.setPadding(0, dp(2), 0, dp(6));
            box.addView(none);
        } else {
            for (String[] ln : lines) {
                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.TOP);
                row.setPadding(0, dp(3), 0, dp(3));

                TextView nm = UiKit.tv(act, ln[0], 13, UiKit.TEXT);
                nm.setLineSpacing(dp(2), 1f);
                row.addView(nm, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1));

                TextView q = UiKit.tv(act, ln[1], 13, UiKit.SUB);
                q.setGravity(Gravity.END);
                q.setSingleLine(true);
                q.setMinWidth(dp(42));
                q.setPadding(dp(8), 0, 0, 0);
                row.addView(q);
                box.addView(row);
            }
        }

        /* 7) 总计：优先用平台给的总件数，没给就从明细里的 ×n 加起来 */
        int sum = 0;
        for (String[] ln : lines) sum += countOf(ln[1]);
        String totalQty = o.qty != null && !o.qty.isEmpty() ? o.qty
                : (sum > 0 ? String.valueOf(sum) : "—");
        TextView total = UiKit.tv(act, "总计：" + totalQty + " 件", 12.5f, UiKit.SUB);
        total.setGravity(Gravity.END);
        total.setPadding(0, dp(5), 0, dp(2));
        box.addView(total);

        /* 8) 电话（13 位手机号 / 13位_4位虚拟号），点一下直接拨 */
        String phone = o.phone == null ? "" : o.phone.trim();
        View phoneRow = kv("电话", phone.isEmpty() ? "平台未给（去平台看）" : phone);
        if (!phone.isEmpty()) {
            final String num = dialable(phone);
            phoneRow.setOnClickListener(v -> {
                try {
                    act.startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + num)));
                } catch (Throwable t) {
                    copy(num);
                    UiKit.toast(act, "已复制电话");
                }
            });
        }
        box.addView(phoneRow);

        /* 9) 地址 + 距离 */
        String addr = o.addr == null ? "" : o.addr.trim();
        String dist = o.dist == null ? "" : o.dist.trim();
        View addrRow = kv("地址", addr.isEmpty()
                ? "平台未给（去平台看）"
                : addr + (dist.isEmpty() ? "" : "　" + dist));
        if (!addr.isEmpty()) {
            addrRow.setOnClickListener(v -> {
                copy(addr);
                UiKit.toast(act, "地址已复制");
            });
        }
        box.addView(addrRow);

        /* 10) 备注 */
        String note = o.note == null ? "" : o.note.trim();
        box.addView(kv("备注", note.isEmpty() ? "无" : note));

        /* 11) 复制信息（去发单）｜去平台处理 */
        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        btns.setPadding(0, dp(12), 0, 0);

        TextView copyBtn = UiKit.tv(act, "复制信息（去发单）", 13, UiKit.ACCENT);
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setPadding(dp(10), dp(9), dp(10), dp(9));
        copyBtn.setBackground(UiKit.roundStroke(act, UiKit.CARD, UiKit.ACCENT, 9, 1));
        copyBtn.setOnClickListener(v -> {
            copy(copyText(o));
            UiKit.toast(act, "已复制：姓名 / 电话 / 地址 / 备注");
        });
        btns.addView(copyBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView platBtn = UiKit.tv(act, "去平台处理", 13, 0xFFFFFFFF);
        platBtn.setGravity(Gravity.CENTER);
        platBtn.setPadding(dp(14), dp(9), dp(14), dp(9));
        platBtn.setBackground(UiKit.round(act, UiKit.ACCENT, 9));
        platBtn.setOnClickListener(v -> {
            /* 诊断（2026-12-10）：把这条单归属的账号落日志 —— 复现「一闪又回列表」时，
               能直接看出是不是 acc 为空 / 已失效导致开不出那家店。 */
            android.util.Log.d("wmtap", "去平台 acc=" + o.acc + " plat=" + o.plat
                    + " store=" + o.store + " no=" + o.no);
            shell.openPlatformOf(o.acc, "order");
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.leftMargin = dp(8);
        btns.addView(platBtn, plp);
        box.addView(btns);
    }

    // ==================== 文案 / 取值 ====================

    private String who(Order o) {
        String c = o.customer == null ? "" : o.customer.trim();
        return c.isEmpty() ? "（未留姓名）" : c;
    }

    /**
     * 列表上的预计送达统一成「14:55」（只要时刻）。
     * 平台给的格式很杂：时间戳（已被 Hook.fmtTime 转成 HH:mm）、
     * 「2026-12-08 13:55:03」、「13:55」、「约 30 分钟」。带日期的砍到时分，
     * 时长类文案原样保留 —— 不硬掰成时刻，那会变成编数据。
     */
    private static String shortEta(String eta) {
        String t = eta == null ? "" : eta.trim();
        if (t.isEmpty() || t.matches("0+")) return "";
        /* 带日期：取时分（同一天的单居多，日期没必要占位） */
        if (t.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}(:\\d{2})?")) return t.substring(11, 16);
        if (t.matches("\\d{2}-\\d{2} \\d{2}:\\d{2}(:\\d{2})?")) return t.substring(6, 11);
        if (t.matches("\\d{2}:\\d{2}(:\\d{2})?")) return t.substring(0, 5);
        /* 长文案里夹着时刻（「预计 14:55 送达」）就抽出来，抽不到原样截断 */
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("(\\d{1,2}:\\d{2})").matcher(t);
        if (m.find()) return m.group(1);
        return t.length() > 10 ? t.substring(0, 10) : t;
    }

    /**
     * 手机尾号：用采集时存下的**顾客手机尾号**（Order.tail），
     * 老单没有这个值就按 phone 现算（Phone.tail 的唯一口径）。
     * 注意不能直接截 phone 的末 4 位 —— 美团 phone 末尾是虚拟号分机号。
     */
    private String tailSuffix(Order o) {
        String t = o.tail == null ? "" : o.tail.trim();
        if (t.isEmpty()) t = Phone.tail(o.phone);
        return t.isEmpty() ? "" : " · " + t;
    }

    /** 平台 → logo（和店铺管理页用的同一套图，不另起一套图标）。 */
    private int logoOf(Order o) {
        String p = o.plat == null ? "" : o.plat;
        for (int i = 0; i < Platforms.NAMES.length; i++) {
            if (Platforms.NAMES[i].equals(p)) return LOGO[i];
        }
        int idx = shell.account() == null ? 0 : shell.account().platform;
        return LOGO[Math.max(0, Math.min(LOGO.length - 1, idx))];
    }

    /** 店铺名：订单自带 → accounts 表兜底 → 空（真取不到就只显示平台名）。 */
    private String storeName(Order o) {
        String s = o.store == null ? "" : o.store.trim();
        if (s.isEmpty()) {
            String n = stores.get(o.acc == null ? "" : o.acc);
            s = n == null ? "" : n;
        }
        return shortStore(s);
    }

    /**
     * 卡片上的店名要短：京东门店全名是「示例生活馆（优选好物）二店」，
     * 22 个字会把「#尾号」顶到「预定单」印章底下，第二行直接读不全。
     * 只去掉圆括号里的品牌副标题（括号外还剩 ≥4 字才去，避免把「（二店）」这种唯一店名删掉），
     * 再压掉多余空格；仍超 14 字截断。库里的原始店名不动。
     */
    private static String shortStore(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) return t;
        String noParen = t.replaceAll("[（(][^）)]{1,24}[）)]", " ")
                .replaceAll("\\s+", " ").trim();
        if (noParen.length() >= 4) t = noParen;
        if (t.length() > 14) t = t.substring(0, 14) + "…";
        return t;
    }

    /**
     * 「#序号」：平台给了当日序号就用它；没给（京东、淘宝接口都不带）就用**订单号尾 4 位**。
     * 以前没序号就画「#—」，老板想对单根本没得对 —— 京东那单的完整单号
     * 只藏在备注里，卡片上看不到。
     */
    private static String seqText(Order o) {
        String s = o.dayseq == null ? "" : o.dayseq.trim();
        if (!s.isEmpty()) return "#" + s;
        String n = o.no == null ? "" : o.no.trim();
        return n.length() >= 6 ? "#" + n.substring(n.length() - 4) : "#—";
    }

    /** 跨店唯一键：同一家店用订单号，不同店允许重复的订单号各算各的。 */
    private static String keyOf(Order o) {
        return (o.acc == null ? "" : o.acc) + "|" + o.no;
    }

    private static final int[] LOGO = {
            R.drawable.logo_meituan, R.drawable.logo_taobao, R.drawable.logo_jd
    };

    private String paid(Order o) {
        String v = o.paid == null ? "" : o.paid.trim();
        /* 5.7.0：实付没给就留空，不再拿「预计收入」冒充实付 ——
           两个数本来就不一样（平台抽佣后），冒充会让用户以为菜单上写着别的价钱。 */
        return v.isEmpty() ? "" : "¥" + v;
    }

    private String income(Order o) {
        String v = o.income == null ? "" : o.income.trim();
        return v.isEmpty() ? "" : "¥" + v;
    }

    /**
     * 商品明细拆行。新数据用 \n 一行一件；老数据是 " / " 拼的，也兼容着拆。
     * 每行拆成 {名称, 数量文案（×2）}，拆不出数量就留空。
     */
    private static List<String[]> itemLines(String items) {
        List<String[]> out = new ArrayList<>();
        if (items == null) return out;
        String s = items.replace("\r", "").trim();
        if (s.isEmpty()) return out;
        String[] raw = s.contains("\n") ? s.split("\n") : s.split(" / ");
        for (String ln : raw) {
            String t = ln == null ? "" : ln.trim();
            if (t.isEmpty()) continue;
            int k = t.lastIndexOf(" ×");
            if (k > 0) {
                out.add(new String[]{t.substring(0, k).trim(), t.substring(k + 1).trim()});
            } else {
                out.add(new String[]{t, ""});
            }
        }
        return out;
    }

    /** "×2" → 2；拆不出数字算 0。 */
    private static int countOf(String qty) {
        if (qty == null) return 0;
        String d = qty.replaceAll("[^0-9]", "");
        if (d.isEmpty()) return 0;
        try { return Integer.parseInt(d); } catch (Exception e) { return 0; }
    }

    /** 复制给发单用：只要姓名 / 电话 / 地址 / 备注，不带金额和商品（对方不需要）。 */
    private String copyText(Order o) {
        StringBuilder sb = new StringBuilder(who(o));
        String phone = o.phone == null ? "" : o.phone.trim();
        String addr = o.addr == null ? "" : o.addr.trim();
        String note = o.note == null ? "" : o.note.trim();
        if (!phone.isEmpty()) sb.append('\n').append(phone);
        if (!addr.isEmpty()) sb.append('\n').append(addr);
        if (!note.isEmpty()) sb.append('\n').append("备注：").append(note);
        return sb.toString();
    }

    // ==================== 小工具 ====================

    private TextView kvLabel(String label) {
        TextView k = UiKit.tv(act, label, 12.5f, UiKit.SUB);
        k.setMinWidth(dp(48));
        /* 4 字标签（下单时间 / 预计送达）正好把 48dp 占满，值会紧贴上去变成
           「下单时间2026-12-10」。统一留 8dp，2 字和 4 字标签的值起点对齐。 */
        k.setPadding(0, 0, dp(8), 0);
        return k;
    }

    /** 一行「标签 值」，值用指定颜色（售后这类要标红的行用）。 */
    private View kvColored(String label, String value, int color) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(5), 0, dp(5));
        row.addView(kvLabel(label));
        TextView v = UiKit.tv(act, value, 13, color);
        v.setLineSpacing(dp(2), 1f);
        row.addView(v, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    /** 一行「标签 值」：标签窄列，值自适应换行。 */
    private View kv(String label, String value) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(5), 0, dp(5));
        row.addView(kvLabel(label));
        TextView v = UiKit.tv(act, value, 13, UiKit.TEXT);
        v.setLineSpacing(dp(2), 1f);
        row.addView(v, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    /** 181xxxx_9239 → 181xxxx9239（拨号不能带下划线/转字）。 */
    private static String dialable(String s) {
        return s.replace("_", "").replace("转", "").replace(" ", "").replace("-", "");
    }

    private void copy(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("wm", s));
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return UiKit.dp(act, v);
    }
}
