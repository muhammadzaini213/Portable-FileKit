//! One side of a transfer on the command line, for android/tests/transfer/run.sh. Not shipped.
//!
//! peer host-send DIR | host-receive DIR   shows a code and waits
//! peer guest DIR CODE                     does what the host does not
//!
//! With FILEKIT_LAN=1 the host listens on the local network, for the app (desktop/tests/ui.sh).
//! FILEKIT_NAME is the name the other device sees.

use filekit_wlan::{connect_to, wire, Code, Host, Inbox, Item, Link, Offer, Outbox, Problem};
use std::{
    env,
    fs::{self, File},
    io::{self, BufWriter, Read, Write},
    net::Ipv4Addr,
    path::PathBuf,
    sync::atomic::AtomicBool,
};

struct Folder(PathBuf, Offer);

impl Outbox for Folder {
    fn offer(&self) -> &Offer {
        &self.1
    }
    fn open(&mut self, index: usize) -> io::Result<Box<dyn Read>> {
        Ok(Box::new(File::open(self.0.join(&self.1.items[index].path))?))
    }
    fn moved(&mut self, _: u64) {}
}

impl Inbox for Folder {
    fn accept(&mut self, offer: &Offer) -> bool {
        self.1 = offer.clone();
        true
    }
    fn create(&mut self, index: usize) -> io::Result<Box<dyn Write>> {
        Ok(Box::new(BufWriter::new(File::create(self.0.join(&self.1.items[index].path))?)))
    }
    fn finish(&mut self, _: usize, whole: bool) -> io::Result<()> {
        assert!(whole);
        Ok(())
    }
    fn moved(&mut self, _: u64) {}
}

fn talk(mut link: Link, folder: PathBuf, sends: bool) -> Result<u32, Problem> {
    let device = env::var("FILEKIT_NAME").unwrap_or_else(|_| "Rust".into());
    let mut offer = Offer { device, items: Vec::new() };
    if sends {
        for entry in fs::read_dir(&folder)? {
            let entry = entry?;
            let path = entry.file_name().to_string_lossy().into_owned();
            offer.items.push(Item { path, size: entry.metadata()?.len() });
        }
        wire::send(&mut link, &mut Folder(folder, offer))
    } else {
        wire::receive(&mut link, &mut Folder(folder, offer))
    }
}

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    let folder = PathBuf::from(&args[1]);
    let done = if args[0] == "guest" {
        let code = Code::parse(&args[2]).expect("a code");
        connect_to(&code, |_| true).and_then(|link| talk(link, folder, !code.host_sends))
    } else {
        let sends = args[0] == "host-send";
        let host = match env::var_os("FILEKIT_LAN") {
            Some(_) => Host::new(sends),
            None => Host::on(&[Ipv4Addr::LOCALHOST], sends, |_| true),
        }
        .expect("a host");
        println!("{}", host.code);
        host.wait(&AtomicBool::new(false)).and_then(|link| talk(link, folder, sends))
    };
    match done {
        Ok(count) => eprintln!("whole {count}"),
        Err(e) => {
            eprintln!("problem {e}");
            std::process::exit(1);
        }
    }
}
