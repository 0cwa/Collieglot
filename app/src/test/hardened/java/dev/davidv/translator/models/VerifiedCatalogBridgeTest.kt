package dev.davidv.translator.models

import dev.davidv.translator.TranslationPackFileSpec
import dev.davidv.translator.TranslationPackSpec
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VerifiedCatalogBridgeTest {
    private object NioHardLinker : VerifiedFileLinker {
        override fun sameUnderlyingFile(
            src: File,
            dst: File,
        ): Boolean {
            if (!src.isFile || !dst.isFile || src.length() != dst.length()) return false
            return runCatching {
                Files.getAttribute(src.toPath(), "unix:ino") == Files.getAttribute(dst.toPath(), "unix:ino")
            }.getOrDefault(false)
        }

        override fun linkOrCopy(
            src: File,
            dst: File,
        ) {
            if (sameUnderlyingFile(src, dst)) return
            dst.parentFile?.mkdirs()
            val temp = File(dst.parentFile, ".${dst.name}.tmp")
            try {
                Files.createLink(temp.toPath(), src.toPath())
                Files.move(temp.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }
    }

    private class ExdevFallbackLinker : VerifiedFileLinker {
        var copyCount = 0

        override fun sameUnderlyingFile(
            src: File,
            dst: File,
        ): Boolean = dst.isFile && src.isFile && dst.readBytes().contentEquals(src.readBytes())

        override fun linkOrCopy(
            src: File,
            dst: File,
        ) {
            dst.parentFile?.mkdirs()
            copyFile(src, dst)
            copyCount++
        }
    }

    private class FakeBackend(
        private val storeRoot: File,
        private val quarantineRoot: File,
        private val policy: ModelPolicy,
        private val wireByPackId: Map<String, ByteArray>,
    ) : VerifiedStoreBackend {
        private val installed = InstalledModelPacks(storeRoot, policy)
        var notifications = 0

        override fun approvedPacks(): List<ModelPack> = policy.approvedPacks()

        override fun installedPacks(): List<ModelPack> {
            installed.initialize()
            return installed.installed()
        }

        override fun activeGenerationDir(pack: ModelPack): File? {
            installed.initialize()
            return installed.activeGenerationDir(pack)
        }

        override fun downloadAndActivate(
            pack: ModelPack,
            isCancelled: () -> Boolean,
            onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
        ) {
            val wire = wireByPackId.getValue(pack.id)
            ModelQuarantine(quarantineRoot, isCancelled, usableSpace = { Long.MAX_VALUE })
                .acquire(
                    policy = policy,
                    packId = pack.id,
                    source = ModelSource { _, _ -> ByteArrayInputStream(wire) },
                    onProgress = onProgress,
                ).use { stage ->
                    installed.activate(stage, pack.engine, { commit -> commit() }, isCancelled)
                }
        }

        override fun withVerifiedLease(
            pack: ModelPack,
            isCancelled: () -> Boolean,
            block: ((String) -> File) -> Unit,
        ) {
            val selection = installed.selection(pack)!!
            installed.leaseAll(listOf(selection), isCancelled)!!.single().use { lease ->
                block { role -> lease.file(role) }
            }
        }

        override fun removePack(packId: String) {
            installed.remove(policy.resolve(packId))
        }

        override fun notifyModelsChanged() {
            notifications++
        }
    }

    private fun specFor(
        packId: String,
        fromCode: String,
        toCode: String,
    ): TranslationPackSpec {
        val pairTag = "$fromCode$toCode"
        return TranslationPackSpec(
            packId = packId,
            fromCode = fromCode,
            toCode = toCode,
            files = listOf(
                TranslationPackFileSpec("model", "bin/model.$pairTag.bin", "https://example.invalid/model", 10, true),
                TranslationPackFileSpec("lex", "bin/lex.$pairTag.bin", "https://example.invalid/lex", 10, true),
                TranslationPackFileSpec("vocab", "bin/vocab.$pairTag.spm", "https://example.invalid/vocab", 10, true),
            ),
        )
    }

    @Test fun installSyncAndSingleDirectionDeletionPreserveHardlinksAndOtherDirection() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("verified-bridge").toFile()
        val storeRoot = File(root, "store")
        val quarantineRoot = File(root, "quarantine")
        val baseDir = File(root, "files")
        val fixture = ModelQuarantineTest()
        val data = "verified-model-payload".toByteArray()
        val wire = fixture.gzip(data)
        val twoPackPolicy = fixture.policy(wire, data, twoPacks = true)
        val packs = twoPackPolicy.approvedPacks()
        val packEs = packs.single { it.source == "es" }
        val packFr = packs.single { it.source == "fr" }
        val specs = mapOf(
            ("es" to "en") to specFor(packEs.id, "es", "en"),
            ("fr" to "en") to specFor(packFr.id, "fr", "en"),
        )
        val backend = FakeBackend(
            storeRoot = storeRoot,
            quarantineRoot = quarantineRoot,
            policy = twoPackPolicy,
            wireByPackId = mapOf(packEs.id to wire, packFr.id to wire),
        )
        val bridge = VerifiedCatalogBridge(
            backend = backend,
            specsProvider = { specs },
            linker = NioHardLinker,
        )
        try {
            val progress = mutableListOf<Pair<Long, Long>>()
            bridge.installVerifiedDirection(
                fromCode = "es",
                toCode = "en",
                installPathsByRole = specs.getValue("es" to "en").installPathsByRole,
                baseDir = baseDir,
                isCancelled = { false },
                onProgress = { read, total -> progress.add(read to total) },
            )
            assertTrue(progress.isNotEmpty())
            assertEquals(1, backend.notifications)
            assertTrue(bridge.isDirectionVerified("es", "en"))
            assertFalse(bridge.isDirectionVerified("fr", "en"))

            val projectedModel = File(baseDir, "bin/model.esen.bin")
            assertTrue(projectedModel.isFile)
            assertArrayEquals(data, projectedModel.readBytes())
            val genDir = backend.activeGenerationDir(packEs)!!
            assertTrue(NioHardLinker.sameUnderlyingFile(File(genDir, "model"), projectedModel))
            assertFalse(bridge.syncDirectories(baseDir, specs))

            // Simulate tamper/deletion in filesDir; sync restores the hardlink from the verified generation.
            assertTrue(projectedModel.delete())
            assertTrue(bridge.syncDirectories(baseDir, specs))
            assertTrue(NioHardLinker.sameUnderlyingFile(File(genDir, "model"), projectedModel))

            // Install fr->en as well, then delete only es->en via catalog deletion callback.
            bridge.installVerifiedDirection(
                fromCode = "fr",
                toCode = "en",
                installPathsByRole = specs.getValue("fr" to "en").installPathsByRole,
                baseDir = baseDir,
                isCancelled = { false },
                onProgress = { _, _ -> },
            )
            assertTrue(bridge.isDirectionVerified("fr", "en"))
            bridge.onCatalogFilesDeleted(specs.getValue("es" to "en").files.map { it.installPath })
            assertFalse(bridge.isDirectionVerified("es", "en"))
            assertTrue(bridge.isDirectionVerified("fr", "en"))

            // Sync removes projected es->en files when absent from store, while keeping fr->en intact.
            assertTrue(bridge.syncDirectories(baseDir, specs))
            assertFalse(projectedModel.exists())
            assertTrue(File(baseDir, "bin/model.fren.bin").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fallsBackToCopyWhenCrossDeviceAndSyncsExternalStoreRemoval() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("verified-bridge-exdev").toFile()
        val storeRoot = File(root, "store")
        val quarantineRoot = File(root, "quarantine")
        val baseDir = File(root, "external")
        val fixture = ModelQuarantineTest()
        val data = "cross-device-payload".toByteArray()
        val wire = fixture.gzip(data)
        val policy = fixture.policy(wire, data)
        val pack = policy.approvedPacks().single()
        val specs = mapOf(("es" to "en") to specFor(pack.id, "es", "en"))
        val backend = FakeBackend(storeRoot, quarantineRoot, policy, mapOf(pack.id to wire))
        val fallbackLinker = ExdevFallbackLinker()
        val bridge = VerifiedCatalogBridge(backend, { specs }, fallbackLinker)
        try {
            bridge.installVerifiedDirection(
                fromCode = "es",
                toCode = "en",
                installPathsByRole = specs.getValue("es" to "en").installPathsByRole,
                baseDir = baseDir,
                isCancelled = { false },
                onProgress = { _, _ -> },
            )
            assertEquals(3, fallbackLinker.copyCount)
            assertArrayEquals(data, File(baseDir, "bin/model.esen.bin").readBytes())

            // External removal in ModelGenerationStore (e.g. via ModelSetupActivity) cleans filesDir on sync.
            backend.removePack(pack.id)
            assertTrue(bridge.syncDirectories(baseDir, specs))
            assertFalse(File(baseDir, "bin/model.esen.bin").exists())
            assertFalse(File(baseDir, "bin/lex.esen.bin").exists())
            assertFalse(File(baseDir, "bin/vocab.esen.spm").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
