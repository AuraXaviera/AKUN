use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    XChaCha20Poly1305, XNonce,
};
use hkdf::Hkdf;
use rand_core::OsRng;
use sha2::Sha256;
use std::fs::{self, OpenOptions};
use std::io::{Seek, SeekFrom, Write};
use std::path::Path;
use x25519_dalek::{EphemeralSecret, PublicKey, StaticSecret};
use zeroize::Zeroizing;

use crate::crypto::kdf::generate_random_bytes;
use crate::error::{AkunError, AkunResult};

pub const SEALED_FRAME_VERSION: u8 = 1;
pub const MAX_SEALED_FRAME_BYTES: usize = 262_144; // 256 KiB
pub const MAX_SEALED_INBOX_FRAMES: usize = 512;
pub const MAX_SEALED_INBOX_TOTAL_BYTES: u64 = 4_194_304; // 4 MiB
pub const MIN_SEALED_FRAME_LEN: usize = 1 + 32 + 24 + 2 + 2 + 8 + 16; // 85 bytes
const SEALED_HKDF_INFO: &[u8] = b"AKUNv1-SEALED-INBOX";

#[derive(Debug, Clone)]
pub struct OpenedSealedFrame {
    pub client_id: String,
    pub idempotency_key: String,
    pub received_at_utc: i64,
    pub payload_json: String,
}

#[derive(Debug, Clone)]
pub struct SealedInboxScan {
    pub frames: Vec<OpenedSealedFrame>,
    /// Complete frames that could not be authenticated or parsed. They never block the others.
    pub unreadable_frames: usize,
    pub partial_trailing_frame_discarded: bool,
}

pub fn generate_x25519_keypair() -> (Zeroizing<[u8; 32]>, [u8; 32]) {
    let secret = StaticSecret::random_from_rng(OsRng);
    let pub_key = PublicKey::from(&secret);
    let priv_bytes = Zeroizing::new(secret.to_bytes());
    (priv_bytes, *pub_key.as_bytes())
}

fn derive_frame_key(
    shared_secret: &[u8; 32],
    eph_pub: &[u8; 32],
    sealed_pub: &[u8; 32],
) -> AkunResult<Zeroizing<[u8; 32]>> {
    let mut salt = [0u8; 64];
    salt[0..32].copy_from_slice(eph_pub);
    salt[32..64].copy_from_slice(sealed_pub);

    let hk = Hkdf::<Sha256>::new(Some(&salt), shared_secret);
    let mut key = Zeroizing::new([0u8; 32]);
    hk.expand(SEALED_HKDF_INFO, key.as_mut())
        .map_err(|_| AkunError::HeaderCorruptOrTampered("HKDF expansion failed.".into()))?;
    Ok(key)
}

pub fn seal_frame(
    sealed_pub: &[u8; 32],
    client_id: &str,
    idempotency_key: &str,
    received_at_utc: i64,
    payload_json: &str,
) -> AkunResult<Vec<u8>> {
    if client_id.is_empty() || idempotency_key.is_empty() {
        return Err(AkunError::InvalidRpcRequest(
            "Sealed frame requires non-empty client_id and idempotency_key.".into(),
        ));
    }
    let cid_bytes = client_id.as_bytes();
    let idem_bytes = idempotency_key.as_bytes();
    let cid_len: u16 = cid_bytes
        .len()
        .try_into()
        .map_err(|_| AkunError::InvalidRpcRequest("client_id too long.".into()))?;
    let idem_len: u16 = idem_bytes
        .len()
        .try_into()
        .map_err(|_| AkunError::InvalidRpcRequest("idempotency_key too long.".into()))?;

    let eph_priv = EphemeralSecret::random_from_rng(OsRng);
    let eph_pub = PublicKey::from(&eph_priv);
    let peer_pub = PublicKey::from(*sealed_pub);
    let shared = Zeroizing::new(eph_priv.diffie_hellman(&peer_pub).to_bytes());
    let frame_key = derive_frame_key(&shared, eph_pub.as_bytes(), sealed_pub)?;
    let nonce = generate_random_bytes::<24>();

    let mut header = Vec::with_capacity(1 + 32 + 24 + 2 + cid_bytes.len() + 2 + idem_bytes.len() + 8);
    header.push(SEALED_FRAME_VERSION);
    header.extend_from_slice(eph_pub.as_bytes());
    header.extend_from_slice(nonce.as_ref());
    header.extend_from_slice(&cid_len.to_le_bytes());
    header.extend_from_slice(cid_bytes);
    header.extend_from_slice(&idem_len.to_le_bytes());
    header.extend_from_slice(idem_bytes);
    header.extend_from_slice(&received_at_utc.to_le_bytes());

    let cipher = XChaCha20Poly1305::new(frame_key.as_ref().into());
    let ct = cipher
        .encrypt(
            XNonce::from_slice(nonce.as_ref()),
            Payload {
                msg: payload_json.as_bytes(),
                aad: &header,
            },
        )
        .map_err(|_| AkunError::HeaderCorruptOrTampered("Failed to encrypt sealed frame.".into()))?;

    let total_frame_len = header.len() + ct.len();
    if total_frame_len > MAX_SEALED_FRAME_BYTES {
        return Err(AkunError::PayloadTooLarge(
            "Sealed frame exceeds 256 KiB per-frame maximum.".into(),
        ));
    }

    let len_u32: u32 = total_frame_len as u32;
    let mut record = Vec::with_capacity(4 + total_frame_len);
    record.extend_from_slice(&len_u32.to_le_bytes());
    record.extend_from_slice(&header);
    record.extend_from_slice(&ct);
    Ok(record)
}

pub fn count_sealed_frames(inbox_path: &Path) -> AkunResult<(usize, u64)> {
    let (count, _, total_bytes) = scan_frame_bounds(inbox_path)?;
    Ok((count, total_bytes))
}

/// Returns `(complete frames, offset after the last complete frame, file length)`.
fn scan_frame_bounds(inbox_path: &Path) -> AkunResult<(usize, u64, u64)> {
    if !inbox_path.exists() {
        return Ok((0, 0, 0));
    }
    let bytes = fs::read(inbox_path)?;
    let total_bytes = bytes.len() as u64;
    let mut valid_end = 0usize;
    let mut pos = 0usize;
    let mut count = 0usize;
    while pos < bytes.len() {
        if pos + 4 > bytes.len() {
            break;
        }
        let frame_len = u32::from_le_bytes([
            bytes[pos],
            bytes[pos + 1],
            bytes[pos + 2],
            bytes[pos + 3],
        ]) as usize;
        pos += 4;
        if frame_len < MIN_SEALED_FRAME_LEN
            || frame_len > MAX_SEALED_FRAME_BYTES
            || pos + frame_len > bytes.len()
        {
            break;
        }
        pos += frame_len;
        valid_end = pos;
        count += 1;
    }
    Ok((count, valid_end as u64, total_bytes))
}

pub fn append_sealed_frame(inbox_path: &Path, frame_record: &[u8]) -> AkunResult<usize> {
    if frame_record.len() < 4 + MIN_SEALED_FRAME_LEN
        || (frame_record.len() - 4) > MAX_SEALED_FRAME_BYTES
    {
        return Err(AkunError::PayloadTooLarge(
            "Sealed frame exceeds 256 KiB per-frame maximum.".into(),
        ));
    }
    if let Some(parent) = inbox_path.parent() {
        fs::create_dir_all(parent)?;
    }

    let (existing_count, valid_end, total_bytes) = scan_frame_bounds(inbox_path)?;
    let existing_bytes = valid_end;
    if existing_count >= MAX_SEALED_INBOX_FRAMES
        || existing_bytes + (frame_record.len() as u64) > MAX_SEALED_INBOX_TOTAL_BYTES
    {
        return Err(AkunError::SealedInboxFull(
            "Sealed inbox queue is full (512 frames or 4 MiB limit). Unlock vault to ingest pending updates.".into(),
        ));
    }

    let mut file = OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(inbox_path)?;
    // An interrupted append leaves a partial tail that was never acknowledged. Remove it, or it
    // would swallow the start of this frame.
    if total_bytes > valid_end {
        file.set_len(valid_end)?;
    }
    file.seek(SeekFrom::Start(valid_end))?;
    file.write_all(frame_record)?;
    file.sync_all()?;

    Ok(existing_count + 1)
}

pub fn read_and_open_sealed_inbox(
    inbox_path: &Path,
    sealed_priv_bytes: &[u8; 32],
    sealed_pub: &[u8; 32],
) -> AkunResult<SealedInboxScan> {
    if !inbox_path.exists() {
        return Ok(SealedInboxScan {
            frames: Vec::new(),
            unreadable_frames: 0,
            partial_trailing_frame_discarded: false,
        });
    }
    let bytes = fs::read(inbox_path)?;
    if bytes.is_empty() {
        return Ok(SealedInboxScan {
            frames: Vec::new(),
            unreadable_frames: 0,
            partial_trailing_frame_discarded: false,
        });
    }

    let static_secret = StaticSecret::from(*sealed_priv_bytes);
    let mut frames = Vec::new();
    let mut unreadable_frames = 0usize;
    let mut partial_trailing_frame_discarded = false;
    let mut pos = 0usize;

    while pos < bytes.len() {
        if pos + 4 > bytes.len() {
            partial_trailing_frame_discarded = true;
            break;
        }
        let frame_len = u32::from_le_bytes([
            bytes[pos],
            bytes[pos + 1],
            bytes[pos + 2],
            bytes[pos + 3],
        ]) as usize;
        pos += 4;

        if !(MIN_SEALED_FRAME_LEN..=MAX_SEALED_FRAME_BYTES).contains(&frame_len) {
            // The length prefix is garbage, so nothing after it can be framed.
            if pos + frame_len > bytes.len() {
                partial_trailing_frame_discarded = true;
            } else {
                unreadable_frames += 1;
            }
            break;
        }

        if pos + frame_len > bytes.len() {
            partial_trailing_frame_discarded = true;
            break;
        }

        let frame = &bytes[pos..pos + frame_len];
        pos += frame_len;

        match open_single_frame(frame, &static_secret, sealed_pub) {
            Ok(opened) => frames.push(opened),
            Err(_) => unreadable_frames += 1,
        }
    }

    Ok(SealedInboxScan {
        frames,
        unreadable_frames,
        partial_trailing_frame_discarded,
    })
}

fn open_single_frame(
    frame: &[u8],
    static_secret: &StaticSecret,
    sealed_pub: &[u8; 32],
) -> AkunResult<OpenedSealedFrame> {
    if frame.len() < MIN_SEALED_FRAME_LEN {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Sealed frame shorter than minimum header.".into(),
        ));
    }
    if frame[0] != SEALED_FRAME_VERSION {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Unsupported sealed frame version.".into(),
        ));
    }

    let mut eph_pub_bytes = [0u8; 32];
    eph_pub_bytes.copy_from_slice(&frame[1..33]);
    let mut nonce = [0u8; 24];
    nonce.copy_from_slice(&frame[33..57]);

    let cid_len = u16::from_le_bytes([frame[57], frame[58]]) as usize;
    let cid_end = 59 + cid_len;
    if cid_len == 0 || cid_end + 2 > frame.len() {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Corrupt client_id length in sealed frame.".into(),
        ));
    }
    let client_id = std::str::from_utf8(&frame[59..cid_end])
        .map_err(|_| AkunError::HeaderCorruptOrTampered("Non-UTF8 client_id.".into()))?
        .to_string();

    let idem_len = u16::from_le_bytes([frame[cid_end], frame[cid_end + 1]]) as usize;
    let idem_start = cid_end + 2;
    let idem_end = idem_start + idem_len;
    if idem_len == 0 || idem_end + 8 + 16 > frame.len() {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Corrupt idempotency_key length in sealed frame.".into(),
        ));
    }
    let idempotency_key = std::str::from_utf8(&frame[idem_start..idem_end])
        .map_err(|_| AkunError::HeaderCorruptOrTampered("Non-UTF8 idempotency_key.".into()))?
        .to_string();

    let ts_start = idem_end;
    let ts_end = ts_start + 8;
    let received_at_utc = i64::from_le_bytes(frame[ts_start..ts_end].try_into().unwrap());
    let header_aad = &frame[0..ts_end];
    let ciphertext = &frame[ts_end..];

    let eph_pub = PublicKey::from(eph_pub_bytes);
    let shared = Zeroizing::new(static_secret.diffie_hellman(&eph_pub).to_bytes());
    let frame_key = derive_frame_key(&shared, &eph_pub_bytes, sealed_pub)?;

    let cipher = XChaCha20Poly1305::new(frame_key.as_ref().into());
    let plain = cipher
        .decrypt(
            XNonce::from_slice(&nonce),
            Payload {
                msg: ciphertext,
                aad: header_aad,
            },
        )
        .map_err(|_| {
            AkunError::HeaderCorruptOrTampered(
                "Sealed inbox frame authentication tag verification failed.".into(),
            )
        })?;
    let payload_json = String::from_utf8(plain)
        .map_err(|_| AkunError::HeaderCorruptOrTampered("Sealed frame payload is not UTF-8.".into()))?;

    Ok(OpenedSealedFrame {
        client_id,
        idempotency_key,
        received_at_utc,
        payload_json,
    })
}
