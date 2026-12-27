package com.huanxi.waimaihub.next.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 页面内主动探针（移植自旧版 4.1.2 FastProbe 的验证资产）。
 *
 * 为什么需要它：京东/淘宝的商家后台首页**不会自己发订单列表请求**，
 * 光靠 Hook 监听页面流量永远抓不到。必须在页面内主动发一次订单查询。
 *
 * 三条路径：
 *  - 京东：tabQuery/all 纯 GET 无签名，页面内 fetch 直接拉（必须 order.jddj.com 同源）。
 *  - 淘宝：mtop 签名每次现算，不能抄请求；改为在页面内调 window.lib.mtop SDK（签名天然合法）。
 *  - 美团：接口带 mtgsig 时间戳签名，只能靠页面自己点日历触发（见 Hook 日历脚本），不走主动探针。
 */
public final class Probes {

    /**
     * 把美团商家后台带到「全部订单」列表页。
     *
     * 为什么需要它：平台给的采集地址 `.../main/frame#/page/orderbusiness#/order/history`
     * 里的 hash 在**冷启动时不生效** —— SPA 加载完还是停在首页，只发 `order/list/interval`
     * （1068B 的计数），从不发订单列表。于是「新单数知道有几单，却拉不到顾客/金额/菜品」。
     * 真机验证：手动点左侧「全部订单」后，列表接口才出现（2026-12-09）。
     *
     * 只点最内层那个元素（带子元素的容器点了没反应），只点可见的，点完返回 '1'。
     */
    /**
     * 美团「今日订单列表」主动直拉（2026-12-19，移植电脑版 3.1.4 的 MT_TODAY_JS）。
     *
     * 为什么必须绕开模板：三店 15:57 的单拖到 17:17 才入库 —— 近 7 天 0 单的店，
     * 页面拉到的列表是 0 条（586B），订单模板永远学不到；新单数报 >0 也只会对着空模板干着急。
     * 这里在同源窗口里自己 POST 一次（带页面自己的 cookie，poiId 从 cookie 的 wmPoiId 取），
     * 0 单时只有 586B，有单约 18KB，结果通过 Waimai.fp(k=mtoday) 回 Java。
     */
    public static final String MT_TODAY_PULL = "(function(){try{"
            + "var m=String(document.cookie||'').match(/wmPoiId=(\\d+)/);"
            + "if(!m){window.Waimai.fp(JSON.stringify({k:'mtoday',ok:0,err:'no-poi'}));return 'x';}"
            + "function p2(n){return n<10?'0'+n:''+n;}"
            + "var d=new Date();"
            + "var ymd=d.getFullYear()+'-'+p2(d.getMonth()+1)+'-'+p2(d.getDate());"
            + "var pp=JSON.stringify({pageSize:10,pageNum:1,sort:0,nextLabel:null,lastLabel:null,direction:0,sortField:1});"
            + "var ep=JSON.stringify({phfRollback:0,requestWmPoiId:m[1],searchTag:'14'});"
            + "var body='tag=history_all&pageParam='+encodeURIComponent(pp)+'&extParam='+encodeURIComponent(ep)"
            + "+'&startDate='+ymd+'&endDate='+ymd;"
            + "var ctl=null;try{ctl=new AbortController();}catch(e){}"
            + "var to=setTimeout(function(){try{ctl&&ctl.abort();}catch(e){}"
            + "try{window.Waimai.fp(JSON.stringify({k:'mtoday',ok:0,err:'timeout'}));}catch(e){}},8000);"
            + "fetch('/gw/api/unified/r/order/list/page/history',{method:'POST',credentials:'include',"
            + "headers:{'Content-Type':'application/x-www-form-urlencoded;charset=UTF-8'},body:body,"
            + "signal:ctl?ctl.signal:undefined})"
            + ".then(function(r){clearTimeout(to);return r.text();})"
            + ".then(function(t){window.Waimai.fp(JSON.stringify({k:'mtoday',ok:1,len:(t||'').length,body:t}));})"
            + ".catch(function(e){clearTimeout(to);try{window.Waimai.fp(JSON.stringify({k:'mtoday',ok:0,"
            + "err:String(e&&e.message||e)}));}catch(x){}});"
            + "return 'x';}catch(e){return 'err';}})()";

    public static final String MT_OPEN_ORDERS =
        "(function(){try{"
        + "var els=document.querySelectorAll('a,span,div,li,button');"
        + "for(var i=0;i<els.length;i++){var e=els[i];"
        + "if((e.textContent||'').trim()!=='全部订单')continue;"
        + "if(e.querySelector('*'))continue;"
        + "var r=e.getBoundingClientRect();"
        + "if(r.width<8||r.height<4)continue;"
        + "e.click();return '1';}"
        + "}catch(err){}return '0';})()";

    /**
     * 美团客服工作台：切到「全部接待」。
     *
     * 为什么必须点：`dialog/all/query` 只由页面自己发（外部重放恒 code 4），
     * 而工作台首屏默认落在「正在接待」组上 —— 那组多数时候是空的，
     * 顾客的历史会话全在「全部接待」里。切过去才会发出第二个请求，响应里带全部 58 个会话。
     *
     * 只切 tab，**不点开任何会话**：点开会触发 `/implatform/dialog/read` 把会话标成已读，
     * 那是商家自己在意的状态，采集不能碰（真机实测这两个请求是分开的）。
     *
     * 用完整鼠标事件序列派发：React 的 tab 选中态只认 pointerdown→…→click 这一串。
     */
    public static final String MT_OPEN_RECEPTION =
        "(function(){try{"
        + "function fire(el,x,y){"
        + "var o={bubbles:true,cancelable:true,clientX:x,clientY:y,view:window};"
        + "try{el.dispatchEvent(new PointerEvent('pointerdown',o));}catch(e){}"
        + "try{el.dispatchEvent(new MouseEvent('mousedown',o));}catch(e){}"
        + "try{el.dispatchEvent(new PointerEvent('pointerup',o));}catch(e){}"
        + "try{el.dispatchEvent(new MouseEvent('mouseup',o));}catch(e){}"
        + "try{el.dispatchEvent(new MouseEvent('click',o));}catch(e){}"
        + "try{el.click();}catch(e){}}"
        + "function pick(want){"
        + "want=String(want||'').replace(/\\s+/g,'');"
        + "var els=[].slice.call(document.querySelectorAll('div,span,a,li,button'));"
        + "var best=null;"
        + "for(var i=0;i<els.length;i++){var e=els[i];"
        + "if((e.innerText||'').replace(/\\s+/g,'')!==want)continue;"
        + "var r=e.getBoundingClientRect();"
        + "if(r.width<8||r.height<8)continue;"
        + "if(best&&r.width*r.height>=best.w*best.h)continue;"
        + "best={e:e,w:r.width,h:r.height,x:r.left+r.width/2,y:r.top+r.height/2};}"
        + "if(!best)return null;"
        + "var el=best.e;"
        + "for(var d=0;d<3&&el;d++){var t=(el.tagName||'').toUpperCase();"
        + "if(t==='LI'||t==='A'||t==='BUTTON')break;el=el.parentElement;}"
        + "return {el:el,x:best.x,y:best.y};}"
        + "/* 顺序是「全部接待 → 正在接待」，别搞反（实测）："
        + "   页面首屏那一份带全量 ALL（二店 29KB/20 条、一店 68KB/39 条），"
        + "   点「全部接待」回来的 ALL 反而是空的（27KB/40KB → 0 条），"
        + "   再点回「正在接待」才是下一次全量。所以刷新要「先切走、再切回来」。 */"
        + "var a=pick('全部接待');if(!a)return '0';fire(a.el,a.x,a.y);"
        + "setTimeout(function(){var b=pick('正在接待');if(b)fire(b.el,b.x,b.y);},1200);"
        + "return '1';}catch(err){return '0';}})()";

    private Probes() {}

    // ==================== viewport 修正（坑 H4/H5/H6） ====================

    /**
     * 把页面 viewport meta 钉成「设计宽 + 指定比例」。
     *
     * ⚠️ 2026-12-08 实测修正：**只写 width 不行，必须同时写 initial-scale。**
     *   京东 store.jddj.com 自己的 meta 就是 `width=1200`，但 Chromium 会退回默认排版宽
     *   （实测 677css），页面只铺满左边 1/3，右边一大片白 —— 这就是「京东缩放有问题」。
     *   CDP 实测：把 initial-scale 补上以后 clientWidth 立刻从 677 → 1200，页面填满。
     *
     * 比例 s 与物理宽必须同源：s = 物理宽 ÷ (设计宽 × dpr)，
     * 这样 Chromium 推出的排版宽恒等于设计宽（不重排），页面物理宽恒等于 WebView 宽（不白不裁）。
     */
    public static String vpFixJs(int designW, float scale) {
        return vpFixJs(designW, scale, 1f);
    }

    public static String vpFixJs(int designW, float scale, float k) {
        String s = String.format(java.util.Locale.US, "%.4f", scale);
        /* 三个坑，都是 2026-12-08 在真机上量出来的：
         *  ① 只写 width 不够，必须带 initial-scale —— 否则京东排版宽退回 677，右边一片白；
         *  ② 页面可能有**三条** viewport meta（京东实测 3 条），只改第一条没用，必须全改；
         *  ③ Chromium 对「内容没变的 meta 赋值」不重跑排版，写完要自检，
         *     不生效就把 width 减 1 再改回来（值变了才触发重算，实测有效）。 */
        /* ⑤ 目标值必须放在 window 上，不能闭合进函数里。
           5.1.5 的写法把 W/S 闭包进了首次注入的脚本，观察器永远拿第一次的 0.30 往回写，
           于是捏合放大后 meta 比例卡在 0.30、物理宽却涨到 3.5 倍 →
           浏览器算出排版宽 = 3780/(0.30×3) = 4200css，整页重排成 3.5 倍宽：
           左侧导航是定宽的，被挤成细条；中间内容区是流式的，被拉宽 ——
           用户看到的就是「双指放大只放大了内容页面部分」。 */
        return "(function(){try{"
                + "window.__wmvpW=" + designW + ";window.__wmvpS='" + s + "';"
                + "window.__wmK=" + String.format(java.util.Locale.US, "%.4f", k) + ";"
                + "function c(w){var s=window.__wmvpS;return 'width='+w+', initial-scale='+s"
                + "+', minimum-scale='+s+', maximum-scale='+s+', user-scalable=no';}"
                + "function all(){return document.querySelectorAll('meta[name=viewport]');}"
                + "function apply(w){var ms=all();"
                + "if(!ms.length){var m=document.createElement('meta');m.name='viewport';"
                + "m.content=c(w);(document.head||document.documentElement).appendChild(m);return;}"
                + "for(var i=0;i<ms.length;i++){try{if(ms[i].getAttribute('content')!==c(w))"
                + "ms[i].setAttribute('content',c(w));}catch(e){}}}"
                + "function bad(){return Math.abs(document.documentElement.clientWidth"
                + "-window.__wmvpW)>4;}"
                + "function kick(){apply(window.__wmvpW-1);"
                + "setTimeout(function(){apply(window.__wmvpW);},60);}"
                + "apply(window.__wmvpW);if(bad())kick();"
                + "setTimeout(function(){if(bad())kick();},260);"
                /* ④ 站点路由会自己把 meta 改回 device-width（京东实测，改回后页面又缩成窄条）。
                     挂一个观察器守着，谁改回去就立刻按**当前**目标值改回来 ——
                     注意这里必须读 window.__wmvpW / __wmvpS，不能读闭包里的旧值。 */
                + "if(!window.__wmvp){window.__wmvp=1;try{"
                + "var mo=new MutationObserver(function(){"
                + "var ms=all(),t=c(window.__wmvpW);"
                + "for(var i=0;i<ms.length;i++){if(ms[i].getAttribute('content')!==t)"
                + "ms[i].setAttribute('content',t);}});"
                + "mo.observe(document.documentElement,{childList:true,subtree:true,"
                + "attributes:true,attributeFilter:['content']});}catch(e){}}"
                /* ⑥ 美团买药首页「新版搜索框」把顶栏撑爆（2026-12-20 真机定位「三店和别家不一样」）：
                   三店账号命中新版搜索框 .search-wrapper（宽 500），顶栏总宽 =
                   458(logo) + 500 + 111 + 74 + 126 + 50 + 50 = 1369 > 设计宽 1200 →
                   页面横向溢出 147px → WebView overview 自动把整页 zoom-out
                   （实测 0.8819 → 0.7857 → 0.7619 → 0.7601，视口 1200 → 1347 → 1389 → 1392，
                    right:0 / 100vw 的浮层跟着变宽，正反馈收敛），
                   表现为页面缩在左上、右侧/底部大片露白、横移条常驻（别家是旧版
                   .order-search-contaier 宽 290，顶栏 1169 < 1200 所以没事）。
                   按旧版同宽 290 限死搜索框，顶栏收回 1200 内，实测 scrollWidth 立即回到 1200、
                   缩放自行复位。只命中 .search-wrapper 这个类，其它页面/平台不存在，零副作用。 */
                + "function wcss(){try{if(document.getElementById('wm-fit-css'))return;"
                + "var st=document.createElement('style');st.id='wm-fit-css';"
                + "st.textContent='.root-header-container .search-wrapper{width:290px !important;"
                + "min-width:0 !important;flex:0 1 290px !important}';"
                + "var p=document.head||document.documentElement;if(p)p.appendChild(st);}catch(e){}}"
                + "wcss();setTimeout(wcss,300);setTimeout(wcss,1200);"
                + "return 'vp'+all().length+'/'+document.documentElement.clientWidth;"
                + "}catch(e){return 'err';}})()";
    }

    /**
     * 验证码/滑块弹层自动适配屏幕（京东专用，见 StoreWebActivity 调用处）。
     *
     * 问题：京东的「安全验证」弹层是个定宽小盒子（实测屏上只有 120dp 宽），
     *       在 1200 设计宽 + 缩小后的画布里，滑块小到根本按不住。
     * 做法：每隔 1s 在页面里找「看起来是验证码」的元素（关键字 + 尺寸过滤），
     *       找到就把它**用 CSS transform 放大并居中**：
     *         · transform 走合成层，不重排、不影响我们的排版宽与缩放；
     *         · 手指坐标经 transform 映射，滑块照样能拖（Chromium 原生支持）；
     *       元素消失就还原原始 style。
     * 只认 captcha/滑块/安全验证这类特征，别的页面元素不动。
     */
    public static String captchaFitJs() {
        return "(function(){try{"
                + "if(window.__wmCap)return 'skip';window.__wmCap=1;"
                + "var cur=null,saved=null;"
                + "function vw(){return (window.visualViewport?visualViewport.width:innerWidth)||1200;}"
                + "function vh(){return (window.visualViewport?visualViewport.height:innerHeight)||800;}"
                + "function pick(){var W=vw(),H=vh(),best=null,area=1e18;"
                + "var list=document.querySelectorAll('iframe,div,section,form');"
                + "for(var i=0;i<list.length;i++){var e=list[i],r=e.getBoundingClientRect();"
                + "if(r.width<90||r.width>W*0.92||r.height<50||r.height>H*0.85)continue;"
                + "var cs=getComputedStyle(e);"
                + "if(cs.display==='none'||cs.visibility==='hidden'||cs.opacity==='0')continue;"
                + "var sig=(e.id||'')+' '+(typeof e.className==='string'?e.className:'')+' '+"
                + "(e.getAttribute&&(e.getAttribute('src')||'')+' '+(e.getAttribute('title')||''));"
                + "var txt='';try{txt=(e.textContent||'').slice(0,120);}catch(err){}"
                + "var hit=/captcha|slider|slide[-_]?verify|verify[-_]?box/i.test(sig)"
                + "||/安全验证|拖动滑块|滑块验证|请按住|验证码/.test(txt);"
                + "if(!hit)continue;var a=r.width*r.height;if(a<area){area=a;best=e;}}"
                + "return best;}"
                + "function reset(){if(saved){try{saved.el.style.cssText=saved.css;}catch(e){}saved=null;cur=null;}}"
                + "function fit(e){"
                + "var k=Math.max(1,window.__wmK||1);"
                + "var W=vw()/k,H=vh()/k;"                 /* 真正能看见的 css 尺寸（画布被放大 k 倍） */
                + "var r=e.getBoundingClientRect();if(!r.width||!r.height)return;"
                + "var s=Math.min(3.2,Math.min((W*0.90)/r.width,(H*0.55)/r.height));"
                + "if(s<1.15)return;"
                + "saved={el:e,css:e.style.cssText};cur=e;"
                /* 从左边放大：宽画布下居中会被右边裁掉 */
                + "try{e.style.position='fixed';e.style.left='0';e.style.top='34%';"
                + "e.style.margin='0';e.style.zIndex='2147483000';"
                + "e.style.transformOrigin='0 0';"
                + "e.style.transform='scale('+s.toFixed(3)+')';}catch(err){}}"
                /* 只在「页面动过」时才扫：验证码弹层出现必然伴随 DOM 变化，
                   所以用 MutationObserver 打脏标记，静态页面一帧都不扫 ——
                   否则每秒一次全量 getBoundingClientRect（=强制一次 layout）会把京东页拖慢。 */
                + "var dirty=1;"
                + "try{new MutationObserver(function(){dirty=1;})"
                + ".observe(document.documentElement,{childList:true,subtree:true});}catch(err){dirty=1;}"
                + "setInterval(function(){try{"
                + "if(!dirty&&!cur)return;dirty=0;"
                + "var e=pick();"
                + "if(!e){if(cur)reset();return;}if(e===cur)return;"
                + "if(cur&&e!==cur)reset();fit(e);}catch(err){}},1200);"
                + "return 'cap on';"
                + "}catch(e){return 'err';}})()";
    }

    /**
     * 登录表单定位探针（2026-12-09，配合 StoreWebActivity.centerLoginForm）。
     *
     * 为什么要它：竖屏默认取景 2.94 倍（一屏只看页面左侧约 1/3），登录页没有侧栏，
     * 品牌图占左边、表单在页面正中 —— 结果各家登录页一进来「登录框都在屏幕右边外/被裁」，
     * 必须先横向划过去才看得见。这里只**读坐标**，不碰页面样式：
     * 把「输入框 + 登录按钮」的包围盒中心算出来交给原生侧，由原生滚到位。
     *
     * 返回 JSON 字符串（evaluateJavascript 会再套一层引号，Java 侧先剥壳）：
     *   {"hit":1,"x":…,"y":…,"w":…,"h":…,"cw":…,"ch":…,"sh":…}  css 坐标
     *   {"hit":0} 没有登录表单（已登录的后台页 → 一律不动）
     */
    public static final String LOGIN_CENTER = """
(function(){
try{
  function vis(e){
    var s=getComputedStyle(e);
    if(!s||s.display==='none'||s.visibility==='hidden'||+s.opacity===0) return false;
    var r=e.getBoundingClientRect();
    return r.width>20&&r.height>8;
  }
  var ins=document.querySelectorAll('input'),cand=[],i,e,t,ph;
  for(i=0;i<ins.length;i++){
    e=ins[i];t=(e.type||'').toLowerCase();
    if(t==='hidden'||t==='checkbox'||t==='radio'||t==='submit'||t==='button'||t==='file')continue;
    if(!vis(e))continue;
    ph=(e.placeholder||'')+' '+(e.name||'')+' '+(e.id||'');
    if(t==='password'){cand.push(e);continue;}
    if(t==='tel'||t==='text'||t==='number'||t==='email'){
      if(/密码|账号|帐号|手机|用户|phone|user|account|pass/i.test(ph))cand.push(e);
    }
  }
  if(!cand.length)return '{"hit":0}';
  var l=1e9,tt=1e9,r=-1e9,b=-1e9;
  function add(el){
    var q=el.getBoundingClientRect();
    if(q.left<l)l=q.left;if(q.top<tt)tt=q.top;
    if(q.right>r)r=q.right;if(q.bottom>b)b=q.bottom;
  }
  for(i=0;i<cand.length;i++)add(cand[i]);
  var bs=document.querySelectorAll('button,[type=submit],[role=button],a');
  for(i=0;i<bs.length;i++){
    var tx=(bs[i].textContent||'').replace(/\\s+/g,'');
    if(tx.length>6||!/^(登录|登入|立即登录|登录\\/注册)$/.test(tx))continue;
    if(!vis(bs[i]))continue;
    add(bs[i]);
  }
  var de=document.documentElement;
  return '{"hit":1,"x":'+Math.round((l+r)/2)+',"y":'+Math.round((tt+b)/2)
    +',"w":'+Math.round(r-l)+',"h":'+Math.round(b-tt)
    +',"cw":'+de.clientWidth+',"ch":'+de.clientHeight
    +',"sh":'+Math.max(de.scrollHeight,de.clientHeight)+'}';
}catch(err){return '{"hit":-1}';}
})()
""";

    /**
     * 验证/滑块弹层定位探针（2026-12-09，配合 StoreWebActivity 的「验证层居中 + 锁定」）。
     *
     * 为什么换掉原来那套「页面内 transform 放大」：验证弹层是定宽盒子（京东实测 310 css 宽，
     * 中心 css x=600/1200），竖屏只露出页面左侧 1/3，弹层基本在屏幕外；放大后又要靠页面自己
     * 摆位置，和原生整页横滚互相抵消 —— 真机就是「东边露一块、西边切一条」。
     *
     * 现在只**读坐标**，由原生把整页横滚到位，并在弹层存在期间禁掉整页横移手势
     * （否则手指想拖滑块，被我们当成横移整页，滑块永远纹丝不动）。
     *
     * 返回（css 坐标，evaluateJavascript 会再套一层引号，Java 侧先剥壳）：
     *   {"hit":1,"x":中心x,…}      滑块浮层（有明确的弹层容器）
     *   {"hit":2,"x":中心x,…}      整页验证（滑块点完弹出来的「验证一下 / 快速验证」，
     *                              按页面里验证相关元素的联合包围盒取中心）
     *   {"hit":3,"x":cw/2,…}       整页验证但找不出内容块（兜底用页面水平中线）
     *   {"hit":0}  确实没有验证界面
     *   {"hit":-2} DOM 自上次探测后没变动（不算数，原生侧保持现状，别拿去解锁）
     */
    public static final String CAPTCHA_CENTER = """
(function(){
try{
  var de=document.documentElement;
  var cw=de.clientWidth||0,ch=de.clientHeight||0;
  var dirty=window.__wmCapDirty;
  if(dirty===undefined){
    window.__wmCapDirty=1;
    try{new MutationObserver(function(){window.__wmCapDirty=1;})
      .observe(document.documentElement,{childList:true,subtree:true,characterData:true});}catch(e){}
    dirty=1;
  }
  if(!dirty)return '{"hit":-2}';
  window.__wmCapDirty=0;
  function vis(e){
    if(!e)return false;
    var s=getComputedStyle(e);
    if(!s||s.display==='none'||s.visibility==='hidden'||+s.opacity===0)return false;
    var r=e.getBoundingClientRect();
    return r.width>4&&r.height>4;
  }
  function ok(e){
    if(!e)return false;
    var s=getComputedStyle(e);
    if(!s||s.display==='none'||s.visibility==='hidden'||+s.opacity===0)return false;
    var r=e.getBoundingClientRect();
    return r.width>=150&&r.width<=760&&r.height>=110&&r.height<=760;
  }
  var txt='';
  try{txt=(document.body&&(document.body.textContent||''))||'';}catch(e){}
  /* 强验证词：页面上明摆着「验证一下 / 快速验证」时，就算带了个隐藏密码框
     也仍然是验证页（京东后台首页挂着登录组件，别被它挡掉）。 */
  var strongCap=/验证一下|快速验证|安全验证|请完成验证|滑动验证|拖动滑块/.test(txt);
  /* 登录页一律不参与：那里的「验证码登录」文案与输入框会误命中，
     登录页有自己的居中逻辑（centerLoginForm）。 */
  var isLogin=false;
  try{
    var pws=document.querySelectorAll('input[type=password]');
    for(var pi=0;pi<pws.length;pi++){
      if(!vis(pws[pi]))continue;
      var pr=pws[pi].getBoundingClientRect();
      if(pr.width>20&&pr.height>8){isLogin=true;break;}
    }
  }catch(e){}
  if(isLogin&&!strongCap)return '{"hit":0}';

  var sel=['#captcha_modal','[id*="captcha_modal"]','[class*="captcha_modal"]',
           '[class*="JDJRV"]','[class*="sliderVerify"]','[class*="slide-verify"]'];
  var el=null,i,j,q;
  for(i=0;i<sel.length&&!el;i++){
    q=document.querySelectorAll(sel[i]);
    for(j=0;j<q.length;j++){if(ok(q[j])){el=q[j];break;}}
  }
  if(!el){
    if(!/安全验证|验证一下|拖动滑块|滑动验证|请完成验证|快速验证/.test(txt))return '{"hit":0}';
    var all=document.querySelectorAll('div,section'),best=null,bs=-1;
    for(i=0;i<all.length;i++){
      var e2=all[i];
      if(!ok(e2))continue;
      var s2=getComputedStyle(e2);
      var z=parseInt(s2.zIndex,10);if(!(z>0))z=0;
      if(s2.position!=='fixed'&&s2.position!=='absolute'&&z<100)continue;
      var r2=e2.getBoundingClientRect(),a=r2.width*r2.height;
      if(z>=1000)a=a*4;
      if(a>bs){bs=a;best=e2;}
    }
    el=best;
  }
  if(el){
    var r=el.getBoundingClientRect();
    return '{"hit":1,"x":'+Math.round(r.left+r.width/2)
      +',"y":'+Math.round(r.top+r.height/2)
      +',"w":'+Math.round(r.width)+',"h":'+Math.round(r.height)
      +',"cw":'+cw+',"ch":'+ch+'}';
  }

  /* ========== 整页验证（不是浮层） ==========
     典型形态：滑块通过后跳到一张整页 —— 头像 /「验证一下」/ 一个粉红色「快速验证」按钮 /
     页面底部一个确认键。这类页面没有 fixed 弹层容器，尺寸也远超 760，
     前面那套「找弹层」永远不命中，于是从不居中（真机就是只显示页面左侧一截）。
     这里改成：把「验证相关文字 + 按钮/图片」的包围盒找出来，用它的水平中心。 */
  var KW=/验证一下|快速验证|安全验证|请完成验证|滑动验证|拖动滑块|身份验证|短信验证/;
  if(!KW.test(txt))return '{"hit":0}';
  var cand=document.querySelectorAll('button,a,img,canvas,input,div,span,p,h1,h2,h3,label');
  var lim=Math.min(cand.length,3000),L=1e9,R=-1e9,T=1e9,B=-1e9,n=0;
  for(i=0;i<lim;i++){
    var e3=cand[i],own='';
    for(j=0;j<e3.childNodes.length;j++){if(e3.childNodes[j].nodeType===3)own+=e3.childNodes[j].nodeValue;}
    own=own.replace(/\\s+/g,'').trim();
    var tg=e3.tagName,take=false;
    if(own&&own.length<=30&&KW.test(own))take=true;
    else if(tg==='BUTTON'||tg==='IMG'||tg==='CANVAS'||tg==='INPUT')take=true;
    if(!take||!vis(e3))continue;
    var r3=e3.getBoundingClientRect();
    /* 全屏遮罩 / 背景层不算内容（没有自己的文字、又铺满整页） */
    if(!own&&r3.width>cw*0.9&&r3.height>ch*0.9)continue;
    if(r3.left<L)L=r3.left;
    if(r3.right>R)R=r3.right;
    if(r3.top<T)T=r3.top;
    if(r3.bottom>B)B=r3.bottom;
    n++;
  }
  if(n>=2&&R>L&&R-L>40){
    return '{"hit":2,"page":1,"x":'+Math.round((L+R)/2)
      +',"y":'+Math.round((T+B)/2)
      +',"w":'+Math.round(R-L)+',"h":'+Math.round(B-T)
      +',"cw":'+cw+',"ch":'+ch+',"n":'+n+'}';
  }
  /* 找不出内容块：验证页的内容几乎都摆在页面水平中线上 */
  return '{"hit":3,"page":1,"x":'+Math.round(cw/2)+',"y":'+Math.round(ch/2)
    +',"w":0,"h":0,"cw":'+cw+',"ch":'+ch+',"n":0}';
}catch(err){return '{"hit":-1}';}
})()
""";

    /**
     * 把「横向位置」按回最左：页面级 + 同源 iframe 内部滚动容器一起清。
     *
     * 为什么要单独一条：到边界接力（handedOff）之后，位移是交给页面内部 iframe 自己滚的，
     * 那点偏移不归我们管 —— 转屏/重进时整页 scrollX 已经归零，画面却还偏右侧一截。
     * 只在「转方向」这种明确要回最左的时机调用；只清 scrollLeft，竖向一律不碰。
     */
    public static final String X_RESET =
            "(function(){try{var n=0;"
                    + "function z(d){if(!d)return;"
                    + "try{if(d.documentElement&&d.documentElement.scrollLeft){d.documentElement.scrollLeft=0;n++;}}catch(e){}"
                    + "try{if(d.body&&d.body.scrollLeft){d.body.scrollLeft=0;n++;}}catch(e){}"
                    + "try{var es=d.querySelectorAll('div,section,main,article,ul,ol,table');"
                    + "for(var i=0;i<es.length;i++){var e=es[i];"
                    + "if(e.scrollLeft>0){e.scrollLeft=0;n++;}}}catch(e){}}"
                    + "z(document);"
                    + "var fs=document.querySelectorAll('iframe');"
                    + "for(var i=0;i<fs.length;i++){try{z(fs[i].contentDocument);}catch(e){}}"
                    + "return 'x0/'+n;}catch(e){return 'ERR';}})()";

    /**
     * 把「竖向位置」按回最顶：页面级 + 同源 iframe 内部滚动容器一起清。
     *
     * 为什么需要它（2026-12-10 二店截图：「横屏少了顶部」）：
     *   横屏可视 css 高只有竖屏的一半左右（竖屏约 884css，横屏 k=1.07 时约 550css）。
     *   转屏时我们只调了物理宽，Chromium 重排后**竖向 scrollY 按 css 原样保留** ——
     *   竖屏里往下看过一点，转横屏后那一截就从顶上被切掉，顶栏/搜索行整块不见。
     *   所以转屏时必须把竖向也归零；纵向也清，和 X_RESET 只清横向互补。
     */
    public static final String Y_RESET =
            "(function(){try{var n=0;"
                    + "function z(d){if(!d)return;"
                    + "try{if(d.documentElement&&d.documentElement.scrollTop){d.documentElement.scrollTop=0;n++;}}catch(e){}"
                    + "try{if(d.body&&d.body.scrollTop){d.body.scrollTop=0;n++;}}catch(e){}"
                    + "try{var es=d.querySelectorAll('div,section,main,article,ul,ol');"
                    + "for(var i=0;i<es.length;i++){var e=es[i];"
                    + "if(e.scrollTop>0){e.scrollTop=0;n++;}}}catch(e){}}"
                    + "z(document);"
                    + "try{window.scrollTo(0,0);n++;}catch(e){}"
                    + "var fs=document.querySelectorAll('iframe');"
                    + "for(var i=0;i<fs.length;i++){try{z(fs[i].contentDocument);}catch(e){}}"
                    + "return 'y0/'+n;}catch(e){return 'ERR';}})()";

    /**
     * 关掉「刷新/重建后恢复滚动位置」。
     *
     * history.scrollRestoration 默认是 auto：页面重载或路由重建时，浏览器会把
     * 上次的 scrollY 摆回去。2026-12-10 实测：滚到 198 再 reload，回来 sy=0（没恢复），
     * 但淘宝是 SPA + keep-alive，它自己会把内部滚动容器的位置写回 —— 所以两条都要防：
     * 浏览器侧设 manual，滚动容器侧靠 Y_RESET 延迟多点清。
     * 无害：只改恢复策略，不动当前滚动位置。
     */
    public static final String SCROLL_MANUAL =
            "(function(){try{history.scrollRestoration='manual';return 'manual';}catch(e){return 'err';}})()";

    /**
     * 淘宝 IM 面板宽度适配（横屏专用）。
     *
     * 2026-12-10 真机 CDP 实测：饿了么 IM 是嵌在工作台里的跨域 iframe，
     * 父页面固定给它 `width:614px`，而它内部 React 的排版宽是 **738px** →
     * 内容比视口宽 124px，右侧（时间戳/气泡/「开启美好的一天」）被 overflow:clip 直接裁掉，
     * 且内部没有横向滚动（实测各容器 scrollLeft 全为 0），用户拖也拖不出来。
     *
     * 相加宽到 738/740 后实测：`iw=738, cw=738, sw=738` —— 内部零溢出。
     * 面板是 position:fixed 靠右，加宽会自己左移（1400 视口下 left 765→640），不越界。
     *
     * 用样式表 + :has() 精确限定，不用 inline style：React 重渲染会覆盖 inline，
     * 而 !important 的规则表优先级更高。竖屏不注入（竖屏本就放大看局部，且窄屏加宽会盖住内容）。
     */
    public static final String ELEME_IM_FIT =
            "(function(){try{"
                    + "var id='__wm_im_fit',st=document.getElementById(id);"
                    + "var land=innerWidth>innerHeight;"
                    + "if(land){"
                    + "if(!st){st=document.createElement('style');st.id=id;"
                    + "st.textContent='section:has(>iframe[src*=\"im.ele.me\"]){width:740px!important}'"
                    + "+'section:has(>iframe[src*=\"im.ele.me\"])>iframe{width:738px!important}';"
                    + "(document.head||document.documentElement).appendChild(st);}"
                    + "return 'fit+';}"
                    + "if(st&&st.parentNode)st.parentNode.removeChild(st);"
                    + "return 'fit-';}catch(e){return 'ERR';}})()";

    /**
     * 图片自愈 + 诊断（2026-12-09）。
     *
     * 背景：商家后台整页图片（顾客头像、商品图、图片消息）全是破图，页面本身却正常。
     * 最常见的原因是 https 页面里引了 http 图片 → Chromium 当混合内容直接拦掉，
     * 页面只画一个破图图标、控制台留一条 Mixed Content。
     *
     * 这里做两件事：
     *  ① 失败一次就试一次 https（美团图床两种协议都通，改一下就能救回来）；
     *  ② 仍然失败的，用 console.log 打「WMIMG 失败 <url>」——
     *     WebChromeClient 会把这类日志打到 logcat（tag wmweb），下次就能看清是
     *     403 / 跨域 / CSP 还是别的，不用再靠猜。
     *
     * 只改「已经失败的图」，不碰加载中的，避免打断平台自己的懒加载。
     */
    public static final String IMG_FIX = """
(function(){
try{
  function rp(u, why){ try{ console.log('WMIMG ' + why + ' ' + u); }catch(e){} }
  function fix(im, https){
    try{
      var s = im.getAttribute ? im.getAttribute('src') : '';
      if(!s) return 0;
      if(s.indexOf('http://') === 0 && https && !im.__wxHttps){
        im.__wxHttps = 1;
        im.src = 'https://' + s.substring(7);
        rp(s, '升级https');
        return 1;
      }
      if(!im.__wxLogged){ im.__wxLogged = 1; rp(s, '失败'); }
      return 0;
    }catch(e){ return 0; }
  }
  function inst(w, d){
    try{
      if(!w || !d || w.__wxImgFix) return 0;
      w.__wxImgFix = 1;
      var https = false;
      try{ https = (w.location.protocol === 'https:'); }catch(e){ https = (location.protocol === 'https:'); }
      w.addEventListener('error', function(ev){
        try{
          var t = ev && ev.target;
          if(!t || !t.tagName || String(t.tagName).toUpperCase() !== 'IMG') return;
          fix(t, https);
        }catch(x){}
      }, true);
      var n = 0, imgs = d.images || [];
      for(var i = 0; i < imgs.length; i++){
        var im = imgs[i];
        if(!im || im.naturalWidth > 0) continue;
        if(im.complete === false) continue;
        n += fix(im, https);
      }
      return n;
    }catch(e){ return 0; }
  }
  var n = inst(window, document);
  try{
    var fs = document.querySelectorAll('iframe');
    for(var i = 0; i < fs.length; i++){
      try{ n += inst(fs[i].contentWindow, fs[i].contentDocument); }catch(e){}
    }
  }catch(e){}
  return 'imgfix/' + n;
}catch(e){ return 'ERR'; }
})()
""";

    /**
     * 把「页面级」滚动按回顶部（window / documentElement / body 三处，各站改的位置不一样）。
     *
     * 【只动页面级，绝不动内部滚动容器】—— 用户口径（2026-12-08 第 7 次校准）：
     * 商家后台左右两个模块各自独立滚动，左侧导航在自己的框里上下翻、右侧内容区可以四向平移；
     * 被锁死的是"整页"这一层。早期版本这里把所有元素 scrollTop 清零，把内部列表也一并按回顶部，
     * 表现就是"左侧菜单滚不动、右侧内容看不到下面的"——已修掉，不要再改回去。
     */
    public static final String SCROLL_TOP =
            "(function(){try{window.scrollTo(0,0);"
                    + "document.documentElement.scrollTop=0;"
                    + "if(document.body)document.body.scrollTop=0;"
                    + "if(document.scrollingElement)document.scrollingElement.scrollTop=0;"
                    + "return 'top';}catch(e){return 'ERR';}})()";

    /**
     * 淘宝闪购消息页的「宿主模拟器」。
     *
     * 为什么非它不可：im.ele.me/eb 这个页面是**设计成被嵌在商家后台里的子页**，
     * 它的初始化数据（get.cards 回包、setCookie 的 cacheKey）都由宿主 nr.ele.me
     * 用 postMessage 下发。我们把它当独立页面打开时：没有宿主 → 没人应答 get.cards
     * → SDK 不渲染 → 页面永远停在「加载中...」的白屏（旧版 4.1.2 也踩过同一个坑）。
     *
     * 但独立页里 window.parent === window，SDK 发给「宿主」的消息会回到它自己身上，
     * 所以只要在这一层把这几个应答补上，面板就能在**顶层**渲染出来 ——
     * 渲染出来之后，会话列表 / 气泡 / 「查看全部历史消息」都是同源 DOM，能读也能点。
     *
     * 应答清单来自旧版 Hook.java 的实测结果（__wxHostEmu）：
     *   im.er.get.cards       → 卡片位列表（+ 补发 setCookie 带 cacheKey）
     *   im.er.check.visibility→ true
     *   im.er.unread.count    → {user:0, group:0}
     *   im.er.get.setting / im.er.get.cards.v2 → 空对象
     *
     * 只回消息、不改页面数据，也不碰账号 —— 纯前端「扮宿主」。
     */
    public static final String ELEME_HOST_EMU = """
(function(){
try{
  if(location.hostname.indexOf('im.ele.me')<0) return 'skip';
  if(window.parent!==window) return 'in-frame';
  if(window.__wxHostEmu) { try{window.__wxKick&&window.__wxKick();}catch(e){} return 'already'; }
  window.__wxHostEmu=1;
  var ck='';
  try{var m=(location.search||'').match(/[?&]wxck=([^&]+)/); if(m) ck=decodeURIComponent(m[1]);}catch(e){}
  var reply=function(t,p){try{window.postMessage({type:t,payload:p},'*');}catch(e){}};
  window.addEventListener('message',function(ev){
    try{
      var d=ev.data; if(!d||typeof d!=='object') return;
      var t=d.type||''; if(t.indexOf('im.')!==0) return;
      if(t==='im.er.get.cards'){
        reply('im.er.get.cards__RESPONSE__RESOLVE','10017,10018,10019,10020,10038,11000');
        if(ck) reply('im.sdk.setCookie',{userTypeCode:'30',cacheKey:ck});
        setTimeout(function(){reply('im.sdk.show','im.sdk.show');},400);
      } else if(t==='im.er.check.visibility'){
        reply('im.er.check.visibility__RESPONSE__RESOLVE',true);
      } else if(t==='im.er.unread.count'){
        reply('im.er.unread.count__RESPONSE__RESOLVE',{user:0,group:0});
      } else if(t==='im.er.get.setting'||t==='im.er.get.cards.v2'){
        reply(t+'__RESPONSE__RESOLVE',{});
      } else if(t==='im.sdk.setCookie'&&d.payload&&d.payload.cacheKey){
        /* 宿主真实下发过的 cacheKey：记下来，下次直接带在 URL 上，面板起得更快 */
        try{ if(window.Waimai&&window.Waimai.fp) window.Waimai.fp(JSON.stringify({k:'wxck',ck:String(d.payload.cacheKey)})); }catch(e){}
      }
    }catch(e){}
  },true);
  window.__wxKick=function(){
    if(ck) reply('im.sdk.setCookie',{userTypeCode:'30',cacheKey:ck});
    reply('im.sdk.show','im.sdk.show');
  };
  /* 注入可能晚于 SDK 初始化：补几脚把面板踢起来 */
  setTimeout(window.__wxKick,300);
  setTimeout(window.__wxKick,1500);
  setTimeout(window.__wxKick,3500);
  return 'emu';
}catch(e){ return 'ERR:'+e; }
})()
""";

    /**
     * 淘宝 IM 面板的「会话取样」。
     *
     * 为什么淘宝消息只能这么取：饿了么 IM 走的是 ACCS 长连接
     * （实测 wss://ws-msgacs.m.taobao.com/accs/auth，消息体是二进制 protobuf），
     * 会话列表根本不经过任何 XHR/fetch —— 所以「拦接口」这条路对淘宝天然无效，
     * 新版的 `消息路[无]` 一直为空不是漏写规则，是**没有可拦的响应**。
     *
     * 但 im.ele.me 这层是我们自己的顶层页（宿主模拟器把面板拉起来了），
     * 面板渲染出来的会话列表就是**同源 DOM**，能直接读。
     *
     * 这里不按类名找（面板类名是 hash，一改版就全瞎），而是按结构认列表：
     * 「子节点结构一致 + 每项都带头像」的那个容器就是会话列表。
     * 同时把 Hook 缓存的 postMessage 事件一并带回 —— 两条通道一起留样本，
     * 谁先有数据就用谁，下一版照着真实结构定稿解析。
     */
    public static final String ELEME_IM_SCAN = """
(function(){
try{
  if(location.hostname.indexOf('im.ele.me')<0) return '';
  var T=function(e){ return (e.innerText||'').replace(/\\s+/g,' ').trim(); };
  var out={
    url: location.href.slice(0,120),
    txt: (document.body?T(document.body):'').slice(0,600),
    unread: -1,
    convHtml: '',
    convCls: '',
    lists: [],
    ev: (window.__wxImEv||[]).slice(0,20)
  };
  /* 真实未读：SDK 自己算的那个数（im.unreadCount）。不要去读我们回给它的
     im.er.unread.count 应答 —— 那个恒 0，是初始化用的桩，读了永远「没有新消息」。 */
  var evs=window.__wxImEv||[];
  for(var q=evs.length-1;q>=0;q--){
    if(evs[q].t==='im.unreadCount'){
      var un=parseInt(String(evs[q].s).replace(/[^0-9]/g,''),10);
      if(!isNaN(un)){ out.unread=un; break; }
    }
  }
  /* 会话列表：2026-12-10 实测容器类名是 conversation_list_body（空态 eb-conv-list-empty）。
     会话项的真实结构还没有样本（二店当时没有待回复会话），所以这里**原样带回 HTML**，
     由 onElemeIm 落盘成 eleme_im.txt —— 下一版照着真实结构写解析，不猜。 */
  var bodies=document.querySelectorAll('[class*="conversation_list_body"]');
  if(bodies.length>0){
    out.convCls=String(bodies[0].className||'').slice(0,60);
    out.convHtml=String(bodies[0].innerHTML||'').slice(0,8000);
  }
  var boxes=document.querySelectorAll('div,ul,section');
  for(var i=0;i<boxes.length && out.lists.length<3;i++){
    var e=boxes[i], kids=e.children;
    if(!kids || kids.length<1 || kids.length>200) continue;
    var tag=kids[0].tagName, same=0, face=0;
    for(var j=0;j<kids.length;j++){
      if(kids[j].tagName===tag) same++;
      try{ if(kids[j].querySelector && kids[j].querySelector('img')) face++; }catch(e2){}
    }
    if(same*10 < kids.length*6) continue;
    if(face*10 < kids.length*6) continue;
    var items=[];
    for(var k=0;k<kids.length && k<12;k++) items.push(T(kids[k]).slice(0,90));
    out.lists.push({n:kids.length, cls:String(e.className||'').slice(0,60), items:items});
  }
  return JSON.stringify(out);
}catch(e){ return 'ERR:'+e; }
})()
""";

    /**
     * im.ele.me 面板切到「全部」页签（幂等）。
     *
     * 面板默认停在「需回复」：那页只列**待回复**的会话，已回复的、历史的全都不在，
     * 扫出来的会话数会明显偏少。切页签只是点一下按钮，改的是本地状态，不发消息、不改未读。
     */
    public static final String ELEME_TAB_ALL = """
(function(){
try{
  if(location.hostname.indexOf('im.ele.me')<0) return 'skip';
  var tabs=document.querySelectorAll('.im_sdk_component_conv_list_tab_item');
  for(var i=0;i<tabs.length;i++){
    var t=(tabs[i].innerText||'').replace(/\\s+/g,'').trim();
    if(t!=='全部') continue;
    var c=String(tabs[i].className||'');
    if(c.indexOf('active')>=0) return 'already';
    var r=tabs[i].getBoundingClientRect();
    var seq=['pointerdown','mousedown','pointerup','mouseup','click'];
    for(var k=0;k<seq.length;k++){
      tabs[i].dispatchEvent(new MouseEvent(seq[k],{bubbles:true,cancelable:true,
        clientX:r.left+r.width/2,clientY:r.top+r.height/2}));
    }
    return 'clicked';
  }
  return 'no-tab';
}catch(e){return 'ERR';}
})()
""";

    /**
     * 从商家后台首页里「偷」淘宝 IM 的 cacheKey。
     * 宿主（nr.ele.me）拿到 IM SDK 的 im.sdk.setCookie 后会把 cacheKey 记住；
     * 我们自己打开 im.ele.me 时带上同一个 cacheKey，面板初始化就跟在后台里一样快。
     * 拿不到也不影响渲染（宿主模拟器会先回 get.cards），只是首屏慢一点。
     */
    public static final String ELEME_WXCK_SNIFF = """
(function(){
try{
  if(window.__wxCkHooked) return 'already';
  window.__wxCkHooked=1;
  window.addEventListener('message',function(ev){
    try{
      var d=ev.data; if(!d||typeof d!=='object') return;
      if(d.type==='im.sdk.setCookie'&&d.payload&&d.payload.cacheKey){
        if(window.Waimai&&window.Waimai.fp)
          window.Waimai.fp(JSON.stringify({k:'wxck',ck:String(d.payload.cacheKey)}));
      }
    }catch(e){}
  },true);
  return 'hooked';
}catch(e){ return 'ERR'; }
})()
""";

    // ==================== 美团日历点选近 N 天（坑 H1） ====================
    // 美团订单接口带 mtgsig 时间戳签名，抄请求必 403；只能驱动页面点日历，
    // 让页面自己发出带合法签名的请求，再由 Hook 截获。
    // 日历硬上限 7 天，8 天静默失败 —— 所以窗口必须是 (days-1) 天。

    /**
     * 美团：把「下单时间」拉成近 N 天，**一次注入、页面内自己走完**。
     *
     * 为什么不做成「Java 一步一步回调」：常驻采集页是没挂到窗口的 WebView，
     * evaluateJavascript 的回调在页面导航/重绘期间会丢。实测链式回调只走了第一步，
     * 后面全无声无息（日志里连失败都没有），表现就是「拉取没反应」。
     * 所以整段放进页面，用页面自己的 setTimeout 排队，结果通过 Waimai.fp 回传。
     *
     * 为什么必须点日历、不能直接发请求：
     *   · 订单列表接口带 mtgsig 时间戳签名，抄下来的请求 3 分钟后就 403；
     *   · 直接改 input.value 会被 React 受控组件立刻回写，等于没改；
     *   · 只有「点日历图标 → 点起止日期格子 → 确定」这条真人路径，页面才会
     *     自己算出合法签名并发请求，再由 Hook 截获响应。
     * 这条约束对**所有店、所有平台实例**都一样，不是某家店的特例。
     */
    public static String mtPullRange(int days) {
        int back = Math.max(0, days - 1);
        return """
(function(){
try{
  var DAYS=__BACK__;
  function pad(n){return (n<10?'0':'')+n;}
  function ymd(d){return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate());}
  function ym(d){return d.getFullYear()+'-'+pad(d.getMonth()+1);}
  function report(o){try{ if(window.Waimai) Waimai.fp(JSON.stringify(o)); }catch(e){}}
  function findDoc(){
    if(document.querySelector('#range')) return document;
    var fs=[].slice.call(document.querySelectorAll('iframe'));
    for(var i=0;i<fs.length;i++){
      try{ var d=fs[i].contentDocument; if(d && d.querySelector('#range')) return d; }catch(e){}
    }
    return null;
  }
  var D=findDoc();
  if(!D){ report({k:'mtpull',ok:0,err:'no-frame',url:String(location.href).slice(-70)}); return 'no-frame'; }
  var now=new Date();
  var start=new Date(now.getTime()-DAYS*86400000);
  var wantS=ymd(start), wantE=ymd(now);
  function val(ph){
    var a=D.querySelectorAll('input');
    for(var i=0;i<a.length;i++){ if((a[i].placeholder||'')===ph) return a[i].value||''; }
    return '';
  }
  if(val('开始时间')===wantS && val('结束时间')===wantE){
    report({k:'mtpull',ok:1,skip:1,start:wantS,end:wantE});
    return 'already';
  }
  var icon=D.querySelector('#range .roo-date-time-picker-icon')||D.querySelector('#range .addon-icon');
  if(!icon){ report({k:'mtpull',ok:0,err:'no-icon'}); return 'no-icon'; }
  function box(){ return D.querySelector('.roo-datepicker-ranger')||D.querySelector('.roo-datepicker'); }
  function panels(){
    var b=box(); if(!b) return [];
    var CN={'一':1,'二':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9,'十':10,'十一':11,'十二':12};
    var hs=[].slice.call(b.querySelectorAll('.roo-datepicker-header')).filter(function(h){return h.offsetParent!==null;});
    var out=[];
    for(var i=0;i<hs.length;i++){
      var t=(hs[i].innerText||'').replace(/\\s+/g,'');
      var y=(t.match(/(20\\d{2})/)||[])[1];
      var mm=t.match(/(十二|十一|十|[一二三四五六七八九])月/);
      if(!y||!mm) continue;
      var par=hs[i].parentElement; var tbl=par?par.querySelector('table'):null;
      if(!tbl) continue;
      var tds=[].slice.call(tbl.querySelectorAll('td')).filter(function(x){return x.offsetParent!==null;});
      out.push({m:y+'-'+pad(CN[mm[1]]), tds:tds});
    }
    return out;
  }
  /* 双月面板里同一个「日号」会出现两次（本月 + 下月补位），所以按月份归组再点 */
  function clickDay(target, cb){
    var want=ym(target), day=target.getDate(), tries=0;
    (function step(){
      tries++;
      if(tries>8){ cb(false); return; }
      var ps=panels();
      if(!ps.length){ try{ icon.click(); }catch(e){} setTimeout(step,450); return; }
      for(var i=0;i<ps.length;i++){
        if(ps[i].m!==want) continue;
        var tds=ps[i].tds;
        for(var j=0;j<tds.length;j++){
          if((tds[j].innerText||'').trim()!==String(day)) continue;
          if(/disabled|old|out/i.test(String(tds[j].className||''))) continue;
          var a=tds[j].querySelector('a')||tds[j];
          try{ a.click(); }catch(e){}
          setTimeout(function(){ cb(true); }, 550);
          return;
        }
        cb(false); return;
      }
      var b=box(); if(!b){ cb(false); return; }
      var hs=[].slice.call(b.querySelectorAll('.roo-datepicker-header')).filter(function(h){return h.offsetParent!==null;});
      var next = want > ps[0].m;
      var moved=false;
      for(var q=0;q<hs.length && !moved;q++){
        var arrow=hs[q].querySelector(next?'.action-next .roo-icon-chevron-right':'.action-pre .roo-icon-chevron-left');
        if(arrow){ arrow.click(); moved=true; }
      }
      setTimeout(step, 500);
    })();
  }
  try{ icon.click(); }catch(e){}
  setTimeout(function(){
    clickDay(start, function(okS){
      setTimeout(function(){
        clickDay(now, function(okE){
          setTimeout(function(){
            var b=box();
            var btn=b?(b.querySelector('.roo-datepicker-footer .roo-btn-primary')||b.querySelector('.roo-btn-primary')):null;
            if(btn){ try{ btn.click(); }catch(e){} }
            setTimeout(function(){
              var m=(D.body.innerText||'').match(/共\\s*(\\d+)\\s*单/);
              report({k:'mtpull',ok:(okS&&okE)?1:0,start:val('开始时间'),end:val('结束时间'),
                      want:wantS+'~'+wantE,total:m?parseInt(m[1],10):-1,pick:(okS?'1':'0')+(okE?'1':'0')});
              try{
                var all=D.querySelectorAll('div,section,main,ul'), best=null, max=0;
                for(var i=0;i<all.length;i++){
                  var e=all[i];
                  if(e.clientHeight>200 && e.scrollHeight>e.clientHeight+200 && e.scrollHeight>max){
                    max=e.scrollHeight; best=e;
                  }
                }
                if(best){
                  best.scrollTop=best.scrollHeight;
                  try{ best.dispatchEvent(new Event('scroll',{bubbles:true})); }catch(e){}
                  setTimeout(function(){ best.scrollTop=best.scrollHeight; },1400);
                }
              }catch(e){}
            },1600);
          },600);
        });
      },600);
    });
  },900);
  return 'started';
}catch(e){ try{ window.Waimai.fp(JSON.stringify({k:'mtpull',ok:0,err:String(e)})); }catch(x){} return 'ERR'; }
})()
""".replace("__BACK__", String.valueOf(back));
    }

    /**
     * 京东订单探针：拉近 N 天（时间窗从 N 天前 0 点到今天 23:59:59），pageSize=20。
     * 调用方按「首次 7 天补齐、之后只取今天」传 days（见 Collector 的探针段）。
     * 回传格式 {k:'jd', ok:1, cnt, list:[...统一字段...]}
     */
    public static String jdProbe(int days) {
        return "(function(){try{"
                + "if(String(location.href||'').indexOf('order.jddj.com')<0){"
                + "Waimai.fp(JSON.stringify({k:'jd',ok:-1,err:'not-order-page',url:String(location.href||'')}));"
                + "return 'not-order';}"
                + "function p(n){return n<10?'0'+n:''+n;}"
                + "var now=new Date();var d0=new Date(now.getFullYear(),now.getMonth(),now.getDate());"
                + "d0.setDate(d0.getDate()-(" + (days - 1) + "));"
                + "function f(x,e){return x.getFullYear()+'-'+p(x.getMonth()+1)+'-'+p(x.getDate())+' '+(e?'23:59:59':'00:00:00');}"
                + "var u='https://order.jddj.com/order/newManager/tabQuery/all?o2oOrderType=10000'"
                + "+'&pageNo=1&pageSize=20&desc=true&sortingType=11&startTimeQuery='+encodeURIComponent(f(d0,false))"
                + "+'&endTimeQuery='+encodeURIComponent(f(now,true))+'&stationNo=';"
                /* 8 秒超时：fetch 挂住不回包时，外面会以为「探针从没跑过」。
                   有 AbortController 就用它，没有就只靠 catch（老 WebView）。 */
                + "var ctl=null;try{ctl=new AbortController();}catch(e){}"
                + "var to=setTimeout(function(){try{ctl&&ctl.abort();}catch(e){}"
                + "Waimai.fp(JSON.stringify({k:'jd',ok:0,err:'timeout'}));},8000);"
                + "fetch(u,{credentials:'include',signal:ctl?ctl.signal:undefined}).then(function(r){"
                + "clearTimeout(to);"
                + "if(r.status>=400){Waimai.fp(JSON.stringify({k:'jd',ok:0,err:'http '+r.status}));"
                + "return {result:{}};}"
                + "return r.json();}).then(function(j){"
                + "var m=(j&&j.result&&j.result.newOrderinfoMains)||{};var list=m.resultList||[];var out=[];"
                + "for(var i=0;i<list.length;i++){var x=list[i]||{};"
                + "var sk=x.listOrderinfoproduct||[],its=[],q=0;"
                + "for(var k=0;k<sk.length;k++){var nm=String(sk[k].skuName||'').trim();if(!nm)continue;"
                + "var qt=Number(sk[k].itemTotal)||1;q+=qt;its.push(nm+' ×'+qt);}"
                + "var ext=x.newOrderinfoExtend||{};"
                /* 门店名：账号名（京东账户）不是门店名，老板一眼认不出来是哪家店。
                   京东订单对象里带 station 系列字段，按候选依次取；
                   全取不到就留空，让 Java 侧退回账号名，不编。 */
                + "var shop=String(x.stationName||x.stationSimpleName||x.shopName||x.storeName"
                + "||x.vendorName||x.orgName||x.merchantName||ext.stationName||ext.shopName||'').trim();"
                /* 当日序号：京东列表页有「#N」，接口字段名未知，按候选取，取不到留空。 */
                + "var seq=String(x.daySeq||x.dayseq||x.stationDaySeq||x.orderDaySeq"
                + "||x.orderIndex||x.serialNo||'').trim();"
                /* 取证：把「名字类 / 序号类」键值原样带回来（只第一单，够定位字段名）。
                   真机一轮日志就能确认京东到底把门店名和序号放在哪个键上。 */
                + "var dbg='';"
                + "if(i===0){var cand=[],pool=[x,ext];"
                + "for(var pi=0;pi<pool.length;pi++){var ob=pool[pi]||{};for(var kk in ob){"
                + "try{var vv=ob[kk];if(vv===null||typeof vv==='object')continue;"
                + "if(/name|shop|station|store|vendor|org|merchant|seq|serial/i.test(kk)){"
                + "var sv=String(vv);if(sv.length>0&&sv.length<40)cand.push((pi?'ext.':'')+kk+'='+sv);}"
                + "}catch(e){}}}dbg=cand.slice(0,16).join(' | ');}"
                + "out.push({no:String(x.orderId||x.o2oOrderId||x.orderNo||x.newOrderId||x.orderCode||''),"
                + "shop:shop,seq:seq,dbg:dbg,"
                + "time:String(x.orderStartTime||x.orderPaidTime||''),cust:String(x.fullname||''),"
                + "phone:[x.telephone,x.mobile].filter(Boolean).join(' / '),addr:String(x.fullAddress||''),"
                + "note:String(ext.orderRemark||''),items:its.join('\\n'),qty:q||Number(x.sumProduct)||1,"
                /* 京东「订单列表」接口里**没有预计收入**这个字段。
                   2026-12-11 真机对照后台详情单 3708446009107042：
                     后台「客户实付」¥24.50 = orderPayment ✔
                     后台「本单预计收入」¥26.04 —— 列表接口没有，只有详情接口算得出
                     orderSellerPrice=20 —— 它等于 orderTotalPrice(30) - sellerDiscount(10)，
                     是「商品应收」，不含运费、没扣佣金和活动支出，**不是收入**。
                   以前拿它当收入显示，卡片上就成了 ¥20.00（比后台少 6 块），
                   用户一眼就看出不对。宁可不显示，也不拿近似值冒充。 */
                + "income:'',paid:String(Number(x.orderPayment)||''),"
                /* 预计送达：2026-12-10 真机实测字段名是 orderPreDeliveryTime
                   （另有 orderPreStartDeliveryTime = 预计开始配送）。
                   预定单判据看 businessTag：预定单带 one_dingshida（定时达），
                   即时单带 dj_aging_immediately —— 两单对比确认，不是猜的。 */
                + "eta:String(x.orderPreDeliveryTime||x.orderPreStartDeliveryTime||''),"
                + "tag:String(x.businessTag||''),"
                + "status:String(x.stationOrderStatus==null?'':x.stationOrderStatus),"
                + "hidden:/隐藏|保护隐私/.test(String(x.fullAddress||''))?1:0});}"
                + "Waimai.fp(JSON.stringify({k:'jd',ok:1,cnt:m.totalCount||out.length,list:out}));"
                + "}).catch(function(e){clearTimeout(to);"
                + "Waimai.fp(JSON.stringify({k:'jd',ok:0,err:String(e&&e.message||e)}));});"
                + "return 'sent';}catch(e){return 'ERR';}})()";
    }

    /**
     * 淘宝订单探针：页面内调 mtop SDK（签名由 SDK 现算，不会过期）。
     *
     * 为什么要翻页：这个接口固定 page_size=20，**pageSize 参数服务端直接忽略**
     * （2026-12-11 真机实测：page / pageSize / page_size 三种写法都还是 20 条/页，
     * 返回里的 order_count、page_count、curr_page 才是真的）。以前只发 page:1，
     * 一家店 7 天内超过 20 单时，第 21 单起永远进不了库 —— 不是丢数据，是没去拿。
     * 现在按 page_count 自己往后翻：串行请求、翻完一次性回传，单轮上限 8 页（160 单），
     * 防接口异常时死循环。
     *
     * 回传 {k:'el', ok:1, cnt, pages, list:[...]}
     */
    private static final String EL_PROBE_JS =
            "(function(){try{"
                    + "var lib=window.lib||window.mtop;"
                    + "if(!lib||!lib.mtop){Waimai.fp(JSON.stringify({k:'el',ok:0,err:'no-sdk'}));return 'no-sdk';}"
                    + "var rep=function(o){try{Waimai.fp(JSON.stringify(o));}catch(e){}};"
                    + "var errOf=function(e){try{return String((e&&(e.message||e.ret))||e);}catch(x){return '';}};"
                    + "var mv=function(v){return Number(String(v==null?'':v).replace(/[^0-9.]/g,''))||0;};"
                    + "var out=[],total=0,pages=1,page=0,MAXP=8;"
                    + "var CUT=__CUT__;"
                    + "var FROM=__FROM__,TO=__TO__;"
                    + "function ts(s){var m=/(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}):(\\d{2})/.exec(String(s||''));"
                    + "if(!m)return 0;return new Date(+m[1],+m[2]-1,+m[3],+m[4],+m[5]).getTime();}"
                    + "function map(x){"
                    + "var b=x.orderDetailBizDTO||{},u=x.orderDetailUserDTO||{},g=x.orderDetailGoodsDTO||{},s=x.orderDetailSettleDTO||{};"
                    + "var its=[],q=0,gl=g.goodsList||[];"
                    + "for(var j=0;j<gl.length;j++){var nm=String(gl[j].name||'').trim();if(!nm)continue;"
                    + "var qt=Number(gl[j].number)||1;q+=qt;its.push(nm+' ×'+qt);}"
                    + "var rk=[];var rl=b.orderRemarkList||[];"
                    + "for(var k=0;k<rl.length;k++){var t=String(rl[k].remark||rl[k].content||'').trim();if(t)rk.push(t);}"
                    + "var sub=(s.subCostItemList||[])[0]||{};var subIt=(sub.subItemList||[])[0]||{};"
                    + "return {no:String(b.orderId||''),time:String(b.createTime||''),"
                    + "cust:String(u.userRealName||u.wxNickname||''),phone:String(u.userPhone||''),"
                    + "addr:String(u.userAddress||''),note:rk.join(' '),items:its.join('\\n'),qty:q,"
                    + "income:String(mv((s.estimateIncomeItem||{}).value)||''),paid:String(mv(subIt.value)||''),"
                    + "status:String(b.statusDesc||b.status||''),"
                    /* 预计送达：2026-12-10 真机 dump 到字段名 estimateArriveTime
                       （值形如 2026-12-08 14:25:12）。以前探针没取它，
                       所以淘宝在列表上一直没有「预计」——平台其实给了，是我们漏采。 */
                    + "eta:String(b.estimateArriveTime||''),"
                    /* 预约判据的两个线索（同一单实测）：
                         immediateOrder='即'（即时单）、sendTimePrint='立即送达'、
                         sendTime='请12-08 14:10 ~ 14:25送达'。
                       预定单这几个值会变成预约口径，原样回传给 Java 侧判断并打日志，
                       等真实预定单样本到手再收紧，不在页面上做猜测。 */
                    + "imm:String(b.immediateOrder||''),"
                    + "send:String(b.sendTimePrint||b.sendTime||''),"
                    + "hidden:/隐藏|保护隐私/.test(String(u.userAddress||''))?1:0};}"
                    + "function done(note){var o={k:'el',ok:1,cnt:(total||out.length),pages:pages,list:out};"
                    + "if(note)o.stop=note;if(total>out.length)o.trunc=1;rep(o);}"
                    + "function step(){"
                    + "page++;"
                    + "/* 显式传日期窗：不传时服务端给的是它自己的宽窗口（实测回溯 2.5 个月），"
                    + "白白翻一堆早已入库的旧单。start/end 必须成对，只传 start 实测返回 0 单；"
                    + "order_status 不能带，实测带 5 会把结果筛空。 */"
                    + "lib.mtop.request({api:'mtop.ele.newretail.order.seller.QueryPcService.getOrderRecord',"
                    + "v:'1.0',type:'POST',dataType:'json',"
                    + "data:{start_timestamp:FROM,end_timestamp:TO,page:page}}).then(function(r){"
                    + "var d=(r&&r.data&&r.data.data)||{};var list=d.mainOrderList||[];"
                    + "if(page===1){total=Number(d.order_count)||list.length;pages=Number(d.page_count)||1;}"
                    + "for(var i=0;i<list.length;i++){out.push(map(list[i]||{}));}"
                    + "var oldT=0;for(var q2=0;q2<list.length;q2++){var bt=ts(((list[q2]||{}).orderDetailBizDTO||{}).createTime);if(bt>0&&(oldT===0||bt<oldT))oldT=bt;}"
                    + "if(oldT>0&&oldT<CUT){done('cut');return;}"
                    + "if(list.length>0&&page<pages&&page<MAXP&&out.length<300){setTimeout(step,300);}"
                    + "else{done('');}"
                    + "}).catch(function(e){"
                    + "if(page===1){rep({k:'el',ok:0,err:errOf(e)});}else{done('p'+page+':'+errOf(e));}"
                    + "});}"
                    + "step();"
                    + "return 'sent';}catch(e){Waimai.fp(JSON.stringify({k:'el',ok:0,err:'throw'}));return 'ERR';}})()";

    /**
     * 淘宝订单探针。
     *
     * @param cutoff 早停阈值（毫秒）。比它更旧的页不再往后翻。
     *
     * 日期窗为什么不由 cutoff 直接当起点：接口的 start_timestamp 是**秒**，且实测页面对着
     * 「近7日」传的是本地 00:00:00 的秒值 —— 说明服务端按我们给的边界切。若我们给的是
     * 7 天前那一毫秒，恰好卡在边界上的单可能被切掉。所以窗口起点往前多放 1 天，
     * 反正**真正的 7 天判定仍在 Java 侧做**（parseProbe 按 cutoff 过滤），
     * 接口窗口只用来「少翻页」。
     */
    public static String elProbe(long cutoff) {
        long toMs = System.currentTimeMillis();
        long fromMs = cutoff - 86_400_000L;
        return EL_PROBE_JS
                .replace("__CUT__", String.valueOf(cutoff))
                .replace("__FROM__", String.valueOf(fromMs / 1000))
                .replace("__TO__", String.valueOf(toMs / 1000));
    }

    /**
     * 诊断探针（临时）：同样走 mtop 拉一页订单，但**只回传「像序号的键=值」**。
     * 淘宝订单页面上明明白白写着「1 #」，说明响应里一定有这个字段，
     * 但旧版 4.1.2 的探针从来没取过它 —— 只能实测一次拿到键名。
     */
    public static final String EL_SEQ_PROBE =
            "(function(){try{var lib=window.lib||window.mtop;"
                    + "if(!lib||!lib.mtop){Waimai.fp(JSON.stringify({k:'elseq',ok:0,err:'no-sdk'}));return 'no-sdk';}"
                    + "lib.mtop.request({api:'mtop.ele.newretail.order.seller.QueryPcService.getOrderRecord',"
                    + "v:'1.0',type:'POST',dataType:'json',data:{page:1}}).then(function(r){"
                    + "var d=(r&&r.data&&r.data.data)||{};var list=d.mainOrderList||[];var a=[];"
                    + "for(var i=0;i<list.length&&i<3;i++){var x=list[i]||{};var b=x.orderDetailBizDTO||{};"
                    + "var ks=[];for(var k in b){if(/seq|num|sort|day|index|no$/i.test(k)){"
                    + "var v=String(b[k]);if(v.length>16)v=v.slice(0,16);ks.push(k+'='+v);}}"
                    + "a.push('['+i+'] '+ks.join(','));}"
                    + "Waimai.fp(JSON.stringify({k:'elseq',ok:1,txt:a.join(' ;; ')}));"
                    + "}).catch(function(e){var m='';try{m=String((e&&(e.message||e.ret))||e);}catch(x){}"
                    + "Waimai.fp(JSON.stringify({k:'elseq',ok:0,err:m}));});"
                    + "return 'sent';}catch(e){return 'ERR';}})()";

    /**
     * 解析探针回传的统一 list（京东/淘宝同格式）→ Order 列表。
     * 严格按近 N 天 cutoff 过滤（时间戳解析不出来的一律丢弃，宁可少不能虚增）。
     */
    public static List<Order> parseProbe(String payload, int days) {
        List<Order> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(payload);
            JSONArray list = root.optJSONArray("list");
            if (list == null) return out;
            long cutoff = com.huanxi.waimaihub.next.data.Db.dayStart(days);
            for (int i = 0; i < list.length() && i < 300; i++) {
                JSONObject r = list.optJSONObject(i);
                if (r == null) continue;
                Order o = new Order();
                o.no = r.optString("no", "");
                if (o.no.isEmpty()) continue;
                o.shop = r.optString("shop", "").trim();
                o.dayseq = r.optString("seq", "").trim();
                o.time = r.optString("time", "");
                o.ts = tsOf(o.time);
                // 只收近 N 天：ts=0（解析失败）或早于 cutoff 的直接丢弃
                if (o.ts <= 0 || o.ts < cutoff) continue;
                o.customer = r.optString("cust", "");
                o.phone = r.optString("phone", "");
                o.addr = r.optString("addr", "");
                o.note = r.optString("note", "");
                o.items = r.optString("items", "");
                String qty = r.optString("qty", "");
                o.qty = qty.isEmpty() ? "" : qty.replaceAll("\\.0$", "");
                o.income = r.optString("income", "");
                o.paid = r.optString("paid", "");
                o.status = r.optString("status", "");
                o.addrHidden = r.optInt("hidden", 0) == 1;
                o.eta = r.optString("eta", "");
                /* 预定单：京东 businessTag 里带 one_dingshida（定时达）。
                   2026-12-10 真机对比：21:30 送达那单带它，53 分钟送达的即时单没有。 */
                String tag = r.optString("tag", "");
                if (tag.contains("dingshida")) o.reserve = true;
                /* 淘宝闪购：平台没有 businessTag，走 immediateOrder / sendTimePrint 两个线索。
                   实测即时单 imm="即"、send="立即送达"；预约单会换成预约口径。
                   判据保守：明确给了值且不是「即」→ 预约；送达文案里出现预约/定时/预订 → 预约。
                   印章只做提示、不影响任何操作，所以宁可多标也不错标成即时单。 */
                String imm = r.optString("imm", "").trim();
                String send = r.optString("send", "").trim();
                if (!o.reserve && !imm.isEmpty() && !imm.contains("即")) o.reserve = true;
                if (!o.reserve && (send.contains("预约") || send.contains("定时") || send.contains("预订"))) {
                    o.reserve = true;
                }
                /* 取证用：把三个判据原样打出来，等真实预约单出现时一眼看出哪个值变了。 */
                if (out.size() < 6) {
                    android.util.Log.d("wmresv", "预定判据 " + o.no
                            + " imm=「" + imm + "」 send=「" + send + "」 tag=「" + tag
                            + "」 eta=「" + o.eta + "」 → " + (o.reserve ? "预定" : "即时"));
                }
                out.add(o);
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** 时间解析：正则匹配 "yyyy-M-d[ T]H:mm[:ss]"，容忍各种格式（旧版同款，更鲁棒） */
    private static long tsOf(String s) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?")
                    .matcher(s == null ? "" : s);
            if (!m.find()) return 0;
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.set(pi(m.group(1)), pi(m.group(2)) - 1, pi(m.group(3)),
                    pi(m.group(4)), pi(m.group(5)), pi(m.group(6)));
            c.set(java.util.Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        } catch (Exception e) { return 0; }
    }

    private static int pi(String v) {
        try { return v == null ? 0 : Integer.parseInt(v); } catch (Exception e) { return 0; }
    }
}
