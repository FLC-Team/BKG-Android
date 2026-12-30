//! Account-scoped profile, artist relationship and listening-history operations.
use crate::{
    account_protocol::{account_field, follow_fields},
    api::write_id,
    client::{parameter_key, APP_ID, CLIENT_VERSION},
    model::Result,
    normalize::text,
    session::Account,
    ApiError, BkClient, UserProfile,
};
use serde_json::{json, Value};

pub(crate) const PROFILE: &str = "/v3/get_my_info";
pub(crate) const UPDATE_PROFILE: &str = "/v1/update_userinfo";
pub(crate) const FOLLOW: &str = "/followservice/v3/follow_singer";
pub(crate) const UNFOLLOW: &str = "/followservice/v3/unfollow_singer";
pub(crate) const UPLOAD: &str = "/playhistory/v1/upload_songs";

pub(crate) fn is_write(path: &str) -> bool {
    matches!(path, UPDATE_PROFILE | FOLLOW | UNFOLLOW | UPLOAD)
}

/// The plain date must round-trip without a timezone conversion or day rollover.
fn valid_birthday(date: &str) -> bool {
    let bytes = date.as_bytes();
    if bytes.len() != 10
        || bytes[4] != b'-'
        || bytes[7] != b'-'
        || bytes
            .iter()
            .enumerate()
            .any(|(i, b)| i != 4 && i != 7 && !b.is_ascii_digit())
    {
        return false;
    }
    let year = date[..4].parse::<u16>().unwrap_or_default();
    let month = date[5..7].parse::<u8>().unwrap_or_default();
    let day = date[8..].parse::<u8>().unwrap_or_default();
    let last = match month {
        2 if year.is_multiple_of(400) || year.is_multiple_of(4) && !year.is_multiple_of(100) => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        _ => return false,
    };
    (1..=last).contains(&day)
}

/// Check every supported account envelope independently, including a top-level userinfo.
/// Never descend into collection entries, which may identify a followed listener or a creator.
pub(crate) fn verify_owner(data: &Value, uid: &str) -> Result<()> {
    for root in [data, &data["data"], &data["data"]["data"], &data["result"]] {
        for row in [root, &root["userinfo"]] {
            for key in ["userid", "user_id", "uid"] {
                match &row[key] {
                    Value::Null => (),
                    Value::String(id) if id == uid => (),
                    Value::Number(id) if id.to_string() == uid => (),
                    _ => return Err(ApiError::InvalidResponse),
                }
            }
        }
    }
    Ok(())
}

/// Read the desktop account's four editable fields only, with no credential or nested payload.
fn read_profile(data: &Value, uid: &str) -> Result<UserProfile> {
    verify_owner(data, uid)?;
    let root = data.get("data").unwrap_or(data);
    let row = root.get("userinfo").unwrap_or(root);
    let nickname = row["nickname"]
        .as_str()
        .or_else(|| row["username"].as_str())
        .ok_or(ApiError::InvalidResponse)?;
    let sex = text(row, &["sex"]);
    let birthday = row["birthday"]
        .as_str()
        .filter(|s| s.is_empty() || valid_birthday(s));
    Ok(UserProfile {
        user_id: uid.to_owned(),
        nickname: nickname.to_owned(),
        signature: row["signature"].as_str().unwrap_or_default().to_owned(),
        sex: if matches!(sex.as_str(), "0" | "1" | "2") {
            sex
        } else {
            String::new()
        },
        birthday: birthday.unwrap_or_default().to_owned(),
        signature_known: row["signature"].is_string(),
        birthday_known: birthday.is_some(),
    })
}

/// Kotlin null omits a field. Empty strings deliberately clear signature or birthday.
fn patch(
    nickname: Option<&str>,
    signature: Option<&str>,
    sex: Option<&str>,
    birthday: Option<&str>,
) -> Result<Value> {
    let mut data = json!({});
    if let Some(value) = nickname.map(str::trim) {
        if value.is_empty() || value.encode_utf16().count() > 50 {
            return Err(ApiError::InvalidInput);
        }
        data["nickname"] = value.into();
    }
    if let Some(value) = signature {
        if value.encode_utf16().count() > 200 {
            return Err(ApiError::InvalidInput);
        }
        data["signature"] = value.into();
    }
    if let Some(value) = sex {
        if !matches!(value, "0" | "1" | "2") {
            return Err(ApiError::InvalidInput);
        }
        data["sex"] = value.into();
    }
    if let Some(value) = birthday {
        if !value.is_empty() && !valid_birthday(value) {
            return Err(ApiError::InvalidInput);
        }
        data["birthday"] = value.into();
    }
    if data == json!({}) {
        return Err(ApiError::InvalidInput);
    }
    Ok(data)
}

/// These gateway requests share the query timestamp, but each has its own account envelope.
pub(crate) fn authorize(path: &str, body: &mut Value, now: u64, account: &Account) -> Result<()> {
    let user = &account.profile.user_id;
    let uid = write_id(user)?;
    match path {
        PROFILE => {
            *body = json!({"userid":uid, "usertype":1, "visit_time":now, "p":account_field(now, &account.token)?});
        }
        FOLLOW | UNFOLLOW => {
            let (p, params) = follow_fields(now, &body["singerid"], &account.token)?;
            // The desktop follow module casts the IDs to numbers; unfollow retains their strings.
            body["userid"] = if path == FOLLOW {
                uid.into()
            } else {
                user.clone().into()
            };
            body["p"] = p.into();
            body["params"] = params.into();
        }
        UPLOAD => {
            body["userid"] = user.clone().into();
            body["token"] = account.token.clone().into();
        }
        _ => return Err(ApiError::InvalidInput),
    }
    Ok(())
}

fn follow_body(id: &str, follow: bool) -> Result<Value> {
    let singer = write_id(id)?;
    let singer = if follow {
        Value::from(singer)
    } else {
        Value::from(id)
    };
    Ok(json!({"plat":0,"source":7,"singerid":singer}))
}

/// A success for a different artist or the opposite relationship cannot confirm this write.
fn verify_follow(response: &Value, id: &str, follow: bool) -> Result<()> {
    for row in [response, &response["data"]] {
        for key in ["singerid", "singer_id", "author_id"] {
            if !row[key].is_null() && text(row, &[key]) != id {
                return Err(ApiError::WriteUnknown);
            }
        }
        for key in ["is_follow", "followed", "isFollow"] {
            if !row[key].is_null() {
                let state = row[key]
                    .as_bool()
                    .or_else(|| match text(row, &[key]).as_str() {
                        "0" => Some(false),
                        "1" => Some(true),
                        _ => None,
                    });
                if state != Some(follow) {
                    return Err(ApiError::WriteUnknown);
                }
            }
        }
    }
    Ok(())
}

fn listen_body(mxid: u64, time: i64) -> Result<Value> {
    if !(1..100_000_000_000).contains(&time) {
        return Err(ApiError::InvalidInput);
    }
    Ok(json!({"songs":[{"mxid":mxid,"op":1,"ot":time,"pc":1}]}))
}

impl BkClient {
    /// This host uses only a signed JSON body. No query, plaintext session token or HTTP fallback.
    pub(crate) fn profile_request(
        &self,
        client: &reqwest::Client,
        now: u64,
        data: Value,
    ) -> Result<reqwest::RequestBuilder> {
        let account = self.require_account()?;
        let user = write_id(&account.profile.user_id)?;
        let body = json!({
            "clienttime":now, "appid":APP_ID, "clientver":CLIENT_VERSION, "uuid":"-",
            "mid":self.mid, "userid":user, "key":parameter_key(&now.to_string())?,
            "p":account_field(now, &account.token)?, "data":data
        });
        Ok(client
            .post(format!("https://update.user.kugou.com{UPDATE_PROFILE}"))
            .header("content-type", "application/json")
            .body(body.to_string()))
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Load the private editor fields on demand. The immutable QR login snapshot is unchanged.
    pub async fn user_profile(&self) -> Result<UserProfile> {
        let uid = &self.require_account()?.profile.user_id;
        let data = self
            .call(
                PROFILE,
                Some("usercenter.kugou.com"),
                json!({"plat":1}),
                Some(json!({})),
            )
            .await?;
        read_profile(&data, uid)
    }

    /// Submit only the explicitly edited fields once. Re-read userProfile after an uncertain result.
    pub async fn update_profile(
        &self,
        nickname: Option<String>,
        signature: Option<String>,
        sex: Option<String>,
        birthday: Option<String>,
    ) -> Result<()> {
        let account = self.require_account()?;
        let data = patch(
            nickname.as_deref(),
            signature.as_deref(),
            sex.as_deref(),
            birthday.as_deref(),
        )?;
        let _guard = account
            .writing
            .try_lock()
            .map_err(|_| ApiError::WriteRejected)?;
        self.call(UPDATE_PROFILE, None, json!({}), Some(data))
            .await?;
        Ok(())
    }

    /// Apply the requested relationship to an explicit artist ID, never to a user ID.
    pub async fn set_artist_follow(&self, id: String, follow: bool) -> Result<()> {
        let account = self.require_account()?;
        let body = follow_body(&id, follow)?;
        let _guard = account
            .writing
            .try_lock()
            .map_err(|_| ApiError::WriteRejected)?;
        let path = if follow { FOLLOW } else { UNFOLLOW };
        let data = self.call(path, None, json!({}), Some(body)).await?;
        verify_follow(&data, &id, follow)
    }

    /// Submit one already qualified play. The player owns opt-in, playback timing and instance IDs.
    pub async fn upload_play_history(&self, album_audio_id: String, time: i64) -> Result<()> {
        let account = self.require_account()?;
        let mxid = write_id(&album_audio_id)?;
        let body = listen_body(mxid, time)?;
        let mut last = account
            .last_listen
            .try_lock()
            .map_err(|_| ApiError::WriteRejected)?;
        if *last == Some((mxid, time)) {
            return Err(ApiError::WriteRejected);
        }
        // A cancelled request can already have reached the service. Never replay this instance.
        *last = Some((mxid, time));
        self.call(UPLOAD, None, json!({"plat":3}), Some(body))
            .await?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    /// All account tests use an isolated snapshot. Removing the HTTP client makes dispatch impossible.
    fn fixture() -> Arc<BkClient> {
        let guest = BkClient::new("unit-test-device".into());
        let bytes = serde_json::to_vec(&json!({
            "version":1,"mid":guest.mid,"userid":"123","token":"placeholder","nickname":"测试用户"
        }))
        .unwrap();
        let mut client = guest.with_session(bytes).unwrap();
        Arc::get_mut(&mut client).unwrap().http = None;
        client
    }

    #[test]
    fn profile_read_checks_ownership_and_preserves_explicit_clear_values() {
        let data = json!({"data":{"userinfo":{"userid":123,"nickname":"名称","signature":"","birthday":"","sex":0}}});
        assert!(verify_owner(&data, "123").is_ok());
        let fields = read_profile(&data, "123").unwrap();
        assert_eq!(fields.sex, "0");
        assert!(fields.signature_known && fields.birthday_known);
        assert!(fields.signature.is_empty() && fields.birthday.is_empty());
        let fields = read_profile(
            &json!({"username":"别名","birthday":"2025-02-29","sex":9}),
            "123",
        )
        .unwrap();
        assert_eq!(fields.nickname, "别名");
        assert!(!fields.birthday_known && !fields.signature_known);
        assert!(fields.birthday.is_empty() && fields.sex.is_empty());
        assert!(read_profile(&json!({"data":{"userinfo":{"nickname":false}}}), "123").is_err());
        for data in [
            json!({"userid":456,"data":{"userid":123}}),
            json!({"data":{"userid":456,"userinfo":{"userid":123}}}),
            json!({"data":{"userinfo":{"userid":456}}}),
            json!({"userid":{}}),
            json!({"userid":123, "user_id":"456"}),
            json!({"data":{"nickname":"本账号","userid":123},"userinfo":{"userid":456}}),
            json!({"result":{"userinfo":{"userid":"456"}}}),
            json!({"data":{"data":{"uid":456}}}),
        ] {
            assert_eq!(verify_owner(&data, "123"), Err(ApiError::InvalidResponse));
            assert!(matches!(
                read_profile(&data, "123"),
                Err(ApiError::InvalidResponse)
            ));
        }
    }

    #[test]
    fn all_profile_wrappers_and_write_receipts_reject_conflicting_accounts() {
        for key in ["userid", "user_id", "uid"] {
            for foreign in [json!(456), json!("456")] {
                let row = json!({key:foreign, "nickname":"其他账号"});
                for data in [
                    row.clone(),
                    json!({"userinfo":row}),
                    json!({"data":row}),
                    json!({"data":{"userinfo":row}}),
                ] {
                    assert!(matches!(
                        read_profile(&data, "123"),
                        Err(ApiError::InvalidResponse)
                    ));
                    assert_eq!(
                        crate::playlists::write_error(verify_owner(&data, "123").unwrap_err()),
                        ApiError::WriteUnknown
                    );
                }
            }
        }
        let valid = json!({"userinfo":{"userid":"123","nickname":"本账号"}});
        let result = read_profile(&valid, "123").unwrap();
        assert_eq!(result.user_id, "123");
        assert_eq!(result.nickname, "本账号");
        assert!(verify_owner(
            &json!({"data":{"userid":123,"list":[{"userid":456}]}}),
            "123"
        )
        .is_ok());
    }

    #[test]
    fn profile_patch_omits_unchanged_fields_and_validates_utf16_and_calendar_dates() {
        assert_eq!(
            patch(Some(" 昵称 "), None, Some("0"), None).unwrap(),
            json!({"nickname":"昵称","sex":"0"})
        );
        assert_eq!(
            patch(None, Some(""), None, Some("")).unwrap(),
            json!({"signature":"","birthday":""})
        );
        assert_eq!(
            patch(None, Some("  保留空格 "), None, None).unwrap(),
            json!({"signature":"  保留空格 "})
        );
        assert!(patch(
            Some(&"🎵".repeat(25)),
            Some(&"字".repeat(200)),
            Some("2"),
            Some("2000-02-29")
        )
        .is_ok());
        for data in [
            patch(None, None, None, None),
            patch(Some("  "), None, None, None),
            patch(Some(&"🎵".repeat(26)), None, None, None),
            patch(None, Some(&"🎵".repeat(101)), None, None),
            patch(None, None, Some("3"), None),
            patch(None, None, Some(""), None),
        ] {
            assert_eq!(data, Err(ApiError::InvalidInput));
        }
        for date in [
            "1900-02-29",
            "2023-02-29",
            "2024-2-29",
            "2025-04-31",
            "2025-00-01",
            "2025-01-00",
            "甲23-01-01",
        ] {
            assert_eq!(
                patch(None, None, None, Some(date)),
                Err(ApiError::InvalidInput)
            );
        }
    }

    #[test]
    fn profile_update_is_an_https_post_without_a_query_or_plaintext_token() {
        let client = fixture();
        let transport = reqwest::Client::builder().https_only(true).build().unwrap();
        let data = patch(None, Some(""), None, Some("2024-02-29")).unwrap();
        let request = client.profile_request(&transport, 123, data.clone());
        if option_env!("BK_RSA_PUBLIC_DER").is_none() || option_env!("BK_PARAMS_SALT").is_none() {
            assert!(matches!(request, Err(ApiError::Unconfigured)));
            return;
        }
        let request = request.unwrap().build().unwrap();
        assert_eq!(request.method(), reqwest::Method::POST);
        assert_eq!(request.url().scheme(), "https");
        assert_eq!(request.url().host_str(), Some("update.user.kugou.com"));
        assert_eq!(request.url().path(), UPDATE_PROFILE);
        assert!(request.url().query().is_none());
        let payload: Value =
            serde_json::from_slice(request.body().unwrap().as_bytes().unwrap()).unwrap();
        assert_eq!(payload["data"], data);
        assert_eq!(payload["userid"], 123);
        assert_eq!(payload["clienttime"], 123);
        assert_eq!(payload["mid"], client.mid);
        assert_eq!(payload["key"], parameter_key("123").unwrap());
        assert!(payload.get("token").is_none() && payload.get("signature").is_none());
        assert!(!payload.to_string().contains("placeholder"));
        let mut read = json!({});
        authorize(PROFILE, &mut read, 123, client.require_account().unwrap()).unwrap();
        assert_eq!(read["visit_time"], 123);
        assert_eq!(read["usertype"], 1);
        assert_eq!(read["p"], payload["p"]);
        assert!(read.get("token").is_none());
    }

    #[test]
    fn follow_and_unfollow_preserve_distinct_wire_id_types_and_check_returned_target() {
        let client = fixture();
        for (path, follow) in [(FOLLOW, true), (UNFOLLOW, false)] {
            let mut body = follow_body("42", follow).unwrap();
            assert_eq!(
                body["singerid"],
                if follow { json!(42) } else { json!("42") }
            );
            assert_eq!(body["source"], 7);
            assert_eq!(body["plat"], 0);
            let result = authorize(path, &mut body, 123, client.require_account().unwrap());
            if option_env!("BK_RSA_PUBLIC_DER").is_some() {
                result.unwrap();
                assert_eq!(
                    body["userid"],
                    if follow { json!(123) } else { json!("123") }
                );
                assert!(!body.to_string().contains("placeholder"));
                assert!(body.get("token").is_none());
                for key in ["p", "params"] {
                    let encoded = body[key].as_str().unwrap();
                    assert!(
                        encoded.len() >= 32
                            && encoded
                                .bytes()
                                .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
                    );
                }
            } else {
                assert_eq!(result, Err(ApiError::Unconfigured));
            }
            assert!(verify_follow(
                &json!({"data":{"singerid":42,"is_follow":follow}}),
                "42",
                follow
            )
            .is_ok());
            assert_eq!(
                verify_follow(&json!({"data":{"singerid":44}}), "42", follow),
                Err(ApiError::WriteUnknown)
            );
            assert_eq!(
                verify_follow(&json!({"data":{"followed":!follow}}), "42", follow),
                Err(ApiError::WriteUnknown)
            );
        }
        for wrong in ["", "0", "001", "-4", "+5", "9007199254740992", "abc"] {
            assert_eq!(follow_body(wrong, true), Err(ApiError::InvalidInput));
        }
    }

    #[test]
    fn uploads_use_one_catalogue_id_and_seconds_and_never_replay_the_last_event() {
        let client = fixture();
        let account = client.require_account().unwrap();
        let mut body = listen_body(42, 1_700_000_000).unwrap();
        assert_eq!(
            body,
            json!({"songs":[{"mxid":42,"op":1,"pc":1,"ot":1700000000}]})
        );
        authorize(UPLOAD, &mut body, 123, account).unwrap();
        assert_eq!(body["userid"], "123");
        assert!(body["token"].is_string());
        for time in [-1, 0, 100_000_000_000, 1_700_000_000_000] {
            assert_eq!(listen_body(42, time), Err(ApiError::InvalidInput));
        }
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                assert_eq!(
                    client.upload_play_history("042".into(), 123).await,
                    Err(ApiError::InvalidInput)
                );
                assert!(matches!(
                    client.upload_play_history("42".into(), 123).await,
                    Err(ApiError::Network | ApiError::Unconfigured)
                ));
                assert_eq!(
                    client.upload_play_history("42".into(), 123).await,
                    Err(ApiError::WriteRejected)
                );
                let next = fixture();
                assert!(next
                    .require_account()
                    .unwrap()
                    .last_listen
                    .lock()
                    .await
                    .is_none());
            });
    }

    #[test]
    fn anonymous_calls_and_concurrent_editor_writes_stop_before_transport() {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                let mut guest = BkClient::new("fixture".into());
                Arc::get_mut(&mut guest).unwrap().http = None;
                assert!(matches!(guest.user_profile().await, Err(ApiError::Denied)));
                assert_eq!(
                    guest
                        .update_profile(Some("名称".into()), None, None, None)
                        .await,
                    Err(ApiError::Denied)
                );
                assert_eq!(
                    guest.set_artist_follow("42".into(), true).await,
                    Err(ApiError::Denied)
                );
                assert_eq!(
                    guest.upload_play_history("42".into(), 123).await,
                    Err(ApiError::Denied)
                );
                let client = fixture();
                let _held = client.require_account().unwrap().writing.lock().await;
                assert_eq!(
                    client
                        .update_profile(None, Some("".into()), None, None)
                        .await,
                    Err(ApiError::WriteRejected)
                );
                assert_eq!(
                    client.set_artist_follow("42".into(), false).await,
                    Err(ApiError::WriteRejected)
                );
            });
    }
}
