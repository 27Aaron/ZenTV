#!/usr/bin/env python3
"""
从 design/zentv-logo.png（黑底上抠出来的 ZenTV 字标，带透明通道）生成应用图标和电视横幅。

在 nix develop .#icons 里跑：
    python3 tools/icons/build.py                     生成 app/src/main/res 下的全部位图
    python3 tools/icons/build.py --preview           另出一张预览 build/icons-preview.png
    python3 tools/icons/build.py --store             另出应用商店要的两张图到 design/store/
    python3 tools/icons/build.py --png               位图存成 PNG 而不是无损 WebP
    python3 tools/icons/build.py --extract 原图.jpg   换图时才用：黑底 JPG → design/zentv-logo.png

尺寸都是官方规格，写在下面的常量里，来由见 AGENTS.md 的「图标和电视横幅」。
"""

import argparse
import math
import pathlib
import shutil
import subprocess
import tempfile

import numpy as np
from PIL import Image, ImageEnhance, ImageFilter

ROOT = pathlib.Path(__file__).resolve().parents[2]
RES = ROOT / "app" / "src" / "main" / "res"
MASTER = ROOT / "design" / "zentv-logo.png"

# (目录名后缀, 1dp 等于几个像素)
DENSITIES = (("mdpi", 1), ("hdpi", 1.5), ("xhdpi", 2), ("xxhdpi", 3), ("xxxhdpi", 4))
SCALE = dict(DENSITIES)

# ---- 自适应图标（Android 8.0 起，手机和电视都用它）----
# 每一层 108dp 见方；系统只露出中间 72dp，形状由桌面决定；再往外各 18dp 留给视差和蒙版动画。
# 中间直径 66dp 的圆是安全区，任何蒙版都裁不到。
ADAPTIVE_DP = 108
VIEWPORT_DP = 72
SAFE_DP = 66
# 字标宽度占露出区域的比例：左右留出宽裕的黑底呼吸边距，
# 四个角稳稳落在 66dp 安全圆里（23.7dp <= 33dp）。
LOGO_IN_VIEWPORT = 0.64
# 放 drawable-nodpi 里的单份高清前景层（等同 xxxhdpi 的 432px）：
# 避免 xhdpi/hdpi 电视和 Android 12+ 160dp 启动图加载低密度位图再放大拉糊。
ADAPTIVE_PX = 432

# ---- 旧版图标（Android 7.1 及以前，以及不走自适应图标的电视桌面）----
LEGACY_DP = 48
# 底板铺满整个 48dp 画布（方圆超椭圆自带圆角），不额外留透明外边，
# 避免在小米电视等电视桌面上比旁边铺满格子的系统图标小一圈。
TILE_DP = 48
# 底板是超椭圆 |x|^n + |y|^n = 1，n=5 就是常见的「方圆」
TILE_CURVE = 5
# 放 mipmap-nodpi 里的单份高清旧版图标：
# 小米电视等 Android 6/7 电视桌面（xhdpi）会把图标放大到 ~180px 渲染，
# 若按传统 96px xhdpi 出图，ZenTV 字高只有 16px，放大必糊；256px 无损 WebP 可保证桌面清晰。
LEGACY_PX = 256

# ---- 电视横幅（android:banner）----
BANNER_DP = (160, 90)
# 官方要求 xhdpi 必须有；再给一份 xxxhdpi，桌面放大显示时不糊，
# 中间的密度由系统从这两张里挑合适的一张缩放。
BANNER_DENSITIES = ("xhdpi", "xxxhdpi")
# ZenTV 字标本身就是应用名，占宽 65%（对齐流媒体横幅留白比，左右各留 28dp 安全边）。
LOGO_IN_BANNER = 0.65

# ---- 应用商店要的图（Play 商店：图标 512×512，电视横幅 1280×720）----
STORE_ICON_PX = 512
STORE_BANNER_PX = (1280, 720)

# 底色：自适应图标的背景层与旧版图标底板，纯黑
BACKGROUND_RGB = (0, 0, 0)
# 电视横幅底板：纯平深曜石底色 + 四周 1px 微高光内框，深色电视桌面卡片边界清晰且保持 VP8L 高效游程压缩
BANNER_BG_RGB = (0x10, 0x12, 0x16)
BANNER_BORDER_RGB = (0x22, 0x25, 0x2C)
BANNER_DARK_CLAMP = 16 / 255.0

# 桌面小图标的清晰度微调（保留原柔和渐变立体字标风格，补偿大幅缩小后的对比度损失）
ICON_SATURATION = 1.15
ICON_BRIGHTNESS = 1.03
ICON_SHARPEN_PERCENT = 70
BANNER_SHARPEN_PERCENT = 45

# 母版去噪：仅对不透明字标内部（alpha >= 0.95，即 >= 242/255）做轻度归一化高斯平滑，保留外缘 alpha 锐度
MASTER_DENOISE_ALPHA = 0.95
MASTER_DENOISE_SIGMA = 1.2
# 抑制 2× Lanczos 降采样在字标外侧产生的微弱正旁瓣振铃（< 4/255），同时保持边缘顺滑抗锯齿
ALPHA_RINGING_FLOOR = 4 / 255.0

# res 下的位图存什么格式，--png 改成 png；有 cwebp 时用近无损 VP8L（4:4:4 无色度抽样，maxΔ <= 1/255）
FORMAT = "webp"
WEBP_NEAR_LOSSLESS = 80

# 抠图：黑底 JPEG 杂点最亮不超过 7，字标本体亮度在 220 以上。
# 在低阈值到高阈值之间做线性软边缘，保留抗锯齿过渡，不留暗边也不生硬。
EXTRACT_LOW = 14.0
EXTRACT_HIGH = 235.0
# 裁切包围盒时用的定位阈值，及一行/一列最少字标像素数（避开偶发杂点）
EXTRACT_THRESHOLD = 110
EXTRACT_MIN_RUN = 8
# 母版里字标的宽度（像素）。覆盖 1280×720 商店横幅（960px）且给 xxxhdpi 横幅留足两倍余量
MASTER_LOGO_PX = 960


def _gaussian_blur_2d(arr, sigma):
    """可分离二维浮点高斯模糊（边缘复制填充），用于母版内部归一化去噪。"""
    radius = max(1, math.ceil(3.0 * sigma))
    xs = np.arange(-radius, radius + 1, dtype=np.float32)
    kernel = np.exp(-0.5 * (xs / sigma) ** 2)
    kernel /= kernel.sum()

    pad_x = np.pad(arr, ((0, 0), (radius, radius)) + ((0, 0),) * (arr.ndim - 2), mode="edge")
    mid = np.zeros_like(arr, dtype=np.float32)
    for idx, weight in enumerate(kernel):
        mid += weight * pad_x[:, idx : idx + arr.shape[1]]

    pad_y = np.pad(mid, ((radius, radius), (0, 0)) + ((0, 0),) * (arr.ndim - 2), mode="edge")
    out = np.zeros_like(arr, dtype=np.float32)
    for idx, weight in enumerate(kernel):
        out += weight * pad_y[idx : idx + arr.shape[0], :]
    return out


def _bleed_rgb(rgb, alpha, threshold=0.05, passes=6):
    """将有效字标边缘色向透明区外扩若干像素，使直通 RGB 锐化时不产生黑边/灰边光晕。"""
    valid = alpha > threshold
    out = rgb.copy()
    height, width = valid.shape
    for _ in range(passes):
        if valid.all():
            break
        acc = np.zeros_like(out)
        count = np.zeros((height, width), dtype=np.float32)
        pad_rgb = np.pad(out, ((1, 1), (1, 1), (0, 0)), mode="edge")
        pad_valid = np.pad(valid.astype(np.float32), ((1, 1), (1, 1)), mode="constant", constant_values=0.0)
        for dy in (0, 1, 2):
            for dx in (0, 1, 2):
                if dy == 1 and dx == 1:
                    continue
                neighbor = pad_valid[dy : dy + height, dx : dx + width]
                acc += pad_rgb[dy : dy + height, dx : dx + width] * neighbor[..., None]
                count += neighbor
        fill = (~valid) & (count > 0.0)
        if not fill.any():
            break
        out[fill] = acc[fill] / count[fill, None]
        valid = valid | fill
    return out


def composite_over(straight_rgb, alpha, background_rgb):
    """将直通 RGB 按 alpha 合成到指定纯色底板上。"""
    bg = np.asarray(background_rgb, np.float32) / 255.0
    return straight_rgb * alpha[..., None] + bg * (1.0 - alpha[..., None])


def load_master_image():
    """加载母版：对 alpha >= 0.95 内部 RGB 做归一化平滑去 JPG 块噪，并抚平笔画倒角轻微半透凹陷。"""
    rgba = np.asarray(Image.open(MASTER).convert("RGBA")).astype(np.float32) / 255.0
    rgb = rgba[..., :3]
    raw_alpha = rgba[..., 3]
    interior = raw_alpha >= MASTER_DENOISE_ALPHA
    if MASTER_DENOISE_SIGMA > 0.0 and interior.any():
        weight = interior.astype(np.float32)
        num = _gaussian_blur_2d(rgb * weight[..., None], MASTER_DENOISE_SIGMA)
        den = _gaussian_blur_2d(weight, MASTER_DENOISE_SIGMA)
        smoothed = np.where(den[..., None] > 1e-6, num / np.maximum(den[..., None], 1e-6), rgb)
        rgb = np.where(interior[..., None], smoothed, rgb)
    alpha = np.clip((raw_alpha - 0.02) / 0.90, 0.0, 1.0)
    out = np.dstack([np.clip(rgb * 255.0, 0, 255), np.clip(alpha * 255.0, 0, 255)]).round().astype(np.uint8)
    return Image.fromarray(out, "RGBA")


def extract(source):
    """黑底 JPG → 带透明通道的母版。黑底上的颜色本身就是「预乘过」的：字标外全是 0。"""
    rgb = np.asarray(Image.open(source).convert("RGB"))
    max_ch = rgb.max(axis=2)
    mask = max_ch > EXTRACT_THRESHOLD
    rows = np.nonzero(mask.sum(axis=1) >= EXTRACT_MIN_RUN)[0]
    cols = np.nonzero(mask.sum(axis=0) >= EXTRACT_MIN_RUN)[0]
    pad = 2
    r0 = max(0, rows.min() - pad)
    r1 = min(rgb.shape[0], rows.max() + 1 + pad)
    c0 = max(0, cols.min() - pad)
    c1 = min(rgb.shape[1], cols.max() + 1 + pad)
    rgb = rgb[r0:r1, c0:c1]
    max_ch = max_ch[r0:r1, c0:c1]
    height, width = max_ch.shape

    soft_alpha = np.clip((max_ch.astype(np.float32) - EXTRACT_LOW) / (EXTRACT_HIGH - EXTRACT_LOW), 0.0, 1.0)
    premul = rgb.astype(np.float32) / 255.0
    premul[soft_alpha <= 0.0] = 0.0

    dst_size = (MASTER_LOGO_PX, round(height * MASTER_LOGO_PX / width))
    color, coverage = place_area(premul, soft_alpha, dst_size, (0.0, 0.0, float(dst_size[0]), float(dst_size[1])))
    straight = unpremultiply(color, coverage)
    out = np.dstack([np.clip(straight, 0, 1) * 255, np.clip(coverage, 0, 1) * 255]).round().astype(np.uint8)
    MASTER.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(out, "RGBA").save(MASTER, optimize=True)
    print(
        f"{MASTER.relative_to(ROOT)}: {out.shape[1]}x{out.shape[0]}，{MASTER.stat().st_size / 1024:.0f} KB，"
        f"字标 {width}x{height} 像素抠自 {source}"
    )


def place_area(premul, alpha, size, rect):
    """精确面积平均重采样，用于从高分辨率原图生成母版。"""
    width, height = size
    src_height, src_width = alpha.shape
    scale_x = (rect[2] - rect[0]) / src_width
    scale_y = (rect[3] - rect[1]) / src_height

    def axis(values, length_src, length_dst, start, scale, axis):
        integral = np.concatenate(
            [
                np.zeros(values.shape[:axis] + (1,) + values.shape[axis + 1 :], np.float64),
                np.cumsum(values, axis=axis, dtype=np.float64),
            ],
            axis=axis,
        )
        edges = np.clip((np.arange(length_dst + 1) - start) / scale, 0, length_src)
        low = np.minimum(np.floor(edges).astype(int), length_src - 1)
        frac = (edges - low).reshape([length_dst + 1 if i == axis else 1 for i in range(values.ndim)])
        at_low = np.take(integral, low, axis=axis)
        sampled = at_low + frac * (np.take(integral, low + 1, axis=axis) - at_low)
        first = [slice(1, None) if i == axis else slice(None) for i in range(values.ndim)]
        last = [slice(0, -1) if i == axis else slice(None) for i in range(values.ndim)]
        return (sampled[tuple(first)] - sampled[tuple(last)]) * scale

    mid = axis(premul, src_width, width, rect[0], scale_x, axis=1)
    color = axis(mid, src_height, height, rect[1], scale_y, axis=0)
    mid = axis(alpha, src_width, width, rect[0], scale_x, axis=1)
    return color, axis(mid, src_height, height, rect[1], scale_y, axis=0)


def render_centered_logo(master, size, logo_width_px, sharpen_percent=0, saturation=1.0, brightness=1.0):
    """
    2× 超采样 + Lanczos 重采样把母版居中放到 size = (宽, 高) 透明画布上。
    先外扩边缘色再对缩放后的直通字标 RGB 做调色与锐化，避免 unpremultiply 产生浅灰光晕。
    返回 (直通 RGB 浮点数组 高×宽×3, alpha 浮点数组 高×宽)。
    """
    width, height = size
    aspect = master.width / master.height
    ss_w, ss_h = width * 2, height * 2
    lw = max(1, round(logo_width_px * 2))
    lh = max(1, round(lw / aspect))
    resized = master.resize((lw, lh), Image.Resampling.LANCZOS)

    canvas = Image.new("RGBA", (ss_w, ss_h), (0, 0, 0, 0))
    x0 = (ss_w - lw) // 2
    y0 = (ss_h - lh) // 2
    canvas.paste(resized, (x0, y0))
    down = canvas.resize((width, height), Image.Resampling.LANCZOS)

    arr = np.asarray(down).astype(np.float32) / 255.0
    rgb = arr[..., :3]
    alpha = arr[..., 3]
    if ALPHA_RINGING_FLOOR > 0.0:
        alpha = np.where(alpha < ALPHA_RINGING_FLOOR, 0.0, (alpha - ALPHA_RINGING_FLOOR) / (1.0 - ALPHA_RINGING_FLOOR))

    bled = _bleed_rgb(rgb, alpha)
    rgb_img = Image.fromarray(np.clip(np.round(bled * 255.0), 0, 255).astype(np.uint8), "RGB")
    if saturation != 1.0:
        rgb_img = ImageEnhance.Color(rgb_img).enhance(saturation)
    if brightness != 1.0:
        rgb_img = ImageEnhance.Brightness(rgb_img).enhance(brightness)
    if sharpen_percent > 0:
        radius = 0.9 if min(width, height) <= 256 else 1.0
        rgb_img = rgb_img.filter(ImageFilter.UnsharpMask(radius=radius, percent=sharpen_percent, threshold=2))

    straight = np.asarray(rgb_img).astype(np.float32) / 255.0
    straight[alpha <= 0.0] = 0.0
    return straight, alpha


def unpremultiply(color, alpha):
    rgb = np.zeros(color.shape, np.float32)
    inside = alpha > 1e-4
    rgb[inside] = np.clip(color[inside] / alpha[inside][:, None], 0, 1)
    return rgb


def res(folder, name):
    """res 下的位图路径，后缀跟着当前格式走。"""
    return RES / folder / f"{name}.{FORMAT}"


def save(path, rgb, alpha=None):
    """
    存 8 位位图，后缀是 .webp 还是 .png 就存哪种，返回 (路径, 字节数)。
    WebP 优先用 cwebp -z 9 -near_lossless 80（保持 VP8L 4:4:4 无色度抽样，maxΔ <= 1/255），
    环境缺少 cwebp 时回退到 Pillow 无损 WebP。
    """
    encoding = path.suffix.lstrip(".")
    data = np.clip(np.round(rgb * 255), 0, 255).astype(np.uint8)
    if alpha is None:
        image = Image.fromarray(data, "RGB")
    else:
        data = np.dstack([data, np.clip(np.round(alpha * 255), 0, 255).astype(np.uint8)])
        image = Image.fromarray(data, "RGBA")
    path.with_suffix(".png" if encoding == "webp" else ".webp").unlink(missing_ok=True)
    path.parent.mkdir(parents=True, exist_ok=True)
    if encoding == "webp":
        cwebp = shutil.which("cwebp")
        if cwebp is not None:
            with tempfile.TemporaryDirectory() as tmp_dir:
                tmp_png = pathlib.Path(tmp_dir) / "input.png"
                image.save(tmp_png, "PNG")
                subprocess.run(
                    [
                        cwebp,
                        "-quiet",
                        "-z",
                        "9",
                        "-near_lossless",
                        str(WEBP_NEAR_LOSSLESS),
                        str(tmp_png),
                        "-o",
                        str(path),
                    ],
                    check=True,
                )
        else:
            image.save(path, "WEBP", lossless=True, quality=100, method=6)
    else:
        image.save(path, optimize=True)
    return path, path.stat().st_size


def squircle(size, extent_px, curve, samples=12):
    """超椭圆的覆盖率：画布 size×size 像素，图形宽高都是 extent_px 像素、居中。curve=2 是圆，越大越方。"""
    t = (np.arange(size * samples) + 0.5) / samples
    unit = np.abs((t - size / 2) / (extent_px / 2)) ** curve
    outside = (unit[:, None] + unit[None, :]) > 1
    return 1 - outside.reshape(size, samples, size, samples).mean(axis=(1, 3))


def banner_canvas(master, size):
    """电视横幅：纯平深曜石底色 #101216 + 四周 1px #22252C 微高光内框 + 居中 ZenTV 字标。返回不透明 RGB。"""
    straight, alpha = render_centered_logo(
        master,
        size,
        LOGO_IN_BANNER * size[0],
        sharpen_percent=BANNER_SHARPEN_PERCENT,
        saturation=1.08,
        brightness=1.02,
    )
    canvas = composite_over(straight, alpha, BANNER_BG_RGB)
    bg = np.asarray(BANNER_BG_RGB, np.float32) / 255.0
    dark_noise = (alpha > 0.0) & (canvas.max(axis=2) < BANNER_DARK_CLAMP)
    canvas[dark_noise] = bg

    border = np.asarray(BANNER_BORDER_RGB, np.float32) / 255.0
    canvas[0, :] = border
    canvas[-1, :] = border
    canvas[:, 0] = border
    canvas[:, -1] = border
    return canvas


def check_safe_zone(aspect):
    """自适应图标：字标外框的四个角离中心最远，必须落在安全区（直径 66dp 的圆）里。"""
    half_width = LOGO_IN_VIEWPORT * VIEWPORT_DP / 2
    reach = math.hypot(half_width, half_width / aspect)
    if reach > SAFE_DP / 2:
        raise SystemExit(f"字标的角离中心 {reach:.1f}dp，超出安全区的 {SAFE_DP / 2}dp：把 LOGO_IN_VIEWPORT 调小")


def remove_legacy_density_duplicates():
    """清理旧的多密度分桶图标文件，防止与 nodpi 同名重复。"""
    for density, _ in DENSITIES:
        for folder, name in (
            (f"drawable-{density}", "ic_launcher_foreground"),
            (f"drawable-{density}", "ic_launcher_monochrome"),
            (f"mipmap-{density}", "ic_launcher"),
        ):
            for ext in ("webp", "png"):
                p = RES / folder / f"{name}.{ext}"
                p.unlink(missing_ok=True)
            d = RES / folder
            if d.is_dir() and not any(d.iterdir()):
                d.rmdir()


def build(master):
    remove_legacy_density_duplicates()
    files = []

    # 自适应图标前景层与单色层：单份 432px VP8L WebP 放 drawable-nodpi
    viewport_px = ADAPTIVE_PX * VIEWPORT_DP / ADAPTIVE_DP
    straight, a = render_centered_logo(
        master,
        (ADAPTIVE_PX, ADAPTIVE_PX),
        LOGO_IN_VIEWPORT * viewport_px,
        sharpen_percent=ICON_SHARPEN_PERCENT,
        saturation=ICON_SATURATION,
        brightness=ICON_BRIGHTNESS,
    )
    mono = np.ones_like(straight)
    mono[a <= 0.0] = 0.0
    files.append(save(res("drawable-nodpi", "ic_launcher_foreground"), straight, a))
    files.append(save(res("drawable-nodpi", "ic_launcher_monochrome"), mono, a))

    # 旧版图标：单份 256px VP8L WebP 放 mipmap-nodpi，避免老电视桌面把低密度小图拉糊
    tile_px = LEGACY_PX * TILE_DP / LEGACY_DP
    straight, a = render_centered_logo(
        master,
        (LEGACY_PX, LEGACY_PX),
        LOGO_IN_VIEWPORT * tile_px,
        sharpen_percent=ICON_SHARPEN_PERCENT,
        saturation=ICON_SATURATION,
        brightness=ICON_BRIGHTNESS,
    )
    color = composite_over(straight, a, BACKGROUND_RGB)
    files.append(save(res("mipmap-nodpi", "ic_launcher"), color, squircle(LEGACY_PX, tile_px, TILE_CURVE)))

    # 电视横幅：保留 xhdpi（官方要求）与 xxxhdpi
    for density in BANNER_DENSITIES:
        scale = SCALE[density]
        size = tuple(round(dp * scale) for dp in BANNER_DP)
        color = banner_canvas(master, size)
        files.append(save(res(f"mipmap-{density}", "tv_banner"), color))

    for path, size in files:
        print(f"  {path.relative_to(ROOT)}  {size / 1024:.1f} KB")
    print(f"共 {len(files)} 张，{sum(size for _, size in files) / 1024:.1f} KB")


def preview(master):
    """build/icons-preview.png：上排旧版图标，中排几种蒙版下的自适应图标和主题图标，下排横幅。"""
    gap = 16

    def row(items):
        height = max(item.shape[0] for item in items) + 2 * gap
        out = np.ones((height, sum(item.shape[1] for item in items) + gap * (len(items) + 1), 4), np.float32)
        x = gap
        for item in items:
            top = (height - item.shape[0]) // 2
            out[top : top + item.shape[0], x : x + item.shape[1]] = item
            x += item.shape[1] + gap
        return out

    def load(path):
        return np.asarray(Image.open(path).convert("RGBA")).astype(np.float32) / 255

    side = 216
    viewport = side * VIEWPORT_DP / ADAPTIVE_DP
    color, a = render_centered_logo(
        master,
        (side, side),
        LOGO_IN_VIEWPORT * viewport,
        sharpen_percent=ICON_SHARPEN_PERCENT,
        saturation=ICON_SATURATION,
        brightness=ICON_BRIGHTNESS,
    )

    def over(background, mask):
        rgb = np.array(background, np.float32) / 255
        return np.dstack([color * a[..., None] + rgb * (1 - a[..., None]), mask])

    shaped = [
        over(BACKGROUND_RGB, squircle(side, viewport, 2)),
        over(BACKGROUND_RGB, squircle(side, viewport, 5)),
        over(BACKGROUND_RGB, squircle(side, viewport, 12)),
    ]
    circle = squircle(side, viewport, 2)
    themed = []
    for ink, paper in (((60, 70, 90), (222, 229, 245)), ((220, 228, 245), (45, 50, 65))):
        ink = np.array(ink, np.float32) / 255
        paper = np.array(paper, np.float32) / 255
        themed.append(np.dstack([paper * (1 - a[..., None]) + ink * a[..., None], circle]))

    rows = [
        row([load(res("mipmap-nodpi", "ic_launcher"))]),
        row(shaped + themed),
        row([load(res(f"mipmap-{density}", "tv_banner")) for density in BANNER_DENSITIES]),
    ]
    width = max(r.shape[1] for r in rows)
    sheet = np.ones((sum(r.shape[0] for r in rows) + gap * (len(rows) - 1), width, 4), np.float32)
    y = 0
    for r in rows:
        sheet[y : y + r.shape[0], : r.shape[1]] = r
        y += r.shape[0] + gap
    out = ROOT / "build" / "icons-preview.png"
    out.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray((sheet * 255).round().astype(np.uint8), "RGBA").save(out)
    print(out)


def store(master):
    """design/store/：Play 商店的图标（512×512，铺满，圆角由商店自己加）和电视横幅（1280×720）。商店只收 PNG。"""
    out = ROOT / "design" / "store"
    side = STORE_ICON_PX
    straight, a = render_centered_logo(
        master,
        (side, side),
        LOGO_IN_VIEWPORT * side,
        sharpen_percent=BANNER_SHARPEN_PERCENT,
        saturation=1.08,
        brightness=1.02,
    )
    color = composite_over(straight, a, BACKGROUND_RGB)
    save(out / "icon-512.png", color, np.ones((side, side), np.float32))

    width, height = STORE_BANNER_PX
    color = banner_canvas(master, (width, height))
    save(out / "tv-banner-1280x720.png", color)
    print(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--extract", metavar="JPG", help="从黑底原图重新抠出 design/zentv-logo.png")
    parser.add_argument("--preview", action="store_true", help="另出一张预览图")
    parser.add_argument("--store", action="store_true", help="另出应用商店要的两张图")
    parser.add_argument("--png", action="store_true", help="位图存成 PNG 而不是无损 WebP")
    args = parser.parse_args()
    global FORMAT
    FORMAT = "png" if args.png else "webp"
    if args.extract:
        extract(args.extract)
    master = load_master_image()
    aspect = master.width / master.height
    check_safe_zone(aspect)
    build(master)
    if args.preview:
        preview(master)
    if args.store:
        store(master)


if __name__ == "__main__":
    main()
