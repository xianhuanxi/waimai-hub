package com.huanxi.waimaihub.next.core;

/**
 * 统一订单模型。三平台接口结构不同，解析后都归到这一组字段（数据契约对齐旧版 4.1.2）。
 */
public final class Order {
    public String no = "";          // 订单号（去重主键之一）
    /**
     * 订单**自带的门店名**（京东订单里有 stationName 这类字段）。
     * 账号名（Park.store）只是老板自己起的备注，不等于平台上的门店名；
     * 有真值就优先用它落库，没有才退回账号名。
     */
    public String shop = "";
    public String time = "";        // 展示用下单时间
    public String customer = "";    // 顾客名
    public String phone = "";       // 拨号用的号码（隐私号，形如 13800138000_7868）
    /**
     * 顾客**手机尾号** 4 位（形如 1230）。列表/详情上显示的就是这个，和消息页的会话尾号同一个号。
     * 不能拿 phone 直接截 —— 美团 phone 的后 4 位是虚拟号分机号（7868），不是顾客手机尾号。
     */
    public String tail = "";
    public String addr = "";        // 地址（平台隐藏时为空）
    public String note = "";        // 备注
    /** 商品明细：**一行一件**（用 \n 分隔），每行形如「商品名 ×2」。
     *  以前用 " / " 拼成一行，商品名里自带「1件/袋」这种斜杠就会切错，详情里没法一件一行。 */
    public String items = "";
    public String qty = "";         // 总件数（各行数量的和）
    public String income = "";      // 预计收入（平台结算给商家的）
    public String paid = "";        // 顾客实付
    public String eta = "";         // 预计送达时间（平台给的文案/时间戳，取不到留空）
    public String dist = "";        // 顾客距离（形如 1.8km，取不到留空）
    public String status = "";      // 订单状态
    public String dayseq = "";      // 当日序号
    public boolean addrHidden = false;
    public boolean reserve = false;
    public long ts = 0;             // 下单时间戳(ms)
    /** 该顾客在本店累计下单次数（平台给的「下单 55 次」；0 = 平台没给，不显示） */
    public int times = 0;
    /* 下面几个只在「从库里读出来」时有值，采集侧不填 */
    public int unread = 0;          // 1 = 新单未查看
    public String plat = "";        // 平台名
    public String store = "";       // 店铺名
    /** 归属店铺 id（跨店汇总时用来定位是哪家、以及点「去平台」跳哪家） */
    public String acc = "";
    /** 星标：点星收藏后不受 7 天窗口淘汰，列表永远留着这一单 */
    public boolean star = false;
    /** 这一单有退款 / 退货 / 售后申请（列表标红、单独播报，不和新单混在一起） */
    public boolean refund = false;
    /** 售后状态文案（平台给了就原样留着，没给就用通用文案） */
    public String refundText = "";
    /** 本次入库时才变成「有售后」的（老单状态变化也要能提醒一次） */
    public boolean refundNow = false;
    /**
     * true = 这一单是设置页「自检」造出来的假单，不是真订单。
     * 落库时打上标记，清理按标记删；进程被杀没来得及删的，下次启动扫一遍照样清掉。
     */
    public boolean test = false;

    /**
     * 残缺「空壳单」：没有下单时间，也没有商品 / 实付 / 预计收入，只有一个单号和状态文案。
     *
     * 2026-12-25 00:25 误报根因：一店淘宝页面（当时停在订单处理路由）某个接口回了一条
     * 12-18 的旧单，只有 orderDetailBizDTO（orderId + statusDesc="商品已送达"），
     * 没有 user/goods/settle 块 → 解析出 ts=0、其余全空的对象；入库只看
     * 「ts>0 才做 7 天过滤」，ts=0 直接放行，被当成新单播报（实付—、商品无、电话地址无）。
     * 真正的订单至少会有商品或金额或时间之一；三样全无的一律不当订单。
     */
    public boolean isStub() {
        return ts <= 0
                && (items == null || items.trim().isEmpty())
                && (paid == null || paid.trim().isEmpty())
                && (income == null || income.trim().isEmpty());
    }

    /**
     * 终态单：已完成 / 已送达 / 已取消 / 已关闭 / 已退款 / 已签收 这类已经结束的单。
     *
     * 新出现的终态单**不当作新单提醒** —— 那是历史单被翻出来，不是刚下的单。
     * 只认「已完成/已送达/已取消…」这类明确终态词，避开「待送达 / 待完成」等中间态；
     * 状态更新照常写库，退款售后提醒也照旧走自己的通道。
     */
    public boolean isTerminal() {
        String s = status == null ? "" : status.trim();
        if (s.isEmpty()) return false;
        if (s.contains("取消") || s.contains("关闭") || s.contains("作废")
                || s.contains("已退款") || s.contains("退款成功") || s.contains("已完结")
                || s.contains("已完成") || s.contains("已送达") || s.contains("已签收")
                || s.contains("已收货")) return true;
        return false;
    }
}
