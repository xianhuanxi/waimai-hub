package com.huanxi.waimaihub.next.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.huanxi.waimaihub.next.data.AccountStore;
import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.platform.Platforms;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 常驻采集器：用户停在首页（或压根没进店）时，也能把新单/新消息收进来。
 *
 * ======================== 为什么要重写成「驻留 + 探针」 ========================
 * 上一版每轮把订单页、消息页各 loadUrl 一次，7 家店一轮 105 秒。
 * 真机实测这条路是 3.25GB/天（页面本体的 JS 包就要几百 KB，一天几百次）。
 *
 * 旧版 4.1.2 的实测结论（FastProbe 头部有原始记录）：
 *   · 页面**只加载一次、之后完全不管**，平台自己每 60 秒拉一次订单，一天 36MB；
 *   · 美团有一个只回 93 字节的「新单数」接口，重放它就能秒级发现新单。
 * 现在这套就是把那两条经验搬过来，并把「重放」抽成公共组件（{@link Replayer}）：
 *
 *   ① 每家店第一次接触：整页加载一次，建会话、学模板（URL/method/headers/body）；
 *   ② 之后：**不再整页重载**，只在这个还活着的页面里重放那几个请求；
 *   ③ 页面自己还在正常轮询，Hook 照样把平台的自拉数据收进来 —— 等于白拿；
 *   ④ 兜底：每种链路各有一个「到点必拉」的间隔，页面卡死/模板失效由失败计数 + 定时重载救回。
 *
 * ======================== 为什么要「每店一个驻留页」 ========================
 * 重放必须在**发起页的 origin** 里发（签名、cookie、Referer 都由页面天然带上）。
 * 一家店一个 WebView，是因为登录态是 WebView profile 隔离的（见 Profiles）。
 * 代价是内存：所以有 parkCap 上限 + onTrimMemory 主动回收（见 trimMemory）。
 */
public final class Collector {

    /** 主循环节拍：**所有**驻留页每 12 秒探一次（不是每轮只探一家）。 */
    private static final long TICK_MS = 12_000L;
    /** 页面加载完再等多久算「可以探了」（接口要先跑出来一轮）。 */
    private static final long SETTLE_MS = 6_000L;
    /**
     * 整页重载兜底：6 小时一次。
     *
     * 真机量出来的账：美团/淘宝的商家后台整页加载一次 ≈ 3.5MB（图片已全屏蔽，是 JS 与首屏 XHR）。
     * 所以「多久重载一次」直接等于流量：60 分钟一次 × 9 个采集页 = 750MB/天，等于没改。
     * 页面还活着就不重载，靠「探针失败」自愈（见 STALE_MS）；这条只防「页面跑了半天状态烂掉」。
     */
    private static final long RELOAD_MS = 6 * 60 * 60_000L;
    /** 一条模板都学不到时（站点改版/没登录）的重载间隔：别拿 3.5MB 去撞墙。 */
    private static final long IDLE_RELOAD_MS = 30 * 60_000L;
    /* 「页面闲着也定期重载一次」的周期（2026-12-13 用户口径：30 分钟太勤，改 90 分钟）。
       注意与 IDLE_RELOAD_MS 是两回事：那个还兼着「消息长连接多久没帧判死」，
       拉长到 90 分钟会让断线要等一个半小时才恢复，消息会漏，所以那条保持 30 分钟不动。 */
    private static final long IDLE_KEEP_MS = 90 * 60_000L;
    /** 无模板页最长退避（翻倍到此为止）。 */
    private static final long IDLE_MAX_MS = 4 * 3600_000L;
    /** 建页后这么久还一条模板都没有，就把页面放掉 —— 占着驻留位只会把能采的店挤出去。 */
    private static final long IDLE_DROP_MS = 15 * 60_000L;
    /** 订单详情兜底：10 分钟必拉一次（count 探针是主力，这条只防「接口回 0 但其实有单」）。 */
    private static final long ORDER_EVERY = 10 * 60_000L;
    /** 美团主动直拉今日列表：最短间隔 / 无信号兜底周期（2026-12-19） */
    private static final long MT_PULL_MIN_GAP = 15_000L;
    private static final long MT_PULL_EVERY = 2 * 60_000L;
    /** 会话兜底：3 分钟一次（页面自己每 60 秒会拉，我们只补它不拉的情况）。 */
    private static final long CHAT_EVERY = 3 * 60_000L;
    /**
     * 淘宝 mtop / 京东 tabQuery 主动探针：10 分钟一次（这两家页面自己不拉订单）。
     *
     * 2026-12-11 从 5 分钟改为 10 分钟（用户决定）。代价只有一条：
     * 「推送失效时」新单最多晚 5 分钟发现；推送正常时不受影响 ——
     * 推送一来 45 秒内就会提前探一次（PROBE_MIN_GAP），不等这个周期。
     */
    private static final long ACTIVE_EVERY = 10 * 60_000L;
    /**
     * 美团「近 7 天区间」拉取间隔：10 分钟一次。
     *
     * 为什么需要「拉」而不是「听」：美团订单列表页默认停在「今日」，页面自己只会
     * 按默认筛选发一次请求。今日 0 单时我们收到的就是 0 单 —— 7 天里的历史单
     * 一次都不会被请求，永远进不了库。而那个接口带 mtgsig 时间戳签名，
     * 抄下来重放必 403（实测 3 分钟后即 403），所以只能驱动页面**自己**把筛选
     * 改成近 7 天、自己发带签名的请求。这是平台约束，不是某家店的毛病。
     */
    private static final long RANGE_EVERY = 10 * 60_000L;
    /** 区间拉取的窗口天数：美团日历最多选 7 天（8 天静默失败）。 */
    private static final int RANGE_DAYS = 7;
    /** 推送触发的提前探针，最小间隔 —— 平台高峰一两秒一条推送，不能条条都去拉。 */
    private static final long PROBE_MIN_GAP = 45_000L;
    /** 京东跳转/回首页的最小间隔：跳一次是一次整页加载，别连环跳。 */
    private static final long JUMP_GAP = 3 * 60_000L;
    /** 一直收不到成功回执多久就重载页面（登录页/白页/钩子被刷掉）。 */
    /**
     * 一直收不到成功回执多久就重载页面（登录页/白页/钩子被刷掉）。
     *
     * 2026-12-11 从 12 分钟放宽到 25 分钟：探针周期已改成 10 分钟，12 分钟只够
     * 1.2 拍 —— 某一次失败就会判「页面死了」立刻整页重载（3.5MB），比不探还费。
     * 25 分钟 ≈ 2.5 拍：连丢两次才救，一次偶发失败不会触发重载。
     */
    private static final long STALE_MS = 25 * 60_000L;
    /** 前台正在看这家店时最多连跳几次，第 SKIP_MAX+1 次必探一次兜底。 */
    private static final int SKIP_MAX = 3;
    /**
     * 同时驻留的采集页硬上限。
     *
     * 12 个登录账号的最坏情况：4 店 ×（美团 1 + 淘宝 2 + 京东 2）≈ 20 页。
     * 以前写死 10，超过就轮转淘汰，于是「建一页 → 踢一页 → 再建」——
     * 实测 3.7 分钟烧掉 60MB，而且刚建好的页还没学到模板就被踢，永远采不到。
     *
     * 现在改成按**登录中的账号**算预算（见 parkCap），并且用可用内存做闸门：
     * 内存不够就只留订单页（消息页靠低频轮转），绝不为了「全驻留」把进程撑死。
     */
    private static final int PAGE_MAX = 20;
    /**
     * 一个采集页的实际内存开销（WebView 渲染 + JS 堆）。
     *
     * 真机口径（2026-12-09，7.9G 机）：8 个驻留页时可用内存稳定在 2.9G，
     * 说明每页的**增量**远小于 130MB（那个数是单页峰值，不是摊到系统头上的净增）。
     * 按 100MB 估：12 个账号最坏 20 页 ≈ 2G，仍留 500MB 余量，够用且不会误判成「内存不足」。
     */
    private static final int PAGE_MEM_MB = 100;
    /** 给系统留的余量：低于它就不再新增页面。 */
    private static final int MEM_RESERVE_MB = 500;
    /** 轮转模式下，只淘汰「闲置超过这么久」的页面，避免刚建好就被踢。 */
    private static final long DWELL_MS = 3 * 60_000L;
    /** 流量账本采样间隔（自己量，不指望系统流量管家：它只看移动数据）。 */
    private static final long TRAFFIC_EVERY = 60_000L;

    /** 用户此刻正在前台看的那家店（进店页 onResume 设、onStop 清）。空 = 没有。 */
    private static volatile String frontAcc = "";
    private static final Map<String, Integer> skipCount = new HashMap<>();

    public static void setFrontAcc(String accId) {
        frontAcc = accId == null ? "" : accId;
    }

    public static void clearFrontAcc(String accId) {
        if (accId == null || accId.isEmpty() || accId.equals(frontAcc)) frontAcc = "";
    }

    /** 最近一次主循环心跳。看门狗用它判断「循环是不是已经死了」。 */
    private static volatile long lastTick = 0;
    /* IM 帧「丢弃原因」日志节流：帧大约每 10 秒来一次，不节流会刷满 logcat */
    private static volatile long lastDpLog = 0;

    public static long lastActive() {
        return lastTick;
    }

    private static Collector I;

    public static Collector get(Context c) {
        if (I == null) I = new Collector(c.getApplicationContext());
        return I;
    }

    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Db db;

    /** 驻留页：key = 店铺id + "#" + 用途（o=订单页 / c=消息页），按插入顺序淘汰 */
    private final LinkedHashMap<String, Park> parks = new LinkedHashMap<>();

    private final List<AccountStore.Account> queue = new ArrayList<>();
    private long queueAt = 0;

    private boolean started = false;
    private boolean paused = false;
    private long seq = 0;
    private String building = "";          // 正在建的 key（同一时刻只建一个，省内存也省 CPU）
    private long trafficAt = 0;            // 上次流量采样时间
    private long purgeAt = 0;              // 上次清理老数据的时间
    /** 每个会话只打一次分类（核对 auto 判定是否命中，别把日志刷爆） */
    private final java.util.Set<String> saidChats = new java.util.HashSet<>();
    /** 签名探针：每个店的页各探一次 */
    private final java.util.Set<String> sigProbe = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final Map<String, Long> buildFail = new HashMap<>();
    /** 「学模板」的页面学不到时，隔多久再试（别拿 3.5MB 的整页加载反复撞） */
    private final Map<String, Long> learnCooldown = new HashMap<>();
    /** 无模板账号：当前退避时长 / 下次允许再建页的时间（按账号，页面销毁后仍然有效）。 */
    private final Map<String, Long> idleBackoff = new HashMap<>();
    private final Map<String, Long> idleRetry = new HashMap<>();
    private static final long LEARN_MS = 150_000L;

    private Collector(Context app) {
        this.app = app;
        /* 采集跑在前台服务里，可能从没经过首页（开机自启 / 被系统拉回）——
           db 不能依赖界面去建，否则第一条订单就会 NPE。 */
        this.db = new Db(app);
    }

    // ==================== 生命周期 ====================

    public void startInService() {
        if (started) {
            paused = false;
            if (parks.isEmpty()) { reloadQueue(); }
            return;
        }
        started = true;
        paused = false;
        reloadQueue();
        /* 启动时给陈旧的「登录失效」标记一次重验（2026-12-11）：
           用户可能在我们标记之后已经重新登录，但没有任何事件会清这个标记，
           于是「登录了却一直显示未登录、还不采集」。5 分钟以内的标记不动 ——
           那是刚刚验过的，没必要重启一次就再撞一次登录页。 */
        try {
            int n = db.recheckStaleAuth(5 * 60_000L);
            if (n > 0) {
                android.util.Log.d("wmauth", "启动复核：清掉 " + n + " 个陈旧「登录失效」标记，重新验证");
            }
        } catch (Throwable ignored) {}
        android.util.Log.d("wmc", "常驻采集启动 · " + queue.size() + " 家店（驻留+探针模式）");
        ui.removeCallbacks(tickTask);
        ui.post(tickTask);
    }

    public void start() {
        startInService();
    }

    /** 服务销毁时停手并释放所有页面（内存还给系统）。 */
    public void pause() {
        if (paused) return;
        paused = true;
        seq++;
        ui.removeCallbacks(tickTask);
        destroyAll();
        android.util.Log.d("wmc", "常驻采集停止，采集页已释放");
    }

    public void resume() {
        if (!paused) return;
        paused = false;
        if (started) {
            reloadQueue();
            ui.post(tickTask);
        }
    }

    /**
     * 看门狗用：把整条链重建一遍。
     * WebView 崩了（渲染进程 OOM）、页面假死、Handler 链条断掉，这几种情况下
     * started 还是 true，但 tick 永远不会再跑 —— 只能靠「多久没动静」判出来。
     */
    public void revive(String why) {
        android.util.Log.w("wmc", "看门狗重建采集 · " + why);
        started = true;
        paused = false;
        seq++;
        ui.removeCallbacksAndMessages(null);
        destroyAll();
        reloadQueue();
        lastTick = 0;
        ui.post(tickTask);
    }

    /**
     * 内存紧张：按「最久没用到」的顺序砍页面，至少留 2 个。
     * 砍掉的店不会丢数据：下一次 tick 会把它当「没驻留」重新建页（多一次加载，换一条命）。
     */
    public void trimMemory(int level) {
        int keep = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ? 2
                : level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ? 4 : parkCap();
        android.util.Log.w("wmc", "内存回收 level=" + level + "，保留 " + keep + " 页");
        List<String> drop = new ArrayList<>();
        synchronized (parks) {
            int n = parks.size();
            for (Map.Entry<String, Park> e : parks.entrySet()) {
                if (n <= keep) break;
                drop.add(e.getKey());
                n--;
            }
        }
        for (String k : drop) {
            android.util.Log.w("wmc", "内存紧张，释放采集页 " + k);
            destroy(parks.get(k));
        }
    }

    private void reloadQueue() {
        try {
            AccountStore st = new AccountStore(app);
            queue.clear();
            queue.addAll(st.list());
            queueAt = System.currentTimeMillis();
        } catch (Throwable ignored) {}
    }

    private AccountStore.Account acc(String id) {
        for (AccountStore.Account a : queue) if (a.id.equals(id)) return a;
        return null;
    }

    // ==================== 主循环 ====================

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            try { tick(); } catch (Throwable t) { android.util.Log.w("wmc", "tick 异常：" + t); }
            if (started && !paused) ui.postDelayed(this, TICK_MS);
        }
    };

    private void tick() {
        if (!started || paused) return;
        lastTick = System.currentTimeMillis();
        /* 店铺列表可能刚被改过（加店/删店/改名）：一分钟对一次账就够 */
        if (System.currentTimeMillis() - queueAt > 60_000L) reloadQueue();
        if (queue.isEmpty()) return;

        sampleTraffic();
        dailyPurge();

        /* ① 需要建页的店：一次只建一个，建完的下一拍再建下一个 */
        if (building.isEmpty()) {
            AccountStore.Account a = nextNeedingPage();
            if (a != null) build(a);
        }

        /* ② 所有已就绪的驻留页各探一次 */
        List<Park> snapshot;
        synchronized (parks) {
            snapshot = new ArrayList<>(parks.values());
        }
        for (Park p : snapshot) {
            try { probe(p); } catch (Throwable t) {
                android.util.Log.w("wmc", "探测异常 " + p.acc + "：" + t);
            }
        }

        /* ③ 补会话历史：会话列表只给「最后一条」，而那一条多半是平台播报。
              顾客真正问的那句要靠 history/chat/range 补，一次补一个，别把接口打密。 */
        try { pumpHist(snapshot); } catch (Throwable t) {
            android.util.Log.w("wmc", "补历史异常：" + t);
        }

        /* ④ 自动拣货（美团）：独立模块 AutoPicker，开关在「设置 → 自动拣货」。
              采集这边只负责把「这一拍能点的美团订单页」递过去 —— 判据、节流、
              重试与放弃规则全在模块里，开关关掉时它一拍都不执行。 */
        try { AutoPicker.tick(app, db, ui, pickHosts(snapshot)); } catch (Throwable t) {
            android.util.Log.w("wmpick", "自动拣货异常：" + t);
        }
    }

    /**
     * 把这一拍的驻留页筛成「可代点的订单页」。
     *
     * 只放订单页还不行：必须已经就绪（首屏渲染完才找得到卡片）。
     * 平台白名单：美团外卖（0）、淘宝闪购（1）—— 京东（2）没有这两个平台的「拣货完成」动作。
     * 平台结构差异在 {@link AutoPicker} 里按 host.platform() 分派，这里只负责把页面递过去。
     */
    private List<AutoPicker.Host> pickHosts(List<Park> parks) {
        List<AutoPicker.Host> out = new java.util.ArrayList<>();
        for (Park p : parks) {
            if (p == null || !"o".equals(p.kind)) continue;
            if (!Platforms.NAMES[0].equals(p.plat) && !Platforms.NAMES[1].equals(p.plat)) continue;
            if (!p.ready || p.web == null) continue;
            out.add(p);
        }
        return out;
    }

    /** 每天清一次窗口外的老数据（星标除外）。凌晨跑，别在忙时抢数据库。 */
    private void dailyPurge() {
        long now = System.currentTimeMillis();
        if (purgeAt > 0 && now - purgeAt < 24 * 3600_000L) return;
        purgeAt = now;
        try { db.purgeOlderThan(7); } catch (Throwable ignored) {}
    }

    // ==================== 补会话历史（拿顾客原话） ====================

    /** 待补的会话：key = 账号|对端uid，value = 会话名（日志里看得见是谁）。 */
    private final java.util.Map<String, String> histWant = new LinkedHashMap<>();
    /** 补过的会话（内存级：重启重来一遍，一次几 KB，不用持久化）。 */
    private final java.util.Set<String> histDone = new java.util.HashSet<>();
    private long histAt = 0;
    private boolean histBusy = false;

    /**
     * 排队补历史。
     *
     * 节奏：8 秒一次、一次一个会话，等回执最多 45 秒（丢了就下一个）。
     * 这是「锦上添花」的请求，宁可慢，也不能把 IM 接口打出风控。
     */
    private void pumpHist(List<Park> all) {
        long now = System.currentTimeMillis();
        if (histWant.isEmpty()) return;
        if (histBusy && now - histAt < 45_000L) return;
        if (now - histAt < 8_000L) return;
        java.util.Iterator<java.util.Map.Entry<String, String>> it = histWant.entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<String, String> e = it.next();
            String key = e.getKey();
            int bar = key.indexOf('|');
            if (bar <= 0) { it.remove(); continue; }
            String acc = key.substring(0, bar), uid = key.substring(bar + 1);
            Park host = null;
            for (Park p : all) {
                if (acc.equals(p.acc) && p.ready && p.web != null) { host = p; break; }
            }
            if (host == null) continue;                  // 这家店没驻留页，等它有页了再说
            Replayer r = Replayer.of(acc);
            if (!r.has(Replayer.HIST)) continue;         // 这个账号还没学到历史模板
            String body = histBody(acc, uid);
            it.remove();
            histDone.add(key);
            if (body == null) {
                android.util.Log.w("wmchat", "补历史跳过 " + e.getValue() + "：" + acc + " 的模板 body 不可用");
                continue;
            }
            histAt = now;
            histBusy = true;
            android.util.Log.d("wmchat", "补历史 " + host.store + " " + e.getValue()
                    + " uid=" + uid);
            r.fireBody(host, Replayer.HIST, body);
            return;
        }
    }

    /**
     * 用页面那一次抓到 body 当骨架，只把「查哪个会话」换掉。
     *
     * svid / chid / pl / od / ai 都是平台自己的常量，从实测样本（files/hist_sample.txt）抄来的，
     * 一个都不改；会话身份只有一个字段：ps[0].u。
     * msgidB 用 Long.MAX = 从最新一条往前翻，msgidS=0 = 不限起点。
     */
    private String histBody(String acc, String uid) {
        String tpl = Replayer.of(acc).template(Replayer.HIST);
        if (tpl == null || tpl.isEmpty()) return null;
        try {
            JSONObject b = new JSONObject(tpl);
            JSONArray ps = b.optJSONArray("ps");
            if (ps == null || ps.length() == 0) return null;
            JSONObject one = ps.optJSONObject(0);
            if (one == null) return null;
            one.put("u", uid);
            one.put("msgidS", 0);
            one.put("msgidB", "9223372036854775807");
            return b.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 历史回来了：把顾客说的最后一句顶到会话预览上。
     *
     * 只认「不是我方发的」（我方消息带 acctId）。平台播报在历史里同样认不出是谁代发的，
     * 会混进来 —— 那也比留一条「订单已完成」强，至少能看见顾客问过什么。
     */
    private void applyHist(Park p, String body, List<Chat> msgs) {
        histBusy = false;
        if (msgs == null || msgs.isEmpty()) {
            android.util.Log.d("wmchat", "历史 0 条（正文解不出）· " + p.store);
            return;
        }
        String uid = "";
        try {
            JSONObject b = new JSONObject(body);
            JSONArray ps = b.optJSONArray("ps");
            if (ps != null && ps.length() > 0) uid = ps.optJSONObject(0).optString("u", "");
        } catch (Throwable ignored) {}
        String say = "";
        for (Chat m : msgs) {
            if (m.mine) continue;
            if (m.preview == null || m.preview.trim().length() < 2) continue;
            say = m.preview.trim();
            break;
        }
        String[] row = uid.isEmpty() ? null : db.chatByUid(p.acc, uid);
        if (row == null) {
            android.util.Log.d("wmchat", "历史 " + msgs.size() + " 条，库里没有 uid=" + uid
                    + " 的会话 · " + p.store);
            return;
        }
        long ts = 0;
        try { ts = Long.parseLong(row[1]); } catch (Exception ignored) {}
        boolean changed = !say.isEmpty() && db.setChatPreview(p.acc, row[0], say, ts);
        android.util.Log.d("wmchat", "历史 " + p.store + " " + row[0] + " 共 " + msgs.size()
                + " 条 → 「" + (say.isEmpty() ? "没找到顾客的话" : say.substring(0, Math.min(36, say.length())))
                + "」" + (changed ? " · 已更新预览" : ""));
    }

    /** 每分钟记一笔自己的流量账：这个数字是「到底省没省」的唯一依据。 */
    private void sampleTraffic() {
        long now = System.currentTimeMillis();
        if (now - trafficAt < TRAFFIC_EVERY) return;
        trafficAt = now;
        long[] t = Traffic.sample(app);
        List<Park> all;
        synchronized (parks) { all = new ArrayList<>(parks.values()); }
        StringBuilder sb = new StringBuilder();
        for (Park p : all) {
            Replayer r = Replayer.of(p.acc);
            sb.append(p.plat).append('·').append(p.store).append('[').append(p.kind).append(']')
              .append(' ').append(r.state(Replayer.ORDER))
              .append('/').append(r.state(Replayer.CHAT));
            if (p.probeOk + p.probeErr > 0) {
                sb.append(" 探针").append(p.probeOk).append("成").append(p.probeErr).append("败");
            }
            sb.append("  ");
        }
        int bad = 0;
        try { bad = db.authBadNames().size(); } catch (Throwable ignored) {}
        android.util.Log.d("wmstat", "规模 账号 " + queue.size() + " · 未登录 " + bad
                + " · 预算 " + parkCap() + " 页 · 可用内存 " + availMb() + "MB");
        android.util.Log.d("wmstat", "流量 今日↓" + Traffic.mb(t[0]) + " ↑" + Traffic.mb(t[1])
                + " · 本分钟↓" + Traffic.mb(t[2]) + " ↑" + Traffic.mb(t[3])
                + " · 驻留页 " + all.size() + " · " + sb);
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Park p : all) {
            if (!seen.add(p.acc)) continue;
            android.util.Log.d("wmstat", "重放 " + p.plat + "·" + p.store + " "
                    + Replayer.of(p.acc).stat());
        }
        /* 每 5 分钟把「哪家店入库了多少会话」写到 files/chats.txt。
           logcat 会被冲掉，入库结果才是事实：用户说「列表只有一家店」时，
           先看这份汇总就能分清是没采到、还是采到了没留下。 */
        if (now - dumpAt > 5 * 60_000L) {
            dumpAt = now;
            try {
                java.io.File f = new java.io.File(app.getExternalFilesDir(null), "chats.txt");
                java.io.Writer w = new java.io.OutputStreamWriter(
                        new java.io.FileOutputStream(f), "UTF-8");
                w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                        java.util.Locale.CHINA).format(new java.util.Date(now)) + "\n");
                w.write(db.chatOverview());
                w.close();
                /* 订单同样留一份：列表按 order_ts 过滤，**入库了不一定看得见**。
                   「订单页怎么没几个单子了」这种问题，靠这份汇总一次就能分清
                   是没采到、被清了，还是 order_ts 没写进去。 */
                java.io.File fo = new java.io.File(app.getExternalFilesDir(null), "orders.txt");
                java.io.Writer wo = new java.io.OutputStreamWriter(
                        new java.io.FileOutputStream(fo), "UTF-8");
                wo.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                        java.util.Locale.CHINA).format(new java.util.Date(now)) + "\n");
                wo.write(db.ordersOverview());
                wo.close();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * 淘宝 IM 面板取样：面板 DOM 结构 + postMessage 事件，原样落到 files/eleme_im.txt。
     *
     * 这一步不解析、不入库，原因很实在：饿了么的会话列表只走 ACCS 长连接，
     * 没有 HTTP 响应可参照，DOM 结构与事件字段**必须**拿真实会话才能定下来。
     * 今天二店的 IM 面板是「当前暂无消息」，空列表里认不出「一条会话长什么样」，
     * 这时候照猜写解析，只会写出一个永远解析 0 条的死代码。
     * 所以先取样：有会话那一刻，样本自动落盘，下一版照着真结构写一次就对。
     */
    private void onElemeIm(Park p, String json) {
        if (p == null || json == null || json.length() < 20) return;
        JSONObject o;
        try { o = new JSONObject(json); } catch (Throwable t) { return; }
        int n = 0;
        JSONArray lists = o.optJSONArray("lists");
        if (lists != null && lists.length() > 0) {
            JSONObject l0 = lists.optJSONObject(0);
            if (l0 != null) n = l0.optInt("n", 0);
        }
        JSONArray ev = o.optJSONArray("ev");
        String txt = o.optString("txt", "");
        if (txt.length() > 90) txt = txt.substring(0, 90);

        /* 真实未读（SDK 自己算的 im.unreadCount）。只认「涨」，不认「平」和「落」：
           采集不点开会话，未读不会因为采集而清零；落了说明用户在别处读过。
           第一次读到只记基线 —— 否则开机那一刻会把历史未读当成新消息播一遍。 */
        int unread = o.optInt("unread", -1);
        if (unread >= 0) {
            Integer old = elemeUnread.get(p.acc);
            elemeUnread.put(p.acc, unread);
            if (old == null) {
                android.util.Log.d("wmim", "淘宝IM未读基线 " + p.store + " = " + unread);
            } else if (unread > old) {
                android.util.Log.d("wmim", "淘宝新消息 未读 " + old + " → " + unread
                        + "（" + p.store + "）");
                Alerts.fire(app, p.acc, p.plat, p.store, "msg", unread - old, true);
            }
        }

        android.util.Log.d("wmim", "淘宝IM取样 " + p.store + " 会话项 " + n
                + " · 未读 " + unread + " · 事件 " + (ev == null ? 0 : ev.length())
                + " · " + txt);
        try {
            java.io.File f = new java.io.File(app.getExternalFilesDir(null), "eleme_im.txt");
            java.io.Writer w = new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(f), "UTF-8");
            w.write("=== " + p.store + " "
                    + new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                    java.util.Locale.CHINA).format(new java.util.Date()) + "\n");
            w.write(json);
            w.write("\n");
            w.close();
        } catch (Throwable ignored) {}
    }

    /** 淘宝未读的水位（按账号）。首次只记基线，见 onElemeIm。 */
    private final java.util.HashMap<String, Integer> elemeUnread = new java.util.HashMap<>();

    private long dumpAt = 0;

    /**
     * 下一家需要建页的店。
     *
     * 需要两页的情况：淘宝的订单页（nr.ele.me）与消息页（im.ele.me）不同源，
     * 京东的订单页（order.jddj.com）与后台（store.jddj.com）也不同源 ——
     * 重放只能在各自的发起页里发，所以这两家各要一个「订单页 + 消息页」。
     */
    private AccountStore.Account nextNeedingPage() {
        long now = System.currentTimeMillis();
        /* ⓪ 有到期待办在等某家店的订单页（AutoPicker 每拍标的「保页面」）：
              先补它。不然轮到这家建页要排很久，点拣货也就一直没机会。 */
        for (AccountStore.Account a : queue) {
            if (!AutoPicker.protectedAcc(a.id)) continue;
            if (parks.containsKey(key(a.id, "o"))) continue;
            if (!buildable(a, now)) continue;
            return a;
        }
        for (AccountStore.Account a : queue) {
            if (!buildable(a, now)) continue;
            if (!parks.containsKey(key(a.id, "o"))) return a;
            if (needsSecondPage(a) && !parks.containsKey(key(a.id, "c"))) return a;
        }
        return null;
    }

    /** 这家店这会儿能不能建页：失败退避 / 学不到模板退避 / 登录失效未到验证时间，都不建。 */
    private boolean buildable(AccountStore.Account a, long now) {
        Long until = buildFail.get(a.id);
        if (until != null && now < until) return false;
        /* 学不到模板的店：按指数退避，别每次开机都拿整页加载去撞（站点改版时会一直撞）。 */
        Long rt = idleRetry.get(a.id);
        if (rt != null && now < rt) return false;
        /* 登录失效的店：整页加载一次 1~3MB，却只能看到登录页。
           下次验证时间记在库里（auth_next），重启也认账 —— 以前只在内存 Map 里，
           一开机全忘，未登录的店每次都被整页加载一遍。 */
        if (db.authBad(a.id) && now < db.authNext(a.id)) return false;
        return true;
    }

    /**
     * 这家店要不要第二个驻留页（消息页）。
     *
     *  · 淘宝/京东：订单页与消息页不同源，重放只能在各自发起页里发 —— 必须常驻；
     *  · 美团：消息接口（api.neixin.cn）由**任意 yiyao 页面**发起都合法，
     *    所以只要学一次模板就够，之后从订单页重放。学习页用完就释放，
     *    否则 9 家店要 18 个 WebView，内存直接爆。
     */
    private boolean needsSecondPage(AccountStore.Account a) {
        /* 2026-12-10 起三家都要消息页：
           美团改走客服工作台的 `dialog/all/query` —— 它回的是**顾客真实那句**，
           而它带签名、外部重放恒返回 code 4，只能由工作台页面自己发，所以必须常驻。
           之前「学一次模板就从订单页重放 chatlist」的路子只能拿到平台播报，顾客原话永远缺。 */
        return true;
    }

    /**
     * 这个规模下能同时驻留几页。
     *
     * 三条约束，取最小：
     *   ① 实际需求（登录中的账号 × 各自页数）—— 未登录的店不占预算；
     *   ② PAGE_MAX —— 12 个账号最坏 20 页；
     *   ③ 可用内存 —— 每页约 130MB，留 600MB 给系统。
     *
     * **内存是硬闸门，优先级高于「一店一页」**（2026-12-10 改）：
     * 原来的写法是 min(cap, max(min(live,cap), byMem)) —— byMem 小于 live 时仍然按 live 开，
     * 等于「内存不够也照开」，注释写的却是「按内存来」。7.9GB 内存那次可用只剩 743MB，
     * 就是被这条撑爆的（三个进程链同时消失）。现在老老实实取 min：
     * 放不下就少开几页，靠 DWELL + 轮转顶住 —— 轮转只影响「多久轮到一次」，
     * 页面被系统杀掉则是全盘重载 + 登录态风险。
     */
    private int parkCap() {
        int need = 0, live = 0;
        for (AccountStore.Account a : queue) {
            if (db.authBad(a.id)) continue;
            live++;
            need += needsSecondPage(a) ? 2 : 1;
        }
        if (live == 0) return 4;
        int cap = Math.max(4, Math.min(need, PAGE_MAX));
        int byMem = (int) Math.max(2, (availMb() - MEM_RESERVE_MB) / PAGE_MEM_MB);
        if (byMem < live) {
            android.util.Log.w("wmc", "内存闸门：可用 " + availMb() + "MB → 只驻留 " + byMem
                    + " 页（登录中 " + live + " 家），其余轮转");
        }
        return Math.min(cap, byMem);
    }

    /** 可用内存（MB），30 秒缓存 —— 它只在算容量时用，不必每拍都问系统。 */
    private long memAt = 0;
    private int memMb = -1;

    private int availMb() {
        long now = System.currentTimeMillis();
        if (memMb >= 0 && now - memAt < 30_000L) return memMb;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    app.getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            memMb = (int) (mi.availMem / 1048576L);
        } catch (Throwable t) {
            memMb = 1024;
        }
        memAt = now;
        return memMb;
    }

    private static String key(String acc, String kind) {
        return acc + "#" + kind;
    }

    /**
     * 淘宝消息页（im.ele.me）必须带 `wxck` —— **这是 2026-12-10 定下来的根因**。
     *
     * im.ele.me 是给商家后台当**子页**设计的：它开屏只做一件事，
     * 监听宿主 postMessage 下来的 `im.sdk.setCookie`，把 payload 交给 getConfig，
     * 成功了才渲染 SDK，否则永远停在「加载中...」（bundle 里那句 `return v ? <SDK/> : <div>加载中...</div>`）。
     *
     * 我们的宿主模拟器（Probes.ELEME_HOST_EMU）回 get.cards / check.visibility 都没问题，
     * 唯独 setCookie 那一脚写的是 `if(ck) reply(...)` —— 地址里没有 wxck 就**一次都不发**，
     * 于是 SDK 拿不到 cookie 对象、不渲染、不建 ACCS 长连接，`消息路[无]` 就一直空。
     * 进店页那条路早就带了（StoreWebActivity 嗅探宿主），常驻采集这条一直没带。
     *
     * wxck 本身**不是凭据**，只是 SDK 在 localStorage 里存登录 token 的**键名**；
     * 实测随便给一个非空值都能自举（localStorage 没命中就走 getLoginToken，
     * im.ele.me 域的 cookie 决定身份）。所以这里用「一店一个稳定键」：
     * 既不依赖宿主先被打开过，也不会两家店互相覆盖 token。
     */
    private String msgUrl(AccountStore.Account a) {
        String u = Platforms.MSG_URLS[a.platform];
        if (a.platform == 1 && u != null && u.contains("im.ele.me") && !u.contains("wxck=")) {
            u += (u.contains("?") ? "&" : "?") + "wxck=" + wxckOf(a.id);
        }
        return u;
    }

    /** 由账号 id 派生稳定 cacheKey（只留安全字符，它会当 localStorage 键名）。 */
    public static String wxckOf(String accId) {
        String h = accId == null ? "0" : accId.replaceAll("[^A-Za-z0-9]", "");
        if (h.length() > 24) h = h.substring(0, 24);
        if (h.isEmpty()) h = "0";
        return "wx_im_" + h;
    }

    // ==================== 建页 ====================

    private void build(AccountStore.Account a) {
        String kind = parks.containsKey(key(a.id, "o")) ? "c" : "o";
        String k = key(a.id, kind);
        if (parks.size() >= parkCap() && !evictFor(k)) {
            return;                       // 没地方放：下一拍再试，别硬撑
        }
        building = k;
        /* 这一拍就是「到点验证」：先把下次时间推后，万一页面白屏没触发判定，
           也不会在 6 小时内反复建页（白屏一次 1~3MB）。 */
        if (db.authBad(a.id)) db.markAuthBad(a.id);
        Park p = new Park();
        p.acc = a.id;
        p.kind = kind;
        p.plat = Platforms.NAMES[a.platform];
        p.platIdx = a.platform;
        p.store = a.name;
        p.token = ++seq;
        /* 美团的「消息页」以前是学一次 chatlist 模板就释放的临时页；现在它是采集顾客原话的
           唯一来源（工作台 dialog/all/query 不能重放），必须和淘宝/京东一样常驻。 */
        p.learnOnly = false;
        Long back = idleBackoff.get(a.id);
        p.idleMs = back == null ? IDLE_KEEP_MS : back;
        p.lastChat = 0;
        p.lastOrder = 0;
        p.lastActive = 0;
        try {
            WebView v = buildWeb(p);
            Profiles.bind(v, a.id);
            p.web = v;
            synchronized (parks) { parks.put(k, p); }
            String url = "c".equals(kind) ? msgUrl(a) : Platforms.ORDER_URLS[a.platform];
            android.util.Log.d("wmc", "建采集页 " + p.plat + "·" + p.store
                    + " → " + url.replaceAll("\\?.*", "").replaceAll("#.*", "#…"));
            v.loadUrl(url);
            /* 页面加载完再等 SETTLE_MS：美团订单 iframe、淘宝 IM 的 SDK 都要先跑一轮才有请求 */
            final long tok = p.token;
            ui.postDelayed(() -> ready(p, tok), SETTLE_MS + 3_000L);
        } catch (Throwable t) {
            android.util.Log.w("wmc", "采集页建不起来 " + p.plat + "·" + p.store + "：" + t);
            building = "";
            destroy(p);
            buildFail.put(a.id, System.currentTimeMillis() + 60_000L);
        }
    }

    private void ready(Park p, long token) {
        building = "";
        if (p.token != token || p.web == null) return;
        p.ready = true;
        p.loadedAt = System.currentTimeMillis();
        /* 主动探针（淘宝 mtop / 京东 tabQuery）不要一上来就打：页面自己的第一轮请求还没发完 */
        p.lastActive2 = System.currentTimeMillis();
        if (p.learnOnly) {
            /* 学模板用的页面：给它 2 分半把会话列表跑出来，然后释放，只留订单页 */
            ui.postDelayed(() -> {
                boolean got = Replayer.of(p.acc).has(Replayer.CHAT);
                android.util.Log.d("wmc", "学模板页释放 " + p.store + "（消息模板 "
                        + (got ? "已学到" : "没学到，20 分钟后再试") + "）");
                if (!got) learnCooldown.put(p.acc, System.currentTimeMillis() + 20 * 60_000L);
                destroy(p);
            }, LEARN_MS);
        }
        /* 取证：美团内信的历史请求靠页面 SDK 算 mtgsig 签名，先看页面里到底暴露了哪个全局。
           只在**消息页**（neixin 请求都从这里发）上探，订单页那个 window 不是同一个上下文。 */
        if (p.plat.equals(Platforms.NAMES[0]) && "c".equals(p.kind) && sigProbe.add(p.store)) {
            eval(p, "(function(){var o=[];try{var g=window.H5guard;if(!g)return 'no-H5guard';"
                    + "for(var k in g){try{o.push(k+':'+typeof g[k]+('/function/i.test(''+typeof g[k])?'/'+g[k].length:''))}catch(e){}}"
                    + "}catch(e){return 'ERR:'+e}return o.join(',')})()",
                    r -> android.util.Log.d("wmdiag", "H5guard " + p.store + " " + r));
        }
        /* 美团：hash 不生效会导致页面停在首页（只发计数、不拉列表），就绪后带它去订单列表。
           每次都点 —— 页面被重载（6 小时/断联自愈）后仍然要回到列表页。 */
        if ("o".equals(p.kind) && p.plat.equals(Platforms.NAMES[0])) {
            eval(p, Probes.MT_OPEN_ORDERS, r -> {
                if ("\"1\"".equals(r)) return;   // 已经点到了
                /* 菜单还没渲染出来：10 秒后再试一次，仍失败就算了（页面自己也可能跳） */
                ui.postDelayed(() -> {
                    if (p.web == null || !p.ready) return;
                    eval(p, Probes.MT_OPEN_ORDERS, null);
                }, 10_000L);
            });
        }
        /* 美团客服工作台：切到「全部接待」，否则页面停在空的「正在接待」组，
           一个顾客会话都发不出来（也就没有原话可采）。切 tab 不会标已读。 */
        if ("c".equals(p.kind) && p.plat.equals(Platforms.NAMES[0])) {
            eval(p, Probes.MT_OPEN_RECEPTION, r -> {
                android.util.Log.d("wmchat", "切全部接待 " + p.store + " → " + r);
                if ("\"1\"".equals(r)) return;
                ui.postDelayed(() -> {
                    if (p.web == null || !p.ready) return;
                    eval(p, Probes.MT_OPEN_RECEPTION, null);
                }, 12_000L);
            });
        }
        eval(p, "try{String(location.origin)}catch(e){''}", r -> {
            p.origin = r == null ? "" : r.replace("\"", "").trim();
            android.util.Log.d("wmc", "采集页就绪 " + p.plat + "·" + p.store + " origin=" + p.origin);
        });
    }

    /**
     * 淘汰一个页面给新页腾位置。
     *
     * 排序不是纯 LRU：**先淘汰消息页，再淘汰订单页**。
     * 订单页是主链路（新单靠它），消息页删了还能靠剩下的页轮转补；
     * 反过来（先踢订单页）就会出现「订单页反复重建、消息页一直占位」的怪现象。
     */
    private boolean evictFor(String want) {
        String victim = null;
        long oldest = Long.MAX_VALUE;
        int bestPri = Integer.MAX_VALUE;
        synchronized (parks) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, Park> e : parks.entrySet()) {
                Park p = e.getValue();
                if (e.getKey().equals(want)) continue;
                /* 有待办在等这家店的订单页：这一轮别淘汰它（淘汰了就永远轮不到点拣货） */
                if (AutoPicker.protectedAcc(p.acc)) continue;
                long at = Math.max(p.lastActive, p.loadedAt);
                /* 刚建的页面不许踢：建成 3.5MB、踢掉再建 3.5MB，抖起来的代价比不采还大 */
                if (now - at < DWELL_MS) continue;
                int pri = "c".equals(p.kind) ? 0 : 1;
                if (pri < bestPri || (pri == bestPri && at < oldest)) {
                    bestPri = pri;
                    oldest = at;
                    victim = e.getKey();
                }
            }
        }
        if (victim == null) return false;
        android.util.Log.d("wmc", "驻留页已满，淘汰 " + victim);
        destroy(parks.get(victim));
        return true;
    }

    private WebView buildWeb(Park p) {
        WebView v = new WebView(app);
        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadsImagesAutomatically(false);   // 采集不看图，省流量
        s.setBlockNetworkImage(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        v.addJavascriptInterface(new Bridge(p), "Waimai");
        v.setWebViewClient(new WebViewClient() {
            /* 埋点闸门：常驻页只留业务请求，性能监控/错误上报一律回空。
               前台进店页（StoreWebActivity）不挂，那里你要看图、要正常操作。 */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                try {
                    return NetGate.gate(req);
                } catch (Throwable t) {
                    return null;
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap fav) {
                try { view.evaluateJavascript(Hook.INSTALL, null); } catch (Throwable ignored) {}
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                try { view.evaluateJavascript(Hook.INSTALL, null); } catch (Throwable ignored) {}
                probeAuth(p, url);
                try { view.evaluateJavascript("try{window.__wxScan&&window.__wxScan()}catch(e){}", null); } catch (Throwable ignored) {}
                /* 淘宝消息独立页要先「扮宿主」才肯渲染列表（见 Probes.ELEME_HOST_EMU），
                   不然它永远停在加载中，会话接口一个都不发。 */
                if (url != null && url.contains("im.ele.me")) {
                    try { view.evaluateJavascript(Probes.ELEME_HOST_EMU, null); } catch (Throwable ignored) {}
                    ui.postDelayed(() -> {
                        if (p.web == view) eval(p, Probes.ELEME_HOST_EMU, null);
                    }, 1500);
                }
                /* 京东订单：只能在 store.jddj.com 里用 location.href 跳过去
                   （顶层 loadUrl 那个地址白屏，旧版真机实测 bodyLen=2）。 */
                if ("o".equals(p.kind) && p.plat.equals(Platforms.NAMES[2])
                        && url != null && url.contains("store.jddj.com")) {
                    view.evaluateJavascript("location.href='" + Platforms.JD_ORDER_DEEP + "'", null);
                }
                /* 轻扫 iframe：美团订单模块在同源 iframe 里，早挂早抓到第一轮请求 */
                for (int ms : new int[]{300, 900, 1800, 3000}) {
                    ui.postDelayed(() -> {
                        if (p.web != view) return;
                        try { view.evaluateJavascript("try{window.__wxScan&&window.__wxScan()}catch(e){}", null); } catch (Throwable ignored) {}
                    }, ms);
                }
            }
        });
        try { WebView.setWebContentsDebuggingEnabled(true); } catch (Throwable ignored) {}
        return v;
    }

    /**
     * 这个 URL 是不是平台登录页。
     *
     * 只认「host 是登录域」或「path 以 /login 开头 / 锚点 #/login」——
     * 以前用 u.contains("login") 太宽了：正常页面的回调参数（?redirect=login_cb）、
     * cookie 名、埋点路径都可能带 login，一误判就把一家好店停采 6 小时。
     */
    private static boolean isLoginUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(java.util.Locale.ROOT);
        if (u.isEmpty() || u.startsWith("about:") || u.startsWith("data:")) return false;
        int p = u.indexOf("://");
        String rest = p < 0 ? u : u.substring(p + 3);
        int sl = rest.indexOf('/');
        String host = sl < 0 ? rest : rest.substring(0, sl);
        String path = sl < 0 ? "" : rest.substring(sl);
        if (host.contains("passport") || host.startsWith("login.") || host.startsWith("signin.")
                || host.contains("login.") && (host.startsWith("login") || host.startsWith("sso"))) {
            return true;
        }
        return path.startsWith("/login") || path.startsWith("/signin")
                || path.startsWith("/sign_in") || path.startsWith("/sso")
                || path.contains("/login?") || path.contains("#/login")
                || path.contains("/passport/");
    }

    /**
     * 这个 URL 是不是该平台的**业务页**（登录成功后必然落在这里）。
     *
     * 与 {@link #isLoginUrl} 成对：一个判「掉登录」，一个判「已登录」。
     * 只按平台主域后缀判断 —— 换店铺、换账号、换子域名都成立，
     * 不依赖任何具体路径或写死的地址。
     */
    private static final String[][] BIZ_DOMAINS = {
            {"meituan.com", "dianping.com", "sankuai.com"},          // 美团
            {"ele.me", "taobao.com", "tmall.com", "alibaba.com"},    // 淘宝闪购（原饿了么）
            {"jddj.com", "jd.com"},                                  // 京东秒送
    };

    private static boolean isBizUrl(int platform, String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(java.util.Locale.ROOT);
        if (u.isEmpty() || u.startsWith("about:") || u.startsWith("data:")
                || u.startsWith("chrome")) return false;
        if (isLoginUrl(u)) return false;
        int p = u.indexOf("://");
        if (p < 0) return false;
        String rest = u.substring(p + 3);
        int sl = rest.indexOf('/');
        String host = sl < 0 ? rest : rest.substring(0, sl);
        int colon = host.indexOf(':');
        if (colon > 0) host = host.substring(0, colon);
        if (platform < 0 || platform >= BIZ_DOMAINS.length) return false;
        for (String d : BIZ_DOMAINS[platform]) {
            if (host.equals(d) || host.endsWith("." + d)) return true;
        }
        return false;
    }

    private static String hostOf(String url) {
        if (url == null) return "";
        int p = url.indexOf("://");
        String rest = p < 0 ? url : url.substring(p + 3);
        int sl = rest.indexOf('/');
        return sl < 0 ? rest : rest.substring(0, sl);
    }

    /**
     * 前台进店页用：任何一次页面加载完成后校正一次登录态。
     *
     * 这是「用户手动登录成功」唯一的入口 —— 常驻采集页在 auth_bad=1 时根本不建页
     * （nextNeedingPage 直接跳过），所以它自己永远没机会发现「其实已经登好了」。
     */
    public static void checkAuthUrl(String accId, int platform, String url) {
        Collector c = I;
        if (c == null || accId == null || accId.isEmpty() || url == null) return;
        if (isLoginUrl(url)) {
            if (!c.db.authBad(accId)) {
                c.db.markAuthBad(accId);
                android.util.Log.d("wmauth", "前台页 登录已失效：" + accId + "（" + hostOf(url) + "）");
            }
            return;
        }
        if (isBizUrl(platform, url) && c.db.clearAuthBadIfBad(accId)) {
            notifyLoginOk(accId);
            android.util.Log.d("wmauth", "前台页 已恢复登录：" + accId + "（" + hostOf(url) + "）");
        }
    }

    /**
     * 判定「这家店被踢回登录页」。
     *
     * 这是登录态与台账之间唯一的连接点：不判这一下，采集器抓了个空只会静默返回 0，
     * 界面继续显示上一次成功抓到的数据，用户根本看不出它已经三天没更新了（假实时）。
     *
     * 2026-12-11 补齐反方向：**落在业务域 = 这次验证通过**，立刻清掉失效标记。
     * 原来只有「见到登录页 → 置位」这半边，登录成功没人清，标记就一直挂着。
     */
    private void probeAuth(final Park p, String url) {
        if (p == null || p.acc.isEmpty()) return;
        String u = url == null ? "" : url;
        if (isLoginUrl(u)) {
            db.markAuthBad(p.acc);
            android.util.Log.d("wmauth", p.plat + "·" + p.store + " 登录已失效（url=" + url + "）");
            return;
        }
        AccountStore.Account a0 = acc(p.acc);
        int plat = a0 == null ? -1 : a0.platform;
        boolean biz = isBizUrl(plat, u);
        if (biz && db.clearAuthBadIfBad(p.acc)) {
            android.util.Log.d("wmauth", p.plat + "·" + p.store + " 已恢复登录（" + hostOf(u) + "）");
        }
        final WebView v = p.web;
        if (v == null) return;
        /* 落在业务域就说明登录态有效，不再拿「页面里有没有密码框」去猜 ——
           美团后台的改密弹层即使不显示，元素也有尺寸，会一直误判成失效。 */
        if (biz) return;
        try {
            v.evaluateJavascript("(function(){try{var a=document.querySelectorAll('input[type=password]');"
                    + "for(var i=0;i<a.length;i++){var e=a[i],r=e.getBoundingClientRect();"
                    + "if(r.width<=20||r.height<=8)continue;"
                    + "if(r.bottom<=0||r.top>=innerHeight||r.right<=0||r.left>=innerWidth)continue;"
                    + "var s=getComputedStyle(e);"
                    + "if(s.visibility==='hidden'||s.display==='none'||parseFloat(s.opacity)<0.1)continue;"
                    + "if(!e.offsetParent&&s.position!=='fixed')continue;"
                    + "return '1'}return '0'}catch(e){return '0'}})()",
                    r -> {
                        if (!"\"1\"".equals(r)) return;
                        db.markAuthBad(p.acc);
                        android.util.Log.d("wmauth", p.plat + "·" + p.store + " 登录已失效（页面有可见密码框）");
                    });
        } catch (Throwable ignored) {}
    }

    private void destroy(Park p) {
        if (p == null) return;
        p.ready = false;
        p.token = -1;
        synchronized (parks) { parks.remove(key(p.acc, p.kind)); }
        WebView v = p.web;
        p.web = null;
        if (v == null) return;
        try { v.stopLoading(); } catch (Throwable ignored) {}
        try { v.loadUrl("about:blank"); } catch (Throwable ignored) {}
        try { v.destroy(); } catch (Throwable ignored) {}
    }

    private void destroyAll() {
        List<Park> all;
        synchronized (parks) {
            all = new ArrayList<>(parks.values());
        }
        for (Park p : all) destroy(p);
        synchronized (parks) { parks.clear(); }
        building = "";
    }

    // ==================== 探测 ====================

    private void probe(Park p) {
        if (p == null || !p.ready || p.web == null) return;
        AccountStore.Account a = acc(p.acc);
        if (a == null) { destroy(p); return; }          // 店已被删

        long now = System.currentTimeMillis();
        /* 前台正在看这家店：界面那套已经在拉，这边跳过（同一账号两个窗口抢接口，
           流量翻倍，有的平台还会把先前的登录态挤掉）。但只跳 3 拍，第 4 拍必探一次 ——
           用户可能停在商品页/评价页，那页根本不拉订单接口，全靠这一下兜底。 */
        if (p.acc.equals(frontAcc)) {
            int n = skipCount.get(p.acc) == null ? 0 : skipCount.get(p.acc);
            if (n < SKIP_MAX) {
                skipCount.put(p.acc, n + 1);
                return;
            }
            skipCount.put(p.acc, 0);
            android.util.Log.d("wmc", "前台店兜底探测 " + p.store);
        }
        p.lastActive = now;
        /* 确认是登录页：这张页留着没用（既采不到数据，还一直跑登录页的埋点），直接释放 */
        if (db.authBad(p.acc) && !p.learnOnly) {
            android.util.Log.d("wmc", "释放登录失效的采集页 " + p.store);
            db.markAuthBad(p.acc);
            destroy(p);
            return;
        }

        /* 重载条件（只重载，不换 WebView，登录态不动）：
           ① 页面活了 6 小时 —— 防状态烂掉；
           ② 有模板、但 12 分钟没一次成功回执 —— 登录掉了/白页/钩子被刷掉，立刻救；
           ③ 一条模板都学不到 —— 半小时一次，别拿 3.5MB 去撞墙。 */
        Replayer rp0 = Replayer.of(p.acc);
        boolean hasTmpl = rp0.has(Replayer.ORDER) || rp0.has(Replayer.CHAT) || rp0.has(Replayer.COUNT);
        /* 页面分两类，判「死活」的判据不能混：
           · 自刷页（美团）：页面自己发请求、我方拦截重放 → 一加载就有模板，用模板判断最准；
           · 探针页（淘宝、京东）：数据由我方注入脚本主动去拿，页面本身**不产生可重放模板**
             （淘宝消息走 ACCS 长连接一条 HTTP 都没有；京东 store.jddj.com 首屏不拉订单）。
           拿「无模板」去判探针页是废页，是错的。2026-12-11 真机日志实证：
             18:13:55 建采集页 京东秒送·京东账户 → store.jddj.com
             18:14:05 采集页就绪 京东秒送·京东账户 origin=https://order.jddj.com
             18:29:09 无模板页释放 京东账户（o，退避 30 分钟）      ← 建好整 15 分钟被判废
             18:29:21 无模板页释放 京东账户（c，退避 30 分钟）
           而且退避是 idleMs*2 指数增长（90→180→240 分钟，封顶 4 小时），
           等于京东订单采集会自己慢慢停摆，最长 4 小时才探一次 —— 这不是「省资源」，是漏单。
           改判据：探针页看「最近有没有成功回执」(p.lastOk)，不看有没有模板。 */
        boolean probePage = a.platform != 0;
        if (hasTmpl) {
            /* 学到模板了：退避归零，下次「学不到」重新从 30 分钟算起 */
            idleBackoff.remove(p.acc);
            idleRetry.remove(p.acc);
        } else if (!p.learnOnly && !probePage && now - p.loadedAt > IDLE_DROP_MS) {
            /* 建页 15 分钟一条模板都没学到：这张页是「废页」——不占位，退避后再试。
               12 个账号时位子很贵，不能让它把能采的店挤出去。 */
            long next = Math.min(p.idleMs * 2, IDLE_MAX_MS);
            idleBackoff.put(p.acc, next);
            idleRetry.put(p.acc, now + p.idleMs);
            android.util.Log.d("wmc", "无模板页释放 " + p.store + "（" + p.kind
                    + "，退避 " + (p.idleMs / 60000) + " 分钟）");
            destroy(p);
            return;
        }
        /* 消息页（淘宝 im.ele.me / 京东 store.jddj.com 的客服浮窗）单独定周期：它们学不到模板，
           但「重载一次 = 长连接重连 = 平台重发一次全量 sync」，会话列表能补全，所以不能永不重载。
           反过来也不能按定时器硬刷 —— 每刷一次就断一次长连接，正在推的增量消息会丢。
           正确判据：一帧（sync/增量）都没来才是死了；帧一直在就只在 3 小时后补一次全量。 */
        boolean imPage = (a.platform == 1 || a.platform == 2) && "c".equals(p.kind);
        boolean stale;
        if (imPage) {
            long since = p.lastIm > 0 ? now - p.lastIm : now - p.loadedAt;
            stale = since > IDLE_RELOAD_MS || now - p.loadedAt > 3 * 3600_000L;
        } else if (probePage) {
            /* 探针页：探针 10 分钟一拍，STALE_MS(25 分钟) ≈ 2.5 拍。
               有过成功回执就按「多久没成功」判；从没成功过（刚建页 / 白页）给 30 分钟缓一次。 */
            stale = p.lastOk > 0 ? now - p.lastOk > STALE_MS : now - p.loadedAt > IDLE_RELOAD_MS;
        } else {
            stale = hasTmpl ? (p.lastOk > 0 ? now - p.lastOk > STALE_MS
                    : now - p.loadedAt > STALE_MS) : (now - p.loadedAt > p.idleMs);
        }
        if (now - p.loadedAt > RELOAD_MS || stale) {
            android.util.Log.d("wmc", "重载采集页 " + p.store + "（"
                    + (now - p.loadedAt) / 1000 + "s 未刷新）");
            p.loadedAt = now;
            p.lastOk = now;
            p.ready = false;
            final long tok = p.token;
            String url = "c".equals(p.kind) ? msgUrl(a) : Platforms.ORDER_URLS[a.platform];
            try { p.web.loadUrl(url); } catch (Throwable ignored) {}
            ui.postDelayed(() -> ready(p, tok), SETTLE_MS);
            return;
        }

        Replayer r = rp0;
        boolean orderPage = "o".equals(p.kind);

        /* ① 美团「新单数」：93 字节，每拍都问。它才是「秒级发现新单」的主力。 */
        if (r.has(Replayer.COUNT)) r.fire(p, Replayer.COUNT);

        /* ② 订单详情：有单信号立刻拉；没有信号也到点兜底一次 */
        if (orderPage && r.has(Replayer.ORDER)
                && (p.wantDetail || now - p.lastOrder >= ORDER_EVERY)) {
            if (r.fire(p, Replayer.ORDER) == 1) {
                p.lastOrder = now;
                p.wantDetail = false;
            }
        }

        /* ②b 美团主动直拉今日列表（2026-12-19，移植电脑版 3.1.4）：
           三店 15:57 的单拖到 17:17 才入库，根因是「近 7 天 0 单的店学不到订单模板」
           （页面拉到的列表 0 条、586B，模板记忆要求 ≥1 条；新单数报 >0 也没东西可重放）。
           这里不再赌模板：同源 fetch 直接拉今日列表 —— 0 单时 586B，有单约 18KB。
           有信号（新单数/推送/响铃）立刻拉（最短隔 15 秒），没信号每 2 分钟兜底一次。 */
        if (p.activePulling && now - p.lastActivePull > 20_000L) p.activePulling = false;   // 回执丢了也别卡死
        if (orderPage && a.platform == 0 && !p.activePulling
                && now - p.lastActivePull >= MT_PULL_MIN_GAP
                && (p.wantDetail || now - p.lastActivePull >= MT_PULL_EVERY)) {
            p.lastActivePull = now;
            p.activePulling = true;
            eval(p, Probes.MT_TODAY_PULL, null);
        }

        /* ③ 会话。
         *   美团：改走工作台的 `dialog/all/query`（真实原话）。那个接口带 mtgsig 签名，
         *         外部重放恒返回 code 4，唯一办法是让页面自己发 —— 切一次「全部接待」tab 即可。
         *         所以订单页不再重放 chatlist（只给播报，纯花流量），消息页定时点 tab 刷新。
         *   淘宝/京东：页面自己不拉，靠重放模板。 */
        boolean mt = p.plat.equals(Platforms.NAMES[0]);
        if (mt) {
            if (!orderPage && now - p.lastChat >= CHAT_EVERY) {
                p.lastChat = now;
                eval(p, Probes.MT_OPEN_RECEPTION,
                        r2 -> android.util.Log.d("wmchat", "刷新工作台 " + p.store + " → " + r2));
            }
        } else if (p.plat.equals(Platforms.NAMES[1]) && !orderPage) {
            /* 淘宝 IM 是 ACCS 长连接（wss://ws-msgacs.m.taobao.com，帧是二进制 protobuf），
               会话列表从不经过 XHR/fetch —— 没有可拦的响应，重放也无从谈起。
               唯一读得到的只有面板自己的 DOM 和它发给宿主的 postMessage，
               而这两样都只在「真有会话」时才非空，所以先按分钟取样落盘。 */
            if (now - p.lastChat >= CHAT_EVERY) {
                p.lastChat = now;
                /* 先切「全部」页签再扫：默认停在「需回复」，而那页只列待回复的，
                   历史/已回复的会话看不见 —— 扫出来的条数会偏少。 */
                eval(p, Probes.ELEME_TAB_ALL, null);
                ui.postDelayed(() -> eval(p, Probes.ELEME_IM_SCAN, v -> onElemeIm(p, v)), 900);
            }
        } else if (r.has(Replayer.CHAT) && now - p.lastChat >= CHAT_EVERY) {
            if (r.fire(p, Replayer.CHAT) == 1) p.lastChat = now;
        }

        /* ④ 淘宝/京东：页面自己不拉订单列表，得主动探（见 Probes 头部说明）。
           推送来了一律提前探一次 —— 真新单到了还等 5 分钟，就等于没提醒。 */
        boolean probeNow = now - p.lastActive2 >= ACTIVE_EVERY
                || (p.wantProbe && now - p.lastActive2 >= PROBE_MIN_GAP);
        if (orderPage && probeNow) {
            p.lastActive2 = now;
            p.wantProbe = false;
            String cur = "";
            try { cur = p.web.getUrl(); } catch (Throwable ignored) {}
            if (a.platform == 1) {
                android.util.Log.d("wmc", "探针 el 发起 " + p.store + " @" + cur);
                /* cutoff 一起传进页面：翻到「最旧一单早于 7 天」就停，不再白翻后面的历史页。 */
                eval(p, Probes.elProbe(Db.dayStart(RANGE_DAYS)), null);
            } else if (a.platform == 2) {
                /* 京东三路分发（照老版 sendJd 原样搬）：
                   订单页 → 同源 fetch；
                   商家后台 → 页面内 location.href 跳过去（顶层 loadUrl 白屏）；
                   别的地方 → 多半被风控踢回登录/风控页，回后台首页重来。
                   以前只在 onPageFinished 里跳一次，跳失败就永远「探针未就位」。 */
                if (cur != null && cur.contains("order.jddj.com")) {
                    /* 窗口按「这家店在本机有没有成功采过」判，而不是按「本进程探过几次」——
                       后者只看内存，一重启又回 7 天，每次开机都把 7 天的单重扫一遍。
                       现在的口径：装机/新增门店（last_ok=0）补 7 天历史；
                       之后每次冷启动只补 1 天（用户口径：重启后拉 1 天就够）。
                       tabQuery 每条都带完整明细，7 天窗 × 5 分钟一次是纯浪费流量。 */
                    int win = db.lastOk(p.acc) == 0 ? 7 : 1;
                    android.util.Log.d("wmc", "探针 jd 发起 " + p.store + " @" + cur
                            + " 窗口 " + win + "天");
                    eval(p, Probes.jdProbe(win), null);
                } else if (cur == null || cur.contains("store.jddj.com")) {
                    if (now - p.lastJump >= JUMP_GAP) {
                        p.lastJump = now;
                        android.util.Log.d("wmc", "京东跳订单页 " + p.store + " @" + cur);
                        eval(p, "location.href='" + Platforms.JD_ORDER_DEEP + "'", null);
                    }
                } else {
                    if (now - p.lastJump >= JUMP_GAP) {
                        p.lastJump = now;
                        android.util.Log.w("wmc", "京东页面跑偏，回后台首页 " + p.store + " @" + cur);
                        eval(p, "location.href='" + Platforms.ORDER_URLS[2] + "'", null);
                    }
                }
            }
        }

        /* ⑤ 美团：近 7 天窗口必须由页面自己拉（见 RANGE_EVERY 的说明）。
           这一步以前只写在前台进店页（StoreWebActivity.meituanRange），常驻页从不做，
           于是后台永远只看到页面默认的「今日」—— 今日 0 单，库里就 0 单，
           7 天里的历史单一单也进不来。京东有 jdProbe(win)、淘宝有 EL_PROBE，
           三个平台里唯独美团缺这一环，做出来的效果就成了「某家店有单、某家店没单」。
           现在补齐，口径与另外两家一致：窗口由采集器主动拉，页面只负责签名。 */
        if (orderPage && a.platform == 0 && !p.acc.equals(frontAcc)) {
            /* 没成功过就 90 秒后重试（页面刚建时日历往往还没渲染好），成功过才按 10 分钟节拍 */
            long gap = p.lastRangeOk > 0 ? RANGE_EVERY : 90_000L;
            if (now - p.lastRange >= gap) {
                p.lastRange = now;
                android.util.Log.d("wmc", "美团拉近" + RANGE_DAYS + "天 " + p.store);
                eval(p, Probes.mtPullRange(RANGE_DAYS), null);
            }
        }
    }

    // ==================== 美团：近 7 天区间 ====================
    // 具体点选逻辑全在页面里（Probes.mtPullRange）：
    //   常驻采集页是**没挂到窗口**的 WebView，evaluateJavascript 的回调在页面导航/重绘
    //   期间会丢（实测：链式回调走了第一步就再没有下文，日志全空）。
    //   所以整段做成「一次注入 + 页面内 setTimeout 自己走完」，结果通过 Waimai.fp 回传，
    //   不依赖任何 Java 回调。

    private void eval(Park p, String js, ValueCallback<String> cb) {
        WebView v = p == null ? null : p.web;
        if (v == null) return;
        try { v.evaluateJavascript(js, cb); } catch (Throwable ignored) {}
    }

    /** Park 自己要能当 {@link Replayer.Host}：界面与常驻共用一套重放。 */
    private final class Park implements Replayer.Host, AutoPicker.Host {
        WebView web;
        String acc = "";
        String kind = "o";
        String plat = "";
        int platIdx = 0;                    // 平台索引（0=美团 1=淘宝 2=京东），给 AutoPicker 分派用
        String store = "";
        String origin = "";
        boolean ready = false;
        long token = 0;
        long loadedAt = 0;
        long lastActive = 0;
        long lastOk = 0;
        long lastOrder = 0;
        long lastChat = 0;
        long lastIm = 0;                    // 上次收到 IM 长连接帧的时间（淘宝：长连接活着的证据）
        long lastActive2 = 0;
        long lastRange = 0;                 // 上次拉「近 N 天区间」的时间（美团）
        long lastRangeOk = 0;               // 上次区间拉取**成功**的时间（成功前 90 秒重试）
        boolean wantDetail = false;
        boolean wantProbe = false;          // 收到推送：下一拍提前探一次
        long lastJump = 0;                  // 上次京东跳转/回首页的时间
        long lastPickTry = 0;               // 上次尝试代点「拣货完成」的时间（自动拣货）
        long lastActivePull = 0;            // 上次美团主动直拉今日列表的时间（2026-12-19）
        boolean activePulling = false;      // 主动直拉正在路上（防重入）
        int probeOk = 0, probeErr = 0;      // 主动探针（淘宝 mtop / 京东 tabQuery）的成功/失败次数
        boolean learnOnly = false;
        long idleMs = IDLE_KEEP_MS;

        @Override
        public void eval(String js, ValueCallback<String> cb) {
            Collector.this.eval(this, js, cb);
        }

        @Override
        public boolean live() {
            WebView v = web;
            if (v == null) return false;
            try {
                String u = v.getUrl();
                return u != null && u.startsWith("http");
            } catch (Throwable t) {
                return false;
            }
        }

        // ===== AutoPicker.Host：只把代点要用的四样东西递出去 =====

        @Override
        public WebView web() {
            return web;
        }

        @Override
        public String account() {
            return acc;
        }

        @Override
        public String storeName() {
            return store;
        }

        @Override
        public long lastTryAt() {
            return lastPickTry;
        }

        @Override
        public void lastTryAt(long ms) {
            lastPickTry = ms;
        }

        @Override
        public int platform() {
            return platIdx;
        }
    }

    // ==================== 入库 ====================

    /**
     * 每张采集页一个桥：**账号必须绑死在桥上**。
     *
     * 常驻采集同时驻留了好几家店，以前用一个共享的 curAcc —— 谁最后加载就是谁，
     * 别的页回包会被记到这家店头上（串店）。现在回包自带归属，不存在这个问题。
     */
    private class Bridge {
        private final Park p;
        private long lastLog = 0;
        private String lastOrderSig = "", lastChatSig = "";
        private final java.util.Map<String, Integer> diag = new java.util.HashMap<>();

        Bridge(Park p) { this.p = p; }

        @JavascriptInterface
        public String ping() { return "collector"; }

        @JavascriptInterface
        public void net(String kind, String payload) {
            if (payload == null || payload.length() < 40) return;
            /* 兜底：真数据没有几 MB 的，超了先丢，避免一次畸形响应把内存顶爆。
               会话列表是唯一可能撞到这条线的接口（几十个会话 + base64），
               真被它丢过就再也说不清「为什么列表不更新」，所以留下痕迹。 */
            if (payload.length() > 600_000) {
                if (payload.contains("chatlist") || payload.contains("history/chat")) {
                    android.util.Log.w("wmchat", "超大响应被丢 " + payload.length() + "B "
                            + (payload.contains("chatlist") ? "chatlist" : "history"));
                }
                return;
            }
            try {
                JSONObject o = new JSONObject(payload);
                String text = o.optString("text", "");
                if (text.length() < 30) return;
                /* 静态资源不是数据：京东 IM 的 CDN 域名里带 "miaosongim"，被 URL 规则误判成聊天，
                   实测每轮都在解析一个 3MB 的 shared.prod.*.js —— 白烧 CPU，还拖慢这一轮。 */
                String u = o.optString("url", "").toLowerCase();
                if (u.endsWith(".js") || u.endsWith(".css") || u.endsWith(".png")
                        || u.endsWith(".jpg") || u.endsWith(".jpeg") || u.endsWith(".webp")
                        || u.endsWith(".svg") || u.endsWith(".woff") || u.endsWith(".woff2")
                        || u.contains("/assets/")) {
                    return;
                }
                /* 会话历史：URL / 签名 / 头都照抄页面这一次，body 待会儿再换成目标会话。
                   每次都覆盖 —— URL 里的 mtgsig 带时间戳，越新越保险。
                   这一步是「补顾客原话」的地基：没有它就只能看平台播报。 */
                if (o.optString("url", "").contains("history/chat")) {
                    Replayer.of(p.acc).rememberRaw(Replayer.HIST,
                            o.optString("url", ""), o.optString("method", ""),
                            o.optString("po", ""), o.optJSONObject("headers"),
                            o.optString("body", ""));
                    android.util.Log.d("wmchat", "记住历史模板 " + p.store + " body="
                            + o.optString("body", ""));
                }
                long now = System.currentTimeMillis();
                if (now - lastLog > 3000) {
                    lastLog = now;
                    android.util.Log.d("wmc", "收到 " + p.plat + "·" + p.store + " " + kind + " "
                            + text.length() + "B · " + o.optString("url", "").replaceAll("\\?.*", ""));
                }
                /* 轻探针不是「订单响应」，解析出来 0 条也不能丢：它的价值在重放，
                   所以不管 parse 出几条，先把模板记下来（老版 93B count 接口就是这么用的）。 */
                if ("mt.order".equals(kind) && Replayer.isCountUrl(o.optString("url", ""))) {
                    remember(Replayer.ORDER, o, 1);
                }
                if (("mt.order".equals(kind) || "chat".equals(kind)) && diag.size() < 8) {
                    /* 临时诊断：每个不同的接口各打一份正文样张，用来看轻量接口里到底有什么
                       （老版 4.1.2 靠 93B 的 order/list/count 里的 order_new 做秒级探测）。 */
                    String key = o.optString("url", "").replaceAll("\\?.*", "");
                    if (!diag.containsKey(key)) {
                        diag.put(key, 1);
                        android.util.Log.d("wmdiag", "样张 " + key + " → "
                                + text.substring(0, Math.min(700, text.length())));
                    }
                }
                if ("mt.order".equals(kind)) {
                    /* 同一份响应反复上报（页面轮询/重复渲染）直接丢：不解析、不入库、不算新增 */
                    if (same(lastOrderSig, text)) return;
                    lastOrderSig = sig(text);
                    List<Order> orders = Hook.parseOrders(text);
                    remember(Replayer.ORDER, o, orders == null ? 0 : orders.size());
                    ingestOrders(p, orders);
                } else if ("chat".equals(kind)) {
                    /* 美团客服工作台的会话列表（dialog/all/query）：这是**真实对话的最后一句**，
                       和 neixin chatlist 的「平台播报」不是一回事。同一个账号两边都会报，
                       但名字体系不同（工作台 `L**` / neixin「顾客 7408」），混着入库会把同一个人
                       裂成两条，所以美团这边的 chatlist 通道整条停用（见下面的判断）。 */
                    String cu = o.optString("url", "");
                    if (cu.contains("implatform/dialog")) {
                        if (same(lastChatSig, text)) return;
                        lastChatSig = sig(text);
                        List<Chat> chats = Hook.parseDialogs(text);
                        android.util.Log.d("wmchat", "工作台 " + p.plat + "·" + p.store + " "
                                + text.length() + "B → 解析 " + (chats == null ? 0 : chats.size()) + " 条");
                        ingestChats(p, chats);
                        return;
                    }
                    /* 美团只认工作台。neixin 的 chatlist 回的是平台按订单状态代发的播报
                       （「订单已送达，麻烦给个好评…」），而且会话名是「顾客 7228」/脱敏昵称两套 ——
                       混进来就会和工作台的「L** 1454」并排显示成两个顾客。
                       实测两者同一批会话，所以这里整条通道关掉，不留稀释。 */
                    if (p.plat.equals(Platforms.NAMES[0])) return;
                    /* 历史响应和会话列表同源同 kind（URL 都含 history/chat 或 chatlist），
                       必须按 URL 分开：历史里没有 tailNumber，当会话列表解析永远是 0 条。 */
                    if (cu.contains("history/chat")) {
                        applyHist(p, o.optString("body", ""), Hook.parseNeixinHistory(text));
                        return;
                    }
                    if (same(lastChatSig, text)) return;
                    lastChatSig = sig(text);
                    List<Chat> chats = Hook.parseChats(text);
                    /* 「二店提示了消息、列表里却只有一店」这种问题，
                       以前日志只有一句「收到 chat 322KB」—— 到底解析出 0 条还是 40 条，
                       是响应变了还是解析器不认，全看不出来。这行必须留。 */
                    android.util.Log.d("wmchat", "采集 " + p.plat + "·" + p.store + " "
                            + text.length() + "B → 解析 " + (chats == null ? 0 : chats.size()) + " 条"
                            + ((chats == null || chats.isEmpty())
                            ? " · " + o.optString("url", "").replaceAll("\\?.*", "") : ""));
                    remember(Replayer.CHAT, o, chats == null ? 0 : chats.size());
                    ingestChats(p, chats);
                }
            } catch (Throwable ignored) {}
        }

        /** 记下「哪个请求真的能抓到数据」，供重放 */
        private void remember(String kind, JSONObject o, int size) {
            if (size < 1) return;
            Replayer.of(p.acc).remember(kind,
                    o.optString("url", ""), o.optString("method", ""),
                    o.optString("po", ""), o.optJSONObject("headers"),
                    o.optString("body", ""), size);
        }

        @JavascriptInterface
        public void fp(String json) {
            if (json == null || json.length() < 20) return;
            try {
                JSONObject o = new JSONObject(json);
                String k = o.optString("k", "");
                /* 美团区间拉取的回执（页面内自己走完，见 Probes.mtPullRange）。
                   成功才把节拍退到 10 分钟；失败留 90 秒重试，别让一家店卡住一整轮。 */
                if ("mtpull".equals(k)) {
                    boolean ok = o.optInt("ok", 0) == 1;
                    if (ok) p.lastRangeOk = System.currentTimeMillis();
                    android.util.Log.d("wmc", "美团区间 " + p.store + " → " + json);
                    return;
                }
                if ("mtoday".equals(k)) {
                    /* 美团主动直拉今日列表的回包（Probes.MT_TODAY_PULL） */
                    p.activePulling = false;
                    if (o.optInt("ok", 0) != 1) {
                        android.util.Log.d("wmc", "主动拉单失败 " + p.store + "：" + o.optString("err", "?"));
                        return;
                    }
                    String body = o.optString("body", "");
                    List<Order> got = Hook.parseOrders(body);
                    long tt = System.currentTimeMillis();
                    p.lastOrder = tt;
                    p.wantDetail = false;
                    android.util.Log.d("wmc", "主动拉单 " + p.plat + "·" + p.store + " → "
                            + (got == null ? 0 : got.size()) + " 条 " + body.length() + "B");
                    if (got != null) ingestOrders(p, got);
                    return;
                }
                if ("replay".equals(k)) {
                    /* 轻探针回包：美团新单数。order_new > 0 就立刻把订单详情拉一次。 */
                    if (o.optInt("code", 0) != 200) return;
                    p.lastOk = System.currentTimeMillis();
                    if (!Replayer.COUNT.equals(o.optString("tag", ""))) return;
                    int n = -1;
                    try {
                        JSONObject r = new JSONObject(o.optString("d", "{}"));
                        JSONObject data = r.optJSONObject("data");
                        if (data != null) {
                            /* 老接口（order/list/count）的字段 */
                            if (data.has("order_new")) n = data.optInt("order_new", -1);
                            /* 现役接口（order/list/interval）的字段：待确认的新单 + 处理中的单 */
                            JSONObject ch = data.optJSONObject("dataChannel");
                            if (ch != null) {
                                int a = ch.optInt("order_new_count", 0);
                                int b = ch.optInt("order_processing_count", 0);
                                n = Math.max(n, a + b);
                            }
                        }
                    } catch (Throwable ignored) {}
                    if (n > 0) {
                        p.wantDetail = true;
                        android.util.Log.d("wmc", p.plat + "·" + p.store + " 新单数=" + n + "，拉详情");
                    }
                    return;
                }
                if ("el".equals(k) || "jd".equals(k)) {
                    int ok = o.optInt("ok", 0);
                    if (ok == -1) {                       // 还没跳到订单页
                        android.util.Log.d("wmc", "探针(" + k + ")未就位 " + p.store
                                + " @" + o.optString("url", o.optString("err", "")));
                        return;
                    }
                    if (ok != 1) {
                        p.probeErr++;
                        android.util.Log.d("wmc", "探针(" + k + ")失败 "
                                + p.plat + "·" + p.store + "：" + o.optString("err", ""));
                        return;
                    }
                    p.lastOk = System.currentTimeMillis();
                    List<Order> orders = Probes.parseProbe(json, 7);
                    p.probeOk++;
                    markOk(p.acc);
                    /* 取证：京东/淘宝的「预定 + 预计送达」有没有被解析出来。
                       用户报了「京东预定单」，不入这条日志就说不清是没采到还是没解析。 */
                    if ("jd".equals(k)) {
                        int rs = 0;
                        String e0 = "";
                        for (Order x : orders) { if (x.reserve) rs++; if (e0.isEmpty()) e0 = x.eta; }
                        /* 门店名 / 单号 / 序号 / 字段快照：真机一轮日志就能确认
                           「京东到底把店名放在哪个键上」，不用再猜。 */
                        String dbg = "", s0 = "", n0 = "", q0 = "";
                        try {
                            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("list");
                            if (arr != null && arr.length() > 0) {
                                org.json.JSONObject r0 = arr.optJSONObject(0);
                                if (r0 != null) {
                                    dbg = r0.optString("dbg", "");
                                    s0 = r0.optString("shop", "");
                                    n0 = r0.optString("no", "");
                                    q0 = r0.optString("seq", "");
                                }
                            }
                        } catch (Throwable ignored) {}
                        android.util.Log.d("wmjd", "京东探针 " + p.store + " " + orders.size()
                                + " 单 · 预定 " + rs + " · 首个预计送达「" + e0 + "」"
                                + " · 首单 " + n0 + " · 店「" + s0 + "」· 序「" + q0 + "」"
                                + (dbg.isEmpty() ? "" : " · 字段 " + dbg));
                    } else {
                        /* 淘宝翻页取证：接口报了 total/pages，实际翻了几页、解析出几单、
                           是「翻完」还是「够到 7 天就停」。以前只有 page:1，
                           这条日志能直接看出有没有漏页、有没有白翻。 */
                        String stop = o.optString("stop", "");
                        /* trunc=1：接口说还有，但页数到上限（MAXP=8）停了 —— 单量涨上来会漏。
                           不静默，直接打警告，看到就该调 MAXP。 */
                        String tail = ("cut".equals(stop) ? "早停（已翻到 7 天前）"
                                : (stop.isEmpty() ? "翻完" : "收尾 " + stop));
                        if (o.optInt("trunc", 0) == 1) {
                            tail += " · 警告 页数到上限，接口共 " + o.optInt("cnt", -1)
                                    + " 单只取到 " + orders.size() + " 单";
                        }
                        android.util.Log.d("wmel", "淘宝探针 " + p.store + " 接口 "
                                + o.optInt("cnt", -1) + " 单 / " + o.optInt("pages", -1) + " 页"
                                + " · 解析 " + orders.size() + " 单（近7天）"
                                + " · " + tail);
                    }
                    ingestOrders(p, orders);
                }
            } catch (Throwable ignored) {}
        }

        /** 心跳回执：只判链路活死，不写数据 */
        @JavascriptInterface
        public void hb(String json) {
            if (json == null) return;
            try {
                JSONObject o = new JSONObject(json);
                Replayer.of(p.acc).onHb(o);
                if ("ok".equals(o.optString("st", ""))) p.lastOk = System.currentTimeMillis();
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void push(String json) {
            /* 推送只当「有动静」的信号：立刻把两类详情各拉一次（推送体不解析，格式是平台私有的）。
               k=bell 是页面「想响铃」的信号 —— 平台自己都认为有新东西了，这一下必须立刻探。 */
            boolean bell = json != null && json.contains("\"k\":\"bell\"");
            android.util.Log.d("wmc", (bell ? "响铃信号 " : "推送信号 ") + p.plat + "·" + p.store
                    + (json == null ? "" : " " + json.substring(0, Math.min(120, json.length()))));
            p.wantDetail = true;
            p.wantProbe = true;
            /* 响铃不重置会话水位：铃可能是消息，但我们要的是订单那一路；
               顺手把会话也刷会让工作台每 5 秒切一次 tab，纯浪费。 */
            if (!bell) p.lastChat = 0;
        }

        /**
         * 淘宝闪购 IM 帧里的会话列表（Hook.fitConv 已裁剪）。
         *
         * 为什么不自己写一套入库：ingestChats 已经把「7 天窗口、同句去重、
         * 指纹播报、平台播报不提醒」这些口径都定好了。淘宝另写一套的话，
         * 同一句话在两条链路里会算出不同指纹，用户就会收到两遍
         * （2026-12-11 那次「11:38 的消息 13:36 又响一次」正是这么来的）。
         */
        /** 原始 IM 帧落盘（只在启动后第一帧 >20KB 时调一次，用于核对过滤规则） */
        @JavascriptInterface
        public void imRaw(String d) {
            try {
                java.io.File f = new java.io.File(app.getExternalFilesDir(null), "im_raw.txt");
                java.io.FileOutputStream o = new java.io.FileOutputStream(f, false);
                o.write(d.getBytes("UTF-8"));
                o.close();
                android.util.Log.d("wmchat", "原始帧落盘 " + d.length() + "B");
            } catch (Throwable t) {
                android.util.Log.w("wmchat", "原始帧落盘失败 " + t);
            }
        }

        /** 京东 IM 原始帧落盘（启动后第一帧，只有几 KB，用于核对发送者字段） */
        @JavascriptInterface
        public void imRawJd(String d) {
            try {
                java.io.File f = new java.io.File(app.getExternalFilesDir(null), "jd_raw.txt");
                java.io.FileOutputStream o = new java.io.FileOutputStream(f, false);
                o.write(d.getBytes("UTF-8"));
                o.close();
                android.util.Log.d("wmchat", "京东原始帧落盘 " + d.length() + "B");
            } catch (Throwable t) {
                android.util.Log.w("wmchat", "京东原始帧落盘失败 " + t);
            }
        }

        @JavascriptInterface
        public void imConvs(String json) {
            if (json == null || json.length() < 10) return;
            try {
                org.json.JSONObject root = new org.json.JSONObject(json);
                /* 诊断：帧里明明有会话、列表里却没有它 —— 到底是「群」「不是顾客」
                   还是「最后一句不是文字」，以前全看不出来（2026-12-11 一店
                   顾客 19:01 发的「测试」就是这么消失的）。一行日志定位。 */
                org.json.JSONArray dp = root.optJSONArray("dp");
                int miss = root.optInt("miss", 0);
                long nowDp = System.currentTimeMillis();
                if ((dp != null && dp.length() > 0) || miss > 0) {
                    if (nowDp - lastDpLog > 60000) {
                        lastDpLog = nowDp;
                        StringBuilder sb = new StringBuilder();
                        if (dp != null) {
                            for (int i = 0; i < dp.length() && i < 8; i++) {
                                if (i > 0) sb.append(" / ");
                                sb.append(dp.optString(i, ""));
                            }
                        }
                        android.util.Log.d("wmchat", "IM 帧丢弃 " + p.plat + "·" + p.store
                                + " 丢弃" + (dp == null ? 0 : dp.length()) + " 无键" + miss
                                + " : " + sb);
                    }
                }
                org.json.JSONArray arr = root.optJSONArray("list");
                /* 「我们自己是谁」由平台数据自己证明（淘宝：一对一会话里非顾客那一方；
                   京东：im.waiter 的 pin）。学到就落库，换账号/换店/换人用都重新学，
                   代码里不出现任何账号名 —— 不再是「用户告诉我哪个号是我」。
                   学到之后，凡是用这个身份当会话名的行一律清掉、且不许再建。 */
                org.json.JSONArray selfArr = root.optJSONArray("self");
                if (selfArr != null) {
                    for (int i = 0; i < selfArr.length(); i++) {
                        String v = selfArr.optString(i, "").trim();
                        if (!v.isEmpty()) db.learnSelf(p.acc, v);
                    }
                }
                if (arr == null || arr.length() == 0) return;
                java.util.List<Chat> cs = new java.util.ArrayList<>();
                int selfSkip = 0;
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    Chat m = new Chat();
                    m.from = r.optString("name", "").trim();
                    if (m.from.isEmpty()) m.from = "顾客";
                    /* 统一闸门：不管这条从哪个平台、哪条通道来，只要会话名是我们自己
                       （昵称 / pin / 账号），一律不入库 —— 消息列表里永远不该出现「我」。 */
                    if (db.isSelf(p.acc, m.from)) { selfSkip++; continue; }
                    m.preview = r.optString("txt", "");
                    m.ts = r.optLong("ts", 0);
                    m.uid = r.optString("cid", "");
                    m.unread = r.optInt("unread", 0);
                    m.mine = r.optBoolean("mine", false);
                    m.acc = p.acc;
                    cs.add(m);
                }
                if (selfSkip > 0) {
                    android.util.Log.d("wmchat", "IM 会话帧 " + p.plat + "·" + p.store
                            + " 跳过自名会话 " + selfSkip + " 条");
                }
                if (cs.isEmpty()) return;
                android.util.Log.d("wmchat", "IM 会话帧 " + p.plat + "·" + p.store
                        + " " + cs.size() + " 条");
                /* 记「最近一次收到帧」：这是长连接活着的唯一证据。
                   采集循环用它判断淘宝消息页要不要重载 —— 有帧就别刷，
                   刷一次就断一次长连接，正在推的增量会丢（见 probe() 里的 stale 判断）。
                   注意别用 p.lastChat：push() 会把它清零当「立刻刷新」信号，两者语义不同。 */
                p.lastIm = System.currentTimeMillis();
                ingestChats(p, cs);
            } catch (Throwable t) {
                android.util.Log.w("wmchat", "淘宝会话帧解析失败 " + t);
            }
        }

        @JavascriptInterface
        public void imEvent(String json) {
            p.lastChat = 0;
        }
    }

    /**
     * 采到数据 = 这家店活着：清掉「登录失效」与「学不到模板」两类退避。
     *
     * 三个标记必须一起清：只清 auth_bad 而留着 idleRetry，这家店会在队列里被跳过 ——
     * 用户明明刚登录好，却半天不采，看起来就是「登录了没用」。
     */
    private void markOk(String acc) {
        db.markSynced(acc, System.currentTimeMillis());
        idleRetry.remove(acc);
        idleBackoff.remove(acc);
        learnCooldown.remove(acc);
        buildFail.remove(acc);
    }

    /**
     * 用户在界面里登录成功了：把这家店立刻放回采集队列。
     *
     * 界面侧（{@link com.huanxi.waimaihub.next.ui.StoreWebActivity}）采到数据时会调这里。
     * 只清内存退避，不碰数据库 —— 界面那边已经 markSynced 过了（auth_bad/auth_next 都清了）。
     */
    public static void notifyLoginOk(String accId) {
        if (accId == null || accId.isEmpty()) return;
        Collector c = I;
        if (c == null) return;
        /* 能采到数据/落在业务页 = 登录态有效：库里的失效标记必须一起清掉，
           否则下次算规模、算表头、算采集预算都还按「未登录」处理（2026-12-11 修）。 */
        c.db.clearAuthBadIfBad(accId);
        c.idleRetry.remove(accId);
        c.idleBackoff.remove(accId);
        c.learnCooldown.remove(accId);
        c.buildFail.remove(accId);
        android.util.Log.d("wmc", "界面采到数据，恢复采集：" + accId);
    }

    private void ingestOrders(Park p, List<Order> orders) {
        if (p == null || orders == null || orders.isEmpty()) return;
        try {
            /* 能解析出订单 = 登录态有效。顺手算一下「断了多久」：
               断联期间的订单会在这一批里补进来，日志里必须留痕，否则用户问「那两单怎么没响」
               就永远说不清是漏采还是没采。 */
            long last = db.lastOk(p.acc);
            long gapMin = last > 0 ? (System.currentTimeMillis() - last) / 60_000L : -1;
            markOk(p.acc);
            if (gapMin >= 10) {
                android.util.Log.w("wmc", p.plat + "·" + p.store + " 断联 " + gapMin
                        + " 分钟后恢复，这一批按新单补报");
            }
            final long win = Db.dayStart(7);
            final boolean seeded = Prefs.seeded(app, p.acc, "o");
            int fresh = 0, refunds = 0;
            /* 本批真正新入库的**单号**：播报去重按单号，不按条数 ——
               两笔单相隔几秒、都只有 1 条时，靠条数分不开（2026-12-10 漏单事故）。
               店名同理：本批订单自带门店名优先，账号名只是老板的备注。 */
            java.util.List<String> freshNos = new java.util.ArrayList<>();
            java.util.List<String> refundNos = new java.util.ArrayList<>();
            String shopName = p.store;
            for (Order x : orders) {
                if (x == null) continue;
                /* 空壳单（无时间、无商品、无金额）直接丢：以前只按 ts>0 过滤，
                   ts=0 的空壳一路放行被当成新单播报（2026-12-25 00:25 误报）。 */
                if (x.isStub()) {
                    android.util.Log.d("wmc", "丢弃空壳订单 " + x.no + " | " + x.status);
                    continue;
                }
                if (x.ts > 0 && x.ts < win) continue;
                /* 店铺名：订单自带门店名（京东 stationName）优先 —— 那是平台上的真店名，
                   账号名「京东账户」只是老板自己的备注，认不出是哪家店。 */
                String shop = x.shop == null || x.shop.isEmpty() ? p.store : x.shop;
                if (!shop.isEmpty()) shopName = shop;
                /* 终态单（已完成/已送达/已取消…）即使第一次见也不当新单：
                   那是历史单被翻出来，不是刚下的单；照常入库更新状态，但不标红、不播报、不登记拣货。 */
                boolean closed = x.isTerminal();
                boolean inserted = db.upsertOrder(p.acc, x, p.plat, shop, seeded && !closed);
                /* 首轮（库里还没有这家店的水位）一律静默：那是翻出来的历史，不是新单 */
                if (inserted && seeded && !closed) {
                    fresh++; freshNos.add(x.no);
                    /* 发现延迟取证：用户报「播报晚了」时，必须先分清是「晚发现」还是「晚播报」。
                       入库与播报在同一行代码里发生，所以这条延迟 = 发现延迟。 */
                    noteDelay(p, x);
                    /* 美团 / 淘宝闪购新单：交给自动拣货模块登记「满 3 分钟代点拣货完成」。
                       只登记真新单 —— 首轮补进来的历史单不登记，否则一开机就把旧单全点了。
                       开关关着时 todo() 直接返回，不写库，开了也只对之后的新单生效。 */
                    if (Platforms.NAMES[0].equals(p.plat) || Platforms.NAMES[1].equals(p.plat)) {
                        AutoPicker.todo(app, db, p.acc, x.no);
                    }
                }
                if (x.refundNow && seeded) { refunds++; refundNos.add(x.no); }
            }
            if (!seeded) Prefs.setSeeded(app, p.acc, "o");
            /* 播报用 shopName（真店名），不是 p.store（账号备注名）——
               语音里念「京东账户」用户不知道是哪家店。 */
            if (fresh > 0) Alerts.fireOrders(app, p.acc, p.plat, shopName, freshNos);
            if (refunds > 0) Alerts.fireRefunds(app, p.acc, p.plat, shopName, refundNos);
            if (fresh + refunds > 0) {
                android.util.Log.d("wmc", "新增 " + p.plat + "·" + shopName
                        + " 单 " + fresh + " / 退 " + refunds
                        + " 号 " + freshNos);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 记一条「新单发现延迟」。
     *
     * 用户口径是「平台播报都响了，我们 8 分钟才响」。要查明是页面没动、探针没回、
     * 还是推送通道被掐，就得有「下单时刻 → 我们发现时刻」这条差值，外加当时页面停在哪。
     * 落在 /sdcard/Android/data/包名/files/delay.log，adb 直接 pull，不用猜。
     */
    private void noteDelay(Park p, Order x) {
        try {
            long now = System.currentTimeMillis();
            long lag = x.ts > 0 ? now - x.ts : 0;
            String url = "";
            try { url = p.web == null ? "" : p.web.getUrl(); } catch (Throwable ignored) {}
            String line = fmtTime(now) + " | " + p.store + " | " + x.no
                    + " | 下单 " + fmtTime(x.ts)
                    + " | 延迟 " + (lag / 1000) + "s"
                    + " | " + (p.ready ? "就绪" : "未就绪")
                    + " | " + url;
            android.util.Log.d("wmc", "新单延迟 " + line);
            java.io.File f = new java.io.File(app.getExternalFilesDir(null), "delay.log");
            if (f.length() > 256 * 1024) {          // 别无限长，超了从头记
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, true);
            try {
                o.write((line + "\n").getBytes("UTF-8"));
            } finally {
                o.close();
            }
        } catch (Throwable ignored) {}
    }

    private static String fmtTime(long t) {
        if (t <= 0) return "-";
        return new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date(t));
    }

    private void ingestChats(Park p, List<Chat> chats) {
        if (p == null || chats == null || chats.isEmpty()) return;
        try {
            markOk(p.acc);
            final long win = Db.dayStart(7);
            final boolean seeded = Prefs.seeded(app, p.acc, "c");
            int fresh = 0;
            java.util.List<String> freshKeys = new java.util.ArrayList<>();
            for (Chat m : chats) {
                if (m.ts > 0 && m.ts < win) continue;
                /* 全通道统一闸门：会话名是我们自己（店铺名 / 账号 pin / 客服名）就不入库。
                   放在这里而不是只放在 IM 帧口，是因为美团工作台、京东浮窗、历史回放
                   都走这条路 —— 一个「自己」漏进来，就会多一条假的顾客会话。 */
                if (db.isSelf(p.acc, m.from)) continue;
                boolean inserted = db.upsertChat(p.acc, m, p.store, !seeded);
                /* 诊断：这条到底是顾客说的、客服回的，还是平台按订单状态代发的。
                   以前只有一句「收到 chat 12KB」，用户报「提醒了但列表没有」时无从判断。
                   preview 可能为空（平台只给了头像/时间）—— 这里必须判空，
                   否则 substring 抛异常会被外层 catch 吞掉，**同一批后面的消息全丢**。 */
                String prev = m.preview == null ? "" : m.preview;
                if (inserted || saidChats.add(p.store + "|" + m.from)) {
                    android.util.Log.d("wmchat", p.plat + "·" + p.store + " " + m.from
                            + (m.masked ? " [风控隐藏]" : m.auto ? " [平台播报]" : (m.mine ? " [我方]" : " [顾客]"))
                            + " 「" + prev.substring(0, Math.min(40, prev.length())) + "」"
                            + (m.auto ? " · 不提醒、不占预览" : "")
                            + (inserted ? " · 有新内容" : ""));
                }
                if (m.contentChanged && seeded && !m.auto && !m.mine) {
                    fresh++;
                    /* 消息指纹 = 会话 + 时间 + 正文 hash。
                       必须与前台探针（StoreWebActivity）用**完全相同的表达式**，
                       否则同一句话在两边算出不同的键，去重表就认不出来了。
                       m.from 已在 upsertChat 里归一（同一顾客只有一种写法）。 */
                    freshKeys.add(m.from + "|" + m.ts + "|" + prev.hashCode());
                }
                /* 最后一条是平台播报 = 顾客那句话被顶掉了，排进「补历史」队列。
                   有 uid 才排得动：历史接口只认 id，不认「顾客 7404」这种名字。
                   美团已经改走工作台（原话直接就有），没有历史模板时不必排队。 */
                if (m.auto && m.uid != null && !m.uid.isEmpty()
                        && Replayer.of(p.acc).has(Replayer.HIST)) {
                    String hk = p.acc + "|" + m.uid;
                    if (!histDone.contains(hk) && !histWant.containsKey(hk)) {
                        histWant.put(hk, m.from);
                    }
                }
            }
            if (!seeded) Prefs.setSeeded(app, p.acc, "c");
            if (fresh > 0) Alerts.fireChats(app, p.acc, p.plat, p.store, freshKeys);
        } catch (Throwable ignored) {}
    }

    private static String sig(String s) {
        return s.length() + ":" + s.hashCode();
    }

    private static boolean same(String last, String now) {
        return last != null && !last.isEmpty() && last.equals(sig(now));
    }
}
