# Cuellos de botella de rendimiento

Fecha: 2026-12-13
Commit analizado: `97a8acc61` (más el ajuste local de caché de búsqueda, sin commit).
Método: auditoría de código sobre el estado actual, apoyada en las mediciones de
`reports/device_benchmark_results.md` y en los informes previos de auditoría.
Niveles: **[M]** medido, **[E]** estático/estimado, **[P]** pendiente de medir en la app.

---

## 1. Prioridad

| # | Cuello | Dónde | Frecuencia | Evidencia | Impacto |
| --- | --- | --- | --- | --- | --- |
| 1 | Reconstrucción completa del snapshot de metadatos | `SongMetadataState.kt:75-145` | Cada emisión relevante de Room | [E] | Alto en RAM y CPU |
| 2 | Suscripción de cada fila al snapshot global (1–3 collectors por fila) | `SongMetadataState.kt:191,216`, `SongState.kt:14,27` | Cada fila compuesta | [E] | Jank invisible al scroll |
| 3 | Consulta de búsqueda con subconsulta `GROUP_CONCAT` por canción | `SongDao.kt:430-439` | Cada tecla | [E] | Alto en búsqueda |
| 4 | Escaneo y orden de toda la biblioteca antes de paginar | `LibraryViewModel.kt:1318-1345` | Cada tecla | [E] | Alto con bibliotecas grandes |
| 5 | Normalización repetida entre teclas | `SearchNormalization.kt:107-135` | Cada campo, cada tecla | **[M]** | Medio-alto |
| 6 | Recarga de `SONGS` al cambiar favoritos | `LibraryViewModel` (flujo de likes) | Cada cambio de favorito | [E] | Medio |
| 7 | Listas Compose con `SongItem` no `@Immutable` | `Models.kt` | Scroll de listas | [E] | Recomposición extra |
| 8 | Ecualizador por muestra cuando está activo | `ParametricEqualizer.kt`, `EqualizerAudioProcessor.kt:62` | Solo con EQ/visualizador | [E] | Medio (batería) |
| 9 | Huella de audio en reconocimiento | `MusicRecognitionService.kt:144` | Ocasional | **[M]** | Bajo (no es continuo) |
| 10 | Carga de imágenes y cachés | Coil / artwork | Continuo en listas | [E] | Medio |

---

## 2. Detalle

### 2.1 Metadatos y estado

`SongMetadataState.bind` observa `songMetadataValues()` y por cada emisión construye:

- `values` agrupando filas con metadatos personalizados,
- `durations` con `associate`,
- `libraryMemberships` con `associate`.

Room invalida por tabla: un “me gusta” o una edición de título puede rehacer los tres
mapas de toda la biblioteca. `publish` copia el mapa completo cuando cambia una entrada.

Mitigaciones ya presentes (H2.1/H2.2):

- `deriveStateOf` por fila en `displayed`, `isInLibraryAsState`, like y dislike.
- `publish` no emite si el valor no cambió.
- `mergeDisplayMetadata` evita copiar todas las entradas cuando no se eliminó ninguna.

Lo que sigue pendiente: `durations` y `libraryMemberships` se reconstruyen enteros, y
cada fila mantiene sus collectors aunque su valor no cambie. H2.2 completo requiere una
estructura persistente o flujos separados por dato.

### 2.2 Búsqueda

Ruta por tecla:

1. `librarySongSearchRows()` devuelve **todas** las canciones de la biblioteca, con
   título, título/artista personalizado, álbum y artistas concatenados mediante una
   subconsulta correlacionada `GROUP_CONCAT`.
2. `matchesNormalizedQuery` normaliza cada campo.
3. Se ordenan **todas** las coincidencias y solo después se pagina (200).
4. Se hidratan los `SongItem` de la página.

El coste no es solo Kotlin: la consulta SQL y la hidratación también escalan con la
biblioteca.

Medición controlada de la normalización (un proceso por combinación, 7 repeticiones,
p50, dispositivo real):

| Cadenas | Sin caché | Caché FIFO 2048 (antes) | Caché real 4096 |
| ---: | ---: | ---: | ---: |
| 1 000 | 115,3 ms | 4,1 ms | 9,1 ms |
| 5 000 | 302,9 ms | 260,4 ms | 120,1 ms |
| 20 000 | 451,2 ms | 571,4 ms | 438,1 ms |
| 50 000 | 1 114,6 ms | 1 434,4 ms | 1 157,8 ms |

La FIFO anterior empeora a partir de 5k; la real gana 2,5× a 5k y es neutra en 20k/50k.
Memoria acotada y medida: 4096 entradas, 140.830 caracteres al saturar.

Coste SQL medido (SQLite, 10k canciones): la consulta actual con `GROUP_CONCAT`
correlacionado tarda 181 ms; una columna normalizada persistida con `LIKE` tarda
7–27 ms. La normalización en Kotlin añade ~50 ms más. Detalle en
`reports/search_normalization_evaluation.md`.

### 2.3 Compose y listas

- `SongItem` contiene `List<ArtistTiny>` y no está anotado `@Immutable`; la skippability
  depende de la estabilidad inferida o del strong skipping.
- Cada fila visible colecciona favoritos, no-favoritos, preview remoto y snapshot de
  metadatos. `derivedStateOf` evita recomponer si el booleano no cambia, pero no elimina
  los colectores.
- LazyColumn solo compone filas visibles + prefetch; el coste de listas completas está
  en copias, consultas y filtros, no en el número de hijos compuestos.

### 2.4 Reproducción y audio

- `EqualizerAudioProcessor` hace bypass si el EQ es identidad y no hay consumidores de
  espectro (`EqualizerAudioProcessor.kt:62`).
- `AudioSpectrumMeter` solo captura con consumidores (`AudioSpectrumMeter.kt:44-74`).
- Cuando el usuario activa EQ/visualizador, el filtro biquad por muestra en `DoubleArray`
  es trabajo continuo en un hilo de tiempo real. Es el candidato DSP con más riesgo.

### 2.5 Rust/JNI

- Una sola llamada JNI por reconocimiento (`MusicRecognitionService.kt:144`), no por
  muestra ni por fila.
- Medido en el dispositivo: Rust 32,6 ms vs Kotlin 39,6 ms p50 en la misma CPU; Rust
  vía JNI 38,4 ms vs Kotlin 39,6 ms en el mismo proceso.
- No es un cuello en reproducción normal: solo se ejecuta al reconocer música.

### 2.6 Otros

- Carga de arte con Coil y proveedor de artwork: no medida.
- Consultas Room y corrutinas: la búsqueda corre en `Dispatchers.Default`; las consultas
  son `suspend`, no bloquean el hilo principal.
- No se detectaron temporizadores por línea ni logs en bucles calientes.

---

## 3. Qué no es un cuello (por ahora)

- El motor Rust de huella: impacto acotado al reconocimiento y con paridad exacta.
- El decodificador Opus nativo: ya es nativo y no hay evidencia de coste excesivo.
- La UI de reproducción por defecto: el EQ hace bypass.

## 4. Lo que falta por medir en la app

Cold/warm start, frames, jank, scroll, memoria de la app, CPU/batería en reproducción.
Requieren ADB/root o Macrobenchmark en dispositivo; ver
`reports/android_tooling_capabilities.md`.
