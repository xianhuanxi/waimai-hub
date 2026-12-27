package com.huanxi.waimaihub.next.ui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.huanxi.waimaihub.next.core.Alerts;
import com.huanxi.waimaihub.next.core.Chat;
import com.huanxi.waimaihub.next.core.Collector;
import com.huanxi.waimaihub.next.core.Hook;
import com.huanxi.waimaihub.next.core.Order;
import com.huanxi.waimaihub.next.core.Probes;
import com.huanxi.waimaihub.next.core.Replayer;
import com.huanxi.waimaihub.next.core.Voice;
import com.huanxi.waimaihub.next.data.AccountStore;
import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.platform.Platforms;

import org.json.JSONObject;

import java.util.List;

/**
 * 进店 + 采集容器（5.3.0）。
 *
 * ===================== 取景机制：只动「物理宽」，不动排版宽 =====================
 * 物理宽 = 取景框宽 × k  →  Chromium 真 resize 重新栅格化（清晰，不拉伸）
 * 物理高 = 取景框高（MATCH_PARENT）  →  它就是「锁一屏」的锚
 * 看见的 CSS 宽 = 设计宽 ÷ k；收束高度 = 物理高 × 设计宽 ÷ 物理宽，自动得出。
 *
 * ⛔ 三条死路：改 meta initial-scale 当缩放 / 改排版宽当缩放 / 大 WebView 平移做拖动。
 *
 * ===================== 5.1.0 重写的是「手势」，不是画面 =====================
 * 画面（宽高几何）从 5.0.32 起就是对的，坏的是它旁边那套手势：
 *   ✗ 旧做法：捏合过程中每 70~130ms applyK 一次 → 每发都是整页重排 + 重新栅格化，
 *     这页面一发 100ms 以上；真手指一秒上百个事件，重排排队堆积 →
 *     抖 → 主线程堵死 → 连单指横拖都一起失灵。这就是「调试试能滑、你手上抖+卡死」。
 *   ✓ 新做法：手指在屏上期间**一次都不改宽**，双指只做 GPU 缩放预览（setScaleX/Y
 *     + 容器 scrollX 跟手）；抬手才 applyK 一发，落到清晰状态。零重排 = 不可能抖。
 *   ✓ 单指横拖改在 dispatchTouchEvent 第一站判定（不再靠 onInterceptTouchEvent，
 *     那玩意儿会被 WebView 的 disallowIntercept 挡掉），接管时给页面补 ACTION_CANCEL。
 */
public class StoreWebActivity extends Activity implements Shell {

    private static final int BG = 0xFFF7F5F1;
    private static final int TEXT = 0xFF4A4040;
    private static final int ACCENT = 0xFFC98B8B;
    private static final int BAR_BG = 0xFFFBF9F6;

    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0";

    /** k=1 即「整页宽正好装屏」——也是几何下限 */
    private static final float K_MIN = 1.00f;
    private static final float K_MAX = 3.50f;

    /** 加速横移条的灵敏度不再用固定倍率：滑块行程 = 整段可滚宽度，见 ThumbBar */

    /** 横屏左栏宽（dp）。56 → 46：一格里放得下一个汉字，多让 10dp 给页面 */
    private static final int RAIL_DP = NavBar.RAIL_DP;
    /** 竖屏底栏高（dp）：和 NavBar 共用同一个值，缩略条要抬到它上面 */
    private static final int BAR_DP = NavBar.H_DP;

    /** 单指横拖的判定阈值（dp）：超过它且明显横向，才算「拖屏」而不是「滑页面」 */
    private static final float PAN_SLOP_DP = 10f;

    /**
     * 当前活着的进店页（同一时刻最多一个）。
     *
     * 为什么要有它：本页不再 finish() 回首页，而是留在任务栈里（WebView 跟着活着），
     * 首页点同一家店时靠它判断「这家店已经开着」→ 直接提到前台，
     * 不重建、不重新加载（用户口径：来回切一次就刷一次，太费流量）。
     */
    private static java.lang.ref.WeakReference<StoreWebActivity> LIVE =
            new java.lang.ref.WeakReference<>(null);

    /** 活着的进店页；已 finish / 已销毁的当作没有。 */
    static StoreWebActivity live() {
        StoreWebActivity a = LIVE.get();
        return (a == null || a.isFinishing() || a.isDestroyed()) ? null : a;
    }

    private AccountStore store;
    private AccountStore.Account account;
    private WebView web;
    private ZoomFrame view;          // 取景容器：唯一负责「左右拖动」和「双指缩放」
    private Db db;
    private View thumb;              // 底部加速横移条（放大后才出现）

    /* ===== 单壳结构（5.6.0）=====
       整个 App 只有这一个 Activity。content 里叠着 WebView + 订单/消息/设置三个面板，
       底栏（nav，竖屏）和左栏（rail，横屏）都是常驻的常驻 View：
       切页只改 setVisibility，不重建、不跳 Activity、不播转场动画 —— 底栏因此不会动。 */
    private FrameLayout content;
    /** 进店后要自动打开的平台页（"msg"/"order"）：从汇总消息点别人家的会话时用 */
    private String pendingOpen;
    private View rootView;            // 整页根（顶部信息栏的让位就是它的 padding）
    private NavBar nav, rail;
    private OrderPane orderPane;
    private MsgPane msgPane;
    private SetPane setPane;
    private int tab = NavBar.TAB_STORE;

    /** 采集窗口：7 个自然日（今天 + 往前 6 天），订单和会话同一个口径。 */
    private static final int WIN_DAYS = 7;
    /** 首轮灌历史正在进行（防重入：采集回调可能连着来好几次） */
    private boolean seedSweeping = false;

    private int orderResp = 0;
    private int orderListResp = 0;
    private int ordersAdded = 0;
    private boolean pendingJd = false;
    /** 淘宝 IM 的 cacheKey（宿主 nr.ele.me 下发过就记住，下次直接带在 URL 上） */
    private String elemeWxck = "";
    /** 淘宝序号诊断探针是否已打过（每次进页面只打一次，避免刷日志） */
    private boolean elSeqProbed = false;

    /**
     * 登录页是否已经自动对过中央（每页一次）。
     * 竖屏取景 2.94 倍、一屏只看到页面左侧 1/3，登录页的表单在页面正中 ——
     * 不滚一下，用户进来第一眼看到的是品牌图，登录框整个在屏幕右边之外。
     * 只做一次：用户自己划走以后不许再抢回去。
     */
    private boolean loginCentered = false;

    /**
     * 「验证弹层」锁定态（2026-12-09）。
     *
     * 京东/淘宝的滑块验证弹层是定宽盒子，竖屏一屏只露出页面左侧 1/3，弹层中心往往在屏外；
     * 更致命的是我们自己的「单指横向拖 = 整页横移」——用户想拖滑块，页面却跟着跑，
     * 弹层被拖出屏幕，滑块永远对不上。
     * 所以：探针认出弹层 → 整页横滚把它摆到正中 → 这期间禁掉整页横移/捏合手势。
     * 弹层消失（DOM 变动后探不到）→ 自动解锁。
     */
    private boolean captchaLocked = false;
    /** 锁定期内弹层应处的横向位置（弹层重绘/刷新后据此纠偏） */
    private int captchaWantX = 0;

    /**
     * 网页里的「选择文件」回调（2026-12-10）。
     *
     * 淘宝闪购的店铺 LOGO / 店铺照片上传框点了没反应，根因不是页面坏了：
     * `<input type="file">` 被点击时 Chromium 会把这件事交给宿主 App ——
     * 由 WebChromeClient.onShowFileChooser 起个选图界面，选完再把 Uri 回填。
     * 我们一直没实现这个方法，于是那次点击**静默丢掉**：既不开相册，也不报错，
     * 表现就是「框点不动」。这里补上，并且必须保证每次都给回调一个结果，
     * 否则 Chromium 会一直认为「上一次选择还没结束」，之后再点全都没反应。
     */
    private ValueCallback<Uri[]> filePickCb = null;
    private static final int REQ_FILE = 0x4F11;

    private float zoomK = 1f;
    /** 当前 WebView 物理宽（px）。滚动上限用它算，不等布局 */
    private int curW = 0;
    /** 页面真实排版宽（css px，由注入的 JS 回报）。拖动上限以它为准，防止拖出一片白 */
    private int pageCssW = 0;
    /**
     * 刚转过屏：用来在 onPageFinished 里补清一次竖向。
     *
     * 为什么需要：转屏时淘宝这类 SPA 可能重建页面（真机实测 page id 会变），
     * onConfigurationChanged 里那几次 eval 落在旧上下文里等于白做；
     * 而页面重建完成后它的 keep-alive 逻辑又会把内部滚动容器的位置写回去，
     * 于是「顶部被切一刀」。标记为真期间，每次 onPageFinished 都补一刀竖向归零，
     * 3.5 秒后自动失效，不影响正常浏览。
     */
    private boolean justRotated = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        /* 方向是全局状态：登记后立刻按它落位（和店铺列表共用同一面，不是各转各的） */
        Orientation.attach(this);
        // 铺满物理边缘；状态栏显隐按方向来（竖屏显示 / 横屏隐藏），见 syncSystemBars
        setupEdgeToEdge();
        try { WebView.setWebContentsDebuggingEnabled(true); } catch (Throwable ignored) {}
        store = new AccountStore(this);
        db = new Db(this);
        String id = getIntent().getStringExtra("accountId");
        if (id == null || id.isEmpty()) {
            /* 兜底（2026-12-10）：系统没复用实例、而是新建了一个时，intent 里可能没有 accountId。
               先回退「上次进的店」，别让用户点一下只看到闪一下。 */
            id = Prefs.lastAccount(this);
            android.util.Log.d("wmnav", "进店页缺 accountId → 回退 lastAccount=" + id);
        }
        account = store.get(id);
        if (account == null) {
            android.util.Log.d("wmnav", "进店页账号不存在 id=" + id + " → finish");
            toast("店铺不存在，请到设置里重新添加店铺");
            finish();
            return;
        }
        LIVE = new java.lang.ref.WeakReference<>(this);
        android.util.Log.d("wmnav", "进店页新建 " + account.id + "（WebView 从零加载）");
        /* 记一下「上次进的哪家店」：店铺管理页的底栏点订单/消息/设置时用它定位 */
        Prefs.setLastAccount(this, account.id);
        pendingOpen = getIntent().getStringExtra("open");

        /* 进店一律用「按方向的固定默认倍数」，不继承上次手调的档位：
           用户验收口径是竖屏一屏看「菜单全宽 + 单列待办」，横屏一屏看整页。
           沿用历史值会出现「上次放大到 3.4，这次进来还是 3.4」的随机画面。 */
        zoomK = clampK(Prefs.defaultZoomK(isPortrait(), account.platform));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        /* 底色跟顶栏同一个暖白：竖屏顶部让给状态栏的那一条，看起来就是标题栏的一部分，
           不会在页面上方多出一条突兀的灰带 */
        root.setBackgroundColor(BAR_BG);
        rootView = root;

        // 横屏用左侧竖栏，竖屏用底部横栏；两者同时存在，靠可见性切换
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        rail = new NavBar(this, this::showTab, true);
        body.addView(rail, new LinearLayout.LayoutParams(dp(RAIL_DP),
                LinearLayout.LayoutParams.MATCH_PARENT));

        /* 内容区：WebView 是常驻的第一层，订单/消息/设置是叠在上面的面板（初始 GONE）。
           切页 = 换可见性，底栏在 root 里，从头到尾不动。 */
        content = new FrameLayout(this);

        view = new ZoomFrame(this);
        view.setBackgroundColor(Color.WHITE);

        web = new PinnedWebView(this);
        /* 登录态隔离（5.8.9）：这家店用自己那份 WebView profile（独立 cookie 库），
           必须在第一次 loadUrl 之前绑，绑完不能再改。不支持的机型退回共用登录态。 */
        com.huanxi.waimaihub.next.core.Profiles.bind(web, account.id);
        setupWeb();
        /* 首帧占位宽直接取「目标宽 = 取景框宽 × 默认倍数」，别用裸屏宽：
           用裸屏宽会先按 1:1 渲染一帧再放大，肉眼是一次「先小一下」的闪。
           取景框宽 = 屏宽 − 横屏左栏（与 applyInitialScale 同口径）——
           2026-12-10 修：原来用整块屏宽，横屏首帧比取景框宽出左栏那 46dp，
           第一帧右侧（淘宝聊天窗）被裁掉一条，等 applyK 跑完才回正。
           高永远 MATCH_PARENT —— 任何屏（手机/平板/折叠屏）都等于取景框高。 */
        int seedW = Math.round((getResources().getDisplayMetrics().widthPixels
                - (isPortrait() ? 0 : dp(RAIL_DP))) * zoomK);
        view.addView(web, new FrameLayout.LayoutParams(seedW,
                ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        body.addView(content, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
        root.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        nav = new NavBar(this, this::showTab, false);
        root.addView(nav);

        /* 外壳 FrameLayout：只为了在内容区上叠一条「加速横移条」，不改变原有布局层级 */
        FrameLayout shell = new FrameLayout(this);
        shell.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        thumb = buildThumb();
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tlp.bottomMargin = dp(BAR_DP + 8);
        thumb.setVisibility(View.GONE);
        shell.addView(thumb, tlp);

        setContentView(shell);
        applyInsets(root);

        applyOrientationUi();
        syncSystemBars();

        /* 从店铺管理页底栏直接跳进来的（订单 / 消息 / 设置）：进来就停在那张面板。
           底栏照旧常驻；点「店铺」仍然是 finish() 回列表（见 showTab）。 */
        int startTab = getIntent().getIntExtra("tab", NavBar.TAB_STORE);
        if (startTab > NavBar.TAB_STORE && startTab <= NavBar.TAB_SETTINGS) selectTab(startTab);

        // 取景框尺寸一变（首次布局 / 转屏 / 底栏显隐），立刻按当前倍数重摆
        view.addOnLayoutChangeListener((v, l, t, r, bo, ol, ot, or, ob) -> {
            if (r - l > 0 && bo - t > 0) v.post(() -> applyK(zoomK, 0f));
        });

        /* TTS 初始化要几百毫秒，放在这里先把引擎点起来，真来新单时就能立刻出声 */
        Voice.init(this);
        refreshBars();
    }

    @Override
    protected void onResume() {
        super.onResume();
        /* 告诉采集器「这家店此刻在前台」：它会跳过这家店，避免同一账号两个窗口同时请求。
           但只跳 3 轮，第 4 轮兜底采一次 —— 用户可能停在商品页/评价页，那页不拉订单接口。 */
        try { com.huanxi.waimaihub.next.core.Collector.setFrontAcc(accountId()); } catch (Throwable ignored) {}
        /* 兜底：全局方向在别处改过（比如在设置页切了），回前台时对齐一次 */
        Orientation.applyNow(this);
        /* 5.9.0 起不再让位：采集跑在常驻服务里，进店只是多一个窗口看页面。
           老版就是「一进店就把采集页停到空白页」，于是用户一操作、页面没在拉接口，
           那家店就彻底没人盯 —— 表现是亮屏操作时反而更容易漏报。 */
        /* 状态栏按方向决定显隐（竖屏常显、横屏隐藏），放在这里再喊一次才稳 */
        syncSystemBars();
        /* 同理：从后台回来方向可能已变，栏位和面板要按当前方向重排一次 */
        applyOrientationUi();
        ui.removeCallbacks(capTask);
        ui.postDelayed(capTask, 2500);
        /* 采集心跳：先给 15 秒让首页那几个接口自己跑完（hook 才有东西可记），
           之后每 60 秒把「最近一次抓到数据的请求」重放一次 —— 用户什么都不点，
           新单/新消息也进得来。原来完全被动，停在首页就一条都收不到。 */
        ui.removeCallbacks(hbTask);
        ui.postDelayed(hbTask, 15000);
        refreshBars();
        if (web != null && web.getUrl() == null) {
            applyInitialScale();
            /* 带 open 进来的（从汇总列表 / 详情点「跳转平台」）：直接打开目标页。
               原来先加载首页再等 5 秒跳 —— 用户点完要盯着首页发呆，
               而且横竖屏切换那一刻更容易把延迟任务算错。 */
            if (pendingOpen != null) {
                final String what = pendingOpen;
                pendingOpen = null;
                openTarget(what);
            } else {
                web.loadUrl(Platforms.HOME_URLS[Math.max(0, Math.min(2, account.platform))]);
            }
            pinNow();
        } else if (pendingOpen != null) {
            /* 网页已经起来了（比如刚从后台回来）：不再等，立刻跳 */
            final String what = pendingOpen;
            pendingOpen = null;
            ui.postDelayed(() -> openTarget(what), 200);
        }
    }

    // ==================== 验证弹层居中 + 锁定 ====================

    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * 验证弹层巡守：每 1.5 秒问一次页面「有没有滑块/安全验证弹层」。
     *
     * 取代原来的「页面内 transform 放大」（captchaFitJs）：那套要把弹层在页面里重新定位，
     * 和原生整页横滚互相抵消，真机上表现为弹层左边露一条、右边切一块。
     * 探针自带 DOM 脏标记，没变动时直接短路返回（{"hit":-2}），不做布局查询。
     */
    private final Runnable capTask = new Runnable() {
        @Override
        public void run() {
            try {
                if (web != null && account != null && tab == NavBar.TAB_STORE) {
                    evalCb(Probes.CAPTCHA_CENTER, StoreWebActivity.this::applyCaptchaCenter);
                }
            } catch (Throwable ignored) {}
            ui.postDelayed(this, captchaLocked ? 900 : 1500);
        }
    };

    /**
     * 探针结果处理：命中就锁定并把弹层摆到正中；确认消失才解锁；没变动就什么都不做。
     *
     * 横向比例不再用「WebView 宽 ÷ 页面排版宽」（那只在页面刚好铺满时才对）：
     * 这里用「整页内容宽 ÷ 页面排版宽」，内容宽 = 滚动上限 + 取景宽，
     * 与 scrollMax 同一套口径，缩放改到哪一档都成立。
     */
    private void applyCaptchaCenter(String raw) {
        if (web == null || view == null) return;
        org.json.JSONObject o;
        try {
            String s = raw == null ? "" : raw.trim();
            /* evaluateJavascript 把返回的字符串又包了一层引号并转义，先剥壳 */
            if (s.length() > 1 && s.charAt(0) == '"') {
                s = s.substring(1, s.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
            }
            if (!s.startsWith("{")) return;
            o = new org.json.JSONObject(s);
        } catch (Throwable t) {
            return;
        }
        int hit = o.optInt("hit", -1);
        if (hit == -2) return;                    // 页面没变动：保持现状，别拿它当「弹层没了」
        if (hit != 1 && hit != 2 && hit != 3) {
            if (captchaLocked) {
                captchaLocked = false;
                syncThumb();
                android.util.Log.d("wmcap", "unlock（验证界面已消失）");
            }
            return;
        }

        int cw = o.optInt("cw", 0);
        if (cw < 200) return;
        int max = view.scrollMax();
        if (max <= 0) return;                     // 整页本来就看得见，谈不上被裁
        int contentW = max + view.getWidth();
        float ratio = contentW / (float) cw;      // 物理 px / css px
        if (ratio < 0.15f || ratio > 10f) return;

        int wantX = Math.round(o.optInt("x", 0) * ratio - view.getWidth() / 2f);
        if (wantX < 0) wantX = 0;
        if (wantX > max) wantX = max;
        captchaWantX = wantX;

        if (!captchaLocked) {
            captchaLocked = true;
            syncThumb();                          // 顺带把底部横移条收起来，别挡着滑块
            /* 三种命中分开记，真机上「只居中了滑块、没管整页确认键」这类反馈一查日志就清楚 */
            String mode = hit == 1 ? "弹层"
                    : (hit == 2 ? "整页验证(内容块)" : "整页验证(页面中线)");
            android.util.Log.d("wmcap", "lock " + mode + " " + o.optInt("w") + "×" + o.optInt("h")
                    + " 中心css=" + o.optInt("x") + "/" + cw + " ratio=" + ratio
                    + " n=" + o.optInt("n"));
        }
        int now = view.getScrollX();
        if (Math.abs(now - wantX) <= 8) return;
        view.scrollTo(wantX, view.getScrollY());
        syncThumbPos(wantX, max);
        android.util.Log.d("wmcap", "居中 scrollX " + now + "→" + wantX + "（max " + max + "）");
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(capTask);
        /* 后台不做心跳：页面本来就不可见，白白耗电耗流量，而且 WebView 定时器会被系统限流 */
        ui.removeCallbacks(hbTask);
        /* 店里这一页退到后台：页面自己的心跳停掉（WebView 定时器会被限流，白耗电），
           但采集不会断 —— 常驻服务仍在按店铺轮转，这一家也在队列里。 */
    }

    /* 完全不可见才算「不在这家店了」：只是拉下通知栏/弹个对话框时 onStop 不会触发，
       onPause 却会 —— 用 onPause 清会让采集在一瞬间放开、白跑一轮。 */
    @Override
    protected void onStop() {
        super.onStop();
        try { com.huanxi.waimaihub.next.core.Collector.clearFrontAcc(accountId()); } catch (Throwable ignored) {}
    }

    @Override
    protected void onStart() {
        super.onStart();
        try { com.huanxi.waimaihub.next.core.Collector.setFrontAcc(accountId()); } catch (Throwable ignored) {}
    }

    // ==================== 方向与栏位显隐 ====================

    private void applyOrientationUi() {
        boolean portrait = isPortrait();
        nav.setVisibility(portrait ? View.VISIBLE : View.GONE);
        rail.setVisibility(portrait ? View.GONE : View.VISIBLE);
        /* 面板也各有一套竖版/横版布局：转屏一次整体转换，不是只转网页 */
        if (orderPane != null) orderPane.applyOrientation(!portrait);
        if (msgPane != null) msgPane.applyOrientation(!portrait);
        if (setPane != null) setPane.applyOrientation(!portrait);
        if (thumb != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) thumb.getLayoutParams();
            // 竖屏要抬到底栏上面；横屏底栏在左侧，贴底即可
            lp.bottomMargin = dp((portrait ? BAR_DP : 0) + 8);
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            thumb.setLayoutParams(lp);
        }
    }

    /**
     * 底部「快速横移条」：细胶囊外框 + 框内三段（见 ThumbBar）。
     *
     * 手感：手指在框内走完全程 = 页面走完整个可滚宽度。
     *  · 点某一段 → 直接跳该档（左=最左 / 中=一半 / 右=最右）
     *  · 按住横拖 → 连续移动，进度天然 clamp 在 0..1，拖不出框
     * 只在放大后可左右移动（scrollMax>0）时出现，不占内容高度。
     */
    private View buildThumb() {
        ThumbBar bar = new ThumbBar(this);
        bar.setOnMoveListener(p -> {
            if (view == null) return;
            int max = view.scrollMax();
            if (max <= 0) return;
            /* 往右拖 = 看右边（scrollX 变大），和滚动条手感一致 */
            view.scrollToPx(Math.round(p * max));
        });
        return bar;
    }

    private void openPage(String url) {
        if (web == null) return;
        applyInitialScale();
        web.loadUrl(url);
        if (view != null) view.scrollTo(0, 0);
        pinNow();
    }

    // ==================== 面板切换（底栏/左栏都调这里） ====================

    /**
     * 切面板。**唯一**的换页入口：不重建任何东西，只改可见性 + 高亮。
     *
     * 之所以这么写：之前四页是四个 Activity，每次跳转系统都做一次转场，
     * 底栏跟着整屏一起动，看着眼晕；而且每页各自 new 一个 NavBar，角标/宽度还会闪一下。
     * 现在底栏是壳的一部分，从头到尾同一份 View。
     */
    /**
     * 底栏 / 左栏的点击入口。
     *
     * 「店铺」这一格按用户口径**不是**切回这家店的网页，而是回**店铺管理列表**。
     * 回列表不再 finish() 本页（见 backToStores）—— 本页连同 WebView 留在任务栈里，
     * 下次点同一家店直接提回来，页面不重新加载。
     * 面板里的返回动作仍然回到当前店的网页（那是另一种「退一层」）。
     */
    private void showTab(int t) {
        if (t == NavBar.TAB_STORE) { backToStores(); return; }
        selectTab(t);
    }

    /**
     * 回店铺管理页（首页）。
     *
     * ⚠️ 这里**不能 finish()**：一 finish 本页就销毁，WebView 跟着没，下次进店整页重新下载。
     * 现在用 REORDER_TO_FRONT 把首页提到栈顶，本页退到它下面继续活着（onStop 而已）。
     * 真正退出 App 由首页那一层负责（见 StoresActivity.onBackPressed）。
     */
    private void backToStores() {
        StoresActivity.returnToStores(this);
    }

    /** 首页判断「这家店是否就是这个活着的进店页」。 */
    String accountId() { return account == null ? null : account.id; }

    /**
     * 首页点「去平台」时先把目标页记下，等本页真的回到前台再由 onResume 跳过去。
     * 不直接 loadUrl：本页此刻还在后台，后台加载会跟首页抢同一个账号的接口。
     */
    void requestOpen(String what) {
        pendingOpen = "order".equals(what) ? "order" : "msg";
        /* 面板上（订单/消息/设置）也要先退回网页那一层，否则跳了也看不见 */
        selectTab(NavBar.TAB_STORE);
    }

    /**
     * 首页点这家店（不是「去平台」）：不管上次停在哪个面板，都回到网页那一层 ——
     * 点店 = 看店，符合直觉；页面本身不动，只切可见性。
     */
    void showStorePage() {
        selectTab(NavBar.TAB_STORE);
    }

    /** 壳内切面板：唯一换页动作，只改可见性，不重建底栏。 */
    private void selectTab(int t) {
        if (t == tab) {
            /* 已经在这一页了：当作「刷新一下」，不闪 */
            if (t == NavBar.TAB_ORDERS && orderPane != null) orderPane.refresh();
            else if (t == NavBar.TAB_MSG && msgPane != null) msgPane.refresh();
            else if (t == NavBar.TAB_SETTINGS && setPane != null) setPane.refresh();
            return;
        }
        tab = t;

        if (view != null) view.setVisibility(t == NavBar.TAB_STORE ? View.VISIBLE : View.GONE);
        if (thumb != null && t != NavBar.TAB_STORE) thumb.setVisibility(View.GONE);

        if (t == NavBar.TAB_ORDERS) {
            if (orderPane == null) {
                orderPane = new OrderPane(this, this);
                orderPane.applyOrientation(!isPortrait());
                content.addView(orderPane.view(), new FrameLayout.LayoutParams(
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
                content.addView(msgPane.view(), new FrameLayout.LayoutParams(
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
                content.addView(setPane.view(), new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            setPane.view().setVisibility(View.VISIBLE);
            setPane.refresh();
        } else if (setPane != null) {
            setPane.view().setVisibility(View.GONE);
        }

        if (t == NavBar.TAB_STORE) {
            /* 回到店铺页：缩略条要按当前可滚宽度重新决定显不显示 */
            syncThumb();
            pinNow();
        }

        nav.setCurrent(t);
        rail.setCurrent(t);
        /* 看过订单/消息 → 角标清零，底栏立刻反映 */
        refreshBars();
        /* 切到订单/消息页时顺手补一次抓取：用户打开这一页就是想看最新的，
           等下一个 60 秒心跳太慢（尤其是刚发生的新消息）。 */
        if (t == NavBar.TAB_ORDERS || t == NavBar.TAB_MSG) {
            ui.postDelayed(() -> { try { beatOnce(); } catch (Throwable ignored) {} }, 600);
        }
    }

    /** 面板里标完已读喊一声：底栏角标立刻跟上（不再依赖换页动作）。 */
    @Override
    public void refreshBadges() {
        refreshBars();
    }

    /** 底栏 + 左栏的角标一起刷（两份 NavBar 共用同一份数据）。 */
    private void refreshBars() {
        if (nav != null) nav.refresh();
        if (rail != null) rail.refresh();
    }

    @Override
    public void showStore() {
        selectTab(NavBar.TAB_STORE);
    }

    /** 面板要「去平台」：切回店铺页并在 WebView 里打开平台订单/消息页。 */
    @Override
    public void openPlatform(String what) {
        selectTab(NavBar.TAB_STORE);
        openTarget(what);
    }

    /**
     * 「订单页 / 消息页」到底怎么到 —— 三个平台三条路，不能一刀切 loadUrl。
     *
     * 美团：两个页面都是独立 URL，直接加载就行（真机验证过）。
     *
     * 淘宝订单：独立 URL 可用。
     * 淘宝消息：im.ele.me 是「给后台当子页」设计的，独立打开会白屏（老版 4.1.2 踩过），
     *          必须在加载时补一套宿主应答（Probes.ELEME_HOST_EMU）。
     *
     * 京东订单：真实地址是 order.jddj.com/.../pick_assistant.html，但**顶层直接加载白屏**，
     *          只能先在 store.jddj.com 里，再用 location.href 跳过去。
     * 京东消息：没有独立页，客服面板长在后台首页（右下角浮窗），回首页就是回消息。
     */
    private void openTarget(String what) {
        if (account == null || web == null) return;
        final int p = Math.max(0, Math.min(2, account.platform));
        final boolean msg = "msg".equals(what);
        if (p == 2) { openJd(msg); return; }
        if (p == 1 && msg) { openElemeMsg(); return; }
        openPage(msg ? Platforms.MSG_URLS[p] : Platforms.ORDER_URLS[p]);
    }

    /** 京东：订单走「后台框架里的订单查询页」，消息回首页（客服面板在那儿）。 */
    private void openJd(final boolean msg) {
        if (msg) {
            openPage(Platforms.HOME_URLS[2]);
            return;
        }
        /* 2026-12-10 用户口径：订单「去平台处理」必须和「从店铺首页点进去」是同一个界面 ——
           带左侧菜单的后台框架页。以前跳 JD_ORDER_DEEP（order.jddj.com 的拣货小助手单页），
           那一页没有左菜单，用户看到的就是「没有左侧类目」。
           采集用的还是 DEEP（探针要 order.jddj.com 同源），两边不混。 */
        openPage(Platforms.JD_ORDER_QUERY);
    }

    /** 京东订单跳转兜底：已停用（前台改走 store.jddj.com 的框架订单页，不再跳 order 单页）。 */

    /** 淘宝消息：带 cacheKey 打开独立页，并补一套「宿主应答」把面板顶出来。 */
    private void openElemeMsg() {
        String url = Platforms.MSG_URLS[1];
        /* wxck 是**渲染的开关**，不是可选优化：没有它面板永远「加载中...」。
           宿主嗅探到的那个最好（能复用已缓存的登录 token），没嗅到就用一店一个的稳定键兜底 ——
           实测任意非空值都能自举（SDK 会自己走 getLoginToken）。 */
        String ck = (elemeWxck != null && !elemeWxck.isEmpty())
                ? elemeWxck : com.huanxi.waimaihub.next.core.Collector.wxckOf(account.id);
        url = url + (url.contains("?") ? "&" : "?") + "wxck=" + ck;
        openPage(url);
        /* onPageFinished 里还会再注入一次；这里先补几脚，覆盖「页面脚本比回调更早跑完」的情况 */
        for (int t : new int[]{300, 1300, 3000, 6000}) {
            ui.postDelayed(() -> {
                if (web == null) return;
                try { web.evaluateJavascript(Probes.ELEME_HOST_EMU, null); } catch (Exception ignored) {}
            }, t);
        }
    }

    /** 汇总列表里点了另一家店的单/会话：另起一个那家店的壳，直接把对应平台页打开。 */
    @Override
    public void openPlatformOf(String accountId, String what) {
        if (accountId == null || accountId.isEmpty() || accountId.equals(account.id)) {
            openPlatform(what);
            return;
        }
        Intent it = new Intent(this, StoreWebActivity.class);
        it.putExtra("accountId", accountId);
        it.putExtra("open", "order".equals(what) ? "order" : "msg");
        startActivity(it);
        /* 一次只保活一个进店页：换到别家店就结束自己，别在任务栈里压着两个 WebView */
        finish();
    }

    @Override
    public void testVoice() {
        if (account == null) return;
        String plat = Platforms.NAMES[account.platform];
        Voice.speak(this, plat + "，新订单1单，请及时处理");
        toast(Voice.platformAudioActive(this)
                ? "已发出（页面正在出声，真提醒时会跳过 TTS）" : "已发出测试语音");
    }

    /* ==================== 自检（三个独立入口） ====================
       拆开的原因：三种提醒链路不同，合在一起三条会同时触发、互相盖住，看不出哪条出了问题。
       订单验「待接单」角标与订单播报；退货验售后标识 + 退货播报；消息验会话未读 + 消息播报。
       三种类型互不去重，可以 1 秒内连点三个，验证连续播报不打断。
       同一按钮连点第二次会 15 秒内被去重吞掉，要重测请等 20 秒。 */

    @Override
    public void selfTestOrder() {
        if (account == null) return;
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
        db.upsertOrder(account.id, o, Platforms.NAMES[account.platform], account.name, true);

        refreshBars();
        alertNew("order", java.util.Collections.singletonList(o.no));
        toast("已造 1 条新订单，20 秒后自动清理");
        armPurge();
    }

    @Override
    public void selfTestRefund() {
        if (account == null) return;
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
        db.upsertOrder(account.id, r, Platforms.NAMES[account.platform], account.name, true);

        refreshBars();
        alertNew("refund", java.util.Collections.singletonList(r.no));
        toast("已造 1 笔退货申请，20 秒后自动清理");
        armPurge();
    }

    @Override
    public void selfTestMsg() {
        if (account == null) return;
        Chat c = new Chat();
        c.from = "自检顾客 0000";
        c.preview = "自检用测试消息";
        c.ts = System.currentTimeMillis();
        c.test = true;
        db.upsertChat(account.id, c, account.name, true);

        refreshBars();
        alertNew("msg", java.util.Collections.singletonList(c.from + "|" + c.ts + "|" + (c.preview == null ? "" : c.preview).hashCode()));
        toast("已造 1 条新消息，20 秒后自动清理");
        armPurge();
    }

    /** 清理走 Db 的静态队列：从店里退回首页、页面被回收都照清；进程被杀没赶上，下次启动兜底扫一遍 */
    private void armPurge() {
        db.purgeSelfTestLater(20000, () -> {
            refreshBars();
            toast("自检数据已清理");
        });
    }

    @Override
    public Db db() {
        return db;
    }

    @Override
    public AccountStore.Account account() {
        return account;
    }

    /**
     * 新单/新消息提醒（前台探针这条线）。
     *
     * 指纹必须和常驻采集用**同一套**（订单号 / 会话+时间+正文），否则两个采集源
     * 各报一遍 —— Alerts 里的去重表就是靠这个键跨源识别的。
     *
     * 平台语音优先：先等一小会儿，看音乐流是不是平台自己在响（它播报时有声音，我们就闭嘴）；
     * 没响才由应用 TTS 补一句。首轮采集（历史数据）一律不播 —— 否则一进店就被念一串。
     */
    private void alertNew(String kind, java.util.List<String> fps) {
        if (fps == null || fps.isEmpty() || account == null) return;
        final String plat = Platforms.NAMES[account.platform];
        /* 文案与「先通知再语音」的规则统一收在 Alerts 里：
           前台（这里）让路给平台自己的播报，后台采集器则强制出声，两处同一套口径。
           店名一起传下去：提醒要说得清是哪家店（12 家店时只说平台等于没说）。 */
        if ("order".equals(kind)) {
            Alerts.fireOrders(this, account.id, plat, account.name, fps);
        } else if ("refund".equals(kind)) {
            Alerts.fireRefunds(this, account.id, plat, account.name, fps);
        } else {
            Alerts.fireChats(this, account.id, plat, account.name, fps);
        }
    }

    // ==================== 取景：唯一旋钮是「物理宽」 ====================

    private float clampK(float k) {
        if (k < K_MIN) k = K_MIN;
        if (k > K_MAX) k = K_MAX;
        return k;
    }

    /**
     * 落地缩放：物理宽 = 取景框宽 × k，物理高 = 取景框高（MATCH_PARENT）。
     *
     * 5.0.33 起这里只剩「改宽 + 摆好滚动位置」两件事：
     * 不再 post/postDelayed 双发，不再 web.scrollTo(0,0)（那会打断页面自身滚动与惯性）。
     *
     * @param anchorX 缩放锚点（框内横坐标），该点内容位置不变
     */
    private void applyK(float k, float anchorX) {
        if (web == null || view == null) return;
        int vw = view.getWidth();
        if (vw <= 0) return;
        k = clampK(k);
        int w = Math.round(vw * k);

        ViewGroup.LayoutParams lp = web.getLayoutParams();
        boolean sizeSame = (lp.width == w);
        boolean kSame = Math.abs(k - zoomK) < 0.001f;

        if (sizeSame && kSame) {
            zoomK = k;
            curW = w;
            syncThumb();
            return;
        }

        int oldSx = view.getScrollX();
        float k0 = zoomK > 0 ? zoomK : k;

        lp.width = w;
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        web.setLayoutParams(lp);

        zoomK = k;
        curW = w;

        float ratio = k / k0;
        int want = Math.round((oldSx + anchorX) * ratio - anchorX);
        /* 上限统一走 scrollMax()：它会把「页面真实内容宽」也算进去，
           避免这里按物理宽算出一个比页面还大的位置 → 右侧拖出白边。 */
        int max = Math.max(0, view.scrollMax());
        if (want < 0) want = 0;
        if (want > max) want = max;
        view.scrollTo(want, 0);

        /* viewport 的 initial-scale 必须和物理宽同源：排版宽恒等于设计宽 → 不白、不裁、不重排 */
        evalCb(vpJs(), this::onVpResult);
        syncThumb();
        android.util.Log.d("wmfit", "applyK k=" + k + " vw=" + vw + " w=" + w + " sx=" + want);
    }

    /** 当前应有的页面比例 s = 物理宽 ÷ (设计宽 × density)。改宽和改 meta 都用它，绝不分叉。 */
    private float vpScale() {
        int w = (view != null && view.getWidth() > 0)
                ? view.getWidth() : getResources().getDisplayMetrics().widthPixels;
        float d = getResources().getDisplayMetrics().density;
        return Math.max(0.05f, w * zoomK / (designW() * d));
    }

    private String vpJs() {
        return Probes.vpFixJs(designW(), vpScale(), zoomK);
    }

    /** 注入 viewport 后把「页面真实排版宽(css)」记下来 —— 拖动上限要用它，绝不能拖出白边 */
    private void onVpResult(String v) {
        android.util.Log.d("wmfit", "vpResult=" + v);
        try {
            String s = v == null ? "" : v.replace("\"", "");
            int i = s.indexOf('/');
            if (i > 0) {
                int w = Integer.parseInt(s.substring(i + 1).trim());
                if (w > 100) pageCssW = w;
            }
        } catch (Exception ignored) {}
        syncThumb();
    }

    /** 能左右移动时才显示那条加速横移条，并让滑块停在「当前实际位置」上 */
    private void syncThumb() {
        if (thumb == null || view == null) return;
        int max = view.scrollMax();
        /* 只在店铺页且真能左右移动时出现；其它面板上盖着一条滑块很奇怪。
           验证弹层锁定期间也收起来：那时画面必须钉在弹层正中，横移条只会误触。 */
        thumb.setVisibility(tab == NavBar.TAB_STORE && max > 0 && !captchaLocked
                ? View.VISIBLE : View.GONE);
        syncThumbPos(view.getScrollX(), max);
    }

    private void syncThumbPos(int sx, int max) {
        if (!(thumb instanceof ThumbBar)) return;
        ((ThumbBar) thumb).setProgressSilently(max > 0 ? sx / (float) max : 0f);
    }

    /**
     * 钉死初始缩放：s = 取景框内宽(dp) × k ÷ 1200。
     *
     * 不改写 meta 时，Chromium 有时在「站点自己的 device-width」阶段就把比例定死（s=1），
     * 之后改 meta 只改排版宽、不改比例 → 右侧裁 40%。钉了之后排版宽 = 物理宽 ÷ s = 1200，
     * 与比例同源，怎么调都不裁。
     */
    private void applyInitialScale() {
        if (web == null) return;
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            /* 取景框的实测宽最准 —— 它已经扣掉了横屏左栏与挖孔 inset（root 的 padding）；
               view 还没布局时才退回「屏宽 − 左栏」估算，绝不直接拿整块屏宽。 */
            int vwPx = (view != null && view.getWidth() > 0)
                    ? view.getWidth()
                    : (dm.widthPixels - (isPortrait() ? 0 : dp(RAIL_DP)));
            float availW = vwPx / dm.density;
            float s = availW * zoomK / designW();
            int pct = Math.max(20, Math.min(300, Math.round(s * 100)));
            web.setInitialScale(pct);
            android.util.Log.d("wmfit", "initScale pct=" + pct + " availW=" + availW
                    + " k=" + zoomK + " designW=" + designW());
        } catch (Exception ignored) {}
    }

    /**
     * 本平台站点设计宽（美团/淘宝/京东基线均 1200）。
     *
     * ⚠️ 淘宝闪购横屏是**按高度算**的例外（2026-12-10 真机 CDP 实测）：
     *   横屏物理高只有 1080px，按 1200 的设计宽反推，css 视口高 = 1080/(s×3) = 600。
     *   而淘宝的 IM 面板是一个 700px 高的 fixed 浮层（SECTION top 被算成 -119.667px），
     *   视口矮了 100px，它只能把面板往上顶 → 聊天框顶部被切一刀。
     *   把设计宽改成「物理宽 × 700 ÷ 物理高」（本机 ≈ 1400），css 视口高就正好 700，
     *   实测 SECTION top 从 -119.7 回到 -19.7，面板基本归位。
     *   只动淘宝、只动横屏：美团的最右是黄条，京东没有这个浮层，都不碰。
     */
    private int designW() {
        int base = Platforms.DESIGN_W[Math.max(0, Math.min(2, account.platform))];
        if (account.platform == 1 && !isPortrait()) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int vw = (view != null && view.getWidth() > 0) ? view.getWidth()
                    : Math.max(1, dm.widthPixels - dp(RAIL_DP));
            int vh = (view != null && view.getHeight() > 0) ? view.getHeight()
                    : dm.heightPixels;
            if (vw > 0 && vh > 0) {
                int w = Math.round(vw * 700f / vh);
                return Math.max(base, Math.min(2400, w));
            }
        }
        return base;
    }

    // ==================== 手势容器 ====================

    private class ZoomFrame extends FrameLayout {
        /** 双指阶段 */
        private boolean zooming = false;
        private float baseK = 1f;        // 捏合开始时的 k
        private float baseDist = 1f;     // 捏合开始时两指间距
        private float lastK = 1f;        // 最近一次算出的目标 k（抬手用）
        /** 捏合起点在「内容坐标」里的位置 = 开始时的 scrollX + 双指中点 x，全程不变 */
        private float anchorLocal = 0f;
        private float lastMidX = 0f;

        /** 单指横向平移：panLocked 之后整段手势由我们平移整页，不再交给页面 */
        private boolean panLocked = false;
        /** 整页已到边界、剩余手势已交还页面内部滚动 */
        private boolean handedOff = false;
        private float panDownX = 0f, panDownY = 0f, panLastX = 0f;
        private final float d;

        ZoomFrame(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
        }

        /** 页面被我们自己或页面自身挪动时，把滑块同步到真实位置（拖动中由滑块自己说了算） */
        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            syncThumbPos(l, scrollMax());
        }

        /**
         * 全部手势在**事件第一站**判定，不靠 onInterceptTouchEvent（WebView 会 disallow 掉）。
         *
         * ⛔ 铁律：手指在屏幕上动的时候，一次都不许改宽。
         *    改一次物理宽 = 整页重排 + 重新栅格化，这页面一次 100ms 以上；
         *    捏合时每帧来一发，主线程立刻排满 —— 就是「抖 + 卡死 + 什么都划不动」。
         *    所以：手在动 → 只做 GPU 缩放预览（零重排）；抬手 → 才真改一次宽。
         */
        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            int act = ev.getActionMasked();
            int n = ev.getPointerCount();

            if (act == MotionEvent.ACTION_DOWN) {
                zooming = false;
                panLocked = false;
                panDownX = ev.getX();
                panDownY = ev.getY();
                panLastX = panDownX;
                return super.dispatchTouchEvent(ev);
            }

            if (act == MotionEvent.ACTION_POINTER_DOWN && n >= 2) {
                /* 验证弹层锁定期间不许捏合：画面必须钉在弹层正中，缩放会把滑块坐标全打乱 */
                if (captchaLocked) return super.dispatchTouchEvent(ev);
                if (!zooming) {
                    killChild(ev);
                    beginPinch(ev);
                }
                return true;
            }

            if (zooming) {
                handlePinch(ev);
                return true;
            }

            /* 单指：
               竖向 / 点按 / 斜着滚 → 全部交给页面（上下滚动、点链接、输入框都不受影响）；
               明显横向 → 我们接管，整页连续平移（手指走多远页面就走多远，能从最左一拖到底）。

               2026-12-08 第二次修正：整页拖到 0 / max 之后，如果手指还在往同方向拖，
               说明用户想看的是「页面内部 iframe 那 368css 的溢出部分」——
               这时补一个伪造 DOWN 交给 WebView，让页面自己接着滚，两个方向都能到底。 */
            /* ⛔ 验证弹层期间绝不接管横向：用户此刻是在拖滑块，整页被我们横移 = 滑块永远拖不动。
               此时所有单指手势原样交给页面（滑块、刷新、点按全部照常）。 */
            if (n == 1 && !panLocked && !captchaLocked && (act == MotionEvent.ACTION_MOVE)) {
                float dx = ev.getX() - panDownX;
                float dy = ev.getY() - panDownY;
                if (Math.abs(dx) > PAN_SLOP_DP * d && Math.abs(dx) > Math.abs(dy) * 1.15f
                        && scrollMax() > 0) {
                    panLocked = true;
                    handedOff = false;
                    panLastX = ev.getX();
                    killChild(ev);
                    android.util.Log.d("wmgest", "pan start dx=" + Math.round(dx));
                }
            }
            if (panLocked) {
                if (act == MotionEvent.ACTION_MOVE) {
                    float dlt = ev.getX() - panLastX;
                    panLastX = ev.getX();
                    int sx = getScrollX(), max = scrollMax();
                    boolean atEdge = (sx <= 0 && dlt > 0) || (sx >= max && dlt < 0);
                    if (atEdge || handedOff) {
                        if (!handedOff) {
                            handedOff = true;
                            fakeDown(ev);
                            android.util.Log.d("wmgest", "pan edge→page sx=" + sx + " max=" + max);
                        }
                        /* 边界外的一切位移交给页面内部滚动，不再动整页 */
                        return super.dispatchTouchEvent(ev);
                    }
                    scrollToPx(sx - Math.round(dlt));
                    return true;
                }
                if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    boolean handed = handedOff;
                    panLocked = false;
                    handedOff = false;
                    android.util.Log.d("wmgest", "pan end sx=" + getScrollX()
                            + " max=" + scrollMax() + " handed=" + handed);
                    if (handed) return super.dispatchTouchEvent(ev);
                    return true;
                }
            }

            return super.dispatchTouchEvent(ev);
        }

        /** 到整页边界后，给 WebView 补一个「新手势起点」，让页面自己接着滚内部 */
        private void fakeDown(MotionEvent ev) {
            try {
                MotionEvent down = MotionEvent.obtain(ev.getDownTime(), ev.getEventTime(),
                        MotionEvent.ACTION_DOWN, ev.getX(), ev.getY(), 0);
                super.dispatchTouchEvent(down);
                down.recycle();
            } catch (Throwable ignored) {}
        }

        /** 给页面补一记 CANCEL：我们接管后，页面不会卡在「按下未抬起」 */
        private void killChild(MotionEvent ev) {
            MotionEvent cancel = MotionEvent.obtain(ev);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            try { super.dispatchTouchEvent(cancel); } catch (Throwable ignored) {}
            cancel.recycle();
        }

        // ---------- 双指：只做预览，不重排 ----------

        private void beginPinch(MotionEvent ev) {
            zooming = true;
            baseK = zoomK;
            lastK = zoomK;
            baseDist = Math.max(1f, dist(ev));
            float mx = midX(ev), my = midY(ev);
            anchorLocal = getScrollX() + mx;
            lastMidX = mx;
            /* 缩放支点 = 双指中点，用「内容坐标」表达，之后怎么滚都锁得住 */
            web.setPivotX(anchorLocal);
            web.setPivotY(my);
            web.setScaleX(1f);
            web.setScaleY(1f);
            android.util.Log.d("wmgest", "pinch start k=" + baseK
                    + " d=" + Math.round(baseDist) + " sx=" + getScrollX());
        }

        private void handlePinch(MotionEvent ev) {
            int act = ev.getActionMasked();
            int n = ev.getPointerCount();

            if (act == MotionEvent.ACTION_MOVE && n >= 2) {
                float d = dist(ev);
                if (d < 1f) return;
                float k = clampK(baseK * (d / baseDist));
                lastK = k;
                float s = k / baseK;
                /* 只有这两行：GPU 缩放，不碰布局 → 不可能抖 */
                web.setScaleX(s);
                web.setScaleY(s);
                /* 双指整体横移 → 容器跟着走，捏合点始终在手指底下 */
                float mx = midX(ev);
                lastMidX = mx;
                previewScroll(Math.round(anchorLocal - mx), s);
                return;
            }
            if (act == MotionEvent.ACTION_POINTER_UP) {
                lastMidX = otherX(ev);
                return;
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                float k = clampK(lastK);
                float anchor = lastMidX;
                zooming = false;
                /* 抬手这一下才真改宽：先撤预览变换，同一条消息里改宽 → 下一帧就是清晰的新尺寸 */
                web.setScaleX(1f);
                web.setScaleY(1f);
                applyK(k, anchor);
                android.util.Log.d("wmgest", "pinch end k=" + k + " sx=" + getScrollX());
            }
        }

        /**
         * 预览期滚动：内容暂时按 s 倍绘制，可滚区间也跟着 s 走 ——
         * 捏合放大时能立刻看到右侧内容，不必等抬手重排。
         */
        private void previewScroll(int want, float s) {
            int contentW = Math.round((curW > 0 ? curW : getWidth()) * s);
            int max = Math.max(0, contentW - getWidth());
            if (want < 0) want = 0;
            if (want > max) want = max;
            if (want != getScrollX()) scrollTo(want, 0);
        }

        private float otherX(MotionEvent e) {
            int skip = e.getActionIndex();
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (i != skip) return e.getX(i);
            }
            return e.getX();
        }

        /** 可左右拖动的距离：以「页面真实内容宽」为准，取它和 WebView 宽的较小值 */
        private int scrollMax() {
            int w = curW > 0 ? curW : (web != null ? web.getWidth() : 0);
            if (pageCssW > 0) {
                int pw = Math.round(pageCssW * vpScale() * getResources().getDisplayMetrics().density);
                if (pw > 100 && pw < w) w = pw;
            }
            return Math.max(0, w - getWidth());
        }

        private void scrollToPx(int want) {
            int max = scrollMax();
            if (want < 0) want = 0;
            if (want > max) want = max;
            if (want != getScrollX()) scrollTo(want, 0);
        }

        private float dist(MotionEvent e) {
            if (e.getPointerCount() < 2) return 0;
            float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
            return (float) Math.sqrt(dx * dx + dy * dy);
        }

        private float midX(MotionEvent e) {
            if (e.getPointerCount() < 2) return e.getX();
            return (e.getX(0) + e.getX(1)) / 2f;
        }

        private float midY(MotionEvent e) {
            if (e.getPointerCount() < 2) return e.getY();
            return (e.getY(0) + e.getY(1)) / 2f;
        }
    }

    // ==================== 顶部锁死 ====================

    private void pinNow() {
        if (web == null) return;
        try { web.scrollTo(0, 0); } catch (Exception ignored) {}
        eval(Probes.SCROLL_TOP);
        for (int t : new int[]{160, 600, 1500}) {
            web.postDelayed(() -> {
                if (web == null) return;
                try { web.scrollTo(0, 0); } catch (Exception ignored) {}
                eval(Probes.SCROLL_TOP);
            }, t);
        }
    }

    // ==================== WebView 配置 ====================

    /** 选图结果：无论成功、取消还是异常，都必须给回调一个明确结果。 */
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE) {
            ValueCallback<Uri[]> cb = filePickCb;
            filePickCb = null;
            if (cb == null) return;
            Uri[] out = null;
            try {
                if (res == RESULT_OK && data != null) {
                    out = WebChromeClient.FileChooserParams.parseResult(res, data);
                }
            } catch (Throwable ignored) {}
            try { cb.onReceiveValue(out); } catch (Throwable ignored) {}
            return;
        }
        super.onActivityResult(req, res, data);
    }

    /**
     * 把页面的 accept 列表翻成一个 Android MIME：
     * 三种写法都要认 —— `image/*`（通配）、`image/jpeg`（具体）、`.png,.jpg`（后缀，
     * Android 不认后缀写法，粗判成 image/*，传图场景足够）。
     */
    private static String acceptOf(WebChromeClient.FileChooserParams p) {
        if (p == null) return "*/*";
        String[] accept = p.getAcceptTypes();
        if (accept == null) return "*/*";
        for (String a : accept) {
            if (a == null) continue;
            String t = a.trim();
            if (t.isEmpty() || "*/*".equals(t)) continue;
            if (t.contains("/")) return t;
            return "image/*";
        }
        return "*/*";
    }


    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void setupWeb() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setUserAgentString(DESKTOP_UA);

        /* 支点：overview 让浏览器把「页面排版宽」缩放到适配 WebView 物理宽。
           物理宽 ×k → 比例 ×k，而排版宽由站点自己的 meta 钉死，不碰它，所以不会错位。 */
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setLayoutAlgorithm(WebSettings.LayoutAlgorithm.NORMAL);

        /* 关掉 Chromium 自带捏合：它只改 visualViewport 不重排，会和尺寸缩放抢同一帧 */
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);

        /* 图片这条链（2026-12-09）：整页图片全破、文字正常，最典型的就是
           https 页面里引了 http 图 → 混合内容被 Chromium 拦掉。这里三个开关一次给全：
           允许混合内容、放行图片、别拦网络图。少一个都可能继续破图。 */
        try { s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); } catch (Throwable ignored) {}
        s.setLoadsImagesAutomatically(true);
        s.setBlockNetworkImage(false);

        s.setMinimumFontSize(0);
        s.setMinimumLogicalFontSize(0);
        s.setTextZoom(100);
        s.setMediaPlaybackRequiresUserGesture(false);
        try { s.setCacheMode(WebSettings.LOAD_DEFAULT); } catch (Exception ignored) {}

        /* 绑了独立 profile 的 WebView，必须用它自己那份 CookieManager。
           用 CookieManager.getInstance()（进程默认那份）等于没隔离 —— 还是同一个登录态。 */
        CookieManager cm = com.huanxi.waimaihub.next.core.Profiles.cookies(web);
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.setWebChromeClient(new WebChromeClient() {
            /**
             * 图片为什么破，控制台里其实写得清清楚楚（Mixed Content / CSP / 403）。
             * 只把有用的那几条转进 logcat（tag wmweb），刷屏的普通日志不管。
             */
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                try {
                    String msg = m == null ? null : m.message();
                    if (msg == null || msg.isEmpty()) return true;
                    String low = msg.toLowerCase(java.util.Locale.ROOT);
                    if (msg.contains("WMIMG") || low.contains("mixed content") || low.contains("content security")
                            || low.contains("refused") || low.contains("blocked") || low.contains("err_")) {
                        android.util.Log.w("wmweb", msg + "  @" + m.sourceId() + ":" + m.lineNumber());
                    }
                } catch (Throwable ignored) {}
                return true;
            }

            /* 平台偶尔弹 alert 挡流程；这里一律当作「知道了」，不弹系统框 */
            @Override
            public boolean onJsAlert(WebView v, String url, String message, android.webkit.JsResult r) {
                if (r != null) r.cancel();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView v, String url, String message, android.webkit.JsResult r) {
                if (r != null) r.cancel();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView v, String url, String message, String def,
                                      android.webkit.JsPromptResult r) {
                if (r != null) r.cancel();
                return true;
            }

            /**
             * 网页点「上传图片」时，Chromium 把选择文件的活交给宿主 App。
             * 不实现 = 点击被静默丢弃（淘宝闪购的 LOGO / 店铺照片就卡在这）。
             */
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                /* 上一次没结的回调必须先结掉：Chromium 认为「上一个选择器还开着」，
                   会把后来所有的点击都排队丢掉。这是这个 API 最经典的坑。 */
                if (filePickCb != null) {
                    try { filePickCb.onReceiveValue(null); } catch (Throwable ignored) {}
                    filePickCb = null;
                }
                if (cb == null) return false;
                filePickCb = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(acceptOf(params));
                    if (params != null
                            && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    startActivityForResult(Intent.createChooser(i, "选择图片"), REQ_FILE);
                    return true;
                } catch (Throwable t) {
                    /* 起不来就立刻回 null 并交回系统默认，绝不留下悬挂回调 */
                    filePickCb = null;
                    try { cb.onReceiveValue(null); } catch (Throwable ignored) {}
                    android.util.Log.w("wmweb", "选图失败：" + t);
                    return false;
                }
            }
        });

        web.addJavascriptInterface(new JsBridge(), "Waimai");
        web.setOnLongClickListener(v -> true);
        web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) {
                applyInitialScale();
                /* 新页面 = 新一次机会（这一页若是登录页，加载完再对一次中央） */
                loginCentered = false;
                /* 换了页面就等于旧弹层不在了：先解锁；这一页真弹了验证，由 capTask 重新认出来 */
                captchaLocked = false;
                /* 这里就要挂 Hook：IM 页的会话列表接口在页面脚本一跑就发出去，
                   等 onPageFinished 再注入就永远慢一拍（美团内信 chatlist 只请求一次）。 */
                injectHook(v);
                try { v.evaluateJavascript(Probes.IMG_FIX, null); } catch (Exception ignored) {}
                try { v.evaluateJavascript(vpJs(), vp -> onVpResult(vp)); } catch (Exception ignored) {}
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                injectHook(v);
                /* 登录态校正（2026-12-11）：用户刚在这一页登录成功时，这里是**唯一**
                   能发现「已经登好了」的地方 —— 登录失效的店根本不建常驻采集页，
                   所以常驻侧永远看不到业务页，标记就一直挂着（表头一直显示未登录）。 */
                try { Collector.checkAuthUrl(account.id, account.platform, url); } catch (Throwable ignored) {}
                /* 图片通常比页面晚到：加载完再补一次，把「早就挂掉」的那批也升级重试 */
                try { v.evaluateJavascript(Probes.IMG_FIX, null); } catch (Exception ignored) {}
                try { v.evaluateJavascript(vpJs(), vp -> onVpResult(vp)); } catch (Exception ignored) {}
                try { v.scrollTo(0, 0); } catch (Exception ignored) {}
                pinNow();
                applyK(zoomK, 0f);
                /* 转屏引发的重建，落定后再补一刀竖向归零（见 justRotated 说明） */
                if (justRotated) {
                    try { v.evaluateJavascript(Probes.Y_RESET, null); } catch (Exception ignored) {}
                }
                /* 淘宝横屏：把跨域 IM 面板加宽到它内部排版宽（614 装 738 会裁掉右侧） */
                if (account.platform == 1) {
                    try { v.evaluateJavascript(Probes.ELEME_IM_FIT, null); } catch (Exception ignored) {}
                }
                for (int t : new int[]{700, 2200}) {
                    v.postDelayed(() -> {
                        try { v.evaluateJavascript(vpJs(), vp -> onVpResult(vp)); } catch (Exception ignored) {}
                    }, t);
                }
                if (pendingJd && url != null && url.contains("order.jddj.com")) {
                    pendingJd = false;
                    runProbe(Probes.jdProbe(7), 2500);
                }
                /* 京东订单：以前这里会把后台首页偷偷跳去 order.jddj.com 的拣货小助手单页，
                   结果用户从「去平台处理」进来后就没有左侧菜单了。现在前台直接打开
                   store.jddj.com 框架里的订单查询页（见 openJd），这里不再做二次跳转。 */
                /* 淘宝消息独立页：补宿主应答（见 Probes.ELEME_HOST_EMU）。
                   页面自己的 SDK 可能在 finished 之前就发了 get.cards，所以立刻注入 + 再补两次。 */
                if (url != null && url.contains("im.ele.me")) {
                    v.evaluateJavascript(Probes.ELEME_HOST_EMU, null);
                    v.postDelayed(() -> {
                        try { v.evaluateJavascript(Probes.ELEME_HOST_EMU, null); } catch (Exception ignored) {}
                    }, 1500);
                    v.postDelayed(() -> {
                        try {
                            v.evaluateJavascript(Probes.ELEME_HOST_EMU, null);
                            eval(Probes.SCROLL_TOP);
                        } catch (Exception ignored) {}
                    }, 4000);
                }
                /* 淘宝后台首页：顺手记一下 IM 的 cacheKey，下次打消息页起得更快 */
                if (url != null && url.contains("nr.ele.me")) {
                    v.evaluateJavascript(Probes.ELEME_WXCK_SNIFF, null);
                }
                /* 诊断（临时）：淘宝店页面加载完打一次序号探针，拿真实的序号字段名 */
                if (account != null && account.platform == 1 && !elSeqProbed && url != null
                        && url.contains("ele.me")) {
                    elSeqProbed = true;
                    runProbe(Probes.EL_SEQ_PROBE, 6000);
                }
                /* 首登落点：登录表单滚到屏幕正中（见 centerLoginForm） */
                centerLoginForm(url);
                /* 验证页往往一打开就是弹层：加载完补两次判位，不等巡守（1.5s）慢一拍 */
                for (int t : new int[]{600, 1800}) {
                    v.postDelayed(() -> evalCb(Probes.CAPTCHA_CENTER,
                            StoreWebActivity.this::applyCaptchaCenter), t);
                }
            }
        });
        web.setBackgroundColor(Color.WHITE);
    }

    private void injectHook(WebView v) {
        try { v.evaluateJavascript(Hook.INSTALL, null); } catch (Exception ignored) {}
    }

    // ==================== 登录页自动对准中央 ====================

    /**
     * 首次登录落在登录页上时，把登录表单滚到屏幕正中。
     *
     * 为什么需要：竖屏默认取景 2.94 倍（后台要看「左侧菜单全宽 + 单列待办」），
     * 登录页没有侧栏 —— 品牌图占左边、表单在页面中央，一进来屏幕上只有品牌图，
     * 登录框整个在右缘之外（京东实测：表单中心 css x=600/1200，屏幕只显示 0~408）。
     *
     * 做法：页面探针**只读**表单包围盒中心（css），原生侧按「WebView 物理宽 ÷ 排版宽」
     * 换成物理像素，把外层横向滚动摆到「表单中心 = 取景框中心」。
     * 不改缩放、不改 meta、不动页面样式 —— 只是把画面横移过去。
     *
     * 只做一次、只在店铺页、只在探针真认出登录表单时做：
     * 已登录的后台页没有账号/密码输入框 → hit=0 → 一律不动。
     */
    private void centerLoginForm(String url) {
        if (loginCentered || web == null || account == null) return;
        final String u = url == null ? "" : url.toLowerCase(java.util.Locale.ROOT);
        /* URL 命中只是加分项、不是门槛：几家平台的登录页有的藏在 index 里、有的走 SPA 路由，
           真正的判据是「页面里真有账号/密码输入框」，交给探针。
           三个时点各试一次：表单常常比 onPageFinished 晚渲染（异步组件/骨架屏）。 */
        final boolean urlHit = u.contains("login") || u.contains("passport")
                || u.contains("signin") || u.contains("sign_in") || u.contains("sso");
        for (int d : new int[]{900, 2600, 5200}) {
            web.postDelayed(() -> {
                if (loginCentered || web == null || tab != NavBar.TAB_STORE) return;
                evalCb(Probes.LOGIN_CENTER, r -> applyLoginCenter(r, urlHit));
            }, d);
        }
    }

    /** 解析探针结果并滚动。坐标口径见 {@link Probes#LOGIN_CENTER}。 */
    private void applyLoginCenter(String raw, boolean urlHit) {
        if (loginCentered || raw == null || web == null || view == null) return;
        try {
            String s = raw.trim();
            /* evaluateJavascript 会把返回的字符串再包一层引号并转义，先剥壳 */
            if (s.length() > 1 && s.charAt(0) == '"') {
                s = s.substring(1, s.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
            }
            if (!s.startsWith("{")) return;
            org.json.JSONObject o = new org.json.JSONObject(s);
            if (o.optInt("hit", 0) != 1) return;

            int cw = o.optInt("cw", 0), ch = o.optInt("ch", 0);
            int fw = o.optInt("w", 0), fh = o.optInt("h", 0);
            /* 太小、或几乎铺满整页的，都不是「登录框」：不碰。
               登录表单实测 330×196（css）；后台页里偶尔出现的搜索框比这个尺度小得多。 */
            if (cw < 300 || ch < 300 || fw < 120 || fh < 80) return;
            if (fw > cw * 0.72) return;
            if (!urlHit && fh < 120) return;   // URL 不像登录页时，只认「明显是表单」的那种

            int webW = web.getWidth(), vw = view.getWidth();
            if (webW <= 0 || vw <= 0) return;

            float ratio = webW / (float) cw;                 // css → 物理像素
            int max = Math.max(0, view.scrollMax());
            int wantX = Math.round(o.optInt("x", 0) * ratio - vw / 2f);
            if (wantX < 0) wantX = 0;
            if (wantX > max) wantX = max;

            /* 纵向：只有页面自己还能滚（内容比一屏高）时才去摆竖向居中；
               不能滚就别硬滚，否则页面被顶上去、底下一片白。 */
            int sh = o.optInt("sh", 0);
            if (sh > ch + 8) {
                int wantY = Math.round(o.optInt("y", 0) - ch / 2f);
                if (wantY < 0) wantY = 0;
                eval("try{window.scrollTo(0," + wantY + ")}catch(e){}");
            }

            int nowX = view.getScrollX();
            if (Math.abs(wantX - nowX) <= 6) { loginCentered = true; return; }
            view.scrollTo(wantX, 0);
            syncThumbPos(wantX, max);
            loginCentered = true;
            android.util.Log.d("wmlogin", "登录表单居中 x=" + o.optInt("x", 0) + "/" + cw
                    + " → scrollX " + nowX + "→" + wantX + "（max " + max + "）");
        } catch (Throwable t) {
            android.util.Log.w("wmlogin", "居中失败：" + t);
        }
    }

    // ==================== 抓单 ====================

    private void eval(String js) {
        try { web.evaluateJavascript(js, null); } catch (Exception ignored) {}
    }

    private void evalCb(String js, android.webkit.ValueCallback<String> cb) {
        try { web.evaluateJavascript(js, cb); } catch (Exception ignored) {}
    }

    private void runProbe(String js, int delayMs) {
        web.postDelayed(() -> {
            try { web.evaluateJavascript(js, null); } catch (Exception ignored) {}
        }, delayMs);
    }

    // 美团「近 7 天区间」的点选只有一份实现：Probes.mtPullRange（一次注入、页面内自走），
    // 采集器常驻页与前台进店页都调它。原先前台这套 calOpen/calPanels/calClick 链式回调
    // 是第二份实现 —— 两处口径必然分叉（前台改了常驻不改），已删除。

    /**
     * 采集进度只打 logcat（tag `wmstat`）—— 界面上没有位置放它，
     * 之前那个没挂到视图树的 TextView 等于白算，已去掉。
     */
    private void refreshStatus() {
        if (account == null || db == null) return;
        try {
            android.util.Log.d("wmstat", "库中 " + db.orderRows(account.id) + " 单（近7天 "
                    + db.orderCount(account.id) + "）· 接口 " + orderResp
                    + " · 列表 " + orderListResp + " · 新增 " + ordersAdded
                    + " · 心跳 " + rp().stat()
                    + (rp().lastAt() > 0 ? "（" + ((System.currentTimeMillis() - rp().lastAt()) / 1000) + "s 前）" : "（未启动）"));
        } catch (Throwable ignored) {}
    }

    /** JS 回传桥。 */
    private class JsBridge {
        @JavascriptInterface
        public String ping() { return "v6"; }

        @JavascriptInterface
        public void net(String kind, String payload) {
            if (payload == null || payload.length() < 40) return;
            try {
                JSONObject o = new JSONObject(payload);
                String url = o.optString("url", "");
                String text = o.optString("text", "");

                /* 「像会话但没命中规则」的接口只记一行日志（同 URL 只记一次），不入库 */
                if ("chatprobe".equals(kind)) {
                    String key = url == null ? "" : url;
                    if (probed.add(key)) {
                        android.util.Log.d("wmchatprobe", "IM 疑似接口 " + key
                                + " · " + o.optInt("len", 0) + "B");
                    }
                    return;
                }
                /* 诊断用：看着像订单/售后/退款接口、但被 kindOf 判成 raw 丢掉的请求，
                   只把路径记一行（同 URL 只记一次）。淘宝的订单接口与售后接口命名
                   从来没实测过，靠这行日志才能把规则收紧。 */
                if ("orderprobe".equals(kind)) {
                    String key = url == null ? "" : url;
                    if (probed.add("R" + key)) {
                        android.util.Log.d("wmorderprobe", "疑似订单接口 " + key
                                + " · " + o.optInt("len", 0) + "B");
                    }
                    return;
                }
                /* 兜底诊断：大响应的 URL 清单（同 URL 只记一次）。
                   用来反查「页面到底用哪个接口拿订单列表」。 */
                if ("urlprobe".equals(kind)) {
                    String key = url == null ? "" : url;
                    if (probed.add("U" + key)) {
                        android.util.Log.d("wmurlprobe", "大响应 " + key
                                + " · " + o.optInt("len", 0) + "B");
                    }
                    return;
                }
                if (text.length() < 30) return;

                if ("mt.order".equals(kind)) {
                    /* 同一份响应重复上报（页面轮询/重复渲染）直接丢：
                       不解析、不入库、不算新增 —— 这是「不停抓取」最费电的那一段。 */
                    if (sameBody(lastOrderSig, text)) return;
                    lastOrderSig = sig(text);

                    int before = db.orderRows(account.id);
                    List<Order> orders = Hook.parseOrders(text);
                    orderResp++;
                    if (!url.matches("(?i).*(count|interval|notify|queryCity|config|abtest).*")) orderListResp++;
                    if (orders != null && !orders.isEmpty()) {
                        /* 记下「哪个请求真的能抓到单」，心跳照着它重放 */
                        rp().remember(Replayer.ORDER, url, o.optString("method", "GET"),
                                o.optString("po", ""), o.optJSONObject("headers"),
                                o.optString("body", ""), orders.size());
                    }
                    handleOrders(orders);
                    ordersAdded += Math.max(0, db.orderRows(account.id) - before);
                } else if ("chat".equals(kind)) {
                    if (sameBody(lastChatSig, text)) return;
                    lastChatSig = sig(text);
                    /* 解析路由必须和常驻采集（Collector.Bridge.net）**完全一致**，
                       否则同一批响应会被两套解析器各读一遍，同一个人裂成两条会话：
                         · 美团工作台的 dialog/all/query → parseDialogs，名字是「L** 1454」；
                         · 美团内信 chatlist（base64）→ parseChats 里的 parseNeixin，
                           名字是「顾客 7404」或纯昵称，正文多半是平台播报、甚至空。
                       2026-12-11 用户报的「同一个顾客出现两条、还有（无内容）条目」
                       就是这条漏网：常驻已经停用 chatlist，前台还在解。
                       美团非 dialog 响应一律不解析（与 Collector 同一口径）。 */
                    boolean mt = account != null && account.platform == 0;
                    List<Chat> chats;
                    if (url.contains("implatform/dialog")) {
                        chats = Hook.parseDialogs(text);
                    } else if (mt) {
                        return;
                    } else {
                        chats = Hook.parseChats(text);
                    }
                    android.util.Log.d("wmchat", "resp len=" + text.length() + " url="
                            + url.split("\\?")[0] + " parsed=" + (chats == null ? -1 : chats.size()));
                    if (chats != null && !chats.isEmpty()) {
                        rp().remember(Replayer.CHAT, url, o.optString("method", "GET"),
                                o.optString("po", ""), o.optJSONObject("headers"),
                                o.optString("body", ""), chats.size());
                    }
                    handleChats(chats);
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void fp(String json) {
            if (json == null || json.length() < 20) return;
            try {
                JSONObject o = new JSONObject(json);
                String k = o.optString("k", "");
                if ("wxck".equals(k)) {
                    /* 淘宝后台里 IM SDK 下发的 cacheKey：记下来，下次打消息页直接带上，
                       面板首屏就能走缓存，不用等它自己拉一遍 */
                    String ck = o.optString("ck", "");
                    if (!ck.isEmpty()) {
                        elemeWxck = ck;
                        android.util.Log.d("wmel", "记住 IM cacheKey " + ck.length() + " 位");
                    }
                    return;
                }
                if ("elseq".equals(k)) {
                    /* 诊断：只打日志，不入库 */
                    android.util.Log.d("wmseq", "elseq ok=" + o.optInt("ok", 0)
                            + " " + o.optString("txt", o.optString("err", "")));
                    return;
                }
                if (o.optInt("ok", 0) != 1) {
                    final String err = o.optString("err", "?");
                    runOnUiThread(() -> toast("探针失败(" + k + ")：" + err));
                    return;
                }
                List<Order> orders = Probes.parseProbe(json, WIN_DAYS);
                handleOrders(orders);
                final int cnt = o.optInt("cnt", orders.size());
                runOnUiThread(() -> toast("探针(" + k + ")抓到 " + cnt + " 单"));
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void push(String json) {
            handleSignal("ws", json);
        }

        /**
         * 淘宝闪购 IM 帧（Hook.fitConv 已裁剪）。
         *
         * 与常驻采集走**同一条** handleChats：7 天窗口、首轮静默、同一句不播两遍，
         * 口径不能分叉（分叉就会出现「同一句话前台响一次、后台再响一次」）。
         */
        @JavascriptInterface
        public void imConvs(String json) {
            if (json == null || json.length() < 10) return;
            try {
                org.json.JSONObject root = new JSONObject(json);
                /* 「自己是谁」由平台数据证明（学到就落库），前台后台共用一份身份库 */
                org.json.JSONArray selfArr = root.optJSONArray("self");
                if (selfArr != null && account != null) {
                    for (int i = 0; i < selfArr.length(); i++) {
                        String v = selfArr.optString(i, "").trim();
                        if (!v.isEmpty()) db.learnSelf(account.id, v);
                    }
                }
                org.json.JSONArray arr = root.optJSONArray("list");
                if (arr == null || arr.length() == 0) return;
                java.util.ArrayList<Chat> cs = new java.util.ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    Chat m = new Chat();
                    m.from = r.optString("name", "").trim();
                    if (m.from.isEmpty()) m.from = "顾客";
                    if (account != null && db.isSelf(account.id, m.from)) continue;
                    m.preview = r.optString("txt", "");
                    m.ts = r.optLong("ts", 0);
                    m.uid = r.optString("cid", "");
                    m.unread = r.optInt("unread", 0);
                    m.mine = r.optBoolean("mine", false);
                    cs.add(m);
                }
                runOnUiThread(() -> handleChats(cs));
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void imEvent(String json) {
            handleSignal("im", json);
        }

        /**
         * 心跳回执。只用来判断「这条重放链路还活着吗」，不参与任何数据写入。
         *
         * 失败的处理在 Replayer.onHb 里：先摘自定义头重试，还连续失败两次就退避 90 秒。
         */
        @JavascriptInterface
        public void hb(String json) {
            if (json == null) return;
            try {
                rp().onHb(new JSONObject(json));
            } catch (Throwable ignored) {}
        }
    }

    // ==================== 采集入库（7 自然日 + 只增量） ====================

    /** 上一次处理过的响应指纹：同一份 body 不再解析第二次。 */
    private String lastOrderSig = "", lastChatSig = "";
    /** 已经打过日志的「疑似 IM 接口」，避免每轮轮询刷屏 */
    private final java.util.Set<String> probed = new java.util.HashSet<>();

    private static String sig(String s) {
        return s.length() + ":" + s.hashCode();
    }

    private static boolean sameBody(String last, String now) {
        return last != null && !last.isEmpty() && last.equals(sig(now));
    }

    // ==================== 采集心跳（用户不点，也要能收到新单/新消息） ====================

    /**
     * 心跳重放：最近一次**真的解析出数据**的请求，交给页面自己再发一遍。
     *
     * 实现已经抽到 {@link Replayer}（界面与常驻采集共用一份），这里只留接线：
     * 把当前 WebView 包成 Host，让它在页面里执行 JS；其余（模板/退避/计数）都归组件管。
     */
    private Replayer rp() {
        return Replayer.of(account == null ? "" : account.id);
    }

    private final Replayer.Host beatHost = new Replayer.Host() {
        @Override
        public void eval(String js, ValueCallback<String> cb) {
            evalCb(js, cb);
        }

        @Override
        public boolean live() {
            if (web == null) return false;
            try {
                String u = web.getUrl();
                return u != null && u.startsWith("http");
            } catch (Throwable t) {
                return false;
            }
        }
    };

    /** 推送触发的重放：防抖用（平台高峰时一两秒一条推送） */
    private long lastSignalBeat = 0;
    /** 心跳间隔：60 秒。订单/消息各重放一次，等于两类数据最多各延迟一分钟。 */
    private static final long HB_STEP = 60000L;

    private final Runnable hbTask = new Runnable() {
        @Override
        public void run() {
            try { beatOnce(); } catch (Throwable ignored) {}
            ui.postDelayed(this, HB_STEP);
        }
    };

    private void beatOnce() {
        if (web == null || account == null) return;
        if (!beatHost.live()) return;                        // 白页 / 错误页：这轮空转，不算失败
        Replayer r = rp();
        if (!r.has(Replayer.ORDER) && !r.has(Replayer.CHAT)) return;   // 还没记到任何可用请求
        r.fire(beatHost, Replayer.ORDER);
        r.fire(beatHost, Replayer.CHAT);
        android.util.Log.d("wmstat", "心跳 " + r.stat());
    }

    /**
     * 平台推送（WebSocket）与 IM 事件：只当「有动静了」的信号，绝不当数据源。
     *
     * 推送体是平台私有格式（常是压缩/截断的二进制片段），硬解析出来的字段十有八九是错的；
     * 一旦入错库就是脏数据，还会误报「新单」。所以这里只做两件事：
     *  · 记一行日志（排查时能看出平台到底推了什么）；
     *  · 立刻触发一次心跳，让真正的接口响应去更新数据。
     */
    private void handleSignal(final String from, final String json) {
        if (json == null || json.length() < 10) return;
        runOnUiThread(() -> {
            try {
                String low = json.toLowerCase(java.util.Locale.ROOT);
                boolean order = low.contains("order") || json.contains("订单") || json.contains("新单");
                boolean chat = low.contains("msg") || low.contains("chat") || low.contains("unread")
                        || low.contains("im.") || json.contains("消息");
                android.util.Log.d("wmsignal", from + " 订单=" + order + " 消息=" + chat + " "
                        + json.substring(0, Math.min(200, json.length())));
                if (!order && !chat) return;
                /* 推送就是「现在有变化」，不用等下一个 60 秒。
                   但要防抖：平台推送在高峰时一两秒一条，每条都触发一次重放
                   等于把页面请求量翻好几倍，20 秒内只认第一条。 */
                long now = System.currentTimeMillis();
                if (now - lastSignalBeat < 20000L) return;
                lastSignalBeat = now;
                if (order) rp().fire(beatHost, Replayer.ORDER);
                if (chat) rp().fire(beatHost, Replayer.CHAT);
            } catch (Throwable ignored) {}
        });
    }

    /**
     * 订单入库。
     *
     * 规则（5.6.0 定的口径，用户明确要求）：
     *  · 窗口 = 近 7 个自然日，窗外的一律不落库（连库都不进，列表自然不会翻到上个月）；
     *  · 新店首次（seeded=false）：进来的一律**静默**入库，不标红、不播报；
     *    灌完把水位抬到当时最新一单，之后同一批历史再被翻到也不会重复报警；
     *  · 之后只认 ts > 水位 的新单：标红 + 角标 + 播报。
     */
    private void handleOrders(List<Order> orders) {
        if (orders == null || orders.isEmpty() || account == null) return;
        final String acc = account.id;
        final String plat = Platforms.NAMES[account.platform];
        final String storeName = account.name;
        final long win = Db.dayStart(WIN_DAYS);
        final boolean seeded = Prefs.seeded(this, acc, "o");
        final long seen = Prefs.seen(this, acc, "o");

        int fresh = 0;
        int refunds = 0;
        long maxTs = seen;
        /* 判「新单」的口径改成「库里从来没有过这个单号」（upsertOrder 插入成功才算），
           不再只看时间水位 —— 平台偶尔不给下单时间（ts=0），水位法会把这类新单全部漏掉。
           历史扫描期间（首次进店那 46 秒）一律静默：那批是「翻出来的旧单」，不是新单。 */
        final boolean quiet = !seeded || seedSweeping;
        /* 能解析出订单 = 这家店登录态有效，把「登录已失效」标记清掉，
           同时通知常驻采集「这家店好了」（它那边有独立的退避计时，不清会一直跳过）。 */
        if (!orders.isEmpty()) {
            db.markSynced(acc, System.currentTimeMillis());
            Collector.notifyLoginOk(acc);
        }
        java.util.List<String> freshNos = new java.util.ArrayList<>();
        java.util.List<String> refundNos = new java.util.ArrayList<>();
        for (Order x : orders) {
            if (x == null) continue;
            /* 空壳单（无时间、无商品、无金额）直接丢：以前只按 ts>0 过滤，ts=0 的空壳
               一路放行被当成新单播报（2026-12-25 00:25 误报）。 */
            if (x.isStub()) {
                android.util.Log.d("wmord", "丢弃空壳订单 " + x.no + " | " + x.status);
                continue;
            }
            if (x.ts > 0 && x.ts < win) continue;      // 7 自然日之外：不落库
            /* 终态单（已完成/已送达/已取消…）第一次见也不当新单：照常入库更新状态，
               但不标红、不播报、不登记拣货 —— 那是历史单被翻出来，不是刚下的单。 */
            boolean closed = x.isTerminal();
            boolean inserted = db.upsertOrder(acc, x, plat, storeName, !quiet && !closed);
            if (inserted && !quiet && !closed) {
                fresh++; freshNos.add(x.no);
                /* 美团 / 淘宝闪购新单：交给自动拣货模块（与常驻采集同一条口径、同一个开关）。
                   开关关着时 todo() 直接返回，不写库。 */
                if (account.platform == 0 || account.platform == 1) {
                    com.huanxi.waimaihub.next.core.AutoPicker.todo(getApplicationContext(), db, acc, x.no);
                }
            }
            /* 售后/退款：新单带售后、或老单这次才变成售后，都单独提醒一次 */
            if (x.refundNow && !quiet) { refunds++; refundNos.add(x.no); }
            if (x.ts > maxTs) maxTs = x.ts;
        }
        if (maxTs > seen) Prefs.setSeen(this, acc, "o", maxTs);
        /* 水位一立住就置 seeded：这样「灌历史」那 40 秒里真来的新单仍然会被标红播报，
           而更早的历史（ts 小于水位）依旧静默。 */
        if (!seeded) Prefs.setSeeded(this, acc, "o");
        /* 用户口径（5.6.7）：采集后**不主动清理**。列表默认只看 7 自然日，
           星标过的单放行到窗口之外，所以这里不再删任何行。 */

        final int nf = fresh;
        final int nrf = refunds;
        if (nf > 0 || nrf > 0) {
            runOnUiThread(() -> {
                refreshBars();
                if (tab == NavBar.TAB_ORDERS && orderPane != null) orderPane.refresh();
                if (nf > 0) alertNew("order", freshNos);
                if (nrf > 0) alertNew("refund", refundNos);
            });
        }
        refreshStatus();
        if (!seeded) maybeStartSeedSweep();
    }

    /** 会话入库：口径与订单完全一致（7 自然日、首轮静默、之后只看 ts>水位）。 */
    private void handleChats(List<Chat> chats) {
        if (chats == null || chats.isEmpty() || account == null) return;
        final String acc = account.id;
        final String storeName = account.name;
        final long win = Db.dayStart(WIN_DAYS);
        final boolean seeded = Prefs.seeded(this, acc, "c");
        final long seen = Prefs.seen(this, acc, "c");

        int fresh = 0;
        long maxTs = seen;
        final boolean quiet = !seeded || seedSweeping;
        if (!chats.isEmpty()) {
            db.markSynced(acc, System.currentTimeMillis());
            Collector.notifyLoginOk(acc);
        }
        java.util.List<String> freshKeys = new java.util.ArrayList<>();
        for (Chat c : chats) {
            if (c.ts > 0 && c.ts < win) continue;      // 7 自然日之外：不落库
            /* 全通道统一闸门：会话名是我们自己就不入库（与常驻采集同一条口径） */
            if (db.isSelf(acc, c.from)) continue;
            /* 「是不是新消息」交给入库自己判：预览内容变了 = 来了新东西。
               原来用全局水位（c.ts > seen）—— 会话的 ts 是「最后一条的时间」，
               几个人先后发消息时水位被抬到最新，中间那条就永远判不成新的，提醒直接丢了。
               客服自己回的那句（mine）照样不标红、不播报，只是仍记一条明细。 */
            boolean added = db.upsertChat(acc, c, storeName, !quiet && !c.mine);
            /* 只有「正文变了」才算新消息（Db 回填 contentChanged）。
               拿 upsertChat 的返回值（它把时间文案变化也算进去）会让
               「刚刚」变成「1 分钟前」这种展示层变化每轮心跳都误报一次。 */
            String prev = c.preview == null ? "" : c.preview;
            if (added && c.contentChanged && !quiet && !c.mine && !c.auto) {
                fresh++;
                freshKeys.add(c.from + "|" + c.ts + "|" + prev.hashCode());
            }
            /* 聊天明细由 Db.upsertChat 统一写（常驻采集和这里共用一条路径）。
               以前这里再补一条，等于同一句重复写两次 —— 而且 upsertChat 里
               已经用过「明细是不是新的」来判要不要提醒，外面再写一次没有意义。 */
            if (c.ts > maxTs) maxTs = c.ts;
        }
        if (maxTs > seen) Prefs.setSeen(this, acc, "c", maxTs);
        if (!seeded) Prefs.setSeeded(this, acc, "c");
        /* 同样不清理：7 天窗口在查询时生效，库里全部留着（星标要靠它做长期保存）。 */

        final int nf = fresh;
        if (nf > 0) {
            runOnUiThread(() -> {
                refreshBars();
                if (tab == NavBar.TAB_MSG && msgPane != null) msgPane.refresh();
                alertNew("msg", freshKeys);
            });
        }
        if (!seeded) maybeStartSeedSweep();
    }

    /**
     * 新店首次：抓一遍近 7 天的订单 + 会话。
     *
     * 触发点是「第一次真的抓到数据」而不是「刚进店」—— 因为刚进店时可能还没登录，
     * 硬跳订单页只会被弹回登录页。等首页自己拉出第一批订单，说明登录态是好的，
     * 这时再走一趟历史：订单页（美团会点日历把区间拉到 7 天前）→ 消息页 → 回首页。
     *
     * 全程静默采集（此时 seeded 还是 false，不标红不播报），结束后置 seeded。
     */
    private void maybeStartSeedSweep() {
        if (seedSweeping || account == null || web == null) return;
        final String acc = account.id;
        /* "h" = 这家店的历史已经扫过一遍。和 seeded（水位是否已建立）是两个概念：
           水位可能一进店就建立了，但 7 天历史还没扫。 */
        if (Prefs.seeded(this, acc, "h")) return;
        Prefs.setSeeded(this, acc, "h");
        seedSweeping = true;

        final int p = Math.max(0, Math.min(2, account.platform));
        runOnUiThread(() -> toast("首次进店：自动抓取近 7 天订单与会话，页面会自己跳两次，约 40 秒"));
        ui.postDelayed(() -> openTarget("order"), 2500);

        if (p == 0) {
            /* 与采集器第⑤步同一份实现（Probes.mtPullRange），不再有第二套点选逻辑。
               它自己点日历、自己点确定、自己滚到底，结果通过 Waimai.fp({k:'mtpull'}) 回传。 */
            ui.postDelayed(() -> eval(Probes.mtPullRange(7)), 10000);
        } else if (p == 1) {
            ui.postDelayed(() -> eval(Probes.elProbe(Db.dayStart(7))), 10000);
        } else {
            pendingJd = true;
        }

        ui.postDelayed(() -> openTarget("msg"), 32000);
        ui.postDelayed(() -> {
            openPage(Platforms.HOME_URLS[p]);
            seedSweeping = false;
            refreshBars();
            toast("首次采集完成：近 7 天订单与会话已入库");
        }, 46000);
    }

    // ==================== 纵向钉死的 WebView ====================

    /**
     * 页面纵向位置恒为 0（横向交给外层容器）。
     * 页面内部模块走各自容器滚动，不经过这里 —— 所以左栏照样能上下滑。
     */
    private static class PinnedWebView extends WebView {
        private boolean pinning = false;

        PinnedWebView(Context c) { super(c); }

        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            if (t != 0 && !pinning) {
                pinning = true;
                try { super.scrollTo(l, 0); } finally { pinning = false; }
            }
        }
    }

    // ==================== 方向 ====================

    /**
     * 边到边：窗口铺满整块屏，状态栏/导航栏的颜色由我们自己画。
     * **显隐不在这里定**，按方向走 syncSystemBars：竖屏显示、横屏隐藏；
     * 让位走 applyInsets（竖屏顶部 padding = 状态栏高，横屏为 0）。
     * 挖孔另算：它会被当 inset 过来，按边加 padding —— 横屏挖孔在左侧（103px），
     * 正好压着左栏中间那格，必须让开；竖屏挖孔在左上角，和状态栏一起让位。
     */
    private void setupEdgeToEdge() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                getWindow().setDecorFitsSystemWindows(false);
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_FULLSCREEN);
            }
            /* 关键：默认的 cutout 模式会把窗口裁到安全区里，于是顶部那 103px 永远进不来
               （屏上是纯黑一条）。必须允许画进挖孔所在的那条短边。 */
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            /* 状态栏是浅底，图标用深色；这里显式「显示」而不隐藏 ——
               隐藏时 good case 是 0 inset，坏 case 就是文字被压住，两头不一致。 */
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.show(android.view.WindowInsets.Type.statusBars());
                    c.setSystemBarsAppearance(
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
                getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 状态栏按方向决定显隐（用户口径：竖屏要它、横版不要它）。
     *
     * 竖屏：常显，浅底深字 —— 和店铺管理页那条对齐，标题不再被时间和电量压住；
     *       让位不在这里做，见 applyInsets（顶部 padding = 状态栏高）。
     * 横屏：整条隐藏，画面吃满高度；下滑仍能临时唤出（BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE）。
     */
    private void syncSystemBars() {
        /* 口径收到 Orientation 一处（全局：竖屏显示 / 横屏隐藏），
           首页那四层和这里共用同一套，不会再出现「进店隐藏了、回列表又冒出来」。 */
        Orientation.syncSystemBars(this);
        if (rootView != null) rootView.requestApplyInsets();
    }

    private void applyInsets(View root) {
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            int l = 0, r = 0, b = 0, top = 0;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets cut =
                            ins.getInsets(android.view.WindowInsets.Type.displayCutout());
                    android.graphics.Insets nav =
                            ins.getInsets(android.view.WindowInsets.Type.navigationBars());
                    android.graphics.Insets st =
                            ins.getInsets(android.view.WindowInsets.Type.statusBars());
                    l = Math.max(cut.left, nav.left);
                    r = Math.max(cut.right, nav.right);
                    b = nav.bottom;
                    /* 顶部：竖屏把状态栏当成一条实在的信息栏让出来（挖孔在竖屏也在顶上，取大值）；
                       横屏状态栏是隐藏的，不让位 —— 但挖孔若真在顶边（cut.top>0）仍要让，
                       否则页面顶栏会被摄像头那一段裁掉。 */
                    top = Math.max(cut.top, isPortrait() ? st.top : 0);
                } else {
                    l = ins.getSystemWindowInsetLeft();
                    r = ins.getSystemWindowInsetRight();
                    b = ins.getSystemWindowInsetBottom();
                    if (isPortrait()) top = ins.getSystemWindowInsetTop();
                }
            } catch (Throwable ignored) {}
            if (v.getPaddingLeft() != l || v.getPaddingTop() != top
                    || v.getPaddingRight() != r || v.getPaddingBottom() != b) {
                v.setPadding(l, top, r, b);
            }
            return ins;
        });
    }

    private boolean isPortrait() {
        // 不用 Configuration.orientation：config change 期间它可能是 UNDEFINED
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return dm.heightPixels >= dm.widthPixels;
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        applyOrientationUi();
        /* 转方向：竖屏把状态栏请回来、横屏收起，再让内容按新的顶边距重排一次 */
        syncSystemBars();
        if (rootView != null) rootView.requestApplyInsets();
        refreshBars();
        /* 转方向：回到该方向的固定默认倍数，并回最左/最顶（整页 + 页面内部 iframe 的偏移）。
           ⚠️ 不要在这里先改 zoomK —— applyK 要用「旧 k」算 ratio，
              先改会让新旧相等、滚动位置不按比例换算。
           ⚠️ 竖向必须一起归零：横屏可视高≈竖屏一半，Chromium 重排后会保留竖屏的
              scrollY，顶栏/搜索行就整块被切在屏外（2026-12-10「横屏少了顶部」）。 */
        if (view != null) view.post(() -> {
            applyK(Prefs.defaultZoomK(isPortrait(), account.platform), 0f);
            view.scrollTo(0, 0);
            justRotated = true;
            eval(Probes.SCROLL_MANUAL);
            if (account.platform == 1) eval(Probes.ELEME_IM_FIT);
            eval(Probes.Y_RESET);
            eval(Probes.X_RESET);
            /* 多点补刀：页面重排/重建 / SPA 把位置写回，都可能发生在几百毫秒之后。
               实测淘宝工作台转屏后 page id 会变（页面被重建），单次 450ms 清不干净。 */
            for (int t : new int[]{300, 700, 1200, 2000, 3000}) {
                view.postDelayed(() -> { eval(Probes.Y_RESET); eval(Probes.X_RESET); }, t);
            }
            view.postDelayed(() -> justRotated = false, 3600);
        });
    }

    /**
     * 返回（按键 / 系统手势）在店里的三层退法：
     *   ① 订单 · 消息 · 设置面板上  → 回这家店的网页（该店首页）
     *   ② 网页里有历史（点进了详情等）→ 页面内往回翻一层
     *   ③ 已经在店首页             → 回店铺管理页（本页不销毁，WebView 保活）
     * 再往后的「退出 App」由首页负责（见 StoresActivity.onBackPressed）。
     */
    @Override
    public void onBackPressed() {
        if (tab != NavBar.TAB_STORE) {
            selectTab(NavBar.TAB_STORE);
            return;
        }
        if (web != null && web.canGoBack()) { web.goBack(); return; }
        backToStores();
    }

    @Override
    protected void onDestroy() {
        /* 兜底：capTask 是自循环（每次跑完再 postDelayed 3s），
           只靠 onPause 移除的话，异常路径下会一直空转并持有 Activity。 */
        try { ui.removeCallbacksAndMessages(null); } catch (Throwable ignored) {}
        Orientation.detach(this);
        if (LIVE.get() == this) LIVE.clear();
        android.util.Log.d("wmnav", "进店页销毁" + (account == null ? "" : " " + account.id));
        if (web != null) { web.destroy(); web = null; }
        if (db != null) db.close();
        super.onDestroy();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }


    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private GradientDrawable round(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        g.setColor(color);
        return g;
    }
}
