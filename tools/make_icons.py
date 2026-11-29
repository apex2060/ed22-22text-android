#!/usr/bin/env python3
"""Builds every 22 Text icon from branding/22text-logo.png (square, white background) and wires them in.

  python3 tools/make_icons.py            # Android mipmaps + adaptive/round icon + in-app logo
  python3 tools/make_icons.py --ico OUT  # also a Windows .ico (16-256 px) for the desktop app

Idempotent: re-running with a new logo just regenerates the files.
"""
import os, re, sys
from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, 'branding', '22text-logo.png')
RES = os.path.join(ROOT, 'app', 'src', 'main', 'res')
DENS = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}
SAFE = 66 / 108  # adaptive icon safe zone (diameter) inside the 108dp layer


def on_white(img):
    img = img.convert('RGBA')
    bg = Image.new('RGBA', img.size, (255, 255, 255, 255))
    bg.alpha_composite(img)
    return bg


def write(path, img):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.save(path, optimize=True)


def main():
    logo = Image.open(SRC)
    if logo.width != logo.height:
        raise SystemExit('logo must be square, got %sx%s' % logo.size)
    full = on_white(logo)
    for d, k in DENS.items():
        legacy = round(48 * k)
        write(os.path.join(RES, 'mipmap-' + d, 'ic_launcher.png'), full.resize((legacy, legacy), Image.LANCZOS).convert('RGB'))
        mask = Image.new('L', (legacy * 4, legacy * 4), 0)
        ImageDraw.Draw(mask).ellipse((0, 0, legacy * 4 - 1, legacy * 4 - 1), fill=255)
        rnd = Image.new('RGBA', (legacy, legacy), (0, 0, 0, 0))
        rnd.paste(full.resize((legacy, legacy), Image.LANCZOS), (0, 0), mask.resize((legacy, legacy), Image.LANCZOS))
        write(os.path.join(RES, 'mipmap-' + d, 'ic_launcher_round.png'), rnd)
        layer = round(108 * k)
        inner = round(layer * SAFE)
        fg = Image.new('RGBA', (layer, layer), (255, 255, 255, 0))
        fg.alpha_composite(logo.convert('RGBA').resize((inner, inner), Image.LANCZOS), ((layer - inner) // 2, (layer - inner) // 2))
        write(os.path.join(RES, 'mipmap-' + d, 'ic_launcher_foreground.png'), fg)
    anydpi = os.path.join(RES, 'mipmap-anydpi-v26')
    os.makedirs(anydpi, exist_ok=True)
    xml = ('<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
           '    <background android:drawable="@color/ic_launcher_background" />\n'
           '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n</adaptive-icon>\n')
    for n in ('ic_launcher.xml', 'ic_launcher_round.xml'):
        open(os.path.join(anydpi, n), 'w').write(xml)
    open(os.path.join(RES, 'values', 'ic_launcher_background.xml'), 'w').write(
        '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#FFFFFF</color>\n</resources>\n')
    old = os.path.join(RES, 'drawable', 'ic_launcher.xml')
    if os.path.exists(old):
        os.remove(old)
    man = os.path.join(ROOT, 'app', 'src', 'main', 'AndroidManifest.xml')
    s = open(man).read()
    s = s.replace('android:icon="@drawable/ic_launcher"', 'android:icon="@mipmap/ic_launcher"')
    s = s.replace('android:roundIcon="@drawable/ic_launcher"', 'android:roundIcon="@mipmap/ic_launcher_round"')
    open(man, 'w').write(s)
    if '--ico' in sys.argv:
        out = sys.argv[sys.argv.index('--ico') + 1]
        os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
        full.convert('RGBA').save(out, sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
        print('ico:', out)
    print('icons written')


if __name__ == '__main__':
    main()
