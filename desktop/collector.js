'use strict';
/**
 * 采集器 v2.5
 *
 * 关键改动（相对 v2.4）：
 * 1. 数据源从「解析页面文字」改成「读平台自己的接口响应」（net.js 通过 CDP 拦截 JSON）。
 *    美团订单 = POST /gw/api/unified/r/order/list/page/history 的 data.orderList，字段齐全
 *    （顾客、隐私号、商品明细、件数、备注、预计收入、顾客实付、状态）。
 * 2. 「近 7 天」不再找不存在的按钮：点日历图标 → 点起止日期，让页面自己带签名查。
 * 3. 采集用隐藏 BrowserWindow（不是屏外 WebContentsView）：
 *    实测屏外子视图收不到合成鼠标事件，隐藏独立窗口可以（sendInputEvent），用户完全无感。
 *
 * 边界：只点「筛选条件」和「会话」，不发消息、不改订单状态、不填验证码。
 */
const { session, BrowserWindow, WebContentsView, webContents } = require('electron');
const crypto = require('node:crypto');
const S = require('./store');
const P = require('./probe');
const L = require('./ledger');
const RT = require('./runtime');
const net = require('./net');
const MT = require('./mt');
const ELEME = require('./eleme');
const JD = require('./jd');
const { AutoPicker } = require('./autopick');

/* 【v3.1.8】UA 按实际内核版本生成：旧版写死 Chrome/131 + Edg/131，
   而 Electron 45 实际是 Chromium 156 —— UA 与 Sec-CH-UA（UA-CH 仍报 156）对不上，
   是风控最易识别的特征之一（2026-12-26 起美团频繁弹安全验证时排查到）。
   去掉 Edg 品牌，按 Chromium 主版本生成纯 Chrome UA，与 UA-CH 的 Chromium 品牌一致。 */
const CHROME_VER = String((process.versions && process.versions.chrome) || '131.0.0.0');
const EDGE_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/'
  + (CHROME_VER.split('.')[0] || '131') + '.0.0.0 Safari/537.36';
/* 轮询节拍：8 秒一轮，每个账号轮到就做一次「快采」（只看新单 / 会话预览，不深读、不翻 30 天）。
   旧版 20 秒一轮 + 每轮全量，5 个账号轮完要 7~8 分钟 —— 用户来单 5 分钟后才被抓到就是这个原因。
   全量近 30 天仍保留，但只在每个账号满 FULL_GAP 时跑一次。 */
const INTERVAL_MS = 5000;       // 轮询间隔（快采）· 桌面端 2026-12-12 从 8s 收到 5s：
/* 桌面版不吃电池、不走流量套餐，用户要求「性能拉满」。但这条只影响**本地读取节奏**：
   每个账号一轮仍只走一次快采，窗口数量不变，所以内存不涨（实测进程 RSS 与旧版持平）。
   真正发往平台的间隔（MSG_GAP / JD_ORDER_GAP）一分没动 —— 那是风控线，不是性能线。 */
const ACCOUNT_TTL = 6 * 60 * 60 * 1000; // 采集窗口空闲多久释放
/* 旧值 30 分钟太短：窗口一被回收，下次要重新「起壳→点菜单→切 hash」差不多 20 秒，
   这段时间完全没有实时性。改成 6 小时，靠 trim 的槽位上限控内存。 */
/* v2.9.1：全量只在「这个店第一次被抓」时跑一次，之后永远只做快采。
   用户的原话：「绑定新店，自动抓取 7 天订单和消息，之后不再抓取，只实时监控新订单和新消息」。
   原来每 30 分钟就重跑一次近 7 天（FULL_GAP），等于反复翻平台的历史订单页，
   既慢又容易被风控盯上；需要重抓只在设置里点「重新抓取近 7 天」。 */
const FULL_FILE = 'full-sync.json';  // accountId -> 上次全量时间（落盘，重启后不重抓）
const BEAT_FILE = 'heartbeat.json';  // 最后一次真实采集的时刻：用它判断「关机/退出期间漏了多久」
/* 离线多久才值得回补历史：旧值 5 分钟意味着「随手重启一次就重翻 7 天订单页」，
   既慢又招风控，还会把旧消息重新过一遍。用户的要求是「没有长时间断线，就只盯新单新消息」，
   所以放到 1 小时：正常重启/更新直接跳过，只有关机、断网、长时间没开才补一次（补录不响铃）。 */
const OFFLINE_MIN_GAP = 60 * 60 * 1000;
const MSG_GAP = 10 * 60 * 1000;      // 三平台的会话深读间隔（预览每轮都看，深读 10 分钟一次）
const JD_ORDER_GAP = 5 * 60 * 1000;  // 京东订单：5 分钟一次（原 2 分钟太密，招风控）
const JD_MSG_GAP = 10 * 60 * 1000;   // 京东消息：10 分钟一次
const JD_VERIFY_COOL = 2 * 60 * 1000; // 撞验证页后退避 2 分钟，期间不导航/不 fetch
const MAX_SLOTS = 5;                 // 常驻采集槽位数（每个槽位 1~2 个窗口，实测每窗口 150~300MB，不能无限开）
/* 订单走「常驻页面 + 扫缓存」：平台页面自己会轮询新单接口，我们只读它发出的响应。
   旧版每轮 reload 一次整页（一次 15~25 秒），7 个店轮一圈要 4 分钟 —— 新单就是这么被拖晚的。 */
const ORDER_SWEEP_MS = 2000;             // 扫缓存的节拍（桌面端 4s→2s：只是读内存里的响应，不发请求）
const ORDER_CACHE_MS = 20 * 60 * 1000;   // 只读 20 分钟内的响应（更早的是历史列表，不该算新单）
const ORDER_IDLE_MS = 5 * 60 * 1000;     // 页面超过 5 分钟没发过订单请求 → 认为轮询停了，轻刷一次保活
/* 【v3.1.8 对标手机版（MT_PULL_EVERY=2 分钟）】45 分钟 → 2 小时：
   0 单店原来每 10 分钟整页 reload 一次 + 45 分钟兜底，一天几百次整页加载，
   是招风控的大头（手机版整页重载 6 小时才一次）。现在日常靠主动探针，reload 只做保险。 */
const FORCE_RELOAD_MS = 2 * 60 * 60 * 1000;
/* 美团新单主动探测（2026-12-14 现场）：
   18:57:58 下单，19:09 页面 DOM 仍显示「共 1 单」，而接口直拉今日是 2 单 ——
   美团订单页收到 interval 的计数后只更新角标，不重拉列表；我们读的是「页面发过的响应」，
   页面不拉就等于没数据，只能等整页 reload（原来 15 分钟）→ 这就是弹窗晚十几分钟的根因。
   现在自己问：12 秒一次 interval（约 1KB，页面自己也在调），有信号就拉一次今日列表（约 32KB），
   另外每 2 分钟无条件直拉一次兜底（防信号字段被改）。正常 15 秒内出单，最坏 2 分钟。 */
const MT_PROBE_MS = 12 * 1000;
/* 【v3.1.8 对标手机版】30 秒 → 2 分钟（手机版 MT_PULL_EVERY=2 分钟）：
   原来每店每 30 秒无条件直拉一次今日列表（4 店 = 8 次/分），是电脑版比手机版多出来的大头。
   有信号（新单数 > 0）仍然立刻直拉，只把「无信号兜底」放宽到 2 分钟。 */
const MT_PULL_FALLBACK_MS = 2 * 60 * 1000;
/* 有信号时两次直拉的最短间隔（手机版 15 秒；电脑版放到 30 秒，避免同一单连拉多次） */
const MT_PULL_MIN_GAP = 30 * 1000;
/* 【v3.1.8】IM 顶栏「全部接待」补切节流：原来是每次快采（约 45~60 秒）发现会话行空就点一次，
   4 个店 = 每分钟 4 次 DOM 点击 + 4 次工作台会话接口（30~40KB）。手机版会话刷新 CHAT_EVERY=3 分钟，
   这里对齐到 3 分钟；不点在途的那几次直接用空结果，不重复点。 */
const IM_TAB_MIN_GAP = 3 * 60 * 1000;
/* 【v3.1.8】淘宝订单直连（mtop getOrderRecord）节流：原来每个账号轮到就直连一次（约 45~75 秒/店），
   手机版是 10 分钟一次（有推送时提前）。电脑版没有推送通道，取 3 分钟折中；
   直连失败（如某店接口总不回 mainOrderList）退避 10 分钟再试，避免每分钟撞一次。 */
const ELEME_DIRECT_GAP = 3 * 60 * 1000;
const ELEME_FAIL_GAP = 10 * 60 * 1000;
/* 纯读接口：不点页面、不改状态，只在采集窗口里同源 fetch（带该窗口自己的 cookie） */
const MT_PROBE_JS = `(async function(){
  try{
    var m = String(document.cookie||'').match(/wmPoiId=(\\d+)/);
    var r = await fetch('/gw/api/unified/r/order/list/interval', {method:'POST', credentials:'include',
      headers:{'Content-Type':'application/x-www-form-urlencoded;charset=UTF-8'},
      body:'isAutoAccept=0&dateAndSeq=&countDateAndSeq=&isCountReq=false&scIndex=2'});
    var j = JSON.parse(await r.text());
    var d = (j && j.data) || {};
    var nw = d.newOrders || [];
    var dc = d.dataChannel || {};
    return JSON.stringify({poi: m ? m[1] : '', code: j && j.code,
      n: (nw.length || 0), cnt: Number(dc.order_new_count || 0),
      ids: nw.map(function(o){ return (o && (o.orderId || o.wmOrderViewIdStr || o.orderViewId || o.wmOrderId)) || ''; }).filter(Boolean).slice(0, 8)});
  }catch(e){ return JSON.stringify({err: String(e && e.message || e)}); }
})()`;
const MT_TODAY_JS = `(async function(){
  try{
    var m = String(document.cookie||'').match(/wmPoiId=(\\d+)/);
    if(!m) return JSON.stringify({err:'no-poi'});
    var d = new Date();
    var ymd = d.getFullYear() + '-' + String(d.getMonth()+1).padStart(2,'0') + '-' + String(d.getDate()).padStart(2,'0');
    var pp = JSON.stringify({pageSize:10, pageNum:1, sort:0, nextLabel:null, lastLabel:null, direction:0, sortField:1});
    var ep = JSON.stringify({phfRollback:0, requestWmPoiId:m[1], searchTag:'14'});
    var body = 'tag=history_all&pageParam=' + encodeURIComponent(pp) + '&extParam=' + encodeURIComponent(ep)
      + '&startDate=' + ymd + '&endDate=' + ymd;
    var r = await fetch('/gw/api/unified/r/order/list/page/history', {method:'POST', credentials:'include',
      headers:{'Content-Type':'application/x-www-form-urlencoded;charset=UTF-8'}, body:body});
    return JSON.stringify({ok: r.status === 200, body: await r.text()});
  }catch(e){ return JSON.stringify({err: String(e && e.message || e)}); }
})()`;
const SYNC_DAYS = 7;                // 全量回溯天数（v2.9 起只留 7 天：抓 30 天再裁到 7 天是白跑 5 倍时间）
const WIN_DAYS = 7;                 // 页面日历最多只能选 7 天（实测 8 天以上静默不生效）
const MSG_DAYS = 7;                 // 消息回溯天数：会话里每条气泡都带「11-27 21:51:43」这种时间，直接按它筛
/* 左栏占位：平台页是原生 WebContentsView，x 必须让开这一条。
   以前这里写死 38、界面那边写死 64，两边一漂移页面就盖住左栏右半截，
   按钮文字被裁成半个字。现在默认值只作兜底，真实宽度由渲染层实测上报
   （见 setRailWidth / 界面里的 reportRailWidth）。 */
let RAIL_W = 88;
const EDGE_GAP = 10;
const VERIFY_PAUSE = 30 * 60 * 1000;
/* 「没登录」和「要人机验证」必须分开：登录页正文里就有「验证码登录」，
   混在一起判，没登录的店每轮都会被当成滑块验证去弹窗。
   登录页只静默暂停，不播报；真滑块 2 小时只提示一次。 */
const COLLECTOR_LOGIN_RE = /login|passport|signin|sign_in|eb_login|\/sso/i;
const COLLECTOR_LOGIN_TEXT_RE = /请登录|账号登录|密码登录|手机号登录|扫码登录|立即登录|登录后查看|未登录/;
const VERIFY_SILENT_GAP = 2 * 60 * 60 * 1000;
/* 【v3.0.2】只提醒「刚刚发生」的订单/消息（30 分钟窗口）。
   现场：更新/重启后，京东那两条 11-07、11-19 的老单被重新入库，通知层不看时间直接弹，
   用户看到的就是「不停弹已经出过的订单和消息」。
   入库照旧（历史数据不能丢），只是不弹窗、不响铃 —— 弹窗只留给真·新单。 */
const ALERT_FRESH_MS = 30 * 60 * 1000;
const VERIFY_RE = /滑块|安全验证|人机验证|captcha|请完成验证|拖动.{0,4}滑块|验证码/;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function visibleBounds(size) {
  const w = Number(Array.isArray(size) ? size[0] : (size && size.width)) || 1000;
  const h = Number(Array.isArray(size) ? size[1] : (size && size.height)) || 800;
  return { x: RAIL_W, y: 0, width: Math.max(100, w - RAIL_W - EDGE_GAP), height: Math.max(100, h - EDGE_GAP) };
}

const pad2 = (n) => String(n).padStart(2, '0');
const ymd = (d) => d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());

class Collector {
  constructor(win, send, notify) {
    this.win = win;
    this.send = send;
    this.notify = notify;
    this.slots = new Map();      // accountId -> { orderWin, msgWin, lastUse, platform, ... }
    this.accounts = [];
    this.cursor = 0;
    this.timer = null;
    this.busy = false;
    this.offscreen = { x: -20000, y: 0, width: 1000, height: 800 };
    this.frontId = null;
    this.frontKind = '';
    this.frontView = null;
    this.ledger = new L.Ledger();
    /* 启动即裁一次：界面只显示 7 天，但**清理必须留 1 天余量（8 天）**。
       实测事故：11-29 19:45 美团·一店 85 元那单，距今 6.8 天、明明在 7 天窗口里，
       却在一次启动清理时被删掉，界面从 8 单变成 7 单；而美团现在只抓「今天」的增量，
       删了就永远补不回来 —— 用户看到的就是「电脑版比实际少一单」。
       7×24h 一刀切不留余量，任何时间戳解析偏差（年份、时区、跨月）都会把窗口内的单裁掉。
       多留一天只多几行数据，代价可以忽略。 */
    try {
      const pr = this.ledger.pruneOlderThan(8);
      if (pr && (pr.orders || pr.messages)) {
        try { this.diag({ id: '', name: '台账', platform: '' }, '启动清理', '订单', pr.orders, '消息', pr.messages); } catch (e) {}
      }
    } catch (e) {}
    this.pauseUntil = new Map();
    /* accountId -> 上次播报「需要人工验证」的时刻：真滑块才有资格响，2 小时一次 */
    this.verifySpokenAt = new Map();
    /* accountId -> 上次全量同步时间；从磁盘读回来，重启后不会把 7 天历史再抓一遍 */
    this.fullAt = new Map(Object.entries(this._loadFull()));
    this.msgAt = new Map();      // accountId -> 上次会话深读时间
    /* 京东专属节流：京东单会话风控敏感，原版每 2 分钟就脚本注入 fetch 拉订单+开 IM，
       远高于人工节奏，实测连续跑 15 分钟后被推到 risk_handler 验证页。
       订单 5 分钟 / 消息 10 分钟一次，贴近人查后台的频率，从源头减少触发。 */
    this.jdOrderAt = new Map();  // accountId -> 上次抓京东订单的时刻
    this.jdMsgAt = new Map();    // accountId -> 上次抓京东消息的时刻
    this.jdVerifyAt = new Map(); // accountId -> 上次撞验证页的时刻（退避 2 分钟）
    this.orderTimer = null;
    this.warmTimer = null;
    this.pickTimer = null;           // 自动拣货（美团 + 淘宝闪购）：独立节拍，见 autopick.js
    this.pick = new AutoPicker(this);
    this.sweeping = false;
    this.warmCursor = 0;
    this.lastSweepHit = new Map();   // accountId -> 上次读到订单响应的时间
    /* accountId -> 上次「页面确实发过订单列表响应」的时刻（哪怕解析出 0 单）。
       保活刷新必须用它判断页面轮询是否真死了；用 lastSweepHit（只在读到单时更新）
       会让「长期无单」的店永远差一口气、永远不刷新 —— 2026-12-05 一店漏单根因。 */
    this.lastOrderRespAt = new Map();
    this.lastForceReload = new Map(); // accountId -> 上次兜底强制 reload 的时刻
    this.lastSweepAt = new Map();    // accountId -> 上次扫描缓存的时刻（只读增量）
    this.lastProbeAt = new Map();    // accountId -> 上次主动探测新单的时刻（v3.1.3）
    this.lastPullAt = new Map();     // accountId -> 上次主动直拉今日列表的时刻（v3.1.3）
    /* v3.1.8：主动探测健康度（整页刷新只在探针也失联时才做）、验证页驻留标记、IM 补切节流 */
    this.lastProbeOk = new Map();    // accountId -> 上次 interval 探测成功时刻
    this.verifyAt = new Map();       // accountId -> 检测到验证页的时刻（暂停期满先只读复查）
    this.lastImTab = new Map();      // accountId -> 上次点「全部接待」tab 的时刻
    this.elemeDirect = new Map();    // accountId -> { at, ok, list } 淘宝直连缓存/退避
    this.probeSeen = new Set();      // 已经打过「主动通道就绪」日志的账号（装完即可验证）
    this.warming = new Set();        // 正在起壳的账号，避免两条线抢同一个窗口
    this.sweepSeen = new Set();      // 已经打过「首次读到订单」日志的账号
    this.sampleSaved = new Set();    // 已经存过「解析 0 条」样本的账号
    this.lastDiag = {};
    /* 启动时先记住心跳，后面 tick/sweep 会立刻刷新文件——补抓判断必须用「启动那一刻」的值 */
    this._beatAt = 0;
    this.offlineAtStart = this._loadBeat();
    /* 手动「抓取近 7 天」时非空：{ i, total }。collectOne 里有它就往界面推细步进度。
       后台轮询（tick）不走这里，避免用户没点抓取却冒出一个进度条。 */
    this._grabCtx = null;
  }

  /** 给界面推一条「第 i/total 个店 · 现在在干什么 · 这一段走到百分之几」 */
  _step(s, stage, pct) {
    const g = this._grabCtx;
    if (!g) return;
    try {
      this.send('grab', {
        phase: 'step', i: g.i, total: g.total,
        name: s && s.name, platform: s && s.platform,
        stage, pct,
      });
    } catch (e) {}
  }

  /** 「哪些店已经补过历史」落盘：进程重启、机器重启都不再重抓 */
  _loadFull() {
    try {
      const fs = require('node:fs');
      const raw = JSON.parse(fs.readFileSync(RT.writable(FULL_FILE), 'utf8'));
      return (raw && typeof raw === 'object' && !Array.isArray(raw)) ? raw : {};
    } catch (e) { return {}; }
  }

  _saveFull() {
    try {
      const fs = require('node:fs');
      fs.writeFileSync(RT.writable(FULL_FILE), JSON.stringify(Object.fromEntries(this.fullAt)), 'utf8');
    } catch (e) {}
  }

  /** 最后一次真实采集的时刻。进程被直接杀掉/机器关机时不会更新，这正是我们要的信号。 */
  _loadBeat() {
    try {
      const fs = require('node:fs');
      const d = JSON.parse(fs.readFileSync(RT.writable(BEAT_FILE), 'utf8'));
      return Number(d && d.at) || 0;
    } catch (e) { return 0; }
  }

  /** 每次快采成功落一次心跳；20 秒内重复写没有意义 */
  _beat() {
    const t = Date.now();
    if (Math.abs(t - (this._beatAt || 0)) < 20000) return;
    this._beatAt = t;
    try {
      const fs = require('node:fs');
      fs.writeFileSync(RT.writable(BEAT_FILE), JSON.stringify({
        at: t, atText: new Date(t).toLocaleString('zh-CN', { hour12: false }),
      }), 'utf8');
    } catch (e) {}
  }

  /**
   * 开机/重启后补齐离线期间的订单和消息。
   *
   * 为什么必须做：fullAt 落盘后重启不会重抓 7 天历史，而订单缓存只留 20 分钟
   * （ORDER_CACHE_MS），所以关机几小时再开，那批单子既不进快采缓存、也不触发历史抓取，
   * 界面上就永远缺一截。消息同理——深读间隔 10 分钟，离线期间的会话不会被回看。
   *
   * 做法：只有离线超过 OFFLINE_MIN_GAP 才清掉 fullAt / msgAt / 会话签名缓存，
   * 再跑一次近 7 天全量。grabAll 内部 ingest 走的是历史补录，不响铃、不标红，
   * 不会把几小时前的东西当新消息突然播报一遍。
   */
  async catchUpIfOffline() {
    const last = this.offlineAtStart || this._loadBeat();
    const now = Date.now();
    const gap = last ? now - last : 0;
    if (!last || gap < OFFLINE_MIN_GAP) { this._beat(); return { ran: false, gap }; }
    /* 未来时间（改系统时钟/时区）不当离线处理 */
    if (gap < 0) { this._beat(); return { ran: false, gap }; }
    this.diag({ name: '离线补抓', platform: '' }, '离线',
      Math.round(gap / 60000) + ' 分钟', '开始补齐近 7 天订单和消息');
    /* 离线补抓只补数据，绝不清 fullAt。
       清了会把所有账号重新变回「新店首次」，之后每 8 秒一轮反复全量抓7天，
       正是用户看到的「没点按钮却一直在补」。首次全量由 collectOne 出口盖章。 */
    this.msgAt.clear();
    for (const sl of this.slots.values()) { if (sl.convSeen) sl.convSeen.clear(); }
    this._beat();
    /* 启动时那轮订单扫描可能还在跑，别让它和全量抓同一批窗口 */
    const t0 = Date.now();
    while (this.sweeping && Date.now() - t0 < 30000) await sleep(500);
    const r = await this.grabAll({ keepFull: true });
    this._beat();
    this.diag({ name: '离线补抓', platform: '' }, '补抓完成',
      r && r.ok ? 'ok' : 'fail',
      r && r.res ? r.res.reduce((n, x) => n + (x.newOrders || 0) + (x.newMessages || 0), 0) + ' 条' : '-');
    return { ran: true, gap, result: r };
  }

  partition(s) { return 'persist:' + S.partitionKey(s); }

  /* ---------------- 采集用隐藏窗口 ---------------- */

  makeCollectWin(s, url, opts) {
    /* 采集窗口必须「显示 + 移到屏幕外」：
       ① 完全隐藏（show:false）时，平台页面的渲染/接口轮询会被判为后台而节流——
          淘宝闪购在隐藏窗口里就是一片空白（实测只剩 46 个字）；
       ② 屏外 WebContentsView 又收不到合成鼠标事件（实测点击无效）。
       所以用独立窗口 show:true + 负坐标 + 不进任务栏：用户看不见，渲染与点击都正常。

       【v3.1.2 修正】v3.1 曾把 opts.hidden 改成真隐藏（show:false）来省内存，
       代价立刻显形：2026-12-14 18:04 一店新单，平台播报当场响，我们 18:11:56 才播报 ——
       晚 8 分钟。原因就是页面被判后台后，美团订单页自己的 interval 轮询停摆，列表永远不更新，
       只能等 collectOrders 的 10 分钟 / sweep 的 15 分钟兜底整页刷新。
       而 v3.1 那一下省下的只是渲染层 6MB（占 9 店跑满 2.6GB 的 0.2%），不值得拿新单实时性去换。
       现在统一回到「show:true + 屏幕外」：用户看不见，Windows 仍按可见窗口对待，
       页面轮询、合成、点击全部正常。 */
    const hidden = Boolean(opts && opts.hidden);
    /* 屏外坐标按主屏实算：写死 -3200 在多屏（副屏在左边）的机器上会露出来。 */
    let offX = -3200;
    try {
      const d = require('electron').screen.getPrimaryDisplay().bounds;
      offX = d.x - 1400 - 200;
    } catch (e) {}
    const w = new BrowserWindow({
      show: true,
      width: 1400,
      height: 900,
      /* 屏幕外：靠左负坐标躲开所有显示器，任务栏里也不出现。
         不再用 opacity:0 —— 半透明窗口仍参与 DWM 合成，屏外窗口则直接不画，
         既保持「可见」语义，又不多花那份光栅化。 */
      x: offX,
      y: 0,
      skipTaskbar: true,
      focusable: false,
      opacity: 1,
      backgroundColor: '#ffffff',
      webPreferences: {
        partition: this.partition(s),
        backgroundThrottling: false,
        nodeIntegration: false,
        contextIsolation: true,
      },
    });
    const wc = w.webContents;
    try { w.setMenu(null); } catch (e) {}
    if (!hidden) {
      // 透明窗口仍然会吃掉鼠标事件，必须让它穿透，否则用户点不到自己的界面
      try { w.setIgnoreMouseEvents(true, { forward: true }); } catch (e) {}
      try { w.setOpacity(0); } catch (e) {}
    }
    try { w.setAlwaysOnTop(false); } catch (e) {}
    wc.setUserAgent(EDGE_UA);
    wc.setWindowOpenHandler(() => ({ action: 'deny' }));
    const blockExternal = (e, u) => {
      const t = String(u || '');
      if (t && !/^(https?|about|data|blob|chrome):/i.test(t)) { try { e.preventDefault(); } catch (err) {} }
    };
    wc.on('will-navigate', blockExternal);
    wc.on('will-redirect', blockExternal);
    try { wc.on('will-frame-navigate', (e) => blockExternal(e, e && e.url)); } catch (e) {}
    /* 保险二：万一这台机器仍把屏外窗口判成 hidden（多屏 + 不同 DPI 缩放时会发生），
       页面里的 document.hidden 就还是真，前端照样可能停轮询。
       这里把它改成「永远可见」并补一次 visibilitychange，让页面按前台节奏跑。
       只影响可见性判断，不改任何功能。 */
    wc.on('dom-ready', () => {
      const js = "(function(){try{"
        + "function p(d){try{"
        + "Object.defineProperty(d,'hidden',{get:function(){return false},configurable:true});"
        + "Object.defineProperty(d,'visibilityState',{get:function(){return 'visible'},configurable:true});"
        + "d.dispatchEvent(new Event('visibilitychange'));"
        + "}catch(e){}}"
        + "p(document);"
        + "var fs=document.querySelectorAll('iframe');"
        + "for(var i=0;i<fs.length;i++){try{if(fs[i].contentDocument)p(fs[i].contentDocument)}catch(e){}}"
        + "}catch(e){}})()";
      try { wc.executeJavaScript(js, true).catch(() => {}); } catch (e) {}
    });
    net.attach(wc);
    w._wbUrl = url;
    /* 显式标记：这是「采集专用、用户看不见」的窗口。
       jdPickWin 靠它把用户前台页面排除掉 —— 京东采集只许在这类窗口里点菜单/跳页。 */
    w.__collectWin = true;
    if (url) wc.loadURL(url).catch(() => {});
    return w;
  }

  ensureSlot(s) {
    let slot = this.slots.get(s.id);
    if (slot && Date.now() - slot.lastUse > ACCOUNT_TTL) { this.release(s.id); slot = null; }
    if (!slot) {
      slot = { platform: s.platform, lastUse: Date.now(), orderWin: null, msgWin: null, pickWin: null, orderAt: 0, msgAt: 0, convSeen: new Map() };
      this.slots.set(s.id, slot);
    }
    slot.lastUse = Date.now();
    return slot;
  }

  release(id) {
    const slot = this.slots.get(id);
    if (!slot) return;
    for (const w of [slot.orderWin, slot.msgWin, slot.jdWin, slot.pickWin]) {
      try { if (w && !w.isDestroyed()) { net.detach(w.webContents); w.destroy(); } } catch (e) {}
    }
    this.slots.delete(id);
  }

  /* ---------------- 自动拣货（美团 + 淘宝闪购）：离屏订单页 ----------------
     只在有待办（新单入库满 3 分钟）时才建窗口：用户看不见、走该店自己的登录分区，
     窗口里只做「切到未处理 / 待拣货 → 点本单的拣货完成」，用完空闲 10 分钟由
     closeIdlePickWins 收掉。窗口创建后页面还要加载几秒，autopick 会反复重试。
     实测 2026-12-22：美团直接 loadURL(orderUrl) 也能出订单 iframe（yiyao 订单页），
     不需要走「首页起壳」那 15 秒流程。 */
  ensurePickWin(s) {
    try {
      const slot = this.ensureSlot(s);
      let w = slot.pickWin;
      if (!w || w.isDestroyed()) {
        const url = S.urlOf(s, 'order') || S.urlOf(s, 'history') || S.urlOf(s, 'home');
        if (!url) return null;
        w = this.makeCollectWin(s, url);
        slot.pickWin = w;
        slot.pickAt = Date.now();
        this.diag(s, 'pick-win: 创建拣货窗口');
      } else {
        slot.pickAt = Date.now();
      }
      return w;
    } catch (e) {
      this.diag(s, 'pick-win: 创建失败', String(e && e.message || e).slice(0, 120));
      return null;
    }
  }

  /** 没有待办、且空闲超过 idleMs 的拣货窗口收掉（不等 trim：淘宝槽位本来就不会被回收） */
  closeIdlePickWins(pendingAccs, idleMs) {
    const now = Date.now();
    for (const [id, slot] of this.slots) {
      if (!slot.pickWin) continue;
      if (slot.pickWin.isDestroyed()) { slot.pickWin = null; continue; }
      if (pendingAccs && pendingAccs.has(String(id))) continue;
      if (now - (slot.pickAt || 0) < (idleMs || 600000)) continue;
      try { net.detach(slot.pickWin.webContents); slot.pickWin.destroy(); } catch (e) {}
      slot.pickWin = null;
      const st = S.byId(id);
      if (st) this.diag(st, 'pick-win: 空闲回收');
    }
  }

  /** 点到指定坐标：隐藏窗口下必须用 sendInputEvent（CDP 依赖可见窗口） */
  async clickAt(wc, x, y) {
    if (!wc || wc.isDestroyed()) return false;
    const ix = Math.max(1, Math.round(x)), iy = Math.max(1, Math.round(y));
    try {
      wc.sendInputEvent({ type: 'mouseMove', x: ix, y: iy });
      await sleep(80);
      wc.sendInputEvent({ type: 'mouseDown', x: ix, y: iy, button: 'left', clickCount: 1 });
      await sleep(70);
      wc.sendInputEvent({ type: 'mouseUp', x: ix, y: iy, button: 'left', clickCount: 1 });
      return true;
    } catch (e) { return false; }
  }

  frames(wc) {
    try { return wc.mainFrame.framesInSubtree || [wc.mainFrame]; } catch (e) { return []; }
  }

  orderFrame(wc) {
    return this.frames(wc).find((f) => /^https?:\/\/[^/]+\/page\/orderbusiness/.test(String(f.url || ''))) || null;
  }

  async js(f, script, timeout) {
    if (!f) return null;
    try {
      const r = await Promise.race([
        f.executeJavaScript(script, true),
        sleep(timeout || 6000).then(() => null),
      ]);
      return r == null ? null : String(r);
    } catch (e) { return null; }
  }

  async json(f, script, timeout) {
    const r = await this.js(f, script, timeout);
    if (!r) return null;
    try { return JSON.parse(r); } catch (e) { return null; }
  }

  /* ---------------- 美团：订单 ---------------- */

  async ensureOrderPage(s, slot, forceReload) {
    const url = S.urlOf(s, 'history') || S.urlOf(s, 'order');
    const home = S.urlOf(s, 'home');
    if (!url) return false;
    let w = slot.orderWin;
    if (!w || w.isDestroyed()) {
      w = this.makeCollectWin(s, home, { hidden: true });
      slot.orderWin = w;
      slot.orderAt = 0;
      await sleep(1500);
    }
    const wc = w.webContents;
    // 认为「已就绪」：订单 iframe 存在且有日期筛选输入框
    const probe = async () => {
      const f = this.orderFrame(wc);
      if (!f) return false;
      const st = await this.json(f, MT.ORDER_STATE, 4000);
      return Boolean(st && typeof st.start === 'string' && st.start !== undefined && st.start.length > 0);
    };
    if (await probe()) {
      // 快采模式：页面还停在上一轮的历史区间，不会自己发新请求；
      // 刷新一次让平台用当前登录态重新拉「今日」列表，才有新单可看。
      if (forceReload) {
        try { await wc.reloadIgnoringCache(); } catch (e) { await wc.loadURL(url).catch(() => {}); }
        for (let i = 0; i < 20; i++) {
          await sleep(1000);
          if (await probe()) return true;
        }
        // 刷新后迟迟不成形就放弃这一轮，别退回「首页起壳」那套 13 秒重活
        this.diag(s, '快采刷新未就绪，跳过本轮');
        return false;
      }
      return true;
    }

    // 走「先首页起壳 → 点首页菜单 → 切到订单 hash」，美团少了点首页那步右侧会是空壳
    await wc.loadURL(home).catch(() => {});
    await sleep(6500);
    for (const f of this.frames(wc)) {
      await this.js(f, P.CLICK_HOME_SCRIPT, 4000);
    }
    await sleep(4500);
    await wc.loadURL(url).catch(() => {});
    await sleep(2500);
    try { await wc.executeJavaScript('window.dispatchEvent(new HashChangeEvent("hashchange"))', true); } catch (e) {}
    for (let i = 0; i < 16; i++) {
      await sleep(900);
      if (await probe()) return true;
    }
    return false;
  }

  /**
   * 选近 N 天区间。
   *
   * 走过的弯路：①重放接口 → 403（mtgsig 带时间戳签名，抄来的旧签名必被拒）；
   * ②直接改 input.value → 受控组件立刻重置回原值；
   * ③按「日」数字点日历 → 双月面板里同一个日号出现两次，会点到下个月。
   * 现在：面板按表头解析成 YYYY-MM，只在目标月份的面板里点日号；跨月先翻月；
   * 点完读回两个输入框校验，不对就重试。全程只点日历，不碰订单。
   */
  async selectRange(wc, f, off, days, s, endOff) {
    // endOff：结束日往回推几天。近 30 天要拆成 5 个 7 天窗口，靠这个参数逐段查。
    const end = new Date(Date.now() - (endOff || 0) * 86400000);
    const start = new Date(end.getTime() - (days - 1) * 86400000);
    const wantStart = ymd(start), wantEnd = ymd(end);

    // 已经是目标区间就别重复操作（每轮都点日历会打乱页面状态）
    const cur = await this.json(f, MT.ORDER_RANGE_STATE, 4000);
    if (cur && cur.start === wantStart && cur.end === wantEnd) return true;

    for (let round = 0; round < 2; round++) {
      const opened = await this.js(f, MT.CAL_OPEN, 5000);
      if (opened !== 'ok') { await sleep(1200); continue; }
      await sleep(1600);
      const ok1 = await this.pickDate(f, start);
      await sleep(1000);
      const ok2 = await this.pickDate(f, end);
      await sleep(1400);
      await this.js(f, MT.CAL_CLOSE, 4000);
      await sleep(1500);
      const st = await this.json(f, MT.ORDER_RANGE_STATE, 4000);
      if (st && st.start === wantStart && st.end === wantEnd) return true;
      this.diag(s || { name: 'range', platform: '' }, 'range-retry', `want ${wantStart}~${wantEnd} got ${st && st.start}~${st && st.end}`, `pick=${ok1},${ok2}`);
      await sleep(1200);
    }
    return false;
  }

  /** 在日历里点某一天：先翻到目标月份，再按面板内 td 索引点，避免同日号串月 */
  async pickDate(f, date) {
    const key = date.getFullYear() + '-' + pad2(date.getMonth() + 1);
    for (let i = 0; i < 8; i++) {
      const panels = await this.json(f, MT.CAL_PANELS, 4000) || [];
      if (!panels.length) return false;
      const hit = panels.find((p) => p.month === key);
      if (hit) {
        const cell = (hit.cells || []).find((c) => c.d === date.getDate());
        if (!cell) return false;
        const r = await this.js(f, MT.CAL_CLICK_CELL(hit.table, cell.i), 4000);
        return r === 'ok';
      }
      const first = panels[0].month;
      const dir = key < first ? 'prev' : 'next';
      const moved = await this.js(f, MT.CAL_SHIFT(dir), 4000);
      if (moved !== 'ok') return false;
      await sleep(900);
    }
    return false;
  }

  /** 等一条新的接口响应 */
  async waitResp(wc, match, since, timeout) {
    const end = Date.now() + (timeout || 12000);
    while (Date.now() < end) {
      const r = net.latest(wc, match, since);
      if (r) return r;
      await sleep(400);
    }
    return null;
  }

  /**
   * 淘宝闪购/淘宝闪购：走页面里的 mtop SDK 拉历史订单（不点 DOM —— 它没有日期筛选）。
   * 就绪判断也不看页面文字：没有订单时正文只有「抱歉，没有找到订单~~~」40 来个字，
   * 按字数判会一直「未就绪」（上一轮 0 单就是这个原因）。
   */
  /**
   * 淘宝闪购订单：主进程直连（不建窗口）。
   *
   * mtop 的 h5 签名是可离线复现的，不需要页面里的 lib.mtop：
   *     sign = md5(token + '&' + t + '&' + appKey + '&' + data)
   *   token   = cookie `_m_h5_tk` 下划线前半段（页面每次 mtop 请求都会刷新它）
   *   appKey  = 12574478（阿里通用 h5 appKey，实测三店一致）
   *   host    = nrshop.ele.me，GET + H5Request=true + type=originaljson
   *
   * 实测 2026-12-06：410ms 返回 62KB 真实订单（mainOrderList）。比起壳 20 秒快两个数量级，
   * 而且完全不需要渲染进程 —— 原来每个淘宝店常驻一个 300MB 的订单页，纯为跑一次 SDK。
   *
   * token 过期/异常一律抛错，由调用方退回页面路径（页面会顺手把 _m_h5_tk 刷回来）。
   */
  async elemeFetchDirect(s, page) {
    const ses = session.fromPartition(this.partition(s));
    /* 该分区刚被 dropMsgWin 销毁窗口时，Chromium 会关掉它的网络上下文，
       cookie 改为从磁盘异步载回 —— 这时立刻 get() 可能拿到空数组（实测报「无 _m_h5_tk」）。
       多试几次，拿到 token 就走，别把一次成功的直连白白让给 20 秒的页面路径。 */
    let ck = [];
    for (let i = 0; i < 5; i++) {
      try { ck = await ses.cookies.get({}); } catch (e) { ck = []; }
      if (ck.some((c) => c.name === '_m_h5_tk')) break;
      await sleep(300 + i * 200);
    }
    const tk = ck.find((c) => c.name === '_m_h5_tk' && /(^|\.)ele\.me$/.test(String(c.domain || '').replace(/^\./, '')))
      || ck.find((c) => c.name === '_m_h5_tk');
    if (!tk || !tk.value) throw new Error('无 _m_h5_tk（已重试5次）');
    const token = String(tk.value).split('_')[0];
    if (!/^[0-9a-f]{16,40}$/i.test(token)) throw new Error('token 格式异常');

    const API = 'mtop.ele.newretail.order.seller.QueryPcService.getOrderRecord';
    const data = JSON.stringify({ page: Number(page) || 1 });
    const t = Date.now();
    const sign = crypto.createHash('md5').update(token + '&' + t + '&12574478&' + data, 'utf8').digest('hex');
    const u = 'https://nrshop.ele.me/h5/' + API.toLowerCase() + '/1.0/?jsv=2.5.8&appKey=12574478&t=' + t
      + '&sign=' + sign + '&api=' + API + '&v=1.0&H5Request=true&type=originaljson&dataType=json'
      + '&data=' + encodeURIComponent(data);
    const r = await ses.fetch(u, {
      headers: { 'Referer': 'https://nr.ele.me/', 'Accept': 'application/json' },
    });
    if (r.status !== 200) throw new Error('HTTP ' + r.status);
    let j = null;
    try { j = await r.json(); } catch (e) { throw new Error('非 JSON'); }
    const ret = j && Array.isArray(j.ret) ? j.ret.join('|') : '';
    if (/FAIL_SYS_TOKEN|SESSION_EXPIRED|TOKEN_EMPTY|登录/i.test(ret)) throw new Error('token失效: ' + ret.slice(0, 50));
    const d = (j && j.data && j.data.data) || {};
    if (!d.mainOrderList) throw new Error('无 mainOrderList: ' + ret.slice(0, 50));
    return { list: d.mainOrderList, count: Number(d.order_count) || 0, pages: Number(d.page_count) || 1 };
  }

  async collectElemeOrders(s, slot, quick) {
    const url = S.urlOf(s, 'order');
    if (!url) return [];
    const cutoff = Date.now() - SYNC_DAYS * 86400000;
    /* v3.1.8：直连节流（对标手机版）。成功结果 3 分钟内复用（不再每轮发 mtop 请求），
       失败（如三店一直无 mainOrderList）退避 10 分钟再试；不直连的轮次走页面读缓存路径。 */
    const nowE = Date.now();
    const dc = this.elemeDirect.get(s.id) || {};
    if (quick && dc.at && dc.ok && Array.isArray(dc.list) && nowE - dc.at < ELEME_DIRECT_GAP) {
      return dc.list;
    }
    const failBackoff = quick && dc.at && !dc.ok && nowE - dc.at < ELEME_FAIL_GAP;
    if (!failBackoff) {
      try {
        const d = await this.elemeFetchDirect(s, 1);
        const recent = ELEME.parseOrders(d.list, s).filter((o) => !o.ts || o.ts >= cutoff);
        const pages = Math.min(d.pages || 1, 8);
        if (!quick && pages > 1) {
          const seen = new Set(recent.map((o) => o.orderNo));
          for (let p = 2; p <= pages; p++) {
            try {
              const x = await this.elemeFetchDirect(s, p);
              for (const o of ELEME.parseOrders(x.list, s)) {
                if (!seen.has(o.orderNo) && (!o.ts || o.ts >= cutoff)) { seen.add(o.orderNo); recent.push(o); }
              }
            } catch (e) { break; }
            await sleep(700);
          }
        }
        this.elemeDirect.set(s.id, { at: Date.now(), ok: true, list: recent });
        this.diag(s, 'eleme-direct:', recent.length, '原始:', d.list.length, 'count:', d.count, 'pages:', pages);
        return recent;
      } catch (e) {
        this.elemeDirect.set(s.id, { at: Date.now(), ok: false });
        this.diag(s, 'eleme-direct 不可用，退回页面方式:', String(e && e.message || e).slice(0, 100));
      }
    }
    let w = slot.orderWin;
    if (!w || w.isDestroyed()) {
      w = this.makeCollectWin(s, url);
      slot.orderWin = w;
      slot.orderAt = Date.now();
      await sleep(1500);
    }
    const wc = w.webContents;
    const ready = async () => {
      const r = await this.json(wc.mainFrame, ELEME.READY_JS, 4000);
      return Boolean(r && r.ready);
    };
    let ok = false;
    for (let i = 0; i < 6; i++) { if (await ready()) { ok = true; break; } await sleep(1500); }
    if (!ok) {
      await wc.loadURL(url).catch(() => {});
      for (let i = 0; i < 14; i++) { await sleep(1500); if (await ready()) { ok = true; break; } }
    }
    if (!ok) { this.diag(s, 'eleme-sdk-missing', String(wc.getURL()).slice(0, 100)); return []; }

    /* 快采只要最新一页（一次请求）；补历史才翻页。
       以前每轮都跑 HISTORY_JS，多页店要连发 3~8 个请求，纯浪费。 */
    const script = quick ? ELEME.LATEST_JS : ELEME.HISTORY_JS;
    const raw = await this.js(wc.mainFrame, script, quick ? 12000 : 45000);
    let j = null;
    try { j = JSON.parse(raw); } catch (e) { j = null; }
    if (!j || !j.list) { this.diag(s, 'eleme-no-data', String(raw).slice(0, 100)); return []; }

    const all = ELEME.parseOrders(j.list, s);
    const recent = all.filter((o) => !o.ts || o.ts >= cutoff);
    this.diag(s, 'eleme-orders:', recent.length, '原始:', all.length, 'pages:', j.pages);
    return recent;
  }

  /**
   * 全量近 SYNC_DAYS 天订单。
   *
   * 为什么拆窗口：页面日历**最多只能选 7 天**——实测选 8 天以上，两个输入框
   * 原样不动（静默失败），所以「一次选一个月」在这个页面根本做不到。
   * 于是按 7 天一段切 5 段，每段仍由页面自己点日历、自己带签名发请求（不会 403），
   * 抓完按单号合并去重。每段内部继续滚动翻页，忙季一段超过 10 单也不漏。
   */
  async collectMonth(s, wc, f) {
    const all = new Map();
    const wins = Math.ceil(SYNC_DAYS / WIN_DAYS);
    const hitOf = (since, from, to) => net.all(wc, /order\/list\/page\/history/, since)
      .filter((r) => {
        const post = String(r.post || '');
        return post.indexOf('startDate=' + from) >= 0 && post.indexOf('endDate=' + to) >= 0;
      })
      .map((r) => {
        try { return { ...r, json: JSON.parse(r.body) }; } catch (e) { return null; }
      })
      .filter(Boolean);

    for (let i = 0; i < wins; i++) {
      const endOff = i * WIN_DAYS;
      const days = Math.min(WIN_DAYS, SYNC_DAYS - endOff);
      const end = new Date(Date.now() - endOff * 86400000);
      const start = new Date(end.getTime() - (days - 1) * 86400000);
      const wantFrom = ymd(start), wantEnd = ymd(end);
      const t0 = Date.now();
      let ok = false;
      try { ok = await this.selectRange(wc, f, {}, days, s, endOff); } catch (e) { ok = false; }
      if (!ok) { this.diag(s, 'win' + i, 'range-fail', wantFrom + '~' + wantEnd); await sleep(800); continue; }

      // 响应体是异步回填的（CDP loadingFinished 后才取 body），必须等到它真到了再读
      let hits = [];
      for (let t = 0; t < 30; t++) {
        hits = hitOf(t0, wantFrom, wantEnd);
        if (hits.length) break;
        await sleep(600);
      }
      if (!hits.length) { this.diag(s, 'win' + i, 'no-resp', wantFrom + '~' + wantEnd); continue; }

      // 这段超过一页（页面一页 10 条）就往下滚，让页面自己加载下一页
      let guard = 0;
      let last = hits[hits.length - 1];
      let more = Boolean(((last.json || {}).data || {}).pageInfo && ((last.json || {}).data || {}).pageInfo.hasMore);
      while (more && guard < 8) {
        await this.js(f, MT.ORDER_SCROLL_BOTTOM, 4000);
        await sleep(2400);
        const again = hitOf(t0, wantFrom, wantEnd);
        if (again.length > hits.length) { hits = again; last = hits[hits.length - 1]; }
        more = Boolean(((last.json || {}).data || {}).pageInfo && ((last.json || {}).data || {}).pageInfo.hasMore);
        guard++;
      }

      let n = 0;
      for (const r of hits) {
        try {
          for (const o of MT.parseOrders(r.json, s)) {
            const k = o.orderNo || (o.time + '|' + o.customer);
            if (all.has(k)) continue;
            all.set(k, o);
            n++;
          }
        } catch (e) {}
      }
      this.diag(s, 'win' + i, wantFrom + '~' + wantEnd, 'new:', n, 'pages:', guard + 1, 'total:', all.size);
      await sleep(600);
    }
    /* 兜底再按真实下单时间裁一遍：日历窗口偶尔会静默失效（页面仍旧按 30 天返回），
       不裁就会把窗口外的单混进「近 7 日」。ts 读不出来的单保留（由台账的
       eventAt 用文本时间兜底，宁可多一条也不丢真单）。 */
    const cutoff = Date.now() - SYNC_DAYS * 86400000;
    const kept = [...all.values()].filter((o) => !o.ts || o.ts >= cutoff);
    if (kept.length !== all.size) this.diag(s, 'month-drop', all.size - kept.length, '超窗');
    return kept;
  }

  /** 读某个账号订单窗口里平台自己发过的订单响应：不点页面、不 reload，纯读 */
  ordersFromCache(s, slot, since) {
    const w = slot && slot.orderWin;
    if (!w || w.isDestroyed()) return [];
    const wc = w.webContents;
    const out = [];
    const seen = new Set();
    /* 页面首次进入时那一次请求默认按 30 天（甚至「全部」）返回，缓存里躺着整月历史。
       只读不筛 = 「7 天抓取却冒出 11 月初的单」。这里按真实下单时间裁到 SYNC_DAYS。 */
    const cutoff = Date.now() - SYNC_DAYS * 86400000;
    /* 保活探测窗口独立于「读增量订单」的 since：sweep 每 4 秒跑、页面 60 秒才轮一次，
       若跟着 since（4 秒）走，绝大多数拍都看不到响应，会误判成页面死了。
       这里固定回看 ORDER_IDLE_MS*2，只取时间戳、不解析内容，成本可忽略。 */
    const aliveSince = Math.min(since || Date.now(), Date.now() - ORDER_IDLE_MS * 2);
    const alive = net.all(wc, /order\/list\/(page|interval)/, aliveSince);
    if (alive.length) {
      let latest = 0;
      for (const r of alive) if (Number(r.at) > latest) latest = Number(r.at);
      if (latest > (this.lastOrderRespAt.get(s.id) || 0)) this.lastOrderRespAt.set(s.id, latest);
    }
    const responses = net.all(wc, /order\/list\/(page|interval)/, since);
    for (const r of responses) {
      let json = null;
      try { json = JSON.parse(r.body); } catch (e) { continue; }
      let list = [];
      try { list = MT.parseOrders(json, s); } catch (e) { list = []; }
      // 结构不认识（新单轮询/改版包装）时，深挖一遍再兜底
      if (!list.length) { try { list = MT.parseAnyOrders(json, s); } catch (e) { list = []; } }
      for (const o of list) {
        const k = o.orderNo || (o.time + '|' + o.customer);
        if (!k || seen.has(k)) continue;
        if (o.ts && o.ts < cutoff) continue;      // 超窗：不是这轮该有的单
        seen.add(k);
        out.push(o);
      }
    }
    if (out.length) this.lastSweepHit.set(s.id, Date.now());
    return out;
  }

  /**
   * WebSocket 推送里的订单：平台若走长连接推新单，这里是秒级的。
   * 帧格式不认识就跳过，不影响 HTTP 那条路。
   */
  ordersFromWs(s, slot, since) {
    const w = slot && slot.orderWin;
    if (!w || w.isDestroyed()) return [];
    const frames = net.wsFrames(w.webContents, since);
    if (!frames.length) return [];
    const out = [];
    const seen = new Set();
    for (const f of frames) {
      const d = String(f.data || '').trim();
      if (!d || (d[0] !== '{' && d[0] !== '[')) continue;   // 只认 JSON 文本帧
      let json = null;
      try { json = JSON.parse(d); } catch (e) { continue; }
      let list = [];
      try { list = MT.parseAnyOrders(json, s); } catch (e) { list = []; }
      if (!list.length) { try { list = MT.parseOrders(json, s); } catch (e) { list = []; } }
      for (const o of list) {
        if (!o.orderNo || seen.has(o.orderNo)) continue;
        seen.add(o.orderNo);
        out.push(o);
      }
    }
    return out;
  }

  /**
   * 自动拣货登记：只把「这次新入库的新单」交给 AutoPicker，历史补录/手动重抓绝不登记。
   * 美团与淘宝闪购都登记（京东未接入）；同一单在多个入库入口（sweep / probe / tick）
   * 反复出现时由 pick.add 去重。关掉开关时 add 自己会拒绝。
   */
  registerPick(s, list) {
    try {
      if (!this.pick || !list || !list.length) return 0;
      const pk = RT.platformKey(s || {});
      if (pk !== 'meituan' && pk !== 'eleme') return 0;
      let n = 0;
      for (const o of list) {
        if (this.pick.add(s, o && (o.orderNo || o.orderId))) n += 1;
      }
      return n;
    } catch (e) { return 0; }
  }

  /** 新单弹窗：tick 与订单扫描共用，文案一致 */
  notifyOrders(s, list) {
    const platformName = S.PLATFORMS[RT.platformKey(s)] ? S.PLATFORMS[RT.platformKey(s)].label : (s.platform || '');
    const who = platformName + ' ' + s.name;
    const now = Date.now();
    /* 老单不弹：重启/重抓会把历史订单重新入库，那些几小时前、几天前的绝不能当新单提醒。
       没有时间戳的（部分平台实时单不带 ts）照旧弹，避免漏掉真新单。 */
    const fresh = (list || []).filter((o) => {
      const t = Number(o && (o.ts || o.createdAt || 0)) || 0;
      return !t || now - t <= ALERT_FRESH_MS;
    });
    if (!fresh.length && (list || []).length) {
      this.diag(s, 'notify 跳过历史单', list.length, '条（最早', String((list[0] || {}).time || ''), '）');
    }
    for (const o of fresh) {
      /* 已经响过的同一张单不再响（别名/空壳重抓会重复触发） */
      if (!this.ledger.canSpeakOrder(o)) continue;
      const saved = this.ledger.getOrder(L.orderKey(o)) || o;
      const seq = Number(saved.seq || saved.dayseq) || 0;
      const spoken = '新订单，' + platformName + '，' + s.name + '，' + (seq ? seq + '号单' : '有新订单');
      this.ledger.markSpokenOrder(o);
      this.notify('新订单 · ' + who, (seq ? seq + '# ' : '') + (o.customer || '顾客') + ' · ' + (o.note || '无备注'),
        { kind: 'order', accountId: s.id, spokenText: spoken });
    }
  }

  /**
   * 退货 / 取消提醒。
   *
   * 以前只有「新订单」「新消息」两条播报线，订单状态从「骑手已送达」跳到
   * 「顾客申请退货」时，界面上只是悄悄变了一行字，没人知道 —— 用户原话：
   * 「今天的退货，我没注意，电脑版提醒了没」。
   *
   * 这里只播「这张单第一次进入退货/取消状态」，同一张单只响一次；
   * 平台在「顾客申请退货 → 骑手已送达 → 订单取消」之间来回跳也不会连响。
   */
  notifyStatus(s, list) {
    const changes = list || [];
    if (!changes.length) return;
    const platformName = S.PLATFORMS[RT.platformKey(s)] ? S.PLATFORMS[RT.platformKey(s)].label : (s.platform || '');
    const who = platformName + ' ' + s.name;
    for (const ch of changes) {
      const to = String(ch && ch.to || '');
      const from = String(ch && ch.from || '');
      if (!to || to === from) continue;
      if (!L.REFUND_RE.test(to)) continue;
      const o = ch.order || {};
      if (!this.ledger.canSpeakRefund(o)) continue;
      /* 太老的单不播（重新抓 7 天会把历史退款状态再走一遍） */
      const ts = Number(o.ts || 0) || 0;
      if (ts && Date.now() - ts > 3 * 86400000) continue;
      this.ledger.markSpokenRefund(o);
      const seq = Number(o.dayseq || o.seq) || 0;
      const cust = String(o.customer || '顾客');
      const spoken = '退货提醒，' + platformName + '，' + s.name + '，'
        + (seq ? seq + '号单' : '') + cust + '，' + to;
      this.notify('退货提醒 · ' + who, (seq ? seq + '# ' : '') + cust + ' · ' + to,
        { kind: 'refund', accountId: s.id, spokenText: spoken });
    }
  }

  /**
   * 订单扫描：每 4 秒把每个店「页面刚轮询到的订单」读一遍并立即弹窗。
   * 这是「新单提醒及时」的关键：不再等 7 个店轮完一圈（旧版 4 分钟），
   * 而是各店页面自己轮询，我们只做 4 秒一次的读取。
   */
  async sweepOrders() {
    /* 全量补抓/手动重抓期间让出采集窗口：
       以前这条线每4秒照常读缓存、还会在长期无响应时 reload，
       正好和补抓的点日历/翻页撞在同一个窗口上，两边都拿不到完整数据。 */
    if (this.busy) return;
    if (this.sweeping || !this.accounts.length) return;
    this.sweeping = true;
    try {
      try { this.reclaimMemory(); } catch (e) {}
      const now = Date.now();
      for (const s of this.accounts) {
        if (RT.platformKey(s) !== 'meituan') continue;
        if ((this.pauseUntil.get(s.id) || 0) > now) continue;
        const slot = this.slots.get(s.id);
        if (!slot || !slot.orderWin || slot.orderWin.isDestroyed()) continue;
        const since = Math.max((this.lastSweepAt.get(s.id) || 0) - 2000, now - ORDER_CACHE_MS);
        let got = [];
        try { got = this.ordersFromCache(s, slot, since); } catch (e) { got = []; }
        // 长连接推送：有就更快，没有也不影响
        try { got = got.concat(this.ordersFromWs(s, slot, since)); } catch (e) {}
        this.lastSweepAt.set(s.id, now);
        this._beat();   // 订单扫描这条线也在跑，不能只靠 tick 记心跳
        /* 【v3.1.3】不指望页面自己刷新：内部有 12 秒节流 + warming 保护，这里只是发个信号 */
        this.probeNewOrders(s, slot).catch(() => {});
        /* 保活刷新（两条触发线，任一命中即刷）：
           ① 页面超过 ORDER_IDLE_MS 没有订单接口响应 —— 轮询真死了；
              必须用 lastOrderRespAt（有响应就更新）而非 lastSweepHit（读到单才更新），
              否则长期无单的店永远差一口气、永远刷不了。
           ② 兜底：距上次强制刷新超过 FORCE_RELOAD_MS（15 分钟）无条件刷一次。
              美团订单页是 SPA，interval 假活（响应不断但列表不更新）时会一直读旧状态，
              只有整页 reload 才能重新拉「今日」列表 —— 2026-12-05 一店漏单就是这么来的。
           两条都在 warming 保护下执行，且只在非补抓期间（this.busy 已在函数开头挡掉）。 */
        const respAt = this.lastOrderRespAt.get(s.id) || this.lastSweepHit.get(s.id) || now;
        const forceAt = this.lastForceReload.get(s.id) || now;
        const dead = now - respAt > ORDER_IDLE_MS;
        const forced = now - forceAt > FORCE_RELOAD_MS;
        if ((dead || forced) && !this.warming.has(s.id)) {
          this.warming.add(s.id);
          this.diag(s, 'order-win:', dead ? '长时间无响应' : '定时兜底', 'reload');
          try { slot.orderWin.webContents.reloadIgnoringCache(); } catch (e) {}
          this.lastForceReload.set(s.id, now);
          this.lastOrderRespAt.set(s.id, now);
          this.lastSweepAt.delete(s.id);
          setTimeout(() => this.warming.delete(s.id), 25000);
        }
        if (!got.length) continue;
        let changes = { newOrders: [], newMessages: [] };
        try { changes = this.ledger.ingest({ orders: got, messages: [] }, { mark: true }); } catch (e) {}
        if (changes.newOrders.length) {
          this.notifyOrders(s, changes.newOrders);
          this.send('ledger', this.ledger.summary());
          this.diag(s, 'sweep 新单:', changes.newOrders.length, '共读到:', got.length);
          /* 订单扫描读到的新单：交给自动拣货（美团，3 分钟后代点） */
          this.registerPick(s, changes.newOrders);
        }
        if (changes.statusChanges && changes.statusChanges.length) this.notifyStatus(s, changes.statusChanges);
        if (!this.sweepSeen.has(s.id)) {
          this.sweepSeen.add(s.id);
          this.diag(s, 'sweep 首次读到', got.length, '单', got[0] ? '(' + got[0].orderNo + ' 商品' + (got[0].items || []).length + '项)' : '');
        }
      }
    } finally { this.sweeping = false; }
  }

  /**
   * 预热订单窗口：一次只建一个，建好就靠页面自己轮询。
   * 全部建好之后这函数什么也不做（稳态下零成本）。
   */
  warmOrderWins() {
    if (this.busy) return;   // 补抓期间不重建/刷新同一个订单窗口
    /* 只给「近 7 天真的出过单」的店常驻订单窗口。
       本机可用内存常常只有几百 MB，7 个店 × 2 个窗口能吃掉 3GB ——
       不开单的店常驻没有收益，交给 tick 轮转即可。 */
    const hot = new Set();
    try {
      for (const o of this.ledger.listRecentOrders(7)) {
        if (o && o.storeId) hot.add(String(o.storeId));
      }
    } catch (e) {}
    let list = this.accounts.filter((s) => RT.platformKey(s) === 'meituan' && hot.has(String(s.id)));
    if (!list.length) list = this.accounts.filter((s) => RT.platformKey(s) === 'meituan').slice(0, 2);
    if (!list.length) return;
    for (let i = 0; i < list.length; i++) {
      const s = list[(this.warmCursor + i) % list.length];
      const slot = this.slots.get(s.id);
      if (slot && slot.orderWin && !slot.orderWin.isDestroyed()) continue;
      this.warmCursor = (this.warmCursor + i + 1) % list.length;
      const st = this.ensureSlot(s);
      if (this.warming.has(s.id)) return;
      this.warming.add(s.id);
      this.lastSweepHit.set(s.id, Date.now());
      this.diag(s, 'order-win: 预热开始');
      this.ensureOrderPage(s, st, false)
        .then((ok) => {
          this.diag(s, 'order-win: 预热', ok ? 'ok' : 'fail');
          this.lastSweepHit.set(s.id, Date.now());
          /* 预热期间扫描游标已经往前走过了，这里清掉，让下一次扫描把
             页面刚加载时那批响应完整读一遍 —— 否则「刚建好窗口的第一单」会被跳过。 */
          this.lastSweepAt.delete(s.id);
        })
        .catch((e) => this.diag(s, 'order-win: 预热异常', String(e && e.message || e)))
        .finally(() => this.warming.delete(s.id));
      return;
    }
  }

  /* ---------------- 美团新单主动通道（v3.1.3） ----------------
     为什么要有这条：美团订单页的 interval 接口只回「有多少新单」的计数，
     页面拿到计数后并不一定重拉列表 —— 实测 2026-12-14 18:57:58 那单，
     页面 DOM 到 19:09 还是「共 1 单」，接口直拉今日却是 2 单。
     我们过去全靠「读页面自己发过的响应」，页面不动就永远读不到，只能等整页 reload，
     于是有了「平台播报响了、我们的弹窗七八分钟甚至十几分钟后才来」。
     现在两条腿走路：12 秒探一次信号（约 1KB），有信号立刻直拉今日列表（约 32KB）；
     另有 2 分钟无条件兜底直拉，防止信号字段被平台改掉。 */
  async mtFetch(s, slot, which) {
    const w = slot && slot.orderWin;
    if (!w || w.isDestroyed()) return null;
    if (this.warming.has(s.id)) return null;       // 页面正在起壳/刷新，别抢同一个窗口
    const wc = w.webContents;
    if (!wc || wc.isDestroyed()) return null;
    try { if (wc.isLoading()) return null; } catch (e) { return null; }
    let out = null;
    let tm = null;
    try {
      out = await Promise.race([
        wc.executeJavaScript(which === 'probe' ? MT_PROBE_JS : MT_TODAY_JS, true),
        new Promise((r) => { tm = setTimeout(() => r(null), 8000); }),
      ]);
    } catch (e) { out = null; }
    if (tm) clearTimeout(tm);
    if (typeof out !== 'string' || !out) return null;
    try { return JSON.parse(out); } catch (e) { return null; }
  }

  async probeNewOrders(s, slot) {
    if (RT.platformKey(s) !== 'meituan') return;
    if ((this.pauseUntil.get(s.id) || 0) > Date.now()) return;
    if (this.verifyAt.get(s.id)) return;   // v3.1.8：验证页未解除前连探针也不发
    const now = Date.now();
    if (now - (this.lastProbeAt.get(s.id) || 0) < MT_PROBE_MS) return;
    this.lastProbeAt.set(s.id, now);               // 先占位：同一店不会并发探测两次

    const sig = await this.mtFetch(s, slot, 'probe');
    if (!sig || sig.err) return;
    this.lastProbeOk.set(s.id, now);   // 探针确认健康：0 单店不用再每 10 分钟整页刷新
    if (!this.probeSeen.has(s.id)) {
      this.probeSeen.add(s.id);
      this.diag(s, 'probe 就绪', 'poi=' + (sig.poi || '?'), 'n=' + (sig.n || 0), 'cnt=' + (sig.cnt || 0));
    }
    const hot = (Number(sig.n) || 0) > 0 || (Number(sig.cnt) || 0) > 0;
    const stale = now - (this.lastPullAt.get(s.id) || 0) > MT_PULL_FALLBACK_MS;
    if (!hot && !stale) return;
    /* 有信号也不能每 12 秒探针都拉一次（持续挂着未处理单时）；最短 30 秒一次 */
    if (hot && !stale && now - (this.lastPullAt.get(s.id) || 0) < MT_PULL_MIN_GAP) return;
    this.lastPullAt.set(s.id, now);

    const r = await this.mtFetch(s, slot, 'today');
    if (!r || !r.ok || !r.body) return;
    let json = null;
    try { json = JSON.parse(r.body); } catch (e) { return; }
    let got = [];
    try { got = MT.parseOrders(json, s); } catch (e) { got = []; }
    if (!got.length) { try { got = MT.parseAnyOrders(json, s); } catch (e) { got = []; } }
    if (!got.length) return;

    /* 这条响应不经过页面，net 缓存里没有它；不补时间戳的话，
       保活逻辑会以为「页面 5 分钟没发订单请求」而去整页 reload，跟主动通道打架。 */
    this.lastOrderRespAt.set(s.id, Date.now());
    this.lastSweepHit.set(s.id, Date.now());

    let changes = { newOrders: [], newMessages: [] };
    try { changes = this.ledger.ingest({ orders: got, messages: [] }, { mark: true }); } catch (e) {}
    if (hot) this.diag(s, 'probe 信号', 'n=' + (sig.n || 0), 'cnt=' + (sig.cnt || 0), '读到', got.length);
    if (changes.newOrders && changes.newOrders.length) {
      this.notifyOrders(s, changes.newOrders);
      this.send('ledger', this.ledger.summary());
      this.diag(s, 'probe 新单:', changes.newOrders.length, '共读到:', got.length);
      /* 主动通道直拉到的也是实时新单：同样交给自动拣货（美团） */
      this.registerPick(s, changes.newOrders);
    }
    if (changes.statusChanges && changes.statusChanges.length) this.notifyStatus(s, changes.statusChanges);
  }

  async collectOrders(s, slot, quick) {
    const pk = RT.platformKey(s);
    if (pk === 'eleme') return this.collectElemeOrders(s, slot, quick);
    if (pk !== 'meituan') return [];
    /* 快采：先读页面自己轮询过的响应，有就直接用（旧版这里要 reload 整页 20 秒，7 个店轮一圈 4 分钟）。 */
    let quickCacheMiss = false;
    if (quick) {
      const cached = this.ordersFromCache(s, slot, Date.now() - ORDER_CACHE_MS);
      if (cached.length) { this.diag(s, 'orders:', cached.length, 'cache'); return cached; }
      quickCacheMiss = true;
    }
    if (this.warming.has(s.id)) return [];      // 另一条线正在起壳，别抢同一个窗口
    /* 快采缓存空 + 距上次整页刷新超过 10 分钟 → 这次走真刷新：
       ensureOrderPage 的探针只认「页面有日期框」，SPA 僵住时照样通过，不刷新就永远读旧状态。
       与 sweepOrders 的 15 分钟兜底错开，两条线都能救，且不会同时刷同一个窗口
       （warming 标志 + 两者都在非 busy 期间串行）。 */
    /* 【v3.1.8】0 单店缓存永远为空 → 旧逻辑每 10 分钟整页 reload 一次（二店/三店/四店
       一天各 144 次整页加载），是对美团最大的人工特征。现在只有「主动探针也失联超过 5 分钟」
       才走整页刷新；探针健康时缓存空只是今天没单，不刷。 */
    const probeHealthy = Date.now() - (this.lastProbeOk.get(s.id) || 0) < 5 * 60 * 1000;
    const force = quickCacheMiss && !probeHealthy
      && (Date.now() - (this.lastForceReload.get(s.id) || 0) > 10 * 60 * 1000);
    if (force) this.diag(s, '快采缓存空，尝试整页刷新');
    const ok = await this.ensureOrderPage(s, slot, force);
    if (force) this.lastForceReload.set(s.id, Date.now());
    if (!ok) { this.diag(s, '订单页未就绪'); return []; }
    const wc = slot.orderWin.webContents;
    const f = this.orderFrame(wc);
    if (!f) return [];

    const fullDue = !this.fullAt.get(s.id);      // 只有从没全量过的店才跑历史
    const t0 = Date.now();
    let raw = null;

    if (!quick && fullDue) {
      // 近 7 天：页面日历一次只让选 7 天，所以按 7 天一段拆窗口（见 collectMonth）
      const month = await this.collectMonth(s, wc, f);
      if (month.length) {
        /* 盖章统一放在 collectOne 出口：抓到 0 单也要盖，否则会永远重抓。 */
        this.diag(s, 'month-orders:', month.length);
        return month;
      }
      raw = net.latest(wc, /order\/list\/page\/history/, t0 - 15 * 60 * 1000);
    } else {
      // 缓存空：等页面自己发一次请求（最多 4.5 秒），仍然不整页 reload
      const fresh = await this.waitResp(wc, /order\/list\/(page\/history|interval)/, t0, quick ? 4500 : 1200);
      raw = fresh || net.latest(wc, /order\/list\/(page\/history|interval)/, t0 - 15 * 60 * 1000);
    }

    // 调试开关：WB_DUMP=1 时把接口返回的第一条订单原样存盘，用于核对字段名
    if (raw && process.env.WB_DUMP) {
      try {
        const list = (((raw.json || {}).data || {}).orderList) || [];
        if (list.length) {
          const fsx = require('node:fs');
          fsx.writeFileSync(RT.writable('order-sample.json'), JSON.stringify(list[0], null, 1), 'utf8');
          this.diag(s, 'dump order-sample.json bytes:', JSON.stringify(list[0]).length);
        }
      } catch (e) {}
    }
    /* 合并最近 15 分钟内所有命中的响应 + 按单号去重：
       分页加载会发多次请求，只读最后一条会把前面几页丢掉。 */
    let orders = this.ordersFromCache(s, slot, t0 - 15 * 60 * 1000);
    // 接口没拿到就退回 DOM 解析（老逻辑），并记录诊断
    if (!orders.length) {
      const st = await this.json(f, MT.ORDER_STATE, 4000) || {};
      /* 只存「页面明明显示有单、我们却一条都解析不出」的那种响应。
         今日 0 单时存样本没有意义，还会把真正有用的样本覆盖掉。 */
      if (Number(st.total) > 0) {
        try {
          const dump = net.latest(wc, /order\/list\/(page|interval)/, t0 - 30 * 60 * 1000);
          if (dump) {
            const safe = String(s.name || s.id).replace(/[\\/:*?"<>|]/g, '_');
            require('node:fs').writeFileSync(RT.writable('order-zero-' + safe + '.json'),
              JSON.stringify({ at: Date.now(), account: s.name, url: dump.url, post: dump.post, body: String(dump.body).slice(0, 400000) }, null, 1), 'utf8');
            this.diag(s, 'orders-zero: 页面有', st.total, '单但解析 0，样本已存');
          }
        } catch (e) {}
      }
      const txt = await this.readPageText(wc);
      if (txt) {
        try { orders = P.parseOrders(txt, s, txt); } catch (e) {}
      }
      this.diag(s, 'orders:', orders.length, 'api:', raw ? 'yes' : 'no', 'state:', JSON.stringify(st));
    } else {
      this.diag(s, 'orders:', orders.length, 'api:yes');
    }
    return orders;
  }

  async readPageText(wc) {
    let out = '';
    for (const f of this.frames(wc)) {
      const r = await this.js(f, P.FRAME_SCRIPT, 5000);
      if (!r) continue;
      try {
        const m = JSON.parse(r);
        if (m.text) out += (out ? '\n' : '') + m.text;
        if (m.chatText) out += '\n' + m.chatText;
      } catch (e) {}
    }
    return out;
  }

  /* ---------------- 美团：消息 ---------------- */

  async ensureMsgPage(s, slot) {
    const url = S.urlOf(s, 'msg');
    if (!url) return false;
    let w = slot.msgWin;
    let fresh = false;
    if (!w || w.isDestroyed()) {
      w = this.makeCollectWin(s, url);
      slot.msgWin = w;
      slot.msgAt = Date.now();
      fresh = true;
      await sleep(1200);
    }
    const wc = w.webContents;
    // 就绪判断只看「全部接待」这个 tab 在不在 —— 默认停在「正在接待」时列表本来就是空的，
    // 用会话行数判断会永远不就绪（旧版消息恒 0 的一半原因就在这）。
    const ready = async () => {
      const tab = await this.json(wc.mainFrame, MT.IM_TAB_POS('全部接待'), 4000);
      return Boolean(tab && !tab.err && tab.x > 0);
    };
    for (let i = 0; i < (fresh ? 20 : 8); i++) {
      await sleep(1000);
      if (await ready()) return true;
    }
    // 还不行就重新加载一次（首次进 IM 常要等鉴权 token）
    if (Date.now() - (slot.msgAt || 0) > 15000) {
      await wc.loadURL(url).catch(() => {});
      slot.msgAt = Date.now();
      for (let i = 0; i < 20; i++) {
        await sleep(1000);
        if (await ready()) return true;
      }
    }
    return false;
  }

  /**
   * 列表摘要的方向兜底。
   *
   * 摘要只是「最后一句」的复印件，没有左右位置可用；但有些话只可能是商家自己发的
   * （自动回复模板、门店介绍、地址电话）。这类直接判「我」，免得列表里出现
   * 「客：请勿骚扰」「客：示例生活馆专业8年老店…」这种一眼假的标签。
   * 认不出来的**一律留 false**（当顾客），宁可多报也不漏报。
   */
  previewMine(text) {
    const t = String(text || '');
    if (!t) return false;
    if (/请勿骚扰|欢迎选购|专业\s*\d+\s*年老店|老店/.test(t)) return true;
    if (/隐私发货|骑手|夜间（?\s*23|夜间\s*23/.test(t)) return true;
    if (/稍等，我看一下|没有更大的了|这个赔|我这边帮您|给您备注/.test(t)) return true;
    if (/客服\s*1[3-9]\d{9}|电话联系/.test(t)) return true;
    return false;
  }

  /**
   * 把消息时间统一成「MM-DD HH:mm:ss」。
   *
   * 为什么要统一：同一轮里最早那条气泡的时间提示只有「11:58」，下一轮它变成
   * 「12-02 11:58:51」，而去重键是拿 timeText 拼的 —— 于是同一条消息入库两次，
   * 列表里一条标「客」一条标「我」，看着就是「很多标错」。
   * 有了 ts 就按 ts 生成固定格式，键才稳定，方向才能被更正到同一行上。
   */
  stampText(ts) {
    if (!ts) return '';
    const d = new Date(ts);
    const p2 = (n) => String(n).padStart(2, '0');
    return p2(d.getMonth() + 1) + '-' + p2(d.getDate()) + ' '
      + p2(d.getHours()) + ':' + p2(d.getMinutes()) + ':' + p2(d.getSeconds());
  }

  async collectMsgs(s, slot, quick) {
    if (RT.platformKey(s) !== 'meituan') return [];
    const ok = await this.ensureMsgPage(s, slot);
    if (!ok) { this.diag(s, '消息页未就绪'); return []; }
    const wc = slot.msgWin.webContents;

    // 1) 「全部接待」才有全量会话（默认「正在接待」经常是空的 —— 旧版消息为 0 的根因）
    //    快采轮不重复点 tab、也不深读会话，只读会话列表预览（新消息一眼可见，耗时 <1 秒）。
    let switched = false;
    if (!quick) {
      const tab = await this.json(wc.mainFrame, MT.IM_TAB_POS('全部接待'), 5000);
      if (tab && !tab.err) {
        const r = await this.js(wc.mainFrame, MT.IM_CLICK_TAB('全部接待'), 5000);
        switched = r === 'ok';
        if (!switched) await this.clickAt(wc, tab.x, tab.y);   // 兜底：JS 点不中再用坐标
        await sleep(4500);
      }
      if (switched) { this.lastImTab.set(s.id, Date.now()); this.diag(s, 'im-tab:全部接待'); }
    }

    // 2) 读会话列表：每行 = 顾客 + 标签 + 日期 + 最后一句
    let rows = await this.json(wc.mainFrame, MT.IM_CONV_ROWS, 6000) || [];

    /* 【v2.9.10】快采轮以前不切 tab，如果页面正好停在空的「正在接待」上，
       每轮读到的会话就是 0 条 —— 采集看着在跑、消息永远不更新，
       而且因为 0 条会话，连「这条是谁发的」都没机会判。
       现在：读到 0 条就补切一次「全部接待」再读一次（只多花一次点击）。 */
    if (!rows.length && Date.now() - (this.lastImTab.get(s.id) || 0) >= IM_TAB_MIN_GAP) {
      /* v3.1.8：3 分钟内只补切一次（手机版会话刷新 3 分钟一拍）。
         旧版每次快采行数为空就点一次，4 个店 × 每分钟 = 高频点击 + 高频 dialog/all/query。 */
      const tab = await this.json(wc.mainFrame, MT.IM_TAB_POS('全部接待'), 5000);
      if (tab && !tab.err) {
        let ok = (await this.js(wc.mainFrame, MT.IM_CLICK_TAB('全部接待'), 5000)) === 'ok';
        if (!ok) { await this.clickAt(wc, tab.x, tab.y); ok = true; }
        this.lastImTab.set(s.id, Date.now());
        await sleep(4500);
        rows = await this.json(wc.mainFrame, MT.IM_CONV_ROWS, 6000) || [];
        this.diag(s, 'im-tab:补切全部接待', rows.length);
      }
    }
    const convs = [];
    for (const r of rows) {
      const c = MT.parseConvRow(r.t);
      if (!c) continue;
      // 列表顺序=最近在前；同一顾客去重
      if (convs.some((x) => x.from === c.from)) continue;
      convs.push({ ...c, i: r.i, x: r.x, y: r.y });
    }

    const msgs = [];

    /* 3) 逐个会话点进去读最近 5 条。
       旧版只点前 2 个，其余 24 个顾客只有列表里那一句预览——用户看到的「消息就那么点」就是这个原因。
       现在首轮把全部会话读一遍；之后每轮只读「最后一句或时间变了」的会话，靠 slot.convSeen 记住签名，
       避免每 20 秒重复点 26 次把页面点崩。 */
    const seen = slot.convSeen || (slot.convSeen = new Map());
    /* 【v2.9.9】快采原来一点会话都不点，只读列表摘要 —— 于是「这条是顾客说的
       还是我们自己回的」永远不知道，桌面版消息只能全标「客」。
       现在：快采也只点「摘要变了」的那几个会话（最多 3 个），既补上方向，
       又不会像全量轮那样一次点八个。没变的会话靠 convSeen 直接跳过。 */
    const MAX_DEEP = quick ? 5 : 8;
    let deep = 0;
    let skipped = 0;
    const deepOk = new Set();
    for (const c of convs) {
      if (deep >= MAX_DEEP) break;
      const sig = String(c.preview || '').slice(0, 40) + '|' + String(c.timeText || '');
      if (seen.get(c.from) === sig) { skipped++; continue; }
      try {
        // 优先按元素点（不受窗口焦点影响），点不中再退回坐标点击
        // 按顾客名点（列表会重排，index 不可靠）；点不中再退回 index / 坐标
        let clicked = (await this.js(wc.mainFrame, MT.IM_CLICK_CONV(c.from), 4000)) === 'ok';
        if (!clicked && c.i != null) clicked = (await this.js(wc.mainFrame, MT.IM_CLICK_ROW(c.i), 4000)) === 'ok';
        if (!clicked) await this.clickAt(wc, c.x, c.y);
        await sleep(2200);
        /* 点开会话后消息区是「无限滚动」的，DOM 里只留可视范围那十几条。
           所以：先读当前一屏 → 滚到顶触发加载更早的 → 再读，直到翻过 7 天线
           或者滚动高度不再增长为止。每条气泡带自己的时间提示（11-27 21:51:43）。
           【v3.10 修正】时间解析不出来（ts=0）时不再「当新消息照收」：
           旧版就是这里放行，一路滚到会话最早，7、8、9 月的老消息全进了 7 天列表。 */
        const cutoff = Date.now() - MSG_DAYS * 86400000;
        const convTs = MT.tipTs(c.timeText);   // 会话列表行上的日期，气泡没时间时兜底
        const bag = new Map();
        let lastH = -1;
        let unknown = 0;                        // 本会话有多少条根本读不出时间
        for (let round = 0; round < 12; round++) {
          const lines = await this.json(wc.mainFrame, MT.IM_CHAT_LINES, 9000) || [];
          let oldest = Infinity;
          /* 时间继承：聊天窗里只有「跨了几分钟」才插一行时间提示，中间那几条气泡
             根本没有自己的时间。旧版把没有时间的气泡统一按「会话列表行的时间」算，
             而列表时间随最新一句一直在变 —— 同一批气泡这一轮记 14:29、下一轮记 16:38，
             去重键里带着时间，于是同一句话被入库两次、还响两次。
             现在改成：没时间的沿用上一条已解析出来的时间，并打上 tsGuess 标记，
             台账看到这个标记就只合并、不当成「顾客隔了很久又说了一遍」。 */
          let carryTs = 0;
          for (const ln of lines) {
            const t = String(ln.t || '').trim();
            if (!t) continue;
            let guessed = false;
            let ts = MT.tipTs(ln.tip);
            if (ts) carryTs = ts;
            else if (carryTs) { ts = carryTs; guessed = true; }
            else if (convTs) { ts = convTs; guessed = true; }   // 整屏都没有时间才退到列表时间
            if (ts && ts < oldest) oldest = ts;
            if (ts && ts < cutoff) continue;    // 早于 7 天的不要
            if (!ts) {
              /* 读不出时间的：快采（列表预览）照收，补历史轮一律丢 ——
                 否则「不知道哪天的」会被当成今天的新消息，永远排在最前。 */
              unknown++;
              if (!quick) continue;
            }
            const key = t + '|' + (ln.tip || (guessed ? ts : ''));
            if (!bag.has(key)) bag.set(key, { t, ts, tsGuess: guessed, tip: ln.tip || '', side: ln.side, av: ln.av });
          }
          if (oldest < cutoff) break;                     // 已经翻过 7 天线，停
          /* 一条时间都读不出来时，最多再滚 1 轮就收手：
             继续滚只会把会话里全部历史搬进来（就是「抓到 7 月消息」的现场）。 */
          if (oldest === Infinity && round >= 1) break;
          const info = await this.json(wc.mainFrame, MT.IM_CHAT_INFO, 5000);
          if (!info) break;
          if (info.sh === lastH) break;                   // 高度不再增长 = 没有更早的了
          lastH = info.sh;
          await this.js(wc.mainFrame, MT.IM_SCROLL_UP, 5000);
          await sleep(1800);
        }
        if (unknown) this.diag(s, 'msgs-unknown-time', c.from, unknown);
        const picked = [...bag.values()].sort((a, b) => (a.ts || 0) - (b.ts || 0));
        for (const p of picked) {
          /* 方向：优先用「头像在左还是在右」（结构信号，改版也稳），
             头像判不出再用气泡左右留白。两者都有且不一致时记一条诊断，
             以后用户再说「标错了」，日志里能直接看到是哪条判据在打架。 */
          const avSide = Number(p.av);
          const geo = Number(p.side);
          const side = (avSide === 0 || avSide === 1) ? avSide : geo;
          if ((avSide === 0 || avSide === 1) && (geo === 0 || geo === 1) && avSide !== geo) {
            this.diag(s, 'side-mismatch', c.from, String(p.t).slice(0, 12), 'av=' + avSide, 'geo=' + geo);
          }
          msgs.push({
            storeId: s.id, storeName: s.name, platform: '美团',
            from: c.from, user: c.from,
            /* v2.9.8：桌面版这里原来写死 false，于是**每条都当顾客消息**，
               通知也会为我方自动回复响 —— 用户说的「很多标错」就是这个。
               现在用页面里 wmSide 判出来的方向，判不出才退回 false（宁可当顾客）。 */
            mine: side === 1,
            content: p.t, preview: p.t,
            timeText: this.stampText(p.ts) || String(p.tip || c.timeText || ''),
            ts: p.ts || 0,
            tsGuess: p.tsGuess === true,
            firstSeen: p.ts || Date.now(),
            inConv: true,
            raw: (c.from + ' ' + p.t).slice(0, 200),
          });
        }
        seen.set(c.from, sig);
        deep++;
        if (picked.length) deepOk.add(c.from);
        this.diag(s, 'deep', c.from, 'picked:', picked.length, 'total:', msgs.length);
        await sleep(400);
      } catch (e) {}
    }

    /* 4) 列表预览兜底：只给「从没深读成功过」的会话补一条。
       会话列表里的「门店新客」这类是平台标签文案，不是顾客说的话，深读到了就绝不再混进来。 */
    for (const c of convs) {
      if (deepOk.has(c.from) || seen.has(c.from)) continue;
      const pv = String(c.preview || '').trim();
      if (!pv) continue;
      /* 列表预览也要带时间：会话列表是「按最后一句倒序」，里面躺着几个月没说话的顾客。
         只给 firstSeen 的话，一条 10 月的预览会顶到「今天」的位置上。 */
      const cts = MT.tipTs(c.timeText);
      if (cts && cts < Date.now() - MSG_DAYS * 86400000) continue;
      msgs.push({
        storeId: s.id, storeName: s.name, platform: '美团',
        from: c.from, user: c.from,
        content: pv, preview: pv,
        mine: this.previewMine(pv),
        timeText: c.timeText, tag: c.tag, listOnly: true,
        ts: cts || 0,
        firstSeen: cts || Date.now(),
        raw: [c.from, c.tag, c.timeText, pv].filter(Boolean).join(' ').slice(0, 200),
      });
    }
    this.lastConvCount = convs.length;
    this.diag(s, 'rows:', rows.length, 'convs:', convs.length, 'msgs:', msgs.length, 'deep:', deep, 'skip:', skipped);
    return msgs;
  }

  /* ---------------- 淘宝闪购：消息（IM 浮层） ---------------- */

  /** 打开 IM 浮层并拿到 im.ele.me 子帧；已打开就直接复用（浮层是常驻的，别反复开） */
  async ensureElemeIm(s, slot) {
    const home = S.urlOf(s, 'home');
    if (!home) return null;
    let w = slot.msgWin;
    if (!w || w.isDestroyed()) {
      w = this.makeCollectWin(s, home);
      slot.msgWin = w;
      slot.msgAt = Date.now();
      await sleep(1500);
    }
    const wc = w.webContents;

    // 首页壳起好（lib.mtop 挂上说明页面活着）
    let ready = false;
    for (let i = 0; i < 8; i++) {
      const r = await this.json(wc.mainFrame, ELEME.READY_JS, 4000);
      if (r && r.ready) { ready = true; break; }
      await sleep(1500);
    }
    if (!ready) {
      await wc.loadURL(home).catch(() => {});
      for (let i = 0; i < 14; i++) {
        await sleep(1500);
        const r = await this.json(wc.mainFrame, ELEME.READY_JS, 4000);
        if (r && r.ready) { ready = true; break; }
      }
    }
    if (!ready) { this.diag(s, 'eleme-im: 首页未就绪'); return null; }

    // 浮层是否已经开着（用 section class 判断，见 ELEME.IM_STATE_JS 的注释）
    const st = await this.json(wc.mainFrame, ELEME.IM_STATE_JS, 4000);
    if (!st || !st.open) {
      /* lib.mtop 挂上只代表脚本加载完，首页的 React 树还要再挂几秒。
         按钮没出来就派发事件等于点空（实测 3 秒时点不动、9 秒时才行）。
         注意：只有「面板没开」时才需要等按钮 —— 面板开着的时候那个悬浮按钮会变样，
         再等它就会白等十几秒。 */
      for (let i = 0; i < 14; i++) {
        const has = await this.json(wc.mainFrame, ELEME.IM_BTN_JS, 3000);
        if (has && has.b) break;
        await sleep(1000);
      }
      const r = await this.js(wc.mainFrame, ELEME.IM_OPEN_JS, 5000);
      this.diag(s, 'eleme-im: 打开', String(r));
      if (r !== 'opened' && r !== 'already') return null;
      /* 面板是懒创建的：点了以后先出现一个 1×1 的拖动控制框，再展开成整块。
         按 section class 轮询，等它真的从 visually_hidden 里出来。 */
      for (let i = 0; i < 16; i++) {
        await sleep(1000);
        const s2 = await this.json(wc.mainFrame, ELEME.IM_STATE_JS, 3000);
        if (s2 && s2.open) break;
      }
    }

    const frame = this.frames(wc).find((f) => /im\.ele\.me/.test(String(f.url || '')));
    if (!frame) { this.diag(s, 'eleme-im: 没有 im 子帧'); return null; }
    return { wc, frame };
  }

  async collectElemeMsgs(s, slot, quick) {
    const im = await this.ensureElemeIm(s, slot);
    if (!im) return [];
    const { frame } = im;

    // 1) 切「全部」→ 展开历史会话（默认的「需回复」常年是空的）
    const all = await this.js(frame, ELEME.IM_ALL_JS, 5000);
    if (all === 'ok') {
      /* 切 tab 后列表要重渲染，历史按钮不是立刻出现：实测 3~15 秒都有可能，
         时间不够就会读到「会话 0 条」的假空。这里给足 18 秒，出现就立刻走。 */
      for (let i = 0; i < 20; i++) {
        await sleep(900);
        const p = await this.json(frame, ELEME.IM_PANEL_JS, 3000);
        if (p && (p.btn || p.convs > 0)) break;
      }
    }
    let hist = 'skip';
    for (let attempt = 0; attempt < 2; attempt++) {
      const p = await this.json(frame, ELEME.IM_PANEL_JS, 3000);
      if (p && p.btn && String(p.txt || '').indexOf('收起') < 0) {
        hist = await this.js(frame, ELEME.IM_HIST_JS, 5000);
        if (hist === 'ok') { await sleep(4500); break; }
      } else { hist = p && p.convs > 0 ? 'already' : 'no-btn'; break; }
    }
    this.diag(s, 'eleme-im: tab', String(all), 'hist', String(hist));

    // 2) 会话列表
    const rows = await this.json(frame, ELEME.IM_CONVS_JS, 8000) || [];
    const now = Date.now();
    const cutoff = now - MSG_DAYS * 86400000;
    const convs = [];
    for (const r of rows) {
      const ts = ELEME.parseDay(r.date, now);
      if (!r.name) continue;
      // 列表按最近在前，遇到超过回溯期的就停（群会话没日期，留在末尾单独判断）
      if (ts && ts < cutoff) continue;
      convs.push({ ...r, ts });
    }
    this.diag(s, 'eleme-im: 会话', convs.length, '/', rows.length);

    /* 快采：只读会话列表摘要，不点会话、不深翻历史。
       新消息的摘要一变就会入账并提醒；深读留给手动「抓取30天」和每 10 分钟一次的全量轮。 */
    if (quick) {
      const quickMsgs = [];
      for (const c of convs) {
        const pv = String(c.preview || '').trim();
        if (!pv) continue;
        quickMsgs.push({
          storeId: s.id, storeName: s.name, platform: '淘宝闪购',
          from: c.name, user: c.name, content: pv, preview: pv,
          mine: this.previewMine(pv),
          timeText: c.date, tag: c.tag, listOnly: true, ts: c.ts || 0,
          raw: [c.name, c.tag, c.date, pv].filter(Boolean).join(' ').slice(0, 200),
        });
      }
      this.diag(s, 'eleme-im: 快采摘要', quickMsgs.length);
      return quickMsgs;
    }

    // 3) 深读：首轮全读，之后只读有变化的（签名 = 日期 + 摘要）
    const seen = slot.convSeen || (slot.convSeen = new Map());
    const msgs = [];
    const MAX_DEEP = 20;
    let deep = 0;
    const deepOk = new Set();
    for (const c of convs) {
      if (deep >= MAX_DEEP) break;
      const key = 'eleme:' + (c.name || '');
      const sig = String(c.preview || '').slice(0, 40) + '|' + String(c.date || '');
      if (seen.get(key) === sig) continue;
      try {
        const picked = await this.js(frame, ELEME.IM_PICK_JS(c.id), 4000);
        if (picked !== 'ok') continue;
        await sleep(2200);

        const bag = new Map();
        let lastSh = -1;
        for (let round = 0; round < 6; round++) {
          const lines = await this.json(frame, ELEME.IM_MSGS_JS, 8000) || [];
          let oldest = Infinity;
          for (const ln of lines) {
            const ts = ELEME.parseMsgTime(ln.timeText, now);
            if (ts && ts < oldest) oldest = ts;
            if (!ts || ts < cutoff) continue;
            if (!ln.content) continue;
            const k = ln.id || (ln.content + '|' + ln.timeText);
            if (!bag.has(k)) bag.set(k, { ...ln, ts });
          }
          if (oldest < cutoff) break;
          const sc = await this.json(frame, ELEME.IM_SCROLL_JS, 4000);
          if (!sc || !sc.sh || sc.sh === lastSh) break;
          lastSh = sc.sh;
          await sleep(1600);
        }

        const items = [...bag.values()].sort((a, b) => (a.ts || 0) - (b.ts || 0));
        for (const it of items) {
          msgs.push({
            storeId: s.id, storeName: s.name, platform: '淘宝闪购',
            from: c.name, user: c.name,
            mine: it.side === 1 || it.side === 0 ? it.side === 1 : Boolean(it.mine),
            content: it.content, preview: it.content,
            timeText: this.stampText(it.ts) || String(it.timeText || ''),
            ts: it.ts || 0,
            firstSeen: it.ts || Date.now(),
            inConv: true,
            raw: [c.name, it.timeText, it.content].join(' ').slice(0, 200),
          });
        }
        seen.set(key, sig);
        deep++;
        if (items.length) deepOk.add(key);
        this.diag(s, 'eleme-im: deep', c.name, items.length);
      } catch (e) { this.diag(s, 'eleme-im: deep-err', String(e && e.message || e).slice(0, 80)); }
    }

    // 4) 只读过列表、没深读成功的会话，用摘要兜一条，至少不漏「有新消息」这件事
    for (const c of convs) {
      if (deepOk.has('eleme:' + c.name) || seen.has('eleme:' + c.name)) continue;
      const pv = String(c.preview || '').trim();
      if (!pv) continue;
      msgs.push({
        storeId: s.id, storeName: s.name, platform: '淘宝闪购',
        from: c.name, user: c.name,
        content: pv, preview: pv,
        mine: this.previewMine(pv),
        timeText: c.date, tag: c.tag, listOnly: true,
        ts: c.ts || 0,
        raw: [c.name, c.tag, c.date, pv].filter(Boolean).join(' ').slice(0, 200),
      });
    }
    this.diag(s, 'eleme-im: 消息', msgs.length, 'deep', deep);
    return msgs;
  }

  /* ---------------- 京东秒送：复用已登录窗口 ---------------- */

  /**
   * 京东是单会话风控：采集器另开窗口会被顶到登录页（实测 30 秒停在 login）。
   * 所以不 makeCollectWin，而是复用 app 里用户已经登录的那个窗口/视图。
   * 用 CDP 端口 9222 也能连到它，但这里直接在同一个 webContents 上执行脚本更稳。
   */
  jdLiveWins(s) {
    const part = this.partition(s);
    const out = [];
    for (const wc of webContents.getAllWebContents()) {
      if (!wc || wc.isDestroyed()) continue;
      try {
        let ok = false;
        try { ok = (wc.session === session.fromPartition(part)); } catch (e) { ok = false; }
        if (!ok) continue;
        const u = String(wc.getURL() || '');
        /* 验证页（cfe.m.jd.com/risk_handler）也算采集窗口：
           旧版只认 store.jddj.com，撞验证后窗口从列表消失 → 每轮重建 → 再撞验证的死循环。
           纳进来后 collectJdOrders 的前置检测才能看到它、设退避、静默停手。 */
        const verify = /risk_handler|cfe\.m\.jd\.com/.test(u);
        if (!verify && (!/store\.jddj\.com/.test(u) || /base\/login/.test(u))) continue;
        out.push(wc);
      } catch (e) {}
    }
    return out;
  }

  /**
   * 这个 webContents 是不是「用户看得到的界面」——采集绝不能在它上面导航。
   *
   * 京东的坑就出在这：jdLiveWins() 扫的是全进程同 partition 的所有京东页面，
   * 用户正在操作的那个窗口也在里面；一旦被 jdPickWin 选中，collectJdOrders 就会点
   * 「订单管理 → 订单查询」，于是用户正看的页面每 1~2 分钟被切走一次。
   *
   * 判定（任一条命中即视为用户界面，采集绕开）：
   *   ① 就是 frontView 的 webContents（WebContentsView 形态的前台视图）；
   *   ② 不属于任何 BrowserWindow（WebContentsView 拿不到 BrowserWindow）；
   *   ③ 所属窗口可见且不透明（采集窗固定 opacity=0）。
   * 拿不准就返回 true：宁可这一轮不采，也不打扰用户。
   */
  isUserVisible(wc) {
    try {
      if (!wc || wc.isDestroyed()) return true;
      if (this.frontView && !this.frontView.webContents.isDestroyed()
          && this.frontView.webContents === wc) return true;
      const w = BrowserWindow.fromWebContents(wc);
      if (!w) return true;
      if (w.__collectWin === true) return false;   // 明确标记过的采集窗，放心用
      if (w.isDestroyed() || !w.isVisible()) return false;
      let op = 1;
      try { op = w.getOpacity(); } catch (e) { op = 1; }
      return op > 0.05;
    } catch (e) { return true; }
  }

  /**
   * 京东不能依赖「用户恰好把京东窗口停在前面」。
   * 实测：切换到别的店铺时 show() 会 demote() 掉原来的 frontView（webContents.close），
   * 下一轮 jdLiveWins() 就一个窗口都没有 → 订单/消息都报「无已登录窗口」，哪怕登录态还在。
   * 这里为该账号常驻一个独立的采集窗口：同 partition，因此沿用已保存的登录 cookie；
   * 用户切换店铺不会销毁它。登录态真失效时只记诊断，不弹登录、不抢用户操作。
   */
  async ensureJdWin(s, slot) {
    /* 只用「用户看不见的」采集窗。用户前台那个京东页也在这个列表里，
       交给采集去点菜单就是「我正操作的页面被切走」。 */
    let wins = this.jdLiveWins(s).filter((wc) => !this.isUserVisible(wc));
    if (wins.length) return wins;
    let w = slot.jdWin;
    if (w && !w.isDestroyed()) {
      const u = String(w.webContents.getURL() || '');
      if (/store\.jddj\.com/.test(u)) {
        await sleep(1500);
        wins = this.jdLiveWins(s).filter((wc) => !this.isUserVisible(wc));
        if (wins.length) return wins;
      }
      try { net.detach(w.webContents); w.destroy(); } catch (e) {}
    }
    w = this.makeCollectWin(s, S.urlOf(s, 'home') || 'https://store.jddj.com/');
    slot.jdWin = w;
    for (let i = 0; i < 8; i++) {
      await sleep(1500);
      wins = this.jdLiveWins(s).filter((wc) => !this.isUserVisible(wc));
      if (wins.length) return wins;
      const u = String(w.webContents.getURL() || '');
      if (i === 3 && /base\/login/.test(u)) this.diag(s, 'jd: 登录态已失效，请在软件里重新登录京东');
    }
    return wins;
  }

  /**
   * 关掉京东采集窗。
   *
   * 订单已经改走主进程直连（jdFetchDirect），窗口现在只剩「采客服消息」一个用途。
   * 而消息是 10 分钟一次、每次 40 秒左右 —— 让一个 250~330MB 的渲染进程在两次之间
   * 一直空转，是这个软件内存最大的一笔冤枉账。采完就关，下次要用再起。
   *
   * 只关自己建的采集窗（__collectWin），绝不碰用户正在看的京东页面。
   */
  dropJdWin(slot) {
    const w = slot && slot.jdWin;
    if (!w || w.isDestroyed()) { if (slot) slot.jdWin = null; return; }
    if (w.__collectWin !== true) return;
    try { net.detach(w.webContents); w.destroy(); } catch (e) {}
    slot.jdWin = null;
  }

  /**
   * 关掉淘宝的消息窗（IM 浮层）。和 dropJdWin 同一个账：
   * 淘宝订单改直连后，msgWin 是这家店唯一还需要的渲染进程，而它 10 分钟才用一次。
   * 常驻 = 每店白占 300MB；采完就关，下次 ensureElemeIm 会自己重新起壳（约 20 秒）。
   */
  dropMsgWin(slot) {
    const w = slot && slot.msgWin;
    if (!w || w.isDestroyed()) { if (slot) { slot.msgWin = null; slot.msgAt = Date.now(); } return; }
    if (w.__collectWin !== true) return;
    try { net.detach(w.webContents); w.destroy(); } catch (e) {}
    slot.msgWin = null;
    /* 记在 slot 上（不是 this.msgAt）：eleme 分支的节流要用它，
       而 ensureElemeIm 也会写 slot.msgAt —— 两者必须是同一个字段才不会互相踩。 */
    slot.msgAt = Date.now();
  }

  async jdPickWin(s, kind) {
    /* 关键：把用户前台页面排除掉。否则采集会在这页上点「订单管理 → 订单查询」，
       用户的视图被强行跳转（截图里那个「休息一下，您当前无订单」就是这么来的）。 */
    const wins = this.jdLiveWins(s).filter((wc) => !this.isUserVisible(wc));
    if (!wins.length) return null;
    // 消息：挑客服面板已经开着的那个（有「顾客消息」标签）；订单：挑首页或订单页
    for (const wc of wins) {
      try {
        const t = String(await this.js(wc.mainFrame, '(document.body?document.body.innerText:"").slice(0,1800)', 4000) || '');
        if (kind === 'msg' && /顾客消息/.test(t)) return wc;
        if (kind === 'order' && /全部门店|订单查询/.test(t) && !/客服jd_/.test(t)) return wc;
      } catch (e) {}
    }
    return wins[0];
  }

  /**
   * 京东订单：主进程直连（不建任何窗口）。
   *
   * 实测 2026-12-06：order.jddj.com 的 tabQuery/all 是纯 GET，不带签名，
   * 只要该分区的 cookie 就能拿到结构化订单 —— 首次验证 194ms / 614 字节返回，
   * 拉到 40 天窗口时返回 14.5KB 的真实订单列表。
   *
   * 为什么值得单独走一条路：
   *   ① 省掉一整个渲染进程（实测每个商家后台页面常驻 250~330MB）；
   *   ② 页面路径要「起壳 → 点订单管理 → 点订单查询 → 等 iframe 出现」，20 秒起步，
   *      直连 200ms 就有结果，新单延迟从分钟级压到秒级；
   *   ③ 页面每次导航都是京东风控的触发点（12-05 18:00 起就卡在 risk_handler 整整 8 小时，
   *      一单没采到）。直连不产生导航，等于从源头绕开这个坑。
   *
   * 失败时抛错，由调用方退回旧的窗口路径 —— 京东改版/鉴权变化也不至于直接采不到。
   */
  async jdFetchDirect(s, days, pageSize) {
    const ses = session.fromPartition(this.partition(s));
    /* 预热：本进程第一次碰这个分区时 cookie 是异步从磁盘载入的，
       直接 fetch 可能拿到空 cookie → 被判未登录。先读一次强制初始化。 */
    try { await ses.cookies.get({}); } catch (e) {}
    const p2 = (n) => String(n).padStart(2, '0');
    const day = (d, end) => d.getFullYear() + '-' + p2(d.getMonth() + 1) + '-' + p2(d.getDate())
      + ' ' + (end ? '23:59:59' : '00:00:00');
    const from = day(new Date(Date.now() - (Number(days) || 0) * 86400000), false);
    const to = day(new Date(), true);
    const u = 'https://order.jddj.com/order/newManager/tabQuery/all?o2oOrderType=10000'
      + '&pageNo=1&pageSize=' + (Number(pageSize) || 20) + '&desc=true&sortingType=11'
      + '&startTimeQuery=' + encodeURIComponent(from)
      + '&endTimeQuery=' + encodeURIComponent(to) + '&stationNo=';
    const r = await ses.fetch(u, {
      headers: {
        'Referer': 'https://order.jddj.com/',
        'Accept': 'application/json, text/plain, */*',
        'X-Requested-With': 'XMLHttpRequest',
      },
    });
    if (r.status !== 200) throw new Error('HTTP ' + r.status);
    let j = null;
    try { j = await r.json(); } catch (e) { throw new Error('非 JSON 响应'); }
    if (!j || String(j.code) !== '0') throw new Error('code=' + (j && j.code) + ' ' + ((j && j.msg) || ''));
    const m = (j.result && j.result.newOrderinfoMains) || {};
    return { total: Number(m.totalCount) || 0, list: m.resultList || [], window: from + '~' + to };
  }

  async collectJdOrders(s, slot, quick) {
    /* v3.1：先走零窗口直连；抛错才落到下面的窗口路径（兼容改版/登录态异常）。 */
    try {
      const d = await this.jdFetchDirect(s, quick ? 0 : SYNC_DAYS, quick ? 20 : 50);
      const list = JD.parseJdApiOrders(d.list, s);
      this.diag(s, 'jd-order-direct:', list.length, '单 / 总计', d.total, quick ? '（今天）' : '（近' + SYNC_DAYS + '天）');
      return list;
    } catch (e) {
      this.diag(s, 'jd-order-direct 不可用，退回窗口方式:', String(e && e.message || e).slice(0, 120));
    }
    await this.ensureJdWin(s, slot);
    const wc = await this.jdPickWin(s, 'order');
    if (!wc) { this.diag(s, 'jd-order: 无已登录窗口（登录态失效或窗口未渲染）'); return []; }
    const f = wc.mainFrame;
    // 首页 → 订单管理 → 订单查询
    const u = String(wc.getURL() || '');
    /* 验证页前置退避：撞上 risk_handler 后每轮还去点菜单/发 fetch 只会「越点越验」。
       识别到就立即设 2 分钟冷却，本轮一个动作都不做，静默等它自己恢复。
       不弹提醒（按用户要求：从避免触发角度处理，不靠事后报验证）。 */
    if (/risk_handler|cfe\.m\.jd\.com|verify|captcha/i.test(u)) {
      this.jdVerifyAt.set(s.id, Date.now());
      this.diag(s, 'jd-order: 命中验证页，静默退避 2 分钟，不做任何操作');
      return [];
    }
    if (!/\/frame\/347\/3065/.test(u)) {
      await this.js(f, JD.JD_ORDER_NAV_JS, 5000);
      await sleep(1400);
      await this.js(f, JD.JD_ORDER_CLICK_JS, 5000);
    }
    /* 实测：订单查询 UI 与数据表都在 order.jddj.com 的 iframe 里；
       主文档只有 JD.COM 占位，拿它判断「骨架」会把有单的页面误判成 0 单。
       在这个 iframe 里用页面自己的会话 GET tabQuery/all，签名/cookie 全部天然具备。 */
    let of = null;
    for (let i = 0; i < 10; i++) {
      of = this.frames(wc).find((x) => JD.JD_ORDER_FRAME_RE.test(String(x.url || ''))) || null;
      if (of) break;
      await sleep(1200);
    }
    if (!of) { this.diag(s, 'jd-order: 订单 iframe 未出现', String(wc.getURL()).slice(0, 90)); return []; }
    /* 快采只查「今天 × 20 条」（几 KB）；补历史才查 7 天 × 50 条。
       京东没有更轻的「新单数」接口，省流只能靠缩时间窗和页长。 */
    const fetchJs = quick ? JD.JD_ORDER_FAST_JS : JD.JD_ORDER_FETCH_JS;
    const raw = await this.js(of, fetchJs, quick ? 12000 : 20000);
    let j = null;
    try { j = JSON.parse(raw); } catch (e) { j = null; }
    if (!j || j.err || j.code !== '0') {
      this.diag(s, 'jd-order: 接口失败', String(raw || '').slice(0, 140));
      return [];
    }
    const orders = JD.parseJdApiOrders(j.list, s);
    this.diag(s, 'jd-order: 近7天', orders.length, '总计', j.total);
    return orders;
  }

  async collectJdMsgs(s, slot, quick) {
    await this.ensureJdWin(s, slot);
    const wc = await this.jdPickWin(s, 'msg');
    if (!wc) { this.diag(s, 'jd-im: 无已登录窗口（登录态失效或窗口未渲染）'); return []; }
    const f = wc.mainFrame;
    await this.js(f, JD.JD_IM_OPEN_JS, 6000);
    await sleep(3500);
    await this.js(f, JD.JD_IM_TAB_JS, 6000);
    await sleep(3000);
    let convs = [];
    for (let i = 0; i < 5; i++) {
      convs = await this.json(f, JD.JD_IM_CONVS_JS, 6000) || [];
      if (convs.length) break;
      await sleep(2500);
    }
    this.diag(s, 'jd-im: 会话', convs.length);
    if (quick) {
      /* 快采不逐会话深翻：会话列表的文字里就带最新一句，
         文字变化即视为新消息；完整气泡由手动「抓取30天」补齐。 */
      const quickMsgs = [];
      for (const c of convs) {
        const pv = String(c.preview || c.t || '').trim();
        if (!pv) continue;
        const cts = MT.tipTs(c.time);
        if (cts && cts < Date.now() - MSG_DAYS * 86400000) continue;   // 列表里几个月前的会话别再顶上来
        const name = (String(c.t || '').split(/[\s:：]/)[0] || '顾客').slice(0, 16);
        quickMsgs.push({
          storeId: s.id, storeName: s.name, platform: '京东秒送',
          from: name, user: name, content: pv, preview: pv,
          timeText: c.time || '', listOnly: true, inConv: false,
          ts: cts || 0, firstSeen: cts || Date.now(),
          raw: pv.slice(0, 200),
        });
      }
      this.diag(s, 'jd-im: 快采摘要', quickMsgs.length);
      return quickMsgs;
    }
    const out = [];
    const seen = slot.convSeen || (slot.convSeen = new Map());
    for (let i = 0; i < Math.min(convs.length, 12); i++) {
      const conv = convs[i];
      const name = conv.t || '';
      if (!name) continue;
      const r = await this.js(f, JD.JD_IM_PICK_JS(name), 6000);
      if (String(r) !== 'ok') continue;
      await sleep(1800);
      const lines = await this.json(f, JD.JD_IM_MSGS_JS, 6000) || [];
      const got = JD.parseJdMsgs(lines, name, s, MSG_DAYS);
      // 增量：同会话里已落库的气泡跳过（签名=时间+内容前 40 字）
      const fresh = got.filter((m) => {
        const k = m.timeText + '|' + String(m.content).slice(0, 40);
        if (seen.has(k)) return false;
        seen.set(k, Date.now());
        return true;
      });
      for (const m of fresh) out.push(m);
    }
    this.diag(s, 'jd-im: 消息', out.length);
    return out;
  }

  /* ---------------- 其它平台：DOM 兜底（京东） ---------------- */

  async ensureGenericPage(s, slot, kind) {
    const url = S.urlOf(s, kind === 'order' ? 'history' : 'msg');
    const home = S.urlOf(s, 'home');
    if (!url) return null;
    let w = kind === 'order' ? slot.orderWin : slot.msgWin;
    if (!w || w.isDestroyed()) {
      // 先进首页起壳：淘宝闪购/京东的订单页直连会白屏（只剩几十个字），和美团同一个毛病
      w = this.makeCollectWin(s, home && home !== url ? home : url);
      if (kind === 'order') slot.orderWin = w; else slot.msgWin = w;
      await sleep(1200);
    }
    const wc = w.webContents;
    const has = async () => (await this.readPageText(wc)).length > 120;
    if (await has()) return wc;

    if (home && home !== url) {
      await wc.loadURL(home).catch(() => {});
      await sleep(8000);
    }
    await wc.loadURL(url).catch(() => {});
    await sleep(3000);
    try { await wc.executeJavaScript('window.dispatchEvent(new HashChangeEvent("hashchange"))', true); } catch (e) {}
    for (let i = 0; i < 12; i++) {
      await sleep(1200);
      if (await has()) return wc;
    }
    const txt = await this.readPageText(wc);
    this.diag(s, kind, 'generic-not-ready', 'url:', String(wc.getURL()).slice(0, 110), 'len:', txt.length, 'text:', txt.replace(/\s+/g, ' ').slice(0, 140));
    return null;
  }

  async collectByDom(s, slot) {
    const out = { orders: [], messages: [] };
    // 订单：滚动几轮把懒加载的历史拉出来，再按文字解析
    try {
      const wc = await this.ensureGenericPage(s, slot, 'order');
      if (wc) {
        let merged = '';
        for (let r = 0; r < 4; r++) {
          if (r) {
            for (const f of this.frames(wc)) await this.js(f, P.SCROLL_SCRIPT, 3000);
            await sleep(900);
          }
          const t = await this.readPageText(wc);
          if (t.length > merged.length) merged = t;
        }
        out.orders = P.parseOrders(merged, s, merged);
        this.diag(s, 'dom-orders:', out.orders.length, 'len:', merged.length);
      }
    } catch (e) { this.diag(s, 'dom-order-err:', String(e && e.message || e).slice(0, 100)); }

    // 消息：先读会话列表，再点前两个会话读最近几条
    try {
      const wc = await this.ensureGenericPage(s, slot, 'msg');
      if (wc) {
        const txt = await this.readPageText(wc);
        out.messages = P.parseMessages(txt, s);
        const list = await this.json(wc.mainFrame, P.UNREAD_LIST_SCRIPT, 6000);
        const items = (list && list.items) || [];
        for (let i = 0; i < Math.min(2, items.length); i++) {
          try {
            const r = await wc.executeJavaScript(P.openConvScript(i), true);
            if (String(r) !== 'ok') continue;
            await sleep(1600);
            const t1 = JSON.parse(String(await wc.executeJavaScript(P.CHAT_TAIL_SCRIPT, true) || '{}'));
            const got = P.parseChatTail(t1.lines || [], items[i].name, s, 5);
            for (const m of got) out.messages.push(m);
          } catch (e) {}
        }
        this.diag(s, 'dom-msgs:', out.messages.length, 'convs:', items.length);
      }
    } catch (e) { this.diag(s, 'dom-msg-err:', String(e && e.message || e).slice(0, 100)); }
    return out;
  }

  /* ---------------- 采集主流程 ---------------- */

  async collectOne(s, quick) {
    const slot = this.ensureSlot(s);
    const out = { account: s, id: s.id, name: s.name, platform: s.platform, orders: [], messages: [] };
    const paused = this.pauseUntil.get(s.id) || 0;
    if (paused > Date.now()) { out.skipped = true; this._step(s, '暂停中（需人工验证）', 0.98); return out; }
    /* 【v3.1.8】验证暂停期满后的复查（每 30 分钟最多一次，不进入 collectOrders）：
       用户可能在「进店页」里手动过了验证（同一分区，cookie 已更新），隐藏订单窗还停在验证页，
       所以只 reload 这个窗口一次再读结果：过了就恢复采集；还是验证页就继续暂停，
       绝不走整页刷新/切 tab/接口探测那一整套（旧版每 30 分钟到期照常跑 collectOrders，
       0 单店还会顺手整页刷新验证页 —— 反复撞验证、还每 2 小时弹一次提醒）。 */
    if (this.verifyAt.get(s.id)) {
      let still = false;
      try {
        const vw = (slot && slot.orderWin && !slot.orderWin.isDestroyed()) ? slot.orderWin.webContents : null;
        if (vw) {
          try { vw.reload(); } catch (e) {}
          await sleep(6000);
          const cur = String(vw.getURL() || '');
          const bodyTxt = String(await this.js(vw.mainFrame,
            '(function(){return (document.body?document.body.innerText:"").slice(0,600);})()', 3000) || '');
          still = /verify|captcha|punish/i.test(cur) || (bodyTxt.length < 900 && VERIFY_RE.test(cur + ' ' + bodyTxt));
        }
      } catch (e) { still = true; }   // 读不到就当还在，宁可不采也不撞验证
      if (still) {
        this.pauseUntil.set(s.id, Date.now() + VERIFY_PAUSE);
        out.skipped = true;
        out.verify = true;
        return out;
      }
      this.verifyAt.delete(s.id);
      this.diag(s, '验证已解除，恢复采集');
    }

    const pk = RT.platformKey(s);
    const msgDue = Date.now() - (this.msgAt.get(s.id) || 0) > MSG_GAP;
    if (pk === 'meituan') {
      this._step(s, '打开后台 · 订单（近 7 天）', 0.08);
      try { out.orders = await this.collectOrders(s, slot, quick); } catch (e) { this.diag(s, 'order-err:', String(e && e.message || e).slice(0, 120)); }
      this._step(s, '订单 ' + out.orders.length + ' 单 · 转消息', 0.58);
      // 美团的会话列表预览很便宜，每轮都看；只有全量轮才逐条深读气泡
      try { out.messages = await this.collectMsgs(s, slot, quick); } catch (e) { this.diag(s, 'msg-err:', String(e && e.message || e).slice(0, 120)); }
    } else if (pk === 'eleme') {
      // 淘宝闪购：订单走页面里的 mtop SDK，消息走首页右下角的 IM 浮层
      this._step(s, '打开后台 · 抓订单', 0.08);
      try { out.orders = await this.collectElemeOrders(s, slot, quick); } catch (e) { this.diag(s, 'eleme-err:', String(e && e.message || e).slice(0, 120)); }
      this._step(s, '订单 ' + out.orders.length + ' 单 · 转消息', 0.58);
      // 每轮都看消息摘要：只有全量轮/手动抓取才逐会话深翻
      /* 消息按 MSG_GAP 节流：原来这里每轮（约 1 分钟）都开一次 IM 浮层，
         而浮层必须真实渲染 —— 于是每个淘宝店常驻一个 300MB 的页面只为读几行摘要。
         改成 10 分钟一次 + 采完收窗（dropMsgWin），代价是新消息最多晚 10 分钟，
         换来三个店少养 900MB 常驻内存。订单不受影响，仍然每轮直连。 */
      /* 节流锚点用 slot.msgAt（窗口自己的时间戳），不用 this.msgAt：
         后者只在 collectOne 出口写一次，中间任何异常都会让它「差一口气」，
         实测表现就是 3 分钟就重开一次 IM 浮层。 */
      const imDue = Date.now() - (slot.msgAt || 0) > MSG_GAP;
      if (!quick || imDue) {
        try { out.messages = await this.collectElemeMsgs(s, slot, quick); } catch (e) { this.diag(s, 'eleme-msg-err:', String(e && e.message || e).slice(0, 120)); }
        /* 消息采完即收窗：订单已直连，这个页面是淘宝唯一还需要的渲染进程。 */
        this.dropMsgWin(slot);
      }
    } else if (pk === 'jd') {
      // 京东单会话风控：复用用户已登录窗口，不另开采集窗（另开必被踢到登录页）
      const now = Date.now();
      const verifyCool = (this.jdVerifyAt.get(s.id) || 0) + JD_VERIFY_COOL;
      if (now < verifyCool) {
        // 撞过验证页：退避期内一个动作都不做（不导航、不点、不 fetch），避免「越点越验」
        out.skipped = true;
        this._step(s, '京东验证退避中', 0.98);
        this.dropJdWin(slot);   // 退避期不该有窗口占着内存
        return out;
      }
      const orderDue = now - (this.jdOrderAt.get(s.id) || 0) > JD_ORDER_GAP;
      const msgDue2 = now - (this.jdMsgAt.get(s.id) || 0) > JD_MSG_GAP;
      // 全量轮（新店首次/手动抓取）无视节流，保证该抓的一次抓全
      const forceAll = !quick;
      if (!orderDue && !msgDue2 && !forceAll) {
        // 节流跳过：留一条低频日志，避免看起来像「京东整个消失了」
        this.diag(s, 'jd: 节流跳过（订单 ' + Math.round((JD_ORDER_GAP - (now - (this.jdOrderAt.get(s.id) || 0))) / 1000) + 's 后）');
      }
      if (orderDue || forceAll) {
        this._step(s, '打开后台 · 抓订单', 0.08);
        try { out.orders = await this.collectJdOrders(s, slot, quick); } catch (e) { this.diag(s, 'jd-order-err:', String(e && e.message || e).slice(0, 120)); }
        this.jdOrderAt.set(s.id, now);
      }
      if (msgDue2 || forceAll) {
        this._step(s, '订单 ' + out.orders.length + ' 单 · 转消息', 0.58);
        try { out.messages = await this.collectJdMsgs(s, slot, quick); } catch (e) { this.diag(s, 'jd-msg-err:', String(e && e.message || e).slice(0, 120)); }
        this.jdMsgAt.set(s.id, now);
      }
      /* 消息采完立刻收窗：订单不走窗口，留着它纯粹是白占内存。 */
      this.dropJdWin(slot);
    } else {
      // 其它平台：DOM 兜底
      try {
        const g = await this.collectByDom(s, slot);
        out.orders = g.orders;
        out.messages = g.messages;
      } catch (e) { this.diag(s, 'dom-err:', String(e && e.message || e).slice(0, 120)); }
    }
    if (!quick || msgDue) this.msgAt.set(s.id, Date.now());
    /* 全量轮跑完就盖章，不管有没有抓到单/消息。
       以前盖章写在美团 collectOrders 内部、而且只在 month.length>0 时才写：
       淘宝闪购走独立解析器永远盖不上，美团近7天0单也盖不上，
       结果这两个账号每轮后台轮询都被当成「新店首次」重抓7天。
       这里统一在 collectOne 出口盖章，盖的是「这一轮已完整试过一次7天」，
       和「抓到了东西」无关——0 单也是有效结果，不该反复试。 */
    if (!quick && !out.skipped) {
      this.fullAt.set(s.id, Date.now());
      this._saveFull();
    }
    this._step(s, '消息 ' + out.messages.length + ' 条 · 入库', 0.9);

    // 验证页检测
    try {
      const wc = (slot.orderWin && !slot.orderWin.isDestroyed()) ? slot.orderWin.webContents : null;
      if (wc) {
        const u = String(wc.getURL() || '');
        /* 一次取三样：正文、有没有「可见的密码框」、URL。
           可见密码框是「这是登录页」最硬的证据——三个平台的登录页 URL 各不相同
           （美团 login_gw、淘宝 eb_login、京东就是根路径），只靠 URL 会漏。 */
        const probe = String(await this.js(wc.mainFrame,
          '(function(){var b=document.body?document.body.innerText:"";var p=document.querySelector("input[type=password]");var vis=!!(p&&p.offsetWidth>10&&p.offsetHeight>6);return b.slice(0,800)+"\\u0001"+(vis?"PW":"");})()',
          4000) || '');
        const bar = probe.indexOf('\u0001');
        const body = bar >= 0 ? probe.slice(0, bar) : probe;
        const hasPw = bar >= 0 && probe.slice(bar + 1).indexOf('PW') >= 0;
        const txt = u + ' ' + body;
        /* 先判「没登录」，再判「要验证」——顺序不能反。
           登录页正文里带着「验证码登录」，旧代码直接命中 VERIFY_RE，
           于是没登录的店每轮都弹一次「需要人工验证 · 已暂停采集 30 分钟」。
           用户的原话：「没有登录的店铺，多次被提示没有采集成功，这个能不能避免播报」。 */
        const loginPage = hasPw || COLLECTOR_LOGIN_RE.test(u)
          || (body.length < 1200 && COLLECTOR_LOGIN_TEXT_RE.test(body));
        if (loginPage) {
          this.pauseUntil.set(s.id, Date.now() + VERIFY_PAUSE);
          /* 不播报、不响铃：没登录是用户自己的状态，不是一个「事件」。
             只留一条诊断日志，界面进店就能看到登录页。 */
          this.diag(s, '未登录', '暂停该店采集 30 分钟（静默，不播报）');
          out.authBad = true;
          out.verify = true;
        } else if (/verify|captcha|punish/i.test(u) || (txt.length < 900 && VERIFY_RE.test(txt))) {
          this.pauseUntil.set(s.id, Date.now() + VERIFY_PAUSE);
          this.verifyAt.set(s.id, Date.now());
          this.send('verify', { id: s.id, name: s.name, platform: s.platform, until: Date.now() + VERIFY_PAUSE });
          /* 真·滑块验证才响，而且 2 小时内只响一次（滑块有时会自己恢复，不用连喊） */
          const last = this.verifySpokenAt.get(s.id) || 0;
          if (Date.now() - last > VERIFY_SILENT_GAP) {
            this.verifySpokenAt.set(s.id, Date.now());
            this.notify('需要人工验证 · ' + s.name, '已暂停该账号采集 30 分钟，请在程序里手动完成验证',
              { kind: 'home', accountId: s.id, spokenText: '' });
          } else {
            this.diag(s, '需要验证（已提示过，不再重复播报）');
          }
          out.verify = true;
        }
      }
    } catch (e) {}

    /* 【v3.0.2】超过回溯窗口的单/消息直接丢掉，不进台账。
       京东接口会把 11-07、11-19 这种早已完结的单一起返回；它们入库后又被
       pruneOlderThan(7) 删掉，下一轮再抓进来 —— 每轮都算「新单」，弹窗、标红、再被删，
       死循环。用户看到的就是「不停弹已经出过的订单和消息」。
       从入库口掐掉，台账和提醒都不会再有它们。没有时间戳的保留（宁可留着，不能漏真单）。 */
    try {
      const cut = Date.now() - SYNC_DAYS * 86400000;
      const keepFresh = (x) => {
        const t = Number(x && x.ts || 0) || 0;
        return !t || t >= cut;
      };
      const beforeO = (out.orders || []).length;
      const beforeM = (out.messages || []).length;
      out.orders = (out.orders || []).filter(keepFresh);
      out.messages = (out.messages || []).filter(keepFresh);
      if (beforeO !== out.orders.length || beforeM !== out.messages.length) {
        this.diag(s, '过滤超期数据', '订单', beforeO - out.orders.length, '消息', beforeM - out.messages.length, '（>' + SYNC_DAYS + '天）');
      }
    } catch (e) {}

    this.trim();
    return out;
  }

  trim() {
    if (this.slots.size <= MAX_SLOTS) return;
    const arr = [...this.slots.entries()].sort((a, b) => a[1].lastUse - b[1].lastUse);
    for (const [id, slot] of arr) {
      if (this.slots.size <= MAX_SLOTS) break;
      if (this.frontId === id) continue;
      /* 先关消息窗口：它最费内存、重建也最快。
         订单窗口是「新单及时」的根，拆掉就得重新起壳 20 秒，宁可留着。 */
      if (slot.msgWin && !slot.msgWin.isDestroyed()) {
        try { net.detach(slot.msgWin.webContents); slot.msgWin.destroy(); } catch (e) {}
        slot.msgWin = null;
        slot.msgAt = 0;
        continue;
      }
      /* 【v3.1 修正】淘宝/京东订单改直连后，它们的槽位「没有窗口」是常态，不是「这个槽位没用」。
         原来这里只要两个窗都为空就 release —— 于是淘宝每轮都被拆掉，
         下次 ensureSlot 重建时 slot.msgAt 归零、节流失效，IM 浮层 2~3 分钟就重开一次，
         等于绕了一大圈又回到常驻。直连平台只保留槽位状态（纯内存对象，几乎不占空间）。 */
      if (!slot.orderWin && !slot.msgWin) {
        const st = S.byId(id);
        const pk = st ? RT.platformKey(st) : '';
        if (pk === 'eleme' || pk === 'jd') continue;
        this.release(id);
      }
    }
  }

  /** 内存吃紧时（本机常态只有 500~700MB 可用）回收闲置消息窗口，保住订单实时性 */
  reclaimMemory() {
    let freeMB = 99999;
    try { freeMB = require('node:os').freemem() / 1048576; } catch (e) { return; }
    if (freeMB > 700) return;
    const now = Date.now();
    let closed = 0;
    for (const [id, slot] of this.slots) {
      if (this.frontId === id) continue;
      if (!slot.msgWin || slot.msgWin.isDestroyed()) continue;
      if (now - Math.max(slot.msgAt || 0, slot.lastUse || 0) < 5 * 60 * 1000) continue;
      try { net.detach(slot.msgWin.webContents); slot.msgWin.destroy(); } catch (e) {}
      slot.msgWin = null;
      slot.msgAt = 0;
      closed++;
    }
    if (closed) this.diag({ name: '内存', platform: '回收' }, '可用', Math.round(freeMB), 'MB，关闭消息窗口', closed, '个');
  }

  diag(s, ...parts) {
    try {
      const fs = require('node:fs');
      const f = RT.writable('collect-diag.log');
      const line = new Date().toISOString().slice(11, 19) + ' [' + s.name + '·' + s.platform + '] ' + parts.join(' ');
      fs.appendFileSync(f, line + '\n');
      // 只留最后 400 行
      try {
        const txt = fs.readFileSync(f, 'utf8');
        const lines = txt.split('\n');
        if (lines.length > 420) fs.writeFileSync(f, lines.slice(-400).join('\n'), 'utf8');
      } catch (e) {}
    } catch (e) {}
  }

  async tick() {
    if (this.busy || !this.accounts.length) return;
    this.busy = true;
    const s = this.accounts[this.cursor % this.accounts.length];
    this.cursor++;
    /* 后台平时只做快采（新订单 + 新消息摘要）。
       但**从没补过 7 天的店**（刚加的店铺）这一轮要走全量 ——
       否则新店永远只有今天的数据，用户看到的就是「加了店但漏了很多单」。
       全量走一次就落盘 fullAt，之后不会再跑。 */
    const quick = Boolean(this.fullAt.get(s.id));
    const auto = !quick;
    try {
      if (auto) {
        this.send('grab', { phase: 'auto', i: 0, total: 1, name: s.name, platform: s.platform });
        this._grabCtx = { i: 0, total: 1 };
      }
      const got = await this.collectOne(s, quick);
      if (auto) {
        const item = {
          id: s.id, name: s.name, platform: s.platform,
          orders: (got.orders || []).length, messages: (got.messages || []).length,
          ok: (got.orders || []).length > 0 || (got.messages || []).length > 0,
        };
        this.send('grab', { phase: 'autodone', i: 0, total: 1, ...item });
      }
      const changes = this.ledger.ingest(got, { mark: quick });
      /* 历史单/历史消息只入库，不标红。
         不这么做的话，重启后补一轮，界面上「最新提醒」会整片变红（截图里那 7 单），
         用户看起来就像"又把出过的单弹了一遍"。markRead 只清 unread，不影响 handled。 */
      try {
        const cut = Date.now() - ALERT_FRESH_MS;
        const staleO = (changes.newOrders || [])
          .filter((o) => Number(o.ts || 0) && Number(o.ts) < cut)
          .map((o) => L.orderKey(o));
        const staleM = (changes.newMessages || [])
          .filter((m) => Number(m.ts || 0) && Number(m.ts) < cut)
          .map((m) => L.msgKey(m));
        if (staleO.length) this.ledger.markRead('order', staleO);
        if (staleM.length) this.ledger.markRead('message', staleM);
      } catch (e) {}
      this.send('collect', {
        at: Date.now(),
        account: { id: s.id, name: s.name, platform: s.platform },
        orderCount: got.orders.length,
        msgCount: got.messages.length,
        convCount: this.lastConvCount || 0,
        newOrders: changes.newOrders.length,
        newMessages: changes.newMessages.length,
        mode: quick ? 'quick' : 'full',
        totalOrders: this.ledger.orderCount(),
        totalMessages: this.ledger.msgCount(),
      });
      const platformName = S.PLATFORMS[RT.platformKey(s)] ? S.PLATFORMS[RT.platformKey(s)].label : (s.platform || '');
      const who = platformName + ' ' + s.name;
      // 只提醒快采新增；历史补录由手动抓取完成，不响铃、不标红。
      if (changes.newOrders.length) this.notifyOrders(s, changes.newOrders);
      /* 自动拣货：只登记快采新单（美团 / 淘宝闪购）；首次全量 / 手动重抓是历史，不登记 */
      if (quick) this.registerPick(s, changes.newOrders);
      if (changes.statusChanges && changes.statusChanges.length) this.notifyStatus(s, changes.statusChanges);
      const nowMsg = Date.now();
      for (const m of changes.newMessages) {
        /* 只有快采轮才响铃：全量补抓（首次进店、关机补采、手动重抓）补的是历史，
           一响就是几十声，正是用户说的「重复播报」。 */
        if (!quick) continue;
        /* 我方自己发的话不响：客服在平台窗口里回完顾客，气泡也是「一条新消息」，
           要是照念，用户听到的就是自己刚打完的字（而且会被当成顾客催单）。 */
        if (m.mine === true) continue;
        /* 重启/深读会把历史气泡重新入库，只有 30 分钟内的才值得弹。
           没有时间戳的、以及时间是推算出来的（tsGuess）都不按「老消息」处理：
           推出来的时间可能来自上一条/列表行，拿它做新鲜度判断会漏掉真新消息。 */
        const mt = Number(m.ts || 0) || 0;
        if (mt && m.tsGuess !== true && nowMsg - mt > ALERT_FRESH_MS) continue;
        /* 同一会话同一句话已经响过（时间文本从「昨天」变「12-08 14:09:00」也算同一句）→ 不响 */
        if (!this.ledger.canSpeakMsg(m)) continue;
        this.ledger.markSpokenMsg(m);
        const from = String(m.from || '顾客');
        const body = String(m.preview || m.content || '').replace(/\s+/g, ' ').slice(0, 24);
        /* 只念「哪个店有消息」，不念顾客名、不念内容：
           店里常有顾客/骑手在旁边，把「顾客说，老板在吗」念出来等于把生意上的话外放了。
           内容仍然留在右下角弹窗和列表里，要看得自己看。 */
        const spoken = '新消息，' + platformName + '，' + s.name;
        this.diag(s, '播报消息', from, body);
        this.notify('新消息 · ' + who, from + '：' + body,
          { kind: 'message', accountId: s.id, who: from, spokenText: spoken });
      }
      if (changes.newOrders.length || changes.newMessages.length) this.send('ledger', this.ledger.summary());
      this._beat();   // 只有真的采到了才记心跳，开机时据此判断漏了多久
    } catch (e) {
      this.diag(s, 'tick-err:', String(e && e.message || e).slice(0, 160));
      this.send('error', { at: Date.now(), message: String(e && e.message || e) });
    } finally {
      this._grabCtx = null;
      this.busy = false;
    }
  }

  /**
   * 手动「立即抓取近 7 天」：把所有账号串行走一遍，边抓边回报进度。
   * 与后台 tick 的区别：tick 一轮只抓一个账号（20 秒一个），
   * 这个是一次性全量，用户点了就能看到「第 2/9 个 一店 美团…」的进度。
   */
  async grabAll(opts = {}) {
    /* keepFull:true 用于离线补抓——只补数据、不改「已抓过7天」标记。
       手动按钮走默认 false，会删标记强制重抓，这是产品允许的两种重抓场景之一。 */
    const keepFull = Boolean(opts.keepFull);
    // 先停掉后台轮询（否则它会在半路插进来抢同一批采集窗口），跑完再恢复
    const hadTimer = Boolean(this.timer);
    if (hadTimer) { clearInterval(this.timer); this.timer = null; }
    // 如果此刻正好有一轮在跑，等它结束（一轮最长约 90 秒：22 个会话 × 4 秒）
    if (this.busy) {
      const t0 = Date.now();
      while (this.busy && Date.now() - t0 < 300000) await sleep(500);
    }
    if (this.busy) { if (hadTimer) this.start(); return { ok: false, error: '后台采集仍在进行，请稍后再试' }; }
    const list = S.all();
    if (!list.length) { if (hadTimer) this.start(); return { ok: false, error: '还没有账号' }; }
    this.busy = true;
    const res = [];
    const t0 = Date.now();
    try {
      for (let i = 0; i < list.length; i++) {
        const s = list[i];
        this.send('grab', { phase: 'start', i, total: list.length, name: s.name, platform: s.platform });
        this._grabCtx = { i, total: list.length };
        if (!keepFull) {                 // 手动重抓才清标记；离线补抓不清
          this.fullAt.delete(s.id);
          this._saveFull();
        }
        // 会话签名缓存也要清：否则「每轮只读有变化的会话」的优化会让手动抓取拿到 0 条消息
        const sl = this.slots.get(s.id);
        if (sl && sl.convSeen) sl.convSeen.clear();
        let got = { orders: [], messages: [] };
        let err = '';
        const ts = Date.now();
        try { got = await this.collectOne(s); } catch (e) { err = String(e && e.message || e).slice(0, 120); this.diag(s, 'grab-err:', err); }
        this._grabCtx = null;
        let changes = { newOrders: [], newMessages: [] };
        try { changes = this.ledger.ingest(got); } catch (e) {}
        /* 关机/断网期间的退货要告诉用户（这是「消失的那段时间里发生了什么」）；
           手动点「重新抓取」不响，免得把几天前的退款又念一遍。 */
        if (keepFull && changes.statusChanges && changes.statusChanges.length) {
          try { this.notifyStatus(s, changes.statusChanges); } catch (e) {}
        }
        /* ok 的含义是「这个店真的抓到了东西」，不是「没抛异常」：
           0 单 0 条也可能是没登录/被风控/页面没起来 —— 那正是用户说的「漏抓」，
           必须在进度条上标出来，而不是假装抓完了。 */
        const ok = (got.orders || []).length > 0 || (got.messages || []).length > 0;
        const item = {
          id: s.id, name: s.name, platform: s.platform,
          orders: (got.orders || []).length, messages: (got.messages || []).length,
          newOrders: changes.newOrders.length, newMessages: changes.newMessages.length,
          ok, skipped: Boolean(got.skipped), verify: Boolean(got.verify),
          err, ms: Date.now() - ts,
        };
        res.push(item);
        this.send('grab', { phase: 'done', i, total: list.length, ...item });
        this.send('ledger', this.ledger.summary());
      }
    } finally {
      this._grabCtx = null;
      this.busy = false;
      if (hadTimer && !this.timer) this.start();   // 手动抓取结束后恢复后台轮询
    }
    this.send('grab', { phase: 'finish', total: list.length, res, ms: Date.now() - t0 });
    return { ok: true, res };
  }

  /**
   * 「重新抓取近 7 天」：先把本地台账整个清掉，再跑一次全量。
   *
   * 平台侧的历史订单/会话会改（完成单地址电话脱敏、商品改名），只走增量合并永远刷不掉旧值，
   * 所以这个操作必须清空重来 —— 界面上要明确提示「地址电话等隐私会被覆盖」。
   */
  async refetchAll() {
    const n = this.ledger.clearAll();
    this.fullAt.clear();
    this._saveFull();                     // 清空台账 = 每个店重新补一次 7 天
    this.msgAt.clear();
    for (const sl of this.slots.values()) { if (sl.convSeen) sl.convSeen.clear(); }
    this.send('ledger', this.ledger.summary());
    this.diag({ name: '重新抓取', platform: '' }, '清空 订单', n.orders, '消息', n.messages);
    return this.grabAll();
  }

  /* ---------------- 前台展示（WebContentsView，贴在主窗口里） ---------------- */

  makeView(s, url, bounds) {
    const v = new WebContentsView({
      webPreferences: {
        partition: this.partition(s),
        backgroundThrottling: false,
        nodeIntegration: false,
        contextIsolation: true,
        sandbox: true,
      },
    });
    const wc = v.webContents;
    wc.setUserAgent(EDGE_UA);
    this.win.contentView.addChildView(v);
    v.setBounds(bounds || this.offscreen);
    v._wbUrl = url;
    wc.setWindowOpenHandler(({ url: u }) => {
      try { if (/^https?:/i.test(String(u || '')) && !wc.isDestroyed()) wc.loadURL(u); } catch (e) {}
      return { action: 'deny' };
    });
    const blockExternal = (e, u) => {
      const t = String(u || '');
      if (t && !/^(https?|about|data|blob|chrome):/i.test(t)) { try { e.preventDefault(); } catch (err) {} }
    };
    wc.on('will-navigate', blockExternal);
    wc.on('will-redirect', blockExternal);
    try { wc.on('will-frame-navigate', (e) => blockExternal(e, e && e.url)); } catch (e) {}
    if (url) wc.loadURL(url).catch(() => {});
    return v;
  }

  demote() {
    const had = Boolean(this.frontId || this.frontView);
    if (this.frontView && !this.frontView.webContents.isDestroyed()) {
      try { this.frontView.setBounds(this.offscreen); } catch (e) {}
      try { this.win.contentView.removeChildView(this.frontView); } catch (e) {}
      try { this.frontView.webContents.close(); } catch (e) {}
    }
    this.frontView = null;
    this.frontId = null;
    this.frontKind = '';
    return had;
  }

  bootShell(wc, targetUrl, homeUrl) {
    const target = targetUrl || homeUrl;
    const needRoute = target !== homeUrl && String(target).split('#')[0] === String(homeUrl).split('#')[0];
    let started = false;
    const clickHome = async (round) => {
      if (!wc || wc.isDestroyed()) return 0;
      let hit = 0;
      for (const f of this.frames(wc)) {
        try { if (await f.executeJavaScript(P.CLICK_HOME_SCRIPT, true) === 'ok') hit++; } catch (e) {}
      }
      if (!hit && round < 3 && wc && !wc.isDestroyed()) { await sleep(1500); return clickHome(round + 1); }
      return hit;
    };
    const textLen = async () => {
      let n = 0;
      for (const f of this.frames(wc)) {
        try { n += Number(await f.executeJavaScript('(function(){try{return (document.body?document.body.innerText:"").length}catch(e){return 0}})()', true)) || 0; } catch (e) {}
      }
      return n;
    };
    const run = async () => {
      if (started) return;
      started = true;
      const hit = await clickHome(1);
      if (!needRoute) {
        for (let i = 0; i < 2; i++) {
          await sleep(1900);
          if (!wc || wc.isDestroyed()) return;
          if (await textLen() >= 380) return;
          await clickHome(1);
        }
        return;
      }
      if (!wc || wc.isDestroyed()) return;
      setTimeout(() => {
        if (!wc || wc.isDestroyed()) return;
        try { wc.loadURL(target).catch(() => {}); } catch (e) {}
        setTimeout(() => {
          try { if (wc && !wc.isDestroyed()) wc.executeJavaScript('window.dispatchEvent(new HashChangeEvent("hashchange"))', true).catch(() => {}); } catch (e) {}
        }, 1500);
      }, hit ? 1200 : 200);
    };
    try { wc.loadURL(homeUrl).catch(() => {}); } catch (e) {}
    wc.once('did-finish-load', () => setTimeout(run, 700));
    setTimeout(run, 7000);
  }

  /** 前台订单页自动切到近 7 天，重试几次直到生效（页面刚起壳时 iframe 还没就绪） */
  async autoRange7d(wc, s) {
    for (let i = 0; i < 5; i++) {
      try {
        if (!wc || wc.isDestroyed()) return false;
        const f = this.orderFrame(wc);
        if (f) {
          const ok = await this.selectRange(wc, f, {}, 7, s || { name: 'front', platform: '美团' });
          if (ok) { this.diag(s || { name: 'front', platform: '美团' }, 'front-7d:ok'); return true; }
        }
      } catch (e) {}
      await sleep(2500);
    }
    return false;
  }

  show(id, kind, bounds, focus) {
    const s = S.byId(id);
    if (!s) return false;
    this.demote();
    const key = ['home', 'order', 'msg', 'login'].includes(kind) ? kind : 'home';
    const url = S.urlOf(s, key);
    if (!url) return false;
    const b = bounds || visibleBounds(this.win.getSize());
    const homeUrl = S.urlOf(s, 'home');
    const pk = RT.platformKey(s);

    /* 消息 / 京东订单：入口不在一条 URL 上，单独走。
       这是用户实测反馈的三条：美团「打开后台回复」落在首页、
       淘宝没有落到「消息-顾客-全部/需回复」、京东订单跳转不进去。 */
    if (key === 'msg') return this.showMsg(s, b, homeUrl, pk, focus);
    if (key === 'order' && pk === 'jd') return this.showJdOrder(s, b, homeUrl);
    if (key === 'order' && pk === 'eleme') return this.showElemeOrder(s, b, homeUrl, url);

    if (key !== 'login' && homeUrl && pk === 'meituan') {
      this.frontView = this.makeView(s, null, b);
      this.frontId = id;
      this.frontKind = key;
      this.bootShell(this.frontView.webContents, url, homeUrl);
      // 订单页默认只查「今日」：今日没单时右侧只剩一行「暂无相关订单」，
      // 用户看到的就是「只有左边目录、右边空白」。这里把区间自动切到近 7 天，
      // 一打开就能看到真实订单列表。
      if (key === 'order') {
        const wc0 = this.frontView.webContents;
        setTimeout(() => { if (!wc0.isDestroyed()) this.autoRange7d(wc0, s); }, 9000);
      }
      return true;
    }

    const needsHashRoute = (key === 'order' || key === 'msg') && homeUrl && url !== homeUrl
      && String(url).split('#')[0] === String(homeUrl).split('#')[0];
    this.frontView = this.makeView(s, needsHashRoute ? homeUrl : url, b);
    this.frontId = id;
    this.frontKind = key;
    if (needsHashRoute) {
      const wc = this.frontView.webContents;
      const target = url;
      let routed = false;
      const go = () => {
        if (routed) return;
        routed = true;
        if (!wc || wc.isDestroyed()) return;
        try { wc.loadURL(target).catch(() => {}); } catch (e) {}
        setTimeout(() => {
          try { if (wc && !wc.isDestroyed()) wc.executeJavaScript('window.dispatchEvent(new HashChangeEvent("hashchange"))', true).catch(() => {}); } catch (e) {}
        }, 1200);
      };
      wc.once('did-finish-load', () => setTimeout(go, 500));
      setTimeout(go, 6000);
    }
    return true;
  }

  /** 打开前台视图（空白起步，由调用方 loadURL），返回 webContents */
  frontShell(s, b, kind) {
    this.frontView = this.makeView(s, null, b);
    this.frontId = s.id;
    this.frontKind = kind;
    return this.frontView.webContents;
  }

  /** 反复尝试执行一段脚本，直到返回里出现 ok（页面刚起壳时按钮/菜单还没渲染） */
  async frontClick(wc, script, tries, gap) {
    for (let i = 0; i < (tries || 5); i++) {
      await sleep(gap || 2200);
      if (!wc || wc.isDestroyed()) return null;
      const r = await this.js(wc.mainFrame, script, 5000);
      if (r && String(r).indexOf('ok') >= 0) return r;
    }
    return null;
  }

  /**
   * 消息页（会话接待）。
   *
   * 美团：imworkbench 是独立 SPA，直接开就能进「会话接待」；
   *       默认停在「正在接待」，而新客都躺在「全部接待」里，所以进去后切一下 tab。
   * 淘宝闪购：IM 是宿主首页右下角的浮球，独立开 im.ele.me 只会停在「加载中」——
   *       必须进后台壳 → 点浮球 → 切「全部」→ 展开历史会话。
   * 京东秒送：客服是首页右下角「客服」浮层 → 展开后切到顾客消息 tab。
   */
  showMsg(s, b, homeUrl, pk, focus) {
    const wc = this.frontShell(s, b, 'msg');
    if (pk === 'meituan') {
      const url = S.urlOf(s, 'msg') || homeUrl;
      try { wc.loadURL(url).catch(() => {}); } catch (e) {}
      const who = focus && focus.who ? String(focus.who) : '';
      setTimeout(async () => {
        await this.frontClick(wc, MT.IM_CLICK_TAB('全部接待'), 6, 2500);
        if (!who) return;
        /* 从系统弹窗点进来时，直接把这位顾客的会话点开：
           不然只停在「全部接待」列表里，还得自己找一遍 */
        const r = await this.frontClick(wc, MT.IM_CLICK_CONV(who), 4, 1800);
        this.diag(s, 'front-msg: 定位会话', who, r ? 'ok' : 'miss');
      }, 4000);
      return true;
    }
    if (!homeUrl) return false;
    try { wc.loadURL(homeUrl).catch(() => {}); } catch (e) {}
    if (pk === 'eleme') {
      setTimeout(async () => {
        await sleep(5000);
        if (!wc || wc.isDestroyed()) return;
        await this.js(wc.mainFrame, ELEME.IM_OPEN_JS, 5000);
        await sleep(3500);
        await this.js(wc.mainFrame, ELEME.IM_ALL_JS, 5000);
        await sleep(2000);
        await this.js(wc.mainFrame, ELEME.IM_HIST_JS, 5000);
        this.diag(s, 'front-msg: 淘宝闪购面板已打开');
      }, 0);
      return true;
    }
    setTimeout(async () => {
      await sleep(4500);
      if (!wc || wc.isDestroyed()) return;
      await this.js(wc.mainFrame, JD.JD_IM_OPEN_JS, 6000);
      await sleep(3500);
      await this.js(wc.mainFrame, JD.JD_IM_TAB_JS, 6000);
      this.diag(s, 'front-msg: 京东客服面板已打开');
    }, 0);
    return true;
  }

  /**
   * 淘宝闪购订单页。
   * 「订单查询」在后台壳里，左侧菜单还在；直接开子路由经常白屏，
   * 所以先进壳再点菜单，点不到才退回直开那条地址。
   */
  showElemeOrder(s, b, homeUrl, orderUrl) {
    const wc = this.frontShell(s, b, 'order');
    try { wc.loadURL(homeUrl || orderUrl).catch(() => {}); } catch (e) {}
    setTimeout(async () => {
      await sleep(5500);
      if (!wc || wc.isDestroyed()) return;
      const r = await this.frontClick(wc, P.CLICK_EXACT('订单查询'), 4, 2500);
      if (!r) {
        this.diag(s, 'front-order: 淘宝菜单未命中，直开订单路由');
        try { wc.loadURL(orderUrl).catch(() => {}); } catch (e) {}
      }
    }, 0);
    return true;
  }

  /** 京东订单页：订单查询在 iframe 里，必须先点「订单管理 → 订单查询」 */
  showJdOrder(s, b, homeUrl) {
    const wc = this.frontShell(s, b, 'order');
    try { wc.loadURL(homeUrl || 'https://store.jddj.com/').catch(() => {}); } catch (e) {}
    setTimeout(async () => {
      await sleep(5000);
      if (!wc || wc.isDestroyed()) return;
      await this.frontClick(wc, JD.JD_ORDER_NAV_JS, 4, 2500);
      await this.js(wc.mainFrame, JD.JD_ORDER_CLICK_JS, 5000);
      this.diag(s, 'front-order: 京东订单查询已点');
    }, 0);
    return true;
  }

  goKind(kind, bounds) {
    if (!this.frontId) return false;
    const s = S.byId(this.frontId);
    if (!s) return false;
    const key = ['home', 'order', 'msg', 'login'].includes(kind) ? kind : 'home';
    if (key === this.frontKind) return true;
    const url = S.urlOf(s, key);
    if (!url) return false;
    const wc = this.frontView && !this.frontView.webContents.isDestroyed() ? this.frontView.webContents : null;
    if (!wc) return this.show(this.frontId, key, bounds);
    this.frontKind = key;
    try { this.frontView.setBounds(bounds || visibleBounds(this.win.getSize())); } catch (e) {}
    const homeUrl = S.urlOf(s, 'home');
    if (homeUrl && RT.platformKey(s) === 'meituan' && key !== 'login') {
      this.bootShell(wc, url, homeUrl);
      if (key === 'order') {
        setTimeout(() => { if (wc && !wc.isDestroyed()) this.autoRange7d(wc, s); }, 8000);
      }
      return true;
    }
    const hashRoute = key === 'order' && homeUrl && url.split('#')[0] === homeUrl.split('#')[0];
    if (hashRoute) {
      try { wc.loadURL(homeUrl).catch(() => {}); } catch (e) {}
      setTimeout(() => { try { if (!wc.isDestroyed()) wc.loadURL(url).catch(() => {}); } catch (e) {} }, 1000);
    } else {
      try { wc.loadURL(url).catch(() => {}); } catch (e) {}
    }
    return true;
  }

  promote(id, bounds, kind, focus) {
    const key = kind || 'home';
    /* 已经在看这家店的同一类页面：不重建视图（重建要重新加载 5-10 秒），
       只把那位顾客的会话点开 */
    if (key === 'msg' && focus && focus.who && this.frontId === id && this.frontKind === 'msg'
        && this.frontView && !this.frontView.webContents.isDestroyed()) {
      const wc = this.frontView.webContents;
      if (bounds) { try { this.frontView.setBounds(bounds); } catch (e) {} }
      const acc = S.byId(id);
      if (acc && RT.platformKey(acc) === 'meituan') {
        this.frontClick(wc, MT.IM_CLICK_CONV(focus.who), 3, 900).catch(() => {});
      }
      return true;
    }
    return this.show(id, key, bounds, focus);
  }
  openLogin(id, bounds) { return this.show(id, 'login', bounds); }
  goHome(bounds) { return this.frontId ? this.show(this.frontId, 'home', bounds) : false; }

  resize(size) {
    if (!this.frontView || this.frontView.webContents.isDestroyed()) return;
    this.frontView.setBounds(visibleBounds(size));
  }

  /* 界面报上来的左栏实测宽度（CSS 像素 = DIP，可直接用）。
     变了就把已经贴在窗口里的平台页重贴一次，免得当场错位。 */
  setRailWidth(w) {
    const n = Math.round(Number(w) || 0);
    if (n < 24 || n > 240 || n === RAIL_W) return false;
    RAIL_W = n;
    if (this.frontView && !this.frontView.webContents.isDestroyed() && this.win) {
      try { this.frontView.setBounds(visibleBounds(this.win.getContentSize())); } catch (e) {}
    }
    return true;
  }

  injectDemo() {
    const d = require('./ledger').demoData();
    const n = this.ledger.seed(d.orders, d.messages);
    this.send('ledger', this.ledger.summary());
    return n;
  }
  clearDemo() {
    const n = this.ledger.clearDemo();
    this.send('ledger', this.ledger.summary());
    return n;
  }

  start() {
    if (this.timer) return;
    this.accounts = this.sortAccounts(S.all());
    this.cursor = 0;
    this.timer = setInterval(() => this.tick(), INTERVAL_MS);
    /* 订单扫描独立成一条线：4 秒一次纯读缓存，7 个店同时看，不再跟着 tick 一个个轮 */
    if (!this.orderTimer) this.orderTimer = setInterval(() => { this.sweepOrders(); }, ORDER_SWEEP_MS);
    this.send('ledger', this.ledger.summary());
    setTimeout(() => this.tick(), 800);
    setTimeout(() => this.warmOrderWins(), 2500);
    setTimeout(() => this.sweepOrders(), 6000);
    /* 预热节拍：6 秒建一个店的订单窗口，7 个店约 40 秒全部常驻 */
    if (!this.warmTimer) this.warmTimer = setInterval(() => this.warmOrderWins(), 3500);
    /* 自动拣货节拍：5 秒看一次待办（到点/重试由 autopick 自己判，见 autopick.js） */
    if (!this.pickTimer) this.pickTimer = setInterval(() => { try { this.pick.sweep(); } catch (e) {} }, 5000);
  }

  /** 排序：接口采集（美团）优先，首轮就能出数据；DOM 兜底的平台排后面 */
  sortAccounts(list) {
    const rank = { meituan: 0, eleme: 1, jd: 2 };
    return [...list].sort((a, b) => {
      const ra = rank[RT.platformKey(a)];
      const rb = rank[RT.platformKey(b)];
      return (ra == null ? 9 : ra) - (rb == null ? 9 : rb);
    });
  }
  stop() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    if (this.orderTimer) clearInterval(this.orderTimer);
    this.orderTimer = null;
    if (this.warmTimer) clearInterval(this.warmTimer);
    this.warmTimer = null;
    if (this.pickTimer) clearInterval(this.pickTimer);
    this.pickTimer = null;
    for (const id of [...this.slots.keys()]) this.release(id);
  }
  /** 只停轮询、不回收窗口：命令行全量抓取时用，避免把正在跑的那一轮的窗口销毁掉 */
  pauseTimer() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    if (this.orderTimer) clearInterval(this.orderTimer);
    this.orderTimer = null;
    if (this.warmTimer) clearInterval(this.warmTimer);
    this.warmTimer = null;
    if (this.pickTimer) clearInterval(this.pickTimer);
    this.pickTimer = null;
  }
  reloadAccounts() {
    this.accounts = S.all();
    this.cursor = 0;
  }
}

module.exports = { Collector, INTERVAL_MS, RAIL_W, EDGE_GAP, visibleBounds, CLICK_HOME_SCRIPT: P.CLICK_HOME_SCRIPT };
