#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# Generate a public, deterministic lossless Modular image instead of storing
# a user's image. This reproduces the 77,080,030-byte allocation failure at
# the old 384 MiB budget even when rendering only a 320-pixel preview.
corpus=$(mktemp -d)
trap 'rm -rf "$corpus"' EXIT
ffmpeg -hide_banner -loglevel error -f lavfi -i 'testsrc=size=8200x4700:rate=1' \
    -frames:v 1 -pix_fmt rgb24 -c:v libjxl -distance 0 -modular 1 -effort 3 \
    -threads 4 "$corpus/large.jxl"
ROSPER_JXL_CORPUS="$corpus" cargo test --locked --release decode_corpus -- --ignored --nocapture
