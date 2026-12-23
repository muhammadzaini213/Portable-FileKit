//! Finding each other, and the encrypted connection (spec/TRANSFER.md#connecting).

use crate::{
    code::{FINGERPRINT, SECRET},
    sha256, Code, Problem,
};
use rustls::{
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    crypto::{ring, verify_tls12_signature, verify_tls13_signature, CryptoProvider},
    pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime},
    ClientConfig, ClientConnection, ConnectionCommon, DigitallySignedStruct, Error, ServerConfig,
    ServerConnection, SignatureScheme, StreamOwned,
};
use std::{
    io::{self, Read, Write},
    net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket},
    process::Command,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Mutex,
    },
    thread,
    time::{Duration, Instant},
};

const MAGIC: &[u8; 4] = b"FKT1";
const GREETING: Duration = Duration::from_secs(10);
const IDLE: Duration = Duration::from_secs(5 * 60);
const MOST_WRONG: usize = 3;
/// Strangers can hold at most this many places, each for a few seconds.
const PLACES: usize = 4;

// --- The local network -----------------------------------------------------------------

pub fn is_local(address: IpAddr) -> bool {
    matches!(address, IpAddr::V4(a) if a.is_private() || a.is_link_local())
}

/// Cables first, then Wi-Fi. None for what is not the local network.
fn rank(name: &str) -> Option<usize> {
    const NOT_LOCAL: [&str; 9] = ["docker", "br-", "veth", "virbr", "lo", "tun", "tap", "wg", "ppp"];
    const ORDER: [&str; 6] = ["usb", "rndis", "eth", "en", "wlan", "wl"];
    if NOT_LOCAL.iter().any(|n| name.starts_with(n)) || name.starts_with("tailscale") {
        return None;
    }
    Some(ORDER.iter().position(|n| name.starts_with(n)).unwrap_or(ORDER.len()))
}

/// Lines such as "3: wlp2s0    inet 192.168.1.5/24 brd …".
fn addresses_in(said: &str) -> Vec<Ipv4Addr> {
    let mut found: Vec<(usize, Ipv4Addr)> = said
        .lines()
        .filter_map(|line| {
            let mut words = line.split_whitespace().skip(1);
            let name = words.next()?;
            let address = words.skip_while(|w| *w != "inet").nth(1)?.split('/').next()?.parse().ok()?;
            Some((rank(name)?, address))
        })
        .collect();
    found.sort_by_key(|(rank, _)| *rank);
    found.into_iter().map(|(_, address)| address).collect()
}

/// The addresses of this computer in the local network, at most three.
pub fn lan_addresses() -> Vec<Ipv4Addr> {
    let mut found = Vec::new();
    if cfg!(target_os = "linux") {
        if let Ok(said) =
            Command::new("ip").args(["-4", "-o", "addr", "show", "scope", "global", "up"]).output()
        {
            found = addresses_in(&String::from_utf8_lossy(&said.stdout));
        }
    }
    if found.is_empty() {
        // Nothing is sent: connecting a UDP socket only makes the system choose an address.
        let chosen = UdpSocket::bind("0.0.0.0:0").and_then(|s| {
            s.connect("10.255.255.255:1")?;
            s.local_addr()
        });
        if let Ok(SocketAddr::V4(address)) = chosen {
            found.push(*address.ip());
        }
    }
    found.retain(|a| is_local(IpAddr::V4(*a)));
    found.truncate(3);
    found
}

// --- TLS ---------------------------------------------------------------------------------

fn provider() -> Arc<CryptoProvider> {
    // Deprecated in rustls only because ring has no post-quantum algorithms. Android's TLS has none
    // either, so another library would change nothing (spec/TRANSFER.md#limits).
    #[allow(deprecated)]
    let mut provider = ring::default_provider();
    // Fresh keys for every session and an ECDSA certificate, nothing else.
    provider.cipher_suites.retain(|s| !format!("{:?}", s.suite()).contains("ECDHE_RSA"));
    Arc::new(provider)
}

fn failed(e: impl std::fmt::Display) -> Problem {
    Problem::new("failed", e.to_string())
}

/// A key pair and a certificate for one session; both live in memory only.
fn identity() -> Result<(Arc<ServerConfig>, [u8; FINGERPRINT]), Problem> {
    let made = rcgen::generate_simple_self_signed(vec!["filekit".to_string()]).map_err(failed)?;
    let certificate = made.cert.der().clone();
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(made.signing_key.serialize_der()));
    let fingerprint = fingerprint(&certificate);
    let config = ServerConfig::builder_with_provider(provider())
        .with_safe_default_protocol_versions()
        .map_err(failed)?
        .with_no_client_auth()
        .with_single_cert(vec![certificate], key)
        .map_err(failed)?;
    Ok((Arc::new(config), fingerprint))
}

fn fingerprint(certificate: &CertificateDer) -> [u8; FINGERPRINT] {
    sha256(certificate)[..FINGERPRINT].try_into().expect("a part of 32 bytes")
}

/// Trusts exactly the certificate whose fingerprint is in the code.
#[derive(Debug)]
struct Pinned([u8; FINGERPRINT], Arc<CryptoProvider>);

const WRONG_DEVICE: &str = "not the device that made the code";

impl ServerCertVerifier for Pinned {
    fn verify_server_cert(
        &self,
        certificate: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        match fingerprint(certificate) == self.0 {
            true => Ok(ServerCertVerified::assertion()),
            false => Err(Error::General(WRONG_DEVICE.into())),
        }
    }
    // The other device has to hold the key of that certificate, not only a copy of it.
    fn verify_tls12_signature(
        &self,
        message: &[u8],
        certificate: &CertificateDer<'_>,
        signed: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls12_signature(message, certificate, signed, &self.1.signature_verification_algorithms)
    }
    fn verify_tls13_signature(
        &self,
        message: &[u8],
        certificate: &CertificateDer<'_>,
        signed: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(message, certificate, signed, &self.1.signature_verification_algorithms)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.1.signature_verification_algorithms.supported_schemes()
    }
}

enum Stream {
    Host(Box<StreamOwned<ServerConnection, TcpStream>>),
    Guest(Box<StreamOwned<ClientConnection, TcpStream>>),
}

/// An encrypted connection to a device that proved itself.
pub struct Link(Stream);

/// Ends a connection from another thread.
pub struct Stopper(TcpStream);

impl Stopper {
    pub fn stop(&self) {
        let _ = self.0.shutdown(Shutdown::Both);
    }
}

impl Link {
    fn socket(&self) -> &TcpStream {
        match &self.0 {
            Stream::Host(s) => &s.sock,
            Stream::Guest(s) => &s.sock,
        }
    }
    pub fn stopper(&self) -> io::Result<Stopper> {
        self.socket().try_clone().map(Stopper)
    }
    /// How long to wait for the other side.
    pub fn patience(&self, time: Duration) -> io::Result<()> {
        self.socket().set_read_timeout(Some(time))?;
        self.socket().set_write_timeout(Some(time))
    }
}

impl Read for Link {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match &mut self.0 {
            Stream::Host(s) => s.read(buf),
            Stream::Guest(s) => s.read(buf),
        }
    }
}

impl Write for Link {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        match &mut self.0 {
            Stream::Host(s) => s.write(buf),
            Stream::Guest(s) => s.write(buf),
        }
    }
    fn flush(&mut self) -> io::Result<()> {
        match &mut self.0 {
            Stream::Host(s) => s.flush(),
            Stream::Guest(s) => s.flush(),
        }
    }
}

impl Drop for Link {
    fn drop(&mut self) {
        fn bye<D>(connection: &mut ConnectionCommon<D>, socket: &mut TcpStream) {
            connection.send_close_notify();
            let _ = socket.set_write_timeout(Some(Duration::from_secs(1)));
            let _ = connection.write_tls(socket);
        }
        match &mut self.0 {
            Stream::Host(s) => {
                let s = s.as_mut();
                bye(&mut s.conn, &mut s.sock)
            }
            Stream::Guest(s) => {
                let s = s.as_mut();
                bye(&mut s.conn, &mut s.sock)
            }
        }
    }
}

// --- The device that shows the code --------------------------------------------------------

/// Waits for one device that knows the code.
pub struct Host {
    pub code: Code,
    listeners: Vec<TcpListener>,
    config: Arc<ServerConfig>,
    local: fn(IpAddr) -> bool,
}

enum Greeting {
    Right(Link),
    Wrong,
    Nobody,
}

impl Host {
    pub fn new(host_sends: bool) -> Result<Self, Problem> {
        Self::on(&lan_addresses(), host_sends, is_local)
    }

    /// `local` says which devices may knock; tests use this computer itself.
    pub fn on(addresses: &[Ipv4Addr], host_sends: bool, local: fn(IpAddr) -> bool) -> Result<Self, Problem> {
        let (config, fingerprint) = identity()?;
        let mut secret = [0; SECRET];
        getrandom::fill(&mut secret).map_err(failed)?;
        let (mut listeners, mut open, mut port) = (Vec::new(), Vec::new(), 0);
        // Only on the addresses of the local network, not on every one there is.
        for address in addresses {
            if let Ok(listener) = TcpListener::bind((*address, port)) {
                listener.set_nonblocking(true)?;
                port = listener.local_addr()?.port();
                listeners.push(listener);
                open.push(*address);
            }
        }
        if open.is_empty() {
            return Err(Problem::code("no_network"));
        }
        let code = Code { host_sends, addresses: open, port, fingerprint, secret };
        Ok(Self { code, listeners, config, local })
    }

    /// The first device with the right code; the port is closed when this returns.
    pub fn wait(self, cancelled: &AtomicBool) -> Result<Link, Problem> {
        self.wait_for(cancelled, IDLE)
    }

    fn wait_for(self, cancelled: &AtomicBool, most: Duration) -> Result<Link, Problem> {
        let start = Instant::now();
        let (tell, hear) = mpsc::channel();
        let guests: Arc<Mutex<Vec<(Instant, TcpStream)>>> = Arc::default();
        let taken = Arc::new(AtomicBool::new(false));
        let (mut wrong, mut places) = (0, PLACES);
        let result = loop {
            if cancelled.load(Ordering::Relaxed) {
                break Err(Problem::code("cancelled"));
            }
            if start.elapsed() > most {
                break Err(Problem::code("nobody_came"));
            }
            for listener in &self.listeners {
                let Ok((socket, from)) = listener.accept() else { continue };
                if !(self.local)(from.ip()) || places == 0 {
                    continue; // dropped, which closes it
                }
                let Ok(copy) = socket.try_clone() else { continue };
                places -= 1;
                if let Ok(mut list) = guests.lock() {
                    list.push((Instant::now(), copy));
                }
                let (tell, taken) = (tell.clone(), taken.clone());
                let (config, secret) = (self.config.clone(), self.code.secret);
                thread::spawn(move || {
                    let _ = tell.send(greet(socket, config, secret, &taken).unwrap_or(Greeting::Nobody));
                });
            }
            // Not only silent ones: a device that sends a byte now and then is cut off too.
            if let Ok(mut list) = guests.lock() {
                list.retain(|(since, socket)| {
                    let stay = since.elapsed() < GREETING || taken.load(Ordering::SeqCst);
                    if !stay {
                        let _ = socket.shutdown(Shutdown::Both);
                    }
                    stay
                });
            }
            match hear.recv_timeout(Duration::from_millis(50)) {
                Ok(Greeting::Right(link)) => break Ok(link),
                Ok(Greeting::Wrong) => {
                    places += 1;
                    wrong += 1;
                    if wrong >= MOST_WRONG {
                        break Err(Problem::code("too_many_wrong"));
                    }
                }
                Ok(Greeting::Nobody) => places += 1,
                Err(_) => {}
            }
        };
        // Nobody else stays connected, however slowly they talk.
        let kept = result.as_ref().ok().and_then(|link| link.socket().peer_addr().ok());
        if let Ok(list) = guests.lock() {
            for (_, socket) in list.iter().filter(|(_, s)| s.peer_addr().ok() != kept) {
                let _ = socket.shutdown(Shutdown::Both);
            }
        }
        // Nobody who is still greeting gets in after this.
        if result.is_err() && taken.swap(true, Ordering::SeqCst) {
            if let Ok(Greeting::Right(link)) = hear.recv_timeout(Duration::from_millis(200)) {
                drop(link);
            }
        }
        result
    }
}

fn greet(
    socket: TcpStream,
    config: Arc<ServerConfig>,
    secret: [u8; SECRET],
    taken: &AtomicBool,
) -> Result<Greeting, Problem> {
    socket.set_nonblocking(false)?;
    socket.set_nodelay(true)?;
    let connection = ServerConnection::new(config).map_err(failed)?;
    let mut link = Link(Stream::Host(Box::new(StreamOwned::new(connection, socket))));
    link.patience(GREETING)?;
    let mut said = [0; MAGIC.len() + SECRET];
    link.read_exact(&mut said)?;
    // Every byte is looked at, so the time says nothing about where a wrong code differs.
    let right = said.iter().zip(MAGIC.iter().chain(&secret)).fold(0, |all, (a, b)| all | (a ^ b)) == 0;
    let first = right && !taken.swap(true, Ordering::SeqCst);
    link.write_all(&[u8::from(!first)])?;
    link.flush()?;
    Ok(if first {
        Greeting::Right(link)
    } else if right {
        Greeting::Nobody
    } else {
        Greeting::Wrong
    })
}

// --- The device that read the code -----------------------------------------------------------

pub fn connect(code: &Code) -> Result<Link, Problem> {
    connect_to(code, is_local)
}

/// `local` says which addresses may be called; tests use this computer itself.
pub fn connect_to(code: &Code, local: fn(IpAddr) -> bool) -> Result<Link, Problem> {
    // A code from a stranger must not make this computer call somewhere on the internet.
    let hosts: Vec<IpAddr> = code.addresses.iter().map(|a| IpAddr::V4(*a)).filter(|a| local(*a)).collect();
    let mut problem = Problem::code("not_local");
    for host in hosts {
        match knock(code, SocketAddr::new(host, code.port)) {
            Ok(link) => return Ok(link),
            Err(e) => problem = e,
        }
    }
    Err(problem)
}

fn knock(code: &Code, address: SocketAddr) -> Result<Link, Problem> {
    let unreached = |e: io::Error| Problem::new("not_reached", e.to_string());
    let socket = TcpStream::connect_timeout(&address, Duration::from_secs(5)).map_err(unreached)?;
    socket.set_nodelay(true)?;
    let provider = provider();
    let config = ClientConfig::builder_with_provider(provider.clone())
        .with_safe_default_protocol_versions()
        .map_err(failed)?
        .dangerous() // the name in rustls for a verifier of our own; this one is stricter
        .with_custom_certificate_verifier(Arc::new(Pinned(code.fingerprint, provider)))
        .with_no_client_auth();
    let name = ServerName::try_from("filekit").map_err(failed)?;
    let connection = ClientConnection::new(Arc::new(config), name).map_err(failed)?;
    let mut link = Link(Stream::Guest(Box::new(StreamOwned::new(connection, socket))));
    link.patience(Duration::from_secs(15))?;
    let mut answer = [1];
    let greeting = [&MAGIC[..], &code.secret].concat();
    link.write_all(&greeting)
        .and_then(|()| link.flush())
        .and_then(|()| link.read_exact(&mut answer))
        .map_err(|e| match e.to_string().contains(WRONG_DEVICE) {
            true => Problem::new("wrong_device", e.to_string()),
            false => unreached(e),
        })?;
    match answer {
        [0] => Ok(link),
        _ => Err(Problem::code("code_refused")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{wire, Inbox, Item, Offer, Outbox};
    use std::io::Cursor;

    const HERE: Ipv4Addr = Ipv4Addr::LOCALHOST;
    fn anyone(_: IpAddr) -> bool {
        true
    }

    fn host() -> Host {
        Host::on(&[HERE], true, anyone).unwrap()
    }

    fn waiting(host: Host) -> thread::JoinHandle<Result<Link, Problem>> {
        thread::spawn(move || host.wait_for(&AtomicBool::new(false), Duration::from_secs(20)))
    }

    struct Files(Offer, Vec<Vec<u8>>, u64);
    impl Outbox for Files {
        fn offer(&self) -> &Offer {
            &self.0
        }
        fn open(&mut self, index: usize) -> io::Result<Box<dyn Read>> {
            Ok(Box::new(Cursor::new(self.1[index].clone())))
        }
        fn moved(&mut self, bytes: u64) {
            self.2 += bytes;
        }
    }

    #[derive(Clone, Default)]
    struct Memory(Arc<Mutex<Vec<Vec<u8>>>>, Vec<bool>);
    struct Slot(Arc<Mutex<Vec<Vec<u8>>>>, usize);
    impl Write for Slot {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
            self.0.lock().unwrap()[self.1].extend(buf);
            Ok(buf.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }
    impl Inbox for Memory {
        fn accept(&mut self, offer: &Offer) -> bool {
            *self.0.lock().unwrap() = vec![Vec::new(); offer.items.len()];
            offer.device != "stranger"
        }
        fn create(&mut self, index: usize) -> io::Result<Box<dyn Write>> {
            Ok(Box::new(Slot(self.0.clone(), index)))
        }
        fn finish(&mut self, _: usize, whole: bool) -> io::Result<()> {
            self.1.push(whole);
            Ok(())
        }
        fn moved(&mut self, _: u64) {}
    }

    fn files(device: &str, contents: Vec<Vec<u8>>) -> Files {
        let items = contents
            .iter()
            .enumerate()
            .map(|(i, c)| Item { path: format!("folder/{i}"), size: c.len() as u64 });
        Files(Offer { device: device.into(), items: items.collect() }, contents, 0)
    }

    #[test]
    fn files_arrive_whole() {
        let host = host();
        let code = Code::parse(&host.code.to_string()).unwrap();
        let there = waiting(host);
        let contents =
            vec![Vec::new(), b"small".to_vec(), (0..3_000_000u32).map(|i| ((i * 7) >> 3) as u8).collect()];
        let mut from = files("phone", contents.clone());
        from.0.items[1].size = 9; // changed since it was offered
        let sender = thread::spawn(move || {
            let mut link = there.join().unwrap().unwrap();
            wire::send(&mut link, &mut from).unwrap()
        });
        let mut into = Memory::default();
        let mut link = connect_to(&code, anyone).unwrap();
        assert_eq!(wire::receive(&mut link, &mut into).unwrap(), 2);
        assert_eq!(sender.join().unwrap(), 2);
        assert_eq!(into.1, [true, false, true]);
        assert_eq!(into.0.lock().unwrap()[2], contents[2]);
        // The port is closed again.
        assert_eq!(connect_to(&code, anyone).err().unwrap().code, "not_reached");
    }

    #[test]
    fn the_receiver_may_refuse() {
        let host = host();
        let code = host.code.clone();
        let there = waiting(host);
        let sender = thread::spawn(move || {
            wire::send(&mut there.join().unwrap().unwrap(), &mut files("stranger", vec![vec![1]]))
                .unwrap_err()
                .code
        });
        let mut link = connect_to(&code, anyone).unwrap();
        assert_eq!(wire::receive(&mut link, &mut Memory::default()).unwrap_err().code, "refused_here");
        assert_eq!(sender.join().unwrap(), "refused");
    }

    #[test]
    fn three_wrong_codes_end_it() {
        let host = host();
        let right = host.code.clone();
        let there = waiting(host);
        let mut wrong = right.clone();
        wrong.secret[5] ^= 1;
        for _ in 0..MOST_WRONG {
            assert_eq!(connect_to(&wrong, anyone).err().unwrap().code, "code_refused");
        }
        assert_eq!(there.join().unwrap().err().unwrap().code, "too_many_wrong");
        assert!(connect_to(&right, anyone).is_err());
    }

    #[test]
    fn a_device_in_the_middle_is_noticed() {
        let (real, middle) = (host(), host());
        let mut code = real.code.clone();
        code.port = middle.code.port; // somebody else answers
        let there = waiting(middle);
        assert_eq!(connect_to(&code, anyone).err().unwrap().code, "wrong_device");
        drop(there);
    }

    #[test]
    fn strangers_do_not_keep_the_door_shut() {
        let host = host();
        let code = host.code.clone();
        let there = waiting(host);
        let silent: Vec<_> =
            (0..PLACES - 1).map(|_| TcpStream::connect((HERE, code.port)).unwrap()).collect();
        let mut loud = TcpStream::connect((HERE, code.port)).unwrap();
        loud.write_all(b"GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").unwrap();
        thread::sleep(Duration::from_millis(500));
        assert!(connect_to(&code, anyone).is_ok());
        assert!(there.join().unwrap().is_ok());
        drop(silent);
    }

    #[test]
    fn only_the_local_network() {
        for (address, local) in [
            ([192, 168, 1, 5], true),
            ([10, 1, 2, 3], true),
            ([172, 20, 0, 1], true),
            ([169, 254, 3, 3], true),
            ([127, 0, 0, 1], false),
            ([8, 8, 8, 8], false),
            ([172, 32, 0, 1], false),
            ([100, 64, 0, 1], false),
        ] {
            assert_eq!(is_local(IpAddr::V4(address.into())), local, "{address:?}");
        }
        let mut code = host().code;
        code.addresses = vec![Ipv4Addr::new(8, 8, 8, 8)];
        assert_eq!(connect(&code).err().unwrap().code, "not_local");
        let said = "2: wlp2s0    inet 192.168.1.5/24 brd 192.168.1.255 scope global dynamic wlp2s0\n\
                    3: enp1s0    inet 10.0.0.9/8 brd 10.255.255.255 scope global enp1s0\n\
                    4: docker0    inet 172.17.0.1/16 brd 172.17.255.255 scope global docker0\n";
        assert_eq!(addresses_in(said), [Ipv4Addr::new(10, 0, 0, 9), Ipv4Addr::new(192, 168, 1, 5)]);
    }

    #[test]
    fn cancel_and_nobody() {
        assert_eq!(host().wait_for(&AtomicBool::new(true), IDLE).err().unwrap().code, "cancelled");
        let short = Duration::from_millis(120);
        assert_eq!(host().wait_for(&AtomicBool::new(false), short).err().unwrap().code, "nobody_came");
        assert_eq!(Host::on(&[], true, anyone).err().unwrap().code, "no_network");
    }
}
