use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use akun_core::crypto::bridge_channel::{is_sealed, open_body, seal_body, Direction, Exchange};
use akun_core::crypto::hmac_auth::{hex_encode, sha256_hex, sign_bridge_request};
use base64::engine::general_purpose::{STANDARD as B64, URL_SAFE_NO_PAD as B64_URL};
use base64::Engine;
use rand_core::{OsRng, RngCore};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::secret_store;

/// On-disk form of `PairConfig`. Exactly one of the two secret fields is set.
#[derive(Serialize, Deserialize)]
struct StoredConfig {
    client_id: String,
    port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    hmac_secret_protected_b64: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    hmac_secret_b64: Option<String>,
}

#[derive(Clone)]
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
        let stored: StoredConfig =
            serde_json::from_str(&raw).map_err(|e| format!("Invalid bridge config JSON: {}", e))?;
        let was_plaintext = stored.hmac_secret_b64.is_some();
        let hmac_secret_b64 = match (stored.hmac_secret_protected_b64, stored.hmac_secret_b64) {
            (Some(sealed), _) => B64
                .decode(sealed)
                .ok()
                .and_then(|b| secret_store::unprotect(&b))
                .and_then(|b| String::from_utf8(b).ok())
                .ok_or("The pairing secret belongs to another Windows user or PC. Pair this PC again inside AKUN.")?,
            (None, Some(plain)) => plain,
            (None, None) => return Err("Bridge config has no pairing secret. Pair this PC again inside AKUN.".into()),
        };
        let cfg = Self {
            client_id: stored.client_id,
            hmac_secret_b64,
            port: stored.port,
        };
        if was_plaintext {
            // Written by an older version. Protecting it is best effort; the config still works.
            let _ = cfg.save(path);
        }
        Ok(cfg)
    }

    pub fn save(&self, path: &Path) -> Result<(), String> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|e| format!("Cannot create config dir: {}", e))?;
        }
        let protected = secret_store::protect(self.hmac_secret_b64.as_bytes()).map(|b| B64.encode(b));
        let stored = StoredConfig {
            client_id: self.client_id.clone(),
            port: self.port,
            hmac_secret_b64: protected.is_none().then(|| self.hmac_secret_b64.clone()),
            hmac_secret_protected_b64: protected,
        };
        let data = serde_json::to_string_pretty(&stored).map_err(|e| e.to_string())?;
        secret_store::write_private(path, &data).map_err(|e| format!("Cannot write bridge config: {}", e))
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
        let plain_body = json!({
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
        let exchange = Exchange {
            client_id: &self.config.client_id,
            timestamp_utc: ts,
            nonce: &nonce_hex,
        };
        // Any app on the phone can claim the bridge socket name, so nothing readable is sent.
        let body = seal_body(&secret_bytes, Direction::Request, exchange, &plain_body)
            .map_err(|e| json!({"code": e.code(), "message": e.message()}))?;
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

        let protocol_error = |e: serde_json::Error| {
            json!({"code": "BRIDGE_PROTOCOL_ERROR", "message": format!("Invalid JSON response from bridge: {}", e)})
        };
        let mut parsed: Value = serde_json::from_slice(&resp_bytes).map_err(protocol_error)?;
        if is_sealed(&parsed) {
            let plain = open_body(&secret_bytes, Direction::Response, exchange, &parsed)
                .map_err(|_| unverified_phone())?;
            parsed = serde_json::from_str(&plain).map_err(protocol_error)?;
        } else if parsed.get("error").is_none() {
            // Only a refusal sent before authentication may arrive unencrypted.
            return Err(unverified_phone());
        }

        if let Some(err) = parsed.get("error") {
            return Err(err.clone());
        }
        Ok(parsed.get("result").cloned().unwrap_or(Value::Null))
    }
}

fn unverified_phone() -> Value {
    json!({
        "code": "BRIDGE_PEER_UNVERIFIED",
        "message": "The answer did not come from the paired AKUN app. Another app may be using the bridge socket."
    })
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
