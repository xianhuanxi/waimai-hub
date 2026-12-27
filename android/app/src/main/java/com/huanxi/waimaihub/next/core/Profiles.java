package com.huanxi.waimaihub.next.core;

import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

/**
 * 每店一份独立 WebView Profile —— 店铺登录态隔离。
 *
 * ===================== 为什么必须这么做 =====================
 * 安卓的 CookieManager 是**进程级**的：同一个 App 里所有 WebView 共用一份 cookie。
 * 所以第二个店铺一打开，页面发现 .ele.me / .taobao.com 的登录 cookie 还在，
 * 直接进第一个账号，连账号密码框都不出现 —— 用户口径：「还没录账号密码，直接进第一个号了」。
 *
 * 旧版（v4.1.2）试过「cookie 快照 + 切店时清空 + 回写」，后来废弃，原因是硬伤：
 *   CookieManager.getCookie() 只返回 "name=value"，HttpOnly / Secure / SameSite / expires
 *   这些属性全部丢失；用 setCookie 写回去得到的是普通 session cookie，
 *   平台一校验就判定会话异常 → 掉登录。所以那条路走不通，别再回去。
 *
 * ===================== 现在的做法 =====================
 * 用 WebView 的「多 Profile」能力（Chromium 原生支持，系统没公开 API，
 * 由 Google 官方的 androidx.webkit 用反射提供）：
 *   · 一家店一个 profile 名 → 独立 cookie 库 / localStorage / IndexedDB / Service Worker
 *   · profile 落盘持久化，App 重启后这家店的登录态还在
 *   · 只能在 WebView **第一次加载之前**指定，指定后不可改 —— 所以换店必须换 WebView 实例
 *
 * 不支持的机型（WebView 太旧、或没开多进程）不会崩：bind() 返回 false，
 * 退回「所有店共用一个登录态」（也就是现在的老行为），同时把原因写进日志、
 * 在添加店铺时提示用户更新 Android System WebView。
 */
public final class Profiles {

    /** 只要有一家店绑过 profile，这个字段就是它的名字；用于日志与排查。 */
    private static Boolean ok;

    /** 多 Profile 能力是否可用（结果缓存：这个值一次运行内不会变）。 */
    public static boolean supported() {
        if (ok == null) {
            boolean v = false;
            try {
                v = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
            } catch (Throwable ignored) {}
            ok = v;
            Log.d("wmprof", "多账号登录隔离：" + (v ? "可用" : "不可用（WebView 版本太旧或不支持多进程）"));
        }
        return ok;
    }

    /** profile 名只允许字母数字下划线；店铺 id 是 a+时间戳，这里再兜一层。 */
    static String nameOf(String accountId) {
        if (accountId == null) return "acc_unknown";
        StringBuilder sb = new StringBuilder("acc_");
        for (int i = 0; i < accountId.length() && sb.length() < 60; i++) {
            char c = accountId.charAt(i);
            sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' ? c : '_');
        }
        return sb.toString();
    }

    /**
     * 把 WebView 绑到某家店的独立 profile。
     * ⚠️ 必须在第一次 loadUrl 之前调用；同一个 WebView 不能改绑。
     *
     * @return true = 隔离生效；false = 这台机器不支持，退回共用登录态
     */
    public static boolean bind(WebView web, String accountId) {
        if (web == null) return false;
        boolean bound = false;
        if (accountId != null && supported()) {
            try {
                String name = nameOf(accountId);
                ProfileStore.getInstance().getOrCreateProfile(name);
                WebViewCompat.setProfile(web, name);
                Log.d("wmprof", "WebView 绑定独立 profile：" + name);
                bound = true;
            } catch (Throwable t) {
                Log.w("wmprof", "绑定 profile 失败，退回共用登录态：" + t);
            }
        }
        /* 注入必须放在 setProfile **之后**：切 profile 可能换渲染进程，
           之前挂上的 document-start 脚本会跟着丢（实测：注入日志有、iframe 里就是不生效）。 */
        hookAtDocumentStart(web);
        return bound;
    }

    /**
     * 在**所有 frame 的 document-start** 注入采集钩子（Hook.INSTALL）。
     *
     * ===================== 为什么非这么早不可 =====================
     * 美团商家中心的订单列表跑在 iframe 里，iframe 一加载完就发
     *   POST /gw/api/unified/r/order/list/page/history
     * 我们在 onPageFinished / MutationObserver 里补钩的那些 window：
     *   · iframe 还没导航时，钩到的是 about:blank 的 window，导航后会被新 window 替换；
     *   · 等 iframe 的 load 事件再钩，页面自己的首屏请求早就发完了。
     * 实测结果就是这条接口**一条都抓不到**：日志里只有 1KB 的计数接口
     * （order/list/interval），「订单路[无]」，美团订单一单也进不来。
     *
     * addDocumentStartJavaScript 是官方给的唯一「在页面脚本之前、且覆盖所有 frame
     * （含 iframe 导航后的新 window）」的注入点，要求 WebView 支持该特性（API 26+）。
     * 不支持就退回老做法（onPageStarted + onPageFinished + 定时扫描）——
     * 京东/淘宝不受影响，它们的数据在主文档里请求，常规注入够早。
     */
    public static void hookAtDocumentStart(WebView web) {
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                Log.d("wmhook", "本机不支持 document-start 注入，退回常规注入");
                return;
            }
            WebViewCompat.addDocumentStartJavaScript(web, Hook.INSTALL,
                    java.util.Collections.singleton("*"));
            Log.d("wmhook", "已挂 document-start 注入（覆盖 iframe）");
        } catch (Throwable t) {
            Log.w("wmhook", "document-start 注入失败：" + t);
        }
    }

    /**
     * 这个 WebView 该用哪个 CookieManager。
     * 绑了 profile 就必须用 profile 自己那份（进程默认那份是共用的，用了等于没隔离）。
     */
    public static CookieManager cookies(WebView web) {
        try {
            if (web != null && supported()) {
                return WebViewCompat.getProfile(web).getCookieManager();
            }
        } catch (Throwable ignored) {}
        return CookieManager.getInstance();
    }

    /**
     * 删店时把这家店的 profile 一起删掉（登录态、localStorage 都不留）。
     * 还有活着的 WebView 挂着这个 profile 时系统会抛异常 —— 那就算了，下次开机再清。
     */
    public static void delete(String accountId) {
        if (accountId == null || !supported()) return;
        try {
            boolean gone = ProfileStore.getInstance().deleteProfile(nameOf(accountId));
            Log.d("wmprof", "删除 profile " + nameOf(accountId) + " → " + gone);
        } catch (Throwable t) {
            Log.w("wmprof", "删除 profile 失败（可能还有页面开着）：" + t);
        }
    }

    private Profiles() {}
}
