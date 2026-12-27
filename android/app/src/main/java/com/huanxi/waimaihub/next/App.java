package com.huanxi.waimaihub.next;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.PowerManager;

import com.huanxi.waimaihub.next.core.Crash;
import com.huanxi.waimaihub.next.core.Notify;
import com.huanxi.waimaihub.next.ui.AlertActivity;

/**
 * 全局壳：只做两件事 —— 记住「现在有没有界面在前台」，以及把通知渠道建好。
 *
 * 提醒要按场景分两路走：
 *   · 前台 + 屏幕亮着 → 应用内对话框（不打断 WebView，采集不断）；
 *   · 后台 / 息屏     → 通知栏（息屏时由系统拉起全屏提醒页）。
 * 没有这个「前台是谁」的判断，息屏时弹一个看不见的 Dialog，等于没提醒。
 */
public class App extends Application {

    private static App I;
    private static int started = 0;
    private static Activity cur;

    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        /* 崩溃落盘：后台崩了用户看不见，logcat 也会被系统回收，事后只能靠这个文件查 */
        try { Crash.install(this); } catch (Throwable ignored) {}
        try { Notify.ensureChannels(this); } catch (Throwable ignored) {}
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}

            @Override
            public void onActivityStarted(Activity a) {
                started++;
                /* 提醒页自己不算「有界面在用」：否则弹它的那一刻会被判成前台，
                   下次提醒又去弹对话框，形成两个弹窗打架。 */
                if (!(a instanceof AlertActivity)) cur = a;
            }

            @Override
            public void onActivityStopped(Activity a) {
                started = Math.max(0, started - 1);
                if (cur == a) cur = null;
            }

            @Override public void onActivityResumed(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
        });
    }

    /** 有界面在跑（可能被别的应用盖住，这里只作粗判） */
    public static boolean foreground() {
        return started > 0;
    }

    public static Activity current() {
        return cur;
    }

    /** 屏幕亮着。息屏时即便 Activity 还「在前台」，用户也看不见对话框 */
    public static boolean screenOn() {
        try {
            if (I == null) return true;
            PowerManager pm = (PowerManager) I.getSystemService(POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }
}
