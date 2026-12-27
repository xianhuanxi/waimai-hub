'use strict';
/**
 * 图标生成脚本（已停用旧逻辑）。
 *
 * 旧版本这段脚本用纯 Node 画一个玫瑰粉房子，会把 assets/icon.png / icon.ico
 * 覆盖成旧图标 —— 换成三平台外卖盒图标后必须停掉它，否则执行 npm run icon
 * 会把新图标冲掉。
 *
 * 现在图标来自 assets/icon-source.png（1024x1024 原图），
 * icon.png(256) 和 icon.ico(多尺寸) 由构建时离线生成后提交在 assets 下。
 * 需要重新生成图标时，运行项目里的 gen-icons.py（依赖 Pillow）。
 */
console.log('图标已由 assets/icon-source.png 生成并固定；本脚本不再覆盖（避免冲掉新图标）。');
