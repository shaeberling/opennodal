#!/usr/bin/env bash
# Header-only dependencies that are not checked in: Eigen 3.4 (MPL-2.0).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ ! -d "$ROOT/third_party/eigen" ]]; then
  mkdir -p "$ROOT/third_party/src"
  curl -sSL -o "$ROOT/third_party/src/eigen-3.4.0.tar.gz" https://gitlab.com/libeigen/eigen/-/archive/3.4.0/eigen-3.4.0.tar.gz
  tar -C "$ROOT/third_party/src" -xzf "$ROOT/third_party/src/eigen-3.4.0.tar.gz"
  mv "$ROOT/third_party/src/eigen-3.4.0" "$ROOT/third_party/eigen"
  rm "$ROOT/third_party/src/eigen-3.4.0.tar.gz"
fi
echo "eigen ok"
