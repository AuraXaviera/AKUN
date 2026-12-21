use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime};

use crate::error::{AkunError, AkunResult};

pub fn parse_iso_date(iso: &str) -> AkunResult<NaiveDate> {
    NaiveDate::parse_from_str(iso.trim(), "%Y-%m-%d").map_err(|_| {
        AkunError::InvalidRpcRequest(format!("Invalid ISO-8601 date '{}'; expected YYYY-MM-DD.", iso))
    })
}

pub fn format_iso_date(date: NaiveDate) -> String {
    date.format("%Y-%m-%d").to_string()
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

/// Gregorian month clamping:
/// - 2024-01-31 + 1m -> 2024-02-29
/// - 2025-01-31 + 1m -> 2025-02-28
/// - 2024-02-29 + 12m -> 2025-02-28
pub fn add_months_clamped(date: NaiveDate, months: i64) -> NaiveDate {
    let total_months = (date.year() as i64) * 12 + (date.month0() as i64) + months;
    let target_year = total_months.div_euclid(12) as i32;
    let target_month = (total_months.rem_euclid(12) as u32) + 1;
    let max_day = days_in_month(target_year, target_month);
    let clamped_day = date.day().min(max_day);
    NaiveDate::from_ymd_opt(target_year, target_month, clamped_day)
        .expect("clamped Gregorian date is always valid")
}

pub fn add_days(date: NaiveDate, days: i64) -> NaiveDate {
    date + Duration::days(days)
}

pub fn utc_ms_to_local_date(utc_ms: i64, local_offset_minutes: i32) -> NaiveDate {
    let local_ms = utc_ms + (local_offset_minutes as i64) * 60_000;
    let secs = local_ms.div_euclid(1000);
    let dt = chrono::DateTime::from_timestamp(secs, 0)
        .unwrap_or_else(|| chrono::DateTime::from_timestamp(0, 0).unwrap());
    dt.date_naive()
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
