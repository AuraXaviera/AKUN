use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    XChaCha20Poly1305, XNonce,
};
use std::fs::{self, File};
use std::io::Write;
use std::path::Path;
use zeroize::Zeroizing;

use crate::crypto::kdf::{derive_kek, generate_random_bytes, KdfParams};
use crate::error::{AkunError, AkunResult};

pub const VAULT_MAGIC: [u8; 8] = *b"AKUNv1\0\0";
pub const VAULT_VERSION: u16 = 1;
pub const HEADER_LEN: usize = 184;
pub const FLAG_BIOMETRIC_WRAP_EXPECTED: u16 = 0x0001;
pub const PAD_BLOCK_SIZE: usize = 4096;
pub const AEAD_TAG_LEN: usize = 16;
pub const MIN_VAULT_FILE_LEN: usize = HEADER_LEN + PAD_BLOCK_SIZE + AEAD_TAG_LEN;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VaultHeader {
    pub version: u16,
    pub flags: u16,
    pub salt: [u8; 32],
    pub kdf: KdfParams,
    pub wrapped_dek_nonce: [u8; 24],
    pub wrapped_dek_passphrase_ct: [u8; 48],
    pub sealed_pub: [u8; 32],
    pub payload_nonce: [u8; 24],
}

impl VaultHeader {
    pub fn to_bytes(&self) -> [u8; HEADER_LEN] {
        let mut out = [0u8; HEADER_LEN];
        out[0..8].copy_from_slice(&VAULT_MAGIC);
        out[8..10].copy_from_slice(&self.version.to_le_bytes());
        out[10..12].copy_from_slice(&self.flags.to_le_bytes());
        out[12..44].copy_from_slice(&self.salt);
        out[44..48].copy_from_slice(&self.kdf.m_kib.to_le_bytes());
        out[48..52].copy_from_slice(&self.kdf.t_cost.to_le_bytes());
        out[52..56].copy_from_slice(&self.kdf.p_cost.to_le_bytes());
        out[56..80].copy_from_slice(&self.wrapped_dek_nonce);
        out[80..128].copy_from_slice(&self.wrapped_dek_passphrase_ct);
        out[128..160].copy_from_slice(&self.sealed_pub);
        out[160..184].copy_from_slice(&self.payload_nonce);
        out
    }

    pub fn from_bytes(bytes: &[u8]) -> AkunResult<Self> {
        if bytes.len() < HEADER_LEN {
            return Err(AkunError::HeaderCorruptOrTampered(
                "Vault file is truncated or missing header.".into(),
            ));
        }
        if bytes[0..8] != VAULT_MAGIC {
            return Err(AkunError::HeaderCorruptOrTampered(
                "Vault magic header does not match AKUNv1.".into(),
            ));
        }
        let version = u16::from_le_bytes([bytes[8], bytes[9]]);
        if version != VAULT_VERSION {
            return Err(AkunError::HeaderCorruptOrTampered(format!(
                "Unsupported vault version {}.",
                version
            )));
        }
        let flags = u16::from_le_bytes([bytes[10], bytes[11]]);
        if (flags & !FLAG_BIOMETRIC_WRAP_EXPECTED) != 0 {
            return Err(AkunError::HeaderCorruptOrTampered(
                "Vault header contains unknown reserved flags.".into(),
            ));
        }
        let mut salt = [0u8; 32];
        salt.copy_from_slice(&bytes[12..44]);
        let kdf = KdfParams {
            m_kib: u32::from_le_bytes([bytes[44], bytes[45], bytes[46], bytes[47]]),
            t_cost: u32::from_le_bytes([bytes[48], bytes[49], bytes[50], bytes[51]]),
            p_cost: u32::from_le_bytes([bytes[52], bytes[53], bytes[54], bytes[55]]),
        };
        kdf.validate()?;

        let mut wrapped_dek_nonce = [0u8; 24];
        wrapped_dek_nonce.copy_from_slice(&bytes[56..80]);
        let mut wrapped_dek_passphrase_ct = [0u8; 48];
        wrapped_dek_passphrase_ct.copy_from_slice(&bytes[80..128]);
        let mut sealed_pub = [0u8; 32];
        sealed_pub.copy_from_slice(&bytes[128..160]);
        let mut payload_nonce = [0u8; 24];
        payload_nonce.copy_from_slice(&bytes[160..184]);

        Ok(Self {
            version,
            flags,
            salt,
            kdf,
            wrapped_dek_nonce,
            wrapped_dek_passphrase_ct,
            sealed_pub,
            payload_nonce,
        })
    }

    pub fn biometric_expected(&self) -> bool {
        (self.flags & FLAG_BIOMETRIC_WRAP_EXPECTED) != 0
    }

    pub fn set_biometric_expected(&mut self, enabled: bool) {
        if enabled {
            self.flags |= FLAG_BIOMETRIC_WRAP_EXPECTED;
        } else {
            self.flags &= !FLAG_BIOMETRIC_WRAP_EXPECTED;
        }
    }
}

/// Header fields the passphrase wrap is bound to. The flags are left at zero because they change
/// without the passphrase (enabling biometrics); binding them would make the passphrase stop
/// working. They are still authenticated, as part of the payload AAD.
fn dek_wrap_aad(header: &VaultHeader) -> [u8; 56] {
    let mut aad = [0u8; 56];
    aad.copy_from_slice(&header.to_bytes()[0..56]);
    aad[10..12].fill(0);
    aad
}

pub fn wrap_dek_with_passphrase(
    dek: &[u8; 32],
    passphrase: &[u8],
    flags: u16,
    sealed_pub: [u8; 32],
    kdf: KdfParams,
) -> AkunResult<VaultHeader> {
    let salt_z = generate_random_bytes::<32>();
    let wrapped_dek_nonce_z = generate_random_bytes::<24>();
    let payload_nonce_z = generate_random_bytes::<24>();

    let mut header = VaultHeader {
        version: VAULT_VERSION,
        flags,
        salt: *salt_z,
        kdf,
        wrapped_dek_nonce: *wrapped_dek_nonce_z,
        wrapped_dek_passphrase_ct: [0u8; 48],
        sealed_pub,
        payload_nonce: *payload_nonce_z,
    };

    let kek = derive_kek(passphrase, &header.salt, kdf)?;
    let cipher = XChaCha20Poly1305::new(kek.as_ref().into());
    let wrapped = cipher
        .encrypt(
            XNonce::from_slice(&header.wrapped_dek_nonce),
            Payload {
                msg: dek.as_slice(),
                aad: &dek_wrap_aad(&header),
            },
        )
        .map_err(|_| AkunError::HeaderCorruptOrTampered("DEK wrap failed.".into()))?;

    if wrapped.len() != 48 {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Unexpected wrapped DEK size.".into(),
        ));
    }
    header.wrapped_dek_passphrase_ct.copy_from_slice(&wrapped);
    Ok(header)
}

pub fn unwrap_dek_with_passphrase(
    header: &VaultHeader,
    passphrase: &[u8],
) -> AkunResult<Zeroizing<[u8; 32]>> {
    let kek = derive_kek(passphrase, &header.salt, header.kdf)?;
    let cipher = XChaCha20Poly1305::new(kek.as_ref().into());
    let plain = cipher
        .decrypt(
            XNonce::from_slice(&header.wrapped_dek_nonce),
            Payload {
                msg: &header.wrapped_dek_passphrase_ct,
                aad: &dek_wrap_aad(header),
            },
        )
        .map_err(|_| AkunError::InvalidPassphrase("Master passphrase is incorrect.".into()))?;

    if plain.len() != 32 {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Unwrapped DEK length mismatch.".into(),
        ));
    }
    let mut dek = Zeroizing::new([0u8; 32]);
    dek.copy_from_slice(&plain);
    Ok(dek)
}

pub fn pad_sqlite_payload(db_bytes: &[u8]) -> AkunResult<Zeroizing<Vec<u8>>> {
    let db_len: u32 = db_bytes
        .len()
        .try_into()
        .map_err(|_| AkunError::PayloadTooLarge("Database exceeds 4 GiB limit.".into()))?;
    let total_unpadded = 4 + db_bytes.len();
    let pad_len = (PAD_BLOCK_SIZE - (total_unpadded % PAD_BLOCK_SIZE)) % PAD_BLOCK_SIZE;
    let total = total_unpadded + pad_len;
    let mut frame = Zeroizing::new(vec![0u8; total]);
    frame[0..4].copy_from_slice(&db_len.to_le_bytes());
    frame[4..4 + db_bytes.len()].copy_from_slice(db_bytes);
    Ok(frame)
}

pub fn unpad_sqlite_payload(frame: &[u8]) -> AkunResult<Zeroizing<Vec<u8>>> {
    if frame.len() < PAD_BLOCK_SIZE || frame.len() % PAD_BLOCK_SIZE != 0 {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Decrypted payload is not 4 KiB aligned.".into(),
        ));
    }
    let db_len = u32::from_le_bytes([frame[0], frame[1], frame[2], frame[3]]) as usize;
    if db_len == 0 || 4 + db_len > frame.len() {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Decrypted SQLite length prefix is invalid.".into(),
        ));
    }
    let mut out = Zeroizing::new(Vec::with_capacity(db_len));
    out.extend_from_slice(&frame[4..4 + db_len]);
    Ok(out)
}

pub fn encrypt_vault_file_bytes(
    header: &mut VaultHeader,
    dek: &[u8; 32],
    db_bytes: &[u8],
) -> AkunResult<Vec<u8>> {
    // Always generate a fresh 24-byte payload nonce whenever persisting or mutating header.
    let fresh_nonce = generate_random_bytes::<24>();
    header.payload_nonce = *fresh_nonce;
    let header_bytes = header.to_bytes();

    let padded = pad_sqlite_payload(db_bytes)?;
    let cipher = XChaCha20Poly1305::new(dek.into());
    let ciphertext = cipher
        .encrypt(
            XNonce::from_slice(&header.payload_nonce),
            Payload {
                msg: padded.as_slice(),
                aad: &header_bytes,
            },
        )
        .map_err(|_| AkunError::HeaderCorruptOrTampered("Vault payload encryption failed.".into()))?;

    let mut out = Vec::with_capacity(HEADER_LEN + ciphertext.len());
    out.extend_from_slice(&header_bytes);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

pub fn decrypt_vault_file_bytes(
    file_bytes: &[u8],
    dek: &[u8; 32],
) -> AkunResult<(VaultHeader, Zeroizing<Vec<u8>>)> {
    if file_bytes.len() < MIN_VAULT_FILE_LEN {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Vault file is shorter than minimum valid container size.".into(),
        ));
    }
    let header = VaultHeader::from_bytes(&file_bytes[0..HEADER_LEN])?;
    let header_bytes = &file_bytes[0..HEADER_LEN];
    let payload_ct = &file_bytes[HEADER_LEN..];

    let cipher = XChaCha20Poly1305::new(dek.into());
    let plain = cipher
        .decrypt(
            XNonce::from_slice(&header.payload_nonce),
            Payload {
                msg: payload_ct,
                aad: header_bytes,
            },
        )
        .map_err(|_| {
            AkunError::HeaderCorruptOrTampered(
                "Vault integrity check failed. File header or ciphertext was modified.".into(),
            )
        })?;
    let plain_z = Zeroizing::new(plain);
    let db_bytes = unpad_sqlite_payload(&plain_z)?;
    Ok((header, db_bytes))
}

pub fn atomic_write_file(target_path: &Path, bytes: &[u8]) -> AkunResult<()> {
    if let Some(parent) = target_path.parent() {
        fs::create_dir_all(parent)?;
    }
    let file_name = target_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("akun_file");
    let tmp_path = target_path.with_file_name(format!("{}.tmp", file_name));

    {
        let mut f = File::create(&tmp_path)?;
        f.write_all(bytes)?;
        f.sync_all()?;
    }

    // Portable atomic replace across Windows and Unix
    #[cfg(windows)]
    {
        if target_path.exists() {
            // Best-effort atomic swap on Windows: rename works directly on newer NTFS or replace via remove-free fallback
            if fs::rename(&tmp_path, target_path).is_err() {
                fs::remove_file(target_path)?;
                fs::rename(&tmp_path, target_path)?;
            }
        } else {
            fs::rename(&tmp_path, target_path)?;
        }
    }
    #[cfg(not(windows))]
    {
        fs::rename(&tmp_path, target_path)?;
        if let Some(parent) = target_path.parent() {
            if let Ok(dir) = File::open(parent) {
                let _ = dir.sync_all();
            }
        }
    }
    Ok(())
}
