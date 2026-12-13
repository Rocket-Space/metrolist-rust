package com.metrolist.android.recognition

/**
 * Thin JNI bridge to the Rust engine in `native/metrolist-engine`.
 *
 * The native library is an optimization, never a requirement: if it is missing for the
 * current ABI, fails to load, reports a different API version or returns null, callers
 * fall back to [com.metrolist.shared.recognition.ShazamSignatureGenerator].
 *
 * The JNI symbol names depend on this class name, so it must not be obfuscated
 * (see androidApp/proguard-rules.pro).
 */
internal object NativeFingerprint {
    private const val LIBRARY_NAME = "metrolist_engine"

    /** Must match `NATIVE_API_VERSION` in native/metrolist-engine/src/jni_bridge.rs. */
    private const val NATIVE_API_VERSION = 1

    private val loaded: Boolean = runCatching { System.loadLibrary(LIBRARY_NAME) }.isSuccess

    val isAvailable: Boolean =
        loaded && runCatching { apiVersion() == NATIVE_API_VERSION }.getOrDefault(false)

    /**
     * Resamples [pcmLe] (little-endian mono PCM16 at [inputSampleRate]) to 16 kHz and
     * computes the Shazam signature in Rust. Returns null when unavailable or invalid.
     */
    fun fingerprint(
        pcmLe: ByteArray,
        inputSampleRate: Int,
    ): String? =
        if (!isAvailable) {
            null
        } else {
            runCatching { fingerprintPcm16(pcmLe, inputSampleRate) }.getOrNull()
        }

    private external fun fingerprintPcm16(
        pcmLe: ByteArray,
        inputSampleRate: Int,
    ): String?

    private external fun apiVersion(): Int
}
