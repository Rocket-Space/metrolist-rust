# Implementación del motor Rust — Metrolist

Fecha: 2026-12-12
Repositorio: `~/metrolist-rust`
Commit base: `3d17d663d` (`main`)
Estado: **implementado y validado en host; integración Android pendiente de compilar en CI**.
No se han hecho commits, push, releases ni tags. Los cambios están en el árbol de trabajo.

---

## 1. Resumen

Se implementó un motor nativo Rust real y se integró en la app:

- Crate `native/metrolist-engine` con la huella de audio y el remuestreador.
- Puente JNI con una sola llamada por reconocimiento.
- Interfaz Kotlin `NativeFingerprint` con *fallback* a la implementación Kotlin.
- Integración en `MusicRecognitionService` sin cambiar la ruta de reproducción.
- Tarea Gradle cacheable `:androidApp:buildRustJni` que compila para `arm64-v8a` y
  `armeabi-v7a` con el NDK del proyecto.
- Job de CI para `fmt`, `clippy` y tests de Rust, además de la compilación Android dentro
  del job de release.
- Pruebas de paridad cruzada Kotlin/Rust mediante fixtures dorados.

El resultado importante: **la firma de Rust es idéntica byte a byte a la de Kotlin** en los
cinco fixtures, incluido ruido de banda ancha. La comparación se ejecutó en este host
(aarch64, Termux/Android) y también a través del puente JNI.

---

## 2. Arquitectura

```text
MusicRecognitionService.recognize (Dispatchers.IO)
        |
        |  ByteArray PCM16 LE mono + 44100 Hz (una vez por reconocimiento)
        v
NativeFingerprint (object Kotlin, androidApp)
        |  System.loadLibrary("metrolist_engine"), capturado
        |  apiVersion() == 1
        v
libmetrolist_engine.so (Rust cdylib)
        |
        |  JNI: copia única del ByteArray
        |  catch_unwind en la frontera
        v
metrolist_engine::fingerprint_pcm16_le
        |  resample a 16 kHz -> FFT/peaks/firma
        v
String "data:audio/vnd.shazam.sig;base64,..."
```

Si el motor no está disponible (ABI sin `.so`, `loadLibrary` falla, versión distinta o
excepción), se ejecuta exactamente el camino Kotlin anterior:

```kotlin
RecognitionAudio.resample16BitMono(...)
ShazamSignatureGenerator.fromI16(...)
```

No hay callbacks de Rust a Kotlin, no hay hilos nativos y Rust no accede a Room ni al
estado de la aplicación.

---

## 3. Crate Rust

Ruta: `native/metrolist-engine`

```text
Cargo.toml
Cargo.lock
rust-toolchain.toml          # 1.100.1, la misma versión ya cacheada para el WebView
README.md
src/lib.rs                  # API pública y errores
src/fingerprint.rs          # puerto exacto de ShazamSignatureGenerator
src/resample.rs             # puerto de RecognitionAudio.resample16BitMono
src/base64.rs               # Base64 estándar
src/crc32.rs                # CRC-32 IEEE
src/jni_bridge.rs           # símbolos JNI (solo target Android)
src/bin/metrolist-fingerprint.rs  # CLI host: fingerprint y bench
tests/parity.rs             # paridad contra fixtures de Kotlin
tests/fixtures/             # PCM, resample 16k y firmas doradas
```

Decisiones:

- `crate-type = ["cdylib", "rlib"]`: `cdylib` para `System.loadLibrary`, `rlib` para tests.
- `jni` solo como dependencia de `target.'cfg(target_os = "android")'`: el host no lo
  necesita para los tests, y el binario no arrastra nada específico de Android.
- Sin `serde`, `tokio`, `rayon`, `regex` ni dependencias transitivas pesadas.
- `[profile.release]`: LTO `fat`, `codegen-units = 1`, `panic = "unwind"` (necesario para
  capturar pánicos en JNI con `catch_unwind`).

API pública:

```rust
pub fn fingerprint_pcm16_le(pcm: &[u8], input_rate: u32) -> Result<String, EngineError>
pub fn fingerprint_samples(samples: &[i16]) -> String
pub fn resample_pcm16_le(input: &[u8], input_rate: u32, output_rate: u32) -> Vec<u8>
```

---

## 4. Frontera JNI

Kotlin (resumen):

```kotlin
internal object NativeFingerprint {
    private const val NATIVE_API_VERSION = 1
    private val loaded = runCatching { System.loadLibrary("metrolist_engine") }.isSuccess
    val isAvailable = loaded && runCatching { apiVersion() == NATIVE_API_VERSION }.getOrDefault(false)

    fun fingerprint(pcmLe: ByteArray, inputSampleRate: Int): String? =
        if (!isAvailable) null
        else runCatching { fingerprintPcm16(pcmLe, inputSampleRate) }.getOrNull()

    private external fun fingerprintPcm16(pcmLe: ByteArray, inputSampleRate: Int): String?
    private external fun apiVersion(): Int
}
```

Rust:

- `Java_com_metrolist_android_recognition_NativeFingerprint_fingerprintPcm16`
- `Java_com_metrolist_android_recognition_NativeFingerprint_apiVersion`
- La constante `NATIVE_API_VERSION = 1` en `jni_bridge.rs` debe coincidir con Kotlin.

Reglas aplicadas:

| Regla | Implementación |
| --- | --- |
| Una llamada por operación, no por fila/muestra | La firma se calcula una vez por reconocimiento. |
| Una sola copia de entrada | `convert_byte_array` copia 176 KB en el peor caso de 2 s; despreciable frente a la FFT. |
| Sin pánicos cruzando FFI | `catch_unwind(AssertUnwindSafe(...))`; cualquier error devuelve `null`. |
| Sin estado global | `Fingerprinter` es por llamada; no hay `Mutex` estático. |
| Sin fugas | Solo se crea un `jstring` de salida; Rust libera sus buffers al salir. |
| Fallback obligatorio | `NativeFingerprint` devuelve `null` y el servicio usa Kotlin. |
| Hilos | Se ejecuta en `Dispatchers.IO`; Rust no crea hilos. |

R8: `androidApp/proguard-rules.pro` conserva `NativeFingerprint`. El proyecto tiene
`-dontobfuscate`, pero la regla evita que un cambio futuro rompa los símbolos JNI.

---

## 5. Integración Kotlin

Archivo nuevo:
`androidApp/src/main/kotlin/com/metrolist/android/recognition/NativeFingerprint.kt`

Cambio en `MusicRecognitionService.recognize`:

```kotlin
val nativeSignature = NativeFingerprint.fingerprint(audio, INPUT_SAMPLE_RATE)
val signature: String
val sampleDurationMs: Long
if (nativeSignature != null) {
    signature = nativeSignature
    sampleDurationMs = (audio.size / 2) * 1000L / INPUT_SAMPLE_RATE
} else {
    val resampled = RecognitionAudio.resample16BitMono(audio, INPUT_SAMPLE_RATE, FINGERPRINT_SAMPLE_RATE)
    signature = ShazamSignatureGenerator.fromI16(resampled)
    sampleDurationMs = (resampled.size / 2) * 1000L / FINGERPRINT_SAMPLE_RATE
}
```

La duración en la ruta nativa se calcula desde el PCM original (44.1 kHz) en lugar del
remuestreado; la diferencia es como máximo de 1 ms por truncamiento y no cambia el
protocolo. La ruta Kotlin conserva el cálculo original sin cambios.

No se modificó reproducción, Media3, ecualizador, decodificador Opus, Room ni la UI.

---

## 6. Integración Gradle / NDK

En `androidApp/build.gradle.kts`:

- `BuildRustJni`, tarea `@CacheableTask` con entradas: fuentes del crate, `Cargo.lock`,
  toolchain, NDK, ABIs, `minSdk`.
- Salida: `androidApp/build/rust-jniLibs/<abi>/libmetrolist_engine.so`.
- `variant.sources.jniLibs?.addGeneratedSourceDirectory(...)`.
- ABIs: `arm64-v8a` y `armeabi-v7a`, las mismas que `:opusDecoder`. Otras ABIs usan el
  fallback Kotlin.
- Enlazador: `aarch64-linux-android24-clang` / `armv7a-linux-androideabi24-clang` del NDK
  fijado (`30.0.16248370`).
- `RUSTFLAGS`: `-Wl,-z,max-page-size=16384` y `common-page-size=16384` para 16 KB.
- `cargo build --release --locked --lib --target ...`, con `CARGO_TARGET_DIR` dentro de
  `build/`.

La tarea sigue el patrón ya probado de `:opusDecoder:buildOpusJni` (cacheable, sin
`externalNativeBuild`), pero invoca Cargo en vez de CMake.

---

## 7. Pruebas

### 7.1 Rust

| Suite | Resultado local |
| --- | --- |
| `cargo fmt --check` | OK |
| `cargo clippy --all-targets -- -D warnings` | OK |
| `cargo test` (6 unitarios + 1 paridad) | 7 pasados |
| Base64 RFC 4648, CRC-32 check value, resample, determinismo | OK |

### 7.2 Paridad cruzada (la prueba clave)

Los fixtures se generaron ejecutando **los archivos Kotlin originales** (copiados sin
cambios desde `shared/src/commonMain`) sobre señales deterministas:

| Fixture | Entrada | Firma | Resultado |
| --- | --- | --- | --- |
| `tone_440_2s_16k` | 2 s, 16 kHz | 257 chars | Kotlin = Rust |
| `mix_2s_44k1` | 2 s, 44.1 kHz | 297 chars | Kotlin = Rust |
| `noise_2s_44k1` | 2 s, 44.1 kHz | 1937 chars | Kotlin = Rust |
| `chirp_3s_44k1` | 3 s, 44.1 kHz | 349 chars | Kotlin = Rust |
| `silence_1s_16k` | 1 s, 16 kHz | 109 chars | Kotlin = Rust |

Rust (`tests/parity.rs`) compara también el PCM remuestreado a 16 kHz byte a byte.
Kotlin (`shared/src/androidHostTest/.../ShazamSignatureParityTest.kt`) hace las mismas
comprobaciones. Ambos lados comparten los mismos archivos: si uno diverge, su suite falla.

Ruido de banda ancha es el caso más exigente para la FFT en `f64`: coincidió sin
tolerancias.

### 7.3 JNI de extremo a extremo

En este host se compiló un `object NativeFingerprint` equivalente, se cargó el
`libmetrolist_engine.so` real con `System.load(...)` y se comparó contra Kotlin:

```text
apiVersion=1
kotlin=297 native=297
JNI smoke test: MATCH
```

Esto demuestra que los nombres de símbolo, la firma JNI, el marshalling del `ByteArray` y
la versión de API funcionan juntos. Se ejecutó con OpenJDK sobre Android/Termux, no con
ART dentro de la app.

### 7.4 Pruebas que requieren dispositivo o CI

- `androidApp/src/androidTest/.../NativeFingerprintTest.kt`: compara la firma JNI con la
  referencia Kotlin en un dispositivo/emulador ARM real. No se ejecutó aquí.
- Benchmark de dispositivo: pendiente (ver `rust_benchmark.md`).
- Compilación oficial con el NDK del proyecto: pendiente de CI (ver `ci_build_report.md`).

---

## 8. Qué está verificado y qué no

| Criterio | Estado |
| --- | --- |
| Rust compila para Android | **Parcialmente verificado**: en este host se produjo un `.so` ELF aarch64 para Android API 24 con NDK r30 (Termux), con símbolos JNI. La compilación con el NDK exacto del proyecto y Gradle debe confirmarla CI. |
| Kotlin puede invocarlo | **Verificado en host** con JNI real; pendiente en ART/dispositivo. |
| Resultados correctos | **Verificado**: paridad exacta en 5 fixtures y smoke JNI. |
| Benchmarks reproducibles | **Host sí** (ver `rust_benchmark.md`); dispositivo pendiente. |
| Ventaja medible | **Host: sí, moderada**; en Android no medida. No se afirma mejora en dispositivo. |

---

## 9. Lo que no se migró

`SongMetadataState`, búsqueda, normalización, ordenación de playlists, matcher de videos,
letras, voz, backups, cachés y ecualizador siguen en Kotlin. La justificación está en
`reports/rust_engine_proposal.md`: son problemas de granularidad de estado, invalidación
de Room o I/O, no de cómputo numérico aislable.

---

## 10. Archivos

**Nuevos:**

```text
native/metrolist-engine/ (crate completo, fixtures y README)
androidApp/src/main/kotlin/com/metrolist/android/recognition/NativeFingerprint.kt
androidApp/src/androidTest/kotlin/com/metrolist/android/recognition/NativeFingerprintTest.kt
shared/src/androidHostTest/kotlin/com/metrolist/shared/recognition/ShazamSignatureParityTest.kt
shared/src/androidHostTest/kotlin/com/metrolist/shared/recognition/ShazamSignatureBenchmarkTest.kt
reports/rust_implementation.md
reports/rust_benchmark.md
reports/ci_build_report.md
```

**Modificados:**

```text
androidApp/build.gradle.kts          # tarea BuildRustJni y registro de jniLibs
androidApp/proguard-rules.pro        # keep de NativeFingerprint
androidApp/src/main/kotlin/com/metrolist/android/recognition/MusicRecognitionService.kt
.github/workflows/android-optimized.yml
scripts/android_release_report.py  # acepta minSdkVersion del aapt2 nuevo
.gitignore                         # target/ de Rust
shared/src/commonMain/kotlin/com/metrolist/shared/ui/components/SongState.kt           # H2.1
shared/src/commonMain/kotlin/com/metrolist/shared/state/SongMetadataState.kt          # H2.1/H2.2
shared/src/commonMain/kotlin/com/metrolist/shared/utils/SearchNormalization.kt        # H2.2
shared/src/commonMain/kotlin/com/metrolist/shared/viewmodels/LibraryViewModel.kt      # H2.2
reports/performance_results.md
```

**No modificados:** `SongMetadataState` conserva su estructura pública, `SongDao`,
`Models`, `ParametricEqualizer`, `AudioSpectrumMeter`, `opusDecoder`, identificadores de
aplicación, versiones de dependencias y UI.

---

## 11. Mantenimiento

- Kotlin es la referencia; cualquier cambio de algoritmo debe actualizar los fixtures
  dorados y ejecutar ambas suites.
- Un solo crate pequeño, sin lógica de producto.
- Toolchain fijada (1.100.1) y `Cargo.lock` versionado.
- CI ejecuta `fmt`, `clippy`, tests y compila el `.so` Android.
- El motor se puede eliminar en un PR: quitar la tarea Gradle, el crate y la llamada.
- Símbolos nativos: el `.so` se empaqueta con el APK; AGP lo desprovee de símbolos en release
  y el workflow ya genera el zip de símbolos nativos.

---

## 12. Conclusión

La implementación demuestra los cuatro primeros criterios del encargo en el host
(compila, Kotlin lo invoca, resultados correctos, comparación reproducible) y deja el
quinto (ventaja en Android) sujeto a la ejecución en CI/dispositivo. No se declara
terminado por el hecho de compilar: si el benchmark en dispositivo no supera las puertas,
la recomendación sigue siendo conservar Kotlin.
