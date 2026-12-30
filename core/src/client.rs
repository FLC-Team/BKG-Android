use crate::{
    account_actions::{self, PROFILE, UPDATE_PROFILE},
    account_protocol::{account_field, CloudEnvelope},
    cooldown::Cooldown,
    covers::IMAGES,
    discovery::AUDIO_RELATED,
    model::Result,
    normalize::number,
    personal::{DAILY_HISTORY, FOR_YOU},
    playlists,
    quality::PRIVILEGE,
    registration::{Installation, REGISTER},
    session::{self, Account, QR_CHECK, QR_CODE},
    ApiError,
};
use reqwest::{redirect::Policy, Client, StatusCode};
use serde_json::Value;
use std::{
    collections::BTreeMap,
    sync::Arc,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

const MAX_BYTES: usize = 4 * 1024 * 1024;
pub(crate) const APP_ID: u32 = 1005;
pub(crate) const CLIENT_VERSION: u32 = 20489;
pub(crate) const CATALOGUE_GRANT: &str = "/v5/url";
const CLOUD_GRANT: &str = "/bsstrackercdngz/v2/query_musicclound_url";
const QUICK_FAILURE_WINDOW: Duration = Duration::from_secs(3);

pub(crate) fn is_write(path: &str) -> bool {
    playlists::is_write(path) || account_actions::is_write(path)
}

/// Give an explicit recovery a separate connection pool with the same transport
/// policy as the installation client. Only the playback service budgets retries.
pub(crate) fn playback_http() -> Option<Client> {
    Client::builder()
        .redirect(Policy::none())
        .retry(reqwest::retry::never())
        .https_only(true)
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_millis(7500))
        .user_agent("Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi")
        .build()
        .ok()
}

/// One immutable visitor identity per installation. This client never borrows a desktop session.
#[derive(uniffi::Object)]
pub struct BkClient {
    pub(crate) http: Option<Client>,
    pub(crate) mid: String,
    pub(crate) installation: Installation,
    pub(crate) retry_at: Cooldown,
    pub(crate) catalogue_retry_at: Cooldown,
    pub(crate) cloud_retry_at: Cooldown,
    pub(crate) account: Option<Account>,
}

#[uniffi::export]
impl BkClient {
    /// Use the same UUID on each cold start and after upgrade.
    #[uniffi::constructor]
    pub fn new(device_id: String) -> Arc<Self> {
        let guid = format!("{:x}", md5::compute(&device_id));
        let mid = u128::from_be_bytes(md5::compute(&guid).0).to_string();
        Arc::new(Self {
            http: playback_http(),
            mid,
            installation: Installation::new(&device_id, guid),
            retry_at: Cooldown::default(),
            catalogue_retry_at: Cooldown::default(),
            cloud_retry_at: Cooldown::default(),
            account: None,
        })
    }
}

/// Reproduce the desktop request contract with the exact serialized body sent on the wire.
fn sign(params: &BTreeMap<String, String>, body: &str, salt: &str) -> String {
    let mut digest = md5::Context::new();
    digest.consume(salt);
    for (key, value) in params {
        digest.consume(key);
        digest.consume("=");
        digest.consume(value);
    }
    digest.consume(body);
    digest.consume(salt);
    format!("{:x}", digest.finalize())
}

impl BkClient {
    fn grant_cooldown(&self, path: &str) -> Option<&Cooldown> {
        match path {
            CATALOGUE_GRANT => Some(&self.catalogue_retry_at),
            CLOUD_GRANT => Some(&self.cloud_retry_at),
            _ => None,
        }
    }

    /// A preload and a later transport command use different jobs but the same client.
    /// Apply the global limit first, then only the selected source's temporary backoff.
    pub(crate) fn check_cooldown(&self, path: &str) -> Result<()> {
        self.retry_at.check()?;
        if let Some(wait) = self.grant_cooldown(path) {
            wait.check()?;
        }
        Ok(())
    }

    /// Observe the server's wait at receipt, even if the caller is cancelled before
    /// reading the body. A simultaneous challenge still wins for this response.
    fn receive_status(
        &self,
        path: &str,
        status: StatusCode,
        headers: &reqwest::header::HeaderMap,
    ) -> Result<()> {
        if status == StatusCode::TOO_MANY_REQUESTS {
            self.retry_at.observe(headers)?;
        } else if matches!(
            status,
            StatusCode::REQUEST_TIMEOUT
                | StatusCode::BAD_GATEWAY
                | StatusCode::SERVICE_UNAVAILABLE
                | StatusCode::GATEWAY_TIMEOUT
        ) && headers.contains_key(reqwest::header::RETRY_AFTER)
        {
            if let Some(wait) = self.grant_cooldown(path) {
                wait.observe(headers)?;
            }
        }
        check_http_status(path, status, headers)
    }

    /// Fixed upstream routes only. Never append credentials to a caller-supplied host.
    pub(crate) async fn execute(
        &self,
        path: &'static str,
        router: Option<&'static str>,
        fields: Value,
        payload: Option<Value>,
    ) -> Result<Value> {
        self.execute_with_http(path, router, fields, payload, self.http.as_ref())
            .await
    }

    /// Changing the connection pool must not replace the active session or its cooldowns.
    pub(crate) async fn execute_with_http(
        &self,
        path: &'static str,
        router: Option<&'static str>,
        fields: Value,
        mut payload: Option<Value>,
        http: Option<&Client>,
    ) -> Result<Value> {
        self.check_cooldown(path)?;
        let qr = matches!(path, QR_CODE | QR_CHECK);
        if path == REGISTER && (self.account.is_some() || self.installation.dfid() != "-") {
            return Err(ApiError::WriteRejected);
        }
        let salt = if qr {
            option_env!("BK_WEB_SALT")
        } else {
            option_env!("BK_ANDROID_SALT")
        }
        .filter(|s| !s.is_empty())
        .ok_or(ApiError::Unconfigured)?;
        let client = http.ok_or(ApiError::Network)?;
        // One snapshot for headers, query and signed body, even if a guest registers concurrently.
        let dfid = self.installation.dfid();
        let elapsed = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| ApiError::InvalidInput)?;
        let now = elapsed.as_secs().to_string();
        let app = APP_ID.to_string();
        let version = CLIENT_VERSION.to_string();
        // This service has no gateway signature or query parameters. Never send the token,
        // a profile field or a redirect to the legacy HTTP origin used by the desktop module.
        if path == UPDATE_PROFILE {
            let request = self.profile_request(
                client,
                elapsed.as_secs(),
                payload.ok_or(ApiError::InvalidInput)?,
            )?;
            return self
                .receive(standard_headers(request, &self.mid, dfid), path, None)
                .await
                .map_err(playlists::write_error);
        }
        // The private cloud list is binary and carries only an encrypted authorization field.
        if path == "/v1/get_list" {
            let account = self.require_account()?;
            let envelope = CloudEnvelope::new()?;
            let authorization = envelope.authorization(&account.profile.user_id, &account.token)?;
            let body = envelope.request(payload.as_ref().ok_or(ApiError::InvalidInput)?)?;
            let request = client
                .post("https://mcloudservice.kugou.com/v1/get_list")
                .query(&[
                    ("clienttime", now.as_str()),
                    ("mid", &self.mid),
                    ("key", &parameter_key(&now)?),
                    ("clientver", &version),
                    ("appid", &app),
                    ("p", &authorization),
                ])
                .header("dfid", dfid)
                .header("clienttime", now)
                .header("mid", &self.mid)
                .header("content-type", "application/octet-stream")
                .body(body);
            return self.receive(request, path, Some(envelope)).await;
        }
        let mut params = BTreeMap::new();
        if !matches!(path, "/v1/search" | FOR_YOU | AUDIO_RELATED | IMAGES) {
            for (key, value) in [
                ("dfid", dfid),
                ("mid", self.mid.as_str()),
                ("uuid", "-"),
                ("appid", &app),
                ("clientver", &version),
                ("clienttime", &now),
            ] {
                params.insert(key.to_owned(), value.to_owned());
            }
        }
        for (key, v) in fields.as_object().ok_or(ApiError::InvalidInput)? {
            params.insert(
                key.to_owned(),
                match v {
                    Value::String(s) => s.clone(),
                    Value::Number(n) => n.to_string(),
                    _ => return Err(ApiError::InvalidInput),
                },
            );
        }
        // Account credentials stay on authenticated gateway methods. QR and public reads are anonymous.
        if let Some(account) = self
            .account
            .as_ref()
            // The recommendation service clears all default query parameters, including token.
            .filter(|_| Account::uses_session(path) && path != FOR_YOU)
        {
            params.insert("userid".into(), account.profile.user_id.clone());
            params.insert("token".into(), account.token.clone());
            if matches!(path, "/v2/get_list" | "/v4/follow_list") {
                let body = payload.as_mut().ok_or(ApiError::InvalidInput)?;
                body["p"] = account_field(elapsed.as_secs(), &account.token)?.into();
            } else if path == PROFILE || account_actions::is_write(path) {
                account_actions::authorize(
                    path,
                    payload.as_mut().ok_or(ApiError::InvalidInput)?,
                    elapsed.as_secs(),
                    account,
                )?;
            }
        }
        if path == CATALOGUE_GRANT {
            let tracker = option_env!("BK_TRACK_SALT")
                .filter(|s| !s.is_empty())
                .ok_or(ApiError::Unconfigured)?;
            let hash = params.get("hash").ok_or(ApiError::InvalidInput)?;
            let uid = params.get("userid").map_or("0", String::as_str);
            let input = format!("{hash}{tracker}{APP_ID}{}{uid}", self.mid);
            params.insert("key".into(), format!("{:x}", md5::compute(input)));
        }
        let host = match path {
            crate::sms::SEND => "login.user.kugou.com",
            crate::sms::LOGIN => "loginserviceretry.kugou.com",
            REGISTER => "userservice.kugou.com",
            AUDIO_RELATED => "listkmrp3cdnretry.kugou.com",
            IMAGES => "expendablekmr.kugou.com",
            "/v1/search" | "/download" => "lyrics.kugou.com",
            "/v2/get_list" => "listenservice.kugou.com",
            _ if qr => "login-user.kugou.com",
            _ => "gateway.kugou.com",
        };
        let url = format!("https://{host}{path}");
        // These services sign the body timestamp as well as the outer query.
        if matches!(
            path,
            "/v2/special_recommend"
                | "/v2/personal_recommend"
                | "/v1/audio/audio"
                | "/v1/album"
                | FOR_YOU
        ) {
            let body = payload.as_mut().ok_or(ApiError::InvalidInput)?;
            if matches!(path, "/v1/audio/audio" | "/v1/album") {
                body["dfid"] = dfid.into();
            }
            let stamp = if path != "/v2/special_recommend" {
                Value::from(elapsed.as_millis() as u64)
            } else {
                Value::from(now.clone())
            };
            let time = stamp
                .as_str()
                .map(str::to_owned)
                .unwrap_or_else(|| stamp.to_string());
            body["key"] = parameter_key(&time)?.into();
            body["clienttime"] = stamp;
            body["mid"] = self.mid.clone().into();
            body["appid"] = APP_ID.into();
            body["clientver"] = CLIENT_VERSION.into();
        }
        let mut envelope = None;
        let body = if path == REGISTER {
            let context = CloudEnvelope::new()?;
            params.insert("p".into(), context.guest_authorization()?);
            let encrypted =
                context.playlist_body(payload.as_ref().ok_or(ApiError::InvalidInput)?)?;
            envelope = Some(context);
            encrypted
        } else if playlists::is_write(path) {
            let account = self.require_account()?;
            let data = payload.as_mut().ok_or(ApiError::InvalidInput)?;
            if playlists::needs_timestamp(path, data) {
                params.insert("last_area".into(), "gztx".into());
                params.insert("last_time".into(), now.clone());
            }
            if path == playlists::DELETE_LIST {
                let context = CloudEnvelope::new()?;
                params.insert("key".into(), parameter_key(&now)?);
                params.insert(
                    "p".into(),
                    context.authorization(&account.profile.user_id, &account.token)?,
                );
                let encrypted = context.playlist_body(data)?;
                envelope = Some(context);
                encrypted
            } else {
                data["userid"] = account.profile.user_id.clone().into();
                data["token"] = account.token.clone().into();
                data.to_string()
            }
        } else {
            payload.as_ref().map(Value::to_string).unwrap_or_default()
        };
        params.insert("signature".into(), sign(&params, &body, salt));
        let mut request = if payload.is_some() {
            client
                .post(url)
                .header(
                    "content-type",
                    if envelope.is_some() {
                        "application/x-www-form-urlencoded"
                    } else {
                        "application/json"
                    },
                )
                .body(body)
        } else if path.starts_with("/mcomment/")
            || path.starts_with("/m.comment.service/")
            || matches!(path, "/everyday_song_recommend" | DAILY_HISTORY)
        {
            client.post(url)
        } else {
            client.get(url)
        };
        if let Some(value) = router {
            request = request.header("x-router", value);
        }
        let topic = match path {
            crate::library::RANK_TRACKS => Some("369"),
            "/kmr/v2/audio" => Some("238"),
            crate::api::ARTIST_TRACKS | "/kmr/v3/author" | "/kmr/v1/author/albums" => Some("36"),
            crate::api::ALBUM_TRACKS | "/kmr/v2/albums" => Some("255"),
            _ => None,
        };
        if let Some(topic) = topic {
            request = request.header("kg-tid", topic);
        }
        if params.contains_key("clienttime") {
            request = request.header("clienttime", now);
        }
        let request = standard_headers(request.query(&params), &self.mid, dfid);
        if matches!(path, crate::sms::SEND | crate::sms::LOGIN) {
            let mut request = request.header(reqwest::header::USER_AGENT, "BetterKuGou-Android");
            if path == crate::sms::LOGIN {
                request = request.header("support-calm", "1");
            }
            return self.receive(request, path, None).await;
        }
        if path == REGISTER {
            // Do not advertise a specific Android build or network type for this installation.
            let request = request
                .header(reqwest::header::USER_AGENT, "BetterKuGou-Android")
                .timeout(Duration::from_millis(2500));
            return self.receive(request, path, envelope).await;
        }
        if is_write(path) {
            return self
                .receive(request, path, envelope)
                .await
                .map_err(playlists::write_error);
        }
        self.send(request, path).await
    }

    /// Await the network future directly so dropping a UniFFI call cancels the body read too.
    async fn send(&self, request: reqwest::RequestBuilder, path: &str) -> Result<Value> {
        self.receive(request, path, None).await
    }

    /// Enforce the same size, challenge and session checks for clear JSON and cloud responses.
    async fn receive(
        &self,
        request: reqwest::RequestBuilder,
        path: &str,
        cloud: Option<CloudEnvelope>,
    ) -> Result<Value> {
        let started = Instant::now();
        let mut response = request.send().await.map_err(|error| {
            let elapsed = started.elapsed();
            if error.is_request() || error.is_timeout() {
                request_error(path, elapsed, error.is_timeout(), &error)
            } else {
                network_error(error)
            }
        })?;
        self.receive_status(path, response.status(), response.headers())?;
        let limit = if matches!(path, crate::sms::SEND | crate::sms::LOGIN) {
            64 * 1024
        } else if path == REGISTER {
            16 * 1024
        } else {
            MAX_BYTES
        };
        let mut bytes = Vec::new();
        while let Some(chunk) = response.chunk().await.map_err(network_error)? {
            if bytes.len() + chunk.len() > limit {
                return Err(ApiError::InvalidResponse);
            }
            bytes.extend_from_slice(&chunk);
        }
        if let Some(context) = cloud {
            bytes = context.response(&bytes)?;
        }
        let json: Value = serde_json::from_slice(&bytes).map_err(|_| ApiError::InvalidResponse)?;
        let owner = self
            .account
            .as_ref()
            .filter(|_| Account::uses_session(path))
            .map(|account| account.profile.user_id.as_str());
        validate_response(&json, path, owner)?;
        Ok(json)
    }
}

fn standard_headers(
    request: reqwest::RequestBuilder,
    mid: &str,
    dfid: &str,
) -> reqwest::RequestBuilder {
    request
        .header("dfid", dfid)
        .header("mid", mid)
        .header("kg-rc", "1")
        .header("kg-rec", "1")
        .header("kg-thash", "5d816a0")
        .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
}

pub(crate) fn parameter_key(time: &str) -> Result<String> {
    let salt = option_env!("BK_PARAMS_SALT")
        .filter(|s| !s.is_empty())
        .ok_or(ApiError::Unconfigured)?;
    Ok(format!(
        "{:x}",
        md5::compute(format!("{APP_ID}{salt}{CLIENT_VERSION}{time}"))
    ))
}

fn is_playback_grant(path: &str) -> bool {
    matches!(path, CATALOGUE_GRANT | CLOUD_GRANT)
}

/// Preserve challenges and cooldowns. Only a read of a playback grant can report
/// a temporary upstream outage to the existing single-recovery playback budget.
fn check_http_status(
    path: &str,
    status: StatusCode,
    headers: &reqwest::header::HeaderMap,
) -> Result<()> {
    if headers.contains_key("ssa-code") {
        return Err(ApiError::Challenge);
    }
    match status {
        StatusCode::TOO_MANY_REQUESTS => Err(ApiError::RateLimited),
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN => Err(ApiError::Denied),
        code if !code.is_success()
            && is_playback_grant(path)
            && headers.contains_key(reqwest::header::RETRY_AFTER) =>
        {
            Err(ApiError::Network)
        }
        StatusCode::REQUEST_TIMEOUT | StatusCode::GATEWAY_TIMEOUT => Err(ApiError::Timeout),
        StatusCode::BAD_GATEWAY | StatusCode::SERVICE_UNAVAILABLE if is_playback_grant(path) => {
            Err(ApiError::PlaybackUnavailable)
        }
        code if !code.is_success() => Err(ApiError::Network),
        code if path == REGISTER && code != StatusCode::OK => Err(ApiError::InvalidResponse),
        _ => Ok(()),
    }
}

/// Only a quick catalogue failure before headers can request a fresh connection.
/// HTTP statuses and body errors never pass here. The service decides whether to retry.
fn request_error(
    path: &str,
    elapsed: Duration,
    timed_out: bool,
    error: &(dyn std::error::Error + 'static),
) -> ApiError {
    let reset = !timed_out
        && is_playback_grant(path)
        && std::iter::successors(error.source(), |&cause| cause.source())
            .take(8)
            .any(|cause| {
                cause
                    .downcast_ref::<std::io::Error>()
                    .is_some_and(|io| io.kind() == std::io::ErrorKind::ConnectionReset)
            });
    if path == CATALOGUE_GRANT && elapsed < QUICK_FAILURE_WINDOW && (timed_out || reset) {
        ApiError::PlaybackConnectionInterrupted
    } else if timed_out {
        ApiError::Timeout
    } else if reset {
        ApiError::PlaybackUnavailable
    } else {
        ApiError::Network
    }
}

fn network_error(error: reqwest::Error) -> ApiError {
    if error.is_timeout() {
        ApiError::Timeout
    } else {
        ApiError::Network
    }
}

/// Missing flags are neutral. The caller still requires the route's positive acknowledgement.
fn envelope_allows(layer: &Value, numeric_success: bool) -> Result<bool> {
    let mut allowed = true;
    for (key, valid) in [("status", &[1, 200][..]), ("code", &[0, 1, 200][..])] {
        if !layer[key].is_null() {
            let actual = number(&layer[key]).ok_or(ApiError::InvalidResponse)?;
            allowed &= valid.contains(&actual);
        }
    }
    match &layer["success"] {
        Value::Null | Value::Bool(true) => Ok(allowed),
        Value::Bool(false) => Ok(false),
        value if numeric_success && number(value) == Some(1) => Ok(allowed),
        _ => Err(ApiError::InvalidResponse),
    }
}

/// Check ownership before interpreting a 20017, including during the independent
/// verification read. A challenge in any supported envelope wins over an expiry.
pub(crate) fn validate_response(json: &Value, path: &str, owner: Option<&str>) -> Result<()> {
    if let Some(uid) = owner {
        account_actions::verify_owner(json, uid)?;
    }
    if matches!(path, crate::sms::SEND | crate::sms::LOGIN) {
        return crate::sms::validate(json, path);
    }
    // A failed directory or private track read must not confirm an account deletion
    // or replace a saved favorite list just because the response also contains [].
    let catalogue_pages = matches!(
        path,
        session::DIRECTORY
            | session::PLAYLIST_FILES
            | crate::api::ARTIST_TRACKS
            | crate::api::ALBUM_TRACKS
            | crate::api::PLAYLIST_TRACKS
            | crate::library::RANK_TRACKS
            | crate::api::SEARCH_SONG
            | crate::api::SEARCH_PLAYLIST
            | crate::api::SEARCH_ARTIST
            | crate::api::SEARCH_ALBUM
            | crate::api::SEARCH_LYRIC
    );
    // Check the same wrappers as the probe without descending into playlist entries,
    // song metadata or other users. A public call on an account client has no owner.
    let envelopes = session::response_layers(json);
    let layers = if catalogue_pages || owner.is_some() {
        &envelopes[..]
    } else {
        &envelopes[..2]
    };
    let status = number(&json["status"]);
    let lyric_success = matches!(path, "/v1/search" | "/download") && status == Some(200);
    let mut denied = false;
    let mut unconfirmed = false;
    let mut malformed = false;
    for (depth, layer) in layers.iter().enumerate() {
        if !layer["ssaCode"].is_null()
            || ["error", "message", "msg"].iter().any(|key| {
                layer[key]
                    .as_str()
                    .is_some_and(|s| s.to_lowercase().contains("bad behavior"))
            })
        {
            return Err(ApiError::Challenge);
        }
        for key in ["error_code", "errcode", "err_code"] {
            if let Some(code) = layer
                .get(key)
                .filter(|value| !is_write(path) || !value.is_null())
            {
                match number(code) {
                    None => malformed = true,
                    Some(0) => (),
                    // The lyric service echoes its success status in the root errcode.
                    // Keep every other error field and nested rejection authoritative.
                    Some(200) if lyric_success && depth == 0 && key == "errcode" => (),
                    Some(20028 | 34139) => return Err(ApiError::Challenge),
                    Some(20017) => unconfirmed = true,
                    _ => denied = true,
                }
            }
        }
    }
    if malformed || (denied && unconfirmed) {
        return Err(ApiError::InvalidResponse);
    }
    if unconfirmed {
        return Err(ApiError::SessionUnconfirmed);
    }
    if path == REGISTER && (json["status"] == 0 || json["status"] == "0") {
        // A contradictory receipt is inconclusive. Never encourage another registration
        // on a timeout, partial response or a failure carrying a candidate identifier.
        return Err(
            if json["success"] == true
                || json["data"]["success"] == true
                || number(&json["data"]["status"]) == Some(1)
                || !json["dfid"].is_null()
                || !json["data"]["dfid"].is_null()
            {
                ApiError::InvalidResponse
            } else {
                ApiError::Denied
            },
        );
    }
    if matches!(path, QR_CODE | QR_CHECK) {
        if denied {
            return Err(ApiError::InvalidResponse);
        }
        return session::validate_qr(json, path);
    }
    let metadata_page = matches!(path, AUDIO_RELATED | PRIVILEGE | IMAGES)
        || path.starts_with("/mcomment/")
        || path.starts_with("/m.comment.service/");
    if account_actions::is_write(path)
        || matches!(path, PROFILE | "/v4/follow_list")
        || catalogue_pages
        || metadata_page
    {
        // Never trust a positive outer status when the action itself has explicitly failed.
        for layer in layers {
            denied |= !envelope_allows(layer, catalogue_pages)?;
        }
        // Catalogue pages must still pass the outer status == 1 check below.
        if path == PROFILE || metadata_page {
            // These reads may be bare objects. The caller still validates the specific record or list.
            return if denied {
                Err(ApiError::InvalidResponse)
            } else {
                Ok(())
            };
        }
    }
    if is_write(path) {
        if denied {
            return Err(ApiError::WriteRejected);
        }
        playlists::acknowledged(json)?;
        // Keep a definite rejection above. A contradictory playlist confirmation cannot
        // prove the change was rejected, so retain the check for a read-only reconciliation.
        if playlists::is_write(path)
            && envelopes
                .iter()
                .any(|layer| envelope_allows(layer, true) != Ok(true))
        {
            return Err(ApiError::WriteUnknown);
        }
        return Ok(());
    }
    // Lyric services use 200 on success. Some search responses omit status entirely.
    let candidates_only =
        path == "/v1/search" && json.get("status").is_none() && json["candidates"].is_array();
    if status.is_none() && !candidates_only {
        return Err(ApiError::InvalidResponse);
    }
    if is_playback_grant(path) {
        return if denied {
            Err(ApiError::Denied)
        } else {
            crate::normalize::playback_status(json)
        };
    }
    if !denied && (status == Some(1) || lyric_success || candidates_only) {
        return Ok(());
    }
    Err(match path {
        "/v1/search" | "/download" => ApiError::NoLyrics,
        _ => ApiError::InvalidResponse,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn validate(json: &Value, path: &str) -> Result<()> {
        validate_response(json, path, None)
    }

    #[test]
    fn preload_backoff_blocks_a_later_grant_only_on_its_client_and_route() {
        use reqwest::header::{HeaderMap, HeaderValue, RETRY_AFTER};
        let mut guest = BkClient::new("offline-installation".into());
        Arc::get_mut(&mut guest).unwrap().http = None;
        let snapshot = json!({
            "version":1,"userid":11,"token":"placeholder","mid":guest.mid
        });
        let login = || {
            guest
                .with_session(snapshot.to_string().into_bytes())
                .unwrap()
        };
        let mut headers = HeaderMap::new();
        headers.insert(RETRY_AFTER, HeaderValue::from_static("60"));
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        for (path, other) in [
            (CATALOGUE_GRANT, CLOUD_GRANT),
            (CLOUD_GRANT, CATALOGUE_GRANT),
        ] {
            for status in [
                StatusCode::REQUEST_TIMEOUT,
                StatusCode::BAD_GATEWAY,
                StatusCode::SERVICE_UNAVAILABLE,
                StatusCode::GATEWAY_TIMEOUT,
            ] {
                let client = login();
                assert_eq!(
                    client.receive_status(path, status, &headers),
                    Err(ApiError::Network)
                );
                // No transport is installed. A missed check cannot send a request.
                assert_eq!(
                    runtime.block_on(client.execute(path, None, json!({}), None)),
                    Err(ApiError::RateLimited)
                );
                assert_eq!(
                    runtime.block_on(client.execute_with_http(path, None, json!({}), None, None)),
                    Err(ApiError::RateLimited)
                );
                for unrelated in [other, "/download", REGISTER, "/kmr/v2/audio"] {
                    assert_eq!(client.check_cooldown(unrelated), Ok(()));
                }
                assert_eq!(guest.check_cooldown(path), Ok(()));
                assert_eq!(login().check_cooldown(path), Ok(()));
            }
        }
        guest
            .receive_status(CATALOGUE_GRANT, StatusCode::SERVICE_UNAVAILABLE, &headers)
            .unwrap_err();
        let song = crate::normalize::track(&json!({
            "hash":"a".repeat(32),"album_audio_id":42,"name":"合成样本"
        }))
        .unwrap();
        for by_hash in [false, true] {
            let mut item = song.clone();
            if by_hash {
                item.album_audio_id.clear();
            } else {
                item.hash.clear();
            }
            assert!(matches!(
                runtime.block_on(guest.resolve(item, "128".into())),
                Err(ApiError::RateLimited)
            ));
        }
    }

    #[test]
    fn grant_wait_never_replaces_a_challenge_denial_or_global_limit() {
        use reqwest::header::{HeaderMap, HeaderValue, RETRY_AFTER};
        let client = BkClient::new("offline-installation".into());
        let mut headers = HeaderMap::new();
        let path = CATALOGUE_GRANT;
        assert_eq!(
            client.receive_status(path, StatusCode::SERVICE_UNAVAILABLE, &headers),
            Err(ApiError::PlaybackUnavailable)
        );
        headers.insert(RETRY_AFTER, HeaderValue::from_static("60"));
        for status in [StatusCode::UNAUTHORIZED, StatusCode::FORBIDDEN] {
            assert_eq!(
                client.receive_status(path, status, &headers),
                Err(ApiError::Denied)
            );
        }
        assert_eq!(
            client.receive_status("/download", StatusCode::SERVICE_UNAVAILABLE, &headers),
            Err(ApiError::Network)
        );
        assert_eq!(client.check_cooldown(path), Ok(()));
        headers.insert("ssa-code", HeaderValue::from_static("1"));
        assert_eq!(
            client.receive_status(path, StatusCode::SERVICE_UNAVAILABLE, &headers),
            Err(ApiError::Challenge)
        );
        assert_eq!(client.check_cooldown(path), Err(ApiError::RateLimited));
        assert_eq!(client.check_cooldown(CLOUD_GRANT), Ok(()));
        assert_eq!(
            client.receive_status(path, StatusCode::TOO_MANY_REQUESTS, &headers),
            Err(ApiError::Challenge)
        );
        for other in [path, CLOUD_GRANT, "/download"] {
            assert_eq!(client.check_cooldown(other), Err(ApiError::RateLimited));
        }
    }

    #[test]
    fn only_early_catalogue_send_failures_signal_a_fresh_connection() {
        use std::io::{Error, ErrorKind};
        use ApiError::*;

        #[derive(Debug, thiserror::Error)]
        #[error("synthetic send failure")]
        struct SendFailure(#[source] Error);

        let reset = SendFailure(Error::new(ErrorKind::ConnectionReset, "synthetic"));
        // Neither a message nor a raw IO timeout substitutes for reqwest's timeout flag.
        let other = SendFailure(Error::new(ErrorKind::TimedOut, "ECONNRESET"));
        let limit = Duration::from_secs(3);
        for elapsed in [Duration::ZERO, limit - Duration::from_nanos(1)] {
            assert_eq!(
                request_error(CATALOGUE_GRANT, elapsed, false, &reset),
                PlaybackConnectionInterrupted
            );
            assert_eq!(
                request_error(CATALOGUE_GRANT, elapsed, true, &other),
                PlaybackConnectionInterrupted
            );
            assert_eq!(
                request_error(CATALOGUE_GRANT, elapsed, false, &other),
                Network
            );
            assert_eq!(
                request_error(CLOUD_GRANT, elapsed, false, &reset),
                PlaybackUnavailable
            );
            assert_eq!(request_error(CLOUD_GRANT, elapsed, true, &other), Timeout);
            for path in ["/kmr/v2/audio", "/download", REGISTER] {
                assert_eq!(request_error(path, elapsed, false, &reset), Network);
                assert_eq!(request_error(path, elapsed, true, &other), Timeout);
            }
        }
        for elapsed in [limit, limit + Duration::from_nanos(1)] {
            assert_eq!(
                request_error(CATALOGUE_GRANT, elapsed, false, &reset),
                PlaybackUnavailable
            );
            assert_eq!(
                request_error(CATALOGUE_GRANT, elapsed, true, &other),
                Timeout
            );
        }
    }

    #[test]
    fn only_a_typed_reset_before_grant_headers_can_signal_an_outage() {
        use std::io::{Error, ErrorKind};

        #[derive(Debug, thiserror::Error)]
        #[error("synthetic transport wrapper")]
        struct Layer(#[source] Box<dyn std::error::Error>);

        let wrap = |kind| Layer(Box::new(Error::new(kind, "ECONNRESET")));
        let reset = Layer(Box::new(wrap(ErrorKind::ConnectionReset)));
        let late = Duration::from_secs(4);
        for path in [CATALOGUE_GRANT, CLOUD_GRANT] {
            assert_eq!(
                request_error(path, late, false, &reset),
                ApiError::PlaybackUnavailable
            );
            assert_eq!(request_error(path, late, true, &reset), ApiError::Timeout);
            for kind in [
                ErrorKind::ConnectionRefused,
                ErrorKind::ConnectionAborted,
                ErrorKind::UnexpectedEof,
                ErrorKind::BrokenPipe,
                ErrorKind::Interrupted,
                ErrorKind::Other,
            ] {
                assert_eq!(
                    request_error(path, Duration::ZERO, false, &wrap(kind)),
                    ApiError::Network
                );
            }
        }
        for path in [REGISTER, "/download", "/cloudlist.service/v6/add_song"] {
            assert_eq!(request_error(path, late, false, &reset), ApiError::Network);
            assert_eq!(request_error(path, late, true, &reset), ApiError::Timeout);
        }

        let mut nested = reset;
        for _ in 0..6 {
            nested = Layer(Box::new(nested));
        }
        assert_eq!(
            request_error(CLOUD_GRANT, late, false, &nested),
            ApiError::PlaybackUnavailable
        );
        let deeper = Layer(Box::new(nested));
        assert_eq!(
            request_error(CLOUD_GRANT, late, false, &deeper),
            ApiError::Network
        );
    }

    #[test]
    fn temporary_outage_is_specific_to_grants_and_respects_server_instructions() {
        use reqwest::header::{HeaderMap, HeaderValue, RETRY_AFTER};
        use ApiError::*;
        let mut headers = HeaderMap::new();
        for code in [StatusCode::BAD_GATEWAY, StatusCode::SERVICE_UNAVAILABLE] {
            for path in ["/v5/url", "/bsstrackercdngz/v2/query_musicclound_url"] {
                assert_eq!(
                    check_http_status(path, code, &headers),
                    Err(PlaybackUnavailable)
                );
                headers.insert(RETRY_AFTER, HeaderValue::from_static("7"));
                assert_eq!(check_http_status(path, code, &headers), Err(Network));
                assert_eq!(
                    check_http_status(path, StatusCode::GATEWAY_TIMEOUT, &headers),
                    Err(Network)
                );
                assert_eq!(
                    check_http_status(path, StatusCode::TOO_MANY_REQUESTS, &headers),
                    Err(RateLimited)
                );
                assert_eq!(
                    check_http_status(path, StatusCode::FORBIDDEN, &headers),
                    Err(Denied)
                );
                headers.insert("ssa-code", HeaderValue::from_static("1"));
                assert_eq!(check_http_status(path, code, &headers), Err(Challenge));
                headers.clear();
                assert_eq!(
                    check_http_status(path, StatusCode::GATEWAY_TIMEOUT, &headers),
                    Err(Timeout)
                );
                assert_eq!(
                    check_http_status(path, StatusCode::INTERNAL_SERVER_ERROR, &headers),
                    Err(Network)
                );
                assert_eq!(check_http_status(path, StatusCode::OK, &headers), Ok(()));
            }
            for path in [REGISTER, "/download", "/cloudlist.service/v6/add_song"] {
                assert_eq!(check_http_status(path, code, &headers), Err(Network));
            }
        }
    }

    #[test]
    fn guest_registration_checks_for_challenges_before_classifying_a_refusal() {
        assert!(!Account::uses_session(REGISTER));
        assert_eq!(
            validate(&json!({"status":1,"error_code":0}), REGISTER),
            Ok(())
        );
        assert_eq!(
            validate(&json!({"status":0}), REGISTER),
            Err(ApiError::Denied)
        );
        assert_eq!(
            validate(&json!({"status":0,"data":{"dfid":"sample"}}), REGISTER),
            Err(ApiError::InvalidResponse)
        );
        assert_eq!(
            validate(&json!({"status":0,"error_code":34139}), REGISTER),
            Err(ApiError::Challenge)
        );
        assert_eq!(
            validate(&json!({"status":1,"error_code":20017}), REGISTER),
            Err(ApiError::SessionUnconfirmed)
        );
        assert_eq!(
            validate(&json!({"status":1,"data":{"errcode":20028}}), REGISTER),
            Err(ApiError::Challenge)
        );
        let http = Client::builder().https_only(true).build().unwrap();
        for dfid in ["-", "sample._+/=~-"] {
            let request = standard_headers(http.get("https://example.invalid"), "synthetic", dfid)
                .build()
                .unwrap();
            assert_eq!(request.headers()["dfid"], dfid);
            assert_eq!(request.headers()["mid"], "synthetic");
            assert!(!request.headers().contains_key("cookie"));
        }
    }

    #[test]
    fn identity_reused_and_isolated() {
        let a = BkClient::new("installation A".into());
        let b = BkClient::new("installation A".into());
        let c = BkClient::new("installation B".into());
        assert_eq!(a.mid, b.mid);
        assert_ne!(b.mid, c.mid);
    }

    #[test]
    fn cancelled_read_cannot_release_a_private_limit_or_block_the_guest() {
        use reqwest::header::{HeaderMap, HeaderValue, RETRY_AFTER};

        let mut guest = BkClient::new("offline-installation".into());
        Arc::get_mut(&mut guest).unwrap().http = None;
        let snapshot = json!({
            "version":1,"userid":11,"token":"placeholder","mid":guest.mid
        });
        let account = guest
            .with_session(snapshot.to_string().into_bytes())
            .unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(RETRY_AFTER, HeaderValue::from_static("86400"));
        account.retry_at.observe(&headers).unwrap();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let reader = account.clone();
            let pending = tokio::spawn(async move { reader.search("示例".into(), 1, 5).await });
            pending.abort();
            assert!(matches!(pending.await, Err(e) if e.is_cancelled()));
            let read = tokio::time::timeout(Duration::from_secs(1), account.daily())
                .await
                .expect("a rate-limited read must return immediately");
            assert!(matches!(read, Err(ApiError::RateLimited)));
            assert_eq!(account.retry_at.check(), Err(ApiError::RateLimited));
            assert_eq!(guest.retry_at.check(), Ok(()));
        });
    }

    /// Exercise reqwest's real error chain. The loopback peer receives only an
    /// unsigned synthetic GET. A response or a slow body vetoes a fresh socket.
    #[test]
    fn early_catalogue_transport_distinguishes_reset_timeout_and_response() {
        use tokio::{
            io::{AsyncReadExt, AsyncWriteExt},
            net::TcpListener,
            time::timeout,
        };

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let client = BkClient::new("offline-catalogue-test".into());
            let transport = Client::builder()
                .no_proxy()
                .retry(reqwest::retry::never())
                .build()
                .unwrap();
            for (scenario, expected) in [
                ("reset", ApiError::PlaybackConnectionInterrupted),
                ("no-headers", ApiError::PlaybackConnectionInterrupted),
                ("slow-body", ApiError::Timeout),
                ("gateway", ApiError::PlaybackUnavailable),
            ] {
                let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
                let request = transport
                    .get(format!("http://{}/test", listener.local_addr().unwrap()))
                    .timeout(Duration::from_millis(950));
                let owner = client.clone();
                let read = tokio::spawn(async move { owner.send(request, CATALOGUE_GRANT).await });
                let (mut peer, _) = timeout(Duration::from_secs(2), listener.accept())
                    .await
                    .unwrap()
                    .unwrap();
                let mut buffer = [0u8; 1024];
                assert!(peer.read(&mut buffer).await.unwrap() > 0);
                match scenario {
                    "reset" => {
                        peer.set_zero_linger().unwrap();
                        drop(peer);
                    }
                    "no-headers" => (),
                    "slow-body" => peer
                        .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 8\r\n\r\n{")
                        .await
                        .unwrap(),
                    "gateway" => peer
                        .write_all(b"HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\n\r\n")
                        .await
                        .unwrap(),
                    _ => unreachable!(),
                }
                let result = timeout(Duration::from_secs(3), read)
                    .await
                    .unwrap()
                    .unwrap();
                assert_eq!(result, Err(expected), "{scenario}");
            }
        });
    }

    /// A loopback listener accepts one unsigned GET and serves no media.
    #[test]
    fn abort_releases_an_unfinished_request() {
        use std::io::ErrorKind;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            timeout(Duration::from_secs(4), async {
                let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
                let transport = Client::builder().no_proxy().build().unwrap();
                let request =
                    transport.get(format!("http://{}/test", listener.local_addr().unwrap()));
                let client = BkClient::new("installation".into());
                let pending = tokio::spawn(async move { client.send(request, "/test").await });
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut buffer = [0u8; 1024];
                assert!(socket.read(&mut buffer).await.unwrap() > 0);
                pending.abort();
                assert!(pending.await.unwrap_err().is_cancelled());
                loop {
                    match socket.read(&mut buffer).await {
                        Ok(0) => break,
                        Err(e) if e.kind() == ErrorKind::ConnectionReset => break,
                        Ok(_) => (),
                        Err(e) => panic!("unexpected local IO error: {e}"),
                    }
                }
            })
            .await
            .expect("an abandoned request must not stay open");
        });
    }

    #[test]
    fn request_fields_have_a_stable_order_and_body() {
        let params = BTreeMap::from([("z".into(), "a b".into()), ("a".into(), "1".into())]);
        assert_eq!(
            sign(&params, "{}", "fixture"),
            format!("{:x}", md5::compute("fixturea=1z=a b{}fixture"))
        );
    }

    #[test]
    fn writes_require_positive_acknowledgment_and_never_hide_expiry_or_challenges() {
        for path in [
            "/cloudlist.service/v5/add_list",
            "/cloudlist.service/v6/add_song",
            "/v4/delete_songs",
            playlists::DELETE_LIST,
            account_actions::FOLLOW,
            account_actions::UNFOLLOW,
            account_actions::UPDATE_PROFILE,
            account_actions::UPLOAD,
        ] {
            assert!(Account::uses_session(path));
            for response in [
                json!({"status":"1"}),
                json!({"status":200}),
                json!({"success":true}),
                json!({"code":"0"}),
                json!({"error_code":null,"data":{"err_code":0}}),
            ] {
                assert_eq!(validate(&response, path), Ok(()));
            }
            for response in [
                json!({"status":0}),
                json!({"status":1,"success":false}),
                json!({"code":99,"error_code":0}),
                json!({"status":1,"data":{"errcode":5}}),
            ] {
                assert_eq!(validate(&response, path), Err(ApiError::WriteRejected));
            }
            assert_eq!(
                validate(&json!({"data":{"listid":42}}), path),
                Err(ApiError::WriteUnknown)
            );
            assert_eq!(
                validate(&json!({"status":1,"error_code":20017}), path),
                Err(ApiError::SessionUnconfirmed)
            );
            assert_eq!(
                validate(&json!({"status":0,"data":{"err_code":34139}}), path),
                Err(ApiError::Challenge)
            );
        }
        assert!(!Account::uses_session("/v3/get_list_info"));
    }

    #[test]
    fn account_responses_reject_nested_denials_and_malformed_confirmations() {
        assert!(Account::uses_session(PROFILE));
        assert!(!is_write(PROFILE));
        assert_eq!(validate(&json!({"nickname":"示例"}), PROFILE), Ok(()));
        for path in [PROFILE, "/v4/follow_list"] {
            assert_eq!(
                validate(&json!({"status":1,"success":false}), path),
                Err(ApiError::InvalidResponse)
            );
        }
        for path in [
            account_actions::FOLLOW,
            account_actions::UNFOLLOW,
            account_actions::UPDATE_PROFILE,
            account_actions::UPLOAD,
        ] {
            for failure in [
                json!({"success":false}),
                json!({"status":0}),
                json!({"code":500}),
            ] {
                assert_eq!(
                    validate(&json!({"status":1,"data":failure}), path),
                    Err(ApiError::WriteRejected)
                );
            }
            let error = validate(&json!({"status":1,"data":{"success":[]}}), path).unwrap_err();
            assert_eq!(playlists::write_error(error), ApiError::WriteUnknown);
        }
    }

    #[test]
    fn qr_envelopes_keep_expiry_separate_from_network_and_login_failures() {
        for value in [
            json!({"status":0,"data":null}),
            json!({"status":"2"}),
            json!({"status":1,"data":{"status":0}}),
            json!({"status":200,"data":{"status":2}}),
            json!({"data":{"status":"4"}}),
        ] {
            assert_eq!(validate(&value, QR_CHECK), Ok(()));
        }
        for value in [
            json!({"status":0,"data":{"status":4}}),
            json!({"status":1,"data":{"status":3}}),
            json!({"status":1,"data":{"status":4,"success":false}}),
            json!({"status":1,"data":{"status":4,"code":500}}),
            json!({"status":1,"data":{"status":[]}}),
        ] {
            assert_eq!(validate(&value, QR_CHECK), Err(ApiError::InvalidResponse));
        }
        for value in [
            json!({"data":{"qrcode":"sample-key"}}),
            json!({"status":1,"key":"sample-key"}),
            json!({"status":200,"data":{"key":"sample-key"},"qrcode":"sample-key"}),
        ] {
            assert_eq!(validate(&value, QR_CODE), Ok(()));
        }
        for value in [
            json!({"status":0,"key":"sample-key"}),
            json!({"status":1,"qrcode":"a","data":{"key":"b"}}),
            json!({"status":1,"key":" sample-key "}),
            json!({"status":1,"data":{"qrcode":"null"}}),
            json!({"status":1,"data":{"qrcode":"a&b=1"}}),
            json!({"status":1,"key":42}),
        ] {
            assert_eq!(validate(&value, QR_CODE), Err(ApiError::InvalidResponse));
        }
    }

    #[test]
    fn challenges_win_even_when_an_outer_error_field_is_malformed() {
        for path in [
            QR_CODE,
            QR_CHECK,
            "/v7/get_all_list",
            "/everyday_song_recommend",
        ] {
            for challenge in [
                json!({"err_code":20028}),
                json!({"errcode":"34139"}),
                json!({"msg":"Bad Behavior"}),
                json!({"ssaCode":"required"}),
            ] {
                let value = json!({"error_code":[20017],"data":challenge});
                assert_eq!(validate(&value, path), Err(ApiError::Challenge));
            }
            let conflict = json!({"error_code":20017,"data":{"errcode":99}});
            assert_eq!(validate(&conflict, path), Err(ApiError::InvalidResponse));
        }
    }

    #[test]
    fn account_error_checks_use_wrappers_but_never_descend_into_records() {
        for path in ["/v7/get_all_list", "/everyday_song_recommend", "/v5/url"] {
            let check = |value: &Value| validate_response(value, path, Some("101"));
            for challenge in [
                json!({"err_code":20028}),
                json!({"errcode":"34139"}),
                json!({"message":"Bad Behavior"}),
                json!({"ssaCode":"required"}),
            ] {
                for response in [
                    json!({"error_code":20017,"data":{"data":challenge}}),
                    json!({"error_code":[20017],"result":challenge}),
                ] {
                    assert_eq!(check(&response), Err(ApiError::Challenge));
                }
            }
            for response in [
                json!({"status":0,"data":{"data":{"err_code":20017}}}),
                json!({"status":1,"result":{"error_code":"20017"}}),
            ] {
                assert_eq!(check(&response), Err(ApiError::SessionUnconfirmed));
            }
            for response in [
                json!({"error_code":20017,"result":{"errcode":99}}),
                json!({"error_code":20017,"data":{"data":{"err_code":[20017]}}}),
                json!({"error_code":20017,"result":{"userid":102}}),
            ] {
                assert_eq!(check(&response), Err(ApiError::InvalidResponse));
            }
            let record = json!({"userid":102,"error_code":20017,"err_code":34139});
            let rows = json!({"status":1,"data":{"data":{"info":[record]}},"result":[record]});
            assert_eq!(check(&rows), Ok(()));
        }
        // The same route can be queried without a signed-in account.
        let guest = json!({"status":1,"result":{"errcode":20017}});
        assert_eq!(validate_response(&guest, "/v5/url", None), Ok(()));
    }

    #[test]
    fn account_playlist_reads_cannot_turn_a_failed_page_into_an_empty_list() {
        for path in [session::DIRECTORY, session::PLAYLIST_FILES] {
            assert!(Account::uses_session(path));
            assert!(!is_write(path));
            let check = |value: &Value| validate_response(value, path, Some("101"));
            let empty = json!({"info":[],"count":0});
            for invalid in [
                json!({"data":empty}),
                json!({"status":200,"data":empty}),
                json!({"status":1,"success":false,"data":empty}),
                json!({"status":1,"code":500,"data":empty}),
                json!({"status":1,"data":{"success":false,"data":empty}}),
                json!({"status":1,"data":{"status":0,"info":[{"listid":"7"}]}}),
            ] {
                assert_eq!(check(&invalid), Err(ApiError::InvalidResponse));
            }
            for (key, value) in [
                ("status", json!("0")),
                ("status", json!([])),
                ("code", json!(403)),
                ("code", json!("invalid")),
                ("success", json!(false)),
                ("success", json!(0)),
                ("success", json!({})),
            ] {
                let mut failed = empty.clone();
                failed[key] = value;
                for response in [
                    json!({"status":1,"data":failed}),
                    json!({"status":1,"data":{"data":failed}}),
                    json!({"status":1,"result":failed}),
                ] {
                    assert_eq!(check(&response), Err(ApiError::InvalidResponse));
                }
            }
            let row = json!({"userid":102,"errcode":20017,"status":0,"success":false});
            for response in [
                json!({"status":1,"data":empty}),
                json!({"status":"1","data":{"code":0,"success":true,"info":[row]}}),
                json!({"status":1,"data":{"data":{"status":200,"code":200,"list":[row]}}}),
                json!({"status":1,"result":{"success":"1","songs":[]}}),
            ] {
                assert_eq!(check(&response), Ok(()));
            }
            let mut error = json!({"status":1,"data":{"success":false,"data":{"errcode":20017}}});
            assert_eq!(check(&error), Err(ApiError::SessionUnconfirmed));
            error["result"] = json!({"err_code":34139});
            assert_eq!(check(&error), Err(ApiError::Challenge));
        }
    }

    #[test]
    fn playlist_write_conflicts_require_read_back_without_erasing_definite_rejections() {
        for path in [
            "/cloudlist.service/v5/add_list",
            "/cloudlist.service/v6/add_song",
            "/v4/delete_songs",
            playlists::DELETE_LIST,
        ] {
            let check = |value: &Value| validate_response(value, path, Some("101"));
            for response in [
                json!({"status":1,"data":{"success":false,"listid":7}}),
                json!({"success":true,"data":{"data":{"code":500}}}),
                json!({"code":200,"result":{"status":0}}),
                json!({"error_code":0,"data":{"success":[]}}),
                json!({"status":1,"success":0}),
                json!({"status":1,"data":{"code":"broken"}}),
                json!({"data":{"success":true,"listid":7}}),
            ] {
                assert_eq!(check(&response), Err(ApiError::WriteUnknown));
            }
            for response in [
                json!({"status":0,"data":{"success":true}}),
                json!({"status":1,"success":false,"data":{"code":200}}),
                json!({"code":403,"data":{"success":[]}}),
                json!({"status":1,"data":{"success":false,"err_code":5}}),
                json!({"status":1,"result":{"errcode":99}}),
            ] {
                assert_eq!(check(&response), Err(ApiError::WriteRejected));
            }
            let row = json!({"status":0,"code":500,"success":false,"err_code":20017});
            for response in [
                json!({"status":"1","data":{"success":1,"code":"0","info":[row]}}),
                json!({"success":true,"data":{"status":200,"listid":7}}),
                json!({"code":0,"result":[row]}),
            ] {
                assert_eq!(check(&response), Ok(()));
            }
            let mut conflict = json!({"status":0,"data":{"success":false,"errcode":20017}});
            assert_eq!(check(&conflict), Err(ApiError::SessionUnconfirmed));
            conflict["result"] = json!({"error_code":20028});
            assert_eq!(check(&conflict), Err(ApiError::Challenge));
        }
    }

    #[test]
    fn privilege_metadata_uses_the_current_session_and_rejects_business_failures() {
        assert!(Account::uses_session(PRIVILEGE));
        assert!(!is_write(PRIVILEGE));
        assert_eq!(validate(&json!({"status":1,"data":[]}), PRIVILEGE), Ok(()));
        assert_eq!(
            validate(&json!({"status":1,"error_code":20017}), PRIVILEGE),
            Err(ApiError::SessionUnconfirmed)
        );
        for rejected in [
            json!({"status":0,"data":[]}),
            json!({"status":1,"success":false}),
            json!({"status":1,"code":500}),
        ] {
            assert_eq!(
                validate(&rejected, PRIVILEGE),
                Err(ApiError::InvalidResponse)
            );
        }
    }

    #[test]
    fn album_pages_reject_nested_failures_even_when_songs_were_returned() {
        let path = crate::api::ALBUM_TRACKS;
        assert!(!Account::uses_session(path));
        let songs = json!([{"base":{"album_audio_id":19,"audio_name":"样本"}}]);
        for response in [
            json!({"data":{"songs":songs}}),
            json!({"status":200,"data":{"songs":songs}}),
            json!({"status":1,"data":{"success":false,"songs":songs}}),
            json!({"status":1,"data":{"data":{"status":0,"songs":songs}}}),
            json!({"status":1,"result":{"code":403,"songs":songs}}),
        ] {
            assert_eq!(validate(&response, path), Err(ApiError::InvalidResponse));
        }
        let mut page = json!({"status":1,"data":{"album_id":7,"songs":songs}});
        assert_eq!(validate(&page, path), Ok(()));
        page["data"]["error_code"] = json!(20017);
        assert_eq!(validate(&page, path), Err(ApiError::SessionUnconfirmed));
        page["error_code"] = json!(20028);
        assert_eq!(validate(&page, path), Err(ApiError::Challenge));
    }

    #[test]
    fn chart_pages_require_outer_success_and_never_mask_nested_errors() {
        let path = crate::library::RANK_TRACKS;
        assert!(!Account::uses_session(path));
        let songs = json!([{"base":{"album_audio_id":19,"audio_name":"样本"}}]);
        for response in [
            json!({"data":{"songlist":songs}}),
            json!({"status":200,"data":{"songlist":songs}}),
            json!({"status":1,"data":{"success":false,"songlist":songs}}),
            json!({"status":1,"data":{"data":{"status":0,"songlist":songs}}}),
            json!({"status":1,"result":{"code":403,"songlist":songs}}),
        ] {
            assert_eq!(validate(&response, path), Err(ApiError::InvalidResponse));
        }
        let mut page = json!({"status":"1","data":{"rank_id":7,"songlist":songs}});
        assert_eq!(validate(&page, path), Ok(()));
        page["data"]["err_code"] = json!(20017);
        assert_eq!(validate(&page, path), Err(ApiError::SessionUnconfirmed));
        page["error_code"] = json!(34139);
        assert_eq!(validate(&page, path), Err(ApiError::Challenge));
    }

    #[test]
    fn search_pages_reject_failed_wrappers_but_never_scan_song_or_card_flags() {
        use crate::api::{SEARCH_ALBUM, SEARCH_ARTIST, SEARCH_LYRIC, SEARCH_PLAYLIST, SEARCH_SONG};
        for path in [
            SEARCH_SONG,
            SEARCH_LYRIC,
            SEARCH_ALBUM,
            SEARCH_ARTIST,
            SEARCH_PLAYLIST,
        ] {
            let row = json!({"status":0,"code":403,"success":false,"error_code":20017});
            let valid = json!({"status":1,"data":{"lists":[row],"total":1}});
            assert_eq!(validate(&valid, path), Ok(()));
            for response in [
                json!({"data":{"lists":[]}}),
                json!({"status":1,"code":403,"data":{"lists":[]}}),
                json!({"status":1,"data":{"success":false,"lists":[]}}),
                json!({"status":1,"data":{"data":{"status":0,"info":[row]}}}),
                json!({"status":1,"result":{"code":"bad","list":[]}}),
            ] {
                assert_eq!(validate(&response, path), Err(ApiError::InvalidResponse));
            }
            let mut failed = json!({"status":1,"data":{"data":{"errcode":20017,"info":[]}}});
            assert_eq!(validate(&failed, path), Err(ApiError::SessionUnconfirmed));
            failed["error_code"] = json!(20028);
            assert_eq!(validate(&failed, path), Err(ApiError::Challenge));
        }
    }

    #[test]
    fn playlist_envelopes_fail_closed_without_interpreting_song_status_as_a_page_error() {
        let path = crate::api::PLAYLIST_TRACKS;
        let response = json!({"status":1,"error_code":0,"data":{"count":1,"info":[
            {"hash":"sample","fileid":7,"status":0,"code":403,"success":false}
        ]}});
        assert_eq!(validate(&response, path), Ok(()));
        let page = crate::normalize::playlist_page(&response, "abc", 0, 50).unwrap();
        assert_eq!(page.tracks.len(), 1);
        assert!(!page.confirmed_empty);
        for response in [
            json!({"status":1,"data":{"success":false,"songs":[],"total":0}}),
            json!({"status":1,"data":{"data":{"status":0,"info":[],"total":0}}}),
            json!({"status":1,"result":{"code":403,"list":[],"total":0}}),
        ] {
            assert_eq!(validate(&response, path), Err(ApiError::InvalidResponse));
        }
        let mut failed = json!({"status":1,"data":{"songs":[],"total":0,"data":{"errcode":20017}}});
        assert_eq!(validate(&failed, path), Err(ApiError::SessionUnconfirmed));
        failed["result"] = json!({"error_code":20028});
        assert_eq!(validate(&failed, path), Err(ApiError::Challenge));
    }

    #[test]
    fn artist_pages_never_accept_a_failed_envelope_with_valid_tracks() {
        let path = crate::api::ARTIST_TRACKS;
        let page = json!({
            "songs":[{"base":{"album_audio_id":19,"audio_name":"样本"}}],
            "total":1
        });
        for (key, failed) in [
            ("status", json!(0)),
            ("status", json!("bad")),
            ("code", json!(403)),
            ("code", json!([])),
            ("success", json!(false)),
            ("success", json!("0")),
            ("success", json!({})),
        ] {
            let mut broken = page.clone();
            broken[key] = failed;
            for response in [
                json!({"status":1,"data":broken}),
                json!({"status":1,"data":{"data":broken}}),
                json!({"status":1,"result":broken}),
            ] {
                assert_eq!(validate(&response, path), Err(ApiError::InvalidResponse));
            }
        }
        for response in [
            json!({"data":page}),
            json!({"status":200,"data":page}),
            json!({"status":1,"code":400,"data":page}),
            json!({"status":1,"success":false,"data":page}),
            json!({"status":1,"data":{"success":false,"data":page}}),
        ] {
            assert_eq!(validate(&response, path), Err(ApiError::InvalidResponse));
        }
    }

    #[test]
    fn artist_pages_keep_status_and_session_precedence_without_filtering_songs() {
        let path = crate::api::ARTIST_TRACKS;
        let song = json!({"status":0,"base":{"album_audio_id":19,"audio_name":"样本"}});
        for response in [
            json!({"status":1,"data":[song]}),
            json!({"status":"1","data":{"code":0,"success":true,"songs":[song]}}),
            json!({"status":1,"data":{"data":{"status":200,"code":200,"songs":[song]}}}),
            json!({"status":1,"result":{"success":1,"songs":[]}}),
        ] {
            assert_eq!(validate(&response, path), Ok(()));
            assert!(crate::normalize::public_track_page(&response, 0, 30, false).is_ok());
        }
        let mut error = json!({"status":1,"data":{"success":false,"data":{"err_code":20017}}});
        assert_eq!(validate(&error, path), Err(ApiError::SessionUnconfirmed));
        error["error_code"] = json!(20028);
        assert_eq!(validate(&error, path), Err(ApiError::Challenge));
    }

    #[test]
    fn both_playback_routes_reject_conflicts_after_challenge_and_session_checks() {
        for path in ["/v5/url", "/bsstrackercdngz/v2/query_musicclound_url"] {
            for status in [json!(0), json!("0")] {
                let failed = json!({"status":status,"success":true,"data":{"status":1}});
                assert_eq!(validate(&failed, path), Err(ApiError::Denied));
            }
            for denial in [
                json!({"status":1,"success":false}),
                json!({"status":1,"data":{"success":false}}),
                json!({"status":1,"data":{"status":0}}),
                json!({"status":1,"data":{"code":403}}),
                json!({"status":1,"error_code":8}),
            ] {
                assert_eq!(validate(&denial, path), Err(ApiError::Denied));
            }
            let mut row = json!({"status":1,"code":0,"data":{"success":true,"code":200}});
            assert_eq!(validate(&row, path), Ok(()));
            row["data"]["success"] = json!("invalid");
            assert_eq!(validate(&row, path), Err(ApiError::InvalidResponse));
            row["error_code"] = json!(20017);
            assert_eq!(validate(&row, path), Err(ApiError::SessionUnconfirmed));
            row["data"]["err_code"] = json!(20028);
            assert_eq!(validate(&row, path), Err(ApiError::Challenge));
            row["error_code"] = json!("bad");
            assert_eq!(validate(&row, path), Err(ApiError::Challenge));
            row["data"]["err_code"] = json!(0);
            assert_eq!(validate(&row, path), Err(ApiError::InvalidResponse));
            assert_eq!(
                validate(&json!({"success":false}), path),
                Err(ApiError::InvalidResponse)
            );
        }
    }

    #[test]
    fn lyric_success_code_is_scoped_to_the_service_and_root_envelope() {
        for path in ["/v1/search", "/download"] {
            for code in [json!(200), json!("200")] {
                assert_eq!(
                    validate(&json!({"status":200,"errcode":code}), path),
                    Ok(())
                );
            }
            for response in [
                json!({"status":0,"errcode":200}),
                json!({"status":200,"errcode":404}),
                json!({"status":200,"errcode":200,"error_code":403}),
                json!({"status":200,"errcode":200,"data":{"errcode":200}}),
            ] {
                assert_eq!(validate(&response, path), Err(ApiError::NoLyrics));
            }
            assert_eq!(
                validate(
                    &json!({"status":200,"errcode":200,"data":{"err_code":20028}}),
                    path
                ),
                Err(ApiError::Challenge)
            );
            assert_eq!(
                validate(
                    &json!({"status":200,"errcode":200,"data":{"error_code":20017}}),
                    path
                ),
                Err(ApiError::SessionUnconfirmed)
            );
        }
        assert_eq!(
            validate(&json!({"status":1,"errcode":200}), crate::api::SEARCH_SONG),
            Err(ApiError::InvalidResponse)
        );
    }

    #[test]
    fn transport_success_is_not_successful_authorization() {
        let path = "/v5/url";
        assert_eq!(
            validate(&json!({"status":1, "error_code":"0"}), path),
            Ok(())
        );
        assert_eq!(validate(&json!({"status":0}), path), Err(ApiError::Denied));
        assert_eq!(
            validate(&json!({"status":1,"data":{"errcode":"20017"}}), path),
            Err(ApiError::SessionUnconfirmed)
        );
        assert_eq!(
            validate(
                &json!({"status":1,"error_code":20017,"data":{"err_code":20028}}),
                path
            ),
            Err(ApiError::Challenge)
        );
        assert_eq!(
            validate(&json!({"status":1,"error_code":[20017]}), path),
            Err(ApiError::InvalidResponse)
        );
        assert_eq!(validate(&json!({}), path), Err(ApiError::InvalidResponse));
        assert_eq!(
            validate(&json!({"status":200}), path),
            Err(ApiError::Denied)
        );
        assert_eq!(validate(&json!({"status":200}), "/download"), Ok(()));
        assert_eq!(validate(&json!({"candidates":[]}), "/v1/search"), Ok(()));
    }
}
