# -*- coding: utf-8 -*-
"""从 assets/icon-source.png 生成应用图标（icon.png 256 + icon.ico 多尺寸）。
依赖: Pillow (pip install pillow)
用法: python gen-icons.py
"""
from PIL import Image
from pathlib import Path

base = Path(__file__).parent / "assets"
src = base / "icon-source.png"
im = Image.open(src).convert("RGBA")

# PNG 256（Electron 窗口/托盘用）
im.resize((256, 256), Image.LANCZOS).save(base / "icon.png")

# ICO 多尺寸（Windows 安装包/任务栏/资源管理器用）
sizes = [(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
im.resize((256, 256), Image.LANCZOS).save(base / "icon.ico", format="ICO", sizes=sizes)

print("icon.png(256) / icon.ico(多尺寸) 已生成")
