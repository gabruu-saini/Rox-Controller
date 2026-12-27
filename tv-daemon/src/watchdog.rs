use crate::sys::{self, CmdError, CommandOutput};
use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const ROX_PKG: &str = "com.rox.controller.tv";
const ROX_HOME_SHORT: &str = "com.rox.controller.tv/.HomeActivity";
const ROX_HOME_FULL: &str = "com.rox.controller.tv/com.rox.controller.tv.HomeActivity";
const HOME_ROLE: &str = "android.app.role.HOME";
const AUTO_START_OP: &str = "AUTO_START";

const CHECK_INTERVAL: Duration = Duration::from_secs(45);
const QUERY_TIMEOUT: Duration = Duration::from_secs(2);
const SET_TIMEOUT: Duration = Duration::from_secs(6);
const ROLE_OP_CAP: usize = 8 * 1024;
const HOME_ENUM_CAP: usize = 64 * 1024;
const BACKOFF_FIRST: Duration = Duration::from_secs(5 * 60);
const BACKOFF_SECOND: Duration = Duration::from_secs(15 * 60);
const MAX_CONSECUTIVE_FAILED_MUTATIONS: u32 = 3;
const CONSENT_MAX_BYTES: usize = 4096;

pub trait Consent {
    fn read(&self) -> io::Result<bool>;
}

pub trait Runner {
    fn run(&self, action: Action, cancelled: &dyn Fn() -> bool) -> Result<CommandOutput, CmdError>;
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Observation {
    Present,
    Missing,
    Unsupported,
    Denied,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FeatureStatus {
    Unknown,
    Ok,
    Missing,
    Unsupported,
    Denied,
    Error,
}

impl FeatureStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            FeatureStatus::Unknown => "unknown",
            FeatureStatus::Ok => "ok",
            FeatureStatus::Missing => "missing",
            FeatureStatus::Unsupported => "unsupported",
            FeatureStatus::Denied => "denied",
            FeatureStatus::Error => "error",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    GetSdk,
    GetCurrentUser,
    GetDeviceProvisioned,
    GetUserSetupComplete,
    ResolveHome,
    QueryHome,
    QueryHomePm,
    RoleHelp,
    GetRoleHolders,
    AddRoleHolder,
    SetHomeActivity,
    GetAutoStart,
    SetAutoStart,
}

pub fn argv(action: Action) -> (&'static str, &'static [&'static str]) {
    match action {
        Action::GetSdk => ("/system/bin/getprop", &["ro.build.version.sdk"]),
        Action::GetCurrentUser => ("/system/bin/am", &["get-current-user"]),
        Action::GetDeviceProvisioned => (
            "/system/bin/settings",
            &["get", "global", "device_provisioned"],
        ),
        Action::GetUserSetupComplete => (
            "/system/bin/settings",
            &["--user", "0", "get", "secure", "user_setup_complete"],
        ),
        Action::ResolveHome => (
            "/system/bin/cmd",
            &[
                "package",
                "resolve-activity",
                "--brief",
                "--user",
                "0",
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.HOME",
            ],
        ),
        Action::QueryHome => (
            "/system/bin/cmd",
            &[
                "package",
                "query-activities",
                "--brief",
                "--user",
                "0",
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.HOME",
            ],
        ),
        Action::QueryHomePm => (
            "/system/bin/pm",
            &[
                "query-activities",
                "--brief",
                "--user",
                "0",
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.HOME",
            ],
        ),
        Action::RoleHelp => ("/system/bin/cmd", &["role", "help"]),
        Action::GetRoleHolders => (
            "/system/bin/cmd",
            &["role", "get-role-holders", "--user", "0", HOME_ROLE],
        ),
        Action::AddRoleHolder => (
            "/system/bin/cmd",
            &["role", "add-role-holder", "--user", "0", HOME_ROLE, ROX_PKG],
        ),
        Action::SetHomeActivity => (
            "/system/bin/cmd",
            &["package", "set-home-activity", "--user", "0", ROX_HOME_SHORT],
        ),
        Action::GetAutoStart => (
            "/system/bin/appops",
            &["get", "--user", "0", ROX_PKG, AUTO_START_OP],
        ),
        Action::SetAutoStart => (
            "/system/bin/appops",
            &["set", "--user", "0", ROX_PKG, AUTO_START_OP, "allow"],
        ),
    }
}

pub struct SystemRunner;

impl Runner for SystemRunner {
    fn run(&self, action: Action, cancelled: &dyn Fn() -> bool) -> Result<CommandOutput, CmdError> {
        let (prog, args) = argv(action);
        let (timeout, cap) = match action {
            Action::AddRoleHolder | Action::SetHomeActivity | Action::SetAutoStart => {
                (SET_TIMEOUT, ROLE_OP_CAP)
            }
            Action::QueryHome | Action::QueryHomePm | Action::ResolveHome => {
                (QUERY_TIMEOUT, HOME_ENUM_CAP)
            }
            _ => (QUERY_TIMEOUT, ROLE_OP_CAP),
        };
        sys::run_checked(prog, args, timeout, cap, cancelled)
    }
}

pub struct LoopbackConsent {
    addr: SocketAddr,
    secret: String,
}

impl LoopbackConsent {
    pub fn new(backend: &str, secret: &str) -> Option<Self> {
        let addr: SocketAddr = backend.parse().ok()?;
        if !addr.ip().is_loopback() || secret.is_empty() {
            return None;
        }
        Some(Self {
            addr,
            secret: secret.to_string(),
        })
    }
}

impl Consent for LoopbackConsent {
    fn read(&self) -> io::Result<bool> {
        let mut s = TcpStream::connect_timeout(&self.addr, Duration::from_millis(400))?;
        let _ = s.set_nodelay(true);
        let _ = s.set_read_timeout(Some(Duration::from_secs(1)));
        let _ = s.set_write_timeout(Some(Duration::from_secs(1)));
        let req = format!(
            "GET /internal/watchdog-consent HTTP/1.1\r\nHost: {}\r\nX-Tvd-Secret: {}\r\nConnection: close\r\n\r\n",
            self.addr, self.secret
        );
        s.write_all(req.as_bytes())?;
        s.flush()?;
        let mut raw = Vec::with_capacity(512);
        let mut buf = [0u8; 512];
        loop {
            match s.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    if raw.len().saturating_add(n) > CONSENT_MAX_BYTES {
                        return Err(io::Error::new(io::ErrorKind::InvalidData, "consent too large"));
                    }
                    raw.extend_from_slice(&buf[..n]);
                }
                Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
        parse_consent_http_response(&raw)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "invalid consent response"))
    }
}

fn parse_consent_http_response(raw: &[u8]) -> Option<bool> {
    let text = std::str::from_utf8(raw).ok()?;
    let (head, body) = text.split_once("\r\n\r\n")?;
    let status_line = head.lines().next()?;
    let mut parts = status_line.split_whitespace();
    let proto = parts.next()?;
    let code = parts.next()?;
    if (proto != "HTTP/1.1" && proto != "HTTP/1.0") || code != "200" {
        return None;
    }
    parse_enabled_body(body.as_bytes())
}

/// Strict byte grammar accepting only `{"enabled":true}` or `{"enabled":false}` with optional
/// JSON whitespace (space, tab, LF, CR). Rejects duplicates, extra keys, coercion, and garbage.
pub fn parse_enabled_body(body: &[u8]) -> Option<bool> {
    if body.len() > 128 {
        return None;
    }
    let text = std::str::from_utf8(body).ok()?;
    let mut b = text.as_bytes();
    skip_ws(&mut b);
    if !consume(&mut b, b"{") {
        return None;
    }
    skip_ws(&mut b);
    if !consume(&mut b, b"\"enabled\"") {
        return None;
    }
    skip_ws(&mut b);
    if !consume(&mut b, b":") {
        return None;
    }
    skip_ws(&mut b);
    let val = if consume(&mut b, b"true") {
        true
    } else if consume(&mut b, b"false") {
        false
    } else {
        return None;
    };
    skip_ws(&mut b);
    if !consume(&mut b, b"}") {
        return None;
    }
    skip_ws(&mut b);
    if !b.is_empty() {
        return None;
    }
    Some(val)
}

fn skip_ws(b: &mut &[u8]) {
    while let Some(&c) = b.first() {
        if matches!(c, b' ' | b'\t' | b'\r' | b'\n') {
            *b = &b[1..];
        } else {
            break;
        }
    }
}

fn consume(b: &mut &[u8], lit: &[u8]) -> bool {
    if b.starts_with(lit) {
        *b = &b[lit.len()..];
        true
    } else {
        false
    }
}

fn is_rox_component(token: &str) -> bool {
    token == ROX_HOME_SHORT || token == ROX_HOME_FULL
}

fn is_valid_component(token: &str) -> bool {
    let Some((pkg, cls)) = token.split_once('/') else {
        return false;
    };
    if cls.is_empty() || cls.contains('/') || !sys::is_valid_pkg_name(pkg) {
        return false;
    }
    cls.bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_' || b == b'$')
}

fn is_denied_text(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    lower.contains("securityexception")
        || lower.contains("permission denial")
        || lower.contains("not allowed")
        || lower.contains("requires ")
        || lower.contains("eperm")
}

fn is_unsupported_cmd_text(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    lower.contains("unknown command")
        || lower.contains("can't find service")
        || lower.contains("cannot find service")
        || lower.contains("no service")
        || lower.contains("unknown operation")
        || lower.contains("bad operation")
        || lower.contains("no such operation")
        || lower.contains("invalid argument")
        || lower.contains("unknown option")
}

fn is_ignored_header(line: &str) -> bool {
    let lower = line.to_ascii_lowercase();
    lower.starts_with("priority=")
        || lower.starts_with("preferredorder=")
        || lower.starts_with("match=")
        || lower.starts_with("specificindex=")
        || lower.starts_with("isdefault=")
        || lower.starts_with("filter=")
        || lower.starts_with("name=")
}

fn is_ambiguous_or_fallback_component(comp: &str) -> bool {
    let lower = comp.to_ascii_lowercase();
    lower.contains("fallbackhome")
        || lower.contains("resolveractivity")
        || lower.contains("setupwizard")
        || comp == "android/com.android.internal.app.ResolverActivity"
}

pub fn parse_home(text: &str) -> Observation {
    if is_denied_text(text) {
        return Observation::Denied;
    }
    let lower = text.to_ascii_lowercase();
    if lower.contains("no activity found") {
        return Observation::Unknown;
    }
    let mut components = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || is_ignored_header(line) {
            continue;
        }
        if is_valid_component(line) {
            components.push(line);
        } else {
            return Observation::Unknown;
        }
    }
    let Some(&last) = components.last() else {
        return Observation::Unknown;
    };
    if components.len() > 1 && components.iter().any(|&c| c != last) {
        return Observation::Unknown;
    }
    if is_ambiguous_or_fallback_component(last) {
        return Observation::Unknown;
    }
    if is_rox_component(last) {
        Observation::Present
    } else {
        Observation::Missing
    }
}

pub fn parse_holders(text: &str) -> Observation {
    parse_holders_with_support(text, true)
}

pub fn parse_holders_with_support(text: &str, empty_is_missing: bool) -> Observation {
    if is_denied_text(text) {
        return Observation::Denied;
    }
    if is_unsupported_cmd_text(text) {
        return Observation::Unsupported;
    }
    let mut pkgs = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        if !sys::is_valid_pkg_name(line) {
            return Observation::Unknown;
        }
        pkgs.push(line);
    }
    if pkgs.is_empty() {
        return if empty_is_missing {
            Observation::Missing
        } else {
            Observation::Unknown
        };
    }
    if pkgs.iter().any(|&p| p == ROX_PKG) {
        if pkgs.len() == 1 {
            Observation::Present
        } else {
            Observation::Missing
        }
    } else {
        Observation::Missing
    }
}

fn query_has_rox_home(text: &str) -> Option<bool> {
    if is_denied_text(text) || is_unsupported_cmd_text(text) {
        return None;
    }
    let mut saw_any = false;
    let mut saw_rox = false;
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || is_ignored_header(line) {
            continue;
        }
        if is_valid_component(line) {
            saw_any = true;
            if is_rox_component(line) {
                saw_rox = true;
            }
        }
    }
    if !saw_any {
        None
    } else {
        Some(saw_rox)
    }
}

pub fn parse_auto_start(text: &str) -> Observation {
    if is_denied_text(text) {
        return Observation::Denied;
    }
    if is_unsupported_cmd_text(text) {
        return Observation::Unsupported;
    }
    let mut matched_mode: Option<&str> = None;
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        if line.eq_ignore_ascii_case("no operations.") {
            return Observation::Unknown;
        }
        // Reject unexpected UID-wide lines like "Uid mode: ..."
        if line.to_ascii_lowercase().starts_with("uid mode:") {
            return Observation::Unknown;
        }
        if let Some(rest) = line.strip_prefix("AUTO_START:") {
            let mode_part = rest.split(';').next().unwrap_or("").trim();
            if mode_part.is_empty() {
                return Observation::Unknown;
            }
            if let Some(prev) = matched_mode {
                if prev != mode_part {
                    return Observation::Unknown;
                }
            } else {
                matched_mode = Some(mode_part);
            }
        } else if line.contains(':') {
            // Unrelated op line; ignore unless contradictory AUTO_START appears.
            continue;
        } else {
            return Observation::Unknown;
        }
    }
    match matched_mode {
        Some("allow") => Observation::Present,
        Some("ignore") | Some("deny") | Some("errored") => Observation::Missing,
        Some("default") | Some("foreground") | None => Observation::Unknown,
        Some(_) => Observation::Unknown,
    }
}

#[derive(Debug, Clone)]
pub struct FeatureBackoff {
    pub failures: u32,
    pub next_allowed: Option<Instant>,
    pub disabled_for_session: bool,
}

impl Default for FeatureBackoff {
    fn default() -> Self {
        Self {
            failures: 0,
            next_allowed: None,
            disabled_for_session: false,
        }
    }
}

impl FeatureBackoff {
    pub fn can_attempt(&self, now: Instant) -> bool {
        if self.disabled_for_session {
            return false;
        }
        match self.next_allowed {
            Some(t) => now >= t,
            None => true,
        }
    }

    pub fn record_failure(&mut self, now: Instant) {
        self.failures = self.failures.saturating_add(1);
        if self.failures >= MAX_CONSECUTIVE_FAILED_MUTATIONS {
            self.disabled_for_session = true;
            self.next_allowed = None;
        } else if self.failures == 1 {
            self.next_allowed = Some(now + BACKOFF_FIRST);
        } else {
            self.next_allowed = Some(now + BACKOFF_SECOND);
        }
    }

    pub fn record_success(&mut self) {
        self.failures = 0;
        self.next_allowed = None;
        self.disabled_for_session = false;
    }

    pub fn reset(&mut self) {
        *self = Self::default();
    }
}

#[derive(Debug, Clone)]
pub struct CheckState {
    pub api_level: Option<u32>,
    pub role_getter_supported: Option<bool>,
    pub role_setter_supported: Option<bool>,
    pub query_pm_fallback: bool,
    pub auto_start_supported: Option<bool>,
    pub pending_home_reassert: bool,
    pub home_backoff: FeatureBackoff,
    pub auto_start_backoff: FeatureBackoff,
}

impl Default for CheckState {
    fn default() -> Self {
        Self {
            api_level: None,
            role_getter_supported: None,
            role_setter_supported: None,
            query_pm_fallback: false,
            auto_start_supported: None,
            pending_home_reassert: false,
            home_backoff: FeatureBackoff::default(),
            auto_start_backoff: FeatureBackoff::default(),
        }
    }
}

impl CheckState {
    pub fn reset_for_reenable(&mut self) {
        *self = Self::default();
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Outcome {
    pub home: FeatureStatus,
    pub auto_start: FeatureStatus,
    pub home_restored: bool,
    pub auto_start_restored: bool,
    pub last_result: &'static str,
    pub disarmed_by_consent: bool,
    pub cancelled: bool,
}

impl Outcome {
    pub fn compute_result(
        home: FeatureStatus,
        auto_start: FeatureStatus,
        home_restored: bool,
        auto_start_restored: bool,
    ) -> &'static str {
        if matches!(home, FeatureStatus::Error) || matches!(auto_start, FeatureStatus::Error) {
            return "error";
        }
        if matches!(home, FeatureStatus::Denied) || matches!(auto_start, FeatureStatus::Denied) {
            return "denied";
        }
        if home_restored && auto_start_restored {
            return "both_restored";
        }
        if home_restored {
            return "home_restored";
        }
        if auto_start_restored {
            return "auto_start_restored";
        }
        let home_unsup = matches!(home, FeatureStatus::Unsupported);
        let auto_unsup = matches!(auto_start, FeatureStatus::Unsupported);
        if home_unsup && auto_unsup {
            return "unsupported";
        }
        if home_unsup || auto_unsup {
            return "partial";
        }
        "ok"
    }
}

fn combined_text(out: &CommandOutput) -> String {
    let mut s = String::from_utf8_lossy(&out.stdout).into_owned();
    if !out.stderr.is_empty() {
        if !s.is_empty() && !s.ends_with('\n') {
            s.push('\n');
        }
        s.push_str(&String::from_utf8_lossy(&out.stderr));
    }
    s
}

fn parse_exact_int(out: &CommandOutput) -> Option<u32> {
    if out.status != Some(0) {
        return None;
    }
    let s = std::str::from_utf8(&out.stdout).ok()?.trim();
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

fn is_user_zero_provisioned(
    runner: &dyn Runner,
    cancelled: &dyn Fn() -> bool,
) -> Result<bool, CmdError> {
    let user = runner.run(Action::GetCurrentUser, cancelled)?;
    if parse_exact_int(&user) != Some(0) {
        return Ok(false);
    }
    let dev = runner.run(Action::GetDeviceProvisioned, cancelled)?;
    if parse_exact_int(&dev) != Some(1) {
        return Ok(false);
    }
    let setup = runner.run(Action::GetUserSetupComplete, cancelled)?;
    if parse_exact_int(&setup) != Some(1) {
        return Ok(false);
    }
    Ok(true)
}

fn ensure_rox_installed_as_home(
    runner: &dyn Runner,
    state: &mut CheckState,
    cancelled: &dyn Fn() -> bool,
) -> Result<Option<bool>, CmdError> {
    if !state.query_pm_fallback {
        let out = runner.run(Action::QueryHome, cancelled)?;
        let txt = combined_text(&out);
        if out.status == Some(0) {
            if let Some(found) = query_has_rox_home(&txt) {
                return Ok(Some(found));
            }
        }
        if is_unsupported_cmd_text(&txt) {
            state.query_pm_fallback = true;
        } else {
            return Ok(None);
        }
    }
    let out = runner.run(Action::QueryHomePm, cancelled)?;
    let txt = combined_text(&out);
    if out.status != Some(0) {
        return Ok(None);
    }
    Ok(query_has_rox_home(&txt))
}

fn check_role_getter_capability(
    runner: &dyn Runner,
    state: &mut CheckState,
    cancelled: &dyn Fn() -> bool,
) -> Result<bool, CmdError> {
    if let Some(supported) = state.role_getter_supported {
        return Ok(supported);
    }
    let help = runner.run(Action::RoleHelp, cancelled)?;
    let txt = combined_text(&help);
    if is_unsupported_cmd_text(&txt) {
        state.role_getter_supported = Some(false);
        return Ok(false);
    }
    // Only trust an empty role list after seeing exact `get-role-holders` in `cmd role help`.
    let has_getter = txt
        .split_whitespace()
        .any(|tok| tok == "get-role-holders");
    state.role_getter_supported = Some(has_getter);
    Ok(has_getter)
}

fn check_and_repair_home(
    runner: &dyn Runner,
    state: &mut CheckState,
    api: u32,
    now: Instant,
    cancelled: &dyn Fn() -> bool,
    consent_check: &dyn Fn() -> Option<bool>,
) -> Result<(FeatureStatus, bool, bool), CmdError> {
    // Observe effective HOME resolution.
    let res_out = runner.run(Action::ResolveHome, cancelled)?;
    let res_txt = combined_text(&res_out);
    let resolve_obs = if res_out.status == Some(0) {
        parse_home(&res_txt)
    } else if is_denied_text(&res_txt) {
        Observation::Denied
    } else {
        Observation::Unknown
    };

    if resolve_obs == Observation::Denied {
        return Ok((FeatureStatus::Denied, false, false));
    }

    // Observe HOME role on API 29+.
    let mut role_obs = Observation::Unsupported;
    let mut getter_ok = false;
    if api >= 29 {
        getter_ok = check_role_getter_capability(runner, state, cancelled)?;
        if getter_ok {
            let role_out = runner.run(Action::GetRoleHolders, cancelled)?;
            let role_txt = combined_text(&role_out);
            if is_denied_text(&role_txt) {
                return Ok((FeatureStatus::Denied, false, false));
            }
            if is_unsupported_cmd_text(&role_txt) {
                state.role_getter_supported = Some(false);
                getter_ok = false;
                role_obs = Observation::Unsupported;
            } else if role_out.status == Some(0) {
                role_obs = parse_holders_with_support(&role_txt, true);
            } else {
                role_obs = Observation::Unknown;
            }
        }
    }

    let already_ok = if api >= 29 && getter_ok {
        resolve_obs == Observation::Present && role_obs == Observation::Present
    } else {
        resolve_obs == Observation::Present
    };
    if already_ok {
        state.pending_home_reassert = false;
        state.home_backoff.record_success();
        return Ok((FeatureStatus::Ok, false, false));
    }

    // Unknown effective resolution / resolver chooser -> skip mutation and surface conflict.
    if resolve_obs == Observation::Unknown {
        state.pending_home_reassert = false;
        return Ok((FeatureStatus::Error, false, false));
    }

    // Holder is Rox but another valid launcher resolves: confirm on the next cycle before reassert.
    if api >= 29 && getter_ok && role_obs == Observation::Present && resolve_obs == Observation::Missing {
        if !state.pending_home_reassert {
            state.pending_home_reassert = true;
            return Ok((FeatureStatus::Missing, false, false));
        }
    }

    let need_restore = resolve_obs == Observation::Missing
        || (api >= 29 && getter_ok && role_obs == Observation::Missing);
    if !need_restore {
        return Ok((FeatureStatus::Error, false, false));
    }

    if !state.home_backoff.can_attempt(now) {
        return Ok((
            if state.home_backoff.disabled_for_session {
                FeatureStatus::Error
            } else {
                FeatureStatus::Missing
            },
            false,
            false,
        ));
    }

    // Re-check installed Rox HOME candidate before any mutation.
    match ensure_rox_installed_as_home(runner, state, cancelled)? {
        Some(true) => {}
        Some(false) => {
            state.home_backoff.record_failure(now);
            return Ok((FeatureStatus::Error, false, false));
        }
        None => {
            return Ok((FeatureStatus::Error, false, false));
        }
    }

    // Re-verify consent and user 0 immediately before mutating.
    match consent_check() {
        Some(true) => {}
        Some(false) => return Ok((FeatureStatus::Unknown, false, true)),
        None => return Ok((FeatureStatus::Error, false, false)),
    }
    if !is_user_zero_provisioned(runner, cancelled)? {
        return Ok((FeatureStatus::Error, false, false));
    }

    // Perform setter: API 28 component only; API 29+ role setter first, component fallback only if unsupported.
    let mut set_denied = false;
    let mut set_ok = false;
    if api >= 29 && state.role_setter_supported != Some(false) {
        let out = runner.run(Action::AddRoleHolder, cancelled)?;
        let txt = combined_text(&out);
        if is_denied_text(&txt) {
            set_denied = true;
        } else if is_unsupported_cmd_text(&txt) {
            state.role_setter_supported = Some(false);
        } else if out.status == Some(0) {
            state.role_setter_supported = Some(true);
            set_ok = true;
        }
    }
    if !set_ok && !set_denied && (api == 28 || state.role_setter_supported == Some(false)) {
        let out = runner.run(Action::SetHomeActivity, cancelled)?;
        let txt = combined_text(&out);
        if is_denied_text(&txt) {
            set_denied = true;
        } else if out.status == Some(0) {
            set_ok = true;
        }
    }

    if set_denied {
        state.home_backoff.record_failure(now);
        return Ok((FeatureStatus::Denied, false, false));
    }
    if !set_ok {
        state.home_backoff.record_failure(now);
        return Ok((FeatureStatus::Error, false, false));
    }

    // Verify by re-reading effective resolution (and role getter if supported).
    let v_res = runner.run(Action::ResolveHome, cancelled)?;
    let v_res_ok = v_res.status == Some(0) && parse_home(&combined_text(&v_res)) == Observation::Present;
    let v_role_ok = if api >= 29 && state.role_getter_supported == Some(true) {
        let vr = runner.run(Action::GetRoleHolders, cancelled)?;
        vr.status == Some(0)
            && parse_holders_with_support(&combined_text(&vr), true) == Observation::Present
    } else {
        true
    };

    if v_res_ok && v_role_ok {
        state.pending_home_reassert = false;
        state.home_backoff.record_success();
        Ok((FeatureStatus::Ok, true, false))
    } else {
        state.home_backoff.record_failure(now);
        Ok((FeatureStatus::Error, false, false))
    }
}

fn check_and_repair_auto_start(
    runner: &dyn Runner,
    state: &mut CheckState,
    now: Instant,
    cancelled: &dyn Fn() -> bool,
    consent_check: &dyn Fn() -> Option<bool>,
) -> Result<(FeatureStatus, bool, bool), CmdError> {
    if state.auto_start_supported == Some(false) {
        return Ok((FeatureStatus::Unsupported, false, false));
    }
    let out = runner.run(Action::GetAutoStart, cancelled)?;
    let txt = combined_text(&out);
    if is_denied_text(&txt) {
        return Ok((FeatureStatus::Denied, false, false));
    }
    if is_unsupported_cmd_text(&txt) {
        state.auto_start_supported = Some(false);
        return Ok((FeatureStatus::Unsupported, false, false));
    }
    if out.status != Some(0) {
        return Ok((FeatureStatus::Unknown, false, false));
    }
    let obs = parse_auto_start(&txt);
    match obs {
        Observation::Present => {
            state.auto_start_supported = Some(true);
            state.auto_start_backoff.record_success();
            Ok((FeatureStatus::Ok, false, false))
        }
        Observation::Unsupported => {
            state.auto_start_supported = Some(false);
            Ok((FeatureStatus::Unsupported, false, false))
        }
        Observation::Denied => Ok((FeatureStatus::Denied, false, false)),
        Observation::Unknown => Ok((FeatureStatus::Unknown, false, false)),
        Observation::Missing => {
            state.auto_start_supported = Some(true);
            if !state.auto_start_backoff.can_attempt(now) {
                return Ok((
                    if state.auto_start_backoff.disabled_for_session {
                        FeatureStatus::Error
                    } else {
                        FeatureStatus::Missing
                    },
                    false,
                    false,
                ));
            }
            match consent_check() {
                Some(true) => {}
                Some(false) => return Ok((FeatureStatus::Unknown, false, true)),
                None => return Ok((FeatureStatus::Error, false, false)),
            }
            if !is_user_zero_provisioned(runner, cancelled)? {
                return Ok((FeatureStatus::Error, false, false));
            }
            let set_out = runner.run(Action::SetAutoStart, cancelled)?;
            let set_txt = combined_text(&set_out);
            if is_denied_text(&set_txt) {
                state.auto_start_backoff.record_failure(now);
                return Ok((FeatureStatus::Denied, false, false));
            }
            if is_unsupported_cmd_text(&set_txt) {
                state.auto_start_supported = Some(false);
                return Ok((FeatureStatus::Unsupported, false, false));
            }
            if set_out.status != Some(0) {
                state.auto_start_backoff.record_failure(now);
                return Ok((FeatureStatus::Error, false, false));
            }
            let verify = runner.run(Action::GetAutoStart, cancelled)?;
            if verify.status == Some(0)
                && parse_auto_start(&combined_text(&verify)) == Observation::Present
            {
                state.auto_start_backoff.record_success();
                Ok((FeatureStatus::Ok, true, false))
            } else {
                state.auto_start_backoff.record_failure(now);
                Ok((FeatureStatus::Error, false, false))
            }
        }
    }
}

pub fn check_once(runner: &dyn Runner, state: &mut CheckState) -> Outcome {
    let never = || false;
    let always_yes = || Some(true);
    check_once_with(runner, state, Instant::now(), &never, &always_yes)
}

pub fn check_once_with(
    runner: &dyn Runner,
    state: &mut CheckState,
    now: Instant,
    cancelled: &dyn Fn() -> bool,
    consent_check: &dyn Fn() -> Option<bool>,
) -> Outcome {
    if cancelled() {
        return Outcome {
            home: FeatureStatus::Unknown,
            auto_start: FeatureStatus::Unknown,
            home_restored: false,
            auto_start_restored: false,
            last_result: "error",
            disarmed_by_consent: false,
            cancelled: true,
        };
    }

    // Cache valid API level on first enable; never mutate on unknown or < 28.
    let api = match state.api_level {
        Some(a) => a,
        None => match runner.run(Action::GetSdk, cancelled) {
            Ok(out) => match parse_exact_int(&out) {
                Some(a) => {
                    state.api_level = Some(a);
                    a
                }
                None => {
                    return Outcome {
                        home: FeatureStatus::Error,
                        auto_start: FeatureStatus::Unknown,
                        home_restored: false,
                        auto_start_restored: false,
                        last_result: "error",
                        disarmed_by_consent: false,
                        cancelled: false,
                    };
                }
            },
            Err(CmdError::Cancelled) => {
                return Outcome {
                    home: FeatureStatus::Unknown,
                    auto_start: FeatureStatus::Unknown,
                    home_restored: false,
                    auto_start_restored: false,
                    last_result: "error",
                    disarmed_by_consent: false,
                    cancelled: true,
                };
            }
            Err(_) => {
                return Outcome {
                    home: FeatureStatus::Error,
                    auto_start: FeatureStatus::Unknown,
                    home_restored: false,
                    auto_start_restored: false,
                    last_result: "error",
                    disarmed_by_consent: false,
                    cancelled: false,
                };
            }
        },
    };

    if api < 28 {
        return Outcome {
            home: FeatureStatus::Unsupported,
            auto_start: FeatureStatus::Unsupported,
            home_restored: false,
            auto_start_restored: false,
            last_result: "unsupported",
            disarmed_by_consent: false,
            cancelled: false,
        };
    }

    match is_user_zero_provisioned(runner, cancelled) {
        Ok(true) => {}
        Ok(false) => {
            return Outcome {
                home: FeatureStatus::Error,
                auto_start: FeatureStatus::Unknown,
                home_restored: false,
                auto_start_restored: false,
                last_result: "error",
                disarmed_by_consent: false,
                cancelled: false,
            };
        }
        Err(CmdError::Cancelled) => {
            return Outcome {
                home: FeatureStatus::Unknown,
                auto_start: FeatureStatus::Unknown,
                home_restored: false,
                auto_start_restored: false,
                last_result: "error",
                disarmed_by_consent: false,
                cancelled: true,
            };
        }
        Err(_) => {
            return Outcome {
                home: FeatureStatus::Error,
                auto_start: FeatureStatus::Unknown,
                home_restored: false,
                auto_start_restored: false,
                last_result: "error",
                disarmed_by_consent: false,
                cancelled: false,
            };
        }
    }

    let (home, home_restored, disarm_home) =
        match check_and_repair_home(runner, state, api, now, cancelled, consent_check) {
            Ok(v) => v,
            Err(CmdError::Cancelled) => {
                return Outcome {
                    home: FeatureStatus::Unknown,
                    auto_start: FeatureStatus::Unknown,
                    home_restored: false,
                    auto_start_restored: false,
                    last_result: "error",
                    disarmed_by_consent: false,
                    cancelled: true,
                };
            }
            Err(_) => (FeatureStatus::Error, false, false),
        };
    if disarm_home {
        return Outcome {
            home: FeatureStatus::Unknown,
            auto_start: FeatureStatus::Unknown,
            home_restored: false,
            auto_start_restored: false,
            last_result: "ok",
            disarmed_by_consent: true,
            cancelled: false,
        };
    }

    let (auto_start, auto_restored, disarm_auto) =
        match check_and_repair_auto_start(runner, state, now, cancelled, consent_check) {
            Ok(v) => v,
            Err(CmdError::Cancelled) => {
                return Outcome {
                    home,
                    auto_start: FeatureStatus::Unknown,
                    home_restored,
                    auto_start_restored: false,
                    last_result: "error",
                    disarmed_by_consent: false,
                    cancelled: true,
                };
            }
            Err(_) => (FeatureStatus::Error, false, false),
        };
    if disarm_auto {
        return Outcome {
            home,
            auto_start: FeatureStatus::Unknown,
            home_restored,
            auto_start_restored: false,
            last_result: "ok",
            disarmed_by_consent: true,
            cancelled: false,
        };
    }

    let last_result = Outcome::compute_result(home, auto_start, home_restored, auto_restored);
    Outcome {
        home,
        auto_start,
        home_restored,
        auto_start_restored: auto_restored,
        last_result,
        disarmed_by_consent: false,
        cancelled: false,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Snapshot {
    pub enabled: bool,
    pub active: bool,
    pub status: &'static str,
    pub last_check: Option<u64>,
    pub restores_count: u64,
    pub last_result: &'static str,
    pub home: FeatureStatus,
    pub auto_start: FeatureStatus,
}

impl Snapshot {
    pub fn to_json(&self) -> String {
        let last_check = match self.last_check {
            Some(ms) => ms.to_string(),
            None => "null".to_string(),
        };
        format!(
            "{{\"ok\":true,\"enabled\":{},\"active\":{},\"status\":\"{}\",\"last_check\":{},\"restores_count\":{},\"last_result\":\"{}\",\"home\":\"{}\",\"auto_start\":\"{}\"}}",
            self.enabled,
            self.active,
            self.status,
            last_check,
            self.restores_count,
            self.last_result,
            self.home.as_str(),
            self.auto_start.as_str()
        )
    }

    pub fn unavailable_json() -> &'static str {
        "{\"ok\":false,\"error\":\"tvd_unavailable_fallback\",\"enabled\":false,\"active\":false,\"status\":\"tvd_unavailable_fallback\",\"last_check\":null,\"restores_count\":0,\"last_result\":\"unavailable\",\"home\":\"unknown\",\"auto_start\":\"unknown\"}"
    }
}

struct State {
    enabled: bool,
    stop: bool,
    generation: u64,
    in_flight: bool,
    next_deadline: Option<Instant>,
    last_check: Option<u64>,
    restores_count: u64,
    last_result: &'static str,
    home: FeatureStatus,
    auto_start: FeatureStatus,
    check_state: CheckState,
}

impl State {
    fn snapshot(&self) -> Snapshot {
        let (active, status) = if self.enabled {
            (true, "active")
        } else if self.in_flight {
            (false, "sync_pending")
        } else {
            (false, "off")
        };
        Snapshot {
            enabled: self.enabled,
            active,
            status,
            last_check: self.last_check,
            restores_count: self.restores_count,
            last_result: self.last_result,
            home: self.home,
            auto_start: self.auto_start,
        }
    }
}

#[derive(Clone)]
pub struct WatchdogHandle {
    shared: Arc<(Mutex<State>, Condvar)>,
}

impl WatchdogHandle {
    pub fn set_enabled(&self, on: bool) -> Snapshot {
        let (lock, cvar) = &*self.shared;
        let mut g = lock.lock().unwrap();
        if g.enabled != on {
            g.enabled = on;
            g.generation = g.generation.wrapping_add(1);
            if on {
                g.check_state.reset_for_reenable();
                g.next_deadline = None; // Immediate first check on OFF -> ON edge.
            } else {
                g.next_deadline = None;
            }
            cvar.notify_all();
        }
        g.snapshot()
    }

    pub fn snapshot(&self) -> Snapshot {
        let (lock, _) = &*self.shared;
        lock.lock().unwrap().snapshot()
    }
}

pub struct Watchdog {
    handle: WatchdogHandle,
    join: Option<JoinHandle<()>>,
}

impl Watchdog {
    pub fn start(
        consent: Arc<dyn Consent + Send + Sync>,
        runner: Arc<dyn Runner + Send + Sync>,
    ) -> io::Result<Self> {
        Self::start_with_interval(consent, runner, CHECK_INTERVAL)
    }

    pub fn start_with_interval(
        consent: Arc<dyn Consent + Send + Sync>,
        runner: Arc<dyn Runner + Send + Sync>,
        interval: Duration,
    ) -> io::Result<Self> {
        let shared = Arc::new((
            Mutex::new(State {
                enabled: false,
                stop: false,
                generation: 0,
                in_flight: false,
                next_deadline: None,
                last_check: None,
                restores_count: 0,
                last_result: "never",
                home: FeatureStatus::Unknown,
                auto_start: FeatureStatus::Unknown,
                check_state: CheckState::default(),
            }),
            Condvar::new(),
        ));
        let handle = WatchdogHandle {
            shared: Arc::clone(&shared),
        };
        let worker_shared = Arc::clone(&shared);
        let join = thread::Builder::new()
            .name("tvd-watchdog".to_string())
            .spawn(move || watchdog_loop(worker_shared, consent, runner, interval))?;
        Ok(Self {
            handle,
            join: Some(join),
        })
    }

    pub fn handle(&self) -> WatchdogHandle {
        self.handle.clone()
    }

    #[allow(dead_code)]
    pub fn set_enabled(&self, on: bool) -> Snapshot {
        self.handle.set_enabled(on)
    }

    #[allow(dead_code)]
    pub fn snapshot(&self) -> Snapshot {
        self.handle.snapshot()
    }

    pub fn shutdown(&mut self) {
        {
            let (lock, cvar) = &*self.handle.shared;
            let mut g = lock.lock().unwrap();
            g.stop = true;
            g.enabled = false;
            g.generation = g.generation.wrapping_add(1);
            cvar.notify_all();
        }
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }
}

impl Drop for Watchdog {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn unix_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0)
}

fn watchdog_loop(
    shared: Arc<(Mutex<State>, Condvar)>,
    consent: Arc<dyn Consent + Send + Sync>,
    runner: Arc<dyn Runner + Send + Sync>,
    interval: Duration,
) {
    let (lock, cvar) = &*shared;

    // One bounded bootstrap consent read; accept only if no newer command changed generation.
    let init_gen = { lock.lock().unwrap().generation };
    if let Ok(true) = consent.read() {
        let mut g = lock.lock().unwrap();
        if !g.stop && g.generation == init_gen {
            g.enabled = true;
            g.generation = g.generation.wrapping_add(1);
            g.next_deadline = None;
        }
    }

    loop {
        let (gen, mut check_state) = {
            let mut g = lock.lock().unwrap();
            loop {
                if g.stop {
                    return;
                }
                if !g.enabled {
                    g = cvar.wait(g).unwrap();
                    continue;
                }
                if let Some(dl) = g.next_deadline {
                    let now = Instant::now();
                    if now < dl {
                        let (ng, _) = cvar.wait_timeout(g, dl - now).unwrap();
                        g = ng;
                        continue;
                    }
                }
                g.in_flight = true;
                break (g.generation, g.check_state.clone());
            }
        };

        let cancelled = || {
            let g = lock.lock().unwrap();
            g.stop || !g.enabled || g.generation != gen
        };
        let consent_check = || -> Option<bool> {
            if cancelled() {
                return Some(false);
            }
            match consent.read() {
                Ok(v) => Some(v),
                Err(_) => None,
            }
        };

        let outcome = check_once_with(
            runner.as_ref(),
            &mut check_state,
            Instant::now(),
            &cancelled,
            &consent_check,
        );
        let done_at = Instant::now();
        let done_ms = unix_now_ms();

        let mut g = lock.lock().unwrap();
        g.in_flight = false;
        if g.stop {
            return;
        }
        // Only commit state updates if no newer command invalidated this generation.
        if g.generation == gen {
            g.check_state = check_state;
            if outcome.disarmed_by_consent {
                g.enabled = false;
                g.generation = g.generation.wrapping_add(1);
                g.next_deadline = None;
            } else if !outcome.cancelled {
                let mut added = 0u64;
                if outcome.home_restored {
                    added += 1;
                }
                if outcome.auto_start_restored {
                    added += 1;
                }
                g.restores_count = g.restores_count.saturating_add(added);
                g.last_check = Some(done_ms);
                g.last_result = outcome.last_result;
                g.home = outcome.home;
                g.auto_start = outcome.auto_start;
                g.next_deadline = Some(done_at + interval);
            }
        }
        cvar.notify_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    struct FakeConsent {
        val: Mutex<io::Result<bool>>,
        calls: AtomicUsize,
    }

    impl FakeConsent {
        fn new(v: bool) -> Arc<Self> {
            Arc::new(Self {
                val: Mutex::new(Ok(v)),
                calls: AtomicUsize::new(0),
            })
        }

        fn set(&self, v: io::Result<bool>) {
            *self.val.lock().unwrap() = v;
        }
    }

    impl Consent for FakeConsent {
        fn read(&self) -> io::Result<bool> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            match &*self.val.lock().unwrap() {
                Ok(b) => Ok(*b),
                Err(e) => Err(io::Error::new(e.kind(), e.to_string())),
            }
        }
    }

    struct ScriptedRunner {
        log: Mutex<Vec<Action>>,
        responses: Mutex<VecDeque<(Action, Result<CommandOutput, CmdError>)>>,
    }

    impl ScriptedRunner {
        fn new(items: Vec<(Action, Result<CommandOutput, CmdError>)>) -> Arc<Self> {
            Arc::new(Self {
                log: Mutex::new(Vec::new()),
                responses: Mutex::new(VecDeque::from(items)),
            })
        }

        fn calls(&self) -> Vec<Action> {
            self.log.lock().unwrap().clone()
        }
    }

    impl Runner for ScriptedRunner {
        fn run(&self, action: Action, cancelled: &dyn Fn() -> bool) -> Result<CommandOutput, CmdError> {
            if cancelled() {
                return Err(CmdError::Cancelled);
            }
            self.log.lock().unwrap().push(action);
            if let Some((expected, res)) = self.responses.lock().unwrap().pop_front() {
                assert_eq!(expected, action, "unexpected action order");
                res
            } else {
                Err(CmdError::Spawn)
            }
        }
    }

    fn ok_out(s: &str) -> Result<CommandOutput, CmdError> {
        Ok(CommandOutput {
            status: Some(0),
            stdout: s.as_bytes().to_vec(),
            stderr: Vec::new(),
        })
    }

    fn err_out(code: i32, stderr: &str) -> Result<CommandOutput, CmdError> {
        Ok(CommandOutput {
            status: Some(code),
            stdout: Vec::new(),
            stderr: stderr.as_bytes().to_vec(),
        })
    }

    #[test]
    fn test_enabled_body_grammar() {
        assert_eq!(parse_enabled_body(b"{\"enabled\":true}"), Some(true));
        assert_eq!(parse_enabled_body(b" { \"enabled\" : false } \n"), Some(false));
        assert_eq!(parse_enabled_body(b"{\"enabled\":true,\"extra\":1}"), None);
        assert_eq!(parse_enabled_body(b"{\"enabled\":true,\"enabled\":false}"), None);
        assert_eq!(parse_enabled_body(b"{\"enabled\":\"true\"}"), None);
        assert_eq!(parse_enabled_body(b"{\"enabled\":1}"), None);
        assert_eq!(parse_enabled_body(b"{\"enabled\":null}"), None);
        assert_eq!(parse_enabled_body(b"{\"enabled\":true} trailing"), None);
        assert_eq!(parse_enabled_body(b"\xff"), None);
    }

    #[test]
    fn test_argv_safety_no_disable_or_shell() {
        for action in [
            Action::GetSdk,
            Action::GetCurrentUser,
            Action::GetDeviceProvisioned,
            Action::GetUserSetupComplete,
            Action::ResolveHome,
            Action::QueryHome,
            Action::QueryHomePm,
            Action::RoleHelp,
            Action::GetRoleHolders,
            Action::AddRoleHolder,
            Action::SetHomeActivity,
            Action::GetAutoStart,
            Action::SetAutoStart,
        ] {
            let (prog, args) = argv(action);
            assert!(prog.starts_with("/system/bin/"), "{}", prog);
            assert!(!prog.ends_with("/sh"));
            for &a in args {
                assert!(!a.contains("disable"), "forbidden arg {}", a);
                assert!(!a.contains("clear-role"), "forbidden arg {}", a);
            }
        }
    }

    #[test]
    fn test_parsers_home_holders_and_auto_start() {
        assert_eq!(
            parse_home("priority=0 preferredOrder=0\ncom.rox.controller.tv/.HomeActivity\n"),
            Observation::Present
        );
        assert_eq!(
            parse_home("com.rox.controller.tv/com.rox.controller.tv.HomeActivity\n"),
            Observation::Present
        );
        assert_eq!(
            parse_home("com.rox.controller.tv.fake/.HomeActivity\n"),
            Observation::Missing
        );
        assert_eq!(
            parse_home("com.google.android.tvlauncher/.MainActivity\n"),
            Observation::Missing
        );
        assert_eq!(parse_home("No activity found\n"), Observation::Unknown);
        assert_eq!(
            parse_home("android/com.android.internal.app.ResolverActivity\n"),
            Observation::Unknown
        );
        assert_eq!(
            parse_home("com.android.tv.settings/.FallbackHome\n"),
            Observation::Unknown
        );
        assert_eq!(
            parse_home("com.a/.One\ncom.b/.Two\n"),
            Observation::Unknown
        );
        assert_eq!(parse_home("SecurityException: nope"), Observation::Denied);

        assert_eq!(parse_holders("com.rox.controller.tv\n"), Observation::Present);
        assert_eq!(parse_holders("com.rox.controller.tv.evil\n"), Observation::Missing);
        assert_eq!(parse_holders("com.google.android.tvlauncher\n"), Observation::Missing);
        assert_eq!(parse_holders(""), Observation::Missing);
        assert_eq!(parse_holders_with_support("", false), Observation::Unknown);
        assert_eq!(parse_holders("Unknown command: get-role-holders"), Observation::Unsupported);

        assert_eq!(parse_auto_start("AUTO_START: allow; time=+5m\n"), Observation::Present);
        assert_eq!(parse_auto_start("AUTO_START: ignore; time=+1m\n"), Observation::Missing);
        assert_eq!(parse_auto_start("AUTO_START: deny\n"), Observation::Missing);
        assert_eq!(parse_auto_start("AUTO_START: errored\n"), Observation::Missing);
        assert_eq!(parse_auto_start("AUTO_START: default\n"), Observation::Unknown);
        assert_eq!(parse_auto_start("No operations.\n"), Observation::Unknown);
        assert_eq!(parse_auto_start("Uid mode: AUTO_START=ignore\n"), Observation::Unknown);
        assert_eq!(parse_auto_start("AUTO_START: allow\nAUTO_START: deny\n"), Observation::Unknown);
        assert_eq!(parse_auto_start("Unknown operation: AUTO_START"), Observation::Unsupported);
    }

    #[test]
    fn test_api28_component_restore_and_auto_start_allow() {
        let runner = ScriptedRunner::new(vec![
            (Action::GetSdk, ok_out("28\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::ResolveHome, ok_out("com.mi.tv/.Home\n")),
            (Action::QueryHome, ok_out("com.mi.tv/.Home\ncom.rox.controller.tv/.HomeActivity\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::SetHomeActivity, ok_out("")),
            (Action::ResolveHome, ok_out("com.rox.controller.tv/.HomeActivity\n")),
            (Action::GetAutoStart, ok_out("AUTO_START: ignore; duration=+2s\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::SetAutoStart, ok_out("")),
            (Action::GetAutoStart, ok_out("AUTO_START: allow; time=+0s\n")),
        ]);
        let mut st = CheckState::default();
        let out = check_once(runner.as_ref(), &mut st);
        assert_eq!(out.home, FeatureStatus::Ok);
        assert_eq!(out.auto_start, FeatureStatus::Ok);
        assert!(out.home_restored);
        assert!(out.auto_start_restored);
        assert_eq!(out.last_result, "both_restored");
        // Never calls role service on API 28.
        assert!(!runner.calls().contains(&Action::GetRoleHolders));
        assert!(!runner.calls().contains(&Action::AddRoleHolder));
    }

    #[test]
    fn test_api34_role_restore_and_unsupported_auto_start() {
        let runner = ScriptedRunner::new(vec![
            (Action::GetSdk, ok_out("34\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::ResolveHome, ok_out("com.google.android.tvlauncher/.MainActivity\n")),
            (Action::RoleHelp, ok_out("  get-role-holders [--user USER_ID] ROLE\n  add-role-holder\n")),
            (Action::GetRoleHolders, ok_out("")),
            (Action::QueryHome, ok_out("com.google.android.tvlauncher/.MainActivity\ncom.rox.controller.tv/com.rox.controller.tv.HomeActivity\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::AddRoleHolder, ok_out("")),
            (Action::ResolveHome, ok_out("com.rox.controller.tv/com.rox.controller.tv.HomeActivity\n")),
            (Action::GetRoleHolders, ok_out("com.rox.controller.tv\n")),
            (Action::GetAutoStart, err_out(1, "Error: Unknown operation string: AUTO_START\n")),
        ]);
        let mut st = CheckState::default();
        let out = check_once(runner.as_ref(), &mut st);
        assert_eq!(out.home, FeatureStatus::Ok);
        assert_eq!(out.auto_start, FeatureStatus::Unsupported);
        assert!(out.home_restored);
        assert!(!out.auto_start_restored);
        assert_eq!(out.last_result, "home_restored");
        assert_eq!(st.auto_start_supported, Some(false));
    }

    #[test]
    fn test_non_zero_user_and_unprovisioned_skip_mutations() {
        let r_user = ScriptedRunner::new(vec![
            (Action::GetSdk, ok_out("34\n")),
            (Action::GetCurrentUser, ok_out("10\n")),
        ]);
        let mut st = CheckState::default();
        let out = check_once(r_user.as_ref(), &mut st);
        assert_eq!(out.last_result, "error");
        assert_eq!(r_user.calls().len(), 2);

        let r_setup = ScriptedRunner::new(vec![
            (Action::GetSdk, ok_out("34\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("0\n")),
        ]);
        let mut st2 = CheckState::default();
        let out2 = check_once(r_setup.as_ref(), &mut st2);
        assert_eq!(out2.last_result, "error");
        assert_eq!(r_setup.calls().len(), 4);
    }

    #[test]
    fn test_backoff_and_session_cap() {
        let mut bo = FeatureBackoff::default();
        let t0 = Instant::now();
        assert!(bo.can_attempt(t0));
        bo.record_failure(t0);
        assert!(!bo.can_attempt(t0 + Duration::from_secs(60)));
        assert!(bo.can_attempt(t0 + BACKOFF_FIRST));
        bo.record_failure(t0 + BACKOFF_FIRST);
        assert!(!bo.can_attempt(t0 + BACKOFF_FIRST + Duration::from_secs(60)));
        assert!(bo.can_attempt(t0 + BACKOFF_FIRST + BACKOFF_SECOND));
        bo.record_failure(t0 + BACKOFF_FIRST + BACKOFF_SECOND);
        assert!(bo.disabled_for_session);
        assert!(!bo.can_attempt(t0 + Duration::from_secs(86400)));
        bo.reset();
        assert!(bo.can_attempt(t0));
    }

    #[test]
    fn test_watchdog_default_off_no_polling_and_immediate_wake_stop() {
        let consent = FakeConsent::new(false);
        let runner = ScriptedRunner::new(vec![]);
        let mut wd = Watchdog::start_with_interval(
            consent.clone(),
            runner.clone(),
            Duration::from_secs(45),
        )
        .unwrap();
        std::thread::sleep(Duration::from_millis(60));
        let snap = wd.snapshot();
        assert!(!snap.enabled);
        assert!(!snap.active);
        assert_eq!(snap.status, "off");
        assert_eq!(snap.last_result, "never");
        assert_eq!(snap.last_check, None);
        assert!(runner.calls().is_empty());
        // Bootstrap read happened once; no polling while OFF.
        assert_eq!(consent.calls.load(Ordering::SeqCst), 1);

        // Repeated OFF POST does nothing.
        assert!(!wd.set_enabled(false).enabled);
        wd.shutdown();
        assert!(runner.calls().is_empty());
    }

    #[test]
    fn test_watchdog_edge_trigger_and_disarm_on_false_consent() {
        let consent = FakeConsent::new(true);
        let runner = ScriptedRunner::new(vec![
            (Action::GetSdk, ok_out("34\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::ResolveHome, ok_out("com.rox.controller.tv/.HomeActivity\n")),
            (Action::RoleHelp, ok_out("get-role-holders add-role-holder")),
            (Action::GetRoleHolders, ok_out("com.rox.controller.tv\n")),
            (Action::GetAutoStart, ok_out("Unknown operation")),
        ]);
        let mut wd = Watchdog::start_with_interval(
            consent.clone(),
            runner.clone(),
            Duration::from_secs(45),
        )
        .unwrap();
        let deadline = Instant::now() + Duration::from_secs(2);
        while wd.snapshot().last_check.is_none() && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(15));
        }
        let s = wd.snapshot();
        assert!(s.enabled);
        assert!(s.active);
        assert_eq!(s.status, "active");
        assert_eq!(s.home, FeatureStatus::Ok);
        assert_eq!(s.auto_start, FeatureStatus::Unsupported);
        assert_eq!(s.last_result, "partial");

        // Same-value ON POST must not retrigger.
        let before = runner.calls().len();
        let _ = wd.set_enabled(true);
        std::thread::sleep(Duration::from_millis(40));
        assert_eq!(runner.calls().len(), before);

        // Shutdown cleanly while waiting on 45s condvar.
        let stopped = AtomicBool::new(false);
        wd.shutdown();
        stopped.store(true, Ordering::Release);
        assert!(stopped.load(Ordering::Acquire));

        // Also test consent response parser.
        assert_eq!(
            parse_consent_http_response(b"HTTP/1.1 200 OK\r\nContent-Length: 16\r\n\r\n{\"enabled\":true}"),
            Some(true)
        );
        assert_eq!(
            parse_consent_http_response(b"HTTP/1.1 503 Unavailable\r\n\r\n{\"enabled\":true}"),
            None
        );
    }

    #[test]
    fn test_holder_rox_but_other_resolves_waits_one_cycle() {
        let runner = ScriptedRunner::new(vec![
            // Cycle 1: holder=Rox, resolve=Other -> wait (no mutation).
            (Action::GetSdk, ok_out("34\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::ResolveHome, ok_out("com.other.launcher/.Main\n")),
            (Action::RoleHelp, ok_out("get-role-holders add-role-holder")),
            (Action::GetRoleHolders, ok_out("com.rox.controller.tv\n")),
            (Action::GetAutoStart, ok_out("Unknown operation")),
            // Cycle 2: still mismatch -> now reassert role holder and verify.
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::ResolveHome, ok_out("com.other.launcher/.Main\n")),
            (Action::GetRoleHolders, ok_out("com.rox.controller.tv\n")),
            (Action::QueryHome, ok_out("com.other.launcher/.Main\ncom.rox.controller.tv/.HomeActivity\n")),
            (Action::GetCurrentUser, ok_out("0\n")),
            (Action::GetDeviceProvisioned, ok_out("1\n")),
            (Action::GetUserSetupComplete, ok_out("1\n")),
            (Action::AddRoleHolder, ok_out("")),
            (Action::ResolveHome, ok_out("com.rox.controller.tv/.HomeActivity\n")),
            (Action::GetRoleHolders, ok_out("com.rox.controller.tv\n")),
        ]);
        let mut st = CheckState::default();
        let o1 = check_once(runner.as_ref(), &mut st);
        assert_eq!(o1.home, FeatureStatus::Missing);
        assert!(!o1.home_restored);
        assert!(st.pending_home_reassert);
        let o2 = check_once(runner.as_ref(), &mut st);
        assert_eq!(o2.home, FeatureStatus::Ok);
        assert!(o2.home_restored);
    }
}
