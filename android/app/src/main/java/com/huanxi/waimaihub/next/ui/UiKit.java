package com.huanxi.waimaihub.next.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 订单页 / 消息页共用的极简 UI 工具。
 *
 * 配色沿用 WebView 容器那一套低饱和色（同一个 BG、同一个卡片白、同一个强调色），
 * 保证从网页切到原生列表时不像换了个 App。
 */
final class UiKit {

    static final int BG = 0xFFF7F5F1;
    static final int CARD = 0xFFFFFFFF;
    static final int TEXT = 0xFF4A4040;
    static final int SUB = 0xFF9A8F8F;
    static final int ACCENT = 0xFFC98B8B;
    /**
     * 「只是展示、不能点」的值用这个绿（设置页 2026-12-12 口径）。
     *
     * 三种语义色分工，用户在设置页一眼能看出「这行能不能动」：
     *   红 ACCENT = 点了会改设置      灰 SUB = 点了跳系统页
     *   绿 OK     = 纯展示，点不动
     */
    static final int OK = 0xFF7A9E74;
    static final int LINE = 0xFFEDE7E0;
    static final int BAR_BG = 0xFFFBF9F6;

    private UiKit() {}

    static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable roundStroke(Context c, int fill, int strokeColor, float radiusDp, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        g.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        return g;
    }

    static TextView tv(Context c, CharSequence s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_SHORT).show();
    }

    /** 时间戳 → 「今天 12:30 / 昨天 12:30 / 12-06 12:30」。 */
    static String ago(long ts) {
        if (ts <= 0) return "";
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        java.util.Calendar now = java.util.Calendar.getInstance();
        String hm = String.format(java.util.Locale.CHINA, "%02d:%02d",
                c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
        boolean today = c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        if (today) return "今天 " + hm;
        now.add(java.util.Calendar.DAY_OF_YEAR, -1);
        boolean yesterday = c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        if (yesterday) return "昨天 " + hm;
        return String.format(java.util.Locale.CHINA, "%02d-%02d %s",
                c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH), hm);
    }

    /**
     * 会话列表右侧那种短时间：「14:42 / 昨天 / 12-05 / 2025-12-05」。
     * 用 ago() 的完整写法会把右列撑到被裁（实测「12-0…」），列表里没必要那么详细。
     */
    static String shortAgo(long ts) {
        if (ts <= 0) return "";
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        java.util.Calendar now = java.util.Calendar.getInstance();
        boolean sameYear = c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR);
        boolean today = sameYear
                && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        if (today) {
            return String.format(java.util.Locale.CHINA, "%02d:%02d",
                    c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
        }
        now.add(java.util.Calendar.DAY_OF_YEAR, -1);
        boolean yesterday = sameYear
                && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        if (yesterday) return "昨天";
        if (sameYear) {
            return String.format(java.util.Locale.CHINA, "%02d-%02d",
                    c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH));
        }
        return String.format(java.util.Locale.CHINA, "%04d-%02d-%02d",
                c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1,
                c.get(java.util.Calendar.DAY_OF_MONTH));
    }
}
