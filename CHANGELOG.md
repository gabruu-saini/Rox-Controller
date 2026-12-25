# Changelog

All notable changes to **Rox Controller** are documented here.

## [0.11.0] - 2026-12-25
### Security, Performance & UX
- **Security (`SecureKeyStore`, `phone-app`, `tv-daemon`):** Added zero-dependency `AndroidKeyStore` AES-256-GCM credential encryption (`enc:v1:` with KeyMint-generated 12-byte random IV, transparent plaintext-to-encrypted migration on first read, legacy `gemini_key` migration & deletion, and fail-safe recovery on corrupted ciphertexts or broken OEM KeyStore ROMs). Set `android:allowBackup="false"` in `phone-app/app/src/main/AndroidManifest.xml`, and hardened `ct_eq` in `tvd` with `core::hint::black_box`.
- **AI ReAct Latency (~5× faster, `~9.5s` vs `50.4s`):** Routed Step 2/3 screen-tap turns (`screenObservation != null`) to **Tier 1 (`gemini-3.1-flash-lite`)** while keeping Tier 2 for action-failure retries and complex commands; added a blind/DRM screen short-circuit (`"unreadable_screen": true` on `secure: true` or `<= 1` node dumps) to fall back immediately to `app_playbooks.json` / D-pad instead of looping on `get_screen`; capped phone `uiDump()` HTTP read timeout to `6s`; and added bounded `4s` `uiautomator dump` timeout caps in both `tvd` (polling `try_wait()` + `kill()`) and `tv-launcher` (`Future.get(4, SECONDS)`), returning `secure: true, timeout: true` on hang.
- **Setup Bypass, Boot-on-HDMI & Zero-Blur TV Overlays:** Added an async `:8080` probe and Step 1 **"Connect to Remote"** bypass so already-set-up TVs jump straight to pairing/remote control with zero ADB required (also fixing `ensurePairedIfNeeded()`'s `/api/pair/status` response-contract check). Registered `BOOT_COMPLETED` and `QUICKBOOT_POWERON` on `PhoneStarter` with `RECEIVE_BOOT_COMPLETED`, safe Android 12–16 `try/catch` guards, and an idempotent `PhoneService` start path. Added `StatusOverlay.java` and authenticated `POST /api/overlay` (`mode=setup|ai|clear`) using non-focusable, non-touchable, zero-blur `TYPE_APPLICATION_OVERLAY` windows (`45s` setup progress card watchdog, `6s` AI Active top-right pill watchdog), wired best-effort from `TvSetupController` and `MainActivity`.
- **Zero-Crate Bionic `statvfs` FFI (`tv-daemon`):** Replaced the primary `df -k /data` shell spawn with direct Android Bionic `statvfs` FFI (`#[repr(C)] struct Statvfs`, compile-time size assertions for `44B` LP32 / `112B` LP64, `u64` MiB math, and `df -k` fallback). Verified live on 1 GB RAM ARMv7 Android 9 MiTV4I: exact `0 MB` diff vs `df -k /data` (`4493 MB` total / `2491 MB` free) at **`2.42 MB` RSS** (`2,480 kB`).

## [0.10.7] - 2026-12-25
### Added & Improved
- **Phase 1 AI Brain (`AiAssistant`, `MainActivity`, `TvAiPlanner`):** Dynamic installed-app (top 30) and live HDMI input grounding with conditional Fastway omission; action-aware conversation memory (`[Actions: ...]`) with structured per-action outcomes feeding a self-correcting 3-step ReAct loop; Gemini `responseSchema` (with HTTP 400 fallback to JSON mode); strict client-side `validateActions()` allowlist & bounds clamping; multilingual few-shot examples; Devanagari/Gurmukhi Tier 0 offline commands with `voice_lang` speech locale mapping; tighter Gemini Tier 1 timeouts (`6s`) and transient `429`/`5xx` retries; and automatic Tier 2 escalation in `TvAiPlanner` on malformed JSON or empty dock.
- **Phase 2 TV Precision & 14-App Playbooks (`tvd`, `tv-launcher`, `AppPlaybookStore`):** Dynamic `1080p`/`4K` screen resolution detection (`wm size` / `WindowManager`) and `/api/tap` clamping in both `tvd` and `PhoneServer`; Android 16 foreground package detection (`dumpsys window windows` → `dumpsys window`, `mCurrentFocus` → `mFocusedApp`); unlabeled clickable/focused icon ID preservation with `0_resource_name_obfuscated` filtering; and live-captured 14-app `app_playbooks.json` (`<= 350` char word-boundary alias + foreground lookup, including `"browser"` → `net.mrowser` and `"file explorer"`/`"files"` → `org.xbmc.kodi`).
- **On-Demand `mrowser` & `Kodi` Setup + Rollback v2 (`TvProvisioner`, `TvSetupWizard`, `TvSetupController`, `TvBackupStore`):** Optional Step 3 toggles for `net.mrowser` (latest GitHub release over HTTPS, default `BROWSER` role with Android 9 fallback, storage grants) and `org.xbmc.kodi` (ABI-aware stable Kodi mirror download over HTTPS, `READ`/`WRITE_EXTERNAL_STORAGE` + `MANAGE_EXTERNAL_STORAGE` grants) — zero bundled APK bloat (`~1.7 MB` phone APK). Includes `< 250 MB` free-storage auto-uncheck guard for Kodi, Play Protect ADB drop/reconnect recovery with inline TV prompt hint, and `RollbackSnapshot` v2 restoring `prev_default_browser` and uninstalling only newly added optional apps.
- **Phase 3 BYOK & Voice UX Polish (`AiAssistant`, `MainActivity`):** Saving with an empty API key input in **More → AI Voice Assistant** now preserves the stored key (paired with a confirmation-gated **Clear Key** button), added a live low-token **Test Key** button showing model & latency, and replaced hardcoded example chips with dynamic chips derived from installed TV apps.

## [0.10.6] - 2026-12-25
### Fixed & Improved
- **Two-Stage Default-Launcher Handoff (`TvProvisioner`, `TvSetupController`, `TvSetupWizard`):** Added a pre-check guardrail verifying `com.rox.controller.tv/.HomeActivity` is installed before touching any stock launcher, an explicit **"Set Rox Launcher as default home"** wizard toggle (ON by default), Stage A `set-home-activity` with Stage B reversible `pm disable-user --user 0` fallback when OEM launchers override Home priority, and Android 16 / Android 9 `HOME` query compatibility (`query-activities` → `query-intent-activities` → `pm query-activities`). Removed blind `set-home-activity` from Step 2 so the original stock launcher is captured before changes.
- **Launcher Rollback Ordering (`RollbackSnapshot` v2):** Snapshots `tvPort`, original default `HOME` activity, and competing enabled `HOME` packages before Apply, merges Stage B disabled stock launchers into the saved rollback snapshot, re-enables disabled launchers (`pm enable --user 0`) strictly before `cmd package set-home-activity` (with `--user 0` retry), and launches the restored stock Home activity on Undo.
- **Optional `host:port` ADB Input & Keep-Awake Wizard:** Unified endpoint parsing (`AdbTransport.parseEndpoint`) supporting `IP:port` (defaulting to `:5555`) while keeping HTTP `:8080` host-only and persisting `adb_port`; added `FLAG_KEEP_SCREEN_ON` on the Setup Wizard dialog window (cleared on dismiss) and graceful `x86`/`x86_64` handling that skips ARM `tvd` binaries.
- **Dynamic Version Display:** Enabled `buildConfig` in `phone-app` and replaced hardcoded `"Rox Controller v0.9"` strings in `MainActivity` (`More` tab About card and About Me footer) with `"Rox Controller v" + BuildConfig.VERSION_NAME`.

## [0.10.5] - 2026-12-24
### Added
- **Zero-PC Phone → TV ADB Setup Wizard:** Added `TvSetupWizard`, `TvSetupController`, `AdbTransport` (`TcpAdbTransport` on `:5555` plus pluggable `WirelessPairingAdapter` stub for future Android 11+ SPAKE2+/TLS pairing), and persistent RSA `AdbKeyStore`.
- **Hybrid TV Artifact Delivery (`TvProvisioner`):** Fetches the latest signed GitHub Release over HTTPS with constant-time SHA-256 verification and automatically falls back to offline `assets/tv-bundle/` generated by `scripts/bundle-tv-assets.sh`.
- **TV Runtime Config Override & Safe-Mode Recovery (`RuntimeConfig`):** Atomic `.tmp` + `fsync` + `.bak` fallback JSON overrides in `tv-launcher`, authenticated `GET`/`POST /api/config` and `POST /api/config/reset` (proxied through `tvd`), `/data/local/tmp/rox_runtime_config.json` ADB staging import, and live `HomeActivity` reload without rebuilding APKs.
- **GUI-Only AI Personalization & Failsafes:** Added `TvProfile`, `TvPersonalizePlan`, `TvAiPlanner`, and `TvBackupStore` with zero prompt typing, strictly validated JSON schema (zero raw shell output), hard protected package allowlist, allowlisted Private DNS ad-block toggle (`dns.adguard-dns.com`, `family.adguard-dns.com`, `one.one.one.one`), automatic offline heuristic fallback, mandatory **Review & Toggle** preview, rollback snapshots, profile export/import, and one-tap **Undo TV setup changes**.
- **Setup cleanup, rollback & UI polish:** Pruned dead legacy setup wizard code in `MainActivity`, hardened `lastProfile == null` live TV snapshot reads, fixed Private DNS rollback when baseline mode is unset (`""` → `opportunistic` + clears `private_dns_specifier`), refreshed `Undo TV setup changes` card visibility immediately on wizard close/`onResume()`/Undo completion, and upgraded Step 4 toggle switches to solid high-contrast pills.
- **Unit tests & CI coverage:** Added `TvPersonalizePlanTest` (`phone-app`) and `RuntimeConfigTest` (`tv-launcher`), and updated `.github/workflows/ci.yml` to run `testReleaseUnitTest assembleRelease --no-daemon` for both Android modules.

## [0.9] - 2026-12-24
### Added
- **AGSL Liquid Aurora wake animation (`RoxAuraView`):** Real Android 13+ AGSL `RuntimeShader` edge glow with hardware rounded-corner matching, domain-warped palette sweep (`STANDBY`, `WAKE_BURST`, `LISTENING`, `THINKING`, `SPEAKING`), `SweepGradient` fallback on older Android versions, reduced-motion support, and harmonized `VoiceOrbView`.
- **Upgraded `NowPlayingCard`:** Live app-tinted squircle with animated 3-bar equalizer (`EqBarsView`), marquee title, `App · Artist`, `Prev`/`Play-Pause`/`Next` controls, and `3dp` playing shimmer bar. In **Simple Mode**, the live bar replaces the separate `"Speak to TV"` button with an inline Mic trigger.
- **Universal Spotify TV & media key control:** Added `next`, `prev`, and `stop` media keys in `tvd` and `KeyInjector`, buffering state (`state=6`) reporting in `PhoneServer`, entity-aware AI routing (songs, playlists, albums, artists, podcasts, liked songs, search-only), and warm/cold auto-play recovery.
- **Separate Always-on Rox toggles:** Independent toggles in **More → AI Voice Assistant** for Simple Mode (default **on**) and Full Mode (default **off**).
- **Hardened wake word (`"Hey Rox"` / `"Oye Rox"`):** Expanded `en-IN` phonetic patterns, merged wake-word handling, deferred recognizer shutdown, fallback from on-device SODA to standard `SpeechRecognizer`, `320 ms` wake-to-mic handoff, and live **`Rox` / `Enable Mic`** badge.

### Changed
- **Release optimization:** Enabled R8 code minification, resource shrinking (`keep.xml` for dynamic shelf/wallpaper drawables), and `proguard-android-optimize.txt` for `tv-launcher/` release builds; switched CI TV launcher build to `assembleRelease`.
- **Fastway channel tuning stability:** Added player-readiness polling, launch deduplication, and paced digit entry to avoid Fastway splash crashes.
- **Release cleanup & documentation:** Bumped all modules to `0.9` (`0.9.0` for `tv-daemon`), removed legacy project/debug repo references and stray old package strings, and added README screenshots.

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
