package com.huanxi.waimaihub.next.core;

/**
 * 统一「会话」模型：一个顾客一段会话，只保留最新一条。
 *
 * 三平台 IM 接口结构差异很大，但都能落到「谁 · 说了什么 · 什么时候 · 几条没看」，
 * 解析在 Hook.parseChats() 里做通用递归，不按平台分支。
 */
public final class Chat {
    /**
     * 会话名（主键，别随便改）：美团内信是「顾客 7404」这种尾号名。
     *
     * ⚠️ 它是 chats 表的主键之一，改名会造出一条新会话、老的留在列表里没人清，
     * 所以真实姓名 / 昵称一律放 nick，只在显示时替换，不动这里。
     */
    public String from = "";
    public String preview = "";     // 最新一条消息
    public String time = "";        // 展示用时间
    public long ts = 0;             // 时间戳(ms)
    public int unread = 0;          // 未读数
    public String store = "";       // 店铺名（落库时补）
    /** 归属店铺 id（消息页跨店汇总后，点开要跳回这家店的平台 IM） */
    public String acc = "";

    /** 平台给顾客的尾号（4 位，如 9397）。和订单里「尾号 9397」是同一个号，可拼出姓名 */
    public String tail = "";
    /**
     * 平台侧的对端用户 id（美团内信 user_id，如 3838731736）。
     *
     * 会话列表只给「最后一条」，而最后一条常常是平台按订单状态代发的播报；
     * 顾客自己说的那句藏在更早的历史里。补历史必须用这个 id 定位会话 ——
     * 会话名（「顾客 7228」/「饥**」）是给人看的，接口只认 id。
     */
    public String uid = "";
    /**
     * true = 这句是**客服（我方）**发的，不是顾客发的。
     *
     * 判定依据：平台的会话未读数只为「顾客发来的、我们还没看」的消息累加。
     * 所以「内容变了但未读为 0」= 我们自己刚回了一句 → 不标红、不播报、不提醒。
     * 典型场景：用平台页面回完一句，列表预览变成我方那句，不能弹「新消息」。
     */
    public boolean mine = false;
    /**
     * true = mine 是**平台明确给的**（消息带 senderType / isSelf 之类），不是靠未读数猜的。
     * 只是「看过但没回」的顾客消息未读也是 0，靠未读猜会把它错标成客服。
     */
    public boolean sideKnown = false;

    /** 平台昵称（有就用，没有就空）。美团内信给的是 c_name，形如「R**」——和客服工作台「会话接待」里同一个名字 */
    public String nick = "";
    /** 头像地址（只有平台给了、且看着像头像的 URL 才收） */
    public String avatar = "";
    /** 星标：收藏后不受 7 天窗口淘汰（连聊天明细一起留着） */
    public boolean star = false;

    /**
     * 这句是**商家自动回复**（平台代发，不是顾客说的，也不是客服手打的）。
     *
     * 美团内信的会话元数据里明确标着 `riskScene=auto_reply / autoReplyMsg=true / sys_platSend=true`。
     * 以前完全没读这几个字段，导致「商品已隐私发货，请注意接听骑手电话」这类自动回复
     * 一律被当成顾客消息标红、甚至播报 —— 用户口径：这是误判，必须改。
     */
    public boolean auto = false;

    /** 这个顾客在本店累计下单数（平台给「已下54单」；0 = 从没下过单） */
    public int orders = 0;

    /** true = 平台给这条会话打了风控标、把正文摘要藏了（contentSummary=null）。 */
    public boolean masked = false;

    /**
     * 风控会话（摘要被藏）在库里占位用的固定文案（5.9.92 起）。
     *
     * 平台会在一段时间后把风控标撤掉、把旧正文重新放出来；那时预览从这句占位变成正文，
     * 不能被当成「来了新消息」（2026-12-27 一店/二店两条昨天消息次日 11:35 误报）。
     * 所以入库时靠这个前缀识别「解除隐藏」，只刷新展示、不提醒。
     */
    public static final String MASKED_TEXT = "【平台风控已隐藏】请到电脑版/工作台看原话";

    /**
     * 「新消息」只认这个时间窗内的消息（2 小时）。
     * 超过 2 小时的旧消息就算第一次入库/正文刚从占位恢复，也只更新展示，不当新消息播报。
     */
    public static final long ALERT_FRESH_MS = 2 * 60 * 60 * 1000L;

    /**
     * 出参（入库时由 Db 回填）：这一轮的**预览正文**和库里不一样 = 真来了新消息。
     *
     * 不能拿「时间文案变了」当新消息：平台的相对时间会自己走（「刚刚」→「1 分钟前」），
     * 每轮心跳都会把它判成新消息，用户会被反复误报。
     */
    public boolean contentChanged = false;

    /** true = 自检造的假会话（见 Order.test），清理时按标记删，绝不当真消息留着 */
    public boolean test = false;
}
