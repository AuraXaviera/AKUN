//! End-to-end encryption for bridge bodies (04 § 5.1).
//!
//! The abstract socket name can be claimed by any app on the phone, so the PC must never send
//! plaintext to it. Both directions are sealed with keys derived from the pairing secret, which
//! also proves to the PC that the answer came from the paired phone.

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    XChaCha20Poly1305, XNonce,
};
use hkdf::Hkdf;
use serde_json::{json, Value};
use sha2::Sha256;
use zeroize::Zeroizing;

use crate::crypto::kdf::generate_random_bytes;
use crate::error::{AkunError, AkunResult};

pub const BRIDGE_CHANNEL_VERSION: i64 = 2;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Direction {
    Request,
    Response,
}

impl Direction {
    fn label(self) -> &'static str {
        match self {
            Self::Request => "pc-to-phone",
            Self::Response => "phone-to-pc",
        }
    }
}

/// Identifies the HTTP exchange a body belongs to. A response only opens for the request it answers.
#[derive(Debug, Clone, Copy)]
pub struct Exchange<'a> {
    pub client_id: &'a str,
    pub timestamp_utc: i64,
    pub nonce: &'a str,
}

fn cipher_for(secret: &[u8], dir: Direction) -> AkunResult<XChaCha20Poly1305> {
    let hk = Hkdf::<Sha256>::new(None, secret);
    let mut key = Zeroizing::new([0u8; 32]);
    hk.expand(format!("AKUNv2-BRIDGE-{}", dir.label()).as_bytes(), key.as_mut())
        .map_err(|_| AkunError::BridgeAuthFailed("Bridge key derivation failed.".into()))?;
    Ok(XChaCha20Poly1305::new(key.as_ref().into()))
}

fn aad(dir: Direction, ex: Exchange) -> String {
    format!(
        "AKUNv2\n{}\n{}\n{}\n{}",
        dir.label(),
        ex.client_id,
        ex.timestamp_utc,
        ex.nonce
    )
}

pub fn seal_body(
    secret: &[u8],
    dir: Direction,
    ex: Exchange,
    plaintext: &str,
) -> AkunResult<String> {
    let nonce = generate_random_bytes::<24>();
    let ct = cipher_for(secret, dir)?
        .encrypt(
            XNonce::from_slice(nonce.as_ref()),
            Payload {
                msg: plaintext.as_bytes(),
                aad: aad(dir, ex).as_bytes(),
            },
        )
        .map_err(|_| AkunError::BridgeAuthFailed("Failed to encrypt bridge body.".into()))?;
    Ok(json!({
        "v": BRIDGE_CHANNEL_VERSION,
        "n": B64.encode(nonce.as_ref()),
        "ct": B64.encode(ct)
    })
    .to_string())
}

/// True when `body` is shaped like a sealed envelope. Says nothing about authenticity.
pub fn is_sealed(body: &Value) -> bool {
    body.get("v").and_then(Value::as_i64) == Some(BRIDGE_CHANNEL_VERSION)
        && body.get("ct").is_some()
}

pub fn open_body(
    secret: &[u8],
    dir: Direction,
    ex: Exchange,
    body: &Value,
) -> AkunResult<Zeroizing<String>> {
    if !is_sealed(body) {
        return Err(AkunError::InvalidRpcRequest(
            "Bridge body is not encrypted. Update akun-mcp and AKUN to the same version.".into(),
        ));
    }
    let bad = || AkunError::BridgeAuthFailed("Bridge body failed decryption.".into());
    let field = |k: &str| {
        body.get(k)
            .and_then(Value::as_str)
            .and_then(|s| B64.decode(s).ok())
            .ok_or_else(bad)
    };
    let nonce = field("n")?;
    let ct = field("ct")?;
    if nonce.len() != 24 {
        return Err(bad());
    }
    let plain = cipher_for(secret, dir)?
        .decrypt(
            XNonce::from_slice(&nonce),
            Payload {
                msg: &ct,
                aad: aad(dir, ex).as_bytes(),
            },
        )
        .map_err(|_| bad())?;
    String::from_utf8(plain).map(Zeroizing::new).map_err(|_| bad())
}
