//! Per-client HTTP 429 cooldown. No background jobs, request data or shared account state.
use crate::{model::Result, ApiError};
use reqwest::header::{HeaderMap, DATE, RETRY_AFTER};
use std::{
    sync::Mutex,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

#[derive(Default)]
pub(crate) struct Cooldown(Mutex<Option<(Instant, Duration)>>);

impl Cooldown {
    /// A caller can be cancelled without an outstanding timer or queued request to release.
    pub(crate) fn check(&self) -> Result<()> {
        let state = self.0.lock().map_err(|_| ApiError::Network)?;
        if state.is_some_and(|(since, wait)| since.elapsed() < wait) {
            return Err(ApiError::RateLimited);
        }
        Ok(())
    }

    /// Convert absolute dates at receipt only. A later wall-clock change cannot shorten a wait.
    pub(crate) fn observe(&self, headers: &HeaderMap) -> Result<()> {
        let wall = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let wait = retry_delay(headers, wall);
        let mut state = self.0.lock().map_err(|_| ApiError::Network)?;
        extend(&mut state, Instant::now(), wait);
        Ok(())
    }
}

/// Never add an untrusted duration to Instant. The maximum accepted delay may exceed the
/// platform's representable clock range. A late, shorter response cannot release a longer limit.
fn extend(state: &mut Option<(Instant, Duration)>, now: Instant, wait: Duration) {
    let remaining = state.map_or(Duration::ZERO, |(since, prior)| {
        prior.saturating_sub(now.saturating_duration_since(since))
    });
    *state = Some((now, remaining.max(wait)));
}

fn retry_delay(headers: &HeaderMap, wall: u64) -> Duration {
    let server = headers
        .get(DATE)
        .and_then(|value| value.to_str().ok())
        .and_then(|date| http_date(date, wall))
        .unwrap_or(wall);
    let seconds = headers
        .get_all(RETRY_AFTER)
        .iter()
        .filter_map(|value| {
            let raw = value.to_str().ok()?.trim();
            if !raw.is_empty() && raw.bytes().all(|b| b.is_ascii_digit()) {
                Some(raw.parse::<u64>().unwrap_or(u64::MAX))
            } else {
                http_date(raw, server).map(|target| target.saturating_sub(server))
            }
        })
        .max()
        .unwrap_or(1);
    Duration::from_secs(seconds)
}

/// HTTP dates are UTC. Accept IMF-fixdate and the two legacy HTTP-date forms without a
/// locale or timezone database. Invalid calendar dates must not silently roll into next month.
fn http_date(raw: &str, reference: u64) -> Option<u64> {
    fn digits(raw: &str, width: usize) -> Option<u64> {
        if raw.len() != width || !raw.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        raw.parse().ok()
    }
    fn year_start(year: u64) -> u64 {
        let y = year - 1;
        365 * y + y / 4 - y / 100 + y / 400
    }
    if raw.len() > 40 || !raw.is_ascii() {
        return None;
    }
    let parts = raw.split_ascii_whitespace().collect::<Vec<_>>();
    let (weekday, day, month, year, clock, long) = match parts.as_slice() {
        [w, d, m, y, t, "GMT"] => (
            w.strip_suffix(',')?,
            digits(d, 2)?,
            *m,
            digits(y, 4)?,
            *t,
            false,
        ),
        [w, date, t, "GMT"] => {
            let (d, rest) = date.split_once('-')?;
            let (m, y) = rest.split_once('-')?;
            let mut year = 1900 + digits(y, 2)?;
            // RFC 850's two-digit year refers to the latest year at most 50 years ahead.
            while year < 9900 && year_start(year + 50) <= year_start(1970) + reference / 86400 {
                year += 100;
            }
            (w.strip_suffix(',')?, digits(d, 2)?, m, year, *t, true)
        }
        [w, m, d, t, y] if d.len() <= 2 => (*w, digits(d, d.len())?, *m, digits(y, 4)?, *t, false),
        _ => return None,
    };
    if year < 1970 || clock.len() != 8 {
        return None;
    }
    let month = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ]
    .iter()
    .position(|m| *m == month)?;
    let leap = year.is_multiple_of(400) || year.is_multiple_of(4) && !year.is_multiple_of(100);
    let lengths = [
        31,
        28 + u64::from(leap),
        31,
        30,
        31,
        30,
        31,
        31,
        30,
        31,
        30,
        31,
    ];
    if day == 0 || day > lengths[month] {
        return None;
    }
    let days = year_start(year) - year_start(1970) + lengths[..month].iter().sum::<u64>() + day - 1;
    let expected = [
        "Thursday",
        "Friday",
        "Saturday",
        "Sunday",
        "Monday",
        "Tuesday",
        "Wednesday",
    ][(days % 7) as usize];
    if weekday != if long { expected } else { &expected[..3] } {
        return None;
    }
    let (h, rest) = clock.split_once(':')?;
    let (m, s) = rest.split_once(':')?;
    let (h, m, s) = (digits(h, 2)?, digits(m, 2)?, digits(s, 2)?);
    if h > 23 || m > 59 || s > 59 {
        return None;
    }
    Some(days * 86400 + h * 3600 + m * 60 + s)
}

#[cfg(test)]
mod tests {
    use super::*;
    use reqwest::header::HeaderValue;

    fn headers(value: &str) -> HeaderMap {
        let mut fields = HeaderMap::new();
        fields.insert(RETRY_AFTER, HeaderValue::from_str(value).unwrap());
        fields
    }

    #[test]
    fn long_and_repeated_limits_are_never_shortened_or_added_to_an_instant() {
        let mut fields = headers("300");
        assert_eq!(retry_delay(&fields, 0).as_secs(), 300);
        fields.append(
            RETRY_AFTER,
            HeaderValue::from_static("99999999999999999999999"),
        );
        fields.append(RETRY_AFTER, HeaderValue::from_static("2"));
        assert_eq!(retry_delay(&fields, 0).as_secs(), u64::MAX);
        let cooldown = Cooldown::default();
        assert_eq!(cooldown.check(), Ok(()));
        cooldown.observe(&fields).unwrap();
        cooldown.observe(&headers("0")).unwrap();
        assert_eq!(cooldown.check(), Err(ApiError::RateLimited));
    }

    #[test]
    fn http_dates_prefer_server_time_and_support_legacy_formats() {
        let now = 784_111_777;
        for target in [
            "Sun, 06 Nov 1994 08:54:37 GMT",
            "Sunday, 06-Nov-94 08:54:37 GMT",
            "Sun Nov  6 08:54:37 1994",
        ] {
            let mut fields = headers(target);
            assert_eq!(retry_delay(&fields, now).as_secs(), 300);
            fields.insert(
                DATE,
                HeaderValue::from_static("Sun, 06 Nov 1994 08:49:37 GMT"),
            );
            assert_eq!(retry_delay(&fields, now + 600).as_secs(), 300);
            assert_eq!(retry_delay(&fields, now - 600).as_secs(), 300);
        }
        assert_eq!(
            http_date("Thu, 29 Feb 2024 04:05:06 GMT", now),
            Some(1_709_179_506)
        );
        assert_eq!(
            http_date("Mon, 01 Mar 2100 00:00:00 GMT", now),
            Some(4_107_542_400)
        );
        let past = headers("Sun, 06 Nov 1994 08:49:37 GMT");
        assert_eq!(retry_delay(&past, now + 300), Duration::ZERO);
        assert_eq!(retry_delay(&headers("0"), now), Duration::ZERO);
    }

    #[test]
    fn invalid_or_missing_hints_keep_the_existing_short_fallback() {
        let fallback = Duration::from_secs(1);
        assert_eq!(retry_delay(&HeaderMap::new(), 0), fallback);
        for value in [
            "",
            " ",
            "-5",
            "+3600",
            "later",
            "3.5",
            "Sun, 06 Nov 1994 25:00:00 GMT",
            "Sun, 06 Nov 1994 08:49:37 PST",
            "Mon, 29 Feb 2100 00:00:00 GMT",
            "Thu, 30 Feb 2024 04:05:06 GMT",
            "Sun, 06 Nov 0000 08:54:37 GMT",
        ] {
            assert_eq!(retry_delay(&headers(value), 0), fallback);
        }
        let mut malformed = HeaderMap::new();
        malformed.insert(RETRY_AFTER, HeaderValue::from_bytes(&[0x80]).unwrap());
        assert_eq!(retry_delay(&malformed, 0), fallback);
    }

    #[test]
    fn late_responses_compare_only_the_remaining_monotonic_time() {
        let start = Instant::now();
        let mut state = None;
        extend(&mut state, start, Duration::from_secs(300));
        extend(
            &mut state,
            start + Duration::from_secs(90),
            Duration::from_secs(5),
        );
        assert_eq!(state.unwrap().1.as_secs(), 210);
        extend(
            &mut state,
            start + Duration::from_secs(100),
            Duration::from_secs(230),
        );
        assert_eq!(state.unwrap().1.as_secs(), 230);
        extend(&mut state, start + Duration::from_secs(340), Duration::ZERO);
        assert_eq!(state.unwrap().1, Duration::ZERO);
    }
}
