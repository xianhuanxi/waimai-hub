'use strict';
/**
 * 美团商家后台适配层（v2.5）
 *
 * 数据来源全部是「平台页面自己发出的接口响应」：
 *   订单列表 POST /gw/api/unified/r/order/list/page/history  → data.orderList[]
 *   新单轮询 POST /gw/api/unified/r/order/list/interval
 * 页面操作只做「筛选条件」：点日历图标 → 点起止日期，让页面自己带签名去查。
 *
 * 实测：默认停在「今日」，页面只有「今日/昨日/自定义区间」三种，没有「近7日」按钮，
 * 所以旧版一直只能抓到当天、且经常 0 单。
 */

const { SIDE_FN } = require('./side');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/* ---------------- 页面脚本（纯函数，可单测） ---------------- */

/** 订单业务 iframe 相对顶层窗口的偏移 */
const ORDER_FRAME_RECT = `(function(){
  var best = null;
  var frs = [].slice.call(document.querySelectorAll('iframe'));
  for (var i = 0; i < frs.length; i++) {
    var r = frs[i].getBoundingClientRect();
    if (r.width < 500 || r.height > 3000) { /* keep */ }
    if (r.width < 400 || r.height < 300) continue;
    if (!best || r.width * r.height > best.w * best.h) best = { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) };
  }
  return JSON.stringify(best);
})()`;

/** 日历图标坐标（在订单页内） */
const CAL_ICON_POS = `(function(){
  var g = document.querySelector('#range');
  if (!g) return JSON.stringify({ err: 'no-range' });
  var i = g.querySelector('.roo-date-time-picker-icon') || g.querySelector('.addon-icon');
  if (!i) return JSON.stringify({ err: 'no-icon' });
  var r = i.getBoundingClientRect();
  if (r.width < 4) return JSON.stringify({ err: 'icon-hidden' });
  return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) });
})()`;

/** 日历弹层里某一天格子的坐标；day 是「日」数字，只接受本月可选格 */
const CAL_CELL_POS = (day) => `(function(){
  var box = document.querySelector('.roo-datepicker-ranger') || document.querySelector('.roo-datepicker');
  if (!box) return JSON.stringify({ err: 'no-picker' });
  var tds = [].slice.call(box.querySelectorAll('td'));
  var want = ${JSON.stringify(String(day))};
  for (var i = 0; i < tds.length; i++) {
    var e = tds[i];
    var c = String(e.className || '');
    if (/\\bold\\b/.test(c) || /disabled/.test(c)) continue;
    if ((e.innerText || '').trim() !== want) continue;
    var r = e.getBoundingClientRect();
    if (r.width < 4) continue;
    return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) });
  }
  return JSON.stringify({ err: 'no-cell', want: want });
})()`;

/** 上一个月的翻页箭头 */
const CAL_PREV_MONTH = `(function(){
  var box = document.querySelector('.roo-datepicker-ranger') || document.querySelector('.roo-datepicker');
  if (!box) return JSON.stringify({ err: 'no-picker' });
  var heads = [].slice.call(box.querySelectorAll('.roo-datepicker-header'));
  for (var i = 0; i < heads.length; i++) {
    if (heads[i].offsetParent === null) continue;
    var pre = heads[i].querySelector('.action-pre .roo-icon-chevron-left');
    if (!pre) continue;
    var r = pre.getBoundingClientRect();
    if (r.width < 4) continue;
    return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) });
  }
  return JSON.stringify({ err: 'no-arrow' });
})()`;

/** 当前日历标题（年 + 月），用于判断是否需要翻月 */
const CAL_TITLE = `(function(){
  var box = document.querySelector('.roo-datepicker-ranger') || document.querySelector('.roo-datepicker');
  if (!box) return '';
  var heads = [].slice.call(box.querySelectorAll('.roo-datepicker-header'));
  for (var i = 0; i < heads.length; i++) {
    if (heads[i].offsetParent === null) continue;
    var sel = heads[i].querySelector('.action-select');
    if (sel) return (sel.innerText || '').replace(/\\s+/g, ' ').trim();
  }
  return '';
})()`;

/** 订单页当前显示的筛选值 + 共几单 */
const ORDER_STATE = `(function(){
  var ins = [].slice.call(document.querySelectorAll('input'));
  function val(ph) { for (var i = 0; i < ins.length; i++) if ((ins[i].placeholder || '') === ph) return ins[i].value; return ''; }
  var m = (document.body.innerText || '').match(/共\\s*(\\d+)\\s*单/);
  return JSON.stringify({ start: val('开始时间'), end: val('结束时间'), total: m ? Number(m[1]) : -1 });
})()`;

/** 关闭日历弹层（点空白处），避免弹层挡住下一轮点击 */
const CLOSE_CAL = `(function(){
  var box = document.querySelector('.roo-datepicker-ranger') || document.querySelector('.roo-datepicker');
  if (!box) return 'none';
  var ev = ['mouseover', 'mousedown', 'mouseup', 'click'];
  for (var i = 0; i < ev.length; i++) document.body.dispatchEvent(new MouseEvent(ev[i], { bubbles: true, cancelable: true, view: window }));
  return 'closed';
})()`;

/** IM 页顶部 tab 坐标 */
const IM_TAB_POS = (label) => `(function(){
  var want = ${JSON.stringify(String(label))};
  var els = [].slice.call(document.querySelectorAll('div,span'));
  for (var i = els.length - 1; i >= 0; i--) {
    var el = els[i];
    if (el.children.length > 2) continue;
    if ((el.innerText || '').trim() !== want) continue;
    var r = el.getBoundingClientRect();
    if (r.width < 8 || r.height < 8) continue;
    return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) });
  }
  return JSON.stringify({ err: 'no-tab', want: want });
})()`;

/**
 * 点 IM 顶部的 tab（正在接待 / 全部接待 / 三方群）。
 *
 * 为什么不用坐标点：坐标点击依赖「窗口有焦点 + 页面在顶层」，采集窗口是 focusable:false 的
 * 屏外窗口，实测时常点空 —— 表现就是「消息永远 0 条」（tab 停在「正在接待」，而它默认是空的）。
 * 改成在页面里按文字找到元素、派发完整鼠标事件序列，和真人点一致，且不依赖焦点。
 */
const IM_CLICK_TAB = (label) => `(function(){
  var want=${JSON.stringify(String(label))};
  var els=[].slice.call(document.querySelectorAll('div,span,a,li,button'));
  var best=null;
  for(var i=0;i<els.length;i++){
    var e=els[i];
    if((e.innerText||'').trim()!==want) continue;
    var r=e.getBoundingClientRect();
    if(r.width<8||r.height<8) continue;
    if(!best || r.width*r.height < best.w*best.h) best={e:e,w:r.width,h:r.height,x:r.left+r.width/2,y:r.top+r.height/2};
  }
  if(!best) return 'no-tab';
  var el=best.e;
  for(var d=0;d<3&&el;d++){
    var tag=(el.tagName||'').toUpperCase();
    if(tag==='LI'||tag==='A'||tag==='BUTTON') break;
    el=el.parentElement;
  }
  var o={bubbles:true,cancelable:true,clientX:best.x,clientY:best.y,view:window};
  try{ el.dispatchEvent(new PointerEvent('pointerdown',o)); }catch(e){}
  try{ el.dispatchEvent(new MouseEvent('mousedown',o)); }catch(e){}
  try{ el.dispatchEvent(new PointerEvent('pointerup',o)); }catch(e){}
  try{ el.dispatchEvent(new MouseEvent('mouseup',o)); }catch(e){}
  try{ el.dispatchEvent(new MouseEvent('click',o)); }catch(e){}
  try{ el.click(); }catch(e){}
  return 'ok';
})()`;

/** IM 会话列表：每一行的文字 + 中心坐标（点击用） */
const IM_CONV_ROWS = `(function(){
  var rows = [];
  var seen = {};
  var els = [].slice.call(document.querySelectorAll('[class*="sessionListItemNormal"],[class*="sessionListItemContainer"]'));
  for (var i = 0; i < els.length; i++) {
    var el = els[i];
    var r = el.getBoundingClientRect();
    if (r.width < 100 || r.height < 24 || r.height > 120) continue;
    if (r.top < 0) continue;
    var t = (el.innerText || '').replace(/\\s+/g, ' ').trim();
    if (!t || t.length > 160) continue;
    var key = t.slice(0, 40);
    if (seen[key]) continue;
    seen[key] = 1;
    rows.push({ t: t, i: i, x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2), h: Math.round(r.height) });
  }
  return JSON.stringify(rows);
})()`;

/**
 * 点第 i 个会话行（按元素点，不按坐标）。
 * 采集窗口是 focusable:false 的屏外窗口：主窗口被隐藏 / 程序在后台时，
 * 合成鼠标事件会被丢掉，坐标点击就点不开会话 —— 表现是「会话有 22 个，消息 0 条」。
 * 在页面里对该元素派发完整事件序列则不受焦点影响。
 */
const IM_CLICK_ROW = (idx) => `(function(){
  var els=[].slice.call(document.querySelectorAll('[class*="sessionListItemNormal"],[class*="sessionListItemContainer"]'));
  var el=els[${idx}];
  if(!el) return 'no-row';
  var r=el.getBoundingClientRect();
  var o={bubbles:true,cancelable:true,clientX:r.left+r.width/2,clientY:r.top+r.height/2,view:window};
  try{ el.dispatchEvent(new PointerEvent('pointerdown',o)); }catch(e){}
  try{ el.dispatchEvent(new MouseEvent('mousedown',o)); }catch(e){}
  try{ el.dispatchEvent(new PointerEvent('pointerup',o)); }catch(e){}
  try{ el.dispatchEvent(new MouseEvent('mouseup',o)); }catch(e){}
  try{ el.dispatchEvent(new MouseEvent('click',o)); }catch(e){}
  try{ el.click(); }catch(e){}
  return 'ok';
})()`;

/** IM 会话区的消息气泡 + 它前面的时间提示（按屏幕 y 排好序，从旧到新）
 *  实测结构：每条消息一个 .message-item，系统事件在 .im-card_event-message 里（要排除），
 *  时间在 .im-card_message-tips-container 里单独一行，形如「11-27 21:51:43」。
 *  注意：DOM 顺序是「新→旧」（消息区是 column-reverse），必须按 y 重排再配时间，
 *  否则每条消息都会配到隔壁那条的时间。 */
const IM_CHAT_LINES = `(function(){${SIDE_FN}
  /* 头像在哪边：这是结构信号，比「气泡左右留白」稳 —— 气泡短的时候
     留白差常常不足 4%，判成 -1（等于默认当顾客），长句又容易判反。 */
  function wmAv(el){
    try{
      if(!el||!el.querySelector) return -1;
      var av=el.querySelector('img[class*="avatar"]')||el.querySelector('[class*="avatar"]');
      if(!av) return -1;
      var r=el.getBoundingClientRect(), a=av.getBoundingClientRect();
      if(!r.width||!a.width) return -1;
      var ac=a.left+a.width/2, rc=r.left+r.width/2;
      if(Math.abs(ac-rc)<4) return -1;
      return ac<rc?0:1;
    }catch(e){ return -1; }
  }
  var nodes = [].slice.call(document.querySelectorAll('.message-item'));
  var arr = [];
  for (var i = 0; i < nodes.length; i++) {
    var el = nodes[i];
    var r = el.getBoundingClientRect();
    if (r.height < 8) continue;
    var tipEl = el.querySelector('.im-card_message-tips-container');
    var bub = el.querySelector('.im-card_text-message');
    if (tipEl && !bub) {
      var tt = (tipEl.innerText || '').replace(/\\s+/g, ' ').trim();
      // 只认时间行：「11-27 21:51:43」「2026-04-30 20:35」「今天 10:02」；
      // 「用户主动发起会话」这类系统提示不能当时间，否则列上会显示成时间
      if (tt && /^(\\d{4}-\\d{1,2}-\\d{1,2}|\\d{1,2}-\\d{1,2}|今天|昨天|前天)/.test(tt)) arr.push({ k: 'tip', v: tt, y: r.top });
      continue;
    }
    if (el.querySelector('.im-card_event-message')) continue;
    if (!bub) {
      /* 图片消息没有文字气泡，旧版这里直接 continue —— 顾客甩一张图过来，
         我们一条记录都没有，不知道要回，平台按「顾客消息未回复」扣响应分。
         只认「确实存在非头像的图片」才补一条 [图片]，其他类型不猜，避免把
         系统提示、时间行也变成消息。 */
      var picEl = null;
      var cards = [].slice.call(el.querySelectorAll('[class*="im-card"]'));
      for (var q = 0; q < cards.length && !picEl; q++) {
        if (/avatar/i.test(String(cards[q].className || ''))) continue;
        if (/^\\s*\\[图片\\]\\s*$/.test(String(cards[q].innerText || '').trim())) continue;
        if (cards[q].querySelector('img')) picEl = cards[q];
        else if (/background-image\\s*:\\s*url/i.test(cards[q].innerHTML || '')) picEl = cards[q];
      }
      if (!picEl) continue;
      arr.push({ k: 'msg', v: '[图片]', y: r.top, left: Math.round(r.left), w: Math.round(r.width), side: wmSide(picEl), av: wmAv(el) });
      continue;
    }
    var t = (bub.innerText || '').replace(/\\s+/g, ' ').replace(/\\s*未读\\s*$/, '').trim();
    if (!t || t.length > 300) continue;
    arr.push({ k: 'msg', v: t, y: r.top, left: Math.round(r.left), w: Math.round(r.width), side: wmSide(bub), av: wmAv(el) });
  }
  arr.sort(function(a, b) { return a.y - b.y; });          // 旧 → 新
  var out = [], tip = '';
  for (var j = 0; j < arr.length; j++) {
    if (arr[j].k === 'tip') { tip = arr[j].v; continue; }
    out.push({ t: arr[j].v, tip: tip, y: Math.round(arr[j].y), left: arr[j].left, w: arr[j].w, side: arr[j].side });
  }
  return JSON.stringify(out);
})()`;

/** 按顾客名点开某个会话（列表重排后 index 会漂，按名字点才稳） */
const IM_CLICK_CONV = (name) => `(function(){
  var want = ${JSON.stringify(String(name || ''))};
  var els = [].slice.call(document.querySelectorAll('[class*="sessionListItemNormal"],[class*="sessionListItemContainer"]'));
  var el = null;
  for (var i = 0; i < els.length; i++) {
    var r0 = els[i].getBoundingClientRect();
    if (r0.width < 100 || r0.height < 24) continue;
    var t = (els[i].innerText || '').replace(/\\s+/g, ' ').trim();
    if (t.indexOf(want) === 0 || t.slice(0, want.length + 1).indexOf(want) === 0) { el = els[i]; break; }
  }
  if (!el) return 'no-row';
  var r = el.getBoundingClientRect();
  var o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, view: window };
  try { el.dispatchEvent(new PointerEvent('pointerdown', o)); } catch (e) {}
  try { el.dispatchEvent(new MouseEvent('mousedown', o)); } catch (e) {}
  try { el.dispatchEvent(new PointerEvent('pointerup', o)); } catch (e) {}
  try { el.dispatchEvent(new MouseEvent('mouseup', o)); } catch (e) {}
  try { el.dispatchEvent(new MouseEvent('click', o)); } catch (e) {}
  try { el.click(); } catch (e) {}
  return 'ok';
})()`;

/** 消息区滚动信息（滚动容器实测是 [class*=messageList_]） */
const IM_CHAT_INFO = `(function(){
  var box = document.querySelector('[class*="messageList_"]');
  if (!box) return 'no-box';
  return JSON.stringify({ sh: box.scrollHeight, ch: box.clientHeight, st: box.scrollTop });
})()`;

/** 把消息区滚到最顶 —— infinite-scroll 会自动加载更早的消息 */
const IM_SCROLL_UP = `(function(){
  var box = document.querySelector('[class*="messageList_"]');
  if (!box) return 'no-box';
  box.scrollTop = 0;
  try { box.dispatchEvent(new Event('scroll', { bubbles: true })); } catch (e) {}
  return 'up';
})()`;

/**
 * 把聊天里的时间提示换成时间戳（毫秒）。
 *
 * 实测美团/淘宝的日期分隔条有多种写法，旧版只认 "11-27 21:51" 和 "今天/昨天"，
 * 遇到「10/15」「10月15日」直接返回 0 —— 采集端原来是「ts>0 才比较」，
 * 0 就等于「不限日期」，于是一路滚到会话最早的消息，7、8、9 月的老消息全被抓进 7 天列表。
 * 现在这几种写法都要认，认不出来也要让调用方明确知道是 0（不许当新消息收）。
 *
 * 支持：2026-11-27 21:51:43 / 11-27 21:51 / 10/15 / 10月15日 / 2026年10月15日 /
 *      今天 10:02 / 昨天 09:11 / 前天 08:30 / 12:30（只有时间 = 今天）
 */
function tipTs(tip, now) {
  const s = String(tip || '').replace(/\s+/g, ' ').trim();
  if (!s) return 0;
  const base = now ? new Date(now) : new Date();
  const at = (y, mo, d, h, mi, se) => new Date(y, mo - 1, d, h || 0, mi || 0, se || 0).getTime();
  const pick = (mo, d, mm) => {
    const y = base.getFullYear();
    const t = at(y, mo, d, +mm[3], +mm[4], +mm[5]);
    // 没有年份的写法：落在「明天以后」说明是去年的
    return t > base.getTime() + 86400000 ? at(y - 1, mo, d, +mm[3], +mm[4], +mm[5]) : t;
  };
  const tail = '(?:\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?';

  let m = s.match(new RegExp('^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})' + tail));
  if (m) return at(+m[1], +m[2], +m[3], +m[4], +m[5], +m[6]);

  m = s.match(new RegExp('^(\\d{4})年(\\d{1,2})月(\\d{1,2})日' + tail));
  if (m) return at(+m[1], +m[2], +m[3], +m[4], +m[5], +m[6]);

  m = s.match(new RegExp('^(\\d{1,2})[-/](\\d{1,2})' + tail));
  if (m) return pick(+m[1], +m[2], m);

  m = s.match(new RegExp('^(\\d{1,2})月(\\d{1,2})日' + tail));
  if (m) return pick(+m[1], +m[2], m);

  m = s.match(/^(今天|昨天|前天)\s*(?:(\d{1,2}):(\d{2})(?::(\d{2}))?)?/);
  if (m) {
    const back = m[1] === '今天' ? 0 : m[1] === '昨天' ? 1 : 2;
    return at(base.getFullYear(), base.getMonth() + 1, base.getDate() - back, +m[2], +m[3], +m[4]);
  }

  // 只有 "12:30"：当天；若比现在晚，说明是昨天的
  m = s.match(/^(\d{1,2}):(\d{2})(?::(\d{2}))?$/);
  if (m) {
    const t = at(base.getFullYear(), base.getMonth() + 1, base.getDate(), +m[1], +m[2], +m[3]);
    return t > base.getTime() + 60000 ? t - 86400000 : t;
  }
  return 0;
}

/* ---------------- 接口解析 ---------------- */

function num(v) { const n = Number(String(v == null ? '' : v).replace(/[^\d.]/g, '')); return isFinite(n) ? n : 0; }
function j(v) { if (!v) return {}; if (typeof v === 'object') return v; try { return JSON.parse(v); } catch (e) { return {}; } }

/**
 * 宽松字段兜底：接口结构一变（字段挪层、orderInfo 换了包装、新单走另一条接口），
 * 按固定路径取就全是空。这里直接在整条 JSON 里按「键名」打捞，
 * 只要值还在响应体里就能拿到 —— 不猜、不补，捞不到就留空。
 */
function looseFields(raw) {
  let s = '';
  try { s = JSON.stringify(raw || {}); } catch (e) { return {}; }
  if (!s || s.length < 20) return {};
  const pick = (re) => { const m = s.match(re); return m ? m[1] : ''; };
  const all = (re) => {
    const out = [];
    const g = new RegExp(re.source, 'g');
    let m;
    while ((m = g.exec(s)) && out.length < 60) out.push(m[1]);
    return out;
  };
  const foods = all(/"foodName"\s*:\s*"([^"]*)"/);
  const counts = all(/"count"\s*:\s*"?(\d{1,3})"?/);
  return {
    customer: pick(/"recipientName"\s*:\s*"([^"]*)"/) || pick(/"customerName"\s*:\s*"([^"]*)"/),
    address: pick(/"recipientAddress"\s*:\s*"([^"]*)"/) || pick(/"customerAddress"\s*:\s*"([^"]*)"/),
    note: pick(/"remark"\s*:\s*"([^"]*)"/) || pick(/"orderRemark"\s*:\s*"([^"]*)"/),
    phoneShow: pick(/"phoneShow"\s*:\s*"([^"]*)"/) || pick(/"virtualPhone"\s*:\s*"([^"]*)"/),
    income: pick(/"finalSettlementAmount"\s*:\s*"?([\d.]+)"?/),
    paid: pick(/"userPayTotalAmount"\s*:\s*"?([\d.]+)"?/),
    timeFmt: pick(/"orderTimeFmt"\s*:\s*"([^"]*)"/),
    timeNum: pick(/"order_time"\s*:\s*"?(\d{10})"?/),
    status: pick(/"orderStatusDesc"\s*:\s*"([^"]*)"/),
    dayseq: pick(/"wm_poi_order_dayseq"\s*:\s*"?(\d{1,3})"?/),
    itemCount: pick(/"itemCount"\s*:\s*"?(\d{1,3})"?/),
    foods,
    counts,
  };
}

/* ---------------- 与手机版对齐的订单扩展字段 ----------------
   手机版（Hook.java）早就采了这几项并在卡片/详情上显示，电脑版以前只解析了
   顾客/电话/地址/金额/商品，导致「手机看得到、电脑看不到」。这里按同一口径补齐：
   · tail  顾客手机尾号 4 位（不是虚拟号分机号）
   · eta   预计送达（时间戳/文案 → HH:mm）
   · dist  顾客距离（distanceText 等）
   · times 本店累计下单次数（平台给了才显示「下单 N 次」）
   · refund / refundText 售后、退货申请
   取不到一律留空/0，绝不编造。 */

/** 手机尾号：与手机版 Phone.tail 同一口径。
 *  美团 pcPhoneVOS 里「隐私号码」后面 4 位是分机号，不是顾客尾号；
 *  优先取「顾客电话（手机尾号1230）」那条，没有再取第一段 7 位以上号码末 4 位。 */
function tailOf(raw) {
  const s = String(raw == null ? '' : raw).trim();
  if (!s) return '';
  const k = s.indexOf('手机尾号');
  if (k >= 0) {
    const d = s.slice(k + 4).replace(/[^0-9]/g, '');
    if (d.length >= 4) return d.slice(-4);
  }
  const m = s.match(/\d{7,}/);
  if (m) return m[0].slice(-4);
  const d = s.replace(/[^0-9]/g, '');
  return d.length > 4 ? d.slice(-4) : d;
}

/** 在几个对象里按候选键找第一个「有内容、不是占位 0」的值 */
function pickKeyStr(keys, objs) {
  for (const o of objs) {
    if (!o || typeof o !== 'object') continue;
    for (const k of keys) {
      const v = o[k];
      if (v == null || typeof v === 'object') continue;
      const s = String(v).trim();
      if (!s || s === 'null' || s === 'undefined') continue;
      if (/^0+$/.test(s)) continue;     // 平台常把没有的字段填成 0
      return s;
    }
  }
  return '';
}

const ETA_KEYS = ['estimateArriveTimeFmt', 'estimatedArrivalTimeFmt', 'expectArriveTimeFmt',
  'estimateArriveTimeDesc', 'estimatedDeliveryTimeFmt', 'expectDeliveryTimeFmt',
  'deliveryTimeFmt', 'arriveTimeFmt', 'estimateArriveTime', 'expectArriveTime',
  'estimatedArrivalTime', 'estimatedDeliveryTime', 'expectDeliveryTime', 'deliveryTime', 'arriveTime',
  'estimateArrivalTime', 'delivery_btime'];
const DIST_KEYS = ['distanceDesc', 'distanceText', 'distanceFmt', 'deliveryDistanceDesc',
  'deliveryDistance', 'poiDistance', 'shipDistance', 'riderDistance', 'distanceMeter', 'distance'];
const TIMES_KEYS = ['poi_order_count', 'poiOrderCount', 'customerOrderCount', 'userOrderCount',
  'user_order_count', 'orderTimes', 'order_times', 'totalOrderCount'];
const REFUND_KEYS = ['afterSaleStatusDesc', 'afterSaleStatusName', 'afterSaleStatus',
  'refundStatusDesc', 'refundStatusName', 'refundStatus', 'refundTitle',
  'afterSaleTypeDesc', 'afterSaleTypeName', 'refundTypeDesc',
  'serviceStatusDesc', 'complaintStatusDesc', 'afterSaleReasonDesc'];
const REFUND_BLOCKS = ['afterSaleInfo', 'afterSaleInfoVO', 'afterSaleDetail', 'afterSaleBlockBO',
  'refundInfo', 'refundInfoVO', 'refundDetail', 'orderRefundBlockBO'];

/** 预计送达：时间戳转 HH:mm；文案原样（截断）；占位 0 当没有 */
function fmtEta(s) {
  const t = String(s == null ? '' : s).trim();
  if (!t || /^0+$/.test(t)) return '';
  const hm = (ms) => {
    const d = new Date(ms);
    return String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
  };
  if (/^\d{13}$/.test(t)) return hm(Number(t));
  if (/^\d{10}$/.test(t)) return hm(Number(t) * 1000);
  return t.length > 24 ? t.slice(0, 24) : t;
}

/** 距离：纯米数 → 800m / 1.8km；已经是文案就原样用 */
function fmtDist(s) {
  const t = String(s == null ? '' : s).trim();
  if (!t || /^0+$/.test(t)) return '';
  if (/^\d+$/.test(t)) {
    const m = Number(t);
    if (!m) return '';
    return m >= 1000 ? (m / 1000).toFixed(1) + 'km' : m + 'm';
  }
  return t.length > 16 ? t.slice(0, 16) : t;
}

/** 本店累计下单次数（正整数的候选键，递归两层） */
function pickTimes(o, depth) {
  if (!o || typeof o !== 'object' || depth > 2) return 0;
  for (const k of TIMES_KEYS) {
    const v = o[k];
    const n = typeof v === 'number' ? v : (typeof v === 'string' && /^\d{1,8}$/.test(v.trim()) ? Number(v) : 0);
    if (n > 0) return Math.floor(n);
  }
  for (const k of Object.keys(o)) {
    const v = o[k];
    if (v && typeof v === 'object' && !Array.isArray(v)) {
      const n = pickTimes(v, depth + 1);
      if (n > 0) return n;
    }
  }
  return 0;
}

/** 售后/退货：与手机版 isRefundWord 同口径（已完结的售后不算待办） */
function isRefundWord(s) {
  const t = String(s == null ? '' : s).trim();
  if (!t || t.length > 40) return false;
  if (/退款成功|退款完成|已退款|已关闭|已撤销|已拒绝|售后完成|已处理/.test(t)) return false;
  return /退款|退货|售后|投诉/.test(t);
}

function pickRefundText(objs) {
  /* 注意：美团每张单都带 orderRefundBlockBO（只有「部分退款」说明链接、
     refundTitle=null、refundGoodsInfoList=[]），块存在 ≠ 有售后。
     必须看到真实售后文案或退款商品列表才算，否则会把所有正常单标成「退货申请」。 */
  for (const o of objs) {
    if (!o || typeof o !== 'object') continue;
    for (const k of REFUND_KEYS) {
      const v = o[k];
      if (v == null || typeof v === 'object') continue;
      const s = String(v).trim();
      if (s && s !== 'null' && isRefundWord(s)) return s;
    }
    for (const k of REFUND_BLOCKS) {
      let b = o[k];
      if (!b) continue;
      if (typeof b === 'string') {
        if (b === 'null' || b.trim() === '') continue;
        try { b = JSON.parse(b); } catch (e) { continue; }
      }
      if (!b || typeof b !== 'object') continue;
      for (const kk of ['refundTitle', 'afterSaleStatusDesc', 'afterSaleStatusName', 'statusDesc', 'statusName', 'refundStatusDesc', 'title', 'content']) {
        const tv = b[kk];
        if (typeof tv === 'string' && tv.trim() && tv.trim() !== 'null' && isRefundWord(tv)) return tv.trim();
      }
      if (Array.isArray(b.refundGoodsInfoList) && b.refundGoodsInfoList.length) return '有退款 / 退货申请';
      if (Array.isArray(b.afterSaleList) && b.afterSaleList.length) return '有退款 / 退货申请';
      if (Array.isArray(b.refundGoods) && b.refundGoods.length) return '有退款 / 退货申请';
    }
  }
  return '';
}

/** 单条订单解析：结构路径优先，空字段再用宽松兜底补 */
function parseOne(raw, store) {
  try {
    const common = j(raw.commonInfo);
    const info = j(raw.orderInfo) || {};
    const basic = info.unifiedBasicInfo || {};
    const user = info.unifiedUserInfo || {};
    const food = info.orderFoodBlockBO || {};
    const charge = info.orderChargeBlockBO || {};

    const orderNo = String(common.wmOrderViewIdStr || basic.wmOrderViewId
      || raw.orderId || raw.orderViewId || raw.wmOrderViewIdStr || '');
    if (!orderNo) return null;

    // 商品：cartDetailVOs[].details[]（一单可有多个购物袋）
    const items = [];
    for (const cart of (food.cartDetailVOs || [])) {
      for (const d of (cart.details || [])) {
        items.push({
          name: String(d.foodName || ''),
          qty: Number(d.count) || 1,
          price: num(d.foodRealPayTotalPrice || d.totalFoodPrice),
          id: String(d.detailId || d.foodId || ''),
          unit: String(d.unit || ''),
        });
      }
    }

    /* 隐私号与顾客尾号分开取（与手机版同一口径）：
       拨号/复制用「隐私号码」（带分机号）；显示尾号用「顾客电话（手机尾号xxxx）」
       那条，没有再取隐私号主号末 4 位 —— 不能拿分机号 8076 冒充顾客尾号。 */
    let phone = '';
    let tail = '';
    const pv = (user.recipientPhoneVO || {}).pcRecipientPhoneVO;
    if (pv && Array.isArray(pv.pcPhoneVOS)) {
      let dial = '', cust = '';
      for (const p of pv.pcPhoneVOS) {
        const show = String((p && p.phoneShow) || '').trim();
        if (!show) continue;
        const nm = String((p && p.name) || '');
        const isCust = Number(p && p.type) === 1 || /顾客/.test(nm);
        if (isCust) { if (!cust) cust = show; }
        else if (!dial && (/隐私/.test(nm) || Number(p && p.type) === 2)) dial = show;
      }
      if (!dial) dial = cust;
      if (dial) phone = dial.replace(/\s*转\s*/, '_');
      tail = tailOf(cust || dial);
    }

    let ts = Number(common.order_time) ? Number(common.order_time) * 1000 : 0;
    let timeText = String(basic.orderTimeFmt || '').trim();
    let customer = String(user.recipientName || '');
    let rawAddr = String((user.customerAddressVO || {}).recipientAddress || '');
    let note = String((food.remarkInfo || {}).remark || '').trim();
    let seq = String(common.wm_poi_order_dayseq || basic.dayseq || '');
    let income = charge.finalSettlementAmount != null ? String(charge.finalSettlementAmount) : '';
    let paid = charge.userPayTotalAmount != null ? String(charge.userPayTotalAmount) : '';
    let status = String(basic.orderStatusDesc || '');

    // —— 宽松兜底：上面任何一项为空，就在原始 JSON 里再捞一次 ——
    const needLoose = !customer || !rawAddr || !note || !items.length || !phone;
    if (needLoose) {
      const L = looseFields(raw);
      if (!customer && L.customer) customer = L.customer;
      if (!rawAddr && L.address) rawAddr = L.address;
      if (!note && L.note) note = L.note;
      if (!phone && L.phoneShow) phone = String(L.phoneShow).replace(/\s*转\s*/, '_');
      if (!income && L.income) income = L.income;
      if (!paid && L.paid) paid = L.paid;
      if (!timeText && L.timeFmt) timeText = L.timeFmt;
      if (!ts && L.timeNum) ts = Number(L.timeNum) * 1000;
      if (!seq && L.dayseq) seq = L.dayseq;
      if (!status && L.status) status = L.status;
      if (!items.length && L.foods.length) {
        for (let i = 0; i < L.foods.length; i++) {
          const q = Number(L.counts[i]) || 1;
          items.push({ name: String(L.foods[i] || ''), qty: q, price: 0, id: '', unit: '' });
        }
      }
    }

    /* 美团对「已完成」订单不返回真实地址，只给一句「为保护用户隐私具体地址已隐藏」。
       这是平台侧限制，不是解析失败：地址留空，但要标记出来，界面上说明原因而不是显示成「—」 */
    const addrHidden = /已隐藏|隐私/.test(rawAddr);
    let qty = items.reduce((n, x) => n + (x.qty || 1), 0);
    if (!qty) qty = Number((looseFields(raw).itemCount) || 0) || 1;

    /* 同一张单会被不同通道用不同 id 抓到：订单列表给 wmOrderViewIdStr（长单号），
       新单推送里可能只有 orderId。只认一个 id 就会把同一单落成两条，第二条还是空壳。
       这里把所有能当身份用的 id 都带出去，由台账按别名归并。 */
    const altIds = [orderNo,
      String(raw.orderId || ''), String(raw.orderViewId || ''),
      String(common.wmOrderViewIdStr || ''), String(common.wmOrderViewId || ''),
      String(basic.wmOrderViewId || ''), String(basic.orderId || ''),
    ].filter(Boolean);

    /* 预计送达 / 距离 / 老客次数 / 售后：与手机版同样的字段口径。
       美团实测：预计送达在 commonInfo.estimateArrivalTime（unifiedBasicInfo 里是 0 占位），
       距离在 unifiedUserInfo.customerAddressVO.distanceText，所以 basic 取不到要继续找 common。 */
    const addrVo = user.customerAddressVO || {};
    const eta = fmtEta(pickKeyStr(ETA_KEYS, [basic, common, info, charge, user, addrVo]));
    const dist = fmtDist(pickKeyStr(DIST_KEYS, [addrVo, basic, common, info]));
    const times = pickTimes(user, 0) || pickTimes(common, 0) || pickTimes(info, 0);
    const statusRefund = isRefundWord(status);
    const refundText = pickRefundText([common, basic, info, food, raw]);
    const refund = statusRefund || !!refundText;

    return {
      storeId: store.id, storeName: store.name, platform: '美团',
      orderNo,
      altIds,
      time: timeText,
      ts,
      dayseq: seq,
      customer,
      phone,
      tail: tail || tailOf(phone),
      address: addrHidden ? '' : rawAddr,
      addrHidden,
      note,
      items,
      productName: items.map((x) => x.name).filter(Boolean).join(' / '),
      qty,
      estimatedIncome: income,
      actualPaid: paid,
      eta,
      dist,
      times,
      refund,
      refundText,
      status,
      isReserve: Boolean(common.isPreOrder || common.preOrder),
      raw: [orderNo, timeText, customer, items.map((x) => x.name + '×' + x.qty).join(' '), status].filter(Boolean).join(' | ').slice(0, 300),
    };
  } catch (e) { return null; }
}

/** 只带 id、没有任何业务字段的「空壳」不算订单：它只是推送/缓存里的一个引用节点 */
function hasSubstance(o) {
  return Boolean(o && (o.timeText || o.customer || (o.items && o.items.length) || o.actualPaid || o.estimatedIncome || o.status));
}

/** 从 order/list/page/history（及新单轮询 interval）的响应里解析订单 */
function parseOrders(resp, store) {
  const list = (resp && resp.data && resp.data.orderList) || [];
  const out = [];
  const seen = new Set();
  for (const raw of list) {
    const o = parseOne(raw, store);
    if (!o || seen.has(o.orderNo)) continue;
    if (!hasSubstance(o)) continue;
    seen.add(o.orderNo);
    out.push(o);
  }
  return out;
}

/**
 * 结构完全未知时（新单轮询 interval 接口、改版后的包装层）：
 * 深度遍历响应，找出「像订单的对象」再交给 parseOne。
 * 命中即停（不再往下钻），避免把同一单的子节点重复算成多单。
 */
function parseAnyOrders(resp, store) {
  const hits = [];
  const walk = (node, depth) => {
    if (!node || depth > 9 || hits.length > 60) return;
    if (Array.isArray(node)) { for (const x of node) walk(x, depth + 1); return; }
    if (typeof node !== 'object') return;
    const keys = Object.keys(node);
    const hasId = keys.some((k) => /^(orderId|orderViewId|wmOrderViewIdStr|wmOrderViewId|orderNo|wmOrderId)$/.test(k));
    /* hasBody 里不能再放 orderId：它本身就是 id，两个条件能被同一个键满足，
       于是 {orderId: 123} 这种纯引用节点也被当成订单，落成一条「2# — —」的空单。 */
    const hasBody = keys.some((k) => /^(recipientName|recipientAddress|foodName|orderTimeFmt|orderStatusDesc|dayseq|wm_poi_order_dayseq)$/.test(k));
    if (hasId && hasBody && !Array.isArray(node.details)) { hits.push(node); return; }
    for (const k of keys) { const v = node[k]; if (v && typeof v === 'object') walk(v, depth + 1); }
  };
  walk(resp, 0);
  const out = [];
  const seen = new Set();
  for (const h of hits) {
    const o = parseOne(h, store);
    if (!o || seen.has(o.orderNo)) continue;
    if (!hasSubstance(o)) continue;
    seen.add(o.orderNo);
    out.push(o);
  }
  return out;
}

function statusText(common, basic) {
  return String(basic.orderStatusDesc || '');
}

/** 从 IM 会话行文字里拆出 名字 / 标签 / 日期 / 预览 */
const BAD_FROM = /^(系统|平台|美团|淘宝闪购|淘宝|京东|通知|公告|小助手|客服平台|商家服务|自动回复)/;
function parseConvRow(text) {
  const t = String(text || '').replace(/\s+/g, ' ').trim();
  if (!t) return null;
  // 名字是第一个词；日期形如 11/27、10:09、昨天、今天、刚刚
  const m = t.match(/^(\S+)\s+(.*)$/);
  if (!m) return null;
  const from = m[1];
  let rest = m[2];
  const dm = rest.match(/(\d{1,2}\/\d{1,2}|\d{1,2}:\d{2}|昨天|今天|刚刚|前天|\d{4}-\d{1,2}-\d{1,2})/);
  let timeText = '', tag = '', preview = '';
  if (dm) {
    tag = rest.slice(0, dm.index).trim();
    timeText = dm[1];
    preview = rest.slice(dm.index + dm[1].length).trim();
  } else {
    preview = rest;
  }
  if (!from || BAD_FROM.test(from)) return null;
  return { from, tag, timeText, preview };
}

/* ---------------- 日期区间：面板感知（双月面板里同一个「日」有两个，必须按月份点） ---------------- */

/** 打开日历弹层 */
const CAL_OPEN = `(function(){
  var rg=document.querySelector('#range'); if(!rg) return 'no-range';
  var i=rg.querySelector('.roo-date-time-picker-icon')||rg.querySelector('.addon-icon');
  if(!i) return 'no-icon';
  i.click(); return 'ok';
})()`;

/**
 * 读面板：返回 [{month:'2026-11', table:0, cells:[{d:23,i:6}]}]
 * month 由表头「2026十一月」解析成 YYYY-MM，便于和目标日期直接比较。
 */
const CAL_PANELS = `(function(){
  var CN={'一':1,'二':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9,'十':10,'十一':11,'十二':12};
  var box=document.querySelector('.roo-datepicker-ranger')||document.querySelector('.roo-datepicker');
  if(!box) return '[]';
  function mon(txt){
    var y=(txt.match(/(20\\d{2})/)||[])[1];
    var m=txt.match(/(十二|十一|十|[一二三四五六七八九])月/);
    if(!y||!m) return '';
    return y+'-'+String(CN[m[1]]||0).padStart(2,'0');
  }
  var tbls=[].slice.call(box.querySelectorAll('table')).filter(function(t){ return t.offsetParent!==null; });
  var hs=[].slice.call(box.querySelectorAll('.roo-datepicker-header')).filter(function(h){ return h.offsetParent!==null; });
  var out=[];
  for(var i=0;i<hs.length;i++){
    var key=mon((hs[i].innerText||'').replace(/\\s+/g,''));
    if(!key) continue;
    var box2=hs[i].parentElement;
    var tbl=box2?box2.querySelector('table'):null;
    if(!tbl) continue;
    var ti=tbls.indexOf(tbl);
    if(ti<0) continue;
    var tds=[].slice.call(tbl.querySelectorAll('td')).filter(function(x){ return x.offsetParent!==null; });
    var cells=[];
    for(var j=0;j<tds.length;j++){
      var t=tds[j], d=(t.innerText||'').trim();
      if(!/^\\d{1,2}$/.test(d)) continue;
      if(/disabled|old|out/i.test(String(t.className||''))) continue;
      cells.push({d:Number(d),i:j});
    }
    out.push({month:key,table:ti,cells:cells});
  }
  return JSON.stringify(out);
})()`;

/** 点某个表格里的第 idx 个 td（点 td 里的 a，td 本身没绑事件） */
const CAL_CLICK_CELL = (table, idx) => `(function(){
  var box=document.querySelector('.roo-datepicker-ranger')||document.querySelector('.roo-datepicker');
  if(!box) return 'no-picker';
  var tbls=[].slice.call(box.querySelectorAll('table')).filter(function(t){ return t.offsetParent!==null; });
  var t=tbls[${table}]; if(!t) return 'no-table';
  var tds=[].slice.call(t.querySelectorAll('td')).filter(function(x){ return x.offsetParent!==null; });
  var c=tds[${idx}]; if(!c) return 'no-cell';
  var a=c.querySelector('a')||c;
  try{ a.click(); return 'ok'; }catch(e){ return 'err'; }
})()`;

/** 翻月：直接点箭头，不依赖坐标 */
const CAL_SHIFT = (dir) => `(function(){
  var box=document.querySelector('.roo-datepicker-ranger')||document.querySelector('.roo-datepicker');
  if(!box) return 'no-picker';
  var hs=[].slice.call(box.querySelectorAll('.roo-datepicker-header')).filter(function(h){ return h.offsetParent!==null; });
  var want='${dir === 'prev' ? 'action-pre' : 'action-next'}';
  for(var i=0;i<hs.length;i++){
    var b=hs[i].querySelector('.'+want+' .roo-icon-chevron-${dir === 'prev' ? 'left' : 'right'}');
    if(!b) continue;
    b.click(); return 'ok';
  }
  return 'no-arrow';
})()`;

/** 关闭日历：优先点「确定」，没有就点遮罩外的空白 */
const CAL_CLOSE = `(function(){
  var box=document.querySelector('.roo-datepicker-ranger')||document.querySelector('.roo-datepicker');
  if(!box) return 'gone';
  var btn=box.querySelector('.roo-datepicker-footer .roo-btn-primary')||box.parentElement&&box.parentElement.querySelector('.roo-btn-primary');
  if(btn){ btn.click(); return 'confirm'; }
  var ev=['mouseover','mousedown','mouseup','click'];
  for(var i=0;i<ev.length;i++) document.body.dispatchEvent(new MouseEvent(ev[i],{bubbles:true,cancelable:true,view:window}));
  return 'body';
})()`;

/** 订单列表「加载更多」：滚到列表容器底部触发 next page */
const ORDER_SCROLL_BOTTOM = `(function(){
  var best=null,max=0, all=document.querySelectorAll('div,section,main,ul');
  for(var i=0;i<all.length;i++){
    var e=all[i];
    try{
      var r=e.getBoundingClientRect();
      if(r.width<300) continue;
      if(e.scrollHeight>e.clientHeight+30 && e.clientHeight>200 && e.scrollHeight>max){ max=e.scrollHeight; best=e; }
    }catch(x){}
  }
  if(!best){ window.scrollTo(0,document.body.scrollHeight); return 'win'; }
  best.scrollTop=best.scrollHeight; return 'box';
})()`;

/** 订单页当前区间与总数 */
const ORDER_RANGE_STATE = `(function(){
  var ins=[].slice.call(document.querySelectorAll('input'));
  function val(ph){ for(var i=0;i<ins.length;i++){ if((ins[i].placeholder||'')===ph) return ins[i].value; } return ''; }
  var m=(document.body.innerText||'').match(/共\\s*(\\d+)\\s*单/);
  return JSON.stringify({start:val('开始时间'),end:val('结束时间'),total:m?Number(m[1]):-1});
})()`;

module.exports = {
  ORDER_FRAME_RECT, CAL_ICON_POS, CAL_CELL_POS, CAL_PREV_MONTH, CAL_TITLE, ORDER_STATE, CLOSE_CAL,
  CAL_OPEN, CAL_PANELS, CAL_CLICK_CELL, CAL_SHIFT, CAL_CLOSE, ORDER_SCROLL_BOTTOM, ORDER_RANGE_STATE,
  IM_TAB_POS, IM_CLICK_TAB, IM_CONV_ROWS, IM_CLICK_ROW, IM_CLICK_CONV, IM_CHAT_LINES, IM_CHAT_INFO, IM_SCROLL_UP, tipTs,
  parseOrders, parseAnyOrders, looseFields, parseOne, parseConvRow, BAD_FROM,
};
