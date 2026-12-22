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
    pub has_recovery_notes: bool,
    /// Empty in masked calls, because recovery codes are as sensitive as the password.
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

impl UpsertRecordRequest {
    /// Fills every omitted (`None`) field from the stored record, so an edit that does not know
    /// about a field can never erase it. Send an empty string to clear a text field.
    pub fn merged_over(&self, d: &RecordDetail) -> Self {
        let mut m = self.clone();
        let blank = |v: &Option<String>| v.as_deref().is_none_or(|s| s.trim().is_empty());

        m.title = m.title.or_else(|| Some(d.title.clone()));
        m.notes = m.notes.or_else(|| Some(d.notes.clone()));
        m.tags = m.tags.or_else(|| Some(d.tags.clone()));
        m.match_by_title |= d.record_type == RecordType::Note && d.canonical_key.is_some();

        if let Some(c) = &d.credential {
            m.service_name = m.service_name.or_else(|| Some(c.service_name.clone()));
            m.service_domain = m.service_domain.or_else(|| Some(c.service_domain.clone()));
            m.email_or_username = m.email_or_username.or_else(|| Some(c.email_or_username.clone()));
            m.password_secret = m.password_secret.or_else(|| c.password_secret.clone());
            m.totp_secret = m.totp_secret.or_else(|| c.totp_secret.clone());
            m.recovery_notes = m.recovery_notes.or_else(|| Some(c.recovery_notes.clone()));
        }

        let mut stored_start = None;
        let mut stored_expiry: (Option<i64>, Option<String>) = (None, None);
        let mut stored_link = None;
        let mut stored_durations = (None, None, None);
        if let Some(e) = &d.esim {
            m.phone_number_e164 = m.phone_number_e164.or_else(|| Some(e.phone_number_e164.clone()));
            m.carrier_name = m.carrier_name.or_else(|| Some(e.carrier_name.clone()));
            m.iccid = m.iccid.or_else(|| e.iccid.clone());
            m.eid = m.eid.or_else(|| e.eid.clone());
            m.plan_name = m.plan_name.or_else(|| Some(e.plan_name.clone()));
            m.activated_at_utc = m.activated_at_utc.or(e.activated_at_utc);
            m.grace_days = m.grace_days.or(Some(e.grace_days));
            stored_expiry = (e.expires_at_utc, e.expiry_local_date.clone());
            stored_link = e.linked_account_id.clone();
        }
        if let Some(v) = &d.vpn_proxy {
            m.provider_name = m.provider_name.or_else(|| Some(v.provider_name.clone()));
            m.protocol = m.protocol.or_else(|| v.protocol.clone());
            m.endpoint_host = m.endpoint_host.or_else(|| v.endpoint_host.clone());
            m.config_secret = m.config_secret.or_else(|| v.config_secret.clone());
            m.auto_renew = m.auto_renew.or(Some(v.auto_renew));
            stored_start = Some(v.started_at_utc);
            stored_expiry = (Some(v.expires_at_utc), Some(v.expiry_local_date.clone()));
            stored_link = v.linked_account_id.clone();
            stored_durations = (v.plan_duration_days, v.plan_duration_months, None);
        }
        if let Some(s) = &d.subscription {
            m.provider_name = m.provider_name.or_else(|| Some(s.vendor_name.clone()));
            m.auto_renew = m.auto_renew.or(Some(s.auto_renew));
            stored_start = Some(s.started_at_utc);
            stored_expiry = (Some(s.expires_at_utc), Some(s.expiry_local_date.clone()));
            stored_link = s.linked_account_id.clone();
            stored_durations = (None, s.plan_duration_months, s.billing_cycle_days);
        }
        m.started_at_utc = m.started_at_utc.or(stored_start);
        if m.linked_account_id.is_none() && m.linked_email.is_none() {
            m.linked_account_id = stored_link;
        }

        let has_duration = m.plan_duration_days.is_some()
            || m.plan_duration_months.is_some()
            || m.billing_cycle_days.is_some();
        // A blank date clears the optional eSIM expiry. Plans always need one, so keep theirs.
        let clears_expiry = m.expiry_local_date.is_some()
            && blank(&m.expiry_local_date)
            && d.record_type == RecordType::Esim;
        if m.expires_at_utc.is_none() && !clears_expiry {
            if blank(&m.expiry_local_date) && !has_duration {
                (m.expires_at_utc, m.expiry_local_date) = stored_expiry;
            } else if m.expiry_local_date == stored_expiry.1 {
                m.expires_at_utc = stored_expiry.0;
            }
        }
        if !has_duration {
            (m.plan_duration_days, m.plan_duration_months, m.billing_cycle_days) = stored_durations;
        }

        if let Some(p) = &d.reminder_policy {
            m.reminder_enabled = m.reminder_enabled.or(Some(p.enabled));
            m.lead_days = m.lead_days.or_else(|| p.lead_days.clone());
        }
        m
    }

    /// Stores cleared optional text as absent instead of as an empty string.
    pub fn drop_blank_optionals(&mut self) {
        for f in [
            &mut self.iccid,
            &mut self.eid,
            &mut self.protocol,
            &mut self.endpoint_host,
            &mut self.expiry_local_date,
        ] {
            if f.as_deref().is_some_and(|s| s.trim().is_empty()) {
                *f = None;
            }
        }
        // Whitespace can be a legitimate part of a secret, so only truly empty ones are dropped.
        for f in [
            &mut self.password_secret,
            &mut self.totp_secret,
            &mut self.config_secret,
        ] {
            if f.as_deref() == Some("") {
                *f = None;
            }
        }
    }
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

/// A queued PC write that could not be applied during unlock.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RejectedSyncOpView {
    pub reject_id: String,
    pub op: String,
    pub label: String,
    pub error_message: String,
    pub client_id: String,
    pub received_at_utc: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConflictResolutionRequest {
    /// `conflict_id` of a sync conflict, or `reject_id` for the two `*_rejected` resolutions.
    pub conflict_id: String,
    /// "keep_local" | "accept_incoming" | "merge" | "discard_rejected" | "save_rejected_as_note"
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
