# Resultados A/B de optimizaciones

Fecha: 2026-12-13
Rama local: `experiment/searchtext` (sin commit ni push)
Dispositivo: HONOR NLA-LX3 (MT6769V/CB), Android 15, arm64-v8a.

Cada tabla indica si la medición es **SQL aislado**, **lógica Kotlin en memoria** o
**JVM del dispositivo**. Ninguna mide la app completa con ART.

---

## 1. Huella de audio: Kotlin vs Rust vs JNI

Medido en el dispositivo, 100 iteraciones, entrada de 2 s (44,1 kHz → 16 kHz):

| Implementación | p50 | p90 | p95 | Asignaciones |
| --- | ---: | ---: | ---: | ---: |
| Kotlin JVM | 39 608 µs | 47 341 µs | 48 738 µs | 4 643 560 B |
| Rust nativo | 32 558 µs | 38 958 µs | 43 042 µs | 4 505 031 B |
| Rust vía JNI (mismo proceso) | 38 388 µs | 41 389 µs | 42 572 µs | n/d |
| Kotlin (mismo proceso) | 39 595 µs | 45 394 µs | 48 110 µs | n/d |

| Comparación | p50 | p90 | p95 |
| --- | ---: | ---: | ---: |
| Rust vs Kotlin | −17,8 % | −17,7 % | −11,7 % |
| Rust+JNI vs Kotlin | −3,0 % | −8,8 % | −11,5 % |

Variabilidad entre tandas: ±10–20 %. **Veredicto:** mantener Rust; la ventaja es real
pero moderada y el JNI no la elimina.

## 2. Búsqueda: consulta actual vs `searchText` persistido

### 2.1 SQL aislado (SQLite, 10k canciones)

| Consulta | p50 | Filas |
| --- | ---: | ---: |
| Actual `GROUP_CONCAT` | 150,4–158,2 ms | 10 000 |
| Persistida `LIKE '%ab%'` | 10,4–10,6 ms | 780 |
| Persistida `LIKE '%a%'` | 32,3–32,6 ms | 9 114 |

Diferencia: **−93 %** (consulta selectiva) a **−79 %** (casi toda la biblioteca).

### 2.2 Lógica Kotlin en memoria (SQL excluido)

| N | Término | Actual p50 | Persistida p50 | Diferencia |
| ---: | --- | ---: | ---: | ---: |
| 1k | ab | 18 589 µs | 1 525 µs | −92 % |
| 10k | ab | 23 775 µs | 7 964 µs | −67 % |
| 50k | ab | 128 083 µs | 24 507 µs | −81 % |
| 10k | a | 22 587 µs | 29 454 µs | +30 % (término ancho) |

La ventaja depende del término; el caso ancho muestra que no es universal.

### 2.3 Almacenamiento (10k canciones)

| Variante | Tamaño | Incremento |
| --- | ---: | ---: |
| Actual | 2 035 712 B | — |
| + columna | 2 924 544 B | +888 832 B |
| + índice | 3 829 760 B | +1 794 048 B total |

**Veredicto:** es la optimización de búsqueda con mejor evidencia. Pendiente de medir en
Room/ART y de migración de producción.

## 3. Caché de normalización (fase anterior)

| N | Sin caché | FIFO 2048 | 4096 sin evicción |
| ---: | ---: | ---: | ---: |
| 1k | 115,3 ms | 4,1 ms | 9,1 ms |
| 5k | 302,9 ms | 260,4 ms | 120,1 ms |
| 20k | 451,2 ms | 571,4 ms | 438,1 ms |
| 50k | 1 114,6 ms | 1 434,4 ms | 1 157,8 ms |

**Veredicto:** mantener la política actual. Memoria acotada (4096 entradas, 140 830 chars).

## 4. LibraryViewModel: recarga completa vs favoritos incrementales

| Ruta | Consultas | SQL p50 | Diferencia |
| --- | ---: | ---: | ---: |
| Completa | 4 | 50,69 ms | — |
| Incremental conservadora | 2 | ≈ 9,2 ms | −82 % |
| Fallback | 4 | 50,69 ms | 0 |

Equivalencia: 500 operaciones aleatorias, 443 aplicadas, **0 discrepancias**; fallo de DAO
→ fallback idéntico; emisiones obsoletas descartadas.

**Veredicto:** implementar detrás de bandera y medir en la app. El modelo prueba
equivalencia lógica, no jank.

## 5. Qué mejoró, qué no y qué falta

| Área | Estado |
| --- | --- |
| Huella Rust vs Kotlin | Mejora medida y repetida (p50 4–18 %, p95 12–30 %) |
| Puente JNI | No elimina la ventaja; coste no aislado |
| Búsqueda con `searchText` | 6–15× en SQL; +1,7 MB / 10k |
| Caché de normalización | Regresión a gran escala eliminada |
| Favoritos incrementales | −82 % SQL estimado, equivalencia lógica demostrada |
| Inicio, UI, jank, fluidez | **Pendiente**: sin ADB/root/Macrobenchmark |
| RAM de la app | **Pendiente** |
| Batería | **No medida**; no se afirma mejora |

## 6. Compatibilidad

- Los experimentos son Kotlin común salvo el arnés JVM (`AtomicfuLock`).
- `searchText` es una columna TEXT: compatible con Android, Desktop e iOS (Room 3).
- El normalizador es `expect/actual`: hay que recalcular `searchText` al importar
  backups entre plataformas.
- No se cambió ningún identificador ni la app original.

## 7. Recomendación priorizada

1. **`searchText` persistido** en producción con migración, backfill por lotes,
   actualización centralizada, versión de normalizador y fallback; después medir en
   dispositivo y retirar la consulta antigua solo si mejora.
2. **Favoritos incrementales** detrás de bandera con invalidación y fallback.
3. **H2.2 restante** (mapas de duración/membresía) con Macrobenchmark.
4. **Selectores Compose** en MobileApp/MobileLibrary/ListenTogether solo tras tracing.
5. **runBlocking**: revisar MusicService y MediaArtworkProvider con Perfetto.
6. **Rust**: mantener la huella; evaluar `f32` solo con paridad exacta; EQ al final.

## 8. Limitaciones

- Las cifras SQL usan SQLite de Termux, no Room Android.
- Las cifras de lógica no incluyen SQL ni mapeo a `SongItem`.
- La JVM del dispositivo no es ART.
- Sin trazas de la app, cualquier conclusión sobre fluidez o batería queda pendiente.
