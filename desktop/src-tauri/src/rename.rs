//! New names for many files at once. The same rules as
//! Rename.kt of the Android app: the extension stays, nothing is overwritten, and names can be
//! swapped within the selection.

use crate::fs::{taken, valid_name, OpError};
use serde::{Deserialize, Serialize};
use std::{
    cmp::Ordering,
    collections::{HashMap, HashSet},
    fs,
    path::{Path, PathBuf},
    time::SystemTime,
};

#[derive(Clone, Copy, Debug, Default, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum Order {
    #[default]
    Name,
    /// Oldest first.
    Date,
    /// Smallest first.
    Size,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Rule {
    /// Takes the place of the old name; empty keeps it.
    pub name: String,
    pub find: String,
    pub replace: String,
    pub before: String,
    pub after: String,
    /// The first number; without `number` there is none.
    pub number: bool,
    pub start: u64,
    /// At least this many digits: 3 makes "007".
    pub digits: usize,
    pub order: Order,
}

/// One file of the selection, in the order of the numbers. `problem` is "invalid_name", "exists" or
/// "twice"; a name that does not change is no problem.
#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct Planned {
    pub path: PathBuf,
    pub name: String,
    pub problem: Option<&'static str>,
}

/// From one name to another, as done and as undone.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Move {
    pub from: PathBuf,
    pub to: PathBuf,
}

/// "photo 2" before "photo 10"; upper and lower case are alike.
pub fn compare_names(a: &str, b: &str) -> Ordering {
    let (a, b): (Vec<char>, Vec<char>) = (a.chars().collect(), b.chars().collect());
    let digits = |s: &[char], from: usize| s[from..].iter().take_while(|c| c.is_ascii_digit()).count();
    let (mut i, mut j) = (0, 0);
    while i < a.len() && j < b.len() {
        let (x, y) = (digits(&a, i), digits(&b, j));
        let order = if x == 0 || y == 0 {
            let lower = |c: char| c.to_lowercase().next().unwrap_or(c);
            i += 1;
            j += 1;
            lower(a[i - 1]).cmp(&lower(b[j - 1]))
        } else {
            let number = |s: &[char]| s.iter().skip_while(|&&c| c == '0').collect::<String>();
            let (p, q) = (number(&a[i..i + x]), number(&b[j..j + y]));
            i += x;
            j += y;
            p.len().cmp(&q.len()).then(p.cmp(&q))
        };
        if order != Ordering::Equal {
            return order;
        }
    }
    (a.len() - i).cmp(&(b.len() - j))
}

/// "photo.jpg" is "photo" and ".jpg", "a.tar.gz" is "a" and ".tar.gz"; a folder or ".profile" has
/// no extension.
fn split(name: &str, folder: bool) -> (&str, &str) {
    match name.rfind('.') {
        Some(dot) if dot > 0 && !folder => {
            let tar = dot > 4 && name[..dot].to_ascii_lowercase().ends_with(".tar");
            name.split_at(if tar { dot - 4 } else { dot })
        }
        _ => (name, ""),
    }
}

/// The new name of a file, the `index`-th in the order of the rule.
pub fn new_name(rule: &Rule, name: &str, folder: bool, index: u64) -> String {
    let (stem, extension) = split(name, folder);
    let mut stem = if rule.name.trim().is_empty() { stem.to_string() } else { rule.name.trim().to_string() };
    if !rule.find.is_empty() {
        stem = stem.replace(&rule.find, &rule.replace);
    }
    let mut new = format!("{}{stem}", rule.before);
    if rule.number {
        let n = rule.start.saturating_add(index);
        if !new.is_empty() && !new.ends_with([' ', '-', '_', '(']) {
            new.push(' ');
        }
        new += &format!("{n:0width$}", width = rule.digits.min(9));
    }
    new += &rule.after;
    format!("{}{extension}", new.trim())
}

struct Item {
    path: PathBuf,
    name: String,
    folder: bool,
    modified: SystemTime,
    size: u64,
}

fn items(paths: &[PathBuf]) -> Result<Vec<Item>, OpError> {
    paths
        .iter()
        .map(|path| {
            let meta = fs::symlink_metadata(path)?;
            let name = path.file_name().ok_or(OpError::new("invalid_name"))?.to_string_lossy().into_owned();
            let modified = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
            Ok(Item { path: path.clone(), name, folder: meta.is_dir(), modified, size: meta.len() })
        })
        .collect()
}

/// The new names of `paths`, in the order of the numbers, with what stops each one.
pub fn plan(paths: &[PathBuf], rule: &Rule) -> Result<Vec<Planned>, OpError> {
    let mut items = items(paths)?;
    let by_name = |a: &Item, b: &Item| compare_names(&a.name, &b.name);
    items.sort_by(|a, b| match rule.order {
        Order::Name => by_name(a, b),
        Order::Date => a.modified.cmp(&b.modified).then_with(|| by_name(a, b)),
        Order::Size => a.size.cmp(&b.size).then_with(|| by_name(a, b)),
    });
    let mut planned: Vec<Planned> = items
        .iter()
        .enumerate()
        .map(|(i, item)| {
            let name = new_name(rule, &item.name, item.folder, i as u64);
            Planned { path: item.path.clone(), name, problem: None }
        })
        .collect();
    let moves: Vec<Move> =
        planned.iter().map(|p| Move { from: p.path.clone(), to: p.path.with_file_name(&p.name) }).collect();
    let problems = problems(&moves);
    for (p, problem) in planned.iter_mut().zip(problems) {
        p.problem = problem;
    }
    Ok(planned)
}

/// What stops each move. Names are told apart without case, as on Windows, macOS and USB sticks.
fn problems(moves: &[Move]) -> Vec<Option<&'static str>> {
    let lower = |p: &Path| p.to_string_lossy().to_lowercase();
    let sources: HashSet<String> = moves.iter().map(|m| lower(&m.from)).collect();
    let mut count: HashMap<String, usize> = HashMap::new();
    for m in moves {
        *count.entry(lower(&m.to)).or_default() += 1;
    }
    let mut names: HashMap<PathBuf, HashSet<String>> = HashMap::new();
    let mut taken_any_case = |path: &Path| {
        let parent = path.parent().unwrap_or(Path::new(".")).to_path_buf();
        let here = names.entry(parent).or_insert_with_key(|parent| {
            let list = fs::read_dir(parent).into_iter().flatten().flatten();
            list.map(|e| e.file_name().to_string_lossy().to_lowercase()).collect()
        });
        taken(path) || path.file_name().is_some_and(|n| here.contains(&n.to_string_lossy().to_lowercase()))
    };
    moves
        .iter()
        .map(|m| {
            let name = |p: &Path| p.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            let (old, new) = (name(&m.from), name(&m.to));
            // A name of only an extension would hide the file.
            let hidden = new.starts_with('.') && !old.starts_with('.');
            // "a/b" would move the file into another folder.
            let elsewhere = m.to.parent() != m.from.parent();
            if m.to == m.from {
                None
            } else if !valid_name(&new) || new.trim() != new || hidden || elsewhere {
                Some("invalid_name")
            } else if count[&lower(&m.to)] > 1 {
                Some("twice")
            } else if !sources.contains(&lower(&m.to)) && taken_any_case(&m.to) {
                Some("exists")
            } else {
                None
            }
        })
        .collect()
}

/// Renames all of them, or none: by way of free names, so that names can be swapped. Returns the
/// moves that were made, to undo them.
pub fn apply(moves: &[Move]) -> Result<Vec<Move>, OpError> {
    let moves: Vec<&Move> = moves.iter().filter(|m| m.to != m.from).collect();
    let owned: Vec<Move> = moves.iter().map(|&m| m.clone()).collect();
    if let Some(problem) = problems(&owned).into_iter().flatten().next() {
        return Err(OpError::new(problem));
    }
    // First every file gets a free name next to it, then its new one. On a problem every file
    // goes back.
    let mut parked: Vec<PathBuf> = vec![];
    let back = |parked: &[PathBuf]| {
        for (m, park) in moves.iter().zip(parked).rev() {
            let _ = fs::rename(park, &m.from);
        }
    };
    for (i, m) in moves.iter().enumerate() {
        let park = free_park(&m.from, i);
        if let Err(e) = fs::rename(&m.from, &park) {
            back(&parked);
            return Err(e.into());
        }
        parked.push(park);
    }
    for (i, (m, park)) in moves.iter().zip(&parked).enumerate() {
        // A file that came in meanwhile is not overwritten.
        let moved = if taken(&m.to) {
            Err(OpError::new("exists"))
        } else {
            fs::rename(park, &m.to).map_err(OpError::from)
        };
        if let Err(e) = moved {
            for (m, park) in moves[..i].iter().zip(&parked).rev() {
                let _ = fs::rename(&m.to, park);
            }
            back(&parked);
            return Err(e);
        }
    }
    Ok(owned)
}

fn free_park(path: &Path, index: usize) -> PathBuf {
    let mut n = 0;
    loop {
        let park = path.with_file_name(format!(".filekit-rename-{index}-{n}"));
        if !taken(&park) {
            return park;
        }
        n += 1;
    }
}

/// Puts the old names back.
pub fn undo(moves: &[Move]) -> Result<Vec<Move>, OpError> {
    let back: Vec<Move> = moves.iter().map(|m| Move { from: m.to.clone(), to: m.from.clone() }).collect();
    apply(&back)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    fn rule() -> Rule {
        Rule { start: 1, digits: 3, ..Rule::default() }
    }

    #[test]
    fn makes_names() {
        let numbered = Rule { name: "Holiday".into(), number: true, ..rule() };
        assert_eq!(new_name(&numbered, "IMG_4.JPG", false, 0), "Holiday 001.JPG");
        assert_eq!(new_name(&numbered, "b.tar.gz", false, 11), "Holiday 012.tar.gz");
        assert_eq!(new_name(&numbered, "v1.2 notes.txt", false, 0), "Holiday 001.txt");
        let edit = Rule {
            find: "IMG_".into(),
            replace: "".into(),
            before: "Trip ".into(),
            after: " (best)".into(),
            ..rule()
        };
        assert_eq!(new_name(&edit, "IMG_4.jpg", false, 0), "Trip 4 (best).jpg");
        assert_eq!(new_name(&edit, ".profile", false, 0), "Trip .profile (best)");
        assert_eq!(new_name(&edit, "IMG_folder.v2", true, 0), "Trip folder.v2 (best)");
        let only_number = Rule { number: true, name: String::new(), digits: 1, start: 9, ..rule() };
        assert_eq!(
            new_name(&Rule { name: "x_".into(), ..only_number.clone() }, "a.png", false, 1),
            "x_10.png"
        );
        assert_eq!(new_name(&only_number, "a.png", false, 0), "a 9.png");
        assert_eq!(new_name(&rule(), "a.png", false, 0), "a.png");
    }

    #[test]
    fn sorts_names_as_people_do() {
        let mut names = ["photo 10", "Photo 2", "photo 1", "photo 02b", "a"];
        names.sort_by(|a, b| compare_names(a, b));
        assert_eq!(names, ["a", "photo 1", "Photo 2", "photo 02b", "photo 10"]);
    }

    #[test]
    fn shows_problems_before_the_start() {
        let t = TempDir::new();
        let paths: Vec<PathBuf> = ["2.txt", "10.txt", "1.txt"].iter().map(|n| t.file(n, n)).collect();
        t.file("Taken 003.txt", "");
        let numbered = Rule { name: "taken".into(), number: true, ..rule() };
        let plan = plan(&paths, &numbered).unwrap();
        let shown: Vec<_> = plan.iter().map(|p| (p.name.as_str(), p.problem)).collect();
        assert_eq!(
            shown,
            [("taken 001.txt", None), ("taken 002.txt", None), ("taken 003.txt", Some("exists"))]
        );
        assert_eq!(plan[0].path, paths[2]);

        let same = Rule { name: "same".into(), ..rule() };
        assert!(super::plan(&paths, &same).unwrap().iter().all(|p| p.problem == Some("twice")));
        for bad in [Rule { after: "/x".into(), ..rule() }, Rule { find: "1".into(), ..rule() }] {
            assert_eq!(super::plan(&paths, &bad).unwrap()[0].problem, Some("invalid_name"));
        }
        // Only the case changes.
        let upper = Rule { name: "A".into(), ..rule() };
        assert_eq!(super::plan(&[t.file("a.md", "")], &upper).unwrap()[0].problem, None);
        assert!(super::plan(&paths, &rule()).unwrap().iter().all(|p| p.problem.is_none()));
    }

    #[test]
    fn swaps_names_and_undoes_them() {
        let t = TempDir::new();
        let (one, two) = (t.file("1.txt", "one"), t.file("2.txt", "two"));
        let swap = [Move { from: one.clone(), to: two.clone() }, Move { from: two.clone(), to: one.clone() }];
        let done = apply(&swap).unwrap();
        assert_eq!(
            (fs::read_to_string(&one).unwrap(), fs::read_to_string(&two).unwrap()),
            ("two".into(), "one".into())
        );
        undo(&done).unwrap();
        assert_eq!(fs::read_to_string(&one).unwrap(), "one");
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 2);
    }

    #[test]
    fn overwrites_nothing_and_changes_nothing_on_a_problem() {
        let t = TempDir::new();
        let (a, b) = (t.file("a.txt", "a"), t.file("b.txt", "b"));
        let other = t.file("c.txt", "c");
        let moves = [
            Move { from: a.clone(), to: t.path().join("d.txt") },
            Move { from: b.clone(), to: other.clone() },
        ];
        assert_eq!(apply(&moves).unwrap_err().code, "exists");
        assert!(a.exists() && b.exists() && !t.path().join("d.txt").exists());
        assert_eq!(fs::read_to_string(&other).unwrap(), "c");

        // A missing file stops the batch before anything is renamed.
        fs::remove_file(&b).unwrap();
        let moves = [
            Move { from: a.clone(), to: t.path().join("e.txt") },
            Move { from: b, to: t.path().join("f.txt") },
        ];
        assert!(apply(&moves).is_err());
        assert!(a.exists());
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 2);
    }

    #[test]
    fn orders_by_date_and_size() {
        let t = TempDir::new();
        let big = t.file("a.txt", "12345");
        let small = t.file("b.txt", "1");
        let by_size = Rule { number: true, order: Order::Size, ..rule() };
        let plan = plan(&[big.clone(), small.clone()], &by_size).unwrap();
        assert_eq!(plan.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(), ["b 001.txt", "a 002.txt"]);
        let old = fs::File::options().write(true).open(&small).unwrap();
        old.set_modified(SystemTime::UNIX_EPOCH + std::time::Duration::from_secs(1)).unwrap();
        let by_date = Rule { order: Order::Date, ..by_size };
        assert_eq!(super::plan(&[big, small.clone()], &by_date).unwrap()[0].path, small);
    }
}
