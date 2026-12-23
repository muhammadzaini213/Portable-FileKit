//! The conversation after both sides proved themselves (spec/TRANSFER.md#messages). The same as
//! `Wire.kt` of the Transfer plugin.

use crate::{Problem, Sha256};
use std::io::{self, Read, Write};

pub const MOST_FILES: usize = 10_000;
pub const MOST_PATH: usize = 1024;
const MOST_DEVICE: usize = 80;
const CHUNK: usize = 128 * 1024;
const FAILED: u32 = u32::MAX;

/// One file on offer. `path` is relative, with "/" between folders.
#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    pub path: String,
    pub size: u64,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Offer {
    pub device: String,
    pub items: Vec<Item>,
}

/// Where the files to send come from.
pub trait Outbox {
    fn offer(&self) -> &Offer;
    /// An error means that the file cannot be read any more; the others still go.
    fn open(&mut self, index: usize) -> io::Result<Box<dyn Read>>;
    fn moved(&mut self, bytes: u64);
}

/// Where received files go.
pub trait Inbox {
    /// Asks the person.
    fn accept(&mut self, offer: &Offer) -> bool;
    /// An error (no room, the folder is gone) ends the transfer.
    fn create(&mut self, index: usize) -> io::Result<Box<dyn Write>>;
    /// `whole`: every byte came and the checksum fits. Otherwise the piece has to be thrown away.
    fn finish(&mut self, index: usize, whole: bool) -> io::Result<()>;
    fn moved(&mut self, bytes: u64);
}

fn put_text(out: &mut impl Write, text: &str, most: usize) -> Result<(), Problem> {
    let size = u16::try_from(text.len()).ok().filter(|n| usize::from(*n) <= most);
    let size = size.ok_or_else(|| Problem::new("name_too_long", text))?;
    out.write_all(&size.to_be_bytes())?;
    Ok(out.write_all(text.as_bytes())?)
}

fn number<const N: usize>(input: &mut impl Read) -> io::Result<[u8; N]> {
    let mut bytes = [0; N];
    input.read_exact(&mut bytes)?;
    Ok(bytes)
}

fn text(input: &mut impl Read, most: usize) -> Result<String, Problem> {
    let size = usize::from(u16::from_be_bytes(number(input)?));
    if size > most {
        return Err(Problem::new("protocol", "a text is too long"));
    }
    let mut bytes = vec![0; size];
    input.read_exact(&mut bytes)?;
    String::from_utf8(bytes).map_err(|_| Problem::new("protocol", "not UTF-8"))
}

/// Returns how many files arrived whole.
pub fn send(link: &mut (impl Read + Write), outbox: &mut dyn Outbox) -> Result<u32, Problem> {
    let offer = outbox.offer().clone();
    if offer.items.is_empty() || offer.items.len() > MOST_FILES {
        return Err(Problem::code("too_many_files"));
    }
    let mut head = Vec::new();
    let device: String = offer.device.chars().take(20).collect();
    put_text(&mut head, &device, MOST_DEVICE)?;
    head.extend((offer.items.len() as u32).to_be_bytes());
    for item in &offer.items {
        put_text(&mut head, &item.path, MOST_PATH)?;
        head.extend(item.size.to_be_bytes());
    }
    link.write_all(&head)?;
    link.flush()?;
    if number::<1>(link)? != [0] {
        return Err(Problem::code("refused"));
    }
    let mut chunk = vec![0; CHUNK + 4];
    for (index, item) in offer.items.iter().enumerate() {
        let mut hash = Sha256::new();
        let mut left = item.size;
        let mut whole = false;
        // The other side expects exactly the size on offer; a file that changed is not sent.
        if let Ok(mut file) = outbox.open(index) {
            loop {
                let want = left.min(CHUNK as u64) as usize;
                if want == 0 {
                    whole = matches!(file.read(&mut [0; 1]), Ok(0));
                    break;
                }
                let n = match file.read(&mut chunk[4..4 + want]) {
                    Ok(0) => break,
                    Ok(n) => n,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(_) => break,
                };
                hash.update(&chunk[4..4 + n]);
                chunk[..4].copy_from_slice(&(n as u32).to_be_bytes());
                link.write_all(&chunk[..4 + n])?;
                left -= n as u64;
                outbox.moved(n as u64);
            }
        }
        if whole {
            link.write_all(&0u32.to_be_bytes())?;
            link.write_all(&hash.finish())?;
        } else {
            link.write_all(&FAILED.to_be_bytes())?;
        }
    }
    link.flush()?;
    Ok(u32::from_be_bytes(number(link)?))
}

pub fn read_offer(input: &mut impl Read) -> Result<Offer, Problem> {
    let device = text(input, MOST_DEVICE)?;
    let count = u32::from_be_bytes(number(input)?) as usize;
    if count == 0 || count > MOST_FILES {
        return Err(Problem::new("protocol", "too many files"));
    }
    let mut total = 0u64;
    let mut items = Vec::new();
    for _ in 0..count {
        let path = text(input, MOST_PATH)?;
        let size = u64::from_be_bytes(number(input)?);
        total = total
            .checked_add(size)
            .filter(|t| *t <= i64::MAX as u64)
            .ok_or(Problem::new("protocol", "too large"))?;
        items.push(Item { path, size });
    }
    Ok(Offer { device, items })
}

/// Returns how many files arrived whole.
pub fn receive(link: &mut (impl Read + Write), inbox: &mut dyn Inbox) -> Result<u32, Problem> {
    let offer = read_offer(link)?;
    let accepted = inbox.accept(&offer);
    link.write_all(&[u8::from(!accepted)])?;
    link.flush()?;
    if !accepted {
        return Err(Problem::code("refused_here"));
    }
    let mut chunk = vec![0; CHUNK];
    let mut whole = 0;
    for (index, item) in offer.items.iter().enumerate() {
        let mut file = inbox.create(index)?;
        let got = receive_one(link, &mut file, item, &mut chunk, inbox);
        drop(file);
        let good = matches!(got, Ok(true));
        inbox.finish(index, good)?;
        got?;
        whole += u32::from(good);
    }
    link.write_all(&whole.to_be_bytes())?;
    link.flush()?;
    Ok(whole)
}

fn receive_one(
    link: &mut impl Read,
    file: &mut Box<dyn Write>,
    item: &Item,
    chunk: &mut [u8],
    inbox: &mut dyn Inbox,
) -> Result<bool, Problem> {
    let mut hash = Sha256::new();
    let mut left = item.size;
    loop {
        let size = u32::from_be_bytes(number(link)?);
        if size == FAILED {
            return Ok(false);
        }
        if size == 0 {
            let said: [u8; 32] = number(link)?;
            file.flush()?;
            return Ok(left == 0 && said == hash.finish());
        }
        // Never more than was agreed to, whatever the other side says.
        if size as usize > chunk.len() || u64::from(size) > left {
            return Err(Problem::new("protocol", "a piece is too large"));
        }
        let piece = &mut chunk[..size as usize];
        link.read_exact(piece)?;
        hash.update(piece);
        file.write_all(piece)?;
        left -= u64::from(size);
        inbox.moved(u64::from(size));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn offer(count: u32, items: &[(&[u8], u64)]) -> Vec<u8> {
        let mut bytes = vec![0, 1, b'x'];
        bytes.extend(count.to_be_bytes());
        for (path, size) in items {
            bytes.extend((path.len() as u16).to_be_bytes());
            bytes.extend(*path);
            bytes.extend(size.to_be_bytes());
        }
        bytes
    }

    #[test]
    fn an_offer_that_lies_is_refused() {
        assert!(read_offer(&mut &offer(1, &[(b"a", 5)])[..]).is_ok());
        for bad in [
            offer(0, &[]),
            offer(u32::MAX, &[(b"a", 5)]),
            offer(2, &[(b"a", u64::MAX), (b"b", 1)]),
            offer(2, &[(b"a", i64::MAX as u64), (b"b", 1)]),
            offer(1, &[(b"\xff\xfe", 5)]),
            offer(1, &[(&[b'a'; MOST_PATH + 1], 5)]),
            offer(2, &[(b"a", 5)]),
        ] {
            assert!(read_offer(&mut &bad[..]).is_err());
        }
    }

    struct Pipe<'a>(&'a [u8], Vec<u8>);
    impl Read for Pipe<'_> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            self.0.read(buf)
        }
    }
    impl Write for Pipe<'_> {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
            self.1.write(buf)
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    #[derive(Default)]
    struct Seen(Vec<bool>, u64);
    impl Inbox for Seen {
        fn accept(&mut self, _: &Offer) -> bool {
            true
        }
        fn create(&mut self, _: usize) -> io::Result<Box<dyn Write>> {
            Ok(Box::new(io::sink()))
        }
        fn finish(&mut self, _: usize, whole: bool) -> io::Result<()> {
            self.0.push(whole);
            Ok(())
        }
        fn moved(&mut self, bytes: u64) {
            self.1 += bytes;
        }
    }

    #[test]
    fn only_what_was_agreed_to_is_written() {
        let start = offer(1, &[(b"a", 3)]);
        let run = |rest: &[&[u8]]| {
            let bytes = [&start[..], &rest.concat()].concat();
            let mut seen = Seen::default();
            let result = receive(&mut Pipe(&bytes, Vec::new()), &mut seen);
            (result.map_err(|p| p.code), seen.0, seen.1)
        };
        let good = crate::sha256(b"abc");
        assert_eq!(run(&[&[0, 0, 0, 3], b"abc", &[0; 4], &good]), (Ok(1), vec![true], 3));
        // Changed on the way, too short, given up by the sender.
        assert_eq!(run(&[&[0, 0, 0, 3], b"abd", &[0; 4], &good]), (Ok(0), vec![false], 3));
        assert_eq!(run(&[&[0, 0, 0, 2], b"ab", &[0; 4], &crate::sha256(b"ab")]), (Ok(0), vec![false], 2));
        assert_eq!(run(&[&[0, 0, 0, 2], b"ab", &[0xff; 4]]), (Ok(0), vec![false], 2));
        // More than on offer, and a broken connection: nothing is kept.
        assert_eq!(run(&[&[0, 0, 0, 4], b"abcd"]), (Err("protocol"), vec![false], 0));
        assert_eq!(run(&[&[0, 0, 0, 3], b"a"]).1, vec![false]);
    }
}
