use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RecordType {
    Note,
    Credential,
    Esim,
    VpnProxy,
    Subscription,
}

impl RecordType {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Note => "note",
            Self::Credential => "credential",
            Self::Esim => "esim",
            Self::VpnProxy => "vpn_proxy",
            Self::Subscription => "subscription",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        match s {
            "note" => Some(Self::Note),
            "credential" => Some(Self::Credential),
            "esim" => Some(Self::Esim),
            "vpn_proxy" => Some(Self::VpnProxy),
            "subscription" => Some(Self::Subscription),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SourceOrigin {
    Manual,
    PcBridge,
    AiMcp,
}

impl SourceOrigin {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Manual => "manual",
            Self::PcBridge => "pc_bridge",
            Self::AiMcp => "ai_mcp",
        }
    }

    pub fn parse(s: &str) -> Self {
        match s {
            "pc_bridge" => Self::PcBridge,
            "ai_mcp" => Self::AiMcp,
            _ => Self::Manual,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InitEnvResult {
    pub vault_exists: bool,
    pub sealed_pub_b64: Option<String>,
    pub pending_sealed_count: usize,
    pub biometric_flag_set: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct QueryFilter {
    #[serde(default)]
    pub record_type: Option<String>,
    #[serde(default)]
    pub query: Option<String>,
    #[serde(default)]
    pub tag: Option<String>,
    #[serde(default)]
    pub include_archived: bool,
    #[serde(default = "default_limit")]
    pub limit: i64,
    #[serde(default)]
    pub offset: i64,
}

fn default_limit() -> i64 {
    100
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RecordSummary {
    pub id: String,
    pub record_type: RecordType,
    pub title: String,
    pub subtitle: String,
    pub linked_account_email: Option<String>,
    pub linked_account_id: Option<String>,
    pub phone_number_e164: Option<String>,
    pub provider_name: Option<String>,
    pub service_domain: Option<String>,
    pub email_or_username: Option<String>,
    pub has_password: bool,
    pub has_totp: bool,
    pub has_config_secret: bool,
    pub expires_at_utc: Option<i64>,
    pub expiry_local_date: Option<String>,
    pub is_archived: bool,
    pub revision: i64,
    pub tags: Vec<String>,
    pub updated_at_utc: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LinkedServicePreview {
    pub id: String,
    pub record_type: RecordType,
    pub title: String,
    pub provider: String,
    pub identifier: String,
    pub expires_at_utc: Option<i64>,
    pub expiry_local_date: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RecordDetail {
    pub id: String,
    pub record_type: RecordType,
    pub title: String,
    pub canonical_key: Option<String>,
    pub notes: String,
    pub tags: Vec<String>,
    pub is_archived: bool,
    pub revision: i64,
    pub source_origin: SourceOrigin,
    pub created_at_utc: i64,
    pub updated_at_utc: i64,
    // Type-specific masked metadata
    pub credential: Option<CredentialDetail>,
    pub esim: Option<EsimDetail>,
    pub vpn_proxy: Option<VpnProxyDetail>,
    pub subscription: Option<SubscriptionDetail>,
    // Relational links
    pub linked_account: Option<LinkedAccountPreview>,
    pub linked_services: Vec<LinkedServicePreview>,
    pub reminder_policy: Option<ReminderPolicyView>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CredentialDetail {
    pub service_name: String,
    pub service_domain: String,
    pub email_or_username: String,
    pub has_password: bool,
    pub has_totp: bool,
    pub recovery_notes: String,
    /// Always null in masked calls; populated ONLY when explicitly authorized via Allow Secret Read in MCP get_record.
    pub password_secret: Option<String>,
    pub totp_secret: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EsimDetail {
    pub phone_number_e164: String,
    pub carrier_name: String,
    pub iccid: Option<String>,
    pub eid: Option<String>,
    pub linked_account_id: Option<String>,
    pub plan_name: String,
    pub activated_at_utc: Option<i64>,
    pub expires_at_utc: Option<i64>,
    pub expiry_local_date: Option<String>,
    pub grace_days: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VpnProxyDetail {
    pub provider_name: String,
    pub protocol: Option<String>,
    pub endpoint_host: Option<String>,
    pub linked_account_id: Option<String>,
    pub plan_duration_days: Option<i64>,
    pub plan_duration_months: Option<i64>,
    pub started_at_utc: i64,
    pub expires_at_utc: i64,
    pub expiry_local_date: String,
    pub auto_renew: bool,
    pub has_config_secret: bool,
    pub config_secret: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SubscriptionDetail {
    pub vendor_name: String,
    pub linked_account_id: Option<String>,
    pub plan_duration_months: Option<i64>,
    pub billing_cycle_days: Option<i64>,
    pub started_at_utc: i64,
    pub expires_at_utc: i64,
    pub expiry_local_date: String,
    pub auto_renew: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LinkedAccountPreview {
    pub id: String,
    pub service_name: String,
    pub email_or_username: String,
    pub has_password: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReminderPolicyView {
    pub enabled: bool,
    pub lead_days: Option<Vec<i32>>,
    pub snoozed_until_utc: Option<i64>,
    pub dismissed_for_expiry_utc: Option<i64>,
    pub last_notified_tier_days: Option<i32>,
    pub last_notified_local_date: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpsertRecordRequest {
    pub record_id: Option<String>,
    pub record_type: RecordType,
    pub title: Option<String>,
    #[serde(default)]
    pub notes: Option<String>,
    #[serde(default)]
    pub tags: Option<Vec<String>>,
    #[serde(default)]
    pub match_by_title: bool,
    // Credential
    pub service_name: Option<String>,
    pub service_domain: Option<String>,
    pub email_or_username: Option<String>,
    pub password_secret: Option<String>,
    pub totp_secret: Option<String>,
    pub recovery_notes: Option<String>,
    // eSIM
    pub phone_number_e164: Option<String>,
    pub carrier_name: Option<String>,
    pub iccid: Option<String>,
    pub eid: Option<String>,
    pub plan_name: Option<String>,
    pub activated_at_utc: Option<i64>,
    pub grace_days: Option<i64>,
    // VPN / Proxy & Subscription
    pub provider_name: Option<String>,
    pub protocol: Option<String>,
    pub endpoint_host: Option<String>,
    pub plan_duration_days: Option<i64>,
    pub plan_duration_months: Option<i64>,
    pub billing_cycle_days: Option<i64>,
    pub started_at_utc: Option<i64>,
    pub expires_at_utc: Option<i64>,
    pub expiry_local_date: Option<String>,
    pub auto_renew: Option<bool>,
    pub config_secret: Option<String>,
    // Linking
    pub linked_account_id: Option<String>,
    pub linked_email: Option<String>,
    // Reminder override
    pub reminder_enabled: Option<bool>,
    pub lead_days: Option<Vec<i32>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ExpiryState {
    Active,
    Approaching,
    ExpiringToday,
    Expired,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExpiryQueueItem {
    pub record_id: String,
    pub record_type: RecordType,
    pub title: String,
    pub provider_name: String,
    pub linked_email: Option<String>,
    pub expires_at_utc: i64,
    pub expiry_local_date: String,
    pub days_remaining: i64,
    pub state: ExpiryState,
    pub reminder_enabled: bool,
    pub snoozed_until_utc: Option<i64>,
    pub dismissed: bool,
    pub plan_duration_months: Option<i64>,
    pub plan_duration_days: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum ExpiryAckAction {
    Renew {
        duration_months: Option<i64>,
        duration_days: Option<i64>,
        new_expiry_local_date: Option<String>,
    },
    Snooze {
        duration_hours: i64,
    },
    Dismiss,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReminderManifest {
    pub schema_version: u32,
    pub generation: u64,
    pub updated_at_utc: i64,
    pub global_lead_days: Vec<i32>,
    pub overdue_alert_enabled: bool,
    pub lockscreen_private: bool,
    pub items: Vec<ReminderManifestItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReminderManifestItem {
    pub record_id: String,
    pub record_type: String,
    pub expires_at_utc: i64,
    pub expiry_local_date: String,
    pub tier_days: Option<i32>,
    pub lead_days: Option<Vec<i32>>,
    pub snoozed_until_utc: Option<i64>,
    pub dismissed_for_expiry_utc: Option<i64>,
    pub last_notified_tier_days: Option<i32>,
    pub last_notified_local_date: Option<String>,
    pub next_trigger_utc: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LockedTrigger {
    pub record_id: String,
    pub record_type: String,
    pub tier_days: i32,
    pub days_remaining: i64,
    pub urgent: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LockedManifestEvalResult {
    pub triggers_to_fire: Vec<LockedTrigger>,
    pub updated_manifest_json: String,
    pub next_alarm_utc_ms: Option<i64>,
    pub lockscreen_private: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncConflictView {
    pub conflict_id: String,
    pub target_record_id: String,
    pub record_title: String,
    pub record_type: RecordType,
    pub canonical_key: Option<String>,
    pub incoming_payload_json: String,
    pub conflicting_fields: Vec<String>,
    pub client_id: String,
    pub detected_at_utc: i64,
    pub status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConflictResolutionRequest {
    pub conflict_id: String,
    /// "keep_local" | "accept_incoming" | "merge"
    pub resolution: String,
    /// For "merge", list of field names to accept from incoming payload
    #[serde(default)]
    pub accept_fields: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BridgePeersStore {
    pub schema_version: u32,
    pub nonce_window_floor_utc: i64,
    pub peers: Vec<BridgePeer>,
}

impl Default for BridgePeersStore {
    fn default() -> Self {
        Self {
            schema_version: 1,
            nonce_window_floor_utc: 0,
            peers: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BridgePeer {
    pub client_id: String,
    pub hmac_secret_b64: String,
    pub label: String,
    pub paired_at_utc: i64,
    pub last_seen_utc: Option<i64>,
    pub revoked: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "action")]
pub enum BridgePeerAction {
    Pair {
        label: String,
        now_utc_sec: i64,
        #[serde(default = "default_bridge_port")]
        port: u16,
    },
    Revoke {
        client_id: String,
    },
    List,
    AdvanceNonceFloor {
        now_utc_sec: i64,
    },
}

fn default_bridge_port() -> u16 {
    18492
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BridgeRequestContext {
    pub client_id: String,
    pub timestamp_utc: i64,
    pub nonce: String,
    pub signature_hex: String,
    pub body_sha256_hex: String,
    pub decrypted_peers_json: String,
    #[serde(default)]
    pub allow_secret_read_active: bool,
    #[serde(default)]
    pub allow_secret_read_ttl_sec: i64,
    pub now_utc_ms: i64,
    pub local_date_iso: String,
    pub local_offset_minutes: i32,
}
