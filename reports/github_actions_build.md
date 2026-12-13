# Build de Android en GitHub Actions

Fecha: 2026-12-12
Workflow: `.github/workflows/android-optimized.yml`
Repositorio: `Rocket-Space/metrolist-rust` (fork)
Script de informe: `scripts/android_release_report.py`

## 1. Qué hace

El workflow construye un **APK universal de release** y un **AAB**, ejecuta las comprobaciones de Android y publica los paquetes como artefactos del run. No crea releases, no sube tags, no publica en Play y no modifica versión, `applicationId` ni firma.

Se apoya en dos acciones compuestas ya existentes en el repositorio:

- `.github/actions/prepare-ci-gradle`: instala JDK 25, configura Gradle y sus cachés.
- `.github/actions/prepare-android-signing`: materializa el keystore solo si hay secretos; nunca lo sube.

El workflow es autocontenido: no reutiliza `reusable-android-build.yml` ni cambia los workflows oficiales.

## 2. Disparadores

| Evento | Cuándo | Checks | Build |
| --- | --- | --- | --- |
| `workflow_dispatch` | Manual | Según `run_checks` (por defecto `true`) | Sí |
| `push` a `main` | Cada push | Sí | Sí |
| `pull_request` a `main` | Abierto, sincronizado, reabierto o listo para revisión; solo rutas Android/Gradle | Sí | Sí (salvo borrador) |

Entradas manuales:

- `run_checks`: ejecuta `lintDebug`, tests unitarios, tests host de `shared` y `ktlintCheck`.
- `upload_artifacts`: sube APK, AAB, mapping, símbolos e informes.

`pull_request` filtra rutas para no gastar minutos en cambios de documentación. `push` a `main` no filtra: cualquier push construye.

## 3. Permisos, concurrencia y runners

- `permissions: contents: read`. Los artefactos usan el token interno del run, no permisos de escritura del repositorio.
- `concurrency`: cancela runs anteriores del mismo PR o de `main`; un `workflow_dispatch` usa su `run_id` y no cancela otros runs.
- Runner: `ubuntu-latest` (GitHub-hosted). No depende de runners Blacksmith del proyecto original.
- Límites: 60 min para verificación, 120 min para build; `--max-workers=4` y JVM `-Xmx6g`.
- Checkout con `submodules: recursive` y `persist-credentials: false`.

## 4. Job `verify`

1. Checkout con submódulos.
2. `android-actions/setup-android` con licencias aceptadas y `platform-tools`.
3. `prepare-ci-gradle` con caché de verificación.
4. Validaciones de scripts: `py_compile`, recursos Compose, tests del colector y generación de strings.
5. Gradle:
   - `:androidApp:lintDebug`
   - `:androidApp:testDebugUnitTest`
   - `:shared:testAndroidHostTest`
   - `:androidApp:ktlintCheck`
6. Si falla, sube `androidApp/build/reports/lint*` como artefacto de diagnóstico.

No instala NDK: estos checks no compilan las librerías nativas. Si una tarea las necesitara, `buildOpusJni` puede instalar el toolchain con el SDK disponible.

## 5. Job `build`

1. Checkout con submódulos.
2. Lee `appVersion` de `gradle.properties` y `versionCode` de `androidApp/build.gradle.kts`; valida el formato semver.
3. Instala SDK, NDK 30.0.16248370 y CMake 4.1.2.
4. `prepare-ci-gradle` con caché de release y **configuration cache no persistida**: el build lee credenciales opcionales en configuración.
5. Prepara el keystore si existen los secretos.
6. Ejecuta:
   ```bash
   ./gradlew :androidApp:assembleRelease :androidApp:bundleRelease \
     --no-daemon --max-workers=4 --no-configuration-cache \
     -x :androidApp:lintVitalRelease
   ```
7. Empaqueta:
   - Valida el APK universal y la versión con `scripts/collect_android_apks.py`.
   - Renombra a `metrolist-rust-release.apk` o `...-unsigned.apk`.
   - Recompone el APK con `zipalign -z 4` **antes** de firmarlo.
   - Firma el APK con `apksigner` y el AAB con `jarsigner` solo si hay secretos.
   - Copia mapping, informe de recursos y ZIP de símbolos nativos si existen.
   - Verifica alineación, badging y firma.
8. Analiza el APK con `apkanalyzer` (no fatal si no está).
9. Estima el tamaño de descarga del AAB con `bundletool` 1.18.3 (no fatal).
10. Genera `SIZE-REPORT.md`, `BUILD-INFO.txt` y `SHA256SUMS`, publica el informe en el resumen del run y sube `dist/*` como artefacto.

El build de Gradle deja el APK **sin firmar** a propósito: `zipalign -z` reordena y recomprime entradas, y firmar antes invalidaría la firma. Por eso la firma ocurre después de la recompresión.

## 6. Firma

Secretos opcionales del repositorio:

| Secreto | Uso |
| --- | --- |
| `KEYSTORE_PATH` | Contenido base64 del keystore o una ruta en el runner |
| `KEYSTORE_PASSWORD` | Contraseña del keystore |
| `KEY_ALIAS` | Alias de la clave |
| `KEY_PASSWORD` | Contraseña de la clave |

Si faltan, los artefactos se llaman `-unsigned` y los archivos `apk-signature.txt` / `aab-signature.txt` lo indican. No se generan keystores falsos ni se inventan contraseñas.

La acción `prepare-android-signing` decodifica el keystore en `$RUNNER_TEMP/release.keystore` con `umask 077`, valida que se pueda leer con `keytool` y devuelve la ruta. El keystore no se copia a `dist/` ni se sube como artefacto.

Secretos de integración opcionales:

- `LASTFM_API_KEY` y `LASTFM_SECRET`: sin ellos el build compila y Last.fm queda deshabilitado en `BuildConfig`.
- `LYPRIO_BASE_URL` y `LYPRIO_HMAC_KEY`: deben configurarse ambos o ninguno; el build valida el par y la URL.
- `GRADLE_ENCRYPTION_KEY`: opcional para la caché de configuration cache.

`sentry` no se sube: `prepare-ci-gradle` define `SENTRY_IGNORE_ERRORS=true` y el build funciona sin `SENTRY_AUTH_TOKEN`.

## 7. Cómo ejecutarlo

Desde el fork, con GitHub CLI:

```bash
gh workflow run android-optimized.yml \
  -f run_checks=true \
  -f upload_artifacts=true

gh run list --workflow=android-optimized.yml
gh run watch <run-id>
```

También se puede lanzar desde **Actions → Android Optimized Build → Run workflow**.

El artefacto se llama `metrolist-rust-android-<versión>-<run_number>`:

```bash
gh run download <run-id> -n metrolist-rust-android-14.1.0-<run_number>
sha256sum -c SHA256SUMS
```

En el artefacto:

- `SIZE-REPORT.md`: desglose por categoría y comparación antes/después de `zipalign`.
- `BUILD-INFO.txt`: repositorio, commit, run, versión, toolchain y ABIs.
- `aapt2-badging.txt`: `applicationId`, versión, SDK y ABIs reales.
- `apkanalyzer-*.txt` y `bundletool-size.txt`: tamaño de descarga estimado.
- `metrolist-rust-mapping.txt`: retrace de R8.

## 8. Instalación de los paquetes

- El APK se instala directamente:
  ```bash
  adb install -r metrolist-rust-release.apk
  ```
- El AAB **no** se instala directamente. Hay que subirlo a Play o generar APKs con `bundletool`:
  ```bash
  java -jar bundletool-all-1.18.3.jar build-apks \
    --bundle=metrolist-rust-release.aab --output=app.apks
  java -jar bundletool-all-1.18.3.jar install-apks --apks=app.apks
  ```
- El APK universal es más grande que un split por dispositivo; el tamaño del AAB no es el tamaño instalado.

## 9. Cachés

- `prepare-ci-gradle` configura `gradle/actions/setup-gradle`; la caché se separa por scope (`android-optimized-verify` y `android-optimized-release`).
- En PR la caché es de solo lectura.
- La configuration cache se persiste para verificación, pero no para release: el build lee credenciales en fase de configuración. El propio build usa `--no-configuration-cache`.
- `buildOpusJni` es una tarea cacheable; si libopus, el wrapper JNI y los pins del toolchain no cambian, las librerías vienen de la caché.

## 10. Seguridad

- Acciones externas fijadas por SHA de commit: `checkout`, `setup-android`, `upload-artifact` y las internas de `prepare-ci-gradle`.
- `bundletool` se descarga con SHA-256 fijado (`a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29`); si falla, el paso no rompe el build.
- `contents: read`; no hay `GITHUB_TOKEN` con escritura.
- Los secretos no llegan a PRs de forks (GitHub los oculta).
- El keystore se materializa en `$RUNNER_TEMP` y no se sube.
- No hay `git push`, `gh release`, tags ni cambios de versión.

## 11. Qué no hace

- No publica en Google Play ni crea releases.
- No hace commit, push ni tag.
- No cambia `applicationId`, `versionCode`, `versionName`, `appVersion` ni la firma existente.
- No actualiza dependencias ni el wrapper de Gradle.
- No habilita splits de ABI ni cambia el contrato de APK universal.
- No usa Rust como dependencia de build.
- No elimina idiomas, recursos, animaciones ni librerías.

## 12. Validación realizada en este entorno

No se pudo ejecutar el workflow: haría falta hacer push (prohibido) y no hay runner Android local. La validación fue estática:

- `actionlint 1.7.12` sobre `.github/workflows/android-optimized.yml`: **0 errores**.
- Parseo YAML con PyYAML: estructura válida; todas las acciones externas tienen SHA de 40 caracteres.
- `bash -n` sobre todos los bloques `run:`: sintaxis correcta.
- `python3 -m py_compile scripts/android_release_report.py`: correcto.
- Prueba del script de informe con APK/AAB/mapping sintéticos: genera `SIZE-REPORT.md`, `BUILD-INFO.txt` y `SHA256SUMS`; falla correctamente si falta `libopusV2JNI.so`.
- SHA-256 de `bundletool-all-1.18.3.jar` verificado contra el digest oficial del release de GitHub.

## 13. Problemas esperados y cómo diagnosticarlos

| Síntoma | Causa probable | Acción |
| --- | --- | --- |
| Artefactos `-unsigned` | Faltan secretos de firma | Añadir los cuatro secretos |
| `LYPRIO_BASE_URL must use HTTPS` | Solo una de las dos variables Lyprio | Configurar el par completo o ninguna |
| `Unable to read the Android signing key` | Contraseña, alias o keystore incorrectos | Revisar los secretos; la acción no imprime el contenido |
| `apkanalyzer not found` | Step no fatal | El build sigue; revisar el log |
| `bundletool` falla | Red o cambio de asset | Step no fatal; el informe indica que no hay estimación |
| AAB no instala | Un AAB no es instalable | Usar el APK o `bundletool` |
| Run cancelado | `concurrency` canceló un run anterior del mismo PR | Relanzar o esperar al último push |

## 14. Conclusión

El workflow produce APK/AAB de release con la configuración existente de R8, resource shrinking y símbolos, sin alterar la app. Todo lo que depende del runner (tamaños, firma, caché, `bundletool`) queda como **esperado** hasta la primera ejecución real; lo único **verificado** es la estructura del workflow, la sintaxis, el script de informe y los pins de seguridad.
