# Rox Controller — Setup & Troubleshooting Guide

This guide walks you from a fresh clone/fork to a working Android phone remote, TV launcher, and optional ultra-lightweight Rust TV daemon (`tvd`).

## Prerequisites

- **JDK 17+** (JDK 21 works)
- **Android SDK** (`compileSdk 34`, Build-Tools 34+) and **Android NDK r27+** (only needed for cross-compiling `tv-daemon`)
- **Rust toolchain** (`rustup`) with `armv7-linux-androideabi` and `aarch64-linux-android` targets (optional — `tv-launcher` falls back cleanly to pure Java if `tvd` is not installed)
- **ADB** (`android-tools` / platform-tools) with network debugging enabled on your Android TV

---

## 1. Build & Install the Phone Remote (`phone-app/`)

```bash
cd phone-app
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

- Output APK: `phone-app/app/build/outputs/apk/release/app-release.apk` (`~100–110 KB`, R8 minified & shrunk).
- For your own fork/release signing, replace `signingConfig signingConfigs.debug` in `phone-app/app/build.gradle` with your own release keystore (keep keystores outside Git!).

---

## 2. Build & Install the TV Launcher (`tv-launcher/`)

1. *(Optional)* Copy `tv-launcher/personal.properties.example` to `tv-launcher/personal.properties` to set your greeting name or social counters (`personal.properties` is git-ignored).
2. Build and install:
   ```bash
   cd tv-launcher
   ./gradlew assembleRelease
   adb connect <TV_IP>:5555
   adb -s <TV_IP>:5555 install -r app/build/outputs/apk/release/app-release.apk
   ```
3. On the TV, set **Rox / Home** as the default Home app and allow **Display over other apps** so phone pairing prompts can appear.

---

## 3. Build & Deploy the Hybrid Rust TV Daemon (`tv-daemon/`, Recommended)

1. Install Android cross-compile targets:
   ```bash
   rustup target add armv7-linux-androideabi aarch64-linux-android
   ```
2. Copy `tv-daemon/.cargo/config.toml.example` to `tv-daemon/.cargo/config.toml` and replace `<ANDROID_NDK>` with your NDK directory.
3. Build both ARM ABIs:
   ```bash
   cd tv-daemon
   cargo build --release --target armv7-linux-androideabi
   cargo build --release --target aarch64-linux-android
   ```
4. Test locally without a TV (optional):
   ```bash
   cargo build --release
   ./target/release/tvd --selftest
   ```
5. Put `tvd-armv7` (renamed from `target/armv7-linux-androideabi/release/tvd`), `tvd-aarch64` (from `target/aarch64-linux-android/release/tvd`), and `RoxControllerTV-0.9.apk` in the same folder as `scripts/deploy-tv-rust.sh`, then run:
   ```bash
   ./scripts/deploy-tv-rust.sh <TV_IP>:5555
   ```
   The script automatically checks `getprop ro.product.cpu.abi`, pushes the matching `tvd` binary to `/data/local/tmp/tvd`, runs `--selftest`, installs the launcher APK, restarts `PhoneService`, and prints the live `tvd` status.

---

## 3b. Zero-PC Phone → TV ADB Setup Wizard (`feat/adb-ai-setup`)

On branch `feat/adb-ai-setup`, the phone app can provision and personalize your TV directly over Wi-Fi without a PC:

- **ADB Transport & Keypair:** `TvSetupWizard` and `TvSetupController` connect through `AdbTransport` using `TcpAdbTransport` (`<TV_IP>:5555`) and a persistent per-phone RSA keypair managed by `AdbKeyStore` (`filesDir/adb/adbkey` + `adbkey.pub`). A pluggable `WirelessPairingAdapter` stub (`StubWirelessPairingAdapter`) documents the hook for future Android 11+ SPAKE2+/TLS pairing — until implemented, enable TCP ADB on port `5555` on the TV.
- **Hybrid TV Artifact Delivery (`TvProvisioner`):** Downloads the latest signed GitHub Release over HTTPS with constant-time SHA-256 verification (`MessageDigest.isEqual`), and automatically falls back to offline `phone-app/app/src/main/assets/tv-bundle/` (verified against `manifest.json` SHA-256 digests) when offline or unreachable.
- **Optional Offline Bundle:** `phone-app/app/src/main/assets/tv-bundle/` is git-ignored, so `phone-app` builds cleanly in CI and forks without it (falling back to GitHub Releases at runtime). To embed offline artifacts in a local APK build:
  ```bash
  ./scripts/bundle-tv-assets.sh          # uses existing release outputs
  ./scripts/bundle-tv-assets.sh --build  # builds tv-launcher + both tvd ABIs first
  ```
- **TV Runtime Config Override & Safe-Mode Recovery (`RuntimeConfig`):** `tv-launcher` reads validated layout/dock/wallpaper/greeting overrides from `filesDir/runtime_config.json` (atomic `.tmp` + `fsync` + `.bak` fallback) and imports `/data/local/tmp/rox_runtime_config.json` staged over ADB. Authenticated endpoints `GET`/`POST /api/config` and `POST /api/config/reset` (proxied through `tvd`) apply or reset overrides and trigger live `HomeActivity` reload without rebuilding APKs.
- **GUI-Only AI Personalization & Failsafes:** Uses `TvProfile`, `TvPersonalizePlan`, `TvAiPlanner`, and `TvBackupStore` with zero prompt typing and a strictly validated JSON schema (zero raw shell output). Enforces a hard protected package allowlist, an allowlisted Private DNS ad-block toggle (`dns.adguard-dns.com`, `family.adguard-dns.com`, `one.one.one.one`), automatic offline heuristic fallback when AI is unconfigured or unavailable, a mandatory **Review & Toggle** preview before applying, rollback snapshots, profile JSON export/import, and one-tap **Undo TV setup changes**.

---

## 4. Pair Your Phone(s)

1. Make sure your phone and TV are on the same Wi-Fi network.
2. Open **Rox Controller** on your phone.
3. Tap **Find TV** (or enter `<TV_IP>` manually) → **Pair**.
4. On the TV, press **Right → OK** on **Allow**.
5. Repeat on additional phones (each phone gets its own private token and its own AI key slot).

---

## 5. Configure AI Providers (Optional)

Go to **More → AI VOICE ASSISTANT → Provider**. Every key stays privately on that phone (`SharedPreferences`):

| Provider | Default Fast Model | Default Smart Model | Key Prefix / Notes |
|---|---|---|---|
| **Google Gemini** | `gemini-3.1-flash-lite` | `gemini-3-flash-preview` | Best multilingual (English, Hinglish, Hindi, Punjabi) |
| **OpenAI (GPT)** | `gpt-4o-mini` | `gpt-4o` | `sk-...` |
| **Anthropic Claude** | `claude-haiku-4-5-20251001` | `claude-sonnet-4-5-20250929` | `sk-ant-...` |
| **Groq (Llama Fast)** | `llama-3.1-8b-instant` | `llama-3.3-70b-versatile` | `gsk_...` (very fast inference) |
| **OpenRouter** | `google/gemini-2.5-flash-lite` | `anthropic/claude-sonnet-4.5` | `sk-or-...` |
| **Offline Local AI** | `qwen2.5:7b` | `qwen2.5:7b` | LAN Ollama / LM Studio / llama.cpp URL |
| **Built-in Instant Only** | — | — | Zero API key, offline matcher only |

### Setting up Offline Local AI (Ollama example)
If your GPU/RAM rig can survive the joke popup:
```bash
OLLAMA_HOST=0.0.0.0:11434 ollama serve
ollama pull qwen2.5:7b
```
Then set **Local URL** in the app to `http://<PC_LAN_IP>:11434/v1/chat/completions` and tap **Save**.

---

## 6. Hands-Free Wake Word (`"Hey Rox"` / `"Oye Rox"`)

- Runs **only while the app is open and resumed** (no background battery drain).
- Independent toggles under **More → AI VOICE ASSISTANT**: **Simple Mode** defaults to **ON** (shows a `Rox` / `Enable Mic` badge in the top bar); **Full Mode** defaults to **OFF**.
- Grant Android's **Microphone** permission when prompted.

---

## 7. Customizing for Your Fork

- **TV Inputs / HDMI labels:** Search for `CCTV Viewer (NVR)` in `phone-app/app/src/main/java/com/rox/controller/MainActivity.java` and `UiKit.java`.
- **TV Channel list:** Edit or replace `phone-app/app/src/main/assets/fastway_channels.json` (`[{"num":1,"name":"...","genre":"..."}]`).
- **About Me links:** Search for `openAboutSheet()` in `MainActivity.java`.
- **App name / icon:** `phone-app/app/src/main/res/values/strings.xml` and `res/drawable/ic_launcher_*.xml`.

---

## Troubleshooting

- **Zero-PC wizard can't pair on Android 11+ Wireless Debugging:** `WirelessPairingAdapter` is currently a stub for future SPAKE2+/TLS pairing — enable TCP ADB on port `5555` on the TV to use `TcpAdbTransport`.
- **Zero-PC wizard reports missing TV artifacts offline:** Either connect the phone to the internet (GitHub Releases with SHA-256 verification) or rebuild `phone-app` after running `./scripts/bundle-tv-assets.sh`.
- **TV layout looks wrong after a runtime config change:** Send an authenticated `POST /api/config/reset` to reset `RuntimeConfig` back to built-in defaults (corrupt files automatically fall back to `.bak` or defaults), or tap **Undo TV setup changes** on the phone to restore the latest rollback snapshot.
- **Phone says Offline / Can't reach TV:** Confirm both devices are on the same LAN/subnet, port `8080` is reachable, and the TV isn't in deep standby.
- **`tvd` didn't start after deploy:** Check `adb -s <TV_IP>:5555 shell cat /data/local/tmp/tvd.log` and ensure `chmod 755 /data/local/tmp/tvd`. The launcher automatically falls back to pure Java on `:8080` if `tvd` cannot start.
- **No sound on AI replies in Punjabi/Hindi:** Install the Google Speech Recognition & TTS voice packs for `pa-IN` / `hi-IN` on your phone (otherwise the app falls back to the phone default locale).
- **Spotify plays search screen instead of auto-tapping track:** Make sure the updated `tv-launcher` / `tvd` is installed so `/api/play`, `/api/ui`, and `/api/tap` are active.
- **App logs for bug reports (scrub tokens/keys first!):**
  ```bash
  adb logcat -d -s AndroidRuntime:E
  adb -s <TV_IP>:5555 shell tail -n 30 /data/local/tmp/tvd.log
  ```
