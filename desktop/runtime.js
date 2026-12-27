'use strict';
/** 运行时路径与常量：开发态写项目内，打包态写数据根目录。
 *
 *  数据根目录的挑选顺序（换机器/给别人用时不至于一启动就写不进去）：
 *    1. 环境变量 WB_RUNTIME_ROOT —— 调试时手动指定
 *    2. D:\waimai-workbench —— 本机历史目录，存在就用它，老数据零迁移
 *    3. %LOCALAPPDATA%\WaimaiGuanjia —— 新机器/朋友机器，走标准用户目录
 *  三档都对 D 盘不做硬性假设，也不依赖安装目录可写。 */
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');

const APP_DIR = __dirname;
const LEGACY_BASE = 'D:/waimai-workbench';

function baseRoot() {
  if (process.env.WB_RUNTIME_ROOT) return path.dirname(process.env.WB_RUNTIME_ROOT);
  try { if (fs.existsSync(LEGACY_BASE)) return LEGACY_BASE; } catch (e) { /* 无 D 盘权限也走下面 */ }
  const local = process.env.LOCALAPPDATA || path.join(os.homedir(), 'AppData', 'Local');
  return path.join(local, 'WaimaiGuanjia');
}
const BASE_ROOT = baseRoot();
const PACKAGED_DATA = process.env.WB_RUNTIME_ROOT || path.join(BASE_ROOT, 'hub-data');
const STORES_FILE = path.join(BASE_ROOT, 'data', 'stores.json'); // 账号清单，与采集数据分开存

function isPackaged() {
  try { const { app } = require('electron'); return Boolean(app && app.isPackaged); }
  catch (e) { return false; }
}
function runtimeRoot() {
  if (!isPackaged()) return path.join(APP_DIR, 'data');
  try { fs.mkdirSync(PACKAGED_DATA, { recursive: true }); } catch (e) {}
  return PACKAGED_DATA;
}
function writable(...parts) { return path.join(runtimeRoot(), ...parts); }
function asset(...parts) { return path.join(APP_DIR, ...parts); }
function ensure(p) { try { fs.mkdirSync(path.dirname(p), { recursive: true }); } catch (e) {} }

const PLATFORMS = {
  meituan: {
    key: 'meituan', label: '美团外卖', color: '#FFD100',
    loginUrl: 'https://waimaie.meituan.com/new_fe/login_gw#/login',
    homeUrl: 'https://yiyao.meituan.com/main/frame',
    orderUrl: 'https://yiyao.meituan.com/main/frame#/page/orderbusiness#/order/history',
    historyUrl: 'https://yiyao.meituan.com/main/frame#/page/orderbusiness#/order/history',
    msgUrl: 'https://yiyao.meituan.com/imworkbench/home?appId=4&clientType=130001#/im/page/workbench/reception',
  },
  eleme: {
    key: 'eleme', label: '淘宝闪购', color: '#FF6A00',
    loginUrl: 'https://nr.ele.me/eleme_nr_bfe_retail/eb_common#/pc/homePagePc/',
    homeUrl: 'https://nr.ele.me/eleme_nr_bfe_retail/eb_common#/pc/homePagePc/',
    /* 用户实测：「订单处理」是全屏页、没有返回键；「订单查询」在后台壳里，
       左侧菜单还在。菜单点进去的真实地址就是下面这条。 */
    orderUrl: 'https://nr.ele.me/app/eleme-nr-bfe-newretail/common-next#/pc/orderRecordPc/record',
    historyUrl: 'https://nr.ele.me/app/eleme-nr-bfe-newretail/common-next#/pc/orderRecordPc/record',
    msgUrl: 'https://im.ele.me/eb?userTypeCode=30',
  },
  jd: {
    key: 'jd', label: '京东秒送', color: '#E1251B',
    loginUrl: 'https://store.jddj.com/',
    homeUrl: 'https://store.jddj.com/',
    orderUrl: 'https://store.jddj.com/frame/347/3065',
    historyUrl: 'https://store.jddj.com/frame/347/3065',
    msgUrl: 'https://store.jddj.com/',
  },
};

/** 平台别名：账号清单里可能写中文名（淘宝闪购/京东秒送/美团），统一映射到 key */
const PLATFORM_ALIAS = {
  '淘宝闪购': 'eleme', '\u997f\u4e86\u4e48': 'eleme', '淘宝': 'eleme', 'eleme': 'eleme',
  '美团': 'meituan', '美团外卖': 'meituan', 'meituan': 'meituan',
  '京东秒送': 'jd', '京东': 'jd', 'jd': 'jd', '京东到家': 'jd',
};
function platformKey(s) {
  const raw = s && (s.platformKey || s.platform);
  return PLATFORM_ALIAS[String(raw || '')] || String(raw || '');
}
function platform(s) { return PLATFORMS[platformKey(s)] || {}; }

module.exports = { APP_DIR, PACKAGED_DATA, STORES_FILE, isPackaged, runtimeRoot, writable, asset, ensure, PLATFORMS, PLATFORM_ALIAS, platformKey, platform };
