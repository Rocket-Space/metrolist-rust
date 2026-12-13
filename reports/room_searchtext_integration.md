# Integración Room de `searchText`

Fecha: 2026-12-13
Rama: `experiment/searchtext` (sin commit ni push)
Estado: **integración preparada y validada en SQLite; no aplicada a producción y no
compilada con Room.** No se activó ninguna bandera.

---

## 1. Esquema actual auditado

- `DATABASE_VERSION = 70` (`MusicDatabase.kt:46`, Room 3 KMP).
- `SongEntity` (`db/entities/SongEntity.kt:23`): `title`, `customTitle`, `customArtist`,
  `albumName`, `inLibrary`, `duration`, etc.
- Artistas en `artist` + `song_artist_map`.
- Migraciones en `DatabaseMigrations.kt` / `MusicDatabase.kt` (SQL en `commonMain`).
- Índice de pruebas de migración: `shared/src/androidHostTest/.../AndroidDatabaseMigrationTest.kt`.

## 2. Migración 71 preparada

Archivo: `experimental/searchtext/room/MIGRATION_70_71.sql` (no registrado en
`MusicDatabase`).

```sql
ALTER TABLE song ADD COLUMN searchText TEXT;
ALTER TABLE song ADD COLUMN searchTextDirty INTEGER NOT NULL DEFAULT 1;
CREATE INDEX index_song_searchText ON song(searchText);
CREATE INDEX index_song_searchTextDirty ON song(searchTextDirty);
CREATE TABLE search_index_state(id INTEGER PRIMARY KEY CHECK (id = 1),
                                normalizerVersion INTEGER NOT NULL,
                                ready INTEGER NOT NULL DEFAULT 0);
```

Más triggers:

| Trigger | Cuándo | Efecto |
| --- | --- | --- |
| `song_search_dirty_after_insert` | INSERT en `song` | fila dirty + `ready = 0` |
| `song_search_dirty_after_update` | UPDATE de `title`, `customTitle`, `customArtist`, `albumName` | fila dirty + `ready = 0` |
| `song_artist_search_dirty_after_insert/delete/update` | cambios en `song_artist_map` | canción(es) dirty + `ready = 0` |
| `artist_search_dirty_after_rename` | UPDATE de `artist.name` | todas las canciones del artista dirty + `ready = 0` |

Los triggers son SQL puro: no intentan normalizar Unicode (SQLite sin ICU no puede).
Solo marcan trabajo pendiente; el cálculo lo hace Kotlin.

Por qué así: los triggers cubren **todas** las rutas de escritura, incluidas las que no
pasen por un DAO concreto (UPSERT de Room, sync, importaciones, mapas de artistas), y la
recuperación es trivial (dirty = pendiente). La alternativa de recalcular en cada
escritura Kotlin exige auditar y no olvidar ninguna ruta; ya se identificaron al menos
seis.

## 3. Backfill por lotes, reanudable

```kotlin
// Indexador propuesto (pseudocódigo Kotlin)
suspend fun ensureSearchIndex() {
    if (state.normalizerVersion() != SEARCH_NORMALIZER_VERSION) {
        dao.markAllSearchTextDirty()               // backup importado o normalizador nuevo
        state.setNormalizerVersion(SEARCH_NORMALIZER_VERSION)
    }
    while (true) {
        val batch = dao.dirtySongsForSearch(SEARCH_BATCH) // 1 consulta con artistas
        if (batch.isEmpty()) break
        val updates = batch.map { SearchTextUpdate(it.id, it.computeSearchText()) }
        dao.applySearchText(updates)               // 1 transacción por lote
    }
    dao.markSearchReadyIfClean()                  // transacción: count(dirty)=0 -> ready=1
}
```

- Lote recomendado: 200–500. Cada lote es una transacción: o se aplica entero o se
  repite.
- Si el proceso muere, las filas siguen `dirty = 1` y se reanuda desde ahí.
- `ready` solo se pone a 1 dentro de una transacción que comprueba que no quedan dirty.
- La consulta de lote trae los artistas con `GROUP_CONCAT` una vez por lote, no por fila.

## 4. Actualización centralizada

Con los triggers, no hace falta envolver cada `upsert`: cualquier escritura marca dirty.
El indexador es el único que escribe `searchText` y `searchTextDirty = 0`. Esto evita el
riesgo de olvidar una ruta.

Rutas cubiertas: inserción, actualización y upsert de canción; helper `upsert` con
metadatos personalizados; cambios de `song_artist_map`; renombrado/borrado de artistas;
sync remoto; historial; podcasts; edición de metadatos.

Gap conocido: una escritura directa por SQL crudo que no dispare los triggers (por
ejemplo reemplazar el archivo de BD en una restauración). Se cubre con la comprobación de
versión y marcando todo dirty al importar.

## 5. Backup, importación y versión del normalizador

- Al restaurar un backup se reemplaza la BD: `search_index_state.normalizerVersion` viene
  del backup.
- Al arrancar, si no coincide con `SEARCH_NORMALIZER_VERSION` (constante Kotlin que se
  incrementa cuando cambia `normalizeForSearch`), se marca todo dirty y `ready = 0`.
- También se marca dirty si el backup es de otra plataforma aunque la versión coincida,
  como precaución documentada (coste: un backfill una vez).
- Mientras `ready = 0`, la búsqueda usa la consulta actual (fallback).

## 6. Fallback de consulta

```kotlin
val ready = state.isSearchReady() // 1 consulta barata, o Flow observado
if (ready) {
    runCatching { dao.librarySongSearchRowsPersistent(normalized) }
        .getOrElse { dao.librarySongSearchRows().filter { it.matchesNormalizedQuery(normalized) } }
} else {
    dao.librarySongSearchRows().filter { it.matchesNormalizedQuery(normalized) }
}
```

## 7. Validación ejecutada

`python3 experimental/searchtext/sqlite/room_migration_test.py` sobre SQLite real
(esquema v70 simulado + migración + triggers):

```text
17/17 checks passed
Migration 71 SQL: OK
```

Comprueba: filas existentes dirty, `ready = 0` inicial, versión, limpieza por el
indexador, invalidación por título, no invalidación por duración, renombrado de artista
(solo sus canciones), alta/baja de mapa de artistas, inserción, backfill interrumpido y
reanudado, y recuperación por cambio de versión.

## 8. Pendiente (requiere entorno con Android SDK/JDK 25 y CI)

- Añadir `SongEntity.searchText`/`searchTextDirty`, `SearchIndexStateEntity`, índices y la
  migración 71 a `MusicDatabase`.
- Registrar el indexador en el arranque y el estado en los flows.
- Test de migración Room (esquema exportado + `AndroidDatabaseMigrationTest`).
- Compilar Room (KSP) y la app.
- Medir en ART.

No se modificó `shared/` ni el esquema de producción.
