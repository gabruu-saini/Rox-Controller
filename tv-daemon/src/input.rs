use std::collections::{HashMap, HashSet};
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::Path;
use std::process::Command;

const KEYS: &[(&str, &str)] = &[
    ("up", "DPAD_UP"),
    ("down", "DPAD_DOWN"),
    ("left", "DPAD_LEFT"),
    ("right", "DPAD_RIGHT"),
    ("ok", "DPAD_CENTER"),
    ("back", "BACK"),
    ("home", "HOME"),
    ("menu", "MENU"),
    ("playpause", "MEDIA_PLAY_PAUSE"),
    ("next", "MEDIA_NEXT"),
    ("prev", "MEDIA_PREVIOUS"),
    ("stop", "MEDIA_STOP"),
    ("rewind", "MEDIA_REWIND"),
    ("forward", "MEDIA_FAST_FORWARD"),
    ("volup", "VOLUME_UP"),
    ("voldown", "VOLUME_DOWN"),
    ("mute", "VOLUME_MUTE"),
    ("backspace", "DEL"),
    ("enter", "ENTER"),
    ("0", "0"),
    ("1", "1"),
    ("2", "2"),
    ("3", "3"),
    ("4", "4"),
    ("5", "5"),
    ("6", "6"),
    ("7", "7"),
    ("8", "8"),
    ("9", "9"),
    ("chup", "CHANNEL_UP"),
    ("chdown", "CHANNEL_DOWN"),
    ("power", "POWER"),
];

const PLAIN: &[u8] = b"1234567890-=qwertyuiop[]asdfghjkl;'`\\zxcvbnm,./ ";
const SHIFTED: &[u8] = b"!@#$%^&*()_+QWERTYUIOP{}ASDFGHJKL:\"~|ZXCVBNM<>? ";
const SYMBOL_CHARS: &[u8] = b"-=[];'`\\,./ ";
const SYMBOLS: &[&str] = &[
    "MINUS",
    "EQUALS",
    "LEFT_BRACKET",
    "RIGHT_BRACKET",
    "SEMICOLON",
    "APOSTROPHE",
    "GRAVE",
    "BACKSLASH",
    "COMMA",
    "PERIOD",
    "SLASH",
    "SPACE",
];

const MODIFIERS: &[u16] = &[29, 42, 54, 56, 58, 97, 100, 125, 126];

#[cfg(target_pointer_width = "32")]
pub const INPUT_EVENT_SIZE: usize = 16;
#[cfg(target_pointer_width = "64")]
pub const INPUT_EVENT_SIZE: usize = 24;

pub struct InputEngine {
    mock: bool,
    device_path: String,
    layout_file: String,
    codes: HashMap<String, u16>,
    input_file: Option<File>,
    uhid_file: Option<File>,
    pub last_error: Option<String>,
}

impl InputEngine {
    pub fn new(mock: bool) -> Self {
        let mut eng = Self {
            mock,
            device_path: String::new(),
            layout_file: String::new(),
            codes: HashMap::new(),
            input_file: None,
            uhid_file: None,
            last_error: None,
        };
        if mock {
            eng.device_path = "/dev/null (mock)".to_string();
            eng.layout_file = "mock.kl".to_string();
            for &(k, android) in KEYS {
                eng.codes.insert(android.to_string(), (k.bytes().next().unwrap_or(1) as u16) + 100);
            }
            return eng;
        }
        eng.init_device();
        eng
    }

    fn init_device(&mut self) {
        let (node, kl_from_dump) = find_remote_and_layout();
        self.device_path = node;
        self.load_layout(kl_from_dump);
        self.open_input();
    }

    fn open_input(&mut self) {
        if self.mock {
            return;
        }
        match OpenOptions::new().write(true).open(&self.device_path) {
            Ok(f) => {
                self.input_file = Some(f);
                self.last_error = None;
            }
            Err(e) => {
                self.input_file = None;
                self.last_error = Some(format!("open {}: {}", self.device_path, e));
            }
        }
    }

    pub fn is_ready(&self) -> bool {
        self.mock || self.input_file.is_some()
    }

    pub fn mouse_ready(&self) -> bool {
        self.mock || self.uhid_file.is_some()
    }

    pub fn describe(&self) -> String {
        let get = |k: &str| -> String {
            KEYS.iter()
                .find(|(n, _)| *n == k)
                .and_then(|(_, a)| self.codes.get(*a))
                .map(|v| v.to_string())
                .unwrap_or_else(|| "null".to_string())
        };
        format!(
            "{} {} up={} ok={} back={} home={} playpause={} enter={} power={}",
            self.device_path,
            self.layout_file,
            get("up"),
            get("ok"),
            get("back"),
            get("home"),
            get("playpause"),
            get("enter"),
            get("power")
        )
    }

    pub fn press(&mut self, name: &str, count: usize) -> Result<(), String> {
        let android = KEYS
            .iter()
            .find(|(k, _)| *k == name)
            .map(|(_, a)| *a)
            .ok_or_else(|| format!("unknown key {}", name))?;
        let n = count.clamp(1, 20);
        if self.mock {
            return Ok(());
        }
        if let Some(&code) = self.codes.get(android) {
            let mut buf = Vec::with_capacity(n * 4 * INPUT_EVENT_SIZE);
            for _ in 0..n {
                push_tap(&mut buf, code);
            }
            self.write_events(&buf)
        } else {
            let mut cmd = Command::new("input");
            cmd.arg("keyevent");
            for _ in 0..n {
                cmd.arg(format!("KEYCODE_{}", android));
            }
            let _ = cmd.spawn().map_err(|e| format!("input keyevent: {}", e))?;
            Ok(())
        }
    }

    pub fn type_text(&mut self, raw: &str) -> Result<(), String> {
        let clean: Vec<u8> = raw.bytes().filter(|b| (0x20..=0x7e).contains(b)).collect();
        if clean.is_empty() || self.mock {
            return Ok(());
        }
        let shift_code = self.codes.get("SHIFT_LEFT").copied();
        let mut ev = Vec::with_capacity(512);
        let mut slow = Vec::new();
        let mut batch_chars = 0usize;

        for ch in clean {
            let (plain_idx, shift) = if let Some(i) = PLAIN.iter().position(|&b| b == ch) {
                (Some(i), false)
            } else if let Some(i) = SHIFTED.iter().position(|&b| b == ch) {
                (Some(i), true)
            } else {
                (None, false)
            };
            let code = plain_idx.and_then(|i| {
                let kname = key_name(PLAIN[i]);
                self.codes.get(&kname).copied()
            });
            if code.is_none() || (shift && shift_code.is_none()) {
                if !ev.is_empty() {
                    self.write_events(&ev)?;
                    ev.clear();
                }
                slow.push(ch);
                continue;
            }
            if !slow.is_empty() {
                run_input_text(&slow)?;
                slow.clear();
            }
            if shift {
                push_event(&mut ev, 1, shift_code.unwrap(), 1);
            }
            push_tap(&mut ev, code.unwrap());
            if shift {
                push_event(&mut ev, 1, shift_code.unwrap(), 0);
                push_event(&mut ev, 0, 0, 0);
            }
            batch_chars += 1;
            if batch_chars % 16 == 0 {
                self.write_events(&ev)?;
                ev.clear();
            }
        }
        if !ev.is_empty() {
            self.write_events(&ev)?;
        }
        if !slow.is_empty() {
            run_input_text(&slow)?;
        }
        Ok(())
    }

    pub fn mouse(&mut self, dx: i32, dy: i32, wheel: i32, click: i32) -> Result<(), String> {
        if self.mock {
            return Ok(());
        }
        self.ensure_mouse()?;
        let dx = dx.clamp(-127, 127) as u8;
        let dy = dy.clamp(-127, 127) as u8;
        let wheel = wheel.clamp(-127, 127) as u8;

        // Linux uhid_char_write() parses one struct uhid_event per write() syscall,
        // so button-down and button-up MUST be separate writes or the button sticks.
        if click == 1 || click == 2 {
            let down = uhid_input2(click as u8, 0, 0, 0);
            let up = uhid_input2(0, 0, 0, 0);
            self.write_uhid(&down)?;
            self.write_uhid(&up)?;
        } else if dx != 0 || dy != 0 || wheel != 0 {
            let pkt = uhid_input2(0, dx, dy, wheel);
            self.write_uhid(&pkt)?;
        }
        Ok(())
    }

    fn write_events(&mut self, buf: &[u8]) -> Result<(), String> {
        if self.input_file.is_none() {
            self.open_input();
        }
        if let Some(ref mut f) = self.input_file {
            if f.write_all(buf).is_ok() {
                return Ok(());
            }
        }
        // Reopen once in case device was reset across sleep/wake
        self.open_input();
        let f = self
            .input_file
            .as_mut()
            .ok_or_else(|| self.last_error.clone().unwrap_or_else(|| "input unavailable".into()))?;
        f.write_all(buf).map_err(|e| format!("input write: {}", e))
    }

    fn ensure_mouse(&mut self) -> Result<(), String> {
        if self.uhid_file.is_some() {
            return Ok(());
        }
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .open("/dev/uhid")
            .map_err(|e| format!("open /dev/uhid: {}", e))?;
        let pkt = build_uhid_create2();
        f.write_all(&pkt).map_err(|e| format!("uhid create: {}", e))?;
        self.uhid_file = Some(f);
        Ok(())
    }

    fn write_uhid(&mut self, pkt: &[u8]) -> Result<(), String> {
        let res = match self.uhid_file.as_mut() {
            Some(f) => f.write_all(pkt),
            None => Err(std::io::Error::new(std::io::ErrorKind::NotConnected, "uhid closed")),
        };
        if res.is_ok() {
            return Ok(());
        }
        self.uhid_file = None;
        self.ensure_mouse()?;
        self.uhid_file
            .as_mut()
            .unwrap()
            .write_all(pkt)
            .map_err(|e| format!("uhid write: {}", e))
    }

    fn load_layout(&mut self, kl_hint: Option<String>) {
        self.codes.clear();
        let mut kl = kl_hint;
        if kl.is_none() {
            if let Ok(out) = Command::new("dumpsys").arg("input").output() {
                let dump = String::from_utf8_lossy(&out.stdout);
                let mut in_dev = false;
                for line in dump.lines() {
                    let t = line.trim();
                    if let Some(rest) = t.strip_prefix("Path:") {
                        in_dev = rest.trim() == self.device_path;
                    } else if in_dev {
                        if let Some(rest) = t.strip_prefix("KeyLayoutFile:") {
                            kl = Some(rest.trim().to_string());
                            break;
                        }
                    }
                }
            }
        }

        let mut supported = HashSet::new();
        if let Ok(out) = Command::new("getevent").args(["-p", &self.device_path]).output() {
            let txt = String::from_utf8_lossy(&out.stdout);
            for tok in txt.split_whitespace() {
                if tok.len() == 4 && tok.bytes().all(|b| b.is_ascii_hexdigit()) {
                    if let Ok(v) = u16::from_str_radix(tok, 16) {
                        supported.insert(v);
                    }
                }
            }
        }

        let kl_path = kl.unwrap_or_else(|| "/system/usr/keylayout/Generic.kl".to_string());
        self.layout_file = kl_path.clone();
        if let Ok(content) = fs::read_to_string(&kl_path) {
            for line in content.lines() {
                let mut it = line.split_whitespace();
                if it.next() != Some("key") {
                    continue;
                }
                let code_s = match it.next() {
                    Some(s) => s,
                    None => continue,
                };
                let name = match it.next() {
                    Some(s) => s,
                    None => continue,
                };
                let code: u16 = match code_s.parse() {
                    Ok(v) => v,
                    Err(_) => continue,
                };
                if !supported.is_empty() && !supported.contains(&code) {
                    continue;
                }
                if MODIFIERS.contains(&code) && !is_modifier_name(name) {
                    continue;
                }
                self.codes.entry(name.to_string()).or_insert(code);
            }
        }
    }
}

fn is_modifier_name(name: &str) -> bool {
    name.starts_with("SHIFT_")
        || name.starts_with("CTRL_")
        || name.starts_with("ALT_")
        || name.starts_with("META_")
        || name == "CAPS_LOCK"
}

/// Discovers the remote input node + KeyLayoutFile from `dumpsys input` (works under strict SELinux).
fn find_remote_and_layout() -> (String, Option<String>) {
    if let Ok(out) = Command::new("dumpsys").arg("input").output() {
        let dump = String::from_utf8_lossy(&out.stdout);
        let mut cur_name = String::new();
        let mut cur_path = String::new();
        let mut cur_kl: Option<String> = None;
        let mut best: Option<(String, Option<String>)> = None;
        let mut fallback: Option<(String, Option<String>)> = None;

        let commit = |name: &str,
                      path: &str,
                      kl: &Option<String>,
                      best: &mut Option<(String, Option<String>)>,
                      fallback: &mut Option<(String, Option<String>)>| {
            if !path.starts_with("/dev/input/event") {
                return;
            }
            let nl = name.to_ascii_lowercase();
            if nl.contains("aml_keypad") {
                *best = Some((path.to_string(), kl.clone()));
            } else if fallback.is_none()
                && (nl.contains("keypad") || nl.contains("remote") || nl.contains("_ir"))
            {
                *fallback = Some((path.to_string(), kl.clone()));
            }
        };

        let mut in_devices = false;
        for line in dump.lines() {
            let t = line.trim();
            if t == "Devices:" {
                in_devices = true;
                continue;
            }
            if !in_devices {
                continue;
            }
            if t.starts_with("Input Reader State:") {
                commit(&cur_name, &cur_path, &cur_kl, &mut best, &mut fallback);
                break;
            }
            // Device headers look like "3: aml_keypad" (4-space indent)
            if line.starts_with("    ") && !line.starts_with("      ") {
                if let Some((idx, name)) = t.split_once(':') {
                    if idx.trim().parse::<i32>().is_ok() {
                        commit(&cur_name, &cur_path, &cur_kl, &mut best, &mut fallback);
                        cur_name = name.trim().to_string();
                        cur_path.clear();
                        cur_kl = None;
                    }
                }
            } else if let Some(rest) = t.strip_prefix("Path:") {
                cur_path = rest.trim().to_string();
            } else if let Some(rest) = t.strip_prefix("KeyLayoutFile:") {
                cur_kl = Some(rest.trim().to_string());
            }
        }
        if let Some(b) = best {
            return b;
        }
        if let Some(f) = fallback {
            return f;
        }
    }
    (find_remote_node(), None)
}

fn find_remote_node() -> String {
    let mut fallback: Option<String> = None;
    let Ok(entries) = fs::read_dir("/sys/class/input") else {
        return "/dev/input/event0".to_string();
    };
    for ent in entries.flatten() {
        let fname = ent.file_name();
        let node = fname.to_string_lossy();
        if !node.starts_with("event") {
            continue;
        }
        let name_path = Path::new("/sys/class/input").join(&*node).join("device/name");
        let name = fs::read_to_string(name_path)
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase();
        if name.contains("aml_keypad") {
            return format!("/dev/input/{}", node);
        }
        if fallback.is_none()
            && (name.contains("keypad") || name.contains("remote") || name.contains("_ir"))
        {
            fallback = Some(format!("/dev/input/{}", node));
        }
    }
    fallback.unwrap_or_else(|| "/dev/input/event0".to_string())
}

fn key_name(plain: u8) -> String {
    if plain.is_ascii_alphanumeric() {
        (plain as char).to_ascii_uppercase().to_string()
    } else if let Some(i) = SYMBOL_CHARS.iter().position(|&b| b == plain) {
        SYMBOLS[i].to_string()
    } else {
        String::new()
    }
}

fn run_input_text(bytes: &[u8]) -> Result<(), String> {
    let mut s = String::with_capacity(bytes.len() + 8);
    for &b in bytes {
        if b == b' ' {
            s.push_str("%s");
        } else {
            s.push(b as char);
        }
    }
    Command::new("input")
        .args(["text", &s])
        .status()
        .map_err(|e| format!("input text: {}", e))?;
    Ok(())
}

fn push_tap(buf: &mut Vec<u8>, code: u16) {
    push_event(buf, 1, code, 1);
    push_event(buf, 0, 0, 0);
    push_event(buf, 1, code, 0);
    push_event(buf, 0, 0, 0);
}

#[inline]
fn push_event(buf: &mut Vec<u8>, ev_type: u16, code: u16, value: i32) {
    // Kernel stamps tv_sec / tv_usec on write; zeros are expected.
    #[cfg(target_pointer_width = "32")]
    buf.extend_from_slice(&[0u8; 8]);
    #[cfg(target_pointer_width = "64")]
    buf.extend_from_slice(&[0u8; 16]);
    buf.extend_from_slice(&ev_type.to_le_bytes());
    buf.extend_from_slice(&code.to_le_bytes());
    buf.extend_from_slice(&value.to_le_bytes());
}

fn build_uhid_create2() -> Vec<u8> {
    // Standard HID boot mouse report descriptor: 3 buttons + 5-bit pad + rel X/Y + wheel
    const RD: &[u8] = &[
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00, 0x05, 0x09, 0x19, 0x01, 0x29,
        0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02, 0x95, 0x01, 0x75, 0x05,
        0x81, 0x01, 0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75,
        0x08, 0x95, 0x03, 0x81, 0x06, 0xC0, 0xC0,
    ];
    let mut pkt = vec![0u8; 4 + 128 + 64 + 64 + 2 + 2 + 4 + 4 + 4 + 4 + RD.len()];
    pkt[0] = 11; // UHID_CREATE2
    let name = b"RoxController Mouse";
    pkt[4..4 + name.len()].copy_from_slice(name);
    let off = 4 + 128 + 64 + 64;
    let rd_len = RD.len() as u16;
    pkt[off..off + 2].copy_from_slice(&rd_len.to_le_bytes());
    pkt[off + 2] = 0x05; // BUS_BLUETOOTH
    pkt[off + 4] = 0x34; // vendor 0x1234
    pkt[off + 5] = 0x12;
    pkt[off + 8] = 0x78; // product 0x5678
    pkt[off + 9] = 0x56;
    pkt[off + 20..off + 20 + RD.len()].copy_from_slice(RD);
    pkt
}

#[inline]
fn uhid_input2(btn: u8, dx: u8, dy: u8, wheel: u8) -> [u8; 10] {
    [12, 0, 0, 0, 4, 0, btn, dx, dy, wheel]
}
