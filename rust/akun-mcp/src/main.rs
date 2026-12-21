mod bridge_client;
mod tools;

use std::env;
use std::fs;
use std::io::{self, BufRead, Write};
use std::path::PathBuf;

use akun_core::crypto::hmac_auth::sha256_hex;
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
    let mut lines = content.lines();
    let _header = lines.next();
    let mut items = Vec::new();
    for line in lines {
        let cols: Vec<&str> = line.split(',').map(|c| c.trim().trim_matches('"')).collect();
        if cols.len() < 4 {
            continue;
        }
        // Standard Chrome/Edge CSV columns: name, url, username, password
        let name = if cols[0].is_empty() { cols[1] } else { cols[0] };
        let url = cols[1];
        let user = cols[2];
        let pass = cols[3];
        if user.is_empty() {
            continue;
        }
        let idem = format!("csv-{}", &sha256_hex(format!("{}|{}|{}", url, user, pass).as_bytes())[0..24]);
        items.push(json!({
            "op": "upsert_credential",
            "params": {
                "idempotency_key": idem,
                "service_name": name,
                "service_domain": url,
                "email_or_username": user,
                "password_secret": pass
            }
        }));
    }

    for (idx, chunk) in items.chunks(100).enumerate() {
        let batch_key = format!("csv-batch-{}-{}", now_utc_ms(), idx);
        match client.call_rpc(
            "batch_sync",
            json!({
                "batch_idempotency_key": batch_key,
                "items": chunk
            }),
        ) {
            Ok(res) => println!("{}", serde_json::to_string_pretty(&res).unwrap()),
            Err(e) => {
                eprintln!("{}", serde_json::to_string_pretty(&e).unwrap());
                std::process::exit(1);
            }
        }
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
        let raw_args = args.to_string();
        if let Some(obj) = args.as_object_mut() {
            if !obj.contains_key("idempotency_key") {
                let digest = sha256_hex(raw_args.as_bytes());
                obj.insert(
                    "idempotency_key".into(),
                    json!(format!("ai-{}-{}", tool_name, &digest[0..16])),
                );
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
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn mcp_pairing_uri_and_loopback_roundtrip() {
        let uri = "akun-pair://v1?id=019412b0-7f1a-7000-8a11-3c9e0b12a001&secret=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&port=18492";
        let cfg = PairConfig::from_pairing_uri(uri).unwrap();
        assert_eq!(cfg.client_id, "019412b0-7f1a-7000-8a11-3c9e0b12a001");
        assert_eq!(cfg.port, 18492);

        // Spin up local mock HTTP/1.1 bridge on ephemeral loopback port
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            let mut buf = [0u8; 4096];
            let n = sock.read(&mut buf).unwrap();
            let req_str = String::from_utf8_lossy(&buf[..n]);
            assert!(req_str.contains("POST /rpc HTTP/1.1"));
            assert!(req_str.contains("X-Akun-Signature:"));
            let body = r#"{"jsonrpc":"2.0","id":"1","result":{"locked":false,"bridge_authenticated":true}}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            sock.write_all(resp.as_bytes()).unwrap();
        });

        let client = BridgeClient {
            config: PairConfig {
                client_id: cfg.client_id,
                hmac_secret_b64: cfg.hmac_secret_b64,
                port,
            },
        };
        let res = client.call_rpc("vault_status", json!({})).unwrap();
        assert_eq!(res["locked"], false);
        assert_eq!(res["bridge_authenticated"], true);
        handle.join().unwrap();
    }
}
