use serde::{Deserialize, Serialize};
use std::{borrow::Cow, collections::HashMap};

#[derive(Deserialize)]
pub struct Item<'a> {
    #[serde(borrow)]
    name: Cow<'a, str>,
    #[serde(borrow)]
    folder: Cow<'a, str>,
    video: bool,
}

#[derive(Serialize, Default)]
pub struct Stack {
    members: Vec<usize>,
    motion: Option<usize>,
}

#[inline]
fn split_name(name: &str) -> (&str, &str) {
    name.rsplit_once('.').unwrap_or((name, ""))
}

#[inline]
fn lowercase_cow(s: &str) -> Cow<'_, str> {
    if s.bytes().all(|b| !b.is_ascii_uppercase() && b < 0x80) {
        Cow::Borrowed(s)
    } else if s.is_ascii() {
        Cow::Owned(s.to_ascii_lowercase())
    } else {
        Cow::Owned(s.to_lowercase())
    }
}

fn burst_match(stem: &str) -> Option<(&str, bool)> {
    let bytes = stem.as_bytes();
    if bytes.len() < 6 {
        return None;
    }
    let pos = (0..=bytes.len() - 5)
        .rev()
        .find(|&i| bytes[i..i + 5].eq_ignore_ascii_case(b"burst"))?;
    let prefix = &stem[..pos];
    if prefix.is_empty() {
        return None;
    }
    let mut number = stem[pos + 5..].trim_start_matches(['_', '-']);
    let mut cover = false;
    while number.len() >= 6
        && number.as_bytes()[number.len() - 6..].eq_ignore_ascii_case(b"_cover")
    {
        number = &number[..number.len() - 6];
        cover = true;
    }
    (!number.is_empty() && number.bytes().all(|b| b.is_ascii_digit())).then_some((prefix, cover))
}

/// Input is newest first. Preserve cover order independently of HashMap iteration.
pub fn stacks(items: &[Item<'_>]) -> Vec<Stack> {
    let mut movies: HashMap<(&str, Cow<'_, str>), usize> = HashMap::new();
    for (i, item) in items.iter().enumerate() {
        if item.video {
            let (stem, ext) = split_name(&item.name);
            if ext.eq_ignore_ascii_case("mov") {
                movies.insert((&item.folder, lowercase_cow(stem)), i);
            }
        }
    }

    let mut pairs: Vec<usize> = Vec::new();
    let mut hidden: Vec<bool> = Vec::new();
    if !movies.is_empty() {
        pairs.resize(items.len(), usize::MAX);
        hidden.resize(items.len(), false);
        for (i, item) in items.iter().enumerate() {
            if !item.video {
                let (stem, ext) = split_name(&item.name);
                if (ext.eq_ignore_ascii_case("jpg")
                    || ext.eq_ignore_ascii_case("jpeg")
                    || ext.eq_ignore_ascii_case("heic")
                    || ext.eq_ignore_ascii_case("heif"))
                    && let Some(movie) = movies.remove(&(&item.folder, lowercase_cow(stem)))
                {
                    pairs[i] = movie;
                    hidden[movie] = true;
                    if movies.is_empty() {
                        break;
                    }
                }
            }
        }
    }

    let mut result = Vec::with_capacity(items.len());
    let mut bursts: HashMap<(&str, Cow<'_, str>), usize> = HashMap::new();
    for (i, item) in items.iter().enumerate() {
        if !hidden.is_empty() && hidden[i] {
            continue;
        }
        let motion = if !pairs.is_empty() && pairs[i] != usize::MAX {
            Some(pairs[i])
        } else {
            None
        };
        if !item.video && motion.is_none() {
            let (stem, _) = split_name(&item.name);
            if let Some((prefix, cover)) = burst_match(stem) {
                let index = *bursts
                    .entry((&item.folder, lowercase_cow(prefix)))
                    .or_insert_with(|| {
                        result.push(Stack::default());
                        result.len() - 1
                    });
                if cover {
                    result[index].members.insert(0, i);
                } else {
                    result[index].members.push(i);
                }
                continue;
            }
        }
        result.push(Stack {
            members: vec![i],
            motion,
        });
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn groups_bursts_and_pairs_only_within_folder() {
        let items = [
            ("img.mov", "a"),
            ("img.jpg", "b"),
            ("img.heic", "a"),
            ("pic_BURST002.jpg", "a"),
            ("pic_BURST001_COVER.jpg", "a"),
            ("pic_BURST001.jpg", "b"),
        ]
        .map(|(n, f)| Item {
            name: Cow::Borrowed(n),
            folder: Cow::Borrowed(f),
            video: n.ends_with("mov"),
        });
        let result = stacks(&items);
        assert_eq!(result.len(), 4);
        assert_eq!(result[1].motion, Some(0));
        assert_eq!(result[2].members, vec![4, 3]);
    }

    #[test]
    fn handles_case_insensitive_extensions_bursts_and_borrowed_json() {
        let json = r#"[
            {"name":"IMG_0001.MOV","folder":"DCIM/Camera","video":true},
            {"name":"img_0001.JPEG","folder":"DCIM/Camera","video":false},
            {"name":"Burst_Test_burst-003.jpg","folder":"DCIM/Camera","video":false},
            {"name":"BURST_TEST_BURST-001_cover.jpg","folder":"DCIM/Camera","video":false},
            {"name":"plain.png","folder":"DCIM/Camera","video":false},
            {"name":"not_burst_cover.jpg","folder":"DCIM/Camera","video":false}
        ]"#;
        let items: Vec<Item<'_>> = serde_json::from_str(json).unwrap();
        assert!(matches!(items[0].name, Cow::Borrowed(_)));
        let result = stacks(&items);
        assert_eq!(result.len(), 4);
        assert_eq!(result[0].members, vec![1]);
        assert_eq!(result[0].motion, Some(0));
        assert_eq!(result[1].members, vec![3, 2]);
        assert_eq!(result[2].members, vec![4]);
        assert_eq!(result[3].members, vec![5]);
    }
}
