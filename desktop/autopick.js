'use strict';
/**
 * 自动拣货（美团外卖 + 淘宝闪购 · 电脑版）——「拣货完成」代点。
 *
 * 与手机版 AutoPicker（v5.9.89，2026-12-22）同一套规则，独立成模块：
 *   · 新单入库后再等 3 分钟才点（DELAY_MS），给顾客改单 / 店员手动拣货留窗口；
 *   · 到点后连发 5 次、每次隔 4 秒（BURST_N / BURST_GAP_MS）；
 *   · 单次没点到（卡片不在 / 按钮不在 / 还在切路由）记一次，20 秒后再来，最多 10 次；
 *   · 待办超过 30 分钟作废（STALE_MS）：开关关了又开，不会把陈单补点一遍；
 *   · 点完必须回读页面：卡片消失 / 按钮没了才算成功（美团 1.7 秒、淘宝 2.5 秒回读）。
 *
 * 安全线（点错单是事故，宁可不动）：
 *   ① 只认卡片文本里带**本单订单号**的那一张，绝不按「第几个按钮」猜；
 *   ② 找不到卡片 / 按钮时先切列表（美团切「未处理」、淘宝切「待拣货」tab），
 *      切路由/切 tab 不算失败，等下一拍再看；
 *   ③ 美团点「拣货完成」后平台弹「拣货提醒」确认框，必须再点一次框里的按钮才生效
 *      （确认框可能在顶层页面也可能在订单 iframe，两处都找，只点弹层容器里的按钮）；
 *   ④ 淘宝点击直接生效、无确认框（2026-12-22 电脑版 CDP 实测）。
 *
 * 边界：只做「待拣货/未处理 → 拣货完成」这一下，不接受/不拒单、不改价、不发消息。
 * 采集（Collector）提供页面窗口；本模块只负责「什么时候点、点哪张、点了算不算成」。
 */
const fs = require('node:fs');
const RT = require('./runtime');

const envMs = (k, def) => { const n = Number(process.env[k]); return (isFinite(n) && n >= 0) ? n : def; };

/** 入库后多久才代点：3 分钟（与手机版一致） */
const DELAY_MS = envMs('WB_PICK_DELAY_MS', 3 * 60 * 1000);
/** 同一单两次尝试的最小间隔 */
const RETRY_MS = envMs('WB_PICK_RETRY_MS', 20 * 1000);
/** 失败上限：卡片一直不在（被取消 / 已拣完 / 未登录）就别一直试 */
const MAX_TRY = envMs('WB_PICK_MAX_TRY', 10);
/** 到点后连发次数与间隔 */
const BURST_N = envMs('WB_PICK_BURST_N', 5);
const BURST_GAP_MS = envMs('WB_PICK_BURST_GAP_MS', 4000);
/** 待办有效期 */
const STALE_MS = envMs('WB_PICK_STALE_MS', 30 * 60 * 1000);
/** 淘宝点了之后等页面刷新再回读 */
const VERIFY_MS = envMs('WB_PICK_VERIFY_MS', 2500);
/** 美团点了之后等确认框弹出（700ms）再回读（与手机版 AutoPicker.VERIFY_MS 一致） */
const MT_VERIFY_MS = envMs('WB_PICK_MT_VERIFY_MS', 1700);
/** 美团切到「未处理」列表后等多久再看一眼（与手机版 3.5 秒一致） */
const MT_NAV_WAIT_MS = envMs('WB_PICK_MT_NAV_WAIT_MS', 3500);
/** 拣货窗口空闲多久收掉（没有待办时） */
const PICK_IDLE_MS = 10 * 60 * 1000;
/** 切路由 / 切 tab 后等多久再看一眼 */
const NAV_WAIT_MS = envMs('WB_PICK_NAV_WAIT_MS', 4000);

const CFG_FILE = 'autopick.json';     // { enabled: true }
const TODO_FILE = 'pick-todo.json';   // [{ acc, name, no, at, tries, status, lastTryAt, doneAt }]
const LOG_FILE = 'pick.log';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function readJson(file, def) {
  try {
    const raw = JSON.parse(fs.readFileSync(RT.writable(file), 'utf8'));
    return raw == null ? def : raw;
  } catch (e) { return def; }
}
function writeJson(file, v) {
  try {
    const p = RT.writable(file);
    RT.ensure(p);
    fs.writeFileSync(p + '.tmp', JSON.stringify(v, null, 1), 'utf8');
    fs.renameSync(p + '.tmp', p);
  } catch (e) { /* 写盘失败不影响内存状态 */ }
}

/**
 * 美团外卖代点脚本（与手机版 AutoPicker.mtPickJs 逐句一致，2026-12-12 手机真机实测）：
 *   yiyao 订单页同源 iframe 的 [class*=order-card] 卡片 innerText 含本单号 →
 *   卡片内 button「拣货完成」→ 点一下不生效、弹「拣货提醒」确认框 →
 *   700ms 后在顶层页面 / 订单 iframe 的弹层容器里找同名按钮再点一次。
 *   页面停在「历史订单」或找不到卡片/按钮时，先切 hash 到「未处理」列表（返回 nav，不算失败）。
 */
function mtPickJs(no) {
  return "(function(){try{"
    + "window.top.__pk='start';"
    + "var fs=document.querySelectorAll('iframe'),doc=null;"
    + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
    + "if(d&&d.querySelector('[class*=order-card]')){doc=d;break;}}catch(e){}}"
    + "if(!doc){window.top.__pk='no-frame';return 'no-frame';}"
    + "var cs=doc.querySelectorAll('[class*=order-card]'),hit=null;"
    + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
    + "function goUnprocessed(){"
    + "try{if(location.hash.indexOf('unprocessed')<0){"
    + "location.hash='#/page/orderbusiness#/order/unprocessed';"
    + "window.top.__pk='nav';return true;}}catch(e){}return false;}"
    + "function diag(){var h='?';try{h=(location.hash||'').slice(-26);}catch(e){}"
    + "return '#'+h+',cards='+doc.querySelectorAll('[class*=order-card]').length;}"
    + "if(!hit){if(goUnprocessed())return 'nav';window.top.__pk='no-card';return 'no-card'+diag();}"
    + "var bs=hit.querySelectorAll('button'),btn=null;"
    + "for(var k=0;k<bs.length;k++){if((bs[k].innerText||'').replace(/\\s+/g,'')==='拣货完成'&&!bs[k].disabled){btn=bs[k];break;}}"
    + "if(!btn){if(goUnprocessed())return 'nav';window.top.__pk='no-btn';return 'no-btn'+diag();}"
    + "btn.click();window.top.__pk='clicked';"
    + "setTimeout(function(){try{"
    + "var KW=['拣货完成','确认拣货','确认完成','确定','确认'];"
    + "function clickBtnIn(scope,skipCard){"
    + "var out=null,all=scope.querySelectorAll('button');"
    + "for(var i=0;i<all.length;i++){var b=all[i];"
    + "if(skipCard&&hit.contains(b))continue;"
    + "var lb=(b.innerText||'').replace(/\\s+/g,'');"
    + "if(KW.indexOf(lb)<0)continue;"
    + "var r=b.getBoundingClientRect();if(r.width<20||r.height<16)continue;"
    + "var st=window.getComputedStyle(b);"
    + "if(st.display==='none'||st.visibility==='hidden'||st.pointerEvents==='none')continue;"
    + "out=b;}"
    + "return out;}"
    + "function clickInBoxes(scope){"
    + "var ds=scope.querySelectorAll('[class*=modal],[class*=dialog],[class*=popup],[class*=layer],[class*=confirm],[class*=alert],[role=dialog]');"
    + "for(var q=ds.length-1;q>=0;q--){var el=ds[q],r=el.getBoundingClientRect();"
    + "if(r.width<80||r.height<40)continue;"
    + "var b=clickBtnIn(el,true);if(b){b.click();return true;}}"
    + "return false;}"
    + "if(clickInBoxes(document)||clickInBoxes(doc)){window.top.__pk='confirmed';return;}"
    + "var b3=clickBtnIn(doc,true);"
    + "if(b3){b3.click();window.top.__pk='confirmed';return;}"
    + "window.top.__pk='no-dialog';}catch(e){window.top.__pk='dlg-err';}},700);"
    + "return 'clicked';}catch(e){return 'err:'+e;}})()";
}

/** 美团外卖回读脚本（与手机版 AutoPicker.mtVerifyJs 逐句一致）：卡片在不在、拣货完成按钮在不在 */
function mtVerifyJs(no) {
  return "(function(){try{"
    + "function R(x){return x+'|'+((window.top&&window.top.__pk)||'');}"
    + "var fs=document.querySelectorAll('iframe'),doc=null;"
    + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
    + "if(d&&d.querySelector('[class*=order-card]')){doc=d;break;}}catch(e){}}"
    + "if(!doc)return R('nodoc');"
    + "var cs=doc.querySelectorAll('[class*=order-card]'),hit=null;"
    + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
    + "if(!hit)return R('gone');"
    + "var bs=hit.querySelectorAll('button');"
    + "for(var k=0;k<bs.length;k++){if((bs[k].innerText||'').replace(/\\s+/g,'')==='拣货完成'&&!bs[k].disabled)return R('still');}"
    + "return R('nogbtn');}catch(e){return 'unknown';}})()";
}

/** 淘宝闪购代点脚本（与手机版 AutoPicker.tbPickJs 逐句一致） */
function tbPickJs(no) {
  return "(function(){try{"
    + "window.top.__pk='start';"
    + "try{if((location.hash||'').indexOf('orderProcessingPc')<0){"
    + "location.hash='#/pc/orderProcessingPc/tab';window.top.__pk='nav';return 'nav';}}catch(e){}"
    + "var fs=document.querySelectorAll('iframe'),doc=null;"
    + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
    + "if(d&&d.querySelector('.ant-tabs-tab')){doc=d;break;}}catch(e){}}"
    + "if(!doc){window.top.__pk='wait';return 'nav';}"
    + "var tabs=doc.querySelectorAll('.ant-tabs-tab'),tab=null;"
    + "for(var i=0;i<tabs.length;i++){var tx=(tabs[i].innerText||'').replace(/\\s+/g,'');"
    + "if(tx.indexOf('待拣货')===0){tab=tabs[i];break;}}"
    + "if(!tab){window.top.__pk='no-tab';return 'no-tab';}"
    + "if(String(tab.className||'').indexOf('active')<0){tab.click();"
    + "window.top.__pk='nav';return 'nav';}"
    + "var pane=doc.querySelector('.ant-tabs-tabpane-active');"
    + "if(!pane){window.top.__pk='nav';return 'nav';}"
    + "var cs=pane.querySelectorAll('.order-item'),hit=null;"
    + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
    + "if(!hit){window.top.__pk='no-card';return 'no-card';}"
    + "var ls=hit.querySelectorAll('.btn-label'),btn=null;"
    + "for(var k=0;k<ls.length;k++){if((ls[k].innerText||'').replace(/\\s+/g,'')==='拣货完成'){"
    + "btn=ls[k].closest('.button-primary')||ls[k];break;}}"
    + "if(!btn){window.top.__pk='no-btn';return 'no-btn';}"
    + "btn.click();window.top.__pk='clicked';return 'clicked';"
    + "}catch(e){return 'err:'+e;}})()";
}

/** 淘宝闪购回读脚本（与手机版 AutoPicker.tbVerifyJs 逐句一致） */
function tbVerifyJs(no) {
  return "(function(){try{"
    + "function R(x){return x+'|'+((window.top&&window.top.__pk)||'');}"
    + "try{if((location.hash||'').indexOf('orderProcessingPc')<0)return R('nav');}catch(e){}"
    + "var fs=document.querySelectorAll('iframe'),doc=null;"
    + "for(var i=0;i<fs.length;i++){try{var d=fs[i].contentWindow.document;"
    + "if(d&&d.querySelector('.ant-tabs-tab')){doc=d;break;}}catch(e){}}"
    + "if(!doc)return R('nodoc');"
    + "var tabs=doc.querySelectorAll('.ant-tabs-tab'),tab=null;"
    + "for(var i=0;i<tabs.length;i++){var tx=(tabs[i].innerText||'').replace(/\\s+/g,'');"
    + "if(tx.indexOf('待拣货')===0){tab=tabs[i];break;}}"
    + "if(!tab||String(tab.className||'').indexOf('active')<0)return R('tab-off');"
    + "var pane=doc.querySelector('.ant-tabs-tabpane-active');"
    + "if(!pane)return R('nopane');"
    + "var cs=pane.querySelectorAll('.order-item'),hit=null;"
    + "for(var j=0;j<cs.length;j++){if(((cs[j].innerText||'').replace(/\\s+/g,'')).indexOf('" + no + "')>=0){hit=cs[j];break;}}"
    + "if(!hit)return R('gone');"
    + "var ls=hit.querySelectorAll('.btn-label');"
    + "for(var k=0;k<ls.length;k++){if((ls[k].innerText||'').replace(/\\s+/g,'')==='拣货完成')return R('still');}"
    + "return R('nogbtn');}catch(e){return 'unknown';}})()";
}

class AutoPicker {
  constructor(col) {
    this.col = col;                 // Collector 实例：提供 ensurePickWin / closePickWin / diag
    this.todos = [];
    this.sweeping = false;
    this._waitLogged = new Map();
    this.enabled = true;
    this._loadCfg();
    this._loadTodos();
  }

  _loadCfg() {
    const c = readJson(CFG_FILE, null);
    this.enabled = !(c && c.enabled === false);   // 默认开（与手机版一致）
  }
  _saveCfg() { writeJson(CFG_FILE, { enabled: !!this.enabled }); }
  _loadTodos() {
    const arr = readJson(TODO_FILE, []);
    this.todos = Array.isArray(arr) ? arr.filter((x) => x && x.acc && x.no) : [];
  }
  _saveTodos() {
    /* 只留最近 24 小时内的记录：文件不膨胀，事后也能查到 */
    const cut = Date.now() - 24 * 3600 * 1000;
    this.todos = this.todos.filter((x) => x.status === 'pending' || (Number(x.doneAt || x.at) || 0) >= cut);
    writeJson(TODO_FILE, this.todos);
  }

  isEnabled() { return !!this.enabled; }

  /** 开关：关掉时把还没执行的待办一并作废，避免关了又开时补点陈单 */
  setEnabled(on) {
    const next = !!on;
    const was = this.enabled;
    this.enabled = next;
    this._saveCfg();
    if (was && !next) {
      const now = Date.now();
      for (const t of this.todos) {
        if (t.status === 'pending') {
          t.status = 'cancelled';
          t.doneAt = now;
          this.log(t.name, t.no, '开关关闭，待办作废');
        }
      }
      this._saveTodos();
    }
    this.log('设置', '-', next ? '自动拣货已打开' : '自动拣货已关闭（未执行的待办已作废）');
    return this.enabled;
  }

  /** 新单登记：只对已经入库的快采新单调用（采集侧判平台与是否真新单） */
  add(s, no) {
    if (!this.enabled) return false;
    const pk = RT.platformKey(s || {});
    if (pk !== 'meituan' && pk !== 'eleme') return false;   // 京东暂未接入自动拣货
    const id = String(no == null ? '' : no).trim();
    if (!s || !s.id || !/^[0-9A-Za-z_-]{6,40}$/.test(id)) return false;
    const acc = String(s.id);
    const key = acc + '|' + id;
    if (this.todos.some((t) => (t.acc + '|' + t.no) === key)) return false;
    this.todos.push({
      acc, name: s.name || acc, no: id,
      at: Date.now(), tries: 0, status: 'pending', lastTryAt: 0, doneAt: 0, busy: false,
    });
    this._saveTodos();
    this.log(s.name, id, '登记（3 分钟后自动拣货）');
    return true;
  }

  _find(acc, no) { return this.todos.find((t) => t.acc === acc && t.no === no) || null; }

  _waitLog(name, acc, no, msg) {
    const k = acc + '|' + no;
    const now = Date.now();
    if (now - (this._waitLogged.get(k) || 0) < 5 * 60 * 1000) return;
    this._waitLogged.set(k, now);
    this.log(name, no, msg);
  }

  /** 留痕：pick.log（主证据，轮转 400KB）+ collect-diag.log（界面「采集诊断」里可见） */
  log(name, no, msg) {
    const line = (name || '?') + ' ' + (no || '-') + ' ' + msg;
    try {
      const f = RT.writable(LOG_FILE);
      RT.ensure(f);
      try {
        if (fs.statSync(f).size > 400000) {
          const old = f + '.1';
          try { if (fs.existsSync(old)) fs.unlinkSync(old); } catch (e) {}
          fs.renameSync(f, old);
        }
      } catch (e) {}
      fs.appendFileSync(f, new Date().toLocaleString('zh-CN', { hour12: false }) + ' ' + line + '\n');
    } catch (e) {}
    try {
      const acc = String(name || '');
      const found = (this.col && this.col.accounts || []).find((x) => x.name === acc) || null;
      const s = found || { name: name || '自动拣货', platform: '' };
      this.col.diag(s, '[pick]', line);
    } catch (e) {}
  }

  /** 在窗口里执行脚本（带超时，异常一律当作「看不到页面」返回空串） */
  async evalJs(w, script, timeout) {
    try {
      if (!w || w.isDestroyed()) return '';
      const wc = w.webContents;
      if (!wc) return '';
      const r = await Promise.race([
        wc.executeJavaScript(script, true),
        sleep(timeout || 8000).then(() => null),
      ]);
      return r == null ? '' : String(r);
    } catch (e) { return ''; }
  }

  async waitLoaded(w, ms) {
    try {
      const wc = w && !w.isDestroyed() ? w.webContents : null;
      if (!wc || !wc.isLoading()) return true;
      await new Promise((res) => {
        let done = false;
        const fin = () => { if (done) return; done = true; res(); };
        try { wc.once('did-finish-load', fin); } catch (e) { fin(); return; }
        setTimeout(fin, ms || 15000);
      });
      return true;
    } catch (e) { return false; }
  }

  /** 定时器节拍：由 Collector 每 5 秒调一次 */
  async sweep() {
    if (this.sweeping) return;
    if (!this.enabled) return;
    this.sweeping = true;
    try {
      const now = Date.now();
      let changed = false;
      const due = [];
      for (const it of this.todos) {
        if (it.status !== 'pending') continue;
        if (now - it.at > STALE_MS) {
          it.status = 'stale'; it.doneAt = now; changed = true;
          this.log(it.name, it.no, '过期作废（登记于 ' + Math.round((now - it.at) / 60000) + ' 分钟前）');
          continue;
        }
        if (it.tries >= MAX_TRY) {
          it.status = 'giveup'; it.doneAt = now; changed = true;
          this.log(it.name, it.no, '放弃代点（试了 ' + it.tries + ' 次）');
          continue;
        }
        if (now - it.at < DELAY_MS) continue;
        if (it.busy) continue;
        if (now - (it.lastTryAt || 0) < RETRY_MS) continue;
        due.push(it);
      }
      if (changed) this._saveTodos();

      for (const it of due) {
        const s = (this.col.accounts || []).find((x) => String(x.id) === String(it.acc)) || null;
        if (!s) { it.status = 'gone'; it.doneAt = Date.now(); this._saveTodos(); this.log(it.name, it.no, '店铺已删除，作废'); continue; }
        const w = this.col.ensurePickWin(s);
        if (!w) {
          this._waitLog(it.name, it.acc, it.no, '等页面（拣货窗口没起来，先不动）');
          continue;
        }
        it.busy = true;
        this.runBurst(it, s, w).catch((e) => { it.busy = false; }).finally(() => { it.busy = false; });
      }

      /* 没有待办的店：拣货窗口空闲 10 分钟就收掉，不常驻占内存 */
      try {
        const pend = new Set(this.todos.filter((t) => t.status === 'pending').map((t) => t.acc));
        this.col.closeIdlePickWins(pend, PICK_IDLE_MS);
      } catch (e) {}
    } finally { this.sweeping = false; }
  }

  /** 到点后连发：立刻点一次，之后每 4 秒再点一次，共 BURST_N 次（美团 / 淘宝按平台选脚本） */
  async runBurst(item, s, w) {
    const acc = item.acc, no = item.no;
    const tb = RT.platformKey(s || {}) !== 'meituan';   // 美团走 mt 脚本（含确认框连点），淘宝走 tb 脚本
    const navWait = tb ? NAV_WAIT_MS : MT_NAV_WAIT_MS;
    const verifyWait = tb ? VERIFY_MS : MT_VERIFY_MS;
    try {
      await this.waitLoaded(w, 15000);
      for (let i = 0; i < BURST_N; i++) {
        if (i > 0) await sleep(BURST_GAP_MS);
        const cur = this._find(acc, no);
        if (!cur || cur.status !== 'pending' || cur.tries >= MAX_TRY) break;
        if (!w || w.isDestroyed()) break;

        const raw = await this.evalJs(w, tb ? tbPickJs(no) : mtPickJs(no), 8000);
        const r0 = raw.replace(/"/g, '');
        if (!r0 || r0.includes('nav')) {
          /* 页面切到目标列表（美团「未处理」/ 淘宝「订单处理·待拣货」）还没渲染完：
             不算失败，等列表出来再看一眼 */
          cur.lastTryAt = Date.now() - RETRY_MS + navWait;
          this._saveTodos();
          this._waitLog(cur.name, acc, no, tb
            ? '淘宝切到订单处理/待拣货，' + Math.round(navWait / 1000) + ' 秒后重试'
            : '美团切到未处理列表，' + (navWait / 1000) + ' 秒后重试');
          break;
        }
        if (!r0.includes('clicked')) {
          cur.tries += 1; cur.lastTryAt = Date.now();
          this._saveTodos();
          this.log(cur.name, no, '未点到：' + r0.slice(0, 80));
          continue;
        }
        await sleep(verifyWait);
        const st = (await this.evalJs(w, tb ? tbVerifyJs(no) : mtVerifyJs(no), 8000)).replace(/"/g, '');
        const cur2 = this._find(acc, no);
        if (!cur2 || cur2.status !== 'pending') break;
        if (st.includes('gone') || st.includes('nogbtn')) {
          cur2.status = 'done'; cur2.doneAt = Date.now();
          this._saveTodos();
          this.log(cur2.name, no, '已代点拣货完成（验证：' + st.split('|')[0] + '）');
          this.notifyPick(s, no);
          break;
        }
        cur2.tries += 1; cur2.lastTryAt = Date.now();
        this._saveTodos();
        if (st.includes('still')) this.log(cur2.name, no, '点了但按钮还在，稍后重试');
        else this.log(cur2.name, no, '点了但无法验证：' + (st || '空').slice(0, 60) + '，稍后重试');
      }
    } catch (e) {
      try { this.log(s && s.name, no, '异常：' + String(e && e.message || e).slice(0, 120)); } catch (e2) {}
    }
  }

  /** 点成后给一句看得见的回执（静音系统通知，不占用新单/消息的提醒音） */
  notifyPick(s, no) {
    try {
      const { Notification } = require('electron');
      if (Notification.isSupported()) {
        const tail = String(no || '').slice(-6);
        const pname = RT.platformKey(s || {}) === 'meituan' ? '美团外卖' : '淘宝闪购';
        new Notification({
          title: '已自动拣货 · ' + pname + ' ' + (s && s.name || ''),
          body: '订单 …' + tail + ' 已点「拣货完成」',
          silent: true,
        }).show();
      }
    } catch (e) {}
  }
}

/** 不依赖 Collector 的开关读取（预览模式 / 采集器未启动时设置页也能显示正确状态） */
function enabledOnDisk() {
  const c = readJson(CFG_FILE, null);
  return !(c && c.enabled === false);
}

module.exports = {
  AutoPicker, tbPickJs, tbVerifyJs, mtPickJs, mtVerifyJs, enabledOnDisk,
  DELAY_MS, RETRY_MS, MAX_TRY, BURST_N, BURST_GAP_MS, STALE_MS,
  CFG_FILE, TODO_FILE, LOG_FILE,
};
