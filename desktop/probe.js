'use strict';
/**
 * 只读探针：SCRIPT 在平台页里只读取标题/可见文字，不点击、不发请求、不改状态。
 * 解析函数从文字里抽取订单与消息字段，缺什么留空，绝不猜测补值。
 */

// 单帧只读脚本：由主进程对每个 frame 单独执行，绕开跨域 iframe 读不到内容的问题// text = 可见文字；full = textContent（含 CSS 折叠区，去掉 script/style），用于读「展开/点击查看」后的地址、商品明细。全程只读，不点击。
const FRAME_SCRIPT = `(function(){
  var t='', full='';
  try { t=(document.body&&document.body.innerText)||''; } catch(e){}
  try {
    var root=document.body||document.documentElement;
    var clone=root.cloneNode(true);
    var drop=clone.querySelectorAll('script,style,noscript,svg');
    for(var i=0;i<drop.length;i++){ try{drop[i].parentNode.removeChild(drop[i]);}catch(e){} }
    full=(clone.textContent||'').replace(/\\s+/g,' ').slice(0,200000);
  } catch(e){}
  return JSON.stringify({url:location.href,title:document.title||'',text:t,full:full});
})()`;
// 兼容旧测试：SCRIPT 指向单帧脚本（逐帧执行由 collector.read 负责）
const SCRIPT = FRAME_SCRIPT;

/**
 * 逐帧滚动到底：只改变滚动位置，不点击、不提交，用于把「加载更多」的历史订单顶出来。
 * 优先找页面里最高的可滚动容器（平台订单列表常自己套一层 div 滚动，body 并不滚）。
 */
const SCROLL_SCRIPT = `(function(){
  function findScroll(doc){
    var best=null,max=0;
    try{
      var all=doc.querySelectorAll('div,section,main,ul,ol,table');
      for(var i=0;i<all.length;i++){
        var e=all[i];
        try{
          if(e.scrollHeight>e.clientHeight+80 && e.clientHeight>140 && e.scrollHeight>max){max=e.scrollHeight;best=e;}
        }catch(err){}
      }
    }catch(e){}
    return best||doc.scrollingElement||doc.body;
  }
  function push(doc,depth){
    if(depth>5) return;
    try{
      var t=findScroll(doc);
      if(t) t.scrollTop=t.scrollHeight;
      try{ if(doc.scrollingElement) doc.scrollingElement.scrollTop=doc.scrollingElement.scrollHeight; }catch(e){}
      try{ window.scrollTo(0,document.body?document.body.scrollHeight:0); }catch(e){}
      var fs=doc.querySelectorAll('iframe');
      for(var i=0;i<fs.length;i++){
        try{ var cd=fs[i].contentDocument; if(cd&&cd.body) push(cd,depth+1); }catch(e){}
      }
    }catch(e){}
  }
  push(document,0);
  return 1;
})()`;

function str(v) { return String(v == null ? '' : v); }
function has(s, re) { return re.test(s); }

/** 电话规则：只认完整号_短号（或掩码号_短号），尾号/隐藏/暂无一律不抓 */
function cleanPhone(p) {
  const s = str(p).trim();
  if (!s || /尾号|隐藏|暂无|未显示|—|^-+$/.test(s)) return '';
  if (/^(?:1\d{2}[\*xX＊]{2,6}\d{3,4}|1\d{10})_(\d{3,5})/.test(s)) return s;
  const m = s.match(/(1\d{2}[\*xX＊]{2,6}\d{3,4}|1\d{10})\s*转\s*(\d{3,5})/);
  return m ? m[1] + '_' + m[2] : '';
}

/**
 * 从订单页文字里抽订单卡片。
 * 平台真实结构（美团实测）：顾客/电话/地址在「订单编号」前面约 250 字符处，
 * 所以不能只往前取几行——必须以订单编号结尾回溯整张卡片。
 * fullText 是 DOM 的 textContent（含 CSS 折叠区），用于补「展开/点击查看」后的商品名与地址。
 */
function parseOrders(text, store, fullText) {
  const t = str(text);
  const f = str(fullText || '');
  const out = [];
  if (!/订单编号|下单订单编号|订单号/.test(t)) return out;

  const anchors = [...t.matchAll(/订单编号[：:]?\s*(\d{10,})/g)];
  const blocks = anchors.map((m, i) => {
    const end = m.index + m[0].length;
    // 向后取到「复制单号」为止，避免把下一单的顾客信息串进来
    let after = t.slice(end, end + 220);
    const copy = after.indexOf('复制单号');
    if (copy >= 0) after = after.slice(0, copy);
    // 向前回溯到最近的卡片起点（#N / 复制单号 / 建议送达），最多 1200 字符
    const winStart = Math.max(0, m.index - 1200);
    const before = t.slice(winStart, m.index);
    const marks = [...before.matchAll(/(?:^|\n)\s*#\d+(?=\s|\n)|复制单号|(?:^|\n)\s*建议\s*\d{1,2}:\d{2}\s*前送达/g)];
    let start = winStart;
    if (marks.length) {
      const last = marks[marks.length - 1];
      const idx = winStart + last.index;
      start = /复制单号/.test(last[0]) ? idx + last[0].length : idx;
    }
    return t.slice(start, end) + after;
  });

  for (const block of blocks) {
    const o = {
      storeId: store.id, storeName: store.name, platform: store.platform,
      orderNo: '', time: '', customer: '', phone: '', address: '', note: '',
      productName: '', barcode: '', qty: 1, estimatedIncome: '', actualPaid: '',
      isReserve: /预订|预定|预约|预订单/.test(block), status: '',
      raw: block.replace(/\s+/g, ' ').slice(0, 500),
    };
    const noM = block.match(/订单编号[：:]?\s*(\d{10,})/);
    if (noM) o.orderNo = noM[1];
    // 折叠区 textContent 是整页拼接：按本单号截取上下文，避免多单时把第一单的商品/地址套到所有订单
    const np = f && o.orderNo ? f.indexOf(o.orderNo) : -1;
    const ff = np >= 0 ? f.slice(Math.max(0, np - 2200), np + 600) : f;
    const tm = block.match(/(?:下单时间|时间)[：:]?\s*(\d{4}[-/]\d{1,2}[-/]\d{1,2}\s+\d{1,2}:\d{2})/)
      || block.match(/(\d{1,2}[-/]\d{1,2}\s+\d{1,2}:\d{2})\s*下单/);
    if (tm) o.time = tm[1];

    // 顾客：优先实测的「张先生(先生)」独立一行；其次显式标签（必须带冒号，且排除「顾客地址/电话」）
    const cm = block.match(/(?:^|\n)\s*([\u4e00-\u9fa5A-Za-z·]{1,10}\((?:先生|女士)\))\s*(?=\n|$)/)
      || block.match(/(?:顾客姓名|收货人|用户名称|顾客)[：:]\s*([^\n\r]{1,24})/);
    if (cm && !/^(地址|电话|昵称)$/.test(cm[1].trim())) o.customer = cm[1].trim().replace(/\s+(先生|女士)$/, '$1');

    // 电话：主号_短号；「手机尾号/已隐藏」一律不抓
    const ph = block.match(/(1\d{2}[\*xX＊]{2,6}\d{3,4}|1\d{10})\s*(?:转|[_])\s*(\d{3,5})/)
      || block.match(/(1\d{2}[\*xX＊]{2,6}\d{3,4}|1\d{10})(?:[_\s]+|$)/);
    if (ph) o.phone = cleanPhone(ph[1] + (ph[2] ? '_' + ph[2] : ''));

    // 地址：可见文字优先；若只有「点击查看」，到折叠区 textContent 里找（遇备注/商品截断）
    const cleanAddr = (v) => String(v||'').split(/备注|商品|下单|复制单号/)[0].trim();
    const am = block.match(/(?:收货地址|顾客地址|外卖地址)[：:]?\s*([^\n\r]{4,120})/);
    if (am && !/点击查看|查看|隐藏/.test(am[1])) o.address = cleanAddr(am[1]);
    else if (ff) {
      const fm = ff.match(/(?:收货地址|顾客地址|外卖地址)[：:]?\s*([^|]{4,120})/);
      if (fm && !/点击查看|查看/.test(fm[1])) o.address = cleanAddr(fm[1]);
    }

    const nm = block.match(/(?:顾客备注|备注)[：:]\s*([^\n\r|]{1,120})/)
      || (ff && ff.match(/备注[：:]\s*([^|]{1,60})/));
    if (nm && !/免凑单|待核销|已核销|自取/.test(nm[1])) o.note = nm[1].split(/商品|收货地址/)[0].trim();

    // 商品：可见区「共N件商品」给总件数；名称到折叠区找（不点击展开）
    /* 总件数：平台文案有两种，别只认老的
       ①旧版「共 3 件商品」→ 3
       ②新版「共 1 个单品 / 3 件」→ 件数是第二个数字（品类数≠件数，混用必错）
       找不到才退回匹配 xN，最后才用默认 1。 */
    const qtyFrom = (s) => {
      if (!s) return 0;
      const a = s.match(/共\s*(\d+)\s*个单品\s*[\/｜|]\s*(\d+)\s*件/);
      if (a) return Number(a[2]) || 0;
      const b = s.match(/共\s*(\d+)\s*件(?:商品)?/);
      if (b) return Number(b[1]) || 0;
      return 0;
    };
    const qtyTotal = qtyFrom(block) || qtyFrom(ff);
    const qmTotal = qtyTotal > 0;
    if (qmTotal) o.qty = qtyTotal;
    else {
      const qm = block.match(/[x×*]\s*(\d+)/);
      if (qm) o.qty = Number(qm[1]) || 1;
    }

    /* 单品名称 + 数量：折叠区 textContent 里是「商品名称：[品牌]名称 规格 xN [品牌]…」连成的一整行。
       关键坑：商品名本身可能带「/」（如 2片/盒），所以绝对不能按「/」切分，
       否则一个商品会被拆成两条、数量也对不上（用户实测：3 件商品显示成 4 行）。
       这里按「[品牌]」作为商品块起点切，块尾的 xN 才是该商品数量。 */
    o.productItems = [];
    let gsec = '';
    if (ff) {
      const gi = ff.indexOf('商品名称');
      if (gi >= 0) {
        gsec = ff.slice(gi + 4).replace(/^[：:]\s*/, '');
        const stop = gsec.search(/收货地址|顾客地址|外卖地址|条码|商品编码|SKU|备注|下单时间|订单编号/);
        if (stop > 0) gsec = gsec.slice(0, stop);
      }
    }
    if (gsec) {
      const chunks = gsec.split(/(?=\[)/)
        .map((x) => x.trim())
        .filter((x) => x.charAt(0) === '[');
      for (const ch of chunks.slice(0, 12)) {
        const qx = ch.match(/[x×*]\s*(\d+)\s*$/);
        let name = ch.replace(/[x×*]\s*\d+\s*$/, '').replace(/[|｜]。?$/, '').trim();
        if (!name) continue;
        // 同一商品在 DOM 里可能被拆成「名称 / 规格」两行，合并进这一条的名字里，不拆成两条
        name = name.replace(/\s{2,}/g, ' ');
        o.productItems.push({ name, qty: qx ? Number(qx[1]) : 1 });
      }
    }
    if (o.productItems.length) {
      // 用不常见分隔符拼接，前端不再按「/」切分
      o.productName = o.productItems.map((x) => x.name).join(' ｜ ').slice(0, 400);
      const sum = o.productItems.reduce((n, x) => n + (Number(x.qty) || 1), 0);
      if (!qmTotal) o.qty = sum;
    } else {
      // 退化：可见区里找「商品名称：xxx」，只当作一条，不再按「/」拆
      const gm2 = block.match(/商品名称[：:]\s*([^\n\r¥￥]{1,120})/);
      if (gm2 && !/预计收入|展开|所属门店|^\s*$/.test(gm2[1])) {
        const nm0 = gm2[1].trim();
        const qx0 = nm0.match(/[x×*]\s*(\d+)\s*$/);
        o.productName = nm0.replace(/[x×*]\s*\d+\s*$/, '').trim().slice(0, 120);
        o.productItems = [{ name: o.productName, qty: qx0 ? Number(qx0[1]) : 1 }];
      }
    }
    const bm = block.match(/(?:条码|商品编码|SKU)[：:]?\s*([A-Za-z0-9_-]{4,40})/)
      || (ff && ff.match(/(?:条码|商品编码|SKU)[：:]?\s*([A-Za-z0-9_-]{4,40})/));
    if (bm) o.barcode = bm[1];

    const em = block.match(/预计收入[：:]?\s*[¥￥]?\s*(\d+(?:\.\d{1,2})?)/)
      || (ff && ff.match(/预计收入[：:]?\s*[¥￥]?\s*(\d+(?:\.\d{1,2})?)/));
    if (em) o.estimatedIncome = em[1];
    // 顾客实付：平台标签有「顾客实付/用户实付/实付金额/实付款/实付」多种写法，缺字段留空不猜
    const payRe = /(?:顾客实付|用户实付|买家实付|订单实付|实付金额|实付款|实付)[：:]?\s*[¥￥]?\s*(\d+(?:\.\d{1,2})?)/;
    const pm = block.match(payRe) || (ff && ff.match(payRe));
    if (pm) o.actualPaid = pm[1];

    /* 京东秒送的字段标签和美团完全不同（客户 / 地址 / 门店 / 源于…送达），
       只在美团那套没解析出来时兜底，不影响已经验证过的美团 32 单。 */
    if (!o.customer) {
      const jc = block.match(/(?:^|\n)\s*客户[：:]\s*([^\n(]{1,20})/);
      if (jc) o.customer = jc[1].trim();
    }
    if (!o.address) {
      const ja = block.match(/(?:^|\n)\s*地址[：:]\s*([^\n]{2,120})/);
      if (ja) o.address = cleanAddr(ja[1]);
    }
    if (!o.time) {
      const jt = block.match(/(?:源于|预计送达)[：:]?\s*(\d{4}-\d{1,2}-\d{1,2}\s+\d{1,2}:\d{2})/);
      if (jt) o.time = jt[1];
    }
    // 「件数: N」是京东的明确字段，必须覆盖：否则手机号里的 *0003 会被 xN 规则误当成 3 件
    const jq = block.match(/件数[：:]?\s*(\d+)/);
    if (jq) o.qty = Number(jq[1]) || o.qty;
    const sm = block.match(/订单状态[：:]?\s*([^\n\r]{2,12})/);
    if (sm) o.status = sm[1].trim();
    if (o.orderNo) out.push(o);
  }
  const seen = new Set();
  return out.filter((o) => {
    if (seen.has(o.orderNo)) return false;
    seen.add(o.orderNo);
    return true;
  });
}

/** 消息列表：抽「昵称 + 时间 + 预览」；系统公告/平台通知不算顾客消息 */
const BAD_FROM = /系统|平台|美团|淘宝闪购|淘宝|京东|小助手|通知|公告|风控|规则|客服平台|商家服务|自动回复/;
function parseMessages(text, store) {
  const t = str(text);
  const out = [];
  const lines = t.split(/[\n\r]+/).map((x) => x.trim()).filter(Boolean);
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const tm = line.match(/^(\d{1,2}:\d{2})$/);
    if (!tm) continue;
    const from = (lines[i - 2] || '').slice(0, 24);
    const preview = (lines[i - 1] || '').slice(0, 80);
    if (!from || BAD_FROM.test(from)) continue;
    if (/^[已读未读发送]{2,}$/.test(preview)) continue;
    // 消息内容：优先时间行上一行；若是「门店新客」这类标签但再上一行更长，取更长的一段
    let content = preview;
    if (/^(门店新客|新客|系统提示|平台通知)$/.test(preview) && lines.length > i + 1) {
      const next = lines[i + 1];
      if (next && !/^\d{1,2}:\d{2}$/.test(next) && !BAD_FROM.test(next)) content = next.slice(0, 200);
    }
    out.push({
      storeId: store.id, storeName: store.name, platform: store.platform,
      from, user: from, content, preview: content, timeText: tm[1],
      raw: (from + ' ' + content + ' ' + tm[1]).slice(0, 200),
    });
  }
  const seen = new Set();
  return out.filter((m) => {
    const k = m.from + '|' + m.preview + '|' + m.timeText;
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  }).slice(0, 50);
}

/**
 * 时间范围切换：订单/历史页专用。
 * 平台的筛选常常是「先点开一个显示『今日』的小控件，再在下拉里选『近7日』」，
 * 只按文字完全相等找，命中率很低 —— 这是「7 天订单抓不全」的关键原因。
 * 这里做两段：OPEN_RANGE_SCRIPT 点开时间控件，PICK_7D_SCRIPT 在展开的选项里选近7日。
 * 只点筛选控件，绝不点订单卡片、不点会话。
 */
const RANGE_RE_SRC = '近\\\\s*7\\\\s*[日天]|最近\\\\s*7\\\\s*[日天]|近\\\\s*七\\\\s*[日天]|近\\\\s*一周|最近\\\\s*一周|7\\\\s*日\\\\s*内';

const SELECT_7D_SCRIPT = `(function(){
  var re=new RegExp('${RANGE_RE_SRC}');
  var els=document.querySelectorAll('button,a,span,div,li,label,em,i,td');
  for(var i=0;i<els.length;i++){
    var e=els[i];
    var t=(e.innerText||e.textContent||'').replace(/\\s+/g,'').trim();
    if(!t||t.length>10||!re.test(t)) continue;
    try{
      var r=e.getBoundingClientRect();
      if(!r.width||!r.height||r.width>320||r.height>80) continue;
      if(!e.offsetParent) continue;
      e.click();
      return JSON.stringify({ok:true,word:t,tag:e.tagName});
    }catch(err){}
  }
  var cand=[];
  for(var j=0;j<els.length;j++){
    var x=els[j], tx=(x.innerText||'').replace(/\\s+/g,'').trim();
    if(tx&&tx.length<=8&&/(近|最近|今日|今天|昨日|昨天|本周|本月|筛选|日期|时间)/.test(tx)){ if(cand.indexOf(tx)<0&&cand.length<16) cand.push(tx); }
  }
  return JSON.stringify({ok:false,cands:cand});
})()`;

/** 点开订单页顶部那个显示「今日 / 今天 / 全部」的时间筛选控件，把下拉展开 */
const OPEN_RANGE_SCRIPT = `(function(){
  var re=/^(今日|今天|本日|昨日|昨天|全部|近7日|近7天|筛选|日期|时间)/;
  var els=document.querySelectorAll('button,a,span,div,li,label,em,i');
  var best=null;
  for(var i=0;i<els.length;i++){
    var e=els[i];
    var t=(e.innerText||e.textContent||'').replace(/\\s+/g,'').trim();
    if(!t||t.length>8) continue;
    if(!re.test(t)) continue;
    var r; try{ r=e.getBoundingClientRect(); }catch(x){ continue; }
    if(r.width<=0||r.height<=0||r.width>220||r.height>64) continue;
    if(!e.offsetParent) continue;
    // 优先带箭头/下拉意味的（class 里有 select/range/drop/picker）
    var cls=((e.className||'')+' '+(e.parentElement&&e.parentElement.className||'')).toString();
    var score=/select|range|drop|picker|filter|date/i.test(cls)?2:1;
    if(!best||score>best.s) best={e:e,s:score,t:t};
  }
  if(!best) return JSON.stringify({ok:false});
  try{ best.e.click(); }catch(e){}
  return JSON.stringify({ok:true,word:best.t});
})()`;

/**
 * 聊天区滚到顶：历史消息靠「上拉加载更多」，不滚只能看到最近几条。
 * 只改滚动位置，不点击任何按钮。
 */
const CHAT_SCROLL_TOP_SCRIPT = `(function(){
  var W=window.innerWidth||document.documentElement.clientWidth||0;
  var best=null,max=0;
  var all=document.querySelectorAll('div,section,main,ul');
  for(var i=0;i<all.length;i++){
    var e=all[i];
    try{
      var r=e.getBoundingClientRect();
      if(r.left<W*0.30) continue;          // 只在右侧聊天区里找滚动容器
      if(e.scrollHeight>e.clientHeight+40 && e.clientHeight>180 && e.scrollHeight>max){
        max=e.scrollHeight; best=e;
      }
    }catch(x){}
  }
  if(!best) return JSON.stringify({ok:false});
  var before=best.scrollTop;
  best.scrollTop=0;
  try{ best.dispatchEvent(new Event('scroll',{bubbles:true})); }catch(e){}
  return JSON.stringify({ok:true,from:before,h:best.scrollHeight});
})()`;

/* 美团这类「壳页 + 左侧菜单」的后台：homeUrl 是不带 hash 的 .../main/frame，
   壳画得出来但里层路由没进去，右侧内容区是空的 —— 用户说的「必须手动点一下首页」。
   这里把那一「点」自动化：只点平台自己的左侧导航菜单（文字为 首页/工作台/主页），
   不碰订单、不点会话、不改任何平台状态，等价于用户自己点「首页」。 */
const CLICK_HOME_SCRIPT = `(function(){
  try{
    var want = ['首页','工作台','店铺首页','主页'];
    var els = document.querySelectorAll('a,li,span,div,button,p');
    var best = null;
    for (var i = 0; i < els.length; i++){
      var e = els[i];
      var t = (e.textContent || '').replace(/\\s+/g, '');
      if (want.indexOf(t) < 0) continue;
      var r = e.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      if (r.left > 340) continue;                 // 只看左侧菜单区，避免误点正文里的「首页」链接
      if (!best || (r.width <= best.w && r.height <= best.h)) best = { e: e, w: r.width, h: r.height };
    }
    if (!best) return 'no-menu';
    var t2 = best.e;
    for (var k = 0; k < 3 && t2; k++){           // 菜单项常绑在父级 a/li/button 上
      var tag = (t2.tagName || '').toUpperCase();
      if (tag === 'A' || tag === 'LI' || tag === 'BUTTON') break;
      t2 = t2.parentElement;
    }
    (t2 || best.e).click();
    return 'ok';
  }catch(err){ return 'err'; }
})()`;

/* —————— 消息深读（唯一会「点」的采集动作）——————
   平台只有点开会话才加载完整对话，这是它自己的机制。为了把代价压到最小，
   这里只认「带未读标记」的会话项，一次只点一个，读完由调用方决定还是否继续。
   点击本身不改变订单、不发送任何消息，唯一副作用是该会话被平台标为已读。 */

/** 扫描会话列表，给每个会话项打 data-wb-conv 标记；返回未读项 */
const UNREAD_LIST_SCRIPT = `(function(){
  function vis(e){
    try{ var r=e.getBoundingClientRect(); return r.width>2 && r.height>2; }catch(x){ return false; }
  }
  var timeRe=/^(\\d{1,2}:\\d{2}|昨天|前天|\\d{1,2}-\\d{1,2}|\\d{4}-\\d{1,2}-\\d{1,2}|刚刚)$/;
  var all=document.querySelectorAll('div,span,p,li,em,i,b,td,a');
  var anchors=[];
  for(var i=0;i<all.length;i++){
    var e=all[i];
    if(e.children && e.children.length>2) continue;
    var s=(e.textContent||'').replace(/\\s+/g,'').trim();
    if(!s || s.length>12) continue;
    if(!timeRe.test(s)) continue;
    if(!vis(e)) continue;
    anchors.push(e);
  }
  // 从时间行向上收拢到「一个会话项」：宽度明显大于时间文字、高度在合理区间
  function cardOf(a){
    var p=a, best=null;
    for(var k=0;k<5 && p;k++){
      p=p.parentElement;
      if(!p) break;
      var r; try{ r=p.getBoundingClientRect(); }catch(x){ break; }
      if(r.width>170 && r.height>=36 && r.height<=150){ best=p; }
      if(r.width>420) break;
    }
    return best;
  }
  var items=[], seen=[];
  for(var j=0;j<anchors.length;j++){
    var c=cardOf(anchors[j]);
    if(!c) continue;
    if(seen.indexOf(c)>=0) continue;
    seen.push(c);
    var r2; try{ r2=c.getBoundingClientRect(); }catch(x){ continue; }
    if(r2.left>window.innerWidth*0.62) continue;   // 只要左侧列表区，排除右侧聊天面板
    // 未读：纯数字角标 或 class 里带 unread/badge/dot
    var unread=0, tag='';
    var nodes=c.querySelectorAll('*');
    for(var m=0;m<nodes.length;m++){
      var n=nodes[m];
      if(n.children && n.children.length>0) continue;
      var tx=(n.textContent||'').replace(/\\s+/g,'').trim();
      var cls=((n.className||'')+' '+(n.id||'')).toString();
      if(/unread|badge|dot|red|count|num/i.test(cls) && vis(n)){ unread=1; tag=cls.slice(0,40); }
      if(/^\\d{1,2}$/.test(tx) && vis(n)){
        var rr; try{ rr=n.getBoundingClientRect(); }catch(x){ rr=null; }
        if(rr && rr.width<=26 && rr.height<=26){ unread=Number(tx)||1; tag=tag||'num'; }
      }
    }
    // 名字 / 预览 / 时间：项内可见文本行，时间行单独取
    var lines=[], tm='';
    var ls=c.querySelectorAll('*');
    for(var q=0;q<ls.length;q++){
      var el=ls[q];
      if(el.children && el.children.length>0) continue;
      var t=(el.textContent||'').replace(/\\s+/g,' ').trim();
      if(!t || t.length>60) continue;
      if(timeRe.test(t.replace(/\\s/g,''))){ if(!tm) tm=t; continue; }
      if(/^\\d{1,2}$/.test(t)) continue;
      if(!vis(el)) continue;
      if(lines.indexOf(t)<0) lines.push(t);
    }
    var name=lines[0]||'', preview=lines[1]||'';
    items.push({ name:name, preview:preview, time:tm, unread:unread, tag:tag });
  }
  for(var z=0;z<items.length;z++){
    try{ seen[z].setAttribute('data-wb-conv', String(z)); }catch(x){}
  }
  return JSON.stringify({ ok:1, total:items.length, items:items.slice(0,20) });
})()`;

/** 点开第 n 个会话（只点自己打过标记的那个），并给出点击后的判定文本 */
function openConvScript(n) {
  return `(function(){
  try{
    var el=document.querySelector('[data-wb-conv="${Number(n) || 0}"]');
    if(!el) return 'no-target';
    try{ el.scrollIntoView({block:'nearest'}); }catch(e){}
    try{ el.dispatchEvent(new MouseEvent('mousedown',{bubbles:true,cancelable:true})); }catch(e){}
    try{ el.dispatchEvent(new MouseEvent('mouseup',{bubbles:true,cancelable:true})); }catch(e){}
    try{ el.click(); }catch(e){}
    return 'ok';
  }catch(err){ return 'err'; }
})()`;
}

/** 读右侧聊天区最近的若干条：只取左边界超过页面 32% 的叶子文本，避开左侧会话列表 */
const CHAT_TAIL_SCRIPT = `(function(){
  var W=window.innerWidth||document.documentElement.clientWidth||0;
  var all=document.querySelectorAll('div,span,p,li,a,em,b');
  var leaves=[];
  for(var i=0;i<all.length;i++){
    var e=all[i];
    if(e.children && e.children.length>0) continue;
    var t=(e.textContent||'').replace(/\\s+/g,' ').trim();
    if(!t || t.length>300) continue;
    var r; try{ r=e.getBoundingClientRect(); }catch(x){ continue; }
    if(r.width<=2 || r.height<=2) continue;
    if(r.left < W*0.32) continue;
    leaves.push({ t:t, y:r.top });
  }
  leaves.sort(function(a,b){ return a.y-b.y; });
  var lines=leaves.map(function(x){ return x.t; });
  return JSON.stringify({ ok:1, chars:lines.join('').length, lines:lines.slice(-60) });
})()`;

/**
 * 从聊天区文本行里抽「最近 N 条」：以时间行为分隔，日期分隔行（今天/昨天/11月25日）记到 day 上，
 * 便于判断是否落在 7 天内。平台结构差异大，这里只做保守切分；切不出来就把整段原文留给调用方存档。
 */
function parseChatTail(lines, from, store, n) {
  const arr = (lines || []).map((x) => String(x).trim()).filter(Boolean);
  const timeRe = /^(\d{1,2}:\d{2})$/;
  const dayRe = /^(今天|昨天|前天|\d{1,2}月\d{1,2}日|\d{1,2}[-/]\d{1,2}|\d{4}-\d{1,2}-\d{1,2}|星期[一二三四五六日天])$/;
  const drop = /^(已读|未读|发送|撤回|查看更多|查看历史消息|以上是历史消息|以下为新消息)$/;
  const out = [];
  let day = '';
  for (let i = 0; i < arr.length; i++) {
    // 上拉历史后拼接的分段标记：日期只在它自己那一段内有效，不能飘到最近消息上
    if (arr[i] === '\u0000') { day = ''; continue; }
    if (dayRe.test(arr[i])) { day = arr[i]; continue; }
    if (!timeRe.test(arr[i])) continue;
    const body = [];
    for (let j = i + 1; j < arr.length && j <= i + 3; j++) {
      if (timeRe.test(arr[j]) || dayRe.test(arr[j])) break;
      if (drop.test(arr[j])) continue;
      body.push(arr[j]);
    }
    const text = body.join(' ').trim();
    if (!text) continue;
    out.push({
      storeId: store.id, storeName: store.name, platform: store.platform,
      from, user: from, content: text.slice(0, 240), preview: text.slice(0, 80),
      timeText: arr[i], day: day || '',
      raw: (from + ' ' + text + ' ' + (day ? day + ' ' : '') + arr[i]).slice(0, 240),
      deep: true,
    });
  }
  if (!out.length) {
    // 没有时间锚点：把尾部连续文本当成一段，至少留下正文，不编造时间
    const tail = arr.filter((x) => !drop.test(x) && !dayRe.test(x)).slice(-n);
    const text = tail.join(' ').trim();
    if (text) out.push({
      storeId: store.id, storeName: store.name, platform: store.platform,
      from, user: from, content: text.slice(0, 240), preview: text.slice(0, 80),
      timeText: '', day: '', raw: (from + ' ' + text).slice(0, 240), deep: true,
    });
  }
  return out.slice(-n);
}

/** 把「今天/昨天/11月25日」这类日期文字转成时间戳；转不出来就用当前时间，不硬编造 */
function dayToTs(text, now) {
  const t = String(text || '').trim();
  const base = now || Date.now();
  if (!t || /今天/.test(t)) return base;
  if (/昨天/.test(t)) return base - 86400000;
  if (/前天/.test(t)) return base - 2 * 86400000;
  const m = t.match(/(\d{1,2})\s*[-月/]\s*(\d{1,2})/);
  if (m) {
    const mon = Number(m[1]), day = Number(m[2]);
    if (mon >= 1 && mon <= 12 && day >= 1 && day <= 31) {
      const d = new Date(base);
      d.setMonth(mon - 1, day); d.setHours(0, 0, 0, 0);
      if (d.getTime() > base + 86400000) d.setFullYear(d.getFullYear() - 1);
      return d.getTime();
    }
  }
  return base;
}

/**
 * 按「文字完全相等」找元素并派发完整鼠标事件（左侧菜单「订单查询」这类入口用）。
 * 只发 click 经常被 React/Vue 的外层监听吃掉，必须补齐 pointerdown → mouseup 整串。
 */
const CLICK_EXACT = (label) => `(function(want){
  want=String(want||'').replace(/\s+/g,'');
  if(!want) return 'no-target';
  var els=[].slice.call(document.querySelectorAll('div,span,a,li,button'));
  var best=null;
  for(var i=0;i<els.length;i++){
    var e=els[i];
    if((e.innerText||'').replace(/\s+/g,'')!==want) continue;
    var r=e.getBoundingClientRect();
    if(r.width<8||r.height<8) continue;
    if(best && r.width*r.height >= best.w*best.h) continue;
    best={e:e,w:r.width,h:r.height,x:r.left+r.width/2,y:r.top+r.height/2};
  }
  if(!best) return 'no-target';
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
})(${JSON.stringify(String(label))})`;

module.exports = {
  SCRIPT, FRAME_SCRIPT, SCROLL_SCRIPT, SELECT_7D_SCRIPT, OPEN_RANGE_SCRIPT, CLICK_HOME_SCRIPT,
  UNREAD_LIST_SCRIPT, openConvScript, CHAT_TAIL_SCRIPT, CHAT_SCROLL_TOP_SCRIPT,
  parseOrders, parseMessages, parseChatTail, dayToTs, cleanPhone, BAD_FROM, CLICK_EXACT,
};
