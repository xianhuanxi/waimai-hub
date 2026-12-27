package com.huanxi.waimaihub.next.core;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 崩溃落盘。
 *
 * 为什么要有：这个 App 的大部分时间在后台，崩了用户根本看不见 —— 表现只是「今天没提醒」。
 * 而 logcat 一旦被系统回收就什么都没有了，事后完全无从查起。
 * 这里把未捕获异常写到应用自己的外部目录（/sdcard/Android/data/<包名>/files/crash-*.txt），
 * 不需要存储权限，插上数据线就能拷出来。
 *
 * 原始异常照原样交给系统默认处理器（该弹系统崩溃框就弹），我们只多做一件事：留证。
 */
public final class Crash {

    private static final String TAG = "wmcrash";
    private static final int KEEP = 8;

    private Crash() {}

    public static void install(final Context c) {
        final Thread.UncaughtExceptionHandler def = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try { dump(c, t, e); } catch (Throwable ignored) {}
            if (def != null) def.uncaughtException(t, e);
        });
    }

    private static void dump(Context c, Thread t, Throwable e) {
        if (c == null || e == null) return;
        File dir = c.getExternalFilesDir(null);
        if (dir == null) dir = c.getFilesDir();
        if (dir == null) return;
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File f = new File(dir, "crash-" + ts + ".txt");
        StringBuilder sb = new StringBuilder();
        sb.append("时间: ").append(new Date()).append('\n');
        sb.append("版本: ").append(version(c)).append('\n');
        sb.append("机型: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE).append('\n');
        sb.append("线程: ").append(t == null ? "?" : t.getName()).append('\n');
        sb.append("异常: ").append(e).append('\n');
        for (StackTraceElement el : e.getStackTrace()) sb.append("    at ").append(el).append('\n');
        Throwable cause = e.getCause();
        int depth = 0;
        while (cause != null && depth++ < 5) {
            sb.append("Caused by: ").append(cause).append('\n');
            for (StackTraceElement el : cause.getStackTrace()) sb.append("    at ").append(el).append('\n');
            cause = cause.getCause();
        }
        try (FileWriter w = new FileWriter(f, false)) { w.write(sb.toString()); }
        catch (Throwable ignored) {}
        android.util.Log.e(TAG, "崩溃已落盘：" + f);
        prune(dir);
    }

    private static String version(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 只留最近 8 份，别让崩溃记录把用户存储塞满。 */
    private static void prune(File dir) {
        try {
            File[] all = dir.listFiles((d, n) -> n.startsWith("crash-") && n.endsWith(".txt"));
            if (all == null || all.length <= KEEP) return;
            java.util.Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < all.length - KEEP; i++) all[i].delete();
        } catch (Throwable ignored) {}
    }
}
