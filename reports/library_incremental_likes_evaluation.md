# Evaluación de favoritos incrementales en LibraryViewModel

Fecha: 2026-12-13
Rama local: `experiment/searchtext` (sin commit ni push)
Estado: modelo experimental ejecutado. **No se modificó `LibraryViewModel` de producción.**

---

## 1. Estado actual

```kotlin
// LibraryViewModel.kt:408-411
launch {
    SongLikeState.likedSongsFlow.collect {
        requestLocalReload(setOf(LocalLibraryCollection.SONGS))
    }
}
```

Cada cambio de favoritos recarga la colección SONGS completa:
`Channel.CONFLATED` (`:200`) evita acumular recargas, pero la recarga ejecuta 4–5 consultas
y mapea toda la biblioteca (`:939-1026`).

Coste SQL medido (SQLite, 10k canciones, 500 favoritos, 1k descargas):

| Consulta | p50 |
| --- | ---: |
| canciones descargadas | 7,85 ms |
| `songsFromSavedPlaylists` | 9,07 ms |
| `getSongsByIds(likes)` | 4,26 ms |
| `songsByCreateDateAsc` | 29,51 ms |
| **Total** | **50,69 ms** |

A ello se suma el mapeo de 10k filas a `SongItem` (no medido).

## 2. Diseño experimental

Modelo: `experimental/searchtext/src/LikesIncremental.kt`.

- **Referencia**: recalcula todo (playlists, filas de favoritos, biblioteca, descargas).
- **Incremental conservador**:
  - reutiliza la biblioteca y las descargas cacheadas;
  - vuelve a consultar las playlists (la playlist LIKED cambió);
  - consulta solo los ids de favoritos nuevos;
  - reutiliza las filas ya cacheadas de favoritos existentes;
  - reconstruye la misma fusión, filtro de podcasts y `distinct`.
- **Invalidación**: cambios de metadatos, descargas, inserciones y borrados invalidan la
  caché y fuerzan la recarga completa.
- **Generación**: una emisión con generación menor que la aplicada se descarta.
- **Fallback**: si el DAO falla, se ejecuta la recarga completa y se devuelve su resultado.

No se implementó la variante agresiva de 1 consulta (mantener en memoria la playlist
LIKED): exige demostrar que el orden de la playlist coincide siempre con el conjunto de
favoritos; sin esa garantía podría cambiar el orden visible.

## 3. Resultados de equivalencia

Salida real (`experimental/searchtext/run.sh likes`):

```text
equivalence OK: 500 randomized operations, applied=443 fallbacks=0
queries: full-reload path=1772, incremental path=1396
forced DAO failure -> fallback OK
```

- 500 operaciones aleatorias: likes, unlikes, cambios de metadatos, descargas, borrados.
- 443 recargas incrementales aplicadas y **0 discrepancias** contra la referencia.
- Emisiones obsoletas descartadas (comprobado en cada ráfaga del test).
- Fallo simulado del DAO → fallback con resultado idéntico.
- Los `fallbacks=0` del bucle normal son correctos: solo se fuerza el fallo en la prueba final.

### Conteo de consultas

| Escenario | Consultas |
| --- | ---: |
| Recarga completa (por emisión) | 4 |
| Incremental (por like, tras la primera) | 2 |
| Incremental (primera vez, sin caché) | 4 |
| Fallback | 4 |

Los totales del test (1772 vs 1396) incluyen muchas invalidaciones que fuerzan recarga
completa; la mejora por like en régimen normal es 4 → 2.

## 4. Comparación de tiempos

| Ruta | SQL p50 | Ahorro |
| --- | ---: | ---: |
| Completa | 50,69 ms | — |
| Incremental conservador | ≈ 9,2 ms (playlists 9,07 + 1 fila nueva ≈ 0,1) | ≈ 41,5 ms (82 %) |
| Solo likes (sin reconsultar playlists) | ≈ 4,3 ms | ≈ 46,4 ms (91 %) |

El tiempo incremental es una estimación a partir de las consultas medidas; el mapeo
ahorrado (10k filas) no está medido.

## 5. Plan de integración (no ejecutado)

1. Bandera experimental (por ejemplo `Settings.shared.incrementalLikes`) desactivada.
2. Ruta nueva junto a la actual; la actual se conserva.
3. Invalidar en todos los flujos que ya llaman a `requestLocalReload` con otras
   colecciones, más metadatos y cambios de descarga.
4. Generación monotónica por emisión.
5. Fallback a `requestLocalReload(SONGS)` ante cualquier excepción o inconsistencia.
6. Tests de equivalencia sobre listas reales (orden incluido) y medición con Perfetto.

## 6. Riesgos

| Riesgo | Mitigación |
| --- | --- |
| Caché obsoleta si una escritura no invalida | Invalidación centralizada + generación + fallback |
| Orden distinto de la playlist LIKED | No implementar la variante de 1 consulta sin probar el invariante |
| Descargas o borrados concurrentes | Invalidar y recargar |
| Cambios de metadatos | Invalidar |
| Multiplataforma | Lógica común; probar en Android, Desktop e iOS |

## 7. Limitaciones

- No se ejecutó dentro de la app ni con ART: el modelo demuestra equivalencia lógica y
  cuenta consultas, no mide jank.
- El tiempo SQL viene de la medición aislada, no de esta app.
- No hay traza de Perfetto.
