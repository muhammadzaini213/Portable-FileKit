# Libraries with their own notices (desktop)

The desktop app is built from Rust crates listed in `Cargo.toml` and `Cargo.lock`. Most of
them are MIT or Apache-2.0 and need no notice beyond their licence; this file names the
ones that FileKit asks for a notice of.

| Crate | Version | Licence | Source | Used for |
| --- | --- | --- | --- | --- |
| `rxing` | 0.9.4 | Apache-2.0 | https://github.com/rxing-core/rxing | Making and reading QR codes and barcodes (`src/codes.rs`). A Rust port of ZXing (Apache-2.0, https://github.com/zxing/zxing). |

`rxing` is built without its default features: no `image`, no `client_support` and no
networking. FileKit decodes pictures itself and passes rxing grey values.
