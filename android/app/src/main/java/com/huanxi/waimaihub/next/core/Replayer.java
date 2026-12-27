package com.huanxi.waimaihub.next.core;

import android.webkit.ValueCallback;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * 心跳重放器：把「上一次真的抓到数据的那个请求」交给页面自己再发一遍。
 *
 * ============================ 为什么必须重放，而不是直接拼接口 ============================
 * 美团/淘宝/京东的列表接口都带登录态、门店上下文、以及一次性签名（mtgsig / mtop sign）。
 * 从外部拼参数，轻则空列表、重则 401 加风控；而这些参数只在「页面自己发请求」时才合法。
 * 所以做法是：Hook 拦到平台自己的请求，把 url/method/headers/body 抄下来，
 * 之后由页面在这些参数的原样基础上再发一次 —— 等于替用户点了一次刷新。
 *
 * ============================ 谁会用它 ============================
 *  ① 界面（StoreWebActivity）：用户停在首页不动时，靠它每 60 秒拉一次新数据；
 *  ② 常驻采集（Collector）：页面只加载一次、之后每 12 秒探一次，不再整页重载。
 * 两边共用一份实现，避免「界面那套能跑、常驻那套写法不一样」这种双份维护的屎山。
 *
 * ============================ 模板只放内存，绝不落盘 ============================
 * body 里带的是「查询区间」这类会过期的参数。落盘之后进程重启还会拿着昨天的区间去查，
 * 接口照样 200、照样 hb 成功，但永远是旧数据 —— 这种「假活着」比直接失败更难查。
 * 所以：进程内保存，重启后由首轮整页加载重新学一遍（首轮本来就要加载）。
 */
public final class Replayer {

    /** 往外发 JS 的宿主：界面 WebView 与离屏采集 WebView 都实现它。 */
    public interface Host {
        /** 在页面里执行一段 JS，可要回执（可为 null）。 */
        void eval(String js, ValueCallback<String> cb);

        /** 当前页面是否是可发心跳的 http(s) 页面（白页/错误页不算）。 */
        boolean live();
    }

    /** 订单列表详情（重，几百 B ~ 32KB） */
    public static final String ORDER = "o";

    /** 是不是美团「今日订单列表」这类接口（0 条也值得当模板记下） */
    private static boolean isOrderListUrl(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        if (isCount(u)) return false;
        return u.contains("order/list/page") || u.contains("/order/list")
                || u.contains("order/page") || u.contains("order/history") || u.contains("orderlist");
    }
    /** 会话列表（重） */
    public static final String CHAT = "c";
    /** 美团「新单数」轻探针（只回 93 字节，见旧版 FastProbe P10 实测） */
    public static final String COUNT = "cnt";
    /** 会话历史：只借页面那一次的 URL + 签名 + 头，body 每次换成目标会话。 */
    public static final String HIST = "h";

    /** 连续失败后先歇 90 秒（不是永久停用：回到对应页面本来能自己恢复）。 */
    private static final long PAUSE_MS = 90_000L;
    private static final int MAX_FAIL = 2;

    /* ---------------- 每个店铺一份（登录态是天然隔离的，混用会串店） ---------------- */
    private static final Map<String, Replayer> REG = new HashMap<>();

    public static Replayer of(String accId) {
        String k = accId == null ? "" : accId;
        synchronized (REG) {
            Replayer r = REG.get(k);
            if (r == null) {
                r = new Replayer();
                REG.put(k, r);
            }
            return r;
        }
    }

    /** 删店时一并清掉，避免 id 复用（极少见）时继承别人的模板。 */
    public static void forget(String accId) {
        synchronized (REG) {
            REG.remove(accId == null ? "" : accId);
        }
    }

    private final Map<String, JSONObject> cfg = new HashMap<>();
    private final Map<String, Integer> fail = new HashMap<>();
    private final Map<String, Long> pauseUntil = new HashMap<>();

    private int sent, ok, err, zero;
    private long lastAt;

    private Replayer() {}

    // ==================== 记录模板 ====================

    /**
     * 记下「这条链路能抓到数据」的请求，供重放。
     *
     * @param size 这次解析出的条数。只收 ≥1 的响应：订单详情、单条会话这类端点永远只回 1 条，
     *             拿它当模板等于让心跳一直对着一条老数据打转。
     */
    public void remember(String kind, String url, String method, String pageOrigin,
                         JSONObject headers, String body, int size) {
        if (url == null || !url.startsWith("http")) return;
        /* 2026-12-19 修「三店新单迟到 1 小时 20 分」的根：
           以前只记解析出 ≥1 条单的响应。三店当时近 7 天 0 单，进程被杀重启后
           页面拉到的订单列表是 0 条 → ORDER 模板永远学不到 → 新单数报 >0 也拉不到详情。
           现在：美团订单列表接口回 0 条也把它记成 ORDER 模板（下面 size<2 的规则保证
           不会顶掉已经能用的老模板，只在本来没有模板时补位）。 */
        boolean emptyListOk = ORDER.equals(kind) && size < 1 && isOrderListUrl(url);
        if (size < 1 && !emptyListOk) return;
        String slot = ORDER.equals(kind) && isCount(url) ? COUNT : kind;
        JSONObject c = new JSONObject();
        try {
            c.put("u", url);
            c.put("m", method == null || method.isEmpty() ? "GET" : method);
            if (body != null && !body.isEmpty() && body.length() < 6000) c.put("b", body);
            /* 发起页的 origin：重放只在这个 origin 的窗口里发（见 Hook.__wxBeatAll）。
               跨域 iframe 的 location 读不到，而按接口域名去匹配窗口又会一个都匹配不上 ——
               CORS 判的是「发起页」，不是接口域名。 */
            String po = pageOrigin == null ? "" : pageOrigin.trim();
            if (po.isEmpty()) po = origin(url);
            if (!po.isEmpty()) c.put("o", po);
            JSONObject h = sanitize(headers);
            if (h.length() > 0) c.put("h", h);
            /* 轻探针要把响应正文回给 Java 侧看 order_new，详情探针不用（正文走 Hook 的 net 通道） */
            if (COUNT.equals(slot)) c.put("p", 1);
        } catch (Exception e) {
            return;
        }
        synchronized (this) {
            JSONObject old = cfg.get(slot);
            /* 轻探针两种 URL 都会被记成 COUNT：只有 interval 那份带 order_new_count，
               count 那份只剩物流异常，拿它当探针等于白花钱 —— 已经学到 interval 就别被覆盖。 */
            if (COUNT.equals(slot) && old != null
                    && old.optString("u", "").contains("interval")
                    && !url.contains("interval")) return;
            /* 已经有一条能用的详情模板时，只有「这次拿到的条数不少于 2」才替换：
               单条详情响应会把模板越换越窄，最后心跳只能看到那一条老单。 */
            if (old != null && size < 2 && !COUNT.equals(slot)) return;
            cfg.put(slot, c);
            fail.put(slot, 0);
            pauseUntil.put(slot, 0L);
        }
    }

    /**
     * 美团轻探针接口。两个都是 1KB 以内，适合每 10 秒重放一次：
     *  · /order/list/count          —— 93 字节，现在只回 order_logisticsAbnormal（老版的 order_new 没了）；
     *  · /order/list/interval       —— 1068 字节，data.dataChannel 里有 order_new_count /
     *                                 order_processing_count / 售后待处理数，**这才是新单的实时口径**。
     * 2026-12-09 真机样张确认（见 Collector 的 wmdiag 日志）。
     */
    public static boolean isCountUrl(String url) {
        return url != null && isCount(url);
    }

    private static boolean isCount(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains("order/list/count") || u.contains("order/list/interval")
                || u.contains("/order/count");
    }

    /**
     * 记下一条「只借它的 URL / 签名 / 头，body 每次都要换」的请求 —— 会话历史就是这种。
     *
     * 与 remember 的区别：
     *   · 不看解析条数（历史响应解出来不是「会话列表」，按 size 判永远记不上）；
     *   · 每次都覆盖（URL 里的 mtgsig 带时间戳，模板越新越保险）。
     */
    public void rememberRaw(String kind, String url, String method, String pageOrigin,
                            JSONObject headers, String body) {
        if (url == null || !url.startsWith("http")) return;
        JSONObject c = new JSONObject();
        try {
            c.put("u", url);
            c.put("m", method == null || method.isEmpty() ? "POST" : method);
            if (body != null && !body.isEmpty() && body.length() < 6000) c.put("b", body);
            String po = pageOrigin == null ? "" : pageOrigin.trim();
            if (po.isEmpty()) po = origin(url);
            if (!po.isEmpty()) c.put("o", po);
            JSONObject h = sanitize(headers);
            if (h.length() > 0) c.put("h", h);
        } catch (Exception e) {
            return;
        }
        synchronized (this) {
            cfg.put(kind, c);
            fail.put(kind, 0);
            pauseUntil.put(kind, 0L);
        }
    }

    /**
     * 同一个模板（URL / 签名 / 头），换一份 body 再发一次。
     *
     * 会话历史的 body 就是「哪个会话 + 从哪条消息往前翻」，换 body 等于替用户点开另一个会话。
     * 签名绑不绑 body 还没实证过，所以除了 body 其它一律照抄页面那一次 —— 失败率最低的写法。
     */
    public int fireBody(Host host, String kind, String body) {
        return fire0(host, kind, body);
    }

    // ==================== 发重放 ====================

    public synchronized boolean has(String kind) {
        return cfg.get(kind) != null;
    }

    public synchronized long pauseLeft(String kind) {
        Long until = pauseUntil.get(kind);
        long left = until == null ? 0 : until - System.currentTimeMillis();
        return Math.max(0, left);
    }

    /**
     * 发一次重放。
     *
     * @return 1 = 已交给页面；0 = 没模板 / 页面不可用 / 正在退避
     */
    public int fire(Host host, String kind) {
        return fire0(host, kind, null);
    }

    private int fire0(Host host, String kind, String overrideBody) {
        if (host == null || !host.live()) return 0;
        JSONObject c;
        synchronized (this) {
            JSONObject base = cfg.get(kind);
            if (base == null) return 0;
            if (System.currentTimeMillis() < pauseLeft(kind)) return 0;
            c = base;
            if (overrideBody != null) {
                /* 拷贝一份再改，模板本身不能动：下一轮还要用原样的 body 兜底 */
                try {
                    c = new JSONObject(base.toString());
                    c.put("b", overrideBody);
                    c.put("m", "POST");
                } catch (Exception e) {
                    return 0;
                }
            }
            sent++;
            lastAt = System.currentTimeMillis();
        }
        String js = "(function(){try{return (window.__wxBeatAll?window.__wxBeatAll("
                + c.toString() + "):-1);}catch(e){return -2;}})()";
        host.eval(js, r -> {
            if (r == null) return;
            String s = r.replace("\"", "").trim();
            /* 0/-1/-2 = 当前页没有可用的同源窗口（跳走了 / 白页 / 钩子被刷掉）。
               属于「暂时发不出去」，不能记失败，否则一次页面跳转就把心跳永久停掉。 */
            if ("0".equals(s) || "-1".equals(s) || "-2".equals(s)) {
                synchronized (Replayer.this) { zero++; }
            }
        });
        return 1;
    }

    /**
     * 心跳回执（Hook 里的 __wxBeat 回的 {"st","k","code","len"}）。
     *
     * 失败分两级：先摘掉自定义头重试（签名/时间戳过期是 401 的头号原因），
     * 摘了还连续失败两次才退避 90 秒 —— 退避不是停用，页面回到对应位置会自然恢复。
     */
    public synchronized void onHb(JSONObject o) {
        if (o == null) return;
        String st = o.optString("st", "");
        String k = o.optString("k", "");
        int code = o.optInt("code", 0);
        int len = o.optInt("len", 0);
        if ("ok".equals(st) && code > 0 && code < 400 && len > 20) {
            ok++;
            fail.put(k, 0);
            return;
        }
        err++;
        int n = (fail.get(k) == null ? 0 : fail.get(k)) + 1;
        fail.put(k, n);
        JSONObject c = cfg.get(k);
        if (c == null) return;
        JSONObject h = c.optJSONObject("h");
        if (h != null && h.length() > 0) {
            c.remove("h");
            android.util.Log.d("wmstat", "心跳失败(" + code + ")，摘掉自定义头后重试："
                    + (ORDER.equals(k) ? "订单" : CHAT.equals(k) ? "消息" : "新单数"));
        } else if (n >= MAX_FAIL) {
            fail.put(k, 0);
            pauseUntil.put(k, System.currentTimeMillis() + PAUSE_MS);
            android.util.Log.d("wmstat", "心跳暂停 "
                    + (ORDER.equals(k) ? "订单" : CHAT.equals(k) ? "消息" : "新单数")
                    + " 链路 90 秒（code=" + code + "）");
        }
    }

    /** 一条链路的状态：活 / 暂停 / 无。给日志和设置页用。 */
    public synchronized String state(String kind) {
        if (cfg.get(kind) == null) return "无";
        return pauseLeft(kind) > 0 ? "暂停" : "活";
    }

    public synchronized String stat() {
        return "发[" + sent + "] 成[" + ok + "] 败[" + err + "] 空[" + zero + "]"
                + " 订单路[" + state(ORDER) + "] 消息路[" + state(CHAT) + "]"
                + (cfg.get(COUNT) != null ? " 新单数路[" + state(COUNT) + "]" : "");
    }

    public synchronized long lastAt() {
        return lastAt;
    }

    /** 模板里的 body（补历史时要在这份骨架上改会话 id）。没有模板返回空串。 */
    public synchronized String template(String kind) {
        JSONObject c = cfg.get(kind);
        return c == null ? "" : c.optString("b", "");
    }

    public synchronized void clear() {
        cfg.clear();
        fail.clear();
        pauseUntil.clear();
    }

    // ==================== 工具 ====================

    /** http(s) 的 origin（JS 没回传发起页时按接口地址兜底猜一个）。 */
    public static String origin(String url) {
        try {
            java.net.URI u = java.net.URI.create(url);
            String sch = u.getScheme();
            if (sch == null) return "";
            int p = u.getPort();
            return sch + "://" + u.getHost() + (p > 0 ? ":" + p : "");
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 过滤掉浏览器自己管的头。
     *
     * ⚠️ content-type 要保留：POST JSON 的接口去掉它会被平台当表单解析，
     * 表现是「心跳 200 但返回空」。旧版 4.1.2 的过滤清单就是这么定的，别再砍。
     */
    public static JSONObject sanitize(JSONObject h) {
        JSONObject out = new JSONObject();
        if (h == null) return out;
        Iterator<String> it = h.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k == null || k.isEmpty() || k.startsWith(":")) continue;
            String lk = k.toLowerCase(Locale.ROOT);
            if (lk.equals("cookie") || lk.equals("host") || lk.equals("content-length")
                    || lk.equals("referer") || lk.equals("origin") || lk.equals("user-agent")
                    || lk.equals("accept-encoding") || lk.equals("connection")) continue;
            try {
                String v = h.optString(k, "");
                if (!v.isEmpty()) out.put(k, v);
            } catch (Exception ignored) {}
        }
        return out;
    }
}
