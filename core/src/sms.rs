//! Standard mobile sign-in, initiated by the user. Only the visitor client may submit a
//! phone number, and only in a POST body to the fixed HTTPS origin. Never retry either call.
use crate::{
    account_actions::verify_owner,
    account_protocol::MobileEnvelope,
    client::parameter_key,
    model::Result,
    normalize::{https, number, text},
    session::login_snapshot,
    ApiError, BkClient,
};
use serde_json::{json, Value};
use std::time::{SystemTime, UNIX_EPOCH};

pub(crate) const SEND: &str = "/v7/send_mobile_code";
pub(crate) const LOGIN: &str = "/v7/login_by_verifycode";

fn valid_phone(phone: &str) -> bool {
    phone.len() == 11
        && phone.starts_with('1')
        && matches!(phone.as_bytes()[1], b'3'..=b'9')
        && phone.bytes().all(|b| b.is_ascii_digit())
}

fn send_fields(phone: &str) -> Result<Value> {
    if !valid_phone(phone) {
        return Err(ApiError::InvalidInput);
    }
    Ok(json!({"businessid":5, "mobile":phone, "plat":3}))
}

/// Match the standard (non-lite) desktop request. Only the abbreviated mobile appears
/// outside the protected credential fields. Use no saved login or desktop device fields.
fn login_fields(phone: &str, code: &str, envelope: &MobileEnvelope) -> Result<Value> {
    if !valid_phone(phone)
        || !(1..=6).contains(&code.len())
        || !code.bytes().all(|b| b.is_ascii_digit())
    {
        return Err(ApiError::InvalidInput);
    }
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| ApiError::InvalidInput)?
        .as_millis() as u64;
    let key = parameter_key(&stamp.to_string())?;
    let (pk, params) = envelope.fields(stamp, &json!({"mobile":phone,"code":code}))?;
    Ok(
        json!({"plat":1, "support_multi":1, "t1":0, "t2":0, "t3":"MCwwLDAsMCwwLDAsMCwwLDA=",
        "clienttime_ms":stamp, "mobile":format!("{}*****{}", &phone[..2], &phone[10..]), "key":key,
        "pk":pk, "params":params}),
    )
}

/// Use the same four response layers and profile aliases as the account owner check.
fn rows(root: &Value) -> impl Iterator<Item = &Value> {
    [root, &root["data"], &root["data"]["data"], &root["result"]]
        .into_iter()
        .flat_map(|row| [row, &row["userinfo"]])
}

/// A device challenge always takes precedence. Login errors concern only this attempt and
/// may never mark a different, currently active account as expired.
pub(crate) fn validate(json: &Value, path: &str) -> Result<()> {
    check_fields(json, path, true)
}

fn check_fields(json: &Value, path: &str, require_status: bool) -> Result<()> {
    let mut failure = None;
    let mut rejected = false;
    for row in rows(json) {
        if !row["ssaCode"].is_null()
            || !row["ssa_code"].is_null()
            || ["error", "message", "msg"].iter().any(|k| {
                row[k]
                    .as_str()
                    .is_some_and(|v| v.to_lowercase().contains("bad behavior"))
            })
        {
            return Err(ApiError::Challenge);
        }
        for key in ["error_code", "errcode", "err_code"] {
            let Some(value) = row.get(key) else { continue };
            let reason = match number(value) {
                Some(0) => continue,
                Some(20028 | 34139 | 34123) => return Err(ApiError::Challenge),
                Some(20014 | 20015 | 30706 | 30799) => ApiError::RateLimited,
                Some(20020) if path == LOGIN => ApiError::CodeExpired,
                Some(20021 | 34182) if path == LOGIN => ApiError::CodeInvalid,
                Some(34175) if path == LOGIN => ApiError::MultipleAccounts,
                Some(_) => ApiError::Denied,
                None => ApiError::InvalidResponse,
            };
            if failure.as_ref().is_some_and(|prior| prior != &reason) {
                failure = Some(ApiError::InvalidResponse);
            } else {
                failure = Some(reason);
            }
        }
        rejected |= row.get("success").is_some_and(|v| v != true)
            || row.get("status").is_some_and(|v| number(v) != Some(1))
            || row
                .get("code")
                .is_some_and(|v| !matches!(number(v), Some(0 | 1 | 200)));
    }
    if let Some(reason) = failure {
        return Err(reason);
    }
    match number(&json["status"]) {
        Some(1) if !rejected => Ok(()),
        None if !require_status && !rejected => Ok(()),
        Some(0) => Err(ApiError::Denied),
        _ => Err(ApiError::InvalidResponse),
    }
}

/// Some accounts use a phone number as a display name. This snapshot can decorate the
/// settings page before a profile refresh, so don't copy a mobile number or a signed URL.
fn display_field(raw: String, token: &str) -> String {
    let digits: String = raw.chars().filter(char::is_ascii_digit).collect();
    if raw.contains(token)
        || raw.chars().any(char::is_control)
        || digits
            .as_bytes()
            .windows(11)
            .any(|s| s[0] == b'1' && matches!(s[1], b'3'..=b'9'))
    {
        return String::new();
    }
    raw
}

/// Do not merge unknown service fields into a durable login. In particular username, phone,
/// verification code, the protected reply and any suggested device identity are discarded.
fn confirmed(reply: &Value, protected: Option<&Value>, mid: &str, dfid: &str) -> Result<Vec<u8>> {
    let data = &reply["data"];
    if !data.is_object() {
        return Err(ApiError::InvalidResponse);
    }
    let source = protected.unwrap_or(data);
    if protected.is_some() {
        check_fields(source, LOGIN, false)?;
    }
    let mut user = text(source, &["userid", "user_id", "uid"]);
    if user.is_empty() {
        user = text(data, &["userid", "user_id", "uid"]);
    }
    verify_owner(reply, &user)?;
    verify_owner(source, &user)?;
    let token = source["token"]
        .as_str()
        .filter(|t| !t.is_empty())
        .ok_or(ApiError::InvalidResponse)?;
    for row in rows(reply).chain(rows(source)) {
        if row
            .get("token")
            .is_some_and(|v| !v.is_null() && v != "" && v != token)
        {
            return Err(ApiError::InvalidResponse);
        }
    }
    let nickname = display_field(text(data, &["nickname", "userinfo.nickname"]), token);
    let image = display_field(text(data, &["pic", "avatar", "userinfo.pic"]), token);
    let avatar = https(&image)
        .filter(|url| !url.contains(['?', '#', '%']))
        .unwrap_or_default();
    let profile = json!({
        "userid":user, "token":token, "vip_type":data["vip_type"],
        "nickname":nickname, "avatar":avatar
    });
    login_snapshot(&profile, mid, dfid)
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// One explicit user action sends one code. No message body is read from Android.
    pub async fn send_mobile_code(&self, phone: String) -> Result<()> {
        if self.account.is_some() {
            return Err(ApiError::InvalidInput);
        }
        let body = send_fields(&phone)?;
        let _lease = self.installation.login_lease()?;
        self.execute(SEND, None, json!({}), Some(body)).await?;
        Ok(())
    }

    /// Return the same bounded, installation-bound opaque snapshot used by QR sign-in.
    pub async fn login_by_mobile(&self, phone: String, code: String) -> Result<Vec<u8>> {
        if self.account.is_some() {
            return Err(ApiError::InvalidInput);
        }
        let envelope = MobileEnvelope::new()?;
        let body = login_fields(&phone, &code, &envelope)?;
        let _lease = self.installation.login_lease()?;
        let reply = self.execute(LOGIN, None, json!({}), Some(body)).await?;
        let secure = match reply["data"].get("secu_params") {
            Some(Value::String(s)) if !s.is_empty() => Some(envelope.open(s)?),
            Some(Value::String(_) | Value::Null) | None => None,
            _ => return Err(ApiError::InvalidResponse),
        };
        confirmed(&reply, secure.as_ref(), &self.mid, self.installation.dfid())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session::Account;

    #[test]
    fn credentials_stay_on_guest_posts_and_invalid_inputs_are_local_errors() {
        assert!(!Account::uses_session(SEND) && !Account::uses_session(LOGIN));
        let phone = format!("13{}", "0".repeat(9));
        assert_eq!(
            send_fields(&phone).unwrap(),
            json!({"businessid":5,"mobile":phone,"plat":3})
        );
        let env = MobileEnvelope::new().unwrap();
        for bad in [
            "",
            "123",
            "1/000000000",
            "13x00000000",
            " 13000000000",
            "１３",
        ] {
            assert_eq!(send_fields(bad), Err(ApiError::InvalidInput));
            assert_eq!(login_fields(bad, "1", &env), Err(ApiError::InvalidInput));
        }
        for bad in ["", " ", "abcdef", "1234567", "12.3", "１２"] {
            assert_eq!(login_fields(&phone, bad, &env), Err(ApiError::InvalidInput));
        }
        if option_env!("BK_RSA_PUBLIC_DER").is_some() && option_env!("BK_PARAMS_SALT").is_some() {
            let data = login_fields(&phone, "002541", &env).unwrap();
            assert_eq!(data["mobile"], "13*****0");
            assert_eq!(
                env.open(data["params"].as_str().unwrap()).unwrap(),
                json!({"mobile":phone,"code":"002541"})
            );
            for key in ["token", "userid", "code", "password", "dfid", "dev"] {
                assert!(data.get(key).is_none())
            }
        }
    }

    #[test]
    fn errors_and_challenges_are_scoped_to_the_single_attempt() {
        for (code, expected) in [
            (20021, ApiError::CodeInvalid),
            (34182, ApiError::CodeInvalid),
            (20020, ApiError::CodeExpired),
            (34175, ApiError::MultipleAccounts),
            (20015, ApiError::RateLimited),
            (20017, ApiError::Denied),
            (20028, ApiError::Challenge),
        ] {
            assert_eq!(
                validate(&json!({"status":0,"data":{"error_code":code}}), LOGIN),
                Err(expected)
            );
        }
        assert_eq!(
            validate(
                &json!({"status":1,"errcode":20021,"data":{"ssaCode":1}}),
                LOGIN
            ),
            Err(ApiError::Challenge)
        );
        assert!(validate(&json!({"status":1,"error_code":0}), SEND).is_ok());
        for bad in [
            json!({"status":0}),
            json!({"data":{"status":1}}),
            json!({"status":1,"data":{"success":false}}),
            json!({"status":1,"code":500}),
            json!({"status":1,"data":{"status":0}}),
        ] {
            assert!(validate(&bad, SEND).is_err());
            assert!(validate(&bad, LOGIN).is_err());
        }
    }

    #[test]
    fn login_is_bound_to_local_identity_and_no_mobile_fields_survive() {
        let guest = BkClient::new("sample-installation".into());
        let reply = json!({"status":1,"data":{"userid":42,"username":"private","mobile":"private","code":"private",
            "secu_params":"private","dfid":"private","nickname":"test"}});
        let result = json!({"userid":"42","token":"sample"});
        let bytes = confirmed(&reply, Some(&result), &guest.mid, "-").unwrap();
        assert!(!std::str::from_utf8(&bytes).unwrap().contains("private"));
        let account = guest.with_session(bytes.clone()).unwrap();
        assert_eq!(account.profile().unwrap().user_id, "42");
        assert!(BkClient::new("other".into()).with_session(bytes).is_err());
        let bound = confirmed(&reply, Some(&result), &guest.mid, "sample-receipt").unwrap();
        assert!(matches!(
            guest.with_session(bound),
            Err(ApiError::SessionUnconfirmed)
        ));
    }

    #[test]
    fn mobile_and_temporary_avatar_parameters_do_not_enter_the_profile() {
        for image in [
            "https://img.kgimg.com/avatar.jpg?token=private",
            "https://img.kgimg.com/p.jpg#private",
            "https://img.kgimg.com/13000000000.jpg",
            "https://example.test/avatar.jpg",
        ] {
            let data = json!({"data":{"userid":"42","token":"sample","nickname":"用户 130-0000-0000","pic":image}});
            let profile: Value =
                serde_json::from_slice(&confirmed(&data, None, "mid", "-").unwrap()).unwrap();
            assert_eq!(profile["nickname"], "");
            assert_eq!(profile["avatar"], "");
        }
    }

    #[test]
    fn an_inner_error_or_shadow_credential_cannot_confirm_a_login() {
        let plain = json!({"status":1,"data":{"userid":"42","token":"sample"}});
        for hidden in [
            json!({"status":0}),
            json!({"success":false}),
            json!({"error_code":20021}),
            json!({"ssaCode":"challenge"}),
            json!({"data":{"userinfo":{"token":"other"}}}),
            json!({"result":{"token":"other"}}),
        ] {
            let mut inner = hidden;
            inner["token"] = "sample".into();
            assert!(confirmed(&plain, Some(&inner), "mid", "-").is_err());
        }
        for mut reply in [
            json!({"userinfo":{"token":"other"}}),
            json!({"result":{"userinfo":{"token":"other"}}}),
        ] {
            reply["data"] = plain["data"].clone();
            assert!(confirmed(&reply, None, "mid", "-").is_err());
        }
    }

    #[test]
    fn conflicting_or_missing_credentials_never_replace_a_login() {
        let plain = json!({"status":1,"data":{"userid":"42","token":"sample"}});
        assert!(confirmed(&plain, None, "mid", "-").is_ok());
        for extra in [
            json!({"userid":43,"token":"sample"}),
            json!({"token":"other"}),
            json!({"userinfo":{"uid":"43"},"token":"sample"}),
            json!({}),
        ] {
            assert!(confirmed(&plain, Some(&extra), "mid", "-").is_err());
        }
        for bad in [
            json!({"userid":43,"data":plain["data"]}),
            json!({"token":"conflict","data":plain["data"]}),
            json!({"data":{"userid":"0","token":"sample"}}),
            json!({"data":{"userid":"42"}}),
        ] {
            assert!(confirmed(&bad, None, "mid", "-").is_err());
        }
    }
}
