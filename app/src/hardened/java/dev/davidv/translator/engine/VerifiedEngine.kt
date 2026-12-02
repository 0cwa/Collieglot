package dev.davidv.translator.engine

import dev.davidv.translator.models.ModelGenerationStore
import java.io.Closeable

/** A request token is created before admission and can be cancelled before native entry. */
internal interface NativeCancellation : Closeable { fun cancel() }
internal interface VerifiedNativeEngine {
    fun cancellation(): NativeCancellation
    fun translate(text: String, cancellation: NativeCancellation): String?
    /** Returns only after native resources and all lazy reads are gone. */
    fun destroy()
}
internal fun interface VerifiedNativeLoader {
    fun load(generationDirectory: String): VerifiedNativeEngine
}

/** Only the loader may throw this after proving that constructor cleanup completed. */
internal class NativeLoadRejected : Exception()
internal enum class EngineFailure { LOAD, TRANSLATE, CLOSED, SHUTDOWN }
internal class EngineException(val failure: EngineFailure, val ownershipUncertain: Boolean = false) : Exception()

internal class VerifiedEngine private constructor(
    private val lease: ModelGenerationStore.Lease,
    private val native: VerifiedNativeEngine,
) : Closeable {
    private val lock = Object()
    internal inner class Request internal constructor() {
        internal val owner = this@VerifiedEngine
        internal var cancelled = false
        internal var used = false
        internal var token: NativeCancellation? = null
        fun cancel() = synchronized(lock) {
            cancelled = true
            try { token?.cancel() } catch (_: Throwable) { throw EngineException(EngineFailure.TRANSLATE) }
            Unit
        }
    }
    private var active: Request? = null
    private var closing = false
    private var destroyed = false
    private var failed = false

    fun request(): Request = synchronized(lock) {
        if (closing || destroyed || failed) throw EngineException(EngineFailure.CLOSED)
        Request()
    }

    fun translate(request: Request, text: String): String? {
        val token = synchronized(lock) {
            if (request.owner !== this || request.used || closing || destroyed || failed || active != null) throw EngineException(EngineFailure.CLOSED)
            request.used = true
            if (request.cancelled) return null
            try { native.cancellation() } catch (_: Throwable) { throw EngineException(EngineFailure.TRANSLATE) }
                .also { request.token = it; active = request }
        }
        var error: EngineException? = null
        var result: String? = null
        try { result = native.translate(text, token) }
        catch (_: Throwable) { error = EngineException(EngineFailure.TRANSLATE) }
        finally {
            synchronized(lock) {
                request.token = null
                try { token.close() } catch (_: Throwable) { if (error == null) error = EngineException(EngineFailure.TRANSLATE) }
                active = null; lock.notifyAll()
            }
        }
        if (error != null) throw error
        return result
    }

    override fun close() {
        var interrupted = false
        try {
            synchronized(lock) {
                while (closing && !destroyed && !failed) {
                    try { lock.wait() } catch (_: InterruptedException) { interrupted = true }
                }
                if (destroyed) return
                if (failed) throw EngineException(EngineFailure.SHUTDOWN)
                closing = true
                try {
                    try { active?.token?.cancel() } catch (_: Throwable) { /* Drain even if cancellation fails. */ }
                    while (active != null) {
                        try { lock.wait() } catch (_: InterruptedException) { interrupted = true }
                    }
                    native.destroy()
                    lease.close()
                    destroyed = true
                } catch (_: Throwable) {
                    // Uncertain destruction permanently retains the lease.
                    failed = true
                    throw EngineException(EngineFailure.SHUTDOWN)
                } finally { closing = false; lock.notifyAll() }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    companion object {
        fun load(lease: ModelGenerationStore.Lease, loader: VerifiedNativeLoader): VerifiedEngine {
            try {
                val roles = lease.pack.assets.map { it.role }
                val roleSet = roles.toSet()
                val supportedRoles = roleSet == setOf("model", "vocabulary", "shortlist") ||
                    roleSet == setOf("model", "source-vocabulary", "target-vocabulary", "shortlist")
                if (lease.pack.engine != "slimt-intgemm-alpha-v1" || roles.size != roleSet.size || !supportedRoles) {
                    lease.close()
                    throw EngineException(EngineFailure.LOAD)
                }
                val engine = try {
                    loader.load(lease.file("model").parentFile!!.path)
                } catch (_: NativeLoadRejected) {
                    lease.close()
                    throw EngineException(EngineFailure.LOAD)
                } catch (_: Throwable) {
                    throw EngineException(EngineFailure.LOAD, ownershipUncertain = true)
                }
                return VerifiedEngine(lease, engine)
            } catch (error: EngineException) { throw error }
            catch (_: Throwable) { throw EngineException(EngineFailure.LOAD, ownershipUncertain = true) }
        }
    }
}
