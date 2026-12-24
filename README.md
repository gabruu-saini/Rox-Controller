<p align="center">
  <img src="docs/logo.svg" width="128" alt="Rox Controller logo" />
</p>

<h1 align="center">Rox Controller</h1>

<p align="center">
  <strong>v0.9</strong> · Fast, open-source Android TV remote, multi-provider voice AI (<strong>Rox</strong>), and zero-crate Rust TV daemon.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT" /></a>
  <a href="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml"><img src="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="tv-daemon/"><img src="https://img.shields.io/badge/tvd-Rust%20zero--crate-orange.svg" alt="Rust" /></a>
  <a href="https://buymeacoffee.com/gabruu.saini"><img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-gabruu.saini-FFDD00?logo=buy-me-a-coffee&logoColor=black" alt="Buy Me a Coffee" /></a>
</p>

## Screenshots

<p align="center">
  <img src="docs/screenshots/full-remote.png" width="230" alt="Full Remote with live Now Playing card, D-Pad, Trackpad, Mouse, and Power" />
  &nbsp;
  <img src="docs/screenshots/simple-mode.png" width="230" alt="Simple Mode with large labeled buttons, Spotify-tinted Now Playing bar, and inline Mic" />
  &nbsp;
  <img src="docs/screenshots/ai-voice.png" width="230" alt="Rox voice assistant with AGSL liquid aurora edge glow and multilingual input" />
</p>
<p align="center">
  <sub><strong>Full Remote</strong> (Now Playing · Trackpad/D-Pad/Mouse) &nbsp;·&nbsp; <strong>Simple Mode</strong> (Big tiles · Inline Mic) &nbsp;·&nbsp; <strong>Rox Voice AI</strong> (AGSL Liquid Aurora)</sub>
</p>

<p align="center">
  <img src="docs/screenshots/tv-health.png" width="230" alt="TV Health and Quick Fixes showing live RAM, storage, and running apps" />
  &nbsp;
  <img src="docs/screenshots/settings-ai.png" width="230" alt="Always-on Rox toggles, Quick HDMI toggle, and Setup Wizard settings" />
</p>
<p align="center">
  <sub><strong>TV Health &amp; Quick Fixes</strong> (RAM · Storage · App killer) &nbsp;·&nbsp; <strong>AI &amp; Quick HDMI Settings</strong> (Per-mode wake word)</sub>
</p>

<p align="center">
  <img src="docs/screenshots/tv-home.png" width="720" alt="Minimal Android TV Home Launcher on MiTV4I" />
</p>
<p align="center">
  <sub><strong>Minimal Android TV Launcher</strong> (R8 release APK · <code>1.2 MB</code>)</sub>
</p>

## What's Included

- **Phone Remote (`phone-app/`):** Pure Java Android app with Material 3 Expressive + Dynamic Color (`134 KB` R8 release APK). Live app-tinted **Now Playing** card with animated equalizer and shimmer bar, Trackpad, D-Pad, `/dev/uhid` Mouse pointer, contextual Speak + Type bar, 446 offline Fastway channels with favorites, **Simple Mode**, **TV Health & Quick Fixes**, customizable **Quick HDMI toggle** (input, icon, 5-letter label), top-bar **Power** button (long-press to restart), 4-step **Setup Wizard**, **Rox** multi-provider voice AI with Android 13+ AGSL liquid aurora wake animation, and built-in **About Me** page.
- **Zero-PC TV Setup & AI Personalization (`feat/adb-ai-setup`):** On-device Phone → TV ADB setup wizard (`TvSetupWizard`, `TvSetupController`, `AdbTransport` with `TcpAdbTransport` `:5555` + pluggable `WirelessPairingAdapter` stub for Android 11+ SPAKE2+/TLS pairing, and persistent RSA `AdbKeyStore`), hybrid TV artifact delivery (`TvProvisioner`: HTTPS + constant-time SHA-256 GitHub Releases with offline `assets/tv-bundle/` fallback via `scripts/bundle-tv-assets.sh`), and GUI-only AI personalization (`TvProfile`, `TvPersonalizePlan`, `TvAiPlanner`, `TvBackupStore`) with zero prompt typing, hard protected package allowlist, allowlisted Private DNS ad-block toggle, offline heuristic fallback, mandatory **Review & Toggle** preview, rollback snapshots, profile export/import, and one-tap **Undo TV setup changes**.
- **Rust TV Daemon (`tv-daemon/`):** Zero-crate Rust HTTP/1.1 keep-alive server (`299 KB` ARMv7 / `409 KB` ARM64 stripped, `2.4 MB` RSS) running natively on port `8080` for direct `/dev/input`, `/dev/uhid`, `/proc`, and XML screen-reading calls with zero JVM or ADB shell-pipe overhead.
- **TV Launcher (`tv-launcher/`):** Minimal Android TV launcher (`1.2 MB` R8 release APK, down from `5.3 MB` debug) with a hybrid `PhoneServer` supervisor and live **`RuntimeConfig`** JSON override (atomic `.tmp` + `fsync` + `.bak` fallback, `/data/local/tmp/rox_runtime_config.json` ADB staging import, authenticated `/api/config` & `/api/config/reset`). Proxies app-only routes behind `tvd` on loopback `127.0.0.1:8081` and automatically falls back to pure Java on `:8080` if `tvd` is absent.

## Architecture

```text
Phone (Rox Controller, 134 KB R8 APK)
  └── HTTP/1.1 Keep-Alive + TCP_NODELAY (:8080)
        └── tvd (Rust daemon, zero crates)
              ├── Native hot paths: /api/key, /api/mouse, /api/text,
              │   /api/home, /api/tap, /api/remote, /api/health, /api/ui
              └── Loopback proxy (127.0.0.1:8081, X-Tvd-Secret)
                    └── PhoneServer (TV Launcher JVM)
                          └── volup/voldown/mute (AudioManager), pairing,
                              apps, banners, wallpapers, now playing, IME,
                              deep links (/api/play), TV settings & fixes,
                              runtime config (/api/config, /api/config/reset)
```

## Multi-Provider AI (Bring Your Own Key — or Your Own RAM)

Every API key is stored **privately per phone** in `SharedPreferences` — never hardcoded in source files or APKs. Built-in instant commands work with zero API key.

| Provider | Fast Model | Smart Model | Notes |
|---|---|---|---|
| **Google Gemini** | `gemini-3.1-flash-lite` | `gemini-3-flash-preview` | Best multilingual (English, Hinglish, Hindi, Punjabi) |
| **OpenAI (GPT)** | `gpt-4o-mini` | `gpt-4o` | Bring your `sk-...` key |
| **Anthropic Claude** | `claude-haiku-4-5-20251001` | `claude-sonnet-4-5-20250929` | Bring your `sk-ant-...` key |
| **Groq (Llama Fast)** | `llama-3.1-8b-instant` | `llama-3.3-70b-versatile` | Bring your `gsk_...` key |
| **OpenRouter** | `google/gemini-2.5-flash-lite` | `anthropic/claude-sonnet-4.5` | Bring your `sk-or-...` key |
| **Offline Local AI** | `qwen2.5:7b` (configurable) | `qwen2.5:7b` | Ollama / LM Studio / llama.cpp *(includes a respectful RAM-crisis meme popup)* |
| **Built-in Instant Only** | — | — | Offline regex matcher (`<5 ms`), zero key required |

### Voice Features
- **Hands-free wake word:** `"Hey Rox"` / `"Oye Rox"` (only while app is open & resumed; separate toggles in **More → AI Voice Assistant** — Simple Mode defaults **ON**, Full Mode defaults **OFF**).
- **Liquid Aurora wake animation:** Android 13+ AGSL `RuntimeShader` SDF edge glow with hardware corner matching (`SweepGradient` fallback on older Android versions) and harmonized `VoiceOrbView`.
- **ReAct TV screen control:** Reads visible TV UI nodes (`/api/ui`), taps buttons (`/api/tap`), auto-plays Spotify songs/playlists/albums/artists/podcasts/liked songs with `next`/`prev`/`stop` media keys, controls sleep timers/settings (`/api/settings`), keeps 6-turn memory, and speaks replies in **English, Hinglish, Hindi (`hi-IN`), and Punjabi (`pa-IN`)**.

## Quick Start

Full step-by-step setup (including fork customization, Ollama setup, and troubleshooting): **[docs/SETUP.md](docs/SETUP.md)**.

```bash
# 1. Phone remote (unit tests + release APK)
cd phone-app && ./gradlew testReleaseUnitTest assembleRelease

# 2. Rust TV daemon (optional, recommended)
cd ../tv-daemon && cargo build --release && ./target/release/tvd --selftest

# 3. TV launcher (unit tests + R8 minified release APK)
cd ../tv-launcher && ./gradlew testReleaseUnitTest assembleRelease

# 4. Option A — Zero-PC Phone → TV ADB Setup Wizard (feat/adb-ai-setup)
# Open Rox Controller on your phone and run the Setup Wizard against <TV_IP>:5555.
# To bundle offline TV artifacts into the phone APK (git-ignored):
./scripts/bundle-tv-assets.sh

# 4. Option B — Deploy via PC + ADB
./scripts/deploy-tv-rust.sh <TV_IP>:5555
```

## Contributing, Bugs & Security

- **Bug reports & feature requests:** [Open an issue](https://github.com/gabruu-saini/Rox-Controller/issues/new/choose)
- **Contributing guide:** [CONTRIBUTING.md](CONTRIBUTING.md)
- **Code of Conduct:** [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)
- **Security policy:** [SECURITY.md](SECURITY.md)
- **Changelog:** [CHANGELOG.md](CHANGELOG.md)

## Creator & Support

Built by **Ashween Singh Saini (`Gabruu.Saini` · Rox Designs)** — Computer Science student, Rust systems builder & security researcher from Punjab, India.

- **Website:** [gabruu-saini.online](https://gabruu-saini.online)
- **GitHub:** [@gabruu-saini](https://github.com/gabruu-saini)
- **Instagram:** [@gabruu.saini](https://instagram.com/gabruu.saini)
- **Buy Me a Coffee:** [buymeacoffee.com/gabruu.saini](https://buymeacoffee.com/gabruu.saini)

## License & Third-Party Notices

Licensed under the **[MIT License](LICENSE)** — Copyright (c) 2026 **Ashween Singh Saini (Gabruu.Saini) / Rox Designs**.

- Third-party MIT license notices for derived components in `tv-launcher/` are preserved in [tv-launcher/LICENSE](tv-launcher/LICENSE).
