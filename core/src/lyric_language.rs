//! Timed text and optional translation and reading metadata for the verified lyric version.
//! Never fetch a second document or pass the surrounding response to the application.

use base64::{
    engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
    Engine,
};
use serde_json::{json, Value};

const MAX_DOCUMENT: usize = 1024 * 1024;
const PREFIX: &str = "[language:";

/// Like the desktop's atob(), accept line folding and omitted padding. Never discard
/// arbitrary non-alphabet bytes or replace invalid UTF-8. The LRC itself keeps its BOM.
fn transport_bytes(value: &str) -> Option<Vec<u8>> {
    let space = |byte: u8| matches!(byte, b' ' | b'\t' | b'\n' | b'\r' | 0x0c);
    let compact;
    let bytes = if value.bytes().any(space) {
        compact = value.bytes().filter(|b| !space(*b)).collect::<Vec<_>>();
        compact.as_slice()
    } else {
        value.as_bytes()
    };
    let encoding = if bytes.ends_with(b"=") {
        STANDARD
    } else {
        STANDARD_NO_PAD
    };
    encoding.decode(bytes).ok()
}

/// Read the same KRC1 container as the desktop's decodeLyrics. Require a complete
/// zlib stream, including its checksum. Bound output even for untrusted local files.
fn unpack_krc(mut bytes: Vec<u8>, table: &[u8; 16]) -> Option<String> {
    if bytes.len() > MAX_DOCUMENT || !bytes.starts_with(b"krc1") {
        return None;
    }
    let body = &mut bytes[4..];
    for (i, byte) in body.iter_mut().enumerate() {
        *byte ^= table[i % table.len()];
    }
    let mut decoder = flate2::Decompress::new(true);
    let mut output = Vec::with_capacity(MAX_DOCUMENT + 1);
    let status = decoder
        .decompress_vec(body, &mut output, flate2::FlushDecompress::Finish)
        .ok()?;
    if status != flate2::Status::StreamEnd
        || decoder.total_in() != body.len() as u64
        || output.len() > MAX_DOCUMENT
        || output.contains(&0)
    {
        return None;
    }
    let text = String::from_utf8(output).ok()?;
    let timed = rows(&text)
        .filter_map(row_stamp)
        .any(|row| row.2 && row_timing(row) != Timing::None);
    timed.then_some(text)
}

/// File imports and online content share the configured desktop codec. Without
/// its format parameters, text remains available and the caller can use LRC.
#[uniffi::export]
pub fn read_krc_document(bytes: Vec<u8>) -> Option<String> {
    let table = STANDARD.decode(option_env!("BK_KRC_TABLE")?).ok()?;
    unpack_krc(bytes, &table.try_into().ok()?)
}

/// The desktop reader accepts an object, a JSON string or Base64 of the same JSON.
/// Treat malformed optional fields as absent, without changing the timed document.
fn language_object(language: &Value) -> Option<Value> {
    let text = language.as_str()?;
    if text.len() > MAX_DOCUMENT {
        return None;
    }
    let text = text.trim().trim_start_matches('\u{feff}').trim_start();
    if text.starts_with('{') {
        serde_json::from_str(text).ok()
    } else {
        let json = String::from_utf8(transport_bytes(text)?).ok()?;
        serde_json::from_str(json.trim_start_matches('\u{feff}')).ok()
    }
}

fn starts_time(value: &str) -> bool {
    let rest = value.trim_start_matches(|c: char| c.is_ascii_digit());
    rest.len() < value.len() && rest.starts_with([':', ','])
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub(crate) enum Timing {
    None,
    Line,
    Word,
    Krc,
}

fn digits(value: &str, limit: usize) -> Option<u64> {
    if value.len() > limit || !value.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    value.parse().ok()
}

/// LRC clocks, including inline stamps, are absolute. Fractions are decimal, not
/// a millisecond count. Match LyricTimeline.clockMs rather than guessing units.
fn clock(stamp: &str) -> Option<u64> {
    let (minutes, rest) = stamp.split_once(':')?;
    let (seconds, fraction) = match rest.split_once(['.', ':']) {
        Some((seconds, part)) => (seconds, digits(part, 3)? * 10u64.pow(3 - part.len() as u32)),
        None => (rest, 0),
    };
    let sec = digits(seconds, 2)?;
    if seconds.len() != 2 || sec >= 60 {
        return None;
    }
    Some(digits(minutes, 3)? * 60_000 + sec * 1000 + fraction)
}

fn rows(text: &str) -> impl Iterator<Item = &str> {
    text.strip_prefix('\u{feff}')
        .unwrap_or(text)
        .split(['\r', '\n'])
        .map(str::trim_start)
}

fn row_stamp(row: &str) -> Option<(u64, &str, bool)> {
    let (stamp, body) = row.strip_prefix('[')?.split_once(']')?;
    if let Some((start, duration)) = stamp.split_once(',') {
        digits(duration, 10)?;
        Some((digits(start, 10)?, body, true))
    } else {
        Some((clock(stamp)?, body, false))
    }
}

fn word_offset(stamp: &str) -> Option<u64> {
    let mut parts = stamp.split(',');
    let start = digits(parts.next()?, 10)?;
    digits(parts.next()?, 10)?;
    if let Some(flag) = parts.next() {
        if flag.is_empty() || !flag.bytes().all(|b| b.is_ascii_digit()) || parts.next().is_some() {
            return None;
        }
    }
    Some(start)
}

/// Only count visible words on a valid timed row. LRC may place its final stamp
/// after the text. Descending clocks lose word timing in the Android parser.
fn row_timing((start, mut body, krc): (u64, &str, bool)) -> Timing {
    if !krc {
        while let Some((_, rest, false)) = row_stamp(body) {
            body = rest;
        }
    }
    let mut parts = body.split('<');
    let mut visible = !parts.next().unwrap_or_default().trim().is_empty();
    let mut previous = if krc { 0 } else { start };
    let mut ordered = true;
    let mut timed = false;
    for part in parts {
        let Some((tag, text)) = part.split_once('>') else {
            continue;
        };
        let Some(at) = (if krc { word_offset(tag) } else { clock(tag) }) else {
            continue;
        };
        ordered &= at >= previous;
        previous = at;
        let word = !text.trim().is_empty();
        timed |= word || (!krc && visible);
        visible |= word;
    }
    if krc && timed && ordered {
        Timing::Krc
    } else if timed && ordered {
        Timing::Word
    } else if visible {
        Timing::Line
    } else {
        Timing::None
    }
}

/// Accept raw text only with actual row timing and text. A server notice or a
/// damaged transport string is never a new source of visible lyrics.
pub(crate) fn document(value: &str, plain_only: bool, allow_krc: bool) -> Option<(String, Timing)> {
    let plain = value
        .trim_start_matches('\u{feff}')
        .trim_start()
        .starts_with('[');
    let text = if plain {
        if value.len() > MAX_DOCUMENT {
            return None;
        }
        value.to_owned()
    } else if plain_only {
        return None;
    } else {
        let bytes = transport_bytes(value)?;
        if allow_krc && bytes.starts_with(b"krc1") {
            read_krc_document(bytes)?
        } else {
            String::from_utf8(bytes).ok()?
        }
    };
    if text.len() > MAX_DOCUMENT
        || text.contains('\0')
        || text
            .trim_start_matches('\u{feff}')
            .trim_start()
            .starts_with("krc1")
    {
        return None;
    }
    let timing = rows(&text)
        .filter_map(row_stamp)
        .map(row_timing)
        .max()
        .unwrap_or(Timing::None);
    (!plain || timing != Timing::None).then_some((text, timing))
}

/// Do not promote a stray timestamp or embedded line break to a visible caption.
/// Only serialized Base64 can enter the tag, even for ordinary text containing brackets.
fn caption(value: &Value) -> Option<&str> {
    let text = value.as_str()?;
    if text.trim().is_empty()
        || text
            .chars()
            .any(|c| c.is_control() || matches!(c, '\u{2028}' | '\u{2029}'))
        || text.split(['[', '<']).skip(1).any(starts_time)
    {
        return None;
    }
    Some(text)
}

/// Match the desktop's first item of each numeric type. Keep empty rows in place:
/// a repeated time tag refers to the same source row and blank annotations must not
/// shift a later translation onto an earlier line.
fn annotation(items: &[Value], kind: u64, count: usize) -> Option<Value> {
    let item = items
        .iter()
        .find(|item| item["type"].as_u64() == Some(kind))?;
    let rows = item["lyricContent"].as_array()?;
    let mut content = Vec::with_capacity(rows.len().min(count));
    for row in rows.iter().take(count) {
        let parts = row.as_array().map(Vec::as_slice).unwrap_or_default();
        let words: Vec<_> = if kind == 1 {
            // Only the first element is the translation. Later columns are not text.
            parts.first().and_then(caption).into_iter().collect()
        } else {
            parts.iter().filter_map(caption).collect()
        };
        content.push(words);
    }
    if content.iter().all(Vec::is_empty) {
        return None;
    }
    Some(json!({"type":kind,"lyricContent":content}))
}

/// Append a single metadata row after any inline tags so the external annotations
/// take precedence per available type. Keep the original bytes, BOM, offsets and line
/// endings intact, and never push an existing document past the Android 1 MiB limit.
pub(crate) fn append(lrc: &mut String, language: &Value) {
    if language.is_null() || lrc.len() >= MAX_DOCUMENT {
        return;
    }
    let lines = rows(lrc)
        .filter_map(|line| line.strip_prefix('['))
        .filter(|tail| starts_time(tail))
        .count();
    append_for_lines(lrc, language, lines);
}

fn append_for_lines(lrc: &mut String, language: &Value, lines: usize) {
    let parsed = language_object(language);
    let Some(items) = parsed.as_ref().unwrap_or(language)["content"].as_array() else {
        return;
    };
    let content: Vec<_> = [0, 1]
        .into_iter()
        .filter_map(|kind| annotation(items, kind, lines))
        .collect();
    if content.is_empty() {
        return;
    }
    let raw = json!({"content":content}).to_string();
    let separator = if lrc.is_empty() || lrc.ends_with(['\r', '\n']) {
        ""
    } else {
        "\n"
    };
    let Some(size) = base64::encoded_len(raw.len(), true) else {
        return;
    };
    if lrc.len() + separator.len() + PREFIX.len() + size + 1 > MAX_DOCUMENT {
        return;
    }
    lrc.push_str(separator);
    lrc.push_str(PREFIX);
    STANDARD.encode_string(raw, lrc);
    lrc.push(']');
}

fn tag<'a>(row: &'a str, prefix: &str) -> Option<&'a str> {
    row.get(..prefix.len())?
        .eq_ignore_ascii_case(prefix)
        .then_some(row[prefix.len()..].trim_end().strip_suffix(']')?)
}

/// Compare source rows in order, including blanks and repeated LRC tags.
fn matching_rows(original: &str, fallback: &str) -> Option<usize> {
    let relevant = |line: &&str| line.strip_prefix('[').is_some_and(starts_time);
    let mut target = rows(fallback).filter(relevant);
    let mut count = 0;
    for row in rows(original).filter(relevant) {
        let (start, body, _) = row_stamp(row)?;
        let (other_start, other_body, _) = row_stamp(target.next()?)?;
        if (start, body) != (other_start, other_body) {
            return None;
        }
        count += 1;
    }
    if count == 0 || target.next().is_some() {
        return None;
    }
    fn offset(line: &str) -> Option<&str> {
        tag(line, "[offset:")
    }
    rows(original)
        .filter_map(offset)
        .eq(rows(fallback).filter_map(offset))
        .then_some(count)
}

/// A matching version ID alone does not guarantee the same annotation indices.
/// Never transfer a caption from an unreadable body or from a retimed document.
pub(crate) fn supplement(original: &str, fallback: &mut String) {
    let Some(count) = matching_rows(original, fallback) else {
        return;
    };
    let mut tags = String::new();
    for value in rows(original).filter_map(|row| tag(row, PREFIX)) {
        append_for_lines(&mut tags, &Value::String(value.into()), count);
    }
    if tags.is_empty() || fallback.len() + tags.len() + 1 > MAX_DOCUMENT {
        return;
    }
    // Kotlin reads the last non-empty annotation per row/type. Place the
    // supplementary block first so the fallback's own metadata always wins.
    tags.push('\n');
    let at = fallback.len() - fallback.trim_start_matches('\u{feff}').len();
    fallback.insert_str(at, &tags);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn attached(original: &str, language: &Value) -> Value {
        let mut text = original.to_owned();
        append(&mut text, language);
        let suffix = text.strip_prefix(original).unwrap();
        let tag = if original.ends_with(['\r', '\n']) {
            suffix
        } else {
            suffix.strip_prefix('\n').unwrap()
        };
        let payload = tag.strip_prefix(PREFIX).unwrap().strip_suffix(']').unwrap();
        serde_json::from_slice(&STANDARD.decode(payload).unwrap()).unwrap()
    }

    #[test]
    fn enhanced_clock_precision_order_and_visible_rows_match_the_display_parser() {
        assert_eq!(clock("1:02.3"), Some(62_300));
        assert_eq!(clock("10:02:03"), Some(602_030));
        assert_eq!(clock("100:02.003"), Some(6_002_003));
        for (row, expected) in [
            ("[00:01]A<00:01.3>", Timing::Word),
            ("[00:01][00:04]<00:01>甲<00:01.100>乙", Timing::Word),
            ("[0,500]<0,40,100>甲", Timing::Krc),
            ("[offset:2]\r[100,100]<10,10>乙", Timing::Krc),
        ] {
            assert!(matches!(document(row, true, false), Some((_, kind)) if kind == expected));
        }
        for row in [
            "[00:01]<00:00.100>early",
            "[00:01]<00:01.20>A<00:01.1>B",
            "[00:01]A<00:60>",
            "[00:01]A<00:02.0000>",
            "[1000,90]<50,40>A<20,30>B",
            "[1000,90]A<0,40>",
            "[00:01]A\n[language:<00:02>note]",
        ] {
            assert!(!matches!(
                document(row, true, false),
                Some((_, Timing::Word | Timing::Krc))
            ));
        }
        for row in [
            "[00:01]   ",
            "[00:01]<00:01.5>",
            "[12:34] <12:34.3>  ",
            "[00:01.0000]note",
            "[00:61]note",
            "[12345678901,0]note",
            "text\n[00:01]note",
            "[language:note]\n[ar:notice]",
        ] {
            assert!(document(row, true, false).is_none());
        }
        assert!(document(&format!("[00:01]{}", "x".repeat(MAX_DOCUMENT)), true, false).is_none());
    }

    #[test]
    fn packed_document_requires_complete_bounded_utf8_and_real_rows() {
        use std::io::Write;
        let table = *b"test-format-only";
        let pack = |raw: &[u8]| {
            let mut stream =
                flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
            stream.write_all(raw).unwrap();
            let mut data = b"krc1".to_vec();
            data.extend(
                stream
                    .finish()
                    .unwrap()
                    .into_iter()
                    .enumerate()
                    .map(|(i, x)| x ^ table[i % 16]),
            );
            data
        };
        let sample = "\u{feff}[offset:-100]\n[1000,3000]<123,70,0>AB<1923,800>丙";
        let bytes = pack(sample.as_bytes());
        assert_eq!(unpack_krc(bytes.clone(), &table).as_deref(), Some(sample));
        for end in [0, 4, 7, bytes.len() - 1] {
            assert!(unpack_krc(bytes[..end].to_vec(), &table).is_none());
        }
        let mut bad = bytes.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert!(unpack_krc(bad, &table).is_none());
        let mut extra = bytes;
        extra.push(0);
        assert!(unpack_krc(extra, &table).is_none());
        for raw in [b"[0,1]A\0".as_slice(), b"[0,1]\xff", b"[00:01]A", b"notice"] {
            assert!(unpack_krc(pack(raw), &table).is_none());
        }
        let large = format!("{sample}{}", "x".repeat(MAX_DOCUMENT));
        assert!(unpack_krc(pack(large.as_bytes()), &table).is_none());
    }

    #[test]
    fn supplemental_tags_keep_the_fallback_bom_and_its_own_annotations_last() {
        let label = json!({"content":[{"type":1,"lyricContent":[["甲"],["[00:01]bad"]]}]});
        let original = format!("[language:{label}]\n[00:01]a\n[00:02]b");
        let suffix = "[00:01]a\n[00:02]b\n[language:existing]";
        let mut text = format!("\u{feff}{suffix}");
        supplement(&original, &mut text);
        let sanitized = json!({"content":[{"type":1,"lyricContent":[["甲"],[]]}]});
        assert_eq!(
            text,
            format!(
                "\u{feff}[language:{}]\n{suffix}",
                STANDARD.encode(sanitized.to_string())
            )
        );
        let mut changed = "[00:01][00:04]a\n[00:02]b".to_owned();
        supplement(&original, &mut changed);
        assert_eq!(changed, "[00:01][00:04]a\n[00:02]b");
    }

    #[test]
    fn object_json_and_base64_preserve_the_original_and_only_export_display_rows() {
        let original = "\u{feff}[offset:-25]\r\n[00:01][00:09]甲\r\n[00:02]\r\n[00:03]乙";
        let metadata = json!({"unused":true,"content":[
            {"type":1,"extra":"ignore","lyricContent":[["Alpha", "ignored"],[],["乙 [示例]"],["overflow"]]},
            {"type":0,"lyricContent":[["jia"],[],["yi","sample"]]},
            {"type":1,"lyricContent":[["duplicate"]]},
            {"type":2,"lyricContent":[["other"]]}
        ]});
        let expected = json!({"content":[
            {"type":0,"lyricContent":[["jia"],[],["yi","sample"]]},
            {"type":1,"lyricContent":[["Alpha"],[],["乙 [示例]"]]}
        ]});
        let plain = metadata.to_string();
        for source in [
            metadata,
            json!(plain),
            json!(STANDARD.encode(&plain)),
            json!(STANDARD_NO_PAD.encode(&plain)),
        ] {
            assert_eq!(attached(original, &source), expected);
        }
    }

    #[test]
    fn a_folded_language_block_keeps_non_latin_rows_and_its_optional_utf8_bom() {
        let original = "[00:01]項目A\r\n[00:02]\r\n[00:03]예제";
        let labels = json!({"content":[{"type":1, "lyricContent":[["项目甲"],[],["样例"]]}]});
        let raw = format!("\u{feff} {labels}");
        let base = STANDARD.encode(&raw);
        for encoded in [&base[..], base.trim_end_matches('=')] {
            let folded = format!("{}\n\t \u{c}\r{}", &encoded[..5], &encoded[5..]);
            assert_eq!(attached(original, &json!(folded)), labels);
        }
        assert_eq!(attached(original, &json!(raw)), labels);
    }

    #[test]
    fn non_ascii_gaps_and_invalid_padding_do_not_displace_existing_captions() {
        let original = "[language:old]\n[00:01]X";
        let base =
            STANDARD_NO_PAD.encode(r#"{"content":[{"type":1,"lyricContent":[["untrusted"]]}]}"#);
        for damaged in [
            format!("{}\u{200b}{}", &base[..3], &base[3..]),
            format!("{}\u{b}{}", &base[..3], &base[3..]),
            format!("{}\n={}", &base[..3], &base[3..]),
            format!("{base}==="),
        ] {
            let mut text = original.to_owned();
            append(&mut text, &json!(damaged));
            assert_eq!(text, original);
        }
    }

    #[test]
    fn unknown_empty_or_injected_captions_never_replace_inline_metadata() {
        let original =
            "[language:{\"content\":[{\"type\":1,\"lyricContent\":[[\"旧示例\"]]}]}]\n[00:01]甲";
        let mut text = original.to_owned();
        for invalid in [
            Value::Null,
            json!("not-json"),
            json!("{broken"),
            json!(STANDARD.encode([0xff])),
            json!({"content":{"type":1}}),
            json!({"content":[{"type":"1","lyricContent":[["wrong type"]]}]}),
            json!({"content":[{"type":1,"lyricContent":[[false,"hidden"]]}]}),
            json!({"content":[{"type":1,"lyricContent":["bad row"]}]}),
            json!({"content":[{"type":0,"lyricContent":[[" ",""]]}]}),
            json!(" ".repeat(MAX_DOCUMENT + 1)),
        ] {
            append(&mut text, &invalid);
            assert_eq!(text, original);
        }
        for injection in [
            "bad\n[00:10]second",
            "]\r[offset:500]",
            "[00:02.00]错行",
            "text<00:02.0>text",
            "translation<200,50,0>",
            "line\u{2028}break",
            "a\0b",
        ] {
            let value = json!({"content":[{"type":1,"lyricContent":[[injection]]}]});
            append(&mut text, &value);
            assert_eq!(text, original);
        }
    }

    #[test]
    fn malformed_optional_rows_do_not_shift_or_suppress_a_later_valid_translation() {
        let original = "[00:01]甲\r[00:02]乙\r[00:03]丙\r";
        let language = json!({"content":[
            {"type":0,"lyricContent":[["\n[00:04]invalid"]]},
            {"type":1,"lyricContent":[null,["[00:05]invalid"],["Third example"]]}
        ]});
        assert_eq!(
            attached(original, &language),
            json!({"content":[{"type":1,"lyricContent":[[],[],["Third example"]]}]})
        );
    }

    #[test]
    fn only_the_appended_tag_is_optional_at_the_android_byte_limit() {
        let language = json!({"content":[{"type":1,"lyricContent":[["中文样本"]]}]});
        let sample = "[00:01]示例\n";
        let mut joined = sample.to_owned();
        append(&mut joined, &language);
        assert!(joined.len() > sample.len());
        let padding = MAX_DOCUMENT - joined.len();
        let mut fits = format!("{}{}", " ".repeat(padding), sample);
        append(&mut fits, &language);
        assert_eq!(fits.len(), MAX_DOCUMENT);
        assert!(fits.ends_with(&joined));
        for count in [padding + 1, MAX_DOCUMENT] {
            let original = format!("{}{}", " ".repeat(count), sample);
            let mut text = original.clone();
            append(&mut text, &language);
            assert_eq!(text, original);
        }
    }
}
