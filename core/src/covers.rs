//! Anonymous cover metadata. Preserve caller positions, but never join server rows by position.
use crate::{
    api::{validate_hash, write_id},
    client::{APP_ID, CLIENT_VERSION},
    metadata::{distinct, BATCH},
    model::Result,
    normalize::{artwork, catalogue_ids, verify_id},
    ApiError, BkClient, Track,
};
use reqwest::Url;
use serde_json::{json, Value};
use std::collections::HashMap;

pub(crate) const IMAGES: &str = "/container/v2/image";
const COVER_FIELDS: &str = "base,audio_info,album_info";

/// A missing identity stays missing. No titles, file IDs, cloud IDs or listener data are sent.
struct Lookup {
    id: u64,
    album: u64,
    hash: String,
    image: String,
}

impl Lookup {
    fn new(track: Track) -> Option<Self> {
        if track.unavailable || !track.cover.is_empty() {
            return None;
        }
        let optional = |value: &str| match value {
            "" | "0" => Some(0),
            _ => write_id(value).ok(),
        };
        let id = optional(&track.album_audio_id)?;
        let album = optional(&track.album_id)?;
        let hash = track.hash.to_ascii_lowercase();
        if hash.is_empty() && id == 0 || !hash.is_empty() && validate_hash(&hash).is_err() {
            return None;
        }
        Some(Self {
            id,
            album,
            hash,
            image: String::new(),
        })
    }
}

type Batch = [Option<Lookup>];

fn pending(batch: &Batch) -> impl Iterator<Item = &Lookup> {
    batch.iter().flatten().filter(|row| row.image.is_empty())
}

/// Use the desktop image lookup's exact query shape. This service has no default query parameters.
fn image_query(hashes: &[String]) -> Value {
    let data = hashes
        .iter()
        .map(|hash| {
            format!(
                r#"{{"album_id":0,"hash":{},"album_audio_id":0}}"#,
                json!(hash)
            )
        })
        .collect::<Vec<_>>()
        .join(",");
    json!({
        "album_image_type":"-3", "appid":APP_ID, "clientver":CLIENT_VERSION,
        "author_image_type":"3,4,5", "count":1, "data":format!("[{data}]"),
        "isCdn":1, "publish_time":1
    })
}

impl BkClient {
    /// One request per applicable index, in order. A failed request stops the batch immediately.
    async fn fill_covers(&self, batch: &mut Batch) -> Result<()> {
        let ids = distinct(pending(batch).map(|row| row.id).filter(|id| *id != 0));
        if !ids.is_empty() {
            let audio = self.public_audio(&ids, COVER_FIELDS).await?;
            from_audio(batch, &audio)?;
        }
        let albums = distinct(pending(batch).map(|row| row.album).filter(|id| *id != 0));
        if !albums.is_empty() {
            let rows = albums
                .into_iter()
                .map(|id| json!({"album_id":id.to_string(),"album_name":"","author_name":""}))
                .collect();
            from_albums(batch, &self.album_images(rows).await?);
        }
        let hashes = distinct(
            pending(batch)
                .filter(|row| !row.hash.is_empty())
                .map(|row| row.hash.clone()),
        );
        if !hashes.is_empty() {
            let images = self.call(IMAGES, None, image_query(&hashes), None).await?;
            from_images(batch, &images);
        }
        Ok(())
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Resolve only public catalogue cover references. An empty slot leaves the caller's row untouched.
    pub async fn track_covers(&self, tracks: Vec<Track>) -> Result<Vec<String>> {
        if tracks.len() > BATCH {
            return Err(ApiError::InvalidInput);
        }
        let mut batch: Vec<_> = tracks.into_iter().map(Lookup::new).collect();
        if let Err(error) = self.fill_covers(&mut batch).await {
            // A late optional lookup must not discard covers that were already confirmed.
            if !matches!(
                error,
                ApiError::Network | ApiError::Timeout | ApiError::InvalidResponse
            ) || !batch.iter().flatten().any(|row| !row.image.is_empty())
            {
                return Err(error);
            }
        }
        Ok(batch
            .into_iter()
            .map(|row| row.map(|row| row.image).unwrap_or_default())
            .collect())
    }
}

/// Validate the raw path before URL normalization could erase traversal or a signed segment.
/// Never truncate query parameters or fragments to manufacture a reusable public URL.
fn stable_image(raw: &str) -> Option<String> {
    if raw.len() > 4096 || !raw.is_ascii() || raw.contains(['?', '#', '%', '\\', ';', '&', '=']) {
        return None;
    }
    let location = raw
        .strip_prefix("//")
        .or_else(|| raw.strip_prefix("https://"))
        .or_else(|| raw.strip_prefix("http://"))?;
    let (host, path) = location.split_once('/')?;
    if host.split('.').any(|part| {
        part.is_empty() || !part.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
    }) {
        return None;
    }
    let path = path.replace("{size}", "400");
    for segment in path.split('/') {
        if matches!(segment, "" | "." | "..")
            || !segment
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"-._~".contains(&c))
            || segment.split(['-', '_', '.', '~']).any(|part| {
                matches!(
                    part.to_ascii_lowercase().as_str(),
                    "token"
                        | "accesstoken"
                        | "signature"
                        | "sign"
                        | "signed"
                        | "sig"
                        | "auth"
                        | "authorization"
                        | "authkey"
                        | "accesskey"
                        | "key"
                        | "expire"
                        | "expiry"
                        | "expires"
                        | "credential"
                )
            })
        {
            return None;
        }
    }
    let url = artwork(raw);
    let image = Url::parse(&url).ok()?;
    let host = image.domain()?;
    let file = path.rsplit('/').next()?;
    match file.rsplit_once('.') {
        Some((base, ext))
            if !base.is_empty()
                && matches!(
                    ext.to_ascii_lowercase().as_str(),
                    "jpg" | "jpeg" | "png" | "webp" | "gif"
                ) =>
        {
            Some(url)
        }
        None if host == "kgimg.com" || host.ends_with(".kgimg.com") => Some(url),
        _ => None,
    }
}

fn public(row: &Value) -> bool {
    let publication = &row["is_publish"];
    (publication.is_null() || publication == 1 || publication == "1" || publication == true)
        && ["is_private", "private", "shield"].iter().all(|key| {
            let flag = &row[*key];
            flag.is_null() || flag == 0 || flag == "0" || flag == false
        })
}

fn cover(row: &Value) -> Option<String> {
    if !public(row) {
        return None;
    }
    [
        &row["sizable_cover"],
        &row["cover"],
        &row["album_img"],
        &row["album_cover"],
        &row["trans_param"]["union_cover"],
    ]
    .into_iter()
    .filter_map(Value::as_str)
    .find_map(stable_image)
}

/// Negative evidence from the recording lookup disqualifies that slot from weaker fallbacks.
fn from_audio(batch: &mut Batch, data: &Value) -> Result<()> {
    let mut index = HashMap::new();
    for row in data["data"].as_array().ok_or(ApiError::InvalidResponse)? {
        let Ok(id) = verify_id(0, &[&row["base"]["album_audio_id"]]) else {
            continue;
        };
        if id > 0 {
            index
                .entry(id)
                .and_modify(|item| *item = None)
                .or_insert(Some(row));
        }
    }
    for slot in batch {
        let Some(key) = slot else { continue };
        let Some(record) = index.get(&key.id) else {
            continue;
        };
        let Some(row) = record else {
            *slot = None;
            continue;
        };
        let Ok((_, album)) = catalogue_ids(row, key.id, key.album) else {
            *slot = None;
            continue;
        };
        if !public(row)
            || !public(&row["base"])
            || !public(&row["album_info"])
            || !hash_matches(key, row)
        {
            *slot = None;
            continue;
        }
        key.album = album;
        key.image = cover(&row["album_info"])
            .or_else(|| cover(row))
            .unwrap_or_default();
    }
    Ok(())
}

fn hash_matches(key: &Lookup, row: &Value) -> bool {
    key.hash.is_empty()
        || [
            &row["hash"],
            &row["Hash"],
            &row["FileHash"],
            &row["filehash"],
            &row["audio_hash"],
            &row["hash_128"],
            &row["base"]["hash"],
            &row["audio_info"]["hash"],
            &row["audio_info"]["hash_128"],
        ]
        .into_iter()
        .filter(|field| !field.is_null() && *field != "")
        .all(|field| {
            field
                .as_str()
                .is_some_and(|value| value.eq_ignore_ascii_case(&key.hash))
        })
}

fn album_id(row: &Value, expected: u64) -> Option<u64> {
    verify_id(
        expected,
        &[
            &row["album_id"],
            &row["albumId"],
            &row["albumid"],
            &row["AlbumID"],
            &row["id"],
        ],
    )
    .ok()
}

/// The album index can be keyed by ID or returned as an unordered array.
fn from_albums(batch: &mut Batch, data: &Value) {
    let raw = data.get("data").unwrap_or(data);
    let rows = raw.get("list").or_else(|| raw.get("albums")).unwrap_or(raw);
    for key in batch
        .iter_mut()
        .flatten()
        .filter(|v| v.image.is_empty() && v.album != 0)
    {
        let row = if let Some(entries) = rows.as_array() {
            let mut matches = entries
                .iter()
                .filter(|row| album_id(row, 0) == Some(key.album));
            let first = matches.next();
            first.filter(|_| matches.next().is_none())
        } else {
            rows.get(key.album.to_string())
                .filter(|row| album_id(row, key.album).is_some())
        };
        if let Some(url) = row.and_then(cover) {
            key.image = url;
        }
    }
}

/// A single recording hash can occur on several albums. An unqualified hash result
/// must not override a more specific release identity that the caller already knows.
fn from_images(batch: &mut Batch, data: &Value) {
    let Some(map) = data
        .get("data")
        .or_else(|| data.get("images"))
        .unwrap_or(data)
        .as_object()
    else {
        return;
    };
    for key in batch
        .iter_mut()
        .flatten()
        .filter(|v| v.image.is_empty() && !v.hash.is_empty())
    {
        let mut records = map
            .iter()
            .filter(|(hash, _)| hash.eq_ignore_ascii_case(&key.hash));
        let Some((_, pics)) = records.next() else {
            continue;
        };
        if records.next().is_some() {
            continue;
        }
        let Some(row) = pics.as_array().and_then(|list| list.first()) else {
            continue;
        };
        let Ok((id, album)) = catalogue_ids(row, 0, 0) else {
            continue;
        };
        if (key.album != 0 && album != 0 && key.album != album)
            || (key.id != 0 && id != 0 && key.id != id)
            || ((key.album != 0 || key.id != 0)
                && !(key.album == album && album != 0 || key.id == id && id != 0))
            || !hash_matches(key, row)
            || !public(row)
        {
            continue;
        }
        if let Some(url) = cover(row).or_else(|| {
            row["url"]
                .as_str()
                .or_else(|| row.as_str())
                .and_then(stable_image)
        }) {
            key.image = url;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::normalize::track;

    const PIC: &str = "https://public.kgimg.com/album/400/cover.jpg";

    fn song(id: u64, album: u64) -> Track {
        track(&json!({"hash":"a".repeat(32), "album_audio_id":id, "album_id":album})).unwrap()
    }

    fn image(row: &Option<Lookup>) -> &str {
        row.as_ref().map_or("", |row| row.image.as_str())
    }

    #[test]
    fn only_valid_stable_images_leave_the_metadata_layer() {
        assert_eq!(
            stable_image("//public.kgimg.com/album/{size}/cover.jpg").as_deref(),
            Some(PIC)
        );
        assert_eq!(
            stable_image("http://public.kgimg.com/album/400/cover.jpg").as_deref(),
            Some(PIC)
        );
        assert!(stable_image("https://img.kugou.com/p/a.webp").is_some());
        assert!(stable_image("https://img.kgimg.com/p/123").is_some());
        for url in [
            "content://example/image.jpg",
            "https://kgimg.com.example.invalid/a.jpg",
            "https://x@kgimg.com/a.jpg",
            "https://image.kgimg.com:443/a.png",
            "https://{size}.kgimg.com/a.jpg",
            "https://x.kgimg.com/%74oken/example/a.jpg",
            "https://kgimg.com/Signature/example/a.jpg",
            "https://kgimg.com/accessToken/example/a.jpg",
            "https://kgimg.com/../a.jpg",
            "https://kgimg.com/path/access_token/value/a.png",
            "https://kgimg.com/sign-1/a.jpg",
            "https://kgimg.com/auth_key=value/a.jpg",
            "https://kgimg.com/a.jpg?size=400",
            "https://kgimg.com/a.jpg#fragment",
            "https://kgimg.com/a.flac",
            "https://kgimg.com/download/",
            "https://www.kugou.com/album/123",
        ] {
            assert_eq!(stable_image(url), None);
        }
    }

    #[test]
    fn bulk_audio_is_joined_by_unique_catalogue_id_without_crossing_releases() {
        let mut batch: Vec<_> = [
            song(2, 42),
            song(1, 0),
            song(2, 42),
            song(2, 77),
            song(3, 0),
            song(4, 0),
            song(5, 0),
            song(6, 0),
            song(7, 0),
        ]
        .into_iter()
        .map(Lookup::new)
        .collect();
        let data = json!({"data":[
            {"base":{"album_audio_id":1,"album_id":11},"album_info":{"sizable_cover":"https://kgimg.com/token/example/a.jpg"}},
            {"base":{"album_audio_id":"2","album_id":42},"audio_info":{"hash_128":"A".repeat(32)},
                "album_info":{"album_id":42,"sizable_cover":PIC}},
            {"base":{"album_audio_id":3},"cover":PIC},
            {"base":{"album_audio_id":3},"cover":PIC},
            {"base":{"album_audio_id":4},"audio_info":{"hash":"b".repeat(32)},"cover":PIC},
            {"base":{"album_audio_id":5,"album_id":33},"album_info":{"album_id":32,"cover":PIC}},
            {"base":{"album_audio_id":6},"entity_id":1,"cover":PIC},
            {"base":{"album_audio_id":7},"is_private":1,"cover":PIC},
            {"base":{"album_audio_id":8},"cover":PIC},
        ]});
        from_audio(&mut batch, &data).unwrap();
        assert_eq!(image(&batch[0]), PIC);
        assert_eq!(image(&batch[2]), PIC);
        assert_eq!(distinct(pending(&batch).map(|r| r.album)), [11]);
        assert!(batch[3..].iter().all(Option::is_none));
        from_albums(&mut batch, &json!({"data":{"11":{"cover":PIC}}}));
        assert_eq!(image(&batch[1]), PIC);
        assert_eq!(pending(&batch).count(), 0);
    }

    #[test]
    fn only_album_identity_can_select_an_album_image() {
        let mut batch = [
            Lookup::new(song(0, 4)),
            Lookup::new(song(0, 5)),
            Lookup::new(song(0, 6)),
        ];
        from_albums(
            &mut batch,
            &json!({"data":{"4":{"album_id":5,"cover":PIC},"5":{"cover":PIC}}}),
        );
        assert_eq!(image(&batch[0]), "");
        assert_eq!(image(&batch[1]), PIC);
        from_albums(
            &mut batch,
            &json!({"data":{"list":[
                {"album_id":4,"cover":PIC}, {"album_id":4,"cover":PIC},
                {"album_id":6,"cover":"//public.kgimg.com/album/{size}/cover.jpg"}
            ]}}),
        );
        assert_eq!(image(&batch[0]), "");
        assert_eq!(image(&batch[2]), PIC);
    }

    #[test]
    fn hash_index_never_reuses_ambiguous_or_unverified_release_art() {
        let hash = "a".repeat(32);
        let fields = image_query(std::slice::from_ref(&hash));
        assert_eq!(
            fields["data"],
            format!(r#"[{{"album_id":0,"hash":"{hash}","album_audio_id":0}}]"#)
        );
        assert_eq!(fields["count"], 1);
        assert_eq!(fields.as_object().unwrap().len(), 8);
        let mut batch = [
            Lookup::new(song(0, 0)),
            Lookup::new(song(4, 0)),
            Lookup::new(song(5, 42)),
        ];
        for source in [
            json!({"data":{(hash.clone()):[{"hash":"b".repeat(32),"url":PIC}]}}),
            json!({"data":{(hash.clone()):[PIC],(hash.to_ascii_uppercase()):[PIC]}}),
            json!({"images":{(hash.clone()):[{"url":"https://img.kgimg.com/x.png?key=sample"}]}}),
            json!({"data":{("b".repeat(32)):[PIC]}}),
        ] {
            from_images(&mut batch, &source);
            assert_eq!(pending(&batch).count(), 3);
        }
        from_images(
            &mut batch,
            &json!({"data":{(hash.to_ascii_uppercase()):[PIC]}}),
        );
        assert_eq!(image(&batch[0]), PIC);
        assert_eq!(pending(&batch).count(), 2);
        from_images(
            &mut batch,
            &json!({"images":{(hash.clone()):[{"album_audio_id":5,"album_id":13,"url":PIC}]}}),
        );
        assert_eq!(pending(&batch).count(), 2);
        from_images(
            &mut batch,
            &json!({(hash):[{"album_id":42,"sizable_cover":PIC}]}),
        );
        assert_eq!(image(&batch[1]), "");
        assert_eq!(image(&batch[2]), PIC);
    }

    #[test]
    fn hidden_or_malformed_inputs_do_not_start_public_requests() {
        let mut client = BkClient::new("offline".into());
        std::sync::Arc::get_mut(&mut client).unwrap().http = None;
        let mut hidden = song(1, 1);
        hidden.unavailable = true;
        let mut invalid = song(1, 1);
        invalid.hash = "bad hash".into();
        let mut unknown = song(0, 7);
        unknown.hash.clear();
        let mut present = song(2, 7);
        present.cover = PIC.into();
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(async {
                assert_eq!(
                    client
                        .track_covers(vec![hidden, invalid, unknown, present])
                        .await
                        .unwrap(),
                    ["", "", "", ""]
                );
                assert_eq!(
                    client.track_covers(vec![song(1, 1); 51]).await,
                    Err(ApiError::InvalidInput)
                );
                assert!(client
                    .shuffle_genres(vec!["01".into(), "0".into(), "bad".into()])
                    .await
                    .unwrap()
                    .is_empty());
            });
    }
}
