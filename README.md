<p align="center">
  <img src="docs/logo.svg" width="128" alt="Rox Controller logo" />
</p>

<h1 align="center">Rox Controller</h1>

<p align="center">
  <strong>v0.8</strong> · Fast, open-source Android TV remote, multi-provider voice AI (<strong>Rox</strong>), and zero-crate Rust TV daemon.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT" /></a>
  <a href="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml"><img src="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="tv-daemon/"><img src="https://img.shields.io/badge/tvd-Rust%20zero--crate-orange.svg" alt="Rust" /></a>
  <a href="https://buymeacoffee.com/gabruu.saini"><img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-gabruu.saini-FFDD00?logo=buy-me-a-coffee&logoColor=black" alt="Buy Me a Coffee" /></a>
</p>

- **Phone Remote (`phone-app/`):** Pure Java Android app with Material 3 Expressive + Dynamic Color (`~110 KB` R8 release APK). Trackpad, D-Pad, `/dev/uhid` Mouse pointer, contextual Speak + Type bar, 446 offline Fastway channels with favorites, Simple Mode, TV Health & Quick Fixes, HDMI 3 CCTV Viewer (NVR) shortcut, **Rox** multi-provider voice AI, and built-in **About Me** page.
- **Rust TV Daemon (`tv-daemon/`):** Zero-crate Rust HTTP/1.1 keep-alive server (`298 KB` ARMv7 / `407 KB` ARM64 stripped, `2.6 MB` RSS) running natively on port `8080` for direct `/dev/input`, `/dev/uhid`, `/proc`, and XML screen-reading calls with zero JVM or ADB shell-pipe overhead.
- **TV Launcher (`tv-launcher/`):** Android TV launcher with a hybrid `PhoneServer` supervisor (derived from [kulwantnagi/android-tv-makeover](https://github.com/kulwantnagi/android-tv-makeover), MIT). Proxies app-only routes behind `tvd` on loopback `127.0.0.1:8081` and automatically falls back to pure Java on `:8080` if `tvd` is absent.

## Architecture

```text
Phone (Rox Controller, ~110 KB APK)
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
- **Hands-free wake word:** `"Hey Rox"` / `"Oye Rox"` (only while app is open & resumed; auto-ON in Simple Mode, toggleable in Full Mode).
- **ReAct TV screen control:** Reads visible TV UI nodes (`/api/ui`), taps buttons (`/api/tap`), auto-taps top Spotify search matches, controls sleep timers/settings (`/api/settings`), keeps 6-turn memory, and speaks replies in **English, Hinglish, Hindi (`hi-IN`), and Punjabi (`pa-IN`)**.

## Quick Start

Full step-by-step setup (including fork customization, Ollama setup, and troubleshooting): **[docs/SETUP.md](docs/SETUP.md)**.

```bash
# 1. Phone remote
cd phone-app && ./gradlew assembleRelease

# 2. Rust TV daemon (optional, recommended)
cd ../tv-daemon && cargo build --release && ./target/release/tvd --selftest

# 3. TV launcher
cd ../tv-launcher && ./gradlew assembleDebug

# 4. Deploy TV launcher + matching ARMv7/ARM64 tvd binary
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

- `tv-launcher/` is derived from [kulwantnagi/android-tv-makeover](https://github.com/kulwantnagi/android-tv-makeover) (MIT License — Copyright (c) 2026 Kulwant Nagi; original notice preserved in [tv-launcher/LICENSE](tv-launcher/LICENSE)).
