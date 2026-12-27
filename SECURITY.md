# Security Policy

## Supported versions

Only the latest release on [GitHub Releases](https://github.com/muhammadzaini213/Portable-FileKit/releases/latest) gets security fixes. Please update before reporting.

| Version | Supported |
| --- | --- |
| Latest release | Yes |
| Older releases | No |

## Reporting a vulnerability

**Do not open a public issue for security problems.**

Report it privately by email to the maintainer, Muhammad Zaini, at [muhammadzaini1118@gmail.com](mailto:muhammadzaini1118@gmail.com). Put `[FileKit security]` at the start of the subject.

Please include:

- what the problem is and what an attacker could do with it,
- the affected part (Android app, desktop app, website, or the build scripts), platform and FileKit version (the release tag, e.g. `v0.1.0+1`),
- steps to reproduce, or a proof of concept,
- any fix you have in mind.

You should get a first reply within 7 days. Once the issue is confirmed, a fix goes into the next release and the problem is described in its release notes, with credit to you unless you would rather stay anonymous.

## Security model

Keep these in mind when deciding whether something is a vulnerability:

- **FileKit has full access to your files.** On Android 11 and newer it asks for *All files access*; on desktop it runs with your user's permissions. That is how a file manager works, not a bug.
- **FileKit works offline, with one exception.** *Send and receive* connects two devices on the same local network, encrypted, after you show or enter a code ([spec/TRANSFER.md](spec/TRANSFER.md) has the threat model). On Android that is a separate plugin; FileKit itself has no network permission. FileKit never contacts a server. Any other network traffic is a bug worth reporting, and so is a way to receive, read or change files of a transfer without its code.
- **Signatures:** the APKs are signed with FileKit's own key, and Android refuses an update with another one. The desktop installers are not code-signed. Download the APKs and installers only from this repository's Releases page.
- **Archives, conversions and books** handle untrusted files. Path traversal when extracting (`../` entries), zip bombs, and crashes, endless work or code execution from crafted files are in scope.

Reports that let a file, archive or another app read or change files outside what the user opened, or run code through FileKit, are in scope.
