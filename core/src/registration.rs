//! Optional, explicit installation registration. Construction and restoration never send a request.
use crate::{model::Result, ApiError, BkClient};
use serde_json::{json, Value};
use std::sync::{Arc, OnceLock};
use tokio::sync::{OwnedRwLockReadGuard, RwLock, RwLockWriteGuard};

pub(crate) const REGISTER: &str = "/risk/v3/r_register_dev";
const VERSION: &[u8] = b"BKD\x01";

struct Registration {
    guid: String,
    eligible: bool,
    dfid: OnceLock<String>,
    gate: Arc<RwLock<()>>,
}

/// Each signed-in client holds a read lease for its lifetime, including outstanding calls.
/// Registration takes an exclusive lease without blocking the caller or queueing a later write.
pub(crate) struct Installation {
    shared: Arc<Registration>,
    _login: Option<OwnedRwLockReadGuard<()>>,
}

fn installation_uuid(value: &str) -> bool {
    value.len() == 36
        && value != "00000000-0000-0000-0000-000000000000"
        && value.bytes().enumerate().all(|(i, byte)| match i {
            8 | 13 | 18 | 23 => byte == b'-',
            _ => byte.is_ascii_hexdigit(),
        })
}

pub(crate) fn valid_dfid(value: &str) -> bool {
    (2..=128).contains(&value.len())
        && !value.eq_ignore_ascii_case("null")
        && !value.eq_ignore_ascii_case("undefined")
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || b"._+/=~-".contains(&byte))
}

impl Installation {
    pub(crate) fn new(device_id: &str, guid: String) -> Self {
        Self {
            shared: Arc::new(Registration {
                eligible: installation_uuid(device_id),
                guid,
                dfid: OnceLock::new(),
                gate: Arc::new(RwLock::new(())),
            }),
            _login: None,
        }
    }

    pub(crate) fn login_lease(&self) -> Result<OwnedRwLockReadGuard<()>> {
        self.shared
            .gate
            .clone()
            .try_read_owned()
            .map_err(|_| ApiError::WriteRejected)
    }

    pub(crate) fn for_login(&self) -> Result<Self> {
        Ok(Self {
            shared: self.shared.clone(),
            _login: Some(self.login_lease()?),
        })
    }

    pub(crate) fn dfid(&self) -> &str {
        self.shared.dfid.get().map_or("-", String::as_str)
    }

    fn exclusive(&self) -> Result<RwLockWriteGuard<'_, ()>> {
        if !self.shared.eligible {
            return Err(ApiError::InvalidInput);
        }
        self.shared
            .gate
            .try_write()
            .map_err(|_| ApiError::WriteRejected)
    }

    /// Never supply a phone identifier, physical fingerprint or desktop's placeholder hardware.
    fn body(&self) -> Value {
        json!({"uuid":self.shared.guid})
    }

    /// Validate the guest receipt before returning an opaque, versioned installation record.
    /// The app authenticates its storage. This binding detects an accidental cross-install restore.
    fn receipt(&self, json: &Value, mid: &str) -> Result<Vec<u8>> {
        let dfid = json["data"]["dfid"]
            .as_str()
            .filter(|value| valid_dfid(value))
            .ok_or(ApiError::InvalidResponse)?;
        if json["status"] != 1 {
            return Err(ApiError::InvalidResponse);
        }
        for row in [
            json,
            &json["data"],
            &json["userinfo"],
            &json["data"]["userinfo"],
        ] {
            for key in ["userid", "user_id", "uid"] {
                let value = &row[key];
                if !value.is_null() && value != 0 && value != "0" {
                    return Err(ApiError::InvalidResponse);
                }
            }
            for (key, expected) in [
                ("mid", mid),
                ("uuid", self.shared.guid.as_str()),
                ("dfid", dfid),
                ("token", ""),
            ] {
                if !row[key].is_null() && row[key] != expected {
                    return Err(ApiError::InvalidResponse);
                }
            }
            for key in ["error_code", "errcode", "err_code"] {
                if !row[key].is_null() && row[key] != 0 && row[key] != "0" {
                    return Err(ApiError::InvalidResponse);
                }
            }
            if !row["status"].is_null() && row["status"] != 1
                || !row["success"].is_null() && row["success"] != true
                || !row["code"].is_null()
                    && !matches!(crate::normalize::number(&row["code"]), Some(0 | 1 | 200))
            {
                return Err(ApiError::InvalidResponse);
            }
        }
        Ok([
            VERSION,
            self.shared.guid.as_bytes(),
            &[dfid.len() as u8],
            dfid.as_bytes(),
        ]
        .concat())
    }

    fn install(&self, record: &[u8]) -> Result<()> {
        let _lease = self.exclusive()?;
        let dfid = record
            .strip_prefix(VERSION)
            .and_then(|bytes| bytes.strip_prefix(self.shared.guid.as_bytes()))
            .and_then(|bytes| bytes.split_first())
            .and_then(|(size, bytes)| (bytes.len() == *size as usize).then_some(bytes))
            .and_then(|bytes| std::str::from_utf8(bytes).ok())
            .filter(|value| valid_dfid(value))
            .ok_or(ApiError::InvalidInput)?;
        if let Some(current) = self.shared.dfid.get() {
            return if current == dfid {
                Ok(())
            } else {
                Err(ApiError::WriteRejected)
            };
        }
        self.shared
            .dfid
            .set(dfid.to_owned())
            .map_err(|_| ApiError::WriteRejected)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Only the guest's explicit confirmation action may call this. One POST, no retries.
    /// Returning bytes does not alter the current identity, even after a successful response.
    pub async fn register_device(&self) -> Result<Vec<u8>> {
        let _lease = self.installation.exclusive()?;
        if self.account.is_some() || self.installation.dfid() != "-" {
            return Err(ApiError::WriteRejected);
        }
        let response = self
            .execute(
                REGISTER,
                None,
                json!({"part":1,"platid":1}),
                Some(self.installation.body()),
            )
            .await?;
        self.installation.receipt(&response, &self.mid)
    }
}

#[uniffi::export]
impl BkClient {
    /// Restore after private storage has been authenticated, before restoring an account.
    /// Same-record restoration is idempotent. Never replace a different active registration.
    pub fn use_registration(&self, mut record: Vec<u8>) -> Result<()> {
        let result = self.installation.install(&record);
        record.fill(0);
        result
    }
}

#[cfg(test)]
pub(super) fn receipt(client: &BkClient, dfid: &str) -> Vec<u8> {
    let response = json!({"status":1,"error_code":0,"data":{"dfid":dfid}});
    client.installation.receipt(&response, &client.mid).unwrap()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session::Account;

    const DEVICE: &str = "00000000-0000-4000-8000-000000000001";
    const SECOND: &str = "00000000-0000-4000-8000-000000000002";

    fn guest(uuid: &str) -> Arc<BkClient> {
        let mut client = BkClient::new(uuid.into());
        // No request can reach a service, including when a guard regresses in a configured build.
        Arc::get_mut(&mut client).unwrap().http = None;
        client
    }

    fn session(client: &BkClient) -> Vec<u8> {
        json!({"version":1, "mid":client.mid, "userid":12, "token":"placeholder"})
            .to_string()
            .into_bytes()
    }

    #[test]
    fn only_installation_guid_is_submitted_and_receipt_has_no_side_effect() {
        let client = guest(DEVICE);
        assert!(!Account::uses_session(REGISTER));
        let body = client.installation.body();
        let uuid = body["uuid"].as_str().unwrap();
        assert_eq!(body.as_object().unwrap().len(), 1);
        assert!(uuid.len() == 32 && uuid.bytes().all(|b| b.is_ascii_hexdigit()));
        assert_ne!(uuid, DEVICE);
        assert_eq!(body, guest(DEVICE).installation.body());
        assert_ne!(body, guest(SECOND).installation.body());
        let record = receipt(&client, "demo._+/=~-");
        assert_eq!(client.installation.dfid(), "-");
        let restored = guest(DEVICE);
        restored.use_registration(record.clone()).unwrap();
        assert_eq!(restored.installation.dfid(), "demo._+/=~-");
        assert_eq!(client.installation.dfid(), "-");
        let login = restored.with_session(session(&restored)).unwrap();
        assert_eq!(login.installation.dfid(), "demo._+/=~-");
        assert_eq!(restored.installation.dfid(), login.installation.dfid());
    }

    #[test]
    fn malformed_foreign_or_conflicting_records_never_replace_the_installation() {
        let client = guest(DEVICE);
        let record = receipt(&client, "sample");
        let mut wrong_version = record.clone();
        wrong_version[3] = 2;
        let mut invalid = record.clone();
        *invalid.last_mut().unwrap() = b'\n';
        for bad in [
            vec![],
            wrong_version,
            invalid,
            record[1..].to_vec(),
            record[..record.len() - 1].to_vec(),
            [record.as_slice(), b"z"].concat(),
            receipt(&guest(SECOND), "sample"),
        ] {
            assert_eq!(client.use_registration(bad), Err(ApiError::InvalidInput));
            assert_eq!(client.installation.dfid(), "-");
        }
        client.use_registration(record.clone()).unwrap();
        client.use_registration(record).unwrap();
        assert_eq!(
            client.use_registration(receipt(&client, "different")),
            Err(ApiError::WriteRejected)
        );
        assert_eq!(client.installation.dfid(), "sample");
    }

    #[test]
    fn invalid_or_non_guest_receipts_cannot_supply_a_device_identity() {
        let client = guest(DEVICE);
        for invalid in [
            json!({}),
            json!({"status":"1","data":{"dfid":"test"}}),
            json!({"status":0,"data":{"dfid":"test"}}),
            json!({"status":1,"error_code":20017,"data":{"dfid":"test"}}),
            json!({"status":1,"success":false,"data":{"dfid":"test"}}),
            json!({"status":1,"dfid":"another","data":{"dfid":"test"}}),
            json!({"status":1,"data":{"dfid":"test","token":"example"}}),
            json!({"status":1,"userid":1,"data":{"dfid":"test"}}),
            json!({"status":1,"data":{"dfid":"test","uid":77}}),
            json!({"status":1,"data":{"dfid":"test","userinfo":{"userid":77}}}),
            json!({"status":1,"data":{"dfid":"test","uuid":"other"}}),
            json!({"status":1,"mid":"other","data":{"dfid":"test"}}),
            json!({"status":1,"data":{"status":0,"dfid":"test"}}),
        ] {
            assert_eq!(
                client.installation.receipt(&invalid, &client.mid),
                Err(ApiError::InvalidResponse)
            );
        }
        for value in [
            json!(null),
            json!(false),
            json!(12),
            json!(""),
            json!("-"),
            json!("a"),
            json!("null"),
            json!("UNDEFINED"),
            json!("bad\r\n"),
            json!("bad token"),
            json!("bad?example"),
            json!("a".repeat(129)),
        ] {
            let invalid = json!({"status":1,"data":{"dfid":value}});
            assert_eq!(
                client.installation.receipt(&invalid, &client.mid),
                Err(ApiError::InvalidResponse)
            );
        }
        let max = receipt(&client, &"a".repeat(128));
        assert_eq!(max.len(), 165);
        client.use_registration(max).unwrap();
    }

    #[test]
    fn active_login_or_registration_prevents_a_second_write_and_releases_on_drop() {
        let client = guest(DEVICE);
        let record = receipt(&client, "sample");
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(async {
                for uuid in [
                    "",
                    "not-an-installation",
                    "00000000-0000-0000-0000-000000000000",
                ] {
                    assert_eq!(
                        guest(uuid).register_device().await,
                        Err(ApiError::InvalidInput)
                    );
                }
                let one = client.with_session(session(&client)).unwrap();
                let two = client.with_session(session(&client)).unwrap();
                assert_eq!(one.register_device().await, Err(ApiError::WriteRejected));
                assert_eq!(
                    one.use_registration(record.clone()),
                    Err(ApiError::WriteRejected)
                );
                drop(one);
                assert_eq!(client.register_device().await, Err(ApiError::WriteRejected));
                assert_eq!(
                    client.use_registration(record.clone()),
                    Err(ApiError::WriteRejected)
                );
                drop(two);
                {
                    let _registration = client.installation.exclusive().unwrap();
                    assert_eq!(client.register_device().await, Err(ApiError::WriteRejected));
                    assert_eq!(
                        client.use_registration(record.clone()),
                        Err(ApiError::WriteRejected)
                    );
                    assert!(matches!(
                        client.with_session(session(&client)),
                        Err(ApiError::WriteRejected)
                    ));
                    assert!(matches!(
                        client.qr_code().await,
                        Err(ApiError::WriteRejected)
                    ));
                    assert!(matches!(
                        client.qr_check("sample".into()).await,
                        Err(ApiError::WriteRejected)
                    ));
                }
                // Missing configuration or a disabled HTTP transport must not latch the exclusive lease.
                assert!(matches!(
                    client.register_device().await,
                    Err(ApiError::Unconfigured | ApiError::Network)
                ));
                assert_eq!(client.installation.dfid(), "-");
                client.use_registration(record).unwrap();
                assert_eq!(client.register_device().await, Err(ApiError::WriteRejected));
            });
    }
}
