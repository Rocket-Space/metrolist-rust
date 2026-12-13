# Análisis de tamaño del build — Android

Fecha: 2026-12-12
Repositorio: `~/metrolist-rust` (fork de `MetrolistGroup/Metrolist`)
Commit base: `e6d3deda9` (rama `main`)
Alcance: Fase 10 — build optimizado de APK/AAB en GitHub Actions.

Este documento analiza la configuración de release y el pipeline que mide el tamaño. **No contiene tamaños medidos**: en este entorno no hay JDK 25, Android SDK/NDK ni un runner de GitHub Actions, así que no se ejecutó ningún build. Los números reales los produce cada ejecución del workflow y quedan en `SIZE-REPORT.md`, dentro del artefacto.

## 1. Resumen

Verificado de forma estática:

- El build type `release` ya tiene R8 (`isMinifyEnabled = true`) y resource shrinking (`isShrinkResources = true`).
- AGP 9.x activa optimized resource shrinking por defecto; no hace falta una propiedad extra.
- El APK se publica como universal, con `arm64-v8a` y `armeabi-v7a` para el decodificador Opus.
- El workflow recompone el APK con `zipalign -z 4` y lo firma después, igual que el release oficial.
- El workflow recoge mapping de R8, badging de `aapt2`, análisis de `apkanalyzer`, estimación de `bundletool` y checksums SHA-256.

No verificado en este entorno: tamaño final del APK/AAB, ahorro real de `zipalign -z`, tamaño de descarga estimado por `bundletool`, presencia de un ZIP de símbolos nativos y cualquier comparación contra una release anterior.

## 2. Configuración de release verificada

| Aspecto | Valor | Evidencia |
| --- | --- | --- |
| Minificación R8 | Activa | `androidApp/build.gradle.kts:305` |
| Resource shrinking | Activo | `androidApp/build.gradle.kts:306` |
| Reglas R8 | `proguard-android-optimize.txt` + `proguard-rules.pro` | `androidApp/build.gradle.kts:309-312` |
| Ofuscación | Desactivada (`-dontobfuscate`) | `androidApp/proguard-rules.pro:7` |
| Nombres y líneas | `SourceFile,LineNumberTable` conservados | `androidApp/proguard-rules.pro:3` |
| Símbolos nativos | `ndk.debugSymbolLevel = "FULL"` | `androidApp/build.gradle.kts:307` |
| Librerías nativas | Comprimidas (`useLegacyPackaging = true`) | `androidApp/build.gradle.kts:375` |
| Librerías excluidas del strip | `libopusV2JNI`, Sentry, datastore, graphics path | `androidApp/build.gradle.kts:376-383` |
| DEX | Comprimido (`dex.useLegacyPackaging = true`) | `androidApp/build.gradle.kts:363` |
| Split de idioma del AAB | Desactivado | `androidApp/build.gradle.kts:260-264` |
| APK | Universal, sin splits | `docs/development.md:37` |
| Colector de APK | Rechaza filtros y exige un único APK | `scripts/collect_android_apks.py` |

Toolchain del build: AGP 9.5.3, Gradle 9.9.3, Kotlin 2.5.0, JDK 25 (Adoptium), `compileSdk` 37.2, `targetSdk` 37, `minSdk` 24, NDK 30.0.16248370 y CMake 4.1.2 (`gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties`, `opusDecoder/build.gradle.kts`).

## 3. Artefactos que produce el workflow

`SIZE-REPORT.md` incluye una tabla con bytes, tamaño legible y SHA-256 de cada archivo presente en `dist/`. Los artefactos son:

| Archivo | Contenido |
| --- | --- |
| `metrolist-rust-release.apk` | APK universal, firmado solo si hay secretos |
| `metrolist-rust-release-unsigned.apk` | APK universal sin firmar cuando no hay secretos |
| `metrolist-rust-release.aab` | App Bundle, firmado con `jarsigner` solo si hay secretos |
| `metrolist-rust-mapping.txt` | Mapping de R8 para `retrace` |
| `metrolist-rust-resources.txt` | Informe de resource shrinking, si AGP lo emite |
| `metrolist-rust-native-debug-symbols.zip` | Símbolos nativos, solo si AGP los emite como ZIP |
| `aapt2-badging.txt` | `applicationId`, versión, SDK y ABIs del APK |
| `apkanalyzer-*.txt` | Tamaño de archivo, descarga estimada y resumen del APK |
| `bundletool-size.txt` | Descarga estimada por configuración desde el AAB |
| `apk-signature.txt`, `aab-signature.txt` | Resultado de verificación o aviso de “sin firmar” |
| `size-steps.txt` | Bytes antes/después de `zipalign -z 4` |
| `BUILD-INFO.txt` | Repositorio, commit, run, versión, toolchain y ABIs |
| `SHA256SUMS` | Checksums de todos los archivos anteriores |

El workflow no recompone ni vuelve a firmar el AAB fuera de Gradle; el APK sí se recompone antes de firmarlo. Esa diferencia queda registrada en `size-steps.txt` y en `SIZE-REPORT.md`.

## 4. Evaluación de splits por ABI

| Opción | Estado | Motivo |
| --- | --- | --- |
| APK universal único | Sí, es el contrato actual | `docs/development.md:37`; el updater instala un solo APK; `scripts/collect_android_apks.py` rechaza salidas filtradas |
| Splits de ABI de Gradle (`splits.abi`) | No | Rompería el contrato de un APK único y requeriría cambios de updater, colector y publicación |
| Splits generados desde el AAB | Sí, a cargo de Play/bundletool | El `bundle` solo desactiva el split de idioma (`androidApp/build.gradle.kts:260-264`) |
| Opus para x86/x86_64 | No | Solo se compilan ABIs ARM (`opusDecoder/build.gradle.kts:13-14`); x86 usa el decodificador de plataforma |

El APK universal contiene `lib/arm64-v8a/libopusV2JNI.so` y `lib/armeabi-v7a/libopusV2JNI.so`. Otras dependencias nativas pueden añadir ABIs; `aapt2-badging.txt` muestra la lista real. El informe falla si falta `libopusV2JNI.so` en alguna de las dos ABIs ARM.

Si en el futuro se quieren APK por ABI, hay que hacerlo como un cambio separado: `splits.abi`, ajuste del updater, un colector que acepte varios APK y publicación de los cuatro archivos. No se hizo aquí porque cambiaría el comportamiento de distribución.

## 5. Símbolos nativos y R8

- R8 genera `mapping.txt`; se sube como `metrolist-rust-mapping.txt` y sirve para `retrace` (las líneas se optimizan, los nombres se conservan).
- `ndk.debugSymbolLevel = "FULL"` hace que AGP incluya símbolos nativos. El workflow copia `native-debug-symbols.zip` **solo si existe** en `androidApp/build/outputs/native-debug-symbols/release/`; no inventa el archivo.
- No se verificó dentro de este entorno si el APK contiene tablas `.debug_*` en sus `.so`. Esa comprobación requiere el build real.
- El APK universal no se divide; por tanto, el tamaño incluye todas las librerías nativas de las ABIs empaquetadas.

## 6. Recursos gráficos

- `isShrinkResources = true` elimina recursos no referenciados; AGP 9 usa optimized resource shrinking por defecto.
- El APK universal contiene todas las densidades y todos los idiomas empaquetados. `SIZE-REPORT.md` desglosa `res/` y `assets/` por bytes comprimidos, de modo que el efecto real se ve en cada build.
- `vectorDrawables.useSupportLibrary = true` permite vectores en API 24; no se añadieron ni quitaron recursos.
- El AAB permite que Play genere splits de densidad e idioma además de ABI. El APK universal no.

## 7. Tamaño del AAB frente al tamaño instalado

El tamaño del AAB **no** es lo que descarga un dispositivo. El AAB contiene todas las ABIs, densidades e idiomas que Play dividirá. Para medirlo:

1. `apkanalyzer apk download-size` sobre el APK universal: estimación de descarga del APK.
2. `bundletool get-size total --apks=... --dimensions=ALL` sobre el APK set generado desde el AAB: mínimo/máximo por configuración.
3. En un dispositivo: `adb shell du -sh /data/app/<paquete>-*` o el tamaño de “Almacenamiento” en Ajustes.

El workflow ejecuta las dos primeras y escribe `apkanalyzer-*.txt` y `bundletool-size.txt`. El APK set de `bundletool` se firma con una clave de depuración **solo para medir** y no se sube. La tercera no se ejecutó: no hay dispositivo ni `adb` en este entorno.

## 8. Cómo obtener la medición real

1. Ejecutar `Android Optimized Build` con `workflow_dispatch` (`run_checks` y `upload_artifacts` activos).
2. Descargar el artefacto `metrolist-rust-android-<versión>-<run>`.
3. Leer `SIZE-REPORT.md` y verificar `sha256sum -c SHA256SUMS`.
4. Para comparar contra una release anterior, ejecutar el mismo workflow sobre el commit anterior y comparar la tabla de artefactos y `SHA256SUMS`. El repositorio no guarda APKs antiguos, así que no hay una línea base local.

## 9. Estado de verificación

| Afirmación | Estado |
| --- | --- |
| R8 y resource shrinking activos | Verificado en configuración |
| APK universal con dos ABIs ARM para Opus | Verificado en configuración; el workflow lo comprueba en el artefacto |
| `zipalign -z 4` antes de firmar | Verificado en el workflow; ahorro real no medido |
| Splits de ABI deshabilitados en APK | Verificado en documentación y colector |
| Tamaño final del APK/AAB | No medido; lo produce el CI |
| Tamaño de descarga por `bundletool` | No medido; el CI lo estima |
| Símbolos nativos en el APK | No verificado |
| Ganancia de rendimiento | Fuera de alcance de este documento |

## 10. Limitaciones

- Sin runner ni toolchain Android en este entorno, todo el análisis de tamaño es estático hasta la primera ejecución del workflow.
- `bundletool` se descarga en el runner con SHA-256 fijado; si la descarga falla, el paso es `continue-on-error` y el informe indica que no hay estimación.
- `apkanalyzer` también es opcional: si no está disponible, el paso no invalida el build.
- No se declara ninguna reducción porcentual sin comparar dos builds del mismo commit o contra una release anterior.
