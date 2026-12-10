#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 Droid-Post 全套图标资源（纯 Pillow 绘制，无外部素材、无 AI 生成）。

设计来源：参考图「极简风格的 HTTP 和 WebSocket 手机图标设计」
  白色圆角方底 + 深蓝气泡轮廓(HTTP 请求) + 青绿箭头/波形(WS 数据流)

产出：
  res/mipmap-*/ic_launcher.png         传统启动器图标（圆角方形）
  res/mipmap-*/ic_launcher_round.png  传统圆形图标
  res/mipmap-*/ic_launcher_foreground.png  自适应图标前景(108dp)
  res/mipmap-anydpi-v26/*.xml          自适应图标定义
  res/values/ic_launcher_background.xml   自适应图标背景色
  res/drawable-*/ic_notification.png 通知栏小图标（纯白 alpha 单色）
  assets/web/index.html               内嵌 data URI favicon（幂等写入）

用法：python tools/generate_icons.py
重复执行安全：所有输出覆盖写，favicon 注入幂等。
"""
from __future__ import annotations

import base64
import io
import re
import xml.etree.ElementTree as ET
from pathlib import Path

from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
WEB = ROOT / "app/src/main/assets/web" / "index.html"

# ---- 设计常量（逻辑画布 1080x1080）------------------------------------
S = 1080.0
NAVY = (11, 44, 94, 255)      # #0B2C5E 深蓝：气泡轮廓、圆点
TEAL = (22, 201, 164, 255)    # #16C9A4 青绿：箭头、波形
CARD = (252, 252, 248, 255)   # #FCFCF8 近白卡片底
SS = 4                        # 超采样倍数（抗锯齿）

# motif 包围盒中心，用于居中缩放
MOTIF_CX, MOTIF_CY = 541.0, 562.0

DENSITIES = {
    "mdpi": 1.0,
    "hdpi": 1.5,
    "xhdpi": 2.0,
    "xxhdpi": 3.0,
    "xxxhdpi": 4.0,
}


def _canvas(size: int) -> tuple[Image.Image, ImageDraw.ImageDraw, float]:
    """size = 输出边长(px)，返回 4 倍超采样画布与逻辑坐标缩放系数。"""
    w = int(size * SS)
    img = Image.new("RGBA", (w, w), (0, 0, 0, 0))
    return img, ImageDraw.Draw(img), w / S


def draw_motif(d: ImageDraw.ImageDraw, k: float, *, sc: float = 1.0,
               ox: float = 0.0, oy: float = 0.0) -> None:
    """绘制 HTTP/WS 主体图案。坐标均为 1080 逻辑单位。"""
    clear = (0, 0, 0, 0)

    def X(v: float) -> int:
        return int(round((ox + v * sc) * k))

    def box(b) -> list[int]:
        return [X(b[0]), X(b[1]), X(b[2]), X(b[3])]

    def pts(seq) -> list[tuple[int, int]]:
        return [(X(a), X(b)) for a, b in seq]

    def circle(px: float, py: float, radius: float, fill) -> None:
        r = radius * sc * k
        cx, cy = X(px), X(py)
        d.ellipse([int(cx - r), int(cy - r), int(cx + r), int(cy + r)], fill=fill)

    lw = 36
    w = max(1, int(round(lw * sc * k)))

    # 1) 气泡轮廓：圆角矩形描边
    d.rounded_rectangle(box([220, 395, 625, 680]),
                         radius=int(70 * sc * k), outline=NAVY, width=w)
    # 2) 右侧中部开口 → 形成 C 形，波形由此穿出
    d.rectangle(box([600, 478, 680, 602]), fill=clear)
    # 3) 左下气泡尾巴（带圆润尖端）
    tail = [(300, 638), (300, 728), (408, 672)]
    d.polygon(pts(tail), fill=NAVY)
    circle(tail[1][0], tail[1][1], 18, NAVY)
    # 4) 青绿箭头（水平线 + V 形箭头）
    d.line(pts([(300, 540), (415, 540)]), fill=TEAL, width=w)
    d.line(pts([(358, 478), (428, 540), (358, 602)]), fill=TEAL,
           width=w, joint="curve")
    for px, py in [(300, 540), (415, 540), (358, 478), (358, 602)]:
        circle(px, py, lw / 2, TEAL)
    # 5) 两个深蓝圆点（HTTP → WS 的连接节点）
    circle(505, 540, 23, NAVY)
    circle(575, 540, 22, NAVY)
    # 6) 青绿脉冲波形
    wave = [(610, 540), (658, 540), (686, 468), (720, 612),
            (762, 505), (790, 540), (862, 540)]
    d.line(pts(wave), fill=TEAL, width=w, joint="curve")
    circle(wave[0][0], wave[0][1], lw / 2, TEAL)
    circle(wave[-1][0], wave[-1][1], lw / 2, TEAL)


def draw_notification_icon(d: ImageDraw.ImageDraw, k: float) -> None:
    """状态栏小图标：纯白 alpha 实心气泡 + 挖空箭头。

    Android 只取 alpha 通道，彩色像素会被渲染成白块；24dp 下必须极简，
    因此用「一个实心剪影 + 一个镂空箭头」，而不是缩略完整图案。
    """
    white = (255, 255, 255, 255)
    clear = (0, 0, 0, 0)

    def X(v: float) -> int:
        return int(round(v * k))

    def box(b) -> list[int]:
        return [X(b[0]), X(b[1]), X(b[2]), X(b[3])]

    def pts(seq) -> list[tuple[int, int]]:
        return [(X(a), X(b)) for a, b in seq]

    def circle(px: float, py: float, radius: float, fill) -> None:
        r = radius * k
        cx, cy = X(px), X(py)
        d.ellipse([int(cx - r), int(cy - r), int(cx + r), int(cy + r)], fill=fill)

    # 实心气泡（约占画布 54%）+ 左下尾巴
    d.rounded_rectangle(box([150, 330, 730, 700]),
                         radius=int(120 * k), fill=white)
    tail = [(235, 655), (235, 775), (400, 700)]
    d.polygon(pts(tail), fill=white)
    circle(tail[1][0], tail[1][1], 22, white)

    # 镂空箭头：气泡内部留出明显的深色负形
    lw = 88
    w = max(1, int(round(lw * k)))
    d.line(pts([(285, 515), (475, 515)]), fill=clear, width=w)
    d.line(pts([(415, 450), (505, 515), (415, 580)]), fill=clear,
           width=w, joint="curve")
    for px, py in [(285, 515), (475, 515), (415, 450), (415, 580)]:
        circle(px, py, lw / 2, clear)


def centered(sc: float) -> tuple[float, float]:
    """让缩放后的 motif 中心落在 (540, 540)。"""
    return 540.0 - MOTIF_CX * sc, 540.0 - MOTIF_CY * sc


def render(variant: str, size: int) -> Image.Image:
    img, d, k = _canvas(size)

    if variant == "square":
        d.rounded_rectangle([0, 0, img.width, img.height],
                            radius=int(230 * k), fill=CARD)
        draw_motif(d, k)
    elif variant == "round":
        d.ellipse([0, 0, img.width, img.height], fill=CARD)
        ox, oy = centered(0.80)
        draw_motif(d, k, sc=0.80, ox=ox, oy=oy)
    elif variant == "foreground":
        # 透明底；内容宽度收敛在自适应图标 66dp 安全圆内（约画布 56%）
        sc = 0.56 * S / 645.0
        ox, oy = centered(sc)
        draw_motif(d, k, sc=sc, ox=ox, oy=oy)
    elif variant == "notification":
        # 纯白 alpha 单色剪影；Android 只取 alpha，彩色会被渲染成白块
        draw_notification_icon(d, k)
    else:
        raise ValueError(variant)

    return img.resize((size, size), Image.LANCZOS)


def save_png(variant: str, size: int, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    render(variant, size).save(path, format="PNG", optimize=True)


ADAPTIVE_XML = '''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background"/>
    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>
</adaptive-icon>
'''

COLOR_XML = '''<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="ic_launcher_background">#FCFCF8</color>
</resources>
'''


def inject_favicon(b64: str) -> bool:
    """把 96px 图标作为 data URI 写进 index.html <head>，幂等。"""
    src = WEB.read_text(encoding="utf-8")
    tag = ('<link rel="icon" type="image/png" '
           'href="data:image/png;base64,' + b64 + '">')
    if re.search(r'<link[^>]*rel="icon"', src):
        out = re.sub(r'<link[^>]*rel="icon"[^>]*>', lambda _: tag, src, count=1)
    else:
        out = src.replace("<head>", "<head>\n" + tag, 1)
    if out != src:
        WEB.write_text(out, encoding="utf-8")
    return out != src


def main() -> None:
    made: list[Path] = []

    # 1) 传统启动器图标 / 圆图标（48dp）
    for density, mult in DENSITIES.items():
        n = int(48 * mult)
        for variant, name in (("square", "ic_launcher.png"),
                              ("round", "ic_launcher_round.png")):
            p = RES / f"mipmap-{density}" / name
            save_png(variant, n, p)
            made.append(p)

    # 2) 自适应图标前景（108dp，各密度）
    for density, mult in DENSITIES.items():
        n = int(108 * mult)
        p = RES / f"mipmap-{density}" / "ic_launcher_foreground.png"
        save_png("foreground", n, p)
        made.append(p)

    # 3) 通知栏小图标（24dp，纯白 alpha）
    for density, mult in DENSITIES.items():
        n = int(24 * mult)
        p = RES / f"drawable-{density}" / "ic_notification.png"
        save_png("notification", n, p)
        made.append(p)

    # 4) 自适应图标 XML + 背景色
    anydpi = RES / "mipmap-anydpi-v26"
    anydpi.mkdir(parents=True, exist_ok=True)
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        p = anydpi / name
        p.write_text(ADAPTIVE_XML, encoding="utf-8")
        ET.fromstring(p.read_text(encoding="utf-8"))
        made.append(p)
    p = RES / "values" / "ic_launcher_background.xml"
    p.write_text(COLOR_XML, encoding="utf-8")
    ET.fromstring(p.read_text(encoding="utf-8"))
    made.append(p)

    # 5) 网页 favicon（内嵌 data URI，零 Kotlin 改动）
    buf = io.BytesIO()
    render("square", 96).save(buf, format="PNG", optimize=True)
    changed = inject_favicon(base64.b64encode(buf.getvalue()).decode("ascii"))

    print(f"生成 PNG：{sum(1 for p in made if p.suffix == '.png')} 张")
    print(f"生成 XML：{sum(1 for p in made if p.suffix == '.xml')} 个")
    print(f"favicon 注入：{'已更新' if changed else '已是最新（幂等）'}")
    for d in DENSITIES:
        print(f"  {d:8s} launcher={int(48*DENSITIES[d]):3d}px  "
              f"foreground={int(108*DENSITIES[d]):3d}px  "
              f"notification={int(24*DENSITIES[d]):2d}px")


if __name__ == "__main__":
    main()
