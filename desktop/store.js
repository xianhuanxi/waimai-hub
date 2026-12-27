'use strict';
/** 账号配置：9 个账号（4 美团 / 4 淘宝闪购 / 1 京东），每账号独立会话分区 */
const fs = require('node:fs');
const { STORES_FILE, PLATFORMS, ensure, platform } = require('./runtime');

/**
 * 会话分区键：沿用旧规则 store_<id>（兼容备份里已登录的会话分区，免重输验证码）。
 * 每个账号一个独立分区；sessionGroup 不为空则同组共用（与网页工作台一致）。
 */
function partitionKey(s) {
  const group = String(s.sessionGroup || '').trim();
  if (!group) return 'store_' + String(s.id || '').replace(/[^a-zA-Z0-9_-]/g, '');
  const crypto = require('node:crypto');
  return 'group_' + crypto.createHash('sha1').update(group).digest('hex').slice(0, 12);
}
function all() {
  try {
    const raw = JSON.parse(fs.readFileSync(STORES_FILE, 'utf8'));
    return Array.isArray(raw) ? raw : [];
  } catch (e) { return []; }
}
function byId(id) { return all().find((s) => s.id === id) || null; }
function urlOf(s, kind) {
  const p = platform(s);
  // history 未单独配置时退回订单页；home/login 同理有各自兜底
  return s[kind + 'Url'] || p[kind + 'Url'] || (kind === 'history' ? (s.orderUrl || p.orderUrl || '') : '');
}
function labelOf(s) {
  return platform(s).label || s.platform || '未知平台';
}
function ensureFile() { ensure(STORES_FILE); }

/** 新增账号：不收密码（登录在页面里人工完成），只存平台/名称/备注，URL 用平台默认 */
function add(input) {
  const platformKey = String((input && input.platform) || '').trim();
  if (!PLATFORMS[platformKey]) return { ok: false, error: '未知平台' };
  const name = String((input && input.name) || '').trim();
  if (!name) return { ok: false, error: '请填写店铺名称' };
  const list = all();
  const id = 's_' + require('node:crypto').randomBytes(5).toString('hex');
  const p = PLATFORMS[platformKey];
  const item = {
    id, name, platform: platformKey,
    loginUrl: p.loginUrl, orderUrl: p.orderUrl, msgUrl: p.msgUrl,
    username: String((input && input.username) || '').trim(),
    note: String((input && input.note) || '').trim(),
    createdAt: new Date().toISOString(),
  };
  list.push(item);
  try { ensure(STORES_FILE); fs.writeFileSync(STORES_FILE, JSON.stringify(list, null, 2), 'utf8'); }
  catch (e) { return { ok: false, error: '保存失败：' + e.message }; }
  return { ok: true, account: item };
}

function remove(id) {
  const list = all().filter((x) => x.id !== id);
  try { fs.writeFileSync(STORES_FILE, JSON.stringify(list, null, 2), 'utf8'); return { ok: true }; }
  catch (e) { return { ok: false, error: e.message }; }
}

/** 编辑模式保存：按传入顺序写回店铺名与排序，其余字段（会话分区/登录备注）原样保留 */
function update(list) {
  const cur = all();
  const byId = new Map(cur.map((x) => [x.id, x]));
  const out = [];
  if (Array.isArray(list)) {
    for (const item of list) {
      const old = byId.get(item && item.id);
      if (!old) continue;
      const name = String((item && item.name) || '').trim();
      out.push({ ...old, name: name || old.name });
    }
  }
  for (const x of cur) if (!out.some((y) => y.id === x.id)) out.push(x);
  try { ensure(STORES_FILE); fs.writeFileSync(STORES_FILE, JSON.stringify(out, null, 2), 'utf8'); return { ok: true }; }
  catch (e) { return { ok: false, error: e.message }; }
}

module.exports = { all, byId, urlOf, labelOf, partitionKey, ensureFile, add, remove, update, PLATFORMS, STORES_FILE };
