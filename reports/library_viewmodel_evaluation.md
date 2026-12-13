# Evaluación de LibraryViewModel: recarga de SONGS por favoritos

Fecha: 2026-12-13
Commit: `97a8acc61` (sin cambios de producción)
Estado: análisis y experimento diseñado, **no aplicado**.

---

## 1. Estado actual

`LibraryViewModel` observa los favoritos y recarga toda la colección de canciones:

```kotlin
// LibraryViewModel.kt:408-411
launch {
    SongLikeState.likedSongsFlow.collect {
        requestLocalReload(setOf(LocalLibraryCollection.SONGS))
    }
}
```

`requestLocalReload` (`:209-215`) incrementa `songsInvalidationGeneration`, invalida
los ids de búsqueda preparados y envía a un `Channel(Channel.CONFLATED)` (`:200`). La
recarga ejecuta el bloque de `LocalLibraryCollection.SONGS` (`:939-1026`), que hace:

| Consulta | P50 medido (10k canciones) |
| --- | ---: |
| canciones descargadas (`getSongsByIds` o `downloadedSongsByCreateDateAsc`) | 7,85 ms |
| `songsFromSavedPlaylists` (LIKED, DOWNLOADED, WEEKLY, MONTHLY) | 9,07 ms |
| `getSongsByIds(likes)` | 4,26 ms |
| `songsByCreateDateAsc` (toda la biblioteca) | 29,51 ms |
| **Total SQL** | **50,69 ms** |

Después hay que mapear hasta 10 000 filas `Song` a `SongItem` (objetos, artistas,
listas), filtrar, deduplicar y reconstruir el estado. Ese mapeo no se midió aquí, pero
es O(n) y probablemente mayor que el SQL.

Medición: SQLite aislado con el mismo esquema simplificado (10k canciones, 500
favoritos, 1k descargas, 2 artistas por canción). No es la app: falta ART y Room Android.

## 2. Por qué se recarga todo

Los favoritos afectan a tres cosas a la vez:

1. El contenido de la playlist LIKED (`songsFromSavedPlaylists`).
2. La lista fusionada `localCollectionSongs` (`playlistSongs + likes`).
3. La lista completa de canciones que se muestra en la biblioteca.

El código actual no distingue esas tres fuentes: cualquier cambio de favoritos
invalida la colección entera porque es la vía simple y correcta.

## 3. ¿Emisiones duplicadas?

- `likedSongsFlow` es un `StateFlow<Set<String>>`: solo emite cuando el conjunto cambia
  (conflación por valor), así que no hay duplicados por igualdad.
- El `Channel.CONFLATED` evita acumular recargas si llegan varios cambios seguidos: como
  máximo queda una pendiente.
- Aun así, **cada like en reposo dispara una recarga completa**. Una ráfaga de likes
  produce una recarga final con el último estado, que es correcta pero costosa.

## 4. ¿Se puede actualizar solo el estado de favoritos?

Sí, con una condición: la lista LIKED y `localCollectionSongs` dependen solo del
conjunto de favoritos y de filas ya cacheadas. El resto de listas (descargas,
biblioteca completa, álbumes) no cambia por un like.

Diseño experimental (no aplicado):

```kotlin
// Pseudocódigo dentro de loadLocalItems / un nuevo handler de likes
private var cachedPlaylistSongs: List<SongItem> = emptyList()
private var cachedLibrarySongs: List<SongItem> = emptyList()

suspend fun onLikedSongsChanged(likes: Set<SongItem>): Boolean {
    val newIds = likes.map(SongItem::id).toSet() - cachedLikedIds
    if (newIds.isEmpty() && cachedLikedIds == likes.map(SongItem::id).toSet()) return true
    // Solo consulta las filas nuevas.
    val stored = dao.getSongsByIds(newIds.toList()).associateBy { it.id }
    cachedLikedIds = likes.map(SongItem::id).toSet()
    localCollectionSongs = (cachedPlaylistSongs + likes.map { stored[it.id]?.toLibrarySongItem() ?: it })
        .filterNot { it.isPodcast }.distinctBy(SongItem::id).withDownloadDates()
    return true
}
```

Si alguna canción favorita no está en la caché o cambió en la BD, se cae a la recarga
completa (comportamiento actual).

## 5. Alternativas para conservar el comportamiento exacto

| Alternativa | Consultas por like | Riesgo | Comentario |
| --- | ---: | --- | --- |
| A. Actual | ~5 | 0 | Base |
| B. Solo likes desde caché | 1 (solo ids nuevos) | Medio | Requiere cachear listas base e invalidar en descargas/borrados |
| C. Flujo separado para la playlist LIKED | 1–2 | Medio | La UI de la playlist observaría su propio flujo |
| D. No recargar y dejar que la UI observe `SongLikeState` | 0 | Alto | Cambia qué datos ve la lista; hay que revisar filtros y orden |

## 6. Benchmark comparativo preparado

- SQL: la tabla de la sección 1 (medido).
- Estimación del coste total: SQL 50,7 ms + mapeo de 10k filas (pendiente) frente a
  ~4,5 ms de la consulta de likes.
- En dispositivo: Macrobenchmark con Perfetto mientras se alternan likes, midiendo
  frames perdidos y tiempo de la sección de recarga. Ver
  `reports/android_tooling_capabilities.md`.

## 7. Riesgos

- Caché inconsistente si se borra una canción favorita o cambia su fila de BD.
- La playlist LIKED puede quedar desincronizada si se actualiza por dos vías.
- Orden por fecha de like (`likedSongRecency`) y `likedDate` de la BD.
- Cambios en descargas o en la biblioteca mientras se usa la caché.
- Compatibilidad multiplataforma: la lógica es común; cualquier cambio debe probarse en
  Android, Desktop e iOS.

## 8. Recomendación

Implementar B detrás de una bandera y medir con Perfetto antes de sustituir A. Sin
medición en la app, no hay evidencia de que el ahorro de ~46 ms de SQL y del mapeo
compense el riesgo de caché. Prioridad: media-alta.
