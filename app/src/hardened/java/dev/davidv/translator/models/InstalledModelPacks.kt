package dev.davidv.translator.models

import java.io.File
import java.io.IOException

/** Each approved pack has its own active generation, rollback record, and leases. */
internal class InstalledModelPacks(private val privateRoot: File, private val policy: ModelPolicy) {
    fun initialize() {
        for (pack in policy.approvedPacks()) {
            val root = root(pack)
            if (root.exists()) {
                try { ModelGenerationStore.startup(root) } catch (_: IOException) {
                    // A damaged activation record must not hide other packs.
                }
            }
        }
    }

    fun installed(): List<ModelPack> = policy.approvedPacks().filter { pack ->
        val selected = selection(pack) ?: return@filter false
        ModelGenerationStore.hasReadableGeneration(root(pack), selected, pack)
    }

    fun selection(pack: ModelPack): ModelGenerationStore.Selection? =
        ModelGenerationStore.selection(root(pack))?.takeIf {
            ModelGenerationStore.matchesPack(it, pack) &&
                (it.policyDigest == ModelGenerationStore.packStamp(pack) || isLegacyStamp(pack, it.policyDigest))
        }

    fun lease(selected: ModelGenerationStore.Selection, cancelled: () -> Boolean): ModelGenerationStore.Lease? {
        val pack = policy.resolve(selected.packId)
        if (selection(pack) != selected) return null
        val root = root(pack)
        val lease = try {
            ModelGenerationStore.leaseExpected(root, pack.id, policy, selected.policyDigest,
                pack.engine, selected, cancelled)
        } catch (error: IOException) {
            ModelGenerationStore.forgetUnavailableSelection(root, selected)
            throw error
        }
        if (lease == null) ModelGenerationStore.forgetUnavailableSelection(root, selected)
        return lease
    }

    /** Acquire the requested generations as a unit before the first engine starts. */
    fun leaseAll(
        selections: List<ModelGenerationStore.Selection>,
        cancelled: () -> Boolean,
    ): List<ModelGenerationStore.Lease>? = synchronized(ModelGenerationStore) {
        val acquired = ArrayList<ModelGenerationStore.Lease>(selections.size)
        var complete = false
        try {
            for (selection in selections) {
                val lease = lease(selection, cancelled) ?: return@synchronized null
                acquired.add(lease)
            }
            complete = true
            acquired
        } finally {
            if (!complete) acquired.forEach(ModelGenerationStore.Lease::close)
        }
    }

    fun activate(stage: QuarantinedPack, engine: String, commit: ((() -> Unit) -> Unit), cancelled: () -> Boolean) {
        val pack = policy.resolve(stage.pack.id)
        val root = root(pack)
        ModelGenerationStore.startup(root)
        val stamp = selection(pack)?.policyDigest ?: ModelGenerationStore.packStamp(pack)
        ModelGenerationStore.activate(root, stage, policy, stamp, engine, commit, cancelled)
    }

    fun remove(pack: ModelPack) = ModelGenerationStore.remove(root(pack))

    internal fun activeGenerationDir(pack: ModelPack): File? {
        val selected = selection(pack) ?: return null
        val packRoot = root(pack)
        if (!ModelGenerationStore.hasReadableGeneration(packRoot, selected, pack)) return null
        return File(packRoot, selected.generation)
    }

    private fun root(pack: ModelPack) = File(privateRoot,
        if (pack.id == LEGACY_PACK) "model-generations" else "model-generations-${pack.id}")

    private fun isLegacyStamp(pack: ModelPack, stamp: String) =
        pack.id == LEGACY_PACK && pack.source == "es" && pack.target == "en" && stamp == LEGACY_POLICY_STAMP

    private companion object {
        const val LEGACY_PACK = "mozilla-base-memory-es-en"
        // Collieglot 0.1.0 stored the digest of the entire bundled inventory.
        const val LEGACY_POLICY_STAMP = "4e0e1b1bcd26861bf4606c8c557f8db7ff2f33ee50f0154c3c4b956a2a4a7e57"
    }
}
