'use strict';
/**
 * 京东秒送商家端采集脚本（桌面端）
 *
 * 订单路径（用户实测）：首页 → 全部门店 → 订单管理 → 订单查询 → 选时间 → 筛选 → 点订单编号进详情
 * 消息路径（用户实测）：右下角悬浮「客服」→「顾客消息」标签 → 会话列表 → 点会话 → 聊天气泡
 *
 * 这里只放注入到页面里的 JS 片段和纯函数解析；编排在 collector.js::collectJd*。
 * 原则：只点筛选条件、标签和会话，不发消息、不改订单状态。
 */

const { SIDE_FN } = require('./side');

/* ---------------- 订单 ---------------- */

/**
 * 关键实测（2026-11-29）：订单查询的 UI 和接口都不在 store.jddj.com 主文档，
 * 而在 iframe `https://order.jddj.com/static/web/html/pick_assistant.html?...`。
 * 主文档里只有 JD.COM 占位，所以过去拿 document.body 永远读不到订单。
 * 在这个 iframe 里用它自己的会话 fetch 同一站点的 tabQuery/all 就能拿到结构化订单，
 * 不需要签名、不重放请求。只读 GET。
 */
/**
 * 生成京东订单查询脚本。
 *
 * days=7 pageSize=50：补历史（原行为，一次拉全）。
 * days=0 pageSize=20：快采。只查「今天」，单量小、响应也小 —— 这是实测下来的省流做法：
 *   订单接口本身没有更轻的「新单数」变体，只能靠缩窗口 + 缩页长把每次响应压到几 KB。
 * 不变的是：仍然在这个 iframe 里用页面自己的会话 GET，不自己拼签名。
 */
function jdFetchJs(days, pageSize) {
  const dd = Number.isFinite(Number(days)) ? Math.max(0, Math.floor(Number(days))) : 7;
  const ps = Number.isFinite(Number(pageSize)) && Number(pageSize) > 0 ? Math.floor(Number(pageSize)) : 50;
  return `(async function(){
  try {
    function p(n){ return n < 10 ? '0' + n : '' + n; }
    function day(d, end){ return d.getFullYear() + '-' + p(d.getMonth()+1) + '-' + p(d.getDate()) + ' ' + (end ? '23:59:59' : '00:00:00'); }
    var from = day(new Date(Date.now() - ${dd} * 86400000), false);
    var to = day(new Date(), true);
    await new Promise(function(res){ setTimeout(res, 300 + Math.floor(Math.random() * 900)); });
    var u = 'https://order.jddj.com/order/newManager/tabQuery/all?o2oOrderType=10000'
      + '&pageNo=1&pageSize=${ps}&desc=true&sortingType=11'
      + '&startTimeQuery=' + encodeURIComponent(from)
      + '&endTimeQuery=' + encodeURIComponent(to) + '&stationNo=';
    var r = await fetch(u, { credentials: 'include' });
    var j = await r.json();
    var m = (j && j.result && j.result.newOrderinfoMains) || {};
    return JSON.stringify({ status: r.status, code: j && j.code, total: m.totalCount || 0, list: m.resultList || [] });
  } catch (e) {
    return JSON.stringify({ err: String((e && e.message) || e), list: [] });
  }
})()`;
}

/** 默认：近 7 天 × 50 条（补历史用，行为与旧版一致） */
const JD_ORDER_FETCH_JS = jdFetchJs(7, 50);

/** 快采：只查今天 × 20 条 */
const JD_ORDER_FAST_JS = jdFetchJs(0, 20);

/** 京东订单 iframe 的 URL 特征 */
const JD_ORDER_FRAME_RE = /order\.jddj\.com\/static\/web\/html\/pick_assistant\.html/;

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

/** tabQuery/all 的 resultList → 统一订单结构（与美团/淘宝闪购字段一致） */
function parseJdApiOrders(list, store) {
  const out = [];
  for (const raw of list || []) {
    try {
      const no = String(raw.orderId || raw.o2oOrderId || '');
      if (!no) continue;
      const skus = raw.listOrderinfoproduct || [];
      const items = skus.map((x) => ({
        name: String(x.skuName || '').trim(),
        qty: Number(x.itemTotal) || 1,
        price: (Number(x.totalPrice || x.skuPrice) || 0) / 100,
      })).filter((x) => x.name);
      const qty = items.reduce((a, b) => a + b.qty, 0) || Number(raw.sumProduct) || 1;
      const ts = tsApi(raw.orderStartTime || raw.orderPaidTime);
      const d = ts ? new Date(ts) : null;
      const ext = raw.newOrderinfoExtend || {};
      // 实测 orderPayment=1995.5、orderSellerPrice=1978 已经是「元」，不要再除以 100
      const money = (v) => (Number(v) || 0);
      out.push({
        orderNo: no,
        platform: '京东秒送',
        storeId: store.id, storeName: String(raw.stationName || store.name || ''),
        time: d ? `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}` : String(raw.orderStartTime || ''),
        ts,
        customer: String(raw.fullname || '').trim(),
        phone: [raw.telephone, raw.mobile].filter(Boolean).join(' / '),
        tail: tailOf([raw.telephone, raw.mobile].filter(Boolean).join(' ')),
        address: String(raw.fullAddress || '').trim(),
        note: String(ext.orderRemark || '').trim(),
        items,
        qty,
        productName: items.map((x) => x.name).join(' / '),
        estimatedIncome: money(raw.orderSellerPrice),
        actualPaid: money(raw.orderPayment),
        status: String(raw.stationOrderStatus == null ? '' : raw.stationOrderStatus),
        isReserve: false,
        raw: [no, raw.orderStartTime, raw.fullname, items.map((x) => x.name).join(' ')].join(' ').slice(0, 300),
      });
    } catch (e) {}
  }
  return out;
}

function tsApi(s) {
  const m = String(s || '').match(/^(\d{4})-(\d{1,2})-(\d{1,2})[ T](\d{1,2}):(\d{2})(?::(\d{2}))?/);
  if (!m) return 0;
  return new Date(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +m[6] || 0).getTime();
}
function pad(n) { return n < 10 ? '0' + n : String(n); }

/** 展开「订单管理」并点「订单查询」 */
const JD_ORDER_NAV_JS = `(function(){
  var titles=document.querySelectorAll('.jd-sub-menu__title');
  for(var i=0;i<titles.length;i++){
    if((titles[i].innerText||'').replace(/\\s+/g,'')==='订单管理'){ titles[i].click(); return 'menu'; }
  }
  return 'no-menu';
})()`;

const JD_ORDER_CLICK_JS = `(function(){
  var a=document.querySelectorAll('a,li,span,div');
  for(var i=0;i<a.length;i++){
    var e=a[i],t=(e.innerText||'').replace(/\\s+/g,'');
    if(t!=='订单查询') continue;
    var r=e.getBoundingClientRect();
    if(r.left>280||r.width<8||r.height<6) continue;
    e.click(); return 'ok';
  }
  return 'no';
})()`;

/** 是否已进入订单查询页（有日期输入框 + 筛选按钮，且不是骨架） */
const JD_ORDER_READY_JS = `(function(){
  var txt=(document.body.innerText||'').replace(/\\s+/g,' ');
  var inputs=document.querySelectorAll('input');
  var n=0;
  for(var i=0;i<inputs.length;i++){
    var v=String(inputs[i].value||'');
    if(/^\\d{4}-\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}/.test(v)) n++;
  }
  var filter=false;
  var a=document.querySelectorAll('button,a,[class*=btn],span,div');
  for(var i=0;i<a.length;i++){
    var t=(a[i].innerText||'').replace(/\\s+/g,'');
    if(t==='筛选'){ filter=true; break; }
  }
  return JSON.stringify({n:n,filter:filter,skeleton:/JD\\.COM\\s+JD\\.COM/.test(txt),hasNo:/共\\s*\\d+\\s*单/.test(txt),len:txt.length});
})()`;

/** 把两个日期输入框改成 from/to，并触发 React 需要的 input/change/blur 事件 */
const JD_ORDER_DATES_JS = (from, to) => `(function(){
  var want=[${JSON.stringify(from)},${JSON.stringify(to)}];
  var inputs=[].slice.call(document.querySelectorAll('input'));
  var hits=[];
  for(var i=0;i<inputs.length;i++){
    var e=inputs[i],v=String(e.value||'');
    if(!/^\\d{4}-\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}/.test(v)) continue;
    hits.push(e);
  }
  if(hits.length<2) return 'no-input';
  function set(el,val){
    var proto=el instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
    var setter=Object.getOwnPropertyDescriptor(proto,'value').set;
    setter.call(el,val);
    el.dispatchEvent(new Event('input',{bubbles:true}));
    el.dispatchEvent(new Event('change',{bubbles:true}));
    el.dispatchEvent(new Event('blur',{bubbles:true}));
  }
  set(hits[0],want[0]); set(hits[1],want[1]);
  return 'ok';
})()`;

/** 点「筛选」（红色按钮，右侧） */
const JD_ORDER_FILTER_JS = `(function(){
  var a=document.querySelectorAll('button,a,[class*=btn],span,div');
  var best=null;
  for(var i=0;i<a.length;i++){
    var e=a[i];
    if((e.innerText||'').replace(/\\s+/g,'')!=='筛选') continue;
    var r=e.getBoundingClientRect();
    if(r.width<10||r.height<5) continue;
    if(!best||r.left>best.getBoundingClientRect().left) best=e;
  }
  if(!best) return 'no';
  best.click(); return 'ok';
})()`;

/** 点列表里第一个订单编号，进详情 */
const JD_ORDER_OPEN_JS = `(function(){
  var t=document.body.innerText||'';
  var no=(t.match(/\\d{15,22}/)||[])[0];
  if(!no) return 'no';
  var a=document.querySelectorAll('a,span,div,p,button');
  for(var i=0;i<a.length;i++){
    var e=a[i];
    if((e.innerText||'').replace(/\\s+/g,'')!==no) continue;
    var r=e.getBoundingClientRect();
    if(r.width<10||r.height<5) continue;
    e.click(); return 'ok '+no;
  }
  return 'no';
})()`;

/** 从订单详情/列表文字里解析（复用 probe.js 的通用解析，这里补京东特有字段） */
function parseJdOrders(text, s) {
  const P = require('./probe');
  const out = P.parseOrders(text, s, text);
  for (const o of out) {
    // 京东卡片：「客户: 田** (电话: ********0003)」
    if (!o.customer) {
      const m = String(text).match(/客户[：:]\s*([\u4e00-\u9fa5A-Za-z*·]{1,12})/);
      if (m) o.customer = m[1];
    }
    // 「源于2026-11-20 01:23 送达」是送达时间；下单时间优先
    if (!o.time) {
      const m = String(text).match(/源于\s*(\d{4}-\d{1,2}-\d{1,2}\s+\d{1,2}:\d{2})/);
      if (m) o.time = m[1];
    }
  }
  return out;
}

/* ---------------- 消息 ---------------- */

/** 点右下角悬浮「客服」打开面板。面板常驻 DOM（有 .jd-im-tabs 就说明已开），
 *  别用宽度判断——hdpi 下可能是 1×1 的拖拽控制框。 */
const JD_IM_OPEN_JS = `(function(){
  if(document.querySelector('.jd-im-tabs')) return 'already';
  var a=document.querySelectorAll('.jd-im-badge,[class*=jd-im-badge],div,span');
  for(var i=0;i<a.length;i++){
    var e=a[i];
    if((e.innerText||'').replace(/\\s+/g,'')!=='客服') continue;
    var r=e.getBoundingClientRect();
    if(r.width<20||r.height<20) continue;
    var o={bubbles:true,cancelable:true,composed:true,clientX:r.x+r.width/2,clientY:r.y+r.height/2,view:window,button:0,buttons:1};
    try{e.dispatchEvent(new PointerEvent('pointerover',o));}catch(_){}
    try{e.dispatchEvent(new PointerEvent('pointerdown',o));}catch(_){}
    e.dispatchEvent(new MouseEvent('mousedown',o));
    try{e.dispatchEvent(new PointerEvent('pointerup',o));}catch(_){}
    e.dispatchEvent(new MouseEvent('mouseup',o));
    e.dispatchEvent(new MouseEvent('click',o));
    try{e.click();}catch(_){}
    return 'opened';
  }
  return 'no-btn';
})()`;

/** 切到「顾客消息」标签（默认可能是「今日未回复」/「接待中」） */
const JD_IM_TAB_JS = `(function(){
  var a=document.querySelectorAll('.jd-im-tabs-tab-btn,.jd-im-tabs-tab');
  for(var i=0;i<a.length;i++){
    var e=a[i];
    if((e.innerText||'').replace(/\\s+/g,'')!=='顾客消息') continue;
    var box=e.closest('.jd-im-tabs-tab')||e;
    if(/active/.test(String(box.className||''))) return 'already';
    var o={bubbles:true,cancelable:true,composed:true,view:window};
    try{e.dispatchEvent(new PointerEvent('pointerdown',o));}catch(_){}
    e.dispatchEvent(new MouseEvent('mousedown',o));
    try{e.dispatchEvent(new PointerEvent('pointerup',o));}catch(_){}
    e.dispatchEvent(new MouseEvent('mouseup',o));
    e.dispatchEvent(new MouseEvent('click',o));
    try{e.click();}catch(_){}
    return 'ok';
  }
  return 'no-tab';
})()`;

/** 读会话列表：只取「含 badge/avatar 的最小容器」，一个会话一行，避免嵌套重复。
 *  京东的类名带 styled-components 哈希，且会话文字不一定含「尾号/下单了」，
 *  所以先走 badge/avatar 判据，找不到时再退回「列表里带时间的短行」。 */
const JD_IM_CONVS_JS = `(function(){
  var pane=document.querySelector('.jd-im-tabs-tabpane-active')||document.body;
  if(!pane) return JSON.stringify([]);
  var out=[];
  function add(e,force){
    var r=e.getBoundingClientRect();
    if(r.width<80||r.height<14||r.height>110) return;
    var t=(e.innerText||'').replace(/\\s+/g,' ').trim();
    if(!t||t.length>160) return;
    if(!force && !e.querySelector('[class*=jd-im-badge],[class*=jd-im-avatar],[class*=avatar]')) return;
    if(force && !/\\d{1,2}:\\d{2}|刚刚|分钟前|小时前/.test(t)) return;
    var sig=t.slice(0,60);
    if(out.some(function(x){return x.t===sig;})) return;
    var tm=t.match(/20\\d{2}-\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}|\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}|\\d{1,2}:\\d{2}/);
    out.push({t:sig,preview:t.slice(0,160),time:tm?tm[0]:'',cls:String(e.className||'').slice(0,45)});
  }
  var a=pane.querySelectorAll('div,li');
  for(var i=0;i<a.length&&out.length<40;i++) add(a[i],false);
  if(!out.length){
    for(var j=0;j<a.length&&out.length<40;j++) add(a[j],true);
  }
  return JSON.stringify(out);
})()`;

/** 按会话文字点开。实测要点的不是文字层，而是列表项容器（头像 badge 的父节点）；
 *  只 dispatch 到文字 span 上 React 不接，必须走真实 click + pointer 序列。 */
const JD_IM_PICK_JS = (name) => `(function(){
  var want=${JSON.stringify(String(name||'').slice(0,24))};
  var pane=document.querySelector('.jd-im-tabs-tabpane-active');
  if(!pane) return 'no-pane';
  var a=pane.querySelectorAll('div,li');
  var hit=null;
  for(var i=0;i<a.length;i++){
    var e=a[i],r=e.getBoundingClientRect();
    if(r.width<100||r.height<16||r.height>90) continue;
    var t=(e.innerText||'').replace(/\\s+/g,' ').trim();
    if(!t||t.indexOf(want.slice(0,8))<0) continue;
    // 取包含 badge 的最小容器：这才是 React 的点击目标
    if(!e.querySelector('[class*=jd-im-badge],[class*=jd-im-avatar]')) continue;
    hit=e; break;
  }
  if(!hit) return 'no';
  var o={bubbles:true,cancelable:true,composed:true,clientX:hit.getBoundingClientRect().x+20,clientY:hit.getBoundingClientRect().y+20,view:window,button:0,buttons:1};
  try{hit.dispatchEvent(new PointerEvent('pointerdown',o));}catch(_){}
  hit.dispatchEvent(new MouseEvent('mousedown',o));
  try{hit.dispatchEvent(new PointerEvent('pointerup',o));}catch(_){}
  hit.dispatchEvent(new MouseEvent('mouseup',o));
  hit.dispatchEvent(new MouseEvent('click',o));
  try{hit.click();}catch(_){}
  return 'ok';
})()`;

/** 读当前会话聊天气泡。sc-jkvfRO 是气泡本体（实测 7 条稳定命中）；
 *  时间不在气泡里，而在它的祖先容器 sc-iRcyzz 上，所以向上找两层取时间。 */
const JD_IM_MSGS_JS = `(function(){${SIDE_FN}
  var out=[];
  var a=document.querySelectorAll('[class*="sc-jkvfRO"]');
  for(var i=0;i<a.length&&out.length<80;i++){
    var e=a[i],r=e.getBoundingClientRect();
    if(r.width<80||r.height<10) continue;
    var t=(e.innerText||'').replace(/\\u00a0/g,' ').replace(/[ \\t]+/g,' ').replace(/\\s*\\n\\s*/g,' ').trim();
    if(!t||t.length>2000) continue;
    var wrap=e.parentElement&&e.parentElement.parentElement;
    var wt=wrap?(wrap.innerText||''):'';
    var tm=wt.match(/20\\d{2}-\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}(?::\\d{2})?/);
    out.push({t:t.slice(0,1500),time:tm?tm[0]:'',cls:String(e.className||''),y:Math.round(r.top),side:wmSide(e)});
  }
  return JSON.stringify(out);
})()`;

/** 会话头部信息（顾客名/订单号/门店），从聊天区顶部文字块取 */
const JD_IM_HEAD_JS = `(function(){
  var t=(document.body.innerText||'');
  var i=t.indexOf('顾客pin');
  if(i<0) return JSON.stringify({});
  var seg=t.slice(Math.max(0,i-160), i+420).replace(/\\s+/g,' ');
  return JSON.stringify({seg:seg.slice(0,480)});
})()`;

function stamp(d) {
  return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':00';
}

/**
 * 判不出方向时的内容兜底 —— 故意写得很窄。
 * 偏向「顾客」：漏报一条顾客消息（该响没响）比多标一条「客」代价大得多。
 */
const MINE_RE = /(请勿骚扰|加个好友|加个微信|我是做线|老板您好|您好，我是)/;
function guessMine(text) {
  const s = String(text || '').trim();
  if (!s) return false;
  if (MINE_RE.test(s)) return true;
  if (s.includes('老店') && s.includes('专业')) return true;
  if (s.includes('优惠') && s.includes('咨询')) return true;
  if (/1[3-9]\d{9}/.test(s)) return true;      // 留手机号的基本是商家自己
  return false;
}

/** 把气泡文字解析成统一消息结构。
 *  实测气泡内时间形如「2026-11-19 10:54:22 瑞典Lelo…」；「已读/未读」是状态不是内容。
 *
 *  【v3.10 修正】旧版只在「有 timeText」时才做 7 天判断，没有时间的整段照收；
 *  而且返回对象里压根没带 ts，台账只能拿 firstSeen（抓取时间）当消息时间 ——
 *  于是 11 月补历史时读到的几个月前的气泡，永远显示在「近 7 日」。
 *  现在：解析出 ts 才收（allowUnknown 仅用于实时轮兜底），ts 一并回传。 */
function parseJdMsgs(lines, convName, s, days, allowUnknown) {
  const out = [];
  const cutoff = Date.now() - (days || 7) * 86400000;
  for (const line of (lines || [])) {
    let t = String(line.t || line || '').trim();
    if (!t) continue;
    t = t.replace(/^(已读|未读)\s*/, '');
    let timeText = String(line.time || '').trim();
    const tm = t.match(/(20\d{2}-\d{1,2}-\d{1,2}\s+\d{1,2}:\d{2}(?::\d{2})?)/);
    if (tm) {
      if (!timeText) timeText = tm[1];
      t = t.slice(tm[1].length).trim();
    }
    let content = t;
    // 「以上为历史消息」分隔线不是聊天内容（父容器可能带前缀）
    if (/以上为历史消息/.test(content)) continue;
    if (!content) continue;
    const ts = timeText ? Date.parse(timeText.replace(/-/g, '/')) || 0 : 0;
    if (ts && ts < cutoff) continue;          // 早于窗口：不要
    if (!ts && !allowUnknown) continue;       // 时间读不出来：补历史轮直接丢
    /* 方向：页面里 wmSide 判出来的 side（1=我 0=客 -1=判不出）。
       旧版这里是用「您好/亲/收到/感谢」猜的，顾客说一句「收到」就被标成我方，
       用户看到的「很多标错了」主要就是它。判不出时才退回内容兜底，而且兜底写得很窄。 */
    let side = Number(line.side);
    if (!(side === 0 || side === 1)) side = guessMine(content) ? 1 : 0;
    const mine = side === 1;
    out.push({
      storeId: s.id, storeName: s.name, platform: s.platform,
      from: mine ? (s.name || '商家') : (convName || '顾客'),
      mine,
      inConv: true, timeText, preview: content.slice(0, 160), content: content.slice(0, 2000),
      raw: content.slice(0, 300), ts, firstSeen: ts || Date.now(),
    });
  }
  return out;
}

module.exports = {
  JD_ORDER_NAV_JS, JD_ORDER_CLICK_JS, JD_ORDER_READY_JS, JD_ORDER_DATES_JS,
  JD_ORDER_FILTER_JS, JD_ORDER_OPEN_JS, parseJdOrders,
  JD_ORDER_FETCH_JS, JD_ORDER_FAST_JS, jdFetchJs, JD_ORDER_FRAME_RE, parseJdApiOrders,
  JD_IM_OPEN_JS, JD_IM_TAB_JS, JD_IM_CONVS_JS, JD_IM_PICK_JS, JD_IM_MSGS_JS, JD_IM_HEAD_JS,
  parseJdMsgs, stamp,
};
