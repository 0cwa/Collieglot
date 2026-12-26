# Collieglot corresponding source

To obtain the application source for the 0.9.0-1 APK and its build scripts,
clone the exact release tag:

```sh
git clone --recurse-submodules --branch collieglot-v0.9.0-1 https://github.com/0cwa/Collieglot.git
cd Collieglot
docker build -t collieglot-build .
docker run --rm -v "$PWD:/build/build/dev.davidv.translator/" \
  --user "$(id -u):$(id -g)" collieglot-build ./gradlew --no-daemon \
  assembleHardenedRelease -PhardenedProfile=true -PcollieglotProduction=true -PtargetAbi=arm64-v8a
```

The [application license](../../LICENSE) is GPL version 3 or later. The
[Gradle configuration](../../app/build.gradle.kts) specifies the exact
toolchain and packages. The [native source manifest](../../tooling/native/sources.json)
pins the two verified source trees, submodules, and the local patches applied
before compilation. The [runtime lockfile](../../app/src/main/bindings/Cargo.lock)
and [bindgen lockfile](../../app/bindings-bindgen/Cargo.lock) give the exact
Cargo registry versions, download checksums, and Git commits. The corresponding
crate sources can be fetched from crates.io or the Git URLs listed there.
Recursively initialize submodules in those pinned Git checkouts.

## Compiled native components

| Component | Source and license notices |
| --- | --- |
| Slimt and its Rust wrapper | [Pinned wrapper](https://github.com/DavidVentura/slimt-sys/tree/06e2c0006e71f66df99ba6409ad3f3e2bbcdcbfe), [Slimt source](https://github.com/DavidVentura/slimt/tree/fdc0f98706b193bf17cb419f2fe08bf1d9913607), [Slimt copyright and notices](https://github.com/DavidVentura/slimt/blob/fdc0f98706b193bf17cb419f2fe08bf1d9913607/COPYRIGHT), and the [patches](../../tooling/native/patches). Slimt offers GPL version 2 or later and credits Apache-2.0 and MPL-2.0 sources. |
| MuPDF | [Rust binding and license](https://github.com/DavidVentura/mupdf-rs/tree/6f695fae38dcd1d4ed8f39f56b177042f3ff11a5), [MuPDF source and copying terms](https://github.com/DavidVentura/mupdf/tree/ef017f6ad65ea02efd006f387131bfeed1b18886), and recursive third-party sources and notices at the gitlinks. MuPDF is distributed under AGPL version 3. |
| MNN | [Rust binding](https://github.com/DavidVentura/mnn-sys/tree/9c0d4527d5755de37affc5dd1517cf10073844ad) and [MNN source and license](https://github.com/alibaba/MNN/tree/670ea4f1f745de242f008a6e1f800cef7bd64dee), under Apache-2.0, with additional bundled third-party notices. |
| Piper and eSpeak NG | The Rust [Piper source](https://github.com/DavidVentura/piper-rs) is pinned in the runtime lockfile. [eSpeak NG source and notices](https://github.com/espeak-ng/espeak-ng/tree/d7b26b545cef4b1e7cac8923af2e560cbd7c93e2) include `COPYING`, `COPYING.APACHE`, `COPYING.BSD2`, and `COPYING.UCD`. |
| CLD2 | [Rust binding and nested CLD2 source](https://github.com/DavidVentura/rust-cld2/tree/2bca970e413453717e000a1e878bedf2d3d45e75) and their included public domain and Apache-2.0 notices. |
| TinyASR | `tinyasr 0.1.0` (pinned in the runtime lockfile, GPL-3.0-or-later) for on-device speech recognition, with speech models and Silero VAD (MIT) cross-verified against [dkaraush/tinyasr@39021c53](https://github.com/dkaraush/tinyasr/tree/39021c5372df3d311c9968583c60331e03ab097b). |
| Android native libraries | See the pinned NDK sources and `NOTICE` files for libc++, the [AndroidX source and notices](https://android.googlesource.com/platform/frameworks/support/) for CameraX and Graphics, and [JNA 5.14.0](https://github.com/java-native-access/jna/tree/5.14.0) for JNA and libffi licenses and corresponding source. |

Model binary files are obtained separately. The
[model policy](../../app/src/hardened/assets/model-policy.json) contains the file
commitments and provenance for each approved download. The [model setup
documentation](../models/POLICY.md) describes the source catalog and verification.

The APK includes a copy of the third-party license and notice texts. Read
the bundled copy with:

```sh
unzip -p Collieglot-v0.9.0-1-arm64-v8a.apk assets/third-party-notices.txt.gzip | gzip -dc
```
