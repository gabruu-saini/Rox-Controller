# Changelog

All notable changes to **Rox Controller** are documented here.

## [0.8] - 2026-12-23
### Changed
- Re-versioned the public open-source release to **`0.8`** (`0.8.0` for `tv-daemon` SemVer) across `phone-app/`, `tv-launcher/`, and `tv-daemon/`.
- New minimal hardware-inspired **Rox Controller** logo (`docs/logo.png`) and matching adaptive vector launcher icons for both `com.rox.controller` and `com.rox.controller.tv`.
- Added top-right **Power button** in both Full Mode and Simple Mode: tap to sleep/wake (`power` key in `tvd` & `KeyInjector`, with `/api/settings` fallback), long-press to confirm TV restart.
- Made the header **HDMI quick toggle** customizable (`More → TV & SETTINGS → Quick HDMI toggle`, or long-press the pill): pick any TV/HDMI input, custom icon (`Cam`, `HDMI`, `Game`, `Box`, `PC`, `Play`), and custom name up to 5 letters — synced live with Simple Mode tile #1.
- Added a **4-step first-run Setup Wizard** (Welcome with vector `RoxLogoView`, TV pairing with `Find TV`, AI provider/key + RAM-meme popup + `"Hey Rox"` mic permission, starting mode & Quick HDMI toggle) — also re-openable from `More → TV & SETTINGS → Setup wizard`.
- Renamed package IDs to `com.rox.controller` (phone) and `com.rox.controller.tv` (TV launcher).

## [2.1.0] - 2026-12-23
### Added
- **Multi-provider AI support** in `phone-app/`: Google Gemini, OpenAI (GPT), Anthropic Claude, Groq (Llama), OpenRouter, **Offline Local AI** (Ollama / LM Studio / llama.cpp), and Built-in Instant Commands Only.
- Per-provider API keys and optional model overrides stored privately in `SharedPreferences` (with seamless migration of legacy `gemini_key`).
- Playful **Big Money RAM Alert** meme popup when switching to Offline Local AI.
- **About Me** page inside the app (`More → ABOUT & OPEN SOURCE`) linking to Website, GitHub, Instagram, Buy Me a Coffee, Source Code, and Bug Reports.
- Full open-source repository setup: MIT `LICENSE`, `docs/SETUP.md`, `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, `SECURITY.md`, `.github/FUNDING.yml`, issue/PR templates, and GitHub Actions CI.

## [2.0.0] - 2026-12-23
### Added
- **Rox 2-tier voice AI agent** with ReAct TV screen reading (`/api/ui`, `/api/tap`), settings control (`/api/settings`), 6-turn memory, movie/bedtime routines, and multilingual TTS (English, Hinglish, Hindi, Punjabi).
- **Hands-free in-app wake word** (`"Hey Rox"` / `"Oye Rox"`) — auto-ON in Simple Mode, toggleable in Full Mode.
- **Sliding capsule toggles** (`SlidingSegView`) and audio-reactive tonal **`VoiceOrbView`**.
- **Zero-crate Rust TV daemon (`tvd`)** (`298 KB` ARMv7 / `407 KB` ARM64, `2.6 MB` RSS) with hybrid `PhoneServer` supervisor and automatic pure-Java fallback.
