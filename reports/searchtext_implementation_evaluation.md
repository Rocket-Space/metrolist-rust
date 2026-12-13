# Evaluación de la implementación de `searchText` persistido

Fecha: 2026-12-13
Rama local: `experiment/searchtext` (sin commit ni push)
Estado: prototipo aislado ejecutable. **No se modificó el esquema de producción de Room
ni el código de la app.** La integración real queda como plan, no como cambio aplicado.

---

## 1. Auditoría de los puntos de escritura

Antes de implementar se revisaron todas las rutas que escriben `song` o sus artistas.

| Ruta | Método | ¿Afecta a `searchText`? | Acción necesaria |
| --- | --- | --- | --- |
| Inserción de canción | `SongDao.insert(SongEntity)` | Sí (title, customTitle, customArtist, albumName) | Recalcular |
| Actualización | `SongDao.update(SongEntity)` | Sí | Recalcular |
| Upsert individual | `SongDao.upsertSongEntity` | Sí | Recalcular |
| Upsert masivo | `SongDao.upsertSongEntities` | Sí | Recalcular en lote |
| Helper de upsert | `SongDao.upsert(SongEntity)` | Sí (mezcla customTitle/customArtist) | Recalcular |
| Artista | `upsert/update/delete(ArtistEntity)` | Sí (nombre del artista) | Recalcular todas las canciones del artista |
| Mapa canción-artista | `upsert(SongArtistMap)`, `delete(SongArtistMap)` | Sí | Recalcular canción afectada |
| Álbum | `update(AlbumEntity)` | No directamente: `albumName` vive en `song` | Revisar si se copia a `song` |
| Estado de descarga/caché | `isDownloaded`, `isCached` | No | Nada |
| Reproducción | `playbackPosition`, `totalPlayTime` | No | Nada |
| Biblioteca | `inLibrary` | No | Nada |
| Sync remoto | `RemoteLibrarySync` → `upsertSongEntities` | Sí | Cubierto por el DAO |
| Historial | `HistorySong` → `upsertSongEntities` | Sí | Cubierto |
| Podcasts | `PodcastLibrary` → `upsert(SongEntity)` | Sí | Cubierto |
| Edición de metadatos | `SongMetadataActions` → `upsert` | Sí | Cubierto |
| Restauración de backup | Reemplazo del archivo de BD | Sí (texto de otra plataforma) | Recalcular tras restaurar |
| Migración de BD antigua | `DatabaseMigrations` | Sí (filas existentes) | Backfill |

Conclusión de la auditoría: **hay varias rutas** que cambian metadatos (canción, artista y
mapa), no una sola. Cualquier implementación de producción debe centralizar el
recalculo en el DAO o en una capa que todas ellas atraviesen; no basta con tocar el
`upsert` de canción.

## 2. Diseño del prototipo

- `searchText` = campos no vacíos unidos con `U+001F`, cada uno normalizado con el
  `normalizeForSearch` real: título, título personalizado, artista personalizado, álbum y
  cada artista.
- El separador impide coincidencias a través del límite entre campos.
- Lectura: `searchText LIKE '%' || :q || '%'` con `:q` ya normalizado.
- Fallback: `runCatching { queryPersistent(term) }.getOrElse { queryCurrent(term) }`.
- Escrituras: insert, update de metadatos, renombrado de artista y borrado recalculan la
  fila o eliminan el texto.
- Importación de backup: si el texto persistido viene de otro normalizador, se
  recalcula.

Código: `experimental/searchtext/src/SearchTextPrototype.kt` y el modelo SQL en
`experimental/searchtext/sqlite/searchtext_proto.py`.

## 3. Pruebas funcionales ejecutadas

Salida real (`experimental/searchtext/run.sh searchtext`):

```text
migration + backfill: 213772 us; searchText(1)='cafe del marveranoarbol'
unicode/partial equivalence OK
metadata update OK
artist rename OK
delete OK
backup import: matches before recompute=0 after=1
All searchText prototype tests passed.
```

Cubre:

| Requisito | Resultado |
| --- | --- |
| Migración desde BD anterior | OK; backfill y consultas equivalentes |
| Instalación limpia | OK |
| Acentos y Unicode | OK (Café, Árbol, São, 東京, Straße, İstanbul, Björk, Mötley) |
| Mayúsculas/minúsculas | OK (misma normalización en escritura y consulta) |
| Búsquedas parciales | OK (`ancion`, `eatles`, `nuevo`) |
| Artistas, álbumes y títulos | OK |
| Actualización de metadatos | OK; el término viejo deja de coincidir |
| Renombrado de artista | OK; se actualizan todas sus canciones |
| Borrado | OK; la canción desaparece de la búsqueda |
| Backup/restauración | OK si se recalcula; con texto obsoleto hay 0 coincidencias |
| Equivalencia consulta actual vs persistida | OK en todos los términos probados |

El backup demuestra el riesgo multiplataforma: texto calculado por otro normalizador
(sin quitar acentos) da **0 coincidencias** para “cancion”; tras recalcular, **1**.

## 4. Mediciones

### 4.1 SQL real (SQLite, 10k canciones, 2,49 artistas/canción)

| Operación | p50 |
| --- | ---: |
| Consulta actual `GROUP_CONCAT` correlacionado | **150,4–158,2 ms** |
| Persistida `LIKE '%ab%'` (780 filas) | 10,4–10,6 ms |
| Persistida `LIKE '%zz%'` (778 filas) | 10,3–10,4 ms |
| Persistida `LIKE '%a%'` (9 114 filas) | 32,3–32,6 ms |
| Actualizar 1 canción (con commit) | 7,35 ms |
| Backfill de 10k | 765–868 ms |
| Borrar 1 canción (con commit) | 7,21 ms |

### 4.2 Lógica Kotlin en memoria (SQL excluido, 1k/10k/50k)

`experimental/searchtext/run.sh searchtext` reporta p50/p90/p95 del filtrado puro:

| N | Término | Actual p50 | Persistida p50 | Chars `searchText` |
| ---: | --- | ---: | ---: | ---: |
| 1k | ab | 18 589 µs | 1 525 µs | 59 869 |
| 10k | ab | 23 775 µs | 7 964 µs | 631 344 |
| 50k | ab | 128 083 µs | 24 507 µs | 3 272 847 |

Con término ancho (`a`) la ventaja se reduce o desaparece (10k: 22 587 vs 29 454 µs):
el escaneo de `searchText` más largo puede costar más que el `contains` por campo con
la caché caliente. Es una medición de lógica, no de SQL.

### 4.3 Almacenamiento

| Variante (10k canciones, archivo SQLite) | Tamaño | Incremento |
| --- | ---: | ---: |
| Esquema actual | 2 035 712 B | — |
| + columna | 2 924 544 B | +888 832 B |
| + índice | 3 829 760 B | +905 216 B más |

## 5. Compatibilidad multiplataforma

- Room 3 es KMP: una columna TEXT adicional funciona en Android, Desktop e iOS.
- `normalizeForSearch` es `expect/actual`; cada plataforma calcula su texto.
- Los backups cruzan plataformas: guardar una versión del normalizador y recalcular al
  importar si no coincide es obligatorio para no devolver búsquedas vacías.
- El índice B-tree no acelera `LIKE '%q%'`; FTS5 trigram no es viable con minSdk 24.

## 6. Riesgos

| Riesgo | Mitigación |
| --- | --- |
| Ruta de escritura olvidada → texto obsoleto | Centralizar en el DAO, tests por ruta, marcar “dirty” y recalcular |
| Renombrado/borrado de artistas | Recalcular las canciones afectadas |
| Backup de otra plataforma | Versión de normalizador + recálculo al importar |
| Migración lenta o bloqueante | Backfill por lotes en segundo plano, columna nullable, fallback hasta completar |
| Más almacenamiento (~1,7 MB/10k) | Aceptable; el índice es opcional |
| Diferencia de resultados entre plataformas | Mismos tests de corpus en Android/iOS/desktop |

## 7. Plan de integración a producción (no ejecutado)

1. Migración Room 71: `ALTER TABLE song ADD COLUMN searchText TEXT` (nullable).
2. Tabla/estado de versión del normalizador y de “índice listo”.
3. Backfill idempotente por lotes (`WHERE searchText IS NULL`) al arrancar.
4. Recalculo centralizado en cada escritura de la tabla de auditoría.
5. Consulta nueva solo si el estado dice “listo”; si no, consulta actual.
6. `runCatching` → consulta actual como fallback.
7. Marcar “dirty” al restaurar backup o cambiar de versión de normalizador.
8. Medir en dispositivo antes de borrar la consulta antigua.

## 8. Limitaciones

- No se compiló Room ni la app: el prototipo es un modelo lógico + SQL aislado.
- No hay medición en ART ni del coste de la migración real.
- El bench en memoria no incluye SQL.
- No se tocó la base de datos de producción, como se pidió.
