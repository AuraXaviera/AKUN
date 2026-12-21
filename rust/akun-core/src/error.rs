use serde::{Deserialize, Serialize};
use std::fmt;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AkunError {
    VaultNotFound(String),
    VaultAlreadyExists(String),
    InvalidPassphrase(String),
    HeaderCorruptOrTampered(String),
    DekInvalid(String),
    VaultLocked(String),
    InvalidHandle(String),
    SqliteConstraintViolation(String),
    RecordNotFound(String),
    LinkedParentNotFound(String),
    StorageIoError(String),
    SealedInboxFull(String),
    BridgeAuthFailed(String),
    BridgeTimestampExpired(String),
    BridgeNonceReplayed(String),
    BridgePeerRevoked(String),
    BridgeRateLimited(String),
    LockedReadDenied(String),
    SecretReadDisabled(String),
    PayloadTooLarge(String),
    InvalidRpcRequest(String),
    InternalPanicPrevented(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ErrorPayload {
    pub code: String,
    pub message: String,
    pub retryable: bool,
}

impl AkunError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::VaultNotFound(_) => "VAULT_NOT_FOUND",
            Self::VaultAlreadyExists(_) => "VAULT_ALREADY_EXISTS",
            Self::InvalidPassphrase(_) => "INVALID_PASSPHRASE",
            Self::HeaderCorruptOrTampered(_) => "HEADER_CORRUPT_OR_TAMPERED",
            Self::DekInvalid(_) => "DEK_INVALID",
            Self::VaultLocked(_) => "VAULT_LOCKED",
            Self::InvalidHandle(_) => "INVALID_HANDLE",
            Self::SqliteConstraintViolation(_) => "SQLITE_CONSTRAINT_VIOLATION",
            Self::RecordNotFound(_) => "RECORD_NOT_FOUND",
            Self::LinkedParentNotFound(_) => "LINKED_PARENT_NOT_FOUND",
            Self::StorageIoError(_) => "STORAGE_IO_ERROR",
            Self::SealedInboxFull(_) => "SEALED_INBOX_FULL",
            Self::BridgeAuthFailed(_) => "BRIDGE_AUTH_FAILED",
            Self::BridgeTimestampExpired(_) => "BRIDGE_TIMESTAMP_EXPIRED",
            Self::BridgeNonceReplayed(_) => "BRIDGE_NONCE_REPLAYED",
            Self::BridgePeerRevoked(_) => "BRIDGE_PEER_REVOKED",
            Self::BridgeRateLimited(_) => "BRIDGE_RATE_LIMITED",
            Self::LockedReadDenied(_) => "LOCKED_READ_DENIED",
            Self::SecretReadDisabled(_) => "SECRET_READ_DISABLED",
            Self::PayloadTooLarge(_) => "PAYLOAD_TOO_LARGE",
            Self::InvalidRpcRequest(_) => "INVALID_RPC_REQUEST",
            Self::InternalPanicPrevented(_) => "INTERNAL_PANIC_PREVENTED",
        }
    }

    pub fn message(&self) -> &str {
        match self {
            Self::VaultNotFound(m)
            | Self::VaultAlreadyExists(m)
            | Self::InvalidPassphrase(m)
            | Self::HeaderCorruptOrTampered(m)
            | Self::DekInvalid(m)
            | Self::VaultLocked(m)
            | Self::InvalidHandle(m)
            | Self::SqliteConstraintViolation(m)
            | Self::RecordNotFound(m)
            | Self::LinkedParentNotFound(m)
            | Self::StorageIoError(m)
            | Self::SealedInboxFull(m)
            | Self::BridgeAuthFailed(m)
            | Self::BridgeTimestampExpired(m)
            | Self::BridgeNonceReplayed(m)
            | Self::BridgePeerRevoked(m)
            | Self::BridgeRateLimited(m)
            | Self::LockedReadDenied(m)
            | Self::SecretReadDisabled(m)
            | Self::PayloadTooLarge(m)
            | Self::InvalidRpcRequest(m)
            | Self::InternalPanicPrevented(m) => m,
        }
    }

    pub fn retryable(&self) -> bool {
        matches!(
            self,
            Self::InvalidPassphrase(_)
                | Self::StorageIoError(_)
                | Self::BridgeRateLimited(_)
                | Self::LockedReadDenied(_)
                | Self::SecretReadDisabled(_)
        )
    }

    pub fn http_status(&self) -> u16 {
        match self {
            Self::BridgeAuthFailed(_)
            | Self::BridgeTimestampExpired(_)
            | Self::BridgeNonceReplayed(_) => 401,
            Self::BridgePeerRevoked(_)
            | Self::LockedReadDenied(_)
            | Self::SecretReadDisabled(_) => 403,
            Self::PayloadTooLarge(_) => 413,
            Self::BridgeRateLimited(_) => 429,
            Self::InvalidRpcRequest(_) => 400,
            _ => 200,
        }
    }

    pub fn jsonrpc_code(&self) -> i32 {
        match self {
            Self::InvalidRpcRequest(_) => -32600,
            Self::BridgeAuthFailed(_)
            | Self::BridgeTimestampExpired(_)
            | Self::BridgeNonceReplayed(_) => -32001,
            Self::BridgePeerRevoked(_) => -32003,
            Self::LockedReadDenied(_) => -32010,
            Self::SecretReadDisabled(_) => -32011,
            Self::SealedInboxFull(_) => -32012,
            Self::PayloadTooLarge(_) => -32013,
            Self::BridgeRateLimited(_) => -32029,
            _ => -32000,
        }
    }

    pub fn to_payload(&self) -> ErrorPayload {
        ErrorPayload {
            code: self.code().to_string(),
            message: self.message().to_string(),
            retryable: self.retryable(),
        }
    }
}

impl fmt::Display for AkunError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.code(), self.message())
    }
}

impl std::error::Error for AkunError {}

impl From<std::io::Error> for AkunError {
    fn from(e: std::io::Error) -> Self {
        Self::StorageIoError(format!("Storage I/O error: {}", e.kind()))
    }
}

impl From<rusqlite::Error> for AkunError {
    fn from(e: rusqlite::Error) -> Self {
        match e {
            rusqlite::Error::SqliteFailure(err, _)
                if err.code == rusqlite::ErrorCode::ConstraintViolation =>
            {
                Self::SqliteConstraintViolation("Database constraint violation.".to_string())
            }
            rusqlite::Error::QueryReturnedNoRows => {
                Self::RecordNotFound("Requested record was not found.".to_string())
            }
            _ => Self::StorageIoError("Database operation failed.".to_string()),
        }
    }
}

pub type AkunResult<T> = Result<T, AkunError>;
