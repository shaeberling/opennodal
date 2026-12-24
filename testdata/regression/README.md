# Real-capture regressions

Captures from real phones that once stitched or displayed wrongly, kept so CI stitches them on
every run (`scripts/ci-core.sh` → `scripts/real-sessions.py`).

**The cases are not in git.** They are photos of real places with their sensor and capture logs,
so `.gitignore` keeps everything here but this README out of the repository, and they live only on
the machines that have them; a fresh clone runs no real-capture regressions. A case may be committed
only once every photo in it has been cleared to share (then `git add -f` it).

Each case is a session directory as the app writes it, slimmed down: frames re-encoded upright at
1600 px on the long side (the core rescales the intrinsics; both bugs below still reproduce at that
size), `session.json`, the capture's `log.txt` and its raw motion sensors as `sensors.csv.gz`. No
caches, panoramas or reports: every run starts from the frames.

| Case | What went wrong | Fixed in |
| --- | --- | --- |
| `2026-11-07-pixel11-bathroom` | the 8192 stitch failed in the seam graph cut (`maxFlow`: `!edges.empty()`); the viewer stretched the cropped result over the whole sphere | 231e58f, 64ff2fb |
| `2026-11-07-pixel11-office` | the crop kept a 316 px band of ceiling out of 4096 instead of the capture | ddd4108 |
| `2026-11-07-pixel11-garden` | handheld well off the lens: seams stepped and doubled (the -45° row barely matched the horizon), black specks where frame corners did not meet | this change |
| `2026-12-20-pixel11-hotel-tv` | **open:** the TV wall, a pillar about 1.5 m away, breaks at the seams: about 4–5° of parallax between neighbouring shots in an overlap that is all pillar | — |

## What a case must satisfy: `expect.json`

```jsonc
{
  "source": "device and capture",
  "regressions": ["what went wrong, and the commit that fixed it"],
  "width": 8192,
  "expect": {
    "ok": true,
    "min_frames_registered": 9,       // frames with matches
    "max_frames_flagged": 2,          // parallax / blur flags
    "max_rms_deg": 0.3,               // worst per-frame residual
    "partial_circle": true,           // the capture does not go all the way round
    "yaw_span_deg": [220, 270],       // [min, max]; null for open-ended
    "top_pitch_deg": [75, 90],        // the crop's top edge
    "bottom_pitch_deg": [-90, -65],
    "focal_px": [2850, 3100],         // calibrated focal, in session.json's pixels
    "max_seam_flow_px": 2.6,          // mean flow between overlapping frames before the parallax
                                      // correction (report deghost.main), i.e. how well they align
    "max_seam_error_px": 0.65,        // after it, across the seam lines as blended (report seam_error,
    "max_seam_broken_frac": 0.09,     // stitched with OS_SEAM_EVAL=1): mean, and the share off by > 1.5 px
    "cube_black": {"ny": [0.97, null]}, // fraction of a viewer cube face that is black (nothing captured)
    "reference": {"min_coverage_iou": 0.9, "max_mean_abs_diff": 12}
  }
}
```

`expected.jpg` is the whole sphere at 1024 × 512 from a stitch that was right, black where nothing
was captured. Each run's result is placed in its sphere the same way and compared: the covered
areas must overlap (IoU) and agree on average (8-bit levels). The tolerances leave room for
better seams or colour; they do not leave room for a missing half or a 316 px strip.

## Adding a case

```sh
adb exec-out run-as com.saschah.opennodal.dev tar -C files/sessions/<id> -cf - . | tar -C /tmp/s -xf -
scripts/add-regression-session.py /tmp/s <yyyy-mm-dd>-<device>-<what>   # or an unzipped Export
```

It slims the session, stitches it, writes `expected.jpg` and prints the measurements; write ranges
around them into `expect.json` and say what went wrong. Then check it would have caught the bug:
build the core from before the fix and run `OPENNODAL_CLI=<that build>/opennodal
scripts/real-sessions.py --only <name>`. After an intended change in output, refresh a reference
with `scripts/real-sessions.py --update <name>`.

