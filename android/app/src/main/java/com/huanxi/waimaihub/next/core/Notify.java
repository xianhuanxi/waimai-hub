package com.huanxi.waimaihub.next.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.ui.AlertActivity;
import com.huanxi.waimaihub.next.ui.StoresActivity;

/**
 * 通知栏 + 息屏亮屏弹窗。
 *
 * 为什么单独一条通道而不是全塞进 Toast：
 *   · Toast 只在应用看得见时才有意义，锁屏/切走就什么都没有；
 *   · 通知能留痕、能被点开，还能带「全屏 Intent」在息屏时亮屏弹出。
 *
 * 三类提醒各自一条渠道（订单 / 消息 / 退货）：系统设置里可以单独关掉某一类的
 * 声音或横幅，不影响另外两类 —— 顾客消息多的时候，用户通常只想关消息。
 *
 * 通知 id 按「类型」固定（同店同类覆盖），不按条数累加：
 * 半小时来 20 条消息也只会看到一条「一店，有一条新消息」，点进去看列表。
 */
public final class Notify {

    public static final String CH_ORDER = "alert_order";
    public static final String CH_MSG = "alert_msg";
    public static final String CH_REFUND = "alert_refund";
    /** 常驻采集提示（前台服务用，见后续版本） */
    public static final String CH_COLLECT = "collect";

    /** 点通知要落到哪家店、哪一页 */
    public static final String EX_ACC = "jump_acc";
    public static final String EX_KIND = "jump_kind";

    private static final int ID_ORDER = 7101;
    private static final int ID_MSG = 7102;
    private static final int ID_REFUND = 7103;
    private static final int ID_SCREEN_BASE = 7300;

    private Notify() {}

    // ==================== 渠道 ====================

    public static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = nm(c);
        if (nm == null) return;
        mk(nm, CH_ORDER, "新订单", "有新的外卖订单进来", NotificationManager.IMPORTANCE_HIGH);
        mk(nm, CH_MSG, "新消息", "顾客发来新消息", NotificationManager.IMPORTANCE_HIGH);
        mk(nm, CH_REFUND, "退货退款", "顾客申请退货/退款", NotificationManager.IMPORTANCE_HIGH);
        mk(nm, CH_COLLECT, "后台采集", "常驻运行提示（不影响使用）", NotificationManager.IMPORTANCE_LOW);
    }

    /**
     * 建一个渠道（仅 API 26+）。
     *
     * 调用方 `ensureChannels` 第一行就有 `SDK_INT < O return`，所以运行时不会走到这里；
     * 但静态检查看不到那层保护，`lintRelease` 会把它判成「minSdk 24 上调用了 26 的 API」
     * 并直接 abort。加标注是给 lint 看的，不改变任何运行行为。
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    private static void mk(NotificationManager nm, String id, String name, String desc, int imp) {
        try {
            NotificationChannel ch = new NotificationChannel(id, name, imp);
            ch.setDescription(desc);
            ch.enableVibration(true);
            ch.setShowBadge(true);
            /* 息屏时也要能亮屏：渠道本身不能是「静音」，否则系统不点亮屏幕 */
            if (imp >= NotificationManager.IMPORTANCE_HIGH) {
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            }
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    private static NotificationManager nm(Context c) {
        try {
            return (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 权限 ====================

    /** Android 13 起通知要用户授权；没授权时通知会被系统直接丢掉，必须先问。 */
    public static boolean canNotify(Context c) {
        if (Build.VERSION.SDK_INT < 33) return true;
        try {
            return c.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Android 14 起「锁屏全屏弹窗」不再默认授予，必须在系统设置里手动打开。
     * 未授予时通知照常发，但息屏只会亮一下、不会盖在锁屏上。
     */
    public static boolean canFullScreen(Context c) {
        if (Build.VERSION.SDK_INT < 34) return true;
        try {
            NotificationManager n = nm(c);
            return n != null && n.canUseFullScreenIntent();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 跳到「允许使用全屏通知」的系统页面（各家 ROM 文案不同，找不到就落到应用详情）。 */
    public static Intent fullScreenSetting(Context c) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                Intent i = new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT");
                i.setData(Uri.parse("package:" + c.getPackageName()));
                return i;
            } catch (Throwable ignored) {}
        }
        return appDetail(c);
    }

    public static Intent appDetail(Context c) {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        i.setData(Uri.parse("package:" + c.getPackageName()));
        return i;
    }

    public static Intent channelSetting(Context c, String channelId) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent i = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, c.getPackageName());
            i.putExtra(Settings.EXTRA_CHANNEL_ID, channelId);
            return i;
        }
        return appDetail(c);
    }

    /**
     * 应用级通知设置页（就是各家 ROM 上那个「允许通知 / 锁屏 / 横幅 / 铃声」总览页）。
     *
     * 「锁屏」「横幅」这两个勾选框安卓没有公开 API 能代勾（ColorOS 上是应用级开关，
     * 渠道 importance 再高也要用户点一下），所以这里只负责把用户送到那一页。
     */
    public static Intent appNotifySetting(Context c) {
        /* ACTION_APP_NOTIFICATION_SETTINGS 是 API 26 才有的常量。
           在 24/25 上它只是个系统不认识的字符串 → ActivityNotFound，
           虽然下面有 catch 会回退，但先判版本更干净（也顺手消掉 lint 的 InlinedApi）。 */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, c.getPackageName());
                return i;
            } catch (Throwable ignored) {}
        }
        return appDetail(c);
    }

    // ==================== 发通知 ====================

    /**
     * @param accId 店铺 id（点击后落到这家店）
     * @param plat  平台名（美团外卖/淘宝闪购/京东秒送）
     * @param store 店铺名（一店）
     * @param kind  order / refund / msg
     * @param n     条数
     * @param text  播报/正文文案（与语音同一句）
     */
    public static void post(Context c, String accId, String plat, String store,
                            String kind, int n, String text) {
        if (!Prefs.notifyBar(c)) return;
        if (!canNotify(c)) return;
        NotificationManager nm = nm(c);
        if (nm == null) return;

        String ch = CH_MSG;
        int id = ID_MSG;
        if ("order".equals(kind)) { ch = CH_ORDER; id = ID_ORDER; }
        else if ("refund".equals(kind)) { ch = CH_REFUND; id = ID_REFUND; }

        String title = build(plat, store);
        if (title.isEmpty()) title = text;

        /* 点通知 → 首页带上店铺与页面，首页负责真正进店（见 StoresActivity.handleJump） */
        Intent open = new Intent(c, StoresActivity.class);
        open.putExtra(EX_ACC, accId == null ? "" : accId);
        open.putExtra(EX_KIND, "msg".equals(kind) ? "msg" : "order");
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, id, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(c, ch) : new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_MESSAGE);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
        }

        /* 息屏亮屏弹窗：只有开关开着、系统允许时才挂全屏 Intent */
        if (Prefs.notifyScreen(c) && canFullScreen(c)) {
            Intent fs = new Intent(c, AlertActivity.class);
            fs.putExtra(EX_ACC, accId == null ? "" : accId);
            fs.putExtra(EX_KIND, "msg".equals(kind) ? "msg" : "order");
            fs.putExtra("alert_plat", plat);
            fs.putExtra("alert_store", store);
            fs.putExtra("alert_kind", kind);
            fs.putExtra("alert_n", n);
            fs.putExtra("alert_text", text);
            fs.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent fpi = PendingIntent.getActivity(c, ID_SCREEN_BASE + id, fs,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setFullScreenIntent(fpi, true);
        }

        try { nm.notify(id, b.build()); } catch (Throwable ignored) {}
    }

    /** 「美团外卖 · 一店」——平台和店名有一个为空就只留另一个 */
    public static String build(String plat, String store) {
        String p = plat == null ? "" : plat.trim();
        String s = store == null ? "" : store.trim();
        if (p.isEmpty()) return s;
        if (s.isEmpty()) return p;
        return p + " · " + s;
    }

    /** 清掉某类提醒（比如用户在应用里已经看过了） */
    public static void clear(Context c, String kind) {
        NotificationManager nm = nm(c);
        if (nm == null) return;
        int id = "order".equals(kind) ? ID_ORDER : ("refund".equals(kind) ? ID_REFUND : ID_MSG);
        try { nm.cancel(id); } catch (Throwable ignored) {}
    }

    public static void clearAll(Context c) {
        NotificationManager nm = nm(c);
        if (nm == null) return;
        try {
            nm.cancel(ID_ORDER);
            nm.cancel(ID_MSG);
            nm.cancel(ID_REFUND);
        } catch (Throwable ignored) {}
    }
}
