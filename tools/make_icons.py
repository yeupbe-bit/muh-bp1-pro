#!/usr/bin/env python3
"""Make the launcher icons from the owner's logo (bp1prologo.png).

Run from the repository root:

    python tools/make_icons.py

The logo is scaled with Lanczos resampling, the transparent background is
kept, and the case gets about 10% padding on each side so round and squircle
launcher masks do not cut it. Needs Pillow (pip install pillow).
"""
import os
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "bp1prologo.png")
OUT = {
    48: "src/main/res/mipmap-mdpi/ic_launcher.png",
    72: "src/main/res/mipmap-hdpi/ic_launcher.png",
    96: "src/main/res/mipmap-xhdpi/ic_launcher.png",
    144: "src/main/res/mipmap-xxhdpi/ic_launcher.png",
    192: "src/main/res/mipmap-xxxhdpi/ic_launcher.png",
    512: "icon/ic_launcher-512.png",
}
PADDING = 0.10  # each side, part of the icon size


def resize_rgba(im, size):
    """Resize with Lanczos on premultiplied alpha, so edges stay clean."""
    r, g, b, a = im.split()
    a_small = a.resize(size, Image.LANCZOS)
    w, h = size
    ad = a_small.load()
    out = []
    for ch in (r, g, b):
        prem = Image.merge("LA", (ch, a)).resize(size, Image.LANCZOS)
        pd = prem.getchannel("L").load()
        chan = Image.new("L", size, 0)
        d = chan.load()
        for y in range(h):
            for x in range(w):
                av = ad[x, y]
                if av == 0:
                    d[x, y] = 0
                else:
                    v = pd[x, y] * 255 // av
                    d[x, y] = 255 if v > 255 else v
        out.append(chan)
    return Image.merge("RGBA", (out[0], out[1], out[2], a_small))


def make_icon(src, size):
    im = src.convert("RGBA")
    im = im.crop(im.getchannel("A").getbbox())
    inner = max(1, round(size * (1 - 2 * PADDING)))
    bw, bh = im.size
    scale = inner / max(bw, bh)
    tw, th = max(1, round(bw * scale)), max(1, round(bh * scale))
    small = resize_rgba(im, (tw, th))
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    canvas.alpha_composite(small, ((size - tw) // 2, (size - th) // 2))
    return canvas


def main():
    src = Image.open(SRC)
    for size, rel in sorted(OUT.items()):
        path = os.path.join(ROOT, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        icon = make_icon(src, size)
        icon.save(path, "PNG", optimize=True)
        print(f"{rel}: {icon.size[0]}x{icon.size[1]}")


if __name__ == "__main__":
    main()
