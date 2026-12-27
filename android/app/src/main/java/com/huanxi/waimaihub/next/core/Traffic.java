package com.huanxi.waimaihub.next.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.TrafficStats;
import android.os.Process;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 自己的流量账本。
 *
 * 为什么必须自己记：上一版把「页面整页重载」当理所当然，谁也没量过，真机跑出来是
 * 3.25GB/天 —— 等发现时已经烧掉了几个 G。系统「流量管家」只看移动数据，
 * 连 WiFi 走的量都不显示（新版当时显示 0 就是这么来的），指望它兜底等于没有。
 *
 * 口径：
 *  · 源数据是 {@link TrafficStats#getUidRxBytes(int)}（开机以来本 uid 的累计值），
 *    进程重启不影响，所以「今天用了多少」用「当前累计 - 今天 0 点时的累计」算；
 *  · 这个累计是「WiFi + 移动数据」的物理接口总量（VPN/tun 内的字节不重复计），
 *    和手机设置里「应用流量使用详情」不是同一口径 —— 那一页只算移动数据；
 *  · 每日基线落盘：跨天、跨重启都接得上；
 *  · 手机重启时内核计数归零，此时把「归零前已经记下的那一段」并进 acc，不清零重来，
 *    否则一重启今日流量就从 0 开始（最多丢最后一分钟）。
 */
public final class Traffic {

    private static final String SP = "wm_traffic";
    private static final String K_DAY = "day";
    private static final String K_BASE_RX = "base_rx";
    private static final String K_BASE_TX = "base_tx";
    private static final String K_LAST_RX = "last_rx";
    private static final String K_LAST_TX = "last_tx";
    private static final String K_TICK_RX = "tick_rx";
    private static final String K_TICK_TX = "tick_tx";
    private static final String K_ACC_RX = "acc_rx";     // 今天已经封账的段（重启前那段）
    private static final String K_ACC_TX = "acc_tx";

    private Traffic() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }

    /**
     * 采一次样，返回 {今日下行, 今日上行, 距上次采样下行增量, 距上次采样上行增量}（字节）。
     */
    public static synchronized long[] sample(Context c) {
        long rx = 0, tx = 0;
        try {
            int uid = Process.myUid();
            rx = TrafficStats.getUidRxBytes(uid);
            tx = TrafficStats.getUidTxBytes(uid);
        } catch (Throwable ignored) {}
        if (rx < 0 || tx < 0) return new long[]{0, 0, 0, 0};   // 设备不支持统计

        SharedPreferences p = sp(c);
        String day = today();
        String savedDay = p.getString(K_DAY, "");
        long baseRx = p.getLong(K_BASE_RX, -1);
        long baseTx = p.getLong(K_BASE_TX, -1);
        long lastRx = p.getLong(K_LAST_RX, rx);
        long lastTx = p.getLong(K_LAST_TX, tx);
        long accRx = p.getLong(K_ACC_RX, 0);
        long accTx = p.getLong(K_ACC_TX, 0);

        if (!day.equals(savedDay)) {
            /* 跨天：整本账重开，基线落到当前累计 */
            baseRx = rx;
            baseTx = tx;
            accRx = 0;
            accTx = 0;
            p.edit().putString(K_DAY, day)
                    .putLong(K_BASE_RX, baseRx).putLong(K_BASE_TX, baseTx)
                    .putLong(K_LAST_RX, rx).putLong(K_LAST_TX, tx)
                    .putLong(K_ACC_RX, 0).putLong(K_ACC_TX, 0)
                    .putLong(K_TICK_RX, 0).putLong(K_TICK_TX, 0).apply();
            return new long[]{0, 0, 0, 0};
        }

        if (baseRx < 0) {
            /* 今天第一次跑：直接以当前累计为基线 */
            baseRx = rx;
            baseTx = tx;
            p.edit().putLong(K_BASE_RX, baseRx).putLong(K_BASE_TX, baseTx)
                    .putLong(K_LAST_RX, rx).putLong(K_LAST_TX, tx)
                    .putLong(K_TICK_RX, 0).putLong(K_TICK_TX, 0).apply();
            return new long[]{accRx, accTx, 0, 0};
        }

        if (rx < baseRx || tx < baseTx) {
            /* 手机重启过：内核计数从 0 重来。把上次采样时那一段封账，别让它凭空消失 */
            accRx += Math.max(0, lastRx - baseRx);
            accTx += Math.max(0, lastTx - baseTx);
            baseRx = rx;
            baseTx = tx;
        }

        long dRx = Math.max(0, rx - lastRx);
        long dTx = Math.max(0, tx - lastTx);
        p.edit().putLong(K_BASE_RX, baseRx).putLong(K_BASE_TX, baseTx)
                .putLong(K_LAST_RX, rx).putLong(K_LAST_TX, tx)
                .putLong(K_ACC_RX, accRx).putLong(K_ACC_TX, accTx)
                .putLong(K_TICK_RX, dRx).putLong(K_TICK_TX, dTx).apply();
        return new long[]{accRx + Math.max(0, rx - baseRx),
                accTx + Math.max(0, tx - baseTx), dRx, dTx};
    }

    /** 今日用量（不采样，直接读上次的结果 + 当前差值）。 */
    public static long[] todayUsage(Context c) {
        long[] r = sample(c);
        return new long[]{r[0], r[1]};
    }

    public static String mb(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + "KB";
        return String.format(Locale.US, "%.1fMB", bytes / 1048576.0);
    }
}
