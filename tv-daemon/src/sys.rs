use std::collections::HashSet;
use std::fs;
use std::io::{self, Read};
#[cfg(unix)]
use std::os::unix::io::AsRawFd;
use std::process::{Command, Stdio};
use std::sync::{Arc, OnceLock};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

const UI_DUMP_TIMEOUT: Duration = Duration::from_millis(4000);

const DEFAULT_SCREEN_WIDTH: i32 = 1280;
const DEFAULT_SCREEN_HEIGHT: i32 = 720;
static CACHED_SCREEN_SIZE: OnceLock<(i32, i32)> = OnceLock::new();

const TRACKED_APPS: &[(&str, &str)] = &[
    ("com.netflix.ninja", "Netflix"),
    ("com.amazon.amazonvideo.livingroom", "Prime Video"),
    ("in.startv.hotstar", "JioHotstar"),
    ("com.google.android.youtube.tv", "YouTube"),
    ("com.spotify.tv.android", "Spotify"),
    ("com.vzy.one.atv", "VZY"),
    ("com.fastway.fastwaylivetv", "Fastway"),
    ("com.nk.live_tv", "Live TV"),
    ("org.videolan.vlc", "VLC"),
];

pub fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 4);
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {}
            c => out.push(c),
        }
    }
    out
}

pub fn health_json() -> String {
    let mut mem_total_mb = 0u64;
    let mut mem_avail_mb = 0u64;
    if let Ok(txt) = fs::read_to_string("/proc/meminfo") {
        for line in txt.lines() {
            let mut it = line.split_whitespace();
            let k = it.next().unwrap_or("");
            let v: u64 = it.next().and_then(|n| n.parse().ok()).unwrap_or(0);
            if k == "MemTotal:" {
                mem_total_mb = v / 1024;
            } else if k == "MemAvailable:" {
                mem_avail_mb = v / 1024;
            }
        }
    }
    let mem_used_mb = mem_total_mb.saturating_sub(mem_avail_mb);

    let (storage_total_mb, storage_avail_mb) = df_data_mb();
    let storage_used_mb = storage_total_mb.saturating_sub(storage_avail_mb);

    let uptime_sec: u64 = fs::read_to_string("/proc/uptime")
        .ok()
        .and_then(|s| s.split('.').next().and_then(|v| v.parse().ok()))
        .unwrap_or(0);

    // Scan /proc directly without spawning `ps`.
    let mut seen = HashSet::new();
    let mut running = String::from("[");
    let mut first = true;
    if let Ok(entries) = fs::read_dir("/proc") {
        for ent in entries.flatten() {
            let name = ent.file_name();
            let s = name.to_string_lossy();
            if !s.bytes().all(|b| b.is_ascii_digit()) {
                continue;
            }
            let Ok(raw) = fs::read(ent.path().join("cmdline")) else {
                continue;
            };
            let cmd = raw.split(|&b| b == 0).next().unwrap_or(&[]);
            let Ok(pkg_str) = std::str::from_utf8(cmd) else {
                continue;
            };
            for &(pkg, label) in TRACKED_APPS {
                if pkg_str == pkg && seen.insert(pkg) {
                    if !first {
                        running.push(',');
                    }
                    first = false;
                    running.push_str(&format!(
                        "{{\"pkg\":\"{}\",\"label\":\"{}\"}}",
                        pkg, label
                    ));
                    break;
                }
            }
        }
    }
    running.push(']');

    format!(
        "{{\"ok\":true,\"engine\":\"rust-tvd\",\"memTotalMb\":{},\"memAvailMb\":{},\"memUsedMb\":{},\"storageTotalMb\":{},\"storageAvailMb\":{},\"storageUsedMb\":{},\"uptimeSec\":{},\"runningApps\":{}}}",
        mem_total_mb,
        mem_avail_mb,
        mem_used_mb,
        storage_total_mb,
        storage_avail_mb,
        storage_used_mb,
        uptime_sec,
        running
    )
}

fn df_data_mb() -> (u64, u64) {
    #[cfg(target_os = "android")]
    {
        let path: &[u8] = if std::path::Path::new("/data").exists() {
            b"/data\0"
        } else {
            b"/\0"
        };
        if let Some(mb) = statvfs_data_mb(path) {
            return mb;
        }
    }
    df_data_mb_shell()
}

#[cfg(target_os = "android")]
#[repr(C)]
struct Statvfs {
    f_bsize: usize,
    f_frsize: usize,
    f_blocks: usize,
    f_bfree: usize,
    f_bavail: usize,
    f_files: usize,
    f_ffree: usize,
    f_favail: usize,
    f_fsid: usize,
    f_flag: usize,
    f_namemax: usize,
    #[cfg(target_pointer_width = "64")]
    _reserved: [u32; 6],
}

#[cfg(all(target_os = "android", target_pointer_width = "32"))]
const _: [(); 44] = [(); core::mem::size_of::<Statvfs>()];

#[cfg(all(target_os = "android", target_pointer_width = "64"))]
const _: [(); 112] = [(); core::mem::size_of::<Statvfs>()];

#[cfg(target_os = "android")]
extern "C" {
    fn statvfs(path: *const u8, buf: *mut Statvfs) -> i32;
    fn fstatvfs(fd: i32, buf: *mut Statvfs) -> i32;
    fn geteuid() -> u32;
}

pub fn shell_uid() -> bool {
    #[cfg(target_os = "android")]
    {
        unsafe { geteuid() == 2000 }
    }
    #[cfg(not(target_os = "android"))]
    {
        false
    }
}

#[cfg(all(target_os = "linux", not(target_os = "android"), target_pointer_width = "64"))]
#[repr(C)]
struct LinuxStatvfs {
    f_bsize: u64,
    f_frsize: u64,
    f_blocks: u64,
    f_bfree: u64,
    f_bavail: u64,
    f_files: u64,
    f_ffree: u64,
    f_favail: u64,
    f_fsid: u64,
    f_flag: u64,
    f_namemax: u64,
    _spare: [i32; 6],
}

#[cfg(all(target_os = "linux", not(target_os = "android"), target_pointer_width = "64"))]
extern "C" {
    fn fstatvfs(fd: i32, buf: *mut LinuxStatvfs) -> i32;
}

pub(crate) fn available_bytes(dir: &fs::File) -> io::Result<u64> {
    #[cfg(target_os = "android")]
    {
        let mut buf = core::mem::MaybeUninit::<Statvfs>::zeroed();
        let rc = unsafe { fstatvfs(dir.as_raw_fd(), buf.as_mut_ptr()) };
        if rc != 0 {
            return Err(io::Error::last_os_error());
        }
        let st = unsafe { buf.assume_init() };
        let unit = if st.f_frsize > 0 { st.f_frsize } else { st.f_bsize } as u64;
        if unit == 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "zero block size"));
        }
        (st.f_bavail as u64)
            .checked_mul(unit)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "statvfs overflow"))
    }
    #[cfg(all(target_os = "linux", not(target_os = "android"), target_pointer_width = "64"))]
    {
        let mut buf = core::mem::MaybeUninit::<LinuxStatvfs>::zeroed();
        let rc = unsafe { fstatvfs(dir.as_raw_fd(), buf.as_mut_ptr()) };
        if rc != 0 {
            return Err(io::Error::last_os_error());
        }
        let st = unsafe { buf.assume_init() };
        let unit = if st.f_frsize > 0 { st.f_frsize } else { st.f_bsize };
        if unit == 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "zero block size"));
        }
        st.f_bavail
            .checked_mul(unit)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "statvfs overflow"))
    }
    #[cfg(not(any(
        target_os = "android",
        all(target_os = "linux", target_pointer_width = "64")
    )))]
    {
        let _ = dir;
        Err(io::Error::new(io::ErrorKind::Unsupported, "fstatvfs unavailable"))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct CommandOutput {
    pub status: Option<i32>,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CmdError {
    Spawn,
    Timeout,
    Cancelled,
    Truncated,
    Wait,
}

fn drain_capped<R: Read>(mut reader: R, cap: usize, truncated: Arc<AtomicBool>) -> Vec<u8> {
    let mut out = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                let remaining = cap.saturating_sub(out.len());
                if remaining > 0 {
                    let take = remaining.min(n);
                    out.extend_from_slice(&buf[..take]);
                    if n > take {
                        truncated.store(true, Ordering::Release);
                    }
                } else {
                    truncated.store(true, Ordering::Release);
                }
            }
            Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    out
}

/// Runs a fixed internal command with literal argv, null stdin, concurrent stdout/stderr draining
/// past `cap`, truncation rejection, timeout, and cooperative cancellation with guaranteed reap.
///
/// The monotonic deadline is captured before spawning the child and checked prior to exec; wait
/// polling sleeps at most the remaining budget. OS process startup (`fork`/`exec`), signal
/// delivery, reaping, and pipe drain thread teardown can still introduce slight wall-clock
/// overshoot past the nominal 800 ms / 3,500 ms budgets.
pub(crate) fn run_checked(
    program: &str,
    args: &[&str],
    timeout: Duration,
    cap: usize,
    cancelled: &dyn Fn() -> bool,
) -> Result<CommandOutput, CmdError> {
    let deadline = match Instant::now().checked_add(timeout) {
        Some(d) => d,
        None => return Err(CmdError::Timeout),
    };
    run_checked_until(program, args, deadline, cap, cancelled)
}

/// Deadline-aware variant of [`run_checked`] using a caller-supplied monotonic `Instant`.
/// Checks cancellation and remaining budget before spawning the child. OS process startup and
/// pipe teardown can still introduce slight wall-clock overshoot past the nominal budget.
pub(crate) fn run_checked_until(
    program: &str,
    args: &[&str],
    deadline: Instant,
    cap: usize,
    cancelled: &dyn Fn() -> bool,
) -> Result<CommandOutput, CmdError> {
    if cancelled() {
        return Err(CmdError::Cancelled);
    }
    if Instant::now() >= deadline {
        return Err(CmdError::Timeout);
    }
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|_| CmdError::Spawn)?;

    let trunc = Arc::new(AtomicBool::new(false));
    let out_handle = child.stdout.take().map(|r| {
        let t = Arc::clone(&trunc);
        std::thread::spawn(move || drain_capped(r, cap, t))
    });
    let err_handle = child.stderr.take().map(|r| {
        let t = Arc::clone(&trunc);
        std::thread::spawn(move || drain_capped(r, cap, t))
    });

    let status = loop {
        if cancelled() {
            let _ = child.kill();
            let _ = child.wait();
            if let Some(h) = out_handle {
                let _ = h.join();
            }
            if let Some(h) = err_handle {
                let _ = h.join();
            }
            return Err(CmdError::Cancelled);
        }
        match child.try_wait() {
            Ok(Some(st)) => break st,
            Ok(None) => {
                let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
                    let _ = child.kill();
                    let _ = child.wait();
                    if let Some(h) = out_handle {
                        let _ = h.join();
                    }
                    if let Some(h) = err_handle {
                        let _ = h.join();
                    }
                    return Err(CmdError::Timeout);
                };
                if remaining.is_zero() {
                    let _ = child.kill();
                    let _ = child.wait();
                    if let Some(h) = out_handle {
                        let _ = h.join();
                    }
                    if let Some(h) = err_handle {
                        let _ = h.join();
                    }
                    return Err(CmdError::Timeout);
                }
                std::thread::sleep(remaining.min(Duration::from_millis(15)));
            }
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                if let Some(h) = out_handle {
                    let _ = h.join();
                }
                if let Some(h) = err_handle {
                    let _ = h.join();
                }
                return Err(CmdError::Wait);
            }
        }
    };

    let stdout = out_handle
        .and_then(|h| h.join().ok())
        .unwrap_or_default();
    let stderr = err_handle
        .and_then(|h| h.join().ok())
        .unwrap_or_default();

    if trunc.load(Ordering::Acquire) {
        return Err(CmdError::Truncated);
    }

    Ok(CommandOutput {
        status: status.code(),
        stdout,
        stderr,
    })
}

#[cfg(target_os = "android")]
fn statvfs_data_mb(c_path: &[u8]) -> Option<(u64, u64)> {
    let mut buf = core::mem::MaybeUninit::<Statvfs>::zeroed();
    let rc = unsafe { statvfs(c_path.as_ptr(), buf.as_mut_ptr()) };
    if rc != 0 {
        return None;
    }
    let st = unsafe { buf.assume_init() };
    let unit = if st.f_frsize > 0 { st.f_frsize } else { st.f_bsize } as u64;
    if unit == 0 || st.f_blocks == 0 {
        return None;
    }
    let total_mb = (st.f_blocks as u64).saturating_mul(unit) / (1024 * 1024);
    let avail_mb = (st.f_bavail as u64).saturating_mul(unit) / (1024 * 1024);
    if total_mb > 0 {
        Some((total_mb, avail_mb))
    } else {
        None
    }
}

fn df_data_mb_shell() -> (u64, u64) {
    let target = if std::path::Path::new("/data").exists() {
        "/data"
    } else {
        "/"
    };
    let Ok(out) = Command::new("df").args(["-k", target]).output() else {
        return (0, 0);
    };
    let txt = String::from_utf8_lossy(&out.stdout);
    for line in txt.lines().skip(1) {
        let cols: Vec<&str> = line.split_whitespace().collect();
        if cols.len() >= 4 {
            let total_kb: u64 = cols[1].parse().unwrap_or(0);
            let avail_kb: u64 = cols[3].parse().unwrap_or(0);
            if total_kb > 0 {
                return (total_kb / 1024, avail_kb / 1024);
            }
        }
    }
    (0, 0)
}

pub fn parse_wm_size(output: &str) -> Option<(i32, i32)> {
    let mut physical: Option<(i32, i32)> = None;
    let mut override_sz: Option<(i32, i32)> = None;
    for line in output.lines() {
        let trimmed = line.trim();
        let (is_override, val) = if let Some(rest) = trimmed.strip_prefix("Override size:") {
            (true, rest.trim())
        } else if let Some(rest) = trimmed.strip_prefix("Physical size:") {
            (false, rest.trim())
        } else {
            continue;
        };
        let mut parts = val.split('x');
        let Some(ws) = parts.next() else { continue };
        let Some(hs) = parts.next() else { continue };
        if parts.next().is_some() {
            continue;
        }
        let Ok(w) = ws.trim().parse::<i32>() else { continue };
        let Ok(h) = hs.trim().parse::<i32>() else { continue };
        if w > 0 && h > 0 {
            if is_override {
                override_sz = Some((w, h));
            } else {
                physical = Some((w, h));
            }
        }
    }
    override_sz.or(physical)
}

pub fn screen_size(mock: bool) -> (i32, i32) {
    if mock {
        return (DEFAULT_SCREEN_WIDTH, DEFAULT_SCREEN_HEIGHT);
    }
    *CACHED_SCREEN_SIZE.get_or_init(|| {
        if let Ok(out) = Command::new("wm").arg("size").output() {
            let txt = String::from_utf8_lossy(&out.stdout);
            if let Some(sz) = parse_wm_size(&txt) {
                return sz;
            }
        }
        (DEFAULT_SCREEN_WIDTH, DEFAULT_SCREEN_HEIGHT)
    })
}

pub fn tap_screen(x: i32, y: i32, mock: bool) -> Result<(i32, i32), String> {
    if x < 0 || y < 0 {
        return Err("invalid coordinates".to_string());
    }
    let (w, h) = screen_size(mock);
    let cx = x.clamp(0, w);
    let cy = y.clamp(0, h);
    if mock {
        return Ok((cx, cy));
    }
    let status = Command::new("input")
        .args(["tap", &cx.to_string(), &cy.to_string()])
        .status()
        .map_err(|e| format!("input tap: {}", e))?;
    if status.success() {
        Ok((cx, cy))
    } else {
        Err("input tap failed".to_string())
    }
}

pub fn trigger_home_am() {
    let _ = Command::new("am")
        .args([
            "start",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            "android.intent.category.HOME",
            "-p",
            "com.rox.controller.tv",
        ])
        .spawn();
}

pub fn ui_snapshot_json(mock: bool) -> String {
    let (w, h) = screen_size(mock);
    if mock {
        return format!(
            "{{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":false,\"pkg\":\"mock.app\",\"width\":{},\"height\":{},\"nodes\":[{{\"t\":\"Play\",\"x\":640,\"y\":360,\"c\":true}}]}}",
            w, h
        );
    }
    let mut pkg = String::new();
    if let Ok(out) = Command::new("dumpsys").args(["window", "windows"]).output() {
        pkg = parse_focused_pkg(&String::from_utf8_lossy(&out.stdout));
    }
    if pkg.is_empty() {
        if let Ok(out) = Command::new("dumpsys").arg("window").output() {
            pkg = parse_focused_pkg(&String::from_utf8_lossy(&out.stdout));
        }
    }

    let tmp_xml = "/data/local/tmp/ai_ui.xml";
    let _ = fs::remove_file(tmp_xml);
    let mut cmd = Command::new("uiautomator");
    cmd.args(["dump", tmp_xml]);
    let dump_out = run_cmd_with_timeout(cmd, UI_DUMP_TIMEOUT);
    let xml = match dump_out {
        Ok(stdout) => {
            if stdout.contains("ERROR:") {
                String::new()
            } else {
                fs::read_to_string(tmp_xml).unwrap_or_default()
            }
        }
        Err("timeout") => {
            return format!(
                "{{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":true,\"timeout\":true,\"pkg\":\"{}\",\"width\":{},\"height\":{},\"nodes\":[]}}",
                json_escape(&pkg),
                w,
                h
            );
        }
        Err(_) => String::new(),
    };
    if xml.is_empty() || !xml.contains("<node") {
        return format!(
            "{{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":true,\"pkg\":\"{}\",\"width\":{},\"height\":{},\"nodes\":[]}}",
            json_escape(&pkg),
            w,
            h
        );
    }

    let nodes = parse_ui_nodes(&xml);
    format!(
        "{{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":false,\"pkg\":\"{}\",\"width\":{},\"height\":{},\"nodes\":{}}}",
        json_escape(&pkg),
        w,
        h,
        nodes
    )
}

const MAX_DUMPSYS_BYTES: usize = 128 * 1024;
const SHELL_CMD_TIMEOUT: Duration = Duration::from_millis(4000);

const PROTECTED_PACKAGES: &[&str] = &[
    "com.rox.controller.tv",
    "com.rox.controller",
    "android",
    "com.android.systemui",
    "com.android.settings",
    "com.android.tv.settings",
    "com.android.providers.settings",
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.google.android.gms",
    "com.google.android.gsf",
    "com.android.vending",
];

pub fn is_valid_pkg_name(pkg: &str) -> bool {
    if pkg.len() < 3 || pkg.len() > 128 {
        return false;
    }
    let mut parts = pkg.split('.');
    let mut count = 0usize;
    for part in &mut parts {
        if part.is_empty() {
            return false;
        }
        let mut chars = part.bytes();
        let first = chars.next().unwrap();
        if count == 0 && !first.is_ascii_alphabetic() {
            return false;
        }
        if count > 0 && !(first.is_ascii_alphanumeric() || first == b'_') {
            return false;
        }
        if !chars.all(|b| b.is_ascii_alphanumeric() || b == b'_') {
            return false;
        }
        count += 1;
    }
    count >= 2
}

pub fn is_protected_pkg(pkg: &str) -> bool {
    PROTECTED_PACKAGES.contains(&pkg)
}

pub fn is_allowed_setting(ns: &str, key: &str) -> bool {
    match ns {
        "global" => matches!(
            key,
            "stay_on_while_plugged_in"
                | "window_animation_scale"
                | "transition_animation_scale"
                | "animator_duration_scale"
                | "hdmi_control_enabled"
                | "hdmi_control_auto_device_off_enabled"
                | "hdmi_control_auto_wakeup_enabled"
                | "private_dns_mode"
                | "private_dns_specifier"
                | "auto_time"
                | "device_name"
        ),
        "secure" => matches!(
            key,
            "accessibility_captioning_enabled" | "screensaver_enabled"
        ),
        "system" => matches!(
            key,
            "sound_effects_enabled"
                | "screen_off_timeout"
                | "font_scale"
                | "time_12_24"
        ),
        _ => false,
    }
}

pub fn is_safe_setting_value(val: &str) -> bool {
    val.len() <= 128 && !val.bytes().any(|b| b == 0 || b == b'\r' || b == b'\n')
}

pub fn settings_cmd_args(
    op: &str,
    ns: &str,
    key: &str,
    value: &str,
) -> Result<Vec<String>, (u16, &'static str)> {
    if !is_allowed_setting(ns, key) {
        return Err((403, "setting namespace/key not allowed"));
    }
    match op {
        "delete" => Ok(vec!["delete".to_string(), ns.to_string(), key.to_string()]),
        "put" => {
            if value.is_empty() {
                return Ok(vec!["delete".to_string(), ns.to_string(), key.to_string()]);
            }
            if !is_safe_setting_value(value) {
                return Err((400, "invalid setting value"));
            }
            Ok(vec![
                "put".to_string(),
                ns.to_string(),
                key.to_string(),
                value.to_string(),
            ])
        }
        _ => Err((400, "invalid settings op")),
    }
}

pub fn run_settings_op(
    op: &str,
    ns: &str,
    key: &str,
    value: &str,
    mock: bool,
) -> Result<(), (u16, String)> {
    let args = settings_cmd_args(op, ns, key, value).map_err(|(c, m)| (c, m.to_string()))?;
    if mock {
        return Ok(());
    }
    let mut cmd = Command::new("settings");
    cmd.args(&args);
    run_cmd_with_timeout_capped(cmd, SHELL_CMD_TIMEOUT, 4096)
        .map(|_| ())
        .map_err(|e| (500, format!("settings failed: {}", e)))
}

pub fn force_stop_pkg(pkg: &str, mock: bool) -> Result<(), (u16, String)> {
    if is_protected_pkg(pkg) {
        return Err((403, "protected package cannot be force-stopped".to_string()));
    }
    if !is_valid_pkg_name(pkg) {
        return Err((400, "invalid package name".to_string()));
    }
    if mock {
        return Ok(());
    }
    let mut cmd = Command::new("am");
    cmd.args(["force-stop", pkg]);
    run_cmd_with_timeout_capped(cmd, SHELL_CMD_TIMEOUT, 4096)
        .map(|_| ())
        .map_err(|e| (500, format!("force-stop failed: {}", e)))
}

pub fn trim_caches(mock: bool) -> Result<(), (u16, String)> {
    if mock {
        return Ok(());
    }
    let mut cmd = Command::new("pm");
    cmd.args(["trim-caches", "999G"]);
    run_cmd_with_timeout_capped(cmd, Duration::from_millis(8000), 4096)
        .map(|_| ())
        .map_err(|e| (500, format!("trim-caches failed: {}", e)))
}

pub fn uninstall_pkg(pkg: &str, mock: bool) -> Result<String, (u16, String)> {
    if is_protected_pkg(pkg) {
        return Err((403, "protected package cannot be uninstalled".to_string()));
    }
    if !is_valid_pkg_name(pkg) {
        return Err((400, "invalid package name".to_string()));
    }
    if mock {
        return Ok("Success\n".to_string());
    }
    let mut cmd = Command::new("pm");
    cmd.args(["uninstall", "--user", "0", pkg]);
    let out = run_cmd_with_timeout_capped(cmd, Duration::from_millis(8000), 4096)
        .map_err(|e| (500, format!("uninstall failed: {}", e)))?;
    if out.contains("Success") {
        Ok(out)
    } else {
        Err((500, out.trim().to_string()))
    }
}

pub fn power_cmd_args(action: &str) -> Option<(&'static str, &'static [&'static str])> {
    match action {
        "sleep" => Some(("input", &["keyevent", "KEYCODE_SLEEP"])),
        "wake" => Some(("input", &["keyevent", "KEYCODE_WAKEUP"])),
        "reboot" => Some(("svc", &["power", "reboot"])),
        _ => None,
    }
}

pub fn run_power(action: &str, mock: bool) -> Result<(), (u16, String)> {
    let Some((bin, args)) = power_cmd_args(action) else {
        return Err((400, "unsupported power action".to_string()));
    };
    if mock {
        return Ok(());
    }
    let mut cmd = Command::new(bin);
    cmd.args(args);
    if action == "reboot" {
        cmd.spawn()
            .map(|_| ())
            .map_err(|e| (500, format!("reboot failed: {}", e)))
    } else {
        run_cmd_with_timeout_capped(cmd, SHELL_CMD_TIMEOUT, 4096)
            .map(|_| ())
            .map_err(|e| (500, format!("power action failed: {}", e)))
    }
}

pub fn bluetooth_cmd_args(action: &str) -> Option<(&'static str, &'static [&'static str])> {
    match action {
        "enable" => Some(("svc", &["bluetooth", "enable"])),
        "disable" => Some(("svc", &["bluetooth", "disable"])),
        _ => None,
    }
}

pub fn run_bluetooth(action: &str, mock: bool) -> Result<(), (u16, String)> {
    let Some((bin, args)) = bluetooth_cmd_args(action) else {
        return Err((400, "unsupported bluetooth action".to_string()));
    };
    if mock {
        return Ok(());
    }
    let mut cmd = Command::new(bin);
    cmd.args(args);
    run_cmd_with_timeout_capped(cmd, SHELL_CMD_TIMEOUT, 4096)
        .map(|_| ())
        .map_err(|e| (500, format!("bluetooth action failed: {}", e)))
}

pub fn dumpsys_target_args(target: &str) -> Option<&'static [&'static str]> {
    match target {
        "media_session" => Some(&["media_session"]),
        "window_windows" => Some(&["window", "windows"]),
        "input_method" => Some(&["input_method"]),
        _ => None,
    }
}

pub fn run_dumpsys(target: &str, mock: bool) -> Result<String, (u16, String)> {
    let Some(args) = dumpsys_target_args(target) else {
        return Err((403, "dumpsys target not allowed".to_string()));
    };
    if mock {
        return Ok(format!("mock dumpsys {}\n", target));
    }
    let mut cmd = Command::new("dumpsys");
    cmd.args(args);
    run_cmd_with_timeout_capped(cmd, SHELL_CMD_TIMEOUT, MAX_DUMPSYS_BYTES)
        .map_err(|e| (500, format!("dumpsys failed: {}", e)))
}

fn run_cmd_with_timeout(cmd: Command, timeout: Duration) -> Result<String, &'static str> {
    run_cmd_with_timeout_capped(cmd, timeout, MAX_DUMPSYS_BYTES)
}

fn run_cmd_with_timeout_capped(
    mut cmd: Command,
    timeout: Duration,
    max_bytes: usize,
) -> Result<String, &'static str> {
    cmd.stdout(Stdio::piped()).stderr(Stdio::null());
    let mut child = cmd.spawn().map_err(|_| "spawn")?;
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(st)) => {
                if !st.success() {
                    return Err("exit");
                }
                let mut buf = Vec::new();
                if let Some(stdout) = child.stdout.take() {
                    let _ = stdout.take(max_bytes as u64).read_to_end(&mut buf);
                }
                return Ok(String::from_utf8_lossy(&buf).into_owned());
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err("timeout");
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err("wait");
            }
        }
    }
}

/// Zero-regex, single-pass XML scanner extracting up to 60 visible/clickable nodes.
pub fn parse_ui_nodes(xml: &str) -> String {
    let mut out = String::from("[");
    let mut count = 0usize;
    let mut cursor = 0usize;
    let bytes = xml.as_bytes();

    while count < 60 && cursor < bytes.len() {
        let Some(rel) = xml[cursor..].find("<node") else {
            break;
        };
        let start = cursor + rel;
        let Some(end_rel) = xml[start..].find('>') else {
            break;
        };
        let tag = &xml[start..start + end_rel + 1];
        cursor = start + end_rel + 1;

        let text = xml_attr(tag, "text");
        let desc = xml_attr(tag, "content-desc");
        let res_id = short_resource_id(&xml_attr(tag, "resource-id"));
        let clickable = xml_attr(tag, "clickable") == "true";
        let focused = xml_attr(tag, "focused") == "true";
        if text.is_empty() && desc.is_empty() && !clickable && !focused {
            continue;
        }
        let Some((x, y)) = parse_bounds_center(&xml_attr(tag, "bounds")) else {
            continue;
        };

        if count > 0 {
            out.push(',');
        }
        out.push('{');
        let mut need_comma = false;
        if !text.is_empty() {
            let t = truncate_chars(&text, 64);
            out.push_str(&format!("\"t\":\"{}\"", json_escape(&t)));
            need_comma = true;
        }
        if !desc.is_empty() && desc != text {
            if need_comma {
                out.push(',');
            }
            let d = truncate_chars(&desc, 48);
            out.push_str(&format!("\"d\":\"{}\"", json_escape(&d)));
            need_comma = true;
        }
        if !res_id.is_empty() {
            if need_comma {
                out.push(',');
            }
            out.push_str(&format!("\"id\":\"{}\"", json_escape(&res_id)));
            need_comma = true;
        }
        if need_comma {
            out.push(',');
        }
        out.push_str(&format!("\"x\":{},\"y\":{}", x, y));
        if clickable {
            out.push_str(",\"c\":true");
        }
        if focused {
            out.push_str(",\"f\":true");
        }
        out.push('}');
        count += 1;
    }
    out.push(']');
    out
}

fn xml_attr(tag: &str, name: &str) -> String {
    let needle = format!(" {}=\"", name);
    let Some(pos) = tag.find(&needle) else {
        return String::new();
    };
    let val_start = pos + needle.len();
    let Some(end_rel) = tag[val_start..].find('"') else {
        return String::new();
    };
    let raw = &tag[val_start..val_start + end_rel];
    raw.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&apos;", "'")
        .trim()
        .to_string()
}

fn parse_bounds_center(s: &str) -> Option<(i32, i32)> {
    // Format: [x1,y1][x2,y2]
    let rest = s.strip_prefix('[')?;
    let sep1 = rest.find("][")?;
    let left = &rest[..sep1];
    let right = rest[sep1 + 2..].strip_suffix(']')?;
    let mut l_it = left.split(',');
    let mut r_it = right.split(',');
    let x1: i32 = l_it.next()?.parse().ok()?;
    let y1: i32 = l_it.next()?.parse().ok()?;
    let x2: i32 = r_it.next()?.parse().ok()?;
    let y2: i32 = r_it.next()?.parse().ok()?;
    if x2 <= x1 || y2 <= y1 {
        return None;
    }
    Some(((x1 + x2) / 2, (y1 + y2) / 2))
}

pub fn parse_focused_pkg(output: &str) -> String {
    for needle in ["mCurrentFocus", "mFocusedApp"] {
        for line in output.lines() {
            if !line.contains(needle) {
                continue;
            }
            if let Some(pos) = line.find("u0") {
                let rest = line[pos + 2..].trim_start();
                if let Some(slash) = rest.find('/') {
                    let candidate = rest[..slash].trim();
                    if !candidate.is_empty()
                        && candidate
                            .bytes()
                            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_')
                    {
                        return candidate.to_string();
                    }
                }
            }
        }
    }
    String::new()
}

fn short_resource_id(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let suffix = match trimmed.rsplit_once('/') {
        Some((_, tail)) => tail.trim(),
        None => trimmed,
    };
    if suffix.is_empty() || suffix == "0_resource_name_obfuscated" {
        return String::new();
    }
    truncate_chars(suffix, 32)
}

fn truncate_chars(s: &str, max_chars: usize) -> String {
    s.chars().take(max_chars).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_wm_size_override_physical_and_fallback() {
        assert_eq!(parse_wm_size("Physical size: 1920x1080\n"), Some((1920, 1080)));
        assert_eq!(
            parse_wm_size("Physical size: 1920x1080\nOverride size: 1280x720\n"),
            Some((1280, 720))
        );
        assert_eq!(parse_wm_size("Physical size: 0x0\n"), None);
        assert_eq!(parse_wm_size("garbage"), None);
        assert_eq!(screen_size(true), (1280, 720));
    }

    #[test]
    fn test_parse_ui_nodes_keeps_unlabeled_clickable_with_short_id() {
        let xml = concat!(
            "<node text=\"\" content-desc=\"\" resource-id=\"com.google.android.tvlauncher:id/search_orb\" clickable=\"true\" focused=\"false\" bounds=\"[100,40][200,140]\"/>",
            "<node text=\"\" content-desc=\"\" resource-id=\"com.android.vending:id/very_long_resource_identifier_name_over_32\" clickable=\"false\" focused=\"true\" bounds=\"[1500,800][1700,900]\"/>",
            "<node text=\"\" content-desc=\"\" resource-id=\"com.android.vending:id/0_resource_name_obfuscated\" clickable=\"true\" focused=\"false\" bounds=\"[300,300][400,400]\"/>",
            "<node text=\"\" content-desc=\"\" resource-id=\"com.example:id/ignored\" clickable=\"false\" focused=\"false\" bounds=\"[10,10][20,20]\"/>"
        );
        let parsed = parse_ui_nodes(xml);
        assert!(parsed.contains("\"id\":\"search_orb\",\"x\":150,\"y\":90,\"c\":true"));
        assert!(parsed.contains("\"id\":\"very_long_resource_identifier_na\",\"x\":1600,\"y\":850,\"f\":true"));
        assert!(parsed.contains("{\"x\":350,\"y\":350,\"c\":true}"));
        assert!(!parsed.contains("0_resource_name_obfuscated"));
        assert!(!parsed.contains("ignored"));
    }

    #[test]
    fn test_parse_focused_pkg_current_focus_and_fallback() {
        let focus = "  mCurrentFocus=Window{1f1a590 u0 com.google.android.tvlauncher/com.google.android.tvlauncher.MainActivity}\n";
        assert_eq!(parse_focused_pkg(focus), "com.google.android.tvlauncher");

        let app_only = "  mCurrentFocus=null\n  mFocusedApp=ActivityRecord{141826687 u0 com.amazon.amazonvideo.livingroom/com.amazon.ignition.IgnitionActivity t8}\n";
        assert_eq!(parse_focused_pkg(app_only), "com.amazon.amazonvideo.livingroom");

        assert_eq!(parse_focused_pkg("  mCurrentFocus=null\n"), "");
    }

    #[test]
    fn test_run_cmd_with_timeout_kills_hung_child() {
        let mut hung = Command::new("sh");
        hung.args(["-c", "exec sleep 5"]);
        let start = Instant::now();
        let res = run_cmd_with_timeout(hung, Duration::from_millis(150));
        assert_eq!(res, Err("timeout"));
        assert!(start.elapsed() < Duration::from_secs(2));

        let mut fast = Command::new("sh");
        fast.args(["-c", "echo hello"]);
        let ok = run_cmd_with_timeout(fast, Duration::from_secs(2));
        assert_eq!(ok.unwrap().trim(), "hello");

        let mut fail = Command::new("sh");
        fail.args(["-c", "echo nope; exit 7"]);
        assert_eq!(run_cmd_with_timeout(fail, Duration::from_secs(2)), Err("exit"));
    }

    #[test]
    fn test_internal_shell_validators_and_allowlists() {
        assert!(is_valid_pkg_name("com.netflix.ninja"));
        assert!(is_valid_pkg_name("in.startv.hotstar"));
        assert!(!is_valid_pkg_name("android"));
        assert!(!is_valid_pkg_name("com.bad;rm -rf /"));
        assert!(!is_valid_pkg_name("123.bad.pkg"));

        assert!(is_protected_pkg("com.rox.controller.tv"));
        assert!(is_protected_pkg("com.rox.controller"));
        assert!(is_protected_pkg("android"));
        assert!(is_protected_pkg("com.android.systemui"));
        assert!(!is_protected_pkg("com.netflix.ninja"));

        assert_eq!(force_stop_pkg("android", true).unwrap_err().0, 403);
        assert_eq!(force_stop_pkg("com.rox.controller.tv", true).unwrap_err().0, 403);
        assert_eq!(force_stop_pkg("com.rox.controller", true).unwrap_err().0, 403);
        assert_eq!(force_stop_pkg("bad pkg!", true).unwrap_err().0, 400);
        assert!(force_stop_pkg("com.netflix.ninja", true).is_ok());

        assert_eq!(uninstall_pkg("com.rox.controller.tv", true).unwrap_err().0, 403);
        assert_eq!(uninstall_pkg("bad;id", true).unwrap_err().0, 400);
        assert!(uninstall_pkg("com.example.userapp", true).is_ok());

        assert!(settings_cmd_args("put", "global", "private_dns_mode", "opportunistic").is_ok());
        assert!(settings_cmd_args("delete", "global", "private_dns_specifier", "").is_ok());
        assert_eq!(settings_cmd_args("put", "global", "adb_enabled", "0").unwrap_err().0, 403);
        assert_eq!(settings_cmd_args("put", "unknown", "font_scale", "1.0").unwrap_err().0, 403);
        assert_eq!(settings_cmd_args("put", "system", "screen_brightness", "128").unwrap_err().0, 403);
        assert_eq!(settings_cmd_args("delete", "system", "screen_brightness", "").unwrap_err().0, 403);
        assert_eq!(settings_cmd_args("put", "system", "screen_brightness_mode", "0").unwrap_err().0, 403);
        assert_eq!(settings_cmd_args("delete", "system", "screen_brightness_mode", "").unwrap_err().0, 403);
        assert_eq!(settings_cmd_args("put", "system", "sound_effects_enabled", "1\nrm").unwrap_err().0, 400);
        assert_eq!(settings_cmd_args("drop", "system", "sound_effects_enabled", "1").unwrap_err().0, 400);

        assert_eq!(power_cmd_args("sleep"), Some(("input", &["keyevent", "KEYCODE_SLEEP"][..])));
        assert_eq!(power_cmd_args("wake"), Some(("input", &["keyevent", "KEYCODE_WAKEUP"][..])));
        assert_eq!(power_cmd_args("reboot"), Some(("svc", &["power", "reboot"][..])));
        assert_eq!(power_cmd_args("wipe"), None);
        assert_eq!(run_power("wipe", true).unwrap_err().0, 400);

        assert_eq!(bluetooth_cmd_args("enable"), Some(("svc", &["bluetooth", "enable"][..])));
        assert_eq!(bluetooth_cmd_args("disable"), Some(("svc", &["bluetooth", "disable"][..])));
        assert_eq!(bluetooth_cmd_args("reset"), None);
        assert_eq!(run_bluetooth("reset", true).unwrap_err().0, 400);

        assert_eq!(dumpsys_target_args("media_session"), Some(&["media_session"][..]));
        assert_eq!(dumpsys_target_args("window_windows"), Some(&["window", "windows"][..]));
        assert_eq!(dumpsys_target_args("input_method"), Some(&["input_method"][..]));
        assert_eq!(dumpsys_target_args("activity"), None);
        assert_eq!(run_dumpsys("activity", true).unwrap_err().0, 403);
        assert!(run_dumpsys("media_session", true).is_ok());
        assert!(trim_caches(true).is_ok());
    }

    #[test]
    fn test_run_checked_status_stderr_truncation_timeout_and_cancel() {
        let never = || false;
        let ok = run_checked(
            "/bin/sh",
            &["-c", "printf out; printf err >&2; exit 7"],
            Duration::from_secs(2),
            1024,
            &never,
        )
        .unwrap();
        assert_eq!(ok.status, Some(7));
        assert_eq!(ok.stdout, b"out");
        assert_eq!(ok.stderr, b"err");

        // Large output exceeding cap must drain cleanly without deadlock and report Truncated.
        let trunc_out = run_checked(
            "/bin/sh",
            &["-c", "yes x | head -c 81920"],
            Duration::from_secs(3),
            1024,
            &never,
        );
        assert_eq!(trunc_out, Err(CmdError::Truncated));

        let trunc_err = run_checked(
            "/bin/sh",
            &["-c", "yes e | head -c 81920 >&2"],
            Duration::from_secs(3),
            1024,
            &never,
        );
        assert_eq!(trunc_err, Err(CmdError::Truncated));

        let start = Instant::now();
        let to = run_checked(
            "/bin/sh",
            &["-c", "exec sleep 5"],
            Duration::from_millis(120),
            1024,
            &never,
        );
        assert_eq!(to, Err(CmdError::Timeout));
        assert!(start.elapsed() < Duration::from_secs(2));

        let flag = AtomicBool::new(false);
        let cancel_flag = Arc::new(AtomicBool::new(false));
        let trigger = Arc::clone(&cancel_flag);
        let t = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(80));
            trigger.store(true, Ordering::Release);
        });
        let start2 = Instant::now();
        let cc = run_checked(
            "/bin/sh",
            &["-c", "exec sleep 5"],
            Duration::from_secs(5),
            1024,
            &|| cancel_flag.load(Ordering::Acquire),
        );
        let _ = t.join();
        assert_eq!(cc, Err(CmdError::Cancelled));
        assert!(start2.elapsed() < Duration::from_secs(2));
        assert!(!flag.load(Ordering::Acquire));
    }

    #[test]
    fn test_run_checked_expired_deadline_skips_spawn() {
        let never = || false;
        // Even with a nonexistent program, an expired deadline must return Timeout without spawning.
        assert_eq!(
            run_checked("/nonexistent/binary", &[], Duration::ZERO, 1024, &never),
            Err(CmdError::Timeout)
        );
        assert_eq!(
            run_checked_until(
                "/nonexistent/binary",
                &[],
                Instant::now() - Duration::from_millis(10),
                1024,
                &never
            ),
            Err(CmdError::Timeout)
        );
        // Also verify with a real executable that no child process is spawned at all.
        let marker = std::env::temp_dir().join(format!("rox_sys_expired_{}", std::process::id()));
        let _ = fs::remove_file(&marker);
        let cmd = format!("touch {}", marker.display());
        assert_eq!(
            run_checked_until(
                "/bin/sh",
                &["-c", &cmd],
                Instant::now() - Duration::from_millis(10),
                1024,
                &never
            ),
            Err(CmdError::Timeout)
        );
        assert!(!marker.exists(), "expired Instant deadline must never spawn child");
    }

    #[test]
    fn test_available_bytes_and_shell_uid() {
        assert!(!shell_uid());
        let f = fs::File::open(".").unwrap();
        let avail = available_bytes(&f).unwrap();
        assert!(avail > 0);
    }
}
