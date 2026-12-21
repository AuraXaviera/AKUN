use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

type HmacSha256 = Hmac<Sha256>;

pub fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    hex_encode(&digest)
}

pub fn canonical_signing_string(
    timestamp_utc: i64,
    nonce_hex: &str,
    client_id: &str,
    body_sha256_hex: &str,
) -> String {
    format!(
        "{}\n{}\n{}\n{}",
        timestamp_utc, nonce_hex, client_id, body_sha256_hex
    )
}

pub fn sign_bridge_request(
    hmac_secret: &[u8],
    timestamp_utc: i64,
    nonce_hex: &str,
    client_id: &str,
    body_sha256_hex: &str,
) -> String {
    let msg = canonical_signing_string(timestamp_utc, nonce_hex, client_id, body_sha256_hex);
    let mut mac = HmacSha256::new_from_slice(hmac_secret).expect("HMAC accepts any key length");
    mac.update(msg.as_bytes());
    let result = mac.finalize().into_bytes();
    hex_encode(&result)
}

pub fn verify_bridge_signature(
    hmac_secret: &[u8],
    timestamp_utc: i64,
    nonce_hex: &str,
    client_id: &str,
    body_sha256_hex: &str,
    provided_signature_hex: &str,
) -> bool {
    let Some(provided_bytes) = hex_decode(provided_signature_hex) else {
        return false;
    };
    if provided_bytes.len() != 32 {
        return false;
    }
    let msg = canonical_signing_string(timestamp_utc, nonce_hex, client_id, body_sha256_hex);
    let mut mac = HmacSha256::new_from_slice(hmac_secret).expect("HMAC accepts any key length");
    mac.update(msg.as_bytes());
    let expected = mac.finalize().into_bytes();
    expected.as_slice().ct_eq(&provided_bytes).into()
}

pub fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 0x0f) as usize] as char);
    }
    s
}

pub fn hex_decode(hex: &str) -> Option<Vec<u8>> {
    let bytes = hex.as_bytes();
    if bytes.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for chunk in bytes.chunks_exact(2) {
        let hi = from_hex_digit(chunk[0])?;
        let lo = from_hex_digit(chunk[1])?;
        out.push((hi << 4) | lo);
    }
    Some(out)
}

fn from_hex_digit(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}
