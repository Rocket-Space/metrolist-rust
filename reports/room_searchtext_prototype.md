# Prototipo de `searchText` persistente en Room

Fecha: 2026-12-13
Commit: `97a8acc61`
Estado: prototipo aislado. **No se migró la base de datos de producción** ni se modificó
el esquema.

---

## 1. Diseño

- Columna `song.searchText TEXT` con la concatenación normalizada de:
  título, título personalizado, artista personalizado, álbum y cada artista.
- Separador `U+001F` entre campos: evita que una consulta coincida a través del límite
  entre título y artista.
- Escritura: `searchText = SEP.join(normalizeForSearch(campo))` recalculado en cada
  upsert de canción, cambio de metadatos o de artistas.
- Lectura: `WHERE inLibrary IS NOT NULL AND searchText LIKE '%' || :q || '%'`, con `:q`
  ya normalizado por Kotlin.
- Índice: uno B-tree sobre `searchText` (no acelera `LIKE '%q%'`, pero sirve para
  prefijos y para el mantenimiento).

## 2. Equivalencia funcional

Verificada con el normalizador Kotlin real (`normalizeForSearch`) en 98 casos:

- Acentos y diacríticos: “Café del Mar”, “Árbol”, “São Paulo”, “Björk”, “Mötley Crüe”.
- Unicode no latino: “東京タワー”; ligaduras y mayúsculas especiales: “Straße”, “İstanbul”.
- Mayúsculas/minúsculas y consultas parciales: `a`, `ab`, `cafe`, `arbol`, `beatles`,
  `bjork`, `motley`, `strasse`, `istanbul`, `東京`, `ncion`.
- Varios campos a la vez (título + artista + álbum) y campo vacío.
- Resultado: `campos.any { normalizado.contains(q) } == joinedWithSeparator.contains(q)`
  en los 98 casos (`separator-joined equivalence OK (98 cases)`).

Cambios y eliminaciones: `UPDATE` de una canción recalcula su fila; `DELETE` la elimina
(medidos abajo).

## 3. Lecturas

SQLite aislado, 10 000 canciones, 2 500 artistas, 2,49 artistas por canción, 7 repeticiones:

| Consulta | p50 |
| --- | ---: |
| Actual: `GROUP_CONCAT` correlacionado, 6 columnas | **150,4–158,2 ms** (dos tandas) |
| Persistida `LIKE '%ab%'` (780 filas) | 10,4–10,6 ms |
| Persistida `LIKE '%zz%'` (778 filas) | 10,3–10,4 ms |
| Persistida `LIKE '%a%'` (9 114 filas) | 32,3–32,6 ms |

La consulta persistida es **15× más rápida** para términos selectivos y **4,8×** para
términos que devuelven casi toda la biblioteca. Además elimina la subconsulta de artistas
y la normalización Kotlin posterior.

## 4. Escrituras

| Operación | p50 | Nota |
| --- | ---: | --- |
| Actualizar `searchText` de 1 canción | 7,35 ms | Incluye commit/fsync; la sentencia en sí es mucho más barata |
| Backfill completo de 10k | 765–868 ms | Incluye normalización en el prototipo y 10k updates |
| Borrar 1 canción | 7,21 ms | Incluye commit |

El coste por escritura está dominado por el `commit` (fsync), no por el cálculo. En Room
las actualizaciones van dentro de transacciones existentes, así que el coste marginal
sería mucho menor que los 7 ms medidos. Aun así, cada cambio de título/artista debe
recalcular la fila: es un coste O(1) por canción, no O(n).

## 5. Almacenamiento

Base de datos de 10k canciones, medida en archivo:

| Variante | Tamaño | Incremento |
| --- | ---: | ---: |
| Esquema actual | 2 035 712 B | — |
| + columna `searchText` | 2 924 544 B | +888 832 B (~0,85 MiB) |
| + índice | 3 829 760 B | +905 216 B más (~0,86 MiB) |

`searchText` retenido: **756 428 caracteres** para 10k canciones (~76 por canción).
Es memoria/disco acotado y proporcional a la biblioteca, no una caché ilimitada.

## 6. Backup, restauración y plataformas

- El prototipo demuestra el riesgo: un backup con `searchText` calculado por un
  normalizador distinto (sin quitar acentos) devolvía **0 coincidencias** para “cafe”.
  Tras recalcular `searchText` al importar: **10 000 coincidencias**.
- `normalizeForSearch` es `expect/actual` (JVM `java.text.Normalizer`, Foundation en iOS).
  Por eso el texto persistido debe **recalcularse al restaurar un backup** de otra
  plataforma o versión.
- Room 3 es multiplataforma: una columna TEXT no rompe Android, Desktop ni iOS. Cada
  plataforma tiene su propia BD local; el problema solo aparece al mover backups.

## 7. Riesgos

- Rutas de escritura olvidadas → texto desactualizado (mitigación: una única función de
  cálculo, tests de cada ruta, recalcular tras importar).
- Borrado/renombrado de artistas → actualizar las canciones afectadas.
- Migración: `ALTER TABLE` + backfill (765 ms medidos en prototipo) + índice; debe ser
  transaccional y probada con la BD de migración.
- El índice ocupa casi lo mismo que la columna; valorar si compensa (no acelera `LIKE`).
- FTS5 trigram no es viable con minSdk 24 (SQLite 3.9 en Android 7; trigram necesita 3.34).

## 8. Recomendación

Es el candidato con mejor relación impacto/riesgo para la búsqueda: 15× menos tiempo SQL
en el caso selectivo, +1,7 MB en disco para 10k canciones y un coste de escritura O(1).
Siguiente paso propuesto (con autorización): migración 71 con columna, backfill y query
persistida, manteniendo la caché actual como respaldo; medir en la app antes de borrar
la ruta antigua.

## 9. Pendiente

- Medición en Room Android/ART (no en SQLite de escritorio).
- Coste real de la migración y del backfill en el arranque.
- Memoria real del índice en el APK y en disco del dispositivo.
- Validar la paridad Unicode entre plataformas con un corpus más amplio.
