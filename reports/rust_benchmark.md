# Benchmark Kotlin vs Rust — huella de audio

Fecha: 2026-12-12
Dispositivo: HONOR NLA-LX3, MediaTek MT6769V/CB, 8 núcleos aarch64, 3.8 GB RAM,
Android 15 (el mismo documentado en `reports/performance_baseline.md`).
Entorno de medición: Termux/Android con OpenJDK 21.0.13.1 y Rust 1.100.1.
Entrada: `native/metrolist-engine/tests/fixtures/mix_2s_44k1.pcm`
(176 400 bytes, 2 s, 44 100 Hz mono PCM16 → 16 kHz).

---

## 1. Advertencia de interpretación

Las cifras de este informe están **medidas**, pero en un entorno distinto al de la app:

- Kotlin se ejecuta en **OpenJDK 21 (JVM HotSpot)** dentro de Termux, no en **ART** dentro
  de la app.
- Rust se ejecuta como biblioteca nativa cargada por esa JVM o por el binario de bench.
- No se ejecutó la app completa ni se midió batería.

Por tanto, sirven para comparar el **coste del algoritmo en la misma CPU** y para
descartar regresiones gruesas. No demuestran por sí solas una mejora en la app publicada.

---

## 2. Metodología

- Misma entrada para ambos lenguajes.
- Calentamiento previo: 5–10 iteraciones.
- Iteraciones medidas: 30 y 50 en dos tandas.
- Se reporta mínimo, p50, p95, máximo y media.
- Rust: `cargo run --release --bin metrolist-fingerprint -- bench ...`.
- Kotlin: arnés local con **las fuentes Kotlin originales** copiadas sin cambios
  (`ShazamSignatureGenerator.kt` + `RecognitionAudio.kt`), compiladas con `kotlinc 2.5.0`.
  En el repositorio la misma medición está disponible como
  `ShazamSignatureBenchmarkTest` con `-Dmetrolist.benchmark=true`.
- Asignaciones Kotlin: `com.sun.management.ThreadMXBean.currentThreadAllocatedBytes`.
- Asignaciones Rust: allocator global contador en el binario de bench.

Limitaciones: la frecuencia de CPU y la carga del dispositivo varían entre tandas; se
observó una dispersión de ~15 % entre la primera y la segunda. Las comparaciones dentro
del mismo proceso son las más fiables.

---

## 3. Corrección (puerta G1)

| Comprobación | Resultado |
| --- | --- |
| 5 fixtures (tono, mezcla, ruido, chirp, silencio) | Firma Kotlin = firma Rust, exacta |
| PCM remuestreado a 16 kHz | Idéntico byte a byte |
| JNI real (`apiVersion=1`, `System.load`) | Firma idéntica, 297 chars |

**G1: superada en host.** Es la evidencia más fuerte de este informe: el puerto es
bit-exacto en `f64`, sin tolerancias, incluso con ruido de banda ancha.

---

## 4. Latencia (µs por reconocimiento de 2 s)

### Tanda 1 (30 iteraciones)

| Implementación | min | p50 | p95 | max |
| --- | ---: | ---: | ---: | ---: |
| Rust (`fingerprint_pcm16_le`) | 30 454 | **32 397** | **33 515** | 38 202 |
| Kotlin JVM | 31 593 | 34 171 | 47 843 | 47 912 |

- p50: 5,2 % menos.
- p95: 30,0 % menos.

### Tanda 2 (50 iteraciones, dispositivo con más carga)

| Implementación | min | p50 | p95 | max |
| --- | ---: | ---: | ---: | ---: |
| Rust | 35 689 | **37 915** | **42 079** | 42 528 |
| Kotlin JVM | 36 538 | 39 353 | 55 171 | 61 060 |

- p50: 3,7 % menos.
- p95: 23,7 % menos.

### Mismo proceso, Rust a través de JNI (30 iteraciones)

| Implementación | min | p50 | p95 | max |
| --- | ---: | ---: | ---: | ---: |
| Rust vía JNI | 30 990 | **37 725** | **44 851** | 46 787 |
| Kotlin JVM | 31 792 | 38 223 | 50 298 | 52 689 |

- p50: 1,3 % menos.
- p95: 10,8 % menos.

### Lectura

Rust es consistentemente algo más rápido en p50 y claramente mejor en p95 (menos cola),
pero la mejora **no alcanza de forma repetible el criterio G2** (p95 nativo ≤ 0,7× Kotlin):

| Tanda | Ratio p95 Rust/Kotlin | G2 (≤ 0,70) |
| --- | ---: | --- |
| 30 iteraciones | 0,70 | Límite |
| 50 iteraciones | 0,76 | No |
| Mismo proceso JNI | 0,89 | No |

**G2 no superada de forma consistente.** El algoritmo actual deja margen: reutilizar
buffers, `f32` (con validación de paridad) o una FFT más optimizada podrían cambiar el
resultado, pero no se afirman mejoras antes de medirlas.

---

## 5. Memoria y asignaciones

| Métrica | Rust | Kotlin JVM |
| --- | ---: | ---: |
| Bytes asignados por llamada (p50) | 4 505 031 | 4 643 560 |
| Pico vivo (Rust) | 4 327 927 | n/d (heap JVM) |

- Rust asigna ~3 % menos que la ruta Kotlin.
- El pico de ~4,3 MB corresponde a los dos anillos `256 × 1025 × f64` (`fftOutputs` y
  `spreadFfts`) más buffers auxiliares. Es el coste del algoritmo, no del puente.
- Reducir a `f32` bajaría a ~2,2 MB, pero cambiaría la precisión y exigiría repetir la
  paridad. No se hizo.
- **G3 (RSS adicional ≤ 2 MB): no superada** si se mide el pico absoluto. La memoria
  nativa no es un ahorro frente a Kotlin, solo una ubicación distinta.

---

## 6. Tamaño de la biblioteca nativa

Medido sobre el `.so` aarch64 para Android 24 generado en este dispositivo con la
toolchain Termux (clang/NDK r30, misma familia que el NDK del proyecto):

| Artefacto | Bytes |
| --- | ---: |
| `.so` con símbolos | 537 032 |
| `.so` stripped (`llvm-strip --strip-unneeded`) | 346 344 |
| `.so` stripped comprimido (gzip -9) | 169 603 |

- Dependencias dinámicas: `libdl.so`, `libm.so`, `libc.so`.
- Alineación `LOAD`: `0x4000` (16 KB), ya compatible.
- Presupuesto propuesto: 400 KB stripped y 250 KB comprimido por ABI. ARM64 entra
  (338 KB / 166 KB), pero **armv7 y el tamaño final del APK/AAB deben medirse en CI**.
- **G4: parcial**, solo ARM64 y fuera del APK real.

---

## 7. Coste del puente JNI

No se aisló con una llamada trivial. Límite superior razonable por diseño:

- Una copia de 176 KB del `ByteArray` más la creación de un `jstring` de ~300 bytes.
- Frente a 32–38 ms de cómputo, el cruce es despreciable (<1 %) salvo que se añada una
  copia de salida grande o una llamada por muestra, que es justo lo que evita el diseño.
- La comparación en el mismo proceso muestra que la ruta JNI no pierde frente a Kotlin
  en p95; no hay evidencia de que el puente domine.

**No verificado** con un microbenchmark dedicado.

---

## 8. Batería, CPU y fluidez

- **Batería:** no medida. Requiere la app instrumentada y `batterystats` en un escenario
  controlado; desde Termux no hay una medición válida.
- **CPU:** no se midió `utime/stime` por operación; el tiempo de pared monohilo es un
  proxy razonable, pero no equivale a energía.
- **Fluidez de UI:** el reconocimiento ocurre en `Dispatchers.IO` y no bloquea la UI. No
  hay efecto esperado en frames; no medido.

**G5 (estabilidad 1 000 reconocimientos) y G6 (batería): pendientes.**

---

## 9. Reproducibilidad

```bash
# Rust: tests de paridad + benchmark
cd native/metrolist-engine
cargo test
cargo run --release --bin metrolist-fingerprint -- bench tests/fixtures/mix_2s_44k1.pcm --rate 44100 --iterations 50

# Kotlin: mismo fixture, JVM host
./gradlew :shared:testAndroidHostTest -Dmetrolist.benchmark=true \
  --tests '*ShazamSignatureBenchmarkTest*'
```

Los números crudos de esta sesión están en la sección 4. No se publica un porcentaje sin
la tabla que lo sustenta.

---

## 10. Conclusión

- **Lo demostrado:** el motor Rust es funcionalmente idéntico al Kotlin, compila como
  biblioteca Android ARM64 real, se carga por JNI y consume ligeramente menos tiempo y
  memoria en la misma CPU.
- **Lo no demostrado:** una ventaja suficiente y repetible que supere las puertas G2–G6
  en Android, ni una mejora de batería o RAM dentro de la app.
- **Decisión recomendada:** mantener Rust integrado y desactivable por fallback, sin
  retirar Kotlin, hasta que el benchmark en dispositivo (CI o instrumentado) confirme
  G2–G6. Si no las supera, conservar la implementación Kotlin, tal como exige el criterio
  final del encargo.
