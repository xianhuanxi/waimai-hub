package com.huanxi.waimaihub.next.core;

import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 后台常驻页的埋点闸门。只挂在采集用的隐藏页上，前台「进店」页不挂 ——
 * 你点开哪家店就是真要操作那家店，图片和上报都该照常走。
 *
 * <p>依据是 2026-12-13 的 CDP 抓包（见 .diag/nettrace2.py、payload.py）：
 * 这几类域名的请求体全是「接口耗时 / JS 报错 / 页面 PV / base64 日志块」，
 * 响应体一律是 {@code 0}、{@code OK}、空、1×1 透明像素图，**没有任何业务下发**；
 * 真正做风控的是业务请求自带的 mtgsig 签名，跟埋点无关。
 * 所以拦它们不影响订单与消息的到达。
 *
 * <p>分两档：
 * <ul>
 *   <li>{@link #DROP}：纯噪音，直接回空，一次都不放；</li>
 *   <li>{@link #THROTTLE}：可能带错误诊断价值，每个域名 60 秒放一条，其余回空。
 *       真实浏览器在店里 WiFi 差的时候本来就会丢上报，随机丢不会造出「有单才通」的怪模式。</li>
 * </ul>
 */
public final class NetGate {

    /** 纯噪音：前端性能监控 / 错误统计 / 页面 PV。一次都不放。 */
    private static final String[] DROP = {
            "catfront.dianping.com/batch",     // 美团前端性能监控（为标 URL 把带 mtgsig 的整串抄一遍）
            "sgm-w.jd.com",                    // 京东 SGM 前端监控（每个 XHR 报一次耗时）
            "d-wgo.mmstat.com",                // 阿里 ut 埋点，含饿了么 JS 报错 8 秒一条
            "wgo.mmstat.com",
            /* msp.meituan.com 2026-12-14 从「全拦」放回：这一条疑似不是监控。
               当天 18:06 一店来单，平台播报当场响，我们晚了 8 分钟才发现 ——
               时间点正好在 5.9.85 装上之后。msp 的请求特征是「每店每十几秒一次、
               每次上行 10KB」，不像前端监控（那是一次性的性能指标），更像带状态的
               服务往返；一旦它承载了消息/推送通道，回空就等于把手按住。
               宁可多花这点流量，也不能让「新单秒级发现」这条命脉断了。 */
    };

    /** 有一点诊断价值：每域名每分钟放 1 条，其余回空。 */
    private static final String[] THROTTLE = {
            "catfront.dianping.com",           // api/log、api/metric（真实 JS 错误，留着能看见页面被搞坏）
            "logan-rtl.dreport.meituan.net",    // 美团 Logan 行为日志
            "uranus.jd.com",                   // 京东 PV 埋点（30 秒一次）
    };

    private static final long WINDOW_MS = 60_000L;
    /** 拦截后回给页面的响应体：和这些接口原本的 ack 同形（抓包里真实响应就是 {"c":"0"}）。 */
    private static final String ACK = "{\"c\":\"0\"}";

    private static final AtomicLong BLOCKED = new AtomicLong();
    private static final AtomicLong BYTES = new AtomicLong();
    private static final AtomicInteger SAMPLES = new AtomicInteger();
    private static final ConcurrentHashMap<String, Long> LAST_PASS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AtomicLong> PER = new ConcurrentHashMap<>();

    private NetGate() {
    }

    /** 命中的域名返回一个 200 空响应；没命中返回 null，让请求正常出网。 */
    public static WebResourceResponse gate(WebResourceRequest req) {
        if (req == null) return null;
        String url;
        try {
            url = req.getUrl() == null ? null : req.getUrl().toString();
        } catch (Throwable t) {
            return null;
        }
        return gate(url);
    }

    public static WebResourceResponse gate(String url) {
        if (url == null || url.length() < 8) return null;
        String u;
        try {
            u = url.toLowerCase(Locale.ROOT);
        } catch (Throwable t) {
            return null;
        }
        if (!u.startsWith("http")) return null;      // data:/blob:/about: 一律不管

        for (String k : DROP) {
            if (u.contains(k)) {
                count(k, url, true);
                return blank();
            }
        }

        long now = android.os.SystemClock.elapsedRealtime();
        for (String k : THROTTLE) {
            if (!u.contains(k)) continue;
            Long last = LAST_PASS.get(k);
            if (last != null && now - last < WINDOW_MS) {
                count(k, url, false);
                return blank();
            }
            LAST_PASS.put(k, now);
            return null;                             // 这一分钟的头一条照常放行
        }
        return null;
    }

    private static void count(String key, String url, boolean drop) {
        long n = BLOCKED.incrementAndGet();
        BYTES.addAndGet(url.length() + (drop ? 900 : 700));
        AtomicLong c = PER.get(key);
        if (c == null) {
            AtomicLong fresh = new AtomicLong();
            c = PER.putIfAbsent(key, fresh);
            if (c == null) c = fresh;
        }
        c.incrementAndGet();

        int s = SAMPLES.get();
        if (s < 24 && SAMPLES.compareAndSet(s, s + 1)) {
            Log.i("wmnet", (drop ? "拦 " : "限 ") + url.substring(0, Math.min(150, url.length())));
        } else if (n % 100 == 0) {
            Log.i("wmnet", "累计拦 " + n + " 次 · 约 " + ((BYTES.get() + 512) >> 10) + "KB · "
                    + detail());
        }
    }

    private static WebResourceResponse blank() {
        WebResourceResponse r = new WebResourceResponse("application/json", "utf-8",
                new ByteArrayInputStream(ACK.getBytes(StandardCharsets.UTF_8)));
        try {
            r.setStatusCodeAndReasonPhrase(200, "OK");
        } catch (Throwable ignored) {
        }
        return r;
    }

    public static long blocked() {
        return BLOCKED.get();
    }

    public static long savedBytes() {
        return BYTES.get();
    }

    /** 形如 {@code catfront.dianping.com/batch 120 · uranus.jd.com 8}，给设置页/日志看。 */
    public static String detail() {
        StringBuilder b = new StringBuilder();
        Iterator<Map.Entry<String, AtomicLong>> it = PER.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, AtomicLong> e = it.next();
            if (b.length() > 0) b.append(" · ");
            b.append(e.getKey()).append(' ').append(e.getValue().get());
        }
        return b.toString();
    }
}
