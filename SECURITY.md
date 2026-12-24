# Security Policy

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.
Instead, use GitHub's private vulnerability reporting (**Security → Advisories → Report a vulnerability**) on [gabruu-saini/Rox-Controller](https://github.com/gabruu-saini/Rox-Controller), or reach out via [gabruu-saini.online](https://gabruu-saini.online).

## Built-in Security Model

- **Paired token auth:** Every TV endpoint except `/`, `/index.html`, `/icon.png`, `/favicon.ico`, `/api/pair`, and `/api/pair/status` requires a paired `X-Token` (or `?t=`).
- **DNS-rebinding protection:** Both `tvd` and `PhoneServer` reject non-IP `Host` headers (`403`).
- **Loopback secret:** Internal endpoints (`/internal/ping`, `/internal/reload-tokens`, `/internal/tokens`) are restricted to loopback sockets and require constant-time-verified `X-Tvd-Secret`.
- **No hardcoded AI keys:** Every AI provider key is stored privately per phone in `SharedPreferences` and never embedded in source files or APKs.
- **No shell interpolation:** `tvd` passes sanitized printable ASCII / clamped integer args directly via `Command::new(...)` and raw `/dev/input` + `/dev/uhid` writes.
- **ADB RSA keypair handling (`AdbKeyStore`, `feat/adb-ai-setup`):** Each phone stores its own persistent RSA ADB keypair privately in app storage (`filesDir/adb/adbkey` and `adbkey.pub`, both git-ignored), displays only a truncated SHA-256 fingerprint, and cleanly regenerates keys if missing or corrupted. `WirelessPairingAdapter` is currently a documented stub (TCP ADB `:5555` only on trusted LANs).
- **Strict command allowlisting & protected packages (`TvBackupStore`, `TvPersonalizePlan`):** Apply/undo actions emit only fixed ADB commands (`settings put global ...`, `pm trim-caches 999G`, `pm disable-user --user 0 <pkg>`, `pm enable --user 0 <pkg>`) filtered through `isSafeShellCommand` (rejecting control characters and shell metacharacters). Package names must match a strict regex and cannot match the hard protected package allowlist (`PROTECTED_EXACT` / `PROTECTED_PREFIXES`).
- **Zero raw AI shell output (`TvAiPlanner`, `TvPersonalizePlan`):** TV personalization uses GUI controls only (zero prompt typing) and accepts strictly validated JSON schema fields — never raw shell commands from an AI model. Invalid or unavailable AI responses fall back to the deterministic offline heuristic planner, changes require a **Review & Toggle** preview before execution, and rollback snapshots back one-tap **Undo TV setup changes**.
- **Private DNS allowlist:** `private_dns_specifier` accepts only `dns.adguard-dns.com`, `family.adguard-dns.com`, and `one.one.one.one`; any other hostname is rejected and falls back to `opportunistic` mode.
- **Verified hybrid artifact delivery (`TvProvisioner`):** GitHub Release downloads require HTTPS and constant-time SHA-256 verification (`MessageDigest.isEqual`); offline fallback files in `assets/tv-bundle/` are verified against `manifest.json` SHA-256 digests.
- **Authenticated runtime config override (`RuntimeConfig`):** `GET`/`POST /api/config` and `POST /api/config/reset` require paired `X-Token` auth (proxied through `tvd`), enforce a `64 KB` payload limit with strict schema sanitization, and persist atomically (`.tmp` + `fsync` + `.bak` fallback).
- **Destructive actions:** Rebooting the TV always requires explicit confirmation on the phone.
- **Cleartext LAN note:** `usesCleartextTraffic="true"` is enabled specifically for local Wi-Fi communication with your TV (`http://<tv-ip>:8080`) and optional local Ollama / LM Studio servers (`http://<lan-ip>:11434`). Do not expose port `8080` directly to the public internet.
