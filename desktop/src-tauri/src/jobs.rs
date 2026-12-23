//! The job engine (spec/CONVERSIONS.md#jobs): runs jobs one at a time on a background thread,
//! with progress, cancel, a private workspace per job, and a history that survives restarts.

use crate::{fs::delete_tree, store};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    fs,
    panic::{catch_unwind, AssertUnwindSafe},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        mpsc, Arc, Mutex, MutexGuard, PoisonError,
    },
    thread,
    time::{Duration, Instant},
};

const PROGRESS_INTERVAL: Duration = Duration::from_millis(150);
const MAX_RECENTS: usize = 20;

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum JobState {
    Queued,
    Running,
    Done,
    Failed,
    Cancelled,
}

impl JobState {
    pub fn finished(self) -> bool {
        !matches!(self, Self::Queued | Self::Running)
    }
}

/// A problem with one input; the UI has a sentence for each `code`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct JobError {
    pub file: String,
    pub code: String,
    #[serde(default)]
    pub detail: String,
}

impl JobError {
    pub fn new(file: impl Into<String>, code: &str, detail: impl Into<String>) -> Self {
        Self { file: file.into(), code: code.into(), detail: detail.into() }
    }
}

/// One job as kept in the history. One failing file does not stop a batch, so a job that is
/// done can still carry errors.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct JobRecord {
    pub id: String,
    pub kind: String,
    pub inputs: Vec<PathBuf>,
    pub options: BTreeMap<String, String>,
    pub state: JobState,
    pub created_at: u64,
    pub finished_at: u64,
    pub outputs: Vec<PathBuf>,
    pub errors: Vec<JobError>,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Progress {
    pub file_index: usize,
    pub file_count: usize,
    pub file_name: String,
    /// 0..1 over the whole job.
    pub overall: f64,
}

#[derive(Default)]
pub struct JobResult {
    pub outputs: Vec<PathBuf>,
    pub errors: Vec<JobError>,
}

/// The user cancelled the job.
#[derive(Debug)]
pub struct Cancelled;

/// What a running task may use: its workspace, the cancel flag and progress.
pub struct JobContext<'a> {
    pub workspace: &'a Path,
    cancelled: &'a AtomicBool,
    report: &'a dyn Fn(Progress),
}

impl<'a> JobContext<'a> {
    #[cfg(test)]
    pub fn for_test(workspace: &'a Path, cancelled: &'a AtomicBool, report: &'a dyn Fn(Progress)) -> Self {
        Self { workspace, cancelled, report }
    }

    /// The same job with its own progress, for a task that runs other tasks.
    pub fn part<'b>(&'b self, report: &'b dyn Fn(Progress)) -> JobContext<'b> {
        JobContext { workspace: self.workspace, cancelled: self.cancelled, report }
    }

    /// Call often: for every file and every chunk.
    pub fn check_cancelled(&self) -> Result<(), Cancelled> {
        if self.cancelled.load(Ordering::Relaxed) {
            Err(Cancelled)
        } else {
            Ok(())
        }
    }
    pub fn report(&self, progress: Progress) {
        (self.report)(progress);
    }
}

/// The work of one job. It removes its partial output before it returns `Cancelled`.
pub trait Task: Send {
    fn kind(&self) -> &'static str;
    fn inputs(&self) -> Vec<PathBuf>;
    fn options(&self) -> BTreeMap<String, String>;
    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled>;
}

struct Active {
    id: String,
    record: Mutex<JobRecord>,
    progress: Mutex<Option<Progress>>,
    cancelled: AtomicBool,
}

/// A running or queued job as the UI sees it.
#[derive(Clone, Serialize)]
pub struct ActiveView {
    pub record: JobRecord,
    pub progress: Option<Progress>,
}

/// Sent to the UI on every change; `finished` is set when a job just ended.
#[derive(Clone, Serialize)]
pub struct JobsEvent {
    pub active: Vec<ActiveView>,
    pub finished: Option<JobRecord>,
}

type Queued = (Arc<Active>, Box<dyn Task>);
type Notify = Box<dyn Fn(JobsEvent) + Send + Sync>;

struct Shared {
    data: PathBuf,
    active: Mutex<Vec<Arc<Active>>>,
    history: Mutex<()>,
    recents: Mutex<()>,
    notify: Notify,
    quit_when_idle: AtomicBool,
}

pub struct JobEngine {
    shared: Arc<Shared>,
    queue: Mutex<mpsc::Sender<Queued>>,
    next: AtomicU64,
}

/// A panic while the lock was held cannot leave these values half-written.
fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

impl JobEngine {
    /// `on_quit` runs once the engine is idle after `quit_when_idle`.
    pub fn start(data: PathBuf, notify: Notify, on_quit: impl Fn() + Send + 'static) -> Self {
        let shared = Arc::new(Shared {
            data,
            active: Mutex::default(),
            history: Mutex::default(),
            recents: Mutex::default(),
            notify,
            quit_when_idle: AtomicBool::new(false),
        });
        // Left over from a run that was closed or crashed.
        let _ = fs::remove_dir_all(shared.data.join("jobs"));
        shared.mark_interrupted();

        let (queue, jobs) = mpsc::channel::<Queued>();
        let worker = shared.clone();
        thread::Builder::new()
            .name("filekit-jobs".into())
            .spawn(move || {
                for (job, task) in jobs {
                    worker.run(&job, task);
                    if worker.quit_when_idle.load(Ordering::SeqCst) && lock(&worker.active).is_empty() {
                        on_quit();
                    }
                }
            })
            .expect("a thread for jobs");
        Self { shared, queue: Mutex::new(queue), next: AtomicU64::new(0) }
    }

    pub fn submit(&self, task: Box<dyn Task>) -> String {
        let now = store::now_ms();
        let id = format!("{now}-{}", self.next.fetch_add(1, Ordering::Relaxed));
        let record = JobRecord {
            id: id.clone(),
            kind: task.kind().into(),
            inputs: task.inputs(),
            options: task.options(),
            state: JobState::Queued,
            created_at: now,
            finished_at: 0,
            outputs: Vec::new(),
            errors: Vec::new(),
        };
        self.shared.put(&record);
        let job = Arc::new(Active {
            id: id.clone(),
            record: Mutex::new(record),
            progress: Mutex::default(),
            cancelled: AtomicBool::new(false),
        });
        lock(&self.shared.active).push(job.clone());
        self.shared.post(None);
        lock(&self.queue).send((job, task)).expect("the job thread runs as long as the app");
        id
    }

    pub fn cancel(&self, id: &str) {
        for job in lock(&self.shared.active).iter().filter(|j| j.id == id) {
            job.cancelled.store(true, Ordering::Relaxed);
        }
    }

    pub fn is_idle(&self) -> bool {
        lock(&self.shared.active).is_empty()
    }

    /// Cancels every job; `on_quit` runs after the last one has cleaned up. Returns false if
    /// there is nothing to wait for.
    pub fn cancel_all_and_quit(&self) -> bool {
        self.shared.quit_when_idle.store(true, Ordering::SeqCst);
        let active = lock(&self.shared.active);
        active.iter().for_each(|j| j.cancelled.store(true, Ordering::Relaxed));
        !active.is_empty()
    }

    pub fn active(&self) -> Vec<ActiveView> {
        self.shared.views()
    }

    /// Newest first.
    pub fn history(&self) -> Vec<JobRecord> {
        let _guard = lock(&self.shared.history);
        let mut records = self.shared.read_history();
        records.reverse();
        records.sort_by_key(|r| std::cmp::Reverse(r.created_at));
        records
    }

    /// Forgets finished jobs. Their files stay.
    pub fn clear_history(&self) {
        self.shared.edit_history(|records| records.retain(|r| !r.state.finished()));
    }

    /// Forgets everything about the user's files: finished jobs, recent files, and what a crash
    /// left behind. Returns false, and does nothing, while a job runs.
    pub fn clear_all(&self) -> bool {
        // Held to the end, so that no job starts meanwhile.
        let active = lock(&self.shared.active);
        if !active.is_empty() {
            return false;
        }
        self.clear_history();
        {
            let _guard = lock(&self.shared.recents);
            let _ = fs::remove_file(self.shared.recents_file());
        }
        self.temporary().iter().for_each(|path| drop(delete_tree(path)));
        true
    }

    /// Work folders and damaged lists. There are none unless something went wrong.
    pub fn temporary(&self) -> Vec<PathBuf> {
        let mut found = store::leftovers(&self.shared.data);
        found.extend(Some(self.shared.data.join("jobs")).filter(|p| p.exists()));
        found
    }

    /// Files that came another way than through a job.
    pub fn remember(&self, files: &[PathBuf]) {
        self.shared.add_recents(files);
    }

    /// Files that jobs made, newest first; the ones that are gone are left out.
    pub fn recents(&self) -> Vec<PathBuf> {
        let _guard = lock(&self.shared.recents);
        let mut files: Vec<PathBuf> = store::read(&self.shared.recents_file());
        files.retain(|f| f.exists());
        files
    }
}

impl Shared {
    fn run(&self, job: &Active, mut task: Box<dyn Task>) {
        if job.cancelled.load(Ordering::Relaxed) {
            return self.finish(job, JobState::Cancelled, JobResult::default());
        }
        let record = {
            let mut record = lock(&job.record);
            record.state = JobState::Running;
            record.clone()
        };
        self.put(&record);
        self.post(None);

        let workspace = self.data.join("jobs").join(&job.id);
        let last = Mutex::new(None::<Instant>);
        let report = |p: Progress| {
            *lock(&job.progress) = Some(p);
            let mut last = lock(&last);
            if last.is_none_or(|t| t.elapsed() >= PROGRESS_INTERVAL) {
                *last = Some(Instant::now());
                self.post(None);
            }
        };
        let (state, result) = if let Err(e) = fs::create_dir_all(&workspace) {
            let errors = vec![JobError::new("", "failed", e.to_string())];
            (JobState::Failed, JobResult { errors, ..Default::default() })
        } else {
            let ctx = JobContext { workspace: &workspace, cancelled: &job.cancelled, report: &report };
            match catch_unwind(AssertUnwindSafe(|| task.run(&ctx))) {
                Ok(Ok(r)) if r.outputs.is_empty() && !r.errors.is_empty() => (JobState::Failed, r),
                Ok(Ok(r)) => (JobState::Done, r),
                Ok(Err(Cancelled)) => (JobState::Cancelled, JobResult::default()),
                Err(_) => {
                    let errors = vec![JobError::new("", "failed", "internal error")];
                    (JobState::Failed, JobResult { errors, ..Default::default() })
                }
            }
        };
        if workspace.exists() {
            let _ = delete_tree(&workspace);
        }
        self.finish(job, state, result);
    }

    fn finish(&self, job: &Active, state: JobState, result: JobResult) {
        let record = {
            let mut record = lock(&job.record);
            record.state = state;
            record.finished_at = store::now_ms();
            record.outputs = result.outputs;
            record.errors = result.errors;
            record.clone()
        };
        self.put(&record);
        if state == JobState::Done {
            self.add_recents(&record.outputs);
        }
        lock(&self.active).retain(|j| j.id != job.id);
        self.post(Some(record));
    }

    fn views(&self) -> Vec<ActiveView> {
        lock(&self.active)
            .iter()
            .map(|j| ActiveView { record: lock(&j.record).clone(), progress: lock(&j.progress).clone() })
            .collect()
    }

    fn post(&self, finished: Option<JobRecord>) {
        (self.notify)(JobsEvent { active: self.views(), finished });
    }

    fn history_file(&self) -> PathBuf {
        self.data.join("history.json")
    }

    fn recents_file(&self) -> PathBuf {
        self.data.join("recents.json")
    }

    fn read_history(&self) -> Vec<JobRecord> {
        store::read(&self.history_file())
    }

    fn edit_history(&self, edit: impl FnOnce(&mut Vec<JobRecord>)) {
        let _guard = lock(&self.history);
        let mut records = self.read_history();
        edit(&mut records);
        // A full disk must not stop the job itself; only its history entry is lost.
        let _ = store::write(&self.history_file(), &records);
    }

    fn put(&self, record: &JobRecord) {
        self.edit_history(|records| {
            records.retain(|r| r.id != record.id);
            records.push(record.clone());
        });
    }

    fn mark_interrupted(&self) {
        self.edit_history(|records| {
            for r in records.iter_mut().filter(|r| !r.state.finished()) {
                r.state = JobState::Failed;
                r.finished_at = store::now_ms();
                r.errors.push(JobError::new("", "interrupted", ""));
            }
        });
    }

    fn add_recents(&self, outputs: &[PathBuf]) {
        let _guard = lock(&self.recents);
        let mut files: Vec<PathBuf> = store::read(&self.recents_file());
        for output in outputs.iter().filter(|o| o.is_file()) {
            files.retain(|f| f != output);
            files.insert(0, output.clone());
        }
        files.truncate(MAX_RECENTS);
        let _ = store::write(&self.recents_file(), &files);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    /// Runs `body` as a job and returns the finished record.
    struct TestTask<F>(F);

    impl<F: FnMut(&JobContext) -> Result<JobResult, Cancelled> + Send> Task for TestTask<F> {
        fn kind(&self) -> &'static str {
            "test"
        }
        fn inputs(&self) -> Vec<PathBuf> {
            vec!["in".into()]
        }
        fn options(&self) -> BTreeMap<String, String> {
            BTreeMap::new()
        }
        fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
            (self.0)(ctx)
        }
    }

    fn task<F>(body: F) -> Box<dyn Task>
    where
        F: FnMut(&JobContext) -> Result<JobResult, Cancelled> + Send + 'static,
    {
        Box::new(TestTask(body))
    }

    fn engine(dir: &Path) -> (JobEngine, mpsc::Receiver<JobRecord>, mpsc::Receiver<()>) {
        let (tx, finished) = mpsc::channel();
        let (quit_tx, quit) = mpsc::channel();
        let tx = Mutex::new(tx);
        let notify = Box::new(move |e: JobsEvent| {
            if let Some(r) = e.finished {
                let _ = lock(&tx).send(r);
            }
        });
        let engine = JobEngine::start(dir.to_path_buf(), notify, move || {
            let _ = quit_tx.send(());
        });
        (engine, finished, quit)
    }

    const WAIT: Duration = Duration::from_secs(10);

    #[test]
    fn clears_everything_but_not_during_a_job() {
        let t = TempDir::new();
        let (engine, finished, _quit) = engine(t.path());
        let made = t.file("made.txt", "x");
        let output = made.clone();
        engine.submit(task(move |_| Ok(JobResult { outputs: vec![output.clone()], ..Default::default() })));
        finished.recv_timeout(WAIT).unwrap();
        while !engine.is_idle() {
            thread::yield_now();
        }
        t.file("history.json.broken", "a name");
        t.file("jobs/old/half.pdf", "x");
        assert_eq!((engine.history().len(), engine.recents().len(), engine.temporary().len()), (1, 1, 2));

        let id = engine.submit(task(|ctx| loop {
            ctx.check_cancelled()?;
            thread::yield_now();
        }));
        assert!(!engine.clear_all());
        assert_eq!(engine.recents().len(), 1);
        engine.cancel(&id);
        finished.recv_timeout(WAIT).unwrap();
        while !engine.is_idle() {
            thread::yield_now();
        }
        assert!(engine.clear_all());
        assert_eq!((engine.history().len(), engine.recents().len(), engine.temporary().len()), (0, 0, 0));
        assert!(made.exists(), "files of the user stay");
    }

    #[test]
    fn runs_and_remembers() {
        let t = TempDir::new();
        let out = t.file("out.txt", "x");
        let (engine, finished, _quit) = engine(&t.dir("data"));
        let seen = Arc::new(Mutex::new(PathBuf::new()));
        let (o, s) = (out.clone(), seen.clone());
        engine.submit(task(move |ctx: &JobContext| {
            fs::write(ctx.workspace.join("tmp"), "x").unwrap();
            *lock(&s) = ctx.workspace.to_path_buf();
            Ok(JobResult { outputs: vec![o.clone()], errors: vec![] })
        }));
        assert_eq!(finished.recv_timeout(WAIT).unwrap().state, JobState::Done);
        assert!(!lock(&seen).exists(), "the workspace is deleted");
        assert!(engine.is_idle());
        assert_eq!(engine.recents(), std::slice::from_ref(&out));
        assert_eq!(engine.history().len(), 1);
        engine.clear_history();
        assert!(engine.history().is_empty() && out.exists());
    }

    #[test]
    fn a_panic_fails_only_its_own_job() {
        let t = TempDir::new();
        let (engine, finished, _quit) = engine(t.path());
        engine.submit(task(|_: &JobContext| panic!("test")));
        engine.submit(task(|_: &JobContext| Ok(JobResult::default())));
        assert_eq!(finished.recv_timeout(WAIT).unwrap().state, JobState::Failed);
        assert_eq!(finished.recv_timeout(WAIT).unwrap().state, JobState::Done);
    }

    #[test]
    fn cancels_running_and_queued_jobs_then_quits() {
        let t = TempDir::new();
        let (engine, finished, quit) = engine(t.path());
        let (started_tx, started) = mpsc::channel();
        engine.submit(task(move |ctx: &JobContext| {
            let _ = started_tx.send(());
            loop {
                ctx.check_cancelled()?;
                thread::sleep(Duration::from_millis(5));
            }
        }));
        engine.submit(task(|_: &JobContext| panic!("must not run")));
        started.recv_timeout(WAIT).unwrap();
        assert_eq!(engine.active().len(), 2);
        assert!(engine.cancel_all_and_quit());
        for _ in 0..2 {
            assert_eq!(finished.recv_timeout(WAIT).unwrap().state, JobState::Cancelled);
        }
        quit.recv_timeout(WAIT).unwrap();
    }

    #[test]
    fn a_job_that_was_cut_off_shows_as_failed() {
        let t = TempDir::new();
        let record = r#"[{"id":"1","kind":"copy","inputs":[],"options":{},"state":"running",
            "createdAt":1,"finishedAt":0,"outputs":[],"errors":[]}]"#;
        t.file("history.json", record);
        let (engine, _finished, _quit) = engine(t.path());
        let history = engine.history();
        assert_eq!(history[0].state, JobState::Failed);
        assert_eq!(history[0].errors[0].code, "interrupted");
    }
}
