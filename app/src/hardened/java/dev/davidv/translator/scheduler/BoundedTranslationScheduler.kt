package dev.davidv.translator.scheduler

import dev.davidv.translator.gateway.TranslationError
import dev.davidv.translator.gateway.TranslationPolicy
import dev.davidv.translator.gateway.VerifiedLanguageSnapshot
import java.util.ArrayDeque
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor

/** The adapter owns its verified snapshot lease until this call actually returns. */
fun interface TranslationEngine {
    fun translate(text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot): String
}

sealed class Outcome {
    /** Apply only while the exact session and request remain current and the monotonic deadline has not elapsed. */
    data class Success(val text: String, val acceptedAtMillis: Long) : Outcome()
    data class Failure(val error: TranslationError) : Outcome()
}

/** Opaque identity tokens are compared by identity, not caller-supplied strings. */
class Session internal constructor()
class Request internal constructor()
sealed class SessionOpening {
    data class Opened(val session: Session) : SessionOpening()
    data object Closed : SessionOpening()
}
sealed class Admission {
    data class Accepted(val request: Request) : Admission()
    data class Rejected(val error: TranslationError) : Admission()
}

class BoundedTranslationScheduler(
    private val engine: TranslationEngine,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val worker: ExecutorService = Executors.newSingleThreadExecutor(),
) : AutoCloseable {
    private class Work(
        val session: Session, val request: Request, val text: String, val source: String?,
        val target: String, val snapshot: VerifiedLanguageSnapshot, val accepted: Long,
        var callback: ((Outcome) -> Unit)?,
        var terminal: Boolean = false,
        var wasQueued: Boolean = false,
    )
    private val sessions = Collections.newSetFromMap(WeakHashMap<Session, Boolean>())
    private val pending = mutableSetOf<Delivery>()
    private val outstanding = mutableMapOf<Session, Int>()
    private fun release(session: Session) {
        val remaining = (outstanding[session] ?: 1) - 1
        if (remaining == 0) outstanding.remove(session) else outstanding[session] = remaining
        deliverySlots.release()
    }
    private val queue = ArrayDeque<Work>()
    private var active: Work? = null
    private var closed = false
    private val deliverySlots = Semaphore(5)
    private val delivery = ThreadPoolExecutor(5, 5, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(5))
    private val timer = Executors.newSingleThreadScheduledExecutor()

    init { timer.scheduleAtFixedRate({ expire() }, 25, 25, TimeUnit.MILLISECONDS) }

    @Synchronized fun openSession(): SessionOpening {
        if (closed) return SessionOpening.Closed
        return SessionOpening.Opened(Session().also { sessions.add(it) })
    }

    fun submit(session: Session, text: String, source: String?, target: String,
               snapshot: VerifiedLanguageSnapshot?, callback: (Outcome) -> Unit): Admission {
        synchronized(this) { if (closed || session !in sessions) return Admission.Rejected(TranslationError.CANCELLED) }
        val error = try { TranslationPolicy.input(text, source, target, snapshot) } catch (_: Exception) { TranslationError.INTERNAL_ERROR }
        if (error != null) return Admission.Rejected(error)
        synchronized(this) {
            if (closed || session !in sessions) return Admission.Rejected(TranslationError.CANCELLED)
            expireLocked(clockMillis())
            val count = outstanding[session] ?: 0
            if (count >= 2 || (active != null && queue.size >= 4) || !deliverySlots.tryAcquire()) {
                return Admission.Rejected(TranslationError.BUSY)
            }
            outstanding[session] = count + 1
            val work = Work(session, Request(), text, source, target, snapshot!!, clockMillis(), callback)
            if (active == null) startLocked(work) else { work.wasQueued = true; queue.addLast(work) }
            return Admission.Accepted(work.request)
        }
    }

    @Synchronized fun cancel(session: Session, request: Request) {
        if (session !in sessions) return
        val work = queue.firstOrNull { it.session === session && it.request === request }
        if (work != null) { queue.remove(work); finishLocked(work, Outcome.Failure(TranslationError.CANCELLED)); return }
        active?.takeIf { it.session === session && it.request === request }?.let { finishLocked(it, Outcome.Failure(TranslationError.CANCELLED)) }
    }

    @Synchronized fun closeSession(session: Session) {
        if (!sessions.remove(session)) return
        pending.filter { it.session === session }.toList().forEach {
            if (delivery.remove(it)) { pending.remove(it); it.clear(); release(it.session) }
        }
        val removed = queue.filter { it.session === session }
        queue.removeAll(removed.toSet())
        removed.forEach { it.terminal = true; it.callback = null; release(it.session) }
        active?.takeIf { it.session === session && !it.terminal }?.let { it.terminal = true; it.callback = null; release(it.session) }
    }

    @Synchronized fun expire() { expireLocked(clockMillis()) }
    private fun expireLocked(now: Long) {
        val expired = queue.filter { now - it.accepted >= 10_000 || now - it.accepted >= 30_000 }
        expired.forEach { queue.remove(it); finishLocked(it, Outcome.Failure(TranslationError.TIMEOUT)) }
        active?.takeIf { now - it.accepted >= 30_000 }?.let { finishLocked(it, Outcome.Failure(TranslationError.TIMEOUT)) }
    }
    private fun startLocked(work: Work) {
        active = work
        worker.execute {
            // Claim commits the active slot to this engine call. Cancellation after this
            // point suppresses output but cannot guarantee that native entry is prevented.
            val claimed = synchronized(this) {
                val now = clockMillis()
                if (!work.terminal && (now - work.accepted >= 30_000 || (work.wasQueued && now - work.accepted >= 10_000))) {
                    finishLocked(work, Outcome.Failure(TranslationError.TIMEOUT))
                }
                !work.terminal && !closed && work.session in sessions
            }
            val result = if (!claimed) null else try {
                val text = engine.translate(work.text, work.source, work.target, work.snapshot)
                TranslationPolicy.output(text)?.let { Outcome.Failure(it) } ?: Outcome.Success(text, work.accepted)
            } catch (_: Throwable) { Outcome.Failure(TranslationError.ENGINE_UNAVAILABLE) }
            synchronized(this) {
                expireLocked(clockMillis())
                if (result != null) finishLocked(work, result)
                active = null
                while (queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    if (!next.terminal && next.session in sessions) { startLocked(next); break }
                }
            }
        }
    }
    /** Delivery begins when it claims the live session under this monitor. Close suppresses
     * unclaimed deliveries. Once claimed, the UI must check the same session identity again
     * when applying the callback, because close can race with an already running callback.
     * The UI owner must also check the request identity and `clockMillis() - acceptedAtMillis < 30000`
     * atomically with applying success, using the same monotonic clock. */
    private inner class Delivery(val session: Session, var callback: ((Outcome) -> Unit)?, var outcome: Outcome?, val accepted: Long) : Runnable {
        fun clear() { callback = null; outcome = null }
        override fun run() {
            val pair = synchronized(this@BoundedTranslationScheduler) {
                pending.remove(this)
                val result = if (!closed && session in sessions) callback?.let { cb -> outcome?.let { cb to if (it is Outcome.Success && clockMillis() - accepted >= 30_000) Outcome.Failure(TranslationError.TIMEOUT) else it } } else null
                clear()
                result
            }
            try { if (pair != null) try { pair.first(pair.second) } catch (_: Throwable) { } }
            finally { synchronized(this@BoundedTranslationScheduler) { release(session) } }
        }
    }
    private fun finishLocked(work: Work, outcome: Outcome) {
        if (work.terminal) return
        work.terminal = true
        val callback = checkNotNull(work.callback)
        work.callback = null
        val task = Delivery(work.session, callback, outcome, work.accepted)
        pending.add(task)
        delivery.execute(task)
    }
    override fun close() {
        synchronized(this) {
            closed = true
            sessions.clear()
            pending.toList().forEach { if (delivery.remove(it)) { pending.remove(it); it.clear(); release(it.session) } }
            queue.forEach { it.terminal = true; it.callback = null; release(it.session) }
            queue.clear()
            active?.takeIf { !it.terminal }?.let { it.terminal = true; it.callback = null; release(it.session) }
        }
        timer.shutdownNow()
        worker.shutdown()
        delivery.shutdown()
    }
}
