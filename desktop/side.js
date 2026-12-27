'use strict';

/**
 * 气泡方向判定：这条消息是「顾客发的」还是「我们自己回复的」。
 *
 * 为什么要单独一个模块：三个平台的采集脚本各写各的，结果各错各的 ——
 *   · 京东（jd.js）：用 `^(您好|亲|在的|收到|感谢)` 猜，连顾客说的「收到」「谢谢」
 *     都被算成我方，整页全是「我：」；
 *   · 美团（mt.js）：压根没有方向，collector 里 `mine: false` 写死，
 *     所以桌面版每一条都当顾客消息；
 *   · 淘宝（eleme.js）：只认 `.my_msg` 一个 class，改版后失效。
 *
 * 现在统一成一份判据，按可信度依次降级：
 *   ① class / id 语义（my_msg / mine / self / is-me / msg-right …）
 *   ② 布局（align-self:flex-end / margin-left:auto / float:right）
 *   ③ 左右留白（气泡离哪边近就是哪边发的）
 * 三条都判不出返回 -1，由调用方决定兜底，别硬猜。
 *
 * 只认完整词：`right-panel` 不会被当成「我」，`download` 不会被当成「own」。
 */
const SIDE_FN = `
function wmSide(el){
  try{
    if(!el||!el.nodeType) return -1;
    function norm(n){
      var s='';
      try{ s=String(n.className&&n.className.baseVal!==undefined?n.className.baseVal:(n.className||'')); }catch(e){ s=''; }
      try{ s+=' '+String(n.id||''); }catch(e){}
      return '-'+s.toLowerCase().replace(/[^a-z0-9]+/g,'-')+'-';
    }
    var MT=['-my-msg-','-mymsg-','-mine-','-self-','-isme-','-own-',
            '-msg-right-','-right-msg-','-message-right-','-from-me-',
            '-send-','-sent-','-out-msg-'];
    var OT=['-other-','-friend-','-peer-','-receive-','-recv-','-msg-left-',
            '-left-msg-','-message-left-','-from-other-','-guest-','-customer-','-target-'];
    var n=el,d=0;
    while(n&&n.nodeType===1&&d<6){
      var k=norm(n),i=0;
      for(i=0;i<MT.length;i++){ if(k.indexOf(MT[i])>=0) return 1; }
      for(i=0;i<OT.length;i++){ if(k.indexOf(OT[i])>=0) return 0; }
      n=n.parentNode;d++;
    }
    n=el;d=0;
    while(n&&n.nodeType===1&&d<4){
      var cs=null;
      try{ cs=getComputedStyle(n); }catch(e){}
      if(cs){
        var as=String(cs.alignSelf||'');
        if(as==='flex-end'||as==='end'||as==='self-end') return 1;
        if(as==='flex-start'||as==='start'||as==='self-start') return 0;
        var ml=String(cs.marginLeft||''),mr=String(cs.marginRight||'');
        if(ml==='auto'&&mr!=='auto') return 1;
        if(mr==='auto'&&ml!=='auto') return 0;
        var fl=String(cs.float||'');
        if(fl==='right') return 1;
        if(fl==='left') return 0;
      }
      n=n.parentNode;d++;
    }
    var r=el.getBoundingClientRect();
    if(!r.width) return -1;
    var p=el.parentElement,host=null;
    while(p&&p.nodeType===1){
      var pr=p.getBoundingClientRect();
      if(pr.width>=r.width+40&&pr.width>0){ host=pr; break; }
      p=p.parentElement;
    }
    var c=host||{left:0,right:(window.innerWidth||0)};
    var span=(c.right-c.left)||0;
    if(span<=0) return -1;
    if(r.width>span*0.86) return -1;
    var gl=r.left-c.left, gr=c.right-r.right;
    if(Math.abs(gl-gr)>Math.max(10,span*0.04)) return gr<gl?1:0;
    return -1;
  }catch(e){ return -1; }
}`;

module.exports = { SIDE_FN };
