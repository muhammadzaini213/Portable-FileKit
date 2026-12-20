# Vendored libraries (Android archives)

These pure-Java jars are checked in so the Gradle-free build works offline and the
archive features (ZIP AES-256, 7Z, TAR, TAR.GZ, TAR.XZ, GZ, BZ2) need no Gradle or
Maven at build time. They are dexed into the APK by `android/build.sh`.

| File | Project | Version | License | Source |
| --- | --- | --- | --- | --- |
| `commons-compress-1.27.1.jar` | Apache Commons Compress | 1.27.1 | Apache-2.0 | https://commons.apache.org/proper/commons-compress/ |
| `commons-io-2.17.0.jar` | Apache Commons IO | 2.17.0 | Apache-2.0 | https://commons.apache.org/proper/commons-io/ |
| `commons-lang3-3.17.0.jar` | Apache Commons Lang | 3.17.0 | Apache-2.0 | https://commons.apache.org/proper/commons-lang/ |
| `xz-1.9.jar` | XZ for Java (Tukaani) | 1.9 | Public Domain | https://tukaani.org/xz/java.html |
| `zip4j-2.11.5.jar` | Zip4j | 2.11.5 | Apache-2.0 | https://github.com/srikanth-lingala/zip4j |

All five are compiled for Java 8 or older, so they run on Android 8.0 (API 26) and up.
They use no networking. Only the archive code in `core/archive/` calls them.
