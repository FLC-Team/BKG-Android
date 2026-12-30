//! Public catalogue metadata. Fetching a header never fetches audio or changes an account.
use crate::{
    api::{page_start, safe_id},
    model::Result,
    normalize::{artwork, collections, cover, text, CollectionKind},
    ApiError, BkClient, CatalogDetail, CollectionInfo, CollectionPage,
};
use serde_json::{json, Value};
use std::collections::HashSet;

const OPEN_API: Option<&str> = Some("openapi.kugou.com");
const ALBUM_FIELDS: &str = "album_id,album_name,publish_date,sizable_cover,intro,language,is_publish,heat,type,quality,authors,exclusive,author_name,trans_param";
const ALBUM_IDS: &[&str] = &["album_id", "albumid", "id"];
const ARTIST_NAMES: &[&str] = &["author_name", "name", "base.author_name", "base.name"];

impl BkClient {
    /// The public album index accepts one batch of IDs and never needs a login.
    pub(crate) async fn album_images(&self, missing: Vec<Value>) -> Result<Value> {
        let body = json!({"data":missing, "fields":"album_id,album_name,sizable_cover,cover"});
        self.call(
            "/v1/album",
            Some("kmr.service.kugou.com"),
            json!({}),
            Some(body),
        )
        .await
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Read a public artist profile without attaching a follow state.
    pub async fn artist_detail(&self, id: String) -> Result<CatalogDetail> {
        let id = safe_id(&id)?;
        let data = self
            .call(
                "/kmr/v3/author",
                OPEN_API,
                json!({}),
                Some(json!({"author_id":id})),
            )
            .await?;
        artist_detail(&data, id)
    }

    /// Latest and popular albums share the same one-based pagination contract.
    pub async fn artist_albums(
        &self,
        id: String,
        page: i32,
        size: i32,
        hot: bool,
    ) -> Result<CollectionPage> {
        let start = page_start(page, size)?;
        let body = albums_body(safe_id(&id)?, page, size, hot);
        let data = self
            .call("/kmr/v1/author/albums", OPEN_API, json!({}), Some(body))
            .await?;
        let mut albums = collections(&data, start, size, CollectionKind::Album)?;
        if albums.items.iter().any(|item| safe_id(&item.id).is_err()) {
            return Err(ApiError::InvalidResponse);
        }
        let missing = missing_covers(&albums.items);
        if !missing.is_empty() {
            match self.album_images(missing).await {
                Ok(details) => patch_covers(&mut albums.items, &details),
                // A failed optional image lookup must not erase the original catalogue page.
                Err(
                    ApiError::Network
                    | ApiError::Timeout
                    | ApiError::InvalidResponse
                    | ApiError::Unconfigured,
                ) => {}
                Err(error) => return Err(error),
            }
        }
        Ok(albums)
    }

    /// Request exactly one album and keep publication data separate from track metadata.
    pub async fn album_detail(&self, id: String) -> Result<CatalogDetail> {
        let id = safe_id(&id)?;
        let body = json!({"data":[{"album_id":id}], "is_buy":0, "fields":ALBUM_FIELDS});
        let data = self
            .call("/kmr/v2/albums", OPEN_API, json!({}), Some(body))
            .await?;
        album_detail(&data, id)
    }

    /// Empty period selects the current chart. Chart songs still come from rank or rankPeriod.
    pub async fn rank_info(&self, id: String, period_id: String) -> Result<CatalogDetail> {
        let id = safe_id(&id)?;
        let period = if period_id.is_empty() {
            0
        } else {
            safe_id(&period_id)?
        };
        let fields = json!({"rank_cid":period,"rankid":id,"with_album_img":1,"zone":""});
        let data = self.call("/ocean/v6/rank/info", None, fields, None).await?;
        rank_info(&data, id, period)
    }
}

fn albums_body(id: u64, page: i32, size: i32, hot: bool) -> Value {
    json!({"author_id":id,"pagesize":size,"page":page,"sort":if hot {3} else {1},"category":1,"area_code":"all"})
}

/// Query each missing album at most once, including when an artist page contains duplicates.
fn missing_covers(items: &[CollectionInfo]) -> Vec<Value> {
    let mut seen = HashSet::new();
    items
        .iter()
        .filter(|item| item.cover.is_empty() && seen.insert(&item.id))
        .map(|item| json!({"album_id":item.id,"album_name":"","author_name":""}))
        .collect()
}

/// The cover service may return a keyed map or an unordered list. Never join by position.
fn patch_covers(items: &mut [CollectionInfo], data: &Value) {
    let raw = data.get("data").unwrap_or(data);
    let rows = raw.get("list").or_else(|| raw.get("albums")).unwrap_or(raw);
    for item in items.iter_mut().filter(|item| item.cover.is_empty()) {
        let row = if let Some(rows) = rows.as_array() {
            rows.iter().find(|row| text(row, ALBUM_IDS) == item.id)
        } else {
            rows.get(&item.id).filter(|row| {
                let id = text(row, ALBUM_IDS);
                id.is_empty() || id == item.id
            })
        };
        if let Some(row) = row {
            item.cover = artwork(&text(row, &["sizable_cover", "cover"]));
        }
    }
}

/// Single-resource replies may be flat, named or batched. A batch must identify its target
/// explicitly when it contains multiple records. Never use a neighbouring record as a fallback.
fn record<'a>(data: &'a Value, id: u64, ids: &[&str], wrappers: &[&str]) -> Result<&'a Value> {
    let raw = data.get("data").unwrap_or(data);
    let rows = wrappers
        .iter()
        .find_map(|key| raw.get(key).filter(|v| v.is_object() || v.is_array()))
        .unwrap_or(raw);
    let row = match rows.as_array().map(Vec::as_slice) {
        Some([row]) => row,
        Some(rows) => rows
            .iter()
            .find(|row| safe_id(&text(row, ids)) == Ok(id))
            .ok_or(ApiError::InvalidResponse)?,
        None => rows.get(id.to_string()).unwrap_or(rows),
    };
    let actual = text(row, ids);
    if !row.is_object() || (!actual.is_empty() && safe_id(&actual) != Ok(id)) {
        return Err(ApiError::InvalidResponse);
    }
    Ok(row)
}

fn detail(id: u64, title: String, cover: String, intro: String) -> Result<CatalogDetail> {
    if title.is_empty() {
        return Err(ApiError::InvalidResponse);
    }
    Ok(CatalogDetail {
        id: id.to_string(),
        title,
        cover,
        intro,
        fans: -1,
        ..Default::default()
    })
}

fn artist_detail(data: &Value, id: u64) -> Result<CatalogDetail> {
    let row = record(
        data,
        id,
        &["author_id", "base.author_id", "id", "base.id"],
        &["author", "info"],
    )?;
    let photo = text(
        row,
        &[
            "sizable_avatar",
            "avatar",
            "pic",
            "sizable_cover",
            "base.sizable_avatar",
            "base.avatar",
        ],
    );
    let mut result = detail(
        id,
        text(row, ARTIST_NAMES),
        artwork(&photo),
        text(row, &["intro", "base.intro", "description"]),
    )?;
    result.fans = text(
        row,
        &[
            "fans_cnt",
            "fans_total",
            "fans",
            "follow_cnt",
            "base.fans_cnt",
        ],
    )
    .parse::<i64>()
    .ok()
    .filter(|n| *n >= 0)
    .unwrap_or(-1);
    Ok(result)
}

/// Preserve names without IDs as display text. Only the ID attached to that artist can be linked.
fn album_detail(data: &Value, id: u64) -> Result<CatalogDetail> {
    let row = record(data, id, ALBUM_IDS, &["album", "albums", "list", "info"])?;
    let mut result = detail(
        id,
        text(row, &["album_name", "name"]),
        cover(row),
        text(row, &["intro"]),
    )?;
    result.publish_date = text(row, &["publish_date", "pub_time"]);
    result.language = text(row, &["language"]);
    result.artist = text(row, &["author_name"]);
    let mut names = Vec::new();
    let mut linked = HashSet::new();
    for author in row["authors"].as_array().into_iter().flatten() {
        let name = text(
            author,
            &[
                "author_name",
                "name",
                "singer_name",
                "singername",
                "base.author_name",
                "base.name",
            ],
        );
        if matches!(name.as_str(), "" | "-" | "未知歌手") {
            continue;
        }
        if !names.contains(&name) {
            names.push(name.clone());
        }
        let artist_id = text(
            author,
            &[
                "author_id",
                "singer_id",
                "singerid",
                "id",
                "base.author_id",
                "base.id",
            ],
        );
        if let Ok(id) = safe_id(&artist_id) {
            if linked.insert(id) {
                result.artists.push(CollectionInfo {
                    id: id.to_string(),
                    title: name,
                    cover: cover(author),
                    ..Default::default()
                });
            }
        }
    }
    if result.artist.is_empty() {
        result.artist = names.join("、");
    }
    Ok(result)
}

fn rank_info(data: &Value, id: u64, period: u64) -> Result<CatalogDetail> {
    let row = record(data, id, &["rankid", "rank_id"], &["rank", "info"])?;
    let actual = text(row, &["rank_cid"]);
    if period != 0 && !actual.is_empty() && safe_id(&actual) != Ok(period) {
        return Err(ApiError::InvalidResponse);
    }
    let image = text(row, &["imgurl", "banner7url", "cover"]);
    let mut result = detail(
        id,
        text(row, &["rankname", "rank_name", "name"]),
        artwork(&image),
        text(row, &["intro"]),
    )?;
    result.update_frequency = text(row, &["update_frequency"]);
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detail_routes_are_public_even_when_a_user_is_signed_in() {
        for path in [
            "/kmr/v3/author",
            "/kmr/v1/author/albums",
            "/v1/album",
            "/kmr/v2/albums",
            "/ocean/v6/rank/info",
        ] {
            assert!(!crate::session::Account::uses_session(path));
        }
    }

    #[test]
    fn artist_fields_preserve_zero_and_distinguish_unknown_fans() {
        let data = json!({"data":{
            "base":{"author_id":"24","author_name":"歌手","fans_cnt":"0","intro":"资料"},
            "sizable_avatar":"//test.kgimg.com/{size}/avatar.jpg",
            "avatar":"https://test.kgimg.com/other.jpg"
        }});
        let artist = artist_detail(&data, 24).unwrap();
        assert_eq!(artist.fans, 0);
        assert_eq!(artist.title, "歌手");
        assert_eq!(artist.intro, "资料");
        assert_eq!(artist.cover, "https://test.kgimg.com/400/avatar.jpg");
        assert!(artist_detail(&data, 42).is_err());
        let partial = artist_detail(
            &json!({"author":{"name":"乙","avatar":"file:///tmp/test.jpg"}}),
            25,
        )
        .unwrap();
        assert_eq!(partial.fans, -1);
        assert!(partial.cover.is_empty() && partial.intro.is_empty());
        assert!(artist_detail(&json!({"info":{"id":24}}), 24).is_err());
    }

    #[test]
    fn album_pages_keep_the_server_order_and_use_existing_total_estimates() {
        assert_eq!(
            albums_body(9, 2, 30, false),
            json!({
                "author_id":9, "page":2, "pagesize":30, "sort":1, "area_code":"all", "category":1
            })
        );
        assert_eq!(albums_body(9, 2, 30, true)["sort"], 3);
        let data = json!({"data":{"lists":[
            {"album_id":"12","album_name":"乙"},{"albumid":7,"name":"甲"}
        ]}});
        let page = collections(&data, 2, 2, CollectionKind::Album).unwrap();
        assert_eq!(page.total, 5);
        assert!(page.estimated);
        assert_eq!(page.items[0].id, "12");
        assert_eq!(page.items[1].id, "7");
        let empty = collections(
            &json!({"data":{"albums":[],"total":4}}),
            4,
            2,
            CollectionKind::Album,
        )
        .unwrap();
        assert!(!empty.estimated && empty.items.is_empty());
    }

    #[test]
    fn missing_covers_are_filled_by_exact_album_id_and_never_replace_existing_art() {
        let data = json!({"data":[
            {"album_id":12,"name":"乙"},{"album_id":9,"name":"甲","cover":"https://test.kgimg.com/original"},
            {"album_id":7,"name":"丙"},{"album_id":12,"name":"乙"}
        ]});
        let mut page = collections(&data, 0, 4, CollectionKind::Album).unwrap();
        let missing = missing_covers(&page.items);
        assert_eq!(missing.len(), 2);
        assert_eq!(
            missing[0],
            json!({"album_id":"12","album_name":"","author_name":""})
        );
        patch_covers(
            &mut page.items,
            &json!({"data":{"list":[
                {"id":"7","cover":"https://example.org/rejected"},
                {"albumid":9,"cover":"https://test.kgimg.com/changed"},
                {"album_id":12,"sizable_cover":"//test.kgimg.com/{size}/12"}
            ]}}),
        );
        assert_eq!(page.items[0].cover, "https://test.kgimg.com/400/12");
        assert_eq!(page.items[1].cover, "https://test.kgimg.com/original");
        assert_eq!(page.items[0].cover, page.items[3].cover);
        assert!(page.items[2].cover.is_empty());
        patch_covers(
            &mut page.items,
            &json!({"data":{"7":{"album_id":9,"cover":"//test.kgimg.com/bad"}}}),
        );
        assert!(page.items[2].cover.is_empty());
        patch_covers(
            &mut page.items,
            &json!({"albums":{"7":{"cover":"//test.kgimg.com/7"}}}),
        );
        assert_eq!(page.items[2].cover, "https://test.kgimg.com/7");
    }

    #[test]
    fn album_authors_keep_their_own_ids_and_publication_fields() {
        let data = json!({"data":{"albums":[
            {"album_id":11,"album_name":"另一张"},
            {"album_id":"12","album_name":"合辑","publish_date":"2024-03-12","intro":"简介","language":"国语",
             "sizable_cover":"//test.kgimg.com/{size}/album","authors":[
                {"author_name":"甲","author_id":9},{"name":"乙","userid":42},
                {"name":"甲","id":"9"},{"base":{"name":"丙","author_id":"7"}},
                {"name":"丁","author_id":0}
            ]}
        ]}});
        let album = album_detail(&data, 12).unwrap();
        assert_eq!(album.title, "合辑");
        assert_eq!(album.publish_date, "2024-03-12");
        assert_eq!(album.language, "国语");
        assert_eq!(album.intro, "简介");
        assert_eq!(album.cover, "https://test.kgimg.com/400/album");
        assert_eq!(album.artist, "甲、乙、丙、丁");
        assert_eq!(album.artists.len(), 2);
        assert_eq!(album.artists[0].id, "9");
        assert_eq!(album.artists[1].title, "丙");
        assert!(album.artists[0].owner_id.is_empty());
        assert!(album_detail(&data, 7).is_err());
        let flat = json!({"album":{"album_id":7,"album_name":"合辑","author_name":"甲、乙","author_id":15,"pub_time":"2025"}});
        let album = album_detail(&flat, 7).unwrap();
        assert_eq!(album.artist, "甲、乙");
        assert_eq!(album.publish_date, "2025");
        assert!(album.artists.is_empty());
        assert!(album_detail(&flat, 8).is_err());
    }

    #[test]
    fn rank_metadata_rejects_mismatched_periods_and_song_only_responses() {
        let data = json!({"data":{"rankid":1,"rank_cid":"20","rankname":"榜单",
            "intro":"说明","update_frequency":"每周","banner7url":"//test.kgimg.com/banner"
        }});
        let rank = rank_info(&data, 1, 20).unwrap();
        assert_eq!(rank.title, "榜单");
        assert_eq!(rank.intro, "说明");
        assert_eq!(rank.update_frequency, "每周");
        assert_eq!(rank.cover, "https://test.kgimg.com/banner");
        assert!(rank_info(&data, 1, 0).is_ok());
        assert!(rank_info(&data, 1, 21).is_err());
        assert!(rank_info(&data, 2, 20).is_err());
        assert!(rank_info(&json!({"data":{"songlist":[]}}), 1, 0).is_err());
    }
}
