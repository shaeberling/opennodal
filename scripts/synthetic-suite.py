#!/usr/bin/env python3
"""Runs synthetic capture scenarios through the stitcher and scores them.

Usage: scripts/synthetic-suite.py [--width 4096] [--only name] [--cli build/core/opensphere]
Writes testdata/out/suite/<scenario>/ and prints a Markdown table (also saved
as testdata/out/suite/results.md).
"""
import argparse, json, os, shutil, subprocess, sys, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCENES = os.path.join(ROOT, "testdata", "scenes")

SCENARIOS = [
    ("urban baseline", "canary_wharf", [], []),
    ("indoor studio", "brown_photostudio_02", [], []),
    ("indoor high contrast", "fireplace", [], []),
    ("nature", "lilienstein", [], []),
    ("pure sky", "kloofendal_48d_partly_cloudy_puresky", [], []),
    ("exposure steps 1 EV", "canary_wharf", ["--exposure-ev", "1.0"], []),
    ("IMU pessimistic (2 deg iid)", "lilienstein", ["--imu-noise", "2", "--imu-drift", "0"], []),
    ("IMU 5 deg + drift", "canary_wharf", ["--imu-noise", "5", "--imu-drift", "0.4"], []),
    ("gyro bias: yaw drift 4 deg/s", "brown_photostudio_02", ["--yaw-drift-rate", "4"], []),
    ("two rows, yaw drift 4 deg/s", "brown_photostudio_02", ["--yaw-drift-rate", "4", "--frames", "19", "--no-zenith"], []),
    ("no IMU (images only)", "canary_wharf", [], ["--no-imu"]),
    ("parallax 3 cm @ 1.5 m", "brown_photostudio_02", ["--translation", "0.03", "--distance", "1.5"], []),
    ("parallax 3 cm @ 1.5 m, high quality", "brown_photostudio_02", ["--translation", "0.03", "--distance", "1.5"], ["--hq"]),
    ("focus breathing 1%", "lilienstein", ["--breathing", "0.01"], []),
    ("lens distortion k1 -0.05", "canary_wharf", ["--k1", "-0.05"], []),
    ("no nadir shot", "lilienstein", ["--no-nadir"], ["--no-nadir"]),
    ("Voronoi seams", "canary_wharf", [], ["--voronoi"]),
]


def run(cmd):
    t = time.time()
    p = subprocess.run(cmd, capture_output=True, text=True)
    return p, time.time() - t


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--width", default="4096")
    ap.add_argument("--only")
    ap.add_argument("--cli", default=os.path.join(ROOT, "build", "core", "opensphere"))
    a = ap.parse_args()
    out = os.path.join(ROOT, "testdata", "out", "suite")
    os.makedirs(out, exist_ok=True)
    rows = []
    for name, scene, synth_args, stitch_args in SCENARIOS:
        if a.only and a.only not in name:
            continue
        slug = name.replace("/", "_per_").replace(":", "").replace(" ", "_").replace("(", "").replace(")", "").replace("%", "pct").replace("+", "and")
        d = os.path.join(out, slug)
        shutil.rmtree(d, ignore_errors=True)
        src = os.path.join(SCENES, scene + ".jpg")
        p, _ = run([a.cli, "synth", src, d] + synth_args)
        if p.returncode:
            rows.append((name, "synth failed: " + p.stderr[-200:]))
            continue
        pano = os.path.join(d, "pano.jpg")
        p, secs = run([a.cli, "stitch", d, pano, "--width", a.width, "--keep-yaw"] + stitch_args)
        rep_path = os.path.join(d, "report.json")
        with open(rep_path, "w") as f:
            f.write(p.stdout)
        try:
            rep = json.loads(p.stdout)
        except Exception:
            rows.append((name, "stitch crashed: " + p.stderr[-300:]))
            continue
        if not rep.get("ok"):
            rows.append((name, "stitch failed: " + rep.get("error", "?")))
            continue
        p, _ = run([a.cli, "eval", d, rep_path, "--pano", pano, "--source", src])
        ev = json.loads(p.stdout) if p.returncode == 0 else {}
        gt = rep.get("ground_truth", {})
        flagged = sum(1 for fr in rep["frames"] if fr["flagged"])
        fe = rep["intrinsics"]["focal_px"] / rep["intrinsics"]["focal_px_initial"] * 100 - 100
        rows.append((name, None, gt.get("max_error_deg", float("nan")), gt.get("max_error_matched_deg", float("nan")),
                     gt.get("imu_max_error_deg", float("nan")), ev.get("psnr_db", float("nan")),
                     ev.get("ssim", float("nan")), fe, rep["pairs"], flagged, secs))
    lines = ["| Scenario | Max rot. err (°) | Matched max (°) | IMU max (°) | PSNR (dB) | SSIM | Focal err (%) | Pairs | Flagged | Time (s) |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for r in rows:
        if r[1] is not None:
            lines.append(f"| {r[0]} | {r[1]} | | | | | | | | |")
            continue
        name, _, mx, mean, imu, psnr, ssim, fe, pairs, flagged, secs = r
        lines.append(f"| {name} | {mx:.3f} | {mean:.3f} | {imu:.1f} | {psnr:.1f} | {ssim:.3f} | {fe:+.2f} | {pairs} | {flagged} | {secs:.1f} |")
    table = "\n".join(lines)
    print(table)
    with open(os.path.join(out, "results.md"), "w") as f:
        f.write(table + "\n")


if __name__ == "__main__":
    main()
