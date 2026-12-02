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


    @Test fun startupDoesNotAdvertiseAGenerationWithAMissingRole() = withInstalledPack { root, models, pack ->
        val installed = checkNotNull(models.selection(pack))
        assertTrue(File(root, "model-generations/${installed.generation}/shortlist").delete())
        val restartedRoot = File(root, "restarted")
        assertTrue(restartedRoot.mkdir())
        assertTrue(File(root, "model-generations").renameTo(File(restartedRoot, "model-generations")))

        val reopened = InstalledModelPacks(restartedRoot, installedFixturePolicy())
        reopened.initialize()
        assertTrue(reopened.installed().isEmpty())
    }

    @Test fun digestFailureWithdrawsReadyRouteAndVerifiedReinstallRecovers() = withInstalledPack { root, models, pack ->
        val selected = checkNotNull(models.selection(pack))
        val file = File(root, "model-generations/${selected.generation}/model")
        val verified = file.readBytes()
        file.writeBytes(verified.map { (it.toInt() xor 1).toByte() }.toByteArray())
        assertEquals(verified.size.toLong(), file.length())
        assertEquals(listOf(pack), models.installed())

        assertThrows(java.io.IOException::class.java) { models.lease(selected) { false } }
        assertTrue(models.installed().isEmpty())

        installFixture(root, models, pack)
        val replacement = checkNotNull(models.selection(pack))
        assertNotEquals(selected, replacement)
        assertNull(models.lease(selected) { false })
        assertEquals(listOf(pack), models.installed())
        checkNotNull(models.lease(replacement) { false }).use {
            assertArrayEquals(verified, it.file("model").readBytes())
        }
    }

    private fun withInstalledPack(test: (File, InstalledModelPacks, ModelPack) -> Unit) {
        val root = kotlin.io.path.createTempDirectory("unavailable-model-packs").toFile()
        val policy = installedFixturePolicy()
        val pack = policy.approvedPacks().single()
        val models = InstalledModelPacks(root, policy)
        try {
            installFixture(root, models, pack)
            test(root, models, pack)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun installedFixturePolicy(): ModelPolicy {
        val fixture = ModelQuarantineTest()
        val bytes = "verified model fixture".toByteArray()
        return fixture.policy(fixture.gzip(bytes), bytes)
    }

    private fun installFixture(root: File, models: InstalledModelPacks, pack: ModelPack) {
        val fixture = ModelQuarantineTest()
        val wire = fixture.gzip("verified model fixture".toByteArray())
        ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
            .acquire(installedFixturePolicy(), pack.id, ModelSource { _, _ -> ByteArrayInputStream(wire) }).use {
                models.activate(it, pack.engine, { commit -> commit() }, { false })
            }
    }
}
