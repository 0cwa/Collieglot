package dev.davidv.translator.models

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class InstalledModelPacksTest {
    @Test fun secondPackKeepsAnExistingInstallationAndRemovalOnlyAffectsChosenPack() {
        val root = kotlin.io.path.createTempDirectory("installed-model-packs").toFile()
        val fixture = ModelQuarantineTest()
        val bytes = "fixture".toByteArray()
        val wire = fixture.gzip(bytes)
        val original = fixture.policy(wire, bytes)
        val expanded = fixture.policy(wire, bytes, twoPacks = true)
        val spanish = original.approvedPacks().single()
        val french = expanded.approvedPacks().single { it.source == "fr" }
        fun stage(policy: ModelPolicy, pack: ModelPack) = ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
            .acquire(policy, pack.id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
        try {
            val legacy = File(root, "model-generations")
            val legacyPolicyDigest = "4e0e1b1bcd26861bf4606c8c557f8db7ff2f33ee50f0154c3c4b956a2a4a7e57"
            stage(original, spanish).use { ModelGenerationStore.activate(legacy, it, original, legacyPolicyDigest, spanish.engine) }
            val installed = InstalledModelPacks(root, expanded)
            installed.initialize()
            assertEquals(listOf(spanish), installed.installed())
            stage(expanded, french).use { installed.activate(it, french.engine, { commit -> commit() }, { false }) }
            assertEquals(listOf(spanish, french), installed.installed())

            val old = checkNotNull(installed.selection(spanish))
            checkNotNull(installed.lease(old) { false }).use { lease ->
                assertEquals(spanish, lease.pack)
                installed.remove(spanish)
                assertEquals(listOf(french), installed.installed())
                assertNull(installed.lease(old) { false })
                assertArrayEquals(bytes, lease.file("model").readBytes())
            }
            checkNotNull(installed.lease(checkNotNull(installed.selection(french))) { false }).use { lease ->
                assertEquals(french, lease.pack)
            }
        } finally { root.deleteRecursively() }
    }
}
