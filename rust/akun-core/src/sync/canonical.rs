use crate::error::{AkunError, AkunResult};

pub fn normalize_whitespace(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub fn normalize_lower(s: &str) -> String {
    normalize_whitespace(s).to_lowercase()
}

pub fn normalize_email_or_username(s: &str) -> String {
    normalize_lower(s)
}

pub fn email_host(email: &str) -> Option<String> {
    let norm = normalize_email_or_username(email);
    let (_, host) = norm.split_once('@')?;
    let host = host.trim();
    if host.is_empty() {
        None
    } else {
        Some(host.to_string())
    }
}

/// Reduces a website, app origin, or service label to a comparable lowercase host.
fn normalize_host(raw: &str) -> String {
    let lower = normalize_lower(raw);
    let (scheme, rest) = lower.split_once("://").unwrap_or(("", &lower));
    // Plain labels such as "Amazon Web Services" are not hosts, so keep them whole.
    if scheme.is_empty() && rest.contains(' ') {
        return lower;
    }
    // Password exports identify Android apps as android://<signature>@<package>/, and the
    // base64 signature may contain '/'.
    let rest = if scheme == "android" {
        rest.rsplit_once('@').map_or(rest, |(_, pkg)| pkg)
    } else {
        rest
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = authority.rsplit_once('@').map_or(authority, |(_, h)| h);
    let host = host.split(':').next().unwrap_or("").trim();
    let host = host.strip_prefix("www.").unwrap_or(host);
    host.strip_prefix("accounts.").unwrap_or(host).to_string()
}

/// Resolves the service half of a credential key (04 § 4.2).
///
/// Without an explicit domain the service name decides. The email host must not: one mailbox is
/// normally the login for many unrelated services. The host is used only when the name refers to
/// the mailbox provider itself (for example "Outlook" with user@outlook.com).
pub fn normalize_domain_or_service(
    service_domain: &str,
    service_name: &str,
    email_or_username: &str,
) -> String {
    let mail_host = email_host(email_or_username);
    let mut host = normalize_host(service_domain);
    if host.is_empty() {
        host = normalize_host(service_name);
        if let Some(mail) = mail_host.as_deref() {
            let is_mail_provider = !host.is_empty()
                && mail
                    .strip_prefix(host.as_str())
                    .is_some_and(|rest| rest.starts_with('.'));
            if host.is_empty() || is_mail_provider {
                host = mail.to_string();
            }
        }
    }

    // Google/Gmail alias convergence rule (04 § 4.2)
    if mail_host.as_deref() == Some("gmail.com")
        && matches!(
            host.as_str(),
            "google" | "google.com" | "gmail.com" | "gmail" | "mail.google.com"
        )
    {
        return "gmail.com".to_string();
    }
    host
}

pub fn normalize_e164(phone: &str) -> AkunResult<String> {
    let cleaned: String = phone
        .chars()
        .filter(|c| !matches!(c, ' ' | '-' | '(' | ')' | '\t'))
        .collect();
    if !cleaned.starts_with('+') || cleaned.len() < 7 || !cleaned[1..].chars().all(|c| c.is_ascii_digit())
    {
        return Err(AkunError::InvalidRpcRequest(format!(
            "Phone number '{}' must be in E.164 format (for example +628515550199).",
            phone
        )));
    }
    Ok(cleaned)
}

pub fn credential_canonical_key(
    service_domain: &str,
    service_name: &str,
    email_or_username: &str,
) -> String {
    let norm_email = normalize_email_or_username(email_or_username);
    let norm_dom = normalize_domain_or_service(service_domain, service_name, &norm_email);
    format!("cred|{}|{}", norm_dom, norm_email)
}

pub fn esim_canonical_key(phone_e164: &str) -> AkunResult<String> {
    let e164 = normalize_e164(phone_e164)?;
    Ok(format!("esim|{}", e164))
}

pub fn vpn_canonical_key(provider_name: &str, linked_email_or_title: &str) -> String {
    format!(
        "vpn|{}|{}",
        normalize_lower(provider_name),
        normalize_lower(linked_email_or_title)
    )
}

pub fn subscription_canonical_key(vendor_name: &str, linked_email_or_title: &str) -> String {
    format!(
        "sub|{}|{}",
        normalize_lower(vendor_name),
        normalize_lower(linked_email_or_title)
    )
}

pub fn note_canonical_key(title: &str, match_by_title: bool) -> Option<String> {
    if match_by_title {
        Some(format!("note|{}", normalize_lower(title)))
    } else {
        None
    }
}

fn hash_parts(domain_tag: &[u8], parts: &[&str]) -> String {
    let mut hasher = blake3::Hasher::new();
    hasher.update(domain_tag);
    for p in parts {
        hasher.update(&(p.len() as u32).to_le_bytes());
        hasher.update(p.as_bytes());
    }
    hasher.finalize().to_hex().to_string()
}

pub fn hash_credential(
    service_name: &str,
    service_domain: &str,
    email_or_username: &str,
    password_secret: Option<&str>,
    totp_secret: Option<&str>,
    recovery_notes: &str,
    notes: &str,
) -> String {
    hash_parts(
        b"AKUN:CRED:v1\0",
        &[
            &normalize_whitespace(service_name),
            &normalize_domain_or_service(service_domain, service_name, email_or_username),
            &normalize_email_or_username(email_or_username),
            password_secret.unwrap_or(""),
            totp_secret.unwrap_or(""),
            recovery_notes.trim(),
            notes.trim(),
        ],
    )
}

#[allow(clippy::too_many_arguments)]
pub fn hash_esim(
    phone_number_e164: &str,
    carrier_name: &str,
    iccid: Option<&str>,
    eid: Option<&str>,
    linked_account_id: Option<&str>,
    plan_name: &str,
    activated_at_utc: Option<i64>,
    expires_at_utc: Option<i64>,
    expiry_local_date: Option<&str>,
    notes: &str,
) -> String {
    let act = activated_at_utc.map(|v| v.to_string()).unwrap_or_default();
    let exp = expires_at_utc.map(|v| v.to_string()).unwrap_or_default();
    hash_parts(
        b"AKUN:ESIM:v1\0",
        &[
            phone_number_e164.trim(),
            &normalize_whitespace(carrier_name),
            iccid.unwrap_or("").trim(),
            eid.unwrap_or("").trim(),
            linked_account_id.unwrap_or("").trim(),
            plan_name.trim(),
            &act,
            &exp,
            expiry_local_date.unwrap_or("").trim(),
            notes.trim(),
        ],
    )
}

#[allow(clippy::too_many_arguments)]
pub fn hash_vpn_proxy(
    provider_name: &str,
    protocol: Option<&str>,
    endpoint_host: Option<&str>,
    linked_account_id: Option<&str>,
    started_at_utc: i64,
    expires_at_utc: i64,
    expiry_local_date: &str,
    config_secret: Option<&str>,
    notes: &str,
) -> String {
    let started = started_at_utc.to_string();
    let expires = expires_at_utc.to_string();
    hash_parts(
        b"AKUN:VPN:v1\0",
        &[
            &normalize_whitespace(provider_name),
            protocol.unwrap_or("").trim(),
            endpoint_host.unwrap_or("").trim(),
            linked_account_id.unwrap_or("").trim(),
            &started,
            &expires,
            expiry_local_date.trim(),
            config_secret.unwrap_or(""),
            notes.trim(),
        ],
    )
}

#[allow(clippy::too_many_arguments)]
pub fn hash_subscription(
    vendor_name: &str,
    linked_account_id: Option<&str>,
    plan_duration_months: Option<i64>,
    billing_cycle_days: Option<i64>,
    started_at_utc: i64,
    expires_at_utc: i64,
    expiry_local_date: &str,
    auto_renew: bool,
    notes: &str,
) -> String {
    let months = plan_duration_months.map(|v| v.to_string()).unwrap_or_default();
    let cycle = billing_cycle_days.map(|v| v.to_string()).unwrap_or_default();
    let started = started_at_utc.to_string();
    let expires = expires_at_utc.to_string();
    let auto_r = if auto_renew { "1" } else { "0" };
    hash_parts(
        b"AKUN:SUB:v1\0",
        &[
            &normalize_whitespace(vendor_name),
            linked_account_id.unwrap_or("").trim(),
            &months,
            &cycle,
            &started,
            &expires,
            expiry_local_date.trim(),
            auto_r,
            notes.trim(),
        ],
    )
}

pub fn hash_note(title: &str, notes: &str, tags_json: &str) -> String {
    hash_parts(
        b"AKUN:NOTE:v1\0",
        &[title.trim(), notes.trim(), tags_json.trim()],
    )
}
