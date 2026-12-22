#!/usr/bin/env python3
"""Real captures that once went wrong, stitched again and checked against what
they should look like. Each testdata/regression/<name>/ is a session (frames
downscaled to 1600 px, as the app's Small export) plus:

  expect.json   what a correct stitch of it must satisfy (see README.md there)
  expected.jpg  the full sphere at 1024x512, black where nothing was captured

    scripts/real-sessions.py                 check every session (exit 1 on failure)
    scripts/real-sessions.py --update NAME   rewrite NAME's expected.jpg from the current stitcher
                                             and print the measured values for expect.json
"""
import argparse
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

import cv2
import numpy as np

ROOT = pathlib.Path(__file__).resolve().parent.parent
CLI = pathlib.Path(os.environ.get("OPENNODAL_CLI", ROOT / "build/core/opennodal"))
SETS = ROOT / "testdata/regression"
CANVAS = (1024, 512)
BLACK = 24  # sum of 8-bit channels below which a canvas pixel counts as uncovered


def stitch(src: pathlib.Path, width: int, work: pathlib.Path):
    """Stitches a copy of the session (no caches written into the repo); returns (report, pano path)."""
    d = work / "session"
    shutil.copytree(src, d, ignore=shutil.ignore_patterns("expect.json", "expected.jpg", "*.feat",
                                                          "alignment.json", "pano.jpg", "preview.jpg"))
    out = work / "pano.jpg"
    # OS_SEAM_EVAL: the report also says how far apart the frames still are at the seams.
    p = subprocess.run([str(CLI), "stitch", str(d), str(out), "--width", str(width)] + os.environ.get("OS_STITCH_FLAGS", "").split(),
                       capture_output=True, text=True, env={**os.environ, "OS_SEAM_EVAL": "1"})
    last = (p.stdout.strip().splitlines() or [""])[-1]
    try:
        report = json.loads(last)
    except json.JSONDecodeError:
        report = {"ok": False, "error": f"no report (exit {p.returncode}): {(p.stderr or last)[-200:]}"}
    if report.get("error"):
        report["error"] = " ".join(str(report["error"]).split())
    return report, out


def full_canvas(pano: pathlib.Path, out: dict) -> np.ndarray:
    """The cropped panorama placed in its full sphere, at CANVAS size."""
    img = cv2.imread(str(pano), cv2.IMREAD_COLOR)
    W, H = out["width"], out["height"]
    canvas = np.zeros((H, W, 3), np.uint8)
    x, y = out["cropped_left"], out["cropped_top"]
    canvas[y:y + img.shape[0], x:x + img.shape[1]] = img
    return cv2.resize(canvas, CANVAS, interpolation=cv2.INTER_AREA)


def cube_black(pano: pathlib.Path, work: pathlib.Path) -> dict:
    """Fraction of each cube face the viewer would show black (os_equirect_to_cube, as the app)."""
    prefix = work / "cube_"
    subprocess.run([str(CLI), "cube", str(pano), "128", str(prefix)], check=True, capture_output=True)
    res = {}
    for face in ["px", "nx", "py", "ny", "pz", "nz"]:
        f = cv2.imread(f"{prefix}{face}.jpg", cv2.IMREAD_COLOR).astype(int)
        res[face] = float(np.mean(f.sum(axis=2) < BLACK))
    return res


def session_scale(src: pathlib.Path) -> float:
    """Session pixels per stored-frame pixel (the frames here are downscaled)."""
    s = json.loads((src / "session.json").read_text())
    h = cv2.imread(str(src / s["frames"][0]["file"]), cv2.IMREAD_COLOR).shape[0]
    return s["camera"]["image_height"] / h


def measure(report: dict, pano: pathlib.Path, work: pathlib.Path, scale: float) -> dict:
    out = report["output"]
    W, H = out["width"], out["height"]
    frames = report.get("frames", [])
    return {
        "frames_registered": sum(1 for f in frames if f.get("matches", 0) > 0),
        "frames_flagged": sum(1 for f in frames if f.get("flagged")),
        "max_rms_deg": max((f.get("rms_deg", 0) for f in frames), default=0),
        # In the session's (full-size) pixels, comparable with session.json's camera.
        "focal_px": report.get("intrinsics", {}).get("focal_px", 0) * scale,
        "partial_circle": bool(report.get("partial_circle", False)),
        "yaw_span_deg": out["cropped_width"] / W * 360,
        "top_pitch_deg": 90 - out["cropped_top"] / H * 180,
        "bottom_pitch_deg": 90 - (out["cropped_top"] + out["cropped_height"]) / H * 180,
        "cube_black": cube_black(pano, work),
        # How far apart overlapping frames still were before the parallax
        # correction (mean optical flow over the overlaps, seam-canvas pixels).
        "seam_flow_px": report.get("deghost", {}).get("main", {}).get("mean_flow_px"),
        # What is left at the seams themselves after the correction, as blended:
        # mean flow across the seam lines, and the fraction off by more than 1.5 px.
        "seam_error_px": report.get("seam_error", {}).get("mean_px"),
        "seam_broken_frac": report.get("seam_error", {}).get("broken_frac"),
    }


def compare(canvas: np.ndarray, expected: np.ndarray) -> dict:
    a, b = canvas.astype(int), expected.astype(int)
    ca, cb = a.sum(axis=2) >= BLACK, b.sum(axis=2) >= BLACK
    union = np.logical_or(ca, cb).sum()
    both = np.logical_and(ca, cb)
    iou = both.sum() / union if union else 1.0
    mad = float(np.abs(a - b)[both].mean()) if both.any() else 255.0
    return {"coverage_iou": float(iou), "mean_abs_diff": mad}


def within(v, rng) -> bool:
    lo, hi = rng
    return (lo is None or v >= lo) and (hi is None or v <= hi)


def check(name: str, exp: dict, m: dict, cmp: dict | None, report: dict) -> list[str]:
    e = exp["expect"]
    bad = []
    if report.get("ok") != e.get("ok", True):
        return [f"ok is {report.get('ok')}: {report.get('error', '')}"]
    if not report.get("ok"):
        return bad
    if m["frames_registered"] < e["min_frames_registered"]:
        bad.append(f"{m['frames_registered']} frames registered, want >= {e['min_frames_registered']}")
    if m["frames_flagged"] > e["max_frames_flagged"]:
        bad.append(f"{m['frames_flagged']} frames flagged, want <= {e['max_frames_flagged']}")
    if m["max_rms_deg"] > e["max_rms_deg"]:
        bad.append(f"max frame rms {m['max_rms_deg']:.3f} deg, want <= {e['max_rms_deg']}")
    if "partial_circle" in e and m["partial_circle"] != e["partial_circle"]:
        bad.append(f"partial_circle {m['partial_circle']}, want {e['partial_circle']}")
    for k in ["focal_px", "yaw_span_deg", "top_pitch_deg", "bottom_pitch_deg"]:
        if k in e and not within(m[k], e[k]):
            bad.append(f"{k} {m[k]:.1f}, want {e[k]}")
    if "max_seam_flow_px" in e:
        v = m.get("seam_flow_px")
        if v is None or v > e["max_seam_flow_px"]:
            bad.append(f"seam flow {v} px, want <= {e['max_seam_flow_px']}")
    for k, want in [("seam_error_px", "max_seam_error_px"), ("seam_broken_frac", "max_seam_broken_frac")]:
        if want in e:
            v = m.get(k)
            if v is None or v > e[want]:
                bad.append(f"{k} {v}, want <= {e[want]}")
    for face, rng in e.get("cube_black", {}).items():
        if not within(m["cube_black"][face], rng):
            bad.append(f"cube face {face} {m['cube_black'][face]:.2f} black, want {rng}")
    ref = e.get("reference")
    if ref and cmp is not None:
        if cmp["coverage_iou"] < ref["min_coverage_iou"]:
            bad.append(f"coverage IoU vs expected.jpg {cmp['coverage_iou']:.3f}, want >= {ref['min_coverage_iou']}")
        if cmp["mean_abs_diff"] > ref["max_mean_abs_diff"]:
            bad.append(f"mean abs diff vs expected.jpg {cmp['mean_abs_diff']:.1f}, want <= {ref['max_mean_abs_diff']}")
    return bad


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--update", metavar="NAME", help="rewrite this session's expected.jpg and print its measurements")
    ap.add_argument("--only", metavar="NAME", help="check just this session")
    args = ap.parse_args()
    if not CLI.exists():
        print(f"{CLI} missing: build the core first (scripts/ci-core.sh)")
        return 1
    sessions = sorted(p.parent for p in SETS.glob("*/expect.json"))
    if args.update or args.only:
        sessions = [s for s in sessions if s.name == (args.update or args.only)]
        if not sessions:
            print(f"no session {args.update or args.only} in {SETS}")
            return 1
    if not sessions:
        print(f"no real-capture cases in {SETS} (they are not in git: see its README)")
        return 0
    failures = 0
    print("| Session | Result | Frames | Yaw span | Pitch | Focal | IoU | Diff | Problems |")
    print("| --- | --- | --- | --- | --- | --- | --- | --- | --- |")
    for s in sessions:
        exp = json.loads((s / "expect.json").read_text())
        with tempfile.TemporaryDirectory() as tmp:
            work = pathlib.Path(tmp)
            report, pano = stitch(s, exp.get("width", 8192), work)
            m = cmp = None
            if report.get("ok"):
                m = measure(report, pano, work, session_scale(s))
                canvas = full_canvas(pano, report["output"])
                if args.update:
                    cv2.imwrite(str(s / "expected.jpg"), canvas, [cv2.IMWRITE_JPEG_QUALITY, 85])
                    print(json.dumps(m, indent=2))
                ref = s / "expected.jpg"
                if ref.exists():
                    cmp = compare(canvas, cv2.imread(str(ref), cv2.IMREAD_COLOR))
            bad = check(s.name, exp, m or {}, cmp, report)
        failures += bool(bad)
        if m:
            row = (f"| {s.name} | {'FAIL' if bad else 'ok'} | {m['frames_registered']} ({m['frames_flagged']} flagged) "
                   f"| {m['yaw_span_deg']:.0f}° | {m['top_pitch_deg']:+.0f}° to {m['bottom_pitch_deg']:+.0f}° "
                   f"| {m['focal_px']:.0f} | {cmp['coverage_iou'] if cmp else float('nan'):.3f} "
                   f"| {cmp['mean_abs_diff'] if cmp else float('nan'):.1f} | {'; '.join(bad)} |")
        else:
            row = f"| {s.name} | {'FAIL' if bad else 'ok'} | | | | | | | {'; '.join(bad) or report.get('error', '')} |"
        print(row, flush=True)
    if failures:
        print(f"\n{failures} of {len(sessions)} real sessions FAILED")
        return 1
    print(f"\nreal sessions OK ({len(sessions)})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
