#!/usr/bin/env python3
"""
从 design/tv-logo.png（黑底上抠出来的 TV 字标，带透明通道）生成应用图标和电视横幅。

在 nix develop .#icons 里跑：
    python3 tools/icons/build.py                     生成 app/src/main/res 下的全部位图
    python3 tools/icons/build.py --preview           另出一张预览 build/icons-preview.png
    python3 tools/icons/build.py --store             另出应用商店要的两张图到 design/store/
    python3 tools/icons/build.py --png               位图存成 PNG 而不是 WebP（体积大三倍多，一般用不着）
    python3 tools/icons/build.py --extract 原图.jpg   换图时才用：黑底 JPG → design/tv-logo.png

尺寸都是官方规格，写在下面的常量里，来由见 AGENTS.md 的「图标」一节。
"""

import argparse
import math
import pathlib

import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = pathlib.Path(__file__).resolve().parents[2]
RES = ROOT / "app" / "src" / "main" / "res"
MASTER = ROOT / "design" / "tv-logo.png"

# (目录名后缀, 1dp 等于几个像素)
DENSITIES = (("mdpi", 1), ("hdpi", 1.5), ("xhdpi", 2), ("xxhdpi", 3), ("xxxhdpi", 4))
SCALE = dict(DENSITIES)

# ---- 自适应图标（Android 8.0 起，手机和电视都用它）----
# 每一层 108dp 见方；系统只露出中间 72dp，形状由桌面决定；再往外各 18dp 留给视差和蒙版动画。
# 中间直径 66dp 的圆是安全区，任何蒙版都裁不到。
ADAPTIVE_DP = 108
VIEWPORT_DP = 72
SAFE_DP = 66
# 字标宽度占露出区域的比例，跟原图构图一致。
LOGO_IN_VIEWPORT = 0.605

# ---- 旧版图标（Android 7.1 及以前，没有自适应图标）----
LEGACY_DP = 48
# 底板不铺满 48dp：同期图标的视觉分量是方块 40dp、圆形 44dp，方圆取中间
TILE_DP = 42
# 底板是超椭圆 |x|^n + |y|^n = 1，n=5 就是常见的「方圆」，跟原图的圆角一致
TILE_CURVE = 5

# ---- 电视横幅（android:banner）----
BANNER_DP = (160, 90)
# 官方要求 xhdpi 必须有；再给一份 xxxhdpi，桌面放大显示时不糊，
# 中间的密度由系统从这两张里挑合适的一张缩放。
BANNER_DENSITIES = ("xhdpi", "xxxhdpi")
# 横幅上要写应用名：字标靠左，右侧留出「ZenTV」。官方规范要求横幅能看到应用名。
BANNER_NAME = "ZenTV"
BANNER_LOGO_RATIO = 0.34
BANNER_LOGO_LEFT = 0.08
BANNER_NAME_GAP = 0.05
BANNER_NAME_RIGHT = 0.06
BANNER_NAME_SP = 22
BANNER_NAME_COLOR = (255, 255, 255)
# 只用来画横幅上的应用名；找不到就退回 Pillow 自带字体，不阻塞生成
FONT_CANDIDATES = (
    "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
    "/System/Library/Fonts/Helvetica.ttc",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
)

# ---- 应用商店要的图（Play 商店：图标 512×512，电视横幅 1280×720）----
STORE_ICON_PX = 512
STORE_BANNER_PX = (1280, 720)

# 底色：自适应图标的背景层、旧版图标和横幅的底板，纯黑
BACKGROUND_RGB = (0, 0, 0)

# 品牌红：母版是柔和彩虹色，跟界面严格的黑/红/白/灰不是一套；生成时统一压成这个红
BRAND_RGB = (255, 77, 79)

# res 下的位图存什么格式，--png 改成 png
FORMAT = "webp"

# 抠图：最亮的通道超过这个值算字标。边缘的描边亮度在 220 以上，字标内部每个通道都远高于它，
# 所以这条线只会落在边缘的半透明过渡带中间。
EXTRACT_THRESHOLD = 110
# 一行（一列）里至少要有这么多个字标像素才算数，JPEG 在黑底上蹦出来的孤立杂点不算
EXTRACT_MIN_RUN = 8
# 母版里字标的宽度（像素）。应用里最大的一张（xxxhdpi 横幅）字标才 307 像素宽，母版留一倍余量
MASTER_LOGO_PX = 660


def load_master():
    rgba = np.asarray(Image.open(MASTER).convert("RGBA")).astype(np.float32) / 255
    alpha = rgba[..., 3]
    premul = rgba[..., :3] * alpha[..., None]
    # 颜色统一成品牌红，形状和抗锯齿边全部由 alpha 保留
    return alpha[..., None] * (np.asarray(BRAND_RGB, np.float32) / 255), alpha


def extract(source):
    """黑底 JPG → 带透明通道的母版。黑底上的颜色本身就是「预乘过」的：字标外全是 0。"""
    rgb = np.asarray(Image.open(source).convert("RGB"))
    mask = rgb.max(axis=2) > EXTRACT_THRESHOLD
    rows = np.nonzero(mask.sum(axis=1) >= EXTRACT_MIN_RUN)[0]
    cols = np.nonzero(mask.sum(axis=0) >= EXTRACT_MIN_RUN)[0]
    rgb = rgb[rows.min() : rows.max() + 1, cols.min() : cols.max() + 1]
    mask = mask[rows.min() : rows.max() + 1, cols.min() : cols.max() + 1]
    height, width = mask.shape

    # 缩到母版尺寸。面积平均之后，mask 的平均值就是覆盖率（带抗锯齿的 alpha），
    # 颜色的平均值是「预乘过颜色的平均」，除以覆盖率还原成本来的颜色。
    def shrink(img):
        return np.asarray(
            Image.fromarray(img).resize(
                (MASTER_LOGO_PX, round(height * MASTER_LOGO_PX / width)), Image.BOX
            )
        ).astype(np.float32)

    coverage = shrink(mask.astype(np.uint8) * 255) / 255
    color = shrink(rgb)
    straight = np.zeros(color.shape, np.float32)
    inside = coverage > 1e-3
    straight[inside] = color[inside] / (255 * coverage[inside][:, None])
    out = np.dstack([np.clip(straight, 0, 1) * 255, coverage * 255]).round().astype(np.uint8)
    MASTER.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(out, "RGBA").save(MASTER, optimize=True)
    print(
        f"{MASTER.relative_to(ROOT)}: {out.shape[1]}x{out.shape[0]}，{MASTER.stat().st_size / 1024:.0f} KB，"
        f"字标 {width}x{height} 像素抠自 {source}"
    )


def place(premul, alpha, size, rect):
    """
    把整张母版放进 size = (宽, 高) 的画布，母版的外框落在 rect = (x0, y0, x1, y1)（像素坐标，可以是小数）。
    面积平均重采样，位置是精确的：字标不会被取整挤偏半个像素。
    返回 (预乘颜色 高×宽×3, alpha 高×宽)，画布之外按透明处理。
    """
    width, height = size
    src_height, src_width = alpha.shape
    scale_x = (rect[2] - rect[0]) / src_width
    scale_y = (rect[3] - rect[1]) / src_height

    def axis(values, length_src, length_dst, start, scale, axis):
        """沿 axis 轴做面积平均。累积和 I 在整数处是前 k 个像素的和，中间线性插值。"""
        integral = np.concatenate(
            [np.zeros(values.shape[:axis] + (1,) + values.shape[axis + 1 :], np.float64), np.cumsum(values, axis=axis, dtype=np.float64)],
            axis=axis,
        )
        edges = np.clip((np.arange(length_dst + 1) - start) / scale, 0, length_src)
        low = np.minimum(np.floor(edges).astype(int), length_src - 1)
        frac = (edges - low).reshape([length_dst + 1 if i == axis else 1 for i in range(values.ndim)])
        at_low = np.take(integral, low, axis=axis)
        sampled = at_low + frac * (np.take(integral, low + 1, axis=axis) - at_low)
        # 落在画布外的部分被 clip 掉了，所以这里算出来的已经是「区间内的和」：出了母版范围自然就是 0。
        # 一个目标像素盖住 1/scale 个源像素，和乘 scale 才是平均
        first = [slice(1, None) if i == axis else slice(None) for i in range(values.ndim)]
        last = [slice(0, -1) if i == axis else slice(None) for i in range(values.ndim)]
        return (sampled[tuple(first)] - sampled[tuple(last)]) * scale

    mid = axis(premul, src_width, width, rect[0], scale_x, axis=1)
    color = axis(mid, src_height, height, rect[1], scale_y, axis=0)
    mid = axis(alpha, src_width, width, rect[0], scale_x, axis=1)
    return color, axis(mid, src_height, height, rect[1], scale_y, axis=0)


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
    颜色是 0..1 的浮点；alpha 为 None 存不透明的图。
    res 下的位图默认是有损 WebP（质量 95）：alpha 一个字节不动，颜色放大八倍也看不出差别，
    17 张加起来 33 KB，PNG 要 112 KB。
    """
    encoding = path.suffix.lstrip(".")
    data = np.clip(np.round(rgb * 255), 0, 255).astype(np.uint8)
    if alpha is None:
        image = Image.fromarray(data, "RGB")
    else:
        data = np.dstack([data, np.clip(np.round(alpha * 255), 0, 255).astype(np.uint8)])
        image = Image.fromarray(data, "RGBA")
    # 换过格式的话，另一种格式的旧文件还留着：同名资源放两份，构建会报重复
    path.with_suffix(".png" if encoding == "webp" else ".webp").unlink(missing_ok=True)
    path.parent.mkdir(parents=True, exist_ok=True)
    if encoding == "webp":
        image.save(path, "WEBP", quality=95, method=6, sharp_yuv=True)
    else:
        image.save(path, optimize=True)
    return path, path.stat().st_size


def squircle(size, extent_px, curve, samples=12):
    """超椭圆的覆盖率：画布 size×size 像素，图形宽高都是 extent_px 像素、居中。curve=2 是圆，越大越方。"""
    t = (np.arange(size * samples) + 0.5) / samples
    unit = np.abs((t - size / 2) / (extent_px / 2)) ** curve
    outside = (unit[:, None] + unit[None, :]) > 1
    return 1 - outside.reshape(size, samples, size, samples).mean(axis=(1, 3))


def centered_box(size, logo_width, aspect):
    """字标宽 logo_width 像素、在 size = (宽, 高) 的画布里居中时，母版外框的位置。"""
    logo_height = logo_width / aspect
    width, height = size
    return (
        (width - logo_width) / 2,
        (height - logo_height) / 2,
        (width + logo_width) / 2,
        (height + logo_height) / 2,
    )


def bold_font(size_px):
    """横幅上的应用名用系统自带的粗体无衬线字体；找不到就用 Pillow 内置字体。"""
    for path in FONT_CANDIDATES:
        try:
            return ImageFont.truetype(path, size_px)
        except OSError:
            continue
    return ImageFont.load_default(size=size_px)


def banner_canvas(premul, alpha, size):
    """电视横幅：品牌字标靠左，应用名靠右，黑底。返回不透明 RGB。"""
    aspect = alpha.shape[1] / alpha.shape[0]
    width, height = size
    logo_width = BANNER_LOGO_RATIO * width
    logo_height = logo_width / aspect
    left = BANNER_LOGO_LEFT * width
    top = (height - logo_height) / 2
    color, _ = place(premul, alpha, size, (left, top, left + logo_width, top + logo_height))

    name_x = (BANNER_LOGO_LEFT + BANNER_LOGO_RATIO + BANNER_NAME_GAP) * width
    max_name_width = width - name_x - BANNER_NAME_RIGHT * width
    font_size = max(8, round(BANNER_NAME_SP * width / BANNER_DP[0]))
    font = bold_font(font_size)
    while font_size > 8 and font.getlength(BANNER_NAME) > max_name_width:
        font_size -= 1
        font = bold_font(font_size)

    image = Image.fromarray(np.clip(np.round(color * 255), 0, 255).astype(np.uint8), "RGB")
    draw = ImageDraw.Draw(image)
    bbox = draw.textbbox((0, 0), BANNER_NAME, font=font)
    draw.text(
        (name_x - bbox[0], (height - (bbox[3] - bbox[1])) / 2 - bbox[1]),
        BANNER_NAME,
        font=font,
        fill=BANNER_NAME_COLOR,
    )
    return np.asarray(image).astype(np.float32) / 255


def check_safe_zone(aspect):
    """自适应图标：字标外框的四个角离中心最远，必须落在安全区（直径 66dp 的圆）里。"""
    half_width = LOGO_IN_VIEWPORT * VIEWPORT_DP / 2
    reach = math.hypot(half_width, half_width / aspect)
    if reach > SAFE_DP / 2:
        raise SystemExit(f"字标的角离中心 {reach:.1f}dp，超出安全区的 {SAFE_DP / 2}dp：把 LOGO_IN_VIEWPORT 调小")


def build(premul, alpha):
    aspect = alpha.shape[1] / alpha.shape[0]
    files = []

    for density, scale in DENSITIES:
        # 自适应图标的前景层：108dp 见方的画布，中间只有字标，其余透明
        side = round(ADAPTIVE_DP * scale)
        color, a = place(
            premul, alpha, (side, side), centered_box((side, side), LOGO_IN_VIEWPORT * VIEWPORT_DP * scale, aspect)
        )
        files.append(save(res(f"drawable-{density}", "ic_launcher_foreground"), unpremultiply(color, a), a))
        # 单色层（Android 13 起的主题图标）：系统只取 alpha，颜色自己上，所以给纯白的形状
        files.append(save(res(f"drawable-{density}", "ic_launcher_monochrome"), np.ones_like(color), a))

        # 旧版图标：黑色方圆底板，字标宽度是底板的 60%
        side = round(LEGACY_DP * scale)
        color, _ = place(premul, alpha, (side, side), centered_box((side, side), LOGO_IN_VIEWPORT * TILE_DP * scale, aspect))
        # 底板是纯黑，字标压上去之后，颜色就是字标的预乘色；不透明度是底板的覆盖率
        files.append(save(res(f"mipmap-{density}", "ic_launcher"), color, squircle(side, TILE_DP * scale, TILE_CURVE)))

    for density in BANNER_DENSITIES:
        scale = SCALE[density]
        size = tuple(round(dp * scale) for dp in BANNER_DP)
        color = banner_canvas(premul, alpha, size)
        files.append(save(res(f"mipmap-{density}", "tv_banner"), color))

    for path, size in files:
        print(f"  {path.relative_to(ROOT)}  {size / 1024:.1f} KB")
    print(f"共 {len(files)} 张，{sum(size for _, size in files) / 1024:.1f} KB")


def preview(premul, alpha):
    """build/icons-preview.png：上排旧版图标（各密度原大），中排几种蒙版下的自适应图标和主题图标，下排横幅。"""
    aspect = alpha.shape[1] / alpha.shape[0]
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
    color, a = place(premul, alpha, (side, side), centered_box((side, side), LOGO_IN_VIEWPORT * viewport, aspect))
    color = unpremultiply(color, a)

    def over(background, mask):
        rgb = np.array(background, np.float32) / 255
        return np.dstack([color * a[..., None] + rgb * (1 - a[..., None]), mask])

    shaped = [
        over(BACKGROUND_RGB, squircle(side, viewport, 2)),
        over(BACKGROUND_RGB, squircle(side, viewport, 5)),
        over(BACKGROUND_RGB, squircle(side, viewport, 12)),
    ]
    # 主题图标：单色层染上壁纸取出的颜色，压在浅色、深色两种底上
    circle = squircle(side, viewport, 2)
    themed = []
    for ink, paper in (((60, 70, 90), (222, 229, 245)), ((220, 228, 245), (45, 50, 65))):
        ink = np.array(ink, np.float32) / 255
        paper = np.array(paper, np.float32) / 255
        themed.append(np.dstack([paper * (1 - a[..., None]) + ink * a[..., None], circle]))

    rows = [
        row([load(res(f"mipmap-{density}", "ic_launcher")) for density, _ in DENSITIES]),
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


def store(premul, alpha):
    """design/store/：Play 商店的图标（512×512，铺满，圆角由商店自己加）和电视横幅（1280×720）。商店只收 PNG。"""
    aspect = alpha.shape[1] / alpha.shape[0]
    out = ROOT / "design" / "store"
    # 商店把整个方块圆角之后显示，不像桌面只露出中间 72dp，所以字标的比例按整个方块算
    side = STORE_ICON_PX
    color, a = place(premul, alpha, (side, side), centered_box((side, side), LOGO_IN_VIEWPORT * side, aspect))
    save(out / "icon-512.png", unpremultiply(color, a) * a[..., None], np.ones((side, side), np.float32))

    width, height = STORE_BANNER_PX
    color = banner_canvas(premul, alpha, (width, height))
    save(out / "tv-banner-1280x720.png", color)
    print(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--extract", metavar="JPG", help="从黑底原图重新抠出 design/tv-logo.png")
    parser.add_argument("--preview", action="store_true", help="另出一张预览图")
    parser.add_argument("--store", action="store_true", help="另出应用商店要的两张图")
    parser.add_argument("--png", action="store_true", help="位图存成 PNG 而不是 WebP")
    args = parser.parse_args()
    global FORMAT
    FORMAT = "png" if args.png else "webp"
    if args.extract:
        extract(args.extract)
    premul, alpha = load_master()
    aspect = alpha.shape[1] / alpha.shape[0]
    check_safe_zone(aspect)
    build(premul, alpha)
    if args.preview:
        preview(premul, alpha)
    if args.store:
        store(premul, alpha)


if __name__ == "__main__":
    main()
