//! Anonymous playlist overview and recommendations. No private playlist lookup or track fetch.
use crate::{
    api::write_id,
    client::{parameter_key, APP_ID, CLIENT_VERSION},
    model::Result,
    normalize::{cover, entries, number, text, valid_collection_id},
    playlists::{public_info, GLOBAL_KEYS, NAME_KEYS},
    ApiError, BkClient, CatalogDetail, CollectionInfo,
};
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    time::{SystemTime, UNIX_EPOCH},
};

const INFO: &str = "/v3/get_list_info";
const SIMILAR: &str = "/pubsongs/v1/kmr_get_similar_lists";
const LISTS: &[&str] = &["items", "list", "lists", "info", "special_list"];

/// Both numeric and opaque global IDs exist. Only the public resource type has this contract.
fn valid_id(id: &str) -> bool {
    valid_collection_id(id)
        && !matches!(
            id.to_ascii_lowercase().as_str(),
            "null" | "undefined" | "nan" | "-1"
        )
        && !id.bytes().all(|b| b == b'0')
}

/// Never promote listid, cloudlist_id, user IDs or a generic id to a navigation identity.
/// Missing GIDs are distinguishable from explicitly private or contradictory records.
pub(crate) fn global_id(row: &Value) -> Result<Option<String>> {
    for (key, expected) in [
        ("is_pri", false),
        ("is_private", false),
        ("isPrivate", false),
        ("is_public", true),
        ("isPublic", true),
    ] {
        if let Some(value) = row.get(key) {
            if value.as_bool() != Some(expected) && number(value) != Some(i64::from(expected)) {
                return Err(ApiError::InvalidResponse);
            }
        }
    }
    if matches!(row["source"].as_str(), Some("owned" | "private")) {
        return Err(ApiError::InvalidResponse);
    }
    let mut found = None;
    for key in GLOBAL_KEYS {
        let Some(value) = row.get(key) else { continue };
        let id = match value {
            Value::String(id) => id.clone(),
            Value::Number(n) if n.is_u64() => n.to_string(),
            _ => return Err(ApiError::InvalidResponse),
        };
        if !valid_id(&id) || found.as_ref().is_some_and(|first| first != &id) {
            return Err(ApiError::InvalidResponse);
        }
        found = Some(id);
    }
    Ok(found)
}

fn info_body(id: &str) -> Result<Value> {
    if !valid_id(id) {
        return Err(ApiError::InvalidInput);
    }
    Ok(json!({"data":[{"global_collection_id":id}],"userid":0,"token":""}))
}

/// The desktop similar-list service signs a numeric millisecond timestamp inside the body.
/// Device fields belong to the outer gateway request. The inline song previews are ignored.
fn similar_body(id: &str, millis: u64, key: &str) -> Value {
    json!({
        "appid":APP_ID, "clientver":CLIENT_VERSION, "clienttime":millis, "key":key,
        "userid":0, "ugc":1, "show_list":1, "need_songs":1, "data":[{"global_collection_id":id}]
    })
}

impl BkClient {
    /// The existing source-identity lookup and the read-only overview use the same public route.
    pub(crate) async fn public_playlist_info(&self, id: &str) -> Result<Value> {
        self.call(
            INFO,
            Some("pubsongs.kugou.com"),
            json!({}),
            Some(info_body(id)?),
        )
        .await
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Request an overview independently of tracks, comments or account collection status.
    pub async fn playlist_detail(&self, id: String) -> Result<CatalogDetail> {
        let data = self.public_playlist_info(&id).await?;
        detail(&data, &id)
    }

    /// One global ID per call. Recommendations are a grouped, non-paginated catalogue response.
    pub async fn similar_playlists(&self, id: String) -> Result<Vec<CollectionInfo>> {
        if !valid_id(&id) {
            return Err(ApiError::InvalidInput);
        }
        let millis = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| ApiError::InvalidInput)?
            .as_millis() as u64;
        let body = similar_body(&id, millis, &parameter_key(&millis.to_string())?);
        let data = self.call(SIMILAR, None, json!({}), Some(body)).await?;
        similar(&data, &id)
    }
}

fn title(row: &Value) -> Option<String> {
    NAME_KEYS.iter().find_map(|key| {
        let name = row.get(key)?.as_str()?.trim();
        (!name.is_empty() && !name.chars().any(char::is_control)).then(|| name.to_owned())
    })
}

/// Do not show another playlist's description, even in a single-row response.
fn detail(data: &Value, requested: &str) -> Result<CatalogDetail> {
    let [row] = entries(data, LISTS)? else {
        return Err(ApiError::InvalidResponse);
    };
    if global_id(row)?.as_deref() != Some(requested) {
        return Err(ApiError::InvalidResponse);
    }
    Ok(CatalogDetail {
        id: requested.into(),
        title: title(row).ok_or(ApiError::InvalidResponse)?,
        intro: row["intro"].as_str().unwrap_or_default().trim().into(),
        cover: cover(row),
        fans: -1,
        ..Default::default()
    })
}

/// Only collection_list contains related resources. A group's GID, when supplied, is the seed.
/// The creator's cloudlist_id is optional provenance and must not become the public ID.
fn similar(data: &Value, requested: &str) -> Result<Vec<CollectionInfo>> {
    let mut seen = HashSet::new();
    let mut result = Vec::new();
    for group in entries(data, LISTS)? {
        if global_id(group)?.is_some_and(|id| id != requested) {
            return Err(ApiError::InvalidResponse);
        }
        let rows = group["collection_list"]
            .as_array()
            .ok_or(ApiError::InvalidResponse)?;
        for row in rows {
            let Ok(Some(id)) = global_id(row) else {
                continue;
            };
            let Some(name) = title(row) else { continue };
            if id == requested || !seen.insert(id.clone()) {
                continue;
            }
            let mut card = public_info(row, id, name);
            let cloud = text(row, &["cloudlist_id"]);
            if card.source_list_id.is_empty() && write_id(&cloud).is_ok() {
                card.source_list_id = cloud;
            }
            result.push(card);
        }
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session::Account;

    #[test]
    fn playlist_reads_are_anonymous_and_never_batch_unvalidated_ids() {
        assert!(!Account::uses_session(INFO));
        assert!(!Account::uses_session(SIMILAR));
        assert_eq!(
            info_body("collection_1_42_9_0").unwrap(),
            json!({"data":[{"global_collection_id":"collection_1_42_9_0"}],"userid":0,"token":""})
        );
        assert_eq!(
            similar_body("42", 1_700_000_000_123, "test-key"),
            json!({
                "appid":1005, "clientver":20489, "clienttime":1_700_000_000_123_u64,
                "key":"test-key", "userid":0, "ugc":1, "show_list":1, "need_songs":1,
                "data":[{"global_collection_id":"42"}]
            })
        );
        for id in [
            "",
            "0",
            "000",
            "NULL",
            "undefined",
            "NaN",
            "-1",
            " 42",
            "a,b",
            "a\nb",
            "private:12",
            "user:11:12",
            "cloud:12",
            "../private",
            "a?b",
            &"a".repeat(129),
        ] {
            assert_eq!(info_body(id), Err(ApiError::InvalidInput));
            assert!(!valid_id(id));
        }
    }

    #[test]
    fn overview_keeps_the_matching_public_record_only() {
        let value = json!({"data":{"data":{"info":[{
            "global_collection_id":42,"gid":"42","name":"  示例  ","intro":"  第一行\n第二行 ",
            "cover":"//test.kgimg.com/{size}/a.jpg","is_pri":"0",
            "listid":91,"userid":24,"fans":128,"artists":[{"id":2,"title":"无关"}]
        }]}}});
        let info = detail(&value, "42").unwrap();
        assert_eq!(info.id, "42");
        assert_eq!(info.title, "示例");
        assert_eq!(info.intro, "第一行\n第二行");
        assert_eq!(info.cover, "https://test.kgimg.com/400/a.jpg");
        assert_eq!(info.fans, -1);
        assert!(info.artists.is_empty());
        let minimal = detail(
            &json!([{"globalCollectionId":"sample","collection_name":"标题",
            "intro":{},"imgurl":"https://example.invalid/cover"}]),
            "sample",
        )
        .unwrap();
        assert!(minimal.intro.is_empty() && minimal.cover.is_empty());
        for bad in [
            json!({"listid":"42","name":"私有"}),
            json!({"id":"42","cloudlist_id":"42","userid":42,"name":"缺失"}),
            json!({"global_collection_id":45,"name":"其他"}),
            json!({"gid":45,"global_collection_id":42,"name":"冲突"}),
            json!({"gid":42,"is_pri":1,"name":"隐藏"}),
            json!({"gid":42,"is_pri":null,"name":"异常"}),
            json!({"gid":42,"is_public":false,"name":"隐藏"}),
            json!({"gid":42,"name":" "}),
        ] {
            assert!(matches!(
                detail(&json!({"data":[bad]}), "42"),
                Err(ApiError::InvalidResponse)
            ));
        }
        assert!(detail(&value, "91").is_err());
        assert!(detail(&json!({"data":[]}), "42").is_err());
        assert!(detail(
            &json!({"data":[{"gid":42,"name":"a"},{"gid":42,"name":"b"}]}),
            "42"
        )
        .is_err());
    }

    #[test]
    fn similar_flattens_only_public_collection_lists_in_service_order() {
        let data = json!({"result":{"list":[
            {"global_collection_id":"seed","collection_list":[
                {"global_collection_id":"seed","name":"原歌单"},
                {"global_collection_id":"a","collection_name":"甲","user_id":5,"cloudlist_id":80,
                 "sizable_cover":"//test.kgimg.com/{size}/a.jpg",
                 "song_list":[{"gid":"track","name":"无关"}]},
                {"cloudlist_id":1,"listid":4,"id":5,"name":"私有编号"},
                {"gid":"owned","source":"owned","name":"本账号"},
                {"gid":"hidden","is_pri":"1","name":"隐藏"},
                {"gid":"unknown","is_private":"?","name":"隐私状态异常"},
                {"global_collection_id":"x","gid":"y","name":"冲突"},
                {"global_collection_id":"b","collection_name":4}
            ]},
            {"collection_list":[
                {"GlobalCollectionID":"a","name":"重复"},
                {"globalCollectionId":"b","name":"乙","cloudlist_id":"0","list_create_gid":"origin"},
                {"gid":72,"name":"乙","is_pri":false}
            ]}
        ]}});
        let cards = similar(&data, "seed").unwrap();
        assert_eq!(
            cards
                .iter()
                .map(|item| item.id.as_str())
                .collect::<Vec<_>>(),
            ["a", "b", "72"]
        );
        assert_eq!(cards[0].title, "甲");
        assert_eq!(cards[0].cover, "https://test.kgimg.com/400/a.jpg");
        assert_eq!(cards[0].owner_id, "5");
        assert_eq!(cards[0].source_list_id, "80");
        assert_eq!(cards[0].source_gid, "a");
        assert_eq!(cards[1].source_gid, "origin");
        assert!(cards[1].source_list_id.is_empty());
        assert!(similar(&json!({"data":[{"collection_list":[]}]}), "seed")
            .unwrap()
            .is_empty());
        assert!(similar(&json!({"data":[]}), "seed").unwrap().is_empty());
        assert!(similar(&data, "other").is_err());
        assert!(similar(&json!({"data":[{"collection_list":{}}]}), "seed").is_err());
        assert!(similar(&json!({"data":[{"is_pri":1,"collection_list":[]}]}), "seed").is_err());
        assert!(similar(
            &json!({"data":{"songs":[{"gid":"a","name":"曲目"}]}}),
            "seed"
        )
        .is_err());
    }
}
