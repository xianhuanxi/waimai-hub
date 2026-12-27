'use strict';
/**
 * 网络接口采集：给采集页挂 CDP 的 Network 域，把平台自己发的 XHR/Fetch 响应留在内存里。
 *
 * 为什么这么做（这是 v2.5 的根本改动）：
 * 平台的订单列表 / 会话列表都是接口返回的 JSON，DOM 只是渲染结果。
 * 依赖 DOM 会踩三个坑：虚拟列表只渲染可见行、跨域 iframe 文字拼不全、「近7日」按钮根本不存在。
 * 而接口响应里有全量、结构化、带全部字段的数据 —— 只要页面自己发过请求，我们就能读到。
 *
 * 边界：只读响应，不改请求、不重放、不伪造签名；页面发什么我们就读什么。
 */
const MAX_KEEP = 60;          // 每个页面最多留 60 条响应
const MAX_BODY = 3 * 1024 * 1024;
const MAX_WS = 120;           // 每个页面最多留 120 帧 WebSocket 数据
/* 平台的新单/新消息若走 WebSocket 推送，HTTP 缓存里永远读不到 —— 这里把帧也留一份。
   只留文本帧，二进制帧（protobuf/压缩）先丢掉，避免占内存又解析不了。 */

/** 白名单：只留业务接口，静态资源/埋点直接丢弃（否则内存会被打爆） */
const KEEP_RE = /(order\/list\/page|order\/list\/interval|chatlist|history\/chat|msgsync|message\/list|conversation|order\/detail)/i;

const net = {
  attach(wc) {
    if (!wc || wc.isDestroyed() || wc.__wbNetOn) return false;
    try { wc.debugger.attach('1.3'); } catch (e) { return false; }
    wc.__wbNetOn = true;
    wc.__wbNet = wc.__wbNet || [];
    try {
      wc.debugger.sendCommand('Network.enable', {
        maxTotalBufferSize: 96 * 1024 * 1024,
        maxResourceBufferSize: 24 * 1024 * 1024,
        maxPostDataSize: 128 * 1024,
      }).catch(() => {});
    } catch (e) {}
    const pend = new Map();
    const wsUrl = new Map();
    wc.debugger.on('message', async (_e, method, params) => {
      try {
        if (method === 'Network.webSocketCreated') {
          wsUrl.set(params.requestId, String(params.url || ''));
          return;
        }
        if (method === 'Network.webSocketFrameReceived') {
          const r = params.response || {};
          if (Number(r.opcode) === 1 && r.payloadData) {
            const data = String(r.payloadData);
            if (data.length <= 200000) {
              if (!wc.__wbWs) wc.__wbWs = [];
              wc.__wbWs.push({ url: wsUrl.get(params.requestId) || '', at: Date.now(), data });
              if (wc.__wbWs.length > MAX_WS) wc.__wbWs.splice(0, wc.__wbWs.length - MAX_WS);
            }
          }
          return;
        }
        if (method === 'Network.requestWillBeSent') {
          const u = String(params.request && params.request.url || '');
          if (!KEEP_RE.test(u)) return;
          if (!/XHR|Fetch|Other/i.test(String(params.type || ''))) return;
          pend.set(params.requestId, { url: u, method: params.request.method, post: (params.request.postData || '').slice(0, 2000), at: Date.now() });
        } else if (method === 'Network.loadingFinished' && pend.has(params.requestId)) {
          const p = pend.get(params.requestId);
          pend.delete(params.requestId);
          let body = '';
          try {
            const b = await wc.debugger.sendCommand('Network.getResponseBody', { requestId: params.requestId });
            body = b.base64Encoded ? Buffer.from(b.body, 'base64').toString('utf8') : String(b.body || '');
          } catch (e) { return; }
          if (!body || body.length > MAX_BODY) return;
          if (!wc.__wbNet) wc.__wbNet = [];
          wc.__wbNet.push({ url: p.url, method: p.method, post: p.post, body, at: p.at });
          if (wc.__wbNet.length > MAX_KEEP) wc.__wbNet.splice(0, wc.__wbNet.length - MAX_KEEP);
        }
      } catch (e) {}
    });
    return true;
  },

  detach(wc) {
    try { if (wc && !wc.isDestroyed() && wc.__wbNetOn) wc.debugger.detach(); } catch (e) {}
    try { if (wc) wc.__wbNetOn = false; } catch (e) {}
  },

  /** 取最近一次命中 match（字符串或正则）且不早于 since 的响应，返回解析后的 JSON */
  latest(wc, match, since) {
    if (!wc || wc.isDestroyed() || !Array.isArray(wc.__wbNet)) return null;
    const re = match instanceof RegExp ? match : new RegExp(String(match));
    for (let i = wc.__wbNet.length - 1; i >= 0; i--) {
      const it = wc.__wbNet[i];
      if (since && it.at < since) break;
      if (!re.test(it.url)) continue;
      try { return { ...it, json: JSON.parse(it.body) }; } catch (e) { continue; }
    }
    return null;
  },

  /** 取所有命中项（用于消息多页/多次轮询合并） */
  all(wc, match, since) {
    if (!wc || wc.isDestroyed() || !Array.isArray(wc.__wbNet)) return [];
    const re = match instanceof RegExp ? match : new RegExp(String(match));
    return wc.__wbNet.filter((it) => re.test(it.url) && (!since || it.at >= since));
  },

  /** 取某段时间内的 WebSocket 文本帧（新单/新消息推送常走这条路） */
  wsFrames(wc, since) {
    if (!wc || wc.isDestroyed() || !Array.isArray(wc.__wbWs)) return [];
    return wc.__wbWs.filter((it) => !since || it.at >= since);
  },

  clear(wc) { try { if (wc) wc.__wbNet = []; wc.__wbWs = []; } catch (e) {} },
};

module.exports = net;
