package dev.davidv.translator.engine

import dev.davidv.translator.gateway.VerifiedLanguageSnapshot
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelGenerationStore
import dev.davidv.translator.models.ModelPack
import dev.davidv.translator.scheduler.Admission
import dev.davidv.translator.scheduler.BoundedTranslationScheduler
import dev.davidv.translator.scheduler.EngineCancellation
import dev.davidv.translator.scheduler.Outcome
import dev.davidv.translator.scheduler.Request
import dev.davidv.translator.scheduler.SelectedModelUnavailable
import dev.davidv.translator.scheduler.Session
import dev.davidv.translator.scheduler.SessionOpening
import dev.davidv.translator.scheduler.TranslationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Only gateway-created snapshots can name a generation. */
internal class ApprovedSnapshot(val selection: ModelGenerationStore.Selection, private val pack: ModelPack) : VerifiedLanguageSnapshot {
    override fun supports(source: String?, target: String) = source == pack.source && target == pack.target
}

/** Handles share one process scheduler so the standalone screen and Binder service cannot race native calls. */
internal class TranslationGateway private constructor(private val shared: SharedGateway) : AutoCloseable {
    private val released = AtomicBoolean()

    fun openSession(): SessionOpening = shared.scheduler.openSession()
    fun submit(session: Session, text: String, pack: ModelPack, callback: (Outcome) -> Unit): Admission {
        val snapshot = shared.models.gatewaySelection(pack)?.let { ApprovedSnapshot(it, pack) }
        return shared.scheduler.submit(session, text, pack.source, pack.target, snapshot, callback)
    }
    fun cancel(session: Session, request: Request) = shared.scheduler.cancel(session, request)
    fun closeSession(session: Session) = shared.scheduler.closeSession(session)
    override fun close() {
        if (released.compareAndSet(false, true)) release(shared)
    }

    private class SharedGateway(val models: HardenedModels) {
        val adapter = GatewayEngine(acquire = models::gatewayLease, open = HardenedEngine::open)
        val scheduler = BoundedTranslationScheduler(adapter)
        @Volatile var closing = false
        @Volatile var poisoned = false

        fun close(afterDrain: (Boolean) -> Unit) {
            scheduler.close()
            drain.execute {
                scheduler.awaitWorker()
                poisoned = adapter.isPoisoned()
                afterDrain(poisoned)
            }
        }
    }

    companion object {
        private val lock = Any()
        private val creation = Mutex()
        private var shared: SharedGateway? = null
        private var references = 0
        private val claimed = AtomicBoolean()
        private val drain = Executors.newSingleThreadExecutor { task -> Thread(task, "gateway-drain").apply { isDaemon = true } }

        /** Reads verified activation state off the caller's thread and returns a reference-counted handle. */
        suspend fun create(models: HardenedModels): TranslationGateway = creation.withLock {
            while (true) {
                val existing = synchronized(lock) {
                    shared?.takeIf { !it.closing }?.also { references++ }
                }
                if (existing != null) return@withLock TranslationGateway(existing)
                val closing = synchronized(lock) { shared?.takeIf { it.closing } }
                if (closing?.poisoned == true) throw IllegalStateException("gateway native cleanup failed")
                if (closing != null || !claimed.compareAndSet(false, true)) {
                    delay(25)
                    continue
                }
                try {
                    val created = withContext(Dispatchers.IO) {
                        models.installedPacks()
                        SharedGateway(models)
                    }
                    synchronized(lock) { shared = created; references = 1 }
                    return@withLock TranslationGateway(created)
                } catch (failure: Throwable) {
                    claimed.set(false)
                    throw failure
                }
            }
            error("unreachable")
        }

        private fun release(gateway: SharedGateway) {
            val closeNow = synchronized(lock) {
                if (shared !== gateway) return
                references--
                check(references >= 0)
                if (references == 0) gateway.also { it.closing = true } else null
            } ?: return
            closeNow.close { poisoned ->
                synchronized(lock) {
                    if (shared === closeNow) {
                        closeNow.poisoned = poisoned
                        if (!poisoned) {
                            shared = null
                            claimed.set(false)
                        }
                    }
                }
            }
        }
    }
}

/** Testable adapter; production supplies only the private store and verified native loader. */
internal class GatewayEngine(
    private val acquire: (ModelGenerationStore.Selection, () -> Boolean) -> ModelGenerationStore.Lease?,
    private val open: (ModelGenerationStore.Lease) -> VerifiedEngine,
) : TranslationEngine {
    @Volatile private var poisoned = false
    fun isPoisoned(): Boolean = poisoned

    override fun translate(text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot): String =
        throw IllegalStateException("request cancellation required")

    override fun translate(text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot,
        cancellation: EngineCancellation): String {
        if (poisoned) throw EngineException(EngineFailure.CLOSED)
        val selection = (snapshot as? ApprovedSnapshot)?.selection ?: throw SelectedModelUnavailable()
        if (cancellation.isCancelled) throw EngineException(EngineFailure.CLOSED)
        val lease = try { acquire(selection) { cancellation.isCancelled } } catch (_: java.util.concurrent.CancellationException) {
            throw EngineException(EngineFailure.CLOSED)
        } catch (_: Throwable) { throw SelectedModelUnavailable() } ?: throw SelectedModelUnavailable()
        if (cancellation.isCancelled) {
            lease.close()
            throw EngineException(EngineFailure.CLOSED)
        }
        val engine = try { open(lease) } catch (failure: EngineException) {
            if (failure.ownershipUncertain) poisoned = true
            throw failure
        } catch (_: Throwable) {
            // An unproven native load failure may have retained the lease.
            poisoned = true
            throw EngineException(EngineFailure.LOAD)
        }
        try {
            val request = engine.request()
            cancellation.onCancel { request.cancel() }
            return engine.translate(request, text) ?: throw EngineException(EngineFailure.TRANSLATE)
        } finally {
            try { engine.close() } catch (_: Throwable) {
                // Unknown native destruction retains its lease; never open another route.
                poisoned = true
                throw EngineException(EngineFailure.SHUTDOWN)
            }
        }
    }
}
