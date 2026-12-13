# Línea base de rendimiento — Metrolist

Fecha de la auditoría: 2026-12-12
Repositorio: `~/metrolist-rust` (fork de `MetrolistGroup/Metrolist`)
Commit analizado: `e6d3deda9` (rama `main`, sin cambios locales)

---

## 1. Entorno de medición real disponible

| Elemento | Valor |
| --- | --- |
| Dispositivo | HONOR NLA-LX3 |
| SoC | MediaTek MT6769V/CB (familia Helio G81/G88) |
| CPU | 8 núcleos, `aarch64`, kernel 6.6.118-android15 |
| RAM total | 3,887,580 KiB (~3.7 GiB) |
| RAM disponible al inicio | ~1.3 GiB |
| Swap | 6,291,452 KiB (zram, no sustituye RAM física) |
| Android | 15 (SDK 35) |
| Paquete de la app | `com.metrolist.music` |
| Root | No (binario `su` es un stub de Termux) |
| JDK | No instalado (Termux ofrece OpenJDK 17/21) |
| Android SDK / NDK | No instalado |
| `dumpsys` / `adb` | No disponibles en el PATH; sin root no hay acceso a servicios del sistema |
| Termux:API | No instalado (`termux-battery-status` ausente) |

Este es un dispositivo representativo del objetivo (gama de entrada/media, MediaTek),
pero **el entorno Termux no permite ejecutar el perfilado ni compilar la app**. Por eso
esta línea base **no contiene mediciones inventadas**: documenta qué se puede medir, qué
no, y deja el protocolo listo para ejecutarse desde un PC con ADB o desde CI.

---

## 2. Bloqueos verificados

### 2.1 Compilación Android (Fase 8) — BLOQUEADA en este entorno

`build.gradle.kts` exige Java 25 exacto:

```kotlin
val minimumJavaVersion = Runtime.Version.parse("25.0.5.1")
require(Runtime.version().feature() == 25 && Runtime.version() >= minimumJavaVersion) { ... }
```

Además:

- Gradle 9.9.3 y AGP 9.5.3.
- `compileSdk`/`targetSdk` 37, `minSdk` 24, NDK declarado en el catálogo.
- `aapt2` de Google se distribuye para x86_64; en `aarch64` + Termux no hay toolchain soportado.

Conclusión: `./gradlew :androidApp:assembleDebug` **no puede ejecutarse aquí**. No se
modificarán Gradle, versiones ni dependencias para forzarlo (regla del proyecto y del
encargo). Alternativas válidas: CI del repositorio o una máquina de escritorio Linux/macOS
con JDK 25 y Android SDK 37.

### 2.2 Perfilado en el propio teléfono — BLOQUEADO sin ADB/root

`dumpsys meminfo`, `dumpsys batterystats`, `am start -W` y `dumpsys gfxinfo` requieren
ejecutar como `shell`. Sin root, Termux no puede acceder a esos servicios.

Alternativas, en orden de preferencia:

1. **ADB inalámbrico desde un PC** (misma red Wi-Fi, Depuración inalámbrica activada en
   Opciones de desarrollador). Es la vía recomendada.
2. **ADB inalámbrico contra el propio teléfono**: instalar `android-tools` en Termux y
   emparejar por Wi-Fi. Permite `adb shell dumpsys ...`, pero consume RAM y añade ruido;
   útil para capturas puntuales, no para medir el rendimiento de forma fiable.
3. **Perfetto en el dispositivo** (Grabación de sistema en Opciones de desarrollador):
   genera un trace sin PC; se analiza luego en `ui.perfetto.dev`.
4. **Android Studio Profiler** en un PC con la app instalada por ADB.

---

## 3. Escenarios reproducibles

Todos parten de una instalación limpia o de un estado conocido, brillo fijo, modo avión
desactivado, batería > 50 %, sin otras apps en primer plano y con la misma biblioteca.
Cada escenario se repite 3 veces y se registra la mediana.

| # | Escenario | Acción concreta | Métricas |
| --- | --- | --- | --- |
| 1 | Arranque en frío | Forzar parada; `am start -W`; esperar Home estable | Tiempo de arranque, PSS tras 10 s, frames perdidos |
| 2 | Abrir biblioteca | Pestaña Library, esperar carga | PSS, CPU 10 s, frames perdidos |
| 3 | Scroll de lista grande | 60 s de fling continuo en Tracks (≥ 1000 canciones) | jank %, frames perdidos, CPU, PSS |
| 4 | Entrar/salir de álbumes | 10 álbumes, ida y vuelta | PSS antes/después, objetos retenidos (heap dump) |
| 5 | Buscar | 10 búsquedas con teclado, borrar y repetir | CPU, latencia por consulta, peticiones de red |
| 6 | Reproducción 10 min | Pantalla apagada, audio en segundo plano | % batería/h, CPU del proceso, wakeups |
| 7 | Cambio rápido de canción | 30 saltos seguidos | CPU, picos de memoria, frames perdidos |
| 8 | Segundo plano sin reproducir | 10 min en background | CPU, wakeups, batería |
| 9 | Regreso tras 10 min | Volver a primer plano | Tiempo de reanudación, frames perdidos, PSS |

### Comandos de referencia (PC con ADB)

```bash
PKG=com.metrolist.music

# Arranque en frío
adb shell am force-stop $PKG
adb shell am start -W -n $PKG/.ui.MainActivity

# Memoria
adb shell dumpsys meminfo $PKG
adb shell dumpsys meminfo $PKG -d   # detalle de objetos

# Jank / frames
adb shell dumpsys gfxinfo $PKG reset
# ... ejecutar escenario ...
adb shell dumpsys gfxinfo $PKG

# Batería (requiere reiniciar la toma de datos para aislar la app)
adb shell dumpsys batterystats --reset
# ... ejecutar escenario ...
adb shell dumpsys batterystats $PKG

# CPU por proceso (top momentáneo)
adb shell top -b -n 1 -o PID,%CPU,RES,ARGS | grep $PKG

# Perfetto (trace de 20 s mientras se hace scroll)
adb shell perfetto -o /data/misc/perfetto-traces/metrolist.pftrace -t 20s \
  sched freq idle am wm gfx view binder_driver hal dalvik camera input res memory
adb pull /data/misc/perfetto-traces/metrolist.pftrace
```

Para Macrobenchmark se requiere compilar (bloqueado aquí). El módulo ya existe en
`androidApp/src/benchmark/`; cuando haya toolchain, los escenarios `Startup` y `Scroll`
pueden medir `frameTiming` y `startupTiming` de forma reproducible.

---

## 4. Resultados medidos

**Ninguno.** No se han ejecutado mediciones en este entorno y no se presentarán
estimaciones como resultados. La tabla siguiente queda como plantilla para la Fase 9.

| Métrica | Antes | Después | Método | Estado |
| --- | --- | --- | --- | --- |
| Arranque en frío (ms) | — | — | `am start -W` | Pendiente (requiere ADB) |
| PSS en reposo (MB) | — | — | `dumpsys meminfo` | Pendiente |
| PSS tras scroll (MB) | — | — | `dumpsys meminfo` | Pendiente |
| Jank durante scroll (%) | — | — | `dumpsys gfxinfo` / Perfetto | Pendiente |
| CPU en reproducción (%) | — | — | `top` / Perfetto | Pendiente |
| Batería en 10 min audio (%) | — | — | `batterystats` | Pendiente |
| Wakeups en background | — | — | Perfetto / `batterystats` | Pendiente |

---

## 5. Qué sí se puede verificar sin dispositivo

- Análisis estático del código (Fase 1).
- Conteo de recomposiciones y de allocations solo con build de debug + Layout Inspector
  o el Compose compiler report; ambos requieren toolchain (bloqueada).
- Revisión de consultas SQL y de índices leyendo el esquema Room.
- `git diff --check` y ktlint sobre los archivos tocados, si se instala ktlint (no
  incluido en Termux por defecto).

Toda mejora que no se pueda medir en estas condiciones se reportará como **esperada o no
verificada**, nunca como verificada.
