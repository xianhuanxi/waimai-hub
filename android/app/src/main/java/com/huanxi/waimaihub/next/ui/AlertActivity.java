package com.huanxi.waimaihub.next.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.huanxi.waimaihub.next.core.Notify;

/**
 * 息屏 / 后台时的提醒页（透明 Activity + 居中卡片 + 亮屏）。
 *
 * 为什么必须是 Activity：锁屏上盖住系统界面只有两个办法 ——
 * 全屏通知（FullScreenIntent 拉起的就是 Activity）或者悬浮窗权限。
 * 前者是 Android 官方通道，用户还能在系统设置里单独关掉。
 *
 * 屏幕亮着、应用在前台时不走这里（见 Alerts）：那时用 Dialog，
 * 不打断 WebView，也不会把采集器踢成「后台模式」。
 */
public class AlertActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Runnable keepOn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        /* 锁屏上直接显示 + 点亮屏幕（系统通知里的全屏 Intent 会把我们拉起来） */
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final Intent it = getIntent();
        String plat = it == null ? "" : it.getStringExtra("alert_plat");
        String store = it == null ? "" : it.getStringExtra("alert_store");
        String kind = it == null ? "msg" : it.getStringExtra("alert_kind");
        int n = it == null ? 1 : it.getIntExtra("alert_n", 1);
        String text = it == null ? "" : it.getStringExtra("alert_text");
        final String acc = it == null ? "" : it.getStringExtra(Notify.EX_ACC);
        final String page = (it != null && "msg".equals(it.getStringExtra(Notify.EX_KIND)))
                ? "msg" : "order";
        if (kind == null) kind = "msg";
        if (n <= 0) n = 1;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0x99000000);
        root.setOnClickListener(v -> finish());     // 点空白处也算「知道了」

        View card = AlertCard.build(this, plat, store, kind, n, text,
                () -> {
                    jump(acc, page);
                    finish();
                },
                this::finish);

        FrameLayout.LayoutParams lp = AlertCard.frame(this);
        root.addView(card, lp);
        card.setOnClickListener(v -> { /* 卡片自身吃掉点击，避免误关 */ });

        setContentView(root);

        /* 30 秒后放开常亮：卡片留着（提醒不丢），但不再顶着屏幕耗电。
           锁屏弹窗最怕的是「一晚上亮着把电吃完」。 */
        keepOn = () -> {
            try {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } catch (Throwable ignored) {}
        };
        ui.postDelayed(keepOn, 30_000);
    }

    private void jump(String accId, String page) {
        try {
            Intent i = new Intent(this, StoresActivity.class);
            i.putExtra(Notify.EX_ACC, accId == null ? "" : accId);
            i.putExtra(Notify.EX_KIND, page);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (keepOn != null) ui.removeCallbacks(keepOn);
    }
}
