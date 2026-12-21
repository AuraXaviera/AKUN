use akun_core::error::AkunError;
use serde_json::{json, Value};

pub const BINARY_TAG_OK: u8 = 0x00;
pub const BINARY_TAG_ERR: u8 = 0x01;

pub fn json_ok(data: Value) -> Vec<u8> {
    json!({
        "ok": true,
        "data": data
    })
    .to_string()
    .into_bytes()
}

pub fn json_err(err: &AkunError) -> Vec<u8> {
    json!({
        "ok": false,
        "error": err.to_payload()
    })
    .to_string()
    .into_bytes()
}

pub fn binary_secret_ok(secret_bytes: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(1 + secret_bytes.len());
    out.push(BINARY_TAG_OK);
    out.extend_from_slice(secret_bytes);
    out
}

pub fn binary_secret_err(err: &AkunError) -> Vec<u8> {
    let err_json = json_err(err);
    let mut out = Vec::with_capacity(1 + err_json.len());
    out.push(BINARY_TAG_ERR);
    out.extend_from_slice(&err_json);
    out
}
