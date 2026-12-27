package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.platform.Platforms;

/**
 * 「设置」面板（5.6.0 起是壳里的一层；5.6.5 起两处宿主共用：首页 + 进店后的壳）。
 *
 * 5.9.60 版口径（用户 2026-12-12 定）：
 *  · 分区：操作习惯 / 数据 / 提醒与常驻（合并）/ 自动拣货 / 语音提醒 / 关于；
 *  · **行的三态**（一眼看出这行能不能动，见 rowEdit / rowInfo / rowSys）：
 *      红 + ›        = 点了会改设置
 *      绿 + 无箭头    = 纯展示，点不动
 *      灰 + »        = 点了跳系统设置页
 *  · 「首次灌入」整行删掉：它统计的是「前台手动进店扫过历史的店数」（Prefs 键 seed_h），
 *    而常驻采集建水位用的是 seed_o / seed_c —— 两个口径不是一回事，显示 4/9 会让人
 *    以为采集没灌，其实 9 家都在灌。留着只会误导。
 *  · 横版：左边全部可滑，右边只放「关于」并锁死（不跟左边一起动）。
 *
 * ⚠️ 这里没有「调整平台页面」的开关：取景倍数只有双指捏合、位置只有拖动，都在店铺页当场手动做。
 */
final class SetPane {

    private final Shell shell;
    private final Activity act;
    private final LinearLayout root;

    private boolean landscape = false;

    private TextView voiceVal;
    /** 语音提醒：静音时也播报 / 播报音量（5.9.90） */
    private TextView silentVal;
    private TextView volVal;
    /** 提醒与常驻：三个通道开关 */
    private TextView barVal;
    private TextView popupVal;
    private TextView screenVal;
    /** 通知权限（跳系统页） */
    private TextView permVal;
    private TextView dataVal;
    private TextView starVal;
    private TextView cardVal;
    /** 埋点拦截：本次运行已拦次数 / 估算省下的流量 */
    private TextView netVal;
    /** 屏幕方向两项：横屏方向 / 默认朝向 */
    private TextView dirVal;
    private TextView defVal;
    /** 自动拣货（美团「拣货完成」）勾选状态 */
    private TextView pickVal;
    /** 副标题随店铺增减变 */
    private TextView subVal;
    /** 关于：支持平台 / 版本号 */
    private TextView platVal;
    private TextView verVal;
    /** 常驻：运行状态 / 电池 / 息屏采集 */
    private TextView keepVal;
    private TextView battVal;
    /** 省电模式 / 未加电池白名单时的红字警示（5.9.92） */
    private TextView battWarn;
    private TextView wakeVal;

    /** 行高：横屏要在一屏里塞下「关于 + 打赏」，压到 40dp；竖屏照旧 46。 */
    private int rowH = 46;

    SetPane(Shell shell, Activity act) {
        this.shell = shell;
        this.act = act;

        root = new LinearLayout(act);
        root.setBackgroundColor(UiKit.BG);
        root.setVisibility(View.GONE);
        build();
    }

    View view() {
        return root;
    }

    /** 宿主转屏时调用：true = 横版（左边可滑 + 右边关于锁死）。重复调用无副作用。 */
    void applyOrientation(boolean land) {
        if (land == landscape && root.getChildCount() > 0) return;
        landscape = land;
        build();
        refresh();
    }

    // ==================== 布局 ====================

    private void build() {
        root.removeAllViews();
        root.setOrientation(LinearLayout.VERTICAL);
        rowH = landscape ? 40 : 46;

        if (!landscape) {
            root.addView(buildHeader());
            LinearLayout box = column();
            root.addView(scroller(box), new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
            buildHabit(box);
            buildData(box);
            buildCare(box);
            buildPick(box);
            buildVoice(box);
            buildStatus(box);
            buildAbout(box);
        } else {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);

            /* 左：标题条 + 其余全部，可自由上下滑。
               5.9.65 起标题条挪进左列 —— 这样右栏「关于」才能顶到屏幕最上沿。 */
            LinearLayout leftCol = new LinearLayout(act);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            leftCol.addView(buildHeader());

            LinearLayout left = column();
            buildHabit(left);
            buildData(left);
            buildCare(left);
            buildPick(left);
            buildVoice(left);
            buildStatus(left);
            leftCol.addView(scroller(left), new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
            row.addView(leftCol, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1));

            /* 右：只有「关于」，锁死 —— 不跟左边一起滚，左边滑到哪它都不动。
               「关于」标题不再套 section 的上下留白，直接压在屏幕顶上，
               与左列「设置」同一条水平线（topMargin 12dp ≈ 标题条内 10dp + 字号差）。
               内容比屏幕高（小屏横过来）时右栏自己能滑一点，否则打赏块会被裁掉。 */
            LinearLayout right = new LinearLayout(act);
            right.setOrientation(LinearLayout.VERTICAL);
            right.setPadding(dp(12), 0, dp(12), dp(16));

            TextView sec = section("关于");
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(6);
            slp.bottomMargin = dp(4);
            right.addView(sec, slp);

            buildAboutBody(right);
            /* 5.9.79：右栏不再包 ScrollView —— 打赏卡要用 weight 把「关于」下面剩下的高度吃满，
               码才能撑到最大。右栏高度固定为整屏，内容按权重分配，自然不会溢出。 */
            row.addView(right, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1));

            root.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        }
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        box.setPadding(pad, dp(2), pad, dp(16));
        return box;
    }

    private ScrollView scroller(LinearLayout box) {
        ScrollView sv = new ScrollView(act);
        sv.setFillViewport(true);
        sv.addView(box, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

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

        TextView title = UiKit.tv(act, "设置", 16, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        /* 汇总口径：这一页不再属于某一家店，副标题写店数不写店名 */
        subVal = UiKit.tv(act, "全部店铺", 11, UiKit.SUB);
        titleBox.addView(title);
        titleBox.addView(subVal);
        h.addView(titleBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        return h;
    }

    // ==================== 内容分块 ====================

    /**
     * 操作习惯（原「屏幕方向」）。
     *
     * 两项都是两态开关，点一下就地切、立刻生效：
     *  · 横屏方向 —— 向左 / 向右，只决定横过来时画面朝哪边立；
     *  · 屏幕方向 —— 横屏 / 竖屏，**全局**的：列表页、进店页、订单消息设置一起转，
     *    底栏那个转向键改的也是这一项（两边同一个状态，不会互相打架）。
     * 两者都只对本 App request 方向，**不动系统「自动旋转」开关**。
     */
    private void buildHabit(LinearLayout box) {
        box.addView(section("操作习惯"));

        LinearLayout card = card();
        dirVal = UiKit.tv(act, dirText(), 12, UiKit.ACCENT);
        card.addView(rowEdit("横屏方向", dirVal, v -> toggleDir()));
        card.addView(divider());
        defVal = UiKit.tv(act, defText(), 12, UiKit.ACCENT);
        card.addView(rowEdit("竖屏 / 横屏", defVal, v -> toggleDefault()));
        box.addView(card);

        box.addView(note("根据使用习惯选择向左，向右横屏或竖屏操作。"));
    }

    /** 数据：只报事实（已入库多少、收藏几条），没有任何「清理/重载」按钮。 */
    private void buildData(LinearLayout box) {
        box.addView(section("数据"));

        LinearLayout card = card();
        dataVal = UiKit.tv(act, "", 12, UiKit.OK);
        card.addView(rowInfo("近 7 天已入库", dataVal));
        card.addView(divider());
        starVal = UiKit.tv(act, "", 12, UiKit.OK);
        card.addView(rowInfo("星标收藏", starVal));
        box.addView(card);
        box.addView(note("订单和消息保留 7 天，收藏（星号）后可长期保留。"));
    }

    /**
     * 提醒与常驻（2026-12-12 合并）。
     *
     * 原先是「提醒」和「常驻」两块、各带三四段说明，整页太长；合并后按
     * 「提醒通道 → 通知权限 → 后台运行 → 耗电 → 息屏 → 采集规模」一条线排下来，
     * 说明压成两句。三个提醒通道仍各自独立 —— 场景打扰程度不同，不能合成一个总开关。
     */
    private void buildCare(LinearLayout box) {
        box.addView(section("提醒与常驻"));
        LinearLayout c = card();

        barVal = UiKit.tv(act, Prefs.notifyBar(act) ? "开" : "关", 12,
                Prefs.notifyBar(act) ? UiKit.ACCENT : UiKit.SUB);
        c.addView(rowEdit("通知栏", barVal, v -> {
            boolean on = !Prefs.notifyBar(act);
            Prefs.setNotifyBar(act, on);
            com.huanxi.waimaihub.next.core.Notify.clearAll(act);
            refresh();
            UiKit.toast(act, on ? "通知栏提醒已开" : "通知栏提醒已关（息屏弹窗也会一起失效）");
        }));
        c.addView(divider());

        popupVal = UiKit.tv(act, Prefs.notifyPopup(act) ? "开" : "关", 12,
                Prefs.notifyPopup(act) ? UiKit.ACCENT : UiKit.SUB);
        c.addView(rowEdit("应用内弹窗", popupVal, v -> {
            boolean on = !Prefs.notifyPopup(act);
            Prefs.setNotifyPopup(act, on);
            if (!on) AlertUi.dismissAll();
            refresh();
            UiKit.toast(act, on ? "来消息会居中弹卡片" : "不再弹应用内卡片");
        }));
        c.addView(divider());

        screenVal = UiKit.tv(act, Prefs.notifyScreen(act) ? "开" : "关", 12,
                Prefs.notifyScreen(act) ? UiKit.ACCENT : UiKit.SUB);
        c.addView(rowEdit("息屏亮屏弹出", screenVal, v -> {
            boolean on = !Prefs.notifyScreen(act);
            Prefs.setNotifyScreen(act, on);
            refresh();
            if (on && !com.huanxi.waimaihub.next.core.Notify.canFullScreen(act)) {
                UiKit.toast(act, "还要在系统里允许「全屏通知」，点「通知权限」去开");
            } else {
                UiKit.toast(act, on ? "息屏时会亮屏弹出提醒" : "息屏时只发通知、不亮屏");
            }
        }));
        c.addView(divider());

        /* 以下三项全部跳系统页（灰 + »） */
        permVal = UiKit.tv(act, permText(), 12, UiKit.SUB);
        c.addView(rowSys("通知权限", permVal, v -> openPerm()));
        c.addView(divider());

        battVal = UiKit.tv(act, ignoredBattery() ? "已允许" : "未允许", 12, UiKit.SUB);
        c.addView(rowSys("后台不受限", battVal, v -> askBattery()));
        battWarn = UiKit.tv(act, powerWarnText(), 12, 0xFFD9534F);
        battWarn.setPadding(UiKit.dp(act, 14f), UiKit.dp(act, 8f), UiKit.dp(act, 14f), UiKit.dp(act, 8f));
        battWarn.setVisibility(powerWarnText().isEmpty() ? View.GONE : View.VISIBLE);
        battWarn.setOnClickListener(v -> askBattery());
        c.addView(battWarn);
        c.addView(divider());

        c.addView(rowSys("耗电管理 · 自启动", UiKit.tv(act, "去打开", 12, UiKit.SUB),
                v -> openPowerCtl()));
        c.addView(divider());

        /* 息屏唤醒锁：屏幕一灭，系统会把定时器压到几分钟一次，这是「黑屏也不准时」的另一半原因 */
        wakeVal = UiKit.tv(act, Prefs.keepAwake(act) ? "开（息屏也收）" : "关（省电，会慢）", 12,
                Prefs.keepAwake(act) ? UiKit.ACCENT : UiKit.SUB);
        c.addView(rowEdit("息屏继续采集", wakeVal, v -> toggleWake()));

        box.addView(c);

        box.addView(note("三个提醒通道相互独立（通知栏 / 应用内卡片 / 息屏亮屏），点开通知直达对应店铺；"
                + "息屏亮屏还需系统允许「全屏通知」。"));
    }

    /**
     * 自动拣货：美团「拣货完成」代点，独立一项、独立开关。
     *
     * 这是全套设置里**唯一会真的改动平台订单状态**的功能（点完骑手就收到通知、
     * 店里要按已拣货履约），所以口径是「勾了才做，不勾就只当监控」。
     * 真正执行在 com.huanxi.waimaihub.next.core.AutoPicker。
     */
    private void buildPick(LinearLayout box) {
        box.addView(section("自动拣货"));
        LinearLayout c = card();
        pickVal = UiKit.tv(act, pickText(), 12,
                Prefs.autoPick(act) ? UiKit.ACCENT : UiKit.SUB);
        c.addView(rowEdit("美团 / 淘宝闪购 · 拣货完成", pickVal, v -> togglePick()));
        box.addView(c);
        box.addView(note(pickNote()));
    }

    /**
     * 自动拣货的说明 + 今日实账。
     *
     * 2026-12-13 加「今日 应点 / 已点 / 放弃」：用户报「二店那单没点」时，
     * 这三个数一眼能看出是「压根没登记」还是「试了但没点成」，不用翻 logcat。
     */
    private String pickNote() {
        String base = "美团 / 淘宝闪购：自动接单 3 分钟后完成自动拣货（连点多轮）。";
        try (Db d = new Db(act)) {
            int[] s = d.pickStats(Db.dayStart(1));
            int all = s[0] + s[1] + s[2];
            if (all == 0) return base + "今日还没有需要代点的单。";
            return base + "今日 应点 " + all + " · 已点 " + s[0] + " · 放弃 " + s[1]
                    + (s[2] > 0 ? " · 待点 " + s[2] : "");
        } catch (Throwable t) {
            return base;
        }
    }

    private void buildVoice(LinearLayout box) {
        box.addView(section("语音提醒"));
        LinearLayout voice = card();

        boolean sil = Prefs.voiceSilent(act);
        silentVal = UiKit.tv(act, sil ? "已勾选" : "未勾选", 12, sil ? UiKit.ACCENT : UiKit.SUB);
        voice.addView(rowEdit("静音时也播报", silentVal, v -> toggleSilent()));
        voice.addView(divider());
        volVal = UiKit.tv(act, volText(), 12, UiKit.ACCENT);
        voice.addView(rowEdit("播报音量", volVal, v -> cycleVolMode()));
        voice.addView(divider());

        boolean on = Prefs.voiceBackup(act);
        voiceVal = UiKit.tv(act, on ? "开" : "关", 12, on ? UiKit.ACCENT : UiKit.SUB);
        voice.addView(rowEdit("语音兜底", voiceVal, v -> toggleVoice()));
        voice.addView(divider());
        voice.addView(rowEdit("测试语音", UiKit.tv(act, "念一句听听", 12, UiKit.ACCENT),
                v -> shell.testVoice()));
        voice.addView(divider());
        /* 自检拆三行：三种提醒的链路不同，合在一起会互相盖住，看不出哪一条出问题。
           三种类型互不去重，可以 1 秒内连点三个，验证连续播报不打断。 */
        voice.addView(rowEdit("自检：模拟新订单", null, v -> shell.selfTestOrder()));
        voice.addView(divider());
        voice.addView(rowEdit("自检：模拟退货申请", null, v -> shell.selfTestRefund()));
        voice.addView(divider());
        voice.addView(rowEdit("自检：模拟新消息", null, v -> shell.selfTestMsg()));
        box.addView(voice);
        box.addView(note("「静音时也播报」勾选后，手机静音（铃声静音/振动，或媒体音量为 0）时照样念；"
                + "不勾选则静音时不念。"
                + "「播报音量」点一下切换：跟随系统音量 → 固定 50% → 最大音量；"
                + "固定/最大只在念的那几秒临时改系统音量，念完立刻还原。"
                + "两项可叠加：勾选静音播报 + 固定 50% = 任何情况都按 50% 念；"
                + "不勾选静音播报 + 最大音量 = 只要不是静音就最大声念。"));
    }

    /**
     * 运行状态：后台采集 / 采集账号 / 今日流量。
     *
     * 5.9.65 从「提醒与常驻」里独立出来，放到「语音提醒」下面 ——
     * 上面那段是「怎么提醒」，这一段是「采集到底通不通」，两回事，混在一张卡里要来回猜。
     * 三行全是只展示（绿、无箭头）：服务自动起、账号和流量都不是点一下能改的。
     */
    private void buildStatus(LinearLayout box) {
        box.addView(section("运行状态"));
        LinearLayout c = card();

        keepVal = UiKit.tv(act, keepText(), 12, keepOk() ? UiKit.OK : UiKit.SUB);
        c.addView(rowInfo("后台采集", keepVal));
        c.addView(divider());

        int total = 0, bad = 0;
        try {
            com.huanxi.waimaihub.next.data.AccountStore st =
                    new com.huanxi.waimaihub.next.data.AccountStore(act);
            st.reload();
            total = st.size();
            bad = shell.db().authBadNames().size();
        } catch (Throwable ignored) {}
        c.addView(rowInfo("采集账号", UiKit.tv(act,
                total + " 个 · 登录中 " + Math.max(0, total - bad) + " 个", 12, UiKit.OK)));
        c.addView(divider());

        long[] t = com.huanxi.waimaihub.next.core.Traffic.sample(act);
        cardVal = UiKit.tv(act, "↓" + com.huanxi.waimaihub.next.core.Traffic.mb(t[0])
                + "  ↑" + com.huanxi.waimaihub.next.core.Traffic.mb(t[1]), 12, UiKit.OK);
        c.addView(rowInfo("今日流量", cardVal));
        c.addView(divider());

        netVal = UiKit.tv(act, netText(), 12, UiKit.SUB);
        c.addView(rowInfo("埋点拦截", netVal));

        box.addView(c);
        box.addView(note("后台采集靠常驻服务，黑屏也在收。把「允许完全后台行为」打开即可，"
                + "「自启动」「关联启动」「唤醒前台」会跟着变灰生效。"
                + "流量算的是 WiFi + 移动数据；手机设置里「应用流量使用详情」只算移动数据，"
                + "两个数对不上是口径不同，不是虚标。"));
    }

    /**
     * 关于（2026-12-12 改版）。
     *
     * 用户口径四项（2026-12-12 晚）：应用名+版本号、支持平台、更新地址、请作者喝茶。
     * 版本号直接跟在「外卖管家（单机版）」后面，不再单列一行（原来的「零售已测试」去掉）。
     * 原「店铺」「包名」两行去掉 —— 店数在标题下已经写着，包名对店里没用。
     */
    private void buildAbout(LinearLayout box) {
        box.addView(section("关于"));
        buildAboutBody(box);
    }

    /** 关于卡片本体（不含「关于」标题）：横屏时标题由右栏自己压在屏幕顶上。 */
    private void buildAboutBody(LinearLayout box) {
        LinearLayout about = card();

        verVal = UiKit.tv(act, versionText(), 12, UiKit.OK);
        about.addView(rowInfo("外卖管家（单机版）", verVal));
        about.addView(divider());

        platVal = UiKit.tv(act, platText(), 12, UiKit.OK);
        about.addView(rowInfo("支持平台", platVal));
        about.addView(divider());

        /* 新版本下载：点了跳浏览器 —— 属于「跳系统」→ 灰 + » */
        about.addView(rowSys("新版本下载（含电脑版）", UiKit.tv(act, "xitoys.cn/download", 12, UiKit.SUB),
                v -> openUpdate()));
        box.addView(about);

        buildDonate(box);
    }

    /**
     * 请作者喝茶（打赏码）。
     *
     * 2026-12-12 晚：换成**真收款码** res/drawable/donate_qr.png（云闪付收款码，
     * 从电脑版 / 老版同一个文件取的，微信·支付宝也能扫）。
     * 「不要超过 9.9 哟」挪到标题「请作者喝茶」正下方，先看限额再扫码。
     */
    private void buildDonate(LinearLayout box) {
        LinearLayout c = card();
        c.setPadding(0, dp(landscape ? 8 : 12), 0, dp(landscape ? 9 : 14));

        /* 5.9.79：横屏码改为「跟可用高度走」（见 SquareByHeight），由卡片剩余高度决定；
           竖屏仍是固定 168dp。扫的时候不用凑近，远一点也能对焦。 */
        int side = dp(168);
        ImageView qr;
        if (landscape) {
            qr = new SquareByHeight();
        } else {
            qr = new ImageView(act);
        }
        qr.setImageResource(R.drawable.donate_qr);
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qr.setAdjustViewBounds(false);
        int qp = dp(4);
        qr.setPadding(qp, qp, qp, qp);
        qr.setBackground(UiKit.roundStroke(act, 0xFFFFFFFF, UiKit.LINE, 10, 1));

        TextView head = UiKit.tv(act, "请作者喝茶", 13, UiKit.TEXT);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        TextView tip = UiKit.tv(act, "不要超过 9.9 哟", 12, UiKit.ACCENT);
        /* 5.9.79：拆两行 —— 首行写渠道、次行写动作。三个渠道并排后面再接「扫码打赏」
           太长，横屏码变大后文字列变窄，会挤成难看的折行。 */
        TextView way = UiKit.tv(act, "微信 / 支付宝 / 云闪付", 12, UiKit.SUB);
        TextView wayAct = UiKit.tv(act, "扫码打赏", 12, UiKit.SUB);

        if (landscape) {
            /* 横屏右栏：打赏卡吃满「关于」下面的剩余高度，码在左、字在右，
               码的边长 = 卡片内容高度（宽高相等），直接把剩余空间用掉。 */
            c.setOrientation(LinearLayout.HORIZONTAL);
            c.setGravity(Gravity.CENTER_VERTICAL);
            c.setPadding(dp(14), dp(10), dp(14), dp(10));

            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT);
            c.addView(qr, qlp);

            LinearLayout txt = new LinearLayout(act);
            txt.setOrientation(LinearLayout.VERTICAL);
            head.setGravity(Gravity.START);
            tip.setGravity(Gravity.START);
            way.setGravity(Gravity.START);
            wayAct.setGravity(Gravity.START);
            txt.addView(head);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(3);
            txt.addView(tip, tlp);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = dp(6);
            txt.addView(way, wlp);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.topMargin = dp(2);
            txt.addView(wayAct, alp);

            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            xlp.leftMargin = dp(12);
            c.addView(txt, xlp);
        } else {
            c.setGravity(Gravity.CENTER_HORIZONTAL);
            head.setGravity(Gravity.CENTER);
            c.addView(head);

            tip.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(3);
            c.addView(tip, tlp);

            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(side, side);
            qlp.topMargin = dp(8);
            c.addView(qr, qlp);

            way.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = dp(9);
            c.addView(way, wlp);

            wayAct.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.topMargin = dp(2);
            c.addView(wayAct, alp);
        }

        /* 横屏：height=0 + weight=1 → 吃掉右栏剩余高度；竖屏：照旧 wrap_content */
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                landscape ? 0 : LinearLayout.LayoutParams.WRAP_CONTENT);
        if (landscape) clp.weight = 1;
        clp.topMargin = dp(8);
        box.addView(c, clp);
    }

    /**
     * 横屏打赏码：边长取「父容器给出的可用高度」（宽高相等，最宽不超过可用宽度）。
     *
     * 打赏卡高度由 weight 算出，码跟着高度走 → 右栏「关于」下面剩多少，码就多大，
     * 不用手写 dp 猜屏幕。实测 iPhone 式长屏横过来时，码从 96dp 直接长到 ~160dp。
     */
    private final class SquareByHeight extends ImageView {
        SquareByHeight() {
            super(act);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int hMode = MeasureSpec.getMode(hSpec);
            int h = MeasureSpec.getSize(hSpec);
            if (hMode == MeasureSpec.UNSPECIFIED || h <= 0) {
                super.onMeasure(wSpec, hSpec);
                return;
            }
            int wMax = MeasureSpec.getSize(wSpec);
            int s = Math.min(h, wMax);
            setMeasuredDimension(s, s);
        }
    }

    private void openUpdate() {
        try {
            android.content.Intent i = new android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://xitoys.cn/download"));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable t) {
            UiKit.toast(act, "没有可用的浏览器，地址是 xitoys.cn/download");
        }
    }

    // ==================== 提醒权限 / 常驻状态 ====================

    private String permText() {
        if (!com.huanxi.waimaihub.next.core.Notify.canNotify(act)) return "未授权 · 点这里";
        if (Prefs.notifyScreen(act) && !com.huanxi.waimaihub.next.core.Notify.canFullScreen(act)) {
            return "锁屏弹窗未允许 · 点这里";
        }
        return "已开启";
    }

    private void openPerm() {
        try {
            android.content.Intent i;
            if (!com.huanxi.waimaihub.next.core.Notify.canNotify(act)) {
                i = com.huanxi.waimaihub.next.core.Notify.appDetail(act);
            } else if (Prefs.notifyScreen(act)
                    && !com.huanxi.waimaihub.next.core.Notify.canFullScreen(act)) {
                i = com.huanxi.waimaihub.next.core.Notify.fullScreenSetting(act);
            } else {
                /* 权限都齐了也还能点进来：ColorOS 的「锁屏」「横幅」两个勾选框
                   只能用户自己勾（没有 API 可代勾），这里直接送到那一页。 */
                i = com.huanxi.waimaihub.next.core.Notify.appNotifySetting(act);
                UiKit.toast(act, "把「锁屏」和「横幅」勾上，系统通知才会盖在锁屏上并在顶部弹出");
            }
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable t) {
            UiKit.toast(act, "系统设置页打不开，请到「设置 → 应用 → 外卖管家」里手动允许");
        }
    }

    private boolean keepOk() {
        return com.huanxi.waimaihub.next.core.CollectService.running();
    }

    private String keepText() {
        return keepOk() ? "运行中" : "未运行";
    }

    private void toggleWake() {
        boolean on = !Prefs.keepAwake(act);
        Prefs.setKeepAwake(act, on);
        if (wakeVal != null) {
            wakeVal.setText(on ? "开（息屏也收）" : "关（省电，会慢）");
            wakeVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        /* 立刻让服务按新开关重判，不用等重启 */
        try { com.huanxi.waimaihub.next.core.CollectService.refreshWake(act); } catch (Throwable ignored) {}
        UiKit.toast(act, on ? "已开启：息屏也保持采集" : "已关闭：熄屏后提醒会变慢");
    }

    /** 是否已被排除在电池优化之外（Android 6+ 才有这个 API）。 */
    /** 系统是否开了省电模式（ColorOS 省电模式会连带限制后台/睡眠待机优化，容易漏消息）。 */
    private boolean powerSaveOn() {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) act.getSystemService(android.content.Context.POWER_SERVICE);
            return pm != null && pm.isPowerSaveMode();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 省电 / 白名单警示文案；一切正常时返回空串（警示行隐藏）。 */
    private String powerWarnText() {
        boolean ps = powerSaveOn();
        boolean ok = ignoredBattery();
        if (!ps && ok) return "";
        StringBuilder sb = new StringBuilder();
        if (ps) sb.append("系统「省电模式」已开启：会限制后台并清理应用，可能漏消息或延迟提醒；"
                + "跑单期间请关闭省电模式，并到「耗电管理」允许完全后台行为。");
        if (!ok) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("「后台不受限」未允许：点上面那一行，在系统弹窗里选「允许」。");
        }
        return sb.toString();
    }

    private boolean ignoredBattery() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return true;
            android.os.PowerManager pm =
                    (android.os.PowerManager) act.getSystemService(android.content.Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(act.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private void askBattery() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) { UiKit.toast(act, "系统版本不需要这项设置"); return; }
            android.content.Intent i = new android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + act.getPackageName()));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable t) {
            try {
                android.content.Intent i = new android.content.Intent(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                act.startActivity(i);
            } catch (Throwable t2) {
                UiKit.toast(act, "打不开系统设置，请到「电池 → 应用耗电管理」里允许后台运行");
            }
        }
    }

    /**
     * 送到「耗电管理」。
     *
     * 各家 ROM 的这个页面都没导出（实测 ColorOS：`not exported from uid 1000`，
     * 直接 start 会抛 SecurityException），第三方应用只能跳应用详情页再让用户点一步。
     * 所以这里不用厂商私有 Intent 硬试 —— 试了也是异常，反而让用户以为功能坏了。
     */
    private void openPowerCtl() {
        try {
            android.content.Intent i = com.huanxi.waimaihub.next.core.Notify.appDetail(act);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
            UiKit.toast(act, "点「耗电管理」→ 打开「允许完全后台行为」即可，其余会联动变灰");
        } catch (Throwable t) {
            UiKit.toast(act, "打不开，请到「设置 → 应用 → 外卖管家 → 耗电管理」里手动允许");
        }
    }

    // ==================== 自动拣货开关 ====================

    private String pickText() {
        return Prefs.autoPick(act) ? "已勾选" : "未勾选";
    }

    /** 埋点拦截战果：本次启动（进程存活期）拦掉的次数与估算字节。 */
    private String netText() {
        long n = com.huanxi.waimaihub.next.core.NetGate.blocked();
        if (n <= 0) return "本次还没拦到";
        return n + " 次 · 约 " + com.huanxi.waimaihub.next.core.Traffic.mb(
                com.huanxi.waimaihub.next.core.NetGate.savedBytes());
    }

    private void togglePick() {
        boolean on = !Prefs.autoPick(act);
        Prefs.setAutoPick(act, on);
        if (pickVal != null) {
            pickVal.setText(pickText());
            pickVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        UiKit.toast(act, on ? "已勾选：新单满 3 分钟自动点「拣货完成」"
                : "已取消勾选：只采集和提醒，不再代点拣货");
    }

    // ==================== 刷新 ====================

    /** 切到本页时刷新「库里多少条」「兜底开关」这类会变的值。 */
    void refresh() {
        if (subVal != null) subVal.setText(scopeText());
        if (dirVal != null) dirVal.setText(dirText());
        if (defVal != null) defVal.setText(defText());
        if (voiceVal != null) {
            boolean on = Prefs.voiceBackup(act);
            voiceVal.setText(on ? "开" : "关");
            voiceVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (silentVal != null) {
            boolean on = Prefs.voiceSilent(act);
            silentVal.setText(on ? "已勾选" : "未勾选");
            silentVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (volVal != null) {
            volVal.setText(volText());
            volVal.setTextColor(UiKit.ACCENT);
        }
        if (barVal != null) {
            boolean on = Prefs.notifyBar(act);
            barVal.setText(on ? "开" : "关");
            barVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (popupVal != null) {
            boolean on = Prefs.notifyPopup(act);
            popupVal.setText(on ? "开" : "关");
            popupVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (screenVal != null) {
            boolean on = Prefs.notifyScreen(act);
            screenVal.setText(on ? "开" : "关");
            screenVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (permVal != null) permVal.setText(permText());
        if (battVal != null) {
            boolean ok = ignoredBattery();
            battVal.setText(ok ? "已允许" : "未允许");
            battVal.setTextColor(ok ? UiKit.OK : UiKit.SUB);
        }
        if (battWarn != null) {
            String w = powerWarnText();
            battWarn.setText(w);
            battWarn.setVisibility(w.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (keepVal != null) {
            boolean ok = keepOk();
            keepVal.setText(keepText());
            keepVal.setTextColor(ok ? UiKit.OK : UiKit.SUB);
        }
        if (wakeVal != null) {
            boolean on = Prefs.keepAwake(act);
            wakeVal.setText(on ? "开（息屏也收）" : "关（省电，会慢）");
            wakeVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (pickVal != null) {
            boolean on = Prefs.autoPick(act);
            pickVal.setText(pickText());
            pickVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        if (platVal != null) platVal.setText(platText());
        if (verVal != null) verVal.setText(versionText());
        if (dataVal != null) {
            int n = 0, m = 0;
            try {
                n = shell.db().ordersAll(7).size();
                m = shell.db().chatsAll(7).size();
            } catch (Throwable ignored) {}
            dataVal.setText("订单 " + n + " · 会话 " + m);
        }
        if (starVal != null) {
            int s = 0;
            try { s = shell.db().starCount(); } catch (Throwable ignored) {}
            starVal.setText(s <= 0 ? "还没有" : s + " 条");
        }
        if (cardVal != null) {
            long[] t = com.huanxi.waimaihub.next.core.Traffic.sample(act);
            cardVal.setText("↓" + com.huanxi.waimaihub.next.core.Traffic.mb(t[0])
                    + "  ↑" + com.huanxi.waimaihub.next.core.Traffic.mb(t[1]));
        }
        if (netVal != null) netVal.setText(netText());
    }

    /**
     * 「全部店铺 · 9 个账号」。
     *
     * 口径修正（2026-12-12）：这里数的是**登录账号**（一家店美团+淘宝算两个，京东再算一个），
     * 不是门店数 —— 原来写「9 家」会让人以为开了 9 家店，也会把「首次灌入 4/9」看错。
     */
    private String scopeText() {
        int n = 0;
        try { n = shell.db().accounts().length; } catch (Throwable ignored) {}
        return n <= 0 ? "全部店铺（还没有账号）" : "全部店铺 · " + n + " 个账号";
    }

    /** 支持平台：三家固定（采集器只做这三家），按平台名并列。 */
    private String platText() {
        return String.join(" / ", Platforms.NAMES);
    }

    // ==================== 屏幕方向的两态开关 ====================

    private String dirText() {
        return Prefs.orientDir(act) == Prefs.DIR_RIGHT ? "向右横屏" : "向左横屏";
    }

    private String defText() {
        return Prefs.defaultLandscape(act) ? "横屏" : "竖屏";
    }

    /** 换横屏方向：横着的时候立刻翻过去，竖着的时候只记下来。 */
    private void toggleDir() {
        boolean right = Prefs.orientDir(act) == Prefs.DIR_RIGHT;
        Prefs.setOrientDir(act, right ? Prefs.DIR_LEFT : Prefs.DIR_RIGHT);
        if (dirVal != null) dirVal.setText(dirText());
        Orientation.applyDir();
        /* 底栏那个图标也要换方向，否则用户看不出自己改的是哪一边 */
        shell.refreshBadges();
        UiKit.toast(act, right ? "横屏改为向左：画面朝左手边立起"
                : "横屏改为向右：画面朝右手边立起");
    }

    /** 换默认朝向：立刻按新规则重排（省得用户以为没生效）。 */
    private void toggleDefault() {
        boolean land = !Prefs.defaultLandscape(act);
        Prefs.setDefaultLandscape(act, land);
        if (defVal != null) defVal.setText(defText());
        /* 全局改：列表页、进店页（含后台那一层）一起转，不只是当前这一页 */
        Orientation.applyAll();
        UiKit.toast(act, land ? "已切到横屏：各页统一（下次打开也横着）"
                : "已切到竖屏：各页统一（下次打开也竖着）");
    }

    private void toggleVoice() {
        boolean on = !Prefs.voiceBackup(act);
        Prefs.setVoiceBackup(act, on);
        if (voiceVal != null) {
            voiceVal.setText(on ? "开" : "关");
            voiceVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        UiKit.toast(act, on ? "语音兜底已开：平台不播时由应用补一句"
                : "语音兜底已关：只保留平台自己的语音");
    }

    // ==================== 静音播报 / 播报音量（5.9.90） ====================

    private String volText() {
        switch (Prefs.voiceVolumeMode(act)) {
            case Prefs.VOL_HALF: return "固定 50%";
            case Prefs.VOL_MAX: return "最大音量";
            default: return "跟随系统音量";
        }
    }

    private void toggleSilent() {
        boolean on = !Prefs.voiceSilent(act);
        Prefs.setVoiceSilent(act, on);
        if (silentVal != null) {
            silentVal.setText(on ? "已勾选" : "未勾选");
            silentVal.setTextColor(on ? UiKit.ACCENT : UiKit.SUB);
        }
        UiKit.toast(act, on ? "已勾选：手机静音时也会播报" : "已取消勾选：手机静音时不播报");
    }

    private void cycleVolMode() {
        int cur = Prefs.voiceVolumeMode(act);
        int next = cur == Prefs.VOL_FOLLOW ? Prefs.VOL_HALF
                : cur == Prefs.VOL_HALF ? Prefs.VOL_MAX : Prefs.VOL_FOLLOW;
        Prefs.setVoiceVolumeMode(act, next);
        if (volVal != null) {
            volVal.setText(volText());
            volVal.setTextColor(UiKit.ACCENT);
        }
        String t = volText();
        if (next == Prefs.VOL_FOLLOW) UiKit.toast(act, "播报音量：跟随系统音量");
        else UiKit.toast(act, "播报音量：" + t + "（只在播报那几秒生效，念完还原系统音量）");
    }

    // ==================== 小零件 ====================

    private TextView section(String s) {
        TextView t = UiKit.tv(act, s, 12.5f, UiKit.SUB);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(5), dp(landscape ? 9 : 14), 0, dp(landscape ? 5 : 7));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(UiKit.round(act, UiKit.CARD, 14));
        c.setPadding(0, dp(2), 0, dp(2));
        c.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return c;
    }

    private View divider() {
        View v = new View(act);
        v.setBackgroundColor(UiKit.LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.leftMargin = dp(14);
        lp.rightMargin = dp(14);
        v.setLayoutParams(lp);
        return v;
    }

    private TextView note(String s) {
        TextView t = UiKit.tv(act, s, 11.5f, UiKit.SUB);
        t.setLineSpacing(dp(3), 1f);
        t.setPadding(dp(6), dp(8), dp(6), dp(2));
        return t;
    }

    /**
     * 点了**会改设置**的行：值用主题红 + 单箭头（›）。
     * value 为 null 时只显示标签（自检三行，点完只出一个动作）。
     */
    private View rowEdit(String label, TextView valueView, View.OnClickListener l) {
        return rowBase(label, valueView, "›", UiKit.ACCENT, l);
    }

    /**
     * **只展示**的行：值用绿、不加箭头（点了也没反应）。
     * 用户口径：像「运行中」这种说明状态的，绿色、不要箭头。
     */
    private View rowInfo(String label, TextView valueView) {
        return rowBase(label, valueView, null, UiKit.OK, null);
    }

    /**
     * 点了**跳系统设置页**的行：值用灰 + 双箭头（»）。
     * 双箭头 = 「这一下离开本应用」，和上面的就地修改区分开。
     */
    private View rowSys(String label, TextView valueView, View.OnClickListener l) {
        return rowBase(label, valueView, "»", UiKit.SUB, l);
    }

    private View rowBase(String label, TextView valueView, String arrow, int arrowColor,
                         View.OnClickListener l) {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(rowH));
        r.setPadding(dp(14), landscape ? dp(8) : dp(11), dp(14), landscape ? dp(8) : dp(11));

        TextView k = UiKit.tv(act, label, 14, UiKit.TEXT);
        r.addView(k, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        if (valueView != null) r.addView(valueView);
        if (arrow != null) {
            TextView a = UiKit.tv(act, arrow, arrow.length() > 1 ? 13 : 16, arrowColor);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.leftMargin = dp(6);
            r.addView(a, alp);
        }
        if (l != null) r.setOnClickListener(l);
        return r;
    }

    private String versionText() {
        String vn = "", vc = "";
        try {
            android.content.pm.PackageInfo pi =
                    act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            vn = pi.versionName == null ? "" : pi.versionName;
            vc = String.valueOf(pi.versionCode);
        } catch (Exception ignored) {}
        return vn.isEmpty() ? "—" : vn + "（" + vc + "）";
    }

    private int dp(int v) {
        return UiKit.dp(act, v);
    }
}
