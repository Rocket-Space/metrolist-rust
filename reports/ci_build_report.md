# Informe de compilación CI — Rust + Android

Fecha: 2026-12-12
Workflow: `.github/workflows/android-optimized.yml`
Estado: **cambios locales; el workflow no se ha ejecutado todavía** porque no se autorizó
commit ni push. No hay resultados de CI nuevos que afirmar.

---

## 1. Contexto

El último run conocido (`49050462677`) terminó con `failure` en el paso
`Write size report and checksums`, después de que el empaquetado del APK/AAB funcionara.
Causa: `aapt2` nuevo emite `minSdkVersion:'24'` y `scripts/android_release_report.py` solo
buscaba `sdkVersion:'24'`.

Corrección aplicada localmente:

```python
sdk = re.search(r"^(?:sdkVersion|minSdkVersion):'([^']+)'", badging, re.M)
```

Comprobación local: `python3 -m py_compile scripts/android_release_report.py` → OK.

---

## 2. Cambios en el workflow

### 2.1 Disparadores

Se añadió `native/**` a los `paths` de pull request, además de `androidApp/**`,
`shared/**`, `opusDecoder/**`, etc.

### 2.2 Job nuevo `Verify Rust engine`

Pasos:

1. Checkout.
2. `rustup toolchain install 1.100.1 --profile minimal --component rustfmt,clippy`.
3. Caché de `~/.cargo/registry`, `~/.cargo/git` y `native/metrolist-engine/target`
   con clave `hashFiles('native/metrolist-engine/Cargo.lock')`.
4. `cargo fmt --check`.
5. `cargo clippy --locked --all-targets -- -D warnings`.
6. `cargo test --locked` (incluye paridad contra los fixtures generados por Kotlin).

Este job no necesita NDK: compila para el host Linux x86_64 de GitHub.

### 2.3 Job `Build release APK and AAB`

Antes de Gradle se añadió:

```yaml
- name: Install Rust toolchain
  run: |
    rustup toolchain install 1.100.1 --profile minimal \
      --target aarch64-linux-android,armv7-linux-androideabi
    rustup default 1.100.1
    cargo --version
```

Con el NDK ya instalado (`30.0.16248370`), la tarea `:androidApp:buildRustJni`:

- compila `arm64-v8a` con `aarch64-linux-android24-clang`;
- compila `armeabi-v7a` con `armv7a-linux-androideabi24-clang`;
- añade `-Wl,-z,max-page-size=16384` y `common-page-size=16384`;
- copia los `.so` a `androidApp/build/rust-jniLibs/<abi>/`;
- los inyecta en `jniLibs` mediante `addGeneratedSourceDirectory`.

La tarea es cacheable, así que si no cambian fuentes, `Cargo.lock`, toolchain, NDK ni ABIs,
Gradle restaura el resultado de la caché de build.

### 2.4 Verificación tras el empaquetado

Pasos nuevos:

1. **Checksums SHA256**: `dist/SHA256SUMS.txt` con el APK y el AAB.
2. **Verificación de bibliotecas Rust**:
   - `lib/arm64-v8a/libmetrolist_engine.so` y `lib/armeabi-v7a/libmetrolist_engine.so`
     presentes en el APK.
   - Tamaño del `.so` arm64.
   - Alineación de todos los segmentos `LOAD` múltiplo de `0x4000` con
     `llvm-readelf` del NDK; el paso falla si no se cumple.

Nota: el APK usa `useLegacyPackaging = true`, por lo que las `.so` van comprimidas y el
`zipalign -z 4` existente sigue siendo correcto. La alineación de 16 KB relevante es la
de los segmentos ELF `LOAD`, que es la que se verifica. Si en el futuro se pone
`useLegacyPackaging = false`, habría que añadir `zipalign -P 16`.

### 2.5 Artefactos

El job sigue subiendo `dist/*` cuando el informe de tamaño tiene éxito:

- APK universal (`arm64-v8a`, `armeabi-v7a` y demás `.so` de dependencias).
- AAB.
- `mapping.txt`, `resources.txt`.
- `metrolist-rust-native-debug-symbols.zip`.
- `SIZE-REPORT.md`, `SHA256SUMS.txt`, informes de tamaño.

No se crean releases, tags ni cambios de versión.

---

## 3. Validaciones locales ya hechas

| Validación | Resultado |
| --- | --- |
| `cargo fmt --check` | OK |
| `cargo clippy --all-targets -- -D warnings` | OK |
| `cargo test` | 7 tests OK (6 unitarios + paridad) |
| Compilación Android ARM64 en este dispositivo (Termux, NDK r30, API 24) | `.so` ELF aarch64 generado |
| Símbolos JNI exportados | `apiVersion` y `fingerprintPcm16` presentes |
| Carga JNI real desde JVM | OK, firma idéntica |
| Alineación `LOAD` del `.so` local | `0x4000` |
| `python3 -m py_compile` del script de informe | OK |

## 4. Validaciones pendientes (requieren push/CI)

| Validación | Estado |
| --- | --- |
| Gradle compila `BuildRustJni` con el NDK del proyecto | Pendiente |
| `armv7-linux-androideabi` enlaza correctamente con el NDK | Pendiente |
| APK/AAB contienen ambas ABIs y el reporte de tamaño pasa | Pendiente |
| Checksums SHA256 generados | Pendiente |
| Job Rust (`fmt`, `clippy`, `test`) en runner limpio | Pendiente |
| Test instrumentado `NativeFingerprintTest` | Pendiente de dispositivo/emulador ARM |

No se afirma que el workflow pase: eso solo lo demuestra una ejecución real.

---

## 5. Riesgos de la integración CI

| Riesgo | Mitigación |
| --- | --- |
| `cargo` no está en el `PATH` del daemon de Gradle | Se instala en el mismo job antes de Gradle; `rustup default` lo deja en `~/.cargo/bin`, ya en `PATH` en GitHub Actions. |
| Targets Android no instalados en la toolchain activa | `--target ...` explícito en el mismo `rustup toolchain install`. |
| `rust-toolchain.toml` fuerza otra toolchain | Fija 1.100.1, la misma que se instala. |
| Enlazador ARMv7 distinto | Se usa `armv7a-linux-androideabi24-clang`, el wrapper oficial del NDK. |
| Caché de Cargo inválida | Clave por `Cargo.lock`; la tarea Gradle también es cacheable por entradas declaradas. |
| Tiempo de CI | Rust añade ~1–3 min de compilación en el primer run sin caché; LTO `fat` puede añadir 1 min. |
| 16 KB page size | Flags de enlazado + verificación `readelf` que falla el job. |
| R8 rompe símbolos JNI | Regla `-keep` explícita y prueba release. |

---

## 6. Conclusión

La integración CI está preparada y validada estáticamente, pero **no ejecutada**. Para
completar los entregables hace falta autorización para commitear, hacer push y lanzar el
workflow. Hasta entonces, el estado honesto es: compilación local Android ARM64
verificada; workflow listo; ejecución en GitHub pendiente.
