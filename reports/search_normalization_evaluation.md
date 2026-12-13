# Evaluación de búsqueda y normalización

Fecha: 2026-12-13
Dispositivo: HONOR NLA-LX3 (MT6769V/CB), Android 15, Termux JVM 21.
Estado: cambios locales sin commit. No se modificó el esquema de producción.

---

## Parte A. Validación de `SearchNormalizationCache`

Código: `shared/src/commonMain/kotlin/com/metrolist/shared/utils/SearchNormalization.kt:107-135`.

### A.1 Qué significa “capacidad 4096”

- 4096 es el **número máximo de entradas** (pares clave→valor), no bytes ni cadenas.
- Cada entrada: clave = cadena original; valor = `normalizeForSearch(clave)`.
- Solo se admiten cadenas **no ASCII** y de longitud ≤256. Las ASCII van directas a
  `lowercase()` sin tocar la caché.
- Cuando está llena: **no se insertan más entradas y no se expulsa ninguna**. El
  conjunto cacheado queda estable hasta que termine el proceso.

### A.2 Memoria

- No hay un presupuesto explícito en bytes, pero el tamaño está acotado por:
  4096 entradas × (clave ≤256 chars + valor acotado por la normalización de ≤256 chars)
  más el overhead del `LinkedHashMap`.
- Medido al saturar: **4096 entradas, 140.830 caracteres retenidos** (clave+valor).
  En JVM con compact strings eso es del orden de cientos de KB; estimación <1 MB
  contando cabeceras de objeto y tabla del mapa [E].
- Las entradas **no crecen indefinidamente**: el mapa no supera 4096 y cada cadena está
  acotada. Lo que sí es cierto es que se retienen hasta que muera el proceso: no hay
  limpieza ni caducidad.

### A.3 Concurrencia

- El mapa se lee y escribe siempre dentro de `synchronized(searchNormalizationLock)`.
- La normalización se calcula **fuera** del bloqueo.
- Dos hilos pueden calcular e insertar la misma clave; la segunda inserción escribe un
  valor igual. No hay corrupción ni resultados distintos.
- No hay carreras sobre el mapa: las operaciones sobre `LinkedHashMap` están
  serializadas.

### A.4 Corrección y resultados obsoletos

- `normalizeForSearch` es una función pura de la cadena (usa `lowercase`/`uppercase`
  invariantes, sin locale del dispositivo). La misma clave produce siempre el mismo
  valor.
- Las cadenas son inmutables: una entrada no puede quedar “desactualizada” para su clave.
- Riesgo real: entradas de una biblioteca anterior ocupan espacio y reducen la utilidad
  de la caché tras cambios grandes, pero **no devuelven resultados incorrectos**.
  `SearchNormalizationCacheTest` verifica la equivalencia con la ruta sin caché.

### A.5 Medición comparativa

Arnés: `SearchNormalization.kt` real, un proceso JVM por combinación (estado de caché
controlado), 2 pasadas de calentamiento, 7 repeticiones, cada repetición 3 pasadas × 5
consultas sobre el corpus; asignaciones con `ThreadMXBean`. Corpus de 8 patrones (7/8 no
ASCII) para forzar el peor caso de memoria.

| N | Política | p50 (µs) | p90 (µs) | p95 (µs) | Ratio vs sin caché | Asignado p50 (B) | Entradas | Chars |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1k | none | 115 307 | 164 421 | 164 421 | 1,000 | 6 114 816 | 0 | 0 |
| 1k | fifo2048 | 4 109 | 12 467 | 12 467 | **0,036** | 576 | 1 000 | 32 280 |
| 1k | real4096 | 9 093 | 44 122 | 44 122 | 0,079 | 105 576 | 875 | 28 556 |
| 1k | nogate4096 | 5 230 | 12 771 | 12 771 | 0,045 | 576 | 1 000 | 32 280 |
| 1k | twotier | 20 033 | 42 358 | 42 358 | 0,174 | 576 | 1 000 | 32 280 |
| 5k | none | 302 914 | 408 773 | 408 773 | 1,000 | 31 254 816 | 0 | 0 |
| 5k | fifo2048 | 260 438 | 489 098 | 489 098 | 0,860 | 34 254 264 | 2 048 | 70 656 |
| 5k | real4096 | 120 130 | 140 869 | 140 869 | **0,397** | 2 495 376 | 4 096 | 140 830 |
| 5k | nogate4096 | 92 128 | 164 882 | 164 882 | 0,304 | 5 682 216 | 4 096 | 139 092 |
| 5k | twotier | 61 217 | 104 266 | 104 266 | 0,202 | 1 970 376 | 4 721 | 160 554 |
| 20k | none | 451 209 | 784 418 | 784 418 | 1,000 | 126 729 264 | 0 | 0 |
| 20k | fifo2048 | 571 421 | 13 729 254 | 13 729 254 | 1,266 | 138 729 264 | 2 048 | 74 752 |
| 20k | real4096 | 438 131 | 527 905 | 527 905 | **0,971** | 97 969 824 | 4 096 | 140 830 |
| 20k | nogate4096 | 420 830 | 494 052 | 494 052 | 0,933 | 101 156 664 | 4 096 | 139 092 |
| 20k | twotier | 397 397 | 555 428 | 555 428 | 0,881 | 97 109 664 | 5 120 | 173 322 |
| 50k | none | 1 114 553 | 1 164 063 | 1 164 063 | 1,000 | 318 879 264 | 0 | 0 |
| 50k | fifo2048 | 1 434 417 | 1 533 078 | 1 533 078 | 1,287 | 348 879 264 | 2 048 | 74 752 |
| 50k | real4096 | 1 157 755 | 1 185 239 | 1 185 239 | **1,039** | 290 119 824 | 4 096 | 140 830 |
| 50k | nogate4096 | 1 161 224 | 1 210 247 | 1 210 247 | 1,042 | 293 306 664 | 4 096 | 139 092 |
| 50k | twotier | 1 189 062 | 1 214 349 | 1 214 349 | 1,067 | 289 259 664 | 5 120 | 173 322 |

Nota: con 7 repeticiones, p90 y p95 coinciden en el máximo observado; los ratios p50 son
la señal fiable. Variabilidad entre tandas del dispositivo: ±10–20 %.

### A.6 La anomalía de 1k

Con 1k cadenas, la implementación real (9,1 ms) es ~2× más lenta que FIFO (4,1 ms) y que
la variante sin filtro ASCII (5,2 ms), aunque sigue siendo 12,6× mejor que no cachear.
Dos causas verificables:

1. **ASCII fuera de la caché**: 125 de las 1000 cadenas son ASCII y se re-normalizan en
   cada llamada. FIFO y `nogate` también las cachean.
2. **Coste del bloqueo**: `real4096` hace una sección crítica por llamada; las variantes
   del arnés usan un mapa sin bloqueo. La diferencia entre `real4096` y `nogate4096`
   (3,9 ms sobre ~13 000 llamadas) da ~0,3 µs por llamada, coherente con el coste de
   `ReentrantLock` en este dispositivo.

No se acepta una mejora a costa de memoria no controlada: la memoria está acotada
(4096 entradas, 140 830 chars medidos). La decisión es mantener la política actual:
es la única que no empeora en ningún tamaño de forma clara y gana 2,5× a 5k.

### A.7 Conclusión de A

- Memoria: **acotada y medida**, no crece indefinidamente.
- Concurrencia: **correcta**.
- Resultados: **correctos**, sin obsolescencia posible.
- A 50k el beneficio desaparece (ratio 1,04, dentro del ruido); el arreglo definitivo es
  persistir la normalización (Parte B).

---

## Parte B. Normalización persistente en Room

### B.1 Esquema y consultas actuales

- `DATABASE_VERSION = 70`, Room 3 KMP, migraciones en `commonMain`
  (`DatabaseMigrations.kt`, `MusicDatabase.kt`).
- `SongEntity` (`shared/.../db/entities/SongEntity.kt:23`) tiene `title`, `customTitle`,
  `customArtist`, `albumName`, `inLibrary`, etc.
- Los artistas viven en `artist` + `song_artist_map`.
- `librarySongSearchRows()` (`SongDao.kt:430-439`) devuelve todas las canciones de la
  biblioteca con una subconsulta correlacionada `GROUP_CONCAT` de artistas.
- La normalización se hace después en Kotlin, campo por campo, en cada tecla.

### B.2 Medición SQL (SQLite 3.55, 10 000 canciones, 2,5 artistas de media)

| Consulta | p50 | Filas devueltas |
| --- | ---: | ---: |
| Actual (`GROUP_CONCAT` correlacionado, todas las columnas) | **181,4 ms** | 10 000 |
| Persistente `LIKE '%ab%'` | 7,9 ms | 417 |
| Persistente `LIKE '%zz%'` | 7,2 ms | 436 |
| Persistente `LIKE '%a%'` | 27,3 ms | 7 553 |
| Refresco completo de `searchText` (10k filas + índice) | 61,0 ms | — |

Es una medición con SQLite de escritorio sobre el mismo tipo de esquema; Android usa
otra versión de SQLite, así que los valores absolutos son indicativos, pero la
diferencia de forma (subconsulta correlacionada vs escaneo simple) es estructural.

### B.3 Coste por tecla estimado (10k canciones)

| Enfoque | SQL | Normalización Kotlin | Total aproximado |
| --- | ---: | ---: | ---: |
| Actual | 181 ms | ~50 ms (1,5 µs/campo) | **~230 ms** |
| Caché actual | 181 ms | reducida; neutra a 20k | ~180–200 ms |
| Persistente | 7–27 ms | 0 | **~10–30 ms** |
| FTS5/índice (si viable) | <5 ms | 0 | <5 ms |

La caché no toca la consulta; la persistencia elimina también el `GROUP_CONCAT`.

### B.4 Escritura, índice y migración

- **Escritura:** cada `upsert` de canción, cambio de metadatos personalizados o de
  artistas debe recalcular `searchText`. Coste por canción: microsegundos. El refresco
  completo medido (10k) es 61 ms más la normalización Kotlin.
- **Migración:** `ALTER TABLE song ADD COLUMN searchText TEXT` + backfill + índice.
  Room 3 permite migración manual versionada; hay precedentes en el proyecto.
- **Índice:** un índice B-tree **no acelera** `LIKE '%q%'` (comodín inicial). Solo sirve
  para prefijos o para FTS.
- **FTS5 trigram:** requiere SQLite ≥3.34; Android 7 (minSdk 24) trae 3.9 → **no fiable**.
  FTS5 con `unicode61` cambia la semántica (búsqueda por tokens/prefijos, no subcadena).
  Se puede habilitar FTS cuando el dispositivo lo soporte y usar `LIKE` como fallback,
  pero es más complejidad.

### B.5 Sincronización y compatibilidad KMP

- Todas las rutas de escritura deben actualizar `searchText`: upsert de canción,
  edición de título/artista, importación, restauración de backup, sync remoto y cambios
  de artistas. Si una ruta lo olvida, la búsqueda queda desactualizada. Mitigación:
  una única función de cálculo, tests y, si acaso, un trigger SQLite (la normalización
  Unicode completa no está en SQLite sin ICU, así que el trigger no puede calcularlo).
- **KMP:** Room 3 es multiplataforma y una columna TEXT no rompe Android/iOS/desktop.
  Pero `normalizeForSearch` es `expect/actual`: cada plataforma calcula su texto. Un
  backup exportado de Android e importado en iOS puede traer texto calculado con otro
  normalizador. Mitigación: recalcular `searchText` tras restaurar un backup.
- Los resultados de búsqueda ya pueden diferir entre plataformas hoy por el mismo
  motivo; persistir no empeora la paridad si se recalcula al importar.

### B.6 Comparación de alternativas

| Enfoque | Coste/tecla | Escritura | Memoria | Riesgo | Veredicto |
| --- | --- | --- | --- | --- | --- |
| Actual | ~230 ms | 0 | 0 | 0 | Base |
| Caché actual | ~180–200 ms | 0 | <1 MB acotado | Bajo | Mantener como paso intermedio |
| Columna persistente + `LIKE` | ~10–30 ms | Recalcular por escritura; migración | Columna+índice ~1–2 MB | Medio | **Recomendado como siguiente paso** |
| FTS5 trigram | <5 ms | Índice FTS | Más | Alto (versión/tokenizer) | Solo con fallback y API ≥30 |
| FTS5 unicode61 | <5 ms | Índice FTS | Más | Cambia semántica | Evaluar si se acepta búsqueda por tokens |

### B.7 Recomendación

1. Mantener la caché actual (memoria acotada, sin obsolescencia) mientras no exista la columna.
2. Implementar `searchText` persistente con migración Room y backfill, actualizado en
   todas las escrituras, y consulta `LIKE` (medida 6–25× más rápida en SQL).
3. Reevaluar FTS5 solo si la semántica por tokens es aceptable o hay fallback por versión.
4. Recalcular `searchText` al importar backups entre plataformas.
5. No modificar el esquema de producción todavía: falta medir en la app real con ADB.

### B.8 Pendiente de medir

- Tiempo real por tecla en la app con 1k/10k/50k canciones (ART, Room Android).
- Coste de la migración y del backfill en el arranque.
- Memoria real de columna + índice en el APK y en disco.
- Paridad Unicode entre `java.text.Normalizer`, Foundation y el normalizador usado en escritorio.
