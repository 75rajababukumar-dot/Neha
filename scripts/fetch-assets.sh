#!/usr/bin/env bash
# Downloads the two third-party asset bundles that are NOT stored in git:
#   1. three.js (+ GLTFLoader, OrbitControls, RoomEnvironment)  -> app/src/main/assets/three
#   2. Vosk small Hindi model (offline wake-word "Neha")          -> app/src/main/assets/model-hi
# Run once before building locally. GitHub Actions runs it automatically.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets"
THREE_VERSION="0.163.0"
CDN="https://cdn.jsdelivr.net/npm/three@${THREE_VERSION}"

echo "==> three.js ${THREE_VERSION}"
mkdir -p "$ASSETS/three/build" \
         "$ASSETS/three/examples/jsm/loaders" \
         "$ASSETS/three/examples/jsm/utils" \
         "$ASSETS/three/examples/jsm/controls" \
         "$ASSETS/three/examples/jsm/environments"

fetch() { curl -fsSL --retry 3 "$1" -o "$2"; }

fetch "$CDN/build/three.module.js"                              "$ASSETS/three/build/three.module.js"
fetch "$CDN/examples/jsm/loaders/GLTFLoader.js"                 "$ASSETS/three/examples/jsm/loaders/GLTFLoader.js"
fetch "$CDN/examples/jsm/utils/BufferGeometryUtils.js"          "$ASSETS/three/examples/jsm/utils/BufferGeometryUtils.js"
fetch "$CDN/examples/jsm/controls/OrbitControls.js"             "$ASSETS/three/examples/jsm/controls/OrbitControls.js"
fetch "$CDN/examples/jsm/environments/RoomEnvironment.js"       "$ASSETS/three/examples/jsm/environments/RoomEnvironment.js"

echo "==> Vosk Hindi model"
if [ ! -f "$ASSETS/model-hi/am/final.mdl" ]; then
  TMP="$(mktemp -d)"
  fetch "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip" "$TMP/model.zip"
  unzip -q "$TMP/model.zip" -d "$TMP"
  rm -rf "$ASSETS/model-hi"
  mv "$TMP/vosk-model-small-hi-0.22" "$ASSETS/model-hi"
  rm -rf "$TMP"
else
  echo "    already present"
fi

echo "Done."
