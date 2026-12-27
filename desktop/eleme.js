'use strict';
/**
 * 淘宝闪购/淘宝闪购 PC 商家端（nr.ele.me）订单采集。
 *
 * 为什么不用 DOM：订单页只有「新订单/待拣货/待配送…」这些实时 tab，
 * 没有任何日期筛选控件；历史订单走的是页面里的 mtop 接口
 * `mtop.ele.newretail.order.seller.QueryPcService.getOrderRecord`，
 * 默认返回最近一段时间的全部订单（实测 20 条/页，跨两个月都能拿到）。
 *
 * 签名（sign/t/utdid）由页面自带的 window.lib.mtop 生成 —— 我们在页面里调它的 SDK，
 * 不自己拼签名，也就不存在「抄来的签名过期 403」。
 */

/** 页面里跑：翻页拉全量历史订单，返回原始 list */
const { SIDE_FN } = require('./side');

const HISTORY_JS = `(async function(){
  try {
    var lib = window.lib || window.mtop;
    if (!lib || !lib.mtop) return JSON.stringify({ err: 'no-sdk' });
    var all = [], pages = 0, err = '';
    for (var p = 1; p <= 8; p++) {
      var r = await lib.mtop.request({
        api: 'mtop.ele.newretail.order.seller.QueryPcService.getOrderRecord',
        v: '1.0', type: 'POST', dataType: 'json', data: { page: p }
      });
      var d = (r && r.data && r.data.data) || {};
      var list = d.mainOrderList || [];
      pages = p;
      all = all.concat(list);
      if (!list.length) break;
      if (d.page_count && p >= d.page_count) break;
    }
    return JSON.stringify({ n: all.length, pages: pages, list: all });
  } catch (e) {
    return JSON.stringify({ err: String((e && (e.message || e.ret)) || e) });
  }
})()`;

/**
 * 页面里跑：只拉第一页（快采用）。
 *
 * HISTORY_JS 每次最多翻 8 页 —— 那是「补历史」该做的事，不该每轮都跑。
 * 快采只要最新一页：一次 mtop 请求，返回里带 order_count / page_count，
 * 订单本身还是最新的那几单，够判断「有没有新单」。
 */
const LATEST_JS = `(async function(){
  try {
    var lib = window.lib || window.mtop;
    if (!lib || !lib.mtop) return JSON.stringify({ err: 'no-sdk' });
    var r = await lib.mtop.request({
      api: 'mtop.ele.newretail.order.seller.QueryPcService.getOrderRecord',
      v: '1.0', type: 'POST', dataType: 'json', data: { page: 1 }
    });
    var d = (r && r.data && r.data.data) || {};
    var list = d.mainOrderList || [];
    return JSON.stringify({ n: list.length, count: d.order_count, pages: d.page_count, list: list });
  } catch (e) {
    return JSON.stringify({ err: String((e && (e.message || e.ret)) || e) });
  }
})()`;

/** 页面里跑：等 SDK 就绪（页面壳起好后 lib.mtop 才挂上） */
const READY_JS = `(function(){
  return JSON.stringify({ ready: !!(window.lib && window.lib.mtop), url: location.href });
})()`;

const pad2 = (n) => String(n).padStart(2, '0');

/** '2026-11-06 19:27:49' → ms */
function tsOf(s) {
  const m = String(s || '').match(/^(\d{4})-(\d{1,2})-(\d{1,2})[ T](\d{1,2}):(\d{2})(?::(\d{2}))?/);
  if (!m) return 0;
  return new Date(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +m[6] || 0).getTime();
}

const money = (v) => {
  const n = Number(String(v == null ? '' : v).replace(/[^\d.]/g, ''));
  return isFinite(n) ? n : 0;
};

/** 手机尾号 4 位（与手机版 Phone.tail 同一口径；供电商用于卡片「姓名 · 尾号」） */
function tailOf(raw) {
  const s = String(raw == null ? '' : raw).trim();
  if (!s) return '';
  const k = s.indexOf('手机尾号');
  if (k >= 0) { const d = s.slice(k + 4).replace(/[^0-9]/g, ''); if (d.length >= 4) return d.slice(-4); }
  const m = s.match(/\d{7,}/);
  if (m) return m[0].slice(-4);
  const d = s.replace(/[^0-9]/g, '');
  return d.length > 4 ? d.slice(-4) : d;
}

/** mtop 返回的 mainOrderList → 统一订单结构（字段名与美团采集保持一致） */
function parseOrders(list, store) {
  const out = [];
  for (const raw of list || []) {
    try {
      const biz = raw.orderDetailBizDTO || {};
      const user = raw.orderDetailUserDTO || {};
      const goods = raw.orderDetailGoodsDTO || {};
      const settle = raw.orderDetailSettleDTO || {};
      const orderNo = String(biz.orderId || '');
      if (!orderNo) continue;
      const items = (goods.goodsList || []).map((g) => ({
        name: String(g.name || '').trim(),
        qty: Number(g.number) || 1,
        price: money(g.customerPrice),
      })).filter((x) => x.name);
      const qty = items.reduce((a, b) => a + b.qty, 0) || 1;
      const paid = items.reduce((a, b) => a + b.price * b.qty, 0);
      const remarks = (biz.orderRemarkList || []).map((x) => x.remark || x.content || '').filter(Boolean);
      const ts = tsOf(biz.createTime);
      const d = ts ? new Date(ts) : null;
      out.push({
        orderNo,
        platform: '淘宝闪购',
        storeId: store.id, storeName: store.name,
        time: d ? `${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}` : String(biz.createTime || ''),
        ts,
        customer: String(user.userRealName || user.wxNickname || '').trim(),
        phone: String(user.userPhone || '').trim(),
        tail: tailOf(user.userPhone || ''),
        eta: String(biz.estimateArriveTime || '').trim(),
        address: String(user.userAddress || '').trim(),
        note: remarks.join(' '),
        items,
        qty,
        productName: items.map((x) => x.name).join(' / '),
        estimatedIncome: money((settle.estimateIncomeItem || {}).value),
        actualPaid: paid.toFixed(2),
        status: String(biz.statusDesc || biz.status || ''),
        isReserve: biz.immediateOrder === '预',
        addrHidden: /隐藏|保护隐私/.test(String(user.userAddress || '')),
        raw: [orderNo, biz.createTime, user.userRealName, items.map((x) => x.name).join(' ')].join(' ').slice(0, 300),
      });
    } catch (e) {}
  }
  return out;
}

/* ---------------- 消息（IM 浮层） ----------------
 *
 * 淘宝闪购没有独立的消息页：消息是首页右下角悬浮按钮弹出的浮层，内容在
 *   <section class="web_im_*"><iframe src="https://im.ele.me/eb?userTypeCode=30">
 * 里。摸清这条路踩了三个坑：
 * ① 必须派发 pointerdown/pointerup 序列才能打开 —— element.click() 对 React 无效；
 * ② iframe 跨域，但 Electron 的 frame.executeJavaScript 可以跨域执行，不必上 CDP；
 * ③ 默认停在「需回复」（空的），历史会话要「全部」→「查看全部历史消息」才出来；
 *    会话项的日期只有 MM-DD，没有年份，需要按「未来即去年」回退。
 * 另外 IM 的登录态靠第三方 cookie，Chromium 默认拦截会导致面板里报「登录异常」，
 * 必须在 main.js 关掉 ThirdPartyStoragePartitioning 之类（见 main.js）。
 */

/** 主页面：悬浮按钮出来没有（React 挂载晚于脚本加载） */
const IM_BTN_JS = `(function(){
  var b=document.querySelector('.eb-web-im-button');
  if(!b) return JSON.stringify({b:false});
  var r=b.getBoundingClientRect();
  return JSON.stringify({b:r.width>10&&r.height>10});
})()`;

/** 主页面：面板是否已经打开。
 *  判据用 section 的 class：收起时是 `web_im_visually_hidden`，打开后变成 web_im_moveable /
 *  web_im_stop_scroll。**不能**只看 iframe 尺寸——面板刚创建时是 1×1，会被误判成没开，
 *  于是又派发一次点击，反而把面板关掉（第二轮永远读到 0 条就是这么来的）。 */
const IM_STATE_JS = `(function(){
  var marks=[];
  var all=document.querySelectorAll('[class*=web_im]');
  for(var j=0;j<all.length;j++){
    var c=String(all[j].className||'');
    if(/visually_hidden/.test(c)) continue;
    marks.push(c.slice(0,30));
  }
  var w=0;
  var fs=document.querySelectorAll('iframe');
  for(var i=0;i<fs.length;i++){
    if(String(fs[i].src||'').indexOf('im.ele.me')<0) continue;
    var r=fs[i].getBoundingClientRect();
    if(r.width>w) w=Math.round(r.width);
  }
  return JSON.stringify({open: marks.length>0, w:w, cls:marks[0]||''});
})()`;

/** 主页面：点悬浮按钮打开面板（必须 pointer 序列） */
const IM_OPEN_JS = `(function(){
  var all=document.querySelectorAll('[class*=web_im]');
  for(var j=0;j<all.length;j++){
    if(!/visually_hidden/.test(String(all[j].className||''))) return 'already';
  }
  var e=document.querySelector('.eb-web-im-button');
  if(!e) return 'no-btn';
  var r=e.getBoundingClientRect();
  var o={bubbles:true,cancelable:true,composed:true,clientX:r.x+r.width/2,clientY:r.y+r.height/2,view:window,button:0,buttons:1};
  try{ e.dispatchEvent(new PointerEvent('pointerover',o)); }catch(err){}
  try{ e.dispatchEvent(new PointerEvent('pointerdown',o)); }catch(err){}
  e.dispatchEvent(new MouseEvent('mousedown',o));
  try{ e.dispatchEvent(new PointerEvent('pointerup',o)); }catch(err){}
  e.dispatchEvent(new MouseEvent('mouseup',o));
  e.dispatchEvent(new MouseEvent('click',o));
  return 'opened';
})()`;

/** iframe 内：切到「全部」（已经有会话行或历史按钮就说明本来就在全部下，别再点） */
const IM_ALL_JS = `(function(){
  if(document.querySelector('.eb-conv-item')||document.querySelector('.history-conv-btn')) return 'already';
  var els=document.querySelectorAll('[class*=conv_list_tab_item]');
  for(var i=0;i<els.length;i++){
    if((els[i].innerText||'').replace(/\\s+/g,'')==='全部'){
      var on=/active|selected|checked|cur/i.test(String(els[i].className||''));
      if(!on){ els[i].click(); return 'ok'; }
      return 'already';
    }
  }
  return 'no-tab';
})()`;

/** iframe 内：面板状态（历史按钮在不在 / 会话行数） */
const IM_PANEL_JS = `(function(){
  var b=document.querySelector('.history-conv-btn');
  var n=document.querySelectorAll('.eb-conv-item').length;
  return JSON.stringify({btn:!!b, convs:n, txt:b?(b.innerText||'').replace(/\\s+/g,''):''});
})()`;

/** iframe 内：展开「查看全部历史消息」 */
const IM_HIST_JS = `(function(){
  var b=document.querySelector('.history-conv-btn')||document.querySelector('[class*=history-conv]');
  if(!b) return 'no-btn';
  var t=(b.innerText||'').replace(/\\s+/g,'');
  if(t.indexOf('收起')>=0) return 'already';
  b.click();
  return 'ok';
})()`;

/** iframe 内：读会话列表（结构化字段，别用整段文本正则拆） */
const IM_CONVS_JS = `(function(){
  var out=[];
  var els=document.querySelectorAll('.eb-conv-item');
  for(var i=0;i<els.length;i++){
    var e=els[i];
    var g=function(sel){var x=e.querySelector(sel);return x?(x.innerText||'').replace(/\\s+/g,' ').trim():'';};
    out.push({
      id: String(e.id||''),
      name: g('.eb-conv-title-text'),
      tag: g('.eb-conv-title-tag'),
      date: g('.eb-conv-item-time'),
      preview: g('.eb-conv-item-msg-content')
    });
  }
  return JSON.stringify(out);
})()`;

/** iframe 内：点开指定会话（id 稳定，列表会重排也不怕） */
const IM_PICK_JS = (id) => `(function(){
  var e=document.getElementById(${JSON.stringify(String(id))});
  if(!e){ var els=document.querySelectorAll('.eb-conv-item');
    for(var i=0;i<els.length;i++){ if(String(els[i].id) === ${JSON.stringify(String(id))}){ e=els[i]; break; } } }
  if(!e) return 'no-item';
  e.click();
  return 'ok';
})()`;

/** iframe 内：读当前会话的消息条目 */
const IM_MSGS_JS = `(function(){${SIDE_FN}
  var items=document.querySelectorAll('.imsdk_msg_list_item');
  var out=[];
  for(var i=0;i<items.length;i++){
    var it=items[i];
    var acc=it.querySelector('.msg_account');
    var content=it.querySelector('.msg_content')||it.querySelector('.msg_main');
    out.push({
      id: String(it.getAttribute('limoo_message_id')||it.id||''),
      timeText: acc?(acc.innerText||'').replace(/\\s+/g,' ').trim():'',
      content: content?(content.innerText||'').trim():'',
      /* .my_msg 是淘宝自己给我方消息打的 class，命中就用它；
         没有（改版 / class 只在气泡上）再走统一的左右留白判定。 */
      side: it.querySelector('.my_msg') ? 1 : wmSide(content||it),
      mine: (it.querySelector('.my_msg') ? 1 : wmSide(content||it)) === 1
    });
  }
  return JSON.stringify(out);
})()`;

/** iframe 内：消息区滚到最上面，触发加载更早的消息 */
const IM_SCROLL_JS = `(function(){
  var list=document.querySelector('.msg_list')||document.querySelector('[class*=msg_list]');
  if(!list) return JSON.stringify({sh:0});
  var sh=list.scrollHeight;
  list.scrollTop=0;
  list.dispatchEvent(new Event('scroll',{bubbles:true}));
  return JSON.stringify({sh:sh,ch:list.clientHeight});
})()`;

const MONTH = (m) => m - 1;

/** '11-20' / '11月20日' → ms（无年份：算出来比现在晚一天以上就退回去年） */
function parseDay(s, now) {
  const t = String(s || '').trim();
  if (!t) return 0;
  const ref = now ? new Date(now) : new Date();
  /* 会话列表里的日期是三档写法：绝对日期「12-04」/ 相对日「昨天」「前天」「今天」/ 只有「14:09」。
     相对日和纯时刻原来一律返回 0，导致这些消息没时间戳 ——
     排序排不对，而且「30 分钟内才算新」的提醒闸门对它们形同不存在，会反复播。 */
  const rel = t.match(/^(今天|昨天|前天)\s*(?:(\d{1,2}):(\d{2})(?::(\d{2}))?)?/);
  if (rel) {
    const back = rel[1] === '今天' ? 0 : rel[1] === '昨天' ? 1 : 2;
    return new Date(ref.getFullYear(), ref.getMonth(), ref.getDate() - back,
      +(rel[2] || 0), +(rel[3] || 0), +(rel[4] || 0)).getTime();
  }
  const hm = t.match(/^(\d{1,2}):(\d{2})(?::(\d{2}))?$/);
  if (hm) {
    const d = new Date(ref.getFullYear(), ref.getMonth(), ref.getDate(), +hm[1], +hm[2], +hm[3] || 0);
    /* 比现在还晚，说明是昨晚的时间 */
    return d.getTime() > ref.getTime() + 60000 ? d.getTime() - 86400000 : d.getTime();
  }
  const m = t.match(/^(?:(\d{4})[-/年])?(\d{1,2})[-/月](\d{1,2})/);
  if (!m) return 0;
  let y = m[1] ? +m[1] : ref.getFullYear();
  let d = new Date(y, MONTH(+m[2]), +m[3]);
  if (!m[1] && d.getTime() - ref.getTime() > 86400000) d = new Date(y - 1, MONTH(+m[2]), +m[3]);
  return d.getTime();
}

/** '11月20日 14:21' 或 '顾客-eleme2126… 11月20日 14:21' → ms */
function parseMsgTime(s, now) {
  const t = String(s || '').trim();
  if (!t) return 0;
  const m = t.match(/(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})(?::(\d{2}))?/);
  if (!m) {
    const hm = t.match(/^(\d{1,2}):(\d{2})(?::(\d{2}))?$/);
    if (hm) {
      const ref = now ? new Date(now) : new Date();
      return new Date(ref.getFullYear(), ref.getMonth(), ref.getDate(), +hm[1], +hm[2], +hm[3] || 0).getTime();
    }
    return 0;
  }
  const ref = now ? new Date(now) : new Date();
  let y = m[1] ? +m[1] : ref.getFullYear();
  let d = new Date(y, MONTH(+m[2]), +m[3], +m[4], +m[5], +m[6] || 0);
  if (!m[1] && d.getTime() - ref.getTime() > 86400000) d = new Date(y - 1, MONTH(+m[2]), +m[3], +m[4], +m[5], +m[6] || 0);
  return d.getTime();
}

module.exports = {
  HISTORY_JS, LATEST_JS, READY_JS, parseOrders, tsOf,
  IM_BTN_JS, IM_STATE_JS, IM_OPEN_JS, IM_ALL_JS, IM_HIST_JS,
  IM_PANEL_JS, IM_CONVS_JS, IM_PICK_JS, IM_MSGS_JS, IM_SCROLL_JS,
  parseDay, parseMsgTime,
};
