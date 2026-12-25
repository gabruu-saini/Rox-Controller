<p align="center">
  <img src="docs/logo.svg" width="112" alt="Rox Controller logo" />
</p>

<h1 align="center">Rox Controller</h1>

<p align="center">
  <strong>Turn sluggish, ad-cluttered Android TVs into fast, clean, distraction-free setups — straight from your phone.</strong>
</p>

<p align="center">
  <a href="https://github.com/gabruu-saini/Rox-Controller/releases/tag/v0.13.0"><img src="https://img.shields.io/badge/Release-v0.13.0-brightgreen.svg" alt="Latest Release v0.13.0" /></a>
  <a href="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml"><img src="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/Platform-Android%20%2B%20Android%20TV-3DDC84.svg?logo=android&logoColor=white" alt="Android + Android TV" />
  <a href="tv-daemon/"><img src="https://img.shields.io/badge/tvd-Rust%20zero--crate-orange.svg?logo=rust&logoColor=white" alt="Rust tvd daemon" /></a>
  <a href="https://buymeacoffee.com/gabruu.saini"><img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-gabruu.saini-FFDD00?logo=buy-me-a-coffee&logoColor=black" alt="Buy Me a Coffee" /></a>
</p>

<p align="center">
  <a href="https://github.com/gabruu-saini/Rox-Controller/releases/latest"><strong>⬇ Download Latest Release (<code>v0.13.0</code>)</strong></a>
  &nbsp;·&nbsp;
  <a href="#quick-start-no-pc-required">Quick Start</a>
  &nbsp;·&nbsp;
  <a href="#how-it-works">How It Works</a>
  &nbsp;·&nbsp;
  <a href="docs/SETUP.md">Full Setup Guide</a>
</p>

<p align="center">
  <img src="docs/screenshots/demo.gif" width="760" alt="Rox Controller v0.13.0 demo: Stock Google TV to Zero-PC Setup to Rox Launcher (7-app dock) and One-Tap Undo" />
</p>
<p align="center">
  <sub><em>Stock Google TV → Zero-PC setup (Steps 1–5) → Rox Launcher (7-app dock) &amp; Live D-Pad → One-tap Undo (<code>v0.13.0</code>, <a href="docs/screenshots/demo.jpg">poster</a>)</em></sub>
</p>

---

## What Is Rox Controller?

**Rox Controller** is a fast, open-source Android TV toolkit built as a clean, three-part stack:

1. **Phone Remote App (`phone-app/`)** — Pure Java Material 3 Expressive remote (`~1.7 MB` with offline TV bundle included) featuring live Now Playing, Trackpad / D-Pad / Mouse modes, Simple Mode, TV Health, **Rox** multilingual Voice AI, and a guided **Zero-PC Setup Wizard**.
2. **Minimal TV Launcher (`tv-launcher/`)** — An R8-minified, ad-free Android TV home screen (`~1.2 MB`) with a frosted dock, rotating wallpapers, deterministic D-pad navigation, and live JSON configuration overrides (`RuntimeConfig`).
3. **Zero-Crate Rust TV Daemon (`tv-daemon/`)** — A tiny native HTTP/1.1 keep-alive server (`~299 KB` ARMv7 / `~409 KB` ARM64 stripped, `~2.5 MB` RSS) running on port `8080` for direct `/dev/input`, `/dev/uhid`, `/proc`, and UI reads with zero JVM or ADB shell overhead.

---

## What It's Meant To Do

Budget Android TVs (especially **1 GB RAM** models like the Xiaomi MiTV4I) often feel slow, cluttered with home-screen ads, and painful to customize—and traditional debloating requires a laptop, USB drivers, and raw `adb` commands.

Rox Controller replaces that friction with one lightweight, local-first setup:
- **Speed up low-RAM TVs** with a tiny native daemon, trimmed animations, optional cache clearing, and safe reversible bloat disabling.
- **Keep your living room ad-free and calm** with a minimal dock launcher and optional allowlisted Private DNS (AdGuard / Cloudflare).
- **Control everything over local Wi-Fi** with instant LAN latency, big-button Simple Mode for family members, and optional BYOK voice AI (English, Hinglish, Hindi, Punjabi).
- **Stay completely reversible** with preview-before-apply screens and one-tap **Undo** snapshots.

---

## Visual Showcase (`v0.13.0`)

<p align="center">
  <img src="docs/screenshots/tv_home_real.png" width="760" alt="Minimal Rox Controller TV launcher home screen with dark scenic wallpaper and 7-app dock" />
</p>
<p align="center">
  <sub><strong>Minimal TV Launcher</strong> (<code>1.2 MB</code> R8 release · frosted 7-app dock · zero ads · live <code>RuntimeConfig</code>) &nbsp;·&nbsp; <sub><em>Backdrop: Kanchenjunga South Peak (CC0, Wikimedia Commons)</em></sub></sub>
</p>

| Phone Remote (`D-Pad`) | Setup — AI Compatibility Badges | Zero-Scroll `More` Tab |
| :---: | :---: | :---: |
| <img src="docs/screenshots/phone_remote_live.png" width="235" alt="Phone Remote D-Pad connected to Living Room TV" /> | <img src="docs/screenshots/phone_setup_badges.png" width="235" alt="Setup Wizard Step 4 showing Full AI and Launch & D-Pad compatibility badges" /> | <img src="docs/screenshots/phone_more_clean.png" width="235" alt="Zero-scroll More tab on Rox Controller v0.13.0 with Advanced collapsed" /> |
| <sub>Live D-Pad · Trackpad / Mouse · Quick HDMI toggle</sub> | <sub><code>Full AI</code> &amp; <code>Launch &amp; D-Pad</code> badges across installed TV apps</sub> | <sub>Zero-scroll layout · <code>Rox Controller v0.13.0</code> · <code>Advanced</code> collapsed</sub> |

<details>
<summary><strong>More <code>v0.13.0</code> screenshots</strong> (TV Settings Overlay · Remote TV Settings · Bloatware Scanner · Voice AI · Simple Mode)</summary>
<br />
<p align="center">
  <img src="docs/screenshots/tv_settings_overlay.png" width="520" alt="Frosted Settings panel over Kanchenjunga wallpaper and populated 7-app dock" />
</p>
<p align="center">
  <sub><strong>TV Settings Overlay</strong> — frosted panel over live wallpaper &amp; 7-app dock with Wi-Fi, Inputs, Volume &amp; QR Pairing</sub>
</p>
<p align="center">
  <img src="docs/screenshots/phone_tv_settings.png" width="220" alt="Remote TV Settings showing Living Room TV and Trim All TV App Caches" />
  &nbsp;
  <img src="docs/screenshots/phone_bloat_scanner.png" width="220" alt="Bloatware Scanner using Offline Heuristic with all switches default OFF" />
  &nbsp;
  <img src="docs/screenshots/simple-mode.png" width="220" alt="Simple Mode with large labeled buttons" />
</p>
<p align="center">
  <img src="docs/screenshots/ai-voice.png" width="220" alt="Rox Voice AI with liquid aurora edge glow" />
  &nbsp;
  <img src="docs/screenshots/tv-health.png" width="220" alt="TV Health and Quick Fixes" />
</p>
</details>

---

## How It Works

```mermaid
flowchart LR
    Phone["Phone App\n(Rox Controller)"] -- "1. Wi-Fi ADB :5555\n(RSA key, no PC)" --> TV["Android TV"]
    Phone -. "2. HTTPS + SHA-256\n(or offline tv-bundle/)" .-> TV
    Phone -- "3. HTTP/1.1 Keep-Alive\n:8080 (X-Token)" --> TVD["tvd (Rust Daemon)\n~2.5 MB RSS"]
    TVD -- "Native /dev/input,\n/dev/uhid, /proc, /api/ui" --> TV
    TVD -- "Loopback 127.0.0.1:8081\n(X-Tvd-Secret)" --> Launcher["TV Launcher\n(RuntimeConfig JSON)"]
```

- **Zero-PC Wi-Fi Provisioning:** Connects from your phone directly to your TV over local TCP ADB (`:5555`) using a persistent per-phone RSA keypair (`AdbKeyStore`). A pluggable `WirelessPairingAdapter` interface is also included for future Android 11+ SPAKE2+/TLS pairing.
- **Hybrid Artifact Delivery + Offline Fallback:** Pulls signed releases over HTTPS with constant-time SHA-256 verification (`MessageDigest.isEqual`) and automatically falls back to the **offline `assets/tv-bundle/`** embedded inside `RoxController-v0.13.0.apk`.
- **Live `RuntimeConfig` Overrides:** Updates dock order, grid columns, greeting, wallpaper timer, and hidden apps atomically via `.tmp` + `fsync` + `.bak` fallback (`GET`/`POST /api/config` and `POST /api/config/reset`)—no APK rebuilds required.
- **Pure-Java Fallback:** If `tvd` is not running on a device, `tv-launcher` automatically falls back to serving on port `:8080` directly.

### Safety by Design
- **Zero raw shell from AI:** The personalization planner uses GUI presets/switches only and validates output against a strict JSON schema—unknown keys and shell metacharacters are rejected.
- **Protected package allowlist:** System UI, Play Services, input methods, Wi-Fi/Bluetooth, live TV, and Rox packages can never be disabled.
- **Private DNS allowlist:** Only `dns.adguard-dns.com`, `family.adguard-dns.com`, and `one.one.one.one` are accepted.
- **Preview-before-apply & One-Tap Undo:** Every change is reviewed with toggles before running, backed by an atomic rollback snapshot that restores dock layout, animation scales, Private DNS (including unset `null` baselines), Quick HDMI shortcut, and disabled apps.

---

## Quick Start (No PC Required)

1. **Download & install on your phone:** Grab **`RoxController-v0.13.0.apk`** (includes offline TV bundle) from the **[Releases page](https://github.com/gabruu-saini/Rox-Controller/releases/latest)**.
2. **Enable Network Debugging on your Android TV:**
   - Open **Settings → System → About** and tap **Build** 7 times to unlock Developer Options.
   - Go to **Settings → Developer Options** and enable **USB / Network Debugging** (TCP port `5555`).
   - Note your TV's Wi-Fi IP address under **Settings → Network**.
3. **Run the 5-step guided Setup Wizard:**
   - Open **Rox Controller** on your phone (same Wi-Fi network as the TV).
   - Go to **More → Setup wizard → Open**, enter your TV IP, and tap **Start Setup**.
   - Approve the one-time **"Allow USB debugging"** prompt on your TV screen (on a freshly reset TV you will see two expected one-time prompts: phone remote first, TV launcher local input second).
   - Choose your layout preset, greeting, optional Private DNS, and safe optimizations → review every toggle on **Step 4** → tap **Apply to TV**.
4. **Customize or roll back anytime:** Re-open the wizard anytime without losing pairings or favorites, or tap **More → Undo TV setup changes** to restore your previous TV configuration in one tap.

<details>
<summary><strong>Optional: Deploy via PC or build from source</strong></summary>

Full details, fork customization, and troubleshooting live in **[docs/SETUP.md](docs/SETUP.md)**.

```bash
# Deploy prebuilt release binaries via PC + ADB
./scripts/deploy-tv-rust.sh <TV_IP>:5555

# Build & run unit tests locally
cd tv-daemon   && cargo build --release && ./target/release/tvd --selftest
cd ../tv-launcher && ./gradlew testReleaseUnitTest assembleRelease
cd ../phone-app   && ./gradlew testReleaseUnitTest assembleRelease

# Optional: embed offline TV artifacts inside the phone APK (git-ignored)
./scripts/bundle-tv-assets.sh
```
</details>

---

## Multi-Provider Voice AI (Bring Your Own Key)

Every API key stays **privately on your phone** in `SharedPreferences`—never hardcoded or sent to the TV. Built-in instant commands work offline with zero API key.

| Provider | Fast Model | Smart Model | Notes |
|---|---|---|---|
| **Google Gemini** | `gemini-3.1-flash-lite` | `gemini-3-flash-preview` | Great multilingual (English, Hinglish, Hindi, Punjabi) |
| **OpenAI (GPT)** | `gpt-4o-mini` | `gpt-4o` | Bring your `sk-...` key |
| **Anthropic Claude** | `claude-haiku-4-5-20251001` | `claude-sonnet-4-5-20250929` | Bring your `sk-ant-...` key |
| **Groq (Llama Fast)** | `llama-3.1-8b-instant` | `llama-3.3-70b-versatile` | Bring your `gsk_...` key |
| **OpenRouter** | `google/gemini-2.5-flash-lite` | `anthropic/claude-sonnet-4.5` | Bring your `sk-or-...` key |
| **Offline Local AI** | `qwen2.5:7b` (configurable) | `qwen2.5:7b` | Ollama / LM Studio / llama.cpp |
| **Built-in Instant** | — | — | Offline matcher (`<5 ms`), zero key required |

---

## Contributing, Bugs & Security

- **Issues & feature requests:** [Open an issue](https://github.com/gabruu-saini/Rox-Controller/issues/new/choose)
- **Contributing:** [CONTRIBUTING.md](CONTRIBUTING.md) · **Code of Conduct:** [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)
- **Security Policy:** [SECURITY.md](SECURITY.md) · **Changelog:** [CHANGELOG.md](CHANGELOG.md)

## Creator & Support

Built by **Ashween Singh Saini (`Gabruu.Saini` · Rox Designs)** — CS student, Rust systems builder & security researcher from Punjab, India.

- **Website:** [gabruu-saini.online](https://gabruu-saini.online)
- **GitHub:** [@gabruu-saini](https://github.com/gabruu-saini)
- **Instagram:** [@gabruu.saini](https://instagram.com/gabruu.saini)
- **Buy Me a Coffee:** [buymeacoffee.com/gabruu.saini](https://buymeacoffee.com/gabruu.saini)

## License & Third-Party Notices

Licensed under the **[MIT License](LICENSE)** — Copyright (c) 2026 **Ashween Singh Saini (Gabruu.Saini) / Rox Designs**.

- Third-party MIT license notices for derived components in `tv-launcher/` are preserved in [tv-launcher/LICENSE](tv-launcher/LICENSE).
- TV home showcase backdrop: *Kanchenjunga South Peak* (CC0, Wikimedia Commons).
