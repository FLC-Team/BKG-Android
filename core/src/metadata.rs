//! Small anonymous catalogue reads used by the queue and cover placeholders.
use crate::{api::write_id, model::Result, normalize::verify_id, BkClient, GenreInfo};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

pub(crate) const BATCH: usize = 50;
const TAG_FIELDS: &str = "base,tags";

/// Retain first-seen order so a caller can resume with a separate batch.
pub(crate) fn distinct<T: Clone + Eq + std::hash::Hash>(values: impl Iterator<Item = T>) -> Vec<T> {
    let mut seen = HashSet::new();
    values
        .filter(|v| seen.insert(v.clone()))
        .take(BATCH)
        .collect()
}

fn audio_body(ids: &[u64], fields: &str) -> Value {
    let data: Vec<_> = ids.iter().map(|id| json!({"entity_id":id})).collect();
    json!({"data":data, "fields":fields})
}

impl BkClient {
    pub(crate) async fn public_audio(&self, ids: &[u64], fields: &'static str) -> Result<Value> {
        self.call(
            "/kmr/v2/audio",
            Some("openapi.kugou.com"),
            json!({}),
            Some(audio_body(ids, fields)),
        )
        .await
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Send at most 50 distinct catalogue IDs without listener votes or play history.
    pub async fn shuffle_genres(&self, ids: Vec<String>) -> Result<Vec<GenreInfo>> {
        let ids = distinct(ids.iter().filter_map(|id| write_id(id).ok()));
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        let response = self.public_audio(&ids, TAG_FIELDS).await?;
        Ok(genres(&ids, &response))
    }
}

fn tag_name(tag: &Value) -> Option<&str> {
    let category = &tag["pid"];
    if !matches!(category.as_u64(), Some(3 | 4)) && !matches!(category.as_str(), Some("3" | "4")) {
        return None;
    }
    // Older public rows omit is_publish. Explicit false or unknown markers are excluded.
    let published = &tag["is_publish"];
    if !(published.is_null() || published == 1 || published == "1" || published == true) {
        return None;
    }
    let name = tag["name"].as_str()?.trim();
    (!name.is_empty()
        && name.encode_utf16().count() <= 128
        && !name.chars().any(char::is_control)
        && !name.contains("://"))
    .then_some(name)
}

/// Merge repeated rows only by explicit base.album_audio_id. Do not use recording or listener IDs.
fn genres(ids: &[u64], response: &Value) -> Vec<GenreInfo> {
    let mut names: HashMap<u64, Vec<String>> = HashMap::new();
    let Some(rows) = response["data"].as_array() else {
        return Vec::new();
    };
    for row in rows {
        let Ok(id) = verify_id(0, &[&row["base"]["album_audio_id"]]) else {
            continue;
        };
        if !ids.contains(&id)
            || verify_id(id, &[&row["entity_id"], &row["album_audio_id"]]).is_err()
        {
            continue;
        }
        let Some(tags) = row["tags"].as_array() else {
            continue;
        };
        let list = names.entry(id).or_default();
        for tag in tags {
            if list.len() == 8 {
                break;
            }
            if let Some(name) = tag_name(tag) {
                if !list.iter().any(|seen| seen == name) {
                    list.push(name.to_owned());
                }
            }
        }
    }
    ids.iter()
        .filter_map(|id| {
            let names = names.remove(id).filter(|v| !v.is_empty())?;
            Some(GenreInfo {
                album_audio_id: id.to_string(),
                names,
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{covers::IMAGES, session::Account};

    #[test]
    fn public_batches_contain_only_requested_ids_and_fields() {
        for route in ["/kmr/v2/audio", "/v1/album", IMAGES] {
            assert!(!Account::uses_session(route));
            assert!(!crate::client::is_write(route));
        }
        let ids = [
            "5",
            "42",
            "5",
            "0",
            "01",
            "1,2",
            "cloud:id",
            "9007199254740992",
        ];
        let valid = distinct(ids.iter().filter_map(|s| write_id(s).ok()));
        assert_eq!(
            audio_body(&valid, TAG_FIELDS),
            json!({
                "data":[{"entity_id":5},{"entity_id":42}], "fields":"base,tags"
            })
        );
        assert_eq!(
            distinct([1, 1].into_iter().chain(1..=52)),
            (1..=50).collect::<Vec<_>>()
        );
    }

    #[test]
    fn only_requested_and_published_genres_and_moods_are_merged_in_order() {
        let response = json!({"data":[
            {"base":{"album_audio_id":"42"},"tags":[{"pid":3,"name":" 电子 "}]},
            {"base":{"album_audio_id":5},"tags":[
                {"pid":3,"name":"流行","is_publish":1}, {"pid":"4","name":"抒情","is_publish":"1"},
                {"pid":"3","name":"  流行 "}, {"pid":1,"name":"语言"}, {"pid":3,"name":"隐藏","is_publish":0},
                {"pid":4,"name":"隐藏","is_publish":"0"},{"pid":4,"name":"隐藏","is_publish":false},
                {"pid":4,"name":"隐藏","is_publish":"true"}, {"pid":3,"name":"🎵".repeat(65)},
                {"pid":4,"name":"https://example.invalid/private"}, {"pid":3,"name":""}, null
            ]},
            {"base":{"album_audio_id":42},"tags":[{"pid":4,"name":" 舒缓 ","is_publish":true}]},
            {"base":{"album_audio_id":99},"tags":[{"pid":3,"name":"无关"}]},
            {"base":{"album_audio_id":5},"entity_id":42,"tags":[{"pid":4,"name":"冲突"}]},
            {"base":{"album_audio_id":["42"]},"tags":[{"pid":4,"name":"非法"}]},
            {"entity_id":7,"base":{"audio_id":7},"tags":[{"pid":4,"name":"缺失"}]},
            {"base":{"album_audio_id":7},"tags":{}}, {}, null
        ]});
        assert_eq!(
            genres(&[5, 42, 7], &response),
            [
                GenreInfo {
                    album_audio_id: "5".into(),
                    names: vec!["流行".into(), "抒情".into()]
                },
                GenreInfo {
                    album_audio_id: "42".into(),
                    names: vec!["电子".into(), "舒缓".into()]
                }
            ]
        );
        let tags: Vec<_> = (1..20)
            .map(|n| json!({"pid":4,"name":n.to_string()}))
            .collect();
        let list = genres(
            &[5],
            &json!({"data":[{"base":{"album_audio_id":5},"tags":tags}]}),
        );
        assert_eq!(list[0].names, ["1", "2", "3", "4", "5", "6", "7", "8"]);
    }
}
