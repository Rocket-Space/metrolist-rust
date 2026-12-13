# Línea base de benchmarks en dispositivo

Fecha: 2026-12-13
Dispositivo: HONOR NLA-LX3 (HONOR X5c Plus), MediaTek Helio G81 / MT6769V/CB,
8 núcleos aarch64, 3,8 GB RAM, Android 15, arm64-v8a.
Commit: `97a8acc61` (+ ajuste de caché local, sin commit).

---

## 1. Qué se puede usar como línea base

La app MetroList Rust está instalada y funcionando en el dispositivo, pero **desde
Termux no hay acceso a su proceso**: sin ADB/root no se pueden leer frames, memoria,
CPU ni trazas de la app (ver `reports/android_tooling_capabilities.md`).

Por tanto:

- **Línea base de la app (inicio, UI, reproducción, batería): pendiente.** No existe una
  medición previa válida de MetroList original en este entorno y no se va a inventar.
- **Línea base de cómputo puro (sí medida):** implementación Kotlin de referencia de la
  huella de audio y arnés de normalización de búsqueda, ejecutados en la CPU real del
  dispositivo (JVM de Termux, no ART).

## 2. Condiciones de medición

- Mismo dispositivo, misma entrada (`tests/fixtures/mix_2s_44k1.pcm`, 2 s, 44,1 kHz).
- Calentamiento previo de 5–10 iteraciones.
- 100 iteraciones para la huella; 5 repeticiones por configuración en búsqueda.
- Sin control de temperatura ni de carga de fondo (el dispositivo tenía ~2,8 GB usados).
- JVM OpenJDK 21.0.13.1 para Kotlin; Rust 1.100.1 nativo; JNI contra la `.so` Android
  arm64 generada por el proyecto.

## 3. Valores de referencia (baseline)

### Huella de audio (µs por 2 s de audio)

| Implementación | p50 | p90 | p95 | Asignaciones |
| --- | ---: | ---: | ---: | ---: |
| Kotlin JVM | 39 608 | 47 341 | 48 738 | 4 643 560 B |
| Rust nativo | 32 558 | 38 958 | 43 042 | 4 505 031 B |
| Rust vía JNI (mismo proceso) | 38 388 | 41 389 | 42 572 | n/d |

Variabilidad entre tandas: p50 de Kotlin 34–40 ms y de Rust 32–38 ms; las conclusiones
se limitan a comparaciones dentro de la misma tanda.

### Normalización de búsqueda (p50 de 3 pasadas × 5 consultas)

| Cadenas | Sin caché | Caché FIFO 2048 |
| ---: | ---: | ---: |
| 1 000 | 47,5 ms | 8,4 ms |
| 5 000 | 206,0 ms | 205,1 ms |
| 20 000 | 449,9 ms | 595,2 ms |

## 4. Reproducción

```bash
# Rust
cd native/metrolist-engine
cargo run --release --bin metrolist-fingerprint -- bench tests/fixtures/mix_2s_44k1.pcm --rate 44100 --iterations 100

# Kotlin (equipo con Android SDK/Gradle)
./gradlew :shared:testAndroidHostTest -Dmetrolist.benchmark=true \
  --tests '*ShazamSignatureBenchmarkTest*'
```

El arnés de normalización usa `SearchNormalization.kt` real con el actual JVM de
`decomposeCanonical`/`composeCanonical` y un stub JVM de `SynchronizedObject` basado en
`ReentrantLock`; no está incluido como tarea Gradle en este commit.

## 5. Pendiente

Cold start, warm start, tiempo hasta interactuar, navegación, scroll, recomposición,
frames perdidos, jank, biblioteca, reproducción, memoria, CPU y batería de la app.
Requieren ADB/root o Macrobenchmark en el dispositivo real.
