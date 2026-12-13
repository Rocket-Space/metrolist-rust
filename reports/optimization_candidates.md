# Candidatos de optimización

Fecha: 2026-12-13
Base: `97a8acc61` + ajuste local de caché (sin commit).
Orden: impacto esperado / riesgo. “Estado” indica si ya está hecho, propuesto o
descartado. Ninguna cifra de la app está medida sin indicarlo.

---

## 1. Tabla priorizada

| # | Candidato | Beneficio esperado | Riesgo | Esfuerzo | Evidencia | Estado |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | Precomputar el texto normalizado de búsqueda en Room (columna + índice o FTS) | Alto: elimina normalización y reduce la consulta | Medio (migración de BD) | Medio | Medición de normalización | Prototipo experimental hecho; integración pendiente |
| 2 | Política de caché de normalización sin evicción | Alto a 5k, neutro a 20k | Bajo | Bajo | **Medido** | **Hecho (local)** |
| 3 | Actualización incremental de `durations`/`libraryMemberships` | Alto en RAM/CPU de metadatos | Alto (corrección) | Alto | Auditoría estática | Propuesto (H2.2) |
| 4 | Acotar la recarga de `SONGS` al cambiar favoritos | Medio-alto | Medio | Medio | Auditoría estática | Propuesto (H2.2) |
| 5 | Evitar asignación en `lowercase` ASCII ya en minúsculas | Bajo-medio | Bajo | Bajo | Medición de caché | Propuesto |
| 6 | Caché de dos niveles (ASCII acotada + Unicode) | Medio a 1k, mantener 20k | Bajo-medio | Medio | **Medido** (variantes) | Evaluar |
| 7 | Marcar `SongItem` como `@Immutable` o estabilizar sus campos | Medio en scroll | Bajo | Bajo | Auditoría estática | Propuesto |
| 8 | Reutilizar buffers / `f32` validado en la huella Rust | RAM: 4,3 MB → ~2,2 MB | Medio (paridad) | Medio | Benchmark Rust | Propuesto |
| 9 | Perfil de arranque (baseline profile) y verificación | Medio en cold start | Bajo | Medio | `baseline-prof.txt` existente | Revisar |
| 10 | Ajuste de cachés de imágenes (memoria/disco) | Medio | Bajo | Bajo | Sin medir | Propuesto |
| 11 | EQ en `FloatArray` sin asignaciones por buffer | Medio (solo con EQ activo) | Medio | Medio | Sin medir | Diferido |
| 12 | `DynamicsProcessing` de Android para EQ (API 28+) | Medio-alto con EQ | Alto (paridad de audio) | Alto | Sin medir | Diferido |
| 13 | Migrar búsqueda/metadatos a Rust | Ninguno demostrado | Alto | Alto | Propuesta Rust | Rechazado |
| 14 | Rust por fila para Compose | Negativo | Alto | Alto | Análisis JNI | Rechazado |
| 15 | `LibraryViewModel`: actualizar solo likes en vez de recargar SONGS | Alto: SQL 50,7 ms → ~9,2 ms medido | Medio | Medio | Reparto SQL medido | Modelo experimental hecho; integración pendiente |
| 16 | Diferir `initial = ...` de `collectAsState` con `remember` | Bajo-medio: menos asignaciones por recomposición | Bajo | Bajo | Hecho estático | Propuesto |
| 17 | Selectores o recolección local en MobileApp/MobileLibrary/ListenTogether | Medio en jank | Medio | Medio | Inventario estático | Requiere trazas |
| 18 | Revisar `runBlocking` de MusicService (main, ≤3 s) y MediaArtwork (binder, 30 s) | Medio | Medio | Medio | Auditoría estática | Propuesto (con trazas) |
| 19 | FTS5 con fallback por versión de SQLite | Alto en búsqueda | Alto | Alto | Análisis de versiones | Evaluar tras nº 1 |

---

## 2. Detalle de los principales

### 2.1 Texto normalizado precomputado (nº 1)

El coste real por tecla es: consulta SQL con `GROUP_CONCAT` correlacionado + normalizar
cada campo + ordenar todas las coincidencias. Precomputar en la fila:

```sql
ALTER TABLE song ADD COLUMN searchText TEXT;
CREATE INDEX index_song_searchText ON song(searchText);
-- o FTS5 con tokenizer trigram si minSdk 24 lo soporta de forma fiable
```

Pros: una sola normalización por canción, consulta indexada, sin caché que ajustar.
Contras: migración, mantener la columna en todas las escrituras (título/artista/álbum
personalizados, importaciones, backups), y paridad Unicode Android/iOS/desktop.

Medición SQL hecha (SQLite, 10k canciones, 2,5 artistas por canción): la consulta actual
con `GROUP_CONCAT` correlacionado tarda 181 ms; con `searchText` persistido y `LIKE`,
7–27 ms; refrescar las 10k filas con índice cuesta 61 ms. Falta medir en la app real.

### 2.2 Caché de normalización (nº 2, hecho)

Medido con el código real en el dispositivo (3 pasadas × 5 consultas, p50):

| Cadenas | Sin caché | FIFO 2048 | 4096 sin evicción |
| ---: | ---: | ---: | ---: |
| 1 000 | 115,3 ms | 4,1 ms | 9,1 ms |
| 5 000 | 302,9 ms | 260,4 ms | 120,1 ms |
| 20 000 | 451,2 ms | 571,4 ms | 438,1 ms |
| 50 000 | 1 114,6 ms | 1 434,4 ms | 1 157,8 ms |

Cada columna de caché procede de una tanda distinta (el “sin caché” a 1k varió entre
47 y 80 ms); los ratios se calculan dentro de la misma tanda. La política FIFO anterior
empeoraba un 32 % a 20k; la nueva nunca empeora y es 10× mejor a 5k.
A 1k una caché que también guarde ASCII baja a 6,9 ms, pero a 20k sube a 409,7 ms.
Decisión: mantener la política actual (mejor equilibrio en el rango realista); el
candidato nº 1 hace innecesaria la caché a largo plazo.

### 2.3 Snapshot incremental de metadatos (nº 3)

Idea: mantener `durations` y `libraryMemberships` como mapas inmutables versionados y
actualizar solo las claves que cambian. Sin estructura persistente en stdlib, una copia
O(n) sigue siendo necesaria; la alternativa es separar los flujos y suscribir cada fila
solo a lo que usa. Riesgo alto de romper favoritos, historial o reproducción.

### 2.4 `SongItem` estable (nº 7)

`SongItem` contiene `List<ArtistTiny>`. Anotarlo `@Immutable` o envolver las listas en
un tipo estable puede mejorar la skippability de Compose. Requiere medir recomposiciones
en dispositivo (Perfetto/Compose tracing) para no aplicar un cambio cosmético.

### 2.5 Huella Rust (nº 8)

Los anillos `256 × 1025 × f64` dominan los 4,3 MB. Pasar a `f32` ahorra ~2 MB, pero
puede cambiar picos por redondeo: obligatorio repetir los 5 fixtures y el corpus JNI
antes de adoptarlo. No se hará sin paridad exacta.

### 2.6 EQ (nº 11-12)

Solo afecta a usuarios con EQ/visualizador activo; el camino por defecto hace bypass.
Antes de Rust hay que evaluar `DynamicsProcessing` (API 28+) y las mejoras Kotlin.
Cualquier cambio debe pasar pruebas de underrun y comparación muestra a muestra.

---

## 3. Descartados

- **Rust para `SongMetadataState`, búsqueda, ordenación, backups o cachés**: duplicaría
  estado de Room, exigiría JNI por fila o sincronización manual y rompería la paridad
  multiplataforma. Ver `reports/rust_engine_proposal.md`.
- **Optimizar Compose como sustituto de Rust**: H2.1/H2.2 y Rust son complementarios,
  no sustitutos; la decisión se toma por medición, no por preferencia.

---

## 4. Orden recomendado

1. Nº 1 (texto normalizado en BD) con medición antes/después. El prototipo ya mide
   SQL 158 ms → 10–33 ms, +1,7 MB de disco para 10k canciones y equivalencia funcional.
2. Nº 15 (solo likes en `LibraryViewModel`), detrás de bandera, con Perfetto.
3. Nº 3 y 4 (H2.2 restante) con Macrobenchmark en dispositivo.
4. Nº 16 (inicial perezoso) y nº 17 (selectores) con tracing de Compose.
5. Nº 18 (`runBlocking`) con trazas de `onDestroy` y del provider de carátulas.
6. Nº 8 (huella `f32`) solo si se repite la paridad exacta.
7. Nº 19 (FTS) solo si el escaneo con la columna persistida sigue siendo el cuello.
8. EQ solo con un protocolo de audio dedicado.
