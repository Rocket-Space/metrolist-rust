# Integración de LikesIncremental con Room y Flow

Fecha: 2026-12-13
Rama: `experiment/searchtext` (sin commit ni push)
Estado: **modelo concurrente validado en JVM; cableado real en `LibraryViewModel`
preparado como plan, no aplicado.** No se activó ninguna bandera.

---

## 1. Punto de partida

```kotlin
// LibraryViewModel.kt:408-411
launch {
    SongLikeState.likedSongsFlow.collect {
        requestLocalReload(setOf(LocalLibraryCollection.SONGS))
    }
}
```

`requestLocalReload` (`:209`) invalida la búsqueda preparada y envía a un canal
conflado (`:200`). La recarga (`:939-1026`) ejecuta 4–5 consultas y mapea toda la
biblioteca.

## 2. Implementación experimental

Archivo: `experimental/searchtext/src/LikesIncremental.kt`.

- Estado protegido por `SynchronizedObject` (en producción, `kotlinx.atomicfu.locks`,
  ya usado en el proyecto).
- `onLikes(likes, generation)`:
  - rechaza generaciones ≤ la aplicada;
  - primera vez o tras invalidación: recarga completa;
  - si hay caché: reconsulta playlists (la LIKED cambió) y solo los ids de favoritos
    nuevos; reutiliza biblioteca, descargas y filas ya cacheadas;
  - ante excepción del DAO: invalida y ejecuta la recarga completa.
- `invalidate()` en cambios de metadatos, descargas, altas y bajas.
- Resultado comparado con la recarga de referencia, **incluido el orden** (`List`).

## 3. Verificación ejecutada

Salida real (`experimental/searchtext/run.sh likes`):

```text
equivalence OK: 500 randomized operations, applied=443 fallbacks=0
queries: full-reload path=1772, incremental path=1396
forced DAO failure -> fallback OK
concurrency OK: 6 threads x 200 emissions, appliedGeneration=1200
```

| Requisito | Resultado |
| --- | --- |
| Equivalencia exacta de listas y orden | OK en 500 operaciones aleatorias |
| Fallback ante fallo de consulta | OK, resultado idéntico |
| Emisiones obsoletas | Descartadas; generación monotónica |
| Concurrencia real | 6 hilos × 200 emisiones; estado final coherente con la generación 1200 |
| Cambios simultáneos de favoritos y metadatos | El test invalida ante metadatos; OK |
| Inserciones y eliminaciones | Invalidadas y comparadas; OK |
| Invalidación de caché | Probada en cada operación no-liked |

El test concurrente arranca 6 hilos a la vez con un `CountDownLatch`; un hilo invalida
periódicamente. Al final se comprueba que la generación aplicada es la máxima y que el
conjunto de likes cacheado corresponde a esa generación.

## 4. Consultas

| Escenario | Consultas |
| --- | ---: |
| Recarga completa | 4 |
| Incremental tras la primera | 2 |
| Primera o tras invalidación | 4 |
| Fallback | 4 |

## 5. Tiempo

Del reparto SQL medido en el dispositivo (10k canciones):

| Ruta | SQL p50 |
| --- | ---: |
| Completa | 50,69 ms |
| Incremental (playlists + 1 id nuevo) | ≈ 9,2 ms |
| Solo likes | ≈ 4,3 ms |

No incluye el mapeo de 10k filas a `SongItem`, que también se ahorra.

## 6. Plan de cableado real (no aplicado)

1. `Settings.shared.incrementalLikesEnabled = false` (bandera independiente de la de
   `searchText`).
2. Nuevo `LibraryLikesReloader` con el estado del experimento y acceso al DAO real.
3. En `LibraryViewModel:408`:
   ```kotlin
   SongLikeState.likedSongsFlow.collect { likes ->
       if (!Settings.shared.incrementalLikesEnabled) {
           requestLocalReload(setOf(LocalLibraryCollection.SONGS))
       } else if (!libraryLikesReloader.onLikes(likes)) {
           requestLocalReload(setOf(LocalLibraryCollection.SONGS))
       }
   }
   ```
4. Invalidar `libraryLikesReloader` en todos los flujos que ya llaman a
   `requestLocalReload` con otras colecciones, y en cambios de metadatos/descargas.
5. Generación monotónica; mutex/atomicfu para serializar.
6. Fallback ante excepción o discrepancia.

## 7. Riesgos

| Riesgo | Mitigación |
| --- | --- |
| Caché obsoleta por invalidación olvidada | Invalidar de forma centralizada + fallback |
| Orden distinto de la playlist LIKED | Se reconsulta la playlist; no se asume el orden |
| Emisiones concurrentes | Generación + bloqueo |
| Metadatos simultáneos | Invalidación y recarga completa |
| Multimplataforma | Lógica común; probar Android/Desktop/iOS |

## 8. Pendiente

- Aplicar el cableado en `LibraryViewModel` y compilar (requiere SDK/JDK 25 y CI).
- Medir en ART con Perfetto/Macrobenchmark.
- Test instrumentado con Room real.
