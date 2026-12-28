use crate::sys::{self, CmdError};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::MetadataExt;
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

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
const AT_SYMLINK_FOLLOW: i32 = 0x400;
const RENAME_NOREPLACE: u32 = 1;

#[cfg(target_arch = "aarch64")]
const SYS_RENAMEAT2: isize = 276;
#[cfg(target_arch = "arm")]
const SYS_RENAMEAT2: isize = 382;
#[cfg(target_arch = "x86_64")]
const SYS_RENAMEAT2: isize = 316;
#[cfg(target_arch = "x86")]
const SYS_RENAMEAT2: isize = 353;

static TEMP_SEQ: AtomicU64 = AtomicU64::new(1);

extern "C" {
    fn openat(dirfd: i32, pathname: *const u8, flags: i32, ...) -> i32;
    fn mkdirat(dirfd: i32, pathname: *const u8, mode: u32) -> i32;
    fn unlinkat(dirfd: i32, pathname: *const u8, flags: i32) -> i32;
    fn linkat(
        olddirfd: i32,
        oldpath: *const u8,
        newdirfd: i32,
        newpath: *const u8,
        flags: i32,
    ) -> i32;
    fn syscall(number: isize, ...) -> isize;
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
    /// Post-promotion identity check failed (mismatch, symlink, ENOENT, or metadata error);
    /// the destination entry was intentionally left untouched rather than risking unowned unlink.
    PostPromotionVerificationFailed,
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
            SaveError::PostPromotionVerificationFailed => (409, "post_promotion_verification_failed"),
        }
    }
}

impl std::fmt::Display for SaveError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let msg = match self {
            SaveError::InvalidRequest => "invalid request",
            SaveError::Forbidden => "forbidden",
            SaveError::DestinationUnavailable => "destination unavailable",
            SaveError::TooLarge => "file too large",
            SaveError::UnsupportedType => "unsupported type",
            SaveError::Incomplete => "transfer incomplete",
            SaveError::Busy => "storage busy",
            SaveError::Unavailable => "storage unavailable",
            SaveError::InsufficientStorage => "insufficient storage",
            SaveError::PostPromotionVerificationFailed => {
                "post-promotion verification failed; destination entry was intentionally left untouched"
            }
        };
        f.write_str(msg)
    }
}

fn is_hex_span(bytes: &[u8], start: usize, end: usize) -> bool {
    bytes[start..end].iter().all(|b| b.is_ascii_hexdigit())
}

/// Accepts only strict filesystem UUID formats produced by Android `vold`:
/// - FAT/exFAT volume serial: `XXXX-XXXX` (8 hex digits)
/// - RFC 4122 / GUID / ext4 / NTFS UUID: `8-4-4-4-12` hex digits
pub fn is_valid_usb_uuid(uuid: &str) -> bool {
    let b = uuid.as_bytes();
    match b.len() {
        9 => b[4] == b'-' && is_hex_span(b, 0, 4) && is_hex_span(b, 5, 9),
        36 => {
            b[8] == b'-'
                && b[13] == b'-'
                && b[18] == b'-'
                && b[23] == b'-'
                && is_hex_span(b, 0, 8)
                && is_hex_span(b, 9, 13)
                && is_hex_span(b, 14, 18)
                && is_hex_span(b, 19, 23)
                && is_hex_span(b, 24, 36)
        }
        _ => false,
    }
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
    // Scope nested-mount checks strictly below the chosen primary mount point so ancestor mounts
    // (such as `/storage`) and unrelated sibling mounts (such as `/storage/<USB>/...`) are ignored.
    let mount_prefix = format!("{}/", e.mount_point);
    let target_prefix = format!("{}/", target);
    for other in &entries {
        if !other.mount_point.starts_with(&mount_prefix) {
            continue;
        }
        if other.mount_point == target
            || other.mount_point.starts_with(&target_prefix)
            || target.starts_with(&format!("{}/", other.mount_point))
        {
            return None;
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

fn linkat_from_fd_checked(temp_fd: i32, parent_fd: i32, new_name: &str) -> io::Result<()> {
    let proc_fd = format!("/proc/self/fd/{}", temp_fd);
    let cold = CString::new(proc_fd).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let cnew = CString::new(new_name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let rc = unsafe {
        linkat(
            AT_FDCWD,
            cold.as_ptr() as *const u8,
            parent_fd,
            cnew.as_ptr() as *const u8,
            AT_SYMLINK_FOLLOW,
        )
    };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn linkat_checked(parent_fd: i32, old_name: &str, new_name: &str) -> io::Result<()> {
    let cold = CString::new(old_name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let cnew = CString::new(new_name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let rc = unsafe {
        linkat(
            parent_fd,
            cold.as_ptr() as *const u8,
            parent_fd,
            cnew.as_ptr() as *const u8,
            0,
        )
    };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn renameat2_noreplace_checked(parent_fd: i32, old_name: &str, new_name: &str) -> io::Result<()> {
    let cold = CString::new(old_name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let cnew = CString::new(new_name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul"))?;
    let rc = unsafe {
        syscall(
            SYS_RENAMEAT2,
            parent_fd,
            cold.as_ptr() as *const u8,
            parent_fd,
            cnew.as_ptr() as *const u8,
            RENAME_NOREPLACE,
        )
    };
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

#[allow(dead_code)]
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

fn allocate_temp_file_with_meta<FM>(
    parent: &File,
    meta_fn: FM,
) -> Result<(File, CleanupGuard<'_>), SaveError>
where
    FM: Fn(&File) -> io::Result<fs::Metadata>,
{
    let parent_fd = parent.as_raw_fd();
    let pid = std::process::id();
    for _ in 0..16 {
        let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let candidate = format!(".rox-tmp-{}-{}-{}", pid, seq, nanos);
        match create_excl_nofollow(parent_fd, &candidate) {
            Ok(file) => {
                // Arm cleanup immediately upon exclusive creation — before fstat/metadata or any
                // other fallible operation — with `identity: None`. If initial fstat fails so
                // `(dev, ino)` ownership cannot be verified, CleanupGuard intentionally leaves the
                // hidden `.rox-tmp-*` entry untouched rather than risking an unowned deletion.
                let mut guard = CleanupGuard {
                    parent,
                    name: candidate,
                    identity: None,
                    removed: false,
                };
                let meta = meta_fn(&file).map_err(|_| SaveError::DestinationUnavailable)?;
                if !meta.file_type().is_file() {
                    return Err(SaveError::Forbidden);
                }
                guard.identity = Some((meta.dev(), meta.ino()));
                return Ok((file, guard));
            }
            Err(e) => {
                let errno = e.raw_os_error().unwrap_or(0);
                if errno == 17 {
                    continue; // EEXIST: retry with fresh unique name
                }
                if errno == 40 {
                    return Err(SaveError::Forbidden);
                }
                if errno == 28 {
                    return Err(SaveError::InsufficientStorage);
                }
                return Err(SaveError::DestinationUnavailable);
            }
        }
    }
    Err(SaveError::DestinationUnavailable)
}

fn is_fd_link_fallback_errno(errno: i32) -> bool {
    // EPERM (1), ENOENT (2), EXDEV (18), EINVAL (22), ENOSYS (38), EOPNOTSUPP/ENOTSUP (95).
    // Android UID 2000 SELinux policy or restricted /proc may deny /proc/self/fd/<fd> linking,
    // and FAT32/exFAT/FUSE mounts may reject linkat altogether. EACCES (13) intentionally fails closed.
    matches!(errno, 1 | 2 | 18 | 22 | 38 | 95)
}

fn is_hard_link_unsupported_errno(errno: i32) -> bool {
    // EPERM (1), EINVAL (22), ENOSYS (38), EOPNOTSUPP/ENOTSUP (95) on FAT32/exFAT/FUSE.
    matches!(errno, 1 | 22 | 38 | 95)
}

fn map_promote_err(errno: i32) -> SaveError {
    if errno == 40 {
        SaveError::Forbidden
    } else if errno == 28 {
        SaveError::InsufficientStorage
    } else {
        SaveError::DestinationUnavailable
    }
}

fn candidate_allows_suffix_retry<FLs>(
    parent: &File,
    candidate: &str,
    lstat_fn: &FLs,
) -> Result<bool, SaveError>
where
    FLs: Fn(&File, &str) -> io::Result<Option<fs::Metadata>>,
{
    match lstat_fn(parent, candidate) {
        Ok(Some(m)) => Ok(m.file_type().is_file() && !m.file_type().is_symlink()),
        Ok(None) => Ok(false), // ENOENT: target vanished after EEXIST -> refuse blind retry
        Err(_) => Err(SaveError::DestinationUnavailable),
    }
}

fn verify_temp_entry_identity<FLs>(
    parent: &File,
    temp_name: &str,
    expected_dev: u64,
    expected_ino: u64,
    lstat_fn: &FLs,
) -> Result<(), SaveError>
where
    FLs: Fn(&File, &str) -> io::Result<Option<fs::Metadata>>,
{
    match lstat_fn(parent, temp_name) {
        Ok(Some(m))
            if !m.file_type().is_symlink()
                && m.file_type().is_file()
                && m.dev() == expected_dev
                && m.ino() == expected_ino =>
        {
            Ok(())
        }
        Ok(Some(_)) | Ok(None) => Err(SaveError::Forbidden),
        Err(_) => Err(SaveError::DestinationUnavailable),
    }
}

fn verify_published_entry_identity<FLs>(
    parent: &File,
    final_name: &str,
    expected_dev: u64,
    expected_ino: u64,
    lstat_fn: &FLs,
) -> Result<(), SaveError>
where
    FLs: Fn(&File, &str) -> io::Result<Option<fs::Metadata>>,
{
    match lstat_fn(parent, final_name) {
        Ok(Some(m))
            if !m.file_type().is_symlink()
                && m.file_type().is_file()
                && m.dev() == expected_dev
                && m.ino() == expected_ino =>
        {
            Ok(())
        }
        // Do NOT unlink `final_name` on (dev, ino) mismatch, symlink, ENOENT, or metadata error:
        // without guaranteed ownership, unlinking risks deleting an unrelated concurrent
        // replacement. Fail closed immediately and leave the destination entry untouched.
        Ok(Some(_)) | Ok(None) | Err(_) => Err(SaveError::PostPromotionVerificationFailed),
    }
}

fn unlink_temp_if_same(
    parent: &File,
    temp_name: &str,
    expected_identity: Option<(u64, u64)>,
) -> bool {
    unlink_temp_if_same_with_lstat(parent, temp_name, expected_identity, &lstat_at_path)
}

fn unlink_temp_if_same_with_lstat<FLs>(
    parent: &File,
    temp_name: &str,
    expected_identity: Option<(u64, u64)>,
    lstat_fn: &FLs,
) -> bool
where
    FLs: Fn(&File, &str) -> io::Result<Option<fs::Metadata>>,
{
    let Some((dev, ino)) = expected_identity else {
        // Initial fstat failed so `(dev, ino)` ownership could not be established: intentionally
        // leave the hidden `.rox-tmp-*` entry untouched rather than risking deletion of an
        // unowned concurrent replacement file.
        return false;
    };
    match lstat_fn(parent, temp_name) {
        Ok(Some(m))
            if !m.file_type().is_symlink()
                && m.file_type().is_file()
                && m.dev() == dev
                && m.ino() == ino =>
        {
            // Residual POSIX micro-window exists between lstat (fstatat) and unlinkat on
            // pathname-based cleanup because no fd-bound unlink-by-identity syscall exists.
            match unlinkat_checked(parent.as_raw_fd(), temp_name) {
                Ok(()) => true,
                Err(e) => e.raw_os_error() == Some(2),
            }
        }
        Ok(None) => true, // ENOENT only
        Err(_) => false,  // Non-ENOENT lstat error: fail closed (do not treat as absence)
        Ok(Some(_)) => false,
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum PromoteMode {
    FdLink,
    PathLink,
    RenameNoReplace,
}

/// Promotes the verified temporary file into `parent` without clobbering any existing entry.
///
/// Prefers fd-based promotion (`linkat(AT_FDCWD, "/proc/self/fd/<fd>", parent_fd, name, AT_SYMLINK_FOLLOW)`),
/// which binds directly to the verified open descriptor and eliminates pathname swap TOCTOU.
///
/// Residual limitation: on filesystems or SELinux policies that reject `/proc/self/fd/<fd>` linking
/// (`EPERM`, `ENOENT`, `EXDEV`, `EINVAL`, `ENOSYS`, or `EOPNOTSUPP`) — e.g., `vfat`/`exfat` USB mounts
/// or restricted Android `UID 2000` SELinux contexts — promotion falls back to pathname `linkat` and
/// then `renameat2(RENAME_NOREPLACE)`. Both fallback modes verify exact `(dev, ino)` (non-symlink
/// regular file) immediately before promotion and immediately check `(dev, ino)` of `final_name`
/// post-promotion. On such filesystems, pathname fallback carries a residual POSIX race window
/// between the stat check and the pathname syscall where an unverified entry may briefly or
/// persistently occupy `final_name`. On post-promotion mismatch, symlink, `ENOENT`, or metadata
/// error, rollback deliberately avoids unlinking `final_name` (to prevent deleting an unowned
/// concurrent replacement) and fails closed with `SaveError::PostPromotionVerificationFailed`.
/// True zero-TOCTOU promotion requires kernel/policy support for fd-based `linkat`.
#[allow(clippy::too_many_arguments)]
fn promote_temp_nonclobbering<FF, FL, FR, FLs>(
    parent: &File,
    temp_fd: i32,
    temp_name: &str,
    temp_dev: u64,
    temp_ino: u64,
    base: &str,
    fd_link_fn: FF,
    link_fn: FL,
    rename_noreplace_fn: FR,
    lstat_fn: &FLs,
) -> Result<(String, bool), SaveError>
where
    FF: Fn(i32, i32, &str) -> io::Result<()>,
    FL: Fn(i32, &str, &str) -> io::Result<()>,
    FR: Fn(i32, &str, &str) -> io::Result<()>,
    FLs: Fn(&File, &str) -> io::Result<Option<fs::Metadata>>,
{
    let parent_fd = parent.as_raw_fd();
    let mut mode = PromoteMode::FdLink;
    for idx in 0..=MAX_SUFFIX {
        let candidate = if idx == 0 {
            base.to_string()
        } else {
            format!("{}-{}", idx, base)
        };
        if mode == PromoteMode::FdLink {
            match fd_link_fn(temp_fd, parent_fd, &candidate) {
                Ok(()) => {
                    let _ = parent.sync_all();
                    let removed = unlink_temp_if_same_with_lstat(
                        parent,
                        temp_name,
                        Some((temp_dev, temp_ino)),
                        lstat_fn,
                    );
                    return Ok((candidate, removed));
                }
                Err(e) => {
                    let errno = e.raw_os_error().unwrap_or(0);
                    if errno == 17 {
                        if candidate_allows_suffix_retry(parent, &candidate, lstat_fn)? {
                            continue;
                        }
                        return Err(SaveError::Forbidden);
                    }
                    if is_fd_link_fallback_errno(errno) {
                        mode = PromoteMode::PathLink;
                    } else {
                        return Err(map_promote_err(errno));
                    }
                }
            }
        }
        if mode == PromoteMode::PathLink {
            verify_temp_entry_identity(parent, temp_name, temp_dev, temp_ino, lstat_fn)?;
            match link_fn(parent_fd, temp_name, &candidate) {
                Ok(()) => {
                    verify_published_entry_identity(parent, &candidate, temp_dev, temp_ino, lstat_fn)?;
                    let _ = parent.sync_all();
                    let removed = unlink_temp_if_same_with_lstat(
                        parent,
                        temp_name,
                        Some((temp_dev, temp_ino)),
                        lstat_fn,
                    );
                    return Ok((candidate, removed));
                }
                Err(e) => {
                    let errno = e.raw_os_error().unwrap_or(0);
                    if errno == 17 {
                        if candidate_allows_suffix_retry(parent, &candidate, lstat_fn)? {
                            continue;
                        }
                        return Err(SaveError::Forbidden);
                    }
                    if is_hard_link_unsupported_errno(errno) {
                        mode = PromoteMode::RenameNoReplace;
                    } else {
                        return Err(map_promote_err(errno));
                    }
                }
            }
        }
        // Fallback for filesystems without hard links (e.g., FAT32/exFAT): atomic RENAME_NOREPLACE.
        // If unsupported too, fail safely without overwriting any existing target.
        verify_temp_entry_identity(parent, temp_name, temp_dev, temp_ino, lstat_fn)?;
        match rename_noreplace_fn(parent_fd, temp_name, &candidate) {
            Ok(()) => {
                verify_published_entry_identity(parent, &candidate, temp_dev, temp_ino, lstat_fn)?;
                let _ = parent.sync_all();
                return Ok((candidate, true));
            }
            Err(e) => {
                let errno = e.raw_os_error().unwrap_or(0);
                if errno == 17 {
                    if candidate_allows_suffix_retry(parent, &candidate, lstat_fn)? {
                        continue;
                    }
                    return Err(SaveError::Forbidden);
                }
                return Err(map_promote_err(errno));
            }
        }
    }
    Err(SaveError::DestinationUnavailable)
}

fn lstat_at_path(parent: &File, name: &str) -> io::Result<Option<fs::Metadata>> {
    if name.is_empty() || name.contains('/') || name.contains('\0') {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid name"));
    }
    // Use /proc/self/fd/<fd>/<name> via symlink_metadata (AT_SYMLINK_NOFOLLOW) to stay anchored
    // to the pinned parent fd. Only ENOENT (2) denotes absence; all other errors propagate.
    let proc_path = format!("/proc/self/fd/{}/{}", parent.as_raw_fd(), name);
    match fs::symlink_metadata(proc_path) {
        Ok(m) => Ok(Some(m)),
        Err(e) if e.raw_os_error() == Some(2) => Ok(None),
        Err(e) => Err(e),
    }
}

struct CleanupGuard<'a> {
    parent: &'a File,
    name: String,
    identity: Option<(u64, u64)>,
    removed: bool,
}

impl Drop for CleanupGuard<'_> {
    fn drop(&mut self) {
        if self.removed {
            return;
        }
        // Only remove a non-symlink regular hidden temp file matching our verified (dev, ino);
        // if initial fstat failed (identity is None), intentionally leave the entry untouched.
        self.removed = unlink_temp_if_same(self.parent, &self.name, self.identity);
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
    save_stream_with_ops(
        reader,
        meta,
        fs,
        cancelled,
        max_duration,
        |f, buf| f.write_all(buf),
        |f| {
            f.flush()?;
            f.sync_all()
        },
        linkat_from_fd_checked,
        linkat_checked,
        renameat2_noreplace_checked,
        lstat_at_path,
    )
}

#[allow(clippy::too_many_arguments)]
fn save_stream_with_ops<R, FW, FS, FF, FL, FR, FLs>(
    reader: &mut R,
    meta: &SaveMeta,
    fs: &dyn DestinationFs,
    cancelled: &dyn Fn() -> bool,
    max_duration: Duration,
    write_fn: FW,
    sync_fn: FS,
    fd_link_fn: FF,
    link_fn: FL,
    rename_noreplace_fn: FR,
    lstat_fn: FLs,
) -> Result<Receipt, SaveError>
where
    R: Read,
    FW: Fn(&mut File, &[u8]) -> io::Result<()>,
    FS: Fn(&mut File) -> io::Result<()>,
    FF: Fn(i32, i32, &str) -> io::Result<()>,
    FL: Fn(i32, &str, &str) -> io::Result<()>,
    FR: Fn(i32, &str, &str) -> io::Result<()>,
    FLs: Fn(&File, &str) -> io::Result<Option<fs::Metadata>>,
{
    validate_basename(&meta.filename)?;
    if meta.content_length > MAX_SAVE_BYTES {
        return Err(SaveError::TooLarge);
    }

    let (parent, mount_id) = fs.open_parent(&meta.destination)?;
    let initial_avail = fs.available_bytes(&parent).map_err(|_| SaveError::Unavailable)?;
    check_reserve(initial_avail, meta.content_length)?;

    // Fast-fail if an existing entry at the base name is a symlink or non-regular file, or if
    // lstat fails with anything other than ENOENT. Authoritative non-clobber enforcement still
    // happens atomically during promotion.
    match lstat_fn(&parent, &meta.filename) {
        Ok(Some(m)) => {
            if m.file_type().is_symlink() || !m.file_type().is_file() {
                return Err(SaveError::Forbidden);
            }
        }
        Ok(None) => {}
        Err(_) => return Err(SaveError::DestinationUnavailable),
    }

    let (mut temp_file, mut guard) = allocate_temp_file_with_meta(&parent, |f| f.metadata())?;
    let Some((pinned_dev, pinned_ino)) = guard.identity else {
        return Err(SaveError::DestinationUnavailable);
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
        if let Err(e) = write_fn(&mut temp_file, &buf[..n]) {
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

    sync_fn(&mut temp_file).map_err(|e| {
        if e.raw_os_error() == Some(28) {
            SaveError::InsufficientStorage
        } else {
            SaveError::DestinationUnavailable
        }
    })?;

    let final_meta = temp_file
        .metadata()
        .map_err(|_| SaveError::DestinationUnavailable)?;
    if !final_meta.file_type().is_file()
        || final_meta.dev() != pinned_dev
        || final_meta.ino() != pinned_ino
        || final_meta.len() != meta.content_length
    {
        return Err(SaveError::DestinationUnavailable);
    }

    if !fs.verify_still_mounted(&meta.destination, mount_id.as_deref()) {
        return Err(SaveError::DestinationUnavailable);
    }

    let (final_name, temp_removed) = promote_temp_nonclobbering(
        &parent,
        temp_file.as_raw_fd(),
        &guard.name,
        pinned_dev,
        pinned_ino,
        &meta.filename,
        fd_link_fn,
        link_fn,
        rename_noreplace_fn,
        &lstat_fn,
    )?;
    guard.removed = temp_removed;
    Ok(Receipt {
        destination: meta.destination.id(),
        name: final_name,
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
    fn test_strict_usb_uuid_validation() {
        for ok in [
            "ABCD-1234",
            "0a1b-2c3d",
            "DEAD-BEEF",
            "12345678-9abc-def0-1234-56789abcdef0",
            "550E8400-E29B-41D4-A716-446655440000",
        ] {
            assert!(is_valid_usb_uuid(ok), "expected valid UUID: {}", ok);
        }
        for bad in [
            "",
            "emulated",
            "self",
            "abcd-efgh",
            "my-usb-1",
            "ABCD1234",
            "ABCD-123",
            "ABCD-12345",
            "SDCARD-99",
            "RO-USB-11",
            "12345678-9abc-def0-1234-56789abcdef",
            "12345678_9abc_def0_1234_56789abcdef0",
            "12345678-9abc-def0-1234-56789abcdefg",
            "../ABCD-1234",
            "ABCD-1234\n",
        ] {
            assert!(!is_valid_usb_uuid(bad), "expected invalid UUID: {}", bad);
        }
    }

    #[test]
    fn test_mounted_usb_cross_checks_and_primary_mount() {
        let mountinfo = concat!(
            "50 1 0:20 / /storage rw,nosuid,nodev - tmpfs tmpfs rw\n",
            "100 50 0:30 / /storage/emulated rw,nosuid,nodev - fuse /dev/fuse rw\n",
            "101 50 8:1 / /storage/ABCD-1234 rw,nosuid,nodev - vfat /dev/block/sda1 rw\n",
            "102 50 8:2 / /storage/CAFE-0099 rw,nosuid,nodev - vfat /dev/block/mmcblk0p1 rw\n",
            "103 50 8:3 / /storage/FEED-0011 ro,nosuid,nodev - vfat /dev/block/sdb1 ro\n",
            "104 50 8:4 / /storage/BEEF-1234 rw,nosuid,nodev - vfat /dev/block/sdc1 rw\n",
            "105 104 8:5 / /storage/BEEF-1234/Rox rw - tmpfs tmpfs rw\n",
            "106 100 0:31 / /storage/emulated/0/Android/obb rw - fuse /dev/fuse rw\n",
        );
        let sm = concat!(
            "public:8,1 mounted ABCD-1234\n",
            "public:8,2 mounted CAFE-0099\n",
            "public:8,3 mounted FEED-0011\n",
            "public:8,4 mounted BEEF-1234\n",
        );
        let dump = concat!(
            "DiskInfo{disk:8,0: flags=USB}\n",
            "DiskInfo{disk:8,16: flags=SD}\n",
            "DiskInfo{disk:8,32: flags=USB}\n",
            "DiskInfo{disk:8,48: flags=USB}\n",
            "VolumeInfo{public:8,1: type=PUBLIC diskId=disk:8,0 fsUuid=ABCD-1234 path=/storage/ABCD-1234 state=MOUNTED}\n",
            "VolumeInfo{public:8,2: type=PUBLIC diskId=disk:8,16 fsUuid=CAFE-0099 path=/storage/CAFE-0099 state=MOUNTED}\n",
            "VolumeInfo{public:8,3: type=PUBLIC diskId=disk:8,32 fsUuid=FEED-0011 path=/storage/FEED-0011 state=MOUNTED}\n",
            "VolumeInfo{public:8,4: type=PUBLIC diskId=disk:8,48 fsUuid=BEEF-1234 path=/storage/BEEF-1234 state=MOUNTED}\n",
        );
        let vols = mounted_usb(mountinfo, sm, dump);
        assert_eq!(vols.len(), 1);
        assert_eq!(vols[0].uuid, "ABCD-1234");
        assert!(check_primary_mount(mountinfo, &Destination::Download));
        assert!(check_primary_mount(mountinfo, &Destination::Pictures));
        assert_eq!(parse_destination("usb:ABCD-1234", &vols), Ok(Destination::Usb("ABCD-1234".into())));
        assert_eq!(parse_destination("usb:CAFE-0099", &vols), Err(SaveError::DestinationUnavailable));
        assert_eq!(parse_destination("usb:abcd-1234", &vols), Err(SaveError::DestinationUnavailable));
        assert_eq!(parse_destination("usb:my-usb-1", &vols), Err(SaveError::InvalidRequest));
    }

    #[test]
    fn test_primary_mount_ignores_sibling_nested_mounts_under_storage() {
        let mountinfo = concat!(
            "50 1 0:20 / /storage rw,nosuid,nodev - tmpfs tmpfs rw\n",
            "100 50 0:30 / /storage/emulated rw,nosuid,nodev - fuse /dev/fuse rw\n",
            "101 50 8:1 / /storage/ABCD-1234 rw,nosuid,nodev - vfat /dev/block/sda1 rw\n",
            "102 101 8:2 / /storage/ABCD-1234/sub rw - tmpfs tmpfs rw\n",
            "103 100 0:31 / /storage/emulated/0/Android/obb rw - fuse /dev/fuse rw\n",
            "104 100 0:32 / /storage/emulated/0/Pictures/Rox rw - tmpfs tmpfs rw\n",
        );
        // Download is unaffected by /storage ancestor, sibling /storage/ABCD-1234/sub, Android/obb, or Pictures/Rox.
        assert!(check_primary_mount(mountinfo, &Destination::Download));
        // Pictures is directly overlaid and must still be rejected.
        assert!(!check_primary_mount(mountinfo, &Destination::Pictures));

        let overlaid_dl_parent = concat!(
            "50 1 0:20 / /storage rw,nosuid,nodev - tmpfs tmpfs rw\n",
            "100 50 0:30 / /storage/emulated rw,nosuid,nodev - fuse /dev/fuse rw\n",
            "101 100 0:31 / /storage/emulated/0/Download rw - tmpfs tmpfs rw\n",
        );
        assert!(!check_primary_mount(overlaid_dl_parent, &Destination::Download));
        assert!(check_primary_mount(overlaid_dl_parent, &Destination::Pictures));

        let overlaid_dl_sub = concat!(
            "50 1 0:20 / /storage rw,nosuid,nodev - tmpfs tmpfs rw\n",
            "100 50 0:30 / /storage/emulated rw,nosuid,nodev - fuse /dev/fuse rw\n",
            "101 100 0:31 / /storage/emulated/0/Download/Rox/sub rw - tmpfs tmpfs rw\n",
        );
        assert!(!check_primary_mount(overlaid_dl_sub, &Destination::Download));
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

        // Confirm no hidden temp files were left behind by any failure path.
        let leftover_tmps: Vec<String> = fs::read_dir(root.join("Download/Rox"))
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .filter(|n| n.starts_with(".rox-tmp-"))
            .collect();
        assert!(leftover_tmps.is_empty(), "leftover temp files: {:?}", leftover_tmps);

        let _ = fs::remove_dir_all(&root);
        let _ = fs::remove_dir_all(&root2);
    }

    #[test]
    fn test_atomic_temp_write_sync_errors_and_link_fallback() {
        let root = temp_root();
        let fs_ok = TempFs {
            dir: root.clone(),
            avail: MIN_FREE_RESERVE + 1024 * 1024,
            mounted: true,
        };
        let dl_dir = root.join("Download/Rox");
        let no_tmps = || {
            let tmps: Vec<String> = fs::read_dir(&dl_dir)
                .unwrap()
                .filter_map(|e| e.ok())
                .map(|e| e.file_name().to_string_lossy().into_owned())
                .filter(|n| n.starts_with(".rox-tmp-"))
                .collect();
            assert!(tmps.is_empty(), "leftover temp files: {:?}", tmps);
        };
        let never = || false;

        // Write failure leaves no final file and no hidden temp file.
        let werr = save_stream_with_ops(
            &mut Cursor::new(b"hello".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "writefail.bin".into(),
                content_length: 5,
            },
            &fs_ok,
            &never,
            MAX_TRANSFER_DURATION,
            |_f, _buf| Err(io::Error::from_raw_os_error(5)),
            |f| {
                f.flush()?;
                f.sync_all()
            },
            linkat_from_fd_checked,
            linkat_checked,
            renameat2_noreplace_checked,
            lstat_at_path,
        );
        assert_eq!(werr, Err(SaveError::DestinationUnavailable));
        assert!(!dl_dir.join("writefail.bin").exists());
        no_tmps();

        // Sync failure leaves no final file and no hidden temp file.
        let serr = save_stream_with_ops(
            &mut Cursor::new(b"hello".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "syncfail.bin".into(),
                content_length: 5,
            },
            &fs_ok,
            &never,
            MAX_TRANSFER_DURATION,
            |f, buf| f.write_all(buf),
            |_f| Err(io::Error::from_raw_os_error(28)),
            linkat_from_fd_checked,
            linkat_checked,
            renameat2_noreplace_checked,
            lstat_at_path,
        );
        assert_eq!(serr, Err(SaveError::InsufficientStorage));
        assert!(!dl_dir.join("syncfail.bin").exists());
        no_tmps();

        // Hard-link unsupported (e.g. FAT32/exFAT EPERM) falls back to atomic RENAME_NOREPLACE
        // without clobbering existing targets.
        let r1 = save_stream_with_ops(
            &mut Cursor::new(b"first".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "usb.bin".into(),
                content_length: 5,
            },
            &fs_ok,
            &never,
            MAX_TRANSFER_DURATION,
            |f, buf| f.write_all(buf),
            |f| {
                f.flush()?;
                f.sync_all()
            },
            |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(1)), // EPERM
            |_fd, _old, _new| Err(io::Error::from_raw_os_error(1)), // EPERM
            renameat2_noreplace_checked,
            lstat_at_path,
        )
        .unwrap();
        let r2 = save_stream_with_ops(
            &mut Cursor::new(b"second".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "usb.bin".into(),
                content_length: 6,
            },
            &fs_ok,
            &never,
            MAX_TRANSFER_DURATION,
            |f, buf| f.write_all(buf),
            |f| {
                f.flush()?;
                f.sync_all()
            },
            |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(95)), // EOPNOTSUPP
            |_fd, _old, _new| Err(io::Error::from_raw_os_error(95)), // EOPNOTSUPP
            renameat2_noreplace_checked,
            lstat_at_path,
        )
        .unwrap();
        assert_eq!(r1.name, "usb.bin");
        assert_eq!(r2.name, "1-usb.bin");
        assert_eq!(fs::read(dl_dir.join("usb.bin")).unwrap(), b"first");
        assert_eq!(fs::read(dl_dir.join("1-usb.bin")).unwrap(), b"second");
        no_tmps();

        // Both hard_link and RENAME_NOREPLACE unsupported -> fail safely without overwriting.
        let both_unsupported = save_stream_with_ops(
            &mut Cursor::new(b"overwrite".to_vec()),
            &SaveMeta {
                destination: Destination::Download,
                filename: "usb.bin".into(),
                content_length: 9,
            },
            &fs_ok,
            &never,
            MAX_TRANSFER_DURATION,
            |f, buf| f.write_all(buf),
            |f| {
                f.flush()?;
                f.sync_all()
            },
            |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(95)),
            |_fd, _old, _new| Err(io::Error::from_raw_os_error(95)),
            |_fd, _old, _new| Err(io::Error::from_raw_os_error(95)),
            lstat_at_path,
        );
        assert_eq!(both_unsupported, Err(SaveError::DestinationUnavailable));
        assert_eq!(fs::read(dl_dir.join("usb.bin")).unwrap(), b"first");
        no_tmps();

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn test_temp_pathname_swap_cannot_publish_unverified_file_or_symlink() {
        let root = temp_root();
        let parent = open_anchored(&root, &["Download", "Rox"], 0).unwrap();
        let dl_dir = root.join("Download/Rox");

        // (A1) Swap replacing temp_name while fd is open (nlink drops to 0): kernel rejects
        // /proc/self/fd linkat with ENOENT, fallback pre-check catches swapped (dev, ino),
        // returns Forbidden, and leaves attacker's entry untouched without publishing safe.bin.
        let (mut verified_a1, mut guard_a1) =
            allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
        verified_a1.write_all(b"verified-data-1").unwrap();
        verified_a1.sync_all().unwrap();
        let (dev_a1, ino_a1) = guard_a1.identity.unwrap();
        let tmp_path_a1 = dl_dir.join(&guard_a1.name);
        let evil_a1 = dl_dir.join("evil-a1.bin");
        fs::write(&evil_a1, b"attacker-data-1").unwrap();
        fs::rename(&evil_a1, &tmp_path_a1).unwrap();

        let res_a1 = promote_temp_nonclobbering(
            &parent,
            verified_a1.as_raw_fd(),
            &guard_a1.name,
            dev_a1,
            ino_a1,
            "safe-a1.bin",
            linkat_from_fd_checked,
            linkat_checked,
            renameat2_noreplace_checked,
            &lstat_at_path,
        );
        assert_eq!(res_a1, Err(SaveError::Forbidden));
        assert!(fs::symlink_metadata(dl_dir.join("safe-a1.bin")).is_err());
        assert_eq!(fs::read(&tmp_path_a1).unwrap(), b"attacker-data-1");
        guard_a1.removed = true;
        drop(guard_a1);
        let _ = fs::remove_file(&tmp_path_a1);

        // (A2) True fd-based promotion while verified inode still has nlink >= 1: even if temp_name
        // is swapped to attacker data before promotion, linkat(/proc/self/fd/<fd>) publishes the
        // verified inode and leaves attacker's swapped entry at temp_name untouched.
        let (mut verified_a2, mut guard_a2) =
            allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
        verified_a2.write_all(b"verified-data-2").unwrap();
        verified_a2.sync_all().unwrap();
        let (dev_a2, ino_a2) = guard_a2.identity.unwrap();
        let tmp_path_a2 = dl_dir.join(&guard_a2.name);
        let pin_a2 = dl_dir.join("pin-a2.bin");
        fs::hard_link(&tmp_path_a2, &pin_a2).unwrap();
        let evil_a2 = dl_dir.join("evil-a2.bin");
        fs::write(&evil_a2, b"attacker-data-2").unwrap();
        fs::rename(&evil_a2, &tmp_path_a2).unwrap();

        let (name_a2, removed_a2) = promote_temp_nonclobbering(
            &parent,
            verified_a2.as_raw_fd(),
            &guard_a2.name,
            dev_a2,
            ino_a2,
            "safe-a2.bin",
            linkat_from_fd_checked,
            linkat_checked,
            renameat2_noreplace_checked,
            &lstat_at_path,
        )
        .unwrap();
        guard_a2.removed = removed_a2;
        assert_eq!(name_a2, "safe-a2.bin");
        assert!(!removed_a2); // Must not unlink attacker's swapped entry at temp_name
        assert_eq!(fs::read(dl_dir.join("safe-a2.bin")).unwrap(), b"verified-data-2");
        assert_eq!(fs::read(&tmp_path_a2).unwrap(), b"attacker-data-2");
        let _ = fs::remove_file(&pin_a2);
        let _ = fs::remove_file(&tmp_path_a2);

        // (B) When /proc/self/fd linkat falls back (EPERM), a pre-promotion swap to an unverified
        // file or symlink is caught by exact (dev, ino) check and never passed to link/rename.
        for swap_symlink in [false, true] {
            let (mut verified_b, guard_b) =
                allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
            verified_b.write_all(b"good").unwrap();
            verified_b.sync_all().unwrap();
            let (dev_b, ino_b) = guard_b.identity.unwrap();
            let tmp_path_b = dl_dir.join(&guard_b.name);
            fs::remove_file(&tmp_path_b).unwrap();
            if swap_symlink {
                symlink("/etc/hosts", &tmp_path_b).unwrap();
            } else {
                fs::write(&tmp_path_b, b"evil").unwrap();
            }
            let target_name = if swap_symlink { "swapped-sym.bin" } else { "swapped-file.bin" };
            let called_fallback = std::cell::Cell::new(false);
            let res = promote_temp_nonclobbering(
                &parent,
                verified_b.as_raw_fd(),
                &guard_b.name,
                dev_b,
                ino_b,
                target_name,
                |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(1)), // EPERM -> fallback
                |_fd, _old, _new| {
                    called_fallback.set(true);
                    Ok(())
                },
                |_fd, _old, _new| {
                    called_fallback.set(true);
                    Ok(())
                },
                &lstat_at_path,
            );
            assert_eq!(res, Err(SaveError::Forbidden));
            assert!(!called_fallback.get());
            assert!(fs::symlink_metadata(dl_dir.join(target_name)).is_err());
            drop(guard_b);
            let _ = fs::remove_file(&tmp_path_b);
        }

        // (C) Simulated TOCTOU swap *inside* fallback renameat2 (between pre-check and rename)
        // is caught by post-promotion (dev, ino) verification, fails closed with an explicit error,
        // and deliberately does NOT unlink `final_name` (avoids unowned deletion).
        for swap_symlink in [false, true] {
            let (mut verified_c, guard_c) =
                allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
            verified_c.write_all(b"good-c").unwrap();
            verified_c.sync_all().unwrap();
            let (dev_c, ino_c) = guard_c.identity.unwrap();
            let target_name = if swap_symlink { "race-sym.bin" } else { "race-file.bin" };
            let target_path = dl_dir.join(target_name);
            let dl_clone = dl_dir.clone();
            let res = promote_temp_nonclobbering(
                &parent,
                verified_c.as_raw_fd(),
                &guard_c.name,
                dev_c,
                ino_c,
                target_name,
                |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(1)), // EPERM
                |_fd, _old, _new| Err(io::Error::from_raw_os_error(95)), // EOPNOTSUPP -> rename
                |pfd, old, new| {
                    // Inject swap after pre-check right before pathname rename publishes `new`.
                    let old_path = dl_clone.join(old);
                    let _ = fs::remove_file(&old_path);
                    if swap_symlink {
                        symlink("/etc/hosts", &old_path)?;
                    } else {
                        fs::write(&old_path, b"evil-race")?;
                    }
                    renameat2_noreplace_checked(pfd, old, new)
                },
                &lstat_at_path,
            );
            assert_eq!(res, Err(SaveError::PostPromotionVerificationFailed));
            let err = res.unwrap_err();
            assert_eq!(err.status_and_code(), (409, "post_promotion_verification_failed"));
            assert!(err.to_string().contains("post-promotion verification failed"));
            assert!(err.to_string().contains("intentionally left untouched"));
            let meta = fs::symlink_metadata(&target_path).unwrap();
            if swap_symlink {
                assert!(meta.file_type().is_symlink());
            } else {
                assert!(meta.file_type().is_file());
                assert_eq!(fs::read(&target_path).unwrap(), b"evil-race");
            }
            drop(guard_c);
            let _ = fs::remove_file(&target_path);
        }

        // (D) Pathname `linkat` hard-link fallback race: injected swap between pre-check and
        // `linkat` fails closed with PostPromotionVerificationFailed and leaves `final_name`
        // (and the swapped temp entry) untouched without destructive unlink.
        for swap_symlink in [false, true] {
            let (mut verified_d, guard_d) =
                allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
            verified_d.write_all(b"good-d").unwrap();
            verified_d.sync_all().unwrap();
            let (dev_d, ino_d) = guard_d.identity.unwrap();
            let target_name = if swap_symlink {
                "link-race-sym.bin"
            } else {
                "link-race-file.bin"
            };
            let target_path = dl_dir.join(target_name);
            let tmp_path_d = dl_dir.join(&guard_d.name);
            let dl_clone = dl_dir.clone();
            let swapped_id = std::cell::Cell::new((0u64, 0u64));
            let res = promote_temp_nonclobbering(
                &parent,
                verified_d.as_raw_fd(),
                &guard_d.name,
                dev_d,
                ino_d,
                target_name,
                |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(1)), // EPERM -> PathLink
                |pfd, old, new| {
                    // Inject swap after pre-check right before pathname linkat executes.
                    let old_path = dl_clone.join(old);
                    let _ = fs::remove_file(&old_path);
                    if swap_symlink {
                        symlink("/etc/hosts", &old_path)?;
                    } else {
                        fs::write(&old_path, b"unrelated-link-race")?;
                    }
                    let sm = fs::symlink_metadata(&old_path)?;
                    swapped_id.set((sm.dev(), sm.ino()));
                    linkat_checked(pfd, old, new)
                },
                |_fd, _old, _new| panic!("must not fall through to renameat2 on linkat Ok"),
                &lstat_at_path,
            );
            assert_eq!(res, Err(SaveError::PostPromotionVerificationFailed));
            let err = res.unwrap_err();
            assert_eq!(err.status_and_code(), (409, "post_promotion_verification_failed"));
            assert!(err.to_string().contains("intentionally left untouched"));
            let meta = fs::symlink_metadata(&target_path).unwrap();
            assert_eq!((meta.dev(), meta.ino()), swapped_id.get());
            if swap_symlink {
                assert!(meta.file_type().is_symlink());
            } else {
                assert!(meta.file_type().is_file());
                assert_eq!(fs::read(&target_path).unwrap(), b"unrelated-link-race");
            }
            drop(guard_d);
            // CleanupGuard must also leave the swapped temp entry untouched.
            let tmp_after = fs::symlink_metadata(&tmp_path_d).unwrap();
            assert_eq!((tmp_after.dev(), tmp_after.ino()), swapped_id.get());
            let _ = fs::remove_file(&tmp_path_d);
            let _ = fs::remove_file(&target_path);
        }

        // (E) Concurrent destination replacement during post-promotion verification on BOTH
        // pathname fallback modes (`linkat` and `renameat2`): replacement file at `final_name`
        // keeps exact content and inode, and an explicit PostPromotionVerificationFailed error
        // is returned.
        for use_rename in [false, true] {
            let (mut verified_e, guard_e) =
                allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
            verified_e.write_all(b"good-e").unwrap();
            verified_e.sync_all().unwrap();
            let (dev_e, ino_e) = guard_e.identity.unwrap();
            let target_name = if use_rename {
                "post-replace-rename.bin"
            } else {
                "post-replace-link.bin"
            };
            let target_path = dl_dir.join(target_name);
            let staging_path = dl_dir.join(if use_rename {
                "concurrent-stage-rename.bin"
            } else {
                "concurrent-stage-link.bin"
            });
            let promoted = std::cell::Cell::new(false);
            let injected = std::cell::Cell::new(false);
            let rep_id = std::cell::Cell::new((0u64, 0u64));
            let res = promote_temp_nonclobbering(
                &parent,
                verified_e.as_raw_fd(),
                &guard_e.name,
                dev_e,
                ino_e,
                target_name,
                |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(1)), // EPERM -> fallback
                |pfd, old, new| {
                    if use_rename {
                        Err(io::Error::from_raw_os_error(95)) // EOPNOTSUPP -> RenameNoReplace
                    } else {
                        linkat_checked(pfd, old, new)?;
                        promoted.set(true);
                        Ok(())
                    }
                },
                |pfd, old, new| {
                    assert!(use_rename);
                    renameat2_noreplace_checked(pfd, old, new)?;
                    promoted.set(true);
                    Ok(())
                },
                &|p, name| {
                    if promoted.get() && name == target_name && !injected.replace(true) {
                        fs::write(&staging_path, b"concurrent-replacement-data")?;
                        let sm = fs::symlink_metadata(&staging_path)?;
                        rep_id.set((sm.dev(), sm.ino()));
                        fs::rename(&staging_path, &target_path)?;
                    }
                    lstat_at_path(p, name)
                },
            );
            assert!(promoted.get());
            assert!(injected.get());
            assert_eq!(res, Err(SaveError::PostPromotionVerificationFailed));
            let err = res.unwrap_err();
            assert_eq!(err.status_and_code(), (409, "post_promotion_verification_failed"));
            assert!(err.to_string().contains("post-promotion verification failed"));
            assert!(err.to_string().contains("intentionally left untouched"));
            let after = fs::symlink_metadata(&target_path).unwrap();
            assert!(after.file_type().is_file() && !after.file_type().is_symlink());
            assert_eq!((after.dev(), after.ino()), rep_id.get());
            assert_eq!(fs::read(&target_path).unwrap(), b"concurrent-replacement-data");
            drop(guard_e);
            let _ = fs::remove_file(&target_path);
        }

        // Also verify ENOENT and metadata error during post-promotion verification fail closed
        // with PostPromotionVerificationFailed without unlinking `final_name`.
        for mode in ["enoent", "eio"] {
            let (mut verified_f, guard_f) =
                allocate_temp_file_with_meta(&parent, |f| f.metadata()).unwrap();
            verified_f.write_all(b"good-f").unwrap();
            verified_f.sync_all().unwrap();
            let (dev_f, ino_f) = guard_f.identity.unwrap();
            let target_name = format!("post-{}.bin", mode);
            let target_path = dl_dir.join(&target_name);
            let promoted = std::cell::Cell::new(false);
            let res = promote_temp_nonclobbering(
                &parent,
                verified_f.as_raw_fd(),
                &guard_f.name,
                dev_f,
                ino_f,
                &target_name,
                |_tfd, _pfd, _new| Err(io::Error::from_raw_os_error(1)),
                |pfd, old, new| {
                    linkat_checked(pfd, old, new)?;
                    promoted.set(true);
                    Ok(())
                },
                |_fd, _old, _new| panic!("unexpected renameat2"),
                &|p, name| {
                    if promoted.get() && name == target_name {
                        return if mode == "enoent" {
                            Ok(None)
                        } else {
                            Err(io::Error::from_raw_os_error(5))
                        };
                    }
                    lstat_at_path(p, name)
                },
            );
            assert!(promoted.get());
            assert_eq!(res, Err(SaveError::PostPromotionVerificationFailed));
            // `final_name` was intentionally NOT unlinked.
            let after = fs::symlink_metadata(&target_path).unwrap();
            assert_eq!((after.dev(), after.ino()), (dev_f, ino_f));
            drop(guard_f);
            let _ = fs::remove_file(&target_path);
        }

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn test_cleanup_guard_armed_before_metadata_and_lstat_non_enoent_fails_closed() {
        let root = temp_root();
        let parent = open_anchored(&root, &["Download", "Rox"], 0).unwrap();
        let dl_dir = root.join("Download/Rox");
        let no_tmps = || {
            let tmps: Vec<String> = fs::read_dir(&dl_dir)
                .unwrap()
                .filter_map(|e| e.ok())
                .map(|e| e.file_name().to_string_lossy().into_owned())
                .filter(|n| n.starts_with(".rox-tmp-"))
                .collect();
            assert!(tmps.is_empty(), "leaked temp files: {:?}", tmps);
        };

        // (a) Early metadata failure with concurrent replacement of `.rox-tmp-*`: CleanupGuard
        // has `identity: None` so it intentionally does NOT unlink the temp pathname, leaving the
        // replacement regular file (content and inode) untouched while returning the metadata error.
        let replaced_tmp = std::cell::RefCell::new(None::<(PathBuf, u64, u64)>);
        let err = allocate_temp_file_with_meta(&parent, |_f| {
            let tmps: Vec<PathBuf> = fs::read_dir(&dl_dir)
                .unwrap()
                .filter_map(|e| e.ok())
                .map(|e| e.path())
                .filter(|p| {
                    p.file_name()
                        .and_then(|n| n.to_str())
                        .map(|n| n.starts_with(".rox-tmp-"))
                        .unwrap_or(false)
                })
                .collect();
            assert_eq!(tmps.len(), 1);
            let tmp_path = tmps[0].clone();
            let rep_stage = dl_dir.join("tmp-replacement-stage.bin");
            fs::write(&rep_stage, b"concurrent-tmp-replacement").unwrap();
            let rep_meta = fs::symlink_metadata(&rep_stage).unwrap();
            fs::rename(&rep_stage, &tmp_path).unwrap();
            *replaced_tmp.borrow_mut() = Some((tmp_path, rep_meta.dev(), rep_meta.ino()));
            Err(io::Error::from_raw_os_error(5)) // EIO
        });
        assert!(matches!(err, Err(SaveError::DestinationUnavailable)));
        let (rep_path, rep_dev, rep_ino) = replaced_tmp.into_inner().unwrap();
        let after_rep = fs::symlink_metadata(&rep_path).unwrap();
        assert!(after_rep.file_type().is_file() && !after_rep.file_type().is_symlink());
        assert_eq!((after_rep.dev(), after_rep.ino()), (rep_dev, rep_ino));
        assert_eq!(fs::read(&rep_path).unwrap(), b"concurrent-tmp-replacement");
        fs::remove_file(&rep_path).unwrap();
        no_tmps();

        // Direct guard check: `expected_identity == None` refuses to unlink even an existing file.
        let unowned = dl_dir.join(".rox-tmp-unowned");
        fs::write(&unowned, b"unowned-data").unwrap();
        assert!(!unlink_temp_if_same_with_lstat(
            &parent,
            ".rox-tmp-unowned",
            None,
            &lstat_at_path,
        ));
        assert_eq!(fs::read(&unowned).unwrap(), b"unowned-data");
        fs::remove_file(&unowned).unwrap();
        no_tmps();

        // (b) Non-ENOENT lstat errors (EACCES, EIO, ENAMETOOLONG) fail closed instead of looking absent.
        let fs_ok = TempFs {
            dir: root.clone(),
            avail: MIN_FREE_RESERVE + 1024 * 1024,
            mounted: true,
        };
        let never = || false;
        for errno in [13, 5, 36] {
            // Pre-check rejects non-ENOENT lstat error.
            let pre = save_stream_with_ops(
                &mut Cursor::new(b"abc".to_vec()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: "statfail.bin".into(),
                    content_length: 3,
                },
                &fs_ok,
                &never,
                MAX_TRANSFER_DURATION,
                |f, buf| f.write_all(buf),
                |f| {
                    f.flush()?;
                    f.sync_all()
                },
                linkat_from_fd_checked,
                linkat_checked,
                renameat2_noreplace_checked,
                |_p, _n| Err(io::Error::from_raw_os_error(errno)),
            );
            assert_eq!(pre, Err(SaveError::DestinationUnavailable));
            no_tmps();

            // EEXIST suffix check fails closed on non-ENOENT lstat error and cleans up temp file.
            let target = format!("exists-{}.bin", errno);
            fs::write(dl_dir.join(&target), b"orig").unwrap();
            let hit = std::cell::Cell::new(false);
            let suffix_err = save_stream_with_ops(
                &mut Cursor::new(b"new".to_vec()),
                &SaveMeta {
                    destination: Destination::Download,
                    filename: target.clone(),
                    content_length: 3,
                },
                &fs_ok,
                &never,
                MAX_TRANSFER_DURATION,
                |f, buf| f.write_all(buf),
                |f| {
                    f.flush()?;
                    f.sync_all()
                },
                linkat_from_fd_checked,
                linkat_checked,
                renameat2_noreplace_checked,
                |p, name| {
                    if name == target {
                        // First call (pre-check) returns regular file; second call (after EEXIST) errors.
                        if hit.replace(true) {
                            return Err(io::Error::from_raw_os_error(errno));
                        }
                    }
                    lstat_at_path(p, name)
                },
            );
            assert!(hit.get());
            assert_eq!(suffix_err, Err(SaveError::DestinationUnavailable));
            no_tmps();

            // unlink_temp_if_same_with_lstat does not report removed=true on non-ENOENT errors.
            assert!(!unlink_temp_if_same_with_lstat(
                &parent,
                ".rox-tmp-fake",
                Some((1, 2)),
                &|_p, _n| Err(io::Error::from_raw_os_error(errno)),
            ));
        }

        // Only real ENOENT (2) maps to Ok(None).
        assert!(lstat_at_path(&parent, "definitely-missing-entry").unwrap().is_none());

        let _ = fs::remove_dir_all(&root);
    }
}
