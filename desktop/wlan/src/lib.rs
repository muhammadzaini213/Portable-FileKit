//! Files between two devices on the same network, straight and encrypted (spec/TRANSFER.md).
//!
//! One device waits and shows a code, the other reads it. The code holds the fingerprint of the
//! certificate, so the guest knows the host, and a secret, so the host knows the guest.

mod code;
mod link;
pub mod wire;

pub use code::Code;
pub use link::{connect, connect_to, is_local, lan_addresses, Host, Link, Stopper};
pub use wire::{Inbox, Item, Offer, Outbox};

use rustls::crypto::{hash::Context, ring::cipher_suite::TLS13_AES_128_GCM_SHA256};
use std::{fmt, io};

/// `code` is the reason that FileKit turns into words.
#[derive(Clone, Debug)]
pub struct Problem {
    pub code: &'static str,
    pub detail: String,
}

impl Problem {
    pub fn new(code: &'static str, detail: impl Into<String>) -> Self {
        Self { code, detail: detail.into() }
    }
    pub fn code(code: &'static str) -> Self {
        Self::new(code, "")
    }
}

impl fmt::Display for Problem {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} {}", self.code, self.detail)
    }
}

impl From<io::Error> for Problem {
    fn from(e: io::Error) -> Self {
        let code = match e.kind() {
            io::ErrorKind::StorageFull => "no_space",
            io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock => "silent",
            _ => "broken_off",
        };
        Self::new(code, e.to_string())
    }
}

/// SHA-256 from ring, which TLS needs anyway.
struct Sha256(Box<dyn Context>);

impl Sha256 {
    fn new() -> Self {
        let suite = TLS13_AES_128_GCM_SHA256.tls13().expect("a TLS 1.3 suite");
        Self(suite.common.hash_provider.start())
    }
    fn update(&mut self, bytes: &[u8]) {
        self.0.update(bytes);
    }
    fn finish(self) -> [u8; 32] {
        self.0.finish().as_ref().try_into().expect("32 bytes")
    }
}

fn sha256(bytes: &[u8]) -> [u8; 32] {
    let mut hash = Sha256::new();
    hash.update(bytes);
    hash.finish()
}
