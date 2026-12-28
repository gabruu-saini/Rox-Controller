use crate::sys::{self, CmdError, CommandOutput};
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const MAX_BODY: u64 = 64;
pub const SETTINGS_BIN: &str = "/system/bin/settings";
pub const APPOPS_BIN: &str = "/system/bin/appops";
pub const LAUNCHER_PKG: &str = "com.rox.controller.tv";
pub const TOTAL_DEADLINE: Duration = Duration::from_millis(3500);
pub const PER_CMD_TIMEOUT: Duration = Duration::from_millis(800);
pub const OUTPUT_CAP: usize = 4096;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BrightnessCmd {
    Set(u8),
    Reset,
}

pub trait CmdRunner {
    fn run(
        &self,
        program: &str,
        args: &[&str],
        deadline: Instant,
        cap: usize,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<CommandOutput, CmdError>;
}

pub struct SystemRunner;

impl CmdRunner for SystemRunner {
    fn run(
        &self,
        program: &str,
        args: &[&str],
        deadline: Instant,
        cap: usize,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<CommandOutput, CmdError> {
        sys::run_checked_until(program, args, deadline, cap, cancelled)
    }
}

#[derive(Default)]
struct State {
    owned: bool,
    orig_mode: Option<u8>,
    orig_level: Option<u8>,
    last_verified_mode: Option<u8>,
    last_verified_level: Option<u8>,
    uncertain: bool,
}

pub struct Controller {
    inner: Mutex<State>,
}

impl Controller {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(State::default()),
        }
    }

    pub fn apply<R: CmdRunner>(&self, cmd: BrightnessCmd, runner: &R) -> (u16, String) {
        let Ok(mut state) = self.inner.try_lock() else {
            return err(503, "busy");
        };
        let deadline = Instant::now() + TOTAL_DEADLINE;
        match cmd {
            BrightnessCmd::Set(value) => apply_set(&mut state, value, runner, deadline),
            BrightnessCmd::Reset => apply_reset(&mut state, runner, deadline),
        }
    }

    pub fn grant_overlay<R: CmdRunner>(&self, runner: &R) -> (u16, String) {
        let Ok(_guard) = self.inner.try_lock() else {
            return err(503, "busy");
        };
        let deadline = Instant::now() + PER_CMD_TIMEOUT;
        match run_write(
            runner,
            APPOPS_BIN,
            &["set", LAUNCHER_PKG, "SYSTEM_ALERT_WINDOW", "allow"],
            deadline,
        ) {
            Ok(()) => (200, "{\"ok\":true}".to_string()),
            Err(WriteErr::Denied) => err(403, "denied"),
            Err(WriteErr::Uncertain) => err(503, "uncertain"),
            Err(WriteErr::Failed) => err(500, "write_failed"),
        }
    }
}

/// Safe hardware floor: maps 0..=255 wire byte into 128..=255 immediately before argv construction.
pub fn hardware_floor_level(value: u8) -> u8 {
    128u8.saturating_add(value / 2)
}

fn skip_ws(b: &[u8], mut i: usize) -> usize {
    while i < b.len() && matches!(b[i], b' ' | b'\t' | b'\r' | b'\n') {
        i += 1;
    }
    i
}

fn match_lit(b: &[u8], i: usize, lit: &[u8]) -> bool {
    b.len() >= i + lit.len() && &b[i..i + lit.len()] == lit
}

/// Strictly parses `{"value":N}` (0..=255, no leading zeros, no escapes/extras) or `{"reset":true}`.
pub fn parse_brightness_body(body: &[u8]) -> Option<BrightnessCmd> {
    if body.is_empty() || body.len() as u64 > MAX_BODY {
        return None;
    }
    if std::str::from_utf8(body).is_err() {
        return None;
    }
    let mut i = skip_ws(body, 0);
    if i >= body.len() || body[i] != b'{' {
        return None;
    }
    i = skip_ws(body, i + 1);
    let cmd = if match_lit(body, i, b"\"value\"") {
        i = skip_ws(body, i + 7);
        if i >= body.len() || body[i] != b':' {
            return None;
        }
        i = skip_ws(body, i + 1);
        let (val, next_i) = parse_u8_strict(body, i)?;
        i = next_i;
        BrightnessCmd::Set(val)
    } else if match_lit(body, i, b"\"reset\"") {
        i = skip_ws(body, i + 7);
        if i >= body.len() || body[i] != b':' {
            return None;
        }
        i = skip_ws(body, i + 1);
        if !match_lit(body, i, b"true") {
            return None;
        }
        i += 4;
        BrightnessCmd::Reset
    } else {
        return None;
    };
    i = skip_ws(body, i);
    if i >= body.len() || body[i] != b'}' {
        return None;
    }
    i = skip_ws(body, i + 1);
    if i != body.len() {
        return None;
    }
    Some(cmd)
}

/// Strictly parses `{"allow":true}`.
pub fn parse_overlay_body(body: &[u8]) -> Option<()> {
    if body.is_empty() || body.len() as u64 > MAX_BODY {
        return None;
    }
    if std::str::from_utf8(body).is_err() {
        return None;
    }
    let mut i = skip_ws(body, 0);
    if i >= body.len() || body[i] != b'{' {
        return None;
    }
    i = skip_ws(body, i + 1);
    if !match_lit(body, i, b"\"allow\"") {
        return None;
    }
    i = skip_ws(body, i + 7);
    if i >= body.len() || body[i] != b':' {
        return None;
    }
    i = skip_ws(body, i + 1);
    if !match_lit(body, i, b"true") {
        return None;
    }
    i = skip_ws(body, i + 4);
    if i >= body.len() || body[i] != b'}' {
        return None;
    }
    i = skip_ws(body, i + 1);
    if i != body.len() {
        return None;
    }
    Some(())
}

/// Parses `0|[1-9][0-9]{0,2}` accumulated in `u16`, checks `0..=255`, then narrows to `u8`.
fn parse_u8_strict(b: &[u8], start: usize) -> Option<(u8, usize)> {
    if start >= b.len() {
        return None;
    }
    let first = b[start];
    if !first.is_ascii_digit() {
        return None;
    }
    if first == b'0' {
        // Reject leading zeros like 00, 01.
        if start + 1 < b.len() && b[start + 1].is_ascii_digit() {
            return None;
        }
        return Some((0u8, start + 1));
    }
    let mut acc: u16 = 0;
    let mut i = start;
    let mut digits = 0usize;
    while i < b.len() && b[i].is_ascii_digit() {
        digits += 1;
        if digits > 3 {
            return None;
        }
        acc = acc * 10 + (b[i] - b'0') as u16;
        i += 1;
    }
    if acc > 255 {
        return None;
    }
    Some((acc as u8, i))
}

fn err(code: u16, reason: &'static str) -> (u16, String) {
    (code, format!("{{\"ok\":false,\"error\":\"{}\"}}", reason))
}

enum ReadErr {
    Denied,
    Uncertain,
    Invalid,
    Failed,
}

enum WriteErr {
    Denied,
    Uncertain,
    Failed,
}

fn cmd_deadline(deadline: Instant) -> Option<Instant> {
    let now = Instant::now();
    if now >= deadline {
        return None;
    }
    Some(deadline.min(now + PER_CMD_TIMEOUT))
}

fn looks_denied(stderr: &str) -> bool {
    let lower = stderr.to_ascii_lowercase();
    lower.contains("securityexception")
        || lower.contains("permission denial")
        || lower.contains("not allowed")
        || lower.contains("permission denied")
        || lower.contains("operation not permitted")
}

fn parse_single_decimal(stdout: &str) -> Option<u32> {
    let t = stdout.trim();
    if t.is_empty() || !t.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    t.parse::<u32>().ok()
}

fn run_read_decimal<R: CmdRunner>(
    runner: &R,
    key: &str,
    deadline: Instant,
) -> Result<u32, ReadErr> {
    let Some(call_deadline) = cmd_deadline(deadline) else {
        return Err(ReadErr::Uncertain);
    };
    let never = || false;
    let out = match runner.run(
        SETTINGS_BIN,
        &["get", "system", key],
        call_deadline,
        OUTPUT_CAP,
        &never,
    ) {
        Ok(o) => o,
        Err(CmdError::Timeout) | Err(CmdError::Cancelled) => return Err(ReadErr::Uncertain),
        Err(CmdError::Spawn) | Err(CmdError::Truncated) | Err(CmdError::Wait) => {
            return Err(ReadErr::Failed);
        }
    };
    let Ok(stderr) = std::str::from_utf8(&out.stderr) else {
        return Err(ReadErr::Failed);
    };
    let stderr_trim = stderr.trim();
    if out.status != Some(0) {
        return Err(if looks_denied(stderr_trim) {
            ReadErr::Denied
        } else {
            ReadErr::Failed
        });
    }
    if !stderr_trim.is_empty() {
        return Err(if looks_denied(stderr_trim) {
            ReadErr::Denied
        } else {
            ReadErr::Failed
        });
    }
    let Ok(stdout) = std::str::from_utf8(&out.stdout) else {
        return Err(ReadErr::Invalid);
    };
    parse_single_decimal(stdout).ok_or(ReadErr::Invalid)
}

fn run_write<R: CmdRunner>(
    runner: &R,
    program: &str,
    args: &[&str],
    deadline: Instant,
) -> Result<(), WriteErr> {
    let Some(call_deadline) = cmd_deadline(deadline) else {
        return Err(WriteErr::Uncertain);
    };
    let never = || false;
    let out = match runner.run(program, args, call_deadline, OUTPUT_CAP, &never) {
        Ok(o) => o,
        Err(CmdError::Timeout) | Err(CmdError::Cancelled) => return Err(WriteErr::Uncertain),
        Err(CmdError::Spawn) | Err(CmdError::Truncated) | Err(CmdError::Wait) => {
            return Err(WriteErr::Failed);
        }
    };
    let Ok(stderr) = std::str::from_utf8(&out.stderr) else {
        return Err(WriteErr::Failed);
    };
    let Ok(stdout) = std::str::from_utf8(&out.stdout) else {
        return Err(WriteErr::Failed);
    };
    let stderr_trim = stderr.trim();
    let stdout_trim = stdout.trim();
    if out.status != Some(0) {
        return Err(if looks_denied(stderr_trim) || looks_denied(stdout_trim) {
            WriteErr::Denied
        } else {
            WriteErr::Failed
        });
    }
    if !stderr_trim.is_empty() || !stdout_trim.is_empty() {
        return Err(if looks_denied(stderr_trim) || looks_denied(stdout_trim) {
            WriteErr::Denied
        } else {
            WriteErr::Failed
        });
    }
    Ok(())
}

fn read_pair<R: CmdRunner>(runner: &R, deadline: Instant) -> Result<(u8, u8), ReadErr> {
    let mode_raw = run_read_decimal(runner, "screen_brightness_mode", deadline)?;
    if mode_raw > 1 {
        return Err(ReadErr::Invalid);
    }
    let level_raw = run_read_decimal(runner, "screen_brightness", deadline)?;
    if level_raw == 0 || level_raw > 255 {
        return Err(ReadErr::Invalid);
    }
    Ok((mode_raw as u8, level_raw as u8))
}

fn apply_set<R: CmdRunner>(
    state: &mut State,
    value: u8,
    runner: &R,
    deadline: Instant,
) -> (u16, String) {
    let target_h = hardware_floor_level(value);
    let target_h_str = target_h.to_string();

    let need_baseline = state.orig_mode.is_none()
        && state.orig_level.is_none()
        && !state.uncertain
        && !state.owned;
    if need_baseline {
        let (orig_mode, orig_level) = match read_pair(runner, deadline) {
            Ok(pair) => pair,
            Err(ReadErr::Denied) => return err(403, "denied"),
            Err(ReadErr::Uncertain) => return err(503, "uncertain"),
            Err(ReadErr::Invalid) => return err(503, "unavailable"),
            Err(ReadErr::Failed) => return err(500, "write_failed"),
        };
        // Avoid switching out of auto onto an unsafe stored level below 128.
        if orig_mode == 1 && orig_level < 128 {
            return err(503, "unavailable");
        }
        state.orig_mode = Some(orig_mode);
        state.orig_level = Some(orig_level);
    } else if state.orig_mode.is_none() || state.orig_level.is_none() {
        return err(503, "uncertain");
    }

    let orig_mode = state.orig_mode.unwrap_or(0);
    let orig_level = state.orig_level.unwrap_or(128);

    // Manual-first fixed argv sequence.
    if let Err(e) = run_write(
        runner,
        SETTINGS_BIN,
        &["put", "system", "screen_brightness_mode", "0"],
        deadline,
    ) {
        return match e {
            WriteErr::Denied => {
                if need_baseline {
                    state.orig_mode = None;
                    state.orig_level = None;
                }
                err(403, "denied")
            }
            WriteErr::Uncertain => {
                state.uncertain = true;
                err(503, "uncertain")
            }
            WriteErr::Failed => {
                if need_baseline {
                    state.orig_mode = None;
                    state.orig_level = None;
                }
                err(500, "write_failed")
            }
        };
    }

    if let Err(e) = run_write(
        runner,
        SETTINGS_BIN,
        &["put", "system", "screen_brightness", &target_h_str],
        deadline,
    ) {
        // Attempt bounded rollback of owned mode only when we captured a fresh baseline cleanly.
        if matches!(e, WriteErr::Denied | WriteErr::Failed)
            && need_baseline
            && orig_mode == 1
            && orig_level >= 128
        {
            match run_write(
                runner,
                SETTINGS_BIN,
                &["put", "system", "screen_brightness_mode", "1"],
                deadline,
            ) {
                Ok(()) => {
                    state.orig_mode = None;
                    state.orig_level = None;
                }
                Err(_) => {
                    // Retain original-mode ownership metadata when rollback cannot be verified.
                    state.uncertain = true;
                    return err(503, "uncertain");
                }
            }
        } else {
            state.uncertain = true;
        }
        return match e {
            WriteErr::Denied => err(403, "denied"),
            WriteErr::Uncertain => err(503, "uncertain"),
            WriteErr::Failed => err(500, "write_failed"),
        };
    }

    // Verify both mode=0 and level==h.
    let verified = match read_pair(runner, deadline) {
        Ok(pair) => pair,
        Err(ReadErr::Denied) => {
            state.uncertain = true;
            return err(403, "denied");
        }
        Err(_) => {
            state.uncertain = true;
            return err(503, "uncertain");
        }
    };
    if verified != (0, target_h) {
        state.uncertain = true;
        return err(503, "uncertain");
    }

    state.owned = true;
    state.last_verified_mode = Some(0);
    state.last_verified_level = Some(target_h);
    state.uncertain = false;

    (
        200,
        format!(
            "{{\"ok\":true,\"value\":{},\"systemValue\":{},\"mode\":0}}",
            value, target_h
        ),
    )
}

fn apply_reset<R: CmdRunner>(state: &mut State, runner: &R, deadline: Instant) -> (u16, String) {
    if !state.owned
        && !state.uncertain
        && state.orig_mode.is_none()
        && state.orig_level.is_none()
    {
        return (200, "{\"ok\":true,\"released\":true}".to_string());
    }
    if state.uncertain {
        return err(503, "uncertain");
    }
    let (Some(orig_mode), Some(orig_level), Some(last_mode), Some(last_level)) = (
        state.orig_mode,
        state.orig_level,
        state.last_verified_mode,
        state.last_verified_level,
    ) else {
        return err(503, "uncertain");
    };

    let current = match read_pair(runner, deadline) {
        Ok(pair) => pair,
        Err(ReadErr::Denied) => return err(403, "denied"),
        Err(_) => return err(503, "uncertain"),
    };

    // External change: relinquish ownership without clobbering user/OEM setting.
    if current != (last_mode, last_level) {
        *state = State::default();
        return (200, "{\"ok\":true,\"released\":true}".to_string());
    }

    let restore_level = orig_level.max(128);
    let restore_level_str = restore_level.to_string();
    let restore_mode_str = if orig_mode == 1 { "1" } else { "0" };

    if let Err(e) = run_write(
        runner,
        SETTINGS_BIN,
        &["put", "system", "screen_brightness", &restore_level_str],
        deadline,
    ) {
        if matches!(e, WriteErr::Uncertain) {
            state.uncertain = true;
        }
        return match e {
            WriteErr::Denied => err(403, "denied"),
            WriteErr::Uncertain => err(503, "uncertain"),
            WriteErr::Failed => err(500, "write_failed"),
        };
    }

    if let Err(e) = run_write(
        runner,
        SETTINGS_BIN,
        &["put", "system", "screen_brightness_mode", restore_mode_str],
        deadline,
    ) {
        state.uncertain = true;
        return match e {
            WriteErr::Denied => err(403, "denied"),
            WriteErr::Uncertain => err(503, "uncertain"),
            WriteErr::Failed => err(500, "write_failed"),
        };
    }

    let verified = match read_pair(runner, deadline) {
        Ok(pair) => pair,
        Err(_) => {
            state.uncertain = true;
            return err(503, "uncertain");
        }
    };
    if verified != (orig_mode, restore_level) {
        state.uncertain = true;
        return err(503, "uncertain");
    }

    *state = State::default();
    (200, "{\"ok\":true,\"released\":true}".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;
    use std::collections::VecDeque;

    struct ScriptedRunner {
        calls: RefCell<Vec<(String, Vec<String>)>>,
        replies: RefCell<VecDeque<Result<CommandOutput, CmdError>>>,
    }

    impl ScriptedRunner {
        fn new(replies: Vec<Result<CommandOutput, CmdError>>) -> Self {
            Self {
                calls: RefCell::new(Vec::new()),
                replies: RefCell::new(replies.into()),
            }
        }

        fn calls(&self) -> Vec<(String, Vec<String>)> {
            self.calls.borrow().clone()
        }

        fn ok(stdout: &str) -> Result<CommandOutput, CmdError> {
            Ok(CommandOutput {
                status: Some(0),
                stdout: stdout.as_bytes().to_vec(),
                stderr: Vec::new(),
            })
        }

        fn ok_err(stdout: &str, stderr: &str) -> Result<CommandOutput, CmdError> {
            Ok(CommandOutput {
                status: Some(0),
                stdout: stdout.as_bytes().to_vec(),
                stderr: stderr.as_bytes().to_vec(),
            })
        }

        fn fail(code: i32, stderr: &str) -> Result<CommandOutput, CmdError> {
            Ok(CommandOutput {
                status: Some(code),
                stdout: Vec::new(),
                stderr: stderr.as_bytes().to_vec(),
            })
        }
    }

    impl CmdRunner for ScriptedRunner {
        fn run(
            &self,
            program: &str,
            args: &[&str],
            deadline: Instant,
            cap: usize,
            _cancelled: &dyn Fn() -> bool,
        ) -> Result<CommandOutput, CmdError> {
            let rem = deadline
                .checked_duration_since(Instant::now())
                .expect("command deadline must remain in the future");
            assert!(rem <= PER_CMD_TIMEOUT && rem > Duration::ZERO);
            assert_eq!(cap, OUTPUT_CAP);
            assert!(program == SETTINGS_BIN || program == APPOPS_BIN);
            assert!(!args.contains(&"sh") && !args.contains(&"-c") && !args.contains(&"su"));
            for a in args {
                assert!(!a.contains("disable") && !a.contains("hide") && !a.contains("uninstall"));
            }
            self.calls.borrow_mut().push((
                program.to_string(),
                args.iter().map(|s| s.to_string()).collect(),
            ));
            self.replies
                .borrow_mut()
                .pop_front()
                .unwrap_or(Err(CmdError::Spawn))
        }
    }

    #[test]
    fn hardware_floor_exhaustive_0_to_255_monotonic_and_bounded() {
        let mut prev = 0u8;
        for v in 0u8..=255u8 {
            let h = hardware_floor_level(v);
            assert!(h >= 128, "floor violated at v={}: h={}", v, h);
            assert!(h >= prev, "non-monotonic at v={}: {} < {}", v, h, prev);
            prev = h;
        }
        assert_eq!(hardware_floor_level(0), 128);
        assert_eq!(hardware_floor_level(1), 128);
        assert_eq!(hardware_floor_level(2), 129);
        assert_eq!(hardware_floor_level(128), 192);
        assert_eq!(hardware_floor_level(254), 255);
        assert_eq!(hardware_floor_level(255), 255);
    }

    #[test]
    fn strict_parsers_accept_valid_and_reject_corpus() {
        assert_eq!(parse_brightness_body(b"{\"value\":0}"), Some(BrightnessCmd::Set(0)));
        assert_eq!(parse_brightness_body(b" { \"value\" : 128 } \n"), Some(BrightnessCmd::Set(128)));
        assert_eq!(parse_brightness_body(b"{\"value\":255}"), Some(BrightnessCmd::Set(255)));
        assert_eq!(parse_brightness_body(b"{\"reset\":true}"), Some(BrightnessCmd::Reset));
        assert_eq!(parse_overlay_body(b"{\"allow\":true}"), Some(()));
        assert_eq!(parse_overlay_body(b" { \"allow\" : true } "), Some(()));

        for bad in [
            &b""[..],
            b"{}",
            b"{\"value\":-1}",
            b"{\"value\":256}",
            b"{\"value\":01}",
            b"{\"value\":00}",
            b"{\"value\":+1}",
            b"{\"value\":1.0}",
            b"{\"value\":1e2}",
            b"{\"value\":\"128\"}",
            b"{\"value\":true}",
            b"{\"value\":null}",
            b"{\"value\":10,\"value\":20}",
            b"{\"value\":10,\"extra\":1}",
            b"{\"value\":1 0}",
            b"{\"value\":10;id}",
            b"{\"val\\u0075e\":10}",
            b"{\"value\":999999999999999999999}",
            b"{\"value\":10} junk",
            b"\xef\xbb\xbf{\"value\":10}",
            b"{\"value\":\xff}",
            b"{\"reset\":false}",
            b"{\"reset\":1}",
            b"{\"reset\":true,\"value\":1}",
            b"{\"reset\":\"true\"}",
            b"{\"value\":10}                                                        ",
        ] {
            assert_eq!(parse_brightness_body(bad), None, "expected reject for {:?}", bad);
        }

        for bad in [
            &b""[..],
            b"{\"allow\":false}",
            b"{\"allow\":1}",
            b"{\"allow\":\"true\"}",
            b"{\"allow\":true,\"pkg\":\"x\"}",
            b"{\"allow\":true} x",
            b"{\"\\u0061llow\":true}",
        ] {
            assert_eq!(parse_overlay_body(bad), None, "expected reject for {:?}", bad);
        }
    }

    #[test]
    fn set_sequence_manual_first_and_verifies_safe_floor() {
        let ctrl = Controller::new();
        let runner = ScriptedRunner::new(vec![
            ScriptedRunner::ok("1\n"),   // orig mode
            ScriptedRunner::ok("200\n"), // orig level
            ScriptedRunner::ok(""),      // put mode 0
            ScriptedRunner::ok(""),      // put level 192
            ScriptedRunner::ok("0\n"),   // verify mode
            ScriptedRunner::ok("192\n"), // verify level
        ]);
        let (code, body) = ctrl.apply(BrightnessCmd::Set(128), &runner);
        assert_eq!(code, 200);
        assert_eq!(body, "{\"ok\":true,\"value\":128,\"systemValue\":192,\"mode\":0}");
        let calls = runner.calls();
        assert_eq!(calls.len(), 6);
        assert_eq!(calls[2].1, vec!["put", "system", "screen_brightness_mode", "0"]);
        assert_eq!(calls[3].1, vec!["put", "system", "screen_brightness", "192"]);
    }

    #[test]
    fn set_skips_unsafe_auto_original_and_invalid_zero_without_writes() {
        let ctrl = Controller::new();
        let unsafe_auto = ScriptedRunner::new(vec![
            ScriptedRunner::ok("1\n"),
            ScriptedRunner::ok("100\n"),
        ]);
        let (code, body) = ctrl.apply(BrightnessCmd::Set(128), &unsafe_auto);
        assert_eq!(code, 503);
        assert!(body.contains("unavailable"));
        assert_eq!(unsafe_auto.calls().len(), 2);

        let zero_orig = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("0\n"),
        ]);
        let (code2, _) = ctrl.apply(BrightnessCmd::Set(128), &zero_orig);
        assert_eq!(code2, 503);
        assert_eq!(zero_orig.calls().len(), 2);
    }

    #[test]
    fn set_rolls_back_mode_on_clean_level_write_failure() {
        let ctrl = Controller::new();
        let runner = ScriptedRunner::new(vec![
            ScriptedRunner::ok("1\n"),
            ScriptedRunner::ok("180\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::fail(1, "boom"),
            ScriptedRunner::ok(""), // rollback mode 1
        ]);
        let (code, body) = ctrl.apply(BrightnessCmd::Set(128), &runner);
        assert_eq!(code, 500);
        assert!(body.contains("write_failed"));
        assert_eq!(runner.calls().len(), 5);
        assert_eq!(runner.calls()[4].1, vec!["put", "system", "screen_brightness_mode", "1"]);
    }

    #[test]
    fn set_preserves_ownership_and_returns_503_when_rollback_fails() {
        for rollback_reply in [
            ScriptedRunner::fail(1, "rollback boom"),
            ScriptedRunner::fail(255, "Permission denial"),
            Err(CmdError::Timeout),
        ] {
            let ctrl = Controller::new();
            let runner = ScriptedRunner::new(vec![
                ScriptedRunner::ok("1\n"),
                ScriptedRunner::ok("180\n"),
                ScriptedRunner::ok(""),
                ScriptedRunner::fail(1, "level write boom"),
                rollback_reply,
            ]);
            let (code, body) = ctrl.apply(BrightnessCmd::Set(128), &runner);
            assert_eq!(code, 503);
            assert!(body.contains("uncertain"));
            assert_eq!(runner.calls().len(), 5);
            let st = ctrl.inner.lock().unwrap();
            assert_eq!(st.orig_mode, Some(1));
            assert_eq!(st.orig_level, Some(180));
            assert!(st.uncertain);
            drop(st);
            let (rcode, rbody) = ctrl.apply(BrightnessCmd::Reset, &runner);
            assert_eq!(rcode, 503);
            assert!(rbody.contains("uncertain"));
        }
    }

    #[test]
    fn stderr_on_exit_zero_and_timeout_and_partial_verify_rejected() {
        let ctrl = Controller::new();
        let noisy = ScriptedRunner::new(vec![
            ScriptedRunner::ok_err("0\n", "warning: something"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Set(128), &noisy).0, 500);

        let denied = ScriptedRunner::new(vec![
            ScriptedRunner::fail(255, "SecurityException: Permission denial"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Set(128), &denied).0, 403);

        let timeout = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("200\n"),
            Err(CmdError::Timeout),
        ]);
        let (tc, tb) = ctrl.apply(BrightnessCmd::Set(128), &timeout);
        assert_eq!(tc, 503);
        assert!(tb.contains("uncertain"));
        // Subsequent reset must report uncertain rather than claiming clean release.
        assert_eq!(ctrl.apply(BrightnessCmd::Reset, &timeout).0, 503);

        let ctrl2 = Controller::new();
        let mismatch = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("200\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("150\n"), // wrong verify level
        ]);
        let (mc, mb) = ctrl2.apply(BrightnessCmd::Set(128), &mismatch);
        assert_eq!(mc, 503);
        assert!(mb.contains("uncertain"));
    }

    #[test]
    fn reset_restores_original_with_floor_or_relinquishes_on_external_change() {
        let ctrl = Controller::new();
        // No-op when not owned
        let noop = ScriptedRunner::new(vec![]);
        assert_eq!(ctrl.apply(BrightnessCmd::Reset, &noop), (200, "{\"ok\":true,\"released\":true}".to_string()));
        assert_eq!(noop.calls().len(), 0);

        // Acquire ownership from manual mode 0, level 80 (below floor 128)
        let acquire = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("80\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("192\n"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Set(128), &acquire).0, 200);

        // Restore must clamp restore level up to 128, restore mode last, and verify.
        let restore = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("192\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("128\n"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Reset, &restore).0, 200);
        assert_eq!(restore.calls()[2].1, vec!["put", "system", "screen_brightness", "128"]);
        assert_eq!(restore.calls()[3].1, vec!["put", "system", "screen_brightness_mode", "0"]);

        // Re-acquire and simulate external change -> relinquish without writes.
        let acquire2 = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("200\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("128\n"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Set(0), &acquire2).0, 200);
        let ext = ScriptedRunner::new(vec![
            ScriptedRunner::ok("1\n"),
            ScriptedRunner::ok("210\n"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Reset, &ext).0, 200);
        assert_eq!(ext.calls().len(), 2);
    }

    #[test]
    fn grant_overlay_uses_fixed_argv_and_rejects_failures() {
        let ctrl = Controller::new();
        let ok = ScriptedRunner::new(vec![ScriptedRunner::ok("")]);
        assert_eq!(ctrl.grant_overlay(&ok), (200, "{\"ok\":true}".to_string()));
        assert_eq!(ok.calls()[0].0, APPOPS_BIN);
        assert_eq!(
            ok.calls()[0].1,
            vec!["set", "com.rox.controller.tv", "SYSTEM_ALERT_WINDOW", "allow"]
        );

        let denied = ScriptedRunner::new(vec![ScriptedRunner::fail(1, "Permission denied")]);
        assert_eq!(ctrl.grant_overlay(&denied).0, 403);

        let noisy = ScriptedRunner::new(vec![ScriptedRunner::ok_err("ok", "")]);
        assert_eq!(ctrl.grant_overlay(&noisy).0, 500);

        // Busy lock returns 503.
        let locked = ctrl.inner.lock().unwrap();
        assert_eq!(ctrl.grant_overlay(&ok).0, 503);
        assert_eq!(ctrl.apply(BrightnessCmd::Reset, &ok).0, 503);
        drop(locked);
    }

    #[test]
    fn preserves_auto_baseline_across_uncertain_rollback_until_verified_reset() {
        let ctrl = Controller::new();
        // 1. First SET captures auto mode (1, 180); level write fails and rollback fails -> 503 uncertain.
        let first_set = ScriptedRunner::new(vec![
            ScriptedRunner::ok("1\n"),
            ScriptedRunner::ok("180\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::fail(1, "level write boom"),
            ScriptedRunner::fail(1, "rollback boom"),
        ]);
        let (c1, b1) = ctrl.apply(BrightnessCmd::Set(128), &first_set);
        assert_eq!(c1, 503);
        assert!(b1.contains("uncertain"));
        assert_eq!(first_set.calls().len(), 5);

        // 2. Second SET must NOT re-read modified system settings; it keeps original (1, 180) baseline.
        let second_set = ScriptedRunner::new(vec![
            ScriptedRunner::ok(""),      // put mode 0
            ScriptedRunner::ok(""),      // put level 160
            ScriptedRunner::ok("0\n"),   // verify mode
            ScriptedRunner::ok("160\n"), // verify level
        ]);
        let (c2, b2) = ctrl.apply(BrightnessCmd::Set(64), &second_set);
        assert_eq!(c2, 200);
        assert_eq!(b2, "{\"ok\":true,\"value\":64,\"systemValue\":160,\"mode\":0}");
        assert_eq!(second_set.calls().len(), 4);
        assert_eq!(second_set.calls()[0].1, vec!["put", "system", "screen_brightness_mode", "0"]);
        assert_eq!(second_set.calls()[1].1, vec!["put", "system", "screen_brightness", "160"]);
        {
            let st = ctrl.inner.lock().unwrap();
            assert_eq!(st.orig_mode, Some(1));
            assert_eq!(st.orig_level, Some(180));
            assert!(st.owned);
            assert!(!st.uncertain);
        }

        // 3. Verified RESET restores original auto mode (1) and level (180) and clears baseline.
        let reset = ScriptedRunner::new(vec![
            ScriptedRunner::ok("0\n"),
            ScriptedRunner::ok("160\n"),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok(""),
            ScriptedRunner::ok("1\n"),
            ScriptedRunner::ok("180\n"),
        ]);
        assert_eq!(ctrl.apply(BrightnessCmd::Reset, &reset), (200, "{\"ok\":true,\"released\":true}".to_string()));
        assert_eq!(reset.calls()[2].1, vec!["put", "system", "screen_brightness", "180"]);
        assert_eq!(reset.calls()[3].1, vec!["put", "system", "screen_brightness_mode", "1"]);
        let st = ctrl.inner.lock().unwrap();
        assert!(!st.owned && !st.uncertain && st.orig_mode.is_none() && st.orig_level.is_none());
    }

    #[test]
    fn expired_instant_deadline_skips_spawn_via_system_runner() {
        let marker = std::env::temp_dir().join(format!(
            "rox_brightness_deadline_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&marker);
        let cmd = format!("touch {}", marker.display());
        let expired = Instant::now() - Duration::from_millis(25);
        let runner = SystemRunner;
        let res = run_write(&runner, "/bin/sh", &["-c", &cmd], expired);
        assert!(matches!(res, Err(WriteErr::Uncertain)));
        assert!(!marker.exists(), "expired deadline must not spawn child");
        let direct = runner.run("/bin/sh", &["-c", &cmd], expired, OUTPUT_CAP, &|| false);
        assert_eq!(direct, Err(CmdError::Timeout));
        assert!(!marker.exists(), "SystemRunner must pass absolute Instant without rebasing");
    }
}
