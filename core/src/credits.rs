//! Preserve singer identities separately from display text, matching the desktop artist links.
use crate::{api::write_id, normalize::text, ArtistCredit};
use serde_json::Value;
use std::collections::{HashMap, HashSet};

const ARRAYS: &[&str] = &[
    "singerinfo",
    "SingerInfo",
    "singers",
    "Singers",
    "authors",
    "Authors",
    "singer_info",
    "author",
];
const NAMES: &[&str] = &[
    "singername",
    "SingerName",
    "singer_name",
    "singerName",
    "author_name",
    "AuthorName",
    "authorName",
];
const IDS: &[&str] = &[
    "singer_id",
    "singerid",
    "SingerId",
    "SingerID",
    "singerId",
    "author_id",
    "authorid",
    "AuthorId",
    "AuthorID",
    "authorId",
];

fn name(value: &Value) -> Option<&str> {
    value
        .as_str()
        .map(str::trim)
        .filter(|s| !matches!(*s, "" | "-" | "未知歌手"))
}

/// Top-level IDs identify recordings. Only a structured artist may use the generic id field,
/// and an object containing listener identity fields must supply a distinct, typed artist ID.
fn artist_id(value: &Value, structured: bool) -> String {
    let roots = [value, &value["base"]];
    let generic = structured
        && !roots.iter().any(|row| {
            ["userid", "user_id", "uid", "UserId", "UserID"]
                .iter()
                .any(|key| !row[key].is_null())
        });
    for keys in [
        IDS,
        if generic {
            &["id", "ID", "Id"][..]
        } else {
            &[]
        },
    ] {
        for row in roots {
            for key in keys {
                if row.get(key).is_some() {
                    let id = text(row, &[key]);
                    if write_id(&id).is_ok() {
                        return id;
                    }
                }
            }
        }
    }
    String::new()
}

#[derive(Default)]
struct Credits {
    rows: Vec<ArtistCredit>,
    ids: HashSet<String>,
    first: HashMap<String, usize>,
}

impl Credits {
    /// Merge aliases of one ID, but preserve two different people who share the same name.
    fn append(&mut self, name: &str, id: String) {
        if !id.is_empty() && !self.ids.insert(id.clone()) {
            return;
        }
        if let Some(&index) = self.first.get(name) {
            if id.is_empty() {
                return;
            }
            if self.rows[index].id.is_empty() {
                self.rows[index].id = id;
                return;
            }
        } else {
            self.first.insert(name.to_owned(), self.rows.len());
        }
        self.rows.push(ArtistCredit {
            name: name.to_owned(),
            id,
        });
    }
}

/// A bare slash, comma or ampersand can be part of a band name. Split only a Chinese list
/// comma or a spaced slash, and never split names supplied as separate structured entries.
fn split_joined(raw: &str) -> Vec<&str> {
    let mut start = 0;
    let mut names = Vec::new();
    for (i, c) in raw.char_indices() {
        let end = i + c.len_utf8();
        if c == '、'
            || matches!(c, '/' | '／')
                && raw[..i].ends_with(char::is_whitespace)
                && raw[end..].starts_with(char::is_whitespace)
        {
            names.push(raw[start..i].trim());
            start = end;
        }
    }
    names.push(raw[start..].trim());
    names.retain(|s| !matches!(*s, "" | "-" | "未知歌手"));
    names
}

/// Share the same separator rules between artist inference and title extraction.
pub(crate) fn split_label(filename: &str) -> Option<(&str, &str)> {
    for (i, c) in filename.match_indices(['-', '—', '–']) {
        let after = &filename[i + c.len()..];
        if filename[..i].ends_with(char::is_whitespace)
            && after.starts_with(char::is_whitespace)
            && !after.trim().is_empty()
        {
            return Some((filename[..i].trim(), after.trim()));
        }
    }
    None
}

/// Accept a different collaboration separator only for title cleanup. Never
/// split a band's display credit or assign its ID to individual people.
pub(crate) fn matches_prefix(prefix: &str, display: &str, credits: &[ArtistCredit]) -> bool {
    let prefix = prefix.to_lowercase();
    let known = std::iter::once(display)
        .chain(credits.iter().map(|c| c.name.as_str()))
        .map(str::to_lowercase)
        .collect::<Vec<_>>();
    if known.contains(&prefix) {
        return true;
    }
    fn artists(s: &str) -> Vec<&str> {
        s.split(['、', '&', '＆', ',', '，', ';', '；', '/', '／'])
            .flat_map(|part| part.split(" and "))
            .flat_map(|part| part.split(" feat. "))
            .flat_map(|part| part.split(" feat "))
            .flat_map(|part| part.split(" ft. "))
            .flat_map(|part| part.split(" ft "))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect()
    }
    let parts = artists(&prefix);
    if parts.len() < 2 {
        return false;
    }
    let names: HashSet<_> = known.iter().flat_map(|s| artists(s)).collect();
    parts.into_iter().all(|part| names.contains(part))
}

/// Only one unambiguous exact name can inherit an unused song-level singer ID.
/// Return whether the credits came solely from a filename, so they cannot
/// justify removing part of a separate, explicitly supplied title.
pub(crate) fn artist_credits(value: &Value) -> (Vec<ArtistCredit>, bool) {
    let mut credits = Credits::default();
    let roots = [value, &value["base"]];
    for field in ARRAYS {
        if let Some(rows) = roots.iter().find_map(|row| row[field].as_array()) {
            for singer in rows {
                if let Some(label) = name(singer) {
                    credits.append(label, String::new());
                } else if singer.is_object() {
                    let label = [singer, &singer["base"]].into_iter().find_map(|row| {
                        ["name", "Name"]
                            .into_iter()
                            .chain(NAMES.iter().copied())
                            .find_map(|key| name(&row[key]))
                    });
                    if let Some(label) = label {
                        credits.append(label, artist_id(singer, true));
                    }
                }
            }
        }
    }
    let mut inferred = false;
    let joined = roots
        .into_iter()
        .find_map(|row| {
            NAMES
                .iter()
                .copied()
                .chain(["author", "artist"])
                .chain(ARRAYS.iter().copied())
                .find_map(|key| name(&row[key]))
        })
        .or_else(|| {
            if !credits.rows.is_empty() {
                return None;
            }
            let (prefix, _) = ["FileName", "filename", "name"]
                .into_iter()
                .find_map(|key| name(&value[key]).and_then(split_label))?;
            inferred = true;
            Some(prefix)
        });
    if let Some(joined) = joined {
        let labels = split_joined(joined);
        let id = if labels.len() == 1 {
            artist_id(value, false)
        } else {
            String::new()
        };
        if credits.rows.is_empty() {
            for label in labels {
                credits.append(label, id.clone());
            }
        } else if let [label] = labels.as_slice() {
            if let Some(&index) = credits.first.get(*label) {
                if credits.rows[index].id.is_empty() && !credits.ids.contains(&id) {
                    credits.rows[index].id = id;
                }
            }
        }
    }
    (credits.rows, inferred)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::normalize::track;
    use serde_json::json;

    fn pairs(value: Value) -> Vec<(String, String)> {
        artist_credits(&value)
            .0
            .into_iter()
            .map(|item| (item.name, item.id))
            .collect()
    }

    #[test]
    fn authors_keep_music_identity_without_using_listener_or_recording_ids() {
        let values = pairs(json!({"id":999, "SingerName":"甲、乙、丙", "SingerId":111,
            "singerinfo":[], "singers":[{"singer_name":"甲","singer_id":11},null,{}],
            "authors":[{"base":{"author_name":"乙","author_id":"22"}},{"AuthorName":"丙","AuthorId":33}]}));
        assert_eq!(
            values,
            [
                ("甲".into(), "11".into()),
                ("乙".into(), "22".into()),
                ("丙".into(), "33".into())
            ]
        );
        let values = pairs(json!({"authors":[
            {"name":"甲","userid":45,"id":45},{"name":"乙","uid":51},
            {"name":"丙","userid":89,"singerid":24},{"name":"丁","id":0,"author_id":31}]}));
        assert_eq!(
            values,
            [
                ("甲".into(), "".into()),
                ("乙".into(), "".into()),
                ("丙".into(), "24".into()),
                ("丁".into(), "31".into())
            ]
        );
        for item in [
            json!({"id":21,"SingerName":"甲"}),
            json!({"name":"甲 - 曲名.mp3","id":88}),
            json!({"SingerName":"甲","userid":12}),
            json!({"singername":"甲","singerid":"00"}),
            json!({"singername":"甲","singerid":"-1"}),
            json!({"authors":[{"name":"甲","id":"abc"}]}),
        ] {
            assert_eq!(pairs(item), [("甲".into(), "".into())]);
        }
    }

    #[test]
    fn filename_aliases_can_supply_missing_credits_without_replacing_the_preferred_title() {
        let song = track(&json!({
            "hash":"abc", "FileName":"样例.ogg", "name":"甲 - 样例", "singerid":9
        }))
        .unwrap();
        assert_eq!(song.title, "样例");
        assert_eq!(song.artist, "甲");
        assert_eq!(song.artist_credits[0].id, "9");
    }

    #[test]
    fn distinct_homonyms_survive_and_aliases_can_upgrade_unlinked_names() {
        let items = pairs(
            json!({"singerinfo":["甲/乙",{"name":"甲、乙","id":2},{"name":"同名","id":3},{"name":"同名","id":4}],
            "authors":[{"author_name":"甲/乙","author_id":1},{"name":"别名","id":"2"},{"name":"同名"}]}),
        );
        assert_eq!(
            items,
            [
                ("甲/乙".into(), "1".into()),
                ("甲、乙".into(), "2".into()),
                ("同名".into(), "3".into()),
                ("同名".into(), "4".into())
            ]
        );
        let items = pairs(
            json!({"SingerInfo":[{"name":"甲","id":1},{"name":"乙"}],"SingerName":"乙","SingerId":1}),
        );
        assert!(items[1].1.is_empty());
        let items = pairs(
            json!({"SingerInfo":[{"name":"甲"},{"name":"乙"}],"SingerName":"乙","SingerId":2}),
        );
        assert_eq!(items[1].1, "2");
    }

    #[test]
    fn joined_credits_split_only_clear_separators_without_lending_the_song_id() {
        for label in ["甲、乙", "甲 / 乙", "甲 ／ 乙"] {
            assert_eq!(
                pairs(json!({"singername":label,"singerid":7})),
                [("甲".into(), "".into()), ("乙".into(), "".into())]
            );
        }
        for label in ["甲/乙", "甲／乙", "甲 & 乙", "甲, 乙", "Ａ and Ｂ"] {
            assert_eq!(
                pairs(json!({"singername":label,"singerid":7})),
                [(label.into(), "7".into())]
            );
        }
        for label in ["", "未知歌手", "-", "   "] {
            assert!(pairs(json!({"authors":[{"name":label,"id":7}]})).is_empty());
        }
    }

    #[test]
    fn vip_badges_only_use_explicit_song_flags_or_privilege_eight_and_ten() {
        for key in ["vip", "is_vip", "isVip", "IsVip"] {
            for flag in [json!(true), json!(1), json!("1")] {
                for mut data in [
                    json!({key:flag}),
                    json!({"base":{key:flag}}),
                    json!({"trans_param":{key:flag}}),
                ] {
                    data["album_audio_id"] = 11.into();
                    data["privilege"] = 5.into();
                    let item = track(&data).unwrap();
                    assert!(item.vip);
                    assert_eq!(item.privilege, 5);
                }
            }
        }
        for mut data in [
            json!({"privilege":8}),
            json!({"Privilege":"10"}),
            json!({"base":{"Privilege":"8"}}),
            json!({"trans_param":{"privilege":10}}),
            json!({"copyright":{"privilege":10}}),
        ] {
            data["album_audio_id"] = 11.into();
            assert!(track(&data).unwrap().vip);
        }
        for flag in [json!(false), json!(0), json!("true"), json!(2), json!(null)] {
            let data = json!({"album_audio_id":11,"vip":flag,"quality":"flac","account":{"vip":1},"privilege":4});
            assert!(!track(&data).unwrap().vip);
        }
    }
}
