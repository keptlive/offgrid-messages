#!/usr/bin/env python3
"""
Generates Play Store / F-Droid 512x512 icon (store/icon-512.png & fastlane icon.png)
and Wear OS Tile preview (res/drawable-nodpi/tile_preview.png) using pure Python stdlib.
"""
import math
import os
import shutil
import struct
import zlib


def write_png(path: str, w: int, h: int, rgba: bytearray):
    os.makedirs(os.path.dirname(path), exist_ok=True)

    def chunk(tag: bytes, data: bytes) -> bytes:
        return (
            struct.pack(">I", len(data))
            + tag
            + data
            + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
        )

    raw = bytearray()
    stride = w * 4
    for y in range(h):
        raw.append(0)
        raw.extend(rgba[y * stride : (y + 1) * stride])
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)
    png = (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(bytes(raw), 9))
        + chunk(b"IEND", b"")
    )
    with open(path, "wb") as f:
        f.write(png)


def dist_seg(px: float, py: float, x1: float, y1: float, x2: float, y2: float) -> float:
    dx, dy = x2 - x1, y2 - y1
    l2 = dx * dx + dy * dy
    if l2 == 0.0:
        return math.hypot(px - x1, py - y1)
    t = max(0.0, min(1.0, ((px - x1) * dx + (py - y1) * dy) / l2))
    return math.hypot(px - (x1 + t * dx), py - (y1 + t * dy))


def dist_arc(px: float, py: float, cx: float, cy: float, radius: float, ang_min: float, ang_max: float) -> float:
    dx, dy = px - cx, py - cy
    ang = math.atan2(dy, dx)
    mid = 0.5 * (ang_min + ang_max)
    half = 0.5 * (ang_max - ang_min)
    diff = (ang - mid + math.pi) % (2.0 * math.pi) - math.pi
    if abs(diff) <= half:
        return abs(math.hypot(dx, dy) - radius)
    ax1, ay1 = cx + radius * math.cos(ang_min), cy + radius * math.sin(ang_min)
    ax2, ay2 = cx + radius * math.cos(ang_max), cy + radius * math.sin(ang_max)
    return min(math.hypot(px - ax1, py - ay1), math.hypot(px - ax2, py - ay2))


def dist_rounded_rect(px: float, py: float, cx: float, cy: float, hw: float, hh: float, r: float) -> float:
    qx = abs(px - cx) - (hw - r)
    qy = abs(py - cy) - (hh - r)
    return math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - r


def dist_triangle(px: float, py: float, x1: float, y1: float, x2: float, y2: float, x3: float, y3: float) -> float:
    """Signed distance to triangle (negative inside, positive outside)."""
    def edge_side(ax, ay, bx, by):
        return (px - bx) * (ay - by) - (ax - bx) * (py - by)

    s1 = edge_side(x1, y1, x2, y2)
    s2 = edge_side(x2, y2, x3, y3)
    s3 = edge_side(x3, y3, x1, y1)
    inside = (s1 >= 0 and s2 >= 0 and s3 >= 0) or (s1 <= 0 and s2 <= 0 and s3 <= 0)
    d = min(
        dist_seg(px, py, x1, y1, x2, y2),
        dist_seg(px, py, x2, y2, x3, y3),
        dist_seg(px, py, x3, y3, x1, y1),
    )
    return -d if inside else d


def blend(buf: bytearray, idx: int, r: int, g: int, b: int, a: float):
    if a <= 0.0:
        return
    a = min(1.0, a)
    inv = 1.0 - a
    buf[idx] = int(round(buf[idx] * inv + r * a))
    buf[idx + 1] = int(round(buf[idx + 1] * inv + g * a))
    buf[idx + 2] = int(round(buf[idx + 2] * inv + b * a))
    buf[idx + 3] = 255


def render_icon(out_path: str, fastlane_path: str, size: int = 512):
    buf = bytearray(size * size * 4)
    # Deep midnight background (#0B131D) matching iWear dark studio family
    for i in range(0, len(buf), 4):
        buf[i], buf[i + 1], buf[i + 2], buf[i + 3] = 11, 19, 29, 255

    s = size / 108.0
    cx = cy = 54.0 * s

    # Radio arc origin sits near top-right corner of the speech bubble
    ax = 70.0 * s
    ay = 38.0 * s
    ang_min = math.radians(-82.0)
    ang_max = math.radians(-8.0)

    for y in range(size):
        py = y + 0.5
        for x in range(size):
            px = x + 0.5
            idx = (y * size + x) * 4

            # Subtle inner cyan-blue studio glow behind speech bubble
            dist_c = math.hypot(px - cx, py - cy)
            if dist_c < 44.0 * s:
                glow = max(0.0, 1.0 - dist_c / (44.0 * s))
                blend(buf, idx, 24, 62, 108, 0.34 * glow * glow)

            # Subtle outer studio bezel ring (#1D354A)
            dr = abs(dist_c - 45.0 * s)
            if dr < 2.2 * s:
                aa = max(0.0, min(1.0, (1.4 * s - dr) / (0.8 * s) + 0.5))
                blend(buf, idx, 29, 53, 74, aa)

            # Speech bubble body + lower-left tail (union via min SDF)
            d_rect = dist_rounded_rect(px, py, 51.0 * s, 52.0 * s, 27.0 * s, 18.0 * s, 11.5 * s)
            d_tail = dist_triangle(px, py, 33.0 * s, 66.0 * s, 47.0 * s, 69.0 * s, 31.0 * s, 79.5 * s)
            d_bubble = min(d_rect, d_tail)
            if d_bubble < 1.5:
                aa = max(0.0, min(1.0, 0.5 - d_bubble))
                # Subtle vertical gradient from vibrant cyan-blue (#2563EB) to bright cyan-teal (#0EA5E9)
                t = max(0.0, min(1.0, (py - 34.0 * s) / (44.0 * s)))
                br = int(round(37 * (1.0 - t) + 16 * t))
                bg = int(round(99 * (1.0 - t) + 158 * t))
                bb = int(round(235 * (1.0 - t) + 228 * t))
                blend(buf, idx, br, bg, bb, aa)

            # Message lines inside bubble
            d_l1 = dist_seg(px, py, 36.5 * s, 47.5 * s, 64.5 * s, 47.5 * s)
            hw_l = 2.25 * s
            if d_l1 < hw_l + 1.5:
                blend(buf, idx, 244, 247, 251, max(0.0, min(1.0, hw_l + 0.5 - d_l1)))

            d_l2 = dist_seg(px, py, 36.5 * s, 57.5 * s, 55.0 * s, 57.5 * s)
            if d_l2 < hw_l + 1.5:
                blend(buf, idx, 186, 230, 253, max(0.0, min(1.0, hw_l + 0.5 - d_l2)))

            # Subtle emerald + cyan LoRa radio wave arcs at top-right
            d_a1 = dist_arc(px, py, ax, ay, 13.5 * s, ang_min, ang_max)
            hw_a1 = 1.9 * s
            if d_a1 < hw_a1 + 1.5:
                blend(buf, idx, 52, 211, 153, max(0.0, min(1.0, hw_a1 + 0.5 - d_a1)))

            d_a2 = dist_arc(px, py, ax, ay, 20.5 * s, ang_min, ang_max)
            hw_a2 = 1.75 * s
            if d_a2 < hw_a2 + 1.5:
                blend(buf, idx, 56, 189, 248, max(0.0, min(1.0, hw_a2 + 0.5 - d_a2)))

    write_png(out_path, size, size, buf)
    os.makedirs(os.path.dirname(fastlane_path), exist_ok=True)
    shutil.copyfile(out_path, fastlane_path)
    print(f"RENDERED_ICON: {out_path} ({os.path.getsize(out_path)} bytes)")
    print(f"COPIED_FASTLANE_ICON: {fastlane_path}")


def render_tile_preview(out_path: str, size: int = 384):
    """Renders a crisp circular Wear OS Tile preview for OffGrid Messages on #000000 black."""
    buf = bytearray(size * size * 4)
    for i in range(0, len(buf), 4):
        buf[i], buf[i + 1], buf[i + 2], buf[i + 3] = 0, 0, 0, 255

    s = size / 384.0
    cx = cy = 192.0 * s

    for y in range(size):
        py = y + 0.5
        for x in range(size):
            px = x + 0.5
            idx = (y * size + x) * 4

            # Subtle circular watch bezel outline
            dr = abs(math.hypot(px - cx, py - cy) - 186.0 * s)
            if dr < 2.2 * s:
                blend(buf, idx, 38, 53, 71, max(0.0, min(1.0, 1.4 * s - dr + 0.5)))

            # Mini speech bubble + emerald radio arc emblem at top (cx, 82)
            by = 82.0 * s
            d_b = min(
                dist_rounded_rect(px, py, cx - 2.0 * s, by, 23.0 * s, 15.0 * s, 9.5 * s),
                dist_triangle(px, py, cx - 16.0 * s, by + 11.0 * s, cx - 6.0 * s, by + 13.0 * s,
                              cx - 18.0 * s, by + 22.0 * s),
            )
            if d_b < 1.2:
                blend(buf, idx, 37, 99, 235, max(0.0, min(1.0, 0.5 - d_b)))

            d_ml1 = dist_seg(px, py, cx - 13.0 * s, by - 3.5 * s, cx + 9.0 * s, by - 3.5 * s)
            if d_ml1 < 2.6 * s:
                blend(buf, idx, 244, 247, 251, max(0.0, min(1.0, 1.8 * s - d_ml1 + 0.5)))
            d_ml2 = dist_seg(px, py, cx - 13.0 * s, by + 4.5 * s, cx + 2.0 * s, by + 4.5 * s)
            if d_ml2 < 2.6 * s:
                blend(buf, idx, 186, 230, 253, max(0.0, min(1.0, 1.8 * s - d_ml2 + 0.5)))

            d_arc = dist_arc(px, py, cx + 15.0 * s, by - 10.0 * s, 12.0 * s,
                             math.radians(-82.0), math.radians(-8.0))
            if d_arc < 2.8 * s:
                blend(buf, idx, 52, 211, 153, max(0.0, min(1.0, 2.0 * s - d_arc + 0.5)))

            # Title bar ("OffGrid Messages") + blue unread pill badge
            d_t1 = dist_rounded_rect(px, py, cx, 134.0 * s, 74.0 * s, 6.0 * s, 6.0 * s)
            if d_t1 < 1.2:
                blend(buf, idx, 244, 247, 251, max(0.0, min(1.0, 0.5 - d_t1)))

            d_badge = dist_rounded_rect(px, py, cx, 158.0 * s, 36.0 * s, 10.0 * s, 10.0 * s)
            if d_badge < 1.2:
                blend(buf, idx, 37, 99, 235, max(0.0, min(1.0, 0.5 - d_badge)))
            d_badge_txt = dist_rounded_rect(px, py, cx, 158.0 * s, 21.0 * s, 3.2 * s, 3.2 * s)
            if d_badge_txt < 1.2:
                blend(buf, idx, 244, 247, 251, max(0.0, min(1.0, 0.5 - d_badge_txt)))

            # Primary Messages Blue CTA Pill ("Town Channel")
            d_cta = dist_rounded_rect(px, py, cx, 214.0 * s, 114.0 * s, 27.0 * s, 27.0 * s)
            if d_cta < 1.2:
                blend(buf, idx, 37, 99, 235, max(0.0, min(1.0, 0.5 - d_cta)))
            d_cta_lbl = dist_rounded_rect(px, py, cx, 214.0 * s, 54.0 * s, 5.2 * s, 5.2 * s)
            if d_cta_lbl < 1.2:
                blend(buf, idx, 244, 247, 251, max(0.0, min(1.0, 0.5 - d_cta_lbl)))

            # Secondary Row: Top 2 Pinned Contacts pills
            d_left = dist_rounded_rect(px, py, cx - 58.0 * s, 276.0 * s, 53.0 * s, 24.0 * s, 24.0 * s)
            if d_left < 1.2:
                blend(buf, idx, 31, 42, 56, max(0.0, min(1.0, 0.5 - d_left)))
            d_left_lbl = dist_rounded_rect(px, py, cx - 58.0 * s, 276.0 * s, 26.0 * s, 4.5 * s, 4.5 * s)
            if d_left_lbl < 1.2:
                blend(buf, idx, 56, 189, 248, max(0.0, min(1.0, 0.5 - d_left_lbl)))

            d_right = dist_rounded_rect(px, py, cx + 58.0 * s, 276.0 * s, 53.0 * s, 24.0 * s, 24.0 * s)
            if d_right < 1.2:
                blend(buf, idx, 21, 28, 38, max(0.0, min(1.0, 0.5 - d_right)))
            d_right_lbl = dist_rounded_rect(px, py, cx + 58.0 * s, 276.0 * s, 24.0 * s, 4.5 * s, 4.5 * s)
            if d_right_lbl < 1.2:
                blend(buf, idx, 244, 247, 251, max(0.0, min(1.0, 0.5 - d_right_lbl)))

    write_png(out_path, size, size, buf)
    print(f"RENDERED_TILE_PREVIEW: {out_path} ({os.path.getsize(out_path)} bytes)")


if __name__ == "__main__":
    base = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    render_icon(
        os.path.join(base, "store", "icon-512.png"),
        os.path.join(base, "fastlane", "metadata", "android", "en-US", "images", "icon.png"),
        512,
    )
    render_tile_preview(os.path.join(base, "res", "drawable-nodpi", "tile_preview.png"), 384)
