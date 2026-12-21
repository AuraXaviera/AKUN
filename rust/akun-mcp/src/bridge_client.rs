use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use akun_core::crypto::hmac_auth::{hex_encode, sha256_hex, sign_bridge_request};
use base64::engine::general_purpose::{STANDARD as B64, URL_SAFE_NO_PAD as B64_URL};
use base64::Engine;
use rand_core::{OsRng, RngCore};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairConfig {
    pub client_id: String,
    pub hmac_secret_b64: String,
    pub port: u16,
}

impl PairConfig {
    pub fn default_path() -> PathBuf {
        let base = std::env::var_os("USERPROFILE")
            .or_else(|| std::env::var_os("HOME"))
            .map(PathBuf::from)
            .unwrap_or_else(|| PathBuf::from("."));
        base.join(".akun").join("bridge_config.json")
    }

    pub fn load(path: &Path) -> Result<Self, String> {
        let raw = fs::read_to_string(path).map_err(|_| {
            format!(
                "Bridge config not found at {}. Run `akun-mcp pair \"akun-pair://v1?...\"` after pairing inside AKUN on your phone.",
                path.display()
            )
        })?;
        serde_json::from_str(&raw).map_err(|e| format!("Invalid bridge config JSON: {}", e))
    }

    pub fn save(&self, path: &Path) -> Result<(), String> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|e| format!("Cannot create config dir: {}", e))?;
        }
        let data = serde_json::to_string_pretty(self).map_err(|e| e.to_string())?;
        fs::write(path, data).map_err(|e| format!("Cannot write bridge config: {}", e))
    }

    pub fn from_pairing_uri(uri: &str) -> Result<Self, String> {
        let trimmed = uri.trim();
        let query = trimmed
            .strip_prefix("akun-pair://v1?")
            .ok_or_else(|| "Pairing URI must start with akun-pair://v1?".to_string())?;
        let mut client_id = String::new();
        let mut secret_raw = String::new();
        let mut port: u16 = 18492;
        for part in query.split('&') {
            if let Some((k, v)) = part.split_once('=') {
                match k {
                    "id" => client_id = v.to_string(),
                    "secret" => secret_raw = v.to_string(),
                    "port" => {
                        if let Ok(p) = v.parse::<u16>() {
                            port = p;
                        }
                    }
                    _ => {}
                }
            }
        }
        if client_id.is_empty() || secret_raw.is_empty() {
            return Err("Pairing URI missing id or secret parameter.".into());
        }
        let secret_bytes = B64_URL
            .decode(&secret_raw)
            .or_else(|_| B64.decode(&secret_raw))
            .map_err(|_| "Invalid base64 secret in pairing URI.".to_string())?;
        Ok(Self {
            client_id,
            hmac_secret_b64: B64.encode(secret_bytes),
            port,
        })
    }
}

pub struct BridgeClient {
    pub config: PairConfig,
}

impl BridgeClient {
    pub fn call_rpc(&self, method: &str, params: Value) -> Result<Value, Value> {
        let secret_bytes = B64
            .decode(&self.config.hmac_secret_b64)
            .map_err(|_| json!({"code": "CONFIG_ERROR", "message": "Invalid base64 hmac_secret in config."}))?;

        let req_id = format!("mcp-{}", now_utc_ms());
        let body = json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params
        })
        .to_string();

        let ts = now_utc_sec();
        let mut nonce_bytes = [0u8; 16];
        OsRng.fill_bytes(&mut nonce_bytes);
        let nonce_hex = hex_encode(&nonce_bytes);
        let body_sha = sha256_hex(body.as_bytes());
        let sig = sign_bridge_request(&secret_bytes, ts, &nonce_hex, &self.config.client_id, &body_sha);

        let addr: SocketAddr = format!("127.0.0.1:{}", self.config.port).parse().unwrap();
        let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(3)).map_err(|_| {
            json!({
                "code": "BRIDGE_OFFLINE",
                "message": format!(
                    "Enable PC/AI Bridge inside AKUN on your phone and ensure `adb forward tcp:{} localabstract:akun_bridge_v1` is active.",
                    self.config.port
                )
            })
        })?;
        let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

        let http_req = format!(
            "POST /rpc HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nX-Akun-Client-Id: {}\r\nX-Akun-Timestamp: {}\r\nX-Akun-Nonce: {}\r\nX-Akun-Signature: {}\r\nConnection: close\r\n\r\n{}",
            self.config.port,
            body.len(),
            self.config.client_id,
            ts,
            nonce_hex,
            sig,
            body
        );

        stream.write_all(http_req.as_bytes()).map_err(|_| {
            json!({
                "code": "BRIDGE_OFFLINE",
                "message": "Failed writing request to ADB bridge socket."
            })
        })?;
        let _ = stream.flush();

        let mut reader = BufReader::new(stream);
        let mut status_line = String::new();
        reader.read_line(&mut status_line).map_err(|_| {
            json!({
                "code": "BRIDGE_OFFLINE",
                "message": format!(
                    "Enable PC/AI Bridge inside AKUN on your phone and ensure `adb forward tcp:{} localabstract:akun_bridge_v1` is active.",
                    self.config.port
                )
            })
        })?;
        if status_line.trim().is_empty() {
            return Err(json!({
                "code": "BRIDGE_OFFLINE",
                "message": format!(
                    "Enable PC/AI Bridge inside AKUN on your phone and ensure `adb forward tcp:{} localabstract:akun_bridge_v1` is active.",
                    self.config.port
                )
            }));
        }

        let mut content_len: Option<usize> = None;
        loop {
            let mut line = String::new();
            let n = reader.read_line(&mut line).unwrap_or(0);
            if n == 0 || line == "\r\n" || line == "\n" {
                break;
            }
            if let Some((k, v)) = line.split_once(':') {
                if k.trim().eq_ignore_ascii_case("Content-Length") {
                    content_len = v.trim().parse::<usize>().ok();
                }
            }
        }

        let mut resp_bytes = Vec::new();
        if let Some(len) = content_len {
            resp_bytes.resize(len.min(4 * 1024 * 1024), 0);
            reader.read_exact(&mut resp_bytes).map_err(|e| {
                json!({"code": "BRIDGE_IO_ERROR", "message": format!("Truncated bridge response: {}", e)})
            })?;
        } else {
            let _ = reader.read_to_end(&mut resp_bytes);
        }

        let parsed: Value = serde_json::from_slice(&resp_bytes).map_err(|e| {
            json!({"code": "BRIDGE_PROTOCOL_ERROR", "message": format!("Invalid JSON response from bridge: {}", e)})
        })?;

        if let Some(err) = parsed.get("error") {
            return Err(err.clone());
        }
        Ok(parsed.get("result").cloned().unwrap_or(Value::Null))
    }
}

pub fn now_utc_sec() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

pub fn now_utc_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}
