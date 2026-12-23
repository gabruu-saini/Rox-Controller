## Summary
- 

## Affected Component(s)
- [ ] `phone-app/`
- [ ] `tv-daemon/`
- [ ] `tv-launcher/`
- [ ] `scripts/` / `docs/` / `.github/`

## Verification Checklist
- [ ] Builds cleanly with zero new warnings/errors
- [ ] For `tv-daemon/`: `cargo run --release -- --selftest` passes
- [ ] For `phone-app/`: verified on device or emulator (include screenshot for UI changes)
- [ ] No hardcoded API keys, tokens, APKs, `personal.properties`, or local paths committed
- [ ] Motion respects `UiKit.motionReduced(ctx)` (for UI/animation changes)
