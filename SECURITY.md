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
- **Destructive actions:** Rebooting the TV always requires explicit confirmation on the phone.
- **Cleartext LAN note:** `usesCleartextTraffic="true"` is enabled specifically for local Wi-Fi communication with your TV (`http://<tv-ip>:8080`) and optional local Ollama / LM Studio servers (`http://<lan-ip>:11434`). Do not expose port `8080` directly to the public internet.
