package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.core.Alerts;
import com.huanxi.waimaihub.next.core.Chat;
import com.huanxi.waimaihub.next.core.Voice;
import com.huanxi.waimaihub.next.core.Order;
import com.huanxi.waimaihub.next.data.AccountStore;
import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.platform.Platforms;

/**
 * 店铺管理页：列表 / 添加 / 改名 / 删除 / 排序。
 * 行为对齐旧版 4.1.2，代码全新分层。
 *
 * 槽位不变式：改名、排序都不动 slot；删除才释放槽位（连登录态一起清）。
 *
 * 5.6.3：底部（横屏左侧）挂上**同一份** NavBar。
 * 底栏从此不只在店里常驻，在列表上也在同一个位置、同一个高度。
 *
 * 5.6.5：这一页升成**首页壳**。四层叠在同一个 FrameLayout 里：
 *   店铺列表（本页原有内容） / 订单汇总 / 消息汇总 / 设置 —— 切页只改可见性。
 * 订单和消息因此**不再依赖任何一家店**：不需要先进店、不需要「上次那家店」兜底，
 * 直接从首页就能看；点列表里的店铺才进那家店的平台网页。
 * （5.6.3 的做法是「点订单 = 进上次那家店并直达面板」，用户口径：那是错的。）
 *
 * 5.6.7：这一页是**启动页**（清单里的 LAUNCHER），打开软件直接就是它。
 * 同时补上**横版**：顶部标题条横贯，下面左「概览」栏 + 右店铺列表；
 * 订单/消息/设置三页也各有横版，转屏一次整体重排（不再只转平台网页）。
 */
public class StoresActivity extends Activity implements Shell {

    private static final int BG = 0xFFF7F5F1;
    private static final int CARD = 0xFFFFFFFF;
    private static final int TEXT = 0xFF4A4040;
    private static final int SUB = 0xFF9A8F8F;
    private static final int ACCENT = 0xFFC98B8B;
    private static final int ACCENT_SOFT = 0xFFF3E4E7;
    private static final int[] LOGO = {R.drawable.logo_meituan, R.drawable.logo_taobao, R.drawable.logo_jd};

    private AccountStore store;
    private Db db;
    /** 店铺宫格：竖屏 2 列 / 横屏 4 列，长按改名 / 删除 / 拖动换位 */
    private StoreGrid grid;
    private TextView empty;
    private NavBar nav, rail;
    /** 根布局：挖孔让位要按 inset 改它的左右 padding */
    private View rootView;

    /** 四层共用的内容容器：列表 / 订单 / 消息 / 设置 都叠在里面 */
    private FrameLayout stack;
    private LinearLayout listLayer;
    private OrderPane orderPane;
    private MsgPane msgPane;
    private SetPane setPane;
    private int tab = NavBar.TAB_STORE;

    /**
     * 从进店页回首页时要落在哪一层（-1 = 不动）。
     *
     * 首页是用 REORDER_TO_FRONT 提回前台的：复用实例时 onNewIntent 不保证派发，
     * 所以落哪一层用这个静态兜底，onResume 里取走。
     */
    private static int pendingTab = -1;

    /**
     * 进店页点「店铺」/ 在店首页按返回时调这里：把首页提到栈顶，**不 finish 进店页**。
     * 进店页退到下面继续活着，WebView 不销毁，下次进同一家店直接提回来。
     */
    static void returnToStores(android.app.Activity from) {
        pendingTab = NavBar.TAB_STORE;
        android.util.Log.d("wmnav", "回店铺页（进店页留在栈里保活）");
        Intent it = new Intent(from, StoresActivity.class);
        it.putExtra("tab", NavBar.TAB_STORE);
        /* REORDER_TO_FRONT：复用任务栈里已有的首页实例（不重建、不闪），
           ⛔ 不能用 CLEAR_TOP —— 那会把上面的进店页一起清掉，WebView 白保活。 */
        it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        from.startActivity(it);
        from.overridePendingTransition(0, 0);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        /* 方向是全局状态：登记后立刻按它落位（在店铺页转过方向，回列表也是同一面） */
        Orientation.attach(this);
        store = new AccountStore(this);
        db = new Db(this);
        /* 老版本的 deleteAccount 漏删过 chats：删掉的店会在消息页里留着会话。
           开机扫一次把「店已经不在 account 表里」的孤儿行清掉（正常数据不受影响）。 */
        try { db.purgeOrphans(); } catch (Throwable ignored) {}
        /* 自检造的假单/假会话不许留在台账里。正常是演示完 20 秒自动清，
           但页面被回收、进程被杀时定时任务会一起没掉 —— 每次启动在这里再扫一遍，
           老的残渣（单号 SELFTEST 开头 / 顾客名叫自检…）也一并清掉。 */
        try { db.purgeSelfTest(true); } catch (Throwable ignored) {}


        /* 这一坨是「店铺」那一层（标题栏 + 列表 + 空态 + 说明），原本就是整页内容；
           现在它只是四层里的第一层，所以单独存一份引用方便切可见性。 */
        LinearLayout content = new LinearLayout(this);
        listLayer = content;
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(BG);

        // 顶栏
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(18);
        head.setPadding(pad, dp(16), pad, dp(12));
        TextView title = new TextView(this);
        title.setText("店铺管理");
        title.setTextSize(19);
        title.setTextColor(TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView add = new TextView(this);
        add.setText("＋ 添加店铺");
        add.setTextSize(14);
        add.setTextColor(ACCENT);
        add.setPadding(dp(10), dp(6), dp(10), dp(6));
        add.setOnClickListener(v -> showAddDialog());
        head.addView(add);
        content.addView(head);

        /* 宫格：12 位固定铺满（横屏 4×3 / 竖屏 2×6）。
           卡片只留 logo / 店名 / 平台名，logo 在左、字在右 —— 槽位、第几位这类内部编号不再露出来。
           长按 = 该卡进编辑态（右上笔、右下垃圾桶），同时可以直接拖着换位置。 */
        grid = new StoreGrid(this, new StoreGrid.Callback() {
            @Override public void onOpen(AccountStore.Account a) {
                openStore(a.id, null);
            }
            @Override public void onRename(String id) { showRenameDialog(id); }
            @Override public void onDelete(String id) { showDeleteDialog(id); }
            @Override public void onReorder(java.util.List<String> ids) {
                /* 只落 sort，不动 slot：排序不影响登录态（老版本踩过的坑） */
                store.reorder(ids);
            }
        });
        grid.setPadding(dp(14), dp(2), dp(14), dp(14));

        // 空态（和宫格叠在同一个容器里，只切显隐）
        empty = new TextView(this);
        empty.setText("还没有店铺\n\n点右上角「＋ 添加店铺」开始");
        empty.setTextSize(15);
        empty.setTextColor(SUB);
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(dp(6), 1f);

        FrameLayout gridWrap = new FrameLayout(this);
        /* 拖动时卡片会抬高、轻微放大，别让这一层把边缘裁掉（裁出来就是一条直边） */
        gridWrap.setClipChildren(false);
        gridWrap.setClipToPadding(false);
        gridWrap.addView(grid, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        gridWrap.addView(empty, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        content.addView(gridWrap, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        /* 底栏和店里那份完全同源（NavBar）：同一个高度、同一套格子、同一个位置。
           竖屏横排在底、横屏竖排在左，两者都建好，只切可见性。 */
        nav = new NavBar(this, this::onTab, false);
        rail = new NavBar(this, this::onTab, true);

        /* 层栈：四层叠一起，切页只 setVisibility —— 不重建、不跳 Activity。
           这就是店里那份壳的做法，搬到首页来，底栏因此永远不动。 */
        stack = new FrameLayout(this);
        stack.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.addView(rail, new LinearLayout.LayoutParams(dp(NavBar.RAIL_DP),
                LinearLayout.LayoutParams.MATCH_PARENT));
        body.addView(stack, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        /* 底色用底栏的暖白：横屏让给挖孔的那一条（103px）就在左栏外侧，
           颜色接上之后看着是栏的一部分，不再是一条纯黑的洞。 */
        root.setBackgroundColor(0xFFFBF9F6);
        root.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(nav);

        setContentView(root);
        rootView = root;
        fitCutout(root);
        applyOrientationUi();
        refresh();
        /* 采集交给常驻服务：它自己带一个不挂窗口的 WebView，按店铺轮转。
           首页只负责把它拉起来（幂等），不再往自己的层栈里塞隐藏窗口 ——
           否则首页一销毁、采集就跟着没了。 */
        try {
            com.huanxi.waimaihub.next.core.CollectService.ensure(this);
        } catch (Throwable ignored) {}
        /* 允许外部（桌面快捷方式 / 以后的通知）指定落在哪一层；默认店铺列表 */
        selectTab(getIntent().getIntExtra("tab", NavBar.TAB_STORE));
        /* 从通知/提醒卡片点进来的：直接进那家店的那一页 */
        handleJump(getIntent());
        askNotifyPerm();
    }

    /**
     * 从通知栏或提醒对话框点进来的落点。
     *
     * extras 由 Notify 写入（jump_acc / jump_kind）。取到就清掉 —— 否则用户按返回回到首页，
     * onResume 又读一遍，永远被弹回那家店。
     */
    private void handleJump(Intent it) {
        if (it == null) return;
        String acc = it.getStringExtra(com.huanxi.waimaihub.next.core.Notify.EX_ACC);
        if (acc == null || acc.isEmpty()) return;
        String kind = it.getStringExtra(com.huanxi.waimaihub.next.core.Notify.EX_KIND);
        it.removeExtra(com.huanxi.waimaihub.next.core.Notify.EX_ACC);
        it.removeExtra(com.huanxi.waimaihub.next.core.Notify.EX_KIND);
        final String what = "msg".equals(kind) ? "msg" : "order";
        /* 等首页这一帧画完再跳：冷启动时立刻 startActivity 会把首页压成一片白再弹回来 */
        final String id = acc;
        if (rootView != null) rootView.postDelayed(() -> jumpTo(id, what), 260);
        else jumpTo(id, what);
    }

    /** 供提醒对话框直接调用（同一套入口，不重复实现跳转） */
    public void jumpTo(String accId, String what) {
        try {
            openStore(accId, what);
        } catch (Throwable t) {
            toast("打开店铺失败");
        }
    }

    /** Android 13 起通知要用户授权，否则发出去直接被系统丢掉（连记录都没有） */
    private void askNotifyPerm() {
        if (android.os.Build.VERSION.SDK_INT < 33) return;
        try {
            if (com.huanxi.waimaihub.next.core.Notify.canNotify(this)) return;
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 901);
        } catch (Throwable ignored) {}
    }

    /** 从进店页点「店铺」回来：复用本实例，按 extra 落到指定那一层（见 showTab）。 */
    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        if (it != null) {
            selectTab(it.getIntExtra("tab", NavBar.TAB_STORE));
            handleJump(it);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        /* 兜底：从进店页回来时把全局方向再对齐一次。
           在店铺页转过方向、列表这时才回到前台，光靠后台那次 setRequestedOrientation
           个别 ROM 不一定立刻派发 —— 这里同值设置不会触发任何变化，只在真不一致时纠正。 */
        Orientation.applyNow(this);
        if (store != null) { store.reload(); refresh(); }
        /* 从平台页回来时方向可能已经变了（configChanges 在后台不一定立刻派发）：
           每次回前台都按当前方向重排一次，横版/竖版不会残留上一套布局。 */
        applyOrientationUi();
        /* 从进店页回来：一律落在「店铺」那一层（静态兜底，见 returnToStores）。
           5.8.8 起口径变了：以前「从订单页去平台、回来还在订单页」，现在返回层级是
           店首页 → 店铺页 → 退出，回来就该看到店铺列表。 */
        if (pendingTab >= 0) { int t = pendingTab; pendingTab = -1; selectTab(t); }
        refreshBars();
        refreshHere();
        /* 回首页：确保常驻服务还活着（用户可能刚从系统里把它清掉，或者刚覆盖安装） */
        try { com.huanxi.waimaihub.next.core.CollectService.ensure(this); } catch (Throwable ignored) {}
    }

    // ==================== 底栏 / 层栈 ====================

    /** 底栏（左栏）点击。同一格再点一次 = 刷新本层数据，不闪。 */
    private void onTab(int t) {
        if (t == tab) { refreshHere(); return; }
        selectTab(t);
    }

    /**
     * 首页唯一的换页入口：只改可见性 + 高亮，不重建任何东西。
     * 面板懒建（第一次点才 new），之后一直复用。
     */
    private void selectTab(int t) {
        if (t < NavBar.TAB_STORE || t > NavBar.TAB_SETTINGS) t = NavBar.TAB_STORE;
        tab = t;
        listLayer.setVisibility(t == NavBar.TAB_STORE ? View.VISIBLE : View.GONE);

        if (t == NavBar.TAB_ORDERS) {
            if (orderPane == null) {
                orderPane = new OrderPane(this, this);
                orderPane.applyOrientation(!isPortrait());
                stack.addView(orderPane.view(), new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            orderPane.view().setVisibility(View.VISIBLE);
            orderPane.refresh();
        } else if (orderPane != null) {
            orderPane.view().setVisibility(View.GONE);
        }

        if (t == NavBar.TAB_MSG) {
            if (msgPane == null) {
                msgPane = new MsgPane(this, this);
                msgPane.applyOrientation(!isPortrait());
                stack.addView(msgPane.view(), new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            msgPane.view().setVisibility(View.VISIBLE);
            msgPane.refresh();
        } else if (msgPane != null) {
            msgPane.view().setVisibility(View.GONE);
        }

        if (t == NavBar.TAB_SETTINGS) {
            if (setPane == null) {
                setPane = new SetPane(this, this);
                setPane.applyOrientation(!isPortrait());
                stack.addView(setPane.view(), new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            setPane.view().setVisibility(View.VISIBLE);
            setPane.refresh();
        } else if (setPane != null) {
            setPane.view().setVisibility(View.GONE);
        }

        nav.setCurrent(t);
        rail.setCurrent(t);
        refreshBars();
    }

    /** 刷新当前这一层（订单页要重算未读、设置页要重算数量）。 */
    private void refreshHere() {
        try {
            if (tab == NavBar.TAB_STORE) {
                if (store != null) { store.reload(); refresh(); }
            } else if (tab == NavBar.TAB_ORDERS && orderPane != null) {
                orderPane.refresh();
            } else if (tab == NavBar.TAB_MSG && msgPane != null) {
                msgPane.refresh();
            } else if (tab == NavBar.TAB_SETTINGS && setPane != null) {
                setPane.refresh();
            }
        } catch (Throwable ignored) {}
    }

    @Override public void refreshBadges() { refreshBars(); }

    private void refreshBars() {
        if (nav != null) nav.refresh();
        if (rail != null) rail.refresh();
    }

    /** 面板里「去平台」需要一家店：上次进过的（仍存在）→ 列表第一家 → 没有。 */
    private AccountStore.Account tabAccount() {
        AccountStore.Account a = store.get(Prefs.lastAccount(this));
        if (a == null && store.size() > 0) a = store.at(0);
        return a;
    }

    // ==================== Shell（面板对宿主的最小诉求） ====================

    @Override public Db db() { return db; }

    @Override public AccountStore.Account account() { return tabAccount(); }

    @Override public void showStore() { selectTab(NavBar.TAB_STORE); }

    @Override public void openPlatform(String what) { openPlatformOf(null, what); }

    /**
     * 汇总列表里点「去平台」：订单/消息是全天汇总的，这条数据可能属于另一家店，
     * 必须开**那家店**的网页（cookie 不同），不能拿当前店顶替。
     */
    @Override
    public void openPlatformOf(String accountId, String what) {
        AccountStore.Account a = accountId == null || accountId.isEmpty()
                ? null : store.get(accountId);
        if (a == null) a = tabAccount();
        if (a == null) { toast("先添加一家店铺：平台页要有登录态才能打开"); return; }
        /* 诊断（2026-12-10）：用户报「点了去平台处理一闪又回订单列表」，
           这里把「点的是哪家 → 实际开哪家」落一行日志，复现一次就能对上号。 */
        android.util.Log.d("wmnav", "去平台 req=" + accountId + " what=" + what
                + " → " + a.id + "/" + a.name + " p" + a.platform);
        openStore(a.id, "order".equals(what) ? "order" : "msg");
    }

    /**
     * 进店。**同一家店还活着就直接提到前台**，WebView 不重建、页面不重新下载。
     *
     * 为什么：首页和进店页是两个 Activity，以前从店里点「店铺」是 finish()，
     * 一 finish 页面就销毁，再点同样这家店整页重新加载一遍 —— 费流量、还要等。
     * 现在店里回首页只把首页提上来，进店页留在栈里；回店时再用 REORDER_TO_FRONT 提回来。
     *
     * 换店才新建（页面内容是这家店的，不能拿上一家的画面顶替）：
     * 先把旧的结束掉，cookie 环境与登录态才不会被半个旧窗口拖住。
     */
    private void openStore(String accountId, String what) {
        AccountStore.Account a = accountId == null ? null : store.get(accountId);
        if (a == null) {
            android.util.Log.d("wmnav", "进店失败：账号不存在 id=" + accountId + " → 留在列表");
            toast("店铺不存在"); return;
        }

        StoreWebActivity live = StoreWebActivity.live();
        if (live != null && accountId.equals(live.accountId())) {
            /* 同一家店：先记下要打开的平台页（要的话），再把那一页提回前台，
               由它的 onResume 真正跳转 —— 后台直接 loadUrl 会和本页抢同一个账号 */
            if (what != null) live.requestOpen(what);
            else live.showStorePage();
            android.util.Log.d("wmnav", "复用进店页 " + accountId + "（不重新加载）");
            /* ⚠️ extras 必须一起带：REORDER_TO_FRONT 只有在「实例确实还在任务栈里」时才复用，
               万一系统没复用而新建了一个，Activity 拿到的就是这份 intent ——
               以前这份 intent 没有 accountId，新实例 onCreate 里解析不到账号，
               于是「店铺不存在」→ finish()，用户看到的就是点一下闪一下、又回到订单列表。 */
            Intent it = new Intent(this, StoreWebActivity.class);
            it.putExtra("accountId", accountId);
            if (what != null) it.putExtra("open", what);
            it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(it);
            overridePendingTransition(0, 0);
            return;
        }
        if (live != null) live.finish();

        Intent it = new Intent(this, StoreWebActivity.class);
        it.putExtra("accountId", accountId);
        if (what != null) it.putExtra("open", what);
        startActivity(it);
    }

    @Override
    public void testVoice() {
        AccountStore.Account a = tabAccount();
        String plat = a == null ? "外卖" : Platforms.NAMES[Math.max(0, Math.min(2, a.platform))];
        Voice.speak(this, plat + "，新订单1单，请及时处理");
        toast("已发出测试语音");
    }

    /* ==================== 自检（三个独立入口） ====================
       拆开的原因：三种提醒的链路不同，合在一起测会互相盖住。
       订单看「待接单」角标与订单播报；退货要同时点亮售后标识；消息走会话未读。
       三种类型互不影响，可以在 1 秒内连点，验证连续播报不会互相打断。
       同一个按钮连点无效（15 秒去重），要重测请等 20 秒。 */

    @Override
    public void selfTestOrder() {
        AccountStore.Account a = tabAccount();
        if (a == null) { toast("先添加店铺再做自检"); return; }
        final long now = System.currentTimeMillis();
        Order o = new Order();
        o.no = "SELFTEST" + now;
        o.customer = "自检顾客";
        o.phone = "1380000_0000";
        o.items = "自检用测试订单 ×1";
        o.qty = "1";
        o.paid = "0.01";
        o.income = "0.01";
        o.status = "待接单";
        o.dayseq = "99";
        o.time = "刚刚";
        o.ts = now;
        o.test = true;
        db.upsertOrder(a.id, o, Platforms.NAMES[a.platform], a.name, true);

        refreshBars();
        refreshHere();
        Alerts.fire(this, a.id, Platforms.NAMES[a.platform], a.name, "order", 1, true);
        toast("已造 1 条新订单，20 秒后自动清理");
        armPurge();
    }

    @Override
    public void selfTestRefund() {
        AccountStore.Account a = tabAccount();
        if (a == null) { toast("先添加店铺再做自检"); return; }
        final long now = System.currentTimeMillis();
        Order r = new Order();
        r.no = "SELFTESTR" + now;
        r.customer = "自检退货顾客";
        r.phone = "1390000_1111";
        r.items = "自检用退货订单 ×1";
        r.qty = "1";
        r.paid = "0.02";
        r.income = "0.01";
        r.status = "退款中";
        r.refund = true;
        r.refundText = "买家申请退款，待商家处理";
        r.dayseq = "98";
        r.time = "刚刚";
        r.ts = now;
        r.test = true;
        db.upsertOrder(a.id, r, Platforms.NAMES[a.platform], a.name, true);

        refreshBars();
        refreshHere();
        Alerts.fire(this, a.id, Platforms.NAMES[a.platform], a.name, "refund", 1, true);
        toast("已造 1 笔退货申请，20 秒后自动清理");
        armPurge();
    }

    @Override
    public void selfTestMsg() {
        AccountStore.Account a = tabAccount();
        if (a == null) { toast("先添加店铺再做自检"); return; }
        Chat c = new Chat();
        c.from = "自检顾客 0000";
        c.preview = "自检用测试消息";
        c.ts = System.currentTimeMillis();
        c.test = true;
        db.upsertChat(a.id, c, a.name, true);

        refreshBars();
        refreshHere();
        Alerts.fire(this, a.id, Platforms.NAMES[a.platform], a.name, "msg", 1, true);
        toast("已造 1 条新消息，20 秒后自动清理");
        armPurge();
    }

    /** 清理交给 Db 的静态队列：页面退出、换店、被回收都不影响；进程被杀没赶上，下次启动还会兜底扫一遍 */
    private void armPurge() {
        db.purgeSelfTestLater(20000, () -> {
            refreshBars();
            refreshHere();
            toast("自检数据已清理");
        });
    }

    /** 系统返回键 / 手势：编辑态先退编辑态；不在店铺层就先回店铺层；已经是第一屏才退出 App。 */
    @Override
    public void onBackPressed() {
        if (grid != null && grid.inEdit()) { grid.exitEdit(); return; }
        if (tab != NavBar.TAB_STORE) { selectTab(NavBar.TAB_STORE); return; }
        /* 店铺页 = 第一屏，再返回就是退出。
           任务栈里可能还压着保活的进店页（见 openStore）：只 finish() 会退回那家店，
           所以整条任务一起退，这才是用户要的「退出 App」。 */
        android.util.Log.d("wmnav", "店铺页再返回 → 退出 App");
        finishAffinity();
    }

    private void applyOrientationUi() {
        boolean portrait = isPortrait();
        nav.setVisibility(portrait ? View.VISIBLE : View.GONE);
        rail.setVisibility(portrait ? View.GONE : View.VISIBLE);
        /* 宫格：竖屏 2 列、横屏 4 列（转屏当场重排，不重建卡片） */
        if (grid != null) grid.setLandscape(!portrait);
        /* 面板各自也有横版：转屏一次整体转换 */
        if (orderPane != null) orderPane.applyOrientation(!portrait);
        if (msgPane != null) msgPane.applyOrientation(!portrait);
        if (setPane != null) setPane.applyOrientation(!portrait);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        /* 横屏把状态栏整条收掉（用户口径：所有页面都隐藏，不只进店页） */
        Orientation.syncSystemBars(this);
        /* 转屏后挖孔换边，inset 要重新派发一次（横竖屏的两条黑边就是这么来的） */
        if (rootView != null) rootView.requestApplyInsets();
        applyOrientationUi();
        if (nav != null) nav.refresh();
        if (rail != null) rail.refresh();
    }

    private boolean isPortrait() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return dm.heightPixels >= dm.widthPixels;
    }

    /**
     * 挖孔让位（进店页 StoreWebActivity 早就是这么做的，首页一直漏了）。
     *
     * 默认的 cutout 模式会把窗口裁到安全区里：横屏时挖孔在侧边，窗口被整体推开
     * 103px，那一块没人画 → 屏幕边上一条纯黑。允许画进挖孔短边后，再由我们自己
     * 按 left/right 加 padding 让开，位置和原来一致，但那一条是底色（不是黑）。
     */
    private void fitCutout(View root) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) {}

        root.setOnApplyWindowInsetsListener((v, ins) -> {
            int l = 0, r = 0;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    android.view.DisplayCutout dc = null;
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        android.graphics.Insets cut =
                                ins.getInsets(android.view.WindowInsets.Type.displayCutout());
                        l = cut.left;
                        r = cut.right;
                    } else {
                        dc = ins.getDisplayCutout();
                        if (dc != null) { l = dc.getSafeInsetLeft(); r = dc.getSafeInsetRight(); }
                    }
                }
            } catch (Throwable ignored) {}
            /* 只让左右：竖屏的挖孔在状态栏里，那一块本来就不归我们画 */
            if (v.getPaddingLeft() != l || v.getPaddingRight() != r) {
                v.setPadding(l, 0, r, 0);
            }
            return ins;
        });
    }

    private void refresh() {
        boolean isEmpty = store.isEmpty();
        grid.setVisibility(isEmpty ? View.GONE : View.VISIBLE);
        empty.setVisibility(isEmpty ? View.VISIBLE : View.GONE);
        grid.setStores(store.list());
        grid.setLandscape(!isPortrait());
    }

    // ---------- 添加 ----------
    private void showAddDialog() {
        if (store.size() >= 12) { toast("最多 12 个店铺（每店一个独立环境）"); return; }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, pad, pad, 0);

        EditText name = new EditText(this);
        name.setHint("店铺名，例如 一店");
        box.addView(name);

        TextView tip = new TextView(this);
        tip.setText("选择平台");
        tip.setTextSize(12);
        tip.setTextColor(Color.rgb(120, 110, 100));
        tip.setPadding(0, pad / 2, 0, dp(6));
        box.addView(tip);

        final int[] chosen = {0};
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < Platforms.NAMES.length; i++) {
            final int idx = i;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            cell.setPadding(0, dp(10), 0, dp(10));
            cell.setBackgroundColor(i == 0 ? ACCENT_SOFT : Color.TRANSPARENT);
            ImageView im = new ImageView(this);
            im.setImageResource(LOGO[i]);
            int sz = dp(46);
            im.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
            im.setScaleType(ImageView.ScaleType.FIT_CENTER);
            TextView lb = new TextView(this);
            lb.setText(Platforms.NAMES[i]);
            lb.setTextSize(11);
            lb.setGravity(Gravity.CENTER);
            lb.setTextColor(Color.rgb(90, 90, 90));
            cell.addView(im);
            cell.addView(lb);
            cell.setOnClickListener(v -> {
                chosen[0] = idx;
                for (int k = 0; k < row.getChildCount(); k++)
                    row.getChildAt(k).setBackgroundColor(k == idx ? ACCENT_SOFT : Color.TRANSPARENT);
            });
            row.addView(cell);
        }
        box.addView(row);

        TextView warn = new TextView(this);
        warn.setText("新店铺会占用一个独立的浏览器环境（独立 cookie），加完需在页面里登录一次。\n已有店铺登录态不受影响。");
        warn.setTextSize(11);
        warn.setTextColor(Color.rgb(150, 130, 120));
        warn.setPadding(0, pad / 2, 0, 0);
        box.addView(warn);

        new AlertDialog.Builder(this).setTitle("添加店铺").setView(box)
                .setPositiveButton("添加", (d, w) -> {
                    String nm = name.getText().toString().trim();
                    if (TextUtils.isEmpty(nm)) { toast("请填店铺名"); return; }
                    String id = store.add(nm, chosen[0]);
                    if (id == null) { toast("最多 12 个店铺"); return; }
                    AccountStore.Account na = store.get(id);
                    if (na == null) { toast("添加失败（数据库未写入）"); return; }
                    refresh();
                    /* 5.8.9：每店一份独立 WebView profile（独立 cookie），真隔离。
                       老机型不支持时老实说一声，不然用户会以为又串号了。 */
                    toast(com.huanxi.waimaihub.next.core.Profiles.supported()
                            ? "已添加「" + nm + "」，独立登录环境"
                            : "已添加「" + nm + "」，但本机 WebView 不支持多账号隔离");
                })
                .setNegativeButton("取消", null).show();
    }

    /* 5.8.4：原来的「长按弹编号菜单（改名/上移/下移/删除）」整块删掉。
       改名和删除改成卡片右上角的笔、右下角的垃圾桶；换位改成直接拖。 */
    private void showRenameDialog(String id) {
        AccountStore.Account a = store.get(id);
        if (a == null) return;
        int pad = dp(18);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        EditText et = new EditText(this);
        et.setText(a.name);
        et.setSelection(et.getText().length());
        et.setHint("店铺名，例如 一店");
        wrap.addView(et);

        new AlertDialog.Builder(this).setTitle("重命名店铺").setView(wrap)
                .setPositiveButton("保存", (d, w) -> {
                    String nm = et.getText().toString().trim();
                    if (TextUtils.isEmpty(nm)) { toast("店铺名不能为空"); return; }
                    store.rename(id, nm);
                    refresh();
                    toast("已改名为「" + nm + "」（槽位不变）");
                })
                .setNegativeButton("取消", null).show();
    }

    private void showDeleteDialog(String id) {
        AccountStore.Account a = store.get(id);
        if (a == null) return;
        final String nm = a.name;
        int pad = dp(18);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView warn = new TextView(this);
        warn.setText("会同时删掉这家店的订单、消息和登录状态，无法恢复。\n\n确认请完整输入：确定删除" + nm);
        warn.setTextSize(12.5f);
        warn.setTextColor(Color.rgb(120, 110, 100));
        warn.setLineSpacing(dp(4), 1f);
        box.addView(warn);

        final EditText et = new EditText(this);
        et.setHint("确定删除" + nm);
        et.setTextSize(14f);
        et.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
        box.addView(et, lp);

        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle("删除店铺").setView(box)
                .setPositiveButton("删除", null)
                .setNegativeButton("取消", null).create();
        dlg.show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String typed = et.getText().toString().trim().replace(" ", "");
            if (!typed.equals("确定删除" + nm.replace(" ", ""))) {
                toast("输入不一致，删除已取消");
                return;
            }
            dlg.dismiss();
            /* 这家店的网页要是还开着，先关掉：删 profile 时页面上还挂着 WebView 会删不掉，
               而且关掉之后不会有页面继续往这家已删的店里写单。 */
            StoreWebActivity live = StoreWebActivity.live();
            if (live != null && id.equals(live.accountId())) live.finish();
            new android.os.Handler(getMainLooper()).postDelayed(() -> {
                store.delete(id);
                refresh();
                toast("已删除「" + nm + "」");
            }, 250);
        });
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    @Override
    protected void onDestroy() {
        Orientation.detach(this);
        super.onDestroy();
    }
}
