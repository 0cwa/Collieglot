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

    fun translate(
        text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot,
        cancellation: EngineCancellation,
    ): String = translate(text, source, target, snapshot)
}

/** Fixed, content-free failure for a selected generation that is no longer available. */
class SelectedModelUnavailable : Exception()
class SelectedLanguageUnsupported : Exception()

/** Supplies cancellation to one engine call. An engine hook must be request-owned and non-blocking. */
class EngineCancellation internal constructor() {
    @Volatile var isCancelled: Boolean = false
        private set
    private var registered = false
    private var released = false
    private var hook: (() -> Unit)? = null

    /** Register once during the engine call. Cancellation before registration is delivered here. */
    fun onCancel(action: () -> Unit) {
        val notify = synchronized(this) {
            check(!registered && !released)
            registered = true
            if (isCancelled) action else {
                hook = action
                null
            }
        }
        dispatchCancellation(notify)
    }

    @Synchronized internal fun request(): (() -> Unit)? {
        if (isCancelled) return null
        isCancelled = true
        val notify = hook
        hook = null
        return notify
    }

    @Synchronized internal fun release() {
        released = true
        hook = null
    }
}

private fun dispatchCancellation(notify: (() -> Unit)?) {
    try {
        notify?.invoke()
    } catch (_: Throwable) {
        // Cancellation is terminal even if its cooperative hook fails.
    }
}

sealed class Outcome {
    /** Apply only while the exact session and request remain current and the monotonic deadline has not elapsed. */
    data class Success(val text: String, val acceptedAtMillis: Long) : Outcome()
    data class Failure(val error: TranslationError) : Outcome()
}

/** Opaque identity tokens are compared by identity, not caller-supplied strings. */
class Session internal constructor(internal val waitForActiveCancellationDrain: Boolean)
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
        var cancelAfterDrain: Boolean = false,
        val cancellation: EngineCancellation = EngineCancellation(),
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

    @Synchronized fun openSession(waitForActiveCancellationDrain: Boolean = false): SessionOpening {
        if (closed) return SessionOpening.Closed
        return SessionOpening.Opened(Session(waitForActiveCancellationDrain).also { sessions.add(it) })
    }

    fun submit(session: Session, text: String, source: String?, target: String,
               snapshot: VerifiedLanguageSnapshot?, callback: (Outcome) -> Unit): Admission {
        synchronized(this) { if (closed || session !in sessions) return Admission.Rejected(TranslationError.CANCELLED) }
        val error = try { TranslationPolicy.input(text, source, target, snapshot) } catch (_: Exception) { TranslationError.INTERNAL_ERROR }
        if (error != null) return Admission.Rejected(error)
        val (admission, notify) = synchronized(this) {
            if (closed || session !in sessions) return Admission.Rejected(TranslationError.CANCELLED)
            val notify = expireLocked(clockMillis())
            val count = outstanding[session] ?: 0
            val result = if (count >= 2 || (active != null && queue.size >= 4) || !deliverySlots.tryAcquire()) {
                Admission.Rejected(TranslationError.BUSY)
            } else {
                outstanding[session] = count + 1
                val work = Work(session, Request(), text, source, target, snapshot!!, clockMillis(), callback)
                if (active == null) startLocked(work) else { work.wasQueued = true; queue.addLast(work) }
                Admission.Accepted(work.request)
            }
            result to notify
        }
        dispatchCancellation(notify)
        return admission
    }

    fun cancel(session: Session, request: Request) {
        val notify = synchronized(this) {
            if (session !in sessions) return
            val work = queue.firstOrNull { it.session === session && it.request === request }
            if (work != null) {
                queue.remove(work)
                finishLocked(work, Outcome.Failure(TranslationError.CANCELLED))
                return
            }
            active?.takeIf { !it.terminal && it.session === session && it.request === request }
                ?.let {
                    if (it.session.waitForActiveCancellationDrain) {
                        it.cancelAfterDrain = true
                        it.cancellation.request()
                    } else {
                        terminateActiveLocked(it, TranslationError.CANCELLED)
                    }
                }
        }
        dispatchCancellation(notify)
    }

    fun closeSession(session: Session) {
        val notify = synchronized(this) {
            if (!sessions.remove(session)) return
            pending.filter { it.session === session }.toList().forEach {
                if (delivery.remove(it)) { pending.remove(it); it.clear(); release(it.session) }
            }
            val removed = queue.filter { it.session === session }
            queue.removeAll(removed.toSet())
            removed.forEach { it.terminal = true; it.callback = null; release(it.session) }
            active?.takeIf { it.session === session && !it.terminal }?.let(::suppressActiveLocked)
        }
        dispatchCancellation(notify)
    }

    fun expire() {
        val notify = synchronized(this) { expireLocked(clockMillis()) }
        dispatchCancellation(notify)
    }

    private fun expireLocked(now: Long): (() -> Unit)? {
        val expired = queue.filter { now - it.accepted >= 10_000 || now - it.accepted >= 30_000 }
        expired.forEach { queue.remove(it); finishLocked(it, Outcome.Failure(TranslationError.TIMEOUT)) }
        return active?.takeIf { !it.terminal && !it.cancelAfterDrain && now - it.accepted >= 30_000 }
            ?.let { terminateActiveLocked(it, TranslationError.TIMEOUT) }
    }

    private fun terminateActiveLocked(work: Work, error: TranslationError): (() -> Unit)? {
        val notify = work.cancellation.request()
        finishLocked(work, Outcome.Failure(error))
        return notify
    }

    private fun suppressActiveLocked(work: Work): (() -> Unit)? {
        work.terminal = true
        work.callback = null
        release(work.session)
        return work.cancellation.request()
    }
    private fun startLocked(work: Work) {
        active = work
        worker.execute {
            // The active slot is held until the engine returns, including after cancellation.
            val claimed = synchronized(this) {
                val now = clockMillis()
                if (!work.terminal && !work.cancelAfterDrain &&
                    (now - work.accepted >= 30_000 || (work.wasQueued && now - work.accepted >= 10_000))
                ) {
                    finishLocked(work, Outcome.Failure(TranslationError.TIMEOUT))
                }
                !work.terminal && !work.cancelAfterDrain && !closed && work.session in sessions
            }
            val result = if (!claimed) null else try {
                val text = engine.translate(work.text, work.source, work.target, work.snapshot, work.cancellation)
                TranslationPolicy.output(text)?.let { Outcome.Failure(it) } ?: Outcome.Success(text, work.accepted)
            } catch (_: SelectedModelUnavailable) {
                Outcome.Failure(TranslationError.MODEL_NOT_INSTALLED)
            } catch (_: SelectedLanguageUnsupported) {
                Outcome.Failure(TranslationError.UNSUPPORTED_LANGUAGE)
            } catch (_: Throwable) {
                Outcome.Failure(TranslationError.ENGINE_UNAVAILABLE)
            } finally {
                work.cancellation.release()
            }
            val notify = synchronized(this) {
                val notify = expireLocked(clockMillis())
                active = null
                if (work.cancelAfterDrain) {
                    finishLocked(work, Outcome.Failure(TranslationError.CANCELLED))
                } else if (result != null) {
                    finishLocked(work, result)
                }
                while (queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    if (!next.terminal && next.session in sessions) { startLocked(next); break }
                }
                notify
            }
            dispatchCancellation(notify)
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
        val notify = synchronized(this) {
            closed = true
            sessions.clear()
            pending.toList().forEach { if (delivery.remove(it)) { pending.remove(it); it.clear(); release(it.session) } }
            queue.forEach { it.terminal = true; it.callback = null; release(it.session) }
            queue.clear()
            active?.takeIf { !it.terminal }?.let(::suppressActiveLocked)
        }
        timer.shutdownNow()
        worker.shutdown()
        delivery.shutdown()
        dispatchCancellation(notify)
    }

    /** Wait for the native worker, including cancelled calls, to actually return. */
    internal fun awaitWorker() {
        var interrupted = false
        try {
            while (true) {
                try { if (worker.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) return }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
}
