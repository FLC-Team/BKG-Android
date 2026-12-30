//! Compatibility with the desktop client's account endpoints.
//! The public key and legacy envelope are service-specific. HTTPS is mandatory.
use crate::{model::Result, ApiError};
use aes::{
    cipher::{block_padding::Pkcs7, BlockDecryptMut, BlockEncryptMut, KeyIvInit},
    Aes128, Aes256,
};
use base64::{engine::general_purpose::STANDARD, Engine};
use rand_core::{OsRng, RngCore};
use rsa::{pkcs8::DecodePublicKey, traits::PublicKeyParts, BigUint, Pkcs1v15Encrypt, RsaPublicKey};
use serde_json::{json, Value};

fn service_key() -> Result<RsaPublicKey> {
    let encoded = option_env!("BK_RSA_PUBLIC_DER").ok_or(ApiError::Unconfigured)?;
    let der = STANDARD
        .decode(encoded)
        .map_err(|_| ApiError::Unconfigured)?;
    RsaPublicKey::from_public_key_der(&der).map_err(|_| ApiError::Unconfigured)
}

/// The existing follow/listen service requires its historical public-key format.
pub(crate) fn account_field(now: u64, token: &str) -> Result<String> {
    legacy_public_field(json!({"clienttime":now,"token":token}))
}

/// Fixed service compatibility for account and login requests over HTTPS only.
fn legacy_public_field(data: Value) -> Result<String> {
    let key = service_key()?;
    let mut bytes = data.to_string().into_bytes();
    if bytes.len() > key.size() {
        return Err(ApiError::InvalidInput);
    }
    bytes.resize(key.size(), 0);
    let encoded = rsa::hazmat::rsa_encrypt(&key, &BigUint::from_bytes_be(&bytes))
        .map_err(|_| ApiError::InvalidInput)?;
    Ok(format!("{encoded:0width$X}", width = key.size() * 2))
}

/// Match the service's lowercase alphanumeric ephemeral key format.
fn request_secret<const N: usize>() -> Result<String> {
    let mut raw = [0u8; N];
    OsRng
        .try_fill_bytes(&mut raw)
        .map_err(|_| ApiError::Network)?;
    let alphabet = b"abcdefghijklmnopqrstuvwxyz0123456789";
    let secret = raw
        .iter()
        .map(|&b| alphabet[usize::from(b) % alphabet.len()] as char)
        .collect();
    Ok(secret)
}

/// Follow and mobile login use the same desktop AES envelope, distinct from the cloud format.
fn follow_payload(secret: &str, singer: &Value, token: &str) -> Result<String> {
    service_payload(secret, &json!({"singerid":singer,"token":token}))
}

fn service_payload(secret: &str, data: &Value) -> Result<String> {
    let material = format!("{:x}", md5::compute(secret));
    let key = material.as_bytes();
    let cipher = cbc::Encryptor::<Aes256>::new_from_slices(key, &key[16..])
        .map_err(|_| ApiError::InvalidInput)?;
    let plain = data.to_string();
    let encrypted = cipher.encrypt_padded_vec_mut::<Pkcs7>(plain.as_bytes());
    Ok(encrypted.iter().map(|byte| format!("{byte:02x}")).collect())
}

/// A login response belongs to exactly one submission. Never export this secret over UniFFI.
pub(crate) struct MobileEnvelope(String);

impl MobileEnvelope {
    pub(crate) fn new() -> Result<Self> {
        Ok(Self(request_secret::<16>()?))
    }

    pub(crate) fn fields(&self, now: u64, body: &Value) -> Result<(String, String)> {
        let pk = legacy_public_field(json!({"clienttime_ms":now,"key":self.0}))?;
        Ok((pk, service_payload(&self.0, body)?))
    }

    /// The standard client can receive either a token string or a small JSON object.
    pub(crate) fn open(&self, text: &str) -> Result<Value> {
        if text.is_empty()
            || text.len() > 32768
            || !text.len().is_multiple_of(32)
            || !text.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err(ApiError::InvalidResponse);
        }
        let encrypted = (0..text.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&text[i..i + 2], 16).map_err(|_| ApiError::InvalidResponse))
            .collect::<Result<Vec<_>>>()?;
        let material = format!("{:x}", md5::compute(&self.0));
        let key = material.as_bytes();
        let bytes = cbc::Decryptor::<Aes256>::new_from_slices(key, &key[16..])
            .map_err(|_| ApiError::InvalidResponse)?
            .decrypt_padded_vec_mut::<Pkcs7>(&encrypted)
            .map_err(|_| ApiError::InvalidResponse)?;
        let content = String::from_utf8(bytes).map_err(|_| ApiError::InvalidResponse)?;
        match serde_json::from_str(&content) {
            Ok(Value::Object(map)) => Ok(Value::Object(map)),
            Ok(Value::String(token)) => Ok(json!({"token":token})),
            Err(_) if !content.contains(['{', '}', '[', ']', '"']) => Ok(json!({"token":content})),
            _ => Err(ApiError::InvalidResponse),
        }
    }
}

/// Keep the singer ID's JSON type identical inside and outside the service envelope.
pub(crate) fn follow_fields(now: u64, singer: &Value, token: &str) -> Result<(String, String)> {
    let secret = request_secret::<16>()?;
    let data = json!({"clienttime":now,"key":secret}).to_string();
    let protected = service_key()?
        .encrypt(&mut OsRng, Pkcs1v15Encrypt, data.as_bytes())
        .map_err(|_| ApiError::InvalidInput)?;
    let p = protected.iter().map(|byte| format!("{byte:02x}")).collect();
    Ok((p, follow_payload(&secret, singer, token)?))
}

/// One service envelope per request. Never cache its secret.
pub(crate) struct CloudEnvelope(String);

impl CloudEnvelope {
    pub(crate) fn new() -> Result<Self> {
        Ok(Self(request_secret::<6>()?))
    }

    pub(crate) fn authorization(&self, user_id: &str, token: &str) -> Result<String> {
        self.authorization_for(json!(user_id), token)
    }

    /// Registration supplies a numeric guest UID, an empty token and lowercase wire text.
    pub(crate) fn guest_authorization(&self) -> Result<String> {
        self.authorization_for(json!(0), "")
            .map(|value| value.to_ascii_lowercase())
    }

    fn authorization_for(&self, user_id: Value, token: &str) -> Result<String> {
        let data = json!({"aes":self.0,"uid":user_id,"token":token}).to_string();
        let encoded = service_key()?
            .encrypt(&mut OsRng, Pkcs1v15Encrypt, data.as_bytes())
            .map_err(|_| ApiError::InvalidInput)?;
        Ok(encoded.iter().map(|byte| format!("{byte:02X}")).collect())
    }

    pub(crate) fn request(&self, body: &Value) -> Result<Vec<u8>> {
        let material = format!("{:x}", md5::compute(&self.0));
        let (key, iv) = material.as_bytes().split_at(16);
        let cipher = cbc::Encryptor::<Aes128>::new_from_slices(key, iv)
            .map_err(|_| ApiError::InvalidInput)?;
        Ok(cipher.encrypt_padded_vec_mut::<Pkcs7>(body.to_string().as_bytes()))
    }

    /// Playlist deletion and device registration send base64 text and receive binary bytes.
    pub(crate) fn playlist_body(&self, body: &Value) -> Result<String> {
        Ok(STANDARD.encode(self.request(body)?))
    }

    pub(crate) fn response(&self, body: &[u8]) -> Result<Vec<u8>> {
        let material = format!("{:x}", md5::compute(&self.0));
        let (key, iv) = material.as_bytes().split_at(16);
        let cipher = cbc::Decryptor::<Aes128>::new_from_slices(key, iv)
            .map_err(|_| ApiError::InvalidInput)?;
        cipher
            .decrypt_padded_vec_mut::<Pkcs7>(body)
            .map_err(|_| ApiError::InvalidResponse)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mobile_reply_decodes_only_bounded_service_payloads() {
        let envelope = MobileEnvelope::new().unwrap();
        let data = json!({"userid":"42","token":"sample"});
        let wire = service_payload(&envelope.0, &data).unwrap();
        assert_eq!(envelope.open(&wire).unwrap(), data);
        for input in [
            "",
            "ab",
            &"z".repeat(32),
            &"甲".repeat(32),
            &"f".repeat(32800),
        ] {
            assert_eq!(envelope.open(input), Err(ApiError::InvalidResponse));
        }
    }

    #[test]
    fn cloud_response_rejects_corruption_and_roundtrips_synthetic_json() {
        let context = CloudEnvelope::new().unwrap();
        let fixture = json!({"status":1,"data":{"list":[{"filename":"示例"}]}});
        let data = context.request(&fixture).unwrap();
        assert_eq!(
            serde_json::from_slice::<Value>(&context.response(&data).unwrap()).unwrap(),
            fixture
        );
        assert!(matches!(
            context.response(&data[1..]),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn configured_service_key_accepts_only_valid_message_sizes() {
        if option_env!("BK_RSA_PUBLIC_DER").is_none() {
            assert!(matches!(
                account_field(123, "example"),
                Err(ApiError::Unconfigured)
            ));
            return;
        }
        let key = service_key().unwrap();
        let field = account_field(123, "example").unwrap();
        assert_eq!(field.len(), key.size() * 2);
        let cloud = CloudEnvelope::new().unwrap();
        assert_eq!(
            cloud.authorization("11", "example").unwrap().len(),
            key.size() * 2
        );
        assert!(matches!(
            account_field(123, &"a".repeat(key.size())),
            Err(ApiError::InvalidInput)
        ));
    }
}
