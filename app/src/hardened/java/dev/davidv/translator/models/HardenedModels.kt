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
    private val policyBytes: ByteArray by lazy { app.assets.open("model-policy.json").use { it.readBytes() } }
    private val policy: ModelPolicy by lazy { ModelPolicy.parseBundled(policyBytes.toString(Charsets.UTF_8)) }
    private val policyDigest: String by lazy {
        java.security.MessageDigest.getInstance("SHA-256").digest(policyBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private val generations get() = java.io.File(privateRoot, "model-generations")
    /** Call off the main thread before publishing a gateway to callers. */
    internal fun initializeGateway() {
        val pack = policy.resolve(GATEWAY_PACK)
        check(pack.source == "es" && pack.target == "en" && pack.engine == GATEWAY_ENGINE)
        policyDigest // Resolve bundled policy identity before nonblocking submission.
        ModelGenerationStore.startup(generations)
    }

    internal fun gatewaySelection(): ModelGenerationStore.Selection? =
        ModelGenerationStore.selection(generations)?.takeIf { it.packId == GATEWAY_PACK && it.policyDigest == policyDigest }

    internal fun gatewayLease(selection: ModelGenerationStore.Selection, cancelled: () -> Boolean): ModelGenerationStore.Lease? =
        ModelGenerationStore.leaseExpected(generations, GATEWAY_PACK, policy, policyDigest, GATEWAY_ENGINE, selection, cancelled)

    fun activate(stage: QuarantinedPack, engine: String, commit: ((() -> Unit) -> Unit) = { it() },
        cancelled: () -> Boolean = { false }) =
        ModelGenerationStore.activate(generations, stage, policy, policyDigest, engine, commit, cancelled)
    fun lease(packId: String, engine: String): ModelGenerationStore.Lease? = ModelGenerationStore.lease(generations, packId, policy, policyDigest, engine)
    fun rollback(packId: String, engine: String): Boolean = ModelGenerationStore.rollback(generations, packId, policy, policyDigest, engine)
    fun remove() = ModelGenerationStore.remove(generations)
    fun collect() = ModelGenerationStore.collect(generations)
    fun takeCleanupError(): java.io.IOException? = ModelGenerationStore.takeCleanupError(generations)
    companion object {
        internal const val GATEWAY_PACK = "mozilla-base-memory-es-en"
        internal const val GATEWAY_ENGINE = "slimt-intgemm-alpha-v1"
        private val gate = AcquisitionGate()
    }

    private fun acquire(packId: String, source: ((() -> Boolean) -> ModelSource), representation: ModelRepresentation, cancelled: () -> Boolean): QuarantinedPack {
        ModelGenerationStore.startup(generations)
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
