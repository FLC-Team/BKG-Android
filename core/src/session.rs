//! Opt-in QR login and immutable account clients. No account request starts during construction.
use crate::{
    api::{numeric_id, page_start, write_id},
    client::CATALOGUE_GRANT,
    model::Result,
    normalize::{collections, https, number, text, track_page, CollectionKind},
    ApiError, BkClient, CollectionPage, Profile, QrCode, QrResult, TrackPage,
};
use serde_json::{json, Value};
use std::{
    future::Future,
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::{
    sync::{watch, Mutex},
    time::timeout,
};

pub(crate) const DIRECTORY: &str = "/v7/get_all_list";
pub(crate) const PLAYLIST_FILES: &str = "/v4/get_list_all_file_v3";
const DAILY: &str = "/everyday_song_recommend";
const CLOUD_LIST: &str = "cloudlist.service.kugou.com";
pub(crate) const RECOMMENDATIONS: &str = "everydayrec.service.kugou.com";
pub(crate) const QR_CODE: &str = "/v2/qrcode";
pub(crate) const QR_CHECK: &str = "/v2/get_userinfo_qrcode";

pub(crate) struct Account {
    pub(crate) profile: Profile,
    pub(crate) token: String,
    vip_type: u64,
    check: Mutex<Check>,
    /// Only a successful, complete directory read can publish a new manual binding.
    pub(crate) favorite_binding: Mutex<String>,
    pub(crate) writing: Mutex<()>,
    /// The last submitted listen belongs only to this session, including if its reply was lost.
    pub(crate) last_listen: Mutex<Option<(u64, i64)>>,
}

#[derive(Default)]
struct Check {
    expired: bool,
    checked_at: Option<Instant>,
    pending: Option<watch::Receiver<Verdict>>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Verdict {
    Valid,
    Unknown,
    Challenge,
    Expired,
}

impl Verdict {
    /// A positive probe may admit waiting requests. It never replays the operation that failed.
    fn failed_request(self) -> ApiError {
        match self {
            Self::Expired => ApiError::SessionExpired,
            Self::Challenge => ApiError::Challenge,
            Self::Valid | Self::Unknown => ApiError::SessionUnconfirmed,
        }
    }

    async fn wait(mut result: watch::Receiver<Self>) -> Self {
        // Dropping the initiating future cancels the probe. Never interpret cancellation as success.
        if result.changed().await.is_err() {
            return Self::Unknown;
        }
        *result.borrow_and_update()
    }
}

impl Check {
    fn pending(&self) -> Option<watch::Receiver<Verdict>> {
        self.pending
            .as_ref()
            .filter(|rx| rx.has_changed().is_ok())
            .cloned()
    }
}

impl Account {
    pub(crate) fn uses_session(path: &str) -> bool {
        crate::client::is_write(path)
            || path == crate::account_actions::PROFILE
            || crate::personal::is_personal(path)
            || matches!(
                path,
                DIRECTORY
                    | DAILY
                    | PLAYLIST_FILES
                    | "/v2/personal_recommend"
                    | CATALOGUE_GRANT
                    | crate::quality::PRIVILEGE
                    | "/v2/get_list"
                    | "/v4/follow_list"
                    | "/v1/get_list"
                    | "/bsstrackercdngz/v2/query_musicclound_url"
            )
    }

    /// A registered session requires the original, independently restored receipt. Never
    /// install an identifier from a login snapshot or use it as a substitute for that receipt.
    fn restore(session: &[u8], mid: &str, dfid: &str) -> Result<Self> {
        if session.len() > 16384 {
            return Err(ApiError::InvalidInput);
        }
        let data: Value = serde_json::from_slice(session).map_err(|_| ApiError::InvalidInput)?;
        if data["mid"].as_str() != Some(mid) {
            return Err(ApiError::InvalidInput);
        }
        let user_id = text(&data, &["userid"]);
        write_id(&user_id)?;
        crate::account_actions::verify_owner(&data, &user_id)
            .map_err(|_| ApiError::InvalidInput)?;
        let token = data["token"].as_str().unwrap_or_default();
        if token.is_empty()
            || token == "0"
            || token.len() > 4096
            || token.chars().any(|c| c.is_control() || c.is_whitespace())
        {
            return Err(ApiError::InvalidInput);
        }
        match (data["version"].as_i64(), data.get("dfid")) {
            (Some(1), None) => {} // Legacy and unregistered logins have only an installation MID.
            (Some(2), Some(Value::String(bound))) if crate::registration::valid_dfid(bound) => {
                if bound != dfid {
                    // The account itself has not expired. Allow retry after local recovery.
                    return Err(ApiError::SessionUnconfirmed);
                }
            }
            _ => return Err(ApiError::InvalidInput),
        }
        Ok(Self {
            profile: Profile {
                user_id,
                nickname: text(&data, &["nickname"]),
                avatar: https(&text(&data, &["avatar"])).unwrap_or_default(),
            },
            token: token.to_owned(),
            vip_type: data["vip_type"].as_u64().unwrap_or(0),
            check: Mutex::default(),
            favorite_binding: Mutex::default(),
            writing: Mutex::default(),
            last_listen: Mutex::default(),
        })
    }

    fn directory_params(&self, page: i32, size: i32) -> Value {
        json!({"userid":self.profile.user_id,"token":self.token,"total_ver":979,"type":2,"page":page,"pagesize":size})
    }

    /// Only requests that arrived during a probe wait for its result. A later independent
    /// request can proceed after a timeout or challenge without replaying the blocked batch.
    async fn gate(&self) -> Result<()> {
        let pending = {
            let state = self.check.lock().await;
            if state.expired {
                return Err(ApiError::SessionExpired);
            }
            state.pending()
        };
        if let Some(result) = pending {
            let verdict = Verdict::wait(result).await;
            if verdict != Verdict::Valid {
                return Err(verdict.failed_request());
            }
        }
        Ok(())
    }

    /// Coalesce concurrent 20017s. The owner awaits and cancels the read-only probe directly.
    async fn confirm(&self, probe: impl Future<Output = Result<Value>>) -> ApiError {
        let mut check = self.check.lock().await;
        if check.expired {
            return ApiError::SessionExpired;
        }
        if let Some(result) = check.pending() {
            drop(check);
            return Verdict::wait(result).await.failed_request();
        }
        if check
            .checked_at
            .is_some_and(|when| when.elapsed() < Duration::from_secs(5))
        {
            return ApiError::SessionUnconfirmed;
        }
        let (tx, rx) = watch::channel(Verdict::Unknown);
        check.pending = Some(rx);
        drop(check);
        let verdict = match timeout(Duration::from_millis(2500), probe).await {
            Ok(Err(ApiError::SessionUnconfirmed)) => Verdict::Expired,
            Ok(Err(ApiError::Challenge)) => Verdict::Challenge,
            Ok(Ok(data)) if probe_valid(&data, &self.profile.user_id) => Verdict::Valid,
            _ => Verdict::Unknown,
        };
        let mut check = self.check.lock().await;
        check.expired = verdict == Verdict::Expired;
        check.checked_at = Some(Instant::now());
        check.pending = None;
        tx.send_replace(verdict);
        verdict.failed_request()
    }
}

/// Keep transport error checks and the read-only session probe on the same envelopes.
/// The first two are the original public response shapes. Never walk list items.
pub(crate) fn response_layers(data: &Value) -> [&Value; 4] {
    [data, &data["data"], &data["data"]["data"], &data["result"]]
}

/// Validate only response envelopes. A playlist creator or a song's author is not the account.
fn probe_valid(data: &Value, uid: &str) -> bool {
    number(&data["status"]) == Some(1)
        && crate::account_actions::verify_owner(data, uid).is_ok()
        && response_layers(data).iter().all(|row| {
            (row["status"].is_null() || number(&row["status"]) == Some(1))
                && (row["success"].is_null() || row["success"] == true)
                && (row["code"].is_null() || matches!(number(&row["code"]), Some(0 | 1 | 200)))
        })
}

impl BkClient {
    pub(crate) fn require_account(&self) -> Result<&Account> {
        self.account.as_ref().ok_or(ApiError::Denied)
    }

    pub(crate) async fn directory_page(&self, page: i32, size: i32) -> Result<Value> {
        let account = self.require_account()?;
        self.call(
            DIRECTORY,
            Some(CLOUD_LIST),
            json!({"plat":1}),
            Some(account.directory_params(page, size)),
        )
        .await
    }

    /// Pause requests for the affected identity. The failed operation is never replayed.
    pub(crate) async fn call(
        &self,
        path: &'static str,
        router: Option<&'static str>,
        fields: Value,
        payload: Option<Value>,
    ) -> Result<Value> {
        self.call_with_http(path, router, fields, payload, None)
            .await
    }

    /// An isolated pool is only for the catalogue grant. Its session checks and any
    /// confirmation probe still belong to this client, using the original pool for probes.
    pub(crate) async fn call_with_http(
        &self,
        path: &'static str,
        router: Option<&'static str>,
        fields: Value,
        payload: Option<Value>,
        http: Option<&reqwest::Client>,
    ) -> Result<Value> {
        let http = http
            .filter(|_| path == CATALOGUE_GRANT)
            .or(self.http.as_ref());
        let Some(account) = self
            .account
            .as_ref()
            .filter(|_| Account::uses_session(path))
        else {
            return self
                .execute_with_http(path, router, fields, payload, http)
                .await;
        };
        account.gate().await?;
        let response = self
            .execute_with_http(path, router, fields, payload, http)
            .await;
        if matches!(response, Err(ApiError::SessionUnconfirmed)) {
            let probe = async {
                if path == DIRECTORY {
                    self.execute(
                        DAILY,
                        Some(RECOMMENDATIONS),
                        json!({"platform":"ios"}),
                        None,
                    )
                    .await
                } else {
                    self.execute(
                        DIRECTORY,
                        Some(CLOUD_LIST),
                        json!({"plat":1}),
                        Some(account.directory_params(1, 1)),
                    )
                    .await
                }
            };
            return Err(account.confirm(probe).await);
        }
        // A concurrent confirmation may have completed during the network request.
        if matches!(account.gate().await, Err(ApiError::SessionExpired)) {
            return Err(ApiError::SessionExpired);
        }
        response
    }
}

fn valid_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= 512
        && !matches!(
            key.to_ascii_lowercase().as_str(),
            "0" | "null" | "undefined"
        )
        && key
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
}

/// Only the first-party challenge value can be embedded in the locally constructed QR URL.
fn qr_key(json: &Value) -> Result<&str> {
    let mut key = None;
    for row in [&json["data"], json] {
        for name in ["qrcode", "key"] {
            if let Some(value) = row.get(name) {
                let candidate = value
                    .as_str()
                    .filter(|v| valid_key(v))
                    .ok_or(ApiError::InvalidResponse)?;
                if key.is_some_and(|first| first != candidate) {
                    return Err(ApiError::InvalidResponse);
                }
                key = Some(candidate);
            }
        }
    }
    key.ok_or(ApiError::InvalidResponse)
}

/// A poll may carry a flat status (including expiration with data:null), or a status inside
/// a successful envelope. The login credentials have to come from that same status record.
fn qr_status(json: &Value) -> Result<(&Value, i32)> {
    let data = if json["data"].get("status").is_some() {
        if json
            .get("status")
            .is_some_and(|v| !matches!(number(v), Some(1 | 200)))
        {
            return Err(ApiError::InvalidResponse);
        }
        &json["data"]
    } else if json["data"].is_null() || json["data"].is_object() {
        json
    } else {
        return Err(ApiError::InvalidResponse);
    };
    match number(&data["status"]) {
        Some(status @ (0..=2 | 4)) => Ok((data, status as i32)),
        _ => Err(ApiError::InvalidResponse),
    }
}

/// QR login has its own state machine. Pending and expired are not transport failures.
pub(crate) fn validate_qr(json: &Value, path: &str) -> Result<()> {
    for row in [json, &json["data"]] {
        if (!row["success"].is_null() && row["success"] != true)
            || (!row["code"].is_null() && !matches!(number(&row["code"]), Some(0 | 1 | 200)))
        {
            return Err(ApiError::InvalidResponse);
        }
    }
    match path {
        QR_CHECK => qr_status(json).map(|_| ()),
        QR_CODE
            if json
                .get("status")
                .is_none_or(|v| matches!(number(v), Some(1 | 200))) =>
        {
            qr_key(json).map(|_| ())
        }
        _ => Err(ApiError::InvalidResponse),
    }
}

/// Persist only the confirmed account snapshot. Ignore device claims and other login fields
/// in the response. QR and mobile both bind to the original local installation receipt.
pub(crate) fn login_snapshot(data: &Value, mid: &str, dfid: &str) -> Result<Vec<u8>> {
    let mut profile = json!({
        "version":1,"mid":mid,
        "userid":text(data,&["userid","user_id"]),
        "token":data["token"],
        "nickname":text(data,&["nickname","username","userinfo.nickname"]),
        "avatar":text(data,&["pic","avatar","userinfo.pic"]),
        "vip_type":number(&data["vip_type"]).unwrap_or(0)
    });
    if dfid != "-" {
        profile["version"] = 2.into();
        profile["dfid"] = dfid.into();
    }
    let bytes = serde_json::to_vec(&profile).map_err(|_| ApiError::InvalidResponse)?;
    Account::restore(&bytes, mid, dfid).map_err(|_| ApiError::InvalidResponse)?;
    Ok(bytes)
}

fn qr_result(json: &Value, mid: &str, dfid: &str, expected_key: &str) -> Result<QrResult> {
    let (data, status) = qr_status(json)?;
    for row in [json, &json["data"]] {
        if row
            .get("qrcode")
            .is_some_and(|v| v.as_str() != Some(expected_key))
        {
            return Err(ApiError::InvalidResponse);
        }
    }
    let session = match status {
        0..=2 => Vec::new(),
        4 => {
            let user_id = text(data, &["userid", "user_id"]);
            crate::account_actions::verify_owner(json, &user_id)?;
            for row in [json, &json["data"]] {
                if row.get("token").is_some_and(|v| v != &data["token"]) {
                    return Err(ApiError::InvalidResponse);
                }
            }
            login_snapshot(data, mid, dfid)?
        }
        _ => return Err(ApiError::InvalidResponse),
    };
    Ok(QrResult { status, session })
}

#[uniffi::export]
impl BkClient {
    /// Bind a decrypted snapshot to a new client. Never retarget a pending network operation.
    pub fn with_session(&self, session: Vec<u8>) -> Result<Arc<Self>> {
        let installation = self.installation.for_login()?;
        let account = Account::restore(&session, &self.mid, installation.dfid())?;
        Ok(Arc::new(Self {
            http: self.http.clone(),
            mid: self.mid.clone(),
            installation,
            retry_at: Default::default(),
            catalogue_retry_at: Default::default(),
            cloud_retry_at: Default::default(),
            account: Some(account),
        }))
    }

    /// Display fields supplied at login. This does not perform a profile refresh.
    pub fn profile(&self) -> Result<Profile> {
        Ok(self.require_account()?.profile.clone())
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Called only when the user opens QR login. Encode the first-party URL locally.
    pub async fn qr_code(&self) -> Result<QrCode> {
        let _lease = self.installation.login_lease()?;
        let data = self
            .call(
                QR_CODE,
                None,
                json!({
                    "appid":1014,"type":1,"plat":4,"srcappid":2919,
                    "qrcode_txt":"https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=1005&"
                }),
                None,
            )
            .await?;
        let key = qr_key(&data)?.to_owned();
        Ok(QrCode {
            url: format!("https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode={key}"),
            key,
        })
    }

    /// One status read per UI poll. Waiting or expired results never contain a session.
    pub async fn qr_check(&self, key: String) -> Result<QrResult> {
        if !valid_key(&key) {
            return Err(ApiError::InvalidInput);
        }
        let _lease = self.installation.login_lease()?;
        let dev = format!("{:X}", md5::compute(format!("dev:{}", self.mid)));
        let data = self
            .call(
                QR_CHECK,
                None,
                json!({
                    "plat":4,"appid":1005,"srcappid":2919,"qrcode":key,"dev":&dev[..10]
                }),
                None,
            )
            .await?;
        qr_result(&data, &self.mid, self.installation.dfid(), &key)
    }

    /// Entries use IDs local to this account. They cannot be fed to the public playlist method.
    pub async fn user_playlists(&self, page: i32, size: i32) -> Result<CollectionPage> {
        self.require_account()?;
        let start = page_start(page, size)?;
        if size > 30 {
            return Err(ApiError::InvalidInput);
        }
        let json = self.directory_page(page, size).await?;
        collections(&json, start, size, CollectionKind::Account)
    }

    /// Read one page of the selected account playlist, including a collected list's local entries.
    pub async fn user_playlist(&self, id: String, page: i32, size: i32) -> Result<TrackPage> {
        let account = self.require_account()?;
        let start = page_start(page, size)?;
        if id.is_empty() {
            return Err(ApiError::InvalidInput);
        }
        let id = numeric_id(&id)?;
        let json = self
            .call(
                PLAYLIST_FILES,
                Some(CLOUD_LIST),
                json!({}),
                Some(json!({
                    "listid":id,"userid":account.profile.user_id,"type":0,"page":page,"pagesize":size,
                    "area_code":1,"allplatform":1,"show_cover":1,"token":account.token
                })),
            )
            .await?;
        crate::normalize::account_playlist_page(&json, id, start, size)
    }

    /// Daily recommendations follow the account-scoped desktop request contract.
    pub async fn daily(&self) -> Result<TrackPage> {
        self.require_account()?;
        let data = self
            .call(
                DAILY,
                Some(RECOMMENDATIONS),
                json!({"platform":"ios"}),
                None,
            )
            .await?;
        track_page(&data, 0, i32::MAX, false)
    }

    /// Fetch a fresh FM batch without reporting playback of any recommendation.
    pub async fn personal_fm(&self) -> Result<TrackPage> {
        let account = self.require_account()?;
        let tag = option_env!("BK_FM_TAG")
            .filter(|s| !s.is_empty())
            .ok_or(ApiError::Unconfigured)?;
        let mut body = json!({
            "action":"play","recommend_source_locked":0,"song_pool_id":0,"callerid":0,
            "m_type":1,"platform":"ios","area_code":1,"remain_songcnt":0,"is_overplay":0,
            "mode":"normal","fakem":tag,"userid":account.profile.user_id,"kguid":account.profile.user_id,
            "token":account.token
        });
        if account.vip_type > 0 {
            body["vip_type"] = account.vip_type.into();
        }
        let data = self
            .call(
                "/v2/personal_recommend",
                Some("persnfm.service.kugou.com"),
                json!({}),
                Some(body),
            )
            .await?;
        track_page(&data, 0, i32::MAX, false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn session(client: &BkClient, user: u32) -> Vec<u8> {
        qr_result(
            &json!({"data":{"status":4,"userid":user,"token":"placeholder",
            "pic":"file:///never","nickname":"测试用户","vip_type":0}}),
            &client.mid,
            client.installation.dfid(),
            "test-key",
        )
        .unwrap()
        .session
    }

    fn runtime() -> tokio::runtime::Runtime {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
    }

    #[test]
    fn pending_or_invalid_qr_never_contains_a_session() {
        for n in [0, 1, 2] {
            let data = json!({"data":{"status":n,"token":"unused","userid":3}});
            assert!(qr_result(&data, "test", "-", "test-key")
                .unwrap()
                .session
                .is_empty());
        }
        for bad in [
            json!({"status":4}),
            json!({"status":4,"userid":0,"token":"placeholder"}),
            json!({"status":3}),
            json!({"status":4,"userid":1,"token":{}}),
            json!({"status":4,"userid":1,"token":"placeholder","userinfo":{"userid":2,"nickname":"他人"}}),
            json!({"userid":2,"data":{"status":4,"user_id":1,"token":"placeholder"}}),
        ] {
            assert!(matches!(
                qr_result(&bad, "test", "-", "test-key"),
                Err(ApiError::InvalidResponse)
            ));
        }
        assert!(valid_key("sample-QR_key"));
        assert!(!valid_key("&extra=field"));
    }

    #[test]
    fn qr_confirmation_requires_one_challenge_record_and_canonical_identity() {
        for result in [
            json!({"status":4,"userid":21,"token":"placeholder"}),
            json!({"data":{"status":"4","user_id":"21","token":"placeholder","qrcode":"sample"}}),
            json!({"status":1,"data":{"status":4,"userid":21,"token":"placeholder",
                "userinfo":{"userid":"21","nickname":"样本"}}}),
        ] {
            let confirmed = qr_result(&result, "test", "-", "sample").unwrap();
            assert_eq!(confirmed.status, 4);
            let restored = Account::restore(&confirmed.session, "test", "-").unwrap();
            assert_eq!(restored.profile.user_id, "21");
        }
        for invalid in [
            json!({"status":4,"userid":21,"token":"placeholder","qrcode":"another"}),
            json!({"status":1,"qrcode":"other","data":{"status":4,"userid":21,"token":"placeholder"}}),
            json!({"status":1,"token":"different","data":{"status":4,"userid":21,"token":"placeholder"}}),
            json!({"status":1,"userid":21,"data":{"status":4,"token":"placeholder"}}),
            json!({"status":1,"token":"placeholder","data":{"status":4,"userid":21}}),
            json!({"status":4,"userid":21,"data":{"token":"placeholder"}}),
            json!({"status":0,"data":{"status":4,"userid":21,"token":"placeholder"}}),
            json!({"status":4,"userid":"021","token":"placeholder"}),
            json!({"status":4,"userid":21,"user_id":"22","token":"placeholder"}),
            json!({"status":4,"userid":21,"token":"bad\nvalue"}),
        ] {
            assert!(matches!(
                qr_result(&invalid, "test", "-", "sample"),
                Err(ApiError::InvalidResponse)
            ));
        }
        let expired = qr_result(&json!({"status":0,"data":null}), "test", "-", "sample").unwrap();
        assert_eq!(expired.status, 0);
        assert!(expired.session.is_empty());
    }

    #[test]
    fn corrupted_restores_cannot_change_user_or_installation() {
        let original = json!({"mid":"install","version":1,"userid":"21","token":"placeholder"});
        for (field, invalid) in [
            ("version", json!(2)),
            ("mid", json!("different")),
            ("userid", json!("+21")),
            ("userid", json!(" 21")),
            ("userid", json!("021")),
            ("userid", json!(0)),
            ("userid", json!("9007199254740992")),
            ("user_id", json!(22)),
            ("userinfo", json!({"userid":22})),
            ("token", json!("0")),
            ("token", json!("bad token")),
            ("token", json!("bad\u{0}token")),
            ("token", json!("a".repeat(4097))),
        ] {
            let mut changed = original.clone();
            changed[field] = invalid;
            assert!(matches!(
                Account::restore(changed.to_string().as_bytes(), "install", "-"),
                Err(ApiError::InvalidInput)
            ));
        }
    }

    #[test]
    fn registered_qr_login_waits_for_the_original_local_receipt() {
        use crate::registration::receipt;
        const UUID: &str = "00000000-0000-4000-8000-000000000067";
        let original = BkClient::new(UUID.into());
        let record = receipt(&original, "Sample-A");
        original.use_registration(record.clone()).unwrap();
        let bytes = session(&original, 101);
        let snapshot: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(snapshot["version"], 2);
        assert_eq!(snapshot["dfid"], "Sample-A");

        let restarted = BkClient::new(UUID.into());
        assert!(matches!(
            restarted.with_session(bytes.clone()),
            Err(ApiError::SessionUnconfirmed)
        ));
        let mut damaged = record.clone();
        damaged.pop();
        assert_eq!(
            restarted.use_registration(damaged),
            Err(ApiError::InvalidInput)
        );
        assert!(matches!(
            restarted.with_session(bytes.clone()),
            Err(ApiError::SessionUnconfirmed)
        ));
        assert_eq!(restarted.installation.dfid(), "-");
        assert!(matches!(restarted.profile(), Err(ApiError::Denied)));

        // A failed restore releases its read lease; a local reread can recover without a QR.
        restarted.use_registration(record).unwrap();
        let login = restarted.with_session(bytes.clone()).unwrap();
        assert_eq!(login.profile().unwrap().user_id, "101");
        assert_eq!(login.installation.dfid(), "Sample-A");

        let changed = BkClient::new(UUID.into());
        changed
            .use_registration(receipt(&changed, "sample-a"))
            .unwrap();
        assert!(matches!(
            changed.with_session(bytes.clone()),
            Err(ApiError::SessionUnconfirmed)
        ));
        assert_eq!(changed.installation.dfid(), "sample-a");
        let foreign = BkClient::new("00000000-0000-4000-8000-000000000068".into());
        foreign
            .use_registration(receipt(&foreign, "Sample-A"))
            .unwrap();
        assert!(matches!(
            foreign.with_session(bytes),
            Err(ApiError::InvalidInput)
        ));
    }

    #[test]
    fn legacy_qr_snapshots_remain_compatible_but_invalid_bindings_never_downgrade() {
        let guest = BkClient::new("original".into());
        let bytes = session(&guest, 101);
        let mut snapshot: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(snapshot["version"], 1);
        assert!(snapshot.get("dfid").is_none());
        assert_eq!(
            guest
                .with_session(bytes)
                .unwrap()
                .profile()
                .unwrap()
                .user_id,
            "101"
        );
        for (version, identity) in [
            (1, json!("Sample-A")),
            (1, Value::Null),
            (2, Value::Null),
            (2, json!("")),
            (2, json!("-")),
            (2, json!("bad value")),
            (2, json!(42)),
            (3, json!("Sample-A")),
        ] {
            snapshot["version"] = version.into();
            snapshot["dfid"] = identity;
            assert!(matches!(
                guest.with_session(serde_json::to_vec(&snapshot).unwrap()),
                Err(ApiError::InvalidInput)
            ));
        }
    }

    #[test]
    fn isolated_profiles_do_not_change_the_guest_or_share_authorization() {
        let guest = BkClient::new("install A".into());
        let first = guest.with_session(session(&guest, 101)).unwrap();
        let next = guest.with_session(session(&guest, 102)).unwrap();
        assert_eq!(first.profile().unwrap().user_id, "101");
        assert_eq!(next.profile().unwrap().user_id, "102");
        assert_eq!(first.profile().unwrap().avatar, "");
        assert!(matches!(guest.profile(), Err(ApiError::Denied)));
        let foreign = BkClient::new("install B".into());
        assert!(matches!(
            foreign.with_session(session(&guest, 101)),
            Err(ApiError::InvalidInput)
        ));
        assert!(matches!(
            guest.with_session(vec![1, 2, 3]),
            Err(ApiError::InvalidInput)
        ));
        for public in [
            "/v2/qrcode",
            "/v2/get_userinfo_qrcode",
            "/v2/search/song",
            "/download",
            "/ocean/v6/rank/list",
            "/mcomment/v1/cmtlist",
        ] {
            assert!(!Account::uses_session(public));
        }
        runtime().block_on(async {
            assert!(matches!(
                guest.user_playlists(1, 10).await,
                Err(ApiError::Denied)
            ));
            assert!(matches!(guest.daily().await, Err(ApiError::Denied)));
            assert!(matches!(guest.personal_fm().await, Err(ApiError::Denied)));
            assert!(matches!(
                guest.qr_check("bad?key".into()).await,
                Err(ApiError::InvalidInput)
            ));
        });
    }

    #[test]
    fn fresh_grant_keeps_the_session_gate_and_catalogue_cooldown() {
        runtime().block_on(async {
            let guest = BkClient::new("installation".into());
            let client = guest.with_session(session(&guest, 101)).unwrap();
            let item = crate::normalize::track(&json!({
                "hash":"a".repeat(32),"album_audio_id":42,"name":"合成样本"
            }))
            .unwrap();
            // Keep both calls offline, even if the session gate is bypassed by mistake.
            let mut headers = reqwest::header::HeaderMap::new();
            headers.insert(reqwest::header::RETRY_AFTER, "3600".parse().unwrap());
            client.catalogue_retry_at.observe(&headers).unwrap();
            assert!(matches!(
                client.resolve_fresh(item.clone(), "320".into()).await,
                Err(ApiError::RateLimited)
            ));
            client.require_account().unwrap().check.lock().await.expired = true;
            assert!(matches!(
                client.resolve_fresh(item, "320".into()).await,
                Err(ApiError::SessionExpired)
            ));
        });
    }

    #[test]
    fn account_playlist_id_does_not_replace_public_collection_id() {
        let data =
            json!({"data":{"info":[{"listid":0,"global_collection_id":"gl123","name":"收藏"}]}});
        let account = collections(&data, 0, 10, CollectionKind::Account).unwrap();
        let public = collections(&data, 0, 10, CollectionKind::Playlist).unwrap();
        assert_eq!(account.items[0].id, "0");
        assert_eq!(public.items[0].id, "gl123");
    }

    #[test]
    fn pending_requests_share_the_probe_outcome_without_replaying_the_original() {
        runtime().block_on(async {
            let guest = BkClient::new("installation".into());
            let other = guest.with_session(session(&guest, 102)).unwrap();
            // Feed synthetic replies through the same owner/error checks as a completed read.
            let checked = |path: &str, data: Value| {
                crate::client::validate_response(&data, path, Some("101")).map(|()| data)
            };
            for (probe, expected) in [
                (Ok(json!({"status":"1","data":{"userinfo":{"userid":101},"info":[{"userid":5}]}})), Ok(())),
                (Ok(json!({"status":1,"data":{"success":false}})), Err(ApiError::SessionUnconfirmed)),
                (Ok(json!({"status":1,"data":{"userid":101},"userinfo":{"userid":102}})), Err(ApiError::SessionUnconfirmed)),
                (
                    checked(DIRECTORY, json!({"status":1,"data":{"data":{"success":false}}})),
                    Err(ApiError::SessionUnconfirmed),
                ),
                (
                    checked(DAILY, json!({"status":1,"result":{"code":403}})),
                    Err(ApiError::SessionUnconfirmed),
                ),
                (
                    checked(DIRECTORY, json!({"status":1,"data":{"data":{"status":0}}})),
                    Err(ApiError::SessionUnconfirmed),
                ),
                (
                    checked(DAILY, json!({"error_code":20017,"result":{"userid":102}})),
                    Err(ApiError::SessionUnconfirmed),
                ),
                (
                    checked(DIRECTORY, json!({"error_code":20017,"data":{"data":{"err_code":20028}}})),
                    Err(ApiError::Challenge),
                ),
                (
                    checked(DAILY, json!({"status":0,"result":{"errcode":"20017"}})),
                    Err(ApiError::SessionExpired),
                ),
                (
                    checked(DIRECTORY, json!({"status":1,"data":{"data":{
                        "info":[{"error_code":20017,"userid":102}]
                    }}})),
                    Ok(()),
                ),
                (Err(ApiError::Timeout), Err(ApiError::SessionUnconfirmed)),
                (Err(ApiError::Challenge), Err(ApiError::Challenge)),
                (Err(ApiError::SessionUnconfirmed), Err(ApiError::SessionExpired)),
            ] {
                let client = guest.with_session(session(&guest, 101)).unwrap();
                let account = client.require_account().unwrap();
                let (tx,rx) = tokio::sync::oneshot::channel();
                let mut original = Box::pin(account.confirm(async { rx.await.unwrap() }));
                poll_pending(original.as_mut()).await;
                let mut waiting = Box::pin(account.gate());
                let mut duplicate = Box::pin(account.confirm(async { panic!("replayed probe") }));
                poll_pending(waiting.as_mut()).await;
                poll_pending(duplicate.as_mut()).await;
                assert!(other.require_account().unwrap().gate().await.is_ok());
                tx.send(probe).unwrap();
                let failed = original.await;
                assert_eq!(duplicate.await, failed);
                assert_eq!(waiting.await, expected);
                if expected == Err(ApiError::SessionExpired) {
                    assert_eq!(account.gate().await, Err(ApiError::SessionExpired));
                } else {
                    assert!(account.gate().await.is_ok());
                }
            }
        });
    }

    /// Poll synchronously up to the waiting point; a scheduler delay must not select the test order.
    async fn poll_pending<F: Future>(mut task: std::pin::Pin<&mut F>) {
        std::future::poll_fn(|cx| {
            assert!(task.as_mut().poll(cx).is_pending());
            std::task::Poll::Ready(())
        })
        .await;
    }

    #[test]
    fn cancelling_the_probe_releases_waiters_and_leaves_no_cached_success() {
        runtime().block_on(async {
            let guest = BkClient::new("installation".into());
            let client = guest.with_session(session(&guest, 101)).unwrap();
            let account = client.require_account().unwrap();
            let mut original = Box::pin(account.confirm(std::future::pending()));
            poll_pending(original.as_mut()).await;
            let mut waiting = Box::pin(account.gate());
            poll_pending(waiting.as_mut()).await;
            drop(original);
            assert_eq!(
                timeout(Duration::from_secs(1), waiting).await.unwrap(),
                Err(ApiError::SessionUnconfirmed)
            );
            assert!(account.gate().await.is_ok());
            assert_eq!(
                account.confirm(async { Err(ApiError::Challenge) }).await,
                ApiError::Challenge
            );
        });
    }

    #[test]
    fn a_stalled_probe_times_out_and_does_not_expire_the_session() {
        runtime().block_on(async {
            let guest = BkClient::new("installation".into());
            let client = guest.with_session(session(&guest, 101)).unwrap();
            let account = client.require_account().unwrap();
            let mut original = Box::pin(account.confirm(std::future::pending()));
            poll_pending(original.as_mut()).await;
            let mut waiting = Box::pin(account.gate());
            poll_pending(waiting.as_mut()).await;
            assert_eq!(
                timeout(Duration::from_secs(5), original).await.unwrap(),
                ApiError::SessionUnconfirmed
            );
            assert_eq!(waiting.await, Err(ApiError::SessionUnconfirmed));
            assert!(account.gate().await.is_ok());
        });
    }

    #[test]
    fn only_independent_expiry_can_sign_out_one_account() {
        runtime().block_on(async {
            let guest = BkClient::new("installation".into());
            let client = guest.with_session(session(&guest, 101)).unwrap();
            let second = guest.with_session(session(&guest, 102)).unwrap();
            let probes = Arc::new(AtomicUsize::new(0));
            let mut pending = vec![];
            for _ in 0..5 {
                let client = client.clone();
                let calls = probes.clone();
                pending.push(tokio::spawn(async move {
                    client
                        .require_account()
                        .unwrap()
                        .confirm(async {
                            calls.fetch_add(1, Ordering::Relaxed);
                            tokio::task::yield_now().await;
                            Err(ApiError::SessionUnconfirmed)
                        })
                        .await
                }));
            }
            for task in pending {
                assert_eq!(task.await.unwrap(), ApiError::SessionExpired);
            }
            assert_eq!(probes.load(Ordering::Relaxed), 1);
            assert!(matches!(
                client.daily().await,
                Err(ApiError::SessionExpired)
            ));
            assert!(!second.require_account().unwrap().check.lock().await.expired);
        });
    }

    #[test]
    fn network_failure_challenge_and_success_do_not_expire_credentials() {
        runtime().block_on(async {
            let guest = BkClient::new("installation".into());
            for probe in [
                Err(ApiError::Timeout),
                Err(ApiError::Challenge),
                Ok(json!({"status":1})),
            ] {
                let client = guest.with_session(session(&guest, 101)).unwrap();
                let account = client.require_account().unwrap();
                let error = account.confirm(async { probe }).await;
                assert!(matches!(
                    error,
                    ApiError::SessionUnconfirmed | ApiError::Challenge
                ));
                assert!(!account.check.lock().await.expired);
                assert_eq!(
                    account.confirm(async { panic!("duplicate probe") }).await,
                    ApiError::SessionUnconfirmed
                );
            }
        });
    }
}
