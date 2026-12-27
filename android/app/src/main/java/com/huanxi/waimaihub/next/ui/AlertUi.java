package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.huanxi.waimaihub.next.core.Notify;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 应用内提醒对话框（前台用）。
 *
 * 为什么不用 Activity：Dialog 不会把当前 Activity 推到后台，
 * 店铺页的 WebView 不收 onPause，采集器也不会被切成「后台模式」重来一遍。
 *
 * 用户要求「必须点确认」：setCancelable(false)、不能点外面关掉，只能按「去看看」或「知道了」。
 * 多条一起到的时候排队，最多挂 5 条，多的丢掉最旧的 —— 否则突然来 20 条消息要点 20 次。
 */
public final class AlertUi {

    private static final int MAX_QUEUE = 5;
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static final ArrayDeque<Item> queue = new ArrayDeque<>();
    private static Dialog cur;

    private AlertUi() {}

    private static final class Item {
        String accId, plat, store, kind, text;
        int n;
        Activity act;
    }

    public static void show(Activity act, String accId, String plat, String store,
                            String kind, int n, String text) {
        if (act == null || act.isFinishing()) return;
        Item it = new Item();
        it.act = act;
        it.accId = accId;
        it.plat = plat;
        it.store = store;
        it.kind = kind;
        it.n = n;
        it.text = text;
        queue.addLast(it);
        while (queue.size() > MAX_QUEUE) queue.pollFirst();
        pump();
    }

    /** 当前 Activity 变了（比如用户切了页），把挂在旧页面上的对话框收掉重排 */
    public static void dismissAll() {
        if (cur != null) {
            try { cur.dismiss(); } catch (Throwable ignored) {}
            cur = null;
        }
        queue.clear();
    }

    private static void pump() {
        if (cur != null) return;
        final Item it = queue.pollFirst();
        if (it == null) return;
        if (it.act == null || it.act.isFinishing() || it.act.isDestroyed()) {
            UI.post(AlertUi::pump);
            return;
        }
        try {
            Dialog d = new Dialog(it.act, android.R.style.Theme_Translucent_NoTitleBar);
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x8C000000));
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT);
            }
            FrameLayout root = new FrameLayout(it.act);
            View card = AlertCard.build(it.act, it.plat, it.store, it.kind, it.n, it.text,
                    () -> {
                        close(d);
                        jump(it);
                    },
                    () -> close(d));
            /* 宽度由 AlertCard 统一给死（WRAP_CONTENT 会把店名和按钮压成 0 宽） */
            root.addView(card, AlertCard.frame(it.act));
            d.setContentView(root);
            d.setCancelable(false);
            d.setCanceledOnTouchOutside(false);
            d.show();
            cur = d;
            android.util.Log.d("wmui", "弹提醒 " + it.kind + " " + it.store);
            /* ROM 把对话框吃掉时（部分机型的「后台弹窗」限制会让 show() 静默失败），
               队列不能就此卡死 —— 1.5 秒还没真的显示出来，就丢掉这条继续下一条。 */
            UI.postDelayed(() -> {
                if (cur == d && !d.isShowing()) {
                    android.util.Log.w("wmui", "对话框没显示出来，跳过 " + it.kind + " " + it.store);
                    cur = null;
                    UI.post(AlertUi::pump);
                }
            }, 1500);
        } catch (Throwable t) {
            android.util.Log.w("wmui", "弹提醒失败 " + t);
            UI.post(AlertUi::pump);
        }
    }

    private static void close(Dialog d) {
        try { d.dismiss(); } catch (Throwable ignored) {}
        if (cur == d) cur = null;
        /* 关掉之后立刻看队列里还有没有下一条 */
        UI.post(AlertUi::pump);
    }

    private static void jump(Item it) {
        try {
            final String page = "msg".equals(it.kind) ? "msg" : "order";
            if (it.act == null || it.act.isFinishing()) return;
            /* 正站在某家店的页面上：直接切到那家店的消息/订单页。
               不要 startActivity(CLEAR_TOP) —— 那会把进店页连同 WebView 一起销毁重建，
               用户点一下提醒反而把店铺页刷新了（流量白花、还要重新登录态）。 */
            if (it.act instanceof StoreWebActivity) {
                ((StoreWebActivity) it.act).openPlatformOf(it.accId, page);
                return;
            }
            if (it.act instanceof StoresActivity) {
                ((StoresActivity) it.act).jumpTo(it.accId, page);
                return;
            }
            android.content.Intent i = new android.content.Intent(it.act, StoresActivity.class);
            i.putExtra(Notify.EX_ACC, it.accId);
            i.putExtra(Notify.EX_KIND, page);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP);
            it.act.startActivity(i);
        } catch (Throwable ignored) {}
    }

    /** 给首页用：把排队中的提醒清掉（用户已经手动进去看过了） */
    public static void forget(List<String> accIds) {
        if (accIds == null || accIds.isEmpty()) return;
        List<Item> keep = new ArrayList<>();
        for (Item i : queue) if (!accIds.contains(i.accId)) keep.add(i);
        queue.clear();
        queue.addAll(keep);
    }
}
