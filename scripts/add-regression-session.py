#!/usr/bin/env python3
"""Turns a captured session into a regression case under testdata/regression/.

    scripts/add-regression-session.py SRC NAME

SRC is a session directory: pulled from a phone with
    adb exec-out run-as com.saschah.opennodal.dev tar -C files/sessions/<id> -cf - . | tar -C SRC -xf -
or an unzipped Export (either size). Frames are re-encoded upright at 1600 px on the
long side (the core rescales the intrinsics), log.txt is kept and sensors.csv is
gzipped; caches, panoramas and reports are left out. Then it stitches the case,
writes expected.jpg and prints what it measured: put ranges around those numbers
in expect.json (see testdata/regression/README.md) and say what went wrong.
"""
import gzip
import json
import pathlib
import shutil
import subprocess
import sys

import cv2

ROOT = pathlib.Path(__file__).resolve().parent.parent
MAX_DIM = 1600


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    src = pathlib.Path(sys.argv[1])
    if not (src / "session.json").exists() and len(list(src.glob("*/session.json"))) == 1:
        src = next(src.glob("*/session.json")).parent  # an unzipped Export has one directory inside
    dst = ROOT / "testdata/regression" / sys.argv[2]
    if dst.exists():
        print(f"{dst} exists already")
        return 1
    session = json.loads((src / "session.json").read_text())
    (dst / "frames").mkdir(parents=True)
    for f in session["frames"]:
        img = cv2.imread(str(src / f["file"]), cv2.IMREAD_COLOR)  # applies the EXIF orientation
        h, w = img.shape[:2]
        s = min(1.0, MAX_DIM / max(w, h))
        if s < 1:
            img = cv2.resize(img, (round(w * s), round(h * s)), interpolation=cv2.INTER_AREA)
        cv2.imwrite(str(dst / f["file"]), img, [cv2.IMWRITE_JPEG_QUALITY, 90])
    shutil.copy(src / "session.json", dst / "session.json")
    if (src / "log.txt").exists():
        shutil.copy(src / "log.txt", dst / "log.txt")
    for csv in src.glob("sensors*.csv"):
        with open(csv, "rb") as i, gzip.open(dst / (csv.name + ".gz"), "wb", 9) as o:
            o.write(i.read())
    (dst / "expect.json").write_text(json.dumps({
        "source": "TODO: device, how it was captured, which frames",
        "regressions": ["TODO: what went wrong with this capture, and the commit that fixed it"],
        "width": 8192,
        "expect": {"ok": True, "min_frames_registered": 0, "max_frames_flagged": 99, "max_rms_deg": 99},
    }, indent=2) + "\n")
    size = sum(p.stat().st_size for p in dst.rglob("*") if p.is_file())
    print(f"{dst}: {len(session['frames'])} frames, {size / 1e6:.1f} MB")
    return subprocess.call([sys.executable, str(ROOT / "scripts/real-sessions.py"), "--update", dst.name])


if __name__ == "__main__":
    sys.exit(main())
