'use strict';
/**
 * 外卖管家 · 主进程
 * 单窗口容器 + 托盘常驻 + 只读采集 + 桌面提示 + 点击跳转账号后台。
 * 边界：不用官方 API、不自动点击订单/会话、不自动回复、不改平台状态。
 * 唯一例外：设置里打开的「自动拣货 · 美团 / 淘宝闪购」（autopick.js）会在新单 3 分钟后
 * 代点「拣货完成」—— 只点「未处理 / 待拣货」里订单号完全对得上的那一单，不接受/不拒单。
 */

/* 引导日志：放在最前面、只用绝对路径，确认「打包后的入口到底有没有被执行」。
   打包版是真 GUI 进程，没有控制台，stderr 会被系统丢弃，只能靠写文件定位。
   落点用系统临时目录，避免本机 D:\tmp 这类自定义路径在别人电脑上不存在。 */
const BOOT_LOG = (() => {
  try { return require('node:path').join(require('node:os').tmpdir(), 'waimai-guanjia-boot.log'); }
  catch (e) { return 'waimai-guanjia-boot.log'; }
})();
function boot(tag, extra) {
  try {
    require('node:fs').appendFileSync(BOOT_LOG,
      new Date().toISOString().slice(11, 23) + ' ' + tag + (extra ? ' ' + extra : '') + '\n');
  } catch (e) {}
}
boot('--- entry ---');
try {
  const { app } = require('electron');
  boot('electron ok', 'packaged=' + app.isPackaged + ' ver=' + app.getVersion());
} catch (e) { boot('electron FAIL', String(e && e.message || e)); }
['./runtime', './store', './collector'].forEach((m) => {
  try { require(m); boot('require ok', m); } catch (e) { boot('require FAIL', m + ' :: ' + String(e && e.stack || e).slice(0, 400)); }
});

const { app, BrowserWindow, ipcMain, Tray, Menu, nativeImage, Notification, screen } = require('electron');
const path = require('node:path');
const fs = require('node:fs');

/* 淘宝闪购的消息是嵌在后台首页里的 im.ele.me 跨域 iframe，它靠第三方 cookie 认登录态。
   Chromium 默认拦第三方 cookie → 面板里只会显示「登录异常，请重新登录」，会话列表永远空。
   实测关掉这三项后 IM 正常加载。必须在 ready 之前设置，否则已经初始化的分区不生效。 */
try {
  app.commandLine.appendSwitch('disable-features', [
    'CalculateNativeWinOcclusion',
    'ThirdPartyStoragePartitioning',
    'TrackingProtection3pcd',
    'ThirdPartyCookieDeprecation',
  ].join(','));
  /* 本机调试端口：京东/淘宝闪购的登录态只有本进程的会话有效，
     外部脚本另起一个 Electron 去抓会被平台风控踢回登录页。
     开着这个端口，维护时可以直接连进来看采集窗口真实渲染成什么样。
     只监听 127.0.0.1，不对外网开放。 */
  app.commandLine.appendSwitch('remote-debugging-port', '9222');
  /* 新单提示音：Chromium 默认要求用户手势才允许 AudioContext 出声，
     采集是后台触发的，没有手势。放开自动播放，提示音才真的会响。 */
  app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');
  /* 桌面端不需要省电：窗口最小化到托盘后，Chromium 会把渲染层的定时器压到 1 次/秒甚至冻结，
     提醒卡和语音就会「晚一拍」。手机版靠前台服务顶住，桌面直接关掉节流。
     这两个开关只影响调度频率，不额外开窗口/缓存，内存不涨。 */
  app.commandLine.appendSwitch('disable-background-timer-throttling');
  app.commandLine.appendSwitch('disable-renderer-backgrounding');
  app.commandLine.appendSwitch('disable-backgrounding-occluded-windows');
  boot('flags ok', 'third-party-cookie off + cdp 9222 + autoplay');
} catch (e) { boot('flags FAIL', String(e && e.message || e)); }
const R = require('./runtime');
const S = require('./store');
const { Collector, visibleBounds } = require('./collector');

let win = null;
let tray = null;
let collector = null;
let readOnlyLedger = null;   // 采集器缺席时的只读台账（预览 / 异常兜底）
let railW = 0;               // 渲染层实测的左栏宽度（收到前用 collector 的默认值）
let quitting = false;

/* 启动日志：打包后 GUI 进程没有控制台，出问题时唯一能查的就这个文件 */
function log(...parts) {
  try {
    const left = (v) => (v == null ? '' : (typeof v === 'string' ? v : JSON.stringify(v)));
    const line = new Date().toISOString().slice(11, 23) + ' ' + parts.map(left).join(' ');
    fs.appendFileSync(R.writable('main.log'), line + '\n');
  } catch (e) {}
}
process.on('uncaughtException', (e) => log('[uncaught]', String(e && e.stack || e).slice(0, 900)));
process.on('unhandledRejection', (e) => log('[reject]', String(e && e.stack || e).slice(0, 900)));

function send(channel, payload) {
  if (win && !win.isDestroyed()) win.webContents.send(channel, payload);
}
function setFront(payload) { send('front', payload); }
function frontState() {
  const id = collector && collector.frontId;
  const s = id ? S.byId(id) : null;
  return s ? { id, name: s.name } : null;
}
/* 活着的系统通知必须留引用。
   Electron 的 Notification 一旦被 GC，它身上的 click 回调就再也不会触发——
   表现就是「右下角弹窗点上去没反应」。这里按住不放，用户点掉/超时才释放。 */
const liveNotis = new Set();

/**
 * 点系统弹窗 → 把主窗口叫到最前，并直接打开对应店铺的订单页 / 消息页。
 * opts.accountId 来自采集器（哪家店），opts.kind 是 order / message / refund。
 * 退货提醒落在订单页（那单就在列表里，红点也打在单上）。
 */
function openFromNotification(opts) {
  const acctId = (opts && opts.accountId) || '';
  const raw = String((opts && opts.kind) || '');
  const kind = (raw === 'order' || raw === 'refund') ? 'order'
    : (raw === 'message' || raw === 'msg') ? 'msg' : 'home';
  try {
    activateWindow();
    if (!win) return;
    if (collector && acctId && S.byId(acctId)) {
      const focus = { who: (opts && opts.who) || '' };
      const ok = collector.promote(acctId, visibleBounds(win.getContentSize()), kind, focus);
      setFront(ok ? frontState() : null);
      log('[notify-click]', acctId, kind, ok ? 'ok' : 'fail', 'who=' + (focus.who || '-'));
    } else {
      // 店铺已被删掉 / 老提醒没带店铺：只把窗口叫出来，不停在空白页
      if (collector) collector.demote();
      setFront(null);
      log('[notify-click] no-account', acctId, 'kind=' + kind);
    }
  } catch (e) { log('[notify-click-err]', String(e && e.stack || e).slice(0, 600)); }
}

function notify(title, body, opts) {
  /* 先把提醒推给渲染层：应用内那张卡片是 DOM，一帧就画出来；
     系统通知要过一遍 Windows 通知中心，慢半拍、还可能被「专注助手」吞掉。
     次序不能反 —— 老版本先 show() 再 send()，用户感觉到的就是「弹窗慢半拍」。 */
  try { send('alert', { title, body, kind: (opts && opts.kind) || '', spokenText: (opts && opts.spokenText) || '', accountId: (opts && opts.accountId) || '', at: Date.now() }); } catch (e) {}
  // 每次提醒都留痕：用户说「没响」时，能分清是没触发还是响了但被系统吞掉
  try {
    fs.appendFileSync(R.writable('notify.log'),
      new Date().toISOString().slice(11, 19) + ' ' + title + ' | ' + body +
      ' | ' + ((opts && opts.accountId) || '-') + ':' + ((opts && opts.kind) || '-') + '\n');
  } catch (e) {}
  try {
    if (Notification.isSupported()) {
      const n = new Notification({ title, body, silent: false });
      liveNotis.add(n);
      const drop = () => { try { liveNotis.delete(n); } catch (e) {} };
      n.on('click', () => { drop(); openFromNotification(opts); });
      n.on('close', drop);
      n.on('failed', drop);
      n.show();
      // 保险：万一某些 ROM 不发 close，5 分钟后再释放引用，避免一直占内存
      setTimeout(drop, 5 * 60 * 1000);
    }
  } catch (e) {}
}

function createWindow() {
  const ws = screen.getPrimaryDisplay().workAreaSize;
  win = new BrowserWindow({
    width: Math.min(1440, ws.width - 80),
    height: Math.min(900, ws.height - 80),
    minWidth: 1000, minHeight: 620,
    title: '外卖管家',
    backgroundColor: '#F7F5F1',
    webPreferences: {
      preload: R.asset('preload.js'),
      nodeIntegration: false,
      contextIsolation: true,
      /* 窗口最小化到托盘后，Chromium 会把渲染层的定时器/音频降频甚至冻结，
         结果就是「铃声响了、人声没有」或者干脆一声都没有。
         采集是要 7×24 挂着的，这里必须关掉后台节流。 */
      backgroundThrottling: false,
    },
  });
  // 去掉 Electron 默认的 File/Edit/View/Window 菜单（对看板无用），保留标题栏最小化/最大化/关闭
  try { win.setMenu(null); } catch (e) {}
  const wc = win.webContents;
  wc.on('did-fail-load', (_e, code, desc, url) => log('[did-fail-load]', code, desc, String(url).slice(0, 120)));
  wc.on('render-process-gone', (_e, d) => log('[render-gone]', d));
  wc.on('preload-error', (_e, p, err) => log('[preload-error]', p, String(err && err.message || err)));
  wc.on('console-message', (_e, lvl, msg, line, src) => {
    if (lvl >= 2) log('[renderer]', lvl, String(msg).slice(0, 300), String(src || '').slice(-40) + ':' + line);
  });
  wc.on('did-finish-load', () => log('[did-finish-load] ok visible=', (() => { try { return win.isVisible(); } catch (e) { return '?'; } })()));
  /* 维护用：electron . --page=settings → 直接停在设置页，headless 截图不用点 */
  const pageArg = (process.argv.find((a) => a.startsWith('--page=')) || '').split('=')[1];
  win.loadFile(R.asset('renderer', 'index.html'), pageArg ? { hash: pageArg } : undefined)
    .then(() => log('[load-resolved] visible=', win.isVisible()))
    .catch((e) => log('[load-rejected]', String(e && e.message || e)));
  log('[window-created] visible=', win.isVisible(), 'bounds=', win.getBounds());
  win.on('close', (e) => {
    if (quitting) return;
    e.preventDefault();
    win.hide();
  });
  win.on('closed', () => { win = null; });
  // 窗口缩放后，置前的平台页要跟着调整，避免按钮被裁在窗口外
  win.on('resize', () => { if (collector) collector.resize(win.getContentSize()); });
  win.on('maximize', () => { if (collector) collector.resize(win.getContentSize()); });
  win.on('unmaximize', () => { if (collector) collector.resize(win.getContentSize()); });
}

/**
 * 把主窗口叫到前台。统一走这里：通知点击、托盘、第二次双击快捷方式
 * 都要「还原最小化 → 显示 → 临时置顶抬一下 → 聚焦」，
 * 少了任何一步都会出现「点了没反应 / 窗口藏在别的窗口后面」。
 */
function activateWindow() {
  try {
    if (!win) createWindow();
    if (!win) return;
    if (win.isMinimized()) win.restore();
    if (!win.isVisible()) win.show();
    try { win.setAlwaysOnTop(true); win.setAlwaysOnTop(false); } catch (e) {}
    try { win.focus(); } catch (e) {}
  } catch (e) { log('[activate-err]', String(e && e.message || e)); }
}

function createTray() {
  try {
    let icon = nativeImage.createFromPath(R.asset('assets', 'icon.png'));
    if (icon.isEmpty()) icon = nativeImage.createEmpty();
    tray = new Tray(icon);
    tray.setToolTip('外卖管家 · 后台采集中');
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: '显示主窗口', click: () => activateWindow() },
      { label: '返回看板（收起平台页）', click: () => {
        if (collector) collector.demote();
        setFront(null);
        activateWindow();
      } },
      { label: '退出（停止采集）', click: () => { quitting = true; app.quit(); } },
    ]));
    tray.on('click', () => { if (win && win.isVisible()) win.hide(); else activateWindow(); });
  } catch (e) {}
}

function setupIPC() {
  /* 渲染层的语音链路留痕：用户说「只有滴滴声」时，靠这几行判断
     是没喊、喊了但引擎没出声、还是没挑到中文音色。 */
  ipcMain.on('renderer:log', (_e, s) => log('[renderer-log]', String(s || '').slice(0, 400)));
  /* 左栏实测宽度：界面量多少，平台页就让开多少，杜绝两边常数漂移 */
  ipcMain.on('rail-width', (_e, w) => {
    const n = Math.round(Number(w) || 0);
    if (n < 24 || n > 240) return;
    railW = n;
    const changed = collector ? collector.setRailWidth(n) : false;
    if (changed) log('[rail-width]', n);
  });
  ipcMain.handle('accounts:list', () => ({
    accounts: S.all().map((s) => ({ ...s, platformKey: R.platformKey(s), color: (R.PLATFORMS[R.platformKey(s)] || {}).color || '' })),
    platforms: S.PLATFORMS,
  }));
  /* 采集器没起来时（预览模式 / 采集异常）也不能让看板变成空白：
     台账文件本来就在盘上，直接只读加载一份给界面。只读、不落盘。 */
  ipcMain.handle('ledger:summary', () => {
    if (collector) return collector.ledger.summary();
    try {
      if (!readOnlyLedger) readOnlyLedger = new (require('./ledger').Ledger)();
      return readOnlyLedger.summary();
    } catch (e) { return { orders: [], messages: [] }; }
  });
  ipcMain.handle('ledger:mark', (_e, payload) => {
    if (!collector) return { ok: false };
    const { kind, key, keys } = payload || {};
    const map = kind === 'order' ? collector.ledger.orders : collector.ledger.messages;
    // 支持批量：同一顾客的消息合并卡片，一次把整组标记已处理
    const list = Array.isArray(keys) && keys.length ? keys : (key ? [key] : []);
    let changed = false;
    for (const k of list) {
      if (map.has(k) && !map.get(k).handled) { map.get(k).handled = true; changed = true; }
    }
    if (changed) collector.ledger.save();
    return { ok: changed || list.length > 0 };
  });
  // 红点：点击订单/消息后只清 unread，不改变「已处理」状态
  ipcMain.handle('ledger:read', (_e, payload) => {
    if (!collector) return { ok: false };
    const { kind, key, keys } = payload || {};
    const list = Array.isArray(keys) && keys.length ? keys : (key ? [key] : []);
    return { ok: collector.ledger.markRead(kind, list) };
  });
  ipcMain.handle('ledger:star', (_e, payload) => {
    if (!collector) return { ok: false };
    const { kind, key, on } = payload || {};
    return { ok: collector.ledger.setStar(kind === 'msg' ? 'msg' : 'order', key, !!on) };
  });
  ipcMain.handle('app:info', () => ({ version: app.getVersion() }));
  /* 自动拣货开关：默认开（与手机版一致）；关掉时未执行的待办一并作废 */
  ipcMain.handle('pick:get', () => ({
    enabled: collector && collector.pick ? collector.pick.isEnabled() : require('./autopick').enabledOnDisk(),
  }));
  ipcMain.handle('pick:set', (_e, on) => {
    if (!collector || !collector.pick) return { ok: false };
    try {
      const enabled = collector.pick.setEnabled(!!on);
      return { ok: true, enabled };
    } catch (e) { return { ok: false, error: String(e && e.message || e) }; }
  });
  /* 设置里的「测试弹窗」：不用等真来单，立刻发一条系统提醒，
     让用户自己点一下确认能跳到对应店铺（点不动时也能当场看出来）。 */
  ipcMain.handle('notify:test', (_e, id) => {
    try {
      const list = S.all() || [];
      const s = (id && S.byId(id)) || list[0];
      if (!s) return { ok: false, error: '还没有添加店铺' };
      const p = R.PLATFORMS[R.platformKey(s)] || {};
      notify('新消息 · ' + (p.label || s.platform || '') + ' ' + s.name,
        '（测试）点这条弹窗，应跳到这家店的消息页',
        { kind: 'message', accountId: s.id, who: '', spokenText: '测试弹窗' });
      return { ok: true, name: s.name };
    } catch (e) { return { ok: false, error: String(e && e.message || e) }; }
  });
  ipcMain.handle('demo:inject', () => {
    if (!collector) return { ok: false, n: 0 };
    return { ok: true, n: collector.injectDemo() };
  });
  ipcMain.handle('demo:clear', () => {
    if (!collector) return { ok: false, n: 0 };
    return { ok: true, n: collector.clearDemo() };
  });
  ipcMain.handle('view:promote', (_e, id, kind) => {
    if (!collector || !win) return { ok: false };
    const ok = collector.promote(id, visibleBounds(win.getContentSize()), kind);
    setFront(ok ? frontState() : null);
    return { ok };
  });
  ipcMain.handle('view:home', () => {
    if (!collector || !win) return { ok: false };
    const ok = collector.goHome(visibleBounds(win.getContentSize()));
    return { ok };
  });
  // 顶部快捷键：在首页 / 订单页 / 消息页之间直接切
  ipcMain.handle('view:kind', (_e, kind) => {
    if (!collector || !win) return { ok: false };
    const ok = collector.goKind(kind, visibleBounds(win.getContentSize()));
    return { ok };
  });
  ipcMain.handle('view:demote', () => {
    if (!collector) return { ok: false };
    const ok = collector.demote();
    setFront(null);
    return { ok };
  });
  ipcMain.handle('view:login', (_e, id) => {
    if (!collector || !win) return { ok: false };
    const ok = collector.openLogin(id, visibleBounds(win.getContentSize()));
    setFront(ok ? frontState() : null);
    return { ok };
  });
  ipcMain.handle('view:refresh', () => {
    if (!collector) return { ok: false };
    collector.reloadAccounts();
    return { ok: true };
  });
  // 手动：立即抓取所有账号的近 30 天订单与消息（进度通过 'grab' 事件推给界面）
  ipcMain.handle('grab:7d', async () => {
    if (!collector) return { ok: false, error: '采集器未启动' };
    try { return await collector.grabAll(); }
    catch (e) { return { ok: false, error: String(e && e.message || e) }; }
  });
  /* 设置里的「抓近 7 天数据」：清空台账后重抓（进度复用 grab 事件） */
  ipcMain.handle('grab:refetch', async () => {
    if (!collector) return { ok: false, error: '采集器未启动' };
    try { return await collector.refetchAll(); }
    catch (e) { return { ok: false, error: String(e && e.message || e) }; }
  });
  /* 设置里的「采集诊断」：直接打开日志文件，用户不用去翻 D 盘 */
  ipcMain.handle('app:openlog', () => {
    try {
      const { shell } = require('electron');
      const f = R.writable('collect-diag.log');
      if (fs.existsSync(f)) shell.openPath(f);
      else shell.openPath(R.runtimeRoot());
      return { ok: true };
    } catch (e) { return { ok: false, error: String(e && e.message || e) }; }
  });
  ipcMain.handle('app:openurl', (_e, u) => {
    try {
      const { shell } = require('electron');
      const t = String(u || '');
      if (!/^https?:\/\//i.test(t)) return { ok: false };
      shell.openExternal(t);
      return { ok: true };
    } catch (e) { return { ok: false, error: String(e && e.message || e) }; }
  });
  ipcMain.handle('accounts:add', (_e, input) => {
    const r = S.add(input);
    if (r.ok && collector) collector.reloadAccounts();
    return r;
  });
  ipcMain.handle('accounts:remove', (_e, id) => {
    const r = S.remove(id);
    if (r.ok && collector) { collector.release(id); collector.reloadAccounts(); }
    return r;
  });
  ipcMain.handle('accounts:update', (_e, list) => {
    const r = S.update(list);
    if (r.ok && collector) collector.reloadAccounts();
    return r;
  });
}

/* 会话数据固定到 D 盘：迁移旧登录态后免重输验证码；打包后也不受 asar 只读影响。
   必须在 ready 之前设置——ready 之后再改，已初始化的分区/缓存路径会与新的 userData 不一致，登录态看起来像丢了。 */
try {
  const ud = R.writable('user-data');
  boot('setPath', ud);
  app.setPath('userData', ud);
} catch (e) { boot('setPath FAIL', String(e && e.message || e)); }

/* 单实例锁：必须在 setPath 之后、ready 之前拿——锁的 key 就是 userData 路径。
   以前双击快捷方式会再开一个进程，两个进程各自持有一份台账内存副本、
   又都往同一个 messages.json 写，于是屏幕上出现两个窗口，一个显示「消息 14」、
   另一个显示「消息 20」。现在第二个进程拿不到锁就立即退出，并把第一个进程的
   窗口叫到前台，用户看到的就是「点了一下，原来的窗口浮上来」。
   维护用的 --shot / --grab30d 是短命调试进程，允许绕过锁，免得影响排查。 */
let hasLock = true;
if (!process.argv.some((a) => a === '--shot' || a === '--grab30d' || a === '--grab7d')) {
  try {
    hasLock = app.requestSingleInstanceLock();
  } catch (e) { hasLock = true; boot('singleLock FAIL', String(e && e.message || e)); }
}
if (!hasLock) {
  boot('second-instance quit');
  app.quit();
} else {
  app.on('second-instance', () => {
    log('[second-instance] 已有实例在运行，激活窗口');
    activateWindow();
  });
}

app.whenReady().then(() => {
  if (!hasLock) return;   // 第二实例：进程已在退出，绝不建窗口/起采集
  log('[ready] version=', app.getVersion(), 'packaged=', app.isPackaged, 'argv=', process.argv.slice(1).join(' '));
  boot('whenReady', 'userData=' + app.getPath('userData'));
  try { createWindow(); boot('createWindow ok'); } catch (e) { log('[createWindow-err]', String(e && e.stack || e).slice(0, 900)); boot('createWindow FAIL', String(e && e.message || e)); }
  try { setupIPC(); } catch (e) { log('[ipc-err]', String(e && e.stack || e).slice(0, 600)); }
  try { createTray(); } catch (e) { log('[tray-err]', String(e && e.message || e)); }
  if (process.argv.includes('--no-collect')) {
    log('[no-collect] 预览模式：只开界面，不启动采集');
    boot('no-collect');
  } else try {
    collector = new Collector(win, send, notify);
    if (railW) collector.setRailWidth(railW);   // 界面先起来时已报了左栏宽度，这里补上
    collector.start();
    readOnlyLedger = null;   // 采集器已就位，预览用的只读副本立刻释放，不占一份内存
    log('[collector-started] accounts=', (S.all() || []).length);
    /* 补齐关机/退出期间漏掉的订单和消息：离线超过 1 小时（关机、断网）才跑，
       随手重启一次直接跳过。补抓走历史补录，不响铃、不标红。 */
    setTimeout(async () => {
      try {
        const r = await collector.catchUpIfOffline();
        log('[catch-up]', r && r.ran ? 'offline=' + Math.round((r.gap || 0) / 60000) + 'min' : 'skip',
          r && r.result ? (r.result.ok ? 'ok' : 'fail') : '');
      } catch (e) { log('[catch-up-err]', String(e && e.message || e).slice(0, 300)); }
    }, 5000);
  } catch (e) { log('[collector-err]', String(e && e.stack || e).slice(0, 900)); }
  if (process.argv.includes('--startup') && win) { win.hide(); log('[startup-hidden]'); }

  /* 排查用：electron . --shot 启动后截一张主窗口图就退出（验证界面改动不用手动看屏幕） */
  if (process.argv.includes('--shot')) {
    setTimeout(async () => {
      try {
        const img = await win.webContents.capturePage();
        fs.writeFileSync(R.writable('ui-shot.png'), img.toPNG());
        log('[shot] saved');
      } catch (e) { log('[shot-err]', String(e && e.message || e)); }
      app.exit(0);
    }, 5000);
  }

  /* 排查用：electron . --grab30d 直接跑一次「抓全部账号近30天」然后退出，
     不点界面也能验证抓取链路（结果写 data/grab-result.json）。--grab7d 保留为旧别名。 */
  if (process.argv.includes('--grab30d') || process.argv.includes('--grab7d')) {
    if (win) win.hide();
    setTimeout(async () => {
      try {
        // 先停掉后台轮询，否则它会和这次全量抢同一批采集窗口，grabAll 会直接返回「仍在进行」
        try { collector.pauseTimer(); } catch (e) {}
        await new Promise((r2) => setTimeout(r2, 2000));
        const r = await collector.grabAll();
        fs.writeFileSync(R.writable('grab-result.json'), JSON.stringify(r, null, 1), 'utf8');
        log('[grab30d]', JSON.stringify((r && r.res) || []).slice(0, 800));
      } catch (e) { log('[grab30d-err]', String(e && e.stack || e).slice(0, 600)); }
      setTimeout(() => { try { if (collector) collector.ledger.save(); } catch (e) {} app.exit(0); }, 800);
    }, 2500);
  }
}).catch((e) => log('[whenReady-err]', String(e && e.stack || e).slice(0, 900)));

app.on('before-quit', () => {
  log('[before-quit]');
  quitting = true;
  if (collector) { collector.stop(); collector.ledger.save(); }
});
app.on('window-all-closed', (e) => {
  // 托盘常驻：关窗不退出
  log('[window-all-closed] 保留托盘');
});
