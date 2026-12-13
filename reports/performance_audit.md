# Auditoría de rendimiento — Metrolist

Fecha: 2026-12-12
Repositorio: `~/metrolist-rust` (fork de `MetrolistGroup/Metrolist`)
Commit base auditado: `e6d3deda9` (rama `main`)
Método: revisión estática del código, sin compilar ni ejecutar la app (ver
`performance_baseline.md` para los bloqueos del entorno).

---

## 1. Resumen ejecutivo

El código ya incorpora optimizaciones deliberadas en los caminos calientes de
reproducción, imágenes, listas y base de datos. **No se encontraron problemas
críticos** que expliquen pérdidas graves de frames o batería en el código
revisado. Los hallazgos reales son de severidad media o baja y se concentran en:

1. Reprocesamiento O(n) del árbol completo de Home en cada emisión de estado,
   con `SharingStarted.Eagerly`.
2. Suscripciones globales por fila en listas de canciones (`SongLikeState`,
   `SongMetadataState`), que recomponen todas las filas visibles al cambiar un
   "me gusta" o metadatos.
3. Reconstrucción de mapas de toda la biblioteca en `SongMetadataState` por cada
   emisión de la tabla `song`.
4. Micro-asignaciones en `contentKey` de `AnimatedContent` y claves de lista que
   incluyen el índice.

Ninguna de estas mejoras se ha medido en dispositivo: se documentan como
**esperadas / no verificadas** salvo la eliminación de trabajo redundante, que es
demostrable por lectura del código.

---

## 2. Áreas ya optimizadas (verificadas, no reportar como problema)

Estas están implementadas y no deben tocarse sin medición previa:

| Área | Evidencia | Qué hace bien |
| --- | --- | --- |
| Sondeo de posición adaptativo | `androidApp/.../playback/PlaybackPollingPolicy.kt:103-129` | 100 ms cerca del crossfade, 250 ms en primer plano, 5 s en segundo plano, 1 s si hay comprobación urgente. |
| Progreso sin recomposición | `shared/.../ui/components/sliders/PlaybackDisplayState.kt:13-22`, `ui/player/PlayerContentActivity.kt:32-38`, `ui/player/PlayerProgressSlider.kt:76-135` | Interpolación en UI y recolección solo cuando el reproductor está activo/visible. |
| Posición fuera del estado raíz | `shared/.../ui/mobile/MobileApp.kt:459-461` | El estado que consume la raíz pone `positionMs = 0` y evita recomponer toda la app por tick. |
| Imágenes dimensionadas | `shared/.../ui/components/images/AsyncImage.kt:44-59` | `rememberConstraintsSizeResolver` + `Scale.FILL/FIT`: decodifica al tamaño de pantalla, no al original. |
| Placeholder de carga finito | `shared/.../ui/components/images/ImageLoadingPlaceholder.kt:35-39` | La animación se repite 3 veces y termina; no deja animaciones infinitas por imagen. |
| Watchdog de Canvas | `shared/.../api/artwork/CanvasPlaybackWatchdog.kt:16-33` | Sondea a 1 Hz solo mientras se esperan frames y se detiene al pausar. |
| Búsqueda con debounce | `shared/.../viewmodels/SearchViewModel.kt:105-114` | Sugerencias con retardo de 300 ms y cancelación de la petición anterior. |
| Listas principales con clave | `LibraryContent.kt:604-665`, `HomeContent.kt:526-530`, `HistoryContent.kt:375`, `PodcastContent.kt:315`, `QueueScreen.kt:682` | `key` estable en las listas grandes. |
| Índices de base de datos | `shared/.../db/entities/SongEntity.kt:14-20` (`inLibrary`, `albumId`), `PlaylistSongMap.kt` (`playlistId, position`), `Event.kt` (`songId, timestamp, remoteOrder, id`) | Las consultas frecuentes tienen índice. |
| Backup periódico respetuoso | `androidApp/.../backup/AutomaticBackupWorker.kt:70-93` | Solo se programa si el usuario lo activa y usa `ExistingPeriodicWorkPolicy.UPDATE`. |
| Estado de lista de reproducción estable | `shared/.../ui/playback/PlaybackClock.kt:10-25` | `PlaybackListState` + `distinctUntilChanged` evita recomponer por posición. |

También se verificó que las listas principales (Home, Library, Queue, Playlist)
están dentro de un único `LazyColumn`/`LazyVerticalGrid` virtualizado, sin
`verticalScroll` anidado que las materialice por completo.

---

## 3. Hallazgos

Severidad: **Crítica** = rompe frames o batería de forma evidente; **Alta** =
jank perceptible en gama baja; **Media** = trabajo/allocations evitables;
**Baja** = micro-optimización o mantenibilidad.

| # | Severidad | Área | Archivo(s) |
| --- | --- | --- | --- |
| H1 | Media | Home reprocesa todo el feed por emisión | `HomeViewModel.kt:267-280`, `:2641`, `:2770`; `HiddenHomeItems.kt:87-98` |
| H2 | Media | Suscripción global por fila | `SongState.kt:9-24`; `YTItemCards.kt:266`; `Badges.kt:155`; `SongMetadataState.kt:175,195` |
| H3 | Media | Mapas de toda la biblioteca por emisión | `SongMetadataState.kt:88-133,169-170` |
| H4 | Baja-media | `contentKey` asigna lista de ids por shelf | `HomeContent.kt:433-435` |
| H5 | Baja | Muchas suscripciones en Listen Together | `ListenTogetherScreen.kt:314-324,508-516,633-634,1548-1550` |
| H6 | Baja | Claves de lista con índice | `PlaylistContent.kt:563,766`; `BrowseContent.kt:363`; `HomeContent.kt:1182-1184`; `SearchContent.kt:740,771,1114`; `AlbumContent.kt:364,538` |
| H7 | Informativo | `crossfade(true)` por imagen | `AsyncImage.kt:56` |
| H8 | Informativo | `Eagerly` en Home/Player | `HomeViewModel.kt:280`; `PlayerViewModel.kt:363,375`; `PlayerConnection.kt:296,370,390` |

---

### H1. Home reprocesa el feed completo en cada emisión

**Qué hace hoy.** `HomeViewModel.uiState` combina tres fuentes
(`HomeViewModel.kt:267-280`):

```kotlin
combine(_uiState, bookmarkedAlbumIds, snapshotFlow { hiddenHomeItemsJson }) { ... }
    .stateIn(scope, SharingStarted.Eagerly, _uiState.value)
```

En cada emisión se ejecuta `withLibraryMusicAlbumsOnly(savedAlbumIds)`
(recorre todas las secciones, `:2641`) y `withoutHiddenHomeItems(homeFilter)`
(`:2770`), que filtra unas 15 listas (`trending`, `quickPicks`, `newReleases`,
`keepListening`, `sections`, `similarRecommendations`…). `HiddenHomeItems.kt:87`
usa `items.filterNot`, que **siempre asigna una lista nueva**, aunque no haya
nada oculto.

**Por qué desperdicia.** Por cada cambio de `_uiState` (carga, *load more*,
refresh, actualización de metadatos, cambio de chip) se hace un recorrido
O(items) y se asignan listas nuevas, incluso con Home fuera de pantalla porque
el flujo es `Eagerly`. En un feed grande esto genera basura para el GC y trabajo
de copia en el hilo que entrega el `combine`.

**Cambio aplicado (bajo riesgo).** Se añadió `HomeContentFilter.isEmpty` y un
fast-path:
- `withoutHiddenHomeItems` devuelve `this` sin copiar nada cuando el filtro está
  vacío (caso por defecto).
- `filterItems` devuelve la lista original cuando el filtro está vacío.
- `filterSections` devuelve la lista original cuando el filtro está vacío.

El valor resultante es idéntico; solo se evita el trabajo redundante. Ver
`performance_results.md`.

**Mejora pendiente (requiere decisión de producto).** `SharingStarted.Eagerly`
mantiene el `combine` activo sin consumidores. Cambiarlo a
`WhileSubscribed(5_000)` reduciría trabajo en segundo plano, pero puede alterar
la caché de Home; hay que confirmar que HomeCache no dependa de ello.

**Riesgo de regresión.** Bajo para el fast-path (mismo valor, sin cambio de
comportamiento). Medio para cambiar `Eagerly`.

**Cómo verificarlo.** Contar emisiones del `combine` y asignaciones con el
profiler de memoria; Macrobenchmark de scroll y primer frame de Home antes y
después. En dispositivo: `dumpsys gfxinfo` durante scroll de Home.

---

### H2. Suscripciones globales por fila en listas de canciones

**Qué hace hoy.** Cada fila de canción llama a funciones que leen flujos
globales con `collectAsState()`:

```kotlin
// SongState.kt:9-24
fun SongLikeState.isLikedAsState(songId: String): Boolean {
    val ids = likedSongIds.collectAsState().value
    val preview = remotePreview.collectAsState().value
    ...
}
fun SongLikeState.isDislikedAsState(songId: String) = ...
```

y `YTItemCards.kt:266` llama a `SongMetadataState.displayed(song)`, que hace
`snapshot.collectAsState()` sobre **toda** la instantánea de metadatos
(`SongMetadataState.kt:175`). `Badges.kt:155` hace lo mismo con
`isInLibraryAsState` (`:195`).

**Por qué desperdicia.** Cada fila visible crea su propio colector y `State`.
Cuando cambia un "me gusta" (se reemplaza el `Set<String>` completo) o cualquier
metadato, **todas** las filas visibles se recomponen y reevalúan pertenencia,
aunque solo una canción haya cambiado. En scroll con listas largas se suma
churn de objetos. No es crítico con 8-15 filas visibles, pero es el patrón más
costoso que queda en el camino de UI.

**Fix propuesto.** Leer `likedSongIds`, `dislikedSongIds` y la instantánea de
metadatos una vez en el contenedor de la lista y pasar a cada fila un
`isLiked`/`isInLibrary`/`SongItem` ya resuelto (idealmente un
`@Immutable SongRowState`). Mantener las funciones actuales para usos fuera de
listas.

**Riesgo de regresión.** Medio: toca muchos call sites y el estado de "me gusta"
es visible para el usuario; requiere revisión cuidadosa y build.

**Cómo verificarlo.** Layout Inspector / contador de recomposiciones al alternar
"me gusta" con la lista visible; comparar con la línea base.

---

### H3. `SongMetadataState` reconstruye mapas de toda la biblioteca

**Qué hace hoy.** Por cada emisión de `songMetadataValues()`
(`SongMetadataState.kt:88-133`):

- `rows.filter { ... }.groupBy { it.id }` sobre toda la tabla.
- `metadata.mapValues`, `rows.filter { duration > 0 }.associate`,
  `rows.associate { id to inLibrary }`: tres mapas O(n).
- `reset = snapshot.value.values.mapValues { ... }` copia **todos** los valores
  previos.
- `if (snapshot.value != updated)`: comparación de igualdad de data class sobre
  mapas completos, O(n).

Además, `publish()` (`:169-170`) reemplaza el mapa completo de valores y sube
`_revision` en cada edición.

**Por qué desperdicia.** Cualquier escritura en la tabla `song` (fin de canción
con `incrementTotalPlayTime`, cambio de `inLibrary`, título personalizado,
estado de descarga/caché, etc.) invalida la consulta y dispara la
reconstrucción completa en `Dispatchers.Default`. Para bibliotecas grandes son
asignaciones y comparaciones O(n) evitables; el GC y el consumo de CPU en
segundo plano se resienten.

**Fix propuesto.** Separar flujos por preocupación (metadatos personalizados,
duraciones, pertenencia a biblioteca), actualizar mapas de forma incremental y
evitar el `reset` completo usando un contador de revisión. Alternativamente,
limitar la consulta a las filas que la UI necesita, pero hoy se usan búsquedas
por id de toda la biblioteca.

**Riesgo de regresión.** Medio-alto: los metadatos personalizados y la
pertenencia a biblioteca son correctos y sensibles; exige tests de regresión
existentes de metadatos/backup.

**Cómo verificarlo.** Room invalidation tracker + profiler de allocations;
verificar que títulos/artistas personalizados siguen apareciendo tras reiniciar
y editar.

---

### H4. `contentKey` de `AnimatedContent` asigna una lista de ids por shelf

**Qué hace hoy.** `HomeContent.kt:433-435`:

```kotlin
AnimatedContent(
    targetState = shelf,
    contentKey = { current -> current.items.map(YTItem::id) },
```

**Por qué desperdicia.** Por cada recomposición de un shelf se asigna una lista
con todos sus ids y se comparan por igualdad. En shelves de canciones con
cientos de elementos, es O(n) por recomposición.

**Fix propuesto.** Usar una clave barata y estable (p. ej. `shelf.key`,
`items.size` y `firstOrNull()?.id`/`lastOrNull()?.id`) o la identidad de
`items` si ya es estable; confirmar que la animación siga disparándose al
cambiar el contenido real.

**Riesgo.** Bajo-medio (comportamiento de animación).

**Cómo verificarlo.** Profiler de allocations y revisión visual de la transición
de shelves.

---

### H5. Muchas suscripciones independientes en Listen Together

**Qué hace hoy.** `ListenTogetherScreen.kt:314-324` declara ~11
`collectAsState()` seguidos; `:508-516` otros 8; y hay más en `:633-634`,
`:862`, `:1548-1550`, `:1661`, `:2532`.

**Por qué desperdicia.** Cada flujo es una suscripción separada; un cambio en
cualquiera invalida el ámbito de la pantalla. Solo importa con la pantalla
abierta, por eso es baja.

**Fix propuesto.** Exponer un único `StateFlow<ListenTogetherUiState>` combinado
en el manager o combinar en la pantalla y leer una sola vez.

**Riesgo.** Bajo. **Verificación.** Contador de recomposiciones con la pantalla
abierta.

---

### H6. Claves de lista que incluyen el índice

**Qué hace hoy.** Patrones como `"suggestion_${song.id}_$index"`
(`PlaylistContent.kt:563,766`), `"section_${sectionIndex}_${item.id}_$index"`
(`BrowseContent.kt:363`), `"song_${shelfKey}_${id}_$index"`
(`HomeContent.kt:1182-1184`), `"${item.id}_$index"`
(`SearchContent.kt:740,771,1114`), `"${song.id}_$index"`
(`AlbumContent.kt:364,538`).

**Por qué desperdicia.** El índice protege contra duplicados reales, pero
invalida la clave al insertar/reordenar, perdiendo estado de item y continuidad
de `animateItem`. No es un problema de CPU grande, sino de reutilización.

**Fix propuesto.** Usar identidad de ocurrencia estable cuando exista
(`playlistSetVideoId`, `originalQueueItemId`, `libraryReorderKey`) y reservar el
índice solo para duplicados sin identidad.

**Riesgo.** Bajo. **Verificación.** Comportamiento visual al reordenar/insertar.

---

### H7. `crossfade(true)` en cada imagen (informativo)

`AsyncImage.kt:56` activa crossfade en todas las miniaturas. En scroll rápido se
solapan muchas transiciones. No se recomienda cambiarlo sin medir; si el
profiler muestra coste, una opción es desactivarlo solo en grids/listas.

---

### H8. `SharingStarted.Eagerly` (informativo, no cambiar a ciegas)

- `HomeViewModel.kt:280`: mantiene el `combine` de Home activo (ver H1).
- `PlayerViewModel.kt:363`: `likedIds` se usa para el estado global de "me gusta"
  del reproductor; probablemente necesario.
- `PlayerViewModel.kt:375`: `artworkVisible` controla trabajo de artwork.
- `PlayerConnection.kt:296,370,390`: cola y `canSkip*`; baratos y usados por
  controles.

Antes de cambiar cualquiera hay que confirmar sus consumidores y el ciclo de vida
del ViewModel; no es un hallazgo por sí mismo.

---

## 4. Rust y `opusDecoder`

`opusDecoder/` es un JNI de libopus/Media3 vendorizado; `buildOpusJni` compila
solo ABIs ARM y es cacheable (`AGENTS.md`). No se encontró en la revisión
evidencia de asignaciones por frame en el envoltorio Kotlin ni motivos para
reescribirlo. Tampoco se midió.

Recomendación: **no introducir Rust ni cambios en el decodificador** sin
Macrobenchmark y comprobación de calidad de audio. Un prototipo, si se hace, debe
quedar aislado y compararse contra el actual con el mismo dispositivo y la misma
pista. Cualquier cambio que reduzca calidad de audio queda descartado de
antemano.

---

## 5. Orden de trabajo recomendado

1. **H2** — mayor riesgo de jank perceptible en gama baja; requiere build y
   revisión amplia.
2. **H1 (resto)** — memoizar el filtrado y evaluar `WhileSubscribed`; el
   fast-path ya está aplicado.
3. **H3** — reducir allocations en segundo plano y GC.
4. **H4/H6** — micro-optimizaciones de composición.
5. **H5/H7** — solo si la medición lo justifica.

Cada paso debe hacerse por separado, con build, y compararse contra la línea
base. No se debe afirmar una mejora sin medirla.

---

## 6. Limitaciones de esta auditoría

- Sin JDK 25, Android SDK/NDK ni `adb`, no se compiló ni se ejecutó la app.
- Sin root ni `dumpsys`, no hubo perfilado en dispositivo.
- Los hallazgos son estáticos: describen trabajo evitable en el código, no
  milisegundos ni porcentajes medidos.
- La lista de hallazgos no es exhaustiva: se priorizaron los caminos calientes
  (Home, listas de canciones, reproducción, imágenes, base de datos).
