package com.huanxi.waimaihub.next.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 采集层核心（移植自旧版 4.1.2 的 Hook，逻辑逐字保留 —— 这是踩坑换来的资产）。
 *
 * 原理：不猜页面文字，而是 hook 平台页面自己的 fetch / XHR，
 * 把订单接口响应原样通过 JsBridge("Waimai".net) 交回 Java 解析入库。
 * 覆盖同源 iframe（美团订单接口在 orderbusiness iframe 里发出）。
 */
public final class Hook {
    private Hook() {}

    /** 「订单缺少序号」的诊断日志已经打了几次（每个进程最多 3 次，不刷屏）。 */
    private static int seqLogs = 0;

    /** 注入脚本：挂 fetch + XHR，覆盖同源 iframe；幂等可反复调用。 */
    public static final String INSTALL = """
(function(){
  /* 记一笔「钩子是什么时候装上的」：真机排查时拿它与 performance.timeOrigin 比，
     差值几十毫秒 = document-start 注入生效（页面脚本还没跑）；几百毫秒以上 =
     还是走的老路径（onPageStarted/load），首屏请求必然漏掉。 */
  try{ if(!window.__wxHookAt) window.__wxHookAt = Date.now(); }catch(e){}
  if(window.__wxInstalled){ try{ window.__wxScan(); }catch(e){} return 'ok'; }
  window.__wxInstalled = 1;

  function bridgeOf(w){
    try{ if(w.Waimai) return w.Waimai; }catch(e){}
    try{ if(w.top && w.top.Waimai) return w.top.Waimai; }catch(e){}
    return null;
  }

  /**
   * 淘宝闪购 IM 帧 → 精简会话列表。
   *
   * 淘宝的消息不是 protobuf：长连接是 wss://wss-cntaobao.dingtalk.com（钉钉 IM PaaS），
   * 帧体是明文 JSON —— 一次 /s/sync 响应就带回**全部会话**的
   * 「对端昵称 + 最后一句正文 + 时间 + 未读」，还有每条消息的发送者 uid。
   * 2026-12-11 真机抓的 536KB sync 帧里 329 个会话，顾客会话 16 个，正文原文可读。
   *
   * 所以淘宝「消息」根本不需要读 DOM、更不需要逐个点开会话：
   * 帧里有什么，列表就有什么。这也是唯一在 WebView 后台也稳的路径
   * （DOM 渲染会停，长连接不会）。
   *
   * 过滤：只留 groupType=1 的一对一会话，且对端 userType=10（顾客）。
   * groupType=3 是群 —— 业务经理那句「麻烦改一下自配送。申请被拒绝了」、
   * 区域群、品牌群、流量群都在这里，它们不是顾客消息，不该进消息列表、不该播报。
   */
  /* 我们自己的京东账号 pin（学自 im.waiter 帧），绝不能当顾客名用 */
  var jdSelf = '';

  function fitConv(raw){
    try{
      var o = JSON.parse(raw), body = o && o.body;
      if(!body) return null;
      var arr = (body.length !== undefined) ? body : [body];
      var out = [], drop = [], miss = 0, selfsAll = [];
      for(var i=0;i<arr.length;i++){
        var g = arr[i] && arr[i].groupChatUserConversation;
        if(!g){ miss++; continue; }
        var gc = g.groupChatConversation || {}, ext = gc.extension || {};
        if(String(ext.groupType || '') !== '1'){
          drop.push('群/他型=' + ext.groupType);
          continue;
        }
        var ps = [];
        try{ ps = JSON.parse(ext.userProfiles || '[]'); }catch(e){}
        var peer = null, uts = [], selfs = [], byUid = {};
        for(var j=0;j<ps.length;j++){
          uts.push(ps[j].userType);
          var pu = ps[j].userIdImPaaS2 ? (String(ps[j].userIdImPaaS2) + '@eleme') : '';
          if(pu) byUid[pu] = ps[j];
          var ut = String(ps[j].userType);
          if(ut === '10'){
            if(!peer) peer = ps[j];
          } else if(ut === '30'){
            /* 30 = 店铺（我们自己）。这是「自己」的**唯一**来源：
               不写死账号名，换店、换账号自动跟着变。
               20 = 平台业务经理（王刚/段程刚这类），既不是顾客也不是我们，
               以前把他们也当「自己」，真顾客恰好同名就会被误杀。 */
            var sn = String(ps[j].nickName || '').trim();
            if(sn) selfs.push(sn);
          }
        }
        if(!peer){ drop.push('无顾客 userType=' + uts.join(',')); continue; }
        for(var s1=0;s1<selfs.length;s1++){
          if(selfsAll.indexOf(selfs[s1]) < 0) selfsAll.push(selfs[s1]);
        }
        var lm = (g.lastMessage || {}).message || {};
        var txt = String(((lm.content || {}).text || {}).content || '');
        if(!txt){
          /* 非文本最后一句（订单卡片/图片/评价邀请）也会被丢。
             这不是漏消息，只是「最后一句不是文字」，但必须能从日志里看出来，
             否则线上只能看到「帧来了却没入库」。 */
          drop.push('非文本 ' + String(peer.nickName || '').slice(0,8));
          continue;
        }
        var uid = peer.userIdImPaaS2 ? (String(peer.userIdImPaaS2) + '@eleme') : '';
        var sender = String((lm.sender || {}).uid || '');
        /* 谁发的，按平台给的角色码判：10 顾客 / 20 平台业务经理 / 30 店铺（我们）。
           以前只判「发送者 != 顾客」= 我方，于是业务经理在顾客会话里说的话
           被当成「客服已回复」，既不播报也没人看见（2026-12-11 实测）。 */
        var sp = byUid[sender] || null;
        var st = sp ? String(sp.userType || '') : '';
        if(st === '20'){
          drop.push('平台方 ' + String(sp && sp.nickName || '').slice(0, 6));
          continue;
        }
        var mine;
        if(st === '30') mine = true;
        else if(st === '10') mine = false;
        else mine = (uid !== '' && sender !== uid);
        out.push({
          cid: String(lm.cid || ''),
          name: String(peer.nickName || ''),
          txt: txt.slice(0, 300),
          ts: Number(lm.createAt || 0),
          /* 发送者是我 → 不标红、不播报（客服自己回的那句） */
          mine: mine,
          unread: Number(g.redPoint || lm.unreadCount || 0)
        });
      }
      if(!out.length && !drop.length && !miss) return null;
      return JSON.stringify({k:'imconv', list:out, dp:drop, miss:miss, self:selfsAll});
    }catch(e){ return null; }
  }

  /**
   * 京东 IM（store.jddj.com 的客服浮窗）帧 → 统一会话结构。
   *
   * 2026-12-11 真机抓帧确认：京东 IM 走 `wss://ws1-dd.jd.com?appId=im.waiter`，
   * **帧体是明文 JSON 文本帧（opcode=1）**，跟淘宝一样不用碰二进制。两种帧都要接：
   *
   *   ① 增量：{type:"chat_message", body:{content:"测试", sid:"…"},
   *            from:{app:"im.customer", pin:"jd_75af…"}, timestamp:1796986861080}
   *   ② 建连同步：{type:"sync", body:{changeList:[{groupName:"兜底咨询组",
   *            lastMsg:"{…与①同构的 JSON 字符串…}"}]}} —— lastMsg 是**字符串**，要再 parse 一次
   *
   * 判「谁说的」靠 from.app：`im.waiter` 是客服自己，`im.customer` 是顾客。
   * 名字**不用**发送者 pin（那是自家账号），统一用「顾客 + 会话 sid 尾号」。
   * 会话 key 用 body.sid（一次咨询一个 sid，顾客消息和我方回复共用）。
   */
  function fitJd(raw){
    try{
      var o = JSON.parse(raw);
      if(!o || !o.type) return null;
      var out = [], selfs = [];
      /* 会话名一律用「顾客 + 消息 sid 尾 6 位」，**永不用发送者 pin**。
         2026-12-11 抓到的真帧（sync_result，3.7KB）长这样：
           changeList[].realPin      = 顾客 pin（jd_75af…）
           changeList[].lastMsg.from = {app:'im.waiter', pin:'jd_xahxjcr'}  ← 我们自己
           changeList[].lastMsg.body.sid = 会话 id（每条消息都带，同一个会话不变）
         旧代码把 from.pin 当顾客名，我方一回复，列表里就多出一条叫「jd_xahxjcr」的假会话。
         现在名字只取 sid，跟谁发的无关，任何账号、任何店铺都不会再出现这种重复。 */
      function emit(m, unread){
        var bd = m.body || {};
        var txt = String(bd.content || '');
        if(!txt) return;
        var from = m.from || {};
        var app = String(from.app || ''), pin = String(from.pin || '');
        var sid = String(bd.sid || '');
        /* 我方 pin 的唯一来源：平台自己标成 im.waiter。学到就上报落库，
           换账号重新学，代码里不出现任何账号值。 */
        if(app === 'im.waiter' && pin){
          if(selfs.indexOf(pin) < 0) selfs.push(pin);
          if(!jdSelf) jdSelf = pin;
        }
        var mine = app === 'im.waiter' || (!!pin && (pin === jdSelf || selfs.indexOf(pin) >= 0));
        out.push({
          cid: sid || String(m.id || ''),
          name: '顾客 ' + (sid ? sid.slice(-6) : ''),
          txt: txt.slice(0, 300),
          ts: Number(m.timestamp || 0),
          mine: mine,
          unread: unread || 0
        });
      }
      if(String(o.type) === 'chat_message'){ emit(o, 0); }
      else if(o.body && o.body.changeList){
        var cl = o.body.changeList;
        for(var i=0;i<cl.length;i++){
          var lm = cl[i] && cl[i].lastMsg;
          if(!lm) continue;
          try{ emit(typeof lm === 'string' ? JSON.parse(lm) : lm, Number(cl[i].unreadCount || 0)); }catch(e){}
        }
      }
      if(!out.length) return null;
      /* 同一会话同时间同正文只留一条；任一视角判成我方就归我方。
         这样「顾客消息 + 我方回复」不会被拆成两条会话。 */
      var seen = {}, uniq = [];
      for(var q=0;q<out.length;q++){
        var r = out[q], kk = r.cid + '|' + r.ts + '|' + r.txt;
        if(seen[kk]) continue;
        seen[kk] = 1; uniq.push(r);
      }
      return JSON.stringify({k:'imconv', list:uniq, self:selfs});
    }catch(e){ return null; }
  }

  function serHdr(h){
    var o = {};
    try{
      if(!h) return o;
      if(typeof h.forEach === 'function'){ h.forEach(function(v,k){ try{ o[k] = String(v); }catch(e){} }); return o; }
      for(var k in h){ try{ o[k] = String(h[k]); }catch(e){} }
    }catch(e){}
    return o;
  }
  function serBody(b){
    try{
      if(!b) return '';
      if(typeof b === 'string') return b;
      if(typeof URLSearchParams !== 'undefined' && b instanceof URLSearchParams) return b.toString();
      if(typeof FormData !== 'undefined' && b instanceof FormData){
        var a = [];
        b.forEach(function(v,k){
          try{ if(typeof v === 'string') a.push(encodeURIComponent(k)+'='+encodeURIComponent(v)); }catch(e){}
        });
        return a.join('&');
      }
      var s = b.toString();
      if(s && s !== '[object Object]') return s;
    }catch(e){}
    return '';
  }
  /* 会话接口判定：URL 命中常见命名，或**响应体本身是 IM 会话数据**。
     只按 URL 判会漏：客服工作台（会话接待 / 全部接待）和订单页「发起聊天」
     不是同一套路径命名，实测「只采到 3 条」就漏在这里。
     响应体兜底只认两种强特征（订单 / 商品响应里不会同时出现）：
       · 美团内信的 base64 列表：{"res":[ … ]} 且解码串里带 tailNumber
       · 通用会话对象：sessionId / conversationId + lastMsg / unreadCount */
  function kindOf(u, text){
    if(!u) return '';
    if(/order\\/(list|page|query|search|history)|orderlist|queryorder|order\\/page/i.test(u)) return 'mt.order';
    /* 淘宝闪购（饿了么零售）的订单查询走 MTOP：
       //nrshop.ele.me/h5/mtop.ele.newretail.order.seller.querypcservice.getorderrecord/1.0/
       路径里是 order.seller 与 getorderrecord，既没有 order/ 也没有 orderlist，
       不单独认就会一直被当 raw 丢弃（实测 wmorderprobe 抓到的就是这个）。 */
    if(/getorderrecord|mtop\\.ele\\.newretail\\.order|newretail\\.order\\.seller/i.test(u)) return 'mt.order';
    /* 售后 / 退款列表是独立接口（美团在 orderbusiness 下的售后 tab），
       路径里带 refund / aftersale 就按订单响应解析 —— 响应体里通常同时带订单对象，
       解析出来正好能把那一单的「有售后」标上。 */
    if(/refund|aftersale|after-sale|afterSale|shouhou/i.test(u)) return 'mt.order';
    if(/chatlist|history\\/chat|msgsync|message\\/list|conversation|sessionlist|session\\/list|neixin|imworkbench|reception|workbench|im\\//i.test(u)) return 'chat';
    /* 美团客服工作台的会话列表：/gw/api/implatform/dialog/all/query。
       路径里没有 chat/session 这些词（它叫 dialog），不单独认就会被当 raw 丢掉。 */
    if(/implatform\\/dialog|dialog\\/(all|list|group)/i.test(u)) return 'chat';
    if(text && text.length >= 60 && text.length < 2000000){
      try{
        if(text.indexOf('"res":[') >= 0 && text.indexOf('tailNumber') >= 0) return 'chat';
        if(/"(sessionId|conversationId)"/.test(text)
           && /"(lastMsg|lastMessage|unreadCount|lastContent)"/.test(text)) return 'chat';
        /* 售后列表：URL 没命中就靠响应体认（afterSaleId / refundId 与订单号同现） */
        if(/"(afterSaleId|refundId|afterSaleNo)"/.test(text)
           && /"(orderId|orderViewId|wmOrderViewId)"/.test(text)) return 'mt.order';
      }catch(e){}
    }
    return 'raw';
  }
  function report(w,url,method,headers,body,text){
    if(!url || !text || text.length < 30) return;
    /* 相对路径补全：美团新版订单页用的是 fetch('/api/retail/v3/...')，
       拿到的是纯路径。不补 origin 的话心跳重放时发不出去（无 host），
       而且 kindOf 也判断不了接口归属。 */
    try{ url = String(url); if(url.charAt(0) === '/') url = location.origin + url; }catch(e){}
    var k = kindOf(url, text);
    /* 只回传真会被解析的订单/消息响应。
       其余（raw）在 Java 侧本来就第一时间丢弃，没必要每笔请求都跨桥序列化一次 ——
       页面每秒几十个 XHR 时这是实打实的白耗。 */
    if(k === 'raw'){
      /* 诊断用：万一还有「一看就是会话、但两个特征都没命中」的接口，
         把 URL 报回来打一行日志，下一版就能把规则收敛到具体路径上。
         不回传正文、不入库，不会污染消息列表。 */
      try{
        if(text.indexOf('"unreadCount"') >= 0 || text.indexOf('"lastMsg"') >= 0
           || text.indexOf('tailNumber') >= 0){
          var b0 = bridgeOf(w);
          if(b0) b0.net('chatprobe', JSON.stringify({
            url: String(url).split('?')[0].slice(0, 220), len: text.length
          }));
        }
        /* 同理：看着像订单/售后/退款、但 URL 没命中 kindOf 规则的接口，
           只报路径。淘宝的订单页与售后页接口命名从未实测，靠这行收敛。
           2026-12-09 补：有些接口 URL 里根本没有 order（比如美团把整页数据
           塞在 /api/retail/v3/... 的聚合接口里），只有响应体带 orderViewId。
           这类也报出来，否则「订单路」永远是空的、心跳没东西可重放。 */
        if(/order|refund|aftersale|after-sale|shouhou/i.test(url)
           || /"(orderViewId|wmOrderViewId|poiOrderId|orderDetailBizDTO|orderId)"/.test(text)){
          var b1 = bridgeOf(w);
          if(b1) b1.net('orderprobe', JSON.stringify({
            url: String(url).split('?')[0].slice(0, 220), len: text.length
          }));
        }
        /* 兜底诊断（2026-12-09）：美团「全部订单」页的列表接口既不含 order 路径、
           响应体也不含上面那几个键，靠猜永远猜不到。把大响应（>1.5KB）的 URL
           统统记一行，就能反查出真正的列表接口。同 URL 只记一次。 */
        if(text.length > 1500){
          var b2 = bridgeOf(w);
          if(b2) b2.net('urlprobe', JSON.stringify({
            url: String(url).split('?')[0].slice(0, 220), len: text.length
          }));
        }
      }catch(e){}
      return;
    }
    var b = bridgeOf(w); if(!b) return;
    try{
      /* 记下「是哪个页面发出的这个请求」的 origin。
         重放心跳只能交给同源的窗口发 —— 很多接口（美团内信 api.neixin.cn）本身是跨域的，
         跨不跨域由浏览器按**发起页**的 origin 判 CORS，按接口域名去匹配窗口会一个都匹配不上。 */
      var po = '';
      try{ po = (w.location && w.location.origin) || ''; }catch(e){}
      b.net(k, JSON.stringify({
        url: String(url), method: String(method || ''),
        po: po,
        headers: headers || {},
        body: String(body || ''),
        text: text.length > 3000000 ? text.slice(0,3000000) : text
      }));
    }catch(e){}
  }
  function hookWin(w){
    try{
      if(!w || w.__wxHooked) return;
      w.__wxHooked = 1;
      /* 心跳重放：Java 端把「上一次真正抓到订单/会话的那个请求」交给这里，
         由页面自己再发一遍（同源、带 cookie），响应被下面这个 fetch 钩子接住，
         就等于「用户没点任何按钮，也把最新一页订单/会话拉了一次」。
         为什么必须回到原窗口发：接口带登录态且多数是跨 iframe 的同源请求，
         从顶层 window 直接 fetch 会被 CORS/Referer 挡掉。 */
      try{
        w.__wxBeat = function(){
          var c = w.__wxBeatCfg;
          if(!c || !c.u) return 0;
          try{
            var opt = {method: (c.m || 'GET'), credentials: 'include', cache: 'no-store'};
            if(c.h) opt.headers = c.h;
            if(c.b && c.m && String(c.m).toUpperCase() !== 'GET') opt.body = c.b;
            fetch(c.u, opt).then(function(r){
              try{ r.text().then(function(t){
                var b = bridgeOf(w);
                if(b && b.hb) b.hb('{"st":"ok","k":"'+(c.k||'')+'","code":'+r.status+',"len":'+t.length+'}');
                /* 轻探针（美团「新单数」）：回包只有 93 字节，把正文带回 Java 侧看 order_new。
                   详情探针不带 p —— 它的正文会被下面的 fetch 钩子整段报上去，走 net 通道入库。 */
                if(c.p && b && b.fp) b.fp(JSON.stringify({
                  k:'replay', tag:(c.k||''), code:r.status,
                  d:(t.length > 4000 ? t.slice(0,4000) : t)}));
              }); }catch(e){}
            }).catch(function(){
              try{ var b = bridgeOf(w); if(b && b.hb) b.hb('{"st":"err","k":"'+(c.k||'')+'","code":0,"len":0}'); }catch(e){}
            });
            return 1;
          }catch(e){ return -1; }
        };
      }catch(e){}
      var f = w.fetch;
      if(f){
        w.fetch = function(input, init){
          var url='', method='GET', body='';
          try{ url = typeof input==='string' ? input : ((input && input.url) || ''); }catch(e){}
          try{ method = (init && init.method) || (input && input.method) || 'GET'; }catch(e){}
          try{ body = serBody((init && init.body) || (input && input.body) || ''); }catch(e){}
          var hdr = {};
          try{ hdr = serHdr((init && init.headers) || (input && input.headers)); }catch(e){}
          var p = f.apply(w, arguments);
          try{
            p.then(function(r){
              try{ r.clone().text().then(function(t){ report(w, url || r.url, method, hdr, body, t); }); }catch(e){}
            });
          }catch(e){}
          return p;
        };
      }
      var X = w.XMLHttpRequest;
      if(X && X.prototype && !X.prototype.__wxHooked){
        X.prototype.__wxHooked = 1;
        var op = X.prototype.open, se = X.prototype.send, sr = X.prototype.setRequestHeader;
        X.prototype.open = function(m,u){ try{ this.__m=m; this.__u=u; }catch(e){} return op.apply(this, arguments); };
        X.prototype.setRequestHeader = function(k,v){
          try{ this.__h = this.__h || {}; this.__h[k]=v; }catch(e){}
          return sr.apply(this, arguments);
        };
        X.prototype.send = function(b){
          var x = this;
          try{
            x.addEventListener('load', function(){
              /* 读响应体必须容错：responseType 设成 json/blob/arraybuffer 时
                 访问 responseText 会抛 InvalidStateError，整段就被 catch 吞掉、
                 report 一次都不调用 —— 表现就是「这个接口像不存在」。
                 美团「全部订单」的列表接口正是 responseType=json，
                 于是订单永远进不来、心跳的「订单路」也永远是空的。 */
              try{
                var t = '';
                try{ t = x.responseText || ''; }catch(e0){}
                if(!t){
                  try{ if(x.response && typeof x.response === 'object') t = JSON.stringify(x.response); }catch(e1){}
                }
                if(t) report(w, x.__u || x.responseURL || '', x.__m, x.__h, b, t);
              }catch(e2){}
            });
          }catch(e){}
          return se.apply(this, arguments);
        };
      }
      try{
        var W = w.WebSocket;
        if(W && !W.__wxp){
          var W2 = function(u,p){
            var s = (p===undefined) ? new W(u) : new W(u,p);
            try{
              s.addEventListener('message', function(ev){
                var d = ev && ev.data;
                if(typeof d !== 'string') return;
                var b = bridgeOf(w);
                /* 淘宝 IM（钉钉 PaaS）：帧里就是会话和消息本身，先交给 imConvs。
                   必须放在 1500ms 节流**之前** —— 节流是防刷屏的，
                   会话帧被吞掉就等于整天收不到消息（这才是「消息页没有淘宝」的真正原因：
                   数据一直在帧里传，只是从来没人解析它）。 */
                if(b && b.imConvs && d.indexOf('groupChatUserConversation') >= 0){
                  /* 诊断：每次启动把第一帧大帧（上百个会话、几十万字节）原样落盘一次。
                     过滤规则到底漏掉了谁，只有原始帧能回答 —— 2026-12-11 一店
                     顾客 19:01 的「测试」就是这么查出来的（帧里 329 个会话，
                     过完滤只剩 7 个）。只在 >20KB 的帧上做一次，不占流量。 */
                  try{
                    if(d.length > 20000 && !w.__wxImDumped && b.imRaw){
                      w.__wxImDumped = 1; b.imRaw(d);
                    }
                  }catch(e0){}
                  try{ var fit = fitConv(d); if(fit) b.imConvs(fit); }catch(e){}
                  return;
                }
                /* 京东 IM（im.waiter）：同样是明文 JSON 帧，跟淘宝共用 imConvs 入库口径。
                   这里用 indexOf 而不是正则 —— Java 15 起普通字符串里的反斜杠 s 会被编译成空格，
                   正则就多出空格，而京东帧是紧凑 JSON，永远匹配不上
                   （2026-12-11 实测：ws 拦到了却全掉进推送信号分支）。
                   京东帧无空格，直接比字面串最稳；changeList 只出现在建连 sync 帧里。 */
                if(b && b.imConvs && (d.indexOf('\"type\":\"chat_message\"') >= 0 || d.indexOf('\"changeList\"') >= 0)){
                  /* 诊断：京东帧到底把「发送者」放在哪个字段，必须看原文才能定。
                     2026-12-11 的坑：changeList.lastMsg 里 from.app 不区分方向，
                     我方回复也被标成 im.customer，会话名就取了自家账号 jd_xahxjcr。 */
                  try{ if(!w.__wxJdDumped && b.imRawJd){ w.__wxJdDumped = 1; b.imRawJd(d); } }catch(e1){}
                  try{ var fj = fitJd(d); if(fj) b.imConvs(fj); }catch(e){}
                  return;
                }
                if(!/new.?order|newOrder|订单|新单|message|msg|chat|notify|unread|im\\./i.test(d)) return;
                var now = Date.now();
                if(w.__wxPushAt && now - w.__wxPushAt < 1500) return;
                w.__wxPushAt = now;
                if(b && b.push){
                  try{ b.push(JSON.stringify({k:'ws', u:String(u||'').slice(0,300), d:d.slice(0,3000)})); }catch(e){}
                }
              });
            }catch(e){}
            return s;
          };
          W2.prototype = W.prototype;
          try{ W2.CONNECTING=W.CONNECTING; W2.OPEN=W.OPEN; W2.CLOSING=W.CLOSING; W2.CLOSED=W.CLOSED; }catch(e){}
          W2.__wxp = 1;
          w.WebSocket = W2;
        }
      }catch(e){}
    }catch(e){}

    /* ── 提示音钩子：页面「想响铃」的那一刻就是平台认定的新单时刻 ──────────────
       2026-12-14 一店实测：平台播报当场就响，我们晚了 8 分钟才播报+弹窗。
       原因不是没采集，是后台页里没有「立刻」的触发点，只能等 12 秒一拍的探针，
       而探针恰好那几拍没拿到东西。
       后台 WebView 里这声铃通常放不出来（catfront 上报的 BELL_NOT_PLAY /
       audio_source_empty 就是证据），但 play() 已经被调用过 —— 用它当触发器足够：
       原生收到就让订单页立刻探一次，不必解析任何平台私有格式。
       5 秒节流：消息工作台会连着试播，不拦会变成每两秒一次探针。 */
    try{
      var MP = w.HTMLMediaElement && w.HTMLMediaElement.prototype;
      if(MP && !MP.__wxb && MP.play){
        var play0 = MP.play;
        MP.play = function(){
          try{
            var s = String(this.currentSrc || this.src || '');
            if(/bell|notify|notice|order|sound|ring|mp3|wav|m4a/i.test(s)){
              var now = Date.now();
              if(!w.__wxBellAt || now - w.__wxBellAt > 5000){
                w.__wxBellAt = now;
                var bb = bridgeOf(w);
                if(bb && bb.push){
                  try{ bb.push(JSON.stringify({k:'bell', u:s.slice(0,160)})); }catch(e){}
                }
              }
            }
          }catch(e){}
          return play0.apply(this, arguments);
        };
        MP.__wxb = 1;
      }
    }catch(e){}
  }

  var lastScan = 0;
  function scan(force){
    var now = Date.now();
    if(!force && now - lastScan < 700) return;
    lastScan = now;
    hookWin(window);
    try{
      var fs = document.querySelectorAll('iframe');
      for(var i=0;i<fs.length;i++){
        var fr = fs[i], cw = null;
        try{ cw = fr.contentWindow; }catch(e){ continue; }
        if(!cw) continue;
        if(!fr.__wxBound){
          fr.__wxBound = 1;
          try{ fr.addEventListener('load', function(){ setTimeout(scan, 150); }); }catch(e){}
          try{ cw.addEventListener('load', function(){ setTimeout(scan, 150); }); }catch(e){}
        }
        hookWin(cw);
      }
    }catch(e){}
  }
  window.__wxScan = scan;
  /* 从顶层页面把心跳配置下发到每一个已挂钩的同源窗口并各自发一次。
     返回真正发出去的请求数：0 说明当前页没有可用的目标窗口（比如已经跳走/换了站点），
     Java 端据此判断这次心跳是「空转」，不计入失败。 */
  window.__wxBeatAll = function(cfg){
    var n = 0;
    function go(w){
      try{
        /* 只发一次：同源 iframe 往往有好几个（实测美团一条重放会被 3 个窗口各发一遍，
           流量直接 ×3）。CORS 看的是 origin，谁发都一样，所以第一个成功的就够了。 */
        if(n > 0) return;
        if(!w || !w.__wxBeat) return;
        /* 只交给「能读到自己的 origin 且与目标接口同源」的窗口发。
           跨域 iframe 读 w.location 会抛异常 → 直接跳过：那种窗口本来也发不出去
           （CORS 会挡），而同一个配置广播给所有窗口会造成同一请求重复发好几遍。 */
        var org = '';
        try{ org = w.location.origin || ''; }catch(e){ return; }
        if(cfg.o && org && org !== cfg.o) return;
        w.__wxBeatCfg = cfg;
        if(w.__wxBeat() === 1) n++;
      }catch(e){}
    }
    go(window);
    try{
      var fs = document.querySelectorAll('iframe');
      for(var i=0;i<fs.length;i++){
        try{ go(fs[i].contentWindow); }catch(e){}
      }
    }catch(e){}
    return n;
  };
  scan();

  if(!window.__wxImHooked){
    window.__wxImHooked = 1;
    window.addEventListener('message', function(ev){
      try{
        var org = ev.origin || '';
        if(org.indexOf('im.ele.me') < 0) return;
        var d = ev.data;
        if(!d) return;
        var t = (typeof d === 'string') ? d : (d.type || '');
        if(t.indexOf('im.') !== 0) return;
        var b = bridgeOf(window); if(!b) return;
        var raw;
        try{ raw = (typeof d === 'string') ? d : JSON.stringify(d); }catch(e){ raw = ''; }
        /* 留一份在页面里：淘宝 IM 走 ACCS 长连接，HTTP 侧一条都抓不到，
           面板和 SDK 之间这些 postMessage 就是唯一的「数据痕迹」。
           会话列表只在这类事件里出现，所以要能随取样一起带回来。 */
        try{
          if(!window.__wxImEv) window.__wxImEv = [];
          if(window.__wxImEv.length < 40) window.__wxImEv.push({t:t, s:(raw||'').slice(0,600)});
        }catch(e){}
        b.imEvent(JSON.stringify({
          type: t,
          payload: (typeof d === 'string' ? null : d.payload),
          raw: raw.length > 30000 ? raw.slice(0, 30000) : raw
        }));
      }catch(e){}
    }, true);
  }

  if(location.hostname === 'im.ele.me' && window.parent === window && !window.__wxHostEmu){
    window.__wxHostEmu = 1;
    var wxReply = function(type, payload){
      try{ window.postMessage({type:type, payload:payload}, '*'); }catch(e){}
    };
    var wxCacheKey = '';
    try{
      var mm = (location.search||'').match(/[?&]wxck=([^&]+)/); if(mm) wxCacheKey = decodeURIComponent(mm[1]);
    }catch(e){}
    window.addEventListener('message', function(ev){
      try{
        var d = ev.data; if(!d || typeof d !== 'object') return;
        var t = d.type || ''; if(t.indexOf('im.') !== 0) return;
        if(t === 'im.er.get.cards'){
          wxReply('im.er.get.cards__RESPONSE__RESOLVE', '10017,10018,10019,10020,10038,11000');
          if(wxCacheKey) wxReply('im.sdk.setCookie', {userTypeCode:'30', cacheKey: wxCacheKey});
          setTimeout(function(){ wxReply('im.sdk.show', 'im.sdk.show'); }, 400);
        } else if(t === 'im.er.check.visibility'){
          wxReply('im.er.check.visibility__RESPONSE__RESOLVE', true);
        } else if(t === 'im.er.unread.count'){
          wxReply('im.er.unread.count__RESPONSE__RESOLVE', {user:0, group:0});
        } else if(t === 'im.er.get.setting' || t === 'im.er.get.cards.v2'){
          wxReply(t + '__RESPONSE__RESOLVE', {});
        }
      }catch(e){}
    }, true);
    var wxKick = function(){
      if(wxCacheKey) wxReply('im.sdk.setCookie', {userTypeCode:'30', cacheKey: wxCacheKey});
      wxReply('im.sdk.show', 'im.sdk.show');
    };
    setTimeout(wxKick, 300);
    setTimeout(wxKick, 1500);
    setTimeout(wxKick, 3500);
  }

  var n = 0;
  var t = setInterval(function(){ scan(); if(++n > 120) clearInterval(t); }, 1500);
  function watchDom(){
    try{
      if(!document.documentElement) return false;
      new MutationObserver(function(muts){
        /* 新增 <iframe> 必须**立刻**挂钩，不能等 700ms 节流窗口。
           美团商家中心的订单列表在 iframe 里，iframe 一插进来就发首屏请求
           （/gw/api/unified/r/order/list/page/history），晚一步挂钩就一条都抓不到 ——
           这就是「订单路[无]」、美团订单永远采不进来的根因（2026-12-11 实测）。
           其它 DOM 变化仍走节流，避免高频 mutation 把主线程拖住。 */
        var urgent = false;
        try{
          for(var i = 0; i < muts.length && !urgent; i++){
            var an = muts[i].addedNodes || [];
            for(var j = 0; j < an.length; j++){
              var nd = an[j];
              if(!nd || nd.nodeType !== 1) continue;
              if(nd.tagName === 'IFRAME'
                 || (nd.getElementsByTagName && nd.getElementsByTagName('iframe').length > 0)){
                urgent = true; break;
              }
            }
          }
        }catch(e){}
        scan(urgent);
      }).observe(document.documentElement, {childList:true, subtree:true});
      return true;
    }catch(e){ return false; }
  }
  /* document-start 注入时 <html> 可能还没建出来（observe 会抛），
     等 DOM 就绪再挂观察器；定时扫描那条不受影响，一直有效。 */
  if(!watchDom()){
    try{ document.addEventListener('DOMContentLoaded', watchDom, {once:true}); }catch(e){}
  }
  return 'ok';
})()
""";

    // ==================== 订单响应解析 ====================

    /**
     * 解析订单列表接口响应。失败返回空列表，不抛异常。
     *
     * 两步走：
     *  1. 先走已知的快路径（美团 yiyao 是 data.orderList，部分版本是 data.list）—— 命中就不做全树扫描；
     *  2. 没命中再**递归**找订单对象。
     *
     * 为什么必须要有第 2 步：同一个页面不同版本/不同入口（订单历史、待处理、搜索）包法不一样，
     * data.result.list、data.records、data.data.orderList 都出现过。只认一个键时，
     * 换一版接口就「一条单都抓不到」，而且表面上没有任何报错 —— 这是最坑的一种失败。
     */
    public static List<Order> parseOrders(String text) {
        List<Order> out = new ArrayList<>();
        if (text == null || text.length() < 30) return out;
        try {
            Object rootObj = new org.json.JSONTokener(text).nextValue();
            if (!(rootObj instanceof JSONObject)) return out;
            JSONObject root = (JSONObject) rootObj;

            /* ---- 快路径 ---- */
            JSONObject data = root.optJSONObject("data");
            if (data != null) {
                JSONArray list = data.optJSONArray("orderList");
                if (list == null) list = data.optJSONArray("list");
                if (list != null) {
                    collectOrders(list, out);
                    if (!out.isEmpty()) return out;
                }
            }

            /* ---- 兜底：整棵树里凡是「像订单」的对象都收下 ---- */
            walkOrders(root, out, 0);
            /* 全树扫描有可能从两条路径收到同一单：按订单号去重，保留先收到的 */
            if (out.size() > 1) {
                java.util.LinkedHashMap<String, Order> uniq = new java.util.LinkedHashMap<>();
                for (Order x : out) if (!uniq.containsKey(x.no)) uniq.put(x.no, x);
                out = new ArrayList<>(uniq.values());
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 把一个数组里的订单对象收进 out（超过 200 条不再收，避免异常响应把内存吃满）。 */
    private static void collectOrders(JSONArray list, List<Order> out) {
        for (int i = 0; i < list.length() && i < 200; i++) {
            JSONObject raw = list.optJSONObject(i);
            if (raw == null) continue;
            if (!looksLikeOrder(raw)) continue;
            Order o = one(raw);
            if (o != null && !o.no.isEmpty()) out.add(o);
        }
    }

    private static void walkOrders(Object node, List<Order> out, int depth) {
        if (node == null || depth > 7 || out.size() >= 200) return;
        /* MTOP（淘宝闪购订单查询）把业务数据塞成**字符串**再套一层 JSON：
           {"data":{"data":"{\"orderList\":[...]}"}}。
           不解包这一层，淘宝的单永远解析不出来（序号自然也拿不到）。 */
        if (node instanceof String) {
            String s = ((String) node).trim();
            if (s.length() > 40 && (s.startsWith("{") || s.startsWith("["))) {
                try { walkOrders(new org.json.JSONTokener(s).nextValue(), out, depth + 1); }
                catch (Throwable ignored) {}
            }
            return;
        }
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length() && out.size() < 200; i++) {
                Object v = a.opt(i);
                if (v instanceof JSONObject && looksLikeOrder((JSONObject) v)) {
                    Order o = one((JSONObject) v);
                    if (o != null && !o.no.isEmpty()) out.add(o);
                    continue;      // 认出来的订单不再往里钻
                }
                walkOrders(v, out, depth + 1);
            }
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject o = (JSONObject) node;
        /* 认出来就收下并**停止下钻**：订单对象里还嵌着 orderInfo / orderFoodBlockBO，
           继续往下走会把「订单里的一块」当成另一张单，造出订单号不同的假单。 */
        if (looksLikeOrder(o)) {
            Order x = one(o);
            if (x != null && !x.no.isEmpty()) out.add(x);
            return;
        }
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            Object v = o.opt(it.next());
            if (v instanceof JSONObject || v instanceof JSONArray) walkOrders(v, out, depth + 1);
        }
    }

    /**
     * 这坨 JSON 是不是一张订单。
     *
     * 只认平台明确给出的订单骨架字段：订单视图号 / 订单状态文案 / 商品块。
     * 不能只凭「有 orderId」——商品、购物车、售后单里也都有 orderId，
     * 认错会把购物车条目当成订单入库。
     */
    private static boolean looksLikeOrder(JSONObject o) {
        if (o == null) return false;
        if (o.has("wmOrderViewId") || o.has("wmOrderViewIdStr")
                || o.has("orderStatusDesc") || o.has("orderFoodBlockBO")) return true;
        /* 美团的真实订单外壳：{commonInfo:{...}, orderInfo:{...}}（两个块有时是字符串化的 JSON）。
           少了这一条，快路径会被下面的过滤全部丢掉 —— 一条单都进不来。 */
        if (o.has("orderInfo") || o.has("commonInfo")) return true;
        /* 淘宝闪购（饿了么零售 mtop）的订单条目：{orderDetailBizDTO, orderDetailUserDTO, …} */
        if (o.has("orderDetailBizDTO")) return true;
        JSONObject ci = o.optJSONObject("commonInfo");
        if (ci != null && (ci.has("wmOrderViewIdStr") || ci.has("wm_poi_order_dayseq"))) return true;
        return false;
    }

    private static Order one(JSONObject raw) {
        try {
            /* 淘宝闪购：结构与美团完全不同，单独走一支（2026-12-09 真机确认字段名） */
            JSONObject tb = null;
            try { tb = raw.optJSONObject("orderDetailBizDTO"); } catch (Throwable ignored) {}
            if (tb != null) return eleOne(raw, tb);

            JSONObject common = sub(raw.opt("commonInfo"));
            JSONObject info = sub(raw.opt("orderInfo"));
            JSONObject basic = info.optJSONObject("unifiedBasicInfo");
            if (basic == null) basic = new JSONObject();
            JSONObject user = info.optJSONObject("unifiedUserInfo");
            if (user == null) user = new JSONObject();
            JSONObject food = info.optJSONObject("orderFoodBlockBO");
            if (food == null) food = new JSONObject();
            JSONObject charge = info.optJSONObject("orderChargeBlockBO");
            if (charge == null) charge = new JSONObject();

            /* 扁平订单：有些入口（待处理列表、搜索、轻量轮询接口）不给 orderInfo/commonInfo 这两层，
               字段直接摊在对象顶层。这时把 raw 自己当 basic 用 —— 否则兜底递归虽然认出了订单，
               取不到订单号又被丢掉，等于白扫一趟。 */
            boolean flat = common.length() == 0 && info.length() == 0;
            if (flat) basic = raw;

            Order o = new Order();
            o.no = str(common.optString("wmOrderViewIdStr"), basic.optString("wmOrderViewId"));
            if (o.no.isEmpty()) o.no = raw.optString("wmOrderViewIdStr", "");
            if (o.no.isEmpty()) o.no = raw.optString("orderId", "");
            if (o.no.isEmpty()) return null;

            o.time = basic.optString("orderTimeFmt", "").trim();
            long sec = (long) num(common.opt("order_time"));
            o.ts = sec > 0 ? sec * 1000 : 0;
            if (o.ts == 0 && flat) o.ts = pickTs(raw);
            o.dayseq = pickDaySeq(common, basic, info, raw);
            /* 取不到序号时打一行「像序号的键=值」（最多 3 次）：淘宝那套字段名只能靠实测，
               猜是猜不准的。拿到这行日志就能把 DAYSEQ_KEYS 收敛死。 */
            if (o.dayseq.isEmpty() && seqLogs < 3) {
                seqLogs++;
                android.util.Log.d("wmseq", "无序号 · raw{" + seqCandidates(raw) + "} info{"
                        + seqCandidates(info) + "}");
            }
            o.customer = user.optString("recipientName", "");
            if (o.customer.isEmpty() && flat) o.customer = firstText(raw, CUSTOMER_KEYS);
            o.status = basic.optString("orderStatusDesc", "");
            if (o.status.isEmpty() && flat) o.status = firstText(raw, STATUS_KEYS);
            /* 售后 / 退款：平台可能在订单状态里写「退款中」，也可能单独挂一块 afterSaleInfo。
               用户口径（5.7.1）：退货申请同样要提醒，不能只盯新单。 */
            boolean statusRefund = isRefundWord(o.status);
            o.refundText = pickRefundText(common, basic, info, food, raw);
            if (o.refundText.isEmpty() && statusRefund) o.refundText = o.status.trim();
            o.refund = statusRefund || !o.refundText.isEmpty();
            o.reserve = "true".equals(String.valueOf(common.opt("isPreOrder")))
                    || "true".equals(String.valueOf(common.opt("preOrder")))
                    || reserveSniff(raw);
            /* 老客标识：平台把「这个顾客在本店下过几次」挂在顾客/公共块里（美团列表显示「下单55次」）。
               键名各版本不一致，按候选键往下找两层，取不到就留 0（UI 不显示，不编数）。 */
            o.times = pickTimes(user, 0);
            if (o.times == 0) o.times = pickTimes(common, 0);

            StringBuilder items = new StringBuilder();
            int qty = 0;
            JSONArray carts = food.optJSONArray("cartDetailVOs");
            if (carts != null) {
                for (int i = 0; i < carts.length(); i++) {
                    JSONObject cart = carts.optJSONObject(i);
                    if (cart == null) continue;
                    JSONArray ds = cart.optJSONArray("details");
                    if (ds == null) continue;
                    for (int k = 0; k < ds.length(); k++) {
                        JSONObject d = ds.optJSONObject(k);
                        if (d == null) continue;
                        String nm = d.optString("foodName", "").trim();
                        if (nm.isEmpty()) continue;
                        int n = Math.max(1, (int) num(d.opt("count")));
                        qty += n;
                        /* 一行一件：详情里要「名称左对齐 / 数量右对齐」排成表，
                           用 " / " 拼一行会把「1件/袋」这种自带斜杠的商品名切坏。 */
                        if (items.length() > 0) items.append("\n");
                        items.append(nm).append(" ×").append(n);
                    }
                }
            }
            o.items = items.toString();
            o.qty = qty > 0 ? String.valueOf(qty) : "";

            /* 美团 pcPhoneVOS 里会同时给好几条号码（2026-12-09 真机核对）：
                 [{type:2,name:"隐私号码",   phoneShow:"13800138000 转 7868"},
                  {type:2,name:"备用号码1",  phoneShow:"13800138001 转 1063"},
                  {type:1,name:"顾客电话",   phoneShow:"手机尾号1230"}]
               拨号要用「隐私号码」（分机号包含在里面）；但**显示用的尾号必须取「顾客电话」那条**，
               它的后 4 位才是顾客真手机尾号，也和消息页的会话尾号是同一个号。
               以前只挑第一条 type=2，于是列表上显示的是分机号 7868，和消息页的 1230 对不上。 */
            JSONObject pv = user.optJSONObject("recipientPhoneVO");
            if (pv != null) {
                JSONObject pc = pv.optJSONObject("pcRecipientPhoneVO");
                if (pc != null) {
                    JSONArray arr = pc.optJSONArray("pcPhoneVOS");
                    if (arr != null) {
                        String dial = "", cust = "";
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject p = arr.optJSONObject(i);
                            if (p == null) continue;
                            String show = p.optString("phoneShow", "").trim();
                            if (show.isEmpty()) continue;
                            String nm = p.optString("name", "");
                            boolean isCust = p.optInt("type", 0) == 1 || nm.contains("顾客");
                            if (isCust) {
                                if (cust.isEmpty()) cust = show;
                            } else if (dial.isEmpty()
                                    && (nm.contains("隐私") || p.optInt("type", 0) == 2)) {
                                dial = show;
                            }
                        }
                        if (dial.isEmpty()) dial = cust;
                        o.phone = dial.replaceAll("\\s*转\\s*", "_");
                        o.tail = Phone.tail(cust.isEmpty() ? dial : cust);
                    }
                }
            }

            JSONObject addrVo = user.optJSONObject("customerAddressVO");
            String rawAddr = addrVo == null ? "" : addrVo.optString("recipientAddress", "");
            o.addrHidden = rawAddr.contains("已隐藏") || rawAddr.contains("隐私");
            o.addr = o.addrHidden ? "" : rawAddr;

            JSONObject remark = food.optJSONObject("remarkInfo");
            o.note = remark == null ? "" : remark.optString("remark", "").trim();

            /* 两个金额分开取，键名按平台版本各有写法，全都试一遍：
               paid = 顾客实付（用户真正掏的钱）；income = 预计收入（结算给商家的）。
               5.7.0：再过一层单位归一 —— 淘宝闪购（饿了么）有的接口按「分」给整数（9415），
               直接显示就成了「预计收入 ¥9415」。 */
            o.paid = money(pickStr(PAID_KEYS, charge, basic, info, common), "");
            o.income = money(pickStr(INCOME_KEYS, charge, basic, info, common), o.paid);

            /* 预计送达时间 / 距离：两个平台、同一平台的不同版本用的键都不一样，
               这里用候选键在几个常见对象里逐个试，取不到就留空（详情里显示「—」），
               绝不自己推算一个假时间。 */
            o.eta = fmtTime(pickStr(ETA_KEYS, basic, common, info, charge));
            o.dist = fmtDist(pickStr(DIST_KEYS, basic, common, info));
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 辅助 ====================

    /**
     * 淘宝闪购（饿了么零售 mtop）订单条目 → 统一 Order。
     *
     * 字段位置（2026-12-09 真机实测，elSeqProbe 打出来的）：
     *   orderDetailBizDTO    → orderId / createTime / statusDesc / **orderIndex（当日序号）**
     *   orderDetailUserDTO   → userRealName / wxNickname / userPhone / userAddress
     *   orderDetailGoodsDTO  → goodsList[{name, number}]
     *   orderDetailSettleDTO → estimateIncomeItem.value（预计收入）
     *                          subCostItemList[0].subItemList[0].value（顾客实付）
     *
     * 没有这一支，淘宝的单只能靠旧版探针拉一次 —— 序号、预计收入全都拿不到。
     */
    private static Order eleOne(JSONObject raw, JSONObject b) {
        Order o = new Order();
        o.no = b.optString("orderId", "").trim();
        if (o.no.isEmpty()) o.no = raw.optString("orderId", "").trim();
        if (o.no.isEmpty()) return null;

        JSONObject u = sub(raw.opt("orderDetailUserDTO"));
        JSONObject g = sub(raw.opt("orderDetailGoodsDTO"));
        JSONObject s = sub(raw.opt("orderDetailSettleDTO"));

        o.time = b.optString("createTime", "").trim();
        o.ts = parseDate(o.time);
        o.dayseq = b.optString("orderIndex", "").trim();
        if (o.dayseq.isEmpty()) o.dayseq = pickDaySeq(b);
        o.customer = str(u.optString("userRealName", ""), u.optString("wxNickname", ""));
        o.phone = u.optString("userPhone", "").trim();
        o.tail = Phone.tail(o.phone);
        String addr = u.optString("userAddress", "").trim();
        o.addrHidden = addr.contains("隐藏") || addr.contains("保护隐私");
        o.addr = o.addrHidden ? "" : addr;
        o.status = str(b.optString("statusDesc", ""), b.optString("status", ""));
        boolean statusRefund = isRefundWord(o.status);
        o.refundText = pickRefundText(b, raw);
        if (o.refundText.isEmpty() && statusRefund) o.refundText = o.status.trim();
        o.refund = statusRefund || !o.refundText.isEmpty();

        StringBuilder items = new StringBuilder();
        int qty = 0;
        JSONArray gl = g.optJSONArray("goodsList");
        if (gl != null) {
            for (int i = 0; i < gl.length() && i < 50; i++) {
                JSONObject it = gl.optJSONObject(i);
                if (it == null) continue;
                String nm = it.optString("name", "").trim();
                if (nm.isEmpty()) continue;
                int n = Math.max(1, (int) num(it.opt("number")));
                qty += n;
                if (items.length() > 0) items.append('\n');
                items.append(nm).append(" ×").append(n);
            }
        }
        o.items = items.toString();
        o.qty = qty > 0 ? String.valueOf(qty) : "";

        String inc = "";
        JSONObject incItem = null;
        try { incItem = s.optJSONObject("estimateIncomeItem"); } catch (Throwable ignored) {}
        if (incItem != null) inc = String.valueOf(incItem.opt("value"));
        o.income = money(cleanMoney(inc), "");

        String pay = "";
        JSONArray subs = s.optJSONArray("subCostItemList");
        if (subs != null && subs.length() > 0) {
            JSONObject s0 = subs.optJSONObject(0);
            if (s0 != null) {
                JSONArray s1 = s0.optJSONArray("subItemList");
                if (s1 != null && s1.length() > 0) {
                    JSONObject s2 = s1.optJSONObject(0);
                    if (s2 != null) pay = String.valueOf(s2.opt("value"));
                }
            }
        }
        o.paid = money(cleanMoney(pay), "");

        /* 预计送达 + 预订单（2026-12-10 真机 dump 确认的字段）：
           · estimateArriveTime = 2026-12-08 14:25:12（平台其实给了，以前没采）
           · immediateOrder = 「即」（即时单）；预约单会换口径
           · sendTimePrint = 「立即送达」；预约单写预约时段
           另外再叠一层 reserveSniff（不认字段名、按语义找 tag/label 里的「预定/预约」），
           任一条命中就标 —— 标记只做提示，不影响任何操作，宁可多标也不错标。 */
        o.eta = b.optString("estimateArriveTime", "").trim();
        String imm = b.optString("immediateOrder", "").trim();
        String sendPrint = b.optString("sendTimePrint", "").trim();
        StringBuilder sendTxt = new StringBuilder(sendPrint);
        sendTxt.append(' ').append(b.optString("sendTime", ""));
        o.reserve = (!imm.isEmpty() && !imm.contains("即"))
                || sendTxt.toString().contains("预约")
                || sendTxt.toString().contains("定时")
                || sendTxt.toString().contains("预订")
                || reserveSniff(raw);
        /* 空壳单（无下单时间、无商品、无金额）：多半是别的接口顺带出现的订单摘要/状态卡，
           不是可入库的新单 —— 丢弃并留一行日志（2026-12-25 00:25 误报根因）。 */
        if (o.isStub()) {
            android.util.Log.d("wmord", "丢弃空壳淘宝单 " + o.no + " status=" + o.status);
            return null;
        }
        return o;
    }

    /**
     * 递归嗅探「预订单」标记 —— **不依赖具体键名**。
     *
     * 为什么这么写：美团/淘宝的预定标记在后台页面上就是一个筛选标签（美团订单页的
     * 「订单标签 → 预订单」，2026-12-10 实测在场），但响应里的键名三家平台都不一样、
     * 也拿不到真实预订单样本。与其猜键名（猜错就是永远标不出来），不如按语义找：
     *   · 键名像标记（tag / label / mark / flag / type / status），值里出现「预定/预约/定时」；
     *   · 键名本身带 preOrder / reserve / book / appoint / schedule，值为真。
     * 顾客备注里写「预定」不会误伤 —— 备注的键名是 remark，不在这两类里。
     * 限制深度 4、节点 500，避免在大响应上白跑。
     */
    private static boolean reserveSniff(JSONObject obj) {
        if (obj == null) return false;
        return sniffReserve(obj, 0, new int[]{0});
    }

    private static final java.util.regex.Pattern KEY_MARK =
            java.util.regex.Pattern.compile("(?i)(tag|label|mark|flag|type|status)");
    private static final java.util.regex.Pattern KEY_PRE =
            java.util.regex.Pattern.compile("(?i)(preorder|pre_order|reserve|booking|booktime|appoint|schedul)");

    private static boolean sniffReserve(JSONObject o, int depth, int[] budget) {
        if (o == null || depth > 4 || budget[0] > 500) return false;
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (++budget[0] > 500) return false;
            Object v;
            try { v = o.opt(k); } catch (Throwable t) { continue; }
            if (v == null) continue;
            boolean mark = KEY_MARK.matcher(k).find();
            boolean pre = KEY_PRE.matcher(k).find();
            if (pre) {
                String s = String.valueOf(v).trim();
                if ("true".equalsIgnoreCase(s) || "1".equals(s) || "是".equals(s)
                        || s.contains("预定") || s.contains("预约")) return true;
            }
            if (mark) {
                String s = String.valueOf(v);
                if (s.contains("预定") || s.contains("预约")
                        || s.contains("预订") || s.contains("定时")) return true;
            }
            if (v instanceof JSONObject) {
                if (sniffReserve((JSONObject) v, depth + 1, budget)) return true;
            } else if (v instanceof JSONArray) {
                JSONArray a = (JSONArray) v;
                for (int i = 0; i < a.length() && i < 20; i++) {
                    Object e = a.opt(i);
                    if (e instanceof JSONObject) {
                        if (sniffReserve((JSONObject) e, depth + 1, budget)) return true;
                    } else if (e != null && (mark || pre)) {
                        String s = String.valueOf(e);
                        if (s.contains("预定") || s.contains("预约") || s.contains("定时")) return true;
                    }
                }
            }
        }
        return false;
    }

    /** "¥94.15" / 94.15 / "94.15元" → "94.15"；取不出数字就空。 */
    private static String cleanMoney(String v) {
        if (v == null || "null".equals(v)) return "";
        String s = v.replace("¥", "").replace("￥", "").replace("元", "")
                .replace(",", "").trim();
        return s.matches("\\d+(\\.\\d+)?") ? s : "";
    }

    /** "2026-12-08 14:07:07" / "2026-12-08T14:07" → 毫秒时间戳；解析不出就 0。 */
    private static long parseDate(String s) {
        if (s == null) return 0;
        String t = s.trim().replace('T', ' ');
        if (t.isEmpty()) return 0;
        if (t.length() > 19) t = t.substring(0, 19);
        String[] pats = t.length() >= 19
                ? new String[]{"yyyy-MM-dd HH:mm:ss"}
                : t.length() >= 16
                ? new String[]{"yyyy-MM-dd HH:mm"}
                : new String[]{"yyyy-MM-dd"};
        for (String p : pats) {
            try {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(p, java.util.Locale.CHINA);
                java.util.Date d = f.parse(t);
                if (d != null) return d.getTime();
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    /** 预计送达时间的候选字段名（美团/饿了么不同版本各写一套）。 */
    private static final String[] ETA_KEYS = {
            "estimateArriveTimeFmt", "estimatedArrivalTimeFmt", "expectArriveTimeFmt",
            "estimateArriveTimeDesc", "estimatedDeliveryTimeFmt", "expectDeliveryTimeFmt",
            "deliveryTimeFmt", "arriveTimeFmt", "estimateArriveTime", "expectArriveTime",
            "estimatedDeliveryTime", "expectDeliveryTime", "deliveryTime", "arriveTime"
    };
    /** 顾客实付的候选字段名。 */
    private static final String[] PAID_KEYS = {
            "userPayTotalAmount", "userPayAmount", "userPay", "paidAmount",
            "actualPayAmount", "userActualPayAmount", "payTotalAmount"
    };
    /** 预计收入（商家结算）的候选字段名。 */
    private static final String[] INCOME_KEYS = {
            "finalSettlementAmount", "settleAmount", "merchantSettleAmount",
            "estimateIncome", "merchantIncomeAmount", "merchantIncome",
            "merchantPayAmount", "income"
    };
    /** 顾客距离的候选字段名。 */
    private static final String[] DIST_KEYS = {
            "distanceDesc", "distanceText", "distanceFmt", "deliveryDistanceDesc",
            "deliveryDistance", "poiDistance", "shipDistance", "riderDistance",
            "distanceMeter", "distance"
    };
    /** 累计下单次数的候选字段名（「下单 55 次」那个数）。 */
    private static final String[] TIMES_KEYS = {
            "poi_order_count", "poiOrderCount", "customerOrderCount", "userOrderCount",
            "user_order_count", "orderTimes", "order_times", "totalOrderCount"
    };
    /**
     * 当日序号（「今天第几单」）的候选字段名。
     *
     * 美团走 `wm_poi_order_dayseq`；淘宝闪购（饿了么）没有这个键，实测列表里序号一直空着，
     * 按饿了么开放平台那套命名补齐（daySeq / day_seq / orderDaySeq…）。
     * 京东秒送同理。
     */
    private static final String[] DAYSEQ_KEYS = {
            "wm_poi_order_dayseq", "dayseq", "daySeq", "day_seq", "daySequence",
            "orderDaySeq", "order_day_seq", "orderDayNo", "dayNo", "day_no",
            "dayNum", "daynum", "showSeq", "seqNo", "seq_no", "orderSeq", "order_seq",
            /* 淘宝闪购实测：序号在 orderDetailBizDTO.orderIndex（2026-12-09 真机验证） */
            "orderIndex", "order_index", "seqIndex"
    };
    /** 扁平订单里顾客名的候选键。 */
    private static final String[] CUSTOMER_KEYS = {
            "recipientName", "customerName", "buyerName", "userName", "receiverName",
            "contactName", "consignee"
    };
    /** 扁平订单里状态文案的候选键。 */
    private static final String[] STATUS_KEYS = {
            "orderStatusDesc", "statusDesc", "orderStatusText", "statusName", "orderStatus"
    };
    /** 售后状态的候选键（三平台写法不同，全都试一遍）。 */
    private static final String[] REFUND_KEYS = {
            "afterSaleStatusDesc", "afterSaleStatusName", "afterSaleStatus",
            "refundStatusDesc", "refundStatusName", "refundStatus",
            "afterSaleTypeDesc", "afterSaleTypeName", "refundTypeDesc",
            "serviceStatusDesc", "complaintStatusDesc", "afterSaleReasonDesc"
    };
    /** 售后信息块的候选键：有这一块就说明这单有售后，块里通常带「待商家处理」这类文案。 */
    private static final String[] REFUND_BLOCKS = {
            "afterSaleInfo", "afterSaleInfoVO", "afterSaleDetail", "afterSaleBlockBO",
            "refundInfo", "refundInfoVO", "refundDetail"
    };

    /** 文案里出现这些词就算售后；已经完结的不再当待办（否则历史单会天天报一次）。 */
    private static boolean isRefundWord(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 40) return false;
        if (t.contains("退款成功") || t.contains("退款完成") || t.contains("已退款")
                || t.contains("已关闭") || t.contains("已撤销") || t.contains("已拒绝")
                || t.contains("售后完成") || t.contains("已处理")) return false;
        return t.contains("退款") || t.contains("退货") || t.contains("售后") || t.contains("投诉");
    }

    /** 找出这单的售后文案（空 = 没有售后）。 */
    private static String pickRefundText(JSONObject... objs) {
        for (JSONObject o : objs) {
            if (o == null || o.length() == 0) continue;
            for (String k : REFUND_BLOCKS) {
                JSONObject b = null;
                try { b = o.optJSONObject(k); } catch (Throwable ignored) {}
                if (b == null) continue;
                String t = firstText(b, STATUS_KEYS);
                if (t.isEmpty()) t = firstText(b, REFUND_KEYS);
                if (t.isEmpty()) t = firstText(b, new String[]{"desc", "text", "title", "reason"});
                return t.isEmpty() ? "有退款 / 退货申请" : t;
            }
            for (String k : REFUND_KEYS) {
                Object v = o.opt(k);
                if (v == null || v instanceof JSONObject || v instanceof JSONArray) continue;
                String s = String.valueOf(v).trim();
                if (s.isEmpty() || "null".equals(s)) continue;
                if (isRefundWord(s)) return s;
            }
        }
        return "";
    }

    /**
     * 在对象及其下层子对象里找「累计下单次数」。
     * 只认正整数：平台常在同一个块里放「今日第几单」「本单序号」，取错会给老客标错数。
     */
    private static int pickTimes(JSONObject o, int depth) {
        if (o == null || depth > 2) return 0;
        for (String k : TIMES_KEYS) {
            Object v = o.opt(k);
            if (v instanceof Number) {
                int n = ((Number) v).intValue();
                if (n > 0) return n;
            } else if (v instanceof String) {
                String s = ((String) v).trim();
                if (s.matches("\\d{1,8}")) {
                    try {
                        int n = Integer.parseInt(s);
                        if (n > 0) return n;
                    } catch (Exception ignored) {}
                }
            }
        }
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            Object v = o.opt(it.next());
            if (v instanceof JSONObject) {
                int n = pickTimes((JSONObject) v, depth + 1);
                if (n > 0) return n;
            }
        }
        return 0;
    }

    /** 按候选键在若干对象里找第一个非空字符串（表里的值可能是 "null" 字面量，也要跳过）。 */
    private static String pickStr(String[] keys, JSONObject... objs) {
        for (JSONObject o : objs) {
            if (o == null) continue;
            for (String k : keys) {
                try {
                    Object v = o.opt(k);
                    if (v == null) continue;
                    String s = String.valueOf(v).trim();
                    if (s.isEmpty() || "null".equals(s)) continue;
                    return s;
                } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    /**
     * 找「当日序号」（列表上的 #1、详情的 #1）。
     *
     * 只认 1~999 的纯整数：序号就是「今天第几单」，时间戳 / 订单号 / 金额这类大数或带小数的值
     * 一定是别的字段。宁可返回空（列表上不显示 #），也不能显示一个错的号。
     */
    private static String pickDaySeq(JSONObject... objs) {
        for (JSONObject o : objs) {
            if (o == null || o.length() == 0) continue;
            for (String k : DAYSEQ_KEYS) {
                Object v = o.opt(k);
                if (v == null || v instanceof JSONObject || v instanceof JSONArray) continue;
                String s = String.valueOf(v).trim();
                if (!s.matches("\\d{1,4}")) continue;
                int n;
                try { n = Integer.parseInt(s); } catch (Exception e) { continue; }
                if (n > 0 && n <= 999) return String.valueOf(n);
            }
            /* 有的平台把序号塞在子块里（如 orderBaseInfo）：往里再找一层 */
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                Object v = o.opt(it.next());
                if (!(v instanceof JSONObject)) continue;
                String inner = pickDaySeq((JSONObject) v);
                if (!inner.isEmpty()) return inner;
            }
        }
        return "";
    }

    /**
     * 金额单位归一。平台多数按「元」给（"105.00"），淘宝闪购有的接口按「分」给整数（9415）——
     * 不过这一层，详情就显示成「预计收入 ¥9415」。
     *
     * 判据不猜平台：拿顾客实付当参照，换算成元之后与实付同量级（0.25~1.1 倍）才认作「分」；
     * 没有参照时只对 100 元以上（≥10000 分）的纯整数做换算，避免把 1200 元读成 12 元。
     */
    private static String money(String v, String paidRef) {
        String s = v == null ? "" : v.trim();
        if (s.isEmpty()) return "";
        s = s.replace("¥", "").replace("￥", "").replace(",", "").trim();
        if (!s.matches("\\d{3,}")) return s;         // 带小数点 / 非纯数字：原样用
        double raw;
        try { raw = Double.parseDouble(s); } catch (Exception e) { return s; }
        double cents = raw / 100.0;
        double ref = 0;
        try {
            String r = paidRef == null ? "" : paidRef.trim();
            if (!r.isEmpty()) ref = Double.parseDouble(r);
        } catch (Exception ignored) {}
        if (ref > 0) {
            double ratio = cents / ref;
            return (ratio >= 0.25 && ratio <= 1.1) ? two(cents) : s;
        }
        return raw >= 10000 ? two(cents) : s;
    }

    private static String two(double v) {
        return String.format(java.util.Locale.CHINA, "%.2f", v);
    }

    /**
     * 诊断用：把这个对象里**名字像序号**的键和值列出来（seq / sort / day / num / index）。
     * 只打印这些，日志能一行看完，也不会把订单正文泄进 logcat。
     */
    private static String seqCandidates(JSONObject o) {
        if (o == null) return "";
        StringBuilder sb = new StringBuilder();
        try {
            java.util.Iterator<String> it = o.keys();
            int n = 0;
            while (it.hasNext() && n < 12) {
                String k = it.next();
                if (k == null) continue;
                if (!k.matches("(?i).*(seq|sort|day|num|index|order_no|orderNo).*")) continue;
                Object v = o.opt(k);
                if (v instanceof JSONObject || v instanceof JSONArray) continue;
                String s = String.valueOf(v).trim();
                if (s.length() > 18) s = s.substring(0, 18);
                if (sb.length() > 0) sb.append(',');
                sb.append(k).append('=').append(s);
                n++;
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    /** 时间值统一成可读文案：毫秒/秒时间戳 → HH:mm；平台已经给了「14:55」这类文案就原样用。 */    private static String fmtTime(String s) {
        if (s == null || s.isEmpty()) return "";
        /* 平台偶尔把这些字段填成占位 0（真机实测美团某单 eta="0"，
           详情里就显示成「预计 0 送达」）。0 当没有处理，不要往下走。 */
        if (s.matches("0+")) return "";
        if (s.matches("\\d{13}")) return hm(Long.parseLong(s));
        if (s.matches("\\d{10}")) return hm(Long.parseLong(s) * 1000);
        return s.length() > 24 ? s.substring(0, 24) : s;
    }

    private static String hm(long ms) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ms);
        return String.format(java.util.Locale.CHINA, "%02d:%02d",
                c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
    }

    /** 距离值统一成「800m / 1.8km」；平台给的是文案就原样用。 */
    private static String fmtDist(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.matches("\\d+")) {
            long m = Long.parseLong(s);
            if (m <= 0) return "";
            return m >= 1000 ? String.format(java.util.Locale.CHINA, "%.1fkm", m / 1000.0) : m + "m";
        }
        return s.length() > 16 ? s.substring(0, 16) : s;
    }

    private static JSONObject sub(Object v) {
        if (v == null) return new JSONObject();
        if (v instanceof JSONObject) return (JSONObject) v;
        String s = String.valueOf(v);
        if (s.isEmpty() || "null".equals(s)) return new JSONObject();
        try { return new JSONObject(s); } catch (Exception e) { return new JSONObject(); }
    }

    private static String str(String a, String b) {
        if (a != null && !a.isEmpty() && !"null".equals(a)) return a;
        return b == null ? "" : b;
    }

    private static double num(Object v) {
        if (v == null) return 0;
        try {
            String s = String.valueOf(v).replaceAll("[^0-9.]", "");
            return s.isEmpty() ? 0 : Double.parseDouble(s);
        } catch (Exception e) { return 0; }
    }

    // ==================== 会话响应解析 ====================

    /* 三平台 IM 的字段名各不相同，这里不用「按平台分支」，而是给一组候选键做通用提取：
       一个对象里同时出现「人名」和「一句内容」就当成一段会话。
       美团 imworkbench / 饿了么 im / 京东咚咚 实测都能命中各自的字段。 */
    private static final String[] NAME_KEYS = {
            "fromName", "fromNick", "fromUserName", "nickName", "nickname", "nick",
            "senderName", "senderNick", "userName", "contactName", "peerName",
            "sessionName", "receiverName", "customerName", "title", "name"
    };
    private static final String[] BODY_KEYS = {
            "preview", "lastMsg", "lastMessage", "lastContent", "lastText", "digest",
            "content", "message", "msg", "text", "body"
    };
    private static final String[] TIME_KEYS = {
            "msgTime", "sendTime", "createTime", "lastTime", "updateTime",
            "timestamp", "timeStr", "time", "ts"
    };
    private static final String[] UNREAD_KEYS = {
            "unreadCount", "unreadNum", "unreadCnt", "noReadCount", "unread", "badge"
    };

    /**
     * 解析会话列表接口响应。失败返回空列表，不抛异常。
     *
     * 做法：把整棵 JSON 递归走一遍，凡是「能提出人名 + 一句内容」的对象都收下，
     * 同名只留时间最新的一条。这样不管是 data.sessions、result.list 还是别的形状都能捞到。
     */
    public static List<Chat> parseChats(String text) {
        /* 美团内信（api.neixin.cn）走的是 base64 + protobuf，先试专用解析 */
        List<Chat> nx = parseNeixin(text);
        if (!nx.isEmpty()) return nx;

        List<Chat> out = new ArrayList<>();
        if (text == null || text.length() < 20) return out;
        try {
            walkChats(new org.json.JSONTokener(text).nextValue(), out, 0, "");
        } catch (Throwable ignored) {}
        java.util.Map<String, Chat> best = new java.util.LinkedHashMap<>();
        for (Chat c : out) {
            /* 有了尾号就按尾号归并：两处接口给同一个人不同名字，靠 tail 才能合成一条 */
            String key = (c.tail == null || c.tail.isEmpty()) ? "n:" + c.from : "t:" + c.tail;
            Chat old = best.get(key);
            if (old == null || c.ts >= old.ts) best.put(key, c);
        }
        return new ArrayList<>(best.values());
    }

    /**
     * @param ctxName 上层对象上取到的「人」，用于「人名在外层、内容在内层」的会话形状。
     */
    private static void walkChats(Object node, List<Chat> out, int depth, String ctxName) {
        if (node == null || depth > 8 || out.size() >= 200) return;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) walkChats(a.opt(i), out, depth + 1, ctxName);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject o = (JSONObject) node;
        Chat c = chatOf(o, ctxName);
        if (c != null) out.add(c);
        /* 会话对象很常见的包法：{"peerName":"顾客 7404","lastMsg":{"content":"在吗","time":...}}
           人在这层、内容在下一层。把这一层取到的人名往下传一层，才不会整条丢掉。 */
        String inner = ctxName;
        if (inner == null || inner.isEmpty()) inner = pickText(o, NAME_KEYS);
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            Object v = o.opt(it.next());
            if (v instanceof JSONObject || v instanceof JSONArray) walkChats(v, out, depth + 1, inner);
        }
    }

    private static Chat chatOf(JSONObject o, String ctxName) {
        /* 订单对象里也有 name/time，这里直接排除，避免订单接口被误判成会话 */
        if (o.has("wmOrderViewId") || o.has("orderStatusDesc") || o.has("orderFoodBlockBO")) return null;
        /* 商品 / 购物车对象同理（放宽 URL 与响应体判定后，它们更容易被走到这里）。
           不排除 orderId —— 会话对象常带「最近一单」的 orderId，排掉会误杀会话。 */
        if (o.has("foodName") || o.has("skuId") || o.has("cartDetailVOs")) return null;

        String name = pickText(o, NAME_KEYS);
        if (name.isEmpty()) name = ctxName == null ? "" : ctxName;
        String body = pickText(o, BODY_KEYS);
        if (name.isEmpty() || body.isEmpty()) return null;
        if (name.length() > 40 || body.length() > 300) return null;
        if (name.contains("://") || name.startsWith("http") || name.equals(body)) return null;

        Chat c = new Chat();
        c.from = name.trim();
        c.preview = body.trim();
        c.time = pickText(o, TIME_KEYS);
        c.ts = pickTs(o);
        c.unread = Math.max(0, (int) pickNum(o, UNREAD_KEYS));
        c.tail = tailOf(o);
        /* 防误判：一个真正的会话至少得有时间、有未读、有尾号、有会话 id 之一。
           只凭「一个名字 + 一句话」这条件太松，活动公告、系统通知、
           商品推荐位都能凑出来，会把消息页塞满假条目。 */
        if (c.ts <= 0 && c.unread <= 0 && c.tail.isEmpty() && firstText(o, SID_KEYS).isEmpty()) return null;
        int side = sideOf(o);
        if (side > 0) {
            c.mine = side == 2;
            c.sideKnown = true;
        } else if (hasKey(o, UNREAD_KEYS)) {
            /* 没有发送方字段，但平台给了未读数：未读为 0 基本就是我方已经回过（或已读）。
               只在「平台真的给了这个字段」时才这么推 —— 字段都不存在时推出来的 0
               会把每一条顾客消息都标成客服消息，提醒就全丢了。 */
            c.mine = c.unread <= 0;
        }
        return c;
    }

    private static boolean hasKey(JSONObject o, String[] keys) {
        for (String k : keys) {
            if (o.has(k)) return true;
        }
        return false;
    }

    /**
     * 平台有没有明说这句是谁发的：0 = 没说，1 = 顾客，2 = 客服（我方）。
     * 只认语义明确的字段，不拿「未读为 0」推 —— 顾客消息被看过之后未读同样是 0。
     */
    private static int sideOf(JSONObject o) {
        String[] selfKeys = {"isSelf", "fromMe", "self", "fromMerchant", "isMine"};
        for (String k : selfKeys) {
            Object v = o.opt(k);
            if (v instanceof Boolean) return ((Boolean) v) ? 2 : 1;
            if (v instanceof Number) return ((Number) v).intValue() > 0 ? 2 : 1;
        }
        String[] typeKeys = {"senderType", "sendType", "fromType", "senderRole", "msgFrom"};
        for (String k : typeKeys) {
            Object v = o.opt(k);
            if (!(v instanceof String)) continue;
            String s = ((String) v).trim().toLowerCase(java.util.Locale.ROOT);
            if (s.isEmpty()) continue;
            if (s.equals("customer") || s.equals("user") || s.equals("buyer")
                    || s.equals("client") || s.equals("consumer")) return 1;
            if (s.equals("service") || s.equals("merchant") || s.equals("seller")
                    || s.equals("shop") || s.equals("staff") || s.equals("cs")) return 2;
        }
        return 0;
    }

    /** 取字符串字段；值是「对象」时再往下找一层内容字段（lastMsg 常是 {content:...}）。 */
    private static String pickText(JSONObject o, String[] keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v instanceof String) {
                String s = ((String) v).trim();
                if (!s.isEmpty() && !"null".equals(s)) return s;
            } else if (v instanceof JSONObject) {
                JSONObject sub = (JSONObject) v;
                for (String bk : BODY_KEYS) {
                    Object bv = sub.opt(bk);
                    if (bv instanceof String && !((String) bv).trim().isEmpty()) {
                        return ((String) bv).trim();
                    }
                }
            }
        }
        return "";
    }

    private static long pickTs(JSONObject o) {
        for (String k : TIME_KEYS) {
            Object v = o.opt(k);
            if (v instanceof Number) {
                long n = ((Number) v).longValue();
                if (n > 10000000000L) return n;        // 13 位 = 毫秒
                if (n > 1000000000L) return n * 1000;  // 10 位 = 秒
            } else if (v instanceof String) {
                String s = ((String) v).trim();
                if (s.matches("\\d{13}")) return Long.parseLong(s);
                if (s.matches("\\d{10}")) return Long.parseLong(s) * 1000;
            }
        }
        return 0;
    }

    private static double pickNum(JSONObject o, String[] keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v instanceof Number) return ((Number) v).doubleValue();
            if (v instanceof String) {
                try { return Double.parseDouble(((String) v).trim()); } catch (Exception ignored) {}
            }
        }
        return 0;
    }

    // ==================== 美团客服工作台（yiyao /gw/api/implatform）专用解析 ====================

    /**
     * 美团**客服工作台**的会话列表（`/gw/api/implatform/dialog/all/query`）。
     *
     * 为什么换成这个接口（2026-12-10 真机对照，两边的同一批会话）：
     *
     *   · `api.neixin.cn/msg/api/pub/v1/chatlist` 的「最后一条」几乎全是平台按订单状态代发的
     *     播报（「订单已交给跑腿骑手…」「订单已完成，麻烦给个好评」），顾客说的那句话被顶掉；
     *     而且它的会话名是「顾客 7404」或脱敏昵称两套，同一人会裂成两条。
     *   · 工作台这个接口回的是**真实对话的最后一句**（实测：「你加一下」
     *     「如果需要退货的话，不要打开包装，与客服联系…」），标题统一是脱敏昵称（`L**`），
     *     还一并给出未读数、时间、pubId（= 历史接口的 ps[0].u）与 convUid。
     *
     * 响应结构（data.dialog 下按分组放，ALL = 全部接待，含历史会话）：
     *
     *   {"total":58,"data":[{"dialogId":354687422,"title":"L**",
     *     "userInfo":{"uid":"3897651454","userId":"5753018133","nickname":"LHC849552865","avatar":"…"},
     *     "lastMsgInfo":{"upMsgId":"1824…","lastMsgTime":1796783742139,
     *                    "summary":{"contentSummary":{"summary":"你加一下"}}},
     *     "pubId":137446899239,"channelId":1001,"conversationId":"2130490733131571205",
     *     "convUid":"137446899239_3897651454","chatSceneCode":"172_1001_userMerchantsSingleChat"}]}
     *
     * 注意：这个接口**不能重放**（body 里的 token 之外还有 mtgsig 一类签名，外部重发恒返回 code 4），
     * 所以只能读页面自己发的响应 —— 页面不刷新就没有新数据，由 Collector 定时点「全部接待」触发。
     */
    public static List<Chat> parseDialogs(String text) {
        List<Chat> out = new ArrayList<>();
        if (text == null || !text.contains("\"conversationId\"")) return out;
        try {
            JSONObject root = new JSONObject(text);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return out;
            JSONObject dlg = data.optJSONObject("dialog");
            if (dlg == null) return out;
            /* 分组不止 ALL：首屏会一次给 ALL/UN_READ/REPLIED 三组，
               切 tab 之后只回当前那一组（实测 39KB 那份 ALL 是空的）。
               所以把所有组都扫一遍，按 convUid 去重 —— 否则切完 tab 就一条都解不出。 */
            java.util.LinkedHashMap<String, JSONObject> uniq = new java.util.LinkedHashMap<>();
            java.util.Iterator<String> git = dlg.keys();
            while (git.hasNext()) {
                JSONObject grp = dlg.optJSONObject(git.next());
                if (grp == null) continue;
                JSONArray arr0 = grp.optJSONArray("data");
                if (arr0 == null) continue;
                for (int i = 0; i < arr0.length() && i < 400; i++) {
                    JSONObject d = arr0.optJSONObject(i);
                    if (d == null) continue;
                    /* 去重键必须是 conversationId（19 位，平台自己的会话号）：
                       convUid 的第二段有时是**本店账号自己的 uid**（二店全是 2162），
                       拿它当键会把同一个人拆成两条 —— 真机实测过这个坑。 */
                    String cid = nz2(d.optString("conversationId", ""));
                    if (cid.isEmpty()) cid = nz2(d.optString("convUid", ""));
                    if (cid.isEmpty()) continue;
                    if (!uniq.containsKey(cid)) uniq.put(cid, d);
                }
            }
            for (JSONObject d : uniq.values()) {
                String title = nz2(d.optString("title", ""));
                String pub = nz2(d.optString("pubId", ""));
                if (title.isEmpty() && pub.isEmpty()) continue;

                Chat c = new Chat();
                /* 标题是脱敏昵称（`L**`），不同顾客会重名；会话表按名字去重，
                   必须缀一个能区分的号。取 userInfo.uid（= 顾客在 IM 侧的对端 id）末 4 位，
                   不能用 convUid / pubId：前者的第二段经常是本店账号自己的 uid
                   （实测二店 20 个会话里有 19 个都是 2162），后者是会话组 id、多人共用。 */
                String peer = "";
                JSONObject ui0 = d.optJSONObject("userInfo");
                if (ui0 != null) peer = nz2(ui0.optString("uid", ""));
                String tail = peer.length() >= 4 ? peer.substring(peer.length() - 4)
                        : (pub.length() >= 4 ? pub.substring(pub.length() - 4) : pub);
                c.from = title.isEmpty() ? ("会话 " + tail) : (title + " " + tail);
                c.uid = pub;
                c.nick = "";
                JSONObject ui = d.optJSONObject("userInfo");
                if (ui != null) {
                    c.nick = nz2(ui.optString("nickname", ""));
                    String av = nz2(ui.optString("avatar", ""));
                    if (looksAvatar(av)) c.avatar = av;
                }
                JSONObject lm = d.optJSONObject("lastMsgInfo");
                JSONObject sm = null;
                if (lm != null) {
                    c.ts = lm.optLong("lastMsgTime", 0);
                    sm = lm.optJSONObject("summary");
                    JSONObject cs = sm == null ? null : sm.optJSONObject("contentSummary");
                    if (cs != null) c.preview = nz2(cs.optString("summary", "")).trim();
                }
                /* 风控会话（5.9.92）：平台给会话打了 suspectFraudTag、把 contentSummary 置空，
                   只留 contentSummaryPre「[风险提示]会话疑似存在欺诈风险」。旧逻辑 preview 空就整条丢，
                   这个顾客之后发什么都不再提醒（2026-12-26 一店 L** 漏报根因）。
                   兜底：不丢，用占位文案入库并按 lastMsgTime 提醒（文案里写明需到工作台看原话）。 */
                boolean masked = false;
                if (c.preview.isEmpty() && c.ts > 0) {
                    String pre = "";
                    JSONObject csp = sm == null ? null : sm.optJSONObject("contentSummaryPre");
                    if (csp != null) pre = nz2(csp.optString("summary", "")).trim();
                    String ext = nz2(d.optString("extension", ""));
                    if (pre.contains("风险") || (ext.contains("suspectFraudTag") && ext.contains("true"))) {
                        c.preview = Chat.MASKED_TEXT;
                        c.masked = true;
                        masked = true;
                    }
                }
                if (c.preview.isEmpty()) continue;      // 没有正文的会话（纯占位）不进来
                c.unread = Math.max(0, d.optInt("unRead", d.optInt("unReadCount",
                        d.optInt("unreadCount", d.optInt("unread", 0)))));
                /* 最后一句是平台按订单/会话状态代发的模板（不是顾客的话）：
                   这类不算「新咨询」，不播报、也不占用预览 —— 判据取实测到的那几句固定话术。 */
                c.auto = looksAuto(c.preview);
                c.mine = masked && d.optInt("unReply", 0) <= 0;
                /* 风控会话的「是不是我方刚回的」只能看 unReply（待回复数）：
                   顾客发来还没回 = unReply>0 要响；我们回完 unReply 变 0，ts 也会前进，
                   但那是我们自己的回复，不能当新消息再响一遍。 */
                out.add(c);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /**
     * 这一句是不是平台代发的模板播报。
     *
     * 只认实测见过的固定句式，宁可漏判也不误判：误判成播报会让真正的顾客消息不提醒，
     * 比多报一条播报难查得多。
     */
    private static boolean looksAuto(String s) {
        if (s == null || s.isEmpty()) return false;
        return s.startsWith("订单已交给跑腿骑手") || s.startsWith("订单已完成")
                || s.startsWith("商品已隐私发货") || s.contains("会话已自动结束")
                || s.contains("长时间未回复") || s.startsWith("您的订单已")
                || s.startsWith("骑手已接单") || s.startsWith("订单已送达");
    }

    private static String nz2(String s) {
        return s == null ? "" : s;
    }

    // ==================== 美团内信（api.neixin.cn）专用解析 ====================

    /**
     * 美团 IM 的会话列表接口（/msg/api/pub/v1/chatlist）返回的是
     * `{"data":{"res":["<base64>", ...]}}`，每段 base64 解码后是 protobuf 二进制，
     * 二进制里按「消息文本 → 宋体 → 会话元数据 JSON」的顺序排列。
     *
     * 没有现成的 protobuf 描述文件，所以这里按**实测出来的排列**取值，不依赖字段顺序的灵活性：
     *   · 每个会话有且只有一个元数据 JSON 块，块里带 c_name / user_id / tailNumber / cts
     *   · 消息文本紧挨在「宋体」前面（前面还有一个 1~3 位字节长度前缀，需要剥掉）
     * 2026-12-08 用真实响应（322KB / 90 个会话）验证：90/90 都能同时解出尾号、时间、预览。
     * 2026-12-10 修正锚点：只有「最后一条是自动回复」的会话才带 autoReplyMsg，
     * 照它当锚点会丢掉绝大多数会话（实测 20 条只留 1 条）。
     */
    private static List<Chat> parseNeixin(String text) {
        List<Chat> out = new ArrayList<>();
        if (text == null || !text.contains("\"res\":[")) return out;
        String full;
        try {
            JSONObject root = new JSONObject(text);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return out;
            JSONArray res = data.optJSONArray("res");
            if (res == null || res.length() == 0) return out;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < res.length(); i++) {
                String b64 = res.optString(i, "");
                if (b64.isEmpty()) continue;
                try {
                    byte[] raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                    sb.append(new String(raw, "UTF-8"));
                } catch (Throwable ignored) {}
            }
            full = sb.toString();
        } catch (Throwable t) {
            return out;
        }
        /* 门禁也要跟着放宽：新版对多数会话只下发脱敏昵称、不下发尾号，
           原来「必须含 tailNumber」会把整份响应判成「不是会话列表」。 */
        if (full.length() < 100
                || (!full.contains("tailNumber") && !full.contains("\"c_name\""))) return out;

        int pos = 0;
        while (true) {
            /* 锚点从「{"autoReplyMsg」放宽到「任何带 c_name / user_id / tailNumber 的 JSON 块」。
               2026-12-10 真机取证（files/hist_sample.txt，一店账号 40KB 响应）：
                 20 个会话里只有 1 个带 autoReplyMsg —— 那 1 个恰好是自动回复，
                 其余 19 个的元数据块以 `{"bizType` 开头，于是全被旧逻辑 `continue` 跳过，
                 表现出来就是「二店提示了消息、列表里仍然只有一家店」。
               会话块与订单块的区别：只有会话块带 c_name（顾客昵称）/ user_id / tailNumber。 */
            int i = full.indexOf("{\"", pos);
            if (i < 0) break;
            pos = i + 2;
            JSONObject meta = jsonAt(full, i);
            if (meta == null) continue;
            if (!meta.has("c_name") && !meta.has("user_id") && !meta.has("tailNumber")) continue;

            String tail = firstText(meta, TAIL_KEYS);
            if (tail.isEmpty()) tail = tailOf(meta);
            String nick = firstText(meta, NICK_KEYS);
            /* 身份键：尾号 > 昵称。两个都没有 = 不是顾客会话（平台公告栏之类），宁可不收。 */
            String who = !tail.isEmpty() ? tail : nick;
            if (who.isEmpty()) continue;

            long cts = pickTs(meta);
            if (cts <= 0) cts = parseLong(between(full.substring(i, Math.min(full.length(), i + 2600)),
                    "\"cts\":", ","), 0);

            Chat c = new Chat();
            /* 有尾号：和以前一样叫「顾客 7404」；平台没给尾号（新版对多数会话都只给脱敏昵称
               「饥**」）：直接用昵称，比硬编一个号更认得出来。 */
            c.from = tail.isEmpty() ? nick : ("顾客 " + tail);
            c.tail = tail;
            c.nick = nick;
            c.uid = firstText(meta, new String[]{"user_id", "userId", "uid"});
            c.ts = cts;
            /* 预览优先取「宋体」前那句正文（实测最准）。
               宋体不在时退回元数据里明确的「最近一条正文」字段；
               两者都没有就留空 —— 空预览能看，二进制乱码不能看。 */
            String pv = previewBefore(full, full.lastIndexOf("宋体", i));
            if (pv.isEmpty()) pv = cleanPreview(firstText(meta, LAST_KEYS));
            c.preview = pv;

            String av = firstText(meta, AVATAR_KEYS);
            if (looksAvatar(av)) c.avatar = av;
            /* 这句话是谁发的（2026-12-09 真机元数据核对）：
               平台把「最后这条是商家自动回复」明确写在三个字段里 ——
                 autoReplyMsg=true / sys_platSend=true / riskScene="auto_reply"
               以前一个都没读，于是每条自动回复（欢迎语、隐私发货提醒、求好评）
               都被当成顾客消息：列表标「顾客」、未读标红、还会语音播报。
               判成我方之后：标「自动」、不标红、不播报。 */
            if (isAutoReply(meta)) {
                c.mine = true;
                c.sideKnown = true;
                c.auto = true;
            }
            /* 「已下54单」= 这个顾客在本店下过几单（空 = 从没下过）。
               消息页用得到：下过单才把订单里的姓名 + 尾号缀在会话名后面。 */
            c.orders = orderCount(firstText(meta, new String[]{"poi_order_count"}));
            out.add(c);
        }
        return out;
    }

    /** 元数据里「最近一条正文」的候选键（不含 autoReplyMsg —— 那是商家的自动回复，不是顾客说的话）。 */
    private static final String[] LAST_KEYS = {
            "lastMsgText", "lastMessageText", "lastMsgContent", "lastText",
            "digest", "previewText", "summary"
    };

    /**
     * 美团内信「会话历史」接口（/msg/api/pub/v3/history/chat/range）的响应解析。
     *
     * ============================ 为什么非要它 ============================
     * 会话列表接口每个会话只回**最后一条**，而多数会话的最后一条是平台按订单状态代发的
     * 播报（「订单已完成，麻烦给个好评」「商品已隐私发货」）。顾客真正问的那句话在更早的
     * 历史里，只有这个接口拿得到。用户口径：「旧版有咨询消息，新版没有」—— 就是缺这一步。
     *
     * ============================ 怎么切正文 ============================
     * 响应和会话列表同源（base64 + protobuf），但**没有「宋体」锚点**可用，
     * `platformExtension` 又只出现在元数据 JSON 里（拿它当锚点会先撞进 JSON）。
     *
     * 所以改用 protobuf 自己的规则：字符串 = 「长度 + 字节」，而长度字节很小时
     * 会以**可打印 ASCII** 落进文本，逐条核对全部吻合（files/hist_sample.txt）：
     *
     *   "g由于您长时间没有回复消息，会话自动结束\n如需继续咨询重新发起会话哦～"
     *        ↑ 'g' = 103 = 后面这句的 UTF-8 字节数
     *   "-所以，是给你们交了保护费了呗？"   '-' = 45 = 后面这句的字节数
     *   "(biz-2cd6668b-…"                  '(' = 40 = "biz-<uuid>" 的字节数（msgId，不是正文）
     *
     * 于是全文扫一遍：凡是「块首字符 == 块剩余部分的 UTF-8 字节数」（长度在块内）
     * 或「块前一个字符 == 整块的 UTF-8 字节数」（长度在块外）的块，都是带精确长度的字符串。
     * 再把纯 ASCII（msgId）、字体名（宋体）、无汉字的过滤掉，剩下的就是正文与发送者名。
     *
     * 谁说的：这条消息的后续 600 字符里带 `"acctId"` = 我方（bizCustomExtension 只在商家侧存在）。
     *
     * @return 按响应顺序（新 → 旧）；一条都解不出就返回空列表
     */
    public static List<Chat> parseNeixinHistory(String text) {
        List<Chat> out = new ArrayList<>();
        if (text == null || !text.contains("\"res\":[")) return out;
        String full;
        try {
            JSONObject root = new JSONObject(text);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return out;
            JSONArray res = data.optJSONArray("res");
            if (res == null || res.length() == 0) return out;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < res.length(); i++) {
                String b64 = res.optString(i, "");
                if (b64.isEmpty()) continue;
                try {
                    byte[] raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                    sb.append(new String(raw, "UTF-8"));
                } catch (Throwable ignored) {}
            }
            full = sb.toString();
        } catch (Throwable t) {
            return out;
        }
        if (full.length() < 200) return out;

        int i = 0, n = full.length();
        String last = "";
        while (i < n && out.size() < 120) {
            while (i < n && !readable(full.charAt(i))) i++;
            if (i >= n) break;
            int s = i;
            while (i < n && readable(full.charAt(i))) i++;
            int e = i;
            String blk = full.substring(s, e).trim();
            if (blk.length() < 2 || !hasHan(blk) || isFontName(blk)) continue;
            char c0 = blk.charAt(0);
            boolean lenIn = false;
            if (c0 < 0x80 && utf8Len(blk.substring(1)) == c0) {
                blk = blk.substring(1).trim();
                lenIn = true;
            } else if (s > 0) {
                char p = full.charAt(s - 1);
                if (p <= 0 || p >= 0x80 || utf8Len(blk) != p) continue;
            } else {
                continue;
            }
            if (blk.isEmpty() || blk.equals(last)) continue;
            last = blk;
            Chat c = new Chat();
            c.preview = blk;
            int to = Math.min(n, e + 600);
            c.mine = full.substring(e, to).contains("\"acctId\"");
            c.sideKnown = c.mine;
            out.add(c);
            if (!lenIn && blk.length() < 2) continue;
        }
        return out;
    }

    /** 字体名不是消息（chatlist 的正文后面紧跟着 `\x00\x06宋体`）。 */
    private static boolean isFontName(String s) {
        return "宋体".equals(s) || "黑体".equals(s) || "楷体".equals(s) || "仿宋".equals(s)
                || "微软雅黑".equals(s) || "苹方".equals(s) || "sans-serif".equals(s);
    }

    /** 这一块里有没有汉字（msgId、二进制噪声都没有，正文和昵称都有）。 */
    private static boolean hasHan(String s) {
        for (int k = 0; k < s.length(); k++) {
            char ch = s.charAt(k);
            if (ch >= 0x4e00 && ch <= 0x9fff) return true;
        }
        return false;
    }

    private static int utf8Len(String s) {
        try { return s.getBytes("UTF-8").length; } catch (Throwable t) { return -1; }
    }

    /** 能落进「人话」的字符：汉字、中文标点、全角符号、ASCII 可打印、换行。 */
    private static boolean readable(char ch) {
        if (ch >= 0x4e00 && ch <= 0x9fff) return true;
        if (ch >= 0x3000 && ch <= 0x303f) return true;
        if (ch >= 0xff00 && ch <= 0xffef) return true;
        if (ch >= 0x20 && ch < 0x7f) return true;
        return ch == '\n';
    }

    /**
     * 这条会话的最后一句是不是**商家自动回复**。
     *
     * 平台在会话元数据里给了三个互相印证的标记，任一个成立即算：
     *   autoReplyMsg = true      明确的自动回复标记
     *   sys_platSend = true      平台代商家发送
     *   riskScene = "auto_reply" 场景标记
     * TGData.cmdMap 里还有 `"autoSend":true` + `autoSendRiskScene:"auto_reply"`，作为兜底。
     */
    private static boolean isAutoReply(JSONObject meta) {
        if (meta == null) return false;
        String risk = meta.optString("riskScene", "");
        if (risk.toLowerCase(java.util.Locale.ROOT).contains("auto")) return true;
        if (truthy(meta.opt("autoReplyMsg")) || truthy(meta.opt("sys_platSend"))) return true;
        JSONObject tg = meta.optJSONObject("TGData");
        if (tg != null) {
            String cmd = tg.optString("cmdMap", "");
            if (cmd.contains("\"autoSend\":true") || cmd.contains("auto_reply")) return true;
        }
        return false;
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean) return (Boolean) v;
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    /** 「已下54单」→ 54；取不到算 0（0 = 从没下过单）。 */
    private static int orderCount(String s) {
        if (s == null) return 0;
        String d = s.replaceAll("[^0-9]", "");
        if (d.isEmpty()) return 0;
        try { return Integer.parseInt(d); } catch (Exception e) { return 0; }
    }

    /** 预览清洗：去掉换行/重复空白，切掉混进来的 JSON 残片。 */
    private static String cleanPreview(String s) {
        if (s == null) return "";
        String t = s.trim();
        int k = t.indexOf("{\"");
        if (k > 0) t = t.substring(0, k).trim();
        t = t.replaceAll("\\s+", " ");
        if (t.length() > 80) t = t.substring(0, 80);
        return t;
    }

    /** 昵称候选键（美团内信 / 饿了么 / 咚咚可能用到的几种写法）。
     *  `c_name` 是美团内信的会话名（真机实测形如「R**」），客服工作台「会话接待」里显示的就是它。 */
    private static final String[] NICK_KEYS = {
            "c_name", "nickName", "nickname", "nick", "userName", "fromName", "contactName",
            "customerName", "showName", "displayName"
    };
    /** 头像候选键 */
    private static final String[] AVATAR_KEYS = {
            "avatar", "avatarUrl", "headPic", "headImg", "headUrl", "portrait", "icon"
    };
    /** 顾客手机尾号的候选键 */
    private static final String[] TAIL_KEYS = {
            "tailNumber", "customerTail", "tail", "phoneTail", "mobileTail",
            "userTail", "tailNo", "lastFour"
    };
    /** 会话 id 的候选键（只用来判断「这确实是会话对象」，不参与展示） */
    private static final String[] SID_KEYS = {
            "sessionId", "conversationId", "chatId", "dialogId", "sessionID", "cid"
    };

    /** 从各种写法里取 4 位尾号；取不到返回空。 */
    private static String tailOf(JSONObject o) {
        String v = firstText(o, TAIL_KEYS).trim();
        if (v.isEmpty()) return "";
        if (v.matches("\\d{4}")) return v;
        if (v.matches(".*\\d{4}")) return v.substring(v.length() - 4);
        return "";
    }

    private static String firstText(JSONObject o, String[] keys) {
        for (String k : keys) {
            try {
                Object v = o.opt(k);
                if (v instanceof String) {
                    String s = ((String) v).trim();
                    if (!s.isEmpty() && !"null".equals(s)) return s;
                }
            } catch (Throwable ignored) {}
        }
        return "";
    }

    /**
     * 只认「看着像头像」的地址。
     *
     * 会话元数据里同时混着商品图、店铺 logo、活动图，盲取第一条会把人头像换成商品照片 ——
     * 宁可不显示（退回姓名首字），也不显示错的东西。
     */
    private static boolean looksAvatar(String url) {
        if (url == null || url.length() < 12) return false;
        if (!url.startsWith("http://") && !url.startsWith("https://") && !url.startsWith("//")) return false;
        String u = url.toLowerCase(java.util.Locale.ROOT);
        return u.contains("avatar") || u.contains("headpic") || u.contains("headimg")
                || u.contains("userhead") || u.contains("portrait") || u.contains("/head/");
    }

    /**
     * 从 pos 处的 `{` 开始，按大括号配对截出一段完整 JSON 并解析。
     * 字符串里的括号/转义要跳过，否则商品名里一个 `}` 就把块截断了。
     */
    private static JSONObject jsonAt(String s, int pos) {
        if (s == null || pos < 0 || pos >= s.length() || s.charAt(pos) != '{') return null;
        try {
            int depth = 0;
            boolean inStr = false, esc = false;
            for (int k = pos; k < s.length() && k < pos + 6000; k++) {
                char ch = s.charAt(k);
                if (inStr) {
                    if (esc) esc = false;
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') inStr = false;
                    continue;
                }
                if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') {
                    depth--;
                    if (depth == 0) return new JSONObject(s.substring(pos, k + 1));
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String between(String s, String a, String b) {
        int i = s.indexOf(a);
        if (i < 0) return "";
        i += a.length();
        int j = s.indexOf(b, i);
        if (j < 0) j = s.length();
        return s.substring(i, j).trim();
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    /** 从「宋体」位置往前取一段可读文本当消息预览（剥掉 protobuf 的字节长度前缀）。 */
    private static String previewBefore(String full, int songPos) {
        if (songPos <= 0) return "";
        int from = Math.max(0, songPos - 260);
        String seg = full.substring(from, songPos);
        int e = seg.length();
        while (e > 0 && seg.charAt(e - 1) < 0x20) e--;       // 去掉尾部控制字符
        int st = e;
        while (st > 0) {
            char ch = seg.charAt(st - 1);
            if (ch < 0x20 || ch == '\uFFFD') break;           // 碰到二进制边界就停
            st--;
        }
        String t = seg.substring(st, e).trim();
        t = t.replaceFirst("^\\d{1,3}(?=[\\u4e00-\\u9fa5])", "");
        /* protobuf 的单字节长度前缀会以**可打印 ASCII** 落进正文：长度 80 → 'P'、81 → 'Q'…
           真机样张：`P订单已交给跑腿骑手…`。只剥「一个 ASCII 字母 + 紧跟汉字」这一种形状，
           「OK 好的」这种正常英文开头不受影响。 */
        if (t.length() > 1 && t.charAt(0) < 0x7f && Character.isLetter(t.charAt(0))
                && t.charAt(1) >= 0x4e00 && t.charAt(1) <= 0x9fa5) {
            t = t.substring(1);
        }
        if (t.length() > 80) t = t.substring(0, 80);
        return t;
    }
}
