# Auditoría de estado Compose

Fecha: 2026-12-13
Commit: `97a8acc61`
Archivos: `MobileApp.kt`, `MobileLibrary.kt`, `ListenTogetherScreen.kt`.
Estado: auditoría estática. **No se cambió ningún `collectAsState`**: sin trazas de
recomposición no hay justificación medida para hacerlo.

---

## 1. Inventario

### MobileApp.kt

| Línea | Estado observado |
| --- | --- |
| 452 | `homeViewModel.uiState` |
| 454 | `searchViewModel.uiState` |
| 461 | `playbackController.presentationState` (con `initial = state.value.copy(...)`) |
| 462–463 | `listenTogetherManager.role`, `isInRoom` |
| 500 | `GlobalYouTube.innerTube.sessionFlow` |
| 619 | `PlaybackNetworkStateStore.state` |
| 620 | `database.dao().cachedAudio()` |
| 892 | `deviceConnect manager.state` |
| 1446 | `playbackController.state` |
| 1988 | `playbackController.presentationState` (otra sección) |
| 2023, 2048–2049 | avisos de sesión y scrobbling |
| 2180 | `playerViewModel.uiState` |

### MobileLibrary.kt

| Línea | Estado observado |
| --- | --- |
| 193 | `playbackController.listState` (`initial = state.value.listState()`) |
| 194–196 | `viewModel.uiState`, `contentMatchedSongs`, `contentSearchHasMore` |
| 204 | `HiddenLibraryItems.version` |
| 431, 434, 477 | filtro de descargas y mapas derivados |
| 523 | `playbackController.listState` (otra sección, mismo `initial`) |
| 524 | `BlockedContent.version` |
| 657–658 | `SongMetadataState.revision`, `likedSongRecency` |
| 790 | `SongMetadataState.revision` (otra sección) |

### ListenTogetherScreen.kt

| Línea | Estado observado |
| --- | --- |
| 314–324 | 11 flujos del manager en la raíz de la pantalla |
| 508–516 | 9 flujos del manager en otra sección (incluye `role`, `isInRoom`, `username`, `serverUrl` ya observados arriba) |
| 633–634, 787, 862 | servidores, URL, bloqueados, logs |
| 1548–1550, 1661, 2532 | estado de sala y usuario |

## 2. Hallazgos

### 2.1 Suscripciones redundantes

- **ListenTogetherScreen**: `role`, `isInRoom`, `username` y `serverUrl` se observan en
  la raíz (`:314-324`) y otra vez en `:508-516`. Si ambas secciones están compuestas a la
  vez, la raíz se recompone por cambios que solo usa la hija. Candidato a recolectar en
  la hija o a pasar los valores ya leídos.
- **Playback**: `playbackController` se observa en `MobileApp:461`, `:1446`, `:1988` y
  `:2180` (este último vía `playerViewModel.uiState`); en `MobileLibrary:193` y `:523`.
  Son fuentes solapadas. Hay que comprobar si comparten ámbito de composición antes de
  tocarlas; si no, no son redundantes.

### 2.2 Estados globales observados por demasiados componentes

- `SongMetadataState.revision` (`MobileLibrary:657,790`, `MobileDetailScreens:633`,
  `AlbumContent:176`, `StoredPlaylistContent:211`, `MiniPlayer:289`, etc.).
- `HiddenLibraryItems.version`, `BlockedContent.version`, `likedSongRecency`.
- Cada emisión de estas revisiones invalida todos los consumidores de la sección. Es
  correcto funcionalmente, pero el consumidor debería leerlas lo más cerca posible de su
  uso y derivar solo el booleano/lista que necesita.

### 2.3 Asignaciones durante recomposición (hecho estático)

Las expresiones `initial = ...` se evalúan en cada recomposición aunque
`collectAsState` solo las use la primera vez:

- `MobileLibrary.kt:193` y `:523`: `playbackController.state.value.listState()` construye
  una colección nueva por recomposición.
- `MobileApp.kt:461`: `playbackController.state.value.copy(positionMs = 0L, ...)` asigna
  un objeto nuevo por recomposición.

Es una asignación demostrable por lectura del código, no una medición de jank. Se
puede eliminar con `remember { ... }` alrededor del valor inicial. El beneficio real
depende de cuántas veces se recomponga cada sección; hay que medirlo.

### 2.4 Coste de crear colecciones

- `viewModel.uiState` es un objeto grande: cualquier campo cambia el estado completo y
  recompone toda la pantalla que lo lee.
- `manager.servers`, listas de solicitudes y logs son referencias a colecciones: no se
  copian por recomposición, pero sí invalidan a todos sus consumidores.

### 2.5 Estados que convendría derivar con selectores

Candidatos (a validar con trazas):

- `isListenTogetherGuest = inRoom && role == GUEST` → `derivedStateOf` o un `select`.
- `blocked = remember(blockedVersion) { BlockedContent.snapshot() }` ya está memoizado;
  revisar si `snapshot()` es caro y si la versión cambia con frecuencia.
- `homeState`/`searchState` en la raíz de `MobileApp`: leer solo los campos usados por
  cada subárbol.

## 3. Por qué no se aplicó nada

- La regla de esta fase es justificar cada cambio con trazas o benchmarks. En Termux no
  hay Perfetto ni acceso al proceso de la app (`reports/android_tooling_capabilities.md`).
- Reducir el número de `collectAsState` sin medir puede empeorar el rendimiento (más
  recomposiciones locales o estados duplicados).

## 4. Plan de medición propuesto

1. Compose tracing + Perfetto sobre `MobileLibrary` con scroll y búsqueda.
2. Contar recomposiciones por sección antes/después de mover una suscripción.
3. Macrobenchmark `FrameTimingMetric` con 10 repeticiones.
4. Solo entonces aplicar y comparar; revertir si no mejora.

## 5. Riesgos

- Cambiar de dónde se observa un estado puede alterar el orden de composición o el ciclo
  de vida de la suscripción (p. ej., dejar de recolectar cuando la subpantalla no está
  compuesta, lo que puede ser deseable o no).
- `collectAsState` con `initial` perezoso cambia el valor inicial si el flujo aún no
  emitió; hay que conservar el mismo valor.
- Compatibilidad multiplataforma: estos archivos son comunes a Android, iOS y Desktop.
