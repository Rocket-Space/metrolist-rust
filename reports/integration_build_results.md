# Resultados de compilación de la integración

Fecha: 2026-12-13
Rama: `experiment/searchtext` (sin commit ni push)
Estado: **compilación Android bloqueada en este entorno.**

---

## 1. Por qué no se compiló

| Requisito | Disponibilidad local | Consecuencia |
| --- | --- | --- |
| JDK 25 (toolchain del proyecto) | No: Termux tiene JDK 21 | AGP/Gradle no se ejecutan como en CI |
| Android SDK / platform 37 | No | No se compila `androidApp` ni `shared/androidMain` |
| Android NDK 30 | No | No se compilan las `.so` Android con Gradle |
| Gradle 9.9.3 | No instalado | Habría que descargarlo (posible, pero sin SDK no sirve) |
| CI de GitHub Actions | Disponible solo publicando la rama | **No autorizado** (no push) |
| `adb` / emulador | No | No hay tests instrumentados |

La instrucción de usar CI y la de no hacer push son incompatibles: GitHub Actions no
puede compilar una rama que no existe en el remoto. No se publicó nada.

## 2. Tabla de estado

| Prueba | Estado | Evidencia |
| --- | --- | --- |
| Migración 71 en SQLite real (triggers, dirty, reanudación, versión) | **APROBADA** | `17/17 checks passed` |
| Equivalencia lógica `searchText` (Unicode, parcial, metadatos, rename, delete, backup) | **APROBADA** | `experimental/searchtext/run.sh searchtext` |
| Equivalencia likes incremental + fallback | **APROBADA** | 500 operaciones, 0 discrepancias |
| Concurrencia likes (6 hilos × 200) | **APROBADA** | generación aplicada 1200 |
| Compilación Room (KSP) | **PENDIENTE** | Requiere SDK/JDK 25/CI |
| Compilación de la app completa | **PENDIENTE** | Requiere SDK/JDK 25/CI |
| APK instalable de prueba | **PENDIENTE** | Requiere compilación |
| Test de migración Room con esquema exportado | **PENDIENTE** | Requiere compilación |
| Tests unitarios del proyecto (`:shared`, `:androidApp`) | **PENDIENTE** | Requiere Gradle/SDK |
| Tests instrumentados (`NativeFingerprintTest`, Room en dispositivo) | **PENDIENTE** | Requiere dispositivo con ADB y build |
| Benchmark Room/ART | **PENDIENTE** | Requiere build + dispositivo |

## 3. Comandos para cuando se autorice

```bash
# Validación SQL local (ya ejecutada)
python3 experimental/searchtext/sqlite/room_migration_test.py

# Suites experimentales (ya ejecutadas)
experimental/searchtext/run.sh all

# Compilación real (CI o equipo con SDK/NDK/JDK 25)
./gradlew :shared:testAndroidHostTest :androidApp:testDebugUnitTest :androidApp:assembleDebug
./gradlew :androidApp:assembleRust   # variante experimental existente
```

## 4. Limitaciones

- No hay evidencia de que la integración Room compile: el código Room definitivo
  (entidad, DAO, migración registrada, indexador) está documentado pero **no aplicado**.
- Los tests aprobados cubren la lógica y el SQL aislado, no Room ni ART.
- No se modificó `applicationId`, firma ni nombre de la variante original.
