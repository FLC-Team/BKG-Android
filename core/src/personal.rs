//! Read-only personal feeds. Cursors, issue pairs and recommendation inputs belong to one account.
use crate::{
    api::safe_id,
    model::Result,
    normalize::{artwork, cover, entries, number, text, track},
    session::RECOMMENDATIONS,
    ApiError, BkClient, CollectionInfo, DailyIssue, HistoryPage, ReleasePage, Track, TrackPage,
};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

pub(crate) const DAILY_HISTORY: &str = "/everyday/api/v1/get_history";
pub(crate) const FOR_YOU: &str = "/recommend";
const RELEASES: &str = "/feed/v1/follow/newsong_album_list";
const HISTORY: &str = "/playhistory/v1/get_songs";
const RELEASE_SIZE: usize = 30;
const SONG_KEYS: &[&str] = &[
    "list",
    "items",
    "lists",
    "info",
    "songs",
    "songlist",
    "song_list",
];

pub(crate) fn is_personal(path: &str) -> bool {
    matches!(path, DAILY_HISTORY | FOR_YOU | RELEASES | HISTORY)
}

fn valid_field(value: &str) -> bool {
    !value.trim().is_empty() && value.len() <= 4096 && !value.chars().any(char::is_control)
}

fn issue_list(data: &Value) -> Result<Vec<DailyIssue>> {
    let rows = entries(
        data,
        &["history_list", "history", "list", "items", "lists", "info"],
    )?;
    let mut seen = HashSet::new();
    Ok(rows
        .iter()
        .filter_map(|row| {
            let date = text(row, &["date"]);
            let history_name = text(row, &["history_name"]);
            (valid_field(&date)
                && valid_field(&history_name)
                && seen.insert((date.clone(), history_name.clone())))
            .then_some(DailyIssue { date, history_name })
        })
        .collect())
}

/// Preserve flat responses. A group with a conflicting date or name must never replace the selection.
fn issue_tracks(data: &Value, issue: &DailyIssue) -> Result<TrackPage> {
    let rows = entries(data, SONG_KEYS)?;
    if !rows.iter().any(|row| row.get("song_list").is_some()) {
        for envelope in [data, &data["data"], &data["data"]["data"], &data["result"]] {
            for (field, expected) in [("date", &issue.date), ("history_name", &issue.history_name)]
            {
                if envelope.get(field).is_some() && text(envelope, &[field]) != *expected {
                    return Err(ApiError::InvalidResponse);
                }
            }
        }
        return single_page(rows);
    }
    let selected = rows
        .iter()
        .find(|row| {
            text(row, &["date"]) == issue.date && text(row, &["history_name"]) == issue.history_name
        })
        .or_else(|| {
            let [row] = rows else { return None };
            let date = text(row, &["date"]);
            let name = text(row, &["history_name"]);
            ((date.is_empty() || date == issue.date)
                && (name.is_empty() || name == issue.history_name))
                .then_some(row)
        })
        .ok_or(ApiError::InvalidResponse)?;
    single_page(
        selected["song_list"]
            .as_array()
            .ok_or(ApiError::InvalidResponse)?,
    )
}

fn single_page(rows: &[Value]) -> Result<TrackPage> {
    let tracks = rows.iter().map(track).collect::<Result<Vec<_>>>()?;
    Ok(TrackPage {
        search_captions: Vec::new(),
        confirmed_empty: false,
        total: tracks.len() as i32,
        tracks,
        estimated: true,
    })
}

/// The service expects numeric MixSongIDs. Song hashes and cloud audio IDs are not valid seeds.
fn recommendation_body(uid: &str, ids: &[String]) -> Result<Value> {
    if !(1..=10).contains(&ids.len()) {
        return Err(ApiError::InvalidInput);
    }
    let sources = ids
        .iter()
        .map(|id| Ok(json!({"ID":safe_id(id)?})))
        .collect::<Result<Vec<_>>>()?;
    Ok(json!({
        "platform":"ios", "userid":uid, "client_playlist":[], "source_type":2,
        "playlist_ver":2, "area_code":1, "recommend_source":sources
    }))
}

fn recommendations(data: &Value) -> Result<TrackPage> {
    let rows = data["data"]["song_list"]
        .as_array()
        .ok_or(ApiError::InvalidResponse)?;
    let mut result = single_page(rows)?;
    for (song, row) in result.tracks.iter_mut().zip(rows) {
        if song.cover.is_empty() {
            if let Some(related) = row["relate_goods"].get(0) {
                song.cover = artwork(&text(related, &["info.image"]));
            }
        }
    }
    Ok(result)
}

/// Followed releases use the final album ID as the next cursor. Never substitute an artist ID.
fn release_page(data: &Value, previous: &str) -> Result<ReleasePage> {
    let rows = entries(
        data,
        &["album_list", "albums", "list", "lists", "items", "info"],
    )?;
    let items = rows
        .iter()
        .map(|row| {
            let id = text(row, &["album_id", "id"]);
            safe_id(&id).map_err(|_| ApiError::InvalidResponse)?;
            let title = text(row, &["album_name", "name"]);
            Ok(CollectionInfo {
                id,
                title: if title.is_empty() {
                    "新作品".into()
                } else {
                    title
                },
                cover: cover(row),
                ..Default::default()
            })
        })
        .collect::<Result<Vec<_>>>()?;
    let inner = if data["data"]["data"].is_object() {
        &data["data"]["data"]
    } else if data["data"].is_object() {
        &data["data"]
    } else {
        data
    };
    let explicit = ["has_more", "hasMore", "has_next", "more"]
        .iter()
        .find_map(|key| inner.get(key).filter(|v| !v.is_null()))
        .or_else(|| data.get("has_more"));
    let more = if let Some(flag) = explicit {
        flag == true || number(flag) == Some(1)
    } else if previous.is_empty() {
        text(inner, &["total", "count", "total_count"])
            .parse::<usize>()
            .map_or(items.len() >= RELEASE_SIZE, |total| total > items.len())
    } else {
        items.len() >= RELEASE_SIZE
    };
    let next_album_id = items
        .last()
        .filter(|last| more && last.id != previous)
        .map(|last| last.id.clone())
        .unwrap_or_default();
    Ok(ReleasePage {
        items,
        next_album_id,
    })
}

fn history_body(uid: &str, token: &str, cursor: &str) -> Result<Value> {
    let mut body =
        json!({"token":token, "userid":uid, "source_classify":"app", "to_subdivide_sr":1});
    if !cursor.is_empty() {
        if !valid_field(cursor) {
            return Err(ApiError::InvalidInput);
        }
        body["bp"] = cursor.into();
    }
    Ok(body)
}

fn history_page(data: &Value, previous: &str) -> Result<HistoryPage> {
    let tracks = entries(data, SONG_KEYS)?
        .iter()
        .map(track)
        .collect::<Result<Vec<_>>>()?;
    let mut next_cursor = text(
        data,
        &[
            "data.data.bp",
            "data.data.next_bp",
            "data.data.next_cursor",
            "data.bp",
            "data.next_bp",
            "data.next_cursor",
            "bp",
            "next_bp",
            "next_cursor",
        ],
    );
    if tracks.is_empty() || next_cursor == previous {
        next_cursor.clear();
    } else if !next_cursor.is_empty() && !valid_field(&next_cursor) {
        return Err(ApiError::InvalidResponse);
    }
    Ok(HistoryPage {
        tracks,
        next_cursor,
    })
}

/// Supplement missing display fields by exact catalogue ID. Preserve the original event order,
/// duplicate listens, file IDs, and any already known recording hash.
fn merge_history(rows: &mut [Track], details: &Value) -> Result<()> {
    let mut indexed = HashMap::new();
    for row in entries(details, SONG_KEYS)? {
        let detail = track(row)?;
        if let Ok(id) = safe_id(&detail.album_audio_id) {
            indexed.insert(id, detail);
        }
    }
    for song in rows {
        let Some(detail) = safe_id(&song.album_audio_id)
            .ok()
            .and_then(|id| indexed.get(&id))
        else {
            continue;
        };
        if !song.hash.is_empty()
            && !detail.hash.is_empty()
            && !song.hash.eq_ignore_ascii_case(&detail.hash)
        {
            continue;
        }
        for (dest, src) in [
            (&mut song.hash, &detail.hash),
            (&mut song.title, &detail.title),
            (&mut song.artist, &detail.artist),
            (&mut song.album, &detail.album),
            (&mut song.album_id, &detail.album_id),
            (&mut song.cover, &detail.cover),
        ] {
            if dest.is_empty() || dest == "0" {
                dest.clone_from(src);
            }
        }
        if song.duration_ms == 0 {
            song.duration_ms = detail.duration_ms;
        }
        song.vip |= detail.vip;
        if song.artist_credits.is_empty()
            || (song
                .artist_credits
                .iter()
                .all(|credit| credit.id.is_empty())
                && song
                    .artist_credits
                    .iter()
                    .map(|credit| &credit.name)
                    .eq(detail.artist_credits.iter().map(|credit| &credit.name)))
        {
            song.artist_credits.clone_from(&detail.artist_credits);
        }
    }
    Ok(())
}

impl BkClient {
    /// Look up at most 50 IDs per request. Missing optional artwork does not hide playable history.
    async fn complete_history(&self, songs: &mut [Track]) -> Result<()> {
        let mut seen = HashSet::new();
        let ids: Vec<_> = songs
            .iter()
            .filter(|song| song.hash.is_empty() || song.title.is_empty() || song.cover.is_empty())
            .filter_map(|song| safe_id(&song.album_audio_id).ok())
            .filter(|id| seen.insert(*id))
            .collect();
        for chunk in ids.chunks(50) {
            let required = songs.iter().any(|song| {
                song.hash.is_empty()
                    && safe_id(&song.album_audio_id).is_ok_and(|id| chunk.contains(&id))
            });
            let data = chunk
                .iter()
                .map(|id| json!({"entity_id":id}))
                .collect::<Vec<_>>();
            let response = self
                .call(
                    "/kmr/v2/audio",
                    Some("openapi.kugou.com"),
                    json!({}),
                    Some(json!({"data":data,"fields":"base,audio_info,album_info,authors.base"})),
                )
                .await;
            match response.and_then(|value| merge_history(songs, &value)) {
                Ok(()) => (),
                Err(ApiError::Network | ApiError::Timeout | ApiError::InvalidResponse)
                    if !required =>
                {
                    // Only optional presentation metadata is missing. Keep the original recording.
                    continue;
                }
                Err(error) => return Err(error),
            }
        }
        Ok(())
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// List only dates that came with a usable service-issued history name.
    pub async fn daily_history(&self) -> Result<Vec<DailyIssue>> {
        self.require_account()?;
        let response = self
            .call(
                DAILY_HISTORY,
                Some(RECOMMENDATIONS),
                json!({"mode":"list","platform":"ios"}),
                None,
            )
            .await?;
        issue_list(&response)
    }

    /// Keep the date and history name paired, even when multiple issues share one date.
    pub async fn daily_issue(&self, issue: DailyIssue) -> Result<TrackPage> {
        self.require_account()?;
        if !valid_field(&issue.date) || !valid_field(&issue.history_name) {
            return Err(ApiError::InvalidInput);
        }
        let response = self.call(DAILY_HISTORY, Some(RECOMMENDATIONS),
            json!({"mode":"song","platform":"ios","history_name":issue.history_name,"date":issue.date}), None).await?;
        issue_tracks(&response, &issue)
    }

    /// Request one batch from the signed-in user's most recent favorite catalogue IDs.
    pub async fn for_you(&self, album_audio_ids: Vec<String>) -> Result<TrackPage> {
        let uid = &self.require_account()?.profile.user_id;
        let body = recommendation_body(uid, &album_audio_ids)?;
        let response = self
            .call(
                FOR_YOU,
                Some("songlistairec.kugou.com"),
                json!({}),
                Some(body),
            )
            .await?;
        recommendations(&response)
    }

    /// Fetch followed artists' albums in chronological order. Start with an empty album ID.
    pub async fn followed_releases(&self, last_album_id: String) -> Result<ReleasePage> {
        self.require_account()?;
        let last = if last_album_id.is_empty() {
            0
        } else {
            safe_id(&last_album_id)?
        };
        let response = self
            .call(
                RELEASES,
                None,
                json!({"last_album_id":last,"page_size":RELEASE_SIZE,"opt_sort":1}),
                Some(json!({"last_album_id":last})),
            )
            .await?;
        release_page(&response, &last_album_id)
    }

    /// Read a page of account history. Never report plays or resolve playback URLs on this path.
    pub async fn recent_plays(&self, cursor: String) -> Result<HistoryPage> {
        let account = self.require_account()?;
        let body = history_body(&account.profile.user_id, &account.token, &cursor)?;
        let response = self.call(HISTORY, None, json!({}), Some(body)).await?;
        let mut page = history_page(&response, &cursor)?;
        self.complete_history(&mut page.tracks).await?;
        Ok(page)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{playlists::is_write, session::Account};

    #[test]
    fn daily_dates_keep_distinct_names_and_only_read_the_chosen_issue() {
        let dates = issue_list(&json!({"data":{"history_list":[
            {"date":"2026-01-02","history_name":"first"},
            {"date":"2026-01-02","history_name":"second"},
            {"date":"2026-01-02","history_name":"second"},
            {"date":"2026-01-03"}, {"history_name":"absent"}
        ]}}))
        .unwrap();
        assert_eq!(dates.len(), 2);
        let response = json!({"data":{"lists":[
            {"date":"2026-01-02","history_name":"first","song_list":[{"hash":"a"}]},
            {"date":"2026-01-02","history_name":"second","song_list":[{"hash":"b","time_length":21}]}
        ]}});
        let selected = issue_tracks(&response, &dates[1]).unwrap();
        assert_eq!(selected.tracks[0].hash, "b");
        assert_eq!(selected.tracks[0].duration_ms, 21000);
        assert_eq!(selected.total, 1);
        assert!(issue_tracks(
            &json!({"data":[{"date":"other","song_list":[]}]}),
            &dates[0]
        )
        .is_err());
        assert_eq!(
            issue_tracks(&json!({"data":{"song_list":[{"hash":"c"}]}}), &dates[0])
                .unwrap()
                .tracks[0]
                .hash,
            "c"
        );
    }

    #[test]
    fn flat_daily_songs_reject_conflicting_envelope_identity() {
        let issue = DailyIssue {
            date: "20260102".into(),
            history_name: "selected".into(),
        };
        let mut data =
            json!({"data":{"date":20260102,"history_name":"selected","song_list":[{"hash":"a"}]}});
        assert_eq!(issue_tracks(&data, &issue).unwrap().tracks.len(), 1);
        data["data"]["date"] = json!("20260103");
        assert!(matches!(
            issue_tracks(&data, &issue),
            Err(ApiError::InvalidResponse)
        ));
        data["data"]["date"] = json!("20260102");
        data["data"]["history_name"] = json!("other");
        assert!(matches!(
            issue_tracks(&data, &issue),
            Err(ApiError::InvalidResponse)
        ));
        let top = json!({"date":20260101,"data":[{"hash":"a"}]});
        assert!(matches!(
            issue_tracks(&top, &issue),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn recommendations_use_numeric_ids_and_fallback_artwork_without_a_token() {
        let payload = recommendation_body("11", &["32".into(), "14".into()]).unwrap();
        assert_eq!(payload["recommend_source"], json!([{"ID":32},{"ID":14}]));
        assert_eq!(payload["userid"], "11");
        assert_eq!(payload["source_type"], 2);
        assert!(payload.get("token").is_none());
        for invalid in [
            vec![],
            vec!["a_hash".into()],
            vec!["0".into()],
            vec!["3".into(); 11],
            vec!["9007199254740992".into()],
        ] {
            assert_eq!(
                recommendation_body("11", &invalid),
                Err(ApiError::InvalidInput)
            );
        }
        let rows = recommendations(&json!({"data":{"song_list":[
            {"hash":"a","relate_goods":[{"info":{"image":"//example.kgimg.com/{size}/a.jpg"}}]},
            {"hash":"b","relate_goods":[{"info":{"image":"file:///local"}}]}
        ]}}))
        .unwrap();
        assert_eq!(rows.tracks[0].cover, "https://example.kgimg.com/400/a.jpg");
        assert!(rows.tracks[1].cover.is_empty());
        assert!(recommendations(&json!({"data":{}})).is_err());
    }

    #[test]
    fn album_cursor_is_the_last_album_only_while_the_feed_advances() {
        let data = json!({"data":{"album_list":[{"album_id":12,"album_name":"甲"},
            {"id":"34","author_id":125,"name":"乙"}],"has_next":1}});
        let page = release_page(&data, "").unwrap();
        assert_eq!(page.items.len(), 2);
        assert_eq!(page.items[1].title, "乙");
        assert_eq!(page.next_album_id, "34");
        assert!(release_page(&data, "34").unwrap().next_album_id.is_empty());
        let end = json!({"data":{"list":[{"id":2}],"has_more":false,"total":42}});
        assert!(release_page(&end, "").unwrap().next_album_id.is_empty());
        let missing = json!({"data":{"list":[{"author_id":12}]}});
        assert!(release_page(&missing, "").is_err());
        let full =
            json!({"data":{"list":(1..=30).map(|n|json!({"album_id":n})).collect::<Vec<_>>()}});
        assert_eq!(release_page(&full, "").unwrap().next_album_id, "30");
    }

    #[test]
    fn history_follows_the_returned_cursor_without_numbered_pages() {
        let start = history_body("11", "example", "").unwrap();
        assert!(start.get("bp").is_none());
        assert!(start.get("page").is_none());
        assert_eq!(start["source_classify"], "app");
        let fixture = json!({"data":{"data":{"list":[{"hash":"a"}],"next_bp":"opaque+/="}}});
        let first = history_page(&fixture, "").unwrap();
        assert_eq!(first.next_cursor, "opaque+/=");
        let next = history_body("11", "example", &first.next_cursor).unwrap();
        assert_eq!(next["bp"], "opaque+/=");
        assert!(history_page(&fixture, &first.next_cursor)
            .unwrap()
            .next_cursor
            .is_empty());
        assert!(history_page(&json!({"list":[],"bp":"later"}), "")
            .unwrap()
            .next_cursor
            .is_empty());
        assert!(history_body("11", "example", "bad\nvalue").is_err());
        assert!(history_page(&json!({"data":{"list":{}}}), "").is_err());
    }

    #[test]
    fn history_metadata_keeps_repeats_and_cannot_replace_existing_recordings() {
        let fixture = json!({"data":{"list":[
            {"mxid":4,"fileid":1,"song":{"name":"原名"}},
            {"mxid":4,"fileid":2}, {"mxid":5,"hash":"old"}
        ]}});
        let mut page = history_page(&fixture, "").unwrap();
        let details = json!({"data":[
            {"base":{"album_audio_id":5,"hash":"different","name":"其他录音"}},
            {"base":{"album_audio_id":4,"hash":"ABC","name":"新名"},
            "authors":[{"base":{"author_name":"歌手"}}],"album_info":{"album_id":35}}
        ]});
        merge_history(&mut page.tracks, &details).unwrap();
        assert_eq!(page.tracks.len(), 3);
        assert_eq!(page.tracks[0].title, "原名");
        assert_eq!(page.tracks[1].title, "新名");
        assert_eq!(page.tracks[1].file_id, "2");
        assert_eq!(page.tracks[0].artist, "歌手");
        assert_eq!(page.tracks[0].hash, "abc");
        assert_eq!(page.tracks[0].album_id, "35");
        assert_eq!(page.tracks[2].hash, "old");
        assert!(page.tracks[2].title.is_empty());
    }

    #[test]
    fn personal_feeds_require_an_account_and_never_upload_history() {
        for path in [DAILY_HISTORY, FOR_YOU, RELEASES, HISTORY] {
            assert!(Account::uses_session(path));
            assert!(!is_write(path));
        }
        assert!(!is_personal("/playhistory/upload"));
        let guest = BkClient::new("test".into());
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                assert!(matches!(guest.daily_history().await, Err(ApiError::Denied)));
                let issue = DailyIssue {
                    date: "20260102".into(),
                    history_name: "fixture".into(),
                };
                assert!(matches!(
                    guest.daily_issue(issue).await,
                    Err(ApiError::Denied)
                ));
                assert!(matches!(
                    guest.for_you(vec!["12".into()]).await,
                    Err(ApiError::Denied)
                ));
                assert!(matches!(
                    guest.followed_releases(String::new()).await,
                    Err(ApiError::Denied)
                ));
                assert!(matches!(
                    guest.recent_plays(String::new()).await,
                    Err(ApiError::Denied)
                ));
            });
    }
}
