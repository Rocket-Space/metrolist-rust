# APK experimental MetroList Rust

Fecha: 2026-12-12 (actualizado 2026-12-13)
Commit base validado: `b0afba875` (`main`)
Estado: **cambios preparados en el árbol de trabajo, sin commit ni push**. La
compilación Android y la entrega del APK requieren autorización para publicar y
ejecutar CI.

---

## 1. Por qué el artefacto pesaba ~60 MB

Consulta a la API de GitHub del run `49090235532`:

```text
64,505,830 bytes  metrolist-rust-android-14.1.0-3
```

Ese es el **ZIP del artefacto de GitHub Actions**, no el APK. Contiene todo `dist/*`:

| Elemento | Bytes |
| --- | ---: |
| APK universal de release | 15,278,729 |
| AAB de release | 32,984,930 |
| `mapping.txt` (R8) | 297,422,408 sin comprimir |
| Símbolos nativos | 54,269 |
| Recursos R8 | 175,519 |
| Informes, hashes, badging | ~350,000 |

El ZIP comprime el mapping y el AAB, por eso queda en ~64,5 MB. **El APK real pesa
15,28 MB**; el AAB 32,98 MB. Ninguno de los dos es de 60 MB.

El AAB es grande sobre todo por `BUNDLE-METADATA` (17,8 MB) más el dex (10,3 MB),
no por las bibliotecas nativas (1,9 MB ARM64 + ARMv7).

---

## 2. Identidad independiente

Se añadió un build type `rust` en `androidApp/build.gradle.kts`, derivado de release:

| Propiedad | Original | Experimental |
| --- | --- | --- |
| `applicationId` | `com.metrolist.music` | `com.metrolist.music.rust` |
| Nombre visible | `Metrolist` | `MetroList Rust` |
| Versión | 14.1.0 (156) | 14.1.0 (156) |
| `targetSdk` / `minSdk` | 37 / 24 | 37 / 24 |

La app original no cambia. Coexistencia verificada estáticamente:

- No existe `android:sharedUserId` en el manifiesto.
- Todas las authorities reales usan `${applicationId}` (`fileprovider`,
  `media-artwork`, `shizuku`), así que pasan a `com.metrolist.music.rust.*` y no
  colisionan con las de la app original.
- `androidx.car.app.connection` está dentro de `<queries>`, no es un provider declarado.
- Distinto `applicationId` implica distinto UID Linux, distinto directorio de datos y
  distinta entrada en el gestor de paquetes: Android permite instalar ambas y sus datos
  privados quedan separados.

La comprobación con `aapt2` de que el id del APK de release sigue siendo
`com.metrolist.music` y el del experimental `com.metrolist.music.rust` se hace en CI.

---

## 3. Firma

`androidApp/build.gradle.kts` admite ahora:

- `RUST_KEYSTORE_PATH`, `RUST_KEYSTORE_PASSWORD`, `RUST_KEY_ALIAS`, `RUST_KEY_PASSWORD`
  para una clave dedicada de MetroList Rust.
- Si no existen, el build type `rust` usa la clave **debug**: el APK es instalable, pero
  el keystore debug de un runner efímero cambia entre ejecuciones y no permite
  actualizar sin desinstalar.

El workflow materializa el keystore desde los secrets `RUST_KEYSTORE_*` si están
configurados. Nunca se sube una clave privada al repositorio.

Para que las actualizaciones de MetroList Rust sean estables hace falta un keystore
persistente configurado en GitHub Secrets. Eso es una decisión del propietario: no se
creó ningún keystore ni secret en esta sesión.

---

## 4. Artefactos separados

El workflow publicará, además del bundle completo actual:

| Artefacto | Archivo |
| --- | --- |
| `metrolist-rust-universal-apk` | `metrolist-rust-universal.apk` (ARM64 + ARMv7) |
| `metrolist-rust-arm64-apk` | `metrolist-rust-arm64.apk` (solo ARM64) |
| `metrolist-rust-aab` | `metrolist-rust-release.aab` |
| `metrolist-rust-native-debug-symbols` | símbolos de las `.so` |
| `metrolist-rust-checksums` | `SHA256SUMS.txt` |

El APK se descarga solo, sin el AAB ni el mapping de 297 MB.

---

## 5. Tamaño y diferencia con Metrolist original

Medido en el run anterior (APK de release ya con Rust):

| Elemento | Bytes comprimidos |
| --- | ---: |
| `lib/arm64-v8a/libmetrolist_engine.so` | 161,713 |
| `lib/armeabi-v7a/libmetrolist_engine.so` | 143,971 |
| Total Rust | **305,684** (~0,3 MB) |

- APK universal medido: 15,278,729 bytes (14,6 MiB). Frente a los ~14,1 MB indicados
  para Metrolist original, la diferencia (~1,2 MB) no es solo Rust: el APK universal
  incluye bibliotecas x86 y x86_64 de otras dependencias (Sentry, datastore,
  graphics.path) que un APK por ABI no lleva.
- APK solo ARM64: **estimación 14,07 MB** (15,278,729 − 1,204,118 de las libs
  armv7/x86/x86_64 medidas). Pendiente de confirmar en CI.
- La diferencia atribuible a Rust es de ~0,3 MB comprimidos por el par de ABIs, dentro
  del margen razonable del objetivo.
- No se elimina ninguna dependencia, funcionalidad ni ABI soportada.

---

## 6. Validación prevista en CI

El workflow verifica, y falla si algo no se cumple:

- `apksigner verify --print-certs` de los dos APK experimentales.
- `aapt2`: `com.metrolist.music.rust` + etiqueta `MetroList Rust`.
- El APK original conserva `com.metrolist.music`.
- `libmetrolist_engine.so` en ARM64 y ARMv7 (universal) y ARM64 (arm64).
- Alineación de 16 KB de todos los segmentos `LOAD` de cada `.so`.
- Tamaños y SHA256 de los APK/AAB en `SHA256SUMS.txt`.

No se ejecuta un emulador: no hay dispositivo en el runner estándar y no se dispone del
APK de Metrolist original para instalar ambos. La convivencia se garantiza por la
separación de `applicationId`, authorities y ausencia de `sharedUserId`, documentada
arriba.

---

## 7. Validación local ya hecha

- YAML del workflow válido (PyYAML).
- `bash -n` de todos los pasos nuevos y modificados.
- Revisión estática del manifiesto y de las authorities.
- Rust y H2 no se tocaron: `cargo test` sigue en verde (7 tests).

## 8. Pendiente

- Compilar la variante `rust` en CI (requiere autorización para commit + push).
- Verificar firma, id, etiqueta, ABIs, alineación y tamaño reales.
- Entregar el APK instalable y su SHA256.
- Opcional: configurar un keystore dedicado en Secrets para firma estable.
