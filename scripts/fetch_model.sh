#!/usr/bin/env bash
# Downloads the pinned NSFW model (GantMan/nsfw_model release 1.2.0, MobileNetV2 1.4 224x224,
# MIT licence) and installs its ready-made TensorFlow Lite file as
# app/src/main/assets/nsfw_mobilenet_v2_224.tflite. Both the zip and the .tflite are checked
# against pinned SHA-256 sums, so a changed upstream file fails the build instead of shipping.
#
# Model: input [1,224,224,3] float32 RGB scaled 0..1; output [1,5] float32 softmax
# (drawings, hentai, neutral, porn, sexy). ~17 MB, float (not quantised).
set -euo pipefail
cd "$(dirname "$0")/.."
URL="https://github.com/GantMan/nsfw_model/releases/download/1.2.0/mobilenet_v2_140_224.1.zip"
ZIP_SHA256="22c0892695929639c16ea302996b8f64df9c52e7a6c1d874c1de1047bfe109f7"
MEMBER="mobilenet_v2_140_224/saved_model.tflite"
TFLITE_SHA256="380f98f7685f9d8a386f8cc595b6dfcb972989aae3d1b8b270d3a4a5b96fab40"
OUT="app/src/main/assets/nsfw_mobilenet_v2_224.tflite"

if [ -f "$OUT" ] && echo "$TFLITE_SHA256  $OUT" | sha256sum -c --status; then
  echo "Model already present and verified: $OUT"; exit 0
fi
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
echo "Downloading $URL"
curl -fsSL --retry 3 -o "$work/model.zip" "$URL"
echo "$ZIP_SHA256  $work/model.zip" | sha256sum -c -
unzip -q -o "$work/model.zip" "$MEMBER" -d "$work"
echo "$TFLITE_SHA256  $work/$MEMBER" | sha256sum -c -
mkdir -p "$(dirname "$OUT")"
cp "$work/$MEMBER" "$OUT"
echo "Installed $OUT ($(stat -c %s "$OUT") bytes)"
