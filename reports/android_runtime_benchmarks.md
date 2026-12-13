# Benchmarks de runtime Android

Fecha: 2026-12-13
Dispositivo: HONOR NLA-LX3 (MT6769V/CB), Android 15, arm64-v8a.
Separación explícita: **SQLite aislado (medido) → Room (pendiente) → ART (pendiente).**

---

## 1. SQLite aislado (medido)

Entorno: SQLite 3.55 en Termux, esquema equivalente, 10 000 canciones, 2,49 artistas por
canción. No es Room ni Android.

| Métrica | Actual | `searchText` persistido |
| --- | ---: | ---: |
| Consulta selectiva (`ab`, 780 filas) | 150–158 ms | 10,4–10,6 ms |
| Consulta ancha (`a`, 9 114 filas) | 150–158 ms | 32,3–32,6 ms |
| Backfill 10k | — | 765–868 ms |
| Actualizar 1 canción (con commit) | — | 7,35 ms |
| Borrar 1 canción (con commit) | — | 7,21 ms |
| Almacenamiento (columna + índice) | 2,04 MB | 3,83 MB |

Likes (mismo dispositivo, SQLite):

| Ruta | Consultas | p50 |
| --- | ---: | ---: |
| Recarga completa SONGS | 4 | 50,69 ms |
| Incremental | 2 | ≈ 9,2 ms (estimado del reparto medido) |

## 2. Room (pendiente)

No se compiló Room: falta Android SDK/JDK 25 y no se autorizó push a CI. Lo que falta
medir cuando exista build:

- Tiempo de `librarySongSearchRowsPersistent` frente a `librarySongSearchRows`.
- Coste real de la migración 71 y del backfill en el arranque.
- Coste por escritura de los triggers (dirty + estado ready).
- Emisiones de Flow por cambio de favoritos (cuántas, con `distinctUntilChanged`).
- Memoria de la columna y del índice en disco.
- Coste real de la recarga SONGS vs incremental en Room.

## 3. ART / Android (pendiente)

Requiere APK instrumentado y ADB (no disponible aquí). Pendiente:

- Cold/warm start, tiempo hasta interacción.
- Frames, jank, recomposiciones (Macrobenchmark + Perfetto).
- CPU y memoria durante búsqueda/scroll.
- Batería (`batterystats`) en un escenario controlado.
- Tiempo de reconocimiento de música en el proceso real.

Las cifras JVM de la huella (Rust 32,6 ms vs Kotlin 39,6 ms p50) son del dispositivo pero
en OpenJDK/Termux, **no en ART**: sirven para comparar algoritmos, no para prometer
fluidez.

## 4. Qué se puede afirmar hoy

| Afirmación | Nivel |
| --- | --- |
| La consulta persistida es 6–15× más rápida en SQLite aislado | **Medido** |
| La caché de normalización tiene memoria acotada (4096 entradas, 140 830 chars) | **Medido** |
| Rust es más rápido que Kotlin en la huella en este dispositivo (JVM) | **Medido**, no en ART |
| El incremental de likes ahorra ~82 % de SQL | **Estimado** desde consultas medidas |
| Mejora de fluidez, RAM o batería en la app | **No medido** |

## 5. Cómo continuar

Instalar un APK instrumentado y ejecutar el procedimiento de
`reports/android_tooling_capabilities.md` (ADB, Macrobenchmark, Perfetto, `dumpsys`,
`batterystats`). Sin eso, cualquier cifra de la app sería una suposición.
