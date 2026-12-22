mod bridge_client;
mod csv_import;
mod secret_store;
mod tools;

use std::env;
use std::fs;
use std::io::{self, BufRead, Write};
use std::path::PathBuf;

use akun_core::crypto::hmac_auth::{hex_encode, sha256_hex};
use akun_core::crypto::kdf::generate_random_bytes;
use bridge_client::{now_utc_ms, BridgeClient, PairConfig};
use serde_json::{json, Value};
use tools::mcp_tools_list;

fn main() {
    let args: Vec<String> = env::args().collect();
    let mut config_path = PairConfig::default_path();
    let mut port_override: Option<u16> = env::var("AKUN_BRIDGE_PORT")
        .ok()
        .and_then(|s| s.parse::<u16>().ok());

    let mut i = 1;
    let mut positional = Vec::new();
    while i < args.len() {
        match args[i].as_str() {
            "--config" if i + 1 < args.len() => {
                config_path = PathBuf::from(&args[i + 1]);
                i += 2;
            }
            "--port" if i + 1 < args.len() => {
                port_override = args[i + 1].parse::<u16>().ok();
                i += 2;
            }
            "--help" | "-h" => {
                print_usage();
                return;
            }
            other => {
                positional.push(other.to_string());
                i += 1;
            }
        }
    }

    if let Some(cmd) = positional.first().map(|s| s.as_str()) {
        match cmd {
            "pair" => {
                let Some(uri) = positional.get(1) else {
                    eprintln!("Usage: akun-mcp pair \"akun-pair://v1?id=...&secret=...&port=18492\"");
                    std::process::exit(1);
                };
                match PairConfig::from_pairing_uri(uri) {
                    Ok(mut cfg) => {
                        if let Some(p) = port_override {
                            cfg.port = p;
                        }
                        if let Err(e) = cfg.save(&config_path) {
                            eprintln!("Error: {}", e);
                            std::process::exit(1);
                        }
                        println!(
                            "Paired AKUN PC bridge (client_id={}, port={}) saved to {}",
                            cfg.client_id,
                            cfg.port,
                            config_path.display()
                        );
                    }
                    Err(e) => {
                        eprintln!("Error: {}", e);
                        std::process::exit(1);
                    }
                }
                return;
            }
            "sync-csv" => {
                // Convenient PC auto-save helper for Chromium/Firefox exported password CSV files
                let Some(csv_path) = positional.get(1) else {
                    eprintln!("Usage: akun-mcp sync-csv <exported_passwords.csv>");
                    std::process::exit(1);
                };
                run_csv_sync(&config_path, port_override, csv_path);
                return;
            }
            "status" => {
                let client = load_client_or_exit(&config_path, port_override);
                match client.call_rpc("vault_status", json!({})) {
                    Ok(v) => println!("{}", serde_json::to_string_pretty(&v).unwrap()),
                    Err(e) => {
                        eprintln!("{}", serde_json::to_string_pretty(&e).unwrap());
                        std::process::exit(1);
                    }
                }
                return;
            }
            _ => {}
        }
    }

    // Default mode: MCP JSON-RPC 2.0 over stdio
    run_mcp_stdio_loop(&config_path, port_override);
}

fn print_usage() {
    println!("akun-mcp — Local PC/AI MCP Bridge for AKUN Android Vault");
    println!("  akun-mcp [--port 18492] [--config <path>]            Start MCP stdio server");
    println!("  akun-mcp pair \"akun-pair://v1?...\"                   Save pairing credentials");
    println!("  akun-mcp status                                      Check Android bridge status");
    println!("  akun-mcp sync-csv <browser_passwords.csv>            Auto-save email/password CSV to AKUN");
}

fn load_client_or_exit(config_path: &PathBuf, port_override: Option<u16>) -> BridgeClient {
    match PairConfig::load(config_path) {
        Ok(mut cfg) => {
            if let Some(p) = port_override {
                cfg.port = p;
            }
            BridgeClient { config: cfg }
        }
        Err(e) => {
            eprintln!("{}", e);
            std::process::exit(1);
        }
    }
}

fn run_csv_sync(config_path: &PathBuf, port_override: Option<u16>, csv_path: &str) {
    let client = load_client_or_exit(config_path, port_override);
    let content = match fs::read_to_string(csv_path) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("Cannot read CSV {}: {}", csv_path, e);
            std::process::exit(1);
        }
    };
    let run_id = now_utc_ms();
    let import = match csv_import::parse_password_csv(&content, &run_id.to_string()) {
        Ok(i) => i,
        Err(e) => {
            eprintln!("Cannot import {}: {}", csv_path, e);
            std::process::exit(1);
        }
    };
    for (line, reason) in &import.skipped {
        eprintln!("Skipped line {}: {}", line, reason);
    }
    if import.items.is_empty() {
        eprintln!("No importable logins found in {}.", csv_path);
        std::process::exit(1);
    }

    let mut failed = 0usize;
    for (idx, chunk) in import.items.chunks(100).enumerate() {
        match client.call_rpc(
            "batch_sync",
            json!({
                "batch_idempotency_key": format!("csv-batch-{}-{}", run_id, idx),
                "items": chunk
            }),
        ) {
            Ok(res) => {
                failed += res["results"]
                    .as_array()
                    .map_or(0, |r| r.iter().filter(|i| i["status"] == "error").count());
                println!("{}", serde_json::to_string_pretty(&res).unwrap());
            }
            Err(e) => {
                eprintln!("{}", serde_json::to_string_pretty(&e).unwrap());
                std::process::exit(1);
            }
        }
    }
    eprintln!(
        "Sent {} login(s), {} failed, {} skipped. Delete {} now: it contains readable passwords.",
        import.items.len(),
        failed,
        import.skipped.len(),
        csv_path
    );
    if failed > 0 {
        std::process::exit(1);
    }
}

fn run_mcp_stdio_loop(config_path: &PathBuf, port_override: Option<u16>) {
    let stdin = io::stdin();
    let mut stdout = io::stdout();

    for line_res in stdin.lock().lines() {
        let Ok(line) = line_res else { break };
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let req: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(_) => continue,
        };
        let id = req.get("id").cloned().unwrap_or(Value::Null);
        let method = req.get("method").and_then(|v| v.as_str()).unwrap_or("");
        let params = req.get("params").cloned().unwrap_or_else(|| json!({}));

        // JSON-RPC notifications have no id and need no reply
        if id.is_null() && method.starts_with("notifications/") {
            continue;
        }

        let response = match method {
            "initialize" => json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "protocolVersion": "2024-11-05",
                    "capabilities": { "tools": {} },
                    "serverInfo": { "name": "akun-mcp", "version": env!("CARGO_PKG_VERSION") }
                }
            }),
            "ping" => json!({ "jsonrpc": "2.0", "id": id, "result": {} }),
            "tools/list" => json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": { "tools": mcp_tools_list() }
            }),
            "tools/call" => handle_mcp_tool_call(&id, &params, config_path, port_override),
            _ => json!({
                "jsonrpc": "2.0",
                "id": id,
                "error": { "code": -32601, "message": format!("Method not found: {}", method) }
            }),
        };

        let _ = writeln!(stdout, "{}", response);
        let _ = stdout.flush();
    }
}

/// A new note has no identity to deduplicate on, so an identical retry must reuse its key. Every
/// other write targets a record: repeating it reports "unchanged", and a key derived from the
/// content would wrongly ignore a value that was changed and then changed back.
fn auto_idempotency_key(tool_name: &str, args: &Value) -> String {
    let creates_note = tool_name == "upsert_note"
        && args.get("record_id").is_none()
        && args.get("match_by_title").and_then(|v| v.as_bool()) != Some(true);
    let id = if creates_note {
        sha256_hex(args.to_string().as_bytes())[0..16].to_string()
    } else {
        hex_encode(generate_random_bytes::<16>().as_ref())
    };
    format!("ai-{}-{}", tool_name, id)
}

fn handle_mcp_tool_call(
    id: &Value,
    params: &Value,
    config_path: &PathBuf,
    port_override: Option<u16>,
) -> Value {
    let tool_name = params.get("name").and_then(|v| v.as_str()).unwrap_or("");
    let mut args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));

    // Auto-populate idempotency_key if AI caller omitted it
    if matches!(
        tool_name,
        "upsert_credential" | "link_esim" | "upsert_subscription" | "upsert_note"
    ) {
        let generated = auto_idempotency_key(tool_name, &args);
        if let Some(obj) = args.as_object_mut() {
            let missing = obj
                .get("idempotency_key")
                .and_then(|v| v.as_str())
                .is_none_or(|s| s.trim().is_empty());
            if missing {
                obj.insert("idempotency_key".into(), json!(generated));
            }
        }
    }

    let cfg = match PairConfig::load(config_path) {
        Ok(mut c) => {
            if let Some(p) = port_override {
                c.port = p;
            }
            c
        }
        Err(msg) => {
            return json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "isError": true,
                    "content": [{ "type": "text", "text": msg }]
                }
            });
        }
    };

    let client = BridgeClient { config: cfg };
    match client.call_rpc(tool_name, args) {
        Ok(res) => json!({
            "jsonrpc": "2.0",
            "id": id,
            "result": {
                "content": [{ "type": "text", "text": serde_json::to_string_pretty(&res).unwrap_or_default() }]
            }
        }),
        Err(err) => json!({
            "jsonrpc": "2.0",
            "id": id,
            "result": {
                "isError": true,
                "content": [{ "type": "text", "text": serde_json::to_string_pretty(&err).unwrap_or_default() }]
            }
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use akun_core::crypto::bridge_channel::{seal_body, Direction, Exchange};
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn mcp_pairing_uri_and_loopback_roundtrip() {
        let uri = "akun-pair://v1?id=019412b0-7f1a-7000-8a11-3c9e0b12a001&secret=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&port=18492";
        let cfg = PairConfig::from_pairing_uri(uri).unwrap();
        assert_eq!(cfg.client_id, "019412b0-7f1a-7000-8a11-3c9e0b12a001");
        assert_eq!(cfg.port, 18492);

        let secret = B64.decode(&cfg.hmac_secret_b64).unwrap();
        let sealed_ok = |head: &str, plain: &str| {
            let h = |k: &str| {
                let start = head.find(k).unwrap() + k.len();
                head[start..].split("\r\n").next().unwrap().trim().to_string()
            };
            let (id, nonce) = (h("X-Akun-Client-Id:"), h("X-Akun-Nonce:"));
            let ex = Exchange {
                client_id: &id,
                timestamp_utc: h("X-Akun-Timestamp:").parse().unwrap(),
                nonce: &nonce,
            };
            seal_body(&secret, Direction::Response, ex, plain).unwrap()
        };
        let ok = r#"{"jsonrpc":"2.0","id":"1","result":{"locked":false,"bridge_authenticated":true}}"#;
        let (req, res) = call_mock(&cfg, |head| sealed_ok(head, ok));
        assert!(req.contains("POST /rpc HTTP/1.1") && req.contains("X-Akun-Signature:"));
        assert!(!req.contains("vault_status") && !req.contains("hunter2"), "request is encrypted");
        assert_eq!(res.unwrap()["bridge_authenticated"], true);

        // An app squatting on the socket cannot fake a success.
        let (_, res) = call_mock(&cfg, |_| ok.to_string());
        assert_eq!(res.unwrap_err()["code"], "BRIDGE_PEER_UNVERIFIED");
    }

    fn call_mock(
        cfg: &PairConfig,
        answer: impl Fn(&str) -> String + Sync,
    ) -> (String, Result<Value, Value>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = BridgeClient {
            config: PairConfig {
                port: listener.local_addr().unwrap().port(),
                ..cfg.clone()
            },
        };
        thread::scope(|scope| {
            let server = scope.spawn(|| {
                let (mut sock, _) = listener.accept().unwrap();
                let mut buf = [0u8; 4096];
                let n = sock.read(&mut buf).unwrap();
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                let body = answer(&req);
                let head = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", body.len());
                sock.write_all((head + &body).as_bytes()).unwrap();
                req
            });
            let res = client.call_rpc("vault_status", json!({ "password_secret": "hunter2" }));
            (server.join().unwrap(), res)
        })
    }

    #[test]
    fn auto_keys_never_hide_a_value_that_was_changed_back() {
        let cred = json!({"service_name": "X", "password_secret": "A"});
        assert_ne!(
            auto_idempotency_key("upsert_credential", &cred),
            auto_idempotency_key("upsert_credential", &cred)
        );
        let note = json!({"title": "T", "body": "b"});
        assert_eq!(
            auto_idempotency_key("upsert_note", &note),
            auto_idempotency_key("upsert_note", &note)
        );
    }

    #[test]
    fn config_roundtrips_and_plaintext_configs_are_upgraded() {
        let dir = env::temp_dir().join(format!("akun-mcp-test-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("bridge_config.json");
        fs::write(&path, r#"{"client_id":"c","hmac_secret_b64":"c2VjcmV0","port":1}"#).unwrap();
        assert_eq!(PairConfig::load(&path).unwrap().hmac_secret_b64, "c2VjcmV0");
        let on_disk = fs::read_to_string(&path).unwrap();
        assert_eq!(on_disk.contains("c2VjcmV0"), !cfg!(windows));
        assert_eq!(PairConfig::load(&path).unwrap().hmac_secret_b64, "c2VjcmV0");
        fs::remove_file(&path).unwrap();
        fs::remove_dir(&dir).unwrap();
    }
}
