"""Draws the Play store graphics from the launcher icon's geometry (ic_launcher_foreground.xml).

Usage: python3 store_graphics.py <output dir>
"""
import sys
from PIL import Image, ImageDraw, ImageFont, ImageChops

INK = (0x15, 0x17, 0x1A)
PAPER = (0xF4, 0xF2, 0xEC)
SS = 4  # supersampling

# Geometry in the launcher icon's 108-unit viewport.
BODY = (36.0, 42.48, 78.48, 66.96)
BODY_R = 12.24
OUTLINE = 2.16
SADDLE = (55.44, 42.48, 69.84, 66.96)
SNOUT = ((40.32, 51.84), (29.52, 54.0), (31.68, 65.52))
SNOUT_W = 7.2
EAR = (46.8, 42.12, 3.96)
LEGS_X = (44.64, 51.84, 65.52, 72.72)
LEGS_Y = (62.64, 75.6)
LEG_W = 5.4
EYE = (42.84, 50.04, 2.016)
# What the drawing covers (with strokes), for laying it out.
BOUNDS = (27.4, 38.16, 79.56, 78.3)


def mascot(img, ox, oy, s):
    """Draws the mascot on [img] with viewport point (x, y) at (ox + x*s, oy + y*s)."""
    d = ImageDraw.Draw(img)

    def X(x): return ox + x * s
    def Y(y): return oy + y * s

    def circle(cx, cy, r, fill):
        d.ellipse((X(cx) - r * s, Y(cy) - r * s, X(cx) + r * s, Y(cy) + r * s), fill=fill)

    half = OUTLINE / 2
    # Body with its outline.
    d.rounded_rectangle((X(BODY[0] - half), Y(BODY[1] - half), X(BODY[2] + half), Y(BODY[3] + half)),
                        radius=(BODY_R + half) * s, fill=INK)
    # Saddle: paper, clipped to the body inside the outline.
    inner = Image.new("L", img.size, 0)
    ImageDraw.Draw(inner).rounded_rectangle(
        (X(BODY[0] + half), Y(BODY[1] + half), X(BODY[2] - half), Y(BODY[3] - half)),
        radius=(BODY_R - half) * s, fill=255)
    band = Image.new("L", img.size, 0)
    ImageDraw.Draw(band).rectangle((X(SADDLE[0]), Y(SADDLE[1]), X(SADDLE[2]), Y(SADDLE[3])), fill=255)
    img.paste(Image.new("RGB", img.size, PAPER), (0, 0), ImageChops.multiply(inner, band))
    d = ImageDraw.Draw(img)
    # Snout: a quadratic curve with a round stroke.
    (x0, y0), (x1, y1), (x2, y2) = SNOUT
    n = 400
    for i in range(n + 1):
        t = i / n
        x = (1 - t) ** 2 * x0 + 2 * (1 - t) * t * x1 + t ** 2 * x2
        y = (1 - t) ** 2 * y0 + 2 * (1 - t) * t * y1 + t ** 2 * y2
        circle(x, y, SNOUT_W / 2, INK)
    # Ear.
    circle(EAR[0], EAR[1], EAR[2], INK)
    # Legs: round-capped lines.
    for lx in LEGS_X:
        d.rectangle((X(lx - LEG_W / 2), Y(LEGS_Y[0]), X(lx + LEG_W / 2), Y(LEGS_Y[1])), fill=INK)
        circle(lx, LEGS_Y[0], LEG_W / 2, INK)
        circle(lx, LEGS_Y[1], LEG_W / 2, INK)
    # Eye.
    circle(EYE[0], EYE[1], EYE[2], PAPER)


def icon(path, size=512):
    big = Image.new("RGB", (size * SS, size * SS), PAPER)
    s = size * SS / 72.0  # the launcher shows the inner 72 of the 108 viewport
    mascot(big, -18 * s, -18 * s, s)
    big.resize((size, size), Image.LANCZOS).convert("RGBA").save(path)


def feature(path, w=1024, h=500):
    W, H = w * SS, h * SS
    big = Image.new("RGB", (W, H), PAPER)
    d = ImageDraw.Draw(big)
    noto = "/usr/share/fonts/truetype/noto/"
    title = ImageFont.truetype(noto + "NotoSansDisplay-Bold.ttf", 150 * SS)
    sub = ImageFont.truetype(noto + "NotoSans-Regular.ttf", 44 * SS)

    s = 6.4 * SS
    mw = (BOUNDS[2] - BOUNDS[0]) * s
    mh = (BOUNDS[3] - BOUNDS[1]) * s
    gap = 64 * SS
    tb = d.textbbox((0, 0), "Tapir", font=title)
    sb = d.textbbox((0, 0), "Phone Agent", font=sub)
    tw, th = tb[2] - tb[0], tb[3] - tb[1]
    sw, sh = sb[2] - sb[0], sb[3] - sb[1]
    line_gap = 30 * SS
    text_w = max(tw, sw)
    text_h = th + line_gap + sh

    total = mw + gap + text_w
    left = (W - total) / 2
    my = (H - mh) / 2
    mascot(big, left - BOUNDS[0] * s, my - BOUNDS[1] * s, s)
    d = ImageDraw.Draw(big)
    tx = left + mw + gap
    ty = (H - text_h) / 2
    d.text((tx - tb[0], ty - tb[1]), "Tapir", font=title, fill=INK)
    d.text((tx - sb[0] + 4 * SS, ty + th + line_gap - sb[1]), "Phone Agent", font=sub, fill=(0x55, 0x58, 0x5C))
    big.resize((w, h), Image.LANCZOS).save(path)  # RGB: the feature graphic must have no alpha


if __name__ == "__main__":
    out = sys.argv[1].rstrip("/")
    icon(out + "/play-icon-512.png")
    feature(out + "/feature-graphic-1024x500.png")
    print("written to", out)
