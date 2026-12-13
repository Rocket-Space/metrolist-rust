package com.metrolist.android.recognition

import com.metrolist.shared.recognition.RecognitionAudio
import com.metrolist.shared.recognition.ShazamSignatureGenerator
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * Device-only check that the JNI bridge returns exactly the Kotlin reference signature.
 * The cross-language golden fixtures already run on the host; this test proves that the
 * `.so` actually loads and that JNI marshalling preserves the bytes.
 */
class NativeFingerprintTest {
    @Test
    fun nativeSignatureMatchesKotlinReference() {
        assumeTrue("Native engine not available for this ABI", NativeFingerprint.isAvailable)
        val pcm = syntheticPcm()
        val expected =
            ShazamSignatureGenerator.fromI16(
                RecognitionAudio.resample16BitMono(pcm, 44_100, RecognitionAudio.FINGERPRINT_SAMPLE_RATE),
            )
        val actual = NativeFingerprint.fingerprint(pcm, 44_100)
        assertEquals(expected, actual)
    }

    private fun syntheticPcm(): ByteArray {
        val rate = 44_100
        val count = rate * 2
        val out = ByteArray(count * 2)
        for (index in 0 until count) {
            val t = index.toDouble() / rate
            val value =
                (
                    sin(2 * PI * 440.0 * t) * 0.5 +
                        sin(2 * PI * 1188.0 * t) * 0.3 +
                        sin(2 * PI * 180.0 * t) * 0.1
                ) * 0.7
            val sample = (value * 32767).toInt().coerceIn(-32768, 32767)
            out[index * 2] = (sample and 0xff).toByte()
            out[index * 2 + 1] = ((sample shr 8) and 0xff).toByte()
        }
        return out
    }
}
