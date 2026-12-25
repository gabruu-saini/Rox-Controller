#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

APK_PATH="${ROX_TV_APK:-$ROOT_DIR/tv-launcher/app/build/outputs/apk/release/app-release.apk}"
ARMV7_PATH="${ROX_TVD_ARMV7:-$ROOT_DIR/tv-daemon/target/armv7-linux-androideabi/release/tvd}"
AARCH64_PATH="${ROX_TVD_AARCH64:-$ROOT_DIR/tv-daemon/target/aarch64-linux-android/release/tvd}"
OUT_DIR="${ROX_BUNDLE_OUT:-$ROOT_DIR/phone-app/app/src/main/assets/tv-bundle}"
VERSION="${ROX_BUNDLE_VERSION:-}"
TVD_VERSION="${ROX_TVD_VERSION:-}"
DO_BUILD="${ROX_BUILD:-0}"

usage() {
  cat <<'EOF'
Usage: scripts/bundle-tv-assets.sh [options]

Copies TV launcher APK and tvd binaries into phone-app/app/src/main/assets/tv-bundle/
and generates manifest.json with SHA-256 digests and byte sizes.

Options:
  --apk PATH       Path to RoxControllerTV release APK (env: ROX_TV_APK)
  --armv7 PATH     Path to tvd armv7 binary (env: ROX_TVD_ARMV7)
  --aarch64 PATH   Path to tvd aarch64 binary (env: ROX_TVD_AARCH64)
  --version VER    Manifest version string (env: ROX_BUNDLE_VERSION; default: from tv-launcher/app/build.gradle)
  --tvd-version V  tvd version string (env: ROX_TVD_VERSION; default: from tv-daemon/Cargo.toml)
  --out DIR        Output directory (env: ROX_BUNDLE_OUT)
  --build          Build missing or all default artifacts before bundling (env: ROX_BUILD=1)
  -h, --help       Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --apk) APK_PATH="$2"; shift 2 ;;
    --armv7) ARMV7_PATH="$2"; shift 2 ;;
    --aarch64) AARCH64_PATH="$2"; shift 2 ;;
    --version) VERSION="$2"; shift 2 ;;
    --tvd-version) TVD_VERSION="$2"; shift 2 ;;
    --out) OUT_DIR="$2"; shift 2 ;;
    --build) DO_BUILD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 1 ;;
  esac
done

if [[ -z "$VERSION" ]]; then
  GRADLE_FILE="$ROOT_DIR/tv-launcher/app/build.gradle"
  if [[ -f "$GRADLE_FILE" ]]; then
    VERSION="$(grep -E "versionName[[:space:]]+['\"][^'\"]+['\"]" "$GRADLE_FILE" | head -n1 | sed -E "s/.*versionName[[:space:]]+['\"]([^'\"]+)['\"].*/\1/" || true)"
  fi
  if [[ -z "$VERSION" ]]; then
    echo "Could not derive version from $GRADLE_FILE; pass --version VER or ROX_BUNDLE_VERSION." >&2
    exit 1
  fi
fi

if [[ -z "$TVD_VERSION" ]]; then
  CARGO_FILE="$ROOT_DIR/tv-daemon/Cargo.toml"
  if [[ -f "$CARGO_FILE" ]]; then
    TVD_VERSION="$(grep -E "^version[[:space:]]*=" "$CARGO_FILE" | head -n1 | sed -E "s/.*\"([^\"]+)\".*/\1/" || true)"
  fi
  TVD_VERSION="${TVD_VERSION:-$VERSION}"
fi

if [[ "$DO_BUILD" == "1" ]]; then
  echo "Building tv-launcher release APK..."
  (cd "$ROOT_DIR/tv-launcher" && ./gradlew assembleRelease)

  echo "Building tv-daemon release binaries..."
  (cd "$ROOT_DIR/tv-daemon" && cargo build --release --target armv7-linux-androideabi)
  (cd "$ROOT_DIR/tv-daemon" && cargo build --release --target aarch64-linux-android)
fi

require_file() {
  local label="$1"
  local path="$2"
  if [[ ! -f "$path" ]]; then
    echo "Missing $label at: $path" >&2
    echo "Pass explicit paths (--apk/--armv7/--aarch64) or run with --build." >&2
    exit 1
  fi
}

require_file "RoxControllerTV.apk" "$APK_PATH"
require_file "tvd-armv7" "$ARMV7_PATH"
require_file "tvd-aarch64" "$AARCH64_PATH"

sha256_of() {
  local f="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$f" | awk '{print tolower($1)}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$f" | awk '{print tolower($1)}'
  else
    echo "Neither sha256sum nor shasum is available." >&2
    exit 1
  fi
}

size_of() {
  local f="$1"
  if stat -c%s "$f" >/dev/null 2>&1; then
    stat -c%s "$f"
  elif stat -f%z "$f" >/dev/null 2>&1; then
    stat -f%z "$f"
  else
    wc -c < "$f" | tr -d '[:space:]'
  fi
}

json_escape() {
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

mkdir -p "$OUT_DIR"

cp -f "$APK_PATH" "$OUT_DIR/RoxControllerTV.apk"
cp -f "$ARMV7_PATH" "$OUT_DIR/tvd-armv7"
cp -f "$AARCH64_PATH" "$OUT_DIR/tvd-aarch64"

SHA_APK="$(sha256_of "$OUT_DIR/RoxControllerTV.apk")"
SIZE_APK="$(size_of "$OUT_DIR/RoxControllerTV.apk")"
SHA_ARMV7="$(sha256_of "$OUT_DIR/tvd-armv7")"
SIZE_ARMV7="$(size_of "$OUT_DIR/tvd-armv7")"
SHA_AARCH64="$(sha256_of "$OUT_DIR/tvd-aarch64")"
SIZE_AARCH64="$(size_of "$OUT_DIR/tvd-aarch64")"
ESC_VER="$(json_escape "$VERSION")"
ESC_TVD_VER="$(json_escape "$TVD_VERSION")"

cat > "$OUT_DIR/manifest.json" <<EOF
{
  "version": "$ESC_VER",
  "tvdVersion": "$ESC_TVD_VER",
  "files": {
    "RoxControllerTV.apk": {
      "sha256": "$SHA_APK",
      "size": $SIZE_APK
    },
    "tvd-armv7": {
      "sha256": "$SHA_ARMV7",
      "size": $SIZE_ARMV7
    },
    "tvd-aarch64": {
      "sha256": "$SHA_AARCH64",
      "size": $SIZE_AARCH64
    }
  }
}
EOF

echo "Bundled TV assets (v$VERSION) into $OUT_DIR"
cat "$OUT_DIR/manifest.json"
