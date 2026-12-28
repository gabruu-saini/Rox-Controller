#!/usr/bin/env bash
set -euo pipefail
set +x
umask 022
mode=${1:-unsigned}
case "$mode" in unsigned|signed) ;; *) exit 2 ;; esac
cd "$(git rev-parse --show-toplevel)"
test -z "$(git status --porcelain)"
rev=$(git rev-parse HEAD)
export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=946684800
export PATH="${JAVA_HOME:?}/bin:$PATH"
export ANDROID_SDK_ROOT="${ANDROID_HOME:?}"
grep -qx 'JAVA_VERSION="17.0.17"' "$JAVA_HOME/release"
grep -q 'Temurin-17.0.17+10' "$JAVA_HOME/release"
bt="$ANDROID_HOME/build-tools/34.0.0"
test -f "$ANDROID_HOME/platforms/android-34/android.jar"
ndk="$ANDROID_HOME/ndk/27.2.12479018"
llvm="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$llvm/armv7a-linux-androideabi28-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$llvm/aarch64-linux-android28-clang"
test -x "$CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER"
test -x "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export RUSTUP_TOOLCHAIN=1.90.0 CARGO_INCREMENTAL=0
rustc --version | grep -q '^rustc 1\.90\.0 '
unset CARGO_ENCODED_RUSTFLAGS CARGO_BUILD_RUSTFLAGS RUSTC_WRAPPER RUSTC_WORKSPACE_WRAPPER
unset ROX_BUNDLE_OUT ROX_TV_APK ROX_TVD_ARMV7 ROX_TVD_AARCH64
export ROX_BUILD=0
work=$(mktemp -d)
printf 'Evidence in %s for %s (%s)\n' "$work" "$rev" "$mode"
apk=app/build/outputs/apk/release/app-release-unsigned.apk
if [[ "$mode" == signed ]]; then apk=app/build/outputs/apk/release/app-release.apk; fi
flags=(--offline --no-daemon --no-build-cache --no-configuration-cache --rerun-tasks
       --max-workers=1 "-ProxSigning=$mode" -ProxReproducible=true)
for run in 1 2; do
    src="$work/src-$run"
    out="$work/result-$run"
    mkdir "$src" "$out"
    git archive "$rev" | tar -x -C "$src"
    (
        cd "$src"
        test ! -e phone-app/app/src/main/assets/tv-bundle
        for project in tv-launcher phone-app; do
            (cd "$project" && ./gradlew "${flags[@]}" clean testReleaseUnitTest assembleRelease)
            cp "$project/$apk" "$out/$project.apk"
        done
        test "$(stat -c %s "$out/tv-launcher.apk")" -le 1572864
        export CARGO_TARGET_DIR="$src/tv-daemon/target"
        export RUSTFLAGS="--remap-path-prefix=$src=/rox -C link-arg=-Wl,--build-id=none"
        for target in armv7-linux-androideabi aarch64-linux-android; do
            (cd tv-daemon && cargo build --frozen --release --target "$target")
        done
        stage=phone-app/app/src/main/assets/tv-bundle
        ./scripts/bundle-tv-assets.sh --apk "$out/tv-launcher.apk" \
            --armv7 "$CARGO_TARGET_DIR/armv7-linux-androideabi/release/tvd" \
            --aarch64 "$CARGO_TARGET_DIR/aarch64-linux-android/release/tvd" \
            --version 0.14.0 --tvd-version 0.14.0 --out "$stage"
        cp "$stage"/{tvd-armv7,tvd-aarch64,manifest.json} "$out/"
        (cd phone-app && ./gradlew "${flags[@]}" clean assembleRelease)
        cp "phone-app/$apk" "$out/phone-bundled.apk"
        for a in "$out"/*.apk; do
            "$bt/zipalign" -c 4 "$a"
            if [[ "$mode" == signed ]]; then
                "$bt/apksigner" verify "$a"
            else
                if "$bt/apksigner" verify "$a" >/dev/null 2>&1; then exit 1; fi
            fi
        done
        python3 -B - "$out" <<'PY'
from pathlib import Path
import hashlib, json, sys, zipfile
out = Path(sys.argv[1])
prefix = "assets/tv-bundle/"
with zipfile.ZipFile(out/"phone-app.apk") as z:
    assert not any(n.startswith(prefix) for n in z.namelist())
with zipfile.ZipFile(out/"phone-bundled.apk") as z:
    names = [n[len(prefix):] for n in z.namelist() if n.startswith(prefix) and not n.endswith("/")]
    assert sorted(names) == sorted(["manifest.json","RoxControllerTV.apk","tvd-armv7","tvd-aarch64"])
    data = z.read(prefix+"manifest.json")
    assert data == (out/"manifest.json").read_bytes()
    m = json.loads(data)
    assert m["version"] == m["tvdVersion"] == "0.14.0"
    assert set(m["files"]) == set(names)-{"manifest.json"}
    for name, row in m["files"].items():
        b = z.read(prefix+name)
        assert b == (out/("tv-launcher.apk" if name == "RoxControllerTV.apk" else name)).read_bytes()
        assert row == {"size":len(b),"sha256":hashlib.sha256(b).hexdigest()}
PY
        (cd "$out" && sha256sum tv-launcher.apk phone-app.apk phone-bundled.apk \
             tvd-armv7 tvd-aarch64 manifest.json > SHA256SUMS)
    )
done
diff -u "$work/result-1/SHA256SUMS" "$work/result-2/SHA256SUMS"
for f in tv-launcher.apk phone-app.apk phone-bundled.apk tvd-armv7 tvd-aarch64 manifest.json; do
    cmp "$work/result-1/$f" "$work/result-2/$f"
done
cat "$work/result-1/SHA256SUMS"
