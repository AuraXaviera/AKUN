use crate::error::{AkunError, AkunResult};
use crate::expiry::calendar::{
    add_days, days_remaining, format_iso_date, local_date_to_utc_ms, parse_iso_date,
    utc_ms_to_local_date,
};
use crate::model::{ExpiryState, LockedManifestEvalResult, LockedTrigger, ReminderManifest};

pub const DEFAULT_LEAD_DAYS: [i32; 5] = [30, 7, 3, 1, 0];

pub fn classify_expiry_state(days_left: i64, lead_days: &[i32]) -> ExpiryState {
    if days_left < 0 {
        ExpiryState::Expired
    } else if days_left == 0 {
        ExpiryState::ExpiringToday
    } else {
        let max_lead = lead_days.iter().copied().max().unwrap_or(30) as i64;
        if days_left <= max_lead {
            ExpiryState::Approaching
        } else {
            ExpiryState::Active
        }
    }
}

/// Finds the smallest tier T in `lead_days` such that `days_left <= T`.
/// For overdue items (`days_left < 0`), returns `Some(-1)` only if `overdue_alert_enabled` is true
/// (or `Some(0)` if `0` has never been notified yet).
pub fn matching_tier(
    days_left: i64,
    lead_days: &[i32],
    overdue_alert_enabled: bool,
    last_notified_tier_days: Option<i32>,
) -> Option<i32> {
    if days_left < 0 {
        if last_notified_tier_days.map(|t| t > 0).unwrap_or(true) && lead_days.contains(&0) {
            return Some(0);
        }
        if overdue_alert_enabled {
            return Some(-1);
        }
        return None;
    }

    lead_days
        .iter()
        .copied()
        .filter(|&t| t >= 0 && days_left <= (t as i64))
        .min()
}

pub fn compute_next_trigger_utc(
    expiry_local_date: &str,
    today_local_date: &str,
    lead_days: &[i32],
    snoozed_until_utc: Option<i64>,
    dismissed_for_expiry_utc: Option<i64>,
    expires_at_utc: i64,
    last_notified_tier_days: Option<i32>,
    local_offset_minutes: i32,
    now_utc_ms: i64,
) -> Option<i64> {
    if dismissed_for_expiry_utc == Some(expires_at_utc) {
        return None;
    }
    if let Some(snooze_ts) = snoozed_until_utc {
        if snooze_ts > now_utc_ms {
            return Some(snooze_ts);
        }
    }
    let exp_date = parse_iso_date(expiry_local_date).ok()?;
    let today = parse_iso_date(today_local_date).ok()?;
    let mut sorted: Vec<i32> = lead_days.iter().copied().filter(|&t| t >= 0).collect();
    sorted.sort_unstable_by(|a, b| b.cmp(a)); // descending: 30, 7, 3, 1, 0

    for tier in sorted {
        if let Some(last_t) = last_notified_tier_days {
            if tier >= last_t {
                continue;
            }
        }
        let trigger_date = add_days(exp_date, -(tier as i64));
        let candidate_date = if trigger_date < today { today } else { trigger_date };
        let trigger_ms = local_date_to_utc_ms(candidate_date, 9, local_offset_minutes);
        return Some(trigger_ms.max(now_utc_ms));
    }
    None
}

/// Stateless locked-mode manifest evaluation called via JNI `nativeEvaluateLockedManifest`.
/// Kotlin never duplicates expiry math; this function owns tier calculation, dedup, and next alarm.
pub fn evaluate_locked_manifest(
    manifest_json: &str,
    local_date_iso: &str,
    local_offset_minutes: i32,
    now_utc_ms: i64,
) -> AkunResult<LockedManifestEvalResult> {
    let mut manifest: ReminderManifest = serde_json::from_str(manifest_json).map_err(|_| {
        AkunError::InvalidRpcRequest("Malformed reminder_manifest.json payload.".into())
    })?;
    let today = parse_iso_date(local_date_iso)?;
    let today_str = format_iso_date(today);

    let mut triggers_to_fire = Vec::new();
    let mut next_alarm_utc_ms: Option<i64> = None;
    let mut mutated = false;

    for item in &mut manifest.items {
        if item.dismissed_for_expiry_utc == Some(item.expires_at_utc) {
            item.next_trigger_utc = None;
            continue;
        }
        if let Some(snooze_ts) = item.snoozed_until_utc {
            if now_utc_ms < snooze_ts {
                item.next_trigger_utc = Some(snooze_ts);
                next_alarm_utc_ms = match next_alarm_utc_ms {
                    Some(cur) => Some(cur.min(snooze_ts)),
                    None => Some(snooze_ts),
                };
                continue;
            }
        }

        let exp_date = match parse_iso_date(&item.expiry_local_date) {
            Ok(d) => d,
            Err(_) => utc_ms_to_local_date(item.expires_at_utc, local_offset_minutes),
        };
        let d_left = days_remaining(exp_date, today);
        let tiers = item
            .lead_days
            .as_deref()
            .unwrap_or(&manifest.global_lead_days);

        if let Some(tier) = matching_tier(
            d_left,
            tiers,
            manifest.overdue_alert_enabled,
            item.last_notified_tier_days,
        ) {
            let should_fire = if tier == -1 {
                item.last_notified_local_date.as_deref() != Some(today_str.as_str())
            } else {
                match item.last_notified_tier_days {
                    None => true,
                    Some(prev) => tier < prev,
                }
            };

            if should_fire {
                triggers_to_fire.push(LockedTrigger {
                    record_id: item.record_id.clone(),
                    record_type: item.record_type.clone(),
                    tier_days: tier,
                    days_remaining: d_left,
                    urgent: d_left <= 3,
                });
                item.tier_days = Some(tier);
                item.last_notified_tier_days = Some(tier);
                item.last_notified_local_date = Some(today_str.clone());
                item.snoozed_until_utc = None;
                mutated = true;
            }
        }

        let next_ts = compute_next_trigger_utc(
            &item.expiry_local_date,
            &today_str,
            tiers,
            item.snoozed_until_utc,
            item.dismissed_for_expiry_utc,
            item.expires_at_utc,
            item.last_notified_tier_days,
            local_offset_minutes,
            now_utc_ms,
        );
        item.next_trigger_utc = next_ts;
        if let Some(ts) = next_ts {
            next_alarm_utc_ms = match next_alarm_utc_ms {
                Some(cur) => Some(cur.min(ts)),
                None => Some(ts),
            };
        }
    }

    if mutated {
        manifest.generation = manifest.generation.saturating_add(1);
        manifest.updated_at_utc = now_utc_ms;
    }

    let updated_manifest_json = serde_json::to_string_pretty(&manifest)
        .map_err(|_| AkunError::StorageIoError("Failed to serialize reminder manifest.".into()))?;

    Ok(LockedManifestEvalResult {
        triggers_to_fire,
        updated_manifest_json,
        next_alarm_utc_ms,
        lockscreen_private: manifest.lockscreen_private,
    })
}
