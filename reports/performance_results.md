# Resultados de rendimiento — Metrolist

Fecha: 2026-12-12
Commit base: `e6d3deda9` (rama `main`, sin commits nuevos)
Cambios locales: 1 optimización aplicada + 3 informes en `reports/`
Entorno: Termux/Android, sin JDK 25, sin Android SDK/NDK, sin `adb` ni `dumpsys`.

---

## 1. Resumen

Se completó la auditoría estática y la línea base. Se aplicó **una** optimización
de bajo riesgo en el camino de Home: evitar el filtrado y las asignaciones de
listas completas cuando no hay elementos ocultos (el caso por defecto). No se
modificó ningún otro comportamiento, dependencia, versión ni archivo ajeno.

No se ha podido compilar ni medir en dispositivo. Por tanto:

- **Verificado:** el diff es limpio (`git diff --check`), el cambio es
  semánticamente equivalente y elimina trabajo demostrable por lectura.
- **Esperado:** menos asignaciones y menos trabajo O(n) por emisión de estado de
  Home.
- **No verificado:** cualquier cifra de ms, MB, frames o batería. No se afirma
  ninguna mejora medida.

---

## 2. Optimización aplicada

### Problema

`HomeViewModel.uiState` (`HomeViewModel.kt:267-280`) combina el estado de Home
con los álbumes guardados y el filtro de elementos ocultos. En **cada** emisión:

- `withLibraryMusicAlbumsOnly(...)` recorre todas las secciones.
- `withoutHiddenHomeItems(...)` (`:2770`) filtra unas 15 listas y secciones.
- `HomeContentFilter.filterItems` (`HiddenHomeItems.kt:87`) usaba
  `items.filterNot`, que **siempre asigna una lista nueva**, aunque no se oculte
  nada.
- `stateIn(..., SharingStarted.Eagerly, ...)` mantiene el flujo activo aunque
  Home no esté en pantalla.

Con el filtro vacío (configuración por defecto: sin artistas/pódcasts ocultos),
todo ese trabajo producía copias idénticas.

### Cambio

1. `HomeContentFilter` expone `isEmpty` (sin artistas ni pódcasts ocultos).
2. `filterItems` devuelve la lista original si el filtro está vacío.
3. `filterSections` devuelve la lista original si el filtro está vacío.
4. `withoutHiddenHomeItems` devuelve `this` cuando `filter.isEmpty`, sin ejecutar
   el `copy(...)` completo.

El valor resultante es el mismo en todos los casos. No cambia la UI, el orden,
los elementos visibles ni el comportamiento del filtro cuando sí hay elementos
ocultos.

### Archivos y diff

```
shared/src/commonMain/kotlin/com/metrolist/shared/settings/HiddenHomeItems.kt
shared/src/commonMain/kotlin/com/metrolist/shared/viewmodels/HomeViewModel.kt
```

```diff
@@ class HomeContentFilter
     private val podcastIds =
         items.filter { it.type == HiddenLibraryItemType.PODCAST }.mapTo(mutableSetOf()) { it.id.removePrefix("VL") }
 
+    val isEmpty: Boolean = artistIds.isEmpty() && podcastIds.isEmpty()
+
     private fun hidesArtist(artist: ArtistTiny?): Boolean =
@@
-    fun <T : YTItem> filterItems(items: List<T>): List<T> = items.filterNot(::hides)
+    fun <T : YTItem> filterItems(items: List<T>): List<T> {
+        if (isEmpty) return items
+        return items.filterNot(::hides)
+    }
 
-    fun filterSections(sections: List<HomeSection>): List<HomeSection> =
-        sections.mapNotNull { section ->
+    fun filterSections(sections: List<HomeSection>): List<HomeSection> {
+        if (isEmpty) return sections
+        return sections.mapNotNull { section ->
@@
             val items = filterItems(section.items)
             if (items.isEmpty() && section.continuation == null) null else section.copy(items = items)
         }
+    }
 }
```

```diff
@@ internal fun HomeViewModel.HomeUiState.withoutHiddenHomeItems(...)
-internal fun HomeViewModel.HomeUiState.withoutHiddenHomeItems(filter: HomeContentFilter): HomeViewModel.HomeUiState =
-    copy(
+internal fun HomeViewModel.HomeUiState.withoutHiddenHomeItems(filter: HomeContentFilter): HomeViewModel.HomeUiState {
+    // Nothing hidden: the filter would only copy every list in the home feed unchanged.
+    if (filter.isEmpty) return this
+    return copy(
@@
         sections = filter.filterSections(sections),
     )
+}
```

Estadísticas: 2 archivos, +15 / −5 líneas.

---

## 3. Verificación realizada

| Comprobación | Resultado |
| --- | --- |
| `git status` antes de editar | Limpio salvo `reports/` sin seguimiento |
| `git diff --check` | OK (sin espacios ni conflictos) |
| Revisión de call sites de `filterItems`/`filterSections` | Todos en `HomeViewModel`; no dependen de recibir una copia nueva |
| Equivalencia semántica | El valor devuelto es igual; solo cambia la identidad de listas/estado cuando no hay nada que filtrar |
| `ktlint --format` | No ejecutado: `ktlint` no está instalado en Termux |
| Build (`:androidApp:assembleDebug`) | No ejecutado: falta JDK 25 + Android SDK/NDK |
| Lint | No ejecutado: mismo bloqueo |
| Perfilado en dispositivo | No ejecutado: sin `adb`/`dumpsys`/root |
| Tests | No se añadieron (AGENTS.md no los permite para UI/rendimiento) |

---

## 4. Estado de cada afirmación

| Afirmación | Estado |
| --- | --- |
| El filtro vacío ya no recorre ni copia listas del feed | **Verificado por lectura** |
| El resultado visible de Home es idéntico | **Verificado por lectura** (mismo valor; `copy` con listas iguales) |
| Menos allocations por emisión de Home | **Esperado** (no medido) |
| Menos jank o menos uso de CPU/batería | **No verificado** |
| H2/H3 (suscripciones por fila, mapas de metadatos) mejoran algo | **No implementado** |
| Rust/opusDecoder debe cambiarse | **No**: sin evidencia ni medición |

---

## 5. Cómo medir cuando haya toolchain

Con JDK 25, SDK 37 y un dispositivo por ADB:

```bash
# 1. Compilar
./gradlew :androidApp:assembleDebug

# 2. Instalar
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk

# 3. Línea base de Home (repetir 3 veces)
adb shell am force-stop com.metrolist.music.debug
adb shell am start -W -n com.metrolist.music.debug/com.metrolist.android.ui.MainActivity
adb shell dumpsys gfxinfo com.metrolist.music.debug reset
# ... scroll 60 s en Home ...
adb shell dumpsys gfxinfo com.metrolist.music.debug

# 4. Allocations (Android Studio Profiler o Perfetto)
#    Grabar 20 s con scroll de Home y comparar contra el build sin el cambio.

# 5. Batería en reproducción (pantalla apagada)
adb shell dumpsys batterystats --reset
# ... 10 min reproduciendo ...
adb shell dumpsys batterystats com.metrolist.music.debug
```

Para una comparación justa: mismo dispositivo, misma biblioteca, mismo brillo,
misma temperatura inicial y mismas condiciones de red. Registrar la mediana de 3
repeticiones.

---

## 6. Reversión

El cambio es local y reversible sin conflictos:

```bash
cd ~/metrolist-rust
git checkout -- shared/src/commonMain/kotlin/com/metrolist/shared/settings/HiddenHomeItems.kt \
                shared/src/commonMain/kotlin/com/metrolist/shared/viewmodels/HomeViewModel.kt
```

---

## 7. Siguientes pasos sugeridos

1. **H2** del informe de auditoría: subir la lectura de `likedSongIds`,
   `dislikedSongIds` y metadatos al nivel de lista y pasar estado resuelto a cada
   fila. Es el cambio con más potencial de jank en gama baja, pero requiere build
   y revisión amplia.
2. **H3**: actualizar los mapas de `SongMetadataState` de forma incremental.
3. **H1 resto**: memoizar el filtrado por `stateRevision` y evaluar
   `WhileSubscribed` para Home.
4. Medir todo con Macrobenchmark/Perfetto antes de declarar cualquier mejora.

Nada de esto se ha implementado todavía.

---

## 8. Actualización 2026-12-12: H2.1 y H2.2 parciales implementadas

La sección 7 anterior decía que H2 no estaba implementado. Esta actualización la
sustituye parcialmente. **No se ha hecho commit ni push**; los cambios están en el árbol
de trabajo.

### 8.1 Cambios

| Archivo | Cambio | Problema que ataca |
| --- | --- | --- |
| `shared/.../ui/components/SongState.kt` | `isLikedAsState` e `isDislikedAsState` leen los `State` dentro de `derivedStateOf` por fila | Cada emisión de favoritos/preview recomponía todas las filas compuestas |
| `shared/.../state/SongMetadataState.kt` | `displayed` e `isInLibraryAsState` derivan por fila; `publish` no emite ni copia el mapa si el valor no cambió; la fusión del snapshot evita copiar todas las entradas cuando no se eliminó ninguna | Suscripción de cada fila al snapshot global; revisiones y copias espurias |
| `shared/.../utils/SearchNormalization.kt` | Caché FIFO acotada (2048 entradas, cadenas ≤256) dentro de `containsNormalized` | Re-normalizar los mismos títulos/artistas en cada tecla |
| `shared/.../viewmodels/LibraryViewModel.kt` | La clave de orden (`lowercase`) se calcula una vez por fila, no por comparación | O(m log m) asignaciones de cadenas al ordenar resultados |

Se añadió `SearchNormalizationCacheTest` (commonTest): tras 3000 entradas (evicción),
`containsNormalized` coincide con `normalizeForSearch().contains(...)` en Unicode variado.

### 8.2 Qué se conserva

- Misma API pública de `SongMetadataState`; `revision` sigue emitiéndose cuando hay
  cambios reales.
- Mismo orden de resultados de búsqueda (clave primaria y desempate por `id`).
- Mismo texto normalizado; la caché solo memoiza una función pura.
- H2.2 completo (reconstrucción incremental de los mapas de duración/membresía con
  estructura persistente, recarga acotada de `SONGS` en `LibraryViewModel`, estado
  resuelto en ViewModel) **no** se implementó: es el cambio de mayor riesgo y requiere
  medición en dispositivo.

### 8.3 Medición

No medida. No hay build Android ni acceso a la app en este entorno, y los cambios son de
recomposición/asignaciones, no de algoritmo puro. Los números de Rust de
`reports/rust_benchmark.md` no aplican a estos cambios.

Esperado (no verificado):

- Menos recomposiciones de filas no afectadas cuando cambia un favorito o un metadato.
- Menos asignaciones por tecla en búsqueda de biblioteca.
- Menos asignaciones al ordenar resultados.

### 8.4 Cómo medir en dispositivo

1. Build release/benchmark antes y después.
2. Macrobenchmark de scroll de biblioteca y de búsqueda con 1k/10k canciones.
3. Perfetto: tiempo en `recomposition`, número de recomposiciones por frame y
   asignaciones del hilo principal.
4. Repetir 5 veces, misma batería/temperatura, y comparar medianas y p95.

### 8.5 Reversión

Cada cambio es independiente:

```bash
git checkout -- shared/src/commonMain/kotlin/com/metrolist/shared/ui/components/SongState.kt
git checkout -- shared/src/commonMain/kotlin/com/metrolist/shared/state/SongMetadataState.kt
git checkout -- shared/src/commonMain/kotlin/com/metrolist/shared/utils/SearchNormalization.kt
git checkout -- shared/src/commonMain/kotlin/com/metrolist/shared/viewmodels/LibraryViewModel.kt
```

La optimización previa de `HiddenHomeItems.kt` y `HomeViewModel.kt` sigue intacta.
