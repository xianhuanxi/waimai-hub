'use strict';
/** 台账：抓到即入账、永久保存；同单状态变化留痕；消息去重 */
const fs = require('node:fs');
const R = require('./runtime');
const pad = (n) => String(n).padStart(2, '0');

/**
 * 把消息/订单上的时间文本解析成毫秒。与 mt.tipTs 同一套规则（这里不 require mt，
 * 台账要在任何进程里都能独立跑）：
 *   2026-11-27 21:51:43 / 11-27 21:51 / 11/06 / 10/15 / 10月15日 / 2026年10月15日 /
 *   今天 10:02 / 昨天 09:11 / 前天 08:30 / 12:30
 * 解析不出返回 0（调用方决定是丢弃还是退回入库时间）。
 */
function parseTextTime(text, now) {
  const s = String(text || '').replace(/\s+/g, ' ').trim();
  if (!s) return 0;
  const base = now ? new Date(now) : new Date();
  const at = (y, mo, d, h, mi, se) => new Date(y, mo - 1, d, h || 0, mi || 0, se || 0).getTime();
  const tail = '(?:\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?';
  let m = s.match(new RegExp('^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})' + tail));
  if (m) return at(+m[1], +m[2], +m[3], +m[4], +m[5], +m[6]);
  m = s.match(new RegExp('^(\\d{4})年(\\d{1,2})月(\\d{1,2})日' + tail));
  if (m) return at(+m[1], +m[2], +m[3], +m[4], +m[5], +m[6]);
  m = s.match(new RegExp('^(\\d{1,2})[-/](\\d{1,2})' + tail));
  if (m) {
    const y = base.getFullYear();
    const t = at(y, +m[1], +m[2], +m[3], +m[4], +m[5]);
    return t > base.getTime() + 86400000 ? at(y - 1, +m[1], +m[2], +m[3], +m[4], +m[5]) : t;
  }
  m = s.match(new RegExp('^(\\d{1,2})月(\\d{1,2})日' + tail));
  if (m) {
    const y = base.getFullYear();
    const t = at(y, +m[1], +m[2], +m[3], +m[4], +m[5]);
    return t > base.getTime() + 86400000 ? at(y - 1, +m[1], +m[2], +m[3], +m[4], +m[5]) : t;
  }
  m = s.match(/^(今天|昨天|前天)\s*(?:(\d{1,2}):(\d{2})(?::(\d{2}))?)?/);
  if (m) {
    const back = m[1] === '今天' ? 0 : m[1] === '昨天' ? 1 : 2;
    return at(base.getFullYear(), base.getMonth() + 1, base.getDate() - back, +m[2], +m[3], +m[4]);
  }
  m = s.match(/^(\d{1,2}):(\d{2})(?::(\d{2}))?$/);
  if (m) {
    const t = at(base.getFullYear(), base.getMonth() + 1, base.getDate(), +m[1], +m[2], +m[3]);
    return t > base.getTime() + 60000 ? t - 86400000 : t;
  }
  return 0;
}

/* 有一类话术只可能出自我方：系统快捷回复「请勿骚扰」、进店自动欢迎语。
   旧的三个平台各有一套判据（京东写死 false、美团按中心点过 55% 猜、淘宝只认
   .my_msg），把它们统统标成了「客」；时间文本一换 msgKey 就变了，新数据再也
   匹配不上，于是一直错着。
   这类文本本身就是最强的证据——比任何几何/留白判据都可靠，直接钉死方向。
   只认「整句就是它」或「以它开头」的长欢迎语，避免顾客明明说了一句中含
   「示例生活馆」的短句被误判。 */
function ourScript(text) {
  const t = String(text || '').trim();
  if (!t) return false;
  if (/^请勿骚扰[。.!！]?$/.test(t)) return true;
  /* 注意：顾客发商品卡片时，标题也以「示例生活馆（一店…店）」开头，
     例如「示例生活馆（一店益田假日里购物中心店） [示例品牌] 日用品」。
     只认开头不够——必须同时出现欢迎语独有的自我描述，才判定是我方。 */
  const own = /(专业\s*\d+\s*年老店|欢迎选购|全球优选|请电话联系|请咨询|静待您的选购)/;
  if (t.length >= 12 && /^欢[喜].{0,6}生活馆/.test(t) && own.test(t)) return true;
  if (t.length >= 12 && /^七年商场老店/.test(t) && own.test(t)) return true;
  return false;
}

function orderKey(o) {
  if (o.orderNo) return 'no:' + o.storeId + ':' + o.orderNo;
  return 'rw:' + o.storeId + ':' + String(o.raw || '').replace(/\s+/g, '').slice(0, 60);
}
function aliasKey(storeId, id) { return 'no:' + storeId + ':' + id; }

/**
 * 「近 N 天」的起点（毫秒）：按 N 个自然日算，含今天，所以起点是今天 0 点往前推 N-1 天。
 *
 * 为什么不再用 now - N×24h 的滚动窗口：滚动窗口跨自然日时会「一天分两次进出」——
 * 同一单 23:59 还在列表、00:01 就消失，而且两端各算各的（电脑按启动时刻、手机按清理时刻），
 * 用户看到的就是「电脑 7 单、手机 8 单」这种对不上的数字。自然日口径下整天数据一起进出，
 * 两端只要时区一致就必然一致，也好解释（「近 7 日」= 今天 + 前 6 天）。
 */
function dayStart(days) {
  const d = new Date();
  d.setHours(0, 0, 0, 0);
  const n = Number(days) > 0 ? Number(days) : 7;
  return d.getTime() - (n - 1) * 86400000;
}
function msgKey(m) {
  return 'm:' + m.storeId + ':' + (m.from || '') + ':' + (m.preview || '').slice(0, 30) + ':' + (m.timeText || '');
}
/* 会话内同一句话的指纹：**不含时间文本**。
   时间文本是会变的（列表里是「14:09」「昨天」，深读气泡里是「12-08 14:09:00」），
   旧去重键把它拼进去，于是同一条消息每抓一轮就换一个键 → 又被当成新消息播报一次。
   用户的现场：一个昨天催单的消息，播了 5 遍。 */
function msgSig(m) {
  const body = String(m && (m.content || m.preview) || '').replace(/\s+/g, '').slice(0, 60);
  return String((m && m.storeId) || '') + '|' + String((m && m.from) || '') + '|' + body;
}
/* 退货类状态：平台在这几种措辞之间来回跳，都算「这单要退/已退」 */
const REFUND_RE = /退货|退款|退单|售后|已退|取消|作废|关闭/;
function readJSON(file, fallback) {
  try { const d = JSON.parse(fs.readFileSync(file, 'utf8')); return d; }
  catch (e) { return fallback; }
}
function writeJSON(file, data) {
  try { R.ensure(file); fs.writeFileSync(file, JSON.stringify(data, null, 2), 'utf8'); return true; }
  catch (e) { return false; }
}

class Ledger {
  constructor() {
    this.orderFile = R.writable('orders.json');
    this.msgFile = R.writable('messages.json');
    this.alertFile = R.writable('alerts.json');
    this.orders = new Map();
    this.messages = new Map();
    /* 播报台账：什么已经响过了。
       和「入库」是两件事——数据可以重复合并，但一声铃只能响一次。
       落盘（alerts.json），所以重启、补抓、深读都不会把同一句话再播一遍。 */
    this.spoken = readJSON(this.alertFile, { msgs: {}, orders: {}, refunds: {} });
    if (!this.spoken.msgs) this.spoken.msgs = {};
    if (!this.spoken.orders) this.spoken.orders = {};
    if (!this.spoken.refunds) this.spoken.refunds = {};
    this._alertDirty = false;
    /* 订单别名索引：同一张单在不同通道可能拿到不同 id（列表给 wmOrderViewIdStr、
       推送只给 orderId）。记录 id → 主键，抓到时先按别名归并，避免同一单落两条。 */
    this.alias = new Map();
    const od = readJSON(this.orderFile, { orders: [] });
    for (const o of (od.orders || [])) {
      const k = orderKey(o);
      this.orders.set(k, o);
      for (const id of this.idsOf(o)) this.alias.set(aliasKey(o.storeId, id), k);
    }
    this.pruneShells();
    const md = readJSON(this.msgFile, { messages: [] });
    // 老台账只有 preview 没有 content：补上，界面才不会出现「undefined」气泡
    for (const m of (md.messages || [])) this.messages.set(msgKey(m), m.content ? m : { ...m, content: m.preview || '' });
    this.dedupeMessages();
    this.assignSeq(false);
    this.clearStaleUnread();
    this.seedSpoken();
  }

  /* ---------------- 播报台账：一声铃只响一次 ---------------- */

  /**
   * 首次启动（或老版本升级上来）把库里已有的消息/订单记成「已播过」。
   * 不做这一步，升级后第一轮会把整库都当成新消息再响一遍 —— 正是用户说的
   * 「昨天忘了回的消息，被抓了多次也播了多次」。
   */
  seedSpoken() {
    let n = 0;
    for (const m of this.messages.values()) {
      const sig = msgSig(m);
      if (!this.spoken.msgs[sig]) {
        this.spoken.msgs[sig] = { ts: Number(m.ts || 0) || 0, at: Date.now(), seed: 1 };
        n++;
      }
    }
    for (const o of this.orders.values()) {
      const k = orderKey(o);
      if (!this.spoken.orders[k]) { this.spoken.orders[k] = { at: Date.now(), seed: 1 }; n++; }
      if (REFUND_RE.test(String(o.status || '')) && !this.spoken.refunds[k]) {
        this.spoken.refunds[k] = { at: Date.now(), seed: 1 };
        n++;
      }
    }
    if (n) this._alertDirty = true;
    this.saveAlerts(true);
  }

  saveAlerts(force) {
    if (!this._alertDirty && !force) return false;
    /* 只留 30 天：播报台账是「刚才响过什么」的短期记忆，不是永久档案 */
    const cut = Date.now() - 30 * 86400000;
    for (const bag of [this.spoken.msgs, this.spoken.orders, this.spoken.refunds]) {
      for (const k of Object.keys(bag)) {
        if ((Number(bag[k] && bag[k].at) || 0) < cut) delete bag[k];
      }
    }
    this._alertDirty = false;
    return writeJSON(this.alertFile, { savedAt: Date.now(), ...this.spoken });
  }

  /**
   * 这条消息值不值得响铃。
   *
   * 规则（按顺序）：
   *  1. 同一会话、同一句话，历史上没播过 → 播；
   *  2. 播过、且当时也没有时间戳 → 不播（同一句没时间的话永远只播一次）；
   *  3. 播过、现在有时间戳、当时没有 → 只是「摘要升级成气泡」，记下时间戳，不播；
   *  4. 两次时间戳相差 ≤30 分钟 → 不播（同一句被重复抓到）；
   *  5. 时间戳差得更远 → 顾客隔了很久又说了同一句，正常播。
   */
  canSpeakMsg(m) {
    const sig = msgSig(m);
    const prev = this.spoken.msgs[sig];
    const ts = Number(m.ts || 0) || 0;
    if (!prev) return true;
    const prevTs = Number(prev.ts || 0) || 0;
    if (!prevTs) {
      if (ts) { prev.ts = ts; this._alertDirty = true; }
      return false;
    }
    if (!ts) return false;
    return Math.abs(ts - prevTs) > 30 * 60 * 1000;
  }

  markSpokenMsg(m) {
    this.spoken.msgs[msgSig(m)] = { ts: Number(m.ts || 0) || 0, at: Date.now() };
    this._alertDirty = true;
  }

  /** 同一张单 30 分钟内只响一次（别名/空壳重抓会重复触发） */
  canSpeakOrder(o) {
    const prev = this.spoken.orders[orderKey(o)];
    return !prev || Date.now() - (Number(prev.at) || 0) > 30 * 60 * 1000;
  }

  markSpokenOrder(o) {
    this.spoken.orders[orderKey(o)] = { at: Date.now() };
    this._alertDirty = true;
  }

  /** 退货/取消：同一张单只提醒一次，之后状态再跳也不重复响 */
  canSpeakRefund(o) {
    return !this.spoken.refunds[orderKey(o)];
  }

  markSpokenRefund(o) {
    this.spoken.refunds[orderKey(o)] = { at: Date.now() };
    this._alertDirty = true;
  }

  /**
   * 清掉「很久以前」的未读红点（只动 unread，不动 handled）。
   *
   * 旧版把补抓到的 7 天历史单一律标成未读，界面上「最新提醒」整片飘红，
   * 看起来就是"又把出过的单弹了一遍"。刚刚发生的（30 分钟内）保留红点，
   * 更早的一律视为已看过 —— 用户不可能对着三天前的单还有"未读"概念。
   */
  clearStaleUnread() {
    const cut = Date.now() - 30 * 60 * 1000;
    let changed = false;
    for (const o of this.orders.values()) {
      if (o.unread && Number(o.ts || 0) && Number(o.ts) < cut) { o.unread = 0; changed = true; }
    }
    for (const m of this.messages.values()) {
      /* 我方说的话永远不该是「未读」：旧版把我方自动回复也标红了，
         升级上来先清一遍，免得列表里一直挂着「自己没看自己说的话」。 */
      if (m.unread && m.mine === true) { m.unread = 0; changed = true; }
      if (m.unread && Number(m.ts || 0) && Number(m.ts) < cut) { m.unread = 0; changed = true; }
    }
    if (changed) {
      try { this.save(); } catch (e) {}
    }
  }

  /**
   * 合并「同一条消息被读了两遍」的重复行。
   *
   * 现场是这样：同一条自动回复，一轮读到的时间提示只有「11:58」，下一轮变成
   * 「12-02 11:58:51」。去重键用 timeText 拼，于是同一句话落了两行 ——
   * 一行按摘要记成「客」、一行按气泡记成「我」，用户看到的就是「很多标错了」。
   *
   * 现在时间文本统一由 ts 生成（collector.stampText），新数据不会再裂开；
   * 这个函数负责把**已经裂开的旧数据**收回一行：
   * 同店 + 同顾客 + 同内容 → 只留信息更全的那一行（有绝对时间优先，
   * 其次是方向判得出来的那行）。
   */
  dedupeMessages() {
    const key = (m) => String(m.storeId) + '|' + (m.from || '') + '|'
      + String(m.content || m.preview || '').replace(/\s+/g, '').slice(0, 60);
    const best = new Map();
    for (const [k, m] of this.messages) {
      const dk = key(m);
      const cur = best.get(dk);
      if (!cur) { best.set(dk, [k, m]); continue; }
      const score = (x) => (Number(x.ts) > 0 ? 2 : 0)
        + (x.tsGuess === true ? 0 : 2)          // 气泡自己的时间 > 推算出来的时间
        + (typeof x.mine === 'boolean' ? 1 : 0) + (x.listOnly ? 0 : 1);
      const curScore = score(cur[1]);
      const myScore = score(m);
      if (myScore > curScore
          || (myScore === curScore && Number(m.ts || 0) > Number(cur[1].ts || 0))) {
        best.set(dk, [k, m]);
      }
    }
    let removed = 0;
    for (const [dk, [keepKey]] of best) {
      for (const [k, m] of [...this.messages]) {
        if (k === keepKey) continue;
        if (key(m) !== dk) continue;
        this.messages.delete(k);
        removed++;
      }
    }
    /* 顺手扫掉「不是人说的话」的行：京东 IM 的「您有0条新订单」「总账号」。
       老版本已经把这类行写进台账了，只加过滤不够，得清一次。 */
    for (const [k, m] of [...this.messages]) {
      const t = String((m.from || '') + String(m.content || m.preview || ''));
      if (/您有\s*\d+\s*条新订单/.test(t)
          || String(m.from || '').trim() === '总账号'
          || String(m.content || m.preview || '').trim() === '总账号') {
        this.messages.delete(k);
        removed++;
      }
    }
    if (removed) {
      try { this.save(); } catch (e) {}
      try { console.log('[dedupe] 合并/清理消息 ' + removed + ' 条'); } catch (e) {}
    }

    /* 方向纠偏一次：把历史上被我方话术判错的行改回来。
       只做 false → true 单向，绝不把已经是我方的行翻成顾客。 */
    let fixed = 0;
    for (const [, m] of this.messages) {
      if (m.mine === true) continue;
      if (ourScript(m.content || m.preview)) { m.mine = true; fixed++; }
    }
    if (fixed) {
      try { this.save(); } catch (e) {}
      try { console.log('[dedupe] 纠正方向 ' + fixed + ' 条（我方话术）'); } catch (e) {}
    }
    return removed;
  }

  /** 一个订单所有能当身份用的 id */
  idsOf(o) {
    const out = [];
    for (const v of [o.orderNo, ...(o.altIds || [])]) {
      const s = String(v == null ? '' : v).trim();
      if (s && !out.includes(s)) out.push(s);
    }
    return out;
  }

  /**
   * 清掉历史上已经被写进来的「空壳单」：只有单号/店铺，没有时间、顾客、商品、金额。
   * 这是旧版解析把推送里的纯引用节点当订单留下的，用户在列表里看到的就是一行「2# — —」。
   */
  pruneShells() {
    let n = 0;
    for (const [k, o] of [...this.orders]) {
      if (o.demo) continue;
      const empty = !o.time && !o.customer && !(o.items || []).length && !o.actualPaid && !o.estimatedIncome && !o.status;
      if (empty) { this.orders.delete(k); n++; }
    }
    if (n) {
      for (const [id, k] of [...this.alias]) if (!this.orders.has(k)) this.alias.delete(id);
      this.save();
    }
    return n;
  }

  /**
   * 生成「骑手找单用的 1#/2#/3#」当日顺序号。
   * 平台自带 dayseq（美团）优先；没有的（淘宝闪购/京东）按门店+日期+下单时间补号。
   * 只写 seq 字段，长平台单号继续留在台账里做去重，不占列表版面。
   */
  assignSeq(saveIt) {
    const groups = new Map();
    for (const o of this.orders.values()) {
      const day = this.dayOf(o);
      if (!day) continue;
      const k = String(o.storeId || '') + '|' + String(o.platform || '') + '|' + day;
      if (!groups.has(k)) groups.set(k, []);
      groups.get(k).push(o);
    }
    let changed = false;
    for (const arr of groups.values()) {
      arr.sort((a, b) => this.stampOf(a) - this.stampOf(b));
      let max = 0;
      for (const o of arr) {
        const d = Number(o.dayseq);
        if (d > 0) max = Math.max(max, d);
      }
      for (const o of arr) {
        let n = Number(o.dayseq);
        if (!(n > 0)) n = ++max;
        if (Number(o.seq) !== n) { o.seq = n; changed = true; }
      }
    }
    if (changed && saveIt !== false) this.save();
    return changed;
  }

  dayOf(o) {
    const t = String(o.time || '');
    const m = t.match(/(\d{4}-)?(\d{1,2})-(\d{1,2})/);
    if (m) return (m[1] ? m[1] : '') + pad(m[2]) + '-' + pad(m[3]);
    const ts = Number(o.ts) || Number(o.firstSeen);
    if (!ts) return '';
    const d = new Date(ts > 1e12 ? ts : ts * 1000);
    return pad(String(d.getMonth() + 1)) + '-' + pad(String(d.getDate()));
  }

  /**
   * 订单「真实发生时间」：平台给的下单时间戳优先，其次按 o.time 文本解析，
   * 都读不出来才退回首次抓取时间。
   *
   * 【为什么必须单独有这一个函数】早期版本用 firstSeen/lastSeen（抓取时间）判
   * 「近 7 日」，后果就是 11 月 29 日那轮全量把 30 天历史抓进来之后，10 月底、
   * 11 月初的单在界面上永远算「3 天前」，一直赖在近 7 日列表里清不掉。
   * 现在列表、清理、排序三处全部只认这个函数。
   */
  eventAt(o) {
    let ts = Number(o.ts);
    if (ts > 0) return ts > 1e12 ? ts : ts * 1000;
    const t = String(o.time || '');
    // 支持 "11-27 21:51" / "2026-11-27 21:51"
    const m = t.match(/(?:(\d{4})-)?(\d{1,2})-(\d{1,2})\s+(\d{1,2}):(\d{2})/);
    if (m) {
      const now = new Date();
      const y = m[1] ? Number(m[1]) : now.getFullYear();
      const d = new Date(y, Number(m[2]) - 1, Number(m[3]), Number(m[4]), Number(m[5]), 0, 0);
      // 元月看到「12-31」说明是去年下的单
      if (!m[1] && d.getTime() > now.getTime() + 86400000) d.setFullYear(y - 1);
      return d.getTime();
    }
    return Number(o.firstSeen) || 0;
  }

  /** 兼容老调用点 */
  stampOf(o) { return this.eventAt(o); }

  /**
   * 消息「真实发送时间」。
   *
   * 优先采集端解析好的 ts（毫秒）；老台账/解析失败的只有 timeText 文本
   * （"11/06"、"10/15"、"11-27 21:51:43"、"今天 10:02"），必须再按文本解析一次 ——
   * 否则会退回 firstSeen（入库时间），11 月补历史时抓到的 7 月消息就永远算「刚刚」，
   * 这正是「7 天列表里出现 7/8/9/10 月消息」的直接原因。
   * 日期都读不出来时才退回 firstSeen。
   */
  msgAt(m) {
    const ts = Number(m.ts) || 0;
    if (ts > 0) return ts > 1e12 ? ts : ts * 1000;
    const t = parseTextTime(m.timeText);
    if (t) return t;
    return Number(m.firstSeen) || 0;
  }

  getOrder(k) { return this.orders.get(k) || null; }

  ingest(got, opts) {
    const newOrders = [], newMessages = [], statusChanges = [];
    // 只有增量快采抓到的才算「新单/新消息」：全量补 30 天历史不响铃、不标红。
    const mark = !!(opts && opts.mark);
    let dataChanged = false;   // 老订单字段被新解析结果修正时也要落盘，否则重启后又变回错的
    for (const o of (got.orders || [])) {
      const ids = this.idsOf(o);
      /* 先用别名找回同一张单：命中就并到老记录上，不再当作新单（既不重复入库，也不再弹一次窗） */
      let k = orderKey(o);
      for (const id of ids) {
        const hit = this.alias.get(aliasKey(o.storeId, id));
        if (hit && this.orders.has(hit)) { k = hit; break; }
      }
      const prev = this.orders.get(k);
      if (!prev) {
        this.orders.set(k, { ...o, unread: mark ? 1 : 0, firstSeen: Date.now(), lastSeen: Date.now(), statusHistory: [{ status: o.status, at: Date.now() }] });
        newOrders.push(o);
      } else {
        const changed = o.status && o.status !== prev.status;
        // 只覆盖非空新值：平台 reload 到「没有找到订单」瞬时态时，不能把已抓到的顾客/电话/商品清空
        const merged = { ...prev };
        for (const [key, val] of Object.entries(o)) {
          if (key === 'orderNo' || key === 'altIds') continue;   // 主键与别名另外合并，不能被另一个 id 覆盖
          if (val === '' || val === null || val === undefined) continue;
          if (Array.isArray(val) && !val.length) continue; // 空数组同样不能覆盖已抓到的明细
          merged[key] = val;
        }
        merged.altIds = [...new Set([...(prev.altIds || []), ...(o.altIds || []), prev.orderNo, o.orderNo].filter(Boolean))];
        merged.firstSeen = prev.firstSeen;
        merged.lastSeen = Date.now();
        merged.statusHistory = changed ? [...(prev.statusHistory || []), { status: o.status, at: Date.now() }] : (prev.statusHistory || []);
        const strip = (x) => { const y = { ...x }; delete y.firstSeen; delete y.lastSeen; delete y.statusHistory; return JSON.stringify(y); };
        if (strip(prev) !== strip(merged)) dataChanged = true;
        this.orders.set(k, merged);
        /* 状态真的变了（尤其跳到「顾客申请退货 / 订单取消」）→ 交给采集器播报。
           这里只报事实，判不判定成退货由调用方按 REFUND_RE 过滤。 */
        if (changed) statusChanges.push({ order: merged, from: String(prev.status || ''), to: String(o.status || '') });
      }
      for (const id of this.idsOf(this.orders.get(k))) this.alias.set(aliasKey(o.storeId, id), k);
    }
    /* 深读过的会话，就不再保留「列表摘要」那条了。
       摘要是「最后一句」的复印件，时间只有一个「11/30」，方向也判不出来 ——
       留着就会和真实气泡并存，一条标「客」一条标「我」。 */
    const convKeyOf = (m) => String(m.storeId) + '|' + (m.from || '');
    const deepConvs = new Set((got.messages || []).filter((m) => !m.listOnly).map(convKeyOf));
    /* 被删掉的摘要，把「会话+内容」指纹记下来：
       同一句话的气泡顶上来的那一刻，不能算新消息（否则深读一次就响一次）。 */
    const droppedSigs = new Set();
    const droppedRows = new Map();
    if (deepConvs.size) {
      for (const [k, row] of [...this.messages]) {
        if (row && row.listOnly && deepConvs.has(convKeyOf(row))) {
          droppedSigs.add(msgSig(row));
          droppedRows.set(msgSig(row), row);
          this.messages.delete(k);
          dataChanged = true;
        }
      }
    }

    /* 「只有摘要」的那条消息，等深读拿到气泡后被对上号时不要重复入账：
       摘要是 timeText 形如「23:35」，气泡是「12-01 23:35:31」，msgKey 不一样，
       不去重就会一条消息出现两次（一条标客、一条标我）。 */
    const loose = (m) => String(m.storeId) + ':' + (m.from || '') + ':'
      + String(m.preview || m.content || '').slice(0, 30);
    const looseIdx = new Map();
    for (const [key, row] of this.messages) {
      if (row && row.listOnly) looseIdx.set(loose(row), key);
    }
    /* 同一会话同一句话的索引（不含时间文本）。
       时间文本是变量：列表里是「14:09」，隔天变「昨天」，深读气泡是「12-08 14:09:00」。
       不去重就会把同一句顾客消息落成 3 行，每行各响一次铃。 */
    const sigIdx = new Map();
    for (const [key, row] of this.messages) {
      if (row) sigIdx.set(msgSig(row), key);
    }
    /* 我方发过的话：会话列表摘要里出现同一句，八成就是客服刚回出去的那句被列表读到了。
       淘宝闪购的快采只读列表摘要、没有左右对齐信息，靠这条把「自己说的话」认回来，
       否则「客服回复顾客」会被当成「顾客来新消息」再响一次。 */
    const ourIdx = new Set();
    for (const [, row] of this.messages) {
      if (row && row.mine === true) {
        ourIdx.add(String(row.storeId) + '|' + String(row.from || '') + '|'
          + String(row.content || row.preview || '').replace(/\s+/g, '').slice(0, 40));
      }
    }
    for (const m of (got.messages || [])) {
      /* 京东 IM 会把「您有0条新订单」「总账号」这种计数行当成一条会话解析出来，
         它不是谁说的话，进台账只会变成一条假消息（还会响一次提醒）。 */
      const junkText = String((m.from || '') + String(m.content || m.preview || ''));
      if (/您有\s*\d+\s*条新订单/.test(junkText)) continue;
      if (String(m.from || '').trim() === '总账号' || String(m.content || '').trim() === '总账号') continue;
      /* 我方固定话术：不等几何判据，直接定方向（快捷回复/自动欢迎语） */
      if (ourScript(m.content || m.preview)) m.mine = true;
      /* 列表摘要没有左右对齐信息：这句话我们刚才自己发过 → 认成我方，不响铃 */
      if (m.mine !== true && m.listOnly) {
        const own = String(m.storeId) + '|' + String(m.from || '') + '|'
          + String(m.content || m.preview || '').replace(/\s+/g, '').slice(0, 40);
        if (ourIdx.has(own)) m.mine = true;
      }
      let k = msgKey(m);
      const upgrade = looseIdx.get(loose(m));
      if (!m.listOnly && upgrade && !this.messages.has(k)) {
        /* 用气泡里的真实内容/时间/方向升级原来那条摘要 */
        const row = this.messages.get(upgrade);
        row.content = m.content || row.content;
        row.preview = m.preview || row.preview;
        row.timeText = m.timeText || row.timeText;
        if (m.ts) row.ts = m.ts;
        if (typeof m.mine === 'boolean') row.mine = m.mine;
        row.listOnly = false;
        looseIdx.delete(loose(m));
        sigIdx.set(msgSig(row), upgrade);
        dataChanged = true;
        continue;
      }
      /* 同一句已经被抓过（只是时间文本变了）→ 合并进老行，**不算新消息**。
         例外：两边都有确切时间且相差超过 30 分钟 —— 那是顾客隔了很久又说了一遍同样的话，
         必须算一条新消息（否则「在吗」「在吗」只会提醒一次）。
         但「时间」本身可能是推算出来的（气泡没有自己的时间提示，采集端沿用上一条/会话行），
         这种 tsGuess 的时间不能拿来当「隔了很久」的证据，否则同一句话会被反复入库。
         unread 保持原样，避免「用户已经在别处处理过了，App 又把它标成未读」。 */
      const sameKey = sigIdx.get(msgSig(m));
      const sameRow = sameKey ? this.messages.get(sameKey) : null;
      const nTs = Number(m.ts || 0) || 0;
      const rTs = Number(sameRow && sameRow.ts || 0) || 0;
      const guessed = m.tsGuess === true || Boolean(sameRow && sameRow.tsGuess === true);
      const farApart = Boolean(nTs && rTs && Math.abs(nTs - rTs) > 30 * 60 * 1000);
      if (sameRow && (guessed || !farApart)) {
        const row = sameRow;
        if (m.tsGuess !== true && nTs) {
          /* 真实时间优先：把推算出来的时间改成气泡自己带的 */
          row.ts = nTs; row.timeText = m.timeText || row.timeText; row.tsGuess = false;
        } else if (nTs && !rTs) {
          row.ts = nTs; row.timeText = m.timeText || row.timeText;
        } else if (m.listOnly === false && row.listOnly) {
          row.timeText = m.timeText || row.timeText;
        }
        if (!m.listOnly && row.listOnly) { row.content = m.content || row.content; row.preview = m.preview || row.preview; row.listOnly = false; }
        if (typeof m.mine === 'boolean' && m.mine !== row.mine) row.mine = m.mine;
        dataChanged = true;
        continue;
      }
      const prev = this.messages.get(k);
      if (!prev) {
        // 优先用采集端给的时序（同一批深读的 5 条按真实先后排列），没有才用入库时间
        const sig = msgSig(m);
        const old = droppedRows.get(sig);
        /* 我方自己发出去的话（客服在平台窗口里回的）同样要入库——
           聊天记录得完整；但它不是「顾客来了新消息」：
           不标红、不计入 newMessages，采集器也就不会为它响铃/念出来。
           用户的现场：客服回完顾客，电脑端又弹一条「新消息」，念的还是自己刚说的话。 */
        const unread = m.mine === true ? 0 : (old ? (old.unread ? 1 : 0) : (mark ? 1 : 0));
        this.messages.set(k, { ...m, unread, firstSeen: Number(m.firstSeen) || (old && old.firstSeen) || Date.now() });
        sigIdx.set(sig, k);
        /* 顶上来的是一分钟前那条摘要的同一句话 → 这是升级，不是新消息 */
        if (!droppedSigs.has(sig) && m.mine !== true) newMessages.push(m);
      } else if (typeof m.mine === 'boolean' && prev.mine !== m.mine) {
        /* 已经入库的老消息也更新方向：不然「修好判定之前抓到的那几天」会一直标错，
           用户升级后看到的还是旧标签，等于没修。只改 mine，不动内容和时间。 */
        prev.mine = m.mine;
        dataChanged = true;
      }
    }
    if (newOrders.length) this.assignSeq(false);
    if (newOrders.length || newMessages.length || dataChanged) this.save();
    this.saveAlerts();
    return { newOrders, newMessages, statusChanges };
  }

  /** 点开订单/消息后消红点：只改标记，不碰 handled（不把订单变灰） */
  markRead(kind, keys) {
    const map = kind === 'order' ? this.orders : this.messages;
    let changed = false;
    for (const k of (keys || [])) {
      const row = map.get(k);
      if (row && row.unread) { row.unread = 0; changed = true; }
    }
    if (changed) this.save();
    return changed;
  }

  /** 星标收藏（与手机版一致：点亮后不受 7 天窗口淘汰，列表永远留着这一单） */
  setStar(kind, key, on) {
    const map = kind === 'order' ? this.orders : this.messages;
    const row = map.get(key);
    if (!row) return false;
    row.star = !!on;
    this.save();
    return true;
  }

  save() {
    writeJSON(this.orderFile, { savedAt: Date.now(), count: this.orders.size, orders: [...this.orders.values()] });
    writeJSON(this.msgFile, { savedAt: Date.now(), count: this.messages.size, messages: [...this.messages.values()] });
  }

  orderCount() { return this.orders.size; }
  msgCount() { return this.messages.size; }

  /* 统一按「真实发生时间」降序：时间越近越靠上。
     二级键用单号/消息键，避免同一分钟内多单靠插入顺序排（补抓一次就会抖）。
     不再用 lastSeen 兜底——那是「最后一次抓到」的时间，补抓会把老单顶到最前。 */
  listOrders() {
    return [...this.orders.values()].sort((a, b) => {
      const d = this.eventAt(b) - this.eventAt(a);
      if (d) return d;
      return String(b.no || b.orderNo || b.id || '').localeCompare(String(a.no || a.orderNo || a.id || ''));
    });
  }
  listMessages() {
    return [...this.messages.values()].sort((a, b) => {
      const d = this.msgAt(b) - this.msgAt(a);
      if (d) return d;
      const ka = String(a.key || a.id || ((a.from || '') + '|' + (a.preview || '')));
      const kb = String(b.key || b.id || ((b.from || '') + '|' + (b.preview || '')));
      return kb.localeCompare(ka);
    });
  }
  /** 近 7 日订单：台账本身永久保留，列表只展示窗口内订单（按真实下单时间） */
  listRecentOrders(days) {
    const cutoff = dayStart(days || 7);
    return this.listOrders()
      .filter((o) => this.eventAt(o) >= cutoff || o.star)
      .sort((a, b) => (this.eventAt(b) - this.eventAt(a))
        || String(b.no || b.orderNo || b.id || '').localeCompare(String(a.no || a.orderNo || a.id || '')));
  }
  /** 近 7 日消息：按消息本身的发送时间筛，抓取时间只做兜底 */
  listRecentMessages(days) {
    const cutoff = dayStart(days || 7);
    return this.listMessages()
      .filter((m) => this.msgAt(m) >= cutoff)
      .sort((a, b) => (this.msgAt(b) - this.msgAt(a))
        || String(b.key || b.id || ((b.from || '') + '|' + (b.preview || '')))
             .localeCompare(String(a.key || a.id || ((a.from || '') + '|' + (a.preview || '')))));
  }

  /** 演示数据：只在本地台账里造，不碰任何平台；demo:true 便于一键清除 */
  seed(orders, messages) {
    let n = 0;
    for (const o of (orders || [])) {
      const k = orderKey(o);
      if (this.orders.has(k)) continue;
      this.orders.set(k, o); n++;
    }
    for (const m of (messages || [])) {
      const k = msgKey(m);
      if (this.messages.has(k)) continue;
      this.messages.set(k, m); n++;
    }
    this.save();
    return n;
  }

  clearDemo() {
    let n = 0;
    for (const [k, o] of [...this.orders]) if (o.demo) { this.orders.delete(k); n++; }
    for (const [k, m] of [...this.messages]) if (m.demo) { this.messages.delete(k); n++; }
    this.save();
    return n;
  }

  /** 清空全部台账（「重新抓取」用）：返回清掉多少条，账号与登录态不受影响 */
  clearAll() {
    const n = { orders: this.orders.size, messages: this.messages.size };
    this.orders.clear();
    this.messages.clear();
    this.save();
    return n;
  }

  /**
   * 删掉 7 天前的订单与消息。
   *
   * 一律按「真实发生时间」判断，不看抓取时间 —— 这正是旧版清不掉历史的原因：
   * 11-29 那轮把 30 天数据抓进来后，11 月初的单 lastSeen 被刷成 11-29，
   * max(lastSeen, 下单时间) 永远大于 cutoff，于是「清理说没到期、列表说在窗口内」，
   * 两边一起骗人。现在两处都用同一个 eventAt/msgAt。
   */
  pruneOlderThan(days) {
    // 与 listRecentOrders 同一个 dayStart：差一天的口径迟早会变成「列表有、清理删」的鬼故事
    const cutoff = dayStart(days || 7);
    let o = 0, m = 0;
    for (const [k, x] of [...this.orders]) {
      if (x.star) continue;
      const t = this.eventAt(x);
      if (t > 0 && t < cutoff) { this.orders.delete(k); o++; }
    }
    for (const [k, x] of [...this.messages]) {
      if (x.star) continue;
      const t = this.msgAt(x);
      if (t > 0 && t < cutoff) { this.messages.delete(k); m++; }
    }
    if (o || m) {
      for (const [id, k] of [...this.alias]) if (!this.orders.has(k)) this.alias.delete(id);
      this.save();
    }
    return { orders: o, messages: m };
  }

  summary() {
    return {
      at: Date.now(),
      orders: this.listOrders(),
      messages: this.listMessages(),
      recentOrders: this.listRecentOrders(7),
      recentMessages: this.listRecentMessages(7),
    };
  }
}

function demoData() {
  const now = Date.now();
  const day = 86400000;
  const S = [
    { id: 'demo-mt', name: '一店', platform: 'meituan' },
    { id: 'demo-tb', name: '四店', platform: 'eleme' },
    { id: 'demo-jd', name: '三店', platform: 'jd' },
  ];
  const P = [
    '[示例商品A] 日用百货组合装',
    '[示例商品B] 家庭清洁湿巾 3 包装',
    '[示例商品C] 便携收纳盒 大号',
    '[示例商品D] 一次性洗脸巾 6 包装',
    '[示例商品E] 迷你小夜灯 便携款',
  ];
  const orders = [];
  const plan = [
    { d: 0, h: 0.2, items: [[4, 1], [1, 1], [2, 1]], qty: 3, reserve: true, note: '放门口，不用敲门' },
    { d: 0, h: 1.4, items: [[2, 3]], qty: 3, note: '' },
    { d: 0, h: 3.1, items: [[0, 1], [3, 2]], qty: 3, note: '需要黑色袋子' },
    { d: 1, h: -2.2, items: [[1, 1]], qty: 1, note: '' },
    { d: 1, h: -5.6, items: [[2, 1], [4, 1]], qty: 2, note: '电话联系，别放驿站' },
    { d: 2, h: -1.1, items: [[3, 1]], qty: 1, note: '' },
    { d: 2, h: -8.3, items: [[0, 2], [1, 1], [2, 1], [4, 1]], qty: 5, note: '尽快送达' },
    { d: 3, h: -3.5, items: [[1, 2]], qty: 2, note: '' },
    { d: 3, h: -6.4, items: [[4, 1], [2, 1]], qty: 2, reserve: true, note: '' },
    { d: 4, h: -2.8, items: [[2, 1]], qty: 1, note: '放前台' },
    { d: 5, h: -4.9, items: [[0, 1], [3, 1]], qty: 2, note: '' },
    { d: 6, h: -2.1, items: [[1, 1], [2, 2]], qty: 3, note: '不要发票' },
  ];
  const names = ['张先生(先生)', '王女士', '张先生', '刘女士', '赵先生', '陈女士', '孙先生', '周女士', '吴先生', '郑女士', '冯先生', '何女士'];
  const addr = [
    '示例市示例区示例路 1 号 示例小区 3 栋 2 单元 2203',
    '示例市示例区示例路 2 号 示例小区 5 栋 1 单元 802',
    '示例市示例区示例路 3 号 示例小区 7 栋 3 单元 1601',
    '示例市示例区示例路 4 号 示例小区 2 栋 1 单元 1102',
  ];
  plan.forEach((p, i) => {
    const s = S[i % S.length];
    const t = now - p.d * day - Math.abs(p.h) * 3600000;
    const store = S.find((x) => x.id === s.id);
    const items = p.items.map(([pi, q]) => ({ name: P[pi], qty: q }));
    const amt = (18 + i * 7.3 + items.reduce((n, x) => n + x.qty, 0) * 5.5).toFixed(2);
    const hh = new Date(t), pad = (x) => String(x).padStart(2, '0');
    orders.push({
      storeId: s.id, storeName: store.name, platform: s.platform,
      // 单号用 16 位以内的安全整数再拼：超过 2^53 的大数相加会丢精度，12 条会算出同一个号
      orderNo: 'DEMO' + String(44024073631155 + i * 137),
      time: pad(hh.getMonth() + 1) + '-' + pad(hh.getDate()) + ' ' + pad(hh.getHours()) + ':' + pad(hh.getMinutes()),
      customer: names[i], phone: '181' + String(49381300 + i * 7).slice(0, 8) + '_' + String(9200 + i),
      address: addr[i % addr.length], note: p.note,
      productName: items.map((x) => x.name).join(' / '), productItems: items, qty: p.qty,
      estimatedIncome: amt, actualPaid: (Number(amt) + 3.2).toFixed(2), barcode: '69' + (1000000 + i * 37),
      isReserve: !!p.reserve, status: '已完成',
      firstSeen: t, lastSeen: t, demo: true,
      statusHistory: [{ status: '已完成', at: t }],
    });
  });

  const conv = [
    { from: '王女士', s: 0, unread: 2, tail: ['你们这个环可以配大一点的吗', '52mm感觉有点小'] },
    { from: '张先生', s: 1, unread: 1, tail: ['几点能送到？有点急'] },
    { from: '刘女士', s: 2, unread: 1, tail: ['要多一层包装，别写商品名'] },
    { from: '陈女士', s: 0, unread: 0, tail: ['好的，谢谢'] },
  ];
  const messages = [];
  conv.forEach((c, ci) => {
    const s = S[c.s];
    c.tail.forEach((text, ti) => {
      const t = now - ci * 5400000 - (c.tail.length - ti) * 600000;
      const hh = new Date(t), pad = (x) => String(x).padStart(2, '0');
      messages.push({
        storeId: s.id, storeName: s.name, platform: s.platform,
        from: c.from, user: c.from, content: text, preview: text.slice(0, 40),
        timeText: pad(hh.getHours()) + ':' + pad(hh.getMinutes()),
        raw: c.from + ' ' + text, deep: c.tail.length > 1,
        firstSeen: t, demo: true,
      });
    });
  });
  return { orders, messages };
}

module.exports = { Ledger, orderKey, msgKey, msgSig, REFUND_RE, demoData, dayStart };
