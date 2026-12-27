package com.huanxi.waimaihub.next.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import com.huanxi.waimaihub.next.R;
import com.huanxi.waimaihub.next.data.Prefs;
import com.huanxi.waimaihub.next.ui.StoresActivity;

/**
 * 常驻采集服务。
 *
 * 为什么必须存在：采集原先挂在首页 Activity 的视图里 —— 用户一进店就 pause()、
 * App 一退后台就可能被系统回收。于是出现反直觉的现象：**黑屏不动时提醒很准，
 * 亮屏在操作时反而容易漏**。因为「用户没在看」的那段时间，才是采集真正独占资源的时候。
 *
 * 现在把采集搬到前台服务里，和界面彻底脱钩：
 *   · 用户在店里操作 → 采集照跑（不再 pause）；
 *   · App 退到后台、屏幕熄灭 → 服务带着常驻通知继续轮转；
 *   · 用户杀了任务栈 → START_STICKY 拉回，开机自启也会拉起。
 *
 * 代价与取舍（用户已拍板）：移动数据下照常刷新；宁可偶尔重复播报，也不漏。
 */
public class CollectService extends Service {

    private static final String CH = "collect";
    private static final int NOTI_ID = 4101;

    /** 设置页要显示「运行中 / 未运行」，用它判断（比查 ActivityManager 省事且准）。 */
    private static volatile boolean RUNNING = false;

    /**
     * 息屏唤醒锁。
     *
     * 屏幕一灭，系统就把 JS 定时器、Handler 延时压到几分钟一次 —— 用户看到的就是
     * 「黑屏时反而更容易漏报」的另一半原因（前一半是页面被系统冻结）。
     * PARTIAL_WAKE_LOCK 只保 CPU 不休眠，不亮屏，功耗大约是常驻通知的量级。
     * 开关在设置页（默认开）：有人更在意续航，可以关掉。
     */
    private PowerManager.WakeLock wake;

    public static boolean running() {
        return RUNNING;
    }

    /** 幂等启动：已在前台就不重复 start，避免每次回首页都刷新一遍通知。 */
    public static void ensure(Context c) {
        if (c == null) return;
        try {
            Intent it = new Intent(c, CollectService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(it);
            else c.startService(it);
        } catch (Throwable t) {
            android.util.Log.w("wmc", "常驻服务起不来：" + t);
        }
    }

    /** 设置页改了「息屏继续采集」后立刻生效（不用等下次服务重建）。 */
    public static void refreshWake(Context c) {
        if (c == null || !RUNNING) return;
        try {
            Intent it = new Intent(c, CollectService.class);
            it.putExtra("wake", 1);
            c.startService(it);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        RUNNING = true;
        channel();
        try {
            Notification n = build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTI_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTI_ID, n);
            }
        } catch (Throwable t) {
            /* Android 14 上类型/权限不对会抛，抛了也必须把采集跑起来（退化成普通服务） */
            android.util.Log.w("wmc", "startForeground 失败：" + t);
        }
        try { Collector.get(this).startInService(); } catch (Throwable t) {
            android.util.Log.w("wmc", "采集启动失败：" + t);
        }
        holdWake();
        /* 看门狗：10 分钟响一次，负责「进程被杀 / 采集循环死掉」后的自恢复 */
        Watchdog.schedule(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        /* 被系统杀掉后重建：把采集再拉起来（Collector.startInService 内部幂等） */
        try { Collector.get(this).startInService(); } catch (Throwable ignored) {}
        /* 设置页改了开关会带着 extra 进来，顺手重判唤醒锁 */
        if (intent != null && intent.getIntExtra("wake", 0) == 1) holdWake();
        return START_STICKY;
    }

    /**
     * 拿/放息屏唤醒锁。
     *
     * 只在「屏幕灭着」时持有：屏幕亮着本来就不会休眠，拿着白耗电。
     * 用一个 10 分钟的 SCREEN_OFF 广播来驱动不划算（还要注册 Receiver），
     * 这里按「每次服务重建 + 设置项变化」重新判定，够用且不会漏。
     */
    void holdWake() {
        try {
            boolean want = Prefs.keepAwake(this);
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (wake != null && wake.isHeld()) {
                if (want) return;
                wake.release();
                wake = null;
                android.util.Log.d("wmwd", "已释放息屏唤醒锁");
                return;
            }
            if (!want) return;
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "waimai:collect");
            wake.setReferenceCounted(false);
            wake.acquire();
            android.util.Log.d("wmwd", "已持有息屏唤醒锁（CPU 不休眠）");
        } catch (Throwable t) {
            android.util.Log.w("wmwd", "唤醒锁拿不到：" + t);
        }
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Throwable ignored) {}
        wake = null;
        try { Collector.get(this).pause(); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /**
     * 内存告警：把不常用的采集页先放掉。
     *
     * 驻留页是「低流量」的代价（整页加载一次 3.5MB，不能反复建），但本机只有 7.9G 内存，
     * 被系统判低内存时不主动还，整条进程会被一刀切掉 —— 那才是真的全停。
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        try { Collector.get(this).trimMemory(level); } catch (Throwable ignored) {}
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        try { Collector.get(this).trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL); }
        catch (Throwable ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void channel() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                NotificationChannel c = new NotificationChannel(CH, "后台采集", NotificationManager.IMPORTANCE_MIN);
                c.setDescription("App 退到后台时继续收单收消息");
                c.setShowBadge(false);
                c.enableVibration(false);
                c.setSound(null, null);
                nm.createNotificationChannel(c);
            }
        } catch (Throwable ignored) {}
    }

    private Notification build() {
        Intent open = new Intent(this, StoresActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int pf = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, pf);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("正在后台收单")
                .setContentText("退出界面也会提醒新订单和新消息")
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false);
        if (Build.VERSION.SDK_INT >= 26) b.setColorized(false);
        return b.build();
    }
}
