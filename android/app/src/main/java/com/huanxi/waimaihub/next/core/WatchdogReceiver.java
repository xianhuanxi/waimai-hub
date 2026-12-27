package com.huanxi.waimaihub.next.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 看门狗闹钟的接收器。
 *
 * 静态注册（Manifest 里 <receiver>，不写 intent-filter，用显式 Intent 发）：
 * 应用进程被杀掉以后，闹钟到点仍然能把进程拉起来跑这一段代码 —— 这正是它的意义。
 */
public class WatchdogReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.huanxi.waimaihub.next.WATCHDOG";

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            Watchdog.tick(context.getApplicationContext());
        } catch (Throwable t) {
            android.util.Log.w("wmwd", "巡检异常", t);
        }
    }
}
