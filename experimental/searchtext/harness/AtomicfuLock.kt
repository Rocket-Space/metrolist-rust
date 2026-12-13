package kotlinx.atomicfu.locks

/**
 * Harness-only stand-in for kotlinx-atomicfu's multiplatform lock, so the real
 * `SearchNormalization.kt` can be compiled with plain kotlinc outside Gradle.
 * On the JVM atomicfu also uses a lock; this models it with ReentrantLock.
 */
class SynchronizedObject {
    val lock = java.util.concurrent.locks.ReentrantLock()
}

inline fun <T> synchronized(
    lock: SynchronizedObject,
    block: () -> T,
): T {
    lock.lock.lock()
    try {
        return block()
    } finally {
        lock.lock.unlock()
    }
}
