#!/usr/bin/env python3
"""
Generate the complete 素记 (Suji) v3.0.0 Direction-A icon suite:
- Minimalist layered frosted Xuan-paper cards with a Bamboo-Jade folded corner
- Zero text, crisp at 16x16 through 1024x1024 (4x supersampled rendering)
- Outputs:
  1. src-tauri/icons/* (PNGs, Windows multi-size ICO, Android & iOS icon sets)
  2. src-tauri/gen/android/app/src/main/res/mipmap-* & values/ic_launcher_background.xml
  3. E:/android-build/app/src/main/res/mipmap-* & values/ic_launcher_background.xml (if exists)
"""

import argparse
import io
import math
import os
import struct
from pathlib import Path
from PIL import Image, ImageChops, ImageDraw, ImageFilter

REPO_ROOT = Path(__file__).resolve().parent.parent
ICONS_DIR = REPO_ROOT / "src-tauri" / "icons"
ANDROID_RES_DIRS = [
    REPO_ROOT / "src-tauri" / "gen" / "android" / "app" / "src" / "main" / "res",
    Path(os.environ.get("FLORAL_ANDROID_BUILD_DIR", "E:/android-build"))
    / "app"
    / "src"
    / "main"
    / "res",
]

BG_HEX = "#F4EFE5"


def lerp(a: float, b: float, t: float) -> float:
    return a + (b - a) * t


def lerp_color(c1, c2, t: float):
    t = max(0.0, min(1.0, t))
    return tuple(int(round(lerp(c1[i], c2[i], t))) for i in range(len(c1)))


def make_diagonal_gradient(size: int, c_tl, c_br) -> Image.Image:
    """Fast smooth diagonal gradient via small LUT scaled with bicubic."""
    small = 256
    img = Image.new("RGBA", (small, small))
    px = img.load()
    denom = 2.0 * (small - 1)
    for y in range(small):
        for x in range(small):
            t = (x + y) / denom
            px[x, y] = lerp_color(c_tl, c_br, t)
    return img.resize((size, size), Image.Resampling.BICUBIC)


def make_squircle_mask(size: int, inset: float, radius: float) -> Image.Image:
    """Smooth continuous Apple-style rounded square mask."""
    mask = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(mask)
    x0 = int(round(inset))
    y0 = int(round(inset))
    x1 = size - x0 - 1
    y1 = size - y0 - 1
    draw.rounded_rectangle([x0, y0, x1, y1], radius=radius, fill=255)
    return mask


def rounded_polygon_points(vertices, radii, steps_per_corner=18):
    """Build smooth rounded polygon point list from (x, y) vertices and per-vertex radii."""
    n = len(vertices)
    pts = []
    for i in range(n):
        p_prev = vertices[(i - 1) % n]
        p_curr = vertices[i]
        p_next = vertices[(i + 1) % n]
        r = radii[i]
        if r <= 0.5:
            pts.append(p_curr)
            continue

        v1x, v1y = p_prev[0] - p_curr[0], p_prev[1] - p_curr[1]
        v2x, v2y = p_next[0] - p_curr[0], p_next[1] - p_curr[1]
        len1 = math.hypot(v1x, v1y)
        len2 = math.hypot(v2x, v2y)
        if len1 < 1e-3 or len2 < 1e-3:
            pts.append(p_curr)
            continue
        u1x, u1y = v1x / len1, v1y / len1
        u2x, u2y = v2x / len2, v2y / len2

        dot = max(-1.0, min(1.0, u1x * u2x + u1y * u2y))
        angle = math.acos(dot)
        if angle < 1e-3 or abs(math.pi - angle) < 1e-3:
            pts.append(p_curr)
            continue

        tan_half = math.tan(angle / 2.0)
        dist = min(r / tan_half, len1 * 0.45, len2 * 0.45)
        actual_r = dist * tan_half

        t1 = (p_curr[0] + u1x * dist, p_curr[1] + u1y * dist)
        t2 = (p_curr[0] + u2x * dist, p_curr[1] + u2y * dist)

        # Bisector unit vector toward circle center
        bx, by = u1x + u2x, u1y + u2y
        blen = math.hypot(bx, by)
        bx, by = bx / blen, by / blen
        center_dist = actual_r / math.sin(angle / 2.0)
        cx = p_curr[0] + bx * center_dist
        cy = p_curr[1] + by * center_dist

        a1 = math.atan2(t1[1] - cy, t1[0] - cx)
        a2 = math.atan2(t2[1] - cy, t2[0] - cx)
        da = a2 - a1
        while da > math.pi:
            da -= 2 * math.pi
        while da < -math.pi:
            da += 2 * math.pi

        for s in range(steps_per_corner + 1):
            a = a1 + da * (s / steps_per_corner)
            pts.append((cx + actual_r * math.cos(a), cy + actual_r * math.sin(a)))
    return pts


def render_emblem_layer(canvas_size: int, glyph_scale: float = 1.0) -> Image.Image:
    """
    Render the transparent layered dual-paper Suji emblem centered on `canvas_size`.
    glyph_scale=1.0 fills nicely inside a desktop icon; glyph_scale=0.68 fits Android adaptive safe zone.
    """
    S = canvas_size
    layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))

    # Normalized unit coordinate system centered optically (slight +x bias compensates for tilted back card)
    def px(nx: float, ny: float):
        cx = S * 0.5 + (nx - 0.5 + 0.012) * S * glyph_scale
        cy = S * 0.5 + (ny - 0.5) * S * glyph_scale
        return (cx, cy)

    def sc(v: float) -> float:
        return v * S * glyph_scale

    # --- 1. Back Frosted Paper Card (tilted gently -6 deg, offset down-left) ---
    back_layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    bw = sc(0.51)
    bh = sc(0.61)
    bcx, bcy = px(0.455, 0.530)
    br = sc(0.082)

    # Render upright back card then rotate gently around its center
    b_card = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    b_mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(b_mask).rounded_rectangle(
        [bcx - bw / 2, bcy - bh / 2, bcx + bw / 2, bcy + bh / 2],
        radius=br,
        fill=255,
    )
    b_grad = make_diagonal_gradient(S, (236, 231, 220, 245), (217, 210, 196, 245))
    b_card.paste(b_grad, (0, 0), b_mask)
    # Soft rim stroke
    b_stroke = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(b_stroke).rounded_rectangle(
        [bcx - bw / 2, bcy - bh / 2, bcx + bw / 2, bcy + bh / 2],
        radius=br,
        outline=(118, 128, 114, 52),
        width=max(2, int(round(sc(0.006)))),
    )
    b_card = Image.alpha_composite(b_card, b_stroke)
    b_rot = b_card.rotate(6.2, resample=Image.Resampling.BICUBIC, center=(bcx, bcy))

    # Shadow for back card
    b_alpha = b_rot.split()[3]
    b_shadow = Image.new("RGBA", (S, S), (32, 50, 39, 0))
    b_shadow.putalpha(b_alpha.point(lambda a: int(a * 0.16)))
    b_shadow = b_shadow.filter(ImageFilter.GaussianBlur(radius=sc(0.026)))
    layer = Image.alpha_composite(layer, ImageChops.offset(b_shadow, int(sc(0.008)), int(sc(0.022))))
    layer = Image.alpha_composite(layer, b_rot)

    # --- 2. Front Main Paper Card (with top-right diagonal dog-ear cut) ---
    fx0, fy0 = px(0.245, 0.165)
    fx1, fy1 = px(0.795, 0.815)
    fold = sc(0.185)
    fr = sc(0.082)
    f_crease_r = sc(0.018)

    front_verts = [
        (fx0, fy0),
        (fx1 - fold, fy0),
        (fx1, fy0 + fold),
        (fx1, fy1),
        (fx0, fy1),
    ]
    front_radii = [fr, 0.0, 0.0, fr, fr]
    front_poly = rounded_polygon_points(front_verts, front_radii, steps_per_corner=24)

    front_mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(front_mask).polygon(front_poly, fill=255)

    # Ambient drop shadow under front card
    f_shadow_wide = Image.new("RGBA", (S, S), (25, 45, 33, 0))
    f_shadow_wide.putalpha(front_mask.point(lambda a: int(a * 0.22)))
    f_shadow_wide = f_shadow_wide.filter(ImageFilter.GaussianBlur(radius=sc(0.036)))
    layer = Image.alpha_composite(
        layer, ImageChops.offset(f_shadow_wide, int(sc(0.012)), int(sc(0.032)))
    )

    # Tight contact shadow for crisp paper lift
    f_shadow_tight = Image.new("RGBA", (S, S), (25, 45, 33, 0))
    f_shadow_tight.putalpha(front_mask.point(lambda a: int(a * 0.14)))
    f_shadow_tight = f_shadow_tight.filter(ImageFilter.GaussianBlur(radius=sc(0.012)))
    layer = Image.alpha_composite(
        layer, ImageChops.offset(f_shadow_tight, int(sc(0.004)), int(sc(0.010)))
    )

    # Luminous alabaster paper fill
    front_card = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    f_grad = make_diagonal_gradient(S, (255, 255, 253, 255), (245, 241, 232, 255))
    front_card.paste(f_grad, (0, 0), front_mask)

    # Delicate inner paper sheen & edge border
    rim = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    rim_draw = ImageDraw.Draw(rim)
    rim_draw.line(front_poly + [front_poly[0]], fill=(45, 90, 61, 34), width=max(2, int(round(sc(0.0065)))))
    front_card = Image.alpha_composite(front_card, rim)

    # --- 3. Minimalist Ruled Note Hairlines on Front Card (Zero Text) ---
    lines_layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ld = ImageDraw.Draw(lines_layer)
    lx = fx0 + sc(0.095)
    card_w = fx1 - fx0
    line_h = sc(0.030)
    line_r = line_h / 2.0

    # Title accent stroke (Bamboo Jade pill)
    ly1 = fy0 + sc(0.245)
    ld.rounded_rectangle(
        [lx, ly1, lx + card_w * 0.36, ly1 + line_h],
        radius=line_r,
        fill=(45, 90, 61, 205),
    )
    # Body stroke 1
    ly2 = fy0 + sc(0.355)
    ld.rounded_rectangle(
        [lx, ly2, lx + card_w * 0.64, ly2 + line_h * 0.86],
        radius=line_r,
        fill=(64, 96, 76, 86),
    )
    # Body stroke 2
    ly3 = fy0 + sc(0.450)
    ld.rounded_rectangle(
        [lx, ly3, lx + card_w * 0.50, ly3 + line_h * 0.86],
        radius=line_r,
        fill=(64, 96, 76, 62),
    )
    front_card = Image.alpha_composite(front_card, lines_layer)

    # --- 4. Signature Bamboo-Jade Folded Corner Flap ---
    # Exact flush crease vertices (clipped to front_mask) so zero seam appears on the diagonal fold
    flap_verts = [
        (fx1 - fold, fy0),
        (fx1, fy0 + fold),
        (fx1 - fold, fy0 + fold),
    ]
    flap_radii = [0.0, 0.0, sc(0.052)]
    flap_poly = rounded_polygon_points(flap_verts, flap_radii, steps_per_corner=24)

    flap_mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(flap_mask).polygon(flap_poly, fill=255)
    flap_mask = ImageChops.multiply(flap_mask, front_mask)

    # Cast shadow under the folded flap onto the front white card (clipped to front card!)
    flap_shadow = Image.new("RGBA", (S, S), (20, 48, 31, 0))
    flap_shadow.putalpha(flap_mask.point(lambda a: int(a * 0.25)))
    flap_shadow = flap_shadow.filter(ImageFilter.GaussianBlur(radius=sc(0.022)))
    flap_shadow_shifted = ImageChops.offset(flap_shadow, int(-sc(0.010)), int(sc(0.016)))
    # Clip shadow to front_mask
    clipped_shadow_alpha = ImageChops.multiply(flap_shadow_shifted.split()[3], front_mask)
    flap_shadow_shifted.putalpha(clipped_shadow_alpha)
    front_card = Image.alpha_composite(front_card, flap_shadow_shifted)

    # Rich Bamboo-Jade gradient for the folded flap (light specular jade → deep jade)
    flap_layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    x_min = int(math.floor(fx1 - fold))
    y_min = int(math.floor(fy0))
    box_w = max(4, int(math.ceil(fold)) + 2)
    box_h = max(4, int(math.ceil(fold)) + 2)
    flap_grad_box = make_diagonal_gradient(max(box_w, box_h), (82, 152, 108, 255), (38, 82, 55, 255))
    flap_grad_full = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    flap_grad_full.paste(flap_grad_box.crop((0, 0, box_w, box_h)), (x_min, y_min))
    flap_layer.paste(flap_grad_full, (0, 0), flap_mask)

    # Crisp glass specular highlight along the diagonal fold edge
    sheen = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(sheen).line(
        [(fx1 - fold, fy0), (fx1, fy0 + fold)],
        fill=(196, 234, 208, 130),
        width=max(2, int(round(sc(0.010)))),
    )
    sheen_alpha = ImageChops.multiply(sheen.split()[3], flap_mask)
    sheen.putalpha(sheen_alpha)
    flap_layer = Image.alpha_composite(flap_layer, sheen)

    front_card = Image.alpha_composite(front_card, flap_layer)
    layer = Image.alpha_composite(layer, front_card)
    return layer


def make_smooth_paper_plate(size: int) -> Image.Image:
    """Silky seamless warm Xuan-paper plate with soft top-left daylight glow and subtle jade warmth."""
    small = 256
    img = Image.new("RGBA", (small, small))
    px = img.load()
    for y in range(small):
        ny = y / (small - 1)
        for x in range(small):
            nx = x / (small - 1)
            # Base warm Xuan diagonal gradient
            t = (nx * 0.55 + ny * 0.45)
            r = lerp(252, 236, t)
            g = lerp(250, 231, t)
            b = lerp(245, 219, t)
            # Smooth top-left daylight glow (cosine falloff, zero seam)
            d_tl = math.hypot(nx - 0.12, ny - 0.08)
            glow = max(0.0, 1.0 - d_tl / 0.85) ** 2 * 0.35
            r = min(255, r + (255 - r) * glow)
            g = min(255, g + (255 - g) * glow)
            b = min(255, b + (255 - b) * glow)
            # Ultra-subtle bottom-right bamboo sage tint
            d_br = math.hypot(nx - 0.92, ny - 0.92)
            sage = max(0.0, 1.0 - d_br / 0.78) ** 2 * 0.055
            r = r * (1.0 - sage) + 45 * sage
            g = g * (1.0 - sage) + 90 * sage
            b = b * (1.0 - sage) + 61 * sage
            px[x, y] = (int(round(r)), int(round(g)), int(round(b)), 255)
    return img.resize((size, size), Image.Resampling.BICUBIC)


def render_app_icon_master(size: int = 2048, rounded: bool = True, circle: bool = False, inset_ratio: float = 0.04) -> Image.Image:
    """Render full app icon (warm Xuan-paper glass plate + layered Suji emblem)."""
    plate = make_smooth_paper_plate(size)

    emblem = render_emblem_layer(size, glyph_scale=0.88 if (rounded or circle) else 0.92)
    combined = Image.alpha_composite(plate, emblem)

    if circle:
        mask = Image.new("L", (size, size), 0)
        pad = int(round(size * 0.02))
        ImageDraw.Draw(mask).ellipse([pad, pad, size - pad - 1, size - pad - 1], fill=255)
        out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        out.paste(combined, (0, 0), mask)
        return out

    if rounded:
        inset = size * inset_ratio
        radius = (size - 2 * inset) * 0.228
        mask = make_squircle_mask(size, inset=inset, radius=radius)

        # Delicate inner glass rim along squircle border
        rim = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        x0 = int(round(inset))
        x1 = size - x0 - 1
        ImageDraw.Draw(rim).rounded_rectangle(
            [x0, x0, x1, x1],
            radius=radius,
            outline=(45, 90, 61, 30),
            width=max(2, int(round(size * 0.005))),
        )
        combined = Image.alpha_composite(combined, rim)

        out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        out.paste(combined, (0, 0), mask)
        return out

    return combined


def save_resized(master: Image.Image, target: Path, w: int, h: int):
    target.parent.mkdir(parents=True, exist_ok=True)
    resized = master.resize((w, h), Image.Resampling.LANCZOS)
    resized.save(target, format="PNG", optimize=True)


def write_multi_size_ico(master: Image.Image, target: Path, sizes: list[int]):
    """
    Pack PNG-in-ICO in exact descending order (256 -> 16) so that:
    - entry[0] is 256x256 (matching tauri-codegen CachedIcon::new_ico entries()[0]);
    - Windows Taskbar / Explorer / LoadImageW get exact native DPI sizes
      including 40px (125%) and 96px (300%).
    """
    ordered = sorted({int(s) for s in sizes if 1 <= int(s) <= 256}, reverse=True)
    frames: list[tuple[int, bytes]] = []
    for sz in ordered:
        buf = io.BytesIO()
        master.resize((sz, sz), Image.Resampling.LANCZOS).save(buf, format="PNG", optimize=True)
        frames.append((sz, buf.getvalue()))

    header = struct.pack("<HHH", 0, 1, len(frames))
    offset = 6 + 16 * len(frames)
    dir_entries = bytearray()
    payload = bytearray()
    for sz, png_bytes in frames:
        w_byte = 0 if sz >= 256 else sz
        h_byte = 0 if sz >= 256 else sz
        dir_entries.extend(struct.pack("<BBBBHHII", w_byte, h_byte, 0, 0, 1, 32, len(png_bytes), offset))
        payload.extend(png_bytes)
        offset += len(png_bytes)

    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(header + bytes(dir_entries) + bytes(payload))


def main():
    parser = argparse.ArgumentParser(description="Generate Suji icon assets")
    parser.add_argument("--ico-only", action="store_true", help="Only regenerate src-tauri/icons/icon.ico")
    args = parser.parse_args()

    print("[suji-icons] Rendering 2048px supersampled masters...")
    desktop_master = render_app_icon_master(2048, rounded=True, circle=False, inset_ratio=0.045)

    # Multi-resolution Windows ICO in descending order (256 -> 16)
    ico_path = ICONS_DIR / "icon.ico"
    write_multi_size_ico(desktop_master, ico_path, [256, 128, 96, 64, 48, 40, 32, 24, 16])
    print(f"[suji-icons] Wrote multi-res {ico_path} ({ico_path.stat().st_size} B)")

    if args.ico_only:
        print("[suji-icons] --ico-only complete!")
        return

    ios_master = render_app_icon_master(2048, rounded=False, circle=False, inset_ratio=0.0)
    android_legacy_master = render_app_icon_master(2048, rounded=True, circle=False, inset_ratio=0.05)
    android_round_master = render_app_icon_master(2048, rounded=False, circle=True, inset_ratio=0.0)
    # Android adaptive icon foreground: 108dp canvas, safe circle diameter = 66dp (~61%),
    # so glyph_scale=0.63 puts our entire emblem cleanly inside the safe circle with zero clipping!
    android_fg_master = render_emblem_layer(2048, glyph_scale=0.63)

    # 1. Desktop & Store PNGs in src-tauri/icons/
    desktop_targets = {
        "icon.png": (512, 512),
        "32x32.png": (32, 32),
        "64x64.png": (64, 64),
        "128x128.png": (128, 128),
        "128x128@2x.png": (256, 256),
        "StoreLogo.png": (50, 50),
        "Square30x30Logo.png": (30, 30),
        "Square44x44Logo.png": (44, 44),
        "Square71x71Logo.png": (71, 71),
        "Square89x89Logo.png": (89, 89),
        "Square107x107Logo.png": (107, 107),
        "Square142x142Logo.png": (142, 142),
        "Square150x150Logo.png": (150, 150),
        "Square284x284Logo.png": (284, 284),
        "Square310x310Logo.png": (310, 310),
    }
    for name, (w, h) in desktop_targets.items():
        save_resized(desktop_master, ICONS_DIR / name, w, h)

    # 2. iOS icon set in src-tauri/icons/ios/
    ios_targets = {
        "AppIcon-20x20@1x.png": 20,
        "AppIcon-20x20@2x-1.png": 40,
        "AppIcon-20x20@2x.png": 40,
        "AppIcon-20x20@3x.png": 60,
        "AppIcon-29x29@1x.png": 29,
        "AppIcon-29x29@2x-1.png": 58,
        "AppIcon-29x29@2x.png": 58,
        "AppIcon-29x29@3x.png": 87,
        "AppIcon-40x40@1x.png": 40,
        "AppIcon-40x40@2x-1.png": 80,
        "AppIcon-40x40@2x.png": 80,
        "AppIcon-40x40@3x.png": 120,
        "AppIcon-60x60@2x.png": 120,
        "AppIcon-60x60@3x.png": 180,
        "AppIcon-76x76@1x.png": 76,
        "AppIcon-76x76@2x.png": 152,
        "AppIcon-83.5x83.5@2x.png": 167,
        "AppIcon-512@2x.png": 1024,
    }
    for name, s in ios_targets.items():
        save_resized(ios_master, ICONS_DIR / "ios" / name, s, s)

    # 3. Android mipmaps (src-tauri/icons/android + src-tauri/gen/android + E:/android-build)
    android_densities = {
        "mipmap-mdpi": (48, 108),
        "mipmap-hdpi": (72, 162),
        "mipmap-xhdpi": (96, 216),
        "mipmap-xxhdpi": (144, 324),
        "mipmap-xxxhdpi": (192, 432),
    }
    bg_xml = f"""<?xml version="1.0" encoding="utf-8"?>
<resources>
  <color name="ic_launcher_background">{BG_HEX}</color>
</resources>
"""
    android_roots = [ICONS_DIR / "android"] + [d for d in ANDROID_RES_DIRS if d.exists()]
    for res_root in android_roots:
        for bucket, (legacy_sz, fg_sz) in android_densities.items():
            save_resized(android_legacy_master, res_root / bucket / "ic_launcher.png", legacy_sz, legacy_sz)
            save_resized(android_round_master, res_root / bucket / "ic_launcher_round.png", legacy_sz, legacy_sz)
            save_resized(android_fg_master, res_root / bucket / "ic_launcher_foreground.png", fg_sz, fg_sz)
        val_file = res_root / "values" / "ic_launcher_background.xml"
        val_file.parent.mkdir(parents=True, exist_ok=True)
        val_file.write_text(bg_xml, encoding="utf-8")
        print(f"[suji-icons] Synced Android icons -> {res_root}")

    print("[suji-icons] Done!")


if __name__ == "__main__":
    main()
