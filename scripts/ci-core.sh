#!/usr/bin/env bash
# Desktop CI for the stitching core: build, unit + end-to-end tests, the
# synthetic suite with quality gates, metadata validation with exiftool, and
# the real-capture regressions in testdata/regression.
#   scripts/ci-core.sh            (needs opencv@4, cmake, ninja, exiftool; fetches deps and test data)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
scripts/fetch-deps.sh
[[ -f testdata/scenes/canary_wharf.jpg ]] || scripts/fetch-testdata.sh
cmake -S core -B build/core -G Ninja -DCMAKE_BUILD_TYPE=Release > /dev/null
cmake --build build/core
build/core/opensphere_tests

python3 scripts/synthetic-suite.py --width 4096 | tee build/suite.md
# Gate: rotation error of matched frames < 0.1 deg everywhere except the parallax scenario.
python3 - <<'PY'
import re, sys
bad = []
for line in open("build/suite.md"):
    cells = [c.strip() for c in line.strip().strip("|").split("|")]
    if len(cells) < 3 or not re.match(r"^[\d.]+$", cells[2]):
        continue
    if "parallax" in cells[0]:
        continue
    if float(cells[2]) >= 0.1:
        bad.append(f"{cells[0]}: matched max {cells[2]} deg")
if bad:
    print("FAILED gates:\n  " + "\n  ".join(bad)); sys.exit(1)
print("rotation gates OK")
PY

for f in testdata/out/suite/*/pano.jpg; do
  out=$(exiftool -validate -warning -a "$f" | grep Validate)
  [[ "$out" == *": OK" ]] || { echo "exiftool: $f: $out"; exit 1; }
  exiftool -s3 -XMP-GPano:ProjectionType "$f" | grep -q equirectangular || { echo "no GPano in $f"; exit 1; }
done
echo "metadata OK"

# Real captures that once went wrong (testdata/regression): stitched and checked against expect.json.
python3 scripts/real-sessions.py | tee build/real-sessions.md
