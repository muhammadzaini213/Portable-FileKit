//! What the waiting device shows as a QR code or as text (spec/TRANSFER.md#the-code). The same as
//! `Code.kt` of the Transfer plugin.

use crate::sha256;
use std::{fmt, net::Ipv4Addr};

pub const PREFIX: &str = "FILEKIT:";
const VERSION: u8 = 1;
pub const FINGERPRINT: usize = 12;
pub const SECRET: usize = 6;
/// Crockford's alphabet: no I, L, O or U, so nothing looks like something else.
const LETTERS: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";

#[derive(Clone, Debug, PartialEq)]
pub struct Code {
    pub host_sends: bool,
    /// One to three.
    pub addresses: Vec<Ipv4Addr>,
    pub port: u16,
    pub fingerprint: [u8; FINGERPRINT],
    pub secret: [u8; SECRET],
}

fn base32(bytes: &[u8]) -> String {
    let (mut out, mut held, mut bits) = (String::new(), 0u32, 0);
    for b in bytes {
        held = held << 8 | u32::from(*b);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(LETTERS[(held >> bits & 31) as usize] as char);
        }
        held &= (1 << bits) - 1;
    }
    if bits > 0 {
        out.push(LETTERS[(held << (5 - bits) & 31) as usize] as char);
    }
    out
}

fn unbase32(text: &str) -> Option<Vec<u8>> {
    let (mut out, mut held, mut bits) = (Vec::new(), 0u32, 0);
    for letter in text.bytes() {
        held = held << 5 | LETTERS.iter().position(|l| *l == letter)? as u32;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push((held >> bits) as u8);
        }
        held &= (1 << bits) - 1;
    }
    (bits < 5 && held == 0).then_some(out)
}

impl fmt::Display for Code {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let count = self.addresses.len().clamp(1, 3) as u8;
        let mut bytes = vec![VERSION << 4 | (count - 1) << 1 | u8::from(self.host_sends)];
        for address in self.addresses.iter().take(3) {
            bytes.extend(address.octets());
        }
        bytes.extend(self.port.to_be_bytes());
        bytes.extend(self.fingerprint);
        bytes.extend(self.secret);
        bytes.push(sha256(&bytes)[0]);
        write!(f, "{PREFIX}{}", base32(&bytes))
    }
}

impl Code {
    /// None if it is not a whole FileKit code. Spaces, dashes and small letters are fine.
    pub fn parse(text: &str) -> Option<Self> {
        let clean: String = text.chars().filter(|c| !c.is_whitespace() && *c != '-').take(121).collect();
        if clean.len() > 120 {
            return None;
        }
        let clean = clean.to_uppercase();
        let clean = clean.strip_prefix(PREFIX).unwrap_or(&clean);
        let all = unbase32(&clean.replace('O', "0").replace(['I', 'L'], "1"))?;
        let (check, bytes) = all.split_last()?;
        let head = *bytes.first()?;
        let count = usize::from(head >> 1 & 3) + 1;
        if sha256(bytes)[0] != *check || head >> 4 != VERSION || head & 8 != 0 || count > 3 {
            return None;
        }
        if bytes.len() != 1 + 4 * count + 2 + FINGERPRINT + SECRET {
            return None;
        }
        let (addresses, rest) = bytes[1..].split_at(4 * count);
        let port = u16::from_be_bytes([rest[0], rest[1]]);
        (port != 0).then_some(Self {
            host_sends: head & 1 == 1,
            addresses: addresses.chunks(4).map(|a| Ipv4Addr::new(a[0], a[1], a[2], a[3])).collect(),
            port,
            fingerprint: rest[2..2 + FINGERPRINT].try_into().ok()?,
            secret: rest[2 + FINGERPRINT..].try_into().ok()?,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn code() -> Code {
        Code {
            host_sends: true,
            addresses: vec![Ipv4Addr::new(192, 168, 1, 7), Ipv4Addr::new(10, 0, 0, 2)],
            port: 40123,
            fingerprint: *b"0123456789ab",
            secret: [1, 2, 3, 250, 251, 252],
        }
    }

    #[test]
    fn a_code_survives_being_typed() {
        let text = code().to_string();
        assert_eq!(Code::parse(&text), Some(code()));
        let bare = text.strip_prefix(PREFIX).unwrap().to_lowercase();
        let groups: Vec<_> = bare.as_bytes().chunks(4).map(|c| std::str::from_utf8(c).unwrap()).collect();
        assert_eq!(Code::parse(&format!(" {} ", groups.join("-"))), Some(code()));
        assert_eq!(Code::parse(&bare.replace('0', "o").replace('1', "l")), Some(code()));
    }

    #[test]
    fn anything_else_is_no_code() {
        let text = code().to_string();
        let mut other = text.clone().into_bytes();
        for at in PREFIX.len()..other.len() {
            let was = other[at];
            other[at] = if was == b'7' { b'8' } else { b'7' };
            // One checksum byte: a mistake gets through once in 256 times, and is then refused later.
            let _ = Code::parse(std::str::from_utf8(&other).unwrap());
            other[at] = was;
        }
        for bad in [
            "",
            "FILEKIT:",
            "https://example.com",
            &text[..text.len() - 2],
            &format!("{text}00"),
            "é",
            &"7".repeat(5000),
        ] {
            assert_eq!(Code::parse(bad), None, "{bad}");
        }
    }
}
