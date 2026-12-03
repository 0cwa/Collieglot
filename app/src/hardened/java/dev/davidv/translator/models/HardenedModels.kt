package dev.davidv.translator.models

import android.content.Context

// Linux UAPI asm-generic/fcntl.h uses 02000000 on every supported Android ABI.
// OsConstants exposes this flag only from API 27, but open(2) supports it on our minimum API.
internal const val O_CLOEXEC_COMPAT = 0x80000

/**
 * Construct only in the hardened application's default process, without initializing legacy networking.
 * SEC-02/MD-05 must verify the final merged manifest and all reachable entrypoints preserve this
 * single-process boundary; this process-local authority does not coordinate separate processes.
 */
internal class HardenedModels(context: Context) {
    private val app = context.applicationContext
    private val privateRoot = app.noBackupFilesDir.canonicalFile
    private val policy by lazy {
        app.assets.open("model-policy.json").bufferedReader().use { ModelPolicy.parseBundled(it.readText()) }
    }
    private val installed by lazy { InstalledModelPacks(privateRoot, policy) }

    fun approvedPacks(): List<ModelPack> = policy.approvedPacks()
    fun installedPacks(): List<ModelPack> {
        installed.initialize()
        return installed.installed()
    }

    internal fun gatewaySelection(pack: ModelPack): ModelGenerationStore.Selection? =
        if (policy.resolve(pack.id) == pack) installed.selection(pack) else null

    internal fun pivotSelections(first: ModelPack, second: ModelPack): List<ModelGenerationStore.Selection>? =
        synchronized(ModelGenerationStore) {
            val firstSelection = gatewaySelection(first) ?: return@synchronized null
            val secondSelection = gatewaySelection(second) ?: return@synchronized null
            listOf(firstSelection, secondSelection)
        }

    internal fun gatewayLeases(
        selections: List<ModelGenerationStore.Selection>,
        cancelled: () -> Boolean,
    ): List<ModelGenerationStore.Lease>? = installed.leaseAll(selections, cancelled)

    fun activate(stage: QuarantinedPack, engine: String, commit: ((() -> Unit) -> Unit) = { it() },
        cancelled: () -> Boolean = { false }) =
        installed.activate(stage, engine, commit, cancelled)
    fun remove(packId: String) = installed.remove(policy.resolve(packId))
    companion object {
        private val gate = AcquisitionGate()
    }

    private fun acquire(packId: String, source: ((() -> Boolean) -> ModelSource), representation: ModelRepresentation, cancelled: () -> Boolean): QuarantinedPack {
        val pack = policy.resolve(packId)
        val timeout = pack.assets.fold(0L) { total, asset -> total + deadlineMillis(asset.wire.length) }
        return gate.run(timeout, cancelled) { stopped ->
            ModelQuarantine(java.io.File(privateRoot, "model-quarantine"), stopped)
                .acquire(policy, packId, source(stopped), representation)
        }
    }

    fun download(packId: String, cancelled: () -> Boolean = { false }): QuarantinedPack =
        acquire(packId, { HttpsModelSource(it) }, ModelRepresentation.WIRE, cancelled)

    /** Files must be locally owned, regular files. The bytes must match the approved wire representation. */
    fun importWire(packId: String, files: Map<String, java.io.File>, cancelled: () -> Boolean = { false }): QuarantinedPack =
        acquire(packId, { localFiles(files) }, ModelRepresentation.WIRE, cancelled)

    /** A legacy file is accepted only as the exact approved decoded representation for its role. */
    fun copyLegacy(packId: String, files: Map<String, java.io.File>, cancelled: () -> Boolean = { false }): QuarantinedPack =
        acquire(packId, { localFiles(files) }, ModelRepresentation.INSTALLED_LEGACY, cancelled)

    private fun localFiles(files: Map<String, java.io.File>) = ModelSource { asset, _ ->
        val file = files[asset.role] ?: throw java.io.IOException("missing source for approved role")
        val sourceRoot = java.io.File(privateRoot, "model-imports")
        if (sourceRoot.absoluteFile != sourceRoot.canonicalFile || file.absoluteFile.parentFile != sourceRoot || file.name == "." || file.name == "..")
            throw java.io.IOException("source must be a direct child of private model-imports")
        val fd = android.system.Os.open(file.absolutePath, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or android.system.OsConstants.O_NONBLOCK or O_CLOEXEC_COMPAT, 0)
        try {
            if (!android.system.OsConstants.S_ISREG(android.system.Os.fstat(fd).st_mode))
                throw java.io.IOException("source must be a regular file")
            object : java.io.FilterInputStream(java.io.FileInputStream(fd)) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    var failure: Throwable? = null
                    try { super.close() } catch (error: Throwable) { failure = error }
                    try { android.system.Os.close(fd) } catch (error: Throwable) {
                        if (failure == null) failure = error else failure.addSuppressed(error)
                    }
                    if (failure != null) throw failure
                }
            }
        } catch (failure: Throwable) {
            try { android.system.Os.close(fd) } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            throw failure
        }
    }
}
