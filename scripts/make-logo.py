#!/usr/bin/env python3
"""The logo, from one description: docs/logo.svg, Android's adaptive icon and the iOS app icon.

    scripts/make-logo.py        # macOS: Quick Look renders the PNGs

The app draws the same shape itself, moving (shared/.../ui/Logo.kt); keep the numbers in step.
"""
import math, pathlib, re, shutil, subprocess, tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
RING, RING_W, SPHERE, DOT, REST, GAP = 364, 66, 236, 66, -45, 26
LIME = "#C8F03C"
LIGHT = [(0, "#F6FFD2"), (0.35, LIME), (0.75, "#35B27E"), (1, "#0E5A52")]
BG = ("#1D2416", "#080A05")


def on(r, deg, c=512.0, k=1.0):
    a = math.radians(deg)
    return c + k * r * math.cos(a), c + k * r * math.sin(a)


def shapes(c, k):
    """Ring path, dot centre, light centre and radius, about centre c at scale k."""
    a, b = on(RING, REST + GAP, c, k), on(RING, REST - GAP, c, k)
    ring = f"M{a[0]:.2f},{a[1]:.2f} A{RING * k:.2f},{RING * k:.2f} 0 1 1 {b[0]:.2f},{b[1]:.2f}"
    return ring, on(RING, REST, c, k), on(SPHERE * 0.52, REST, c, k), SPHERE * 1.4 * k


def svg(square: bool) -> str:
    ring, dot, lit, r = shapes(512, 1)
    stops = "".join(f'<stop offset="{o}" stop-color="{c}"/>' for o, c in LIGHT)
    rx = "" if square else ' rx="232"'
    return f'''<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" viewBox="0 0 1024 1024">
  <defs>
    <linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="{BG[0]}"/><stop offset="1" stop-color="{BG[1]}"/></linearGradient>
    <radialGradient id="light" gradientUnits="userSpaceOnUse" cx="{lit[0]:.1f}" cy="{lit[1]:.1f}" r="{r:.1f}">{stops}</radialGradient>
    <radialGradient id="halo" gradientUnits="userSpaceOnUse" cx="{dot[0]:.1f}" cy="{dot[1]:.1f}" r="{DOT * 2.4:.1f}"><stop offset="0" stop-color="#fff" stop-opacity=".45"/><stop offset="1" stop-color="#fff" stop-opacity="0"/></radialGradient>
  </defs>
  <rect width="1024" height="1024"{rx} fill="url(#bg)"/>
  <circle cx="512" cy="512" r="{SPHERE}" fill="url(#light)"/>
  <path d="{ring}" fill="none" stroke="{LIME}" stroke-width="{RING_W}" stroke-linecap="round"/>
  <circle cx="{dot[0]:.1f}" cy="{dot[1]:.1f}" r="{DOT * 2.4:.1f}" fill="url(#halo)"/>
  <circle cx="{dot[0]:.1f}" cy="{dot[1]:.1f}" r="{DOT}" fill="#fff"/>
</svg>
'''


def circle(x, y, r):
    return f"M{x - r:.2f},{y:.2f} a{r:.2f},{r:.2f} 0 1,0 {2 * r:.2f},0 a{r:.2f},{r:.2f} 0 1,0 {-2 * r:.2f},0 z"


def vector(mono: bool) -> str:
    # 108 dp canvas, of which launchers show the middle 72: the ring is 58 dp across.
    k = 58 / (2 * (RING + RING_W / 2))
    ring, dot, lit, r = shapes(54, k)
    items = "".join(f'\n                <item android:offset="{o}" android:color="{c}" />' for o, c in LIGHT)
    ball = f'''    <path android:pathData="{circle(54, 54, SPHERE * k)}">
        <aapt:attr name="android:fillColor">
            <gradient android:type="radial" android:centerX="{lit[0]:.2f}" android:centerY="{lit[1]:.2f}" android:gradientRadius="{r:.2f}">{items}
            </gradient>
        </aapt:attr>
    </path>''' if not mono else f'    <path android:fillColor="#FFFFFF" android:pathData="{circle(54, 54, SPHERE * k)}" />'
    col = "#FFFFFF" if mono else LIME
    return f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Made by scripts/make-logo.py. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android" xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
{ball}
    <path android:strokeColor="{col}" android:strokeWidth="{RING_W * k:.2f}" android:strokeLineCap="round" android:pathData="{ring}" />
    <path android:fillColor="#FFFFFF" android:pathData="{circle(*dot, DOT * k)}" />
</vector>
'''


def png(text: str, out: pathlib.Path, size: int):
    with tempfile.TemporaryDirectory() as t:
        f = pathlib.Path(t) / "logo.svg"
        f.write_text(text)
        subprocess.run(["qlmanage", "-t", "-s", str(size), "-o", t, str(f)], check=True, capture_output=True)
        # App icons may not carry an alpha channel: through a JPEG of the best quality and back drops it.
        subprocess.run(["sips", "-s", "format", "jpeg", "-s", "formatOptions", "100", f"{f}.png", "--out", f"{t}/i.jpg"], check=True, capture_output=True)
        out.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["sips", "-s", "format", "png", f"{t}/i.jpg", "--out", str(out)], check=True, capture_output=True)


res = ROOT / "app/src/main/res"
(ROOT / "docs/logo.svg").write_text(svg(square=False))
(res / "drawable/ic_launcher_foreground.xml").write_text(vector(mono=False))
(res / "drawable/ic_launcher_monochrome.xml").write_text(vector(mono=True))
(res / "drawable/ic_launcher_background.xml").write_text(f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Made by scripts/make-logo.py. -->
<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
    <gradient android:angle="270" android:startColor="{BG[0]}" android:endColor="{BG[1]}" />
</shape>
''')
png(svg(square=True), ROOT / "iosApp/OpenNodal/Assets.xcassets/AppIcon.appiconset/icon-1024.png", 1024)
