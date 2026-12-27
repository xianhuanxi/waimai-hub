package com.huanxi.waimaihub.next.core;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.huanxi.waimaihub.next.App;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.ui.AlertUi;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 新单 / 退货 / 新消息的统一提醒（四条通道，按场景取舍）。
 *
 *  ① 语音：平台自己念的时候我们不念（它念得更好听，也避免一单念两遍）；
 *  ② 通知栏：一直发，留痕、可点开 —— 这也是息屏弹窗的载体（FullScreenIntent）；
 *  ③ 应用内对话框：只在前台且屏幕亮着时弹，不打断 WebView；
 *  ④ Toast 已退役：它只在应用可见时有用，且不点不走，和对话框重复。
 *
 * 文案口径统一在这里：**必须带店名**（京东除外 —— 它只有一个界面，店名又是超长的平台全称，
 * 念出来纯属噪音，见 {@link #text}）。
 * 旧的「美团外卖，新消息1条」说不清是哪家店 —— 12 家店的时候，用户还得自己进去找。
 *
 * 去重口径（2026-12-10 重写）：**按单号 / 消息指纹，不按条数**。
 * 原来的键是「店+类型+条数」，窗口 15 秒 —— 中午高峰两单相隔 8 秒、都只有 1 条，
 * 键一模一样，第二单直接被吞（不播报、不发通知）。这跟用户「宁重复不漏」的
 * 口径正好相反，是真丢单。现在换成「这一单我报过没有」，两笔不同的单各响各的。
 */
public final class Alerts {

    private static final Handler UI = new Handler(Looper.getMainLooper());

    private Alerts() {}

    /**
     * 「美团外卖一店，有一条新消息」。
     *
     * 例外：**京东不念店名**（2026-12-11 用户口径）。
     *   ① 京东给的是平台营业全称（「示例生活馆（优选好物）二店」），
     *      软件里到处用的是简称，念全称又长又乱；
     *   ② 京东只有一个后台、一个界面，打开就看得见，不存在「念错店、进错店」的风险。
     * 所以京东的文案只留平台名。美团 / 淘宝多店共存，店名必须留 —— 那是唯一能区分的信息。
     */
    public static String text(String plat, String store, String kind, int n) {
        String who = nz(plat) + (muteStore(plat) ? "" : nz(store));
        if (who.isEmpty()) who = "有店铺";
        String what;
        if ("order".equals(kind)) {
            what = n > 1 ? ("有" + n + "条新订单") : "有一条新订单";
        } else if ("refund".equals(kind)) {
            what = n > 1 ? ("有" + n + "笔退货退款申请") : "有一笔退货退款申请";
        } else {
            what = n > 1 ? ("有" + n + "条新消息") : "有一条新消息";
        }
        return who + "，" + what;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    /** 京东：只有一个后台界面、一家店，店名是平台全称，念出来只剩噪音（见 text 注释）。 */
    private static boolean muteStore(String plat) {
        return plat != null && plat.contains("京东");
    }

    /**
     * 新订单提醒：**按单号去重**。
     *
     * 常驻采集和「进店那一页」的探针会各自发现同一批单，两边都报就一单念两遍；
     * 但两笔不同的单（哪怕同一秒、都是 1 条）必须各念一遍。
     * 所以指纹只认单号，不认条数。
     *
     * @param nos 这一批**真正新入库**的订单号（拿不到号时传空串，按新单放行）
     */
    public static void fireOrders(Context c, String accId, String plat, String store, List<String> nos) {
        if (c == null) return;
        int n = claim(accId, "order", nos);
        if (n > 0) doFire(c, accId, plat, store, "order", n, true);
    }

    /** 退货提醒：同样按单号去重（一笔单只能申请一次退款，单号即指纹）。 */
    public static void fireRefunds(Context c, String accId, String plat, String store, List<String> nos) {
        if (c == null) return;
        int n = claim(accId, "refund", nos);
        if (n > 0) doFire(c, accId, plat, store, "refund", n, true);
    }

    /**
     * 新消息提醒：按「会话 + 时间 + 正文」去重。
     *
     * 会话页每轮都在回传「最近一句」，水位（ts>seen）那套判不出「同一个人的中间一条」，
     * 改由 Db 判 contentChanged，这里再按指纹兜一道 —— 两个采集源不会把同一句念两遍。
     */
    public static void fireChats(Context c, String accId, String plat, String store, List<String> fps) {
        if (c == null) return;
        int n = claim(accId, "msg", fps);
        if (n > 0) doFire(c, accId, plat, store, "msg", n, true);
    }

    /**
     * 原口径入口（没有指纹的场景：IM 未读数上涨、界面上的「测试提醒」按钮）。
     *
     * 窗口从 15 秒缩到 5 秒：两个采集源的发现间隔一般不到 3 秒，5 秒够拦重复，
     * 又不会像 15 秒那样把紧随其后的第二单一起吞掉。
     */
    public static void fire(Context c, String accId, String plat, String store,
                            String kind, int n, boolean forceSpeak) {
        if (n <= 0 || c == null) return;
        String k = (accId == null ? "" : accId) + "|" + kind;
        if (!firstIn(k, 5_000L)) {
            android.util.Log.d("wmvoice", "5 秒内重复提醒，跳过：" + k + " " + n);
            return;
        }
        doFire(c, accId, plat, store, kind, n, forceSpeak);
    }

    /** 真正发四条通道（去重已经在外面做完）。 */
    private static void doFire(Context c, String accId, String plat, String store,
                               String kind, int n, boolean forceSpeak) {
        if (n <= 0 || c == null) return;
        final Context app = c.getApplicationContext();
        final String t = text(plat, store, kind, n);

        /* ② 通知栏（息屏时系统会把它拉成全屏提醒页，见 Notify.post） */
        try { Notify.post(app, accId, plat, store, kind, n, t); } catch (Throwable ignored) {}

        /* ③ 应用内对话框：前台 + 屏幕亮着 + 开关开着。
           屏幕灭着时即便 Activity 还「在前台」，对话框也是弹给黑屏看的。 */
        try {
            Activity cur = App.current();
            if (cur != null && App.foreground() && App.screenOn() && Prefs.notifyPopup(app)) {
                AlertUi.show(cur, accId, plat, store, kind, n, t);
            }
        } catch (Throwable ignored) {}

        /* ① 语音：5.9.0 起**不再让路**。
           原来「平台在出声就不念」是靠猜的 —— 平台可能只是在放背景音，
           也可能压根没播（用户不在订单页），结果一声都没有。
           现在一律自己念一遍；重复念的代价远小于漏一单。 */
        if (!Prefs.voiceBackup(app)) return;
        UI.postDelayed(() -> {
            try { Voice.speak(app, t); } catch (Throwable ignored) {}
        }, forceSpeak ? 0 : 300);
    }

    // ===== 去重表 =====

    /** 已报过的指纹 → 报的时间。10 分钟窗口够两个采集源错开完成一轮。 */
    private static final Map<String, Long> SEEN = new HashMap<>();
    private static final long SEEN_TTL = 10 * 60_000L;

    /**
     * 这一批里有多少条是「没报过」的，并把它们登记为已报。
     *
     * 空指纹（拿不到单号）一律算新 —— 宁可重复一次，也不要因为解析缺字段就静默不报。
     */
    private static int claim(String acc, String kind, List<String> fps) {
        if (fps == null || fps.isEmpty()) return 0;
        final String pre = (acc == null ? "" : acc) + "|" + kind + "|";
        long now = System.currentTimeMillis();
        int fresh = 0;
        synchronized (SEEN) {
            for (String fp : fps) {
                if (fp == null || fp.isEmpty()) { fresh++; continue; }
                String k = pre + fp;
                Long at = SEEN.get(k);
                if (at != null && now - at < SEEN_TTL) {
                    /* 留痕：用户报「怎么没响」时，先看是没来还是被判重了 */
                    android.util.Log.d("wmvoice", "已报过，跳过：" + k);
                    continue;
                }
                SEEN.put(k, now);
                fresh++;
            }
            if (SEEN.size() > 400) {
                Iterator<Map.Entry<String, Long>> it = SEEN.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue() > SEEN_TTL) it.remove();
                }
            }
        }
        return fresh;
    }

    /** 短时窗口去重（无指纹场景）：窗口内同一个键只放行一次。 */
    private static final Map<String, Long> RECENT = new HashMap<>();

    private static boolean firstIn(String key, long win) {
        long now = System.currentTimeMillis();
        synchronized (RECENT) {
            Long last = RECENT.get(key);
            if (last != null && now - last < win) return false;
            RECENT.put(key, now);
            if (RECENT.size() > 60) {
                Iterator<Map.Entry<String, Long>> it = RECENT.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue() > 60_000L) it.remove();
                }
            }
        }
        return true;
    }
}
