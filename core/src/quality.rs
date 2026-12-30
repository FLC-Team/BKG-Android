//! Read the catalogue's variant list. Neither a listed file nor a membership flag is a grant.
use crate::{
    api::{validate_hash, write_id},
    client::{APP_ID, CLIENT_VERSION},
    model::Result,
    normalize::{audio_format, number, verify_id},
    ApiError, BkClient, QualityInfo, QualityState, Track,
};
use serde_json::{json, Value};

pub(crate) const PRIVILEGE: &str = "/v2/get_res_privilege/lite";
// The service needs the full desktop request to include the standard OGG variant.
const REQUESTED: [&str; 9] = [
    "128",
    "320",
    "flac",
    "high",
    "viper_atmos",
    "viper_tape",
    "viper_clear",
    "super",
    "multitrack",
];
const TIERS: [(&str, &[i64]); 4] = [
    ("128", &[1, 2]),
    ("320", &[4]),
    ("flac", &[5]),
    ("high", &[6]),
];

fn optional_id(value: &str) -> Result<u64> {
    match value {
        "" | "0" => Ok(0),
        _ => write_id(value),
    }
}

/// Match the desktop request. Sending album_audio_id changes the set of variants returned.
fn body(hash: &str, album: u64) -> Value {
    let album = if album == 0 {
        json!(0)
    } else {
        json!(album.to_string())
    };
    json!({
        "appid":APP_ID, "area_code":1, "behavior":"play", "clientver":CLIENT_VERSION,
        "need_hash_offset":1, "relate":1, "support_verify":1,
        "resource":[{"type":"audio", "page_id":0, "hash":hash, "album_id":album}],
        "qualities":REQUESTED
    })
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Read four quality tiers for a catalogue recording, without opening any media source.
    pub async fn quality_info(&self, track: Track) -> Result<Vec<QualityInfo>> {
        if track.unavailable {
            return Err(ApiError::Denied);
        }
        let mut hash = track.hash.to_ascii_lowercase();
        let id = optional_id(&track.album_audio_id)?;
        let mut album = optional_id(&track.album_id)?;
        if hash.is_empty() && id != 0 {
            let detail = self.catalogue_track(id, album).await?;
            hash = detail.hash;
            if album == 0 {
                album = optional_id(&detail.album_id).map_err(|_| ApiError::InvalidResponse)?;
            }
        } else {
            validate_hash(&hash)?;
        }
        let response = self
            .call(
                PRIVILEGE,
                Some("media.store.kugou.com"),
                json!({}),
                Some(body(&hash, album)),
            )
            .await?;
        variants(&response, &hash, album, id)
    }
}

/// Do not fall back to an array position, a variant hash or the name of the song.
fn variants(response: &Value, hash: &str, album: u64, id: u64) -> Result<Vec<QualityInfo>> {
    let resources = response["data"]
        .as_array()
        .ok_or(ApiError::InvalidResponse)?;
    let mut matching = resources.iter().filter(|item| {
        item["hash"]
            .as_str()
            .is_some_and(|s| s.eq_ignore_ascii_case(hash))
    });
    let resource = match matching.next() {
        Some(item) if matching.next().is_none() => item,
        None if resources.is_empty() => &Value::Null,
        _ => return Err(ApiError::InvalidResponse),
    };
    verify_id(album, &[&resource["album_id"], &resource["albumId"]])?;
    verify_id(
        id,
        &[&resource["album_audio_id"], &resource["albumAudioId"]],
    )?;
    let goods = resource["relate_goods"]
        .as_array()
        .map_or(&[][..], Vec::as_slice);
    // An absent list or unidentified row cannot prove that an unlisted tier is missing.
    let complete = !goods.is_empty() && goods.iter().all(|row| quality(row).is_some());
    Ok(TIERS
        .into_iter()
        .map(|(key, levels)| {
            let selected = goods
                .iter()
                .filter(|row| quality(row) == Some(key))
                .min_by_key(|row| {
                    let level = number(&row["level"]);
                    levels
                        .iter()
                        .position(|n| Some(*n) == level)
                        .unwrap_or(levels.len())
                });
            tier(key, selected, &resource["trans_param"], complete)
        })
        .collect())
}

fn quality(row: &Value) -> Option<&'static str> {
    match &row["quality"] {
        Value::String(key) => REQUESTED.into_iter().find(|raw| raw == key),
        Value::Number(n) if n.as_u64() == Some(128) => Some("128"),
        Value::Number(n) if n.as_u64() == Some(320) => Some("320"),
        _ => None,
    }
}

fn code(field: &Value) -> i32 {
    number(field)
        .and_then(|n| i32::try_from(n).ok())
        .filter(|n| *n >= 0)
        .unwrap_or(-1)
}

/// A coded restriction is useful information even without a format. Missing flags
/// cannot establish an offer. Never infer free playback from a particular client edition.
fn tier(key: &str, selected: Option<&Value>, trans: &Value, complete: bool) -> QualityInfo {
    let row = selected.unwrap_or(&Value::Null);
    let status = code(&row["status"]);
    let privilege = code(&row["privilege"]);
    let fail_process = code(&row["fail_process"]);
    let pay_type = code(&row["pay_type"]);
    let state = if selected.is_none() && complete {
        QualityState::Missing
    } else if status == 0 || privilege > 0 || fail_process > 0 {
        QualityState::Restricted
    } else if status == 1 && privilege == 0 && (row["fail_process"].is_null() || fail_process == 0)
    {
        QualityState::Offered
    } else {
        QualityState::Unknown
    };

    let info = &row["info"];
    let mut format = info["extname"]
        .as_str()
        .and_then(audio_format)
        .unwrap_or_default();
    let mut size_bytes = number(&info["filesize"]).filter(|n| *n > 0).unwrap_or(-1);
    let mut bitrate = number(&info["bitrate"])
        .filter(|n| *n > 0)
        .map(|n| {
            // relate_goods.info reports kbps even for four-digit Hi-Res rates.
            // Only scale values beyond the displayed kbps range (e.g. 320000 bps).
            if n > 99_999 {
                n.saturating_add(500) / 1000
            } else {
                n
            }
        })
        .and_then(|n| i32::try_from(n).ok())
        .unwrap_or(-1);
    if selected.is_some() && matches!(key, "128" | "320") {
        if let Some(ogg) = trans[format!("ogg_{key}_hash")]
            .as_str()
            .filter(|s| validate_hash(s).is_ok())
        {
            // Default goods may describe the MP3. Never attach that file's size or bitrate to an OGG.
            if !row["hash"]
                .as_str()
                .is_some_and(|s| s.eq_ignore_ascii_case(ogg))
            {
                size_bytes = -1;
                bitrate = -1;
            }
            format = "ogg".into();
            if let Some(bytes) = number(&trans[format!("ogg_{key}_filesize")]).filter(|n| *n > 0) {
                size_bytes = bytes;
            }
        }
    }
    QualityInfo {
        quality: key.into(),
        state,
        format,
        size_bytes,
        bitrate,
        privilege,
        status,
        pay_type,
        fail_process,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use QualityState::*;

    fn query(goods: Value) -> Vec<QualityInfo> {
        let hash = "a".repeat(32);
        variants(
            &json!({"data":[{"hash":hash,"relate_goods":goods}]}),
            &hash,
            0,
            0,
        )
        .unwrap()
    }

    #[test]
    fn desktop_payload_uses_a_single_base_hash_and_requests_every_variant() {
        let hash = "a".repeat(32);
        assert_eq!(body(&hash, 0)["resource"][0]["album_id"], 0);
        assert_eq!(
            body(&hash, 7),
            json!({
                "appid":APP_ID, "area_code":1, "behavior":"play", "clientver":CLIENT_VERSION,
                "need_hash_offset":1, "relate":1, "support_verify":1,
                "resource":[{"type":"audio", "page_id":0, "hash":hash, "album_id":"7"}],
                "qualities":["128","320","flac","high","viper_atmos","viper_tape","viper_clear","super","multitrack"]
            })
        );
    }

    #[test]
    fn invalid_identifiers_and_hidden_rows_never_start_a_lookup() {
        let mut guest = BkClient::new("offline".into());
        std::sync::Arc::get_mut(&mut guest).unwrap().http = None;
        let mut track = crate::normalize::track(&json!({"hash":"a".repeat(32)})).unwrap();
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(async {
                for (hash, album, id) in [
                    ("", "0", ""),
                    ("not-a-hash", "", "4"),
                    ("", "01", "1"),
                    ("", "4", "-4"),
                    ("", "", "1,2"),
                    ("", "9", "9007199254740992"),
                ] {
                    track.hash = hash.into();
                    track.album_id = album.into();
                    track.album_audio_id = id.into();
                    assert_eq!(
                        guest.quality_info(track.clone()).await,
                        Err(ApiError::InvalidInput)
                    );
                }
                track.unavailable = true;
                assert_eq!(guest.quality_info(track).await, Err(ApiError::Denied));
            });
    }

    #[test]
    fn the_recording_must_match_even_when_another_resource_contains_the_same_variant() {
        let hash = "a".repeat(32);
        let other = json!({"hash":"b".repeat(32),"relate_goods":[{"quality":"128","hash":hash}]});
        let song = json!({"hash":"A".repeat(32),"album_audio_id":"32","album_id":14,
            "relate_goods":[{"quality":"flac","status":1,"privilege":0,"hash":"c".repeat(32)}]});
        let mixed = json!({"data":[other,song]});
        let result = variants(&mixed, &hash, 14, 32).unwrap();
        assert_eq!(result[0].state, Missing);
        assert_eq!(result[2].state, Offered);
        assert_eq!(result, variants(&mixed, &hash, 0, 0).unwrap());
        for response in [
            json!({}),
            json!({"data":{}}),
            json!({"data":[{}]}),
            json!({"data":[other]}),
            json!({"data":[song,song]}),
            json!({"data":[{"hash":hash,"album_audio_id":"33"}]}),
            json!({"data":[{"hash":hash,"album_id":15}]}),
            json!({"data":[{"hash":hash,"album_id":14,"albumId":15}]}),
            json!({"data":[{"hash":hash,"album_audio_id":"032"}]}),
        ] {
            assert_eq!(
                variants(&response, &hash, 14, 32),
                Err(ApiError::InvalidResponse)
            );
        }
    }

    #[test]
    fn four_ordered_tiers_do_not_infer_free_access_for_a_paid_standard_recording() {
        let items = query(json!([
            {"quality":"flac","level":5,"status":1,"privilege":0,"fail_process":0,
             "info":{"extname":" .FLAC ","bitrate":965510,"filesize":"5123456789"}},
            {"quality":"320","level":4,"status":"0","privilege":"0","fail_process":3},
            {"quality":128,"level":2,"status":"1","privilege":"10","pay_type":3},
            {"quality":"viper_clear","status":1,"privilege":0}
        ]));
        assert_eq!(
            items
                .iter()
                .map(|item| (item.quality.as_str(), item.state))
                .collect::<Vec<_>>(),
            [
                ("128", Restricted),
                ("320", Restricted),
                ("flac", Offered),
                ("high", Missing)
            ]
        );
        assert_eq!((items[0].privilege, items[0].pay_type), (10, 3));
        assert_eq!((items[1].status, items[1].fail_process), (0, 3));
        assert_eq!(items[2].format, "flac");
        assert_eq!((items[2].bitrate, items[2].size_bytes), (966, 5123456789));
        assert_eq!(
            (items[3].status, items[3].privilege, items[3].size_bytes),
            (-1, -1, -1)
        );
    }

    #[test]
    fn catalogue_rates_preserve_four_digit_kbps_and_normalize_bps() {
        let items = query(json!([
            {"quality":"128","info":{"bitrate":128}},
            {"quality":"320","info":{"bitrate":320000}},
            {"quality":"flac","info":{"bitrate":"1100"}},
            {"quality":"high","info":{"bitrate":3152}}
        ]));
        assert_eq!(
            items.iter().map(|item| item.bitrate).collect::<Vec<_>>(),
            [128, 320, 1100, 3152]
        );
    }

    #[test]
    fn preferred_ogg_files_keep_their_own_size_and_never_replace_the_recording() {
        let hash = "a".repeat(32);
        let ogg = "b".repeat(32);
        let resources = json!({"data":[{"hash":hash,"trans_param":{
            "ogg_128_hash":ogg,"ogg_128_filesize":"700","ogg_320_hash":"c".repeat(32)
        },"relate_goods":[
            {"quality":"128","level":2,"status":0,"info":{"filesize":512}},
            {"quality":"128","level":"1","status":1,"privilege":0,"hash":ogg,
                "info":{"bitrate":"128","filesize":500}},
            {"quality":320,"level":4,"status":1,"privilege":0,"hash":"d".repeat(32),
                "info":{"extname":"mp3","bitrate":320,"filesize":2345}},
            {"quality":"high","level":6,"status":1,"privilege":0,"fail_process":"7"}
        ]}]});
        let items = variants(&resources, &hash, 0, 0).unwrap();
        assert_eq!(items[0].state, Offered);
        assert_eq!(items[0].format, "ogg");
        assert_eq!((items[0].size_bytes, items[0].bitrate), (700, 128));
        assert_eq!(items[1].format, "ogg");
        assert_eq!((items[1].size_bytes, items[1].bitrate), (-1, -1));
        assert_eq!(items[3].state, Restricted);
        assert!(!format!("{items:?}").contains(&ogg));
    }

    #[test]
    fn no_list_or_incomplete_data_does_not_imply_an_offer_or_an_absent_tier() {
        assert!(variants(&json!({"data":[]}), &"a".repeat(32), 0, 0)
            .unwrap()
            .iter()
            .all(|item| item.state == Unknown));
        for goods in [
            Value::Null,
            json!([]),
            json!([null]),
            json!([{"quality":"128","status":1}, {"quality":"320","privilege":0},{}]),
            json!([{"quality":"high","status":1,"privilege":0,"fail_process":"invalid"},{}]),
        ] {
            assert!(query(goods).iter().all(|item| item.state == Unknown));
        }
        let items = query(json!([{"quality":"high", "_msg":"private-placeholder",
            "info":{"extname":"private-placeholder","filesize":0,"bitrate":-1}}]));
        assert_eq!(items[3].format, "");
        assert_eq!((items[3].size_bytes, items[3].bitrate), (-1, -1));
        assert!(!format!("{items:?}").contains("private-placeholder"));
    }
}
