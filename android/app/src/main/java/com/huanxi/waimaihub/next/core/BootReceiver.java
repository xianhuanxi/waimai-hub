package com.huanxi.waimaihub.next.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机 / 覆盖安装后把常驻采集拉起来。
 *
 * 用户口径是「不管手机黑屏还是在忙别的，都得报」，那就不能等他手动点开 App 才开始采。
 * ColorOS 默认拦自启动，设置页里会引导他去打开（见 SetPane 的「常驻」一节）。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent it) {
        if (c == null || it == null) return;
        String a = it.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            try { CollectService.ensure(c); } catch (Throwable ignored) {}
        }
    }
}
