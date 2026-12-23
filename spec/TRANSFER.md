# Transfer between devices

Files go straight from one device to another on the same network: phone to phone, phone to computer,
computer to computer. No server, no account, no internet. Shipped in v1.23 (#119).

This is the only part of FileKit that uses a network. Everything about it is built around that.

## Where it lives

| | Network code | Everything else |
|---|---|---|
| Android | **Transfer plugin** (`id.filekit.app.plugin.transfer`), a service without a screen | FileKit: screen, camera, choosing, asking, reading and writing files |
| Desktop | the crate `desktop/wlan` (rustls with ring, rcgen) | the app (`nearby.rs`, `transfer.js`) |

- **FileKit for Android still has no network permission.** Whoever does not install the plugin has an app
  that cannot use a network at all.
- The plugin asks for `INTERNET` (Android has no permission for "local network only") and
  `ACCESS_NETWORK_STATE` (to use the Wi-Fi even when Android prefers mobile data). CI fails if it asks for
  more, or if another APK asks for either.
- The plugin **never sees a file**. FileKit hands it two pipes; it carries bytes between them and the other
  device. It has no storage permission and cannot name a path. It does see the bytes that pass through.
- Only apps signed with FileKit's key can bind the plugin (signature permission, [PLUGINS.md](PLUGINS.md)).
- Nothing listens until the person asks for a code. The port closes when somebody with the right code came,
  after 5 minutes, or when the screen or dialog is closed.

## Flow

1. One device chooses files and **Send to a device**; the other opens **Receive files**.
2. Either of them shows a code. The other one scans it (Android camera) or types it. Which one sends does
   not matter; the code says it, and two senders or two receivers get a clear message.
3. The receiver sees the name of the other device, the number of files, their size and the first names,
   and accepts or refuses. Nothing is written before that.
4. Progress on both sides, then a summary. Files that could not be transferred whole are counted.

Each transfer is paired again. No list of known devices, no discovery on the network, no link for a browser.

## The code

`FILEKIT:` and then, in Crockford's base32 (no I, L, O or U; case, spaces and dashes do not matter):

| Bytes | What |
|---|---|
| 1 | version (4 bits, now 1), 0, number of addresses − 1 (2 bits), 1 if the device that shows the code sends |
| 4 each | one to three IPv4 addresses of the local network: cable first, then Wi-Fi, then others |
| 2 | port, chosen by the system |
| 12 | the first 96 bits of the SHA-256 of the certificate |
| 6 | a random secret |
| 1 | the first byte of the SHA-256 of all before it, against typing mistakes |

With one address that is 42 letters. The code is a secret: Android marks it as sensitive on the clipboard,
and scanning one does not put it in the history of codes.

## Connecting

1. The host makes a P-256 key and a self-signed certificate **for this session**, in memory only.
2. The guest connects to the addresses in the code in turn; only private and link-local ones.
3. TLS 1.3, or 1.2 with ECDHE and an AEAD cipher (Android 9 and older have no 1.3). The guest trusts exactly the
   certificate whose fingerprint is in the code, and checks that the host holds its key.
4. The guest sends `FKT1` and the secret. The host compares in constant time and answers `0`, or `1` for no.
5. The host closes its port. Exactly one guest gets in.

So the guest knows the host by the fingerprint, and the host knows the guest by the secret. Both travel
from screen to camera, not over the network.

## Messages

Numbers are big-endian. Texts are UTF-8 with a two-byte length.

| From | Message |
|---|---|
| sender | device name (≤ 80 bytes), number of files (4 bytes, 1 to 10,000), then for each file its path (≤ 1024 bytes, `/` between folders) and size (8 bytes) |
| receiver | `0` accepted, `1` refused |
| sender | for each file: pieces of a four-byte length (≤ 128 KiB) and that many bytes; then `0` and the SHA-256 of the file, or `0xFFFFFFFF` if it could not be read whole |
| receiver | number of files that arrived whole (4 bytes) |

Closing the connection at any time cancels.

## What the receiver does not trust

- **Names** follow the rules for archives: no absolute paths, no `..`, at most 32 folders deep. Characters that
  Windows and SD cards cannot have, and invisible ones that turn text around (`gpj.exe`), become `_`.
- **Nothing is overwritten**: `name (2).ext`, and a folder gets a free name of its own for the whole transfer.
- **Sizes**: never more bytes than were agreed to. Android checks the free space before asking; desktop stops
  when the disk is full.
- **Content**: a file is a hidden `.filekit-….part` until every byte came and the checksum fits. What is broken
  or cut off is deleted. FileKit does not look inside the files: a program that somebody sends stays a program.
- **Links** are not sent, and no link can be created.

## Threats

| Threat | Answer |
|---|---|
| Somebody on the same Wi-Fi reads along | TLS with keys that exist only for this session |
| Somebody in the middle pretends to be the host | the fingerprint does not fit, the guest stops before it sends the secret |
| Somebody guesses the secret | 2⁴⁸ possibilities, three tries, then the host stops |
| Somebody blocks the port | at most four strangers at once, ten seconds each, also for those that trickle bytes |
| A code from a stranger makes the device call a server | only addresses of the local network are called |
| Somebody photographs the code | they can connect first, once; the real guest then fails, and the receiver still has to say yes. Do not show the code around |
| A bad sender | names, sizes and counts are checked as above; the parser is Kotlin and safe Rust |
| Another app on the phone uses the plugin | signature permission |

### Limits

- The device that receives decides by what it sees. FileKit cannot know who holds the other phone.
- An app on the same phone with its own network permission can see that a connection exists, not what is in it.
- The key exchange is not post-quantum: neither Android's TLS nor ring has that. Somebody who records the traffic
  today and has a large quantum computer one day could read it.
- IPv4 only. Networks that keep devices apart (guest Wi-Fi) do not work; a phone's hotspot does.
- On Android the screen has to stay open, and FileKit keeps it on.

## Time limits

Greeting 10 s, code 5 min, the answer of the receiver 5 min, no byte moved 60 s.

## Errors

`no_network`, `nobody_came`, `not_reached`, `not_local`, `bad_code`, `wrong_device`, `code_refused`,
`too_many_wrong`, `both_send`, `both_receive`, `too_many_files`, `nothing_to_send`, `name_too_long`, `bad_name`,
`no_space`, `cannot_write`, `refused`, `refused_here`, `silent`, `broken_off`, `cancelled`. Each has a sentence in both languages.

## Checks

- `.github/workflows/transfer.yml`: the protocol in Kotlin on the JVM and in Rust on three systems, each against
  itself, against strangers, wrong codes, a device in the middle and lying offers; then Kotlin and Rust against each
  other, in both directions, both roles and both TLS versions.
- `android/tests/jvm` and `cargo test`: names, free names, broken files, folders.
- `desktop/tests/ui.sh`: the real app receives from and sends to another program.

## Not in this version

Resuming, several receivers at once, known devices, discovery, IPv6, receiving in a browser.
