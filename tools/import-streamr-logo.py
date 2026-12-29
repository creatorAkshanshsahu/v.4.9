#!/usr/bin/env python3
"""
Generate all STREAMR brand assets (crest, marks, adaptive icon foreground,
full horizontal lockup, launcher icon, and Android TV Leanback banner) from
the uploaded 3D cyan-blue -> royal-blue -> violet ribbon Streamr logo PNG.

Usage:
    python tools/import-streamr-logo.py [path/to/source.png]
"""
import math
import os
import sys
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter, ImageFont

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SRC = Path(
    r"C:/Users/AKSHANSH/.gemini/antigravity/brain/d3b38e96-a1a3-41af-8666-1c281ed21c63/.user_uploaded/media_1798569640280_3357d6f9.png"
)

DRAWABLE_NODPI = REPO_ROOT / "app" / "src" / "main" / "res" / "drawable-nodpi"
MIPMAP_XXXHDPI = REPO_ROOT / "app" / "src" / "main" / "res" / "mipmap-xxxhdpi"

OBSIDIAN = (6, 8, 14, 255)      # #06080E
CYAN = (0, 229, 255)            # #00E5FF
BLUE = (59, 130, 246)           # #3B82F6
VIOLET = (139, 92, 246)         # #8B5CF6
MAGENTA = (217, 70, 239)        # #D946EF


def find_crest_split_x(im: Image.Image) -> int:
    """Find the quiet vertical column gap between the colored 'S' crest and the white wordmark."""
    w, h = im.size
    px = im.split()[3].load()
    # Scan columns 15%..45% of width for the lowest max-alpha column after the crest starts.
    start_x = int(w * 0.15)
    end_x = int(w * 0.45)
    best_x = int(w * 0.28)
    min_alpha = 256
    seen_crest = False
    for x in range(start_x, end_x):
        col_max = 0
        for y in range(0, h, 2):
            a = px[x, y]
            if a > col_max:
                col_max = a
        if col_max > 120:
            seen_crest = True
        elif seen_crest and col_max < min_alpha:
            min_alpha = col_max
            best_x = x
            if col_max <= 4:
                break
    return best_x


def fit_centered(src: Image.Image, canvas_size: tuple[int, int], fill_ratio: float) -> Image.Image:
    """Resize src preserving aspect ratio to fill fill_ratio of canvas, centered on transparent ground."""
    cw, ch = canvas_size
    sw, sh = src.size
    scale = min((cw * fill_ratio) / sw, (ch * fill_ratio) / sh)
    nw = max(1, int(round(sw * scale)))
    nh = max(1, int(round(sh * scale)))
    resized = src.resize((nw, nh), Image.Resampling.LANCZOS)
    out = Image.new("RGBA", (cw, ch), (0, 0, 0, 0))
    out.alpha_composite(resized, ((cw - nw) // 2, (ch - nh) // 2))
    return out


def make_radial_glow(size: tuple[int, int], center: tuple[float, float], radius: float, rgb: tuple[int, int, int], max_alpha: int) -> Image.Image:
    w, h = size
    layer = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    cx, cy = center
    steps = 28
    for i in range(steps, 0, -1):
        t = i / steps
        r = radius * t
        a = int(max_alpha * ((1.0 - t) ** 1.85))
        if a <= 0:
            continue
        draw.ellipse((cx - r, cy - r, cx + r, cy + r), fill=(rgb[0], rgb[1], rgb[2], a))
    return layer.filter(ImageFilter.GaussianBlur(radius=max(2, radius * 0.14)))


def load_font(size: int, bold: bool = True) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    candidates = [
        REPO_ROOT / "app" / "src" / "main" / "res" / "font" / ("sora_bold.ttf" if bold else "sora_semibold.ttf"),
        Path(r"C:\Windows\Fonts\segoeuib.ttf" if bold else r"C:\Windows\Fonts\segoeui.ttf"),
        Path(r"C:\Windows\Fonts\arialbd.ttf" if bold else r"C:\Windows\Fonts\arial.ttf"),
    ]
    for path in candidates:
        if path.exists():
            try:
                return ImageFont.truetype(str(path), size)
            except OSError:
                pass
    return ImageFont.load_default()


def build_launcher_icon(crest: Image.Image, size: int = 192) -> Image.Image:
    bg = Image.new("RGBA", (size, size), OBSIDIAN)
    # Soft ambient cyan top-left & violet bottom-right glow behind the 3D ribbon crest.
    bg.alpha_composite(make_radial_glow((size, size), (size * 0.34, size * 0.30), size * 0.62, CYAN, 72))
    bg.alpha_composite(make_radial_glow((size, size), (size * 0.68, size * 0.72), size * 0.64, VIOLET, 80))
    # Subtle glass rounded-rect rim mask.
    fg = fit_centered(crest, (size, size), 0.72)
    bg.alpha_composite(fg)
    return bg


def build_tv_banner(lockup: Image.Image, width: int = 960, height: int = 540) -> Image.Image:
    canvas = Image.new("RGBA", (width, height), OBSIDIAN)

    # Diagonal obsidian slate gradient tint.
    grad = Image.new("RGBA", (width, height), (0, 0, 0, 0))
    gd = ImageDraw.Draw(grad)
    for y in range(height):
        t = y / max(1, height - 1)
        r = int(6 + t * 8)
        g = int(8 + t * 11)
        b = int(14 + t * 18)
        gd.line((0, y, width, y), fill=(r, g, b, 255))
    canvas.alpha_composite(grad)

    # Ambient cyan + royal blue + violet glows.
    canvas.alpha_composite(make_radial_glow((width, height), (width * 0.24, height * 0.38), height * 0.78, CYAN, 64))
    canvas.alpha_composite(make_radial_glow((width, height), (width * 0.50, height * 0.46), height * 0.68, BLUE, 44))
    canvas.alpha_composite(make_radial_glow((width, height), (width * 0.78, height * 0.64), height * 0.80, VIOLET, 62))

    # Keep banner edges 100% opaque obsidian slate so Leanback focus masks never show a light fringe.
    draw = ImageDraw.Draw(canvas)

    # Center the full Streamr lockup slightly above midline.
    target_w = int(width * 0.68)
    scale = target_w / lockup.width
    lw = target_w
    lh = int(round(lockup.height * scale))
    if lh > int(height * 0.54):
        scale = (height * 0.54) / lockup.height
        lh = int(height * 0.54)
        lw = int(round(lockup.width * scale))
    resized_lockup = lockup.resize((lw, lh), Image.Resampling.LANCZOS)
    lx = (width - lw) // 2
    ly = int(height * 0.44) - lh // 2
    canvas.alpha_composite(resized_lockup, (lx, ly))

    # Gradient hairline rule under lockup.
    rule_y = ly + lh + 26
    rule_w = int(width * 0.34)
    rx0 = (width - rule_w) // 2
    for x in range(rule_w):
        t = x / max(1, rule_w - 1)
        fade = math.sin(math.pi * t) ** 1.3
        if t < 0.5:
            u = t * 2.0
            cr = int(CYAN[0] + (BLUE[0] - CYAN[0]) * u)
            cg = int(CYAN[1] + (BLUE[1] - CYAN[1]) * u)
            cb = int(CYAN[2] + (BLUE[2] - CYAN[2]) * u)
        else:
            u = (t - 0.5) * 2.0
            cr = int(BLUE[0] + (VIOLET[0] - BLUE[0]) * u)
            cg = int(BLUE[1] + (VIOLET[1] - BLUE[1]) * u)
            cb = int(BLUE[2] + (VIOLET[2] - BLUE[2]) * u)
        draw.line((rx0 + x, rule_y, rx0 + x, rule_y + 1), fill=(cr, cg, cb, int(210 * fade)))

    # Creator credit: "BY AKSHANSH SAHU"
    credit = "BY AKSHANSH SAHU"
    font = load_font(22, bold=True)
    spacing = 8
    char_widths = [draw.textbbox((0, 0), ch, font=font)[2] for ch in credit]
    total_w = sum(char_widths) + spacing * (len(credit) - 1)
    tx = (width - total_w) // 2
    ty = rule_y + 18
    for ch, cw in zip(credit, char_widths):
        draw.text((tx, ty), ch, font=font, fill=(148, 210, 255, 225))
        tx += cw + spacing

    return canvas


def main() -> None:
    src_path = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_SRC
    if not src_path.exists():
        raise FileNotFoundError(f"Source logo PNG not found: {src_path}")

    DRAWABLE_NODPI.mkdir(parents=True, exist_ok=True)
    MIPMAP_XXXHDPI.mkdir(parents=True, exist_ok=True)

    raw = Image.open(src_path).convert("RGBA")
    full_bbox = raw.getbbox()
    if not full_bbox:
        raise ValueError("Source PNG is completely transparent")

    split_x = find_crest_split_x(raw)
    crest_raw = raw.crop((0, 0, split_x, raw.height))
    crest_bbox = crest_raw.getbbox()
    if not crest_bbox:
        raise ValueError("Could not detect crest bounding box")
    crest = crest_raw.crop(crest_bbox)
    lockup = raw.crop(full_bbox)

    print(f"Source: {src_path.name} {raw.size}, split_x={split_x}")
    print(f"Crest bbox: {crest_bbox} -> {crest.size}")
    print(f"Full lockup bbox: {full_bbox} -> {lockup.size}")

    outputs = {
        DRAWABLE_NODPI / "streamr_crest_only.png": fit_centered(crest, (384, 384), 0.88),
        DRAWABLE_NODPI / "streamr_mark.png": fit_centered(crest, (512, 512), 0.86),
        DRAWABLE_NODPI / "streamr_mark_small.png": fit_centered(crest, (256, 256), 0.86),
        # Adaptive icon foreground: ~66% safe zone inside 108dp (432px) canvas.
        DRAWABLE_NODPI / "streamr_icon_fg.png": fit_centered(crest, (432, 432), 0.62),
        DRAWABLE_NODPI / "streamr_icon_fg_vector.png": fit_centered(crest, (512, 512), 0.72),
        DRAWABLE_NODPI / "streamr_logo_full.png": fit_centered(lockup, (1200, 278), 0.94),
        DRAWABLE_NODPI / "banner_img.png": build_tv_banner(lockup, 960, 540),
        MIPMAP_XXXHDPI / "ic_launcher.png": build_launcher_icon(crest, 192),
    }

    for path, img in outputs.items():
        img.save(path, format="PNG", optimize=True)
        print(f"  wrote {path.relative_to(REPO_ROOT)} ({img.size[0]}x{img.size[1]}, {path.stat().st_size:,} B)")


if __name__ == "__main__":
    main()
