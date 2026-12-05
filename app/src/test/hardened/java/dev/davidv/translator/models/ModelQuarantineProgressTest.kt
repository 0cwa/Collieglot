package dev.davidv.translator.models

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ModelQuarantineProgressTest {
    @Test fun reportsMonotonicWireProgressAcrossAllAssetsWithoutAlteringVerification() {
        val root = kotlin.io.path.createTempDirectory("quarantine-progress").toFile()
        val fixture = ModelQuarantineTest()
        val data = ByteArray(150_000) { (it * 31 % 251).toByte() }
        val wire = fixture.gzip(data)
        val policy = fixture.policy(wire, data)
        val packId = "mozilla-base-memory-es-en"
        val expectedTotal = policy.resolve(packId).assets.sumOf { it.wire.length }
        val events = mutableListOf<Pair<Long, Long>>()
        try {
            ModelQuarantine(root, usableSpace = { Long.MAX_VALUE }).acquire(
                policy = policy,
                packId = packId,
                source = ModelSource { _, _ -> ByteArrayInputStream(wire) },
                onProgress = { bytesRead, totalBytes -> events.add(bytesRead to totalBytes) },
            ).use { stage ->
                assertArrayEquals(data, stage.file("model").readBytes())
                assertArrayEquals(data, stage.file("shortlist").readBytes())
                assertArrayEquals(data, stage.file("vocabulary").readBytes())
            }
            assertTrue(events.isNotEmpty())
            assertTrue(events.all { it.second == expectedTotal })
            assertEquals(expectedTotal, events.last().first)
            for (index in 1 until events.size) {
                assertTrue(events[index].first >= events[index - 1].first)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun reportsInstalledLegacyProgressAndStillRejectsCorruptedBytes() {
        val root = kotlin.io.path.createTempDirectory("quarantine-legacy-progress").toFile()
        val fixture = ModelQuarantineTest()
        val data = "verified legacy bytes".toByteArray()
        val wire = fixture.gzip(data)
        val policy = fixture.policy(wire, data)
        val packId = "mozilla-base-memory-es-en"
        val expectedTotal = policy.resolve(packId).assets.sumOf { it.installed.length }
        val events = mutableListOf<Pair<Long, Long>>()
        try {
            ModelQuarantine(root, usableSpace = { Long.MAX_VALUE }).acquire(
                policy = policy,
                packId = packId,
                source = ModelSource { _, _ -> ByteArrayInputStream(data) },
                representation = ModelRepresentation.INSTALLED_LEGACY,
                onProgress = { bytesRead, totalBytes -> events.add(bytesRead to totalBytes) },
            ).close()
            assertEquals(expectedTotal, events.last().first)
            assertEquals(expectedTotal, events.last().second)

            val corrupt = data.copyOf().apply { this[0] = (this[0].toInt() xor 0xff).toByte() }
            assertThrows(IOException::class.java) {
                ModelQuarantine(root, usableSpace = { Long.MAX_VALUE }).acquire(
                    policy = policy,
                    packId = packId,
                    source = ModelSource { _, _ -> ByteArrayInputStream(corrupt) },
                    representation = ModelRepresentation.INSTALLED_LEGACY,
                    onProgress = { _, _ -> },
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
