#!/usr/bin/env python3
"""
Generate crisp, clean-room PNG assets for the MAXAPACITY Xiaomi Band 11 QuickApp
("V4 Race-Team x Tron Neo-Chrome") using only Python standard library (`math`, `struct`, `zlib`).
"""

import math
import os
import struct
import zlib

COMMON_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "src", "common")
)

# MAXAPACITY V4 Brand Tokens (0..1 float RGB)
GRAPHITE_BG = (0x13 / 255.0, 0x13 / 255.0, 0x16 / 255.0)
GRAPHITE_CARD = (0x1B / 255.0, 0x1B / 255.0, 0x1E / 255.0)
INK_DARK = (0x0B / 255.0, 0x0B / 255.0, 0x14 / 255.0)
VOLTAGE_YELLOW = (0xFF / 255.0, 0xEA / 255.0, 0x19 / 255.0)
VOLTAGE_BRIGHT = (1.0, 0xF5 / 255.0, 0x6B / 255.0)
TRON_CYAN = (0x1F / 255.0, 0xE0 / 255.0, 0xFA / 255.0)


def write_png_rgba(path, width, height, pixels):
    """Write an RGBA PNG from a flat list/bytearray of length width*height*4."""
    def chunk(tag, data):
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)  # filter type 0 (None)
        start = y * stride
        raw.extend(pixels[start : start + stride])

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    compressed = zlib.compress(bytes(raw), level=9)

    png = (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", compressed)
        + chunk(b"IEND", b"")
    )
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)


def clamp(v, lo=0.0, hi=1.0):
    return lo if v < lo else (hi if v > hi else v)


def lerp(a, b, t):
    return a + (b - a) * t


def blend_over(dst, src):
    """Alpha-composite src (r,g,b,a in 0..1) over dst (r,g,b,a in 0..1)."""
    sr, sg, sb, sa = src
    dr, dg, db, da = dst
    out_a = sa + da * (1.0 - sa)
    if out_a <= 1e-6:
        return (0.0, 0.0, 0.0, 0.0)
    out_r = (sr * sa + dr * da * (1.0 - sa)) / out_a
    out_g = (sg * sa + dg * da * (1.0 - sa)) / out_a
    out_b = (sb * sa + db * da * (1.0 - sa)) / out_a
    return (out_r, out_g, out_b, out_a)


def point_in_poly(x, y, poly):
    inside = False
    n = len(poly)
    j = n - 1
    for i in range(n):
        xi, yi = poly[i]
        xj, yj = poly[j]
        if ((yi > y) != (yj > y)) and (
            x < (xj - xi) * (y - yi) / (yj - yi + 1e-12) + xi
        ):
            inside = not inside
        j = i
    return inside


def dist_point_to_segment(px, py, ax, ay, bx, by):
    vx, vy = bx - ax, by - ay
    wx, wy = px - ax, py - ay
    c1 = vx * wx + vy * wy
    if c1 <= 0.0:
        return math.hypot(px - ax, py - ay)
    c2 = vx * vx + vy * vy
    if c2 <= c1:
        return math.hypot(px - bx, py - by)
    t = c1 / c2
    return math.hypot(px - (ax + t * vx), py - (ay + t * vy))


def signed_dist_poly(x, y, poly):
    min_d = 1e9
    n = len(poly)
    for i in range(n):
        ax, ay = poly[i]
        bx, by = poly[(i + 1) % n]
        d = dist_point_to_segment(x, y, ax, ay, bx, by)
        if d < min_d:
            min_d = d
    return -min_d if point_in_poly(x, y, poly) else min_d


def rounded_rect_sdf(x, y, cx, cy, half_w, half_h, radius):
    dx = abs(x - cx) - (half_w - radius)
    dy = abs(y - cy) - (half_h - radius)
    outside = math.hypot(max(dx, 0.0), max(dy, 0.0))
    inside = min(max(dx, dy), 0.0)
    return outside + inside - radius


def generate_icon(path):
    """96x96 MAXAPACITY Graphite pill emblem with bold Voltage Yellow chevron + Tron Cyan edge glow."""
    w, h = 96, 96
    pixels = bytearray(w * h * 4)

    # Sharp race-team chevron polygon centered in 96x96
    chevron = [
        (48.0, 16.0),
        (76.0, 74.0),
        (48.0, 58.0),
        (20.0, 74.0),
    ]
    # Tron Cyan trailing speed bar beneath chevron notch
    cyan_tail = [
        (48.0, 62.5),
        (65.0, 74.5),
        (61.5, 79.0),
        (48.0, 69.5),
        (34.5, 79.0),
        (31.0, 74.5),
    ]

    for y in range(h):
        for x in range(w):
            acc = [0.0, 0.0, 0.0, 0.0]
            for sy in (0.25, 0.75):
                for sx in (0.25, 0.75):
                    px = x + sx
                    py = y + sy

                    # Pill/squircle graphite emblem
                    d_bg = rounded_rect_sdf(px, py, 48.0, 48.0, 44.0, 44.0, 24.0)
                    bg_alpha = clamp(0.5 - d_bg)
                    if bg_alpha <= 0.0:
                        continue

                    # Subtle radial neo-chrome lighting inside graphite #131316
                    dist_center = math.hypot(px - 48.0, py - 44.0) / 52.0
                    glow = clamp(1.0 - dist_center) ** 2
                    col = (
                        GRAPHITE_BG[0] + 0.05 * glow,
                        GRAPHITE_BG[1] + 0.06 * glow,
                        GRAPHITE_BG[2] + 0.08 * glow,
                        bg_alpha,
                    )

                    # Subtle Tron Cyan edge glow halo inside rim
                    edge_glow = clamp(1.0 - abs(d_bg + 3.0) / 6.5) ** 2
                    if edge_glow > 0.0:
                        col = blend_over(
                            col,
                            (TRON_CYAN[0], TRON_CYAN[1], TRON_CYAN[2], edge_glow * 0.28 * bg_alpha),
                        )

                    # Crisp Tron Cyan outer rim ("yellow leads top-left, cyan trails bottom-right")
                    rim = clamp(1.0 - abs(d_bg + 1.8) / 1.6)
                    if rim > 0.0:
                        diag = clamp(((px - 10.0) + (py - 10.0)) / 152.0)
                        rr = lerp(VOLTAGE_YELLOW[0], TRON_CYAN[0], clamp(diag * 1.15))
                        rg = lerp(VOLTAGE_YELLOW[1], TRON_CYAN[1], clamp(diag * 1.15))
                        rb = lerp(VOLTAGE_YELLOW[2], TRON_CYAN[2], clamp(diag * 1.15))
                        col = blend_over(col, (rr, rg, rb, rim * 0.9 * bg_alpha))

                    # Chevron drop shadow
                    d_sh = signed_dist_poly(px, py - 3.0, chevron)
                    sh_a = clamp(1.0 - (d_sh + 1.0) / 5.5) * 0.55
                    if sh_a > 0.0:
                        col = blend_over(col, (INK_DARK[0], INK_DARK[1], INK_DARK[2], sh_a))

                    # Tron Cyan trailing speed accent beneath chevron
                    d_tail = signed_dist_poly(px, py, cyan_tail)
                    tail_a = clamp(0.5 - d_tail)
                    if tail_a > 0.0:
                        col = blend_over(col, (TRON_CYAN[0], TRON_CYAN[1], TRON_CYAN[2], tail_a * 0.95))

                    # Bold Voltage Yellow chevron with crisp facet split
                    d_ch = signed_dist_poly(px, py, chevron)
                    ch_a = clamp(0.5 - d_ch)
                    if ch_a > 0.0:
                        t = clamp((py - 16.0) / 58.0)
                        if px >= 48.0:
                            cr = lerp(VOLTAGE_BRIGHT[0], VOLTAGE_YELLOW[0], t)
                            cg = lerp(VOLTAGE_BRIGHT[1], VOLTAGE_YELLOW[1], t)
                            cb = lerp(VOLTAGE_BRIGHT[2], VOLTAGE_YELLOW[2], t)
                        else:
                            cr = lerp(VOLTAGE_YELLOW[0], 0.90, t)
                            cg = lerp(VOLTAGE_YELLOW[1], 0.80, t)
                            cb = lerp(VOLTAGE_YELLOW[2], 0.04, t)
                        col = blend_over(col, (cr, cg, cb, ch_a))

                    for k in range(4):
                        acc[k] += col[k] * 0.25

            idx = (y * w + x) * 4
            pixels[idx] = int(clamp(acc[0]) * 255 + 0.5)
            pixels[idx + 1] = int(clamp(acc[1]) * 255 + 0.5)
            pixels[idx + 2] = int(clamp(acc[2]) * 255 + 0.5)
            pixels[idx + 3] = int(clamp(acc[3]) * 255 + 0.5)

    write_png_rgba(path, w, h, pixels)


def generate_rider_arrow(path):
    """28x28 high-contrast Voltage Yellow directional chevron with dark outline and Tron Cyan tail accent."""
    w, h = 28, 28
    pixels = bytearray(w * h * 4)

    arrow = [
        (14.0, 2.5),
        (24.0, 21.5),
        (14.0, 17.0),
        (4.0, 21.5),
    ]
    cyan_tail = [
        (14.0, 19.2),
        (20.2, 23.2),
        (18.6, 25.4),
        (14.0, 22.3),
        (9.4, 25.4),
        (7.8, 23.2),
    ]

    for y in range(h):
        for x in range(w):
            acc = [0.0, 0.0, 0.0, 0.0]
            # 4x4 supersampling for razor-sharp small icon
            for sy in (0.125, 0.375, 0.625, 0.875):
                for sx in (0.125, 0.375, 0.625, 0.875):
                    px = x + sx
                    py = y + sy

                    d_arr = signed_dist_poly(px, py, arrow)
                    d_tail = signed_dist_poly(px, py, cyan_tail)
                    d_union = min(d_arr, d_tail)
                    col = (0.0, 0.0, 0.0, 0.0)

                    # Crisp dark outline (#0B0B14) around both chevron & cyan tail
                    outline_a = clamp(0.5 - (d_union - 1.9))
                    if outline_a > 0.0:
                        col = blend_over(
                            col,
                            (INK_DARK[0], INK_DARK[1], INK_DARK[2], outline_a * 0.98),
                        )

                    # Tron Cyan tail accent ("yellow leads, cyan trails")
                    tail_a = clamp(0.5 - d_tail)
                    if tail_a > 0.0:
                        col = blend_over(
                            col,
                            (TRON_CYAN[0], TRON_CYAN[1], TRON_CYAN[2], tail_a),
                        )

                    # High-contrast Voltage Yellow chevron body with right-facet highlight
                    body_a = clamp(0.5 - d_arr)
                    if body_a > 0.0:
                        if px >= 14.0:
                            col = blend_over(
                                col,
                                (VOLTAGE_BRIGHT[0], VOLTAGE_BRIGHT[1], VOLTAGE_BRIGHT[2], body_a),
                            )
                        else:
                            col = blend_over(
                                col,
                                (VOLTAGE_YELLOW[0], VOLTAGE_YELLOW[1], VOLTAGE_YELLOW[2], body_a),
                            )

                    for k in range(4):
                        acc[k] += col[k] * (1.0 / 16.0)

            idx = (y * w + x) * 4
            pixels[idx] = int(clamp(acc[0]) * 255 + 0.5)
            pixels[idx + 1] = int(clamp(acc[1]) * 255 + 0.5)
            pixels[idx + 2] = int(clamp(acc[2]) * 255 + 0.5)
            pixels[idx + 3] = int(clamp(acc[3]) * 255 + 0.5)

    write_png_rgba(path, w, h, pixels)


def generate_placeholder_map(path):
    """212x520 dark graphite #0D0E12 Tron-grid backdrop with subtle #1FE0FA / #FFEA19 road accents."""
    w, h = 212, 520
    pixels = bytearray(w * h * 4)

    cx, cy = 106.0, 340.0  # Heading-Up default rider anchor

    # Subtle stylized arterial road accents (Tron Cyan + Voltage Yellow intersections)
    cyan_roads = [
        ((18.0, 480.0), (194.0, 120.0)),
        ((0.0, 268.0), (212.0, 212.0)),
        ((14.0, 130.0), (196.0, 420.0)),
    ]
    yellow_road = ((106.0, 520.0), (106.0, 118.0))

    for y in range(h):
        for x in range(w):
            # Dark graphite #0D0E12 base with subtle radial depth around rider anchor
            dist = math.hypot(x - cx, y - cy)
            radial = clamp(1.0 - dist / 250.0)
            r = 13.0 + 7.0 * radial
            g = 14.0 + 8.0 * radial
            b = 18.0 + 11.0 * radial

            # Crisp Tron tactical grid every 24px (major every 96px)
            dx = abs((x - 106) % 24)
            dy = abs((y - 340) % 24)
            is_minor = (dx == 0) or (dy == 0)

            dx_maj = abs((x - 106) % 96)
            dy_maj = abs((y - 340) % 96)
            is_major = (dx_maj == 0) or (dy_maj == 0)

            if is_minor:
                r, g, b = r + 7.0, g + 10.0, b + 14.0
            if is_major:
                r, g, b = r + 8.0, g + 26.0, b + 34.0

            # Subtle Tron Cyan road vector traces
            for (ax, ay), (bx, by) in cyan_roads:
                d_rd = dist_point_to_segment(x, y, ax, ay, bx, by)
                if d_rd < 2.2:
                    k = clamp(1.0 - d_rd / 2.2) * 0.24
                    r = lerp(r, 31.0, k)
                    g = lerp(g, 224.0, k)
                    b = lerp(b, 250.0, k)

            # Subtle Voltage Yellow primary corridor center-line (dashed ahead of rider)
            d_yr = dist_point_to_segment(x, y, yellow_road[0][0], yellow_road[0][1], yellow_road[1][0], yellow_road[1][1])
            if d_yr < 1.8 and y < 340 and ((y // 8) % 2 == 0):
                k = clamp(1.0 - d_yr / 1.8) * 0.42
                r = lerp(r, 255.0, k)
                g = lerp(g, 234.0, k)
                b = lerp(b, 25.0, k)
            elif d_yr < 1.4 and y >= 340:
                k = clamp(1.0 - d_yr / 1.4) * 0.16
                r = lerp(r, 31.0, k)
                g = lerp(g, 224.0, k)
                b = lerp(b, 250.0, k)

            # Concentric Tron radar rings around (106, 340)
            for rad, is_inner in ((64.0, True), (128.0, False), (192.0, False)):
                ring_d = abs(dist - rad)
                if ring_d < 1.1:
                    k = (1.1 - ring_d) * (0.42 if is_inner else 0.26)
                    if is_inner:
                        r = lerp(r, 255.0, k * 0.45)
                        g = lerp(g, 234.0, k * 0.55)
                        b = lerp(b, 25.0, k * 0.2)
                    else:
                        r = lerp(r, 31.0, k)
                        g = lerp(g, 224.0, k)
                        b = lerp(b, 250.0, k)

            idx = (y * w + x) * 4
            pixels[idx] = int(clamp(r / 255.0) * 255)
            pixels[idx + 1] = int(clamp(g / 255.0) * 255)
            pixels[idx + 2] = int(clamp(b / 255.0) * 255)
            pixels[idx + 3] = 255

    write_png_rgba(path, w, h, pixels)


def main():
    icon_path = os.path.join(COMMON_DIR, "icon.png")
    arrow_path = os.path.join(COMMON_DIR, "rider_arrow.png")
    placeholder_path = os.path.join(COMMON_DIR, "placeholder_map.png")

    generate_icon(icon_path)
    generate_rider_arrow(arrow_path)
    generate_placeholder_map(placeholder_path)

    for p in (icon_path, arrow_path, placeholder_path):
        size = os.path.getsize(p)
        print(f"Generated {os.path.basename(p)}: {size} bytes")


if __name__ == "__main__":
    main()
