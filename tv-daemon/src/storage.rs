use crate::sys::{self, CmdError};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::MetadataExt;
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

pub const MAX_SAVE_BYTES: u64 = 512 * 1024 * 1024; // 512 MiB
pub const MIN_FREE_RESERVE: u64 = 134_217_728; // 128 MiB
pub const MAX_FILENAME_BYTES: usize = 200;
pub const MAX_HEX_CHARS: usize = 400;
pub const MAX_IDLE_TIMEOUT: Duration = Duration::from_secs(10);
pub const MAX_TRANSFER_DURATION: Duration = Duration::from_secs(300);
const CHUNK_SIZE: usize = 64 * 1024;
const SPACE_RECHECK_INTERVAL: u64 = 1024 * 1024;
const MAX_SUFFIX: u32 = 999;
const MOUNT_CMD_CAP: usize = 256 * 1024;
const MOUNT_CMD_TIMEOUT: Duration = Duration::from_millis(1500);

const PRIMARY_DOWNLOAD: &str = "/storage/emulated/0/Download/Rox";
const PRIMARY_PICTURES: &str = "/storage/emulated/0/Pictures/Rox";
const ALIAS_DOWNLOAD: &str = "/sdcard/Download/Rox";
const ALIAS_PICTURES: &str = "/sdcard/Pictures/Rox";

const RESERVED_STORAGE_NAMES: &[&str] = &[
    "emulated", "self", "sdcard", "primary", "legacy", "null",
];

// Architecture-specific open(2)/openat(2) flags verified against Android NDK 27 & glibc headers.
const O_RDONLY: i32 = 0;
const O_WRONLY: i32 = 1;
const O_CREAT: i32 = 0o100;
const O_EXCL: i32 = 0o200;
const O_CLOEXEC: i32 = 0o2000000;

#[cfg(any(target_arch = "arm", target_arch = "aarch64"))]
const O_DIRECTORY: i32 = 0o40000;
#[cfg(any(target_arch = "arm", target_arch = "aarch64"))]
const O_NOFOLLOW: i32 = 0o100000;

#[cfg(not(any(target_arch = "arm", target_arch = "aarch64")))]
const O_DIRECTORY: i32 = 0o200000;
#[cfg(not(any(target_arch = "arm", target_arch = "aarch64")))]
const O_NOFOLLOW: i32 = 0o400000;

const AT_FDCWD: i32 = -100;

extern "C" {
    fn openat(dirfd: i32, pathname: *const u8, flags: i32, ...) -> i32;
    fn mkdirat(dirfd: i32, pathname: *const u8, mode: u32) -> i32;
    fn unlinkat(dirfd: i32, pathname: *const u8, flags: i32) -> i32;
}

/// Nonblocking single-permit gate for `/internal/storage/save` so at most one worker copies at a time.
pub struct SavePermit {
    busy: AtomicBool,
}

pub struct SaveGuard<'a> {
    permit: &'a SavePermit,
}

impl SavePermit {
    pub const fn new() -> Self {
        Self {
            busy: AtomicBool::new(false),
        }
    }

    pub fn try_acquire(&self) -> Option<SaveGuard<'_>> {
        if self
            .busy
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            Some(SaveGuard { permit: self })
        } else {
            None
        }
    }
}

impl Drop for SaveGuard<'_> {
    fn drop(&mut self) {
        self.permit.busy.store(false, Ordering::Release);
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Destination {
    Download,
    Pictures,
    Usb(String),
}

impl Destination {
    pub fn id(&self) -> String {
        match self {
            Destination::Download => "download".to_string(),
            Destination::Pictures => "pictures".to_string(),
            Destination::Usb(uuid) => format!("usb:{}", uuid),
        }
    }

    pub fn canonical_dir(&self) -> PathBuf {
        match self {
            Destination::Download => PathBuf::from(PRIMARY_DOWNLOAD),
            Destination::Pictures => PathBuf::from(PRIMARY_PICTURES),
            Destination::Usb(uuid) => PathBuf::from(format!("/storage/{}/Rox", uuid)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Volume {
    pub uuid: String,
    pub mount_point: PathBuf,
    pub writable: bool,
    pub is_usb: bool,
    pub mount_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SaveMeta {
    pub destination: Destination,
    pub filename: String,
    pub content_length: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Receipt {
    pub destination: String,
    pub name: String,
    pub bytes: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SaveError {
    InvalidRequest,
    Forbidden,
    DestinationUnavailable,
    TooLarge,
    UnsupportedType,
    Incomplete,
    Busy,
    Unavailable,
    InsufficientStorage,
}

impl SaveError {
    pub fn status_and_code(self) -> (u16, &'static str) {
        match self {
            SaveError::InvalidRequest => (400, "invalid_request"),
            SaveError::Forbidden => (403, "forbidden"),
            SaveError::DestinationUnavailable => (409, "destination_unavailable"),
            SaveError::TooLarge => (413, "too_large"),
            SaveError::UnsupportedType => (415, "unsupported_type"),
            SaveError::Incomplete => (422, "incomplete"),
            SaveError::Busy => (429, "busy"),
            SaveError::Unavailable => (503, "unavailable"),
            SaveError::InsufficientStorage => (507, "insufficient_storage"),
        }
    }
}

pub fn is_valid_usb_uuid(uuid: &str) -> bool {
    let len = uuid.len();
    if len < 4 || len > 64 {
        return false;
    }
    let lower = uuid.to_ascii_lowercase();
    if RESERVED_STORAGE_NAMES.contains(&lower.as_str()) {
        return false;
    }
    let bytes = uuid.as_bytes();
    if !bytes[0].is_ascii_alphanumeric() || !bytes[len - 1].is_ascii_alphanumeric() {
        return false;
    }
    let mut has_alnum = false;
    for &b in bytes {
        if b.is_ascii_alphanumeric() {
            has_alnum = true;
        } else if b != b'-' {
            return false;
        }
    }
    has_alnum
}

pub fn parse_destination(id: &str, volumes: &[Volume]) -> Result<Destination, SaveError> {
    match id {
        "download" => Ok(Destination::Download),
        "pictures" => Ok(Destination::Pictures),
        _ => {
            let uuid = id.strip_prefix("usb:").ok_or(SaveError::InvalidRequest)?;
            if !is_valid_usb_uuid(uuid) {
                return Err(SaveError::InvalidRequest);
            }
            // Match exact case against freshly validated mounted USB volumes.
            let mut matches = 0usize;
            for v in volumes {
                if v.is_usb && v.writable && v.uuid == uuid {
                    matches += 1;
                }
            }
            if matches == 1 {
                Ok(Destination::Usb(uuid.to_string()))
            } else {
                Err(SaveError::DestinationUnavailable)
            }
        }
    }
}

/// Static table of Unicode General_Category=Cf (Format) code points (Unicode 15.1/16.0),
/// covering soft hyphen, Arabic/Syriac/Mongolian format marks, zero-width & bidi controls,
/// tag characters, and annotation characters.
fn is_unicode_cf(ch: char) -> bool {
    let cp = ch as u32;
    matches!(
        cp,
        0x00AD
            | 0x0600..=0x0605
            | 0x061C
            | 0x06DD
            | 0x070F
            | 0x0890..=0x0891
            | 0x08E2
            | 0x180E
            | 0x200B..=0x200F
            | 0x202A..=0x202E
            | 0x2060..=0x2064
            | 0x2066..=0x206F
            | 0xFEFF
            | 0xFFF9..=0xFFFB
            | 0x110BD
            | 0x110CD
            | 0x13430..=0x1343F
            | 0x1BCA0..=0x1BCA3
            | 0x1D173..=0x1D17A
            | 0xE0001
            | 0xE0020..=0xE007F
    )
}

fn contains_encoded_traversal_disguise(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.contains("%2f")
        || lower.contains("%5c")
        || lower.contains("%2e")
        || lower.contains("%00")
}

pub fn validate_basename(name: &str) -> Result<(), SaveError> {
    if name.is_empty() || name.len() > MAX_FILENAME_BYTES {
        return Err(SaveError::InvalidRequest);
    }
    if name == "." || name == ".." || name.starts_with('.') || name.contains("..") {
        return Err(SaveError::InvalidRequest);
    }
    if name.ends_with('.') || name.ends_with(' ') {
        return Err(SaveError::InvalidRequest);
    }
    // Reject Windows-style drive prefixes like "C:" or "C:foo".
    let bytes = name.as_bytes();
    if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        return Err(SaveError::InvalidRequest);
    }
    if contains_encoded_traversal_disguise(name) {
        return Err(SaveError::InvalidRequest);
    }
    for ch in name.chars() {
        if ch == '/' || ch == '\\' || ch == '\0' {
            return Err(SaveError::InvalidRequest);
        }
        if ch.is_control() || is_unicode_cf(ch) || ch == '\u{2028}' || ch == '\u{2029}' {
            return Err(SaveError::InvalidRequest);
        }
        if matches!(ch, '<' | '>' | ':' | '"' | '|' | '?' | '*') {
            return Err(SaveError::InvalidRequest);
        }
    }
    Ok(())
}

pub fn decode_name(hex: &str) -> Result<String, SaveError> {
    let hb = hex.as_bytes();
    if hb.len() < 2 || hb.len() > MAX_HEX_CHARS || hb.len() % 2 != 0 {
        return Err(SaveError::InvalidRequest);
    }
    let mut out = Vec::with_capacity(hb.len() / 2);
    let mut i = 0;
    while i < hb.len() {
        let hi = hex_nibble(hb[i]).ok_or(SaveError::InvalidRequest)?;
        let lo = hex_nibble(hb[i + 1]).ok_or(SaveError::InvalidRequest)?;
        out.push((hi << 4) | lo);
        i += 2;
    }
    let name = String::from_utf8(out).map_err(|_| SaveError::InvalidRequest)?;
    validate_basename(&name)?;
    Ok(name)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Pure validator enforcing strict raw path syntax, logical `/sdcard` alias mapping, and an exact
/// positive allowlist (never prefix tests, never follows `/sdcard` symlink).
pub fn allowed_parent(path: &Path, volumes: &[Volume]) -> Result<PathBuf, SaveError> {
    let raw_bytes = path.as_os_str().as_bytes();
    let raw = std::str::from_utf8(raw_bytes).map_err(|_| SaveError::Forbidden)?;
    if raw.is_empty() || !raw.starts_with('/') || raw.ends_with('/') {
        return Err(SaveError::Forbidden);
    }
    if raw.contains("//") || raw.contains('\\') || raw.contains('\0') {
        return Err(SaveError::Forbidden);
    }
    if raw.chars().any(|c| c.is_control() || is_unicode_cf(c)) {
        return Err(SaveError::Forbidden);
    }
    for comp in raw[1..].split('/') {
        if comp.is_empty() || comp == "." || comp == ".." {
            return Err(SaveError::Forbidden);
        }
    }

    // Exact logical alias normalization before any filesystem I/O.
    let normalized = if raw == ALIAS_DOWNLOAD || raw == PRIMARY_DOWNLOAD {
        PRIMARY_DOWNLOAD
    } else if raw == ALIAS_PICTURES || raw == PRIMARY_PICTURES {
        PRIMARY_PICTURES
    } else {
        raw
    };

    if normalized == PRIMARY_DOWNLOAD || normalized == PRIMARY_PICTURES {
        return Ok(PathBuf::from(normalized));
    }

    // Otherwise must match exact `/storage/<UUID>/Rox` for a mounted writable USB volume.
    let rest = normalized
        .strip_prefix("/storage/")
        .ok_or(SaveError::Forbidden)?;
    let (uuid, tail) = rest.split_once('/').ok_or(SaveError::Forbidden)?;
    if tail != "Rox" || !is_valid_usb_uuid(uuid) {
        return Err(SaveError::Forbidden);
    }
    let mut matched = false;
    for v in volumes {
        if v.is_usb && v.writable && v.uuid == uuid && v.mount_point == Path::new(&format!("/storage/{}", uuid)) {
            matched = true;
        }
    }
    if matched {
        Ok(PathBuf::from(normalized))
    } else {
        Err(SaveError::DestinationUnavailable)
    }
}

#[derive(Debug, Clone)]
struct MountEntry {
    mount_id: String,
    mount_point: String,
    writable: bool,
}

fn decode_mountinfo_field(s: &str) -> Option<String> {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'\\' {
            if i + 3 >= bytes.len() {
                return None;
            }
            let d0 = bytes[i + 1];
            let d1 = bytes[i + 2];
            let d2 = bytes[i + 3];
            if !(b'0'..=b'3').contains(&d0)
                || !(b'0'..=b'7').contains(&d1)
                || !(b'0'..=b'7').contains(&d2)
            {
                return None;
            }
            let val = ((d0 - b'0') << 6) | ((d1 - b'0') << 3) | (d2 - b'0');
            out.push(val);
            i += 4;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn parse_mountinfo(mountinfo: &str) -> Vec<MountEntry> {
    let mut entries = Vec::new();
    for line in mountinfo.lines() {
        let Some((left, right)) = line.split_once(" - ") else {
            continue;
        };
        let fields: Vec<&str> = left.split(' ').collect();
        if fields.len() < 6 {
            continue;
        }
        let mount_id = fields[0].to_string();
        let Some(mp) = decode_mountinfo_field(fields[4]) else {
            continue;
        };
        let vfs_opts = fields[5];
        let mut fs_opts = "";
        let mut rfields = right.split(' ');
        let _fstype = rfields.next();
        let _source = rfields.next();
        if let Some(super_opts) = rfields.next() {
            fs_opts = super_opts;
        }
        let vfs_rw = vfs_opts.split(',').any(|o| o == "rw")
            && !vfs_opts.split(',').any(|o| o == "ro");
        let fs_ro = fs_opts.split(',').any(|o| o == "ro");
        entries.push(MountEntry {
            mount_id,
            mount_point: mp,
            writable: vfs_rw && !fs_ro,
        });
    }
    entries
}

fn has_nested_mount_below(entries: &[MountEntry], root: &str) -> bool {
    let prefix = if root.ends_with('/') {
        root.to_string()
    } else {
        format!("{}/", root)
    };
    entries
        .iter()
        .any(|e| e.mount_point != root && e.mount_point.starts_with(&prefix))
}

fn primary_mount_id(mountinfo: &str, dest: &Destination) -> Option<String> {
    let target = match dest {
        Destination::Download => PRIMARY_DOWNLOAD,
        Destination::Pictures => PRIMARY_PICTURES,
        Destination::Usb(_) => return None,
    };
    let entries = parse_mountinfo(mountinfo);
    // Require /storage/emulated/0 or /storage/emulated mounted writable with no nested mount below.
    let mut best: Option<&MountEntry> = None;
    for candidate in ["/storage/emulated/0", "/storage/emulated"] {
        if let Some(e) = entries.iter().find(|e| e.mount_point == candidate) {
            best = Some(e);
            break;
        }
    }
    let e = best?;
    if !e.writable {
        return None;
    }
    if has_nested_mount_below(&entries, &e.mount_point) {
        // Reject if any nested mount overlays the target tree (or /storage/emulated/0 itself
        // unless `e` already IS /storage/emulated/0).
        let target_parent = target.rsplit_once('/').map(|(p, _)| p).unwrap_or(target);
        for other in &entries {
            if other.mount_point == e.mount_point {
                continue;
            }
            if other.mount_point == target
                || other.mount_point == target_parent
                || other.mount_point.starts_with(&format!("{}/", target))
                || target.starts_with(&format!("{}/", other.mount_point))
            {
                return None;
            }
        }
    }
    Some(e.mount_id.clone())
}

pub fn check_primary_mount(mountinfo: &str, dest: &Destination) -> bool {
    primary_mount_id(mountinfo, dest).is_some()
}

/// Cross-checks `sm list-volumes public`, `dumpsys mount` DiskInfo/VolumeInfo, and
/// `/proc/self/mountinfo` to return strictly validated writable USB volumes only.
pub fn mounted_usb(mountinfo: &str, volume_list: &str, mount_dump: &str) -> Vec<Volume> {
    // 1. Parse `public:<major>,<minor> mounted <UUID>` from `sm list-volumes public`.
    let mut sm_mounted: HashMap<String, String> = HashMap::new(); // uuid -> vol_id
    let mut sm_seen_lower: HashSet<String> = HashSet::new();
    let mut sm_dups: HashSet<String> = HashSet::new();
    for line in volume_list.lines() {
        let cols: Vec<&str> = line.split_whitespace().collect();
        if cols.len() == 3 && cols[0].starts_with("public:") && cols[1] == "mounted" {
            let uuid = cols[2];
            if !is_valid_usb_uuid(uuid) {
                continue;
            }
            let lower = uuid.to_ascii_lowercase();
            if !sm_seen_lower.insert(lower.clone()) {
                sm_dups.insert(lower);
                continue;
            }
            sm_mounted.insert(uuid.to_string(), cols[0].to_string());
        }
    }

    // 2. Parse DiskInfo USB flags from `dumpsys mount`.
    let mut usb_disks: HashMap<String, bool> = HashMap::new();
    let mut cur_disk_id: Option<String> = None;
    let mut cur_disk_flags: Option<String> = None;
    let flush_disk = |id: &mut Option<String>,
                      flags: &mut Option<String>,
                      map: &mut HashMap<String, bool>| {
        if let Some(did) = id.take() {
            let fl = flags.take().unwrap_or_default().to_ascii_uppercase();
            let tokens: Vec<&str> = fl.split('|').map(|s| s.trim()).collect();
            let has_usb = tokens.contains(&"USB");
            let has_sd = tokens.contains(&"SD");
            // Ambiguous USB+SD or missing USB flag rejected.
            map.insert(did, has_usb && !has_sd);
        } else {
            flags.take();
        }
    };

    // 3. Parse VolumeInfo entries.
    #[derive(Default)]
    struct RawVol {
        id: String,
        vol_type: String,
        disk_id: String,
        fs_uuid: String,
        path: String,
        state: String,
    }
    let mut raw_vols: Vec<RawVol> = Vec::new();
    let mut cur_vol: Option<RawVol> = None;
    let flush_vol = |cv: &mut Option<RawVol>, out: &mut Vec<RawVol>| {
        if let Some(v) = cv.take() {
            if !v.id.is_empty() {
                out.push(v);
            }
        }
    };

    enum Section {
        None,
        Disk,
        Vol,
    }
    let mut section = Section::None;

    for raw in mount_dump.lines() {
        let line = raw.trim();
        if line.starts_with("DiskInfo{") {
            flush_disk(&mut cur_disk_id, &mut cur_disk_flags, &mut usb_disks);
            flush_vol(&mut cur_vol, &mut raw_vols);
            section = Section::Disk;
            if let Some(rest) = line.strip_prefix("DiskInfo{") {
                if let Some(id_end) = rest.find(": ").or_else(|| rest.find('}')) {
                    cur_disk_id = Some(rest[..id_end].trim().to_string());
                }
            }
            if let Some(val) = extract_kv(line, "flags=") {
                cur_disk_flags = Some(val.to_string());
            }
            if line.ends_with('}') {
                flush_disk(&mut cur_disk_id, &mut cur_disk_flags, &mut usb_disks);
                section = Section::None;
            }
            continue;
        }
        if line.starts_with("VolumeInfo{") {
            flush_disk(&mut cur_disk_id, &mut cur_disk_flags, &mut usb_disks);
            flush_vol(&mut cur_vol, &mut raw_vols);
            section = Section::Vol;
            let mut rv = RawVol::default();
            if let Some(rest) = line.strip_prefix("VolumeInfo{") {
                if let Some(id_end) = rest.find(": ").or_else(|| rest.find('}')) {
                    rv.id = rest[..id_end].trim().to_string();
                }
            }
            if let Some(val) = extract_kv(line, "type=") { rv.vol_type = val.to_string(); }
            if let Some(val) = extract_kv(line, "diskId=") { rv.disk_id = val.to_string(); }
            if let Some(val) = extract_kv(line, "fsUuid=") { rv.fs_uuid = val.to_string(); }
            if let Some(val) = extract_kv(line, "path=") { rv.path = val.to_string(); }
            if let Some(val) = extract_kv(line, "state=") { rv.state = val.to_string(); }
            cur_vol = Some(rv);
            if line.ends_with('}') {
                flush_vol(&mut cur_vol, &mut raw_vols);
                section = Section::None;
            }
            continue;
        }
        if line.starts_with("Records:") || line.starts_with("Local unlocked") {
            flush_disk(&mut cur_disk_id, &mut cur_disk_flags, &mut usb_disks);
            flush_vol(&mut cur_vol, &mut raw_vols);
            section = Section::None;
            continue;
        }

        match section {
            Section::Disk => {
                if let Some(val) = extract_kv(line, "flags=") {
                    cur_disk_flags = Some(val.to_string());
                }
            }
            Section::Vol => {
                if let Some(v) = cur_vol.as_mut() {
                    if let Some(val) = extract_kv(line, "type=") {
                        v.vol_type = val.to_string();
                    }
                    if let Some(val) = extract_kv(line, "diskId=") {
                        v.disk_id = val.to_string();
                    }
                    if let Some(val) = extract_kv(line, "fsUuid=") {
                        v.fs_uuid = val.to_string();
                    }
                    if let Some(val) = extract_kv(line, "path=") {
                        v.path = val.to_string();
                    }
                    if let Some(val) = extract_kv(line, "state=") {
                        v.state = val.to_string();
                    }
                }
            }
            Section::None => {}
        }
    }
    flush_disk(&mut cur_disk_id, &mut cur_disk_flags, &mut usb_disks);
    flush_vol(&mut cur_vol, &mut raw_vols);

    let mounts = parse_mountinfo(mountinfo);
    let mut out = Vec::new();
    let mut seen_lower = HashSet::new();

    for (uuid, sm_id) in sm_mounted {
        let lower = uuid.to_ascii_lowercase();
        if sm_dups.contains(&lower) {
            continue;
        }
        let expected_path = format!("/storage/{}", uuid);
        let matching_vols: Vec<&RawVol> = raw_vols
            .iter()
            .filter(|rv| rv.id == sm_id && rv.fs_uuid == uuid)
            .collect();
        if matching_vols.len() != 1 {
            continue;
        }
        let rv = matching_vols[0];
        if rv.vol_type != "PUBLIC" || rv.state != "MOUNTED" || rv.path != expected_path {
            continue;
        }
        if usb_disks.get(&rv.disk_id) != Some(&true) {
            continue;
        }
        let exact_mounts: Vec<&MountEntry> = mounts
            .iter()
            .filter(|m| m.mount_point == expected_path)
            .collect();
        if exact_mounts.len() != 1 {
            continue;
        }
        let me = exact_mounts[0];
        if !me.writable || has_nested_mount_below(&mounts, &expected_path) {
            continue;
        }
        if !seen_lower.insert(lower) {
            continue;
        }
        out.push(Volume {
            uuid,
            mount_point: PathBuf::from(expected_path),
            writable: true,
            is_usb: true,
            mount_id: Some(me.mount_id.clone()),
        });
    }
    out.sort_by(|a, b| a.uuid.cmp(&b.uuid));
    out
}

fn extract_kv<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    let pos = line.find(key)?;
    if pos > 0 {
        let prev = line.as_bytes()[pos - 1];
        if !matches!(prev, b' ' | b'\t' | b':' | b'{') {
            return None;
        }
    }
    let rest = &line[pos + key.len()..];
    let end = rest
        .find(|c: char| c.is_whitespace() || c == '}')
        .unwrap_or(rest.len());
    let val = &rest[..end];
    if val.is_empty() {
        None
    } else {
        Some(val)
    }
}

pub fn discover_usb_volumes(cancelled: &dyn Fn() -> bool) -> Vec<Volume> {
    let Ok(mountinfo) = fs::read_to_string("/proc/self/mountinfo") else {
        return Vec::new();
    };
    let Ok(sm_out) = sys::run_checked(
        "/system/bin/sm",
        &["list-volumes", "public"],
        MOUNT_CMD_TIMEOUT,
        MOUNT_CMD_CAP,
        cancelled,
    ) else {
        return Vec::new();
    };
    if sm_out.status != Some(0) {
        return Vec::new();
    }
    let Ok(dump_out) = sys::run_checked(
        "/system/bin/dumpsys",
        &["mount"],
        MOUNT_CMD_TIMEOUT,
        MOUNT_CMD_CAP,
        cancelled,
    ) else {
        return Vec::new();
    };
    if dump_out.status != Some(0) {
        return Vec::new();
    }
    let sm_txt = String::from_utf8_lossy(&sm_out.stdout);
    let dump_txt = String::from_utf8_lossy(&dump_out.stdout);
    mounted_usb(&mountinfo, &sm_txt, &dump_txt)
}

pub fn destinations_json(mock: bool) -> String {
    let mut ids = vec!["\"download\"".to_string(), "\"pictures\"".to_string()];
    if !mock && sys::shell_uid() {
        let never = || false;
        for v in discover_usb_volumes(&never) {
            ids.push(format!("\"{}\"", sys::json_escape(&format!("usb:{}", v.uuid))));
        }
    }
    format!(
        "{{\"ok\":true,\"destinations\":[{}],\"max_bytes\":{}}}",
        ids.join(","),
        MAX_SAVE_BYTES
    )
}

fn c_component(name: &str) -> Result<CString, SaveError> {
    if name.is_empty() || name.contains('/') || name.contains('\0') {
        return Err(SaveError::Forbidden);
    }
    CString::new(name).map_err(|_| SaveError::Forbidden)
}

fn open_dir_nofollow(parent_fd: i32, name: &str) -> Result<File, io::Error> {
    let cname = CString::new(name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let fd = unsafe {
        openat(
            parent_fd,
            cname.as_ptr() as *const u8,
            O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };
    Ok(File::from(owned))
}

fn mkdirat_checked(parent_fd: i32, name: &str) -> Result<(), io::Error> {
    let cname = CString::new(name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let rc = unsafe { mkdirat(parent_fd, cname.as_ptr() as *const u8, 0o700) };
    if rc < 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(17) {
            // EEXIST
            return Ok(());
        }
        return Err(err);
    }
    Ok(())
}

fn create_excl_nofollow(parent_fd: i32, name: &str) -> Result<File, io::Error> {
    let cname = c_component(name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "bad name"))?;
    let fd = unsafe {
        openat(
            parent_fd,
            cname.as_ptr() as *const u8,
            O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
            0o600u32,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };
    Ok(File::from(owned))
}

fn unlinkat_checked(parent_fd: i32, name: &str) -> io::Result<()> {
    let cname = CString::new(name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let rc = unsafe { unlinkat(parent_fd, cname.as_ptr() as *const u8, 0) };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn same_identity(a: &fs::Metadata, b: &fs::Metadata) -> bool {
    a.dev() == b.dev() && a.ino() == b.ino()
}

/// Walks a validated directory hierarchy anchored at `base_dir` descriptor-by-descriptor using
/// `openat(O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)` and compares `(dev, ino)` against `symlink_metadata`.
/// Only components in `creatable_tail` may be created with `mkdirat`.
fn open_anchored(
    base_dir: &Path,
    components: &[&str],
    creatable_from: usize,
) -> Result<File, SaveError> {
    let base_meta = fs::symlink_metadata(base_dir).map_err(|_| SaveError::DestinationUnavailable)?;
    if base_meta.file_type().is_symlink() || !base_meta.file_type().is_dir() {
        return Err(SaveError::Forbidden);
    }
    let base_c = CString::new(base_dir.as_os_str().as_bytes()).map_err(|_| SaveError::Forbidden)?;
    let root_fd = unsafe {
        openat(
            AT_FDCWD,
            base_c.as_ptr() as *const u8,
            O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC,
        )
    };
    if root_fd < 0 {
        return Err(SaveError::DestinationUnavailable);
    }
    let mut cur_file = File::from(unsafe { OwnedFd::from_raw_fd(root_fd) });
    let cur_meta = cur_file.metadata().map_err(|_| SaveError::DestinationUnavailable)?;
    if !same_identity(&base_meta, &cur_meta) {
        return Err(SaveError::Forbidden);
    }

    let mut cur_path = base_dir.to_path_buf();
    for (idx, &comp) in components.iter().enumerate() {
        if comp.is_empty() || comp == "." || comp == ".." || comp.contains('/') || comp.contains('\\') {
            return Err(SaveError::Forbidden);
        }
        cur_path.push(comp);
        let meta = match fs::symlink_metadata(&cur_path) {
            Ok(m) => m,
            Err(e) if e.kind() == io::ErrorKind::NotFound && idx >= creatable_from => {
                mkdirat_checked(cur_file.as_raw_fd(), comp)
                    .map_err(|_| SaveError::DestinationUnavailable)?;
                fs::symlink_metadata(&cur_path).map_err(|_| SaveError::DestinationUnavailable)?
            }
            Err(_) => return Err(SaveError::DestinationUnavailable),
        };
        if meta.file_type().is_symlink() || !meta.file_type().is_dir() {
            return Err(SaveError::Forbidden);
        }
        let next = open_dir_nofollow(cur_file.as_raw_fd(), comp).map_err(|e| {
            // ELOOP (40 on Linux) means a symlink raced in.
            if e.raw_os_error() == Some(40) {
                SaveError::Forbidden
            } else {
                SaveError::DestinationUnavailable
            }
        })?;
        let next_meta = next.metadata().map_err(|_| SaveError::DestinationUnavailable)?;
        if !next_meta.file_type().is_dir() || !same_identity(&meta, &next_meta) {
            return Err(SaveError::Forbidden);
        }
        cur_file = next;
    }
    Ok(cur_file)
}

pub fn open_parent(dest: &Destination, volumes: &[Volume]) -> Result<File, SaveError> {
    let target = allowed_parent(&dest.canonical_dir(), volumes)?;
    match dest {
        Destination::Download => open_anchored(Path::new("/"), &["storage", "emulated", "0", "Download", "Rox"], 3),
        Destination::Pictures => open_anchored(Path::new("/"), &["storage", "emulated", "0", "Pictures", "Rox"], 3),
        Destination::Usb(uuid) => {
            let _ = target;
            // Must validate `/storage/<UUID>` exists without creating it; only `Rox` may be created.
            open_anchored(Path::new("/"), &["storage", uuid.as_str(), "Rox"], 2)
        }
    }
}

pub struct PinnedFile {
    pub file: File,
    pub name: String,
    pub dev: u64,
    pub ino: u64,
}

pub trait DestinationFs {
    fn open_parent(&self, dest: &Destination) -> Result<(File, Option<String>), SaveError>;
    fn available_bytes(&self, dir: &File) -> io::Result<u64>;
    fn verify_still_mounted(&self, dest: &Destination, pinned_mount_id: Option<&str>) -> bool;
}

pub struct RealDestinationFs {
    pub volumes: Vec<Volume>,
}

impl DestinationFs for RealDestinationFs {
    fn open_parent(&self, dest: &Destination) -> Result<(File, Option<String>), SaveError> {
        let mountinfo =
            fs::read_to_string("/proc/self/mountinfo").map_err(|_| SaveError::DestinationUnavailable)?;
        let mid = match dest {
            Destination::Download | Destination::Pictures => {
                primary_mount_id(&mountinfo, dest).ok_or(SaveError::DestinationUnavailable)?
            }
            Destination::Usb(uuid) => self
                .volumes
                .iter()
                .find(|v| v.is_usb && v.writable && v.uuid == *uuid)
                .and_then(|v| v.mount_id.clone())
                .ok_or(SaveError::DestinationUnavailable)?,
        };
        let f = open_parent(dest, &self.volumes)?;
        Ok((f, Some(mid)))
    }

    fn available_bytes(&self, dir: &File) -> io::Result<u64> {
        sys::available_bytes(dir)
    }

    fn verify_still_mounted(&self, dest: &Destination, pinned_mount_id: Option<&str>) -> bool {
        let Some(expected) = pinned_mount_id else {
            return false;
        };
        let Ok(mountinfo) = fs::read_to_string("/proc/self/mountinfo") else {
            return false;
        };
        match dest {
            Destination::Download | Destination::Pictures => {
                primary_mount_id(&mountinfo, dest).as_deref() == Some(expected)
            }
            Destination::Usb(uuid) => {
                let path = format!("/storage/{}", uuid);
                let entries = parse_mountinfo(&mountinfo);
                let exact: Vec<&MountEntry> = entries
                    .iter()
                    .filter(|e| e.mount_point == path)
                    .collect();
                exact.len() == 1
                    && exact[0].writable
                    && exact[0].mount_id == expected
                    && !has_nested_mount_below(&entries, &path)
            }
        }
    }
}

fn check_reserve(avail: u64, remaining: u64) -> Result<(), SaveError> {
    let usable = avail
        .checked_sub(MIN_FREE_RESERVE)
        .ok_or(SaveError::InsufficientStorage)?;
    if remaining > usable {
        return Err(SaveError::InsufficientStorage);
    }
    Ok(())
}

fn allocate_nonclobbering_file(parent: &File, base: &str) -> Result<PinnedFile, SaveError> {
    let parent_fd = parent.as_raw_fd();
    for idx in 0..=MAX_SUFFIX {
        let candidate = if idx == 0 {
            base.to_string()
        } else {
            format!("{}-{}", idx, base)
        };
        match create_excl_nofollow(parent_fd, &candidate) {
            Ok(file) => {
                let meta = file.metadata().map_err(|_| SaveError::DestinationUnavailable)?;
                if !meta.file_type().is_file() {
                    return Err(SaveError::Forbidden);
                }
                return Ok(PinnedFile {
                    file,
                    name: candidate,
                    dev: meta.dev(),
                    ino: meta.ino(),
                });
            }
            Err(e) => {
                let errno = e.raw_os_error().unwrap_or(0);
                // EEXIST (17): inspect existing entry; only regular files allow trying a suffix.
                if errno == 17 {
                    let path_stat = lstat_at_path(parent, &candidate);
                    match path_stat {
                        Some(m) if m.file_type().is_file() && !m.file_type().is_symlink() => {
                            continue;
                        }
                        _ => return Err(SaveError::Forbidden),
                    }
                }
                // ELOOP (40) -> symlink at candidate
                if errno == 40 {
                    return Err(SaveError::Forbidden);
                }
                // ENOSPC (28)
                if errno == 28 {
                    return Err(SaveError::InsufficientStorage);
                }
                // EROFS (30) / ENODEV (19) / ENOENT (2) / EIO (5)
                if matches!(errno, 30 | 19 | 2 | 5) {
                    return Err(SaveError::DestinationUnavailable);
                }
                return Err(SaveError::DestinationUnavailable);
            }
        }
    }
    Err(SaveError::DestinationUnavailable)
}

fn lstat_at_path(parent: &File, name: &str) -> Option<fs::Metadata> {
    // Use /proc/self/fd/<fd>/<name> via symlink_metadata to stay anchored to the pinned parent fd.
    let proc_path = format!("/proc/self/fd/{}/{}", parent.as_raw_fd(), name);
    fs::symlink_metadata(proc_path).ok()
}

struct CleanupGuard<'a> {
    parent: &'a File,
    name: &'a str,
    dev: u64,
    ino: u64,
    committed: bool,
}

impl Drop for CleanupGuard<'_> {
    fn drop(&mut self) {
        if self.committed {
            return;
        }
        // Only remove the exact non-symlink file this operation created.
        if let Some(m) = lstat_at_path(self.parent, self.name) {
            if !m.file_type().is_symlink()
                && m.file_type().is_file()
                && m.dev() == self.dev
                && m.ino() == self.ino
            {
                let _ = unlinkat_checked(self.parent.as_raw_fd(), self.name);
            }
        }
    }
}

pub fn save_stream<R: Read>(
    reader: &mut R,
    meta: &SaveMeta,
    fs: &dyn DestinationFs,
) -> Result<Receipt, SaveError> {
    let never = || false;
    save_stream_with_cancel(reader, meta, fs, &never, MAX_TRANSFER_DURATION)
}

pub fn save_stream_with_cancel<R: Read>(
    reader: &mut R,
    meta: &SaveMeta,
    fs: &dyn DestinationFs,
    cancelled: &dyn Fn() -> bool,
    max_duration: Duration,
) -> Result<Receipt, SaveError> {
    validate_basename(&meta.filename)?;
    if meta.content_length > MAX_SAVE_BYTES {
        return Err(SaveError::TooLarge);
    }

    let (parent, mount_id) = fs.open_parent(&meta.destination)?;
    let initial_avail = fs.available_bytes(&parent).map_err(|_| SaveError::Unavailable)?;
    check_reserve(initial_avail, meta.content_length)?;

    let mut pinned = allocate_nonclobbering_file(&parent, &meta.filename)?;
    let mut guard = CleanupGuard {
        parent: &parent,
        name: &pinned.name,
        dev: pinned.dev,
        ino: pinned.ino,
        committed: false,
    };

    let started = Instant::now();
    let mut remaining = meta.content_length;
    let mut written: u64 = 0;
    let mut since_check: u64 = 0;
    let mut buf = vec![0u8; CHUNK_SIZE];

    while remaining > 0 {
        if cancelled() || started.elapsed() >= max_duration {
            return Err(SaveError::Incomplete);
        }
        let want = remaining.min(CHUNK_SIZE as u64) as usize;
        let n = match reader.read(&mut buf[..want]) {
            Ok(0) => return Err(SaveError::Incomplete),
            Ok(n) => n,
            Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(SaveError::Incomplete),
        };
        if let Err(e) = pinned.file.write_all(&buf[..n]) {
            let errno = e.raw_os_error().unwrap_or(0);
            if errno == 28 {
                return Err(SaveError::InsufficientStorage);
            }
            if matches!(errno, 19 | 30 | 5 | 2) {
                return Err(SaveError::DestinationUnavailable);
            }
            return Err(SaveError::DestinationUnavailable);
        }
        let nb = n as u64;
        written = written.checked_add(nb).ok_or(SaveError::TooLarge)?;
        remaining -= nb;
        since_check += nb;

        if since_check >= SPACE_RECHECK_INTERVAL {
            since_check = 0;
            let avail = fs.available_bytes(&parent).map_err(|_| SaveError::Unavailable)?;
            check_reserve(avail, remaining)?;
            if !fs.verify_still_mounted(&meta.destination, mount_id.as_deref()) {
                return Err(SaveError::DestinationUnavailable);
            }
        }
    }

    // Verify no unexpected spill bytes exist after the advertised Content-Length.
    let mut spill = [0u8; 1];
    match reader.read(&mut spill) {
        Ok(0) => {}
        Ok(_) => return Err(SaveError::InvalidRequest),
        Err(ref e) if e.kind() == io::ErrorKind::Interrupted => {}
        Err(ref e) if e.kind() == io::ErrorKind::UnexpectedEof => {}
        Err(_) => return Err(SaveError::Incomplete),
    }

    if written != meta.content_length {
        return Err(SaveError::Incomplete);
    }

    pinned.file.sync_all().map_err(|e| {
        if e.raw_os_error() == Some(28) {
            SaveError::InsufficientStorage
        } else {
            SaveError::DestinationUnavailable
        }
    })?;

    let final_meta = pinned
        .file
        .metadata()
        .map_err(|_| SaveError::DestinationUnavailable)?;
    if !final_meta.file_type().is_file()
        || final_meta.dev() != pinned.dev
        || final_meta.ino() != pinned.ino
        || final_meta.len() != meta.content_length
    {
        return Err(SaveError::DestinationUnavailable);
    }

    if !fs.verify_still_mounted(&meta.destination, mount_id.as_deref()) {
        return Err(SaveError::DestinationUnavailable);
    }

    guard.committed = true;
    Ok(Receipt {
        destination: meta.destination.id(),
        name: pinned.name.clone(),
        bytes: written,
    })
}

pub fn save_live<R: Read>(
    reader: &mut R,
    dest_id: &str,
    filename_hex: &str,
    content_length: u64,
    mock: bool,
) -> Result<Receipt, SaveError> {
    if mock || !sys::shell_uid() {
        return Err(SaveError::Unavailable);
    }
    let filename = decode_name(filename_hex)?;
    if content_length > MAX_SAVE_BYTES {
        return Err(SaveError::TooLarge);
    }
    // Only run USB discovery when a USB destination is explicitly requested.
    let never = || false;
    let volumes = if dest_id.starts_with("usb:") {
        discover_usb_volumes(&never)
    } else {
        Vec::new()
    };
    let destination = parse_destination(dest_id, &volumes)?;
    let fs = RealDestinationFs { volumes };
    let meta = SaveMeta {
        destination,
        filename,
        content_length,
    };
    save_stream(reader, &meta, &fs)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
    use std::os::unix::fs::symlink;
    use std::sync::atomic::AtomicU64;

    static NEXT_ID: AtomicU64 = AtomicU64::new(1);

    fn temp_root() -> PathBuf {
        let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
        let p = std::env::temp_dir().join(format!(
            "rox-storage-test-{}-{}",
            std::process::id(),
            id
        ));
        let _ = fs::remove_dir_all(&p);
        fs::create_dir_all(&p).unwrap();
        p
    }

    struct TempFs {
        dir: PathBuf,
        avail: u64,
        mounted: bool,
    }

    impl DestinationFs for TempFs {
        fn open_parent(&self, _dest: &Destination) -> Result<(File, Option<String>), SaveError> {
            let f = open_anchored(&self.dir, &["Download", "Rox"], 0)?;
            Ok((f, Some("99".to_string())))
        }

        fn available_bytes(&self, _dir: &File) -> io::Result<u64> {
            Ok(self.avail)
        }

        fn verify_still_mounted(&self, _dest: &Destination, pinned_mount_id: Option<&str>) -> bool {
            self.mounted && pinned_mount_id == Some("99")
        }
    }

    fn hex_of(s: &str) -> String {
        let mut out = String::with_capacity(s.len() * 2);
        for b in s.bytes() {
            out.push_str(&format!("{:02x}", b));
        }
        out
    }

    #[test]
    fn test_decode_name_and_unicode_validation() {
        assert_eq!(decode_name("6c616b652e6a7067").unwrap(), "lake.jpg");
        assert_eq!(decode_name(&hex_of("壁紙 01 (2).png")).unwrap(), "壁紙 01 (2).png");
        assert_eq!(decode_name(&hex_of("a..b")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("..")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of(".hidden")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("dir/file.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("dir\\file.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("C:file.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("bad\0name")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("bad\r\nname")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("bidi\u{202E}gpj.exe")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("zw\u{200B}space.png")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("line\u{2028}sep.png")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("foo%2fbar.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("foo%5cbar.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("foo%2ebar.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("foo%00bar.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("trail.")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("trail ")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&hex_of("bad:name.jpg")), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name("zz"), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name("61a"), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(""), Err(SaveError::InvalidRequest));
        assert_eq!(decode_name(&"61".repeat(201)), Err(SaveError::InvalidRequest));
    }

    #[test]
    fn test_allowed_parent_and_alias_policy() {
        let usb = vec![Volume {
            uuid: "ABCD-1234".to_string(),
            mount_point: PathBuf::from("/storage/ABCD-1234"),
            writable: true,
            is_usb: true,
            mount_id: Some("42".to_string()),
        }];
        assert_eq!(
            allowed_parent(Path::new("/sdcard/Download/Rox"), &usb).unwrap(),
            PathBuf::from(PRIMARY_DOWNLOAD)
        );
        assert_eq!(
            allowed_parent(Path::new("/storage/emulated/0/Pictures/Rox"), &usb).unwrap(),
            PathBuf::from(PRIMARY_PICTURES)
        );
        assert_eq!(
            allowed_parent(Path::new("/storage/ABCD-1234/Rox"), &usb).unwrap(),
            PathBuf::from("/storage/ABCD-1234/Rox")
        );
        for bad in [
            "relative/Download/Rox",
            "/sdcard/Download/Rox/",
            "/sdcard//Download/Rox",
            "/sdcard/Download/../Download/Rox",
            "/sdcard/Download/./Rox",
            "/system/bin",
            "/data/local/tmp",
            "/proc/self",
            "/dev/null",
            "/etc/hosts",
            "/storage/emulated/0/Download/Rox/sub",
            "/storage/abcd-1234/Rox",
            "/storage/ABCD-1234/Rox/sub",
            "/storage/DEAD-BEEF/Rox",
            "/storage/emulated/Rox",
            "/storage/self/Rox",
            "/sdcard/Download/RoxEvil",
        ] {
            assert!(allowed_parent(Path::new(bad), &usb).is_err(), "must reject {}", bad);
        }
    }

    #[test]
    fn test_mounted_usb_cross_checks_and_primary_mount() {
        let mountinfo = concat!(
            "100 1 0:30 / /storage/emulated rw,nosuid,nodev - fuse /dev/fuse rw\n",
            "101 1 8:1 / /storage/ABCD-1234 rw,nosuid,nodev - vfat /dev/block/sda1 rw\n",
            "102 1 8:2 / /storage/SDCARD-99 rw,nosuid,nodev - vfat /dev/block/mmcblk0p1 rw\n",
            "103 1 8:3 / /storage/RO-USB-11 ro,nosuid,nodev - vfat /dev/block/sdb1 ro\n",
            "104 1 8:4 / /storage/NEST-1234 rw,nosuid,nodev - vfat /dev/block/sdc1 rw\n",
            "105 104 8:5 / /storage/NEST-1234/Rox rw - tmpfs tmpfs rw\n",
        );
        let sm = concat!(
            "public:8,1 mounted ABCD-1234\n",
            "public:8,2 mounted SDCARD-99\n",
            "public:8,3 mounted RO-USB-11\n",
            "public:8,4 mounted NEST-1234\n",
        );
        let dump = concat!(
            "DiskInfo{disk:8,0: flags=USB}\n",
            "DiskInfo{disk:8,16: flags=SD}\n",
            "DiskInfo{disk:8,32: flags=USB}\n",
            "DiskInfo{disk:8,48: flags=USB}\n",
            "VolumeInfo{public:8,1: type=PUBLIC diskId=disk:8,0 fsUuid=ABCD-1234 path=/storage/ABCD-1234 state=MOUNTED}\n",
            "VolumeInfo{public:8,2: type=PUBLIC diskId=disk:8,16 fsUuid=SDCARD-99 path=/storage/SDCARD-99 state=MOUNTED}\n",
            "VolumeInfo{public:8,3: type=PUBLIC diskId=disk:8,32 fsUuid=RO-USB-11 path=/storage/RO-USB-11 state=MOUNTED}\n",
            "VolumeInfo{public:8,4: type=PUBLIC diskId=disk:8,48 fsUuid=NEST-1234 path=/storage/NEST-1234 state=MOUNTED}\n",
        );
        let vols = mounted_usb(mountinfo, sm, dump);
        assert_eq!(vols.len(), 1);
        assert_eq!(vols[0].uuid, "ABCD-1234");
        assert!(check_primary_mount(mountinfo, &Destination::Download));
        assert!(check_primary_mount(mountinfo, &Destination::Pictures));
        assert_eq!(parse_destination("usb:ABCD-1234", &vols), Ok(Destination::Usb("ABCD-1234".into())));
        assert_eq!(parse_destination("usb:SDCARD-99", &vols), Err(SaveError::DestinationUnavailable));
        assert_eq!(parse_destination("usb:abcd-1234", &vols), Err(SaveError::DestinationUnavailable));
    }

    #[test]
    fn test_save_stream_nonclobber_zero_spill_truncate_space_and_symlink() {
        let root = temp_root();
        let fs_ok = TempFs {
            dir: root.clone(),
            avail: MIN_FREE_RESERVE + 1024 * 1024,
            mounted: true,
        };

        // Zero-byte file.
        let r0 = save_stream(
            &mut Cursor::new(Vec::<u8>::new()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "empty.txt".into(),
                content_length: 0,
            },
            &fs_ok,
        )
        .unwrap();
        assert_eq!(r0.name, "empty.txt");
        assert_eq!(r0.bytes, 0);

        // Two competing saves never overwrite.
        let r1 = save_stream(
            &mut Cursor::new(b"abc".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "lake.jpg".into(),
                content_length: 3,
            },
            &fs_ok,
        )
        .unwrap();
        let r2 = save_stream(
            &mut Cursor::new(b"xyz".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "lake.jpg".into(),
                content_length: 3,
            },
            &fs_ok,
        )
        .unwrap();
        assert_eq!(r1.name, "lake.jpg");
        assert_eq!(r2.name, "1-lake.jpg");
        assert_eq!(fs::read(root.join("Download/Rox/lake.jpg")).unwrap(), b"abc");
        assert_eq!(fs::read(root.join("Download/Rox/1-lake.jpg")).unwrap(), b"xyz");

        // Truncation fails and cleans up partial file.
        let tr = save_stream(
            &mut Cursor::new(b"ab".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "short.jpg".into(),
                content_length: 5,
            },
            &fs_ok,
        );
        assert_eq!(tr, Err(SaveError::Incomplete));
        assert!(!root.join("Download/Rox/short.jpg").exists());

        // Spill byte fails and cleans up.
        let sp = save_stream(
            &mut Cursor::new(b"abcd".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "spill.jpg".into(),
                content_length: 3,
            },
            &fs_ok,
        );
        assert_eq!(sp, Err(SaveError::InvalidRequest));
        assert!(!root.join("Download/Rox/spill.jpg").exists());

        // Space reserve check.
        let fs_low = TempFs {
            dir: root.clone(),
            avail: MIN_FREE_RESERVE + 2,
            mounted: true,
        };
        assert_eq!(
            save_stream(
                &mut Cursor::new(b"abc".to_vec()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: "big.jpg".into(),
                    content_length: 3,
                },
                &fs_low,
            ),
            Err(SaveError::InsufficientStorage)
        );

        // Over-cap rejection.
        assert_eq!(
            save_stream(
                &mut Cursor::new(Vec::<u8>::new()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: "huge.bin".into(),
                    content_length: MAX_SAVE_BYTES + 1,
                },
                &fs_ok,
            ),
            Err(SaveError::TooLarge)
        );

        // Dangling symlink at candidate must be rejected (Forbidden), never followed or overwritten.
        let link_path = root.join("Download/Rox/link.jpg");
        symlink("/tmp/nonexistent-rox-target", &link_path).unwrap();
        assert_eq!(
            save_stream(
                &mut Cursor::new(b"abc".to_vec()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: "link.jpg".into(),
                    content_length: 3,
                },
                &fs_ok,
            ),
            Err(SaveError::Forbidden)
        );

        // Parent symlink must be rejected.
        let root2 = temp_root();
        let target = root2.join("real");
        fs::create_dir_all(&target).unwrap();
        symlink(&target, root2.join("Download")).unwrap();
        let fs_link = TempFs {
            dir: root2.clone(),
            avail: MIN_FREE_RESERVE + 4096,
            mounted: true,
        };
        assert_eq!(
            save_stream(
                &mut Cursor::new(b"a".to_vec()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: "x.txt".into(),
                    content_length: 1,
                },
                &fs_link,
            ),
            Err(SaveError::Forbidden)
        );

        // Unmount check fails and removes file.
        let fs_unmounted = TempFs {
            dir: root.clone(),
            avail: MIN_FREE_RESERVE + 4096,
            mounted: false,
        };
        assert_eq!(
            save_stream(
                &mut Cursor::new(b"abc".to_vec()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: "um.jpg".into(),
                    content_length: 3,
                },
                &fs_unmounted,
            ),
            Err(SaveError::DestinationUnavailable)
        );
        assert!(!root.join("Download/Rox/um.jpg").exists());

        let _ = fs::remove_dir_all(&root);
        let _ = fs::remove_dir_all(&root2);
    }
}
