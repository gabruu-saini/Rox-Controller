# Distribution & Reproducible Build Guide

## 1. Identity, scope and preflight

- **Phone app (`phone-app/app`):** `com.rox.controller`, `versionName 0.15.0`, `versionCode 17`, `minSdk 26`, `targetSdk 34`.
- **TV companion launcher (`tv-launcher/app`):** `com.rox.controller.tv`, `versionName 0.15.0`, `versionCode 16`, `minSdk 28`, `targetSdk 28`.
- **Native helper daemon (`tv-daemon`):** `tvd` `0.15.0`, Rust 2021, `std`-only (zero external crates).
- **License & notices:** MIT license (retain `LICENSE` and `tv-launcher/LICENSE`).
- **First-party code & dependencies:** Java 17 source with `android.useAndroidX=false` and zero proprietary SDKs. Runtime dependencies are Apache-licensed `dev.mobile:dadb:1.2.10` (transitively pulls Okio 2.10.0 and Kotlin stdlib-jdk8 1.9.20 via Kotlin BOM) and `com.google.zxing:core:3.5.3` on the phone app. JUnit 4.13.2 and `org.json:json:20240303` are test-only.
- **Disclosures:** Optional opt-in diagnostics/bug reporting (previewed before sharing), optional bring-your-own-key (BYOK) cloud AI providers (requests leave the device when enabled), unencrypted HTTP LocalSend v2.1 receiver on a trusted LAN, user-approved Android debugging during guided setup, `REQUEST_INSTALL_PACKAGES` for self-updates/optional installs, offline `tv-bundle` assets in GitHub phone releases, and both `v0.15.0` release APKs share the same APK Signature Scheme v2 certificate (`CN=Rox Designs, O=Rox Designs, L=Hoshiarpur, ST=Punjab, C=IN`, SHA-256 `10261c1eddadcd61291d97b895f994c0f2ad5b6b0bca97842588054b25982a5c`).
- **Pinned verification toolchain:** Temurin JDK `17.0.17+10`, Gradle `8.9` (`distributionSha256Sum=d725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab`), AGP `8.5.2`, Android SDK Platform `34`, Build Tools `34.0.0`, NDK `27.2.12479018` (API 28 clang), Rust `1.90.0`, `SOURCE_DATE_EPOCH=946684800`, `TZ=UTC`, `LC_ALL=C`.
- **Scope:** Release preparation, pushing tags, issuing store submissions, and modifying versions are outside this change.

Run the following from repository root on the committed candidate (never against a live personalized working tree):

```bash
set -euo pipefail
git diff --check HEAD^ HEAD
audit=$(mktemp -d)
git archive HEAD | tar -x -C "$audit"
(
    cd "$audit"
    pattern=$(sed -n 's/^.*grep -rnE "\([^"]*\)" .*$/\1/p' .github/workflows/ci.yml)
    test -n "$pattern"
    rc=0
    grep -rqE "$pattern" . --exclude-dir=.git --exclude-dir=.github || rc=$?
    test "$rc" -eq 1
    (cd tv-daemon && cargo test --locked && cargo build --locked --release && ./target/release/tvd --selftest)
    for project in tv-launcher phone-app; do
        (cd "$project" && ./gradlew testReleaseUnitTest assembleRelease \
           -ProxSigning=unsigned -ProxReproducible=true --no-daemon)
        (cd "$project" && ./gradlew :app:dependencies --configuration releaseRuntimeClasspath \
           -ProxSigning=unsigned -ProxReproducible=true --no-daemon)
    done
    test "$(stat -c %s tv-launcher/app/build/outputs/apk/release/app-release-unsigned.apk)" -le 1572864
)
./scripts/verify-reproducible.sh unsigned
./scripts/verify-reproducible.sh signed
```

Inspect `releaseRuntimeClasspath` for unexpected dynamic versions, proprietary SDKs, or AndroidX. Four CI jobs (`Secret Scan`, `Rust tvd Daemon`, `Android TV Launcher`, `Android Phone Remote`) run on pull requests targeting `main` and pushes to `main`.

## 2. Signed GitHub release and IzzyOnDroid

- Public repository: `https://github.com/gabruu-saini/Rox-Controller`
- Release assets: reviewed signed bundled phone APK `RoxController-v<VERSION>.apk`, signed companion `RoxControllerTV-v<VERSION>.apk` (`<= 1,572,864` B), `tvd-armv7`, `tvd-aarch64`, `deploy-tv-rust.sh` (5 payloads), and `SHA256SUMS.txt`. Do not upload debug, unsigned, or extra phone APKs sharing the `RoxController-v` prefix.
- In a clean external release staging directory containing those five payloads, set `V` to the approved dotted version:

```bash
set -euo pipefail
: "${V:?approved version required}"
BT="$ANDROID_HOME/build-tools/34.0.0"
phone="RoxController-v$V.apk"
tv="RoxControllerTV-v$V.apk"
for f in "$phone" "$tv"; do
    "$BT/apksigner" verify "$f"
    "$BT/zipalign" -c 4 "$f"
    "$BT/aapt" dump badging "$f" | grep '^package:'
done
test "$(stat -c %s "$tv")" -le 1572864
sha256sum "$phone" "$tv" tvd-armv7 tvd-aarch64 deploy-tv-rust.sh > SHA256SUMS.txt
sha256sum -c SHA256SUMS.txt
```

- Root `fastlane/metadata/android/en-US/` documents `com.rox.controller` (phone app with companion TV screenshots). Provide repository URL, package ID, immutable commit/tag, MIT license, reproducibility recipe, nonfree-service disclosures, installer/update flows, privacy notes, and the phone APK filename pattern when submitting to IzzyOnDroid. See [IzzyOnDroid Fastlane](https://izzyondroid.org/docs/general/Fastlane/) and [verification builder](https://izzyondroid.org/docs/reproducibleBuilds/VerificationBuilder/).
- **Nested signature verification** (using public signature data only, never private keys): let `U` be the unsigned `verify-reproducible.sh` output directory, `SRC` a fresh source export at the same revision with the pinned toolchain, and `CHECK` an empty directory outside git:

```bash
set -euo pipefail
: "${U:?}" "${SRC:?}" "${CHECK:?}" "${V:?}"
BT="$ANDROID_HOME/build-tools/34.0.0"
tv="RoxControllerTV-v$V.apk"
phone="RoxController-v$V.apk"
export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=946684800 ROX_BUILD=0
cmp "$U/tvd-armv7" tvd-armv7
cmp "$U/tvd-aarch64" tvd-aarch64
"$BT/apksigner" verify "$tv"
"$BT/apksigner" verify "$phone"
apksigcopier copy "$tv" "$U/tv-launcher.apk" "$CHECK/tv.apk"
"$BT/apksigner" verify "$CHECK/tv.apk"
cmp "$tv" "$CHECK/tv.apk"
test ! -e "$SRC/phone-app/app/src/main/assets/tv-bundle"
"$SRC/scripts/bundle-tv-assets.sh" --apk "$CHECK/tv.apk" \
  --armv7 "$U/tvd-armv7" --aarch64 "$U/tvd-aarch64" --version "$V" --tvd-version "$V" \
  --out "$SRC/phone-app/app/src/main/assets/tv-bundle"
(cd "$SRC/phone-app" && ./gradlew clean assembleRelease --offline --no-daemon \
  --no-build-cache --no-configuration-cache --rerun-tasks --max-workers=1 \
  -ProxSigning=unsigned -ProxReproducible=true)
apksigcopier copy "$phone" "$SRC/phone-app/app/build/outputs/apk/release/app-release-unsigned.apk" "$CHECK/phone.apk"
"$BT/apksigner" verify "$CHECK/phone.apk"
cmp "$phone" "$CHECK/phone.apk"
```

See [apksigcopier](https://github.com/obfusk/apksigcopier) and [F-Droid reproducible builds](https://f-droid.org/en/docs/Reproducible_Builds/).

## 3. Obtainium

Use GitHub Releases source (`https://github.com/gabruu-saini/Rox-Controller`), stable releases only, with exact phone regex `^RoxController-v[0-9]+[.][0-9]+[.][0-9]+[.]apk$`. For a separate TV companion entry use package `com.rox.controller.tv` and `^RoxControllerTV-v[0-9]+[.][0-9]+[.][0-9]+[.]apk$`.

```json
{
  "id": "com.rox.controller",
  "url": "https://github.com/gabruu-saini/Rox-Controller",
  "author": "gabruu-saini",
  "name": "Rox Controller",
  "additionalSettings": "{\"includePrereleases\":false,\"apkFilterRegEx\":\"^RoxController-v[0-9]+[.][0-9]+[.][0-9]+[.]apk$\",\"invertAPKFilter\":false}"
}
```

Save the JSON above as `phone.json` outside git and validate locally:

```bash
python3 -B - <<'PY'
import json, re, urllib.parse
with open("phone.json", encoding="utf-8") as fh:
    cfg = json.load(fh)
p = re.compile(json.loads(cfg["additionalSettings"])["apkFilterRegEx"])
assert p.fullmatch("RoxController-v0.15.0.apk")
for wrong in ["RoxControllerTV-v0.15.0.apk","RoxController-v0.15.0-debug.apk",
              "RoxController-v0.15.0-rc1.apk","SHA256SUMS.txt","tvd-armv7","app-release.apk"]:
    assert not p.search(wrong)
print("obtainium://app/"+urllib.parse.quote(json.dumps(cfg,separators=(",",":")),safe=""))
PY
```

After an approved release exists, verify its asset list matches exactly one phone APK:

```bash
curl -fsSL "https://api.github.com/repos/gabruu-saini/Rox-Controller/releases/tags/v$V" | jq -er '[.assets[].name | select(test("^RoxController-v[0-9]+[.][0-9]+[.][0-9]+[.]apk$"))] | if length==1 then .[0] else error("ambiguous phone asset") end'
```

## 4. F-Droid source recipe and unresolved gates

Template only (not yet submitted to `fdroiddata`). This unbundled variant builds `phone-app/app` without `assets/tv-bundle` and must not be compared via `Binaries` against the bundled GitHub release APK. Replace the placeholder commit with the reviewed immutable commit containing reproducible-build support, and bump versions only in a later authorized release.

```yaml
Categories:
  - Multimedia
License: MIT
SourceCode: https://github.com/gabruu-saini/Rox-Controller
IssueTracker: https://github.com/gabruu-saini/Rox-Controller/issues
AutoName: Rox Controller
RepoType: git
Repo: https://github.com/gabruu-saini/Rox-Controller.git
Builds:
  - versionName: 0.15.0
    versionCode: 17
    commit: REPLACE_WITH_REVIEWED_IMMUTABLE_COMMIT
    subdir: phone-app/app
    gradle:
      - yes
    gradleprops:
      - roxSigning=unsigned
      - roxReproducible=true
AutoUpdateMode: None
UpdateCheckMode: None
CurrentVersion: 0.15.0
CurrentVersionCode: 17
```

In a separate `fdroiddata` workspace once authorized, place under `metadata/com.rox.controller.yml` and run `fdroid lint com.rox.controller` and `fdroid build --test com.rox.controller:17`. Review [F-Droid Build Metadata Reference](https://f-droid.org/en/docs/Build_Metadata_Reference/), [Building Applications](https://f-droid.org/en/docs/Building_Applications/), and [Inclusion Policy](https://f-droid.org/en/docs/Inclusion_Policy/).

### Full offline parity (`tv-bundle` + Rust `tvd`)

Full parity builds three sibling components from the same audited revision with `ndk: 27.2.12479018` and pinned Rust `1.90.0` (`armv7-linux-androideabi` and `aarch64-linux-android`): build both `tvd` binaries with `--frozen --release` and path remapping, build unsigned `tv-launcher`, verify nested TV signing via `apksigcopier` (public signatures only, never private keys on the build server), run `scripts/bundle-tv-assets.sh` into `phone-app/app/src/main/assets/tv-bundle`, and then build `phone-app`.

Before submission, explicitly review `REQUEST_INSTALL_PACKAGES`, the self-updater, `TvProvisioner` release downloads, optional app installers, BYOK cloud service disclosures, and redistribution rights for existing shelf artwork and third-party marks.
