package com.huanxi.waimaihub.next.platform;

/**
 * 三平台定义。数据契约与旧版 4.1.2 一致，代码为全新实现。
 * 平台索引：0=美团外卖 1=淘宝闪购 2=京东秒送。
 *
 * 这里集中管理各平台入口地址，避免旧版那样散落在 6681 行主类里、改一处漏三处。
 */
public final class Platforms {

    public static final String[] NAMES = {"美团外卖", "淘宝闪购", "京东秒送"};
    /**
     * 排版宽（CSS px）= 站点的设计宽，不是我们编的数。
     *
     * 2026-12-08 CDP 实测：美团商家后台内容最小宽 1192，适配比例 = 视口dp ÷ 1192。
     * 写成 1366 会让「比例按 1192 算、排版却是 1366」，右边必裁 12%（5.0.25 的错）。
     * 写 1200（≈ 站点最小宽）时，排版与比例同源，左右上下都不裁。
     */
    public static final int[] DESIGN_W = {1200, 1200, 1200};

    public static final String[] HOME_URLS = {
            "https://yiyao.meituan.com/main/frame#/page/home",
            "https://nr.ele.me/eleme_nr_bfe_retail/eb_common#/pc/homePagePc/",
            "https://store.jddj.com/"
    };
    public static final String[] ORDER_URLS = {
            "https://yiyao.meituan.com/main/frame#/page/orderbusiness#/order/history",
            "https://nr.ele.me/app/eleme-nr-bfe-newretail/common-next#/pc/orderRecordPc/record",
            /* 京东订单**不能**直接填这里：order.jddj.com 当顶层页加载会白屏（旧版真机实测 bodyLen=2）。
               必须先在 store.jddj.com 里用 location.href 跳过去，见 JD_ORDER_DEEP / openJdOrder。 */
            "https://store.jddj.com/"
    };
    public static final String[] MSG_URLS = {
            "https://yiyao.meituan.com/imworkbench/home?appId=4&clientType=130001#/im/page/workbench/reception",
            "https://im.ele.me/eb?userTypeCode=30",
            /* 京东没有独立的消息页：客服面板长在后台首页里（右下角浮窗），回首页就是回消息 */
            "https://store.jddj.com/"
    };

    /**
     * 京东订单查询页的**真实地址**（旧版 v4.1.2 真机 diag 抓到的 iframe 地址）。
     *
     * 两个注意点，缺一个就白屏：
     *  ① 它是 order.jddj.com 这个域下的独立页面，直接把顶层 WebView 指过去 = 白屏；
     *  ② 只能从 store.jddj.com 的页面里 `location.href = ...` 跳过去（带着后台的会话上下文）。
     */
    public static final String JD_ORDER_DEEP =
            "https://order.jddj.com/static/web/html/pick_assistant.html?tabFlag=true";

    /**
     * 京东「订单查询」在**后台框架里**的地址（2026-12-10 真机点菜单实测）。
     *
     * ⚠️ 前台给用户看的订单页必须用这个，不能用 {@link #JD_ORDER_DEEP}：
     *    DEEP 是 order.jddj.com 的独立单页（拣货小助手），**没有左侧菜单**，
     *    用户从订单「去平台处理」跳过去只能看到一屏筛选框，回不到别的模块。
     *    frame/347/3065 是 store.jddj.com 主框架的订单查询路由，左菜单（商家首页/订单管理/
     *    售后/商品/财务…）全在，和用户自己从店铺首页点进去的界面一致。
     *    采集侧仍走 DEEP —— 探针要在 order.jddj.com 同源里 fetch tabQuery。
     */
    public static final String JD_ORDER_QUERY = "https://store.jddj.com/frame/347/3065";

    /** 京东消息页就认首页 —— 用于判断「现在是不是已经在该去的地方」。 */
    public static final String JD_MSG_SAME_AS_HOME = "https://store.jddj.com/";

    private Platforms() {}
}
