package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.view.View;

import com.huanxi.waimaihub.next.data.Prefs;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/**
 * 屏幕方向的唯一口径，**全局**的。
 *
 * 为什么是全局：以前底栏的转向键只对「当前这一页」调 setRequestedOrientation，
 * 于是在店铺页横过来、再点「店铺」回列表，列表还是竖屏的 ——
 * 用户看到的是「转了个假的」。屏幕方向本来就是「怎么拿手机」，不是某一页的局部属性，
 * 所以这里改成：一份状态（存 Prefs）＋ 所有活着的页面一起跟随。
 *
 * 状态只有一个：现在是不是横屏；冷启动也落在它上面。
 * 「横屏朝左还是朝右」是另一个维度，见 Prefs.orientDir。
 *
 * 只对本 App 的 Activity request 方向，**不读也不改系统「自动旋转」开关**，
 * 退出 App 后别的软件照旧。
 */
final class Orientation {

    /**
     * 登记簿：所有要跟随全局方向的页面。
     * 锁屏提醒页（AlertActivity）不登记 —— 它是盖在锁屏上的一张卡片，
     * 竖屏读起来最自然，不该被「店铺页横着」带着转。
     */
    private static final ArrayList<WeakReference<Activity>> LIVE = new ArrayList<>();

    private Orientation() {}

    // ==================== 登记 / 落位 ====================

    /** 页面 onCreate 时登记：登记即按「当前全局方向」落位，不用管以前是横是竖。 */
    static void attach(Activity a) {
        if (a == null) return;
        prune();
        for (WeakReference<Activity> w : LIVE) {
            if (w.get() == a) { applyNow(a); return; }
        }
        LIVE.add(new WeakReference<>(a));
        applyNow(a);
    }

    static void detach(Activity a) {
        if (a == null) return;
        for (int i = LIVE.size() - 1; i >= 0; i--) {
            Activity x = LIVE.get(i).get();
            if (x == null || x == a) LIVE.remove(i);
        }
    }

    /** 按全局方向把这个页面摆正（不改变全局状态）。 */
    static void applyNow(Activity a) {
        if (a == null) return;
        boolean land = Prefs.defaultLandscape(a);
        if (land) toLandscape(a);
        else toPortrait(a);
        /* 方向落位的同时把状态栏一起对齐：
           竖屏要它（浅底深字），横屏整条隐藏、画面吃满高度。 */
        syncSystemBars(a);
        android.util.Log.d("wmori", "apply " + a.getClass().getSimpleName()
                + " land=" + land
                + " cfg=" + a.getResources().getConfiguration().orientation);
    }

    /**
     * 状态栏显隐：**全局一口径** —— 竖屏显示、横屏隐藏。所有登记过的页面都走这里。
     *
     * 2026-12-10 用户口径：「横版我想所有页面都隐藏消息栏，现在只有进店才隐藏」——
     * 原来只有 StoreWebActivity 自己有一份（syncSystemBars），首页还顶着一条状态栏。
     * 现在抽到这里，首页/订单页/消息页/设置页（同一个 Activity 的四层）与进店页共享同一套。
     *
     * 横屏隐藏后下滑仍能临时唤出（BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE），不会「再也摸不到」。
     */
    static void syncSystemBars(Activity a) {
        if (a == null) return;
        boolean portrait = isPortrait(a);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = a.getWindow().getInsetsController();
                if (c != null) {
                    if (portrait) {
                        c.show(android.view.WindowInsets.Type.statusBars());
                        c.setSystemBarsAppearance(
                                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                    } else {
                        c.hide(android.view.WindowInsets.Type.statusBars());
                        c.setSystemBarsBehavior(android.view.WindowInsetsController
                                .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    }
                }
            } else {
                int vis = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (!portrait) vis |= View.SYSTEM_UI_FLAG_FULLSCREEN;
                a.getWindow().getDecorView().setSystemUiVisibility(vis);
            }
        } catch (Throwable ignored) {}
    }

    /** 全局方向变了：所有活着的页面立刻跟上（包括正在后台的那一页）。 */
    static void applyAll() {
        prune();
        for (WeakReference<Activity> w : LIVE) {
            Activity a = w.get();
            if (a != null) applyNow(a);
        }
    }

    private static void prune() {
        for (int i = LIVE.size() - 1; i >= 0; i--) {
            if (LIVE.get(i).get() == null) LIVE.remove(i);
        }
    }

    // ==================== 具体方向 ====================

    static void toPortrait(Activity a) {
        a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    static void toLandscape(Activity a) {
        a.setRequestedOrientation(Prefs.orientDir(a) == Prefs.DIR_RIGHT
                ? ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
    }

    /**
     * 底栏那个转向键：竖 ↔ 横，**一次改全局**。
     *
     * 写进 Prefs 是有意的：这样回列表、回订单页、甚至退出重进，都还是这个方向；
     * 用户按的是一台「手机怎么放」，不是一页「这页怎么显示」。
     */
    static void toggle(Activity a) {
        boolean land = isPortrait(a);
        Prefs.setDefaultLandscape(a, land);
        android.util.Log.d("wmori", "toggle by " + a.getClass().getSimpleName()
                + " portrait=" + isPortrait(a) + " -> land=" + land);
        applyAll();
    }

    /** 设置页改了「横屏朝哪边」：所有正横着的页面立刻翻转；竖着的不动。 */
    static void applyDir() {
        prune();
        for (WeakReference<Activity> w : LIVE) {
            Activity a = w.get();
            if (a != null && !isPortrait(a)) toLandscape(a);
        }
    }

    static boolean isPortrait(Activity a) {
        Configuration c = a.getResources().getConfiguration();
        return c.orientation != Configuration.ORIENTATION_LANDSCAPE;
    }
}
