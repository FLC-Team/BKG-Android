//! Public rank history and metadata. Private library methods must keep their own account scope.
use crate::{
    api::{numeric_id, page_start, validate_hash, write_id},
    model::Result,
    normalize::{
        artwork, cloud_playback, entries, page_rows, text, total, track, track_page,
        RecordingDetail,
    },
    ApiError, BkClient, CloudPage, CloudTrack, CollectionInfo, Playback, Track, TrackPage,
};
use serde_json::{json, Value};
use std::collections::HashSet;

pub(crate) const RANK_TRACKS: &str = "/openapi/kmr/v2/rank/audio";

fn positive(id: &str) -> Result<u64> {
    numeric_id(id)
        .ok()
        .filter(|n| *n > 0)
        .ok_or(ApiError::InvalidInput)
}

impl BkClient {
    /// Fetch public metadata for a legacy recording without a catalogue ID.
    pub(crate) async fn hash_detail(&self, hash: &str) -> Result<RecordingDetail> {
        validate_hash(hash)?;
        let hash = hash.to_ascii_lowercase();
        let data = self
            .call(
                "/v1/audio/audio",
                Some("kmr.service.kugou.com"),
                json!({}),
                Some(json!({
                    "data":[{"hash":hash,"audio_id":0}]
                })),
            )
            .await?;
        audio_detail(&data, &hash)
    }

    /// The same chart source handles current and historical pages. Only rank_cid differs.
    pub(crate) async fn load_rank(
        &self,
        id: &str,
        period: u64,
        page: i32,
        size: i32,
    ) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        let id = positive(id)?;
        let fields = json!({
            "show_portrait_mv":1, "show_type_total":1, "filter_original_remarks":1, "area_code":1,
            "pagesize":size, "rank_cid":period, "type":1, "page":page, "rank_id":id
        });
        let data = self
            .call(RANK_TRACKS, None, json!({}), Some(fields))
            .await?;
        crate::normalize::rank_page(&data, id, period, start, size)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Flatten yearly volume groups but retain the server period ID.
    pub async fn rank_periods(&self, id: String) -> Result<Vec<CollectionInfo>> {
        let id = positive(&id)?;
        let json = self
            .call(
                "/ocean/v6/rank/vol",
                None,
                json!({
                    "rank_cid":0,"rankid":id,"ranktype":1,"type":0,"plat":2
                }),
                None,
            )
            .await?;
        periods(&json)
    }

    /// Fetch a chosen historical period. The current chart is served by rank().
    pub async fn rank_period(
        &self,
        id: String,
        period_id: String,
        page: i32,
        size: i32,
    ) -> Result<TrackPage> {
        self.load_rank(&id, positive(&period_id)?, page, size).await
    }

    /// Complete a legacy hash-only record through the HTTPS gateway, retaining its original identity.
    pub async fn audio(&self, hash: String) -> Result<Track> {
        Ok(self.hash_detail(&hash).await?.track)
    }

    /// Listening rank is not paginated. The period is either last week or all time.
    pub async fn listening_rank(&self, all_time: bool) -> Result<TrackPage> {
        let uid = &self.require_account()?.profile.user_id;
        let data=self.call("/v2/get_list",None,json!({"plat":0}),Some(json!({
            "t_userid":uid,"userid":uid,"list_type":u8::from(all_time),"area_code":1,"cover":2
        }))).await?;
        track_page(&data, 0, i32::MAX, false)
    }

    /// Never treat the listener account ID in a follow record as an artist ID.
    pub async fn followed_artists(&self) -> Result<Vec<CollectionInfo>> {
        let uid = &self.require_account()?.profile.user_id;
        let data = self
            .call(
                "/v4/follow_list",
                Some("relationuser.kugou.com"),
                json!({"plat":1}),
                Some(json!({
                    "merge":2,"need_iden_type":1,"ext_params":"k_pic,jumptype,singerid,score",
                    "userid":uid,"type":0,"id_type":0
                })),
            )
            .await?;
        artists(&data)
    }

    /// Return metadata only. The stable file ID and original cloud name are independent.
    pub async fn cloud(&self, page: i32, size: i32) -> Result<CloudPage> {
        let uid = &self.require_account()?.profile.user_id;
        let start = page_start(page, size)?;
        let data = self
            .call(
                "/v1/get_list",
                None,
                json!({}),
                Some(json!({
                    "page":page,"pagesize":size,"getkmr":1
                })),
            )
            .await?;
        cloud_page(&data, uid, start, size)
    }

    /// Only request a source for the original cloud account. No ordinary quality or public fallback.
    pub async fn resolve_cloud(&self, item: CloudTrack) -> Result<Playback> {
        let uid = &self.require_account()?.profile.user_id;
        if &item.owner_id != uid || item.track.unavailable {
            return Err(ApiError::Denied);
        }
        validate_hash(&item.track.hash)?;
        if item.original_name.is_empty()
            || item.original_name.len() > 2048
            || item.original_name.contains(['\r', '\n', '\0'])
        {
            return Err(ApiError::InvalidInput);
        }
        let salt = option_env!("BK_CLOUD_SALT")
            .filter(|s| !s.is_empty())
            .ok_or(ApiError::Unconfigured)?;
        let hash = item.track.hash.to_ascii_lowercase();
        let key = format!(
            "{:x}",
            md5::compute(format!("musicclound{hash}20026{salt}"))
        );
        let data=self.call("/bsstrackercdngz/v2/query_musicclound_url",None,json!({
            "hash":hash,"ssa_flag":"is_fromtrack","version":"20102","ssl":0,
            "album_audio_id":numeric_id(&item.track.album_audio_id)?,"pid":20026,
            "audio_id":numeric_id(&item.audio_id)?,"kv_id":2,"key":key,"bucket":"musicclound",
            "name":item.original_name,"with_res_tag":0
        }),None).await?;
        cloud_playback(&data)
    }
}

fn periods(data: &Value) -> Result<Vec<CollectionInfo>> {
    let groups = entries(data, &["vol_list", "vols", "info", "list", "items"])?;
    let mut seen = HashSet::new();
    let mut result = vec![];
    for group in groups {
        let items = group["vols"]
            .as_array()
            .map_or(std::slice::from_ref(group), Vec::as_slice);
        for item in items {
            let id = text(item, &["rank_cid", "cid", "volid", "id"]);
            if positive(&id).is_err() || !seen.insert(id.clone()) {
                continue;
            }
            let mut title = text(
                item,
                &[
                    "name",
                    "rank_name",
                    "rankname",
                    "vol_name",
                    "voltitle",
                    "voltime",
                    "volname",
                    "date",
                    "update_date",
                ],
            );
            if title.is_empty() {
                title = format!("第 {id} 期");
            }
            result.push(CollectionInfo {
                id,
                title,
                cover: String::new(),
                ..Default::default()
            });
        }
    }
    Ok(result)
}

fn audio_detail(data: &Value, hash: &str) -> Result<RecordingDetail> {
    let records = entries(data, &["info", "list", "songs"])?;
    for item in records {
        let detail = track(item)?;
        if detail.hash.eq_ignore_ascii_case(hash) {
            // Preserve the first matching track for playback, but never classify an
            // ambiguous response to a single-hash query.
            let language =
                if records.len() == 1 && crate::normalize::catalogue_ids(item, 0, 0).is_ok() {
                    &item["language"]
                } else {
                    &Value::Null
                };
            return Ok(RecordingDetail::new(detail, language));
        }
    }
    Err(ApiError::InvalidResponse)
}

/// Follow rows include ordinary listeners. Count all raw rows before filtering or deduplicating
/// and never use a visibly partial list to confirm that an artist is absent.
fn artists(data: &Value) -> Result<Vec<CollectionInfo>> {
    let rows = entries(
        data,
        &[
            "follow_list",
            "author_list",
            "list",
            "info",
            "items",
            "authors",
        ],
    )?;
    for layer in [data, &data["data"], &data["data"]["data"], &data["result"]] {
        for key in ["total", "count", "total_count"] {
            if !layer[key].is_null()
                && crate::normalize::number(&layer[key]) != Some(rows.len() as i64)
            {
                return Err(ApiError::InvalidResponse);
            }
        }
        for key in ["has_more", "hasMore", "more"] {
            if !layer[key].is_null()
                && layer[key] != false
                && crate::normalize::number(&layer[key]) != Some(0)
            {
                return Err(ApiError::InvalidResponse);
            }
        }
    }
    let mut result = vec![];
    let mut seen = HashSet::new();
    for row in rows {
        let extra = &row["ext_params"];
        let parsed = extra
            .as_str()
            .filter(|s| !s.trim().is_empty())
            .map(serde_json::from_str::<Value>)
            .transpose()
            .map_err(|_| ApiError::InvalidResponse)?;
        let extra = parsed.as_ref().unwrap_or(extra);
        let mut id = String::new();
        for field in ["singerid", "singer_id", "author_id", "SingerId", "AuthorId"] {
            for source in [row, extra] {
                if source[field].is_null()
                    || source[field] == ""
                    || source[field] == "0"
                    || source[field] == 0
                {
                    continue;
                }
                let actual = text(source, &[field]);
                if write_id(&actual).is_err() || (!id.is_empty() && id != actual) {
                    return Err(ApiError::InvalidResponse);
                }
                id = actual;
            }
        }
        if id.is_empty() {
            // Ordinary user records do not have a singer ID. An unrecognizable row is ambiguous.
            if !row.is_object()
                || text(row, &["userid", "user_id", "uid", "id", "nickname", "name"]).is_empty()
            {
                return Err(ApiError::InvalidResponse);
            }
            continue;
        }
        if !seen.insert(id.clone()) {
            continue;
        }
        let title = text(
            row,
            &[
                "singername",
                "singer_name",
                "author_name",
                "name",
                "nickname",
            ],
        );
        let mut cover = artwork(&text(
            row,
            &["avatar", "sizable_avatar", "k_pic", "imgurl", "pic"],
        ));
        if cover.is_empty() {
            cover = artwork(&text(extra, &["k_pic"]));
        }
        result.push(CollectionInfo {
            id,
            title,
            cover,
            ..Default::default()
        });
    }
    Ok(result)
}

/// The authenticated caller supplies the owner when the service omits it. Check every
/// explicit owner before assigning that identity. Artist and uploader IDs are unrelated.
fn check_cloud_owner(layer: &Value, uid: &str) -> Result<()> {
    for key in ["sourceUserId", "owner_id"] {
        match &layer[key] {
            Value::Null => (),
            Value::String(id) if id.trim().is_empty() || id.trim() == uid => (),
            Value::Number(id) if id.is_u64() && id.to_string() == uid => (),
            Value::String(_) | Value::Number(_) => return Err(ApiError::Denied),
            _ => return Err(ApiError::InvalidResponse),
        }
    }
    Ok(())
}

fn cloud_page(data: &Value, uid: &str, start: i32, size: i32) -> Result<CloudPage> {
    let page = page_rows(
        data,
        &[
            "list",
            "lists",
            "files",
            "file_list",
            "filelist",
            "info",
            "items",
            "songs",
        ],
    )?;
    for layer in page.layers {
        check_cloud_owner(layer, uid)?;
    }
    let items = page
        .rows
        .iter()
        .map(|item| {
            for layer in [item, &item["song"], &item["info"]] {
                check_cloud_owner(layer, uid)?;
            }
            Ok(CloudTrack {
                track: track(item)?,
                owner_id: uid.to_owned(),
                audio_id: text(item, &["audio_id", "AudioID", "Audioid", "base.audio_id"]),
                original_name: text(
                    item,
                    &["originalName", "filename", "FileName", "file_name", "name"],
                ),
            })
        })
        .collect::<Result<_>>()?;
    let (total, estimated) = total(&page.layers, start, size, page.rows.len())?;
    Ok(CloudPage {
        items,
        total,
        estimated,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rank_volume_uses_period_id_not_year_or_ordinal() {
        let payload = json!({"data":{"info":[{"year":2026,"vols":[
            {"volid":"15","vol":3,"voltitle":"November 3"},
            {"rank_cid":16,"volid":"17","name":"第二期"},
            {"volid":"15"},{"year":2024}
        ]}]}});
        let items = periods(&payload).unwrap();
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].id, "15");
        assert_eq!(items[0].title, "November 3");
        assert_eq!(items[1].id, "16");
        assert!(periods(&json!({"data":{"vol_list":[]}}))
            .unwrap()
            .is_empty());
    }

    #[test]
    fn mixed_library_records_keep_audio_entry_and_album_ids_separate() {
        let data = json!({"data":{"list":[{"mxid":81,"fileid":9,"song":{
            "FileName":"示例 - 测试.mp3","FileHash":"ABC","AlbumID":17,"Duration":1,"privilege":10
        }}]}});
        let page = track_page(&data, 0, 30, false).unwrap();
        let song = &page.tracks[0];
        assert_eq!(song.hash, "abc");
        assert_eq!(song.album_audio_id, "81");
        assert_eq!(song.album_id, "17");
        assert_eq!(song.file_id, "9");
        assert_eq!(song.duration_ms, 1000);
        assert_eq!(song.privilege, 10);
        let details = json!({"data":[{"album_audio_id":"9","hash":"ABC"}]});
        assert_eq!(
            audio_detail(&details, "abc").unwrap().track.album_audio_id,
            "9"
        );
        assert!(matches!(
            audio_detail(&details, "def"),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn hash_metadata_requires_one_consistent_instrumental_recording() {
        let row = json!({"hash":"ABC","language":"纯音乐","album_id":7});
        let data = json!({"data":[row]});
        let matched = audio_detail(&data, "abc").unwrap();
        assert!(matched.confirms_instrumental("abc", 7));
        assert!(!matched.confirms_instrumental("abc", 8));
        assert!(!matched.confirms_instrumental("def", 0));
        assert!(audio_detail(&data, "def").is_err());
        let mut conflict = row.clone();
        conflict["album"] = json!({"album_id":8});
        for invalid in [json!({"data":[row,row]}), json!({"data":[conflict]})] {
            assert!(!audio_detail(&invalid, "abc").unwrap().instrumental);
        }
    }

    #[test]
    fn audio_metadata_does_not_substitute_a_recording_id_for_a_catalogue_id() {
        let raw =
            json!({"data":[{"hash":"abc","audio_name":"录音","audio_id":32,"timelength":152300}]});
        let detail = audio_detail(&raw, "abc").unwrap().track;
        assert_eq!(detail.title, "录音");
        assert_eq!(detail.duration_ms, 152300);
        assert!(detail.album_audio_id.is_empty());
        let nested = json!({"data":[{"hash":"abc","audio_id":32,"album":{"album_id":1,"album_audio_id":27}}]});
        let detail = audio_detail(&nested, "abc").unwrap().track;
        assert_eq!(detail.album_audio_id, "27");
        assert_eq!(detail.album_id, "1");
        assert!(matches!(
            audio_detail(&json!({"data":[{"album_audio_id":27}]}), "abc"),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn followed_listener_id_is_never_used_as_singer_id() {
        let input = json!({"data":{"follow_list":[
            {"userid":7,"name":"听众"},
            {"userid":8,"name":"乐团","ext_params":"{\"singerid\":42,\"k_pic\":\"//singerimg.kugou.com/{size}/fixture.jpg\"}"},
            {"userid":9,"name":"同一歌手","ext_params":{"singerid":42}}
        ]}});
        let result = artists(&input).unwrap();
        assert_eq!(result.len(), 1);
        assert_eq!(result[0].id, "42");
        assert_eq!(
            result[0].cover,
            "https://singerimg.kugou.com/400/fixture.jpg"
        );
    }

    #[test]
    fn a_partial_or_ambiguous_follow_list_cannot_confirm_an_unfollow() {
        for data in [
            json!({"data":{"list":[{"userid":7}],"total":2}}),
            json!({"count":"1","data":{"follow_list":[]}}),
            json!({"data":{"list":[],"has_more":true}}),
            json!({"data":{"list":[],"hasMore":"1"}}),
            json!({"data":{"list":[null]}}),
            json!({"data":{"list":[{"userid":7,"ext_params":"{broken"}]}}),
            json!({"data":{"list":[{"userid":7,"singerid":"0007"}]}}),
            json!({"data":{"list":[{"singerid":7,"ext_params":{"singerid":8}}]}}),
        ] {
            assert!(matches!(artists(&data), Err(ApiError::InvalidResponse)));
        }
        let data = json!({"data":{"total":"3","has_more":false,"list":[
            {"userid":7,"id":70,"singerid":0},
            {"userid":8,"singerid":0,"ext_params":{"singerid":42}},
            {"userid":9,"author_id":42}
        ]}});
        let rows = artists(&data).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].id, "42");
        assert!(artists(&json!({"data":{"total":0,"list":[]}}))
            .unwrap()
            .is_empty());
    }

    #[test]
    fn cloud_page_distinguishes_a_missing_total_from_an_explicit_zero() {
        let mut data = json!({"data":{"files":[]}});
        let inferred = cloud_page(&data, "12", 0, 30).unwrap();
        assert_eq!((inferred.total, inferred.estimated), (0, true));
        data["total"] = json!(0);
        let exact = cloud_page(&data, "12", 0, 30).unwrap();
        assert_eq!((exact.total, exact.estimated), (0, false));
    }

    #[test]
    fn cloud_page_rejects_hidden_owner_conflicts_before_tagging_any_item() {
        for response in [
            json!({"data":{"files":[{"hash":"a","sourceUserId":"12","owner_id":13}]}}),
            json!({"data":{"owner_id":"13","files":[{"hash":"a"}]}}),
            json!({"sourceUserId":13,"data":{"files":[]}}),
            json!({"data":{"owner_id":13,"data":{"owner_id":12,"files":[{"hash":"a"}]}}}),
            json!({"result":{"owner_id":13,"files":[{"hash":"a","sourceUserId":12}]}}),
            json!({"files":[{"hash":"a"},{"sourceUserId":12,"song":{"owner_id":13,"hash":"b"}}]}),
            json!({"files":[{"owner_id":12,"hash":"a","info":{"sourceUserId":"13"}}]}),
        ] {
            assert!(matches!(
                cloud_page(&response, "12", 0, 30),
                Err(ApiError::Denied)
            ));
        }
        let invalid = json!({"files":[{"hash":"a","sourceUserId":"12","owner_id":[]}]});
        assert!(matches!(
            cloud_page(&invalid, "12", 0, 30),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn cloud_owner_checks_allow_missing_fields_and_ignore_sibling_or_artist_ids() {
        let response = json!({
            "data":{"owner_id":"12","files":[
                {"hash":"a","userid":13,"author_id":22},
                {"sourceUserId":null,"owner_id":"","info":{"hash":"b","owner_id":12}},
                {"sourceUserId":"12","owner_id":12,"song":{"hash":"c","sourceUserId":12}}
            ]},
            "result":{"owner_id":"13","files":[{"hash":"d"}]}
        });
        let page = cloud_page(&response, "12", 0, 30).unwrap();
        assert_eq!(page.items.len(), 3);
        assert!(page.items.iter().all(|item| item.owner_id == "12"));
    }

    #[test]
    fn cloud_ownership_and_source_fields_do_not_cross_accounts() {
        let data = json!({"data":{"files":[{"hash":"abc","fileid":123,"audio_id":77,"album_audio_id":11,
            "filename":"乐团 - 现场.flac","sourceUserId":"12"}]}});
        assert!(matches!(
            cloud_page(&data, "13", 0, 30),
            Err(ApiError::Denied)
        ));
        let item = cloud_page(&data, "12", 0, 30).unwrap().items.pop().unwrap();
        assert_eq!(item.owner_id, "12");
        assert_eq!(item.track.file_id, "123");
        assert_eq!(item.audio_id, "77");
        assert_eq!(item.original_name, "乐团 - 现场.flac");
        assert_eq!(item.track.title, "现场");
        let guest = BkClient::new("fixture-installation".into());
        let bytes = json!({"version":1,"userid":13,"token":"placeholder","mid":guest.mid})
            .to_string()
            .into_bytes();
        let account = guest.with_session(bytes).unwrap();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            assert!(matches!(
                account.resolve_cloud(item).await,
                Err(ApiError::Denied)
            ));
            assert!(matches!(guest.cloud(1, 30).await, Err(ApiError::Denied)));
            assert!(matches!(
                guest.followed_artists().await,
                Err(ApiError::Denied)
            ));
            assert!(matches!(
                guest.listening_rank(false).await,
                Err(ApiError::Denied)
            ));
        });
    }

    #[test]
    fn cloud_list_uses_the_total_from_its_selected_wrapper() {
        let data = json!({
            "data":{"count":1,"data":{"files":[{"hash":"sample"}],"total_count":"55"}}
        });
        let page = cloud_page(&data, "11", 0, 30).unwrap();
        assert_eq!(
            (page.total, page.estimated, page.items.len()),
            (55, false, 1)
        );
    }

    #[test]
    fn cloud_playback_respects_both_layers_of_permissions() {
        let mut response =
            json!({"status":1,"data":{"play_url":["https://example.kugou.com/fixture"]}});
        let full = cloud_playback(&response).unwrap();
        assert_eq!(full.access, "full");
        response["data"]["is_preview"] = json!(1);
        assert!(cloud_playback(&response).unwrap().url.is_empty());
        response["data"]["is_preview"] = json!(0);
        response["priv_status"] = json!(0);
        assert!(matches!(cloud_playback(&response), Err(ApiError::Denied)));
        response["priv_status"] = json!(1);
        response["data"]["priv_status"] = json!(0);
        assert!(matches!(cloud_playback(&response), Err(ApiError::Denied)));
    }

    #[test]
    fn only_cloud_accepts_the_nested_source_and_uses_its_confirmed_quality() {
        let mut response = json!({
            "status":1, "bitrate":128000,
            "data":{"play_url":"https://example.kugou.com/fixture","bitRate":"320000"}
        });
        assert!(matches!(
            crate::normalize::playback(&response),
            Err(ApiError::InvalidResponse)
        ));
        let grant = cloud_playback(&response).unwrap();
        assert_eq!(grant.quality, "320");
        assert_eq!(grant.access, "full");
        response["data"]["free_part"] = json!({"end":30});
        let clip = cloud_playback(&response).unwrap();
        assert_eq!(clip.access, "preview");
        assert!(clip.url.is_empty());
        response["priv_status"] = json!(0);
        assert!(matches!(cloud_playback(&response), Err(ApiError::Denied)));
    }

    #[test]
    fn incomplete_cloud_source_does_not_fall_through_to_another_field() {
        let other = "https://example.kugou.com/fixture";
        for sample in [
            json!({"status":1, "url":[], "play_url":other}),
            json!({"status":1, "play_url":"", "data":{"url":other}}),
            json!({"status":1, "data":{"url":false, "play_url":other}}),
            json!({"status":1, "data":{"play_url":[null, "invalid"]}}),
        ] {
            assert!(matches!(
                cloud_playback(&sample),
                Err(ApiError::InvalidResponse)
            ));
        }
    }

    #[test]
    fn cloud_does_not_replace_a_rejected_or_limited_primary_with_a_nested_alternative() {
        let mut response = json!({
            "status":1,"play_url":"file:///fixture",
            "data":{"url":["https://example.kugou.com/fixture"],"extname":"flac"}
        });
        assert!(matches!(cloud_playback(&response), Err(ApiError::Denied)));
        response["play_url"] = json!("https://example.kugou.com/primary");
        response["bitrate"] = json!(128000);
        assert_eq!(cloud_playback(&response).unwrap().quality, "128");
        response["isTrial"] = json!(true);
        let clip = cloud_playback(&response).unwrap();
        assert_eq!(clip.access, "preview");
        assert!(clip.url.is_empty());
    }
}
