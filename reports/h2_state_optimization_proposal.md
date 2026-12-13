# Propuesta de optimización del estado de canciones (H2)

Fecha: 2026-12-12
Repositorio: `~/metrolist-rust` (fork de `MetrolistGroup/Metrolist`)
Commit base: `3d17d663d` (`main`)
Estado: **propuesta, sin implementar**. No se modificó código de producción, no se hicieron commits ni push.

Este documento parte de `reports/performance_audit.md`, `reports/performance_baseline.md` y
`reports/performance_results.md`. La optimización previa de `HiddenHomeItems` y `HomeViewModel`
se conserva y queda fuera de este alcance.

## Resumen ejecutivo

El problema es real y está en el código, pero conviene corregir una premisa: **no reaccionan las 500
filas de una lista de 500 canciones**, porque `LazyColumn` solo compone las filas visibles más una
pequeña ventana de prefetch (normalmente 12–20 filas). Lo que sí escala con el tamaño de la lista es
el trabajo de lista completa: copias de `SongItem`, mapas de metadatos, consultas, filtros y
reconstrucciones disparadas por el `revision` global.

La recomendación es en dos fases, midiendo entre ambas:

1. **H2.1 — granularidad de suscripción en Compose.** Convertir las lecturas por fila en
   `derivedStateOf(structuralEqualityPolicy())`, de modo que una emisión global solo invalide la
   fila cuyo valor booleano o metadato cambió. No cambia la API pública, no duplica información y no
   requiere dependencias.
2. **H2.2 — granularidad de producción de estado.** Evitar copias innecesarias de toda la lista de
   favoritos, reducir el trabajo de lista completa en `LibraryViewModel`, y estrechar/incrementar la
   reconstrucción de `SongMetadataState` para no recorrer toda la biblioteca por cada cambio.

No se declara ninguna mejora medida: en este entorno no hay JDK 25, Android SDK/NDK, `adb` ni
dispositivo. Todo beneficio de este documento es **esperado**; lo verificado es la estructura del
código y el mecanismo de Compose que se propone usar.

---

## 1. Arquitectura actual

### 1.1 Estado de favoritos

`SongLikeState` es un `object` global (`shared/.../state/SongLikeState.kt:57`). Mantiene dos
representaciones de la misma membresía:

- `_likedSongsFlow: MutableStateFlow<List<SongItem>>` (`:66`), la lista completa de canciones.
- `_likedSongIds: MutableStateFlow<Set<String>>` (`:121-122`), derivada de la lista en cada
  actualización.
- `mutableRemotePreview: MutableStateFlow<Map<String, SongItem>?>` (`:91-92`), un overlay parcial
  mientras se refresca desde YouTube.
- `likedSongIdsForDisplay` (`:124-125`) combina ids + preview para menús y reproductor.
- `likedSongsDisplay` (`:126-127`) combina la lista + preview para pantallas.

La actualización típica de un favorito es `toggleLike` (`:768-788`):

1. Copia la lista completa con `toMutableList()`.
2. Busca el índice de la canción.
3. Inserta o elimina.
4. Llama a `updateLikedSongs` (`:491-499`).
5. Persiste con `saveLikedSongs()` (`:432-451`).
6. Encola el voto remoto.

`updateLikedSongs` hace, para **todas** las canciones:

```kotlin
val librarySongs = songs.map { it.copy(originalQueueItemId = null) }
updateLikedSongRecency(librarySongs)
_likedSongsFlow.value = librarySongs
_likedSongIds.value = ids
```

La copia de `originalQueueItemId` se aplica incluso cuando ya es `null`, así que cada toggle crea
una instancia nueva de cada canción favorita. Después, `saveLikedSongs` captura la lista y el
`snapshotWriter` serializa la lista completa a JSON en `Dispatchers.Default` (`:454-476`).

### 1.2 Cómo se resuelve el favorito en la UI

Solo hay una implementación de `isLikedAsState`:

```kotlin
// shared/.../ui/components/SongState.kt:12-16
@Composable
fun SongLikeState.isLikedAsState(songId: String): Boolean {
    val ids = likedSongIds.collectAsState().value
    val preview = remotePreview.collectAsState().value
    return songId.isNotBlank() && (songId in ids || preview?.containsKey(songId) == true)
}
```

y una de `isDislikedAsState` (`:19`). Cada llamada crea **dos colectores independientes**
(`likedSongIds` y `remotePreview`) y dos `State` por fila. No hay `derivedStateOf`, no hay selección
por identificador y no hay un estado resuelto una sola vez por pantalla.

Consumidores directos:

| Consumidor | Archivo:línea | Alcance de la lectura |
| --- | --- | --- |
| `SongStatusBadges` | `shared/.../ui/components/Badges.kt:149-155` | Insignia de cada fila de canción |
| `SongMetadataRow` | `androidApp/.../ui/components/HomeScreenItems.kt:146-151` | Fila de Home/Playlist |
| Mini player colapsado | `shared/.../ui/mobile/MobileApp.kt:2219` | Todo el contenido colapsado del reproductor |
| Menú de canción | `shared/.../ui/mobile/MobileItemMenu.kt:163-164` | Solo mientras el menú está abierto |
| `isInLibraryAsState` | `shared/.../ui/components/Badges.kt:155` | Insignia de biblioteca |

`SongStatusBadges` se usa desde `ItemStatusBadges` (`Badges.kt:56-65`) y este desde las filas de
`YTItemCards` (`:370`, `:703`, `:873`), `SpeedDialGrid` (`:485`) y `HomeScreenItems` (`:118`).
`isInLibraryAsState` también se usa en `ArtistScreen.kt:1693` y `MediaMenuModel.kt:220`.

### 1.3 Estado de metadatos

`SongMetadataState` es otro `object` global (`shared/.../state/SongMetadataState.kt:35`). Mantiene un
único `MetadataSnapshot` (`:36-44`) con:

- `values: Map<String, SongDisplayMetadata>` — solo canciones con título/artista personalizado.
- `durations: Map<String, Long>` — todas las canciones con duración > 0.
- `libraryMemberships: Map<String, Boolean>` — todas las filas de `song`, con `true/false`.

Se alimenta de `songMetadataValues()` (`shared/.../db/daos/SongDao.kt:820-831`), una consulta que
**no tiene `WHERE`**: devuelve toda la tabla `song` con `LEFT JOIN` a artistas. Room invalida la
consulta ante cualquier escritura en `song`, `artist` o `song_artist_map`, no por columna.

En `bind` (`SongMetadataState.kt:73-144`), por cada emisión:

1. `rows.filter { customTitle != null || customArtist != null }` y `groupBy`.
2. `mapValues` construyendo `SongDisplayMetadata` y `ArtistTiny`.
3. `associate` de duraciones.
4. `associate` de membresías.
5. `reset` de todos los valores anteriores con `copy(customTitle = null, customArtist = null)`.
6. `reset + collected.values`.
7. Comparación profunda `snapshot.value != updated`.
8. Escritura del snapshot y `_revision.value++`.

Todo el mapeo corre en `Dispatchers.Default` (`:88`), bien; la comparación y la copia de mapas también.
`publish` (`:146-172`) permite una escritura individual inmediata, pero:

- copia el mapa completo `it.values + (song.id to published)` (`:169`);
- incrementa `revision` siempre (`:170`), aunque el valor sea idéntico;
- la escritura en base de datos que lo acompaña vuelve a disparar la consulta completa.

La UI lee metadatos así:

```kotlin
// :174-177
@Composable
fun displayed(song: SongItem): SongItem = apply(song, snapshot.collectAsState().value)

fun apply(song: SongItem): SongItem = apply(song, synchronized(snapshotLock) { snapshot.value })
```

Cada fila que llama a `displayed` se suscribe al snapshot **completo**. `displayed` se usa en:

- `YTItemCards.kt:266` (`SongListItem`), `:489` (`YTGridItem`), `:781` (`YTListItem`).
- `SongMenu.kt:222`.
- `SpeedDialGrid.kt:490`.
- `TrackComponents.kt:148` y `:385` (desktop).
- `SongMetadataEditorDialog.kt:21`.

`isInLibraryAsState` (`:194-195`) hace otra suscripción al mismo snapshot. El overlay
`LibraryBookmarkMutations.choice` (`shared/.../playlist/LibraryBookmarkMutations.kt:61-65`) se lee de
forma síncrona y **no es observable por Compose**: la recomposición de la insignia depende de que el
snapshot de metadatos emita.

### 1.4 `revision` como invalidación global

`SongMetadataState.revision` (`:67-68`) se consume en más de veinte lugares. Los relevantes para
listas:

- `PlaylistViewModel.kt:206-211`: `combine(..., SongMetadataState.revision)` y
  `prepareLoadedPlaylist` de la lista completa (`:162-195`).
- `AlbumContent.kt:176-180`: `remember(sortedSongs, effectiveQuery, songMetadataRevision)` para
  re-filtrar.
- `AutoPlaylistScreen.kt:371`: colecciona el revision en la pantalla.
- `MobileDetailScreens.kt:716` y `MobileLibrary.kt:791`: re-filtran canciones con el revision.
- `PlayerViewModel.kt:228-229`: vuelve a aplicar metadatos a la canción actual.
- `MiniPlayer.kt:289`, `MusicService.kt:1674`, `MediaSessionPlayer.kt:120/242`, etc.

Un cambio de metadato de **una** canción incrementa el revision y provoca trabajo de lista completa
en esos consumidores, aunque solo una fila haya cambiado.

### 1.5 Favoritos: trabajo de lista completa

Además de las insignias, cada emisión de favoritos recorre listas completas:

- `LibraryContent.kt:300` colecciona `likedSongsFlow`; `:317-322` reconstruye la lista de favoritos
  con `likedSongs.map { storedSongs[it.id] ?: it }`.
- `AutoPlaylistScreen.kt:358-364` hace `songs = BlockedContent.filterSongs(likes)` en un
  `LaunchedEffect` (contexto Main).
- `MobileLibrary.kt:566-569` asigna `loadedSongs = it` (lista completa).
- `LibraryViewModel.kt:408-411` pide recargar toda la colección `SONGS` con cada emisión;
  `loadLocal` (`:739-809`) y la carga de canciones (`:939-972`) vuelven a consultar descargas,
  playlists, favoritos y canciones recientes.
- `PlayerViewModel.kt:359-373` observa `likedSongIdsForDisplay` para la canción actual (barato).
- `MusicPlayer.kt:541` (iOS) hace lo mismo para el lockscreen.

`LibraryViewModel` además mantiene `localReloads` con debounce de 100 ms
(`:200-215`, `:373`), así que un toggle de favorito puede terminar en una recarga completa poco
después.

### 1.6 Estructuras: inmutables por convención, no profundamente inmutables

- `SongItem` es un `data class` con `val` (`model/Models.kt:22-61`), pero contiene
  `List<ArtistTiny>`, que Compose infiere como inestable. No hay `@Immutable`.
- `SongDisplayMetadata` y `MetadataSnapshot` son `data class` con `val`.
- Los mapas y listas son interfaces de solo lectura de Kotlin (`Map`, `List`), no colecciones
  persistentes ni profundamente inmutables.
- `LibraryBookmarkMutations.choices` es un `mutableMapOf` protegido por lock, fuera del sistema de
  snapshots de Compose.
- `_likedSongsFlow` y `_likedSongIds` son `StateFlow` con valores inmutables por convención.

Esto importa porque la estabilidad de `SongItem` decide si Compose puede saltar una fila. Con
`List<ArtistTiny>` en su interior, `SongItem` no es estable por inferencia. Copiar todas las
canciones en cada toggle cambia la identidad de cada parámetro y anula cualquier comparación por
identidad; si el compilador no usa strong skipping, los parámetros inestables ya impiden saltar la
fila. En ambos casos, la copia total es contraproducente.

---

## 2. Problemas demostrados

Los problemas siguientes están **demostrados por lectura de código**. No se midieron en dispositivo.
La columna “Estado” distingue lo estructural de lo que requiere medición.

| ID | Problema | Evidencia | Estado |
| --- | --- | --- | --- |
| P1 | Dos colectores y dos `State` por fila para el favorito | `SongState.kt:12-16` | Demostrado |
| P2 | Toda emisión del set invalida todas las insignias compuestas, aunque su booleano no cambie | `collectAsState().value` sin `derivedStateOf` | Demostrado |
| P3 | Toda emisión del snapshot de metadatos invalida todas las filas que usan `displayed` | `SongMetadataState.kt:174-175` | Demostrado |
| P4 | Toda emisión de `likedSongsFlow` recorre la lista completa en Library/AutoPlaylist/MobileLibrary | `LibraryContent.kt:300-322`; `AutoPlaylistScreen.kt:358-364`; `MobileLibrary.kt:566-569` | Demostrado |
| P5 | `updateLikedSongs` copia cada canción favorita en cada toggle | `SongLikeState.kt:495` | Demostrado |
| P6 | `LibraryViewModel` recarga toda la colección `SONGS` al cambiar un favorito | `LibraryViewModel.kt:408-411`, `:739-809` | Demostrado |
| P7 | El snapshot de metadatos recorre toda la tabla, reconstruye mapas y compara todo | `SongMetadataState.kt:88-133`; `SongDao.kt:820-831` | Demostrado; coste no medido |
| P8 | `publish` copia el mapa completo e incrementa `revision` siempre | `SongMetadataState.kt:169-170` | Demostrado |
| P9 | `revision` global dispara re-preparación/filtrado de listas completas | `PlaylistViewModel.kt:206-211`; `AlbumContent.kt:176-180` | Demostrado |
| P10 | `LibraryBookmarkMutations.choice` no es observable; la insignia depende del snapshot | `LibraryBookmarkMutations.kt:61-65`; `Badges.kt:155` | Demostrado |
| P11 | Trabajo O(n) en Main en el toggle y en algunos filtros de composición | `SongLikeState.kt:768-788`; `LibraryContent.kt:317-322`; `AutoPlaylistScreen.kt:358-364` | Demostrado por ubicación; impacto no medido |

### P1/P2. Cuántas filas reaccionan realmente

Las filas no compuestas no tienen colectores. En una lista de 500 canciones con filas de 56 dp y una
ventana útil de ~800 dp, se componen aproximadamente 12–20 filas (visibles + prefetch). Cada fila de
canción con insignias mantiene:

- 1 colector de `likedSongIds`;
- 1 colector de `remotePreview`;
- 1 colector del snapshot de metadatos por `displayed`;
- 1 colector del snapshot por `isInLibrary`.

Es decir, del orden de **3–4 suscripciones por fila compuesta**, no 500. Al cambiar un favorito,
todas las filas compuestas reciben la nueva emisión y todas sus insignias se recomponen, aunque el
booleano de la fila no haya cambiado. Al cambiar un metadato, todas las filas compuestas que usan
`displayed` se recomponen completas, aunque el metadato sea de otra canción.

Estimación geométrica, no medida:

| Tamaño de lista | Filas compuestas aprox. | Insignias que pueden recomponerse por un like | Coste de lista completa |
| --- | --- | --- | --- |
| 20 canciones | 12–20 | Todas las compuestas | Bajo |
| 100 canciones | 12–20 | Todas las compuestas | Medio |
| 500 canciones | 12–20 | Todas las compuestas | Alto en copias, consultas y filtros |

La diferencia entre 100 y 500 no está en las filas compuestas, sino en P4–P7.

### P3/P7. Metadatos: una escritura, toda la biblioteca

Cada escritura en `song` que Room detecta (guardar/quitar de biblioteca, editar título/artista,
descargar, actualizar tiempos de reproducción) vuelve a ejecutar `songMetadataValues()` y reconstruye
`values`, `durations` y `libraryMemberships` para toda la tabla. En una biblioteca con miles de
canciones, eso son varios recorridos y asignaciones por escritura, aunque solo una canción haya
cambiado. Además, `snapshot.value != updated` compara mapas y listas completos, y `reset` copia
todos los metadatos personalizados existentes.

El coste de actualizar **una** canción por la vía de base de datos es, por tanto, O(N) en consulta,
mapeo, comparación y copia; por la vía de `publish` es O(M) en copia del mapa de metadatos
personalizados, más la emisión posterior de la base de datos. No es O(1) en ningún caso.

### P4/P6. Favoritos: una acción, recarga de biblioteca

Un toggle de favorito no escribe en la tabla `song`, pero sí:

1. copia todas las canciones favoritas (P5);
2. reconstruye el set completo de ids;
3. actualiza la lista de recencia;
4. serializa la lista completa a JSON;
5. emite `likedSongsFlow`;
6. hace que `LibraryViewModel` recargue toda la colección `SONGS`;
7. hace que `LibraryContent`, `AutoPlaylistScreen` y `MobileLibrary` reconstruyan listas completas.

Para el usuario, el cambio visual es una insignia y, si está en la lista de favoritos, una fila. El
trabajo real es de biblioteca completa.

### P8/P9. `revision`: una sola escritura, muchas pantallas

`publish` incrementa `revision` siempre. `PlaylistViewModel` combina ese revision con la lista y
vuelve a preparar la presentación completa; `AlbumContent` y las pantallas móviles lo usan como clave
de `remember` para re-filtrar; `AutoPlaylistScreen` lo colecciona en la pantalla. El resultado es que
editar el título de una canción puede recomponer y reprocesar listas completas que no muestran esa
canción.

### P10. La membresía de biblioteca no tiene señal propia

`SongLibraryState.setInLibrary` (`SongLibraryState.kt:40-95`) escribe en la base de datos y luego
llama a `LibraryBookmarkMutations.record`. `record` no notifica a Compose. La insignia se actualiza
porque la escritura en `song` provoca una emisión del snapshot de metadatos. Si en H2.2 se estrecha
esa observación sin añadir una señal de membresía, la insignia puede quedar obsoleta. Es un riesgo
que debe resolverse antes de reducir emisiones.

### P11. Recomposición no es redibujado

- **Recomposición**: Compose vuelve a ejecutar funciones composables, compara parámetros, puede
  asignar objetos y actualizar el árbol. Es el coste de P1–P3.
- **Redibujado**: se vuelven a grabar comandos de dibujo y se rasteriza. Ocurre si cambió algo que
  afecta al dibujo (texto, color, tamaño, posición).
- Un `collectAsState` de un `Set` que no cambia el booleano de la fila causa **recomposición sin
  redibujado**. Se desperdicia CPU y batería, pero no necesariamente se ve un frame lento.
- `derivedStateOf` elimina esa recomposición; no cambia el dibujo. Si el texto cambia de verdad,
  seguirá habiendo redibujado, que es el comportamiento correcto.
- `SongItem` copiado sin cambios puede provocar recomposición y comparaciones, pero no redibujo si
  los campos visuales son iguales.

Por eso la validación debe medir recomposiciones y frames por separado.

---

## 3. Alternativas estudiadas

### 3.1 Favoritos

| Alternativa | Cómo funcionaría | Filas no afectadas | Coste por emisión | Duplica datos | Veredicto |
| --- | --- | --- | --- | --- | --- |
| A. `collectAsState` actual | Cada fila colecciona el set y el preview | Se recomponen todas las compuestas | 2 colectores + 2 `State` por fila | No | Base a sustituir |
| B. `derivedStateOf` por fila | Cada fila deriva su booleano del set compartido | Solo se invalida si el booleano cambia | 2 colectores por fila + cálculo barato | No | **Recomendada H2.1** |
| C. Flow por canción | `likedSongIds.map { id in it }.distinctUntilChanged()` por fila | Solo la fila afectada | N collectors, N `map`/`distinct`, más asignaciones | No | Viable, pero más coste que B |
| D. Estado por canción cacheado | `MutableState<Boolean>` o `StateFlow<Boolean>` por id | Solo la fila afectada | Actualización O(1), pero caché y ciclo de vida | Sí, un estado por canción | Rechazada como solución global |
| E. Estado resuelto en ViewModel | El VM entrega `SongRowUiState` con `isLiked` | Depende de la estabilidad de la fila | Una suscripción por pantalla, pero actualización de lista O(n) | Sí, copia/duplica el modelo | No como primer paso; útil solo en pantallas concretas |
| F. Colección observable granular | `SnapshotStateMap<String, Boolean>` o `StateFlow<Map>` | En Compose la lectura se registra sobre el mapa completo | Escritura de mapa; sin granularidad por clave | No | Rechazada: no ofrece la granularidad que aparenta |

**Por qué B y no C/D/F.** B conserva la API actual, no crea estados por canción, no retiene ids y
solo añade un cálculo barato por fila. C multiplica los operadores de flow por fila. D necesita
crear, cachear y limpiar un estado por canción, justo lo que se quiere evitar. F no tiene lectura
por clave en `SnapshotStateMap`: cualquier escritura invalida todos los lectores del mapa. E puede
ser útil para el mini player, que ya recibe `isLiked` como parámetro, pero no para todas las listas.

**Efecto Compose de B.** `derivedStateOf(structuralEqualityPolicy())` solo invalida el scope que lee
el valor si el resultado cambia según `equals`. Un `Boolean` es estable. La fila no afectada sigue
recibiendo la emisión del flow y re-evaluando el `derived`, pero no se recompone ni se redibuja. Es
el mismo patrón que ya usa `rememberItemPlayback` (`ui/components/ItemPlayback.kt:14-44`).

### 3.2 Metadatos

| Alternativa | Cómo funcionaría | Filas no afectadas | Coste de producción | Duplica datos | Veredicto |
| --- | --- | --- | --- | --- | --- |
| A. Snapshot global + `collectAsState` | Estado actual | Se recomponen todas | O(N) por emisión | No | Base a sustituir |
| B. `derivedStateOf` por fila sobre snapshot compartido | Cada fila deriva su `SongItem` aplicado | Solo cambia la fila cuyo resultado difiere | Igual producción, menos UI | No | **Recomendada H2.1** |
| C. Flow por id | `snapshot.map { it.values[id] }` por fila | Solo la fila afectada | N collectors y N `map` | No | Viable, más asignaciones |
| D. Resolver metadatos en el VM | El VM entrega canciones ya resueltas | Depende de la estabilidad | Reconstrucción de lista O(n) | Sí | No como primer paso |
| E. `SnapshotStateMap` | Mapa observable de metadatos | Lectura sobre el mapa completo | Escritura de mapa | No | Rechazada por granularidad |
| F. Consultas divididas + fusión incremental | Tres proyecciones estrechas y actualización por id | Igual que B | Menos filas por consulta; sin recorrer toda la tabla | No | **Recomendada H2.2** |

**Por qué B + F.** B resuelve la UI sin tocar la fuente de datos. F reduce el trabajo de producción:
la consulta de metadatos personalizados puede llevar `WHERE customTitle IS NOT NULL OR customArtist
IS NOT NULL`; las membresías pueden ser un `Set<String>` de ids guardados (`WHERE inLibrary IS NOT
NULL`) en vez de un mapa de todos los ids; las duraciones pueden mantenerse aparte o resolverse
lazy. La combinación no elimina por completo el coste O(N) que impone Room al invalidar por tabla,
pero lo reduce a los subconjuntos que realmente importan y evita que la UI recorra toda la
biblioteca.

### 3.3 Efectos sobre Compose que hay que vigilar

- **Recomposición de lista completa:** `PlaylistViewModel` y `AlbumContent` reaccionan al revision
  global. Con H2.1 la fila no se recompone, pero la lista puede re-prepararse. Hay que condicionar
  ese trabajo a que la presentación use metadatos (búsqueda u orden por título/artista).
- **Filas no relacionadas:** resuelto por `derivedStateOf` con igualdad estructural. Sin ello,
  cualquier emisión del snapshot invalida `SongListItem` completo porque `displayed` se lee en su
  scope.
- **Referencias inestables:** `SongItem` contiene `List<ArtistTiny>` y las filas reciben lambdas
  inline. La copia total de `SongItem` cambia la identidad; las lambdas pueden cambiar al
  recomponerse el padre. Los informes del compilador de Compose deben confirmar la skippability
  antes de atribuir todo el problema a una sola causa.
- **Copias de colecciones:** `updateLikedSongs` copia todas las canciones; `LibraryContent` y
  `AutoPlaylistScreen` reconstruyen listas completas; `reset` copia los metadatos personalizados.
- **Trabajo adicional en Main:** el toggle corre en el hilo del click; `updateLikedSongs` hace
  varias pasadas O(n) allí. `AutoPlaylistScreen` filtra en `LaunchedEffect` (Main).
  `AlbumContent` re-filtra en composición cuando cambia el revision y hay búsqueda activa.
- **Retención innecesaria:** cada fila retiene sus `State` y `derivedState`; se liberan al salir de
  composición. El snapshot retiene duraciones y membresías de toda la biblioteca en memoria; F lo
  reduce.

---

## 4. Arquitectura recomendada

### 4.1 Principios

1. No duplicar canciones ni ids en estados nuevos: el booleano derivado y el `SongItem` aplicado se
   calculan bajo demanda.
2. Una emisión global no debe recomponer filas cuyo valor visible no cambió.
3. El estado de favoritos debe seguir siendo inmediato: la actualización optimista actual se
   conserva.
4. La membresía de biblioteca y el preview remoto deben seguir resolviéndose igual.
5. El trabajo de lista completa se reduce por separado, midiendo cada paso.
6. Nada de Rust ni dependencias nuevas: Compose y Kotlin estándar ya ofrecen lo necesario.

### 4.2 H2.1 — granularidad de suscripción (bajo riesgo)

**Favoritos.** Mantener la API y cambiar solo el cuerpo:

```kotlin
@Composable
fun SongLikeState.isLikedAsState(songId: String): Boolean {
    val ids = likedSongIds.collectAsState()
    val preview = remotePreview.collectAsState()
    return remember(songId, ids, preview) {
        derivedStateOf(structuralEqualityPolicy()) {
            songId.isNotBlank() &&
                (songId in ids.value || preview.value?.containsKey(songId) == true)
        }
    }.value
}
```

`isDislikedAsState` recibe el mismo tratamiento. No cambia ningún call site. Si más adelante se
quiere reducir el número de colectores, se puede añadir un `CompositionLocal` con un único
`State<Set<String>>` por pantalla, pero **solo si la medición demuestra que los colectores por fila
son un coste relevante**; no es necesario para el beneficio principal.

**Metadatos.** Cambiar `displayed` e `isInLibraryAsState` por derivados con igualdad estructural:

```kotlin
@Composable
fun displayed(song: SongItem): SongItem {
    val snapshot = snapshot.collectAsState()
    return remember(song, snapshot) {
        derivedStateOf(structuralEqualityPolicy()) { apply(song, snapshot.value) }
    }.value
}

@Composable
fun isInLibraryAsState(song: SongItem): Boolean {
    val snapshot = snapshot.collectAsState()
    return remember(song, snapshot) {
        derivedStateOf(structuralEqualityPolicy()) { isInLibrary(song, snapshot.value) }
    }.value
}
```

La clave de `remember` incluye `song`, no solo `song.id`, porque la misma canción puede llegar con
campos actualizados. `apply` devuelve el mismo `SongItem` cuando no hay cambio visible; si hay
metadatos personalizados, `withCustomMetadata` ya compara campos y evita la copia cuando son iguales
(`SongMetadataState.kt:230-251`).

**Resultado esperado de H2.1.** Un like recompone solo la insignia de la fila afectada; un cambio de
metadatos recompone solo la fila cuyo `SongItem` aplicado difiere. Las filas no afectadas siguen
recibiendo la emisión pero no se recomponen. No se reduce todavía el coste de producción de P4–P9.

**Limitación conocida.** En la lista de Favoritos, `updateLikedSongs` sigue copiando todas las
canciones y reconstruyendo la lista, así que las filas visibles pueden recibir instancias nuevas y
recomponerse aunque su contenido sea igual. Eso se corrige en H2.2. La insignia de biblioteca
depende del snapshot; si H2.2 estrecha las emisiones, hace falta una señal observable de membresía
(P10).

### 4.3 H2.2 — granularidad de producción (riesgo medio)

Se implementa solo si H2.1 se mide y no basta, y se hace por pasos independientes.

**a) Favoritos: no copiar canciones sin cambios.**

```kotlin
val librarySongs =
    if (songs.all { it.originalQueueItemId == null }) songs
    else songs.map { if (it.originalQueueItemId == null) it else it.copy(originalQueueItemId = null) }
```

Esto conserva la identidad de las canciones no modificadas. El `SongItem` añadido ya se copia en
`toggleLike`/`addLikes`; el resto ya está normalizado. Efecto: menos asignaciones y mejor
skippability de las filas que permanecen.

**b) Recencia y set de ids.** `updateLikedSongRecency` recorre la lista completa en cada toggle. Se
puede pasar un delta (`added`, `removedIds`) desde `toggleLike`/`addLikes`/`removeLikes` y actualizar
la recencia de forma incremental. El set de ids sigue siendo una copia O(n) porque Kotlin estándar no
tiene sets persistentes; se mide antes de aceptar cualquier solución más compleja, y no se introduce
`kotlinx-collections-immutable` (dependencia nueva prohibida).

**c) Persistencia.** `saveLikedSongs` ya conflaciona y serializa fuera del hilo principal
(`SongLikeSnapshotWriter`, `:1072-1097`). No se cambia el formato. Se mide si `enqueueSnapshot` en
Main y la serialización completa siguen siendo aceptables en 500–5.000 favoritos.

**d) `LibraryViewModel`: dejar de recargar toda la biblioteca por un like.** El collector de
`:408-411` pide `loadLocal(SONGS)`. Opciones, en orden de menor a mayor cambio:

1. Mantener la recarga, pero solo cuando la pantalla de biblioteca está activa y la colección de
   favoritos forma parte de lo mostrado.
2. Separar la parte de favoritos de `loadLocal` y actualizarla con `getSongsByIds` para los ids
   añadidos/quitados, sin volver a consultar descargas ni canciones recientes.
3. Consumir `likedSongIds` (Set) en la pantalla de Favoritos y dejar de usar la recarga de `SONGS`
   como mecanismo de refresco de esa lista.

La opción 2 es la que menos comportamiento cambia, pero requiere verificar el conteo de la playlist
de Favoritos y las filas que provienen de `songsFromSavedPlaylists(LIKED_PLAYLIST_ID)`.

**e) Pantallas con listas completas.** Una vez que las instancias de `SongItem` se conservan,
`LibraryContent` y `AutoPlaylistScreen` pueden seguir filtrando O(n) sin recomponer las filas no
afectadas. Para 500 elementos el filtro es barato; para listas muy grandes, mover el filtro a
`Dispatchers.Default` con `produceState`/`snapshotFlow`, sin bloquear Main. No se cambia el
comportamiento de búsqueda ni de orden.

**f) Metadatos: proyecciones estrechas y fusión incremental.**

- `SongDao`: añadir una consulta de metadatos personalizados con
  `WHERE song.customTitle IS NOT NULL OR song.customArtist IS NOT NULL`.
- `SongDao`: añadir una consulta de ids guardados con `WHERE song.inLibrary IS NOT NULL`; guardar un
  `Set<String>` en vez de `Map<String, Boolean>` con todos los ids.
- Duraciones: medir cuántas filas necesitan realmente el fallback; si son pocas, resolverlo de forma
  perezosa o mantener una consulta separada. No se elimina la duración de la UI.
- `SongMetadataState`: actualizar solo los campos que cambiaron. Conservar la semántica de `reset`
  para las canciones que pierden título/artista personalizado (si desaparecen de la consulta, hay
  que limpiar su entrada y dejar el canonical, no descartar la fila).
- `publish`: mantener la escritura individual; opcionalmente conflacionar la emisión posterior de la
  base de datos para no repetir el mismo trabajo.
- `revision`: dejar de usarlo como invalidación universal. Mantenerlo solo donde la presentación
  dependa de título/artista (búsqueda u orden); en `PlaylistViewModel`, `AlbumContent` y pantallas
  móviles, condicionar el re-cálculo a que la consulta u orden use metadatos.
- `apply(song)` no composable: añadir una variante que reciba un snapshot leído una vez y aplique a
  toda la lista, en lugar de adquirir el lock por canción en `matchesSongQuery`/filtros.

**g) Estabilidad de `SongItem` (opcional, separada).** Si los informes del compilador confirman que
`SongItem` es inestable y la medición muestra que impide skippability, se puede evaluar `@Immutable`
en `SongItem` tras auditar que nadie muta sus listas. Es un cambio de contrato del modelo y debe ir
en un paso propio, no mezclado con H2.1.

### 4.4 Flujo final recomendado

```text
toggleLike (Main, optimista)
  ├─ actualiza ids (Set) y lista sin copiar canciones ya normalizadas
  ├─ emite likedSongIds / likedSongsFlow
  └─ persiste en background (snapshotWriter)

Fila de canción
  ├─ isLikedAsState: derivedStateOf(set/preview)  → solo cambia la fila afectada
  ├─ displayed(song): derivedStateOf(snapshot)     → solo cambia la fila con metadato distinto
  └─ isInLibraryAsState: derivedStateOf(snapshot)  → solo cambia la fila afectada

SongMetadataState.bind (Default)
  ├─ consulta estrecha de metadatos personalizados
  ├─ set de ids guardados + duraciones necesarias
  └─ actualización incremental, sin copiar toda la biblioteca

Pantallas que ordenan/buscan por metadatos
  └─ re-calculan solo si la consulta u orden depende de título/artista
```

### 4.5 Orden de implementación y puertas de medición

1. **Paso 0:** medir el estado actual con el dispositivo objetivo y las listas de 20/100/500.
2. **Paso 1 (H2.1):** `derivedStateOf` en `SongState.kt` y `SongMetadataState.kt`. Medir de nuevo.
3. **Paso 2 (H2.2a):** dejar de copiar canciones sin cambios y ajustar recencia. Medir.
4. **Paso 3 (H2.2d/e):** acotar la recarga de `LibraryViewModel` y el trabajo de listas. Medir.
5. **Paso 4 (H2.2f):** dividir/estrechar consultas y condicionar `revision`. Medir.

Cada paso se conserva solo si mejora o iguala los frames y reduce recomposiciones/trabajo, sin
cambiar el comportamiento. Si un paso no muestra beneficio medible o introduce regresiones, se
revierte y se documenta.

---

## 5. Archivos que sería necesario modificar

| Fase | Archivo | Cambio propuesto |
| --- | --- | --- |
| H2.1 | `shared/src/commonMain/kotlin/com/metrolist/shared/ui/components/SongState.kt` | `derivedStateOf` para like/dislike; conservar API y preview |
| H2.1 | `shared/src/commonMain/kotlin/com/metrolist/shared/state/SongMetadataState.kt` | `displayed` e `isInLibraryAsState` con `derivedStateOf`; opcional señal de membresía |
| H2.1 | `shared/src/commonMain/kotlin/com/metrolist/shared/ui/components/Badges.kt` / `YTItemCards.kt` | Sin cambios de firma; se benefician automáticamente |
| H2.1 | `androidApp/.../ui/components/HomeScreenItems.kt`, `MobileApp.kt`, `MobileItemMenu.kt` | Sin cambios de firma; se benefician automáticamente |
| H2.2a | `shared/.../state/SongLikeState.kt` | Evitar `copy` de canciones ya normalizadas; recencia incremental; no cambiar formato |
| H2.2d | `shared/.../viewmodels/LibraryViewModel.kt` | Acotar la recarga de `SONGS` o actualizar solo los ids de favoritos |
| H2.2e | `shared/.../ui/screens/LibraryContent.kt`, `AutoPlaylistScreen.kt`, `MobileLibrary.kt` | Evitar reconstrucciones completas en Main cuando sea posible |
| H2.2f | `shared/.../db/daos/SongDao.kt` | Consultas estrechas de metadatos personalizados y membresías |
| H2.2f | `shared/.../state/SongMetadataState.kt` | Fusión incremental, `Set` de membresías, `revision` selectivo |
| H2.2f | `androidApp/.../viewmodels/PlaylistViewModel.kt`, `AlbumContent.kt`, `MobileDetailScreens.kt`, `MobileLibrary.kt` | Condicionar el re-cálculo por revision a que la presentación use metadatos |
| H2.2g | `shared/.../model/Models.kt` | Opcional: `@Immutable` en `SongItem` tras auditar inmutabilidad |

No se prevé tocar `opusDecoder`, Rust, audio, reproducción en segundo plano, Gradle ni dependencias.

---

## 6. Riesgos de regresión

1. **Insignia de biblioteca obsoleta.** Si se deja de observar toda la tabla `song` y
   `LibraryBookmarkMutations.record` sigue sin ser observable, la insignia puede no actualizarse.
   *Mitigación:* mantener una señal observable de membresía (revision dedicado o flujo de ids
   guardados) antes de estrechar la consulta.
2. **Pérdida del canonical al quitar un título personalizado.** El `reset` actual conserva los
   valores canónicos de canciones que dejan de estar personalizadas. Una consulta con `WHERE`
   personalizado perdería esa fila. *Mitigación:* limpiar solo las entradas cuyo id desaparece y
   conservar el canonical, con una prueba manual de editar y borrar un título.
3. **Favoritos y preview remoto.** Si H2.1 leyera solo `likedSongIds`, se perderían los likes
   parciales del preview. *Mitigación:* mantener la combinación con `remotePreview`, como en la
   implementación propuesta.
4. **Orden/recencia de Favoritos.** No actualizar la recencia o cambiar el orden puede alterar la
   lista. *Mitigación:* actualización incremental con pruebas de agregar, quitar y reordenar.
5. **`originalQueueItemId`.** Dejar de copiar todas las canciones no debe dejar ids de cola en la
   lista de Favoritos. *Mitigación:* normalizar solo el elemento añadido y verificar el caso de
   dar like desde la cola.
6. **Lista de Favoritos y playlist guardada.** `LibraryViewModel` usa
   `songsFromSavedPlaylists(LIKED_PLAYLIST_ID)`; una actualización incremental puede desincronizar el
   conteo o las filas. *Mitigación:* verificar la playlist de Favoritos y el filtro LIKED, y no
   cambiar la fuente de verdad sin medir.
7. **Búsqueda/orden con metadatos.** Quitar el revision de un `remember` puede dejar resultados
   obsoletos tras editar un título. *Mitigación:* conservar el revision solo donde la consulta u
   orden use título/artista.
8. **Estabilidad y `@Immutable`.** Anotar `SongItem` como inmutable cuando alguna lista se muta en
   otro lugar rompería la promesa y podría producir UI obsoleta. *Mitigación:* auditar mutaciones y
   tratar `@Immutable` como paso separado.
9. **Multiplataforma.** Los cambios son en `commonMain`; deben compilar en Android, desktop e iOS.
   No usar APIs de Android en el estado compartido. *Mitigación:* compilar los tres targets en CI.
10. **Sobrecarga de `derivedStateOf`.** Si el cálculo por fila es más caro que la recomposición
    evitada, el cambio puede empeorar. *Mitigación:* medir con Layout Inspector y comparar antes de
    conservarlo.
11. **Copias O(n) restantes.** El set de ids sigue siendo O(n) por toggle; si 5.000 favoritos
    producen jank en Main, H2.1 no lo resuelve. *Mitigación:* medir y, si hace falta, construir el
    set fuera de Main con actualización optimista; no añadir dependencias sin autorización.
12. **Pruebas prohibidas.** AGENTS.md no permite tests de UI/VM. *Mitigación:* validación manual y
    con herramientas de profiling; no añadir suites nuevas.

---

## 7. Estrategia de pruebas

### 7.1 Matriz de escenarios

| Escenario | Lista | Acción | Qué se mide |
| --- | --- | --- | --- |
| S1 | 20 canciones | Like en la primera fila visible | Recomposiciones de insignias y fila |
| S2 | 100 canciones | Like en una fila del medio | Igual, más trabajo de lista |
| S3 | 500 canciones | Like en la primera y en la última visible | Igual, más copias/recarga de biblioteca |
| S4 | 500 canciones | Editar título/artista de una canción | Recomposiciones de `SongListItem`/`YTListItem` y re-preparación |
| S5 | 500 canciones | Guardar/quitar de biblioteca | Insignia de biblioteca y emisión de metadatos |
| S6 | 500 canciones | Navegar Home → Playlist → Album → Library → atrás durante una actualización | Recomposiciones por navegación y estado retenido |
| S7 | 500 canciones | Scroll durante un refresh remoto de likes o una edición de metadatos | Frames, jank, colectores creados/destruidos |
| S8 | 20/100/500 | Repetir like 20 veces seguidas | Asignaciones, GC, tiempo en Main |

Las listas se crean como playlists locales de prueba; no se añade código de producción para
generarlas.

### 7.2 Métricas

- **Recomposiciones:** Layout Inspector de Android Studio con “Show recomposition counts” en build
  `debug`. Objetivos: `SongListItem`, `YTListItem`, `YTGridItem`, `SongStatusBadges`,
  `ItemStatusBadges`, `MiniPlayer`, `PlaylistContent`, `LibraryContent`, `AutoPlaylistScreen`.
- **Recomposición vs redibujado:** Layout Inspector para composición; `dumpsys gfxinfo`/Perfetto
  para frames y dibujo. No se usa el conteo de recomposiciones como sustituto de FPS.
- **Frames:** `adb shell dumpsys gfxinfo com.metrolist.music reset` antes del escenario y
  `adb shell dumpsys gfxinfo com.metrolist.music framestats` después.
- **Trazas:** Perfetto con `Choreographer#doFrame`, `Recomposer`, measure/layout/draw y slices de
  `SongMetadataState`/`LibraryViewModel` si se añaden temporales en debug.
- **CPU/Main:** Android Studio CPU Profiler o `adb shell top -H -p <pid>`; Perfetto para el hilo
  principal.
- **Memoria/GC:** `adb shell dumpsys meminfo com.metrolist.music` y logs `art` de GC; comparar 20
  toggles antes/después.
- **Base de datos:** medir con logs temporales en debug el tiempo de `songMetadataValues()` y de
  `loadLocal(SONGS)`, o con Perfetto si se instrumenta temporalmente.
- **Repeticiones:** 5 por escenario, descartar la primera (warm-up), reportar mediana y p95. Mismo
  dispositivo, misma build, brillo y tasa de refresco fijos; modo avión salvo S7.

### 7.3 Instrumentación temporal, sin producción

- **Preferida:** Layout Inspector, sin tocar código.
- **Contadores temporales:** un `RecompositionCounter` en `androidApp/src/debug` con
  `SideEffect { counts.increment(tag) }`, usado solo durante la medición y eliminado antes de
  cualquier commit. No se incluye en `release`.
- **Informes del compilador:** configurar temporalmente `reportsDestination` en el bloque
  `composeCompiler` y leer `*-composables.txt`/`*-classes.txt` para confirmar skippability y
  estabilidad; revertir la configuración.
- **Trazas temporales:** `Trace.beginSection` en debug alrededor de `updateLikedSongs` y del mapeo de
  metadatos; no se conservan.
- **Prohibido:** añadir tests de UI/VM o instrumentación permanente en producción.

### 7.4 Comandos de referencia

```bash
# Build de medición (debug para Layout Inspector)
./gradlew :androidApp:assembleDebug

# Build profileable para rendimiento (sin overhead de debug)
./gradlew :androidApp:assembleBenchmark

# Checks existentes
./gradlew :androidApp:lintDebug :androidApp:testDebugUnitTest :shared:testAndroidHostTest :androidApp:ktlintCheck

# Frames
adb shell dumpsys gfxinfo com.metrolist.music reset
# ... ejecutar escenario ...
adb shell dumpsys gfxinfo com.metrolist.music framestats > framestats.txt

# Memoria
adb shell dumpsys meminfo com.metrolist.music
```

`applicationId` es `com.metrolist.music` (`androidApp/build.gradle.kts:267`); el build `benchmark`
usa el sufijo `.benchmark`.

### 7.5 Criterios de aceptación

- Paridad funcional: like/dislike inmediatos, preview remoto, insignia de biblioteca, título/artista
  personalizado, búsqueda, orden, recencia, mini player, cola y reproducción en segundo plano.
- Para un like o una edición de metadatos de una canción: **0 recomposiciones de filas no
  afectadas** (excluyendo la fila cambiada y el mini player si está visible).
- Sin empeoramiento de frames/jank ni de memoria en los escenarios S1–S8.
- Si H2.1 no reduce recomposiciones o añade coste, se descarta y no se pasa a H2.2.
- Si H2.2 cambia el comportamiento de la playlist de Favoritos o de la biblioteca, se revierte el
  paso concreto.

### 7.6 Límites del entorno actual

No se ejecutó nada de lo anterior: este entorno no tiene JDK 25, Android SDK/NDK, `adb`, dispositivo
ni emulador. La validación de este documento es estática (lectura de código). El baseline de
`reports/performance_baseline.md` corresponde a un HONOR NLA-LX3 (MT6769V/CB, Android 15), no a un
Helio G81; la medición real debe hacerse en el dispositivo objetivo.

---

## 8. Beneficios esperados

Todo lo de esta tabla es **esperado por el mecanismo de Compose y por el código**, no medido. No se
declara ninguna mejora porcentual.

| Escenario | Hoy (por código) | Con H2.1 | Con H2.2 | Estado |
| --- | --- | --- | --- | --- |
| Like en playlist normal | Se recomponen todas las insignias visibles | Solo la insignia de la fila afectada | Igual | Esperado |
| Like en la lista de Favoritos | Todas las filas visibles reciben copias nuevas | La insignia cambia; las filas pueden seguir recomponiéndose por la lista | Las canciones no cambiadas conservan identidad; filas no afectadas se saltan | Esperado |
| Editar título/artista | Se recomponen todas las filas con `displayed`; el revision re-prepara listas | Solo la fila editada se recompone | El re-preparado se limita a búsqueda/orden que usan metadatos | Esperado |
| Like desde Library | Recarga completa de `SONGS` | Sin cambio en la recarga | Recarga acotada o incremental | Esperado |
| Scroll con actualizaciones | Cada emisión invalida todas las filas compuestas | Solo la fila afectada | Menos asignaciones y menos trabajo de lista | Esperado |
| Asignaciones por like | Una copia de cada canción favorita | Igual | Una copia solo del elemento añadido | Esperado |
| Audio/reproducción | Sin cambios | Sin cambios | Sin cambios | Garantizado por alcance |

No se afirma que H2.1 por sí solo elimine la recarga de `LibraryViewModel`, la copia total de
favoritos ni el recorrido de metadatos. Esos son H2.2.

---

## 9. Dependencias de compilación y validación

- **Dependencias nuevas:** ninguna. Se usa `androidx.compose.runtime.derivedStateOf`,
  `structuralEqualityPolicy`, `collectAsState` y `StateFlow`, ya presentes.
- **Rust:** no se toca. La solución es Kotlin/Compose.
- **Gradle/dependencias:** no se actualiza nada. H2.1 no requiere cambios de build. H2.2 toca
  Kotlin y, como máximo, consultas Room existentes.
- **Compilación:** `:androidApp:assembleDebug`, `:androidApp:assembleBenchmark` y
  `:androidApp:assembleRelease`; `:shared` debe compilar para Android, desktop e iOS.
- **Checks:** `lintDebug`, tests unitarios existentes, `testAndroidHostTest` y `ktlintCheck`.
- **CI:** el workflow `android-optimized.yml` ya ejecuta verificación y build; no necesita cambios
  para esta propuesta.
- **Medición:** Android Studio Layout Inspector, `adb`/`dumpsys`, Perfetto y, si hace falta,
  contadores temporales en `src/debug`. No se añaden módulos de benchmark ni tests de UI.
- **Validación pendiente:** dispositivo Helio G81 real. Sin él, cualquier cifra sería inventada.

---

## 10. Decisión solicitada

La recomendación es aprobar **H2.1** primero, como cambio pequeño y reversible en
`SongState.kt` y `SongMetadataState.kt`, medirlo en el dispositivo objetivo y decidir con datos si
H2.2 es necesario. No se implementó nada todavía: este documento es la propuesta y el código de
producción sigue intacto.

Orden propuesto para la autorización:

1. Aprobar H2.1 (derivados por fila, sin cambios de API).
2. Medir S1–S8 y comparar con el estado actual.
3. Autorizar H2.2a (copias de favoritos) solo si la medición muestra que las filas de Favoritos
   siguen recomponiéndose o que el toggle tiene jank.
4. Autorizar H2.2d/f (LibraryViewModel y metadatos) por separado, con su propia medición y revisión
   de regresiones.

Sin autorización no se modifica código de producción, no se hacen commits y no se hace push.
