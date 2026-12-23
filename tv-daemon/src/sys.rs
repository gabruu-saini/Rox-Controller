use std::collections::HashSet;
use std::fs;
use std::process::Command;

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

pub fn tap_screen(x: i32, y: i32, mock: bool) -> Result<(i32, i32), String> {
    if x < 0 || y < 0 {
        return Err("invalid coordinates".to_string());
    }
    let cx = x.clamp(0, 1280);
    let cy = y.clamp(0, 720);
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
    if mock {
        return "{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":false,\"pkg\":\"mock.app\",\"nodes\":[{\"t\":\"Play\",\"x\":640,\"y\":360,\"c\":true}]}".to_string();
    }
    let mut pkg = String::new();
    if let Ok(out) = Command::new("dumpsys").args(["window", "windows"]).output() {
        let txt = String::from_utf8_lossy(&out.stdout);
        for line in txt.lines() {
            if line.contains("mCurrentFocus") {
                if let Some(pos) = line.find("u0 ") {
                    let rest = &line[pos + 3..];
                    if let Some(slash) = rest.find('/') {
                        pkg = rest[..slash].trim().to_string();
                        break;
                    }
                }
            }
        }
    }

    let tmp_xml = "/data/local/tmp/ai_ui.xml";
    let _ = fs::remove_file(tmp_xml);
    let dump_res = Command::new("uiautomator").args(["dump", tmp_xml]).output();
    let dump_err = dump_res
        .as_ref()
        .map(|o| String::from_utf8_lossy(&o.stdout).contains("ERROR:"))
        .unwrap_or(true);
    let xml = if dump_err {
        String::new()
    } else {
        fs::read_to_string(tmp_xml).unwrap_or_default()
    };
    if xml.is_empty() || !xml.contains("<node") {
        return format!(
            "{{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":true,\"pkg\":\"{}\",\"nodes\":[]}}",
            json_escape(&pkg)
        );
    }

    let nodes = parse_ui_nodes(&xml);
    format!(
        "{{\"ok\":true,\"engine\":\"rust-tvd\",\"secure\":false,\"pkg\":\"{}\",\"nodes\":{}}}",
        json_escape(&pkg),
        nodes
    )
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
        let clickable = xml_attr(tag, "clickable") == "true";
        let focused = xml_attr(tag, "focused") == "true";
        if text.is_empty() && desc.is_empty() && !focused {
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

fn truncate_chars(s: &str, max_chars: usize) -> String {
    s.chars().take(max_chars).collect()
}
