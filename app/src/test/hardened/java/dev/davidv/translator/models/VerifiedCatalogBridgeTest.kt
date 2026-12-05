package dev.davidv.translator.models

import dev.davidv.translator.CatalogRepository
import dev.davidv.translator.FilePathManager
import dev.davidv.translator.TranslationPackFileSpec
import dev.davidv.translator.TranslationPackSpec
import dev.davidv.translator.VerifiedPackSpec
import dev.davidv.translator.VerifiedTranslationHook
import dev.davidv.translator.buildTranslationDirectionDownloadPlan
import dev.davidv.translator.parseTranslationPackSpecs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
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
            expected: ModelCommitment,
        ): Boolean {
            if (sameUnderlyingFile(src, dst)) return false
            dst.parentFile?.mkdirs()
            val temp = File(dst.parentFile, ".${dst.name}.tmp")
            try {
                Files.createLink(temp.toPath(), src.toPath())
                Files.move(temp.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                return true
            } finally {
                temp.delete()
            }
        }
    }

    private class ExdevFallbackLinker(
        private val crossDevice: Boolean = false,
    ) : VerifiedFileLinker {
        var copyCount = 0

        override fun sameUnderlyingFile(
            src: File,
            dst: File,
        ): Boolean = false

        override fun isCrossDevice(
            src: File,
            dst: File,
        ): Boolean = crossDevice

        override fun linkOrCopy(
            src: File,
            dst: File,
            expected: ModelCommitment,
        ): Boolean =
            linkOrCopyWithFallback(
                src = src,
                dst = dst,
                expected = expected,
                sameUnderlyingFile = ::sameUnderlyingFile,
                isRegularFile = { it.isFile },
                tryHardlink = { _, _ -> false },
                rename = { temp, target ->
                    Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                },
                copy = { copySrc, temp ->
                    copyFile(copySrc, temp)
                    copyCount++
                },
            )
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

    @Test fun rejectsInstallPathTraversalInCatalogParserAndBridge() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("verified-bridge-traversal").toFile()
        val storeRoot = File(root, "store")
        val quarantineRoot = File(root, "quarantine")
        val baseDir = File(root, "files").apply { mkdirs() }
        val outsideSentinel = File(root, "escape").apply { writeText("keep") }
        val fixture = ModelQuarantineTest()
        val data = "payload".toByteArray()
        val wire = fixture.gzip(data)
        val policy = fixture.policy(wire, data)
        val pack = policy.approvedPacks().single()
        val backend = FakeBackend(storeRoot, quarantineRoot, policy, mapOf(pack.id to wire))
        val warnings = mutableListOf<String>()

        try {
            for (badPath in listOf("../escape", "/etc/passwd", "", "bin/../../escape", "./../escape")) {
                val catalogJson =
                    """
                    {
                      "packs": {
                        "${pack.id}": {
                          "feature": "translation",
                          "from": "es",
                          "to": "en",
                          "files": [
                            {"role": "model", "installPath": "$badPath", "url": "https://example.invalid/m.gz", "sizeBytes": 10},
                            {"role": "lex", "installPath": "bin/lex.esen.bin", "url": "https://example.invalid/l.gz", "sizeBytes": 10},
                            {"role": "vocab", "installPath": "bin/vocab.esen.spm", "url": "https://example.invalid/v.gz", "sizeBytes": 10}
                          ]
                        }
                      }
                    }
                    """.trimIndent()
                assertTrue(
                    "Parser should reject unsafe installPath: $badPath",
                    parseTranslationPackSpecs(catalogJson, baseDir).isEmpty(),
                )
            }

            // Symlink inside baseDir pointing outside must also be rejected when baseDir is provided.
            val symlinkDir = File(baseDir, "escape-link")
            Files.createSymbolicLink(symlinkDir.toPath(), root.toPath())
            val symlinkCatalogJson =
                """
                {
                  "packs": {
                    "${pack.id}": {
                      "feature": "translation",
                      "from": "es",
                      "to": "en",
                      "files": [
                        {"role": "model", "installPath": "escape-link/escape", "url": "https://example.invalid/m.gz", "sizeBytes": 10}
                      ]
                    }
                  }
                }
                """.trimIndent()
            assertTrue(parseTranslationPackSpecs(symlinkCatalogJson, baseDir).isEmpty())

            val badSpecs =
                mapOf(
                    ("es" to "en") to
                        TranslationPackSpec(
                            packId = pack.id,
                            fromCode = "es",
                            toCode = "en",
                            files =
                                listOf(
                                    TranslationPackFileSpec("model", "../escape", "https://example.invalid/m", 10, false),
                                    TranslationPackFileSpec("lex", "/etc/passwd", "https://example.invalid/l", 10, false),
                                    TranslationPackFileSpec("vocab", "bin/vocab.esen.spm", "https://example.invalid/v", 10, false),
                                ),
                        ),
                )
            val bridge =
                VerifiedCatalogBridge(
                    backend = backend,
                    specsProvider = { badSpecs },
                    linker = NioHardLinker,
                    onSyncWarning = { msg, _ -> warnings.add(msg) },
                )

            // Uninstalled pack sync must not delete files outside baseDir.
            assertFalse(bridge.syncDirectories(baseDir, badSpecs))
            assertTrue(outsideSentinel.exists())
            assertEquals("keep", outsideSentinel.readText())
            assertTrue(warnings.isNotEmpty())

            // Direct install with traversal installPath must fail without touching outsideSentinel.
            val error =
                runCatching {
                    bridge.installVerifiedDirection(
                        fromCode = "es",
                        toCode = "en",
                        installPathsByRole = badSpecs.getValue("es" to "en").installPathsByRole,
                        baseDir = baseDir,
                        isCancelled = { false },
                        onProgress = { _, _ -> },
                    )
                }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals("keep", outsideSentinel.readText())

            // Installed pack sync with traversal installPath must skip & warn rather than writing outside baseDir.
            warnings.clear()
            assertFalse(bridge.syncDirectories(baseDir, badSpecs))
            assertEquals("keep", outsideSentinel.readText())
            assertTrue(warnings.isNotEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun exdevCopyFallbackIsIdempotentWhenVerifiedDestinationMatchesAndRepairsCorruption() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("verified-bridge-exdev-idempotent").toFile()
        val storeRoot = File(root, "store")
        val quarantineRoot = File(root, "quarantine")
        val baseDir = File(root, "external")
        val fixture = ModelQuarantineTest()
        val data = "cross-device-idempotent-payload".toByteArray()
        val wire = fixture.gzip(data)
        val policy = fixture.policy(wire, data)
        val pack = policy.approvedPacks().single()
        val specs = mapOf(("es" to "en") to specFor(pack.id, "es", "en"))
        val backend = FakeBackend(storeRoot, quarantineRoot, policy, mapOf(pack.id to wire))
        val fallbackLinker = ExdevFallbackLinker(crossDevice = true)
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

            val projectedModel = File(baseDir, "bin/model.esen.bin")
            val initialInode = Files.getAttribute(projectedModel.toPath(), "unix:ino")

            // Repeated sync on cross-device destination must not re-copy or rewrite verified files.
            assertFalse(bridge.syncDirectories(baseDir, specs))
            assertEquals(3, fallbackLinker.copyCount)
            assertEquals(initialInode, Files.getAttribute(projectedModel.toPath(), "unix:ino"))

            // Direct linkOrCopy fallback must also skip rewriting when length & SHA-256 match.
            val genDir = backend.activeGenerationDir(pack)!!
            val modelAsset = pack.assets.single { it.role == "model" }
            assertFalse(fallbackLinker.linkOrCopy(File(genDir, "model"), projectedModel, modelAsset.installed))
            assertEquals(3, fallbackLinker.copyCount)
            assertEquals(initialInode, Files.getAttribute(projectedModel.toPath(), "unix:ino"))

            // Same-length corruption (wrong SHA-256) must be detected and repaired via copy.
            val corrupted = data.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
            projectedModel.writeBytes(corrupted)
            assertTrue(bridge.syncDirectories(baseDir, specs))
            assertEquals(4, fallbackLinker.copyCount)
            assertArrayEquals(data, projectedModel.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun planTranslationDirectionDownloadKeepsTasksWhenUnverifiedFilesExistOnDisk() {
        val spec = specFor("mozilla-base-memory-es-en", "es", "en")

        fun stubHook(verified: Boolean) =
            object : VerifiedTranslationHook {
                override fun hasApprovedPack(fromCode: String, toCode: String) = true

                override fun packIdForDirection(fromCode: String, toCode: String) = spec.packId

                override fun isDirectionVerified(fromCode: String, toCode: String) = verified

                override fun wireSizeBytes(fromCode: String, toCode: String) = spec.totalBytes

                override fun approvedPackSpecs() = emptyList<VerifiedPackSpec>()

                override suspend fun installVerifiedDirection(
                    fromCode: String,
                    toCode: String,
                    installPathsByRole: Map<String, String>,
                    baseDir: File,
                    isCancelled: () -> Boolean,
                    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
                ) = Unit

                override fun onCatalogFilesDeleted(deletedRelativePaths: List<String>) = Unit

                override fun syncCatalog(catalogRepository: CatalogRepository, filePathManager: FilePathManager) = Unit
            }

        // Unverified files sit on disk (isTaskInstalled == true), but direction is not verified in store.
        val unverifiedPlan =
            buildTranslationDirectionDownloadPlan(
                spec = spec,
                fromCode = "es",
                toCode = "en",
                verifiedHook = stubHook(verified = false),
                isTaskInstalled = { true },
            )
        assertEquals(3, unverifiedPlan.tasks.size)
        assertEquals(30UL, unverifiedPlan.totalSize)

        // Once direction is verified in store and files exist on disk, existing files can be skipped.
        val verifiedPlan =
            buildTranslationDirectionDownloadPlan(
                spec = spec,
                fromCode = "es",
                toCode = "en",
                verifiedHook = stubHook(verified = true),
                isTaskInstalled = { true },
            )
        assertTrue(verifiedPlan.tasks.isEmpty())
        assertEquals(0UL, verifiedPlan.totalSize)

        // Unflavored (no hook) preserves standard downloadTaskInstalled filtering.
        val unflavoredPlan =
            buildTranslationDirectionDownloadPlan(
                spec = spec,
                fromCode = "es",
                toCode = "en",
                verifiedHook = null,
                isTaskInstalled = { true },
            )
        assertTrue(unflavoredPlan.tasks.isEmpty())
    }
}
