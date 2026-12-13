# Auditoría de `runBlocking`

Fecha: 2026-12-13
Commit: `97a8acc61`
Estado: auditoría estática. **No se reemplazó ningún `runBlocking`.** Sin trazas en
dispositivo no hay duraciones medidas de la app; se marcan como estimaciones.

---

## 1. Tabla resumen

| Sitio | Hilo que se bloquea | Duración | Frecuencia | ¿Bloquea main? | Dependencia que impide `suspend` | Alternativa segura |
| --- | --- | --- | --- | --- | --- | --- |
| `AppModule.kt:136` | Hilo llamador del benchmark | Creación de ExoPlayer (~decenas de ms) [E] | Una vez por entorno de benchmark | **Posible deadlock si se llama desde main** | `playerFactory: () -> Player` no es suspend; ExoPlayer exige main | Precrear el player en main o cambiar el tipo a `suspend () -> Player` |
| `BackupRestoreManager.kt:597` | Hilo llamador | Abrir BD + 2 consultas + mapear favoritos (cientos de ms–s) [E] | Una vez por restauración/migración | No desde `App.kt:201` (IO); revisar onboarding | Función compañera no suspend llamada en flujo síncrono | Convertir a `suspend`; los callers ya están en corrutina/IO |
| `MediaArtworkProvider.kt:121` | Hilo binder del provider | Hasta 30 s (timeout) | Por petición de carátula | No (binder), pero agota el pool | `ContentProvider.openFile` es API de framework no suspend | Executor acotado, timeout menor, prefetch/caché; no sustituir a ciegas |
| `MusicService.kt:3803` | **Main** (`onDestroy`) | Hasta 3 s (`awaitFinalPlaybackCheckpoints`) + escrituras síncronas | Una vez al destruir el servicio | **Sí, acotado a ~3 s** | Hay que persistir historial/estado antes de morir el proceso | Mantener cota, adelantar escrituras, medir con trazas; no hacerlo asíncrono sin garantía de durabilidad |
| `DatabaseDowngradeException.kt:11` | Hilo que abra la BD | Lectura de recurso (ms) | Solo en error de downgrade | Posible | Constructor de excepción no suspend | Mensaje plano o pasar el texto desde contexto suspend |

## 2. Detalle

### 2.1 AppModule.kt:136

```kotlin
playerFactory = { runBlocking(Dispatchers.Main) { ExoPlaybackBenchmarkPlayer(androidContext()) } }
```

- Es el entorno de **benchmark**, no la ruta normal de reproducción.
- El comentario del código dice que el runner lo llama fuera de main. Si eso cambiara,
  `runBlocking(Dispatchers.Main)` desde main se bloquearía a sí mismo (deadlock).
- Solución segura: crear el player en main antes de construir el entorno y pasar una
  fábrica ya resuelta; o tipar la fábrica como `suspend`.
- No se cambia sin medir el arranque del benchmark.

### 2.2 BackupRestoreManager.kt:597

- `applyPendingRestore` se invoca desde `App.kt:201` dentro de
  `withContext(Dispatchers.IO)`: **no bloquea main**.
- `LegacyInstallMigration.kt:134` lo usa durante el onboarding; hay que confirmar el
  hilo del caller antes de tocar nada.
- Bloquea un hilo de IO mientras abre la BD restaurada, cuenta eventos, consulta todos
  los favoritos y los mapea.
- Convertirlo en `suspend` es directo: las consultas de Room ya lo son y el builder de
  BD puede ejecutarse en IO. Los callers ya están en corrutina (App) o pueden estarlo.

### 2.3 MediaArtworkProvider.kt:121

- `openFile` corre en un hilo binder. No es el hilo principal, pero el trabajo puede
  durar hasta 30 s y agotar los hilos binder si llegan peticiones concurrentes.
- No puede ser `suspend`: la firma del framework debe devolver un `ParcelFileDescriptor`.
- Alternativa: limitar la concurrencia con un executor acotado, reducir el timeout,
  cachear el resultado y precargar carátulas desde la reproducción. Sustituirlo por una
  corrutina sin cambiar la firma no es posible sin un `pipe()` y un hilo productor.

### 2.4 MusicService.kt:3803

- `onDestroy` corre en main. `awaitFinalPlaybackCheckpoints` hace
  `withTimeoutOrNull(3_000) { joinAll(...) }` (`PlaybackPersistencePolicy.kt:79`), así que
  el bloqueo está acotado a ~3 s más el trabajo síncrono previo.
- La razón es la durabilidad: si el proceso muere antes de escribir historial, podcasts o
  la posición, se pierden datos.
- Alternativas: adelantar las escrituras, reducir la cota, o mover la persistencia a un
  servicio/worker con finalización garantizada. Hacerlo totalmente asíncrono sin esa
  garantía perdería datos.
- Es el `runBlocking` con más impacto potencial en la percepción del usuario al cerrar.

### 2.5 DatabaseDowngradeException.kt:11

- `runBlocking { getString(...) }` dentro del constructor de una excepción. Es una ruta
  de error; el coste es bajo, pero puede ocurrir en main al abrir la BD. Se puede pasar
  el mensaje ya resuelto o usar un texto plano.

## 3. Cómo demostrar cada problema (pendiente de dispositivo)

| Sitio | Prueba necesaria |
| --- | --- |
| AppModule | Traza de arranque del benchmark; comprobar hilo del caller |
| BackupRestore | Perfetto durante restauración; `StrictMode` para detectar disco en main |
| MediaArtwork | Perfetto + contador de hilos binder ocupados con muchas peticiones |
| MusicService | Perfetto de `onDestroy`; medir el tiempo real del `runBlocking` |
| DatabaseDowngrade | Prueba unitaria del mensaje; no es crítico |

## 4. Conclusión

No hay evidencia para reemplazar `runBlocking` automáticamente. Los dos casos con riesgo
real son `MusicService` (main, acotado) y `MediaArtworkProvider` (binder, 30 s). Los
otros dos bloquean hilos que no son main y pueden convertirse a `suspend` con cambios
acotados. Cualquier cambio debe ir acompañado de una traza en el dispositivo y de una
prueba de que no se pierden datos de reproducción.
