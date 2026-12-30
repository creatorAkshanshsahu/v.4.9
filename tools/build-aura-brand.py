#!/usr/bin/env python3
"""
Generates the original STREAMR 8.0 Aura Cinema brand suite ("Aperture Monolith S"):
  - Pure Carbon Obsidian (#070709)
  - Champagne Gold (#F5D69B -> #E8B86D -> #C98A3E)
  - Molten Coral (#FF6B4A) optical aperture core
  - Warm Pearl Ivory (#F7F5F0)

Outputs:
  1. Supersampled Android PNG drawables & mipmaps into app/src/main/res and app/src/cinema/res
  2. Clean standalone developer-ready SVGs into the design_handoff_v8 directory
"""
from __future__ import annotations

import math
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter, ImageFont

REPO = Path(r"C:\Users\AKSHANSH\.gemini\antigravity\scratch\v.4.9")
RES_MAIN = REPO / "app" / "src" / "main" / "res"
RES_CINEMA = REPO / "app" / "src" / "cinema" / "res"
HANDOFF_DIR = Path(
    r"C:\Users\AKSHANSH\.gemini\antigravity\brain\d3b38e96-a1a3-41af-8666-1c281ed21c63\design_handoff_v8"
)
FONT_SORA_BOLD = RES_MAIN / "font" / "sora_bold.ttf"
FONT_SORA_SEMI = RES_MAIN / "font" / "sora_semibold.ttf"
FONT_RAJDHANI = RES_MAIN / "font" / "rajdhani_bold.ttf"

# Brand Palette (Aura Cinema)
OBSIDIAN = (7, 7, 9)           # #070709
SURFACE = (17, 17, 21)         # #111115
SURFACE_HI = (25, 25, 32)      # #191920
GOLD_LIGHT = (245, 214, 155)   # #F5D69B
GOLD = (232, 184, 109)         # #E8B86D
GOLD_DEEP = (201, 138, 62)     # #C98A3E
CORAL = (255, 107, 74)         # #FF6B4A
EMBER = (184, 93, 59)          # #B85D3B
IVORY = (247, 245, 240)        # #F7F5F0
PEWTER = (168, 165, 158)       # #A8A59E


def lerp_color(c1, c2, t: float):
    t = max(0.0, min(1.0, t))
    return tuple(int(round(a + (b - a) * t)) for a, b in zip(c1, c2))


def make_linear_gradient(w: int, h: int, c0, c1, c2, angle_deg: float = 35.0) -> Image.Image:
    """Fast 3-stop diagonal gradient via tiny base image + bicubic upscale (zero numpy needed)."""
    gw, gh = 64, 64
    rad = math.radians(angle_deg)
    dx, dy = math.cos(rad), math.sin(rad)
    img = Image.new("RGBA", (gw, gh))
    px = img.load()
    span = abs(dx) + abs(dy)
    min_proj = -0.5 * span
    for y in range(gh):
        ny = (y / (gh - 1)) - 0.5
        for x in range(gw):
            nx = (x / (gw - 1)) - 0.5
            t = ((nx * dx + ny * dy) - min_proj) / span
            if t < 0.5:
                rgb = lerp_color(c0, c1, t * 2.0)
            else:
                rgb = lerp_color(c1, c2, (t - 0.5) * 2.0)
            px[x, y] = (*rgb, 255)
    return img.resize((w, h), Image.BICUBIC)


def make_radial_glow(size: int, center_rgb, alpha_peak: int = 120) -> Image.Image:
    g = 96
    img = Image.new("RGBA", (g, g))
    px = img.load()
    half = (g - 1) / 2.0
    for y in range(g):
        for x in range(g):
            d = math.hypot((x - half) / half, (y - half) / half)
            t = max(0.0, 1.0 - d)
            a = int(alpha_peak * (t ** 2.3))
            px[x, y] = (*center_rgb, a)
    return img.resize((size, size), Image.BICUBIC)


def draw_aperture_mark(size: int, with_tile: bool = False, glow: bool = True) -> Image.Image:
    """Renders the original 'Aperture Monolith S' emblem at 2x supersampling."""
    ss = size * 2
    canvas = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))

    if with_tile:
        # Chamfered luxury squircle background tile in Obsidian -> Smoked Graphite
        pad = int(ss * 0.04)
        rad = int(ss * 0.22)
        tile_mask = Image.new("L", (ss, ss), 0)
        ImageDraw.Draw(tile_mask).rounded_rectangle(
            [pad, pad, ss - pad, ss - pad], radius=rad, fill=255
        )
        tile_fill = make_linear_gradient(ss, ss, SURFACE_HI, SURFACE, OBSIDIAN, angle_deg=135)
        canvas.paste(tile_fill, (0, 0), tile_mask)

        # Subtle Champagne Gold hairline rim
        rim = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))
        ImageDraw.Draw(rim).rounded_rectangle(
            [pad + 2, pad + 2, ss - pad - 2, ss - pad - 2],
            radius=rad - 2,
            outline=(*GOLD, 115),
            width=max(3, ss // 128),
        )
        canvas = Image.alpha_composite(canvas, rim)

    if glow:
        g_gold = make_radial_glow(ss, GOLD, alpha_peak=68)
        g_coral = make_radial_glow(int(ss * 0.56), CORAL, alpha_peak=62)
        canvas = Image.alpha_composite(canvas, g_gold)
        off = (ss - g_coral.size[0]) // 2
        canvas.alpha_composite(g_coral, (off, off))

    # Helper to convert normalized 100x100 coordinates into supersampled pixels
    margin = 0.14 if with_tile else 0.08
    scale = ss * (1.0 - 2.0 * margin)
    ox = ss * margin
    oy = ss * margin

    def pt(x: float, y: float):
        return (ox + (x / 100.0) * scale, oy + (y / 100.0) * scale)

    # Outer precision cinema octagon/diamond aperture ring (subtle broken shutter arcs)
    ring_mask = Image.new("L", (ss, ss), 0)
    rd = ImageDraw.Draw(ring_mask)
    ring_box = [pt(6, 6)[0], pt(6, 6)[1], pt(94, 94)[0], pt(94, 94)[1]]
    sw = max(4, int(scale * 0.026))
    rd.arc(ring_box, start=205, end=335, fill=255, width=sw)
    rd.arc(ring_box, start=25, end=155, fill=255, width=sw)
    ring_grad = make_linear_gradient(ss, ss, GOLD_LIGHT, GOLD, GOLD_DEEP, angle_deg=35)
    ring_layer = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))
    ring_layer.paste(ring_grad, (0, 0), ring_mask)
    canvas = Image.alpha_composite(canvas, ring_layer)

    # Sculptural 'S' Upper Ribbon Blade (sleek architectural bezel with clean play cradle)
    upper_poly = [
        pt(28, 22), pt(76, 22), pt(84, 33),
        pt(37, 33), pt(30, 41), pt(39, 46),
        pt(24, 46), pt(16, 36),
    ]
    # Sculptural 'S' Lower Ribbon Blade (symmetrical interlocking shutter blade)
    lower_poly = [
        pt(72, 78), pt(24, 78), pt(16, 67),
        pt(63, 67), pt(70, 59), pt(61, 54),
        pt(76, 54), pt(84, 64),
    ]

    # Drop shadow under blades for tactile depth
    shadow_mask = Image.new("L", (ss, ss), 0)
    sd = ImageDraw.Draw(shadow_mask)
    sd.polygon(upper_poly, fill=180)
    sd.polygon(lower_poly, fill=180)
    shadow_blur = shadow_mask.filter(ImageFilter.GaussianBlur(radius=max(3, ss * 0.022)))
    shadow_layer = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))
    shadow_layer.paste((0, 0, 0, 210), (0, int(ss * 0.018)), shadow_blur)
    canvas = Image.alpha_composite(canvas, shadow_layer)

    # Fill Upper Blade (Gold Light -> Gold -> Gold Deep)
    upper_mask = Image.new("L", (ss, ss), 0)
    ImageDraw.Draw(upper_mask).polygon(upper_poly, fill=255)
    upper_grad = make_linear_gradient(ss, ss, GOLD_LIGHT, GOLD, GOLD_DEEP, angle_deg=140)
    canvas.paste(upper_grad, (0, 0), upper_mask)

    # Fill Lower Blade (Gold -> Gold Deep -> Ember)
    lower_mask = Image.new("L", (ss, ss), 0)
    ImageDraw.Draw(lower_mask).polygon(lower_poly, fill=255)
    lower_grad = make_linear_gradient(ss, ss, GOLD, GOLD_DEEP, EMBER, angle_deg=40)
    canvas.paste(lower_grad, (0, 0), lower_mask)

    # Specular crisp bevel edges on both blades
    bevel = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))
    bd = ImageDraw.Draw(bevel)
    bw = max(2, int(scale * 0.008))
    bd.line([pt(28, 22), pt(76, 22), pt(84, 33)], fill=(255, 245, 224, 205), width=bw)
    bd.line([pt(16, 36), pt(28, 22)], fill=(255, 245, 224, 150), width=bw)
    bd.line([pt(24, 78), pt(72, 78), pt(84, 64)], fill=(255, 200, 140, 145), width=bw)
    canvas = Image.alpha_composite(canvas, bevel)

    # Central Optical Play-Aperture Triangle (Molten Coral -> Soft Gold tip)
    play_poly = [pt(43, 39), pt(62, 50), pt(43, 61)]
    play_glow = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))
    ImageDraw.Draw(play_glow).polygon(play_poly, fill=(*CORAL, 140))
    play_glow = play_glow.filter(ImageFilter.GaussianBlur(radius=max(2, ss * 0.018)))
    canvas = Image.alpha_composite(canvas, play_glow)

    play_mask = Image.new("L", (ss, ss), 0)
    ImageDraw.Draw(play_mask).polygon(play_poly, fill=255)
    play_grad = make_linear_gradient(ss, ss, CORAL, GOLD_LIGHT, GOLD, angle_deg=15)
    canvas.paste(play_grad, (0, 0), play_mask)

    # Two subtle horizontal optical shutter ticks
    tick = Image.new("RGBA", (ss, ss), (0, 0, 0, 0))
    td = ImageDraw.Draw(tick)
    tw = max(2, int(scale * 0.014))
    td.line([pt(2, 50), pt(12, 50)], fill=(*GOLD_LIGHT, 210), width=tw)
    td.line([pt(88, 50), pt(98, 50)], fill=(*CORAL, 210), width=tw)
    canvas = Image.alpha_composite(canvas, tick)

    return canvas.resize((size, size), Image.LANCZOS)


def draw_tracked_text(draw: ImageDraw.ImageDraw, pos, text: str, font, fill, tracking: float):
    x, y = pos
    for ch in text:
        draw.text((x, y), ch, font=font, fill=fill)
        bbox = draw.textbbox((0, 0), ch, font=font)
        x += (bbox[2] - bbox[0]) + tracking
    return x


def draw_lockup(width: int, height: int, badge: str | None = None) -> Image.Image:
    img = Image.new("RGBA", (width, height), (0, 0, 0, 0))
    mark_sz = int(height * 0.80)
    mark = draw_aperture_mark(mark_sz, with_tile=True, glow=False)
    my = (height - mark_sz) // 2
    img.alpha_composite(mark, (int(height * 0.08), my))

    text_x = int(height * 0.08) + mark_sz + int(height * 0.16)
    font_title = ImageFont.truetype(str(FONT_SORA_BOLD), int(height * 0.34))
    font_sub = ImageFont.truetype(str(FONT_RAJDHANI), int(height * 0.13))
    d = ImageDraw.Draw(img)

    title_y = int(height * 0.19)
    end_x = draw_tracked_text(d, (text_x, title_y), "STREAMR", font_title, IVORY, tracking=height * 0.055) - height * 0.055

    # Gold -> Coral accent hairline
    line_y = title_y + int(height * 0.43)
    line_w = max(120, int(end_x - text_x))
    grad_line = make_linear_gradient(line_w, max(3, height // 44), GOLD_LIGHT, GOLD, CORAL, angle_deg=0)
    img.alpha_composite(grad_line, (text_x, line_y))

    sub_text = "BY AKSHANSH SAHU"
    sub_y = line_y + int(height * 0.055)
    draw_tracked_text(d, (text_x, sub_y), sub_text, font_sub, GOLD, tracking=height * 0.025)

    if badge:
        font_badge = ImageFont.truetype(str(FONT_SORA_SEMI), int(height * 0.13))
        bbox = d.textbbox((0, 0), badge, font=font_badge)
        bw = (bbox[2] - bbox[0]) + int(height * 0.18)
        bh = int(height * 0.24)
        bx = int(end_x) + int(height * 0.08)
        by = title_y + int(height * 0.085)
        if bx + bw < width - 8:
            badge_mask = Image.new("L", (bw, bh), 0)
            ImageDraw.Draw(badge_mask).rounded_rectangle([0, 0, bw - 1, bh - 1], radius=bh // 2, fill=255)
            b_grad = make_linear_gradient(bw, bh, GOLD_LIGHT, GOLD, CORAL, angle_deg=20)
            img.paste(b_grad, (bx, by), badge_mask)
            tx = bx + (bw - (bbox[2] - bbox[0])) // 2
            ty = by + (bh - (bbox[3] - bbox[1])) // 2 - bbox[1]
            d.text((tx, ty), badge, font=font_badge, fill=OBSIDIAN)
    return img


def draw_banner(width: int = 1280, height: int = 720) -> Image.Image:
    bg = make_linear_gradient(width, height, (14, 13, 18), OBSIDIAN, (22, 16, 13), angle_deg=140).convert("RGBA")
    glow_gold = make_radial_glow(920, GOLD, alpha_peak=48)
    glow_coral = make_radial_glow(560, CORAL, alpha_peak=36)
    bg.alpha_composite(glow_gold, (width // 2 - 460, height // 2 - 500))
    bg.alpha_composite(glow_coral, (width // 2 - 120, height // 2 - 220))

    # Subtle architectural gold horizon hairlines
    d = ImageDraw.Draw(bg)
    d.line([(120, 628), (width - 120, 628)], fill=(*GOLD, 65), width=2)
    d.line([(120, 92), (width - 120, 92)], fill=(*GOLD, 40), width=1)

    mark = draw_aperture_mark(310, with_tile=True, glow=True)
    bg.alpha_composite(mark, ((width - 310) // 2, 132))

    font_title = ImageFont.truetype(str(FONT_SORA_BOLD), 84)
    font_sub = ImageFont.truetype(str(FONT_RAJDHANI), 28)
    # Measure centered tracked wordmark
    title = "STREAMR"
    tracking = 18
    tw = sum(d.textbbox((0, 0), ch, font=font_title)[2] - d.textbbox((0, 0), ch, font=font_title)[0] for ch in title) + tracking * (len(title) - 1)
    draw_tracked_text(d, ((width - tw) // 2, 468), title, font_title, IVORY, tracking=tracking)

    bar_w = 240
    bar = make_linear_gradient(bar_w, 4, GOLD_DEEP, GOLD_LIGHT, CORAL, angle_deg=0)
    bg.alpha_composite(bar, ((width - bar_w) // 2, 568))

    sub = "BY AKSHANSH SAHU"
    sub_tr = 7
    sw = sum(d.textbbox((0, 0), ch, font=font_sub)[2] - d.textbbox((0, 0), ch, font=font_sub)[0] for ch in sub) + sub_tr * (len(sub) - 1)
    draw_tracked_text(d, ((width - sw) // 2, 584), sub, font_sub, GOLD, tracking=sub_tr)

    return bg.convert("RGB")


def write_svgs():
    HANDOFF_DIR.mkdir(parents=True, exist_ok=True)
    mark_svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256" width="256" height="256">
  <defs>
    <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#191920"/>
      <stop offset="55%" stop-color="#111115"/>
      <stop offset="100%" stop-color="#070709"/>
    </linearGradient>
    <linearGradient id="goldA" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#F5D69B"/>
      <stop offset="50%" stop-color="#E8B86D"/>
      <stop offset="100%" stop-color="#C98A3E"/>
    </linearGradient>
    <linearGradient id="goldB" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#E8B86D"/>
      <stop offset="55%" stop-color="#C98A3E"/>
      <stop offset="100%" stop-color="#B85D3B"/>
    </linearGradient>
    <linearGradient id="core" x1="0" y1="0" x2="1" y2="0.4">
      <stop offset="0%" stop-color="#FF6B4A"/>
      <stop offset="100%" stop-color="#F5D69B"/>
    </linearGradient>
    <radialGradient id="halo" cx="50%" cy="50%" r="48%">
      <stop offset="0%" stop-color="#E8B86D" stop-opacity="0.28"/>
      <stop offset="55%" stop-color="#FF6B4A" stop-opacity="0.10"/>
      <stop offset="100%" stop-color="#070709" stop-opacity="0"/>
    </radialGradient>
  </defs>
  <rect x="10" y="10" width="236" height="236" rx="54" fill="url(#bg)" stroke="#E8B86D" stroke-opacity="0.42" stroke-width="2.5"/>
  <circle cx="128" cy="128" r="102" fill="url(#halo)"/>
  <g transform="translate(36,36) scale(1.84)">
    <path d="M10.2,31.4 A44,44 0 0,1 89.8,31.4" fill="none" stroke="url(#goldA)" stroke-width="2.6" stroke-linecap="round"/>
    <path d="M89.8,68.6 A44,44 0 0,1 10.2,68.6" fill="none" stroke="url(#goldB)" stroke-width="2.6" stroke-linecap="round"/>
    <polygon points="28,22 76,22 84,33 37,33 30,41 39,46 24,46 16,36" fill="url(#goldA)"/>
    <polygon points="72,78 24,78 16,67 63,67 70,59 61,54 76,54 84,64" fill="url(#goldB)"/>
    <polygon points="43,39 62,50 43,61" fill="url(#core)"/>
    <line x1="2" y1="50" x2="12" y2="50" stroke="#F5D69B" stroke-width="1.8" stroke-linecap="round"/>
    <line x1="88" y1="50" x2="98" y2="50" stroke="#FF6B4A" stroke-width="1.8" stroke-linecap="round"/>
  </g>
</svg>
"""
    (HANDOFF_DIR / "streamr_aura_mark.svg").write_text(mark_svg, encoding="utf-8")

    def lockup_svg(badge: str | None) -> str:
        badge_xml = ""
        if badge:
            badge_xml = f"""
    <rect x="444" y="34" width="96" height="30" rx="15" fill="url(#goldA)"/>
    <text x="492" y="54" text-anchor="middle" font-family="Sora, sans-serif" font-weight="700" font-size="13" letter-spacing="1.6" fill="#070709">{badge}</text>"""
        return f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 680 128" width="680" height="128">
  <defs>
    <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#191920"/><stop offset="100%" stop-color="#070709"/>
    </linearGradient>
    <linearGradient id="goldA" x1="0" y1="0" x2="1" y2="0.6">
      <stop offset="0%" stop-color="#F5D69B"/><stop offset="55%" stop-color="#E8B86D"/><stop offset="100%" stop-color="#FF6B4A"/>
    </linearGradient>
    <linearGradient id="goldB" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#E8B86D"/><stop offset="100%" stop-color="#B85D3B"/>
    </linearGradient>
  </defs>
  <rect x="10" y="14" width="100" height="100" rx="22" fill="url(#bg)" stroke="#E8B86D" stroke-opacity="0.45" stroke-width="2"/>
  <g transform="translate(22,26) scale(0.76)">
    <path d="M10.2,31.4 A44,44 0 0,1 89.8,31.4" fill="none" stroke="url(#goldA)" stroke-width="3" stroke-linecap="round"/>
    <path d="M89.8,68.6 A44,44 0 0,1 10.2,68.6" fill="none" stroke="url(#goldB)" stroke-width="3" stroke-linecap="round"/>
    <polygon points="28,22 76,22 84,33 37,33 30,41 39,46 24,46 16,36" fill="url(#goldA)"/>
    <polygon points="72,78 24,78 16,67 63,67 70,59 61,54 76,54 84,64" fill="url(#goldB)"/>
    <polygon points="43,39 62,50 43,61" fill="#FF6B4A"/>
  </g>
  <g transform="translate(132, 0)">
    <text x="0" y="64" font-family="Sora, sans-serif" font-weight="700" font-size="44" letter-spacing="8" fill="#F7F5F0">STREAMR</text>
    <rect x="0" y="75" width="320" height="3" rx="1.5" fill="url(#goldA)"/>
    <text x="0" y="100" font-family="Rajdhani, sans-serif" font-weight="700" font-size="16" letter-spacing="4.2" fill="#E8B86D">BY AKSHANSH SAHU</text>{badge_xml}
  </g>
</svg>
"""

    (HANDOFF_DIR / "streamr_aura_logo.svg").write_text(lockup_svg(None), encoding="utf-8")
    (HANDOFF_DIR / "streamr_cinema_lockup.svg").write_text(lockup_svg("CINEMA"), encoding="utf-8")


def main():
    d_nodpi = RES_MAIN / "drawable-nodpi"
    d_nodpi.mkdir(parents=True, exist_ok=True)
    c_nodpi = RES_CINEMA / "drawable-nodpi"
    c_nodpi.mkdir(parents=True, exist_ok=True)

    crest = draw_aperture_mark(512, with_tile=False, glow=True)
    crest.save(d_nodpi / "streamr_crest_only.png", optimize=True)
    crest.save(d_nodpi / "streamr_mark.png", optimize=True)
    crest.resize((160, 160), Image.LANCZOS).save(d_nodpi / "streamr_mark_small.png", optimize=True)

    icon_fg = draw_aperture_mark(432, with_tile=False, glow=False)
    icon_fg.save(d_nodpi / "streamr_icon_fg.png", optimize=True)
    icon_fg.save(d_nodpi / "streamr_icon_fg_vector.png", optimize=True)

    logo_full = draw_lockup(960, 220, badge=None)
    logo_full.save(d_nodpi / "streamr_logo_full.png", optimize=True)

    cinema_lockup = draw_lockup(760, 160, badge="CINEMA")
    cinema_lockup.save(c_nodpi / "streamr_cinema_lockup.png", optimize=True)

    banner = draw_banner(1280, 720)
    banner.save(d_nodpi / "banner_img.png", optimize=True)

    # Adaptive / legacy mipmap launcher icons (full Obsidian rounded tile)
    tile_icon = draw_aperture_mark(192, with_tile=True, glow=True)
    for folder, px in [
        ("mipmap-mdpi", 48),
        ("mipmap-hdpi", 72),
        ("mipmap-xhdpi", 96),
        ("mipmap-xxhdpi", 144),
        ("mipmap-xxxhdpi", 192),
    ]:
        out_dir = RES_MAIN / folder
        out_dir.mkdir(parents=True, exist_ok=True)
        tile_icon.resize((px, px), Image.LANCZOS).save(out_dir / "ic_launcher.png", optimize=True)

    write_svgs()
    print("Generated STREAMR 8.0 Aura Cinema logo, banner, lockup, mipmaps, and standalone SVGs successfully.")


if __name__ == "__main__":
    main()
