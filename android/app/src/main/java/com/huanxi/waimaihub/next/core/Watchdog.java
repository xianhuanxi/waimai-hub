package com.huanxi.waimaihub.next.core;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 采集看门狗。
 *
 * 用 `setAndAllowWhileIdle` 每 10 分钟响一次，检查采集循环是不是还活着：
 *   · 进程被 ROM 杀掉 → 广播把进程拉起来（自启动权限开着才会成）；
 *   · WebView 崩溃 / Handler 链条断了 → `started` 还是 true，但 step 永远不会再跑，
 *     只有「多久没动静」能发现，靠 lastActive() 判断；
 *   · 循环正常 → 什么都不做，只重排下一次闹钟。
 *
 * 为什么用 inexact（setAndAllowWhileIdle 而不是 setExactAndAllowWhileIdle）：
 * 精确闹钟在 Android 12+ 需要 SCHEDULE_EXACT_ALARM 权限，用户得去系统设置里单独开，
 * 而这个场景根本不需要精确到秒 —— Doze 下系统本来就把这类闹钟限制在 9~15 分钟一次。
 *
 * 实测（一加 ColorOS 14，force-idle 深睡 3 分钟）：应用在电池白名单时采集完全不受影响，
 * 每分钟 3~7 轮。所以闹钟不是主通道，是**兜底**：白名单被清、换手机、进程被杀时才起作用。
 */
public final class Watchdog {

    private static final String TAG = "wmwd";
    private static final int REQ = 4207;

    /** 10 分钟一轮（Doze 允许的最短粒度，再短系统也会压到 ~9 分钟） */
    private static final long INTERVAL = 10 * 60_000L;
    /** 超过这么久没有任何一次采集 = 循环死了。正常轮内间隔 6~9 秒、轮末 15 秒 */
    private static final long STALE = 3 * 60_000L;

    private Watchdog() {}

    private static PendingIntent pi(Context c) {
        Intent i = new Intent(c, WatchdogReceiver.class);
        i.setAction(WatchdogReceiver.ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, REQ, i, flags);
    }

    public static void schedule(Context c) {
        if (c == null) return;
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long at = System.currentTimeMillis() + INTERVAL;
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c));
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi(c));
            }
            android.util.Log.d(TAG, "下次巡检 " + INTERVAL / 60000 + " 分钟后");
        } catch (Throwable t) {
            android.util.Log.w(TAG, "排闹钟失败", t);
        }
    }

    public static void cancel(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pi(c));
        } catch (Throwable ignored) {}
    }

    /** 闹钟响了（BroadcastReceiver 在主线程，可以直接动 Collector）。 */
    static void tick(Context c) {
        long last = Collector.lastActive();
        long now = System.currentTimeMillis();
        long idle = last <= 0 ? Long.MAX_VALUE : now - last;

        boolean serviceUp = CollectService.running();
        boolean loopAlive = idle < STALE;

        if (!serviceUp) {
            android.util.Log.w(TAG, "服务不在，重新拉起");
            CollectService.ensure(c);
        } else if (!loopAlive) {
            android.util.Log.w(TAG, "采集已停 " + (idle / 1000) + " 秒，重建循环");
            try { Collector.get(c).revive("超过 " + (idle / 1000) + " 秒无采集"); }
            catch (Throwable t) { android.util.Log.w(TAG, "重建失败", t); }
        } else {
            android.util.Log.d(TAG, "巡检正常 · 上次采集 " + (idle / 1000) + " 秒前 · "
                    + "队列 " + (serviceUp ? "在" : "不在"));
        }
        schedule(c);   // 无论如何重排下一次
    }
}
