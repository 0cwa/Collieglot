package dev.davidv.translator.engine

import dev.davidv.translator.gateway.VerifiedLanguageSnapshot
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelGenerationStore
import dev.davidv.translator.scheduler.Admission
import dev.davidv.translator.scheduler.BoundedTranslationScheduler
import dev.davidv.translator.scheduler.EngineCancellation
import dev.davidv.translator.scheduler.Outcome
import dev.davidv.translator.scheduler.Request
import dev.davidv.translator.scheduler.SelectedLanguageUnsupported
import dev.davidv.translator.scheduler.SelectedModelUnavailable
import dev.davidv.translator.scheduler.Session
import dev.davidv.translator.scheduler.SessionOpening
import dev.davidv.translator.scheduler.TranslationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.bindings.detectLanguageRecord
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Only gateway-created snapshots can name a generation. */
private class ApprovedSnapshot(val selection: ModelGenerationStore.Selection) : VerifiedLanguageSnapshot {
    override fun supports(source: String?, target: String) = target == "en" && (source == null || source == "es")
}

/** A single scheduler owns all native calls. Every call unloads its route after it drains. */
internal class TranslationGateway private constructor(private val models: HardenedModels) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val adapter = GatewayEngine(
        acquire = models::gatewayLease,
        open = HardenedEngine(models)::open,
        detect = { text -> detectLanguageRecord(text, null)?.let { if (it.isReliable) it.language else null } },
    )
    private val scheduler = BoundedTranslationScheduler(adapter)

    fun openSession(): SessionOpening = scheduler.openSession()
    fun submit(session: Session, text: String, source: String?, target: String, callback: (Outcome) -> Unit): Admission {
        val snapshot = models.gatewaySelection()?.let(::ApprovedSnapshot)
        return scheduler.submit(session, text, source, target, snapshot, callback)
    }
    fun cancel(session: Session, request: Request) = scheduler.cancel(session, request)
    fun closeSession(session: Session) = scheduler.closeSession(session)
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scheduler.close()
        drain.execute {
            scheduler.awaitWorker()
            // A failed native cleanup can retain resources: do not admit a new gateway.
            if (!adapter.isPoisoned()) claimed.set(false)
        }
    }

    companion object {
        private val claimed = AtomicBoolean()
        private val drain = Executors.newSingleThreadExecutor { task -> Thread(task, "gateway-drain").apply { isDaemon = true } }
        /** Reads the activation record and bundled policy off the caller's thread. */
        suspend fun create(models: HardenedModels): TranslationGateway {
            check(claimed.compareAndSet(false, true)) { "gateway already active" }
            val created = AtomicReference<TranslationGateway?>()
            try {
                return withContext(Dispatchers.IO) {
                    models.initializeGateway()
                    TranslationGateway(models).also { created.set(it) }
                }
            } catch (failure: Throwable) {
                val gateway = created.get()
                if (gateway == null) claimed.set(false) else gateway.close()
                throw failure
            }
        }
    }
}

/** Testable adapter; production supplies only the private store and verified native loader. */
internal class GatewayEngine(
    private val acquire: (ModelGenerationStore.Selection, () -> Boolean) -> ModelGenerationStore.Lease?,
    private val open: (ModelGenerationStore.Lease) -> VerifiedEngine,
    private val detect: (String) -> String?,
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
        try {
            if (cancellation.isCancelled) throw EngineException(EngineFailure.CLOSED)
            if (source == null && detect(text) != "es") throw SelectedLanguageUnsupported()
            if (cancellation.isCancelled) throw EngineException(EngineFailure.CLOSED)
        } catch (failure: Throwable) {
            lease.close()
            throw failure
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
