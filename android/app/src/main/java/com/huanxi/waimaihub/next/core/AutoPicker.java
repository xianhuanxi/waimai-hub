package com.huanxi.waimaihub.next.core;

import android.content.Context;
import android.os.Handler;
import android.webkit.WebView;

import com.huanxi.waimaihub.next.data.Db;
import com.huanxi.waimaihub.next.data.Prefs;

import java.util.List;

/**
 * 自动拣货（「拣货完成」代点）—— 独立模块。
 *
 * 支持平台：美团外卖（yiyao 订单页，2026-12-12 起）、淘宝闪购（nr.ele.me 订单处理页，2026-12-22 起）。
 *
 * 从 {@link Collector} 的心跳里拆出来的原因：这一步**会真实改变订单状态**
 * （点完骑手就收到通知、店里要按已拣货履约），和采集是两件事，出事代价也不同。
 * 拆开之后它有自己的一整套：开关、节流、待办表、重试与放弃规则、日志 tag（wmpick）。
 *
 * 实测链路（2026-12-12 真机，yiyao.meituan.com 同源 iframe）：
 *   卡片 [class*=order-card] 的 innerText 含 19 位订单号 → 卡片内 button「拣货完成」
 *   → 点一下**不生效**，会弹「拣货提醒」确认框，框里按钮也叫「拣货完成」，必须再点一次。
 *
 * 三条安全线（点错单是事故，所以宁可不动）：
 *  ① 只认**订单号全等**的卡片，绝不按「第几个按钮」猜；
 *  ② 「历史订单」页也有同一张卡片但没有拣货按钮，找不到按钮时先切「未处理」列表再判；
 *  ③ 待办有有效期：开关关过一段时间再打开，不会把几小时前的单补点一遍。
 *
 * 2026-12-13 补的两条（用户报「二店那单没点、一店那单点了」）：
 *  ④ **点完必须回头验页面**：老写法把「点了、但没弹确认框」当成成功（no-dialog），
 *     库里记 done 就再也不试了 —— 用户看到的就是「一直没拣货」。现在点完 1.7 秒回读卡片：
 *     单号不在了 / 按钮没了 = 成了；按钮还在 = 继续试（最多 10 次、每 20 秒一次，约 3 分半）。
 *  ⑤ 全程写 `pick.log`（外部 files 目录，adb 可直接 pull），
 *     「等页面 / 未点到 / 点了没生效 / 已验证」每种结局都有据可查，不再靠猜。
 */
public final class AutoPicker {

    private AutoPicker() {}

    /** 入库后多久才代点：3 分钟（2026-12-19 用户口径从 4 分钟改 3 分钟）。 */
    public static final long DELAY_MS = 3 * 60_000L;
    /**
     * 同一单两次尝试的最小间隔。
     *
     * 从 45 秒降到 20 秒（跟心跳同频）：实测二店 / 一店两单都是「用时 4:50 左右」才完成 ——
     * 第一次点的时候页面还停在「历史订单」列表、找不到拣货按钮，切到「未处理」后
     * 又要白等 45 秒才轮第二轮。现在到点后每 20 秒试一次，10 次覆盖约 3 分半。
     */
    public static final long RETRY_MS = 20_000L;
    /** 失败上限：卡片一直不在（单被取消 / 已拣完）就别一直试。 */
    public static final int MAX_TRY = 10;
    /**
     * 到点后「连续多点几次」：一轮连发 5 次、每次隔 4 秒（2026-12-19 用户口径）。
     * 以前靠心跳 20 秒试一次，页面切到未处理列表还没渲染完就白等 20 秒。
     * 连发期间每次都会重读数据库：点成了/放弃了就立刻停，不会重复点。
     */
    public static final int BURST_N = 5;
    public static final long BURST_GAP_MS = 4_000L;
    /**
     * 待办有效期：超过这个点还没执行，直接作废。
     *
     * 这条专门对付「开了又关、关了又开」：关闭期间登记的待办会一直躺在库里，
     * 一打开就全部到期，等于把过时的单集体点一遍 —— 那不是自动拣货，是批量改单。
     */
    public static final long STALE_MS = 30 * 60_000L;
    /** 轮询节流：20 秒一拍，够快也不磨电池。 */
    private static final long SWEEP_MS = 20_000L;
    /** 点完等多久回读页面（确认框 700ms 弹、列表刷新还要一会儿）。 */
    private static final long VERIFY_MS = 1_700L;

    private static long sweptAt = 0;

    /**
     * 这一拍「有到期待办、但订单页不在」的账号。
     * 采集器淘汰驻留页时要绕开它们 —— 否则越淘汰越没机会点，拖到 6 分钟还是人手点。
     */
    private static volatile java.util.Set<String> protect = java.util.Collections.emptySet();

    /** 「等页面」日志的节流：同一单 5 分钟只记一条，别把日志刷满。 */
    private static final java.util.Map<String, Long> waitLogged = new java.util.HashMap<>();

    /** 正在连发点击的账号：这十几秒里别把它的订单页淘汰掉。 */
    private static final java.util.Set<String> bursting =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** 这家店的订单页这一拍要不要保着（供 Collector 判断能否淘汰）。 */
    public static boolean protectedAcc(String acc) {
        return acc != null && (protect.contains(acc) || bursting.contains(acc));
    }

    /**
     * 采集侧提供的「能点的订单页」。
     *
     * 只暴露代点需要的四样东西，不把 Collector 的内部结构（Park）漏给外面，
     * 这样自动拣货要挪位置、要单测，都不牵动采集器。
     */
    public interface Host {
        WebView web();

        String account();

        String storeName();

        long lastTryAt();

        void lastTryAt(long ms);

        /** 平台索引：0=美团外卖 1=淘宝闪购 2=京东秒送（见 Platforms），默认按美团处理。 */
        default int platform() {
            return 0;
        }
    }

    /** 开关（设置页「自动拣货 · 美团外卖」）。false 时一拍都不执行，也不登记。 */
    public static boolean enabled(Context c) {
        return Prefs.autoPick(c);
    }

    /** 新单登记：只有开关打开、平台是美团/淘宝闪购、且是真新单时才进来（调用方判平台）。 */
    public static void todo(Context app, Db db, String acc, String no) {
        if (!enabled(app)) return;
        if (acc == null || acc.isEmpty() || no == null || no.isEmpty()) return;
        db.pickTodo(acc, no, System.currentTimeMillis());
    }

    /**
     * 一拍。由采集心跳调用（20 秒节流在这里做，调用方可以每拍都调）。
     *
     * @param hosts 这一拍可用的订单页面（调用方已按「美团 + 订单页 + 已就绪」筛过）
     */
    public static void tick(Context app, Db db, Handler ui, List<Host> hosts) {
        long now = System.currentTimeMillis();
        if (now - sweptAt < SWEEP_MS) return;
        sweptAt = now;
        if (!enabled(app)) { protect = java.util.Collections.emptySet(); return; }

        List<String[]> due;
        try {
            due = db.pickDue(DELAY_MS);
        } catch (Throwable t) {
            return;
        }
        if (due.isEmpty()) { protect = java.util.Collections.emptySet(); return; }

        java.util.Set<String> need = new java.util.HashSet<>();
        try {
            for (String[] t : due) {
                String no = t[0], acc = t[1];
                long at = 0;
                int tries = 0;
                try { at = Long.parseLong(t[2]); } catch (Exception ignored) {}
                try { tries = Integer.parseInt(t[3]); } catch (Exception ignored) {}

                if (at > 0 && now - at > STALE_MS) {
                    db.pickSet(acc, no, tries, "stale", now);
                    log(app, db, acc, no, "过期作废（登记于 " + ((now - at) / 60_000L) + " 分钟前）");
                    continue;
                }
                if (tries >= MAX_TRY) {
                    db.pickSet(acc, no, tries, "giveup", now);
                    log(app, db, acc, no, "放弃代点（试了 " + tries + " 次）");
                    continue;
                }

                Host host = null;
                for (Host h : hosts) {
                    if (h == null || h.web() == null) continue;
                    if (acc.equals(h.account())) { host = h; break; }
                }
                /* 这家店的订单页这会儿没驻留（被挤出 / 在重载）→ 留到下拍，不算失败。
                   但要记一笔，并把这家店标成「保页面」，免得一直被淘汰。 */
                if (host == null) {
                    need.add(acc);
                    String k = acc + "|" + no;
                    Long last = waitLogged.get(k);
                    if (last == null || now - last > 5 * 60_000L) {
                        waitLogged.put(k, now);
                        log(app, db, acc, no, "等页面（这家店的订单页没驻留，先不动）");
                    }
                    continue;
                }
                if (now - host.lastTryAt() < RETRY_MS) continue;
                host.lastTryAt(now);
                startBurst(app, ui, db, host, acc, no, tries);
            }
        } finally {
            protect = need;
        }
    }

    /**
     * 到点后连发：立刻点一次，之后每 4 秒再点一次，共 BURST_N 次（2026-12-19）。
     * 每次动手前都会重读数据库 —— 中途点成了（done）/ 放弃（giveup）/ 过期，后面的直接空转。
     */
    private static void startBurst(final Context app, final Handler ui, final Db db,
                                   final Host host, final String acc, final String no, final int tries) {
        bursting.add(acc);
        for (int i = 0; i < BURST_N; i++) {
            final int step = i;
            long wait = i * BURST_GAP_MS;
            if (wait <= 0) burstStep(app, ui, db, host, acc, no, step == BURST_N - 1);
            else ui.postDelayed(() -> burstStep(app, ui, db, host, acc, no, step == BURST_N - 1), wait);
        }
    }

    private static void burstStep(Context app, Handler ui, Db db, Host host,
                                  String acc, String no, boolean last) {
        if (last) bursting.remove(acc);
        try {
            int tries = -1;
            for (String[] t : db.pickDue(DELAY_MS)) {
                if (no.equals(t[0]) && acc.equals(t[1])) {
                    try { tries = Integer.parseInt(t[3]); } catch (Exception ignored) {}
                    break;
                }
            }
            if (tries < 0 || tries >= MAX_TRY) return;   // 已成 / 已放弃 / 已过期
            if (host == null || host.web() == null) return;
            pickOne(app, ui, db, host, acc, no, tries);
        } catch (Throwable ignored) {}
    }

    /**
     * 在页面里代点这一单。
     *
     * 判据只有一个：**卡片里带上这单的订单号**（全等/包含）+ 按钮文本正好是「拣货完成」。
     * 美团（0）与淘宝闪购（1）的页面结构不同，各走一套脚本；
     * 淘宝的流程（2026-12-22 电脑版 CDP 实测）：
     *   ① 订单页顶层 SPA 路由切到 `#/pc/orderProcessingPc/tab`（订单处理）；
     *   ② 订单内容在同源 iframe（nr.ele.me/.../eb_order）里；
     *   ③ 点「待拣货」tab（ant-tabs-tab-active 的判断）；
     *   ④ `.ant-tabs-tabpane-active .order-item` 里找含本单号的卡片；
     *   ⑤ 卡片里 `.btn-label` 文本为「拣货完成」→ 点它的 `.button-primary` 容器；
     *   ⑥ 点击**直接生效**（不弹确认框），卡片从待拣货列表消失。
     */
    private static void pickOne(final Context app, final Handler ui, final Db db, final Host host,
                                final String acc, final String no, final int tries) {
        final WebView v = host.web();
        if (v == null) return;
        final boolean tb = host.platform() == 1;
        final String js = tb ? tbPickJs(no) : mtPickJs(no);
        try {
            v.evaluateJavascript(js, r -> {
                String r0 = r == null ? "" : r.replace("\"", "");
                if (r0.contains("nav")) {
                    /* 页面被切到目标列表（美团「未处理」/ 淘宝「订单处理·待拣货」）：
                       这次不算失败，等路由/iframe 渲染完再看一眼 */
                    long wait = tb ? 4_000L : 3_500L;
                    host.lastTryAt(System.currentTimeMillis() - RETRY_MS + wait);
                    log(app, db, acc, no, (tb ? "淘宝切到订单处理/待拣货，" + (wait / 1000) + " 秒后重试（"
                            : "切到未处理列表，" + (wait / 1000) + " 秒后重试（") + host.storeName() + "）");
                    return;
                }
                if (!r0.contains("clicked")) {
                    db.pickSet(acc, no, tries + 1, "", System.currentTimeMillis());
                    log(app, db, acc, no, "未点到：" + r0 + "（" + host.storeName() + "）");
                    return;
                }
                ui.postDelayed(() -> verify(app, db, host, acc, no, tries), tb ? 2_500L : VERIFY_MS);
            });
        } catch (Throwable t) {
            android.util.Log.w("wmpick", "注入失败 " + no + "：" + t);
        }
    }

    /** 美团外卖（平台 0）的代点脚本：yiyao 订单页同源 iframe 的 order-card 卡片 + 确认框连点。 */
    private static String mtPickJs(String no) {
        return "(function(){try{"
                + "window.top.__pk='start';"
                + "var fs=document.querySelectorAll('iframe'),doc=null;"
                + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
                + "if(d&&d.querySelector('[class*=order-card]')){doc=d;break;}}catch(e){}}"
                + "if(!doc){window.top.__pk='no-frame';return 'no-frame';}"
                + "var cs=doc.querySelectorAll('[class*=order-card]'),hit=null;"
                + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
                /* 「历史订单」页里同样有这张卡片，但**没有**拣货按钮 ——
                   所以「找不到卡片」和「找不到按钮」都要先把页面切到「未处理」列表再判，
                   否则常驻页停在历史页时永远被判 no-btn，几次就放弃了。 */
                + "function goUnprocessed(){"
                + "try{if(location.hash.indexOf('unprocessed')<0){"
                + "location.hash='#/page/orderbusiness#/order/unprocessed';"
                + "window.top.__pk='nav';return true;}}catch(e){}return false;}"
                /* 诊断用：把「当前在哪个列表、页面上有几张卡片」带回日志。
                   2026-12-13 二店那单查到最后就是缺这一句 —— 只剩一句 no-btn，看不出为什么。 */
                + "function diag(){var h='?';try{h=(location.hash||'').slice(-26);}catch(e){}"
                + "return '#'+h+',cards='+doc.querySelectorAll('[class*=order-card]').length;}"
                + "if(!hit){if(goUnprocessed())return 'nav';window.top.__pk='no-card';return 'no-card'+diag();}"
                + "var bs=hit.querySelectorAll('button'),btn=null;"
                + "for(var k=0;k<bs.length;k++){if((bs[k].innerText||'').replace(/\\s+/g,'')==='拣货完成'&&!bs[k].disabled){btn=bs[k];break;}}"
                + "if(!btn){if(goUnprocessed())return 'nav';window.top.__pk='no-btn';return 'no-btn'+diag();}"
                + "btn.click();window.top.__pk='clicked';"
                /* 平台会弹「拣货提醒」确认框，框里那个按钮才真正生效 —— 必须连点。
                   2026-12-13 补：确认框不一定长在订单 iframe 里，也可能挂在顶层页面；
                   容器 class 也不只 modal/dialog（还有 popup/layer/confirm/alert）。
                   以前只查 iframe 里的 modal/dialog，查不到就当「没弹框」，
                   而老逻辑把「没弹框」当成成功 —— 二店那单就是这么被吃掉的。 */
                + "setTimeout(function(){try{"
                + "var KW=['拣货完成','确认拣货','确认完成','确定','确认'];"
                + "function clickBtnIn(scope,skipCard){"
                + "var out=null,all=scope.querySelectorAll('button');"
                + "for(var i=0;i<all.length;i++){var b=all[i];"
                + "if(skipCard&&hit.contains(b))continue;"
                + "var lb=(b.innerText||'').replace(/\\s+/g,'');"
                + "if(KW.indexOf(lb)<0)continue;"
                + "var r=b.getBoundingClientRect();if(r.width<20||r.height<16)continue;"
                + "var st=window.getComputedStyle(b);"
                + "if(st.display==='none'||st.visibility==='hidden'||st.pointerEvents==='none')continue;"
                + "out=b;}"
                + "return out;}"
                + "function clickInBoxes(scope){"
                + "var ds=scope.querySelectorAll('[class*=modal],[class*=dialog],[class*=popup],[class*=layer],[class*=confirm],[class*=alert],[role=dialog]');"
                + "for(var q=ds.length-1;q>=0;q--){var el=ds[q],r=el.getBoundingClientRect();"
                + "if(r.width<80||r.height<40)continue;"
                + "var b=clickBtnIn(el,true);if(b){b.click();return true;}}"
                + "return false;}"
                + "if(clickInBoxes(document)||clickInBoxes(doc)){window.top.__pk='confirmed';return;}"
                /* 顶层页面不乱点：只点弹层容器里的按钮；iframe 里可以宽一点（卡片里那个已排除） */
                + "var b3=clickBtnIn(doc,true);"
                + "if(b3){b3.click();window.top.__pk='confirmed';return;}"
                + "window.top.__pk='no-dialog';}catch(e){window.top.__pk='dlg-err';}},700);"
                + "return 'clicked';}catch(e){return 'err:'+e;}})()";
    }

    /**
     * 淘宝闪购（平台 1）的代点脚本（2026-12-22 电脑版 CDP 实测）：
     *   顶层 SPA 路由不在 orderProcessingPc → 改 hash 到 #/pc/orderProcessingPc/tab；
     *   iframe 尚未出现 / 「待拣货」tab 未选中 → 点 tab，返回 nav 等下一轮；
     *   在 .ant-tabs-tabpane-active .order-item 里找含本单号的卡片 →
     *   .btn-label 为「拣货完成」的 .button-primary → click（无确认框，直接生效）。
     */
    private static String tbPickJs(String no) {
        return "(function(){try{"
                + "window.top.__pk='start';"
                + "try{if((location.hash||'').indexOf('orderProcessingPc')<0){"
                + "location.hash='#/pc/orderProcessingPc/tab';window.top.__pk='nav';return 'nav';}}catch(e){}"
                + "var fs=document.querySelectorAll('iframe'),doc=null;"
                + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
                + "if(d&&d.querySelector('.ant-tabs-tab')){doc=d;break;}}catch(e){}}"
                /* 路由刚切、iframe 还在加载：返回 nav 让下一轮再看（不算失败） */
                + "if(!doc){window.top.__pk='wait';return 'nav';}"
                + "var tabs=doc.querySelectorAll('.ant-tabs-tab'),tab=null;"
                + "for(var i=0;i<tabs.length;i++){var tx=(tabs[i].innerText||'').replace(/\\s+/g,'');"
                + "if(tx.indexOf('待拣货')===0){tab=tabs[i];break;}}"
                + "if(!tab){window.top.__pk='no-tab';return 'no-tab';}"
                + "if(String(tab.className||'').indexOf('active')<0){tab.click();"
                + "window.top.__pk='nav';return 'nav';}"
                + "var pane=doc.querySelector('.ant-tabs-tabpane-active');"
                + "if(!pane){window.top.__pk='nav';return 'nav';}"
                + "var cs=pane.querySelectorAll('.order-item'),hit=null;"
                + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
                + "if(!hit){window.top.__pk='no-card';return 'no-card';}"
                + "var ls=hit.querySelectorAll('.btn-label'),btn=null;"
                + "for(var k=0;k<ls.length;k++){if((ls[k].innerText||'').replace(/\\s+/g,'')==='拣货完成'){"
                + "btn=ls[k].closest('.button-primary')||ls[k];break;}}"
                + "if(!btn){window.top.__pk='no-btn';return 'no-btn';}"
                + "btn.click();window.top.__pk='clicked';return 'clicked';"
                + "}catch(e){return 'err:'+e;}})()";
    }

    /**
     * 点完回读页面：这是 2026-12-13 加的关键一步。
     *
     * 老写法只信「点的时候有没有弹确认框」，弹不出来就记 no-dialog 当成成功，
     * 于是订单还挂着、库里已经 done，永远不会再试 —— 用户 6 分钟后只能自己点。
     * 现在只看**页面事实**：单号还在不在、按钮还在不在。
     */
    private static void verify(final Context app, final Db db, final Host host,
                               final String acc, final String no, final int tries) {
        WebView w2 = host.web();
        if (w2 == null) return;
        boolean tb = host.platform() == 1;
        String js = tb ? tbVerifyJs(no) : mtVerifyJs(no);
        try {
            w2.evaluateJavascript(js, r -> {
                String st = r == null ? "" : r.replace("\"", "");
                long now = System.currentTimeMillis();
                if (st.contains("gone") || st.contains("nogbtn")) {
                    db.pickSet(acc, no, tries + 1, "done", now);
                    bursting.remove(acc);
                    log(app, db, acc, no, "已代点拣货完成（验证：" + st + "，" + host.storeName() + "）");
                    /* 给一句看得见的回执：用户 2026-12-13 报「以为没点、自己又点了一次」，
                       根子在于点完毫无反馈。一行 toast 成本最低，不影响播报。 */
                    try {
                        android.widget.Toast.makeText(app.getApplicationContext(),
                                "已自动拣货 · " + host.storeName(),
                                android.widget.Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {}
                } else if (st.contains("still")) {
                    db.pickSet(acc, no, tries + 1, "", now);
                    log(app, db, acc, no, "点了但按钮还在，稍后重试（" + host.storeName() + "）");
                } else {
                    /* 看不到页面（被重载 / iframe 还没回来）：不猜成功，留待下一拍 */
                    db.pickSet(acc, no, tries + 1, "", now);
                    log(app, db, acc, no, "点了但无法验证：" + st + "，稍后重试（" + host.storeName() + "）");
                }
            });
        } catch (Throwable t) {
            android.util.Log.w("wmpick", "验收失败 " + no + "：" + t);
        }
    }

    /** 美团外卖（平台 0）回读脚本：order-card 卡片在不在、拣货完成按钮在不在。 */
    private static String mtVerifyJs(String no) {
        return "(function(){try{"
                + "function R(x){return x+'|'+((window.top&&window.top.__pk)||'');}"
                + "var fs=document.querySelectorAll('iframe'),doc=null;"
                + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
                + "if(d&&d.querySelector('[class*=order-card]')){doc=d;break;}}catch(e){}}"
                + "if(!doc)return R('nodoc');"
                + "var cs=doc.querySelectorAll('[class*=order-card]'),hit=null;"
                + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
                + "if(!hit)return R('gone');"
                + "var bs=hit.querySelectorAll('button');"
                + "for(var k=0;k<bs.length;k++){if((bs[k].innerText||'').replace(/\\s+/g,'')==='拣货完成'&&!bs[k].disabled)return R('still');}"
                + "return R('nogbtn');}catch(e){return 'unknown';}})()";
    }

    /**
     * 淘宝闪购（平台 1）回读脚本：只看「待拣货」tab 的激活面板里还有没有这张卡。
     * 待拣货 tab 不在前台时返回 tab-off（不猜成功）；卡片消失 = 拣货成了。
     */
    private static String tbVerifyJs(String no) {
        return "(function(){try{"
                + "function R(x){return x+'|'+((window.top&&window.top.__pk)||'');}"
                + "try{if((location.hash||'').indexOf('orderProcessingPc')<0)return R('nav');}catch(e){}"
                + "var fs=document.querySelectorAll('iframe'),doc=null;"
                + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
                + "if(d&&d.querySelector('.ant-tabs-tab')){doc=d;break;}}catch(e){}}"
                + "if(!doc)return R('nodoc');"
                + "var tabs=doc.querySelectorAll('.ant-tabs-tab'),tab=null;"
                + "for(var i=0;i<tabs.length;i++){var tx=(tabs[i].innerText||'').replace(/\\s+/g,'');"
                + "if(tx.indexOf('待拣货')===0){tab=tabs[i];break;}}"
                + "if(!tab||String(tab.className||'').indexOf('active')<0)return R('tab-off');"
                + "var pane=doc.querySelector('.ant-tabs-tabpane-active');"
                + "if(!pane)return R('nopane');"
                + "var cs=pane.querySelectorAll('.order-item'),hit=null;"
                + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
                + "if(!hit)return R('gone');"
                + "var ls=hit.querySelectorAll('.btn-label');"
                + "for(var k=0;k<ls.length;k++){if((ls[k].innerText||'').replace(/\\s+/g,'')==='拣货完成')return R('still');}"
                + "return R('nogbtn');}catch(e){return 'unknown';}})()";
    }

    // ==================== 留痕 ====================

    /**
     * 一句话写三处：logcat（现场看）、pick.log（事后 pull）、必要时带店名。
     * pick.log 在 /sdcard/Android/data/包名/files/，超过 400KB 轮转一份 .1。
     */
    static void log(Context c, Db db, String acc, String no, String msg) {
        String line = nameOf(db, acc) + " " + no + " " + msg;
        android.util.Log.d("wmpick", line);
        if (c == null) return;
        try {
            java.io.File dir = c.getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File f = new java.io.File(dir, "pick.log");
            if (f.length() > 400_000L) {
                java.io.File old = new java.io.File(dir, "pick.log.1");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + line + "\n");
            w.close();
        } catch (Throwable ignored) {}
    }

    private static String nameOf(Db db, String acc) {
        try {
            String n = db == null ? null : db.accName(acc);
            if (n != null && !n.isEmpty()) return n;
        } catch (Throwable ignored) {}
        return acc == null ? "?" : acc;
    }
}
