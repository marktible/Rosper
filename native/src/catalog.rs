use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};

#[derive(Deserialize)]
pub struct Item {
    name: String,
    folder: String,
    video: bool,
}

#[derive(Serialize, Default)]
pub struct Stack {
    members: Vec<usize>,
    motion: Option<usize>,
}

fn burst_key(stem: &str) -> Option<&str> {
    let (prefix, suffix) = stem.rsplit_once("burst")?;
    let number = suffix
        .trim_start_matches(['_', '-'])
        .trim_end_matches("_cover");
    (!prefix.is_empty() && !number.is_empty() && number.bytes().all(|b| b.is_ascii_digit()))
        .then_some(prefix)
}

/// Input is newest first. Preserve cover order independently of HashMap iteration.
pub fn stacks(items: &[Item]) -> Vec<Stack> {
    let names: Vec<_> = items.iter().map(|i| i.name.to_lowercase()).collect();
    let parts: Vec<_> = names
        .iter()
        .map(|s| s.rsplit_once('.').unwrap_or((s, "")))
        .collect();
    let mut movies = HashMap::new();
    for (i, item) in items.iter().enumerate() {
        if item.video && parts[i].1 == "mov" {
            movies.insert((&item.folder, parts[i].0), i);
        }
    }
    let mut pairs = HashMap::new();
    let mut hidden = HashSet::new();
    for (i, item) in items.iter().enumerate() {
        if !item.video
            && matches!(parts[i].1, "heic" | "heif" | "jpeg" | "jpg")
            && let Some(movie) = movies.remove(&(&item.folder, parts[i].0))
        {
            pairs.insert(i, movie);
            hidden.insert(movie);
        }
    }
    let mut result = Vec::<Stack>::new();
    let mut bursts = HashMap::new();
    for (i, item) in items.iter().enumerate() {
        if hidden.contains(&i) {
            continue;
        }
        if !item.video
            && !pairs.contains_key(&i)
            && let Some(key) = burst_key(parts[i].0)
        {
            let index = *bursts.entry((&item.folder, key)).or_insert_with(|| {
                result.push(Stack::default());
                result.len() - 1
            });
            if parts[i].0.ends_with("_cover") {
                result[index].members.insert(0, i);
            } else {
                result[index].members.push(i);
            }
            continue;
        }
        result.push(Stack {
            members: vec![i],
            motion: pairs.get(&i).copied(),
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
            name: n.into(),
            folder: f.into(),
            video: n.ends_with("mov"),
        });
        let result = stacks(&items);
        assert_eq!(result.len(), 4);
        assert_eq!(result[1].motion, Some(0));
        assert_eq!(result[2].members, vec![4, 3]);
    }
}
