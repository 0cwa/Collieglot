package dev.davidv.translator.engine

import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelGenerationStore
import uniffi.bindings.VerifiedCancellation
import uniffi.bindings.VerifiedEngineException
import uniffi.bindings.VerifiedNativeEngine as NativeEngine

/** The caller selects an approved pack; paths come exclusively from its lease. */
internal class HardenedEngine(private val models: HardenedModels) {
    fun open(lease: ModelGenerationStore.Lease): VerifiedEngine = VerifiedEngine.load(lease, UniFfiLoader)
    fun open(packId: String): VerifiedEngine {
        val lease = try { models.lease(packId, ENGINE) } catch (_: Throwable) { throw EngineException(EngineFailure.LOAD) }
            ?: throw EngineException(EngineFailure.LOAD)
        return VerifiedEngine.load(lease, UniFfiLoader)
    }

    companion object { private const val ENGINE = "slimt-intgemm-alpha-v1" }
}

private class Cancellation(val handle: VerifiedCancellation) : NativeCancellation {
    override fun cancel() = handle.cancel()
    override fun close() = handle.close()
}

private object UniFfiLoader : VerifiedNativeLoader {
    override fun load(generationDirectory: String): VerifiedNativeEngine {
        val handle = try { NativeEngine.load(generationDirectory) }
        catch (_: VerifiedEngineException.Load) { throw NativeLoadRejected() }
        return object : VerifiedNativeEngine {
            override fun cancellation(): NativeCancellation = Cancellation(VerifiedCancellation())
            override fun translate(text: String, cancellation: NativeCancellation): String? =
                handle.translate(text, (cancellation as Cancellation).handle)
            override fun destroy() { handle.shutdown(); handle.close() }
        }
    }
}
