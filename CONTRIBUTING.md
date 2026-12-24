# Contributing to Rox Controller

Thanks for contributing to **Rox Controller**! Everything is kept lightweight, fast, dependency-minimal, and privacy-respecting.

## Quick Fork & PR Workflow

1. Fork [gabruu-saini/Rox-Controller](https://github.com/gabruu-saini/Rox-Controller) and clone your fork.
2. Create a feature branch from `main`:
   ```bash
   git checkout -b feat/my-change
   ```
3. Make focused edits, keeping the architecture lean:
   - **`phone-app/`**: pure Java (zero heavy UI frameworks so the release APK stays ~100 KB), Material 3 Expressive + Dynamic Color, honor `UiKit.motionReduced(ctx)`.
   - **`tv-daemon/`**: zero external Rust crates (`std` only) unless strictly justified — keep binaries tiny and cross-compilable for `armv7-linux-androideabi` and `aarch64-linux-android`.
   - **`tv-launcher/`**: keep automatic pure-Java fallback intact if `tvd` is absent, preserve atomic writes/`.bak` fallback in `RuntimeConfig`, and keep `tv-launcher/LICENSE` untouched.
   - **TV setup & AI personalization (`feat/adb-ai-setup`)**: never emit raw shell commands from AI responses; route all plans through `TvPersonalizePlan` schema validation, `PROTECTED_EXACT`/`PROTECTED_PREFIXES`, the Private DNS allowlist, and `TvBackupStore.isSafeShellCommand`.
4. Build and verify before opening a PR:
   ```bash
   # Rust daemon
   cd tv-daemon && cargo build --release && ./target/release/tvd --selftest

   # Phone remote (unit tests + release APK)
   cd ../phone-app && ./gradlew testReleaseUnitTest assembleRelease --no-daemon

   # TV launcher (unit tests + release APK)
   cd ../tv-launcher && ./gradlew testReleaseUnitTest assembleRelease --no-daemon
   ```
5. Double-check no secrets, keys, APKs, `adbkey`/`adbkey.pub`, `assets/tv-bundle/`, `personal.properties`, or local paths are staged:
   ```bash
   git diff --cached | grep -E "AIza[0-9A-Za-z_-]{20,}|ghp_[0-9A-Za-z]+|sk-ant-[A-Za-z0-9_-]{20,}|gsk_[A-Za-z0-9]{20,}" || echo "Clean"
   ```
6. Open a Pull Request describing the change and attaching screenshots if UI changed.

## Adding a New AI Provider

All AI providers live in `phone-app/app/src/main/java/com/rox/controller/AiAssistant.java`. Add a `ProviderMeta` entry in `PROVIDERS` and wire it in `plan()` (OpenAI-compatible endpoints reuse `callOpenAiCompat()`). Never hardcode API keys or ship default keys.

## License

By contributing, you agree that your contributions will be licensed under the repository's [MIT License](LICENSE).
