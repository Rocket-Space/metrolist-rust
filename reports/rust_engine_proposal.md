# Propuesta de motor nativo Rust — Metrolist

Fecha: 2026-12-12
Repositorio: `~/metrolist-rust` (fork de `MetrolistGroup/Metrolist`)
Commit base: `3d17d663d` (`main`)
Estado: **propuesta, sin implementar**. No se modificó código de producción, no se hicieron commits ni push.
El cambio local pendiente en `HiddenHomeItems.kt` y `HomeViewModel.kt` se conserva y queda fuera de este alcance.

> **Actualización posterior (2026-12-12):** tras la autorización explícita del propietario se
> implementó el prototipo Rust de huella de audio del apartado 5, se integró con JNI/Gradle y se
> añadieron las optimizaciones H2.1/H2.2 de bajo riesgo. Este documento conserva el análisis que
> justificó la decisión; el estado real está en `reports/rust_implementation.md`,
> `reports/rust_benchmark.md` y `reports/ci_build_report.md`. Sigue sin haber commit ni push.

Este documento es independiente de `reports/h2_state_optimization_proposal.md`. H2 sigue **sin implementar**
y bloqueado hasta autorización explícita. Aquí no se asume que H2 esté aprobado ni que Rust sea la solución
principal: se evalúa qué componente, si alguno, justifica un motor nativo y en qué condiciones.

---

## Resumen ejecutivo

La conclusión principal es incómoda pero necesaria: **los dos candidatos que el enunciado pide investigar
especialmente, `SongMetadataState` y la búsqueda de biblioteca, no son buenos candidatos para Rust.**

Son problemas de **arquitectura de datos y de granularidad de estado**, no de cómputo puro:

- `SongMetadataState` reconstruye mapas de toda la biblioteca y publica un snapshot global que cada fila
  Compose observa. Migrarlo a Rust obligaría a una de dos cosas, ambas malas: una llamada JNI por fila
  (peor que un `Map.get` de Kotlin) o duplicar el snapshot completo en memoria nativa y sincronizarlo con
  Room (viola el requisito de no duplicar estructuras).
- La búsqueda normaliza título, título personalizado, álbum y artistas de **todas** las filas en cada
  consulta. El arreglo correcto es precomputar el texto normalizado una vez (columna/índice en Room o
  índice Kotlin) y reutilizarlo. Un índice Rust duplicaría esos datos, añadiría invalidación manual y
  rompería la paridad Android/iOS/desktop, porque la búsqueda vive en `commonMain`.

El candidato con mérito técnico real es otro: la **huella de audio para reconocimiento de música**
(`ShazamSignatureGenerator` + `RecognitionAudio.resample16BitMono`). Es una función pura, determinista,
de un solo disparo por reconocimiento, con FFT de 2048 puntos, ventana de 12 s y buffers de varios MB.
Se puede aislar detrás de una única llamada JNI por buffer, no necesita duplicar estado de la aplicación
y es fácil comparar resultados contra Kotlin. Su impacto de producto es **estrecho** (solo afecta al
reconocimiento), así que se propone como **prototipo aislado**, no como reescritura del motor de la app.

Recomendación:

1. **No migrar a Rust** `SongMetadataState`, búsqueda, ordenación, filtros, metadatos, cachés ni copias
   de seguridad. Documentar y medir primero H2.1/H2.2 y la precomputación de búsqueda en Kotlin/SQL.
2. Si se quiere mantener la línea Rust, aprobar **un único prototipo aislado de huella de audio**, sin
   tocar la ruta de reproducción ni el motor de metadatos, con *fallback* Kotlin y comparación obligatoria
   en el dispositivo objetivo.
3. Evaluar el ecualizador solo después, y solo si antes se descarta `android.media.audiofx.DynamicsProcessing`
   y las mejoras Kotlin. Es la ruta con más riesgo de regresión de audio.
4. **No fusionar nada** sin superar las puertas de benchmark de la sección 13. Ninguna mejora de este
   documento está medida: todas las cifras son esperadas o no verificadas.

Decisión solicitada al final: autorizar o rechazar el prototipo aislado, y confirmar el orden H2 primero.

---

## 1. Alcance, método y niveles de evidencia

### 1.1 Qué se investigó

- `SongMetadataState` y todo el procesamiento de metadatos derivado de Room.
- Consultas y matchers de búsqueda de biblioteca, búsqueda offline, búsqueda de playlist y normalización Unicode.
- Ordenación y filtrado de colecciones.
- Coincidencia de videos musicales, retiming de letras y búsqueda por voz (Levenshtein/Jaro-Winkler).
- DSP de reproducción: ecualizador paramétrico, medidor de espectro, detección de silencio.
- Huella de audio para reconocimiento (remuestreo + FFT + picos + firma).
- Importación/exportación y copias de seguridad, caché de audio, cifrado de Device Connect, arte.
- Integración nativa existente (`opusDecoder`) y configuración Gradle/NDK/ABI del proyecto.

### 1.2 Niveles de evidencia

| Nivel | Significado en este documento |
| --- | --- |
| **Verificado (estático)** | Se leyó el código y la configuración; la estructura y el trabajo realizado son demostrables por lectura. No implica milisegundos ni porcentajes. |
| **Esperado** | Consecuencia razonable del diseño (por ejemplo, una llamada JNI por fila es más cara que un `Map.get`), pero no medida en este proyecto. |
| **No verificado** | Cifra de rendimiento, memoria, batería, tamaño de `.so`, latencia o mejora. Requiere build y dispositivo. |

### 1.3 Limitaciones del entorno

En Termux no hay JDK 25, Android SDK/NDK, `adb`, emulador ni dispositivo accesible. Por tanto:

- No se compiló la app ni un crate Rust.
- No se ejecutó ningún benchmark.
- No se midió RAM, CPU, batería, latencia, jank ni tamaño de APK.
- El workflow de CI puede compilar, pero el paso de informe falla por el bug de `minSdkVersion` ya
  diagnosticado; además, los benchmarks de dispositivo no se ejecutan en CI.

El dispositivo objetivo documentado en `reports/performance_baseline.md` es un HONOR NLA-LX3
(MediaTek MT6769V/CB, 8 núcleos `aarch64`, ~3.7 GiB de RAM, Android 15). Sin acceso a él, las puertas
de la sección 13 no se pueden cumplir. Esto no invalida la propuesta, pero sí impide afirmar mejoras.

---

## 2. Arquitectura actual y restricciones que condicionan Rust

### 2.1 Capas y multiplataforma

El proyecto es Kotlin Multiplatform:

- `shared/src/commonMain`: modelos, estado, búsqueda, metadatos, lógica de reproducción, UI Compose compartida.
- `shared/src/androidMain`, `jvmSharedMain`, `desktopMain`, `iosMain`: implementaciones `expect/actual`.
- `androidApp`: aplicación Android, servicios, `AudioProcessor` de Media3, reconocimiento.
- `opusDecoder`: módulo Android con JNI C++ sobre libopus.

Consecuencia clave: **`SongMetadataState`, `SearchNormalization`, `Models` y la búsqueda viven en
`commonMain`**. Un motor Rust vía JNI solo funciona en Android. Para usarlo desde `commonMain` haría falta
un `expect/actual` con al menos tres implementaciones (Android JNI, iOS Kotlin/Native o C FFI, desktop JVM
o JNA), y mantener paridad de comportamiento entre todas. Eso multiplica el coste y el riesgo de
divergencia justo en la lógica que el usuario percibe (resultados de búsqueda, metadatos mostrados).

### 2.2 Room es la fuente de verdad

Room/SQLite es la fuente de verdad de canciones, artistas, álbumes, playlists, favoritos, historial y
metadatos personalizados. La invalidación de Room es **por tabla**, no por columna. Cualquier edición de
`song` (incluido un “me gusta” o un título personalizado) puede volver a emitir consultas amplias.

Un motor Rust que mantenga índices o snapshots propios necesita enterarse de esos cambios. Las opciones son:

1. Reconsultar Room y reenviar todo a Rust: copia O(n) por emisión, peor que el problema actual.
2. Mantener un índice Rust y enviar deltas: hay que instrumentar todas las escrituras, manejar
   transacciones, migraciones, restauración de backups, importaciones y fallos a mitad; alto riesgo.
3. Abrir la misma base SQLite desde Rust: acoplamiento de esquema, concurrencia, WAL y bloqueos;
   Room seguiría sin saber del índice; no resuelve la invalidación.

Ninguna opción respeta bien el requisito de **no duplicar estructuras entre Kotlin y Rust** sin añadir
complejidad desproporcionada.

### 2.3 Precedente nativo existente: `opusDecoder`

Hechos verificados:

- `opusDecoder/build.gradle.kts:14` define `opusAbis = listOf("arm64-v8a", "armeabi-v7a")`.
- `:138-159` registra una tarea `BuildOpusJni` cacheable que invoca CMake/NDK, compila `opusV2JNI` y
  publica las `.so` en un directorio generado.
- `:157` conecta ese directorio con `variant.sources.jniLibs.addGeneratedSourceDirectory`.
- `androidApp/build.gradle.kts:375-385` usa `useLegacyPackaging = true` y conserva símbolos de
  `libopusV2JNI.so` en `keepDebugSymbols`.
- La carga se hace con `System.loadLibrary("opusV2JNI")` en `OpusLibrary.java:33-36`.

Esto demuestra que el proyecto ya acepta código nativo y sabe empaquetarlo, pero **no** demuestra que
Rust sea necesario ni que el patrón CMake sea reutilizable tal cual. Para Rust haría falta una tarea
equivalente que invoque Cargo, con gestión de toolchain, targets, símbolos y alineación de 16 KB.

### 2.4 Hechos de build relevantes

| Elemento | Valor verificado | Fuente |
| --- | --- | --- |
| AGP | 9.5.3 | `gradle/libs.versions.toml:2` |
| Kotlin | 2.5.0 | `gradle/libs.versions.toml:9` |
| Compose | 1.13.0 | `gradle/libs.versions.toml:10` |
| NDK | 30.0.16248370 | `gradle/libs.versions.toml:3` |
| `minSdk` | 24 | `androidApp/build.gradle.kts:268` |
| `targetSdk` / `compileSdk` | 37 | `androidApp/build.gradle.kts:255-269` |
| `applicationId` | `com.metrolist.music` | `androidApp/build.gradle.kts:267` |
| Empaquetado nativo | comprimido (`useLegacyPackaging = true`) | `androidApp/build.gradle.kts:375` |
| Símbolos nativos release | `ndk.debugSymbolLevel = "FULL"` | `androidApp/build.gradle.kts:307` |
| Rust en CI | 1.100.1 (usado por el WebView de escritorio) | `.github/actions/cache-rust-toolchain/action.yml:14-21` |
| ABIs que compila Opus | `arm64-v8a`, `armeabi-v7a` | `opusDecoder/build.gradle.kts:14` |

No hay `abiFilters` ni `splits` en `androidApp`; el APK es universal y puede incluir `.so` de otras
dependencias. Un motor Rust compilado solo para ARM no cargaría en un emulador x86_64, así que el
*fallback* Kotlin no es opcional.

### 2.5 Reglas de diseño que se derivan

1. **Kotlin sigue siendo dueño del estado y de la UI.** Rust solo puede ser una función o un motor de
   cálculo con estado encapsulado y ciclo de vida explícito.
2. **Nada de JNI por fila, por celda o por comparación.** Las llamadas deben ser por lote o por buffer.
3. **Nada de duplicar canciones, artistas, metadatos o resultados de búsqueda.**
4. **Si Android ya ofrece una API nativa mejor, se prefiere esa API.**
5. **Todo motor necesita *fallback* y una forma de desactivarlo.**
6. **Sin medición en el dispositivo objetivo no hay fusión.**

---

## 3. Inventario de candidatos

### 3.1 Criterios de puntuación

Se puntúa de 1 (malo) a 5 (bueno) salvo donde se indique. “Duplicación” y “Riesgo” se interpretan
invertidos: 5 significa duplicación/riesgo alto, que es malo.

| Criterio | Qué mide |
| --- | --- |
| Frecuencia | Cuántas veces se ejecuta en uso normal. |
| CPU | Cuánto cómputo hace por ejecución. |
| Aislamiento | Facilidad de convertirla en una función pura o motor con estado pequeño. |
| Duplicación | Cuánto estado habría que replicar entre Kotlin y Rust (5 = mucho, malo). |
| Riesgo | Probabilidad de regresión funcional, de audio, de crash o de mantenimiento (5 = alto, malo). |
| Alcance | Si el beneficio cubre Android, iOS y desktop, o solo una ruta. |
| Beneficio esperado | Potencial de mejorar RAM/CPU/batería, **no medido**. |

### 3.2 Tabla resumen

| # | Componente | Frecuencia | CPU | Aislamiento | Duplicación | Riesgo | Alcance | Veredicto |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A | Snapshot de metadatos (`SongMetadataState`) | Alta | Bajo | Bajo | Alto | Alto | Amplio | **Rechazar para Rust**; arreglar en Kotlin (H2.2) |
| B | Búsqueda de biblioteca + normalización | Alta | Medio-alto | Medio | Alto | Medio | Amplio | **Rechazar para Rust ahora**; precomputar en Kotlin/SQL |
| C | Búsqueda offline | Media | Medio | Medio | Medio | Medio | Android/desktop | Rechazar; mismo patrón que B |
| D | Filtro/orden de playlist | Media | Bajo | Alto | Bajo | Bajo | Amplio | Rechazar; listas pequeñas, JNI no compensa |
| E | Candidatos de metadatos personalizados | Baja | Bajo | Bajo | Alto | Alto | Amplio | Rechazar; consulta SQL y Room |
| F | Matcher de videos musicales (Levenshtein) | Baja | Bajo | Alto | Bajo | Bajo | Android/desktop | Rechazar; red/UI dominan |
| G | Retiming de letras (Levenshtein) | Media | Bajo-medio | Alto | Bajo | Bajo | Amplio | Rechazar; arrays pequeños |
| H | Búsqueda por voz (Jaro-Winkler) | Baja | Bajo | Alto | Bajo | Bajo | Android | Rechazar; evento raro |
| I | Ecualizador paramétrico | Alta si está activo | Medio | Alto | Bajo | **Alto** | Android | **Diferir**; evaluar API Android y Kotlin primero |
| J | Medidor de espectro | Solo si visible | Medio | Alto | Bajo | Bajo | Android | Diferir; el coste solo existe con consumidores |
| K | Huella de audio (Shazam) | Baja | **Alto** | **Alto** | **Bajo** | Medio | Android (servicio) | **Prototipo aislado** |
| L | Importación/backup | Baja | Bajo-medio | Medio | Alto | Alto | Amplio | Rechazar; I/O y SQLite dominan |
| M | Caché de audio / cifrado | Continua | Bajo | Bajo | Bajo | Medio | Android | Rechazar; APIs de plataforma |
| N | Arte/desenfoque/paleta | Alta | GPU | Bajo | Bajo | Bajo | Amplio | Rechazar; no es CPU de Rust |
| O | Decodificador Opus | Continua | Alto | Ya nativo | Bajo | Alto | Android | No tocar sin medición |

### 3.3 Análisis detallado de los candidatos principales

#### A. `SongMetadataState` (metadatos)

**Qué hace hoy (verificado).**

- `bind` (`SongMetadataState.kt:73-144`) observa `songMetadataValues()` (`SongDao.kt:831`) y construye,
  por cada emisión:
  - `rows.filter { customTitle != null || customArtist != null }.groupBy { it.id }`,
  - `metadata.mapValues { ... }` con `SongDisplayMetadata` por canción,
  - `durations = rows.filter { duration > 0 }.associate { ... }`,
  - `libraryMemberships = rows.associate { it.id to it.inLibrary }`.
- `publish` (`:146-173`) copia **todo** el mapa (`it.values + (song.id to published)`) e incrementa
  `_revision` siempre.
- `displayed` (`:175`) hace `snapshot.collectAsState()` por cada fila que lo usa; `isInLibraryAsState`
  (`:195`) hace lo mismo.
- `apply` (`:177-193`) resuelve metadatos y duración por `song.id` en el snapshot.

**Por qué el coste escala.** La consulta devuelve todas las filas de `song` con sus artistas. La
reconstrucción es O(n) en canciones por cualquier emisión relevante de la tabla `song`. Room no distingue
“cambió el título personalizado de una canción” de “cambió un favorito”: la invalidación es amplia.
Además, cada fila Compose que llama a `displayed` observa el snapshot completo, así que una emisión
global puede recomponer filas visibles aunque su valor no cambie. Esto ya está descrito como H2/H3 en
`reports/performance_audit.md:124-203`.

**Por qué Rust no ayuda.**

- La UI necesita `SongItem` en Kotlin, con `List<ArtistTiny>`, título, artistas y duración. Rust tendría
  que devolver esos datos por JNI y Kotlin reconstruir objetos; el coste de cruce y de creación de
  objetos dominaría.
- Si Rust mantiene el snapshot, se duplican mapas de toda la biblioteca en memoria nativa. Si Kotlin
  mantiene el snapshot y Rust solo calcula, hay que copiar O(n) por emisión a Rust y de vuelta.
- Las operaciones son búsquedas en mapa, comparaciones de cadenas y copias de listas pequeñas; no hay
  un *kernel* numérico que justifique SIMD ni un lenguaje nativo.
- El arreglo correcto es de granularidad: `derivedStateOf` por fila (H2.1) y actualizaciones incrementales
  del snapshot (H2.2). Eso reduce trabajo sin cambiar de lenguaje.

**Veredicto:** rechazar para Rust. Prioridad: H2.2, después de H2.1.

#### B. Búsqueda de biblioteca y normalización

**Qué hace hoy (verificado).**

- `LibraryViewModel.contentMatchedSongIds` (`LibraryViewModel.kt:1318-1338`):
  1. `term = query.trim()`; si `length < 2`, devuelve vacío.
  2. `normalized = term.normalizeForSearch()`.
  3. `database.dao().librarySongSearchRows()`: consulta que devuelve **todas** las canciones con
     `inLibrary IS NOT NULL`, con título, título personalizado, artista personalizado, álbum y nombres
     de artistas concatenados (`SongDao.kt:430-439`).
  4. `filter { it.matchesNormalizedQuery(normalized) }`.
  5. `sortedWith(comparator)` y `map { it.id }`.
- `loadMoreContentMatches` (`:282-305`) calcula **todos** los ids y luego pagina con
  `drop(offset).take(200)`; `LIBRARY_SEARCH_PAGE_SIZE = 200` (`:88`).
- `SongSearchRow.matchesNormalizedQuery` (`SongDao.kt:86-89`) comprueba título, título personalizado,
  artista personalizado, álbum y cada artista; `containsNormalized` (`SearchNormalization.kt:104-105`)
  vuelve a normalizar el campo en cada comprobación.
- `normalizeForSearch` (`SearchNormalization.kt:13-22`) usa NFD/NFC de la plataforma (`java.text.Normalizer`
  en JVM, `NSString` en iOS), elimina marcas combinantes y pliega mayúsculas. `normalizeForSearchWithSourceRanges`
  (`:24-102`) existe para mapear índices de letras, no para búsqueda masiva.
- `OfflineMedia.searchOfflineMedia` (`OfflineMedia.kt:99-130`) repite el patrón con
  `localSongSearchRows`, `offlineSongSearchRows` o `songSearchRowsByIds`.
- `SongItem.matchesNormalizedSongQuery` (`Models.kt:66-75`) llama a `SongMetadataState.apply` y normaliza
  título, artistas, título canónico, artistas canónicos y álbum. `filterForPlaylistSearch`
  (`PlaylistSongSorting.kt:100-104`) lo usa sobre listas ya cargadas.

**El coste real.** Por cada tecla se normalizan (y se asignan cadenas para) varios campos de cada canción
de la biblioteca. En una biblioteca de 10.000 canciones eso es un trabajo O(n × campos × longitud) por
consulta, más la consulta SQL que ya devuelve todas las filas. La normalización no se cachea entre
teclas ni entre canciones.

**Por qué Rust no es la primera respuesta.**

- El mayor beneficio está en **precomputar** el texto normalizado una vez por canción y reutilizarlo.
  Eso se puede hacer en Kotlin al insertar/actualizar, o en SQLite con una columna normalizada y un
  índice; no requiere Rust.
- Un índice Rust duplicaría título/artista/álbum normalizados y necesitaría sincronización con Room.
  Eso viola la regla de no duplicar estructuras y añade una fuente de verdad adicional.
- La búsqueda vive en `commonMain`; Android-only obligaría a un `expect/actual` y a mantener dos
  comportamientos (Rust en Android, Kotlin en iOS/desktop). La paridad Unicode es delicada: mayúsculas
  turcas, `ß`, marcas combinantes, CJK y emoji pueden diferir entre `java.text.Normalizer`, `NSString` y
  crates de Rust.
- La coincidencia de subcadenas en Kotlin sobre cadenas ya normalizadas es rápida; el cuello de botella
  actual es normalizar de nuevo, no el `String.contains`.
- Aun si el matcher se acelerara, después hay que hidratar `SongItem` desde Room
  (`hydrateContentMatchedSongs`, `:1340-1355`), así que el matcher es solo una parte del coste total.

**Alternativa recomendada (Kotlin/SQL), antes de cualquier Rust:**

1. Añadir a `SongEntity` (o a una tabla derivada) un `searchText` normalizado, mantenido en la misma
   transacción que el título/artista/álbum personalizado.
2. Consultar con `LIKE '%' || :q || '%'` sobre esa columna, o evaluar FTS5 con tokenizer trigram si la
   versión de SQLite de Android la soporta de forma fiable en `minSdk 24`.
3. Medir el tamaño del índice y el tiempo de consulta con 1k/10k/50k canciones.
4. Solo si, tras precomputar, el matcher sigue dominando y se demuestra en dispositivo, evaluar un
   **matcher Rust por lote** (no un índice) con un buffer empaquetado y un presupuesto de memoria.
   Aun así, la expectativa es que no compense.

**Veredicto:** rechazar Rust por ahora; la palanca es precomputación + SQL. Si se insiste en Rust, el
prototipo debe ser posterior a la precomputación y comparar solo la fase de filtrado.

#### C. Búsqueda offline

Mismo patrón que B, con consultas adicionales (`localSongSearchRows`, `offlineSongSearchRows`,
`songSearchRowsByIds`). Se ejecuta al buscar en descargas, no en cada tecla de la biblioteca. El coste
es menor y la lógica de datos es la misma. **Rechazar** por las mismas razones.

#### D. Ordenación y filtrado de playlists

`PlaylistSongSorting.kt:31-65` ordena listas ya cargadas con `sortedBy`/`sortedWith`; `:100-104` filtra
con `matchesNormalizedSongQuery`. Las listas de una playlist suelen ser decenas o cientos de elementos,
no millones. Un motor Rust implicaría copiar la lista completa, ordenar en nativo y volver a crear
`SongItem`; el cruce y las asignaciones superarían la ganancia. **Rechazar.**

#### E. Candidatos de metadatos personalizados

`SongDao.customMetadataCandidates` (`SongDao.kt:833-857`) es una consulta SQL con varios `EXISTS` sobre
playlist, álbum, artista, eventos y descargas. Es I/O de SQLite, no cómputo. Moverla a Rust duplicaría el
esquema y perdería la invalidación de Room. **Rechazar.**

#### F. Matcher de videos musicales

`MusicVideoMatcher.findBestTrackMatch` (`MusicVideoMatcher.kt:17`) compara un video con una lista de
candidatos de búsqueda; usa `levenshteinSimilarity` (`:334`) y `levenshteinDistance` (`:307`). La lista
de candidatos es pequeña, la operación ocurre tras una búsqueda de red y el resultado se usa para elegir
un video. El coste no es perceptible frente a la red y la UI. **Rechazar.**

#### G. Retiming de letras

`MusicVideoLyricsRetimer` usa `levenshteinSimilarity` (`:693`) y `wordsMatch` (`:650`) sobre palabras de
letras. Los arrays son pequeños y el trabajo ocurre al cargar/reajustar letras, no en un bucle continuo.
**Rechazar.**

#### H. Búsqueda por voz

`VoiceSearchMatcher.jaroWinkler` (`:109`) y `artistMatchesQuery` (`:176`) se ejecutan al interpretar una
consulta de voz, un evento poco frecuente, con pocas palabras. **Rechazar.**

#### I. Ecualizador paramétrico

**Qué hace hoy (verificado).**

- `ParametricEqualizer` (`ParametricEqualizer.kt:23`) mantiene coeficientes biquad y estado por filtro.
- `processPcm16` (`:136-152`) convierte `ShortArray` a `DoubleArray`, filtra por bandas
  (`filterBuffer`, `:184-217`) y aplica limitador (`limitFrames`, `:219`).
- `EqualizerAudioProcessor` (`EqualizerAudioProcessor.kt:55-104`) se ejecuta en la cadena de audio de
  Media3; **si el ecualizador es identidad y no hay consumidores de espectro, hace bypass** (`:64-70`).
  Es decir, el coste solo existe cuando el usuario activa EQ/preamp/limitador o abre un visualizador.
- `AudioSpectrumMeter` (`AudioSpectrumMeter.kt:80-126`) captura muestras solo si `collecting` está activo
  (`addConsumer`); `analyzeFrame` (`:232-266`) hace un DFT de 18 bandas sobre 2048 muestras cuando hay
  consumidores.

**Por qué es tentador.** Es un bucle por muestra en Kotlin, continuo durante la reproducción, con
`DoubleArray` y conversiones. En un dispositivo de gama baja podría notarse en CPU/batería cuando el EQ
está activo. Rust con SIMD podría reducir el coste por muestra.

**Por qué se difiere.**

- Solo afecta a usuarios con EQ/visualizador activo; el caso por defecto ya hace bypass.
- Antes de escribir Rust hay que evaluar **`android.media.audiofx.DynamicsProcessing`** (API 28+) y
  `LoudnessEnhancer`, que son APIs de plataforma y pueden aprovechar el camino de audio del sistema.
  `minSdk 24` exige *fallback*, pero para API 28+ podría ser suficiente y más eficiente.
- También hay que evaluar mejoras Kotlin: procesar en `FloatArray` sin conversión a `DoubleArray`,
  evitar asignaciones por buffer, usar `float` en lugar de `double` y procesar por canal.
- Un `AudioProcessor` corre en un hilo de tiempo real; una llamada JNI mal diseñada, una asignación o
  un bloqueo pueden producir *underruns* y glitches. El riesgo de calidad de audio es alto.
- La comparación de resultados debe ser muestra a muestra (tolerancia de 1 LSB), además de medir
  respuesta en frecuencia, THD+N y comportamiento del limitador.

**Veredicto:** diferir. Si se aborda, hacerlo después de K y con pruebas de audio estrictas.

#### J. Medidor de espectro

Solo se ejecuta con consumidores (`AudioSpectrumMeter.hasConsumers`). Cuando está visible, el DFT de
18 bandas × 2048 muestras es moderado y ocurre cada ~43 ms a 48 kHz. No es el camino caliente principal
y el riesgo de moverlo a Rust no compensa. **Diferir/rechazar** salvo que se integre en el mismo motor
del ecualizador y se mida.

#### K. Huella de audio (reconocimiento)

**Qué hace hoy (verificado).**

- `MusicRecognitionService.recognize` (`MusicRecognitionService.kt:110-145`) graba audio, lo remuestrea
  con `RecognitionAudio.resample16BitMono` (`RecognitionAudio.kt:7-40`) a 16 kHz mono y llama a
  `ShazamSignatureGenerator.fromI16` (`:143`).
- `ShazamSignatureGenerator` (`:19-284`):
  - FFT de 2048 puntos, ventana Hanning, *hop* de 128 muestras.
  - `fftOutputs` y `spreadFfts` son `Array(256) { DoubleArray(1025) }` cada uno: ~2.1 MB + ~2.1 MB por
    instancia, además de buffers auxiliares.
  - Hasta 12 s y 255 picos; spreading temporal/frecuencial, selección de picos y firma codificada.
- Es una operación **pura y determinista** sobre un buffer de entrada; no depende de Room, Compose,
  Media3 ni del estado de la app. El resultado es una cadena que se envía por red.

**Por qué es el mejor candidato.**

- Una sola llamada JNI por reconocimiento (o dos: remuestreo + firma), no por muestra ni por fila.
- No duplica estado de la aplicación: la entrada es PCM y la salida es una firma; no hay mapas que
  sincronizar.
- Fácil de comparar contra Kotlin con vectores dorados (misma entrada, misma firma).
- El trabajo es CPU-bound y numérico (FFT, picos, logaritmos), el tipo de carga donde Rust puede brillar.
- Se puede aislar en `androidApp`/`shared/androidMain` sin tocar la ruta de reproducción.
- El *fallback* Kotlin ya existe; si la librería no carga o falla, se usa el generador actual.

**Limitaciones.**

- El impacto de producto es estrecho: solo el reconocimiento de música, que es una acción ocasional.
- El coste total incluye grabación, remuestreo, red y resolución del resultado; la firma es solo una parte.
- La memoria de los buffers de la FFT es varios MB; Rust con `f64` no la reduce por sí solo. Con `f32`
  podría reducirse, pero cambia la precisión y debe validarse.
- La paridad exacta de la firma puede verse afectada por diferencias de redondeo entre la FFT de Kotlin
  y una crate como `rustfft`. Hay que comparar y, si es necesario, portar el algoritmo exacto.

**Veredicto:** **prototipo aislado**. Es el único candidato que cumple bien las reglas de la sección 2.5.

#### L. Importación, exportación y backups

`shared/.../backup` contiene serialización JSON, validación de SQLite, conversión de backups legacy e
importación de bibliotecas externas. El coste dominante es I/O, ZIP, SQLite y memoria de documentos
grandes, no un *kernel* de CPU. Moverlo a Rust duplicaría modelos y aumentaría el riesgo de corrupción.
**Rechazar.**

#### M. Caché de audio y cifrado

`AudioCacheManager` y Device Connect usan APIs de plataforma (Media3, cifrado del sistema, Conscrypt)
y I/O. Rust no aporta frente a criptografía acelerada por hardware/plataforma. **Rechazar.**

#### N. Arte, desenfoque, paleta

El procesamiento de arte usa Canvas/Compose, shaders y APIs gráficas. Rust en CPU sería peor que GPU.
**Rechazar.**

#### O. Decodificador Opus

Ya es nativo (C++/JNI) y está integrado con Media3. No hay evidencia de que reescribirlo en Rust mejore
nada; el riesgo de audio es alto. **No tocar** sin benchmark y pruebas de calidad.

---

## 4. Por qué metadatos y búsqueda no deben migrarse

Esta sección responde explícitamente al requisito de investigar `SongMetadataState`, procesamiento de
metadatos y búsquedas. La respuesta es **no migrar**, con estas razones:

| Requisito | Cómo lo cumpliría un Rust de metadatos/búsqueda | Problema |
| --- | --- | --- |
| No duplicar estructuras | Mantener snapshot/índice en Rust | Duplica mapas y cadenas; Room sigue siendo la fuente de verdad. |
| Evitar JNI por operación | Llamar por fila o por comparación | Miles de cruces por scroll/tecla; peor que `Map.get` o `String.contains`. |
| Mantener KMP | `expect/actual` Android JNI + iOS/desktop | Tres implementaciones y paridad Unicode frágil. |
| Invalidación correcta | Deltas desde todas las escrituras | Instrumentar Room, backups, importaciones, migraciones; alto riesgo. |
| Usar APIs nativas si son mejores | SQLite/FTS/índices | SQLite ya es nativo y está optimizado; Rust no sustituye la consulta. |
| Mantenibilidad | Dos lenguajes en lógica de producto | Depuración, crashes nativos, símbolos, toolchain y pruebas duplicadas. |

Además, el beneficio esperado es dudoso:

- En metadatos, el trabajo es O(n) de copias y búsquedas en mapas; Rust no elimina la necesidad de
  reconstruir el snapshot ni de notificar a Compose. H2.2 ataca la causa real.
- En búsqueda, el trabajo es normalizar cadenas y filtrar. Precomputar la normalización elimina la mayor
  parte del coste sin cambiar de lenguaje. Un índice Rust añade memoria e invalidación.
- En ambos, la UI necesita objetos Kotlin (`SongItem`, `ArtistTiny`), así que el cruce de frontera no
  desaparece.

**Conclusión:** si el objetivo es reducir RAM/CPU/batería en uso normal, el orden correcto es H2.1 →
H2.2 → precomputación de búsqueda → medir. Rust no es la palanca principal y, en estos dos componentes,
es una mala inversión.

---

## 5. Prototipo propuesto: huella de audio

### 5.1 Alcance

Un crate Rust `metrolist-engine` con dos funciones puras:

1. `resample_pcm16_mono(input, input_rate, output_rate) -> Vec<i16>` (o escritura en buffer).
2. `fingerprint_pcm16_mono(pcm_16k, duration_ms) -> String`.

Una única clase Kotlin `NativeFingerprint` con métodos `external`. El llamador es
`MusicRecognitionService.recognize`, detrás de una bandera de configuración y con *fallback* al
`ShazamSignatureGenerator` actual.

### 5.2 No objetivos

- No tocar la ruta de reproducción, Media3, el ecualizador ni el decodificador Opus.
- No mover estado de la app, Room, metadatos ni búsqueda a Rust.
- No introducir Rust en `commonMain` ni en iOS/desktop en esta fase.
- No cambiar el formato de firma, el endpoint ni el comportamiento de reconocimiento.
- No publicar release, tag ni cambiar versión.

### 5.3 Beneficio esperado (no verificado)

- Menor latencia de procesamiento de la firma en el dispositivo objetivo.
- Menos asignaciones en el heap de Java/ART durante el reconocimiento (los buffers grandes pasan a
  memoria nativa y se liberan al terminar).
- Posible reducción de memoria si se usa `f32` y se valida la paridad; **no se promete**.
- Ningún impacto en reproducción normal, porque el código solo se ejecuta al reconocer.

### 5.4 Por qué no se implementa todavía

El enunciado exige demostrar primero qué componente merece migración y comparar después. Este documento
demuestra que K es el único con encaje técnico, pero **no** demuestra que sea más rápido en el dispositivo.
Para eso hace falta el prototipo y el banco de pruebas, que requieren autorización y acceso a dispositivo.
No se crea el crate en esta fase.

---

## 6. Arquitectura JNI propuesta

### 6.1 Vista general

```text
MusicRecognitionService (Android, Dispatchers.IO)
        |
        |  PCM16 mono + sample rate (una llamada por reconocimiento)
        v
NativeFingerprint (Kotlin object, androidMain/androidApp)
        |
        |  System.loadLibrary("metrolist_engine")
        v
libmetrolist_engine.so (Rust cdylib)
        |
        |  JNI_OnLoad -> RegisterNatives
        |  catch_unwind en la frontera
        v
fingerprint::compute(...) -> String
```

No hay callbacks de Rust a Kotlin, no hay hilos nativos propios y no hay acceso a Room desde Rust.

### 6.2 Contrato Kotlin

```kotlin
package com.metrolist.shared.nativebridge

internal object NativeFingerprint {
    private val available: Boolean by lazy {
        runCatching { System.loadLibrary("metrolist_engine") }.isSuccess
    }

    fun isAvailable(): Boolean = available

    /** Devuelve la firma o null si el motor nativo no está disponible/falla. */
    external fun fingerprintPcm16(pcm: ShortArray, inputSampleRate: Int): String?

    external fun engineVersion(): String
}
```

Reglas:

- `System.loadLibrary` se captura; si falla, `available = false` y se usa Kotlin.
- El método nativo devuelve `null` o lanza una excepción controlada solo para errores de programación;
  para errores de datos, mejor devolver `null` y registrar un contador.
- La clase y el paquete deben mantenerse estables o usar `RegisterNatives`; si R8 ofusca, hace falta
  una regla `-keep`. Ver sección 11.7.
- `fingerprintPcm16` se llama una vez por reconocimiento; no se llama por frame.

### 6.3 Contrato Rust

```rust
#[no_mangle]
pub extern "system" fn JNI_OnLoad(vm: *mut jni::sys::JavaVM, _: *mut c_void) -> jint {
    // Registrar métodos con RegisterNatives para evitar nombres mangled.
    jni::sys::JNI_VERSION_1_6
}

extern "system" fn fingerprint_pcm16(
    mut env: JNIEnv,
    _class: JClass,
    pcm: JShortArray,
    input_rate: jint,
) -> jstring {
    // 1. Validar null/len/rate.
    // 2. Copiar PCM una vez (GetShortArrayRegion) a un Vec<i16>.
    // 3. catch_unwind alrededor del cálculo.
    // 4. Crear jstring; liberar locales.
}
```

Recomendaciones:

- **`RegisterNatives` en `JNI_OnLoad`** en lugar de símbolos `Java_...`: menos frágil ante renombrados,
  permite firmas explícitas y detecta errores al cargar.
- **Una sola copia de entrada**. Para 12 s a 16 kHz son 192.000 `i16` = 384 KB; la copia es despreciable
  frente a la FFT. Si se quiere evitar, aceptar `ByteBuffer` directo y usar `GetDirectBufferAddress`,
  pero validar orden de bytes y alineación; no es necesario en la primera versión.
- **`catch_unwind`** en cada entrada JNI. Si se compila con `panic = "unwind"`, se puede convertir un
  pánico en error y hacer *fallback*; si se compila con `panic = "abort"`, un pánico mata la app. Para
  un motor pequeño y validado, `abort` reduce tamaño; para robustez, `unwind` + captura es preferible.
  La decisión debe medirse en tamaño y probarse con entradas inválidas.
- **Sin `Mutex` global**. La función de huella es pura; si en el futuro hay estado (EQ), se usa un
  handle por instancia y se documenta que no es thread-safe.
- **Sin excepciones Rust a través de FFI**. Se devuelve un código de estado o `null`; el mensaje de error
  se puede obtener con una función `lastError()` o registrarse en logcat.

### 6.4 Versionado

- `engineVersion()` devuelve una cadena semver del crate.
- El contrato JNI se versiona con un entero (`NATIVE_API_VERSION = 1`); Kotlin comprueba que coincide
  y, si no, usa *fallback*. Esto evita que una `.so` vieja emparejada con Kotlin nuevo cause crashes.
- La `.so` se empaqueta con la app; no hay actualización independiente, pero el chequeo ayuda en
  desarrollo y en builds con caché.

### 6.5 Hilos

- La llamada se hace desde `Dispatchers.IO` (ya es así en `MusicRecognitionService`).
- Rust no crea hilos ni usa `rayon`/`tokio`; la FFT es secuencial o usa SIMD dentro del mismo hilo.
- Si en el futuro se procesan varios buffers en paralelo, se hace en Kotlin con corrutinas y llamadas
  independientes, no con hilos nativos persistentes.

---

## 7. Gestión de memoria

### 7.1 Principios

1. **Una sola copia de entrada** y una sola salida pequeña (la firma).
2. **Buffers preasignados** durante la llamada; nada de asignar por muestra.
3. **Sin estado global** en la primera versión.
4. **Liberación determinista** al final de la llamada; para estado con handle, `close()` explícito.
5. **Presupuesto de memoria** medido: pico adicional ≤ 4 MB durante el reconocimiento; objetivo ≤ 2 MB
   si se usa `f32` y se valida.

### 7.2 Buffers de la huella

El algoritmo actual usa `Array(256) { DoubleArray(1025) }` para `fftOutputs` y otro igual para
`spreadFfts`, ~4.2 MB por instancia. Opciones:

- **Portar con `f64`**: misma memoria, más fácil paridad. No reduce RAM.
- **Usar `f32`**: ~2.1 MB, pero cambia la precisión de la FFT y los picos; requiere comparación estricta
  y podría cambiar la firma. No adoptar sin evidencia.
- **Reutilizar buffers**: una instancia por llamada no necesita ring de 256 si se procesa en streaming;
  se podría reducir, pero es un cambio de algoritmo y riesgo de paridad.

La primera versión debe priorizar **paridad exacta**, aunque no reduzca memoria. La reducción de memoria
es un objetivo secundario y debe demostrarse.

### 7.3 Estado con handle (si se añade EQ)

```rust
pub struct EqState { /* coeficientes, estado por canal, limitador */ }

#[no_mangle]
pub extern "system" fn eq_create(sample_rate: jint, channels: jint) -> jlong {
    Box::into_raw(Box::new(EqState::new(sample_rate, channels))) as jlong
}

#[no_mangle]
pub extern "system" fn eq_destroy(handle: jlong) {
    if handle != 0 {
        unsafe { drop(Box::from_raw(handle as *mut EqState)); }
    }
}
```

Reglas:

- El handle se crea en `onConfigure`/primer uso, se reutiliza en cada buffer, se resetea en `onFlush` y
  se destruye en `onReset`.
- Un handle nunca se comparte entre hilos; si se comparte, se documenta y se protege en Kotlin.
- Validar `handle != 0` y un campo `magic` antes de usarlo; no se puede evitar un use-after-free desde
  JNI, pero se puede detectar y abortar de forma controlada.
- `eq_destroy` es idempotente solo si se controla el doble cierre; mejor un `AtomicBool` o un mapa de
  handles vivos en Kotlin. En la práctica, el ciclo de vida de Media3 es determinista.

### 7.4 OOM y pánicos

- Rust aborta por defecto ante OOM. Para un buffer de 12 s, la asignación es acotada; aun así, usar
  `try_reserve` y devolver error si no hay memoria.
- En la frontera JNI, capturar pánicos y devolver `null`; nunca dejar que un pánico cruce a la JVM.
- Registrar el fallo y activar *fallback* Kotlin; no reintentar en bucle.

### 7.5 Fugas

- `AutoLocal`/`with_local_frame` para referencias locales.
- No almacenar `JNIEnv` ni `jobject` globales en Rust.
- Para cadenas, crear `jstring` y dejar que la JVM sea dueña; Rust libera su `String` al salir.
- Pruebas de estrés: 10.000 llamadas seguidas y comprobar RSS estable; `dhat`/`valgrind` en desktop.

---

## 8. Comunicación Kotlin/Rust

### 8.1 Tipos

| Kotlin | Rust/JNI | Nota |
| --- | --- | --- |
| `ShortArray` | `jshortArray` + `GetShortArrayRegion` | Copia una vez; válido para 12 s. |
| `ByteArray` | `jbyteArray` | Alternativa para PCM little-endian; validar orden. |
| `String` | `jstring` | Solo salida pequeña (firma). |
| `Int` | `jint` | Sample rate, canales, frames. |
| `Long` | `jlong` | Handle opaco. |
| `FloatArray` | `jfloatArray` | EQ float si se usa. |

### 8.2 Frecuencia y granularidad

- **Huella:** una llamada por reconocimiento. No hay problema de frecuencia.
- **EQ (si se aprueba):** una llamada por buffer de audio (típicamente 1024–4096 frames), no por muestra.
  A 48 kHz y buffers de 1024 frames son ~47 llamadas/s; el coste JNI es despreciable frente al DSP.
- **Búsqueda/metadatos:** no se propone. Si algún día se evaluara, tendría que ser por lote, no por fila.

### 8.3 Evitar copias

- Para la huella, la copia de 384 KB es aceptable. Para audio en tiempo real, usar `ByteBuffer` directo
  y `GetDirectBufferAddress`, procesando *in place*; validar que el buffer es directo y que el orden de
  bytes es el esperado.
- No devolver arrays grandes desde Rust; devolver un `jstring`/código y, si hace falta, escribir en un
  buffer proporcionado por Kotlin.

### 8.4 Errores y *fallback*

```kotlin
fun fingerprintOrFallback(pcm: ShortArray, rate: Int): String =
    if (NativeFingerprint.isAvailable()) {
        runCatching { NativeFingerprint.fingerprintPcm16(pcm, rate) }
            .getOrNull()
            ?: ShazamSignatureGenerator.fromI16(pcm.toLittleEndianBytes())
    } else {
        ShazamSignatureGenerator.fromI16(pcm.toLittleEndianBytes())
    }
```

- Un error nativo no debe bloquear el reconocimiento: se usa Kotlin y se registra.
- Un contador de fallos puede desactivar el motor nativo en caliente si supera un umbral.
- La bandera de configuración permite A/B y desactivación remota en una release futura.

### 8.5 Lo que no se debe hacer

- Pasar objetos Kotlin complejos (`SongItem`, listas de artistas) a Rust.
- Llamar a Rust desde un `@Composable` o desde un `derivedStateOf`.
- Hacer que Rust llame a métodos Kotlin (callbacks) en la primera versión.
- Compartir `JNIEnv` entre hilos.
- Devolver punteros a memoria Rust que Kotlin libere o viceversa.

---

## 9. Librerías y herramientas necesarias

### 9.1 Runtime del motor

| Dependencia | Uso | Nota |
| --- | --- | --- |
| `jni` (0.21.x) | Bindings JNI | MIT/Apache-2.0; mantener versión fija. |
| `rustfft` o `realfft` | FFT | MIT/Apache-2.0; `realfft` para entrada real. |
| `thiserror` (opcional) | Errores | Se puede evitar para reducir tamaño. |
| `libm` (opcional) | `ln`, `cos`, etc. | En Android `std` ya enlaza libm. |

Evitar en el motor: `serde`, `tokio`, `rayon`, `regex`, `chrono`. Aumentan tamaño y superficie de ataque
sin necesidad.

### 9.2 Build y calidad

| Herramienta | Uso |
| --- | --- |
| `rustup` + toolchain 1.100.1 | Misma versión que el WebView de escritorio; fijar en CI. |
| `cargo-ndk` | Compilar para ABIs Android y colocar `.so` en `jniLibs`. |
| `cargo-bloat` | Analizar tamaño por crate/función. |
| `cargo-audit` | Vulnerabilidades conocidas. |
| `cargo-deny` | Licencias, duplicados, fuentes. |
| `cargo-fuzz` | Entradas inválidas en la frontera. |
| `llvm-tools` (`llvm-size`, `llvm-readelf`, `llvm-strip`, `llvm-objcopy`) | Tamaño, alineación, símbolos. |
| `ndk-stack` / `llvm-symbolizer` | Symbolication de tombstones. |
| `criterion` | Benchmarks de algoritmo en desktop. |
| `proptest` | Propiedades y paridad. |

### 9.3 Benchmarks Android

| Herramienta | Uso |
| --- | --- |
| AndroidX Benchmark (Macrobenchmark/Microbenchmark) | Latencia, frames, startup. |
| `simpleperf` | Perfil de CPU nativa en dispositivo. |
| Perfetto | Trazas de audio, hilos, jank. |
| `dumpsys meminfo`, `dumpsys batterystats`, `dumpsys media.audio_flinger` | RSS, energía, underruns. |
| JMH (JVM) | Comparación Kotlin/JVM en desktop; no sustituye ART. |

### 9.4 Licencias

La app es GPL-3.0. Las crates propuestas son MIT/Apache-2.0, compatibles. Aun así, `cargo deny` debe
verificar el árbol completo y generar un SBOM. No se deben añadir crates con licencias incompatibles ni
dependencias transitivas pesadas sin revisión.

---

## 10. Integración Gradle/NDK

### 10.1 Estructura propuesta

```text
native/
  metrolist-engine/
    Cargo.toml
    Cargo.lock
    rust-toolchain.toml
    src/
      lib.rs
      fingerprint.rs
      resample.rs
      jni_bridge.rs
      error.rs
    tests/
      parity.rs
      fuzz_inputs.rs
```

No se crea un módulo Gradle nuevo para el crate; se compila con una tarea cacheable, igual que
`BuildOpusJni`, y se publica en `jniLibs` generados.

### 10.2 Tarea Gradle

Esquema:

```kotlin
@CacheableTask
abstract class BuildRustJni : DefaultTask() {
    @get:InputDirectory abstract val crateDir: DirectoryProperty
    @get:Input abstract val abis: ListProperty<String>
    @get:Input abstract val rustToolchain: Property<String>
    @get:Input abstract val ndkVersion: Property<String>
    @get:Input abstract val minSdk: Property<Int>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun build() {
        // cargo ndk -p 24 -t arm64-v8a -t armeabi-v7a \
        //   -o <output> build --release --locked
    }
}
```

Puntos clave:

- **Cacheable**: entradas = fuentes del crate, `Cargo.lock`, toolchain, NDK, ABIs, `minSdk`. Si no cambia
  nada, no se recompila. Esto evita el problema que ya motivó `BuildOpusJni`.
- **Salida**: `<build>/rust-jniLibs/<abi>/libmetrolist_engine.so`.
- **Conexión**: `variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRustJni, ...)`.
- **Dependencia**: las tareas de ensamblado deben depender de `buildRustJni`; el plugin de Android lo
  hace al registrar la fuente generada.
- **Reproducibilidad**: `--locked`, `RUSTFLAGS` fijos, `SOURCE_DATE_EPOCH` si se quiere reproducibilidad
  bit a bit (opcional).

### 10.3 Enlazadores y NDK

Con `cargo-ndk` no hace falta configurar enlaces a mano. Si se prefiere no añadir la herramienta:

```bash
NDK=$ANDROID_SDK_ROOT/ndk/30.0.16248370
TOOLCHAIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$TOOLCHAIN/aarch64-linux-android24-clang
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER=$TOOLCHAIN/armv7a-linux-androideabi24-clang
export CC_aarch64_linux_android=$TOOLCHAIN/aarch64-linux-android24-clang
export AR_aarch64_linux_android=$TOOLCHAIN/llvm-ar
cargo build --release --target aarch64-linux-android
```

La ruta exacta del toolchain depende del host (Linux/macOS/Windows). En CI Linux es la habitual.
Documentar que `cargo-ndk` debe fijarse a una versión concreta para evitar cambios silenciosos.

### 10.4 Perfiles de compilación

Para el motor:

```toml
[profile.release]
opt-level = 3        # el DSP importa más que el tamaño; medir también "z"
lto = "fat"
codegen-units = 1
panic = "unwind"     # o "abort" si se valida que no hay pánicos
strip = "symbols"    # los símbolos van a un archivo aparte
```

`opt-level = "z"` reduce tamaño pero puede penalizar la FFT. La decisión debe basarse en el benchmark y
en el presupuesto de APK, no en una preferencia estética.

### 10.5 Símbolos y depuración

- Generar `.so` sin depurar y un `.debug` aparte:

```bash
llvm-objcopy --only-keep-debug libmetrolist_engine.so libmetrolist_engine.so.debug
llvm-strip --strip-debug --strip-unneeded libmetrolist_engine.so
```

- Empaquetar los `.debug` en el zip de símbolos nativos que ya produce el workflow
  (`metrolist-rust-native-debug-symbols.zip`), con la ruta `<abi>/libmetrolist_engine.so.debug`.
- `ndk-stack -sym <dir>` y `llvm-symbolizer` para tombstones.
- No incluir los `.debug` en el APK/AAB.

### 10.6 Empaquetado

- `androidApp/build.gradle.kts:375` usa `useLegacyPackaging = true`; las `.so` se comprimen y se extraen
  al instalar. Mantener el comportamiento actual para no cambiar el arranque sin medir.
- Considerar `keepDebugSymbols` solo si se quiere conservar símbolos en el APK; no es necesario si se
  publica el zip de símbolos.
- `ndk.debugSymbolLevel = "FULL"` (`:307`) aplica al build nativo de AGP/CMake; para Rust hay que hacer
  el stripping y el archivo de símbolos explícitamente.
- El APK es universal; un `.so` Rust solo ARM no carga en x86_64. El *fallback* cubre emuladores.

### 10.7 R8/ProGuard

R8 puede renombrar la clase que declara los métodos `native`, y entonces `RegisterNatives` o los símbolos
`Java_...` fallan. Añadir una regla de retención:

```proguard
-keep class com.metrolist.shared.nativebridge.NativeFingerprint { *; }
-keepclasseswithmembernames class * { native <methods>; }
```

Verificar el APK release con `apkanalyzer dex packages` o una prueba de humo que cargue la librería.
No confiar en que la regla por defecto de AGP lo cubra.

### 10.8 CI

Añadir al workflow (sin tocar releases):

1. `cargo fmt --check`
2. `cargo clippy --all-targets -- -D warnings`
3. `cargo test --locked`
4. `cargo audit` / `cargo deny check`
5. `cargo ndk ... build --release --locked` para `arm64-v8a` y `armeabi-v7a`
6. `llvm-size` y presupuesto de tamaño; fallar si se excede
7. `llvm-readelf -lW` para verificar alineación de 16 KB
8. Empaquetar símbolos y `.so` como artefactos del run

Caché:

- `~/.rustup/toolchains/1.100.1-*` (ya existe en `cache-rust-toolchain`).
- `~/.cargo/registry`, `~/.cargo/git`.
- `native/metrolist-engine/target`, con clave que incluya `Cargo.lock`, toolchain y NDK.

No ejecutar benchmarks de dispositivo en CI salvo que exista un runner con el hardware objetivo. Un
emulador x86_64 no representa al MediaTek de gama baja.

---

## 11. Compatibilidad de ABI

### 11.1 Targets

| ABI Android | Target Rust | Uso | ¿Se empaqueta? |
| --- | --- | --- | --- |
| `arm64-v8a` | `aarch64-linux-android` | Dispositivo objetivo principal | Sí |
| `armeabi-v7a` | `armv7-linux-androideabi` | Dispositivos ARM 32-bit soportados | Sí |
| `x86_64` | `x86_64-linux-android` | Emulador de desarrollo | No en release; sí en debug opcional |
| `x86` | `i686-linux-android` | No usado | No |

Se mantiene el soporte de las ABIs actuales; no se elimina ninguna. El objetivo principal es ARM64,
como pide el enunciado, pero el APK universal sigue incluyendo ARMv7.

### 11.2 Nivel de API

- `minSdk = 24` (`androidApp/build.gradle.kts:268`).
- Compilar con `ANDROID_PLATFORM=android-24` / `cargo ndk -p 24`.
- No usar APIs de NDK posteriores a 24 sin *runtime check*.
- Rust `std` para Android está disponible en los tres targets; no se necesita `no_std`.

### 11.3 Páginas de 16 KB

Android 15+ y `targetSdk 37` exigen compatibilidad con páginas de 16 KB en ARM64. No se debe asumir que
el linker de Rust ya lo hace. Verificar en el prototipo:

```bash
llvm-readelf -lW libmetrolist_engine.so | awk '$1 == "LOAD" { print $NF }'
```

Todas las cargas `LOAD` deben estar alineadas a `0x4000` (16 KB). Si no, añadir:

```text
-C link-arg=-Wl,-z,max-page-size=16384
-C link-arg=-Wl,-z,common-page-size=16384
```

También verificar el APK/AAB final con `zipalign -c -P 16 4` y las herramientas de Google. Este punto
es un **riesgo de bloqueo de publicación** si se pasa por alto.

### 11.4 NEON y ARMv7

- ARM64 tiene NEON obligatorio; `rustfft` puede usar SIMD en `aarch64`.
- ARMv7 puede no tener NEON en todos los dispositivos; usar compilación escalar o *runtime dispatch*.
  No compilar todo el crate con `+neon` asumiendo que existe.
- Validar en un ARMv7 real o emulador; no basta con ARM64.

### 11.5 Tamaño

Presupuesto inicial (no verificado):

- `.so` stripped: ≤ 400 KB por ABI para la huella; ≤ 700 KB si se añade EQ.
- Incremento del APK comprimido: ≤ 250 KB por ABI (estimación; medir con el reporte de tamaño).
- Si se excede, revisar dependencias, `opt-level`, LTO y `panic`.

El reporte de CI ya calcula tamaño de APK/AAB; añadir una sección de `.so` por ABI y comparar contra el
presupuesto. No fusionar si el tamaño crece sin beneficio medido.

### 11.6 Carga y *fallback*

```kotlin
val nativeAvailable = runCatching {
    System.loadLibrary("metrolist_engine")
}.isSuccess
```

- Si la `.so` no existe para la ABI actual (x86_64 en emulador), `loadLibrary` falla y se usa Kotlin.
- Si la `.so` existe pero el símbolo/versión no coincide, `isAvailable` debe ser false y no crashear.
- La app nunca debe fallar al arrancar por el motor nativo.

### 11.7 Ofuscación

Ver sección 10.7. Añadir la regla y una prueba de humo en release. Un fallo aquí es un
`UnsatisfiedLinkError` en producción que el *fallback* puede ocultar, pero que invalida el motor.

---

## 12. Estrategia de benchmarks

### 12.1 Objetivo

Demostrar, con el mismo dispositivo y las mismas entradas, si el motor nativo mejora latencia, CPU,
memoria o energía **sin cambiar el resultado funcional**. Si no mejora, se descarta.

### 12.2 Fases

#### Fase 0 — Algoritmo en desktop

- Implementar la misma entrada/salida en Kotlin/JVM y Rust.
- Benchmark con JMH (Kotlin) y Criterion (Rust) sobre:
  - 1.000 clips sintéticos de 12 s (tonos, ruido, silencio, barridos),
  - 100 clips reales (si se dispone de ellos con permiso),
  - tamaños de 1 s, 3 s, 6 s y 12 s.
- Medir ns/op, p50/p95/p99, asignaciones (JMH `-prof gc`), RSS.
- **No** extrapolar estos números a Android: ART, JIT, NEON y el Gobernador de CPU cambian el resultado.
  Solo sirve para detectar si el algoritmo Rust es competitivo y para ajustar la implementación.

#### Fase 1 — Microbenchmark en dispositivo

- Un test instrumentado o una pantalla de desarrollo (no producción) que ejecute:
  - Kotlin actual vs Rust, alternando orden, con calentamiento.
  - 100 iteraciones por caso, 5 repeticiones.
- Medir:
  - latencia de `fingerprint` (ms) p50/p95/p99,
  - CPU time (`/proc/self/stat` utime+stime) antes/después,
  - RSS (`Debug.MemoryInfo`, `dumpsys meminfo`),
  - asignaciones si se puede (ART `Debug.startAllocCounting` está deprecado; usar Perfetto/heap profiler),
  - temperatura (`dumpsys thermalservice`) antes/después.
- Criterio de paridad: firma idéntica en el 100% del corpus; si no, no continuar.

#### Fase 2 — Flujo real de reconocimiento

- Medir desde el final de la grabación hasta tener la firma, con red excluida.
- 20 ejecuciones, mismo dispositivo, misma orientación, misma temperatura inicial, modo avión para
  eliminar red/telemetría.
- Comparar Kotlin vs Rust con la bandera de configuración.
- Medir también el flujo completo (incluida red) solo como contexto, no como criterio principal.

#### Fase 3 — Macrobenchmark de app (si aplica)

- Añadir un módulo `benchmark` real (hoy solo existe `androidApp/src/benchmark/AndroidManifest.xml`).
- `CompilationMode.None` y `CompilationMode.Full`, `StartupTimingMetric`, `FrameTimingMetric`,
  `TraceSectionMetric`.
- Escenario: abrir reconocimiento, procesar un clip pregrabado, mostrar resultado.
- Repetir 10 veces; comparar distribuciones, no solo medias.

### 12.3 Métricas y unidades

| Métrica | Cómo | Éxito |
| --- | --- | --- |
| Latencia de firma | `System.nanoTime` alrededor de la llamada | p95 nativo ≤ 0.7× p95 Kotlin |
| CPU | utime+stime del proceso | ≤ 0.8× por operación |
| RSS pico | `dumpsys meminfo` / `Debug.MemoryInfo` | incremento ≤ 2 MB |
| Asignaciones Java | Perfetto/heap profiler | reducción visible; no crítico |
| Energía | `dumpsys batterystats` delta en escenario controlado | no peor que Kotlin (margen 2%) |
| Underruns (si EQ) | `dumpsys media.audio_flinger`, `AudioTrack` | 0 nuevos |
| Tamaño | APK/AAB y `.so` | dentro del presupuesto |
| Paridad | firma/PCM | 100% / tolerancia 1 LSB |

### 12.4 Metodología estadística

- 5 repeticiones independientes por configuración; descartar la primera (calentamiento).
- Reportar mediana, IQR y p95; no solo la media.
- Aleatorizar el orden Kotlin/Rust para evitar sesgo térmico.
- Mismo nivel de batería (50–80%), misma temperatura inicial, brillo fijo, modo avión, sin otras apps.
- Guardar CSV crudos y el script de análisis; no publicar solo un porcentaje.
- Si la diferencia entre runs es mayor que la diferencia entre implementaciones, el resultado no es
  concluyente y no se fusiona.

### 12.5 Comandos de referencia

```bash
# Desktop
cargo bench --bench fingerprint
./gradlew :benchmark:jmh

# Android (ejemplo; requiere dispositivo)
./gradlew :androidApp:assembleBenchmark
adb install -r androidApp/build/outputs/apk/benchmark/androidApp-benchmark.apk
adb shell am instrument -w \
  -e class com.metrolist.benchmark.FingerprintBenchmark \
  com.metrolist.music.benchmark/androidx.benchmark.junit4.AndroidBenchmarkRunner

# Memoria / energía / audio
adb shell dumpsys meminfo com.metrolist.music
adb shell dumpsys batterystats --reset
# ... ejecutar escenario ...
adb shell dumpsys batterystats --charged com.metrolist.music
adb shell dumpsys media.audio_flinger | grep -i underrun
```

### 12.6 Puertas de decisión

| Puerta | Condición | Si falla |
| --- | --- | --- |
| G1 Paridad | Firma idéntica en 100% del corpus; sin crashes en entradas inválidas | No continuar |
| G2 Latencia | p95 nativo ≤ 0.7× Kotlin en dispositivo objetivo | No fusionar |
| G3 Memoria | RSS adicional ≤ 2 MB; sin fugas en 10k llamadas | No fusionar |
| G4 Tamaño | ≤ 400 KB/ABI stripped; APK dentro del presupuesto | Reducir o descartar |
| G5 Estabilidad | Sin crashes nativos en 1.000 reconocimientos; *fallback* probado | No fusionar |
| G6 Batería | Sin regresión > 2% en escenario controlado | No fusionar |

Si G2 no se cumple, el ejercicio se cierra y se documenta el resultado negativo. No se "ajusta" el
benchmark para que pase.

---

## 13. Riesgos y mitigaciones

| Riesgo | Prob. | Impacto | Mitigación |
| --- | --- | --- | --- |
| Rust no es más rápido por JNI/copias | Media | Alto | Prototipo por lote, medir antes de fusionar; aceptar no-go. |
| Divergencia de firma por FFT/redondeo | Media | Alto | Portar algoritmo exacto o comparar; vectores dorados; tolerancia solo si se valida. |
| Crash nativo (SIGSEGV/SIGABRT) | Media | Alto | Validar entradas, `catch_unwind`, *fallback*, fuzz, pruebas de estrés. |
| Fuga de memoria o handle | Baja | Medio | Ciclo de vida explícito, pruebas 10k, `dhat`, `close()` idempotente. |
| Glitches de audio (si EQ) | Alta | Alto | No empezar por EQ; buffers directos, sin locks/asignaciones, pruebas de underrun. |
| Aumento de APK | Media | Medio | `opt-level`, LTO, strip, presupuesto y reporte de tamaño. |
| 16 KB page size | Media | Bloqueante | Verificar `readelf`; linker args; `zipalign -P 16`. |
| R8 ofusca métodos nativos | Media | Alto | Regla `-keep`, `RegisterNatives`, prueba release. |
| Paridad Unicode (si búsqueda) | Alta | Alto | No migrar búsqueda; si se hace, corpus multilingüe y pruebas. |
| Toolchain/NDK rompe CI | Media | Medio | Pin de versiones, caché, job separado, documentación. |
| Mantenimiento de dos lenguajes | Alta | Medio | Crate pequeño, sin lógica de producto, propiedad clara, `cargo deny/audit`. |
| Seguridad de dependencias | Baja | Alto | `cargo audit`, `cargo deny`, SBOM, revisión de crates. |
| Medición no concluyente | Alta | Medio | Protocolo estadístico, dispositivo real, no fusionar sin G1–G6. |

---

## 14. Mantenimiento y operación

### 14.1 Propiedad y tamaño

- Un solo crate, idealmente < 2.000 líneas, sin lógica de negocio.
- Kotlin sigue siendo la fuente de verdad y la implementación de referencia.
- Documentar invariantes en `native/README.md`: formato de entrada, sample rate, endianness, rango,
  contrato de errores y ciclo de vida.
- Cualquier cambio de algoritmo debe actualizar los vectores dorados y el benchmark.

### 14.2 Toolchain

- Fijar Rust 1.100.1 (ya usado por el WebView) en `rust-toolchain.toml` o en la tarea de CI.
- Fijar `cargo-ndk` y NDK 30.0.16248370.
- Actualizar en un PR separado, con benchmarks y pruebas de paridad; no mezclar con cambios de producto.
- `Cargo.lock` versionado.

### 14.3 CI y caché

- Cachear toolchain, registry y `target`; invalidar por `Cargo.lock`/NDK/toolchain.
- Ejecutar `fmt`, `clippy`, `test`, `audit`, `deny`, build ARM y chequeo de tamaño/alineación.
- Guardar `.so`, `.debug` y reporte de tamaño como artefactos.
- No ejecutar benchmarks de dispositivo en CI estándar; usar un runner dedicado o un procedimiento manual
  documentado.

### 14.4 Observabilidad

- Contador de llamadas nativas, errores y *fallbacks* (sin datos personales).
- Integrar símbolos nativos en el sistema de crash reporting existente (Sentry ya está en el proyecto).
- Logcat con tag propio en errores; no loguear PCM ni firmas completas.
- Un *feature flag* permite desactivar el motor sin publicar otra versión.

### 14.5 Estrategia de salida

- El motor debe poder eliminarse en un PR: quitar la tarea Gradle, el crate y la llamada, y dejar Kotlin.
- No debe haber dependencias de Rust en `commonMain` ni en la UI.
- Si el benchmark falla, se documenta y se cierra la línea Rust sin dejar deuda.

---

## 15. Alternativas antes de Rust

| Alternativa | Qué resuelve | Por qué puede ser mejor |
| --- | --- | --- |
| H2.1 `derivedStateOf` por fila | Suscripciones globales de Compose | Sin dependencias, sin ABI, ataca la causa real. |
| H2.2 snapshot incremental | Copias O(n) de metadatos | Mantiene una sola fuente de verdad; medible. |
| Columna `searchText` normalizada | Normalización repetida en búsqueda | Una sola normalización por canción; SQL nativo. |
| FTS5/trigram o `LIKE` indexado | Escaneo de biblioteca | SQLite ya es nativo y está optimizado. |
| `android.media.audiofx.DynamicsProcessing` | EQ en API 28+ | API de plataforma, sin `.so` extra; evaluar paridad. |
| Mejoras Kotlin del EQ (`FloatArray`, sin allocs) | Coste por muestra | Menos riesgo que JNI en tiempo real. |
| C++ con el CMake existente | Reutilizar `BuildOpusJni` | Si solo es un DSP pequeño, puede ser más simple que añadir Cargo. |
| No hacer nada | Evitar regresiones | Si no se mide una ganancia, es la opción correcta. |

La propuesta no descarta Rust por preferencia: lo descarta donde no hay evidencia de que aporte y lo
propone donde el perfil de carga encaja.

---

## 16. Archivos que cambiaría el prototipo (solo tras autorización)

No se ha modificado ninguno.

**Nuevos:**

- `native/metrolist-engine/Cargo.toml`
- `native/metrolist-engine/Cargo.lock`
- `native/metrolist-engine/rust-toolchain.toml`
- `native/metrolist-engine/src/lib.rs`
- `native/metrolist-engine/src/fingerprint.rs`
- `native/metrolist-engine/src/resample.rs`
- `native/metrolist-engine/src/jni_bridge.rs`
- `native/metrolist-engine/src/error.rs`
- `native/metrolist-engine/tests/parity.rs`
- `native/metrolist-engine/benches/fingerprint.rs`
- `native/README.md`
- `scripts/build_rust_android.sh` (si no se usa solo Gradle)
- `shared/src/androidMain/kotlin/com/metrolist/shared/nativebridge/NativeFingerprint.android.kt`
  (o la ruta que decida el equipo; debe ser Android-only)

**Modificados (prototipo):**

- `androidApp/build.gradle.kts`: tarea `BuildRustJni`, `jniLibs` generados, símbolos, posible regla de
  empaquetado.
- `androidApp/src/main/kotlin/com/metrolist/android/recognition/MusicRecognitionService.kt`: llamada
  detrás de bandera, con *fallback*.
- `.github/workflows/android-optimized.yml`: pasos de Rust, tamaño, alineación y símbolos.
- `androidApp/proguard-rules.pro`: retención de la clase nativa.
- `reports/` (este documento y el resultado del prototipo).

**No se tocarían** en esta fase: `SongMetadataState`, `SongDao`, `LibraryViewModel`, `Models`,
`SearchNormalization`, `PlaylistSongSorting`, `ParametricEqualizer`, `AudioSpectrumMeter`, `opusDecoder`.

---

## 17. Estimación de esfuerzo (aproximada)

| Fase | Trabajo | Estimación |
| --- | --- | --- |
| H2.1 | Implementar y medir `derivedStateOf` por fila | 1–2 días + build/medición |
| Búsqueda Kotlin/SQL | Columna normalizada + consulta + benchmark | 2–4 días |
| Prototipo Rust huella | Crate, JNI, paridad, tests | 5–8 días |
| Banco Android | Test instrumentado, 5 runs, análisis | 2–3 días |
| Documento de resultados | CSV, conclusiones, go/no-go | 1 día |
| EQ (opcional) | Prototipo, audio QA, underruns | 10–15 días |

Estas estimaciones no incluyen el tiempo de espera de CI ni la disponibilidad del dispositivo. El
prototipo de huella es acotado; el EQ es un proyecto aparte.

---

## 18. Decisión solicitada

Se solicita una decisión explícita entre estas opciones:

**Opción A (recomendada):** no introducir Rust en metadatos, búsqueda, ordenación, cachés ni backups.
Priorizar H2.1 → H2.2 → precomputación de búsqueda, medir en el dispositivo objetivo y revisar Rust
solo si esas mejoras se estancan.

**Opción B (híbrida, condicionada):** aprobar además el **prototipo aislado de huella de audio** de la
sección 5, con *fallback* Kotlin, bandera desactivada por defecto y las puertas G1–G6. No se fusiona
hasta que el prototipo demuestre paridad y mejora en el dispositivo.

**Opción C:** aprobar directamente un prototipo de ecualizador Rust. No recomendada antes de descartar
`DynamicsProcessing`, mejoras Kotlin y el prototipo de huella; el riesgo de audio es alto.

**Opción D:** rechazar Rust por completo y cerrar la línea. Coherente si no hay acceso a dispositivo para
medir; evita deuda nativa.

Si se elige B o C, hace falta confirmar:

1. Acceso al dispositivo objetivo o a un runner con hardware comparable.
2. Autorización para crear el crate y la tarea Gradle **sin** tocar producción ni hacer commit/push.
3. Aceptación de que un resultado negativo (Rust no más rápido) cierra la línea sin fusionar.

No se ha creado el crate, no se ha modificado código de producción, no se han hecho commits ni push.
El único cambio local previo (`HiddenHomeItems.kt`, `HomeViewModel.kt`) sigue intacto.

---

## Apéndice A. Evidencia verificada (archivo:línea)

| Tema | Evidencia |
| --- | --- |
| Snapshot de metadatos | `shared/.../state/SongMetadataState.kt:36-44` (estructura), `:73-144` (`bind`), `:146-173` (`publish`), `:175-193` (`displayed`/`apply`), `:195-205` (`isInLibraryAsState`) |
| Consulta de metadatos | `shared/.../db/daos/SongDao.kt:811-831` (`songMetadataValues`), `:833-857` (`customMetadataCandidates`) |
| Búsqueda de biblioteca | `shared/.../db/daos/SongDao.kt:72-89` (`SongSearchRow`, matchers), `:430-439` (`librarySongSearchRows`) |
| Búsqueda offline | `shared/.../db/daos/SongDao.kt:388-428`; `shared/.../db/OfflineMedia.kt:99-130` |
| Normalización | `shared/.../utils/SearchNormalization.kt:13-22`, `:24-102`, `:104-105`; actuales JVM/iOS en `SearchNormalization.jvm.kt` e `.ios.kt` |
| Búsqueda en ViewModel | `shared/.../viewmodels/LibraryViewModel.kt:88`, `:266-305`, `:1318-1361` |
| Modelo/búsqueda de canción | `shared/.../model/Models.kt:22-61` (`SongItem`), `:66-75` (`matchesSongQuery`) |
| Orden/filtro de playlist | `shared/.../model/PlaylistSongSorting.kt:31-65`, `:100-104`, `:179-188` |
| Levenshtein de videos | `shared/.../api/musicvideo/MusicVideoMatcher.kt:17`, `:307`, `:334` |
| Levenshtein de letras | `shared/.../api/lyrics/MusicVideoLyricsRetimer.kt:650-693` |
| Jaro-Winkler de voz | `androidApp/.../playback/VoiceSearchMatcher.kt:109-176` |
| Ecualizador | `shared/.../equalizer/ParametricEqualizer.kt:23`, `:129-152`, `:184-217`, `:219` |
| Medidor de espectro | `shared/.../equalizer/AudioSpectrumMeter.kt:14-126`, `:232-266` |
| Huella de audio | `shared/.../recognition/ShazamSignatureGenerator.kt:19-284`; `RecognitionAudio.kt:7-40` |
| Llamada de reconocimiento | `androidApp/.../recognition/MusicRecognitionService.kt:110-145` |
| Procesador de audio | `androidApp/.../playback/EqualizerAudioProcessor.kt:55-104`; `SilenceSkippingSupport.kt:68-104` |
| Precedente nativo | `opusDecoder/build.gradle.kts:14`, `:138-159`; `opusDecoder/.../OpusLibrary.java:33-36` |
| Build Android | `androidApp/build.gradle.kts:254-269`, `:303-307`, `:363-385` |
| Versiones | `gradle/libs.versions.toml:2-3`, `:9-10` |
| Rust en CI | `.github/actions/cache-rust-toolchain/action.yml:14-21`; `.github/workflows/reusable-desktop-windows.yml:137-144` |
| ABIs en CI | `.github/workflows/android-optimized.yml:316` |

## Apéndice B. Contrato JNI mínimo (borrador, no implementado)

```kotlin
// Kotlin (Android-only)
internal object NativeFingerprint {
    init { System.loadLibrary("metrolist_engine") }
    external fun fingerprintPcm16(pcm: ShortArray, inputSampleRate: Int): String
    external fun engineVersion(): String
}
```

```rust
// Rust (borrador)
#[no_mangle]
pub extern "system" fn Java_com_metrolist_shared_nativebridge_NativeFingerprint_engineVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    env.new_string(env!("CARGO_PKG_VERSION")).unwrap().into_raw()
}
```

La versión definitiva debe usar `RegisterNatives` y `catch_unwind`; el código anterior solo ilustra
el contrato. No se ha compilado.

## Apéndice C. Glosario

- **JNI**: Java Native Interface; puente entre Kotlin/Java y código nativo.
- **cdylib**: crate Rust compilado como biblioteca dinámica cargable por `System.loadLibrary`.
- **ABI**: interfaz binaria; aquí, `arm64-v8a`, `armeabi-v7a`, `x86_64`.
- **FFT**: transformada rápida de Fourier; base de la huella de audio.
- **Huella**: firma compacta de una muestra de audio para reconocimiento.
- **Fallback**: implementación Kotlin usada si el motor nativo no está disponible o falla.
- **16 KB page size**: requisito de alineación de Android 15+ para apps con target reciente.
- **LTO**: link-time optimization; reduce tamaño/mejora código a costa de tiempo de build.
- **Underrun**: falta de datos de audio a tiempo; produce glitches.

---

### Nota final

Este documento no afirma ninguna mejora medida. Su valor es delimitar el problema, descartar los
candidatos que no cumplen los requisitos y dejar un protocolo verificable para el único candidato con
encaje técnico. La decisión de implementar corresponde al propietario del repositorio; hasta entonces,
no se crea código Rust ni se modifican rutas de producción.
