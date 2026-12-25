mod input;
mod sys;

use input::{InputEngine, INPUT_EVENT_SIZE};
use std::collections::{HashMap, HashSet, VecDeque};
use std::env;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Condvar, Mutex, RwLock};
use std::thread;
use std::time::{Duration, Instant};

const MAX_OPEN_BODY: usize = 4096;
const MAX_AUTH_BODY: usize = 12 * 1024 * 1024;
const WORKER_COUNT: usize = 8;

struct Config {
    backend: String,
    secret: String,
    mock: bool,
}

struct TokenState {
    tokens: HashSet<String>,
    last_refresh: Option<Instant>,
}

struct Shared {
    cfg: Config,
    input: Mutex<InputEngine>,
    tokens: RwLock<TokenState>,
}

struct Req {
    method: String,
    raw_target: String,
    path: String,
    query: HashMap<String, String>,
    headers: HashMap<String, String>,
    body: Vec<u8>,
    client_ip: String,
}

fn main() {
    let mut listen = "0.0.0.0:8080".to_string();
    let mut backend = "127.0.0.1:8081".to_string();
    let mut secret = env::var("TVD_SECRET").unwrap_or_default();
    let mut mock = false;
    let mut selftest = false;

    let args: Vec<String> = env::args().collect();
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--listen" if i + 1 < args.len() => {
                listen = args[i + 1].clone();
                i += 1;
            }
            "--backend" if i + 1 < args.len() => {
                backend = args[i + 1].clone();
                i += 1;
            }
            "--secret" if i + 1 < args.len() => {
                secret = args[i + 1].clone();
                i += 1;
            }
            "--mock" => mock = true,
            "--selftest" => selftest = true,
            _ => {}
        }
        i += 1;
    }

    if selftest {
        println!(
            "tvd ok ptr_bits={} input_event_size={} mock_xml={}",
            usize::BITS,
            INPUT_EVENT_SIZE,
            sys::parse_ui_nodes("<node text=\"Tutor &amp; More\" content-desc=\"\" clickable=\"true\" bounds=\"[100,200][500,300]\">")
        );
        return;
    }

    let input = InputEngine::new(mock);
    eprintln!(
        "tvd starting listen={} backend={} eventSize={} inputReady={} layout={}",
        listen,
        backend,
        INPUT_EVENT_SIZE,
        input.is_ready(),
        input.describe()
    );

    let shared = Arc::new(Shared {
        cfg: Config {
            backend,
            secret,
            mock,
        },
        input: Mutex::new(input),
        tokens: RwLock::new(TokenState {
            tokens: HashSet::new(),
            last_refresh: None,
        }),
    });

    let listener = TcpListener::bind(&listen).unwrap_or_else(|e| {
        eprintln!("tvd bind {} failed: {}", listen, e);
        std::process::exit(1);
    });

    // Bounded worker pool (no unbounded thread spawning under burst traffic)
    let queue: Arc<(Mutex<VecDeque<TcpStream>>, Condvar)> =
        Arc::new((Mutex::new(VecDeque::new()), Condvar::new()));
    for _ in 0..WORKER_COUNT {
        let q = Arc::clone(&queue);
        let st = Arc::clone(&shared);
        thread::spawn(move || loop {
            let stream = {
                let (lock, cvar) = &*q;
                let mut guard = lock.lock().unwrap();
                while guard.is_empty() {
                    guard = cvar.wait(guard).unwrap();
                }
                guard.pop_front().unwrap()
            };
            handle_conn(stream, &st);
        });
    }

    for incoming in listener.incoming() {
        if let Ok(stream) = incoming {
            let _ = stream.set_nodelay(true);
            let (lock, cvar) = &*queue;
            let mut guard = lock.lock().unwrap();
            if guard.len() < 64 {
                guard.push_back(stream);
                cvar.notify_one();
            }
        }
    }
}

fn handle_conn(stream: TcpStream, st: &Shared) {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(45)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
    let client_ip = stream
        .peer_addr()
        .map(|a| a.ip().to_string())
        .unwrap_or_default();
    let is_loopback = client_ip == "127.0.0.1" || client_ip == "::1";

    let Ok(write_stream) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::with_capacity(8192, stream);
    let mut writer = write_stream;

    for _ in 0..500 {
        let Some((mut req, content_len)) = read_headers(&mut reader, &client_ip) else {
            return;
        };

        let conn_hdr = req
            .headers
            .get("connection")
            .map(|s| s.to_ascii_lowercase())
            .unwrap_or_default();
        let keep_alive = conn_hdr != "close";

        // Internal loopback control routes (never reachable from Wi-Fi peers, even with a valid token)
        if req.path.starts_with("/internal/") {
            if authorize_internal_request(is_loopback, &req.path, &req, &st.cfg.secret) != Some(200) {
                let _ = send_json(&mut writer, 403, "{\"ok\":false,\"error\":\"forbidden\"}", false);
                return;
            }
            if content_len > MAX_OPEN_BODY || !read_body(&mut reader, content_len, &mut req.body) {
                return;
            }
            handle_internal(&req, st, &mut writer, keep_alive);
            if !keep_alive {
                return;
            }
            continue;
        }

        // Preserve DNS-rebinding defense from PhoneServer.java (Host must be IP[:port])
        let host = req.headers.get("host").map(|s| s.as_str()).unwrap_or("");
        if !is_ip_host(host) {
            let _ = send_raw(
                &mut writer,
                403,
                "text/plain",
                b"use the TV's IP address",
                "no-store",
                false,
            );
            return;
        }

        let is_open = is_open_path(&req.path);
        let auth_ok = is_open || check_token(&req, st);
        let max_len = if is_open {
            MAX_OPEN_BODY
        } else if auth_ok {
            MAX_AUTH_BODY
        } else {
            0
        };
        if content_len > max_len {
            let (code, msg) = if auth_ok {
                (413, "{\"ok\":false,\"error\":\"too large\"}")
            } else {
                (401, "{\"ok\":false,\"error\":\"not paired\"}")
            };
            let _ = send_json(&mut writer, code, msg, false);
            return;
        }
        if !read_body(&mut reader, content_len, &mut req.body) {
            return;
        }
        if !auth_ok {
            let _ = send_json(&mut writer, 401, "{\"ok\":false,\"error\":\"not paired\"}", keep_alive);
            if !keep_alive {
                return;
            }
            continue;
        }

        if route(&req, st, &mut writer, keep_alive).is_err() {
            return;
        }
        if !keep_alive {
            return;
        }
    }
}

fn build_ping_json(in_ok: bool, m_ok: bool) -> String {
    format!(
        "{{\"ok\":true,\"daemon\":\"tvd\",\"version\":\"{}\",\"shellOps\":true,\"pid\":{},\"eventSize\":{},\"inputReady\":{},\"mouseReady\":{}}}",
        env!("CARGO_PKG_VERSION"),
        std::process::id(),
        INPUT_EVENT_SIZE,
        in_ok,
        m_ok
    )
}

fn handle_internal(req: &Req, st: &Shared, out: &mut TcpStream, ka: bool) {
    match req.path.as_str() {
        "/internal/ping" => {
            let (in_ok, m_ok) = {
                let eng = st.input.lock().unwrap();
                (eng.is_ready(), eng.mouse_ready())
            };
            let body = build_ping_json(in_ok, m_ok);
            let _ = send_json(out, 200, &body, ka);
        }
        "/internal/reload-tokens" => {
            let _ = refresh_tokens_from_backend(st, true);
            let _ = send_json(out, 200, "{\"ok\":true}", ka);
        }
        "/internal/settings" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            let op = param(req, "op");
            let ns = param(req, "ns");
            let key = param(req, "key");
            let value = param(req, "value");
            match sys::run_settings_op(&op, &ns, &key, &value, st.cfg.mock) {
                Ok(()) => {
                    let _ = send_json(out, 200, "{\"ok\":true}", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        "/internal/force-stop" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            let pkg = param(req, "pkg");
            match sys::force_stop_pkg(&pkg, st.cfg.mock) {
                Ok(()) => {
                    let _ = send_json(out, 200, "{\"ok\":true}", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        "/internal/trim-caches" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            match sys::trim_caches(st.cfg.mock) {
                Ok(()) => {
                    let _ = send_json(out, 200, "{\"ok\":true}", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        "/internal/uninstall" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            let pkg = param(req, "pkg");
            match sys::uninstall_pkg(&pkg, st.cfg.mock) {
                Ok(_) => {
                    let _ = send_json(out, 200, "{\"ok\":true,\"output\":\"Success\"}", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        "/internal/power" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            let action = param(req, "action");
            match sys::run_power(&action, st.cfg.mock) {
                Ok(()) => {
                    let _ = send_json(out, 200, "{\"ok\":true}", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        "/internal/bluetooth" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            let action = param(req, "action");
            match sys::run_bluetooth(&action, st.cfg.mock) {
                Ok(()) => {
                    let _ = send_json(out, 200, "{\"ok\":true}", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        "/internal/dumpsys" => {
            if req.method != "POST" {
                let _ = send_json(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}", ka);
                return;
            }
            let target = param(req, "target");
            match sys::run_dumpsys(&target, st.cfg.mock) {
                Ok(text) => {
                    let _ = send_raw(out, 200, "text/plain; charset=utf-8", text.as_bytes(), "no-store", ka);
                }
                Err((code, msg)) => {
                    let _ = send_json(
                        out,
                        code,
                        &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&msg)),
                        ka,
                    );
                }
            }
        }
        _ => {
            let _ = send_raw(out, 404, "text/plain", b"not found", "no-store", ka);
        }
    }
}

fn route(req: &Req, st: &Shared, out: &mut TcpStream, ka: bool) -> std::io::Result<()> {
    match req.path.as_str() {
        "/api/key" => {
            let k = param(req, "k");
            // Direct AudioManager volume stays inside PhoneServer (instant Binder call)
            if k == "volup" || k == "voldown" || k == "mute" {
                return proxy_to_backend(req, st, out, ka);
            }
            let n: usize = param(req, "n").parse().unwrap_or(1);
            let res = {
                let mut eng = st.input.lock().unwrap();
                eng.press(&k, n)
            };
            match res {
                Ok(()) => send_json(out, 200, "{\"ok\":true}", ka),
                Err(e) => send_json(
                    out,
                    200,
                    &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&e)),
                    ka,
                ),
            }
        }
        "/api/mouse" => {
            let dx: i32 = param(req, "dx").parse().unwrap_or(0);
            let dy: i32 = param(req, "dy").parse().unwrap_or(0);
            let w: i32 = param(req, "w").parse().unwrap_or(0);
            let click: i32 = param(req, "click").parse().unwrap_or(0);
            let res = {
                let mut eng = st.input.lock().unwrap();
                eng.mouse(dx, dy, w, click)
            };
            match res {
                Ok(()) => send_json(out, 200, "{\"ok\":true}", ka),
                Err(e) => send_json(
                    out,
                    200,
                    &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&e)),
                    ka,
                ),
            }
        }
        "/api/text" => {
            let txt = param(req, "text");
            let res = {
                let mut eng = st.input.lock().unwrap();
                eng.type_text(&txt)
            };
            match res {
                Ok(()) => send_json(out, 200, "{\"ok\":true}", ka),
                Err(e) => send_json(
                    out,
                    200,
                    &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&e)),
                    ka,
                ),
            }
        }
        "/api/home" => {
            let ok = if st.cfg.mock {
                true
            } else {
                let mut eng = st.input.lock().unwrap();
                eng.press("home", 1).is_ok()
            };
            if !ok {
                sys::trigger_home_am();
            }
            send_json(out, 200, "{\"ok\":true}", ka)
        }
        "/api/remote" => {
            let (ready, layout, err) = {
                let eng = st.input.lock().unwrap();
                (eng.is_ready(), eng.describe(), eng.last_error.clone())
            };
            let body = if ready {
                format!(
                    "{{\"ok\":true,\"ready\":true,\"engine\":\"rust-tvd\",\"layout\":\"{}\"}}",
                    sys::json_escape(&layout)
                )
            } else {
                format!(
                    "{{\"ok\":true,\"ready\":false,\"engine\":\"rust-tvd\",\"message\":\"{}\"}}",
                    sys::json_escape(&err.unwrap_or_else(|| "Input device unavailable".into()))
                )
            };
            send_json(out, 200, &body, ka)
        }
        "/api/health" => send_json(out, 200, &sys::health_json(), ka),
        "/api/ui" => send_json(out, 200, &sys::ui_snapshot_json(st.cfg.mock), ka),
        "/api/tap" => {
            let x: i32 = param(req, "x").parse().unwrap_or(-1);
            let y: i32 = param(req, "y").parse().unwrap_or(-1);
            match sys::tap_screen(x, y, st.cfg.mock) {
                Ok((cx, cy)) => {
                    send_json(out, 200, &format!("{{\"ok\":true,\"x\":{},\"y\":{}}}", cx, cy), ka)
                }
                Err(e) => send_json(
                    out,
                    200,
                    &format!("{{\"ok\":false,\"error\":\"{}\"}}", sys::json_escape(&e)),
                    ka,
                ),
            }
        }
        "/api/unpair" => {
            let res = proxy_to_backend(req, st, out, ka);
            if let Some(tok) = extract_token(req) {
                let mut g = st.tokens.write().unwrap();
                g.tokens.remove(&tok);
            }
            res
        }
        _ => proxy_to_backend(req, st, out, ka),
    }
}

fn proxy_to_backend(req: &Req, st: &Shared, out: &mut TcpStream, ka: bool) -> std::io::Result<()> {
    let mut bstream = match TcpStream::connect_timeout(
        &st.cfg.backend.parse().unwrap(),
        Duration::from_millis(2500),
    ) {
        Ok(s) => s,
        Err(_) => {
            return send_json(
                out,
                503,
                "{\"ok\":false,\"error\":\"TV launcher backend starting\"}",
                ka,
            );
        }
    };
    let _ = bstream.set_nodelay(true);
    let _ = bstream.set_read_timeout(Some(Duration::from_secs(20)));

    let mut hdr = String::with_capacity(512);
    hdr.push_str(&format!("{} {} HTTP/1.1\r\n", req.method, req.raw_target));
    if let Some(h) = req.headers.get("host") {
        hdr.push_str(&format!("Host: {}\r\n", h));
    } else {
        hdr.push_str("Host: 127.0.0.1:8080\r\n");
    }
    if let Some(ua) = req.headers.get("user-agent") {
        hdr.push_str(&format!("User-Agent: {}\r\n", ua));
    }
    if let Some(rtok) = req.headers.get("x-rox-token") {
        hdr.push_str(&format!("X-Rox-Token: {}\r\n", rtok));
    }
    if let Some(tok) = req.headers.get("x-token") {
        hdr.push_str(&format!("X-Token: {}\r\n", tok));
    }
    if let Some(ct) = req.headers.get("content-type") {
        hdr.push_str(&format!("Content-Type: {}\r\n", ct));
    }
    if !st.cfg.secret.is_empty() {
        hdr.push_str(&format!("X-Tvd-Secret: {}\r\n", st.cfg.secret));
    }
    hdr.push_str(&format!("X-Tvd-Ip: {}\r\n", req.client_ip));
    hdr.push_str(&format!("Content-Length: {}\r\n", req.body.len()));
    hdr.push_str("Connection: close\r\n\r\n");

    if bstream.write_all(hdr.as_bytes()).is_err()
        || (!req.body.is_empty() && bstream.write_all(&req.body).is_err())
    {
        return send_json(out, 502, "{\"ok\":false,\"error\":\"backend write error\"}", ka);
    }

    let mut br = BufReader::with_capacity(8192, bstream);
    let mut status_line = String::new();
    if br.read_line(&mut status_line).unwrap_or(0) == 0 {
        return send_json(out, 502, "{\"ok\":false,\"error\":\"backend closed\"}", ka);
    }
    let code: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(502);

    let mut resp_type = "application/json; charset=utf-8".to_string();
    let mut cache_ctl = "no-store".to_string();
    let mut line = String::new();
    while br.read_line(&mut line).unwrap_or(0) > 0 {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let kl = k.trim().to_ascii_lowercase();
            let vt = v.trim();
            if kl == "content-type" {
                resp_type = vt.to_string();
            } else if kl == "cache-control" {
                cache_ctl = vt.to_string();
            }
        }
        line.clear();
    }
    let mut resp_body = Vec::new();
    let _ = br.read_to_end(&mut resp_body);
    send_raw(out, code, &resp_type, &resp_body, &cache_ctl, ka)
}

fn check_token(req: &Req, st: &Shared) -> bool {
    let Some(tok) = extract_token(req) else {
        return false;
    };
    if tok.is_empty() {
        return false;
    }
    {
        let g = st.tokens.read().unwrap();
        if tokens_contain_ct(&g.tokens, &tok) {
            return true;
        }
    }
    if refresh_tokens_from_backend(st, false) {
        let g = st.tokens.read().unwrap();
        return tokens_contain_ct(&g.tokens, &tok);
    }
    false
}

fn tokens_contain_ct(tokens: &HashSet<String>, candidate: &str) -> bool {
    if candidate.is_empty() {
        return false;
    }
    let cb = candidate.as_bytes();
    let mut matched = false;
    for stored in tokens {
        matched |= ct_eq(cb, stored.as_bytes());
    }
    core::hint::black_box(matched)
}

fn authorize_internal_request(is_loopback: bool, path: &str, req: &Req, secret: &str) -> Option<u16> {
    if !path.starts_with("/internal/") {
        return None;
    }
    if !is_loopback || !secret_ok(req, secret) {
        Some(403)
    } else {
        Some(200)
    }
}

fn refresh_tokens_from_backend(st: &Shared, force: bool) -> bool {
    {
        let g = st.tokens.read().unwrap();
        if !force {
            if let Some(t) = g.last_refresh {
                if t.elapsed() < Duration::from_millis(500) {
                    return false;
                }
            }
        }
    }
    let Ok(addr) = st.cfg.backend.parse() else {
        return false;
    };
    let Ok(mut s) = TcpStream::connect_timeout(&addr, Duration::from_millis(1200)) else {
        return false;
    };
    let _ = s.set_read_timeout(Some(Duration::from_millis(1500)));
    let req = format!(
        "GET /internal/tokens HTTP/1.1\r\nHost: 127.0.0.1:8081\r\nX-Tvd-Secret: {}\r\nConnection: close\r\n\r\n",
        st.cfg.secret
    );
    if s.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut raw = Vec::new();
    if s.read_to_end(&mut raw).is_err() {
        return false;
    }
    let text = String::from_utf8_lossy(&raw);
    let Some((_, body)) = text.split_once("\r\n\r\n") else {
        return false;
    };
    if !text.starts_with("HTTP/1.1 200") && !text.starts_with("HTTP/1.0 200") {
        return false;
    }
    let mut next = HashSet::new();
    for line in body.lines() {
        let t = line.trim();
        if !t.is_empty() {
            next.insert(t.to_string());
        }
    }
    let mut g = st.tokens.write().unwrap();
    g.tokens = next;
    g.last_refresh = Some(Instant::now());
    true
}

fn extract_token(req: &Req) -> Option<String> {
    if let Some(t) = req.headers.get("x-rox-token") {
        if !t.is_empty() {
            return Some(t.clone());
        }
    }
    if let Some(t) = req.headers.get("x-token") {
        if !t.is_empty() {
            return Some(t.clone());
        }
    }
    req.query.get("t").filter(|s| !s.is_empty()).cloned()
}

fn secret_ok(req: &Req, expected: &str) -> bool {
    if expected.is_empty() {
        return false;
    }
    let Some(got) = req.headers.get("x-tvd-secret") else {
        return false;
    };
    ct_eq(got.as_bytes(), expected.as_bytes())
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff = core::hint::black_box(diff | core::hint::black_box(x ^ y));
    }
    core::hint::black_box(diff) == 0
}

fn is_open_path(p: &str) -> bool {
    matches!(
        p,
        "/" | "/index.html"
            | "/icon.png"
            | "/favicon.ico"
            | "/api/pair"
            | "/api/pair/status"
            | "/api/pair/otp"
    )
}

fn is_ip_host(host: &str) -> bool {
    let ip = match host.split_once(':') {
        Some((h, port)) if !port.is_empty() && port.bytes().all(|b| b.is_ascii_digit()) => h,
        Some(_) => return false,
        None => host,
    };
    let mut parts = ip.split('.');
    let mut count = 0;
    for p in &mut parts {
        if p.is_empty() || p.len() > 3 || !p.bytes().all(|b| b.is_ascii_digit()) {
            return false;
        }
        if p.parse::<u16>().unwrap_or(999) > 255 {
            return false;
        }
        count += 1;
    }
    count == 4
}

fn read_headers(reader: &mut BufReader<TcpStream>, client_ip: &str) -> Option<(Req, usize)> {
    let mut line = String::new();
    let n = reader.read_line(&mut line).ok()?;
    if n == 0 {
        return None;
    }
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut parts = trimmed.split_whitespace();
    let method = parts.next()?.to_string();
    let raw_target = parts.next()?.to_string();

    let (path, qs) = match raw_target.split_once('?') {
        Some((p, q)) => (p.to_string(), q),
        None => (raw_target.clone(), ""),
    };
    let mut query = HashMap::new();
    for kv in qs.split('&') {
        if kv.is_empty() {
            continue;
        }
        if let Some((k, v)) = kv.split_once('=') {
            query.insert(url_decode(k), url_decode(v));
        } else {
            query.insert(url_decode(kv), String::new());
        }
    }

    let mut headers = HashMap::new();
    let mut hdr_count = 0usize;
    loop {
        line.clear();
        let bytes = reader.read_line(&mut line).ok()?;
        if bytes == 0 || line.len() > 8192 || hdr_count > 100 {
            return None;
        }
        let h = line.trim();
        if h.is_empty() {
            break;
        }
        if let Some((k, v)) = h.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
        hdr_count += 1;
    }

    let content_len: usize = headers
        .get("content-length")
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);

    Some((
        Req {
            method,
            raw_target,
            path,
            query,
            headers,
            body: Vec::new(),
            client_ip: client_ip.to_string(),
        },
        content_len,
    ))
}

fn read_body(reader: &mut BufReader<TcpStream>, len: usize, out: &mut Vec<u8>) -> bool {
    if len == 0 {
        out.clear();
        return true;
    }
    out.resize(len, 0);
    reader.read_exact(out).is_ok()
}

fn param(req: &Req, name: &str) -> String {
    if let Some(v) = req.query.get(name) {
        return v.clone();
    }
    // Lightweight JSON string field extraction for POST {"text":"..."} without serde
    if !req.body.is_empty() {
        if let Ok(s) = std::str::from_utf8(&req.body) {
            if let Some(v) = json_str_field(s, name) {
                return v;
            }
        }
    }
    String::new()
}

fn json_str_field(json: &str, field: &str) -> Option<String> {
    let needle = format!("\"{}\"", field);
    let pos = json.find(&needle)?;
    let rest = json[pos + needle.len()..].trim_start();
    let rest = rest.strip_prefix(':')?.trim_start();
    let rest = rest.strip_prefix('"')?;
    let mut out = String::new();
    let mut chars = rest.chars();
    while let Some(c) = chars.next() {
        match c {
            '"' => return Some(out),
            '\\' => match chars.next()? {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                'u' => {
                    let mut hex = String::with_capacity(4);
                    for _ in 0..4 {
                        hex.push(chars.next()?);
                    }
                    if let Ok(cp) = u32::from_str_radix(&hex, 16) {
                        if let Some(ch) = char::from_u32(cp) {
                            out.push(ch);
                        }
                    }
                }
                other => out.push(other),
            },
            other => out.push(other),
        }
    }
    None
}

fn url_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'+' => out.push(b' '),
            b'%' if i + 2 < b.len() => {
                if let (Some(hi), Some(lo)) = (hex_val(b[i + 1]), hex_val(b[i + 2])) {
                    out.push((hi << 4) | lo);
                    i += 2;
                } else {
                    out.push(b'%');
                }
            }
            c => out.push(c),
        }
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        b'A'..=b'F' => Some(c - b'A' + 10),
        _ => None,
    }
}

fn send_json(out: &mut TcpStream, code: u16, body: &str, ka: bool) -> std::io::Result<()> {
    send_raw(out, code, "application/json; charset=utf-8", body.as_bytes(), "no-store", ka)
}

fn send_raw(
    out: &mut TcpStream,
    code: u16,
    ctype: &str,
    body: &[u8],
    cache: &str,
    ka: bool,
) -> std::io::Result<()> {
    let reason = match code {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Payload Too Large",
        429 => "Too Many Requests",
        500 => "Internal Server Error",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        _ => "Error",
    };
    let conn = if ka {
        "keep-alive\r\nKeep-Alive: timeout=45, max=500"
    } else {
        "close"
    };
    let head = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nCache-Control: {}\r\nConnection: {}\r\n\r\n",
        code,
        reason,
        ctype,
        body.len(),
        cache,
        conn
    );
    // Single-packet write so small JSON responses never trigger Nagle/delayed-ACK splits
    let mut pkt = Vec::with_capacity(head.len() + body.len());
    pkt.extend_from_slice(head.as_bytes());
    pkt.extend_from_slice(body);
    out.write_all(&pkt)?;
    out.flush()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_req(path: &str, headers: &[(&str, &str)], query: &[(&str, &str)]) -> Req {
        let mut h = HashMap::new();
        for &(k, v) in headers {
            h.insert(k.to_ascii_lowercase(), v.to_string());
        }
        let mut q = HashMap::new();
        for &(k, v) in query {
            q.insert(k.to_string(), v.to_string());
        }
        Req {
            method: "GET".to_string(),
            raw_target: path.to_string(),
            path: path.to_string(),
            query: q,
            headers: h,
            body: Vec::new(),
            client_ip: "192.168.1.50".to_string(),
        }
    }

    #[test]
    fn test_ct_eq_cases() {
        assert!(ct_eq(b"", b""));
        assert!(ct_eq(b"secret-token-123", b"secret-token-123"));
        assert!(!ct_eq(b"secret-token-123", b"secret-token-124"));
        assert!(!ct_eq(b"secret-token-123", b"Xecret-token-123"));
        assert!(!ct_eq(b"short", b"longer"));
        assert!(!ct_eq(b"longer", b"short"));
    }

    #[test]
    fn test_internal_access_control() {
        let req_with_both = mk_req(
            "/internal/tokens",
            &[("x-tvd-secret", "s3cr3t"), ("x-rox-token", "valid-tok")],
            &[],
        );
        // Non-loopback client MUST get 403 even with valid secret and token
        assert_eq!(authorize_internal_request(false, "/internal/tokens", &req_with_both, "s3cr3t"), Some(403));
        // Loopback without matching secret gets 403
        let req_no_sec = mk_req("/internal/tokens", &[("x-token", "valid-tok")], &[]);
        assert_eq!(authorize_internal_request(true, "/internal/tokens", &req_no_sec, "s3cr3t"), Some(403));
        // Loopback with matching secret is allowed
        assert_eq!(authorize_internal_request(true, "/internal/tokens", &req_with_both, "s3cr3t"), Some(200));
        // Non-internal paths bypass internal gate
        let req_api = mk_req("/api/state", &[], &[]);
        assert_eq!(authorize_internal_request(false, "/api/state", &req_api, "s3cr3t"), None);
    }

    #[test]
    fn test_extract_token_dual_and_empty_fallthrough() {
        let r1 = mk_req("/api/state", &[("X-Rox-Token", "rox"), ("X-Token", "legacy")], &[("t", "q")]);
        assert_eq!(extract_token(&r1).as_deref(), Some("rox"));

        let r2 = mk_req("/api/state", &[("X-Rox-Token", ""), ("X-Token", "legacy")], &[("t", "q")]);
        assert_eq!(extract_token(&r2).as_deref(), Some("legacy"));

        let r3 = mk_req("/api/state", &[("X-Rox-Token", ""), ("X-Token", "")], &[("t", "q")]);
        assert_eq!(extract_token(&r3).as_deref(), Some("q"));

        let r4 = mk_req("/api/state", &[], &[]);
        assert_eq!(extract_token(&r4), None);

        let r5 = mk_req("/api/state", &[], &[("t", "")]);
        assert_eq!(extract_token(&r5), None);
    }

    #[test]
    fn test_tokens_contain_ct_and_open_paths() {
        let mut set = HashSet::new();
        set.insert("tok-alpha-111".to_string());
        set.insert("tok-beta-222".to_string());
        assert!(tokens_contain_ct(&set, "tok-alpha-111"));
        assert!(tokens_contain_ct(&set, "tok-beta-222"));
        assert!(!tokens_contain_ct(&set, "tok-alpha-112"));
        assert!(!tokens_contain_ct(&set, ""));
        assert!(!tokens_contain_ct(&HashSet::new(), "tok-alpha-111"));

        assert!(is_open_path("/api/pair/otp"));
        assert!(!is_open_path("/internal/tokens"));
        assert!(!is_open_path("/api/settings"));
        assert!(!is_open_path("/api/settings/capabilities"));
        assert!(!is_open_path("/api/settings/state"));
        assert!(!is_open_path("/api/settings/display"));
        assert!(!is_open_path("/api/settings/apps"));
        assert!(!is_open_path("/api/settings/network"));
        assert!(!is_open_path("/api/settings/system"));
    }

    #[test]
    fn test_ping_json_and_all_internal_routes_blocked_non_loopback_or_bad_secret() {
        let ping = build_ping_json(true, false);
        assert!(ping.contains("\"version\":\"0.13.0\""));
        assert!(ping.contains("\"shellOps\":true"));
        assert!(ping.contains("\"inputReady\":true"));
        assert!(ping.contains("\"mouseReady\":false"));

        for path in [
            "/internal/ping",
            "/internal/reload-tokens",
            "/internal/settings",
            "/internal/force-stop",
            "/internal/trim-caches",
            "/internal/uninstall",
            "/internal/power",
            "/internal/bluetooth",
            "/internal/dumpsys",
        ] {
            let r_ext = mk_req(path, &[("x-tvd-secret", "s3cr3t"), ("x-rox-token", "tok")], &[]);
            assert_eq!(authorize_internal_request(false, path, &r_ext, "s3cr3t"), Some(403), "ext {}", path);
            let r_bad = mk_req(path, &[("x-tvd-secret", "wrong")], &[]);
            assert_eq!(authorize_internal_request(true, path, &r_bad, "s3cr3t"), Some(403), "bad {}", path);
            let r_none = mk_req(path, &[], &[]);
            assert_eq!(authorize_internal_request(true, path, &r_none, "s3cr3t"), Some(403), "none {}", path);
            let r_ok = mk_req(path, &[("x-tvd-secret", "s3cr3t")], &[]);
            assert_eq!(authorize_internal_request(true, path, &r_ok, "s3cr3t"), Some(200), "ok {}", path);
            assert!(!is_open_path(path));
        }
    }
}
