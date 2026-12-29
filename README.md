<p align="center">
  <img src="docs/logo.svg" width="112" alt="Rox Controller logo" />
</p>

<h1 align="center">Rox Controller</h1>

<p align="center">
  <strong>Control Android TV over Wi-Fi with a lightweight phone remote and a customizable TV launcher — no PC required.</strong>
</p>

<p align="center">
  <a href="https://github.com/gabruu-saini/Rox-Controller/releases/tag/v0.15.0"><img src="https://img.shields.io/badge/Release-v0.15.0-brightgreen.svg" alt="Release v0.15.0" /></a>
  <a href="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml"><img src="https://github.com/gabruu-saini/Rox-Controller/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/Platform-Android%20%2B%20Android%20TV-3DDC84.svg?logo=android&logoColor=white" alt="Android + Android TV" />
  <a href="tv-daemon/"><img src="https://img.shields.io/badge/tvd-Rust%20%C2%B7%200%20external%20crates-orange.svg?logo=rust&logoColor=white" alt="Rust · 0 external crates" /></a>
  <a href="https://buymeacoffee.com/gabruu.saini"><img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-gabruu.saini-FFDD00?logo=buy-me-a-coffee&logoColor=black" alt="Buy Me a Coffee" /></a>
</p>

<p align="center">
  <a href="https://github.com/gabruu-saini/Rox-Controller/releases/latest"><strong>⬇ Download Latest (<code>v0.15.0</code>)</strong></a>
  &nbsp;·&nbsp;
  <a href="#2-minute-quick-setup">Quick Setup</a>
  &nbsp;·&nbsp;
  <a href="#architecture">Architecture</a>
  &nbsp;·&nbsp;
  <a href="CHANGELOG.md">Changelog</a>
</p>

---

## `v0.15.0` Visual Gallery

<table>
  <tr>
    <th align="center">Rox Studio TV Home (Dark)</th>
    <th align="center">Rox Studio TV Home (Light)</th>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/v0.15.0/tv_home_rox_dark.png" width="420" alt="Rox Studio dark TV launcher home screen with signature-red ROX wordmark and 4-app dock" /></td>
    <td align="center"><img src="docs/images/v0.15.0/tv_home_rox_light.png" width="420" alt="Rox Studio light TV launcher home screen with signature-red ROX wordmark and frosted 4-app dock" /></td>
  </tr>
  <tr>
    <td align="center"><sub>Adaptive dark Rox Studio backdrop · frosted dock · zero ads</sub></td>
    <td align="center"><sub>Adaptive light Rox Studio backdrop · crisp legibility across themes</sub></td>
  </tr>
</table>

<p align="center">
  <img src="docs/images/v0.15.0/tv_quick_settings_brightness.png" width="760" alt="TV Quick Settings panel over Rox Studio Dark with brightness selected at 60 percent, showing Applies on Rox Home and tvd unavailable" />
</p>
<p align="center">
  <sub><strong>TV Quick Settings</strong> — brightness focused at <code>60%</code> (slider reaches <code>100%</code>; software dim cap <code>&lt;= 191/255</code>, ~<code>74.9%</code>). In this capture, <code>tvd</code> is shown unavailable, dimming applies on Rox Home, and <code>Keep Rox as Home</code> is inactive.</sub>
</p>

<table>
  <tr>
    <th align="center">Phone Remote — Volume Expanded</th>
    <th align="center">Phone Remote — Brightness Expanded</th>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/v0.15.0/phone_volume_expanded.png" width="260" alt="Phone Remote in Material 3 light theme with Trackpad active and the volume side of the split pill expanded" /></td>
    <td align="center"><img src="docs/images/v0.15.0/phone_brightness_expanded.png" width="260" alt="Phone Remote in Material 3 light theme with Trackpad active and the brightness side of the split pill expanded at 60 percent" /></td>
  </tr>
  <tr>
    <td align="center"><sub>Trackpad · D-pad · Mouse · Volume slider expanded</sub></td>
    <td align="center"><sub>Morphing split pill · Brightness slider expanded at <code>60%</code></sub></td>
  </tr>
</table>

<!-- VIDEO DEMO — Founder upload slot: drag-and-drop the v0.15.0 walkthrough MP4 into a GitHub Release asset or comment editor and replace this comment block with a link/embed. Keep all MP4 binaries outside Git. -->

---

## Key Features

- **Phone Remote (`phone-app/`)** — Trackpad, D-pad, mouse pointer, phone-to-TV keyboard input, app launcher, Quick HDMI shortcut, live Now Playing, Simple Mode, TV Health, and a morphing **volume/brightness split pill**.
- **Rox Studio & Dual UI** — Material 3 (default) and iOS Glass themes (`Frosted` and `Liquid` finishes; `Liquid` uses AGSL on supported devices) with adaptive light/dark **Rox Studio** signature-red wallpapers, plus custom photos, slideshow rotation, and a foreground screensaver.
- **TV Quick Settings & Brightness Cap** — Quick controls for Wi-Fi, Bluetooth, Inputs, Power, Volume, Brightness, Appearance & wallpaper, LocalSend, and watchdog status. The brightness slider reaches `100%` while enforcing a `<= 191/255` (~`74.9%`) software dim cap to avoid blacking out the screen. Missing `tvd` does not by itself restrict dimming to Rox Home: when overlay permission is already granted, system-wide software dimming can still operate without `tvd`; without overlay permission (or on some TVs), dimming applies only to Rox Home.
- **Opt-In `Keep Rox as Home` Watchdog** — Disabled by default. Requires a compatible `tvd` helper running on the TV to keep Rox as Home without root; turn it off before restoring another Home launcher.
- **LocalSend v2.1 Receiver** — Wake-on-share receiver with explicit TV approve/decline gating. Saves to app-private storage by default, with optional `Downloads`, `Pictures`, or USB destinations via `tvd` (path validation and atomic writes). Transfers use unencrypted HTTP — use only on a trusted LAN.
- **Voice Control & Optional AI** — Built-in local commands work without an API key. Speech recognition requests offline mode first, though network usage may still occur depending on your device and installed language packs. Optional bring-your-own-key (BYOK) AI supports English, Hinglish, Hindi, and Punjabi (or local Ollama / LM Studio / llama.cpp).
- **Guided Setup & Rollback Snapshots** — Step-by-step setup wizard with review-before-apply toggles, live `RuntimeConfig` overrides, bloatware scanner, QR pairing, opt-in redacted diagnostics/bug reports, and saved rollback snapshots.

---

## 2-Minute Quick Setup

<sub><em>Setup typically takes about 2 minutes once debugging is enabled on your TV (timing varies by TV model and prompts).</em></sub>

1. **Download & install on your phone:** Grab **`RoxController-v0.15.0.apk`** (includes the offline TV bundle) from the **[v0.15.0 release](https://github.com/gabruu-saini/Rox-Controller/releases/tag/v0.15.0)** or **[latest release](https://github.com/gabruu-saini/Rox-Controller/releases/latest)**.
2. **Enable debugging on your Android TV (trusted Wi-Fi only):**
   - Open **Settings → System → About** and tap **Build** 7 times to unlock Developer Options.
   - Under **Settings → Developer Options**, enable **USB / Network Debugging** (`:5555`), or use **Wireless Debugging** for supported 6-digit pairing (Android 12+ phone + supported TV).
   - Note your TV's Wi-Fi IP address under **Settings → Network**.
3. **Run the guided Setup Wizard:**
   - Open **Rox Controller** on your phone on the same trusted Wi-Fi network.
   - Go to **More → Setup & Pairing → Setup Wizard**, enter your TV IP (or pair with a 6-digit wireless pairing code on supported devices), and approve the debugging prompt on your TV.
   - Choose your theme, wallpaper, layout preset, optional Private DNS, and safe optimizations → review every toggle → apply to TV.
4. **Customize or roll back later:** Re-open the wizard anytime, or use **More → Advanced → Undo / Rollback Setup** to restore recorded pre-setup settings (turn off **Keep Rox as Home** first if you enabled it).

<details>
<summary><strong>Optional: Deploy via PC or build from source</strong></summary>

Full details, troubleshooting, and reproducible build instructions live in **[docs/SETUP.md](docs/SETUP.md)** and **[docs/DISTRIBUTION.md](docs/DISTRIBUTION.md)**.

```bash
# Deploy release binaries via PC + ADB (place RoxControllerTV-v0.15.0.apk and tvd-* beside the script)
./scripts/deploy-tv-rust.sh <TV_IP>:5555

# Build & run unit tests locally
cd tv-daemon      && cargo test --locked && cargo build --locked --release && ./target/release/tvd --selftest
cd ../tv-launcher && ./gradlew testReleaseUnitTest assembleRelease
cd ../phone-app   && ./gradlew testReleaseUnitTest assembleRelease

# Optional: embed offline TV artifacts inside the phone APK (git-ignored)
./scripts/bundle-tv-assets.sh
```
</details>

---

## Architecture

### `v0.15.0` Release Sizes

| Component | Artifact | Size | Notes |
|---|---|---|---|
| **Phone remote** | `RoxController-v0.15.0.apk` | `1.87 MiB` (`1,958,939` B) | `com.rox.controller` (`versionCode 17`); includes offline TV bundle |
| **TV launcher** | `RoxControllerTV-v0.15.0.apk` | `1.13 MiB` (`1,181,714` B) | `com.rox.controller.tv` (`versionCode 16`); R8-minified release |
| **ARMv7 helper** | `tvd-armv7` | `365.0 KiB` (`373,788` B) | Rust 2021 `std` only · 0 external crates |
| **ARM64 helper** | `tvd-aarch64` | `507.0 KiB` (`519,200` B) | Rust 2021 `std` only · 0 external crates |

Both Android modules use first-party **Java 17** source with **`android.useAndroidX=false`** and no proprietary SDKs. Runtime dependencies are Apache-licensed `dev.mobile:dadb:1.2.10` (which transitively pulls Okio and the Kotlin stdlib runtime) plus `com.google.zxing:core:3.5.3` on the phone app for QR pairing.

```mermaid
flowchart LR
    Releases["GitHub Releases\n(HTTPS + SHA-256)"] -. "2a. Download & verify" .-> Phone["Phone App\n(Rox Controller +\noffline tv-bundle/)"]
    Phone -- "1. Wi-Fi ADB :5555 / wireless pairing\n2b. Deploy TV APK + tvd over ADB" --> TV["Android TV"]
    Phone -- "3. Authenticated LAN HTTP\n:8080 (X-Rox-Token / X-Token)" --> TVD["tvd (Rust Helper)\n0 external crates"]
    TVD -- "Direct /dev/input, /dev/uhid,\n/proc & storage helpers" --> TV
    TVD -- "Loopback 127.0.0.1:8081\n(X-Tvd-Secret)" --> Launcher["TV Launcher\n(RuntimeConfig JSON)"]
    Phone -. "Fallback HTTP :8080\nwhen tvd is unavailable" .-> Launcher
```

- **Wi-Fi Provisioning & Wireless Pairing:** Connects over local TCP ADB (`:5555`) with a persistent per-phone RSA keypair (`AdbKeyStore`), or via 6-digit wireless pairing (`STLS` / `SPAKE2` over TLS 1.3) on Android 12+ phones with supported TVs.
- **Hybrid Artifact Delivery:** Verifies release downloads over HTTPS using constant-time SHA-256 checks (`MessageDigest.isEqual`) and falls back to the offline `assets/tv-bundle/` embedded inside `RoxController-v0.15.0.apk`.
- **Live `RuntimeConfig` Overrides:** Updates dock order, columns, greeting, theme, wallpaper settings, and hidden apps atomically via `.tmp` + `fsync` + `.bak` fallback (`GET`/`POST /api/config`, `POST /api/config/reset`).
- **Java Server Fallback:** When `tvd` is unavailable or not running on a device, `tv-launcher` serves authenticated LAN HTTP requests on `:8080` directly.

---

## Privacy & Safety

- **Trusted-Network LAN HTTP:** Phone↔TV remote control (`:8080`) and LocalSend v2.1 transfers use **unencrypted HTTP**. Run Rox Controller only on a trusted local Wi-Fi network.
- **Voice & Optional Cloud AI:** Built-in local commands run without an API key. Speech recognition requests offline mode first, though network usage may still occur depending on your phone and installed language packs. Optional BYOK cloud AI sends requests directly to the provider you choose when enabled.
- **Keystore-Backed Credentials (with Plaintext Fallback):** API keys and pairing tokens are stored locally on your phone using `AndroidKeyStore` AES-256-GCM encryption (`SecureKeyStore`) when available, with a plaintext fallback if Keystore encryption fails, and `android:allowBackup="false"`. Keys are never hardcoded or forwarded to the TV; when optional cloud AI is configured, the API key is transmitted with command requests to the selected provider for authentication.
- **LocalSend Approval & Storage:** Every LocalSend v2.1 transfer requires explicit TV approve/decline consent. Files default to app-private storage, with optional `Downloads`, `Pictures`, or USB destinations via `tvd` (validated paths and atomic writes) over unencrypted HTTP.
- **Default-Off Home Watchdog:** `Keep Rox as Home` is **off by default**, requires compatible `tvd`, and can be turned off from Quick Settings or the phone app before choosing another Home launcher.
- **Software Dim Cap:** The brightness slider reaches `100%`, while software dimming is capped at `<= 191/255` (~`74.9%`) to prevent blackout overlays.
- **Rollback Snapshot Scope:** `Undo / Rollback Setup` restores recorded values from the saved snapshot (dock layout, animation scales, Private DNS baseline including unset `null`, Quick HDMI shortcut, and disabled apps). Review toggles before applying changes.
- **Schema & Package Guardrails:** AI personalization uses validated JSON presets (zero raw shell output), protects critical system/input/Rox packages from being disabled, allowlists Private DNS hosts (`dns.adguard-dns.com`, `family.adguard-dns.com`, `one.one.one.one`), and previews opt-in diagnostic exports before sharing.

---

## Multi-Provider Voice AI (Bring Your Own Key)

Every API key is stored locally on your phone via `SecureKeyStore` (`AndroidKeyStore` AES-256-GCM when available, with a plaintext fallback if Keystore encryption fails) — never hardcoded or sent to the TV. When optional cloud AI is configured, the API key is transmitted with command requests to the selected provider for authentication. Built-in local commands work without any API key.

| Provider | Fast Model | Smart Model | Notes |
|---|---|---|---|
| **Google Gemini** | `gemini-3.1-flash-lite` | `gemini-3-flash-preview` | Great multilingual (English, Hinglish, Hindi, Punjabi) |
| **OpenAI (GPT)** | `gpt-4o-mini` | `gpt-4o` | Bring your `sk-...` key |
| **Anthropic Claude** | `claude-haiku-4-5-20251001` | `claude-sonnet-4-5-20250929` | Bring your `sk-ant-...` key |
| **Groq (Llama Fast)** | `llama-3.1-8b-instant` | `llama-3.3-70b-versatile` | Bring your `gsk_...` key |
| **OpenRouter** | `google/gemini-2.5-flash-lite` | `anthropic/claude-sonnet-4.5` | Bring your `sk-or-...` key |
| **Offline Local AI** | `qwen2.5:7b` (configurable) | `qwen2.5:7b` | Ollama / LM Studio / llama.cpp |
| **Built-in Instant** | — | — | Local matcher, zero API key required |

---

## Contributing, Bugs & Security

- **Issues & feature requests:** [Open an issue](https://github.com/gabruu-saini/Rox-Controller/issues/new/choose)
- **Contributing:** [CONTRIBUTING.md](CONTRIBUTING.md) · **Code of Conduct:** [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)
- **Security Policy:** [SECURITY.md](SECURITY.md) · **Distribution & Reproducible Builds:** [docs/DISTRIBUTION.md](docs/DISTRIBUTION.md) · **Changelog:** [CHANGELOG.md](CHANGELOG.md)

## Creator & Support

Built by **Ashween Singh Saini (`Gabruu.Saini` · Rox Designs)** — CS student, Rust systems builder & security researcher from Punjab, India.

- **Website:** [gabruu-saini.online](https://gabruu-saini.online)
- **GitHub:** [@gabruu-saini](https://github.com/gabruu-saini)
- **Instagram:** [@gabruu.saini](https://instagram.com/gabruu.saini)
- **Buy Me a Coffee:** [buymeacoffee.com/gabruu.saini](https://buymeacoffee.com/gabruu.saini)

## License & Third-Party Notices

Licensed under the **[MIT License](LICENSE)** — Copyright (c) 2026 **Ashween Singh Saini (Gabruu.Saini) / Rox Designs**.

- Third-party MIT license notices for derived components in `tv-launcher/` are preserved in [tv-launcher/LICENSE](tv-launcher/LICENSE).
