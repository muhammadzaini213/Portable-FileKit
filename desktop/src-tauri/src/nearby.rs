//! Sending files to, and receiving them from, a device on the same network (spec/TRANSFER.md). The
//! connection itself is the crate in `desktop/wlan`; here is what it carries and where that goes.

use crate::{
    archive, codes, fs as files,
    outputs::{self, Stop},
    system,
};
use filekit_wlan::{connect, wire, Code, Host, Inbox, Item, Offer, Outbox, Problem, Stopper};
use serde::Serialize;
use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions},
    io::{self, BufWriter, Read, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering::SeqCst},
        mpsc, Arc, Mutex, PoisonError,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

/// How long a person may take to answer, and the other device may say nothing meanwhile.
const ANSWER: Duration = Duration::from_secs(5 * 60);
/// The other device stopped without a word: Wi-Fi gone, battery empty.
const SILENT: Duration = Duration::from_secs(60);
const DEEPEST: usize = 32;
/// Names that the window shows of an offer.
const SHOWN: usize = 5;

#[derive(Clone, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Step {
    Code { text: String, svg: String },
    Linked,
    Offer { device: String, names: Vec<String>, count: usize, bytes: u64 },
    Progress { moved: u64, total: u64 },
    Done { whole: usize, count: usize, results: Vec<PathBuf> },
    Failed { code: &'static str, detail: String, results: Vec<PathBuf> },
}

#[derive(Clone, Serialize)]
pub struct Event {
    /// Steps of an earlier transfer may still be on their way when the next one starts.
    id: u64,
    #[serde(flatten)]
    step: Step,
}

type Tell = Arc<dyn Fn(Event) + Send + Sync>;

pub enum Job {
    Send(Vec<PathBuf>),
    /// Into this folder.
    Receive(PathBuf),
}

/// What the threads of one transfer share.
#[derive(Default)]
struct Shared {
    cancelled: AtomicBool,
    ended: AtomicBool,
    silent: AtomicBool,
    moved: AtomicU64,
    total: AtomicU64,
    /// When bytes last moved; None while nothing is expected to move.
    last: Mutex<Option<Instant>>,
    stopper: Mutex<Option<Stopper>>,
}

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Shared {
    fn stop(&self) {
        self.cancelled.store(true, SeqCst);
        if let Some(stopper) = &*lock(&self.stopper) {
            stopper.stop();
        }
    }
    fn moved(&self, bytes: u64) {
        self.moved.fetch_add(bytes, SeqCst);
        *lock(&self.last) = Some(Instant::now());
    }
}

struct Session {
    shared: Arc<Shared>,
    answer: mpsc::Sender<bool>,
    worker: JoinHandle<()>,
}

/// One transfer at a time.
#[derive(Default)]
pub struct Nearby {
    next: AtomicU64,
    session: Mutex<Option<Session>>,
}

impl Nearby {
    /// With a `code` calls the device that shows it; without one shows a code itself. `done` gets the
    /// files that arrived.
    pub fn start(
        &self,
        job: Job,
        code: Option<String>,
        tell: Tell,
        done: impl FnOnce(&[PathBuf]) + Send + 'static,
    ) -> u64 {
        self.stop();
        let id = self.next.fetch_add(1, SeqCst) + 1;
        let shared = Arc::new(Shared::default());
        let (answer, answers) = mpsc::channel();
        let mine = shared.clone();
        let worker = thread::spawn(move || {
            let say = |step| tell(Event { id, step });
            let mut results = Vec::new();
            let ended = run(job, code, &mine, &answers, &say, &tell, id, &mut results);
            mine.ended.store(true, SeqCst);
            done(&results);
            say(match ended {
                Ok((whole, count)) => Step::Done { whole, count, results },
                Err(p) => {
                    let code = match p.code {
                        _ if mine.silent.load(SeqCst) => "silent",
                        _ if mine.cancelled.load(SeqCst) => "cancelled",
                        code => code,
                    };
                    Step::Failed { code, detail: p.detail, results }
                }
            });
        });
        *lock(&self.session) = Some(Session { shared, answer, worker });
        id
    }

    pub fn answer(&self, yes: bool) {
        if let Some(session) = &*lock(&self.session) {
            let _ = session.answer.send(yes);
        }
    }

    /// Ends the transfer and waits a moment, so that no half file stays behind.
    pub fn stop(&self) {
        let Some(session) = lock(&self.session).take() else { return };
        session.shared.stop();
        let start = Instant::now();
        while !session.worker.is_finished() && start.elapsed() < Duration::from_secs(1) {
            thread::sleep(Duration::from_millis(10));
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn run(
    job: Job,
    code: Option<String>,
    shared: &Arc<Shared>,
    answers: &mpsc::Receiver<bool>,
    say: &dyn Fn(Step),
    tell: &Tell,
    id: u64,
    results: &mut Vec<PathBuf>,
) -> Result<(usize, usize), Problem> {
    let mut outgoing = match &job {
        Job::Send(paths) => Some(Outgoing::new(system::computer_name(), paths, shared.clone())?),
        Job::Receive(_) => None,
    };
    let sends = outgoing.is_some();
    let mut link = match code {
        Some(text) => {
            let code = Code::parse(&text).ok_or(Problem::code("bad_code"))?;
            // One sends, the other receives.
            if code.host_sends == sends {
                return Err(Problem::code(if sends { "both_send" } else { "both_receive" }));
            }
            connect(&code)?
        }
        None => {
            let host = Host::new(sends)?;
            let text = host.code.to_string();
            let modules = codes::modules(&text, codes::Format::Qr, codes::Ecc::M);
            let svg = modules.map(|m| codes::svg(&m, 240, [0, 0, 0], [255, 255, 255])).unwrap_or_default();
            say(Step::Code { text, svg });
            host.wait(&shared.cancelled)?
        }
    };
    // The clock below is the one that counts.
    link.patience(ANSWER + SILENT)?;
    *lock(&shared.stopper) = Some(link.stopper()?);
    if shared.cancelled.load(SeqCst) {
        return Err(Problem::code("cancelled"));
    }
    say(Step::Linked);
    let (clock, tell) = (shared.clone(), tell.clone());
    thread::spawn(move || {
        while !clock.ended.load(SeqCst) {
            thread::sleep(Duration::from_millis(300));
            let Some(last) = *lock(&clock.last) else { continue };
            let (moved, total) = (clock.moved.load(SeqCst), clock.total.load(SeqCst));
            if !clock.ended.load(SeqCst) {
                tell(Event { id, step: Step::Progress { moved, total } });
            }
            if last.elapsed() > SILENT {
                clock.silent.store(true, SeqCst);
                clock.stop();
                return;
            }
        }
    });
    match (&mut outgoing, job) {
        (Some(files), _) => {
            let count = files.offer.items.len();
            shared.total.store(files.offer.items.iter().map(|i| i.size).sum(), SeqCst);
            Ok((wire::send(&mut link, files)? as usize, count))
        }
        (None, Job::Receive(folder)) => {
            let ask = |offer: &Offer| {
                let bytes = offer.items.iter().map(|i| i.size).sum();
                say(Step::Offer {
                    device: shown(&offer.device),
                    names: offer.items.iter().take(SHOWN).map(|i| shown(&i.path)).collect(),
                    count: offer.items.len(),
                    bytes,
                });
                let start = Instant::now();
                while start.elapsed() < ANSWER && !shared.cancelled.load(SeqCst) {
                    if let Ok(yes) = answers.recv_timeout(Duration::from_millis(200)) {
                        shared.total.store(bytes, SeqCst);
                        *lock(&shared.last) = yes.then(Instant::now);
                        return yes;
                    }
                }
                false
            };
            let mut inbox = Incoming::new(folder, ask, |bytes| shared.moved(bytes));
            let got = wire::receive(&mut link, &mut inbox);
            inbox.tidy();
            let (count, wrong, unwritten) = (inbox.paths.len(), inbox.wrong.take(), inbox.unwritten);
            *results = inbox.results;
            match (got, wrong) {
                (_, Some(name)) => Err(Problem::new("bad_name", name)),
                (Err(p), _) if unwritten && p.code != "no_space" => {
                    Err(Problem::new("cannot_write", p.detail))
                }
                (got, None) => Ok((got? as usize, count)),
            }
        }
        (None, Job::Send(_)) => Err(Problem::code("nothing_to_send")),
    }
}

/// Nothing is left out silently: a folder that cannot be read ends it before it begins.
fn unreadable(path: &Path, e: io::Error) -> Problem {
    Problem::new(files::OpError::from(e).code, outputs::file_name(path))
}

/// The files to send: the chosen ones and everything inside the folders among them.
struct Outgoing {
    files: Vec<PathBuf>,
    offer: Offer,
    shared: Arc<Shared>,
}

impl Outgoing {
    fn new(device: String, sources: &[PathBuf], shared: Arc<Shared>) -> Result<Self, Problem> {
        let mut all = Self { files: Vec::new(), offer: Offer { device, items: Vec::new() }, shared };
        for path in sources {
            let about = fs::metadata(path).map_err(|e| unreadable(path, e))?;
            all.add(path, outputs::file_name(path), &about)?;
        }
        if all.files.is_empty() {
            return Err(Problem::code("nothing_to_send"));
        }
        Ok(all)
    }

    fn add(&mut self, path: &Path, name: String, about: &fs::Metadata) -> Result<(), Problem> {
        if about.is_dir() {
            let inside = fs::read_dir(path).and_then(Iterator::collect::<Result<Vec<_>, _>>);
            let mut inside = inside.map_err(|e| unreadable(path, e))?;
            inside.sort_by_key(fs::DirEntry::file_name);
            for entry in inside {
                // Does not follow links: they can loop or reach outside the selection.
                let about = entry.metadata().map_err(|e| unreadable(&entry.path(), e))?;
                self.add(&entry.path(), format!("{name}/{}", entry.file_name().to_string_lossy()), &about)?;
            }
        } else if about.is_file() {
            if self.files.len() == wire::MOST_FILES {
                return Err(Problem::code("too_many_files"));
            }
            self.files.push(path.to_path_buf());
            self.offer.items.push(Item { path: name, size: about.len() });
        }
        Ok(())
    }
}

impl Outbox for Outgoing {
    fn offer(&self) -> &Offer {
        &self.offer
    }
    fn open(&mut self, index: usize) -> io::Result<Box<dyn Read>> {
        Ok(Box::new(File::open(&self.files[index])?))
    }
    fn moved(&mut self, bytes: u64) {
        self.shared.moved(bytes);
    }
}

/// Characters that turn text around or cannot be seen: they can hide what a file really is.
fn hidden(c: char) -> bool {
    c.is_control()
        || matches!(c, '\u{61c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
}

/// A name from the other device, for the window.
fn shown(name: &str) -> String {
    let name: String = name.chars().filter(|c| !hidden(*c)).collect();
    if name.trim().is_empty() {
        "?".into()
    } else {
        name.trim().into()
    }
}

/// The folders and the name of a file on offer, safe to create here.
fn parts(raw: &str) -> Option<Vec<String>> {
    // "1: intro.mp3" is no drive.
    let raw: String =
        raw.chars().map(|c| if c == ':' || (hidden(c) && c != '\0') { '_' } else { c }).collect();
    let name = match archive::safe_name(&raw) {
        Ok(name) => name?,
        Err(Stop::Cancelled | Stop::Problem(..)) => return None,
    };
    let parts: Vec<String> = name.split('/').map(String::from).collect();
    (parts.len() <= DEEPEST && parts.iter().all(|p| files::valid_name(p))).then_some(parts)
}

/// Puts what comes into a folder. The other device is not trusted: names are cleaned, nothing is
/// overwritten and nothing lands outside the folder. A file has a hidden name until it is whole.
struct Incoming<A, M> {
    folder: PathBuf,
    ask: A,
    on_moved: M,
    paths: Vec<Vec<String>>,
    /// Folders on offer, and where they are here.
    tops: HashMap<String, PathBuf>,
    part: Option<PathBuf>,
    /// The name that made us refuse.
    wrong: Option<String>,
    /// This computer could not write, which is not the other device's fault.
    unwritten: bool,
    /// What arrived: files, or the folders they are in.
    results: Vec<PathBuf>,
}

impl<A: FnMut(&Offer) -> bool, M: FnMut(u64)> Incoming<A, M> {
    fn new(folder: PathBuf, ask: A, on_moved: M) -> Self {
        let (paths, results) = (Vec::new(), Vec::new());
        Self {
            folder,
            ask,
            on_moved,
            paths,
            tops: HashMap::new(),
            part: None,
            wrong: None,
            unwritten: false,
            results,
        }
    }

    /// Removes folders that stayed empty because the transfer ended early.
    fn tidy(&self) {
        fn empty(dir: &Path) {
            for entry in fs::read_dir(dir).into_iter().flatten().flatten() {
                if entry.file_type().is_ok_and(|t| t.is_dir()) {
                    empty(&entry.path());
                }
            }
            let _ = fs::remove_dir(dir); // only works on an empty one
        }
        self.tops.values().for_each(|top| empty(top));
    }
}

impl<A: FnMut(&Offer) -> bool, M: FnMut(u64)> Inbox for Incoming<A, M> {
    fn accept(&mut self, offer: &Offer) -> bool {
        for item in &offer.items {
            match parts(&item.path) {
                Some(path) => self.paths.push(path),
                None => {
                    self.wrong = Some(shown(&item.path));
                    return false;
                }
            }
        }
        (self.ask)(offer)
    }

    fn create(&mut self, index: usize) -> io::Result<Box<dyn Write>> {
        self.unwritten = true;
        let file = self.start(index)?;
        self.unwritten = false;
        Ok(file)
    }

    fn finish(&mut self, index: usize, whole: bool) -> io::Result<()> {
        self.unwritten = true;
        self.end(index, whole)?;
        self.unwritten = false;
        Ok(())
    }

    fn moved(&mut self, bytes: u64) {
        (self.on_moved)(bytes);
    }
}

impl<A, M> Incoming<A, M> {
    fn start(&mut self, index: usize) -> io::Result<Box<dyn Write>> {
        let path = &self.paths[index];
        let mut dir = self.folder.clone();
        if let [top, middle @ .., _] = &path[..] {
            let top = self.tops.entry(top.clone()).or_insert_with(|| files::free_path(&self.folder, top));
            dir = middle.iter().fold(top.clone(), |dir, name| dir.join(name));
            fs::create_dir_all(&dir)?;
        }
        let mut random = [0; 8];
        getrandom::fill(&mut random).map_err(io::Error::other)?;
        let part = dir.join(format!(".filekit-{:016x}.part", u64::from_ne_bytes(random)));
        let file = OpenOptions::new().write(true).create_new(true).open(&part)?;
        self.part = Some(part);
        Ok(Box::new(BufWriter::new(file)))
    }

    fn end(&mut self, index: usize, whole: bool) -> io::Result<()> {
        let Some(part) = self.part.take() else { return Ok(()) };
        if !whole {
            return fs::remove_file(part);
        }
        let path = &self.paths[index];
        let dir = part.parent().unwrap_or(&self.folder);
        let target = files::free_path(dir, &path[path.len() - 1]);
        if let Err(e) = fs::rename(&part, &target) {
            let _ = fs::remove_file(&part);
            return Err(e);
        }
        let result = if path.len() == 1 { target } else { self.tops[&path[0]].clone() };
        if !self.results.contains(&result) {
            self.results.push(result);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    #[test]
    fn names_from_the_other_device_stay_in_the_folder() {
        let ok = |raw: &str| parts(raw).unwrap().join("|");
        assert_eq!(ok("a/b c.txt"), "a|b c.txt");
        assert_eq!(ok("a\\b.txt"), "a|b.txt");
        assert_eq!(ok("1: intro.mp3"), "1_ intro.mp3");
        assert_eq!(ok("C:/x"), "C_|x");
        assert_eq!(ok("cute\u{202e}gpj.exe"), "cute_gpj.exe");
        let (deep, long) = ("a/".repeat(40) + "b", "x".repeat(300));
        for bad in ["", "/", ".", "/etc/x", "../x", "a/../../x", "a\0b", &deep, &long] {
            assert_eq!(parts(bad), None, "{bad}");
        }
        assert_eq!(shown("Pi\u{202e}xel\n9"), "Pixel9");
    }

    #[test]
    fn nothing_is_overwritten_and_broken_files_are_dropped() {
        let t = TempDir::new();
        t.file("a.txt", "mine");
        t.dir("photos");
        t.file("photos/1.txt", "mine");
        let mut inbox = Incoming::new(t.path().to_path_buf(), |_: &Offer| true, |_| {});
        let names =
            ["a.txt", "photos/1.txt", "photos/in/2.txt", "photos/in/2.txt", "broken.txt", "gone/3.txt"];
        let items = names.iter().map(|n| Item { path: n.to_string(), size: 3 }).collect();
        assert!(inbox.accept(&Offer { device: "x".into(), items }));
        for index in 0..names.len() {
            inbox.create(index).unwrap().write_all(b"new").unwrap();
            inbox.finish(index, index < 4).unwrap();
        }
        inbox.tidy();
        let read = |name: &str| fs::read_to_string(t.path().join(name)).unwrap();
        assert_eq!((read("a.txt"), read("photos/1.txt")), ("mine".into(), "mine".into()));
        for name in ["a (2).txt", "photos (2)/1.txt", "photos (2)/in/2.txt", "photos (2)/in/2 (2).txt"] {
            assert_eq!(read(name), "new", "{name}");
        }
        assert_eq!(inbox.results, [t.path().join("a (2).txt"), t.path().join("photos (2)")]);
        let mut left: Vec<_> = fs::read_dir(t.path()).unwrap().map(|e| e.unwrap().file_name()).collect();
        left.sort();
        assert_eq!(left, ["a (2).txt", "a.txt", "photos", "photos (2)"]);
    }

    #[test]
    fn folders_are_sent_with_what_is_in_them() {
        let t = TempDir::new();
        t.dir("photos");
        t.dir("photos/empty");
        let one = t.file("photos/1.txt", "mine");
        #[cfg(unix)]
        std::os::unix::fs::symlink("/etc/passwd", t.path().join("photos/link")).unwrap();
        let new = |path: PathBuf| Outgoing::new("x".into(), &[path], Arc::default());
        let all = new(t.path().join("photos")).unwrap_or_else(|p| panic!("{p}"));
        assert_eq!(all.offer.items, [Item { path: "photos/1.txt".into(), size: 4 }]);
        assert_eq!(all.files, [one]);
        assert_eq!(new(t.path().join("photos/empty")).err().unwrap().code, "nothing_to_send");
    }

    /// Two transfers in this process, over this computer's own address; skipped without a network.
    #[test]
    fn a_folder_goes_from_one_to_the_other() {
        if filekit_wlan::lan_addresses().is_empty() {
            return;
        }
        let (from, into) = (TempDir::new(), TempDir::new());
        from.dir("photos");
        from.file("photos/1.txt", "one");
        let steps = || {
            let (tell, hear) = mpsc::channel();
            let tell = Mutex::new(tell);
            let tell: Tell = Arc::new(move |event: Event| drop(lock(&tell).send(event.step)));
            (tell, hear)
        };
        let (a, b) = (Nearby::default(), Nearby::default());
        let ((tell_a, hear_a), (tell_b, hear_b)) = (steps(), steps());
        let wait = Duration::from_secs(20);
        a.start(Job::Send(vec![from.path().join("photos")]), None, tell_a, |_| {});
        let Ok(Step::Code { text, svg }) = hear_a.recv_timeout(wait) else { panic!("no code") };
        assert!(svg.contains("<svg"));
        b.start(Job::Receive(into.path().to_path_buf()), Some(text), tell_b, |_| {});
        let end = |hear: &mpsc::Receiver<Step>, answer: &Nearby| loop {
            match hear.recv_timeout(wait).expect("a step") {
                Step::Offer { names, count: 1, bytes: 3, .. } => {
                    assert_eq!(names, ["photos/1.txt"]);
                    answer.answer(true);
                }
                Step::Done { whole, count, .. } => return (whole, count),
                Step::Failed { code, detail, .. } => panic!("{code} {detail}"),
                _ => {}
            }
        };
        assert_eq!(end(&hear_b, &b), (1, 1));
        assert_eq!(end(&hear_a, &a), (1, 1));
        assert_eq!(fs::read_to_string(into.path().join("photos/1.txt")).unwrap(), "one");
    }

    #[test]
    fn wrong_codes_and_stopping() {
        let t = TempDir::new();
        let fails = |code: Option<String>, stop: bool| {
            let nearby = Nearby::default();
            let (tell, hear) = mpsc::channel();
            let tell = Mutex::new(tell);
            let tell: Tell = Arc::new(move |event: Event| drop(lock(&tell).send(event.step)));
            nearby.start(Job::Receive(t.path().to_path_buf()), code, tell, |_| {});
            if stop {
                nearby.stop();
            }
            loop {
                match hear.recv_timeout(Duration::from_secs(20)).expect("a step") {
                    Step::Failed { code, .. } => return code,
                    Step::Done { .. } => panic!("done"),
                    _ => {}
                }
            }
        };
        assert_eq!(fails(Some("hello".into()), false), "bad_code");
        let far = Code {
            host_sends: true,
            addresses: vec![[8, 8, 8, 8].into()],
            port: 443,
            fingerprint: [0; 12],
            secret: [0; 6],
        };
        assert_eq!(fails(Some(far.to_string()), false), "not_local");
        assert_eq!(fails(Some(Code { host_sends: false, ..far }.to_string()), false), "both_receive");
        assert_eq!(fails(None, true), "cancelled");
    }
}
