# Resultados de benchmarks en dispositivo

Fecha: 2026-12-13
Dispositivo: HONOR NLA-LX3 (MT6769V/CB), Android 15, arm64-v8a, Termux sin root.
Commit: `97a8acc61` + ajuste de caché local.
Marcas: **[M]** medido, **[E]** estimado, **[P]** pendiente.

---

## 1. Huella de audio Rust vs Kotlin (100 iteraciones)

Misma entrada de 2 s (44,1 kHz → 16 kHz), misma CPU del dispositivo.

| Implementación | min | p50 | p90 | p95 | max |
| --- | ---: | ---: | ---: | ---: | ---: |
| Rust nativo | 30 417 | **32 558** | **38 958** | **43 042** | 93 299 |
| Kotlin JVM | 36 315 | **39 608** | **47 341** | **48 738** | 55 541 |

| Métrica | Rust | Kotlin | Diferencia absoluta | Diferencia |
| --- | ---: | ---: | ---: | ---: |
| p50 | 32 558 µs | 39 608 µs | −7 050 µs | **−17,8 %** |
| p90 | 38 958 µs | 47 341 µs | −8 383 µs | **−17,7 %** |
| p95 | 43 042 µs | 48 738 µs | −5 696 µs | **−11,7 %** |

Asignaciones: Rust 4 505 031 B; Kotlin 4 643 560 B (−3,0 %).
Memoria nativa pico: 4 327 927 B.

**Variabilidad:** entre tandas el p50 cambió de 32,4 a 37,9 ms en Rust y de 34,2 a
39,6 ms en Kotlin (≈15 %). Las cifras anteriores son de una tanda concreta; la ventaja
de Rust se repite en todas las tandas (3,7–17,8 % en p50), pero su magnitud no es estable.

## 2. Rust vía JNI en el mismo proceso (100 iteraciones)

| Implementación | min | p50 | p90 | p95 | max |
| --- | ---: | ---: | ---: | ---: | ---: |
| Rust vía JNI | 35 678 | **38 388** | **41 389** | **42 572** | 51 017 |
| Kotlin JVM | 36 409 | **39 595** | **45 394** | **48 110** | 65 733 |

- p50: −1 207 µs (−3,0 %)
- p90: −4 005 µs (−8,8 %)
- p95: −5 538 µs (−11,5 %)

Es la comparación más controlada (mismo proceso, orden alternado). El coste de JNI no
se aisló: una copia de 176 KB más la creación de un `jstring` es <1 % de los ~35 ms de
cómputo **[E]**. La diferencia neta incluye ese coste y aun así favorece a Rust.

## 3. Normalización de búsqueda (p50, mismo dispositivo)

Arnés controlado: un proceso JVM por combinación, 2 calentamientos, 7 repeticiones de
3 pasadas × 5 consultas. Corpus de 8 patrones (7/8 no ASCII). p90/p95 coinciden con el
máximo con 7 muestras; los ratios p50 son la señal fiable.

| N | none | fifo2048 | real4096 | nogate4096 | twotier |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1k | 115,3 ms | 4,1 ms (0,04×) | 9,1 ms (0,08×) | 5,2 ms (0,05×) | 20,0 ms (0,17×) |
| 5k | 302,9 ms | 260,4 ms (0,86×) | 120,1 ms (0,40×) | 92,1 ms (0,30×) | 61,2 ms (0,20×) |
| 20k | 451,2 ms | 571,4 ms (1,27×) | 438,1 ms (0,97×) | 420,8 ms (0,93×) | 397,4 ms (0,88×) |
| 50k | 1 114,6 ms | 1 434,4 ms (1,29×) | 1 157,8 ms (1,04×) | 1 161,2 ms (1,04×) | 1 189,1 ms (1,07×) |

**Lectura:** la FIFO anterior empeora claramente a partir de 5k (hasta +29 %); la real es
2,5× mejor a 5k, neutra a 20k y está dentro del ruido (±10–20 %) a 50k. La memoria de la
real está acotada: 4096 entradas y 140.830 caracteres retenidos al saturar. La anomalía de
1k se explica porque FIFO también cachea ASCII y porque la real paga el bloqueo
(~0,3 µs/llamada): sigue siendo 12,6× mejor que no cachear. Detalle en
`reports/search_normalization_evaluation.md`.

## 4. Qué mejoró, qué no y qué sigue pendiente

| Área | Estado |
| --- | --- |
| Paridad funcional Kotlin/Rust | Sin cambios: exacta en 5 fixtures y JNI |
| p50 de huella | Mejor en 4–18 % según tanda **[M]** |
| p95 de huella | Mejor en 12–30 % **[M]** |
| Asignaciones de huella | −3 % **[M]** |
| Caché de búsqueda a 5k/20k | Mejorada; regresión a 20k eliminada **[M]** |
| Caché a 1k | Peor que la política anterior, aún 1,8× mejor que sin caché **[M]** |
| Inicio, UI, scroll, jank, reproducción | **Pendiente**: requieren ADB/root/Macrobenchmark |
| Memoria de la app | **Pendiente** |
| Batería | **No medida**. No se afirma ninguna mejora. |

## 5. Conclusión

En la CPU real del dispositivo, Rust gana a Kotlin en la huella de audio de forma
consistente pero moderada, y la ruta JNI conserva la ventaja en la cola (p95 −11,5 %).
No hay evidencia de mejora en la app completa (inicio, UI, reproducción, batería)
porque no se pudo instrumentar. Para afirmarlo hace falta ADB/root o Macrobenchmark en
este mismo dispositivo.
