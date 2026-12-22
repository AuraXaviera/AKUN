use argon2::{Algorithm, Argon2, Params, Version};
use rand_core::{OsRng, RngCore};
use zeroize::Zeroizing;

use crate::error::{AkunError, AkunResult};

pub const DEFAULT_ARGON2_M_KIB: u32 = 65_536; // 64 MiB
pub const DEFAULT_ARGON2_T: u32 = 3;
pub const DEFAULT_ARGON2_P: u32 = 2;

pub const MIN_ARGON2_M_KIB: u32 = 65_536;
pub const MAX_ARGON2_M_KIB: u32 = 262_144;
pub const MIN_ARGON2_T: u32 = 3;
pub const MAX_ARGON2_T: u32 = 16;
pub const MIN_ARGON2_P: u32 = 1;
pub const MAX_ARGON2_P: u32 = 16;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KdfParams {
    pub m_kib: u32,
    pub t_cost: u32,
    pub p_cost: u32,
}

impl Default for KdfParams {
    fn default() -> Self {
        Self {
            m_kib: DEFAULT_ARGON2_M_KIB,
            t_cost: DEFAULT_ARGON2_T,
            p_cost: DEFAULT_ARGON2_P,
        }
    }
}

impl KdfParams {
    pub fn validate(&self) -> AkunResult<()> {
        if self.m_kib < MIN_ARGON2_M_KIB
            || self.m_kib > MAX_ARGON2_M_KIB
            || self.t_cost < MIN_ARGON2_T
            || self.t_cost > MAX_ARGON2_T
            || self.p_cost < MIN_ARGON2_P
            || self.p_cost > MAX_ARGON2_P
        {
            return Err(AkunError::HeaderCorruptOrTampered(
                "Vault Argon2id parameters are outside permitted bounds.".to_string(),
            ));
        }
        Ok(())
    }
}

pub fn generate_random_bytes<const N: usize>() -> Zeroizing<[u8; N]> {
    let mut buf = Zeroizing::new([0u8; N]);
    OsRng.fill_bytes(buf.as_mut());
    buf
}

pub fn derive_kek(
    passphrase: &[u8],
    salt: &[u8; 32],
    params: KdfParams,
) -> AkunResult<Zeroizing<[u8; 32]>> {
    params.validate()?;
    let argon_params = Params::new(params.m_kib, params.t_cost, params.p_cost, Some(32))
        .map_err(|_| AkunError::HeaderCorruptOrTampered("Invalid Argon2id parameters.".into()))?;
    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, argon_params);
    let mut kek = Zeroizing::new([0u8; 32]);
    argon2
        .hash_password_into(passphrase, salt, kek.as_mut())
        .map_err(|_| AkunError::InvalidPassphrase("Key derivation failed.".into()))?;
    Ok(kek)
}
