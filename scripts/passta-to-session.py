#!/usr/bin/env python3
"""Turns a PASSTA dataset (https://cvl.isy.liu.se/research/datasets/passta/,
cite Meneghetti et al., SCIA 2015) into an OpenSphere session.

PASSTA images were shot on a panorama head, rotating ~5 deg about the vertical
axis between images. The session gets an "IMU" built from that nominal step plus
noise, so the IMU-guided path is exercised with real photographs.

  scripts/passta-to-session.py testdata/passta/LunchRoomBlue testdata/sessions/lunchroomblue --every 7
"""
import argparse, json, math, os, random, re, subprocess, glob

def quat_from_matrix(R):
    # R: 3x3 list, returns w x y z
    t = R[0][0] + R[1][1] + R[2][2]
    if t > 0:
        s = math.sqrt(t + 1.0) * 2
        return [0.25 * s, (R[2][1] - R[1][2]) / s, (R[0][2] - R[2][0]) / s, (R[1][0] - R[0][1]) / s]
    if R[0][0] > R[1][1] and R[0][0] > R[2][2]:
        s = math.sqrt(1.0 + R[0][0] - R[1][1] - R[2][2]) * 2
        return [(R[2][1] - R[1][2]) / s, 0.25 * s, (R[0][1] + R[1][0]) / s, (R[0][2] + R[2][0]) / s]
    if R[1][1] > R[2][2]:
        s = math.sqrt(1.0 + R[1][1] - R[0][0] - R[2][2]) * 2
        return [(R[0][2] - R[2][0]) / s, (R[0][1] + R[1][0]) / s, 0.25 * s, (R[1][2] + R[2][1]) / s]
    s = math.sqrt(1.0 + R[2][2] - R[0][0] - R[1][1]) * 2
    return [(R[1][0] - R[0][1]) / s, (R[0][2] + R[2][0]) / s, (R[1][2] + R[2][1]) / s, 0.25 * s]

def matmul(A, B):
    return [[sum(A[i][k] * B[k][j] for k in range(3)) for j in range(3)] for i in range(3)]

def rot_axis(axis, a):
    c, s = math.cos(a), math.sin(a)
    x, y, z = axis
    return [[c + x*x*(1-c), x*y*(1-c) - z*s, x*z*(1-c) + y*s],
            [y*x*(1-c) + z*s, c + y*y*(1-c), y*z*(1-c) - x*s],
            [z*x*(1-c) - y*s, z*y*(1-c) + x*s, c + z*z*(1-c)]]

def world_from_device(yaw_deg, pitch_deg, roll_deg=0.0):
    """world_from_device for a camera aimed at (yaw, pitch); matches core/src/geometry.h."""
    y, p = math.radians(yaw_deg), math.radians(pitch_deg)
    z = [math.cos(p) * math.sin(y), math.cos(p) * math.cos(y), math.sin(p)]
    yv = [math.sin(p) * math.sin(y), math.sin(p) * math.cos(y), -math.cos(p)]
    x = [yv[1]*z[2] - yv[2]*z[1], yv[2]*z[0] - yv[0]*z[2], yv[0]*z[1] - yv[1]*z[0]]
    Rwc = [[x[i], yv[i], z[i]] for i in range(3)]
    if roll_deg:
        Rwc = matmul(Rwc, rot_axis([0, 0, 1], math.radians(roll_deg)))
    flip = [[1, 0, 0], [0, -1, 0], [0, 0, -1]]
    return quat_from_matrix(matmul(Rwc, flip))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("out")
    ap.add_argument("--every", type=int, default=7)
    ap.add_argument("--step", type=float, default=5.0, help="degrees between consecutive source images")
    ap.add_argument("--direction", type=float, default=1.0, help="+1 clockwise yaw, -1 counter-clockwise")
    ap.add_argument("--noise", type=float, default=1.0, help="IMU noise, degrees")
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--center-pp", action="store_true", help="ignore the calibration's principal point")
    a = ap.parse_args()
    random.seed(a.seed)
    imgs = sorted(glob.glob(os.path.join(a.src, "img*.bmp")) + glob.glob(os.path.join(a.src, "*.JPG")) +
                  glob.glob(os.path.join(a.src, "*.jpg")),
                  key=lambda p: int(re.findall(r"(\d+)", os.path.basename(p))[-1]))
    cal = open(os.path.join(a.src, "Calibration.txt")).read()
    nums = [float(x) for x in re.findall(r"[-+]?\d+\.\d+(?:e[-+]?\d+)?", cal)]
    if "Fx:" in cal:
        fx = float(re.search(r"Fx:\s*([\d.]+)", cal).group(1))
        cx = float(re.search(r"Cx:\s*([\d.]+)", cal).group(1))
        cy = float(re.search(r"Cy:\s*([\d.]+)", cal).group(1))
    else:
        fx, cx, cy = nums[0], nums[2], nums[5]
    os.makedirs(os.path.join(a.out, "frames"), exist_ok=True)
    frames, w, h = [], None, None
    for k, src in enumerate(imgs[::a.every]):
        idx = imgs.index(src)
        name = "frames/%04d.jpg" % (k + 1)
        dst = os.path.join(a.out, name)
        subprocess.run(["sips", "-s", "format", "jpeg", "-s", "formatOptions", "95", src, "--out", dst],
                       check=True, capture_output=True)
        if w is None:
            info = subprocess.run(["sips", "-g", "pixelWidth", "-g", "pixelHeight", dst], capture_output=True, text=True).stdout
            w = int(re.search(r"pixelWidth: (\d+)", info).group(1))
            h = int(re.search(r"pixelHeight: (\d+)", info).group(1))
        yaw = a.direction * a.step * idx
        yaw = (yaw + 180) % 360 - 180
        n = lambda: random.gauss(0, a.noise)
        frames.append({"file": name, "target": k, "t_ns": (k + 1) * 2_000_000_000,
                       "q": world_from_device(yaw + n(), n(), n()),
                       "captured": "2015-01-01T12:00:%02dZ" % k})
    session = {"version": 1, "id": os.path.basename(a.out), "created": "2015-01-01T12:00:00Z",
               "device": {"platform": "passta", "make": "Canon", "model": os.path.basename(a.src), "simulated": False},
               "camera": {"image_width": w, "image_height": h, "focal_px": fx,
                          **({} if a.center_pp else {"cx": cx, "cy": cy})},
               "exposure_lock": True, "frames": frames}
    json.dump(session, open(os.path.join(a.out, "session.json"), "w"), indent=1)
    print(f"{len(frames)} frames, {w}x{h}, f={fx:.1f}")

if __name__ == "__main__":
    main()
