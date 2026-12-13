# Registro de optimizaciones de rendimiento

Fecha: 2026-12-13
Repositorio: `Rocket-Space/metrolist-rust`
Commit de partida: `97a8acc61`
Estado: **sin commit ni push**. Solo hay cambios locales en dos archivos.

---

## 1. Secuencia de esta fase

### Paso 1 — Auditoría

- Revisión del estado del repositorio y de los commits H2/Rust existentes.
- Inventario de optimizaciones ya presentes:
  - H2.1: `derivedStateOf` por fila en likes/dislikes y en `displayed`/`isInLibrary`.
  - H2.2: `publish` sin emisiones espurias, fusión de metadatos sin copias completas,
    caché de normalización, clave de orden precomputada.
  - Home: filtro de elementos ocultos sin copias cuando está vacío.
- Hotspots priorizados en `reports/performance_hotspots.md`.

### Paso 2 — Medición

- Rust vs Kotlin vs JNI de la huella de audio: 100 iteraciones, p50/p90/p95.
- Caché de normalización: 1k/5k/20k cadenas con el código real.
- Herramientas disponibles: `reports/android_tooling_capabilities.md`.

### Paso 3 — Optimización guiada por medición

La caché de normalización con política FIFO de 2048 entradas:

- era 5,7× más rápida con 1k cadenas,
- era neutra con 5k,
- **empeoraba un 32 % con 20k** (thrashing: cada pasada expulsaba todo).

Cambio aplicado en `shared/.../utils/SearchNormalization.kt`:

1. Solo se cachean cadenas no ASCII (la normalización cara: NFD/NFC). ASCII se queda en
   `lowercase()`, que es barato.
2. Capacidad 4096 y **sin evicción**: al llenarse, se conserva el conjunto estable en vez
   de expulsar entradas usadas.
3. Se mantienen el límite de longitud 256 y el bloqueo actual.

Resultado medido (mismo arnés, mismo dispositivo, p50):

| Cadenas | Sin caché | Antes (FIFO 2048) | Después (4096 sin evicción) | Cambio vs antes |
| ---: | ---: | ---: | ---: | ---: |
| 1 000 | 68,7 ms | 8,4 ms | 37,9 ms | +352 % (peor) |
| 5 000 | 180,8 ms | 205,1 ms | 17,4 ms | −92 % (mejor) |
| 20 000 | 472,9 ms | 595,2 ms | 358,8 ms | −40 % (mejor) |

Interpretación: se pierde parte de la ganancia a 1k, pero se gana mucho a 5k y se
elimina la regresión a 20k. Se probó también cachear ASCII (1k: 6,9 ms; 5k: 33,6 ms;
20k: 409,7 ms) y se descartó por el peor comportamiento a 20k y por el mayor uso de
memoria.

`SearchNormalizationCacheTest` sigue pasando con la nueva política.

### Paso 4 — Otros cambios locales

- `native/metrolist-engine/src/bin/metrolist-fingerprint.rs`: se añadió p90 al informe
  del benchmark. No cambia el algoritmo.

---

## 2. Archivos modificados localmente

```text
shared/src/commonMain/kotlin/com/metrolist/shared/utils/SearchNormalization.kt
native/metrolist-engine/src/bin/metrolist-fingerprint.rs
```

Sin cambios en Rust de la huella ni en H2.1.

## 3. Reversión

```bash
git checkout -- shared/src/commonMain/kotlin/com/metrolist/shared/utils/SearchNormalization.kt
git checkout -- native/metrolist-engine/src/bin/metrolist-fingerprint.rs
```

## 4. Pendiente

- Repetir la medición de búsqueda dentro de la app (con 1k/10k canciones reales) cuando
  haya ADB/root o Macrobenchmark.
- Implementar el texto normalizado precomputado (candidato nº 1).
- Cold/warm start, jank, memoria y batería: no medidos.
- Cualquier nuevo cambio requiere repetir la línea base y comparar antes de adoptarlo.

---

## 5. Fase de validación de caché y búsqueda (2026-12-13)

No se modificó código fuente en esta fase; solo se midió y se documentó.

### A. Caché de normalización

- Arnés controlado con un proceso JVM por combinación (estado limpio), 2 calentamientos,
  7 repeticiones y corpus de 1k/5k/20k/50k.
- Resultado: FIFO 2048 empeora a partir de 5k (1,27–1,29×); la real 4096 es 2,5× mejor
  a 5k, neutra a 20k y ~1,04× a 50k (dentro del ruido).
- Memoria medida al saturar: 4096 entradas, 140.830 caracteres. Sin crecimiento
  indefinido, sin obsolescencia (función pura), concurrencia correcta.
- Anomalía de 1k: FIFO también cachea ASCII y la real paga el bloqueo (~0,3 µs/llamada).
- Decisión: mantener la política actual. No se aceptó ninguna mejora con memoria no
  controlada. Detalle: `reports/search_normalization_evaluation.md`.

### B. Normalización persistente en Room

- Medición SQL con 10k canciones: actual 181 ms vs persistente 7–27 ms; refresco
  completo 61 ms.
- Índice B-tree no acelera `LIKE '%q%'`; FTS5 trigram exige SQLite ≥3.34 y minSdk 24
  (Android 7) trae 3.9. FTS5 unicode61 cambia la semántica.
- Recomendado como siguiente paso: columna `searchText` + migración + backfill +
  actualización en todas las escrituras. No se tocó el esquema de producción.

### C. Auditoría adicional

- `LibraryViewModel` recarga `SONGS` en cada emisión de `likedSongsFlow` (`:409`).
- `runBlocking` en rutas de arranque/backup/reproducción:
  `AppModule.kt:136`, `BackupRestoreManager.kt:597`, `MediaArtworkProvider.kt:121`,
  `MusicService.kt:3803`. Candidatos a revisar con trazas reales.
- `MobileApp.kt`, `MobileLibrary.kt` y `ListenTogetherScreen.kt` concentran 14–30
  `collectAsState` cada uno; revisar solo con perfil de recomposición.
- Cachés de imágenes vía `SingletonImageLoader`; sin medir.

### D. Instrumentación

- Procedimiento ADB/Macrobenchmark/Perfetto añadido a
  `reports/android_tooling_capabilities.md`.
- En Termux sin root/ADB no se puede ejecutar; queda listo para el dispositivo real.
