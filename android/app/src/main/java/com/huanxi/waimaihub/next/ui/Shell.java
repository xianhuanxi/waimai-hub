package com.huanxi.waimaihub.next.ui;

import com.huanxi.waimaihub.next.data.AccountStore;
import com.huanxi.waimaihub.next.data.Db;

/**
 * 壳（StoreWebActivity）对面板暴露的最小能力集。
 *
 * 面板不是 Activity，拿不到 Context 的很多能力，也不该自己开页面 ——
 * 切页、开平台页、重载网页、自检这些东西都归壳管，面板只管画自己那块。
 */
interface Shell {

    Db db();

    AccountStore.Account account();

    /** 切回店铺页（WebView 那一屏），底栏高亮同步过去。 */
    void showStore();

    /** 切到店铺页并在 WebView 里打开平台订单/消息页。what = order | msg */
    void openPlatform(String what);

    /**
     * 打开**指定店铺**的平台订单/消息页（what = order | msg）。
     *
     * 订单/消息是全天汇总的，点开的那条可能属于另一家店 —— 那种情况必须由壳另开那家店，
     * 不能拿当前店的 cookie 去打开（会登错号）。accountId 为空或等于当前店时退化成 openPlatform。
     */
    void openPlatformOf(String accountId, String what);

    /**
     * 自检：只造**一条新订单**并触发一次订单提醒。
     *
     * 三种提醒拆开测（订单 / 退货 / 消息），因为完整链路不一样：
     * 订单走「待接单」角标，退货要同时点亮「售后」标识和退货播报，消息走会话未读。
     * 合成一个按钮时，三条提醒同时触发会互相盖住，看不出哪一条出了问题。
     */
    void selfTestOrder();

    /** 自检：只造一条退货退款单（验证售后标识 + 退货播报 + 列表红标）。 */
    void selfTestRefund();

    /** 自检：只造一条新消息（验证会话未读 + 消息角标 + 消息播报）。 */
    void selfTestMsg();

    /** 念一句测试语音。 */
    void testVoice();

    /**
     * 重算底栏：未读角标 + 转向图标的方向（设置里改了「向左 / 向右」也要跟着变）。
     *
     * 消息页现在「点一下就展开预览」，不再跳走 —— 标已读之后没有换页动作，
     * 必须由面板主动喊一声，否则底栏那个红点会挂到下次切页才消。
     */
    void refreshBadges();
}
