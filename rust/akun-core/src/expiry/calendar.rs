use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime};

use crate::error::{AkunError, AkunResult};

pub const MAX_DURATION_MONTHS: i64 = 1_200; // 100 years
pub const MAX_DURATION_DAYS: i64 = 36_525; // 100 years
const MIN_YEAR: i32 = 1970;
const MAX_YEAR: i32 = 9999;
const MAX_UTC_MS: i64 = 253_402_300_799_999; // 9999-12-31T23:59:59.999Z

fn in_supported_range(date: NaiveDate) -> bool {
    (MIN_YEAR..=MAX_YEAR).contains(&date.year())
}

pub fn parse_iso_date(iso: &str) -> AkunResult<NaiveDate> {
    NaiveDate::parse_from_str(iso.trim(), "%Y-%m-%d")
        .ok()
        .filter(|d| in_supported_range(*d))
        .ok_or_else(|| {
            AkunError::InvalidRpcRequest(format!(
                "Invalid ISO-8601 date '{}'; expected YYYY-MM-DD.",
                iso
            ))
        })
}

pub fn format_iso_date(date: NaiveDate) -> String {
    date.format("%Y-%m-%d").to_string()
}

/// Rejects timestamps outside 1970..=9999 so later date math cannot overflow.
pub fn validate_utc_ms(field: &str, value: i64) -> AkunResult<()> {
    if (0..=MAX_UTC_MS).contains(&value) {
        Ok(())
    } else {
        Err(AkunError::InvalidRpcRequest(format!(
            "{} must be a UTC timestamp in milliseconds.",
            field
        )))
    }
}

pub fn is_leap_year(year: i32) -> bool {
    (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
}

pub fn days_in_month(year: i32, month: u32) -> u32 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if is_leap_year(year) {
                29
            } else {
                28
            }
        }
        _ => 30,
    }
}

fn out_of_range() -> AkunError {
    AkunError::InvalidRpcRequest("Duration or date is outside the supported range.".into())
}

/// Gregorian month clamping:
/// - 2024-01-31 + 1m -> 2024-02-29
/// - 2025-01-31 + 1m -> 2025-02-28
/// - 2024-02-29 + 12m -> 2025-02-28
pub fn add_months_clamped(date: NaiveDate, months: i64) -> AkunResult<NaiveDate> {
    let total_months = months
        .checked_add((date.year() as i64) * 12 + (date.month0() as i64))
        .ok_or_else(out_of_range)?;
    let target_year =
        i32::try_from(total_months.div_euclid(12)).map_err(|_| out_of_range())?;
    let target_month = (total_months.rem_euclid(12) as u32) + 1;
    let clamped_day = date.day().min(days_in_month(target_year, target_month));
    NaiveDate::from_ymd_opt(target_year, target_month, clamped_day)
        .filter(|d| in_supported_range(*d))
        .ok_or_else(out_of_range)
}

pub fn add_days(date: NaiveDate, days: i64) -> AkunResult<NaiveDate> {
    Duration::try_days(days)
        .and_then(|d| date.checked_add_signed(d))
        .filter(|d| in_supported_range(*d))
        .ok_or_else(out_of_range)
}

pub fn utc_ms_to_local_date(utc_ms: i64, local_offset_minutes: i32) -> NaiveDate {
    let local_ms = utc_ms.saturating_add((local_offset_minutes as i64) * 60_000);
    let secs = local_ms.div_euclid(1000);
    chrono::DateTime::from_timestamp(secs, 0)
        .unwrap_or_default()
        .date_naive()
}

/// Converts a local calendar date (at 09:00 local morning reminder anchor or 00:00 local) to UTC ms.
pub fn local_date_to_utc_ms(date: NaiveDate, hour: u32, local_offset_minutes: i32) -> i64 {
    let dt: NaiveDateTime = date.and_hms_opt(hour, 0, 0).expect("valid hms");
    let local_utc_ms = dt.and_utc().timestamp_millis();
    local_utc_ms - (local_offset_minutes as i64) * 60_000
}

pub fn days_remaining(expiry_local: NaiveDate, today_local: NaiveDate) -> i64 {
    (expiry_local - today_local).num_days()
}
