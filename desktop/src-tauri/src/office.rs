//! Office files to PDF, and to the other formats of their family (Word, Excel, PowerPoint), with
//! the LibreOffice that is installed on this computer. It runs with settings of its own, so it
//! neither changes those of the user nor needs their LibreOffice closed. Nothing is edited: each
//! file is only opened and saved again in the other format.

use crate::{
    formats::{Format, Registry},
    installed,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    outputs::{self, Stop},
    system,
};
use serde::Serialize;
use std::{
    collections::BTreeMap,
    env,
    ffi::OsString,
    fs::{self, File},
    io::{self, BufRead, BufReader},
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    thread,
    time::Duration,
};

/// Documents may come from anywhere: no macros, and nothing that they link to is fetched.
const SETTINGS: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<oor:items xmlns:oor="http://openoffice.org/2001/registry" xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
<item oor:path="/org.openoffice.Office.Common/Security/Scripting"><prop oor:name="MacroSecurityLevel" oor:op="fuse"><value>3</value></prop></item>
<item oor:path="/org.openoffice.Office.Common/Security/Scripting"><prop oor:name="DisableMacrosExecution" oor:op="fuse"><value>true</value></prop></item>
<item oor:path="/org.openoffice.Office.Common/Security/Scripting"><prop oor:name="BlockUntrustedRefererLinks" oor:op="fuse"><value>true</value></prop></item>
</oor:items>
"#;

/// Where LibreOffice is, if it is installed.
pub fn program() -> Option<PathBuf> {
    let on_path = || installed::find("soffice").or_else(|| installed::find("libreoffice"));
    candidates().into_iter().find(|p| p.is_file()).or_else(on_path)
}

#[cfg(windows)]
fn candidates() -> Vec<PathBuf> {
    ["ProgramW6432", "ProgramFiles", "ProgramFiles(x86)"]
        .iter()
        .filter_map(env::var_os)
        .map(|dir| Path::new(&dir).join(r"LibreOffice\program\soffice.exe"))
        .collect()
}

#[cfg(target_os = "macos")]
fn candidates() -> Vec<PathBuf> {
    let app = "Applications/LibreOffice.app/Contents/MacOS/soffice";
    let home = env::var_os("HOME").map(|home| Path::new(&home).join(app));
    [Some(Path::new("/").join(app)), home].into_iter().flatten().collect()
}

#[cfg(all(unix, not(target_os = "macos")))]
fn candidates() -> Vec<PathBuf> {
    let path = env::var_os("PATH").unwrap_or_default();
    let mut found: Vec<PathBuf> = env::split_paths(&path)
        // The Snap version cannot read the folder that FileKit works in.
        .filter(|dir| dir.is_absolute() && !dir.starts_with("/snap") && !dir.starts_with("/var/lib/snapd"))
        .flat_map(|dir| ["soffice", "libreoffice"].map(|name| dir.join(name)))
        .collect();
    // The packages from libreoffice.org go here, one folder for each version.
    let mut own: Vec<PathBuf> = fs::read_dir("/opt")
        .into_iter()
        .flatten()
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().starts_with("libreoffice"))
        .map(|e| e.path().join("program/soffice"))
        .collect();
    own.sort();
    found.extend(own.into_iter().rev());
    found
}

/// The order of the targets in the dialog: the usual formats first.
const ORDER: &[&str] = &["docx", "xlsx", "pptx", "odt", "ods", "odp", "doc", "xls", "ppt", "rtf", "csv"];

/// The LibreOffice filter that writes a format. CSV is UTF-8, with commas and quotes.
fn filter(id: &str) -> Option<&'static str> {
    Some(match id {
        "pdf" => "pdf",
        "docx" => "docx:MS Word 2007 XML",
        "doc" => "doc:MS Word 97",
        "odt" => "odt:writer8",
        "rtf" => "rtf:Rich Text Format",
        "xlsx" => "xlsx:Calc MS Excel 2007 XML",
        "xls" => "xls:MS Excel 97",
        "ods" => "ods:calc8",
        "csv" => "csv:Text - txt - csv (StarCalc):44,34,76",
        "pptx" => "pptx:Impress MS PowerPoint 2007 XML",
        "ppt" => "ppt:MS PowerPoint 97",
        "odp" => "odp:impress8",
        _ => return None,
    })
}

#[derive(Debug, Serialize)]
pub struct Target {
    pub id: String,
    pub name: String,
    pub warnings: Vec<&'static str>,
}

/// The Office formats that every one of `paths` can become: those of its own family. Empty if one
/// of them is not an Office file, or if they are of different families (a letter and a table).
pub fn targets(paths: &[PathBuf]) -> Vec<Target> {
    let registry = Registry::get();
    let format = |p: &PathBuf| registry.format_of(&outputs::file_name(p)).filter(|f| f.kind == "office");
    let Some(sources) = paths.iter().map(format).collect::<Option<Vec<_>>>() else {
        return Vec::new();
    };
    let mut targets: Vec<Target> = registry
        .common_targets(&sources)
        .into_iter()
        .filter(|(f, routes)| f.kind == "office" && routes.iter().all(|r| r.edges.len() == 1))
        .map(|(f, _)| Target {
            id: f.id.clone(),
            name: f.name.clone(),
            warnings: vec![if f.id == "csv" { "first_sheet" } else { "layout" }],
        })
        .collect();
    targets.sort_by_key(|t| ORDER.iter().position(|id| *id == t.id));
    targets
}

/// Office files to `to`: "pdf", or a format of their own family.
pub struct OfficeTask {
    pub sources: Vec<PathBuf>,
    pub to: String,
}

impl Task for OfficeTask {
    fn kind(&self) -> &'static str {
        if self.to == "pdf" {
            "office_to_pdf"
        } else {
            "office_convert"
        }
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        if self.to == "pdf" {
            BTreeMap::new()
        } else {
            BTreeMap::from([("to".into(), self.to.clone())])
        }
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.sources.len();
        for (index, source) in self.sources.iter().enumerate() {
            let name = outputs::file_name(source);
            ctx.report(Progress {
                file_index: index,
                file_count: count,
                file_name: name.clone(),
                overall: index as f64 / count as f64,
            });
            match one(source, &name, &self.to, ctx) {
                Ok(output) => result.outputs.push(output),
                Err(Stop::Problem(code, detail)) => result.errors.push(JobError::new(name, code, detail)),
                Err(Stop::Cancelled) => {
                    result.outputs.iter().for_each(|o| drop(fs::remove_file(o)));
                    return Err(Cancelled);
                }
            }
        }
        Ok(result)
    }
}

/// The format to write, if `from` can become it in one step.
fn target<'a>(registry: &'a Registry, from: &Format, to: &str) -> Result<(&'a Format, &'static str), Stop> {
    if from.id == to {
        return Err(Stop::code("same_format"));
    }
    let direct = registry.routes_from(&from.id).into_iter().any(|r| r.to == to && r.edges.len() == 1);
    let format = registry.format(to).filter(|_| direct);
    format.zip(filter(to)).ok_or(Stop::code("no_route"))
}

fn one(source: &Path, name: &str, to: &str, ctx: &JobContext) -> Result<PathBuf, Stop> {
    ctx.check_cancelled()?;
    let registry = Registry::get();
    let format = registry.format_of(name).filter(|f| f.kind == "office");
    let format = format.ok_or(Stop::code("not_office"))?;
    let (to, filter) = target(registry, format, to)?;
    let extension = to.extensions.first().ok_or(Stop::code("no_route"))?;
    let program = program().ok_or(Stop::code("office_missing"))?;
    let (profile, files) = (ctx.workspace.join("profile"), ctx.workspace.join("files"));
    if !profile.exists() {
        fs::create_dir_all(profile.join("user"))?;
        fs::write(profile.join("user").join("registrymodifications.xcu"), SETTINGS)?;
    }
    // LibreOffice gets a copy: it puts a lock file next to what it opens.
    let (copy, out) = (files.join(name), files.join("out"));
    fs::create_dir_all(&out)?;
    let made = copy_file(source, &copy).and_then(|()| {
        let mut command = Command::new(program);
        let mut own = OsString::from("-env:UserInstallation=");
        own.push(file_url(&profile));
        command.arg(own).args(["--headless", "--norestore", "--nologo", "--convert-to", filter]);
        if format.id == "csv" {
            command.arg(format!("--infilter=CSV:{},34,76", separator(&copy)?)); // " and UTF-8
        }
        command.arg("--outdir").arg(&out).arg(&copy);
        run(command, ctx)?;
        // It says "OK" even if it could not open the file.
        let mut made = fs::read_dir(&out)?.flatten().map(|e| e.path());
        let made = made.find(|p| p.extension().is_some_and(|e| e.eq_ignore_ascii_case(extension)));
        let made = made.ok_or(Stop::code("office_unreadable"))?;
        let result = format!("{} (converted).{extension}", outputs::stem(source));
        outputs::create_at(source, &result, |target| copy_file(&made, target))
    });
    // A long batch should not fill the drive. Windows needs a moment after a program was stopped.
    for _ in 0..20 {
        if fs::remove_dir_all(&files).is_ok() || !files.exists() {
            break;
        }
        thread::sleep(Duration::from_millis(100));
    }
    made
}

/// Unlike `fs::copy`, a read-only file does not make a read-only copy.
fn copy_file(from: &Path, to: &Path) -> Result<(), Stop> {
    io::copy(&mut File::open(from)?, &mut File::create(to)?)?;
    Ok(())
}

/// The character that separates the columns, as a number: the one the first line has most of.
fn separator(csv: &Path) -> Result<u8, Stop> {
    let mut line = Vec::new();
    BufReader::new(File::open(csv)?).read_until(b'\n', &mut line)?;
    let count = |c: u8| line.iter().filter(|b| **b == c).count();
    // The last of equal ones wins, so a comma if there is none.
    Ok(b"\t;,".iter().copied().max_by_key(|c| count(*c)).unwrap_or(b','))
}

/// "file:///home/a%20b" for a full path.
fn file_url(path: &Path) -> String {
    let path = path.to_string_lossy().replace('\\', "/");
    let mut url = String::from(if path.starts_with('/') { "file://" } else { "file:///" });
    for byte in path.bytes() {
        if byte.is_ascii_alphanumeric() || b"/:-._~".contains(&byte) {
            url.push(byte.into());
        } else {
            url.push_str(&format!("%{byte:02X}"));
        }
    }
    url
}

fn run(mut command: Command, ctx: &JobContext) -> Result<(), Stop> {
    command.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
    system::separate(&mut command);
    #[cfg(unix)]
    std::os::unix::process::CommandExt::process_group(&mut command, 0);
    let mut child = command.spawn()?;
    loop {
        if child.try_wait()?.is_some() {
            return Ok(());
        }
        if let Err(cancelled) = ctx.check_cancelled() {
            stop(&mut child);
            return Err(cancelled.into());
        }
        thread::sleep(Duration::from_millis(100));
    }
}

/// `soffice` only starts the program that does the work, so both have to end.
fn stop(child: &mut Child) {
    #[cfg(unix)]
    // SAFETY: it only sends a signal, to the group that `run` made for this child, which has not
    // been waited for yet.
    unsafe {
        libc::kill(-(child.id() as libc::pid_t), libc::SIGKILL);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        let mut kill = Command::new("taskkill");
        kill.args(["/T", "/F", "/PID", &child.id().to_string()]).creation_flags(0x0800_0000); // no console
        let _ = kill.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).status();
    }
    let _ = child.kill();
    let _ = child.wait();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;
    use std::{
        net::TcpListener,
        sync::atomic::{AtomicBool, Ordering},
        time::Instant,
    };

    /// CI has LibreOffice on every system; elsewhere the tests that need it do nothing.
    fn installed() -> bool {
        let found = program().is_some();
        assert!(found || env::var_os("FILEKIT_NEEDS_OFFICE").is_none(), "no LibreOffice");
        found
    }

    fn run(t: &TempDir, sources: &[&PathBuf]) -> JobResult {
        convert(t, sources, "pdf")
    }

    fn convert(t: &TempDir, sources: &[&PathBuf], to: &str) -> JobResult {
        let sources = sources.iter().map(|p| p.to_path_buf()).collect();
        let mut task = OfficeTask { sources, to: to.into() };
        // A space and other letters, as in the names of users.
        let workspace = t.dir("work é");
        task.run(&JobContext::for_test(&workspace, &AtomicBool::new(false), &|_| {})).unwrap()
    }

    fn codes(result: &JobResult) -> Vec<(&str, &str)> {
        result.errors.iter().map(|e| (e.file.as_str(), e.code.as_str())).collect()
    }

    #[test]
    fn writes_urls() {
        let (path, url) = if cfg!(windows) {
            (r"C:\Users\Zoë B\x", "file:///C:/Users/Zo%C3%AB%20B/x")
        } else {
            ("/home/Zoë B/x", "file:///home/Zo%C3%AB%20B/x")
        };
        assert_eq!(file_url(Path::new(path)), url);
    }

    #[test]
    fn finds_the_separator() {
        let t = TempDir::new();
        for (line, found) in
            [("a;b,5;c\n1,1,1,1", b';'), ("a,b", b','), ("a\tb", b'\t'), ("a", b','), ("", b',')]
        {
            assert_eq!(separator(&t.file("a.csv", line)).unwrap(), found, "{line:?}");
        }
    }

    #[test]
    fn makes_pdfs_and_goes_on_after_a_bad_file() {
        if !installed() {
            return;
        }
        let t = TempDir::new();
        let letter = t.file("-my létter %20.rtf", r"{\rtf1\ansi First page\page Second page}");
        let table = t.file("table.csv", "a;b\n1;2\n");
        let (bad, text) = (t.file("bad.docx", "PK\u{3}\u{4} broken"), t.file("c.png", "x"));
        let result = run(&t, &[&letter, &bad, &text, &table]);
        let names = ["-my létter %20 (converted).pdf", "table (converted).pdf"];
        assert_eq!(result.outputs, names.map(|n| t.path().join(n)), "{:?}", codes(&result));
        assert_eq!(codes(&result), [("bad.docx", "office_unreadable"), ("c.png", "not_office")]);
        let pages = |path: &Path| lopdf::Document::load(path).unwrap().get_pages().len();
        assert_eq!((pages(&result.outputs[0]), pages(&result.outputs[1])), (2, 1));
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 7); // no lock files or half files
    }

    #[test]
    fn fetches_nothing() {
        if !installed() {
            return;
        }
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        server.set_nonblocking(true).unwrap();
        let t = TempDir::new();
        let page = r#"<?xml version="1.0" encoding="UTF-8"?>
<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0" xmlns:svg="urn:oasis:names:tc:opendocument:xmlns:svg-compatible:1.0" xmlns:xlink="http://www.w3.org/1999/xlink" office:version="1.2" office:mimetype="application/vnd.oasis.opendocument.text">
<office:body><office:text><text:p>Hello<draw:frame text:anchor-type="as-char" svg:width="2cm" svg:height="2cm"><draw:image xlink:href="URL" xlink:type="simple" xlink:show="embed" xlink:actuate="onLoad"/></draw:frame></text:p></office:text></office:body></office:document>"#;
        let url = format!("http://{}/a.png", server.local_addr().unwrap());
        let source = t.file("a.odt", &page.replace("URL", &url));
        let result = run(&t, &[&source]);
        assert_eq!(result.outputs.len(), 1, "{:?}", codes(&result));
        assert!(server.accept().is_err(), "it asked for the picture");
    }

    #[test]
    fn stops_when_cancelled() {
        if !installed() {
            return;
        }
        let t = TempDir::new();
        let source = t.file("a.rtf", r"{\rtf1 Hello}");
        let (cancelled, workspace, begun) = (AtomicBool::new(false), t.dir("work"), Instant::now());
        thread::scope(|s| {
            s.spawn(|| {
                thread::sleep(Duration::from_millis(300));
                cancelled.store(true, Ordering::Relaxed);
            });
            let mut task = OfficeTask { sources: vec![source.clone()], to: "odt".into() };
            assert!(task.run(&JobContext::for_test(&workspace, &cancelled, &|_| {})).is_err());
        });
        assert!(begun.elapsed() < Duration::from_secs(20));
        assert!(!workspace.join("files").exists());
        assert!(!t.path().join("a (converted).odt").exists());
    }

    fn ids(names: &[&str]) -> Vec<String> {
        targets(&names.iter().map(PathBuf::from).collect::<Vec<_>>()).into_iter().map(|t| t.id).collect()
    }

    #[test]
    fn offers_the_formats_of_the_same_family() {
        assert_eq!(ids(&["a.docx"]), ["odt", "doc", "rtf"]);
        assert_eq!(ids(&["a.docx", "b.RTF"]), ["docx", "odt", "doc", "rtf"]);
        assert_eq!(ids(&["a.csv"]), ["xlsx", "ods", "xls"]);
        assert_eq!(ids(&["a.ppt", "b.odp"]), ["pptx", "odp", "ppt"]);
        assert!(ids(&["a.docx", "b.xlsx"]).is_empty(), "a letter and a table");
        assert!(ids(&["a.docx", "b.pdf"]).is_empty());
        let csv = targets(&[PathBuf::from("a.xlsx")]).into_iter().find(|t| t.id == "csv").unwrap();
        assert_eq!(csv.warnings, ["first_sheet"]);
    }

    #[test]
    fn every_target_has_a_filter() {
        let registry = Registry::get();
        for from in ["docx", "doc", "odt", "rtf", "xlsx", "xls", "ods", "csv", "pptx", "ppt", "odp"] {
            let format = registry.format(from).unwrap();
            assert!(target(registry, format, "pdf").is_ok(), "{from} to PDF");
            for to in ids(&[format!("a.{from}").as_str()]) {
                assert!(target(registry, format, &to).is_ok(), "{from} to {to}");
            }
            assert!(matches!(target(registry, format, from), Err(Stop::Problem("same_format", _))));
        }
        let word = registry.format("docx").unwrap();
        assert!(matches!(target(registry, word, "xlsx"), Err(Stop::Problem("no_route", _))));
    }

    /// The text of one part of a ZIP-based document, such as `content.xml`.
    fn part(path: &Path, name: &str) -> String {
        let mut zip = zip::ZipArchive::new(File::open(path).unwrap()).unwrap();
        io::read_to_string(zip.by_name(name).unwrap()).unwrap()
    }

    /// A small presentation. LibreOffice packs it from flat XML itself: older versions (7.3) do
    /// not open an ODP that another program zipped.
    fn presentation(t: &TempDir) -> PathBuf {
        let flat = t.file("flat/slides.fodp", r#"<?xml version="1.0" encoding="UTF-8"?>
<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:style="urn:oasis:names:tc:opendocument:xmlns:style:1.0" xmlns:fo="urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:svg="urn:oasis:names:tc:opendocument:xmlns:svg-compatible:1.0" office:version="1.2" office:mimetype="application/vnd.oasis.opendocument.presentation">
<office:automatic-styles><style:page-layout style:name="PM1"><style:page-layout-properties fo:page-width="28cm" fo:page-height="15.75cm" style:print-orientation="landscape"/></style:page-layout></office:automatic-styles>
<office:master-styles><style:master-page style:name="Default" style:page-layout-name="PM1"/></office:master-styles>
<office:body><office:presentation><draw:page draw:name="One" draw:master-page-name="Default"><draw:frame svg:x="2cm" svg:y="2cm" svg:width="20cm" svg:height="3cm"><draw:text-box><text:p>Slide words</text:p></draw:text-box></draw:frame></draw:page></office:presentation></office:body></office:document>"#);
        let pack = |flat: &Path, out: &Path| {
            let mut own = OsString::from("-env:UserInstallation=");
            own.push(file_url(&t.dir("flat-profile")));
            let said = Command::new(program().unwrap())
                .arg(own)
                .args(["--headless", "--norestore", "--convert-to", "odp:impress8", "--outdir"])
                .arg(out)
                .arg(flat)
                .stdin(Stdio::null())
                .output()
                .unwrap();
            let text = |b: &[u8]| String::from_utf8_lossy(b).into_owned();
            format!("{:?}, {}, {}", said.status, text(&said.stdout), text(&said.stderr))
        };
        let said = pack(&flat, t.path());
        let path = t.path().join("slides.odp");
        if !path.is_file() {
            // The same without anything on the page: does this LibreOffice open presentations at all?
            let empty = t.file("empty/empty.fodp", r#"<?xml version="1.0" encoding="UTF-8"?>
<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0" office:version="1.2" office:mimetype="application/vnd.oasis.opendocument.presentation">
<office:body><office:presentation><draw:page draw:name="One"/></office:presentation></office:body></office:document>"#);
            let also = pack(&empty, &t.path().join("empty"));
            let made = t.path().join("empty/empty.odp").is_file();
            panic!("LibreOffice could not make the presentation: {said}\nAn empty one: made {made}, {also}");
        }
        let _ = fs::remove_dir_all(t.path().join("flat-profile"));
        path
    }

    #[test]
    fn converts_within_each_family() {
        if !installed() {
            return;
        }
        let t = TempDir::new();
        let letter = t.file("létter.rtf", r"{\rtf1\ansi Dear reader}");
        let result = convert(&t, &[&letter], "docx");
        assert_eq!(result.outputs, [t.path().join("létter (converted).docx")], "{:?}", codes(&result));
        assert!(part(&result.outputs[0], "word/document.xml").contains("Dear reader"));
        let result = convert(&t, &[&result.outputs[0]], "odt");
        assert!(part(&result.outputs[0], "content.xml").contains("Dear reader"), "{:?}", codes(&result));

        // Semicolons in, commas out, and the letters stay UTF-8.
        let table = t.file("table.csv", "name;city\nZoë;Bandung\n");
        let result = convert(&t, &[&table], "xlsx");
        assert_eq!(result.outputs, [t.path().join("table (converted).xlsx")], "{:?}", codes(&result));
        let result = convert(&t, &[&result.outputs[0]], "csv");
        let csv = fs::read_to_string(&result.outputs[0]).unwrap();
        assert_eq!(csv.lines().collect::<Vec<_>>(), ["name,city", "Zoë,Bandung"]);

        let slides = presentation(&t);
        let result = convert(&t, &[&slides], "pptx");
        assert_eq!(result.outputs, [t.path().join("slides (converted).pptx")], "{:?}", codes(&result));
        assert!(part(&result.outputs[0], "ppt/slides/slide1.xml").contains("Slide words"));
    }

    #[test]
    fn a_batch_goes_on_after_files_it_cannot_convert() {
        if !installed() {
            return;
        }
        let t = TempDir::new();
        let (one, two) = (t.file("one.rtf", r"{\rtf1 One}"), t.file("two.rtf", r"{\rtf1 Two}"));
        let (same, sheet) = (t.file("same.odt", "x"), t.file("sheet.csv", "a,b\n"));
        let bad = t.file("bad.docx", "PK\u{3}\u{4} broken");
        let result = convert(&t, &[&one, &same, &sheet, &bad, &two], "odt");
        let names = ["one (converted).odt", "two (converted).odt"].map(|n| t.path().join(n));
        assert_eq!(result.outputs, names);
        let expected =
            [("same.odt", "same_format"), ("sheet.csv", "no_route"), ("bad.docx", "office_unreadable")];
        assert_eq!(codes(&result), expected);
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 8); // no lock files or half files
    }
}
