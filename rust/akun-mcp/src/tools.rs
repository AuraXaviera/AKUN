use serde_json::{json, Value};

pub fn mcp_tools_list() -> Value {
    json!([
        {
            "name": "vault_status",
            "description": "Check AKUN Android vault lock status, bridge authentication state, pending sealed queue count, and pending conflict count.",
            "inputSchema": { "type": "object", "properties": {}, "additionalProperties": false }
        },
        {
            "name": "upsert_credential",
            "description": "Save or merge an email/username and password into AKUN. Performs Safe Non-Destructive Merge on empty local fields (such as link_esim stubs) and queues conflicts rather than silently overwriting.",
            "inputSchema": {
                "type": "object",
                "required": ["service_name", "email_or_username"],
                "properties": {
                    "idempotency_key": { "type": "string", "description": "Optional. Use a new value for every intended change; reuse it only to retry the same call." },
                    "service_name": { "type": "string" },
                    "service_domain": { "type": "string" },
                    "email_or_username": { "type": "string" },
                    "password_secret": { "type": ["string", "null"] },
                    "totp_secret": { "type": ["string", "null"] },
                    "recovery_notes": { "type": "string" },
                    "notes": { "type": "string" },
                    "tags": { "type": "array", "items": { "type": "string" } },
                    "base_revision": { "type": "integer" },
                    "record_id": { "type": "string" }
                }
            }
        },
        {
            "name": "link_esim",
            "description": "Record an eSIM phone number (for example by.U) and link it to its associated Gmail or account credential (auto-stubbing the credential if missing).",
            "inputSchema": {
                "type": "object",
                "required": ["phone_number_e164", "carrier_name"],
                "properties": {
                    "idempotency_key": { "type": "string", "description": "Optional. Use a new value for every intended change; reuse it only to retry the same call." },
                    "phone_number_e164": { "type": "string", "description": "International format with country code, for example +628515550199." },
                    "carrier_name": { "type": "string" },
                    "linked_email": { "type": "string" },
                    "iccid": { "type": "string" },
                    "eid": { "type": "string" },
                    "plan_name": { "type": "string" },
                    "activated_at_utc": { "type": "integer" },
                    "expires_at_utc": { "type": "integer" },
                    "expiry_local_date": { "type": "string" },
                    "grace_days": { "type": "integer" },
                    "notes": { "type": "string" },
                    "record_id": { "type": "string" },
                    "base_revision": { "type": "integer" }
                }
            }
        },
        {
            "name": "upsert_subscription",
            "description": "Save a VPN/Proxy plan (for example Ghost VPN) or general subscription linked to an account email with duration or expiry date for local Android expiry reminders.",
            "inputSchema": {
                "type": "object",
                "required": ["kind", "provider_name", "started_at_utc"],
                "properties": {
                    "idempotency_key": { "type": "string", "description": "Optional. Use a new value for every intended change; reuse it only to retry the same call." },
                    "kind": { "type": "string", "enum": ["vpn_proxy", "subscription"] },
                    "provider_name": { "type": "string" },
                    "linked_email": { "type": "string" },
                    "protocol": { "type": "string" },
                    "endpoint_host": { "type": "string" },
                    "started_at_utc": { "type": "integer" },
                    "expires_at_utc": { "type": "integer" },
                    "expiry_local_date": { "type": "string" },
                    "duration_days": { "type": "integer" },
                    "duration_months": { "type": "integer" },
                    "auto_renew": { "type": "boolean" },
                    "config_secret": { "type": "string" },
                    "lead_days": { "type": "array", "items": { "type": "integer" } },
                    "notes": { "type": "string" },
                    "record_id": { "type": "string" },
                    "base_revision": { "type": "integer" }
                }
            }
        },
        {
            "name": "upsert_note",
            "description": "Save an encrypted personal note into AKUN.",
            "inputSchema": {
                "type": "object",
                "required": ["title", "body"],
                "properties": {
                    "idempotency_key": { "type": "string", "description": "Optional. Use a new value for every intended change; reuse it only to retry the same call." },
                    "record_id": { "type": "string" },
                    "title": { "type": "string" },
                    "body": { "type": "string" },
                    "tags": { "type": "array", "items": { "type": "string" } },
                    "match_by_title": { "type": "boolean" },
                    "base_revision": { "type": "integer" }
                }
            }
        },
        {
            "name": "list_records",
            "description": "Search and list masked records when the vault is unlocked (never returns plaintext passwords).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "record_type": { "type": "string", "enum": ["note", "credential", "esim", "vpn_proxy", "subscription"] },
                    "query": { "type": "string" },
                    "tag": { "type": "string" },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                    "offset": { "type": "integer" }
                }
            }
        },
        {
            "name": "get_record",
            "description": "Retrieve full metadata and linked records for a single record when unlocked. Setting include_secrets=true requires the user's temporary Allow Secret Read toggle to be ON in AKUN.",
            "inputSchema": {
                "type": "object",
                "required": ["record_id"],
                "properties": {
                    "record_id": { "type": "string" },
                    "include_secrets": { "type": "boolean" }
                }
            }
        },
        {
            "name": "list_expiring",
            "description": "List tracked VPNs, proxies, eSIMs, and subscriptions expiring within days_ahead (default 30) when the vault is unlocked.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "days_ahead": { "type": "integer" }
                }
            }
        },
        {
            "name": "batch_sync",
            "description": "Auto-save up to 100 emails, passwords, eSIMs, VPNs, and notes in one idempotent batch (works both unlocked and locked via X25519 sealed inbox).",
            "inputSchema": {
                "type": "object",
                "required": ["batch_idempotency_key", "items"],
                "properties": {
                    "batch_idempotency_key": { "type": "string" },
                    "items": {
                        "type": "array",
                        "minItems": 1,
                        "maxItems": 100,
                        "items": {
                            "type": "object",
                            "required": ["op", "params"],
                            "properties": {
                                "op": { "type": "string", "enum": ["upsert_credential", "link_esim", "upsert_subscription", "upsert_note"] },
                                "params": { "type": "object" }
                            }
                        }
                    }
                }
            }
        }
    ])
}
