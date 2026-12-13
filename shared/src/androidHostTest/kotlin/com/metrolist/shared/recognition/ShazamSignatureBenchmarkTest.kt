package com.metrolist.shared.recognition

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Host JVM benchmark for the Kotlin reference implementation.
 *
 * Disabled by default so CI stays deterministic; run with
 * `./gradlew :shared:testAndroidHostTest -Dmetrolist.benchmark=true --tests '*ShazamSignatureBenchmarkTest*'`.
 * Compare against `cargo run --release --bin metrolist-fingerprint -- bench <pcm> --rate <rate>`
 * on the same machine. A JVM number is not an Android device number.
 */
class ShazamSignatureBenchmarkTest {
    @Test
    fun benchmarkFingerprint() {
        assumeTrue("Enable with -Dmetrolist.benchmark=true", System.getProperty("metrolist.benchmark") == "true")
        val fixture = File("../native/metrolist-engine/tests/fixtures/mix_2s_44k1.pcm")
        assumeTrue("Fixture missing: $fixture", fixture.isFile)
        val pcm = fixture.readBytes()
        repeat(5) { fingerprint(pcm) }
        val times =
            (0 until 20).map {
                val started = System.nanoTime()
                fingerprint(pcm)
                (System.nanoTime() - started) / 1_000.0
            }.sorted()
        println(
            "Kotlin fingerprint us: min=${times.first()} p50=${times[times.size / 2]} " +
                "p95=${times[(times.size * 95 / 100).coerceAtMost(times.lastIndex)]} max=${times.last()}",
        )
    }

    private fun fingerprint(pcm: ByteArray): String =
        ShazamSignatureGenerator.fromI16(
            RecognitionAudio.resample16BitMono(pcm, 44_100, RecognitionAudio.FINGERPRINT_SAMPLE_RATE),
        )
}
