#!/usr/bin/env bash
# Downloads CC0 HDRI panoramas from Poly Haven (https://polyhaven.com, CC0) for
# synthetic captures: the tonemapped JPG resized to 8192 x 4096, and the 4K .hdr
# for exposure tests. Output: testdata/scenes/<name>.jpg, <name>_4k.hdr,
# and a 4096 x 2048 copy of the first scene for the app's simulated camera.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/testdata/scenes"
mkdir -p "$OUT"
UA="opensphere-dev/0.1"
SCENES=(brown_photostudio_02 canary_wharf lilienstein fireplace kloofendal_48d_partly_cloudy_puresky)
for s in "${SCENES[@]}"; do
  if [[ ! -f "$OUT/$s.jpg" ]]; then
    curl -sSL -A "$UA" -o "$OUT/$s.full.jpg" "https://dl.polyhaven.org/file/ph-assets/HDRIs/extra/Tonemapped%20JPG/$s.jpg"
    sips -s format jpeg -s formatOptions 92 --resampleHeightWidth 4096 8192 "$OUT/$s.full.jpg" --out "$OUT/$s.jpg" >/dev/null
    rm "$OUT/$s.full.jpg"
  fi
  if [[ ! -f "$OUT/${s}_4k.hdr" ]]; then
    curl -sSL -A "$UA" -o "$OUT/${s}_4k.hdr" "https://dl.polyhaven.org/file/ph-assets/HDRIs/hdr/4k/${s}_4k.hdr"
  fi
  echo "$s ok"
done
sips -s format jpeg -s formatOptions 88 --resampleHeightWidth 2048 4096 "$OUT/${SCENES[0]}.jpg" --out "$OUT/sim_scene_4k.jpg" >/dev/null
du -sh "$OUT"
