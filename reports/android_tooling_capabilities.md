# Capacidades de instrumentación Android desde Termux

Fecha: 2026-12-13
Dispositivo: HONOR NLA-LX3 (MT6769V/CB), Android 15, arm64-v8a, Termux sin root.
Objetivo: saber qué se puede medir de verdad desde este entorno y qué necesita ADB,
root o un equipo de desarrollo.

---

## 1. Resumen

| Grupo | Disponible aquí | Bloqueado |
| --- | --- | --- |
| Microbenchmarks puros (Kotlin/JVM, Rust, JNI vía JVM) | Sí | — |
| Análisis estático de APK/AAB (`unzip`, `readelf`, `llvm-strip`, hashes) | Sí | — |
| Compilación de la app (Gradle, SDK/NDK) | Solo en CI | Termux no tiene JDK 25 ni SDK |
| Perfetto / `simpleperf` / `dumpsys` / `batterystats` / `gfxinfo` | No | Permisos de shell/root o ADB |
| Macrobenchmark / Benchmark AndroidX | No | Requiere instrumentación en dispositivo |
| Android Studio Profiler | No | No aplica a Termux |

---

## 2. Sondas ejecutadas (evidencia)

```text
$ command -v dumpsys logcat am pm perfetto simpleperf top taskset strace
dumpsys    -
logcat     /data/data/com.termux/files/usr/bin/logcat
am         /data/data/com.termux/files/usr/bin/am
pm         /data/data/com.termux/files/usr/bin/pm
perfetto   -
simpleperf -
top        /data/data/com.termux/files/usr/bin/top
taskset    /data/data/com.termux/files/usr/bin/taskset
strace     -

$ /system/bin/dumpsys meminfo
Can't find service: meminfo

$ /system/bin/logcat -d -t 2
(sin salida: no hay acceso a los logs del sistema)

$ /system/bin/perfetto --version
Permission denied

$ /system/bin/simpleperf --version
failed to set system property security.perf_harden to 0.
Try using `adb shell setprop security.perf_harden 0` to allow profiling.

$ am start -a android.intent.action.VIEW
Starting: Intent { act=android.intent.action.VIEW }
(no tiene permisos para actuar sobre otras apps)
```

Conclusión: Termux puede lanzar los binarios del sistema, pero sin ADB/root no puede
leer estadísticas de la app, trazas del sistema ni perfiles de CPU.

---

## 3. Herramienta por herramienta

### Perfetto
- **Necesita:** `adb shell` o root para capturar trazas del sistema; la app no expone
  su propia captura.
- **Alternativa verificable:** instrumentación temporal en la app (trazas por
  operación con `Trace`) que luego se lean con ADB. No medible desde Termux.

### AndroidX Macrobenchmark
- **Necesita:** dispositivo/emulador conectado, `adb`, test APK y una app objetivo
  instalable. Es la herramienta correcta para cold/warm start, jank y frames.
- **Alternativa:** añadir un módulo `benchmark` y ejecutarlo en CI con emulador (x86_64,
  poco representativo del Helio G81) o desde un PC con el dispositivo real.

### AndroidX Benchmark (microbenchmark)
- **Necesita:** dispositivo/emulador + instrumentación.
- **Alternativa:** los benchmarks JVM de este repositorio
  (`ShazamSignatureBenchmarkTest`) miden CPU real del dispositivo en un proceso JVM,
  no en ART. Sirven para comparar algoritmos, no para jank.

### simpleperf
- **Necesita:** `adb shell setprop security.perf_harden 0` o root.
- **Alternativa:** el contador de asignaciones del binario Rust y `std::time::Instant`
  ya dan tiempo y memoria del motor; para perfiles de CPU nativos hace falta ADB.

### `dumpsys meminfo` / `gfxinfo` / `batterystats`
- **Necesita:** permiso de shell (`DUMP`) o root; desde la app solo se pueden leer sus
  propios datos.
- **Alternativa:** `Debug.MemoryInfo` dentro de la app, o Macrobenchmark con ADB.
  La batería **no** se puede afirmar sin `batterystats` y un escenario controlado.

### Android Studio Profiler
- **Necesita:** Android Studio en un PC, no Termux.
- **Alternativa:** ninguna equivalente local; usar ADB + Perfetto.

### Criterion (Rust)
- **Disponible:** sí, es una crate. No se añadió como dependencia; el binario
  `metrolist-fingerprint bench` ya reporta p50/p90/p95 y asignaciones con un allocator
  contador, sin dependencias extra.

---

## 4. Lo que sí se puede medir desde Termux

1. **Rust puro**: `cargo run --release --bin metrolist-fingerprint -- bench ...`.
2. **Kotlin puro**: `ShazamSignatureBenchmarkTest` vía Gradle en un equipo con SDK, o un
   arnés `kotlinc` con las fuentes reales.
3. **JNI real**: un `object` Kotlin equivalente cargado con `System.load` sobre la `.so`
   construida para Android, ejecutado en la JVM de Termux.
4. **Estática del APK**: ABIs, tamaño de cada `.so`, `LOAD` align, símbolos, hashes con
   `unzip`, `readelf`, `llvm-strip`, `sha256sum`.
5. **Búsqueda**: la normalización es código común puro y se puede medir aislada con las
   fuentes reales.

Todo lo demás (inicio, scroll, jank, frames, reproducción, memoria de la app, batería)
queda **pendiente** hasta disponer de ADB/root o de un módulo de benchmark ejecutado
desde un PC/CI con el dispositivo.

---

## 5. Procedimiento reproducible con ADB en el HONOR NLA-LX3

Todo esto se ejecuta desde un PC (o desde Termux si se instala `adb` y se conecta por
Wi-Fi); desde esta sesión de Termux sin ADB no se puede ejecutar.

### 5.1 Conectar

```bash
# En el dispositivo: Ajustes > Información > 7 toques en "Número de compilación",
# luego Depuración USB y/o Depuración inalámbrica (emparejar con código).
adb pair <IP>:<PUERTO_EMPAREJAMIENTO>      # solo inalámbrico
adb connect <IP>:5555
adb devices
adb shell getprop ro.product.model        # debe imprimir NLA-LX3
```

### 5.2 Instalar las dos aplicaciones

```bash
adb install -r metrolist-original.apk            # com.metrolist.music
adb install -r metrolist-rust-arm64.apk           # com.metrolist.music.rust

adb shell pm list packages | grep metrolist
adb shell dumpsys package com.metrolist.music      | grep -E 'userId=|dataDir='
adb shell dumpsys package com.metrolist.music.rust | grep -E 'userId=|dataDir='
# userId y dataDir deben ser distintos: confirma datos privados separados.
```

Si la firma debug cambia entre ejecuciones de CI, hay que desinstalar la variante Rust
antes de reinstalar; con un keystore dedicado en Secrets esto no ocurre.

### 5.3 Preparar el dispositivo

```bash
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell svc wifi disable; adb shell svc data disable   # escenarios locales
adb shell dumpsys thermalservice | head -20
adb shell dumpsys battery | grep -E 'level|temperature'
```

Misma batería (50–80 %), misma temperatura inicial, brillo fijo, sin otras apps.

### 5.4 Macrobenchmark

Requiere un módulo `benchmark` con `androidx.benchmark.macro` (el repo hoy solo tiene
`androidApp/src/benchmark/AndroidManifest.xml`).

```bash
./gradlew :benchmark:connectedBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.metrolist.benchmark.StartupBenchmark
```

Escenarios recomendados: `StartupTimingMetric` (cold/warm), `FrameTimingMetric` (scroll
de biblioteca y búsqueda), `TraceSectionMetric` (reconocimiento). Usar
`CompilationMode.None()` y `CompilationMode.Full()`, 10 iteraciones, y el mismo módulo
parametrizado con `targetPackage` para alternar `com.metrolist.music` y
`com.metrolist.music.rust`.

### 5.5 Perfetto

```bash
adb shell perfetto -o /data/misc/perfetto-traces/trace.perfetto-trace -t 20s \
  sched freq idle am wm gfx view binder_driver hal dalvik input res memory
adb pull /data/misc/perfetto-traces/trace.perfetto-trace .
# Analizar en https://ui.perfetto.dev o con trace_processor_shell.
```

Para jank de Compose, habilitar el tracing de Compose y buscar las secciones
`Recomposer:recompose` y `recompose`; para audio, `atrace` con `audio`.

### 5.6 dumpsys y batterystats

```bash
adb shell dumpsys meminfo com.metrolist.music.rust
adb shell dumpsys gfxinfo com.metrolist.music.rust framestats
adb shell dumpsys cpuinfo | grep -i metrolist
adb shell dumpsys batterystats --reset
# ... ejecutar el escenario 10 min ...
adb shell dumpsys batterystats --charged com.metrolist.music.rust
```

### 5.7 simpleperf

```bash
adb shell setprop security.perf_harden 0
adb shell simpleperf record -p "$(adb shell pidof com.metrolist.music.rust)" \
  --duration 20 -o /data/local/tmp/perf.data
adb pull /data/local/tmp/perf.data .
python3 "$ANDROID_NDK/simpleperf/simpleperf.py" report -i perf.data --symfs .
```

### 5.8 Protocolo de comparación

- 10 repeticiones por app y escenario, alternando A/B para repartir el efecto térmico.
- Reportar mediana, IQR, p50, p90 y p95; guardar CSV crudos y las trazas.
- Mismas condiciones (batería, temperatura, brillo, red, apps en segundo plano).
- No declarar mejora si la diferencia entre apps es menor que la variabilidad entre
  repeticiones de la misma app.
