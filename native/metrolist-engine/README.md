# metrolist-engine

Native DSP core for Metrolist, written in Rust. Kotlin remains the owner of application
state and the reference implementation; this crate only computes.

## What is implemented

- `fingerprint`: Shazam-style audio fingerprint, a line-by-line port of
  `ShazamSignatureGenerator.kt`.
- `resample`: 16-bit mono linear resampler, a port of `RecognitionAudio.resample16BitMono`.
- `jni_bridge` (Android only): one JNI call per recognition, returning the signature or
  `null` so Kotlin can fall back.

Not implemented on purpose: metadata, search, Room state, playback or equalizer DSP.
See `reports/rust_engine_proposal.md` for the candidate analysis.

## Layout

```text
src/fingerprint.rs   FFT, peak spreading, signature encoding
src/resample.rs      PCM16 linear resampling
src/base64.rs        standard Base64 encoder
src/crc32.rs         CRC-32 (IEEE)
src/jni_bridge.rs    JNI symbols for NativeFingerprint (Android target only)
src/bin/metrolist-fingerprint.rs  host CLI: fingerprint + bench
tests/parity.rs      cross-language golden fixtures
tests/fixtures/      PCM inputs and Kotlin-generated expected outputs
```

## Host usage

```bash
cargo test
cargo run --release --bin metrolist-fingerprint -- fingerprint tests/fixtures/mix_2s_44k1.pcm --rate 44100
cargo run --release --bin metrolist-fingerprint -- bench tests/fixtures/mix_2s_44k1.pcm --rate 44100 --iterations 20
```

`bench` reports wall time and allocation counters from a counting global allocator.
These are host numbers, not Android numbers.

## Android build

Gradle cross-compiles the crate through the cacheable `:androidApp:buildRustJni` task,
which passes the NDK linker for each ABI and adds 16 KB page alignment flags:

```bash
./gradlew :androidApp:buildRustJni
```

Requirements: `cargo` on `PATH`, the Android NDK pinned in `gradle/libs.versions.toml`,
and the Rust targets `aarch64-linux-android` and `armv7-linux-androideabi`
(`rustup target add ...`). Packaged ABIs are `arm64-v8a` and `armeabi-v7a`, matching
`:opusDecoder`; other ABIs use the Kotlin fallback.

## JNI contract

Kotlin: `androidApp/src/main/kotlin/com/metrolist/android/recognition/NativeFingerprint.kt`

```kotlin
external fun fingerprintPcm16(pcmLe: ByteArray, inputSampleRate: Int): String?
external fun apiVersion(): Int // must equal jni_bridge::NATIVE_API_VERSION
```

Rules:

- One call per recognition; never per sample, row or frame.
- The input is copied once; the only output is a small string.
- Panics and errors return `null`; the caller falls back to Kotlin.
- `System.loadLibrary` is wrapped in `runCatching`; a missing ABI is not fatal.
- The class name must not be obfuscated (see `androidApp/proguard-rules.pro`).

## Adding a dependency

Keep the runtime tree small (`jni` is Android-only; no serde/tokio/regex). Run
`cargo deny`/`cargo audit` before adding crates with native code or heavy transitive
trees. Licenses must stay compatible with GPL-3.0.
