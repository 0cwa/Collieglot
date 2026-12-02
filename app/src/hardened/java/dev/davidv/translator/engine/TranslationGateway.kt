package dev.davidv.translator.engine

import dev.davidv.translator.gateway.TranslationPolicy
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Only gateway-created snapshots can name a generation. */
internal class ApprovedSnapshot(
    val selections: List<ModelGenerationStore.Selection>,
    private val source: String,
    private val target: String,
) : VerifiedLanguageSnapshot {
    override fun supports(source: String?, target: String) = source == this.source && target == this.target
}

/** Handles share one process scheduler so the standalone screen and Binder service cannot race native calls. */
internal class TranslationGateway private constructor(private val shared: SharedGateway) : AutoCloseable {
    private val released = AtomicBoolean()

    fun openSession(waitForActiveCancellationDrain: Boolean = false): SessionOpening =
        shared.scheduler.openSession(waitForActiveCancellationDrain)
    fun submit(session: Session, text: String, pack: ModelPack, callback: (Outcome) -> Unit): Admission {
        val snapshot = shared.models.gatewaySelection(pack)?.let { ApprovedSnapshot(listOf(it), pack.source, pack.target) }
        return shared.scheduler.submit(session, text, pack.source, pack.target, snapshot, callback)
    }

    fun submitPivot(session: Session, text: String, first: ModelPack, second: ModelPack, callback: (Outcome) -> Unit): Admission {
        require(first.target == "en" && second.source == "en" && first.source != second.target)
        val snapshot = shared.models.pivotSelections(first, second)
            ?.let { ApprovedSnapshot(it, first.source, second.target) }
        return shared.scheduler.submit(session, text, first.source, second.target, snapshot, callback)
    }

    fun cancel(session: Session, request: Request) = shared.scheduler.cancel(session, request)
    fun closeSession(session: Session) = shared.scheduler.closeSession(session)
    override fun close() {
        if (released.compareAndSet(false, true)) release(shared)
    }

    private class SharedGateway(val models: HardenedModels) {
        val adapter = GatewayEngine(acquire = models::gatewayLeases, open = HardenedEngine::open)
        val scheduler = BoundedTranslationScheduler(adapter)
        var closing = false
        var poisoned = false

        fun close(afterDrain: (Boolean) -> Unit) {
            scheduler.close()
            drain.execute {
                scheduler.awaitWorker()
                afterDrain(adapter.isPoisoned())
            }
        }
    }

    companion object {
        private val lock = Any()
        private val creation = Mutex()
        private var shared: SharedGateway? = null
        private var references = 0
        private val drain = Executors.newSingleThreadExecutor { task -> Thread(task, "gateway-drain").apply { isDaemon = true } }

        /** Reads verified activation state off the caller's thread and returns a reference-counted handle. */
        suspend fun create(models: HardenedModels): TranslationGateway = creation.withLock {
            val existing = synchronized(lock) {
                shared?.also {
                    check(!it.closing) {
                        if (it.poisoned) "gateway native cleanup failed" else "gateway still draining"
                    }
                    references++
                }
            }
            if (existing != null) return@withLock TranslationGateway(existing)

            withContext(Dispatchers.IO) { models.installedPacks() }
            // Allocate only after returning from the cancellable dispatcher handoff.
            val created = SharedGateway(models)
            synchronized(lock) { shared = created; references = 1 }
            TranslationGateway(created)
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
                        if (!poisoned) shared = null
                    }
                }
            }
        }
    }
}

/** Testable adapter; production supplies only the private store and verified native loader. */
internal class GatewayEngine(
    private val acquire: (List<ModelGenerationStore.Selection>, () -> Boolean) -> List<ModelGenerationStore.Lease>?,
    private val open: (ModelGenerationStore.Lease) -> VerifiedEngine,
) : TranslationEngine {
    @Volatile private var poisoned = false
    fun isPoisoned(): Boolean = poisoned

    override fun translate(text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot): String =
        throw IllegalStateException("request cancellation required")

    override fun translate(text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot,
        cancellation: EngineCancellation): String {
        if (poisoned) throw EngineException(EngineFailure.CLOSED)
        val selections = (snapshot as? ApprovedSnapshot)?.selections ?: throw SelectedModelUnavailable()
        if (cancellation.isCancelled) throw EngineException(EngineFailure.CLOSED)

        val active = AtomicReference<VerifiedEngine.Request?>()
        cancellation.onCancel { active.get()?.cancel() }
        val leases = try { acquire(selections) { cancellation.isCancelled } } catch (_: java.util.concurrent.CancellationException) {
            throw EngineException(EngineFailure.CLOSED)
        } catch (_: Throwable) { throw SelectedModelUnavailable() } ?: throw SelectedModelUnavailable()
        val pending = ArrayDeque(leases)
        try {
            var translated = text
            while (pending.isNotEmpty()) {
                if (!TranslationPolicy.fitsInput(translated)) throw EngineException(EngineFailure.TRANSLATE)
                translated = translateStep(pending.removeFirst(), translated, active, cancellation)
            }
            return translated
        } finally {
            pending.forEach(ModelGenerationStore.Lease::close)
        }
    }

    private fun translateStep(
        lease: ModelGenerationStore.Lease,
        text: String,
        active: AtomicReference<VerifiedEngine.Request?>,
        cancellation: EngineCancellation,
    ): String {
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
            active.set(request)
            if (cancellation.isCancelled) request.cancel()
            return engine.translate(request, text) ?: throw EngineException(EngineFailure.TRANSLATE)
        } finally {
            active.set(null)
            try { engine.close() } catch (_: Throwable) {
                // Unknown native destruction retains its lease; never open another route.
                poisoned = true
                throw EngineException(EngineFailure.SHUTDOWN)
            }
        }
    }
}
