#!/usr/bin/env bash
set -euo pipefail

export LC_ALL=C TZ=UTC
umask 022
EPOCH="${SOURCE_DATE_EPOCH:-946684800}"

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
and generates manifest.json with SHA-256 digests and byte sizes deterministically.

Options:
  --apk PATH       Path to RoxControllerTV release APK (env: ROX_TV_APK)
  --armv7 PATH     Path to tvd armv7 binary (env: ROX_TVD_ARMV7)
  --aarch64 PATH   Path to tvd aarch64 binary (env: ROX_TVD_AARCH64)
  --version VER    Manifest version string (env: ROX_BUNDLE_VERSION; default: from tv-launcher/app/build.gradle)
  --tvd-version V  tvd version string (env: ROX_TVD_VERSION; default: from tv-daemon/Cargo.toml)
  --out DIR        Output directory (env: ROX_BUNDLE_OUT)
  --build          Build artifacts in reproducible signed mode before bundling (env: ROX_BUILD=1)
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

if [[ ! "$VERSION" =~ ^[0-9]+(\.[0-9]+)*$ ]]; then
  echo "Invalid --version (expected strict dotted numeric): $VERSION" >&2
  exit 1
fi
if [[ ! "$TVD_VERSION" =~ ^[0-9]+(\.[0-9]+)*$ ]]; then
  echo "Invalid --tvd-version (expected strict dotted numeric): $TVD_VERSION" >&2
  exit 1
fi
if [[ ! "$EPOCH" =~ ^[0-9]+$ ]]; then
  echo "Invalid SOURCE_DATE_EPOCH: $EPOCH" >&2
  exit 1
fi

if [[ "$DO_BUILD" == "1" ]]; then
  echo "Building signed reproducible tv-launcher release APK..."
  (cd "$ROOT_DIR/tv-launcher" && ./gradlew assembleRelease -ProxSigning=signed -ProxReproducible=true --no-daemon)

  echo "Building locked reproducible tv-daemon release binaries..."
  (
    cd "$ROOT_DIR/tv-daemon"
    export CARGO_INCREMENTAL=0
    unset CARGO_ENCODED_RUSTFLAGS CARGO_BUILD_RUSTFLAGS RUSTC_WRAPPER RUSTC_WORKSPACE_WRAPPER
    export RUSTFLAGS="--remap-path-prefix=$ROOT_DIR=/rox -C link-arg=-Wl,--build-id=none"
    cargo build --locked --release --target armv7-linux-androideabi
    cargo build --locked --release --target aarch64-linux-android
  )
fi

require_regular_file() {
  local label="$1"
  local path="$2"
  if [[ -L "$path" || ! -f "$path" || ! -r "$path" ]]; then
    echo "Missing or invalid regular readable file for $label at: $path" >&2
    exit 1
  fi
}

require_regular_file "RoxControllerTV.apk" "$APK_PATH"
require_regular_file "tvd-armv7" "$ARMV7_PATH"
require_regular_file "tvd-aarch64" "$AARCH64_PATH"

if [[ -L "$OUT_DIR" ]]; then
  echo "Refusing symlink output directory: $OUT_DIR" >&2
  exit 1
fi
if [[ -e "$OUT_DIR" && ! -d "$OUT_DIR" ]]; then
  echo "Output path exists and is not a directory: $OUT_DIR" >&2
  exit 1
fi
mkdir -p "$OUT_DIR"
OUT_REAL="$(cd "$OUT_DIR" && pwd -P)"
if [[ "$OUT_REAL" == "/" ]]; then
  echo "Refusing root output directory" >&2
  exit 1
fi

# Reject extraneous entries, hidden files, symlinks, or subdirectories in an existing output dir.
for entry in "$OUT_REAL"/* "$OUT_REAL"/.[!.]* "$OUT_REAL"/..?*; do
  [[ -e "$entry" || -L "$entry" ]] || continue
  base="$(basename "$entry")"
  if [[ -L "$entry" || -d "$entry" ]]; then
    echo "Refusing unexpected symlink or subdirectory in $OUT_REAL: $base" >&2
    exit 1
  fi
  case "$base" in
    RoxControllerTV.apk|tvd-armv7|tvd-aarch64|manifest.json) ;;
    *)
      echo "Refusing extraneous file in $OUT_REAL: $base" >&2
      exit 1
      ;;
  esac
done

# Reject input/output overlap.
for p in "$APK_PATH" "$ARMV7_PATH" "$AARCH64_PATH"; do
  p_dir="$(cd "$(dirname "$p")" && pwd -P)"
  if [[ "$p_dir" == "$OUT_REAL" ]]; then
    echo "Refusing overlapping input/output directory: $OUT_REAL" >&2
    exit 1
  fi
done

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

PARENT_DIR="$(dirname "$OUT_REAL")"
STAGE_DIR="$(mktemp -d "$PARENT_DIR/.rox-bundle-stage.XXXXXX")"
trap 'rm -rf "$STAGE_DIR"' EXIT

# Explicit order: RoxControllerTV.apk, tvd-armv7, tvd-aarch64, then manifest.json.
cp "$APK_PATH" "$STAGE_DIR/RoxControllerTV.apk"
chmod 0644 "$STAGE_DIR/RoxControllerTV.apk"
cp "$ARMV7_PATH" "$STAGE_DIR/tvd-armv7"
chmod 0644 "$STAGE_DIR/tvd-armv7"
cp "$AARCH64_PATH" "$STAGE_DIR/tvd-aarch64"
chmod 0644 "$STAGE_DIR/tvd-aarch64"

SHA_APK="$(sha256_of "$STAGE_DIR/RoxControllerTV.apk")"
SIZE_APK="$(size_of "$STAGE_DIR/RoxControllerTV.apk")"
SHA_ARMV7="$(sha256_of "$STAGE_DIR/tvd-armv7")"
SIZE_ARMV7="$(size_of "$STAGE_DIR/tvd-armv7")"
SHA_AARCH64="$(sha256_of "$STAGE_DIR/tvd-aarch64")"
SIZE_AARCH64="$(size_of "$STAGE_DIR/tvd-aarch64")"

cat > "$STAGE_DIR/manifest.json" <<EOF
{
  "version": "$VERSION",
  "tvdVersion": "$TVD_VERSION",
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
chmod 0644 "$STAGE_DIR/manifest.json"

python3 -B - "$STAGE_DIR" "$EPOCH" <<'PY'
import os, sys
stage, epoch = sys.argv[1], int(sys.argv[2])
for name in ("RoxControllerTV.apk", "tvd-armv7", "tvd-aarch64", "manifest.json"):
    os.utime(os.path.join(stage, name), (epoch, epoch))
os.utime(stage, (epoch, epoch))
PY

# Verify digests & sizes inside staging before publishing only the four known files.
for name in RoxControllerTV.apk tvd-armv7 tvd-aarch64 manifest.json; do
  mv -f "$STAGE_DIR/$name" "$OUT_REAL/$name"
done
python3 -B - "$OUT_REAL" "$EPOCH" <<'PY'
import os, sys
out, epoch = sys.argv[1], int(sys.argv[2])
for name in ("RoxControllerTV.apk", "tvd-armv7", "tvd-aarch64", "manifest.json"):
    os.utime(os.path.join(out, name), (epoch, epoch))
os.utime(out, (epoch, epoch))
PY

rmdir "$STAGE_DIR"
trap - EXIT

echo "Bundled TV assets (v$VERSION) into $OUT_REAL"
cat "$OUT_REAL/manifest.json"
