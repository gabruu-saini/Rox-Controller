# Rox Controller

A fast, lightweight smart Android TV remote, voice AI assistant (**Rox**), and hybrid Rust TV daemon.

- **Phone Remote (`phone-app/`):** Pure Java Android app with Material 3 Expressive + Dynamic Color (`~100 KB` R8 release APK). Includes Trackpad, D-Pad, `/dev/uhid` Mouse pointer, contextual Speak + Type bar, 446 offline Fastway channels with favorites, Simple Mode, TV Health & Quick Fixes, HDMI 3 CCTV Viewer (NVR) shortcut, and the **Rox** 2-tier voice AI assistant.
- **Rust TV Daemon (`tv-daemon/`):** Zero-crate Rust HTTP/1.1 keep-alive server (`~298 KB` ARMv7 / `~407 KB` ARM64 stripped, `~2.6 MB` RSS) running natively on port `8080` for direct `/dev/input`, `/dev/uhid`, `/proc`, and XML screen-reading calls with zero JVM or ADB shell-pipe overhead.
- **TV Launcher (`tv-launcher/`):** Android TV launcher with a hybrid `PhoneServer` supervisor (modified from [kulwantnagi/android-tv-makeover](https://github.com/kulwantnagi/android-tv-makeover), MIT licensed). Automatically proxies app-only routes behind `tvd` on loopback `127.0.0.1:8081` and falls back to pure Java on `:8080` if `tvd` is not deployed.

## Architecture

```text
Phone (Rox Controller, 100 KB APK)
  └── HTTP/1.1 Keep-Alive + TCP_NODELAY (:8080)
        └── tvd (Rust daemon, zero crates)
              ├── Native hot paths: /api/key, /api/mouse, /api/text,
              │   /api/home, /api/tap, /api/remote, /api/health, /api/ui
              └── Loopback proxy (127.0.0.1:8081, X-Tvd-Secret)
                    └── PhoneServer (TV Launcher JVM)
                          └── volup/voldown/mute (AudioManager), pairing,
                              apps, banners, wallpapers, now playing, IME,
                              deep links (/api/play), TV settings & fixes
```

## Key Features

- **2-Tier Rox Voice Assistant:**
  - **Tier 0 (offline, `<5 ms`):** Apps, CCTV, Fastway channels, volume, mute, playback keys, sleep timer, and movie/bedtime routines.
  - **Tier 1 (fast):** `gemini-3.1-flash-lite` (with fallback chain) for natural commands and typo tolerance.
  - **Tier 2 (smart):** `gemini-3-flash-preview` for multi-step commands, follow-ups (6-turn memory), and ReAct TV screen reading (`/api/ui` + `/api/tap`).
  - Multilingual understanding and TTS replies in **English, Hinglish, Hindi (`hi-IN`), and Punjabi (`pa-IN`)**.
  - **Per-phone API keys:** Gemini API keys are stored privately per phone in `SharedPreferences` under **More → AI Voice Assistant** — never hardcoded in APKs or source code.
- **Hands-Free Wake Word (`"Hey Rox"` / `"Oye Rox"`):**
  - Runs only while the app is open and resumed (prefers on-device `SpeechRecognizer`).
  - Automatically active in **Simple Mode** with a live `Rox` header badge; toggleable in Full Mode under **More → AI Voice Assistant**.
- **Material 3 Expressive UI:** Dynamic Color palettes, spring-animated sliding capsule toggles (`SlidingSegView`), audio-reactive tonal `VoiceOrbView`, and `motionReduced` support.
- **Fastway TV Support:** 446 offline channels (`phone-app/app/src/main/assets/fastway_channels.json`), favorites pinned at the top, Simple Mode channel browser, and unified `[ Channels | 123 | D-Pad ]` switcher.

## Building

### 1. Phone Remote (`phone-app/`)
```bash
cd phone-app
./gradlew assembleRelease
# Output: app/build/outputs/apk/release/app-release.apk
```

### 2. Rust TV Daemon (`tv-daemon/`)
Install Rust Android targets (`rustup target add armv7-linux-androideabi aarch64-linux-android`), copy `tv-daemon/.cargo/config.toml.example` to `tv-daemon/.cargo/config.toml` with your Android NDK path, then:
```bash
cd tv-daemon
cargo build --release --target armv7-linux-androideabi
cargo build --release --target aarch64-linux-android
```

Local desktop selftest (no TV needed):
```bash
cargo run --release -- --selftest
```

### 3. TV Launcher (`tv-launcher/`)
Optionally copy `tv-launcher/personal.properties.example` to `tv-launcher/personal.properties`, then:
```bash
cd tv-launcher
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

### 4. Deploy to Android TV
Copy `tvd-armv7`, `tvd-aarch64`, and `AtvHome-smart.apk` into the same directory as `scripts/deploy-tv-rust.sh` and run:
```bash
./scripts/deploy-tv-rust.sh <TV_IP>:5555
```
The script detects `ro.product.cpu.abi`, pushes the matching `tvd` binary to `/data/local/tmp/tvd`, runs `--selftest`, installs `AtvHome-smart.apk`, restarts `PhoneService`, and checks the live daemon log.

## Security Notes

- Every endpoint except `/`, `/index.html`, `/icon.png`, `/favicon.ico`, `/api/pair`, and `/api/pair/status` requires a paired `X-Token` (or `?t=`).
- Both `tvd` and `PhoneServer` reject non-IP `Host` headers to prevent DNS rebinding.
- Loopback `/internal/*` routes require a constant-time-checked `X-Tvd-Secret`.
- `POST /api/key`, `POST /api/text`, and `POST /api/tap` sanitize printable ASCII / bounds without shell interpolation.
- Reboot commands always require explicit confirmation on the phone.

## Credits

- `tv-launcher/` is based on [kulwantnagi/android-tv-makeover](https://github.com/kulwantnagi/android-tv-makeover) (MIT License — see [tv-launcher/LICENSE](tv-launcher/LICENSE)).
