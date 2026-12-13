package com.metrolist.shared.recognition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Cross-language parity guard.
 *
 * The golden `.sig` files were generated with this Kotlin implementation and are also
 * asserted by the Rust tests in `native/metrolist-engine/tests/parity.rs`. If either
 * implementation drifts, one of the two suites fails.
 */
class ShazamSignatureParityTest {
    @Test
    fun matchesGoldenSignatures() {
        val fixtures = fixtureDirectory()
        val pcmFiles = fixtures.listFiles { file -> file.extension == "pcm" }?.sortedBy { it.name }.orEmpty()
        assertTrue("No PCM fixtures found in $fixtures", pcmFiles.isNotEmpty())
        for (pcmFile in pcmFiles) {
            val inputRate =
                when {
                    pcmFile.nameWithoutExtension.endsWith("_16k") -> 16_000
                    pcmFile.nameWithoutExtension.endsWith("_44k1") -> 44_100
                    else -> error("Cannot infer sample rate from ${pcmFile.name}")
                }
            val pcm = pcmFile.readBytes()
            val resampled = RecognitionAudio.resample16BitMono(pcm, inputRate, RecognitionAudio.FINGERPRINT_SAMPLE_RATE)
            val expectedResampled = File(fixtures, "${pcmFile.nameWithoutExtension}.resampled16k").readBytes()
            assertEquals("Resample mismatch for ${pcmFile.name}", expectedResampled.toList(), resampled.toList())

            val actual = ShazamSignatureGenerator.fromI16(resampled)
            val expected = File(fixtures, "${pcmFile.nameWithoutExtension}.sig").readText().trim()
            assertEquals("Signature mismatch for ${pcmFile.name}", expected, actual)
        }
    }

    private fun fixtureDirectory(): File {
        val candidates =
            listOf(
                File("../native/metrolist-engine/tests/fixtures"),
                File("native/metrolist-engine/tests/fixtures"),
            )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Rust fixtures not found; looked in ${candidates.joinToString { it.path }}")
    }
}
