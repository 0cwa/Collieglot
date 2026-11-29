package dev.davidv.translator.models

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One real worker at a time, including workers whose caller has stopped waiting. */
internal class AcquisitionGate {
    private val slot = Semaphore(1)
    fun run(timeoutMillis: Long, cancelled: () -> Boolean, work: (() -> Boolean) -> QuarantinedPack): QuarantinedPack {
        if (!slot.tryAcquire()) throw IOException("another model acquisition is in progress")
        val lock = Object()
        var abandoned = false
        var finished = false
        var result: QuarantinedPack? = null
        var failure: Throwable? = null
        val worker = Thread {
            var value: QuarantinedPack? = null
            var error: Throwable? = null
            try { value = work { synchronized(lock) { abandoned } || cancelled() } }
            catch (e: Throwable) { error = e }
            val dispose = synchronized(lock) {
                val late = if (abandoned) value else null
                if (!abandoned) { result = value; failure = error }
                finished = true
                lock.notifyAll()
                late
            }
            try { dispose?.close() } finally { slot.release() }
        }
        try { worker.start() } catch (e: Throwable) { slot.release(); throw e }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        try { synchronized(lock) {
            while (!finished) {
                val remaining = deadline - System.nanoTime()
                if (cancelled() || remaining <= 0) {
                    abandoned = true
                    worker.interrupt()
                    throw if (cancelled()) CancellationException("model acquisition cancelled") else IOException("model acquisition deadline exceeded")
                }
                try { lock.wait(minOf(100L, maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remaining)))) }
                catch (e: InterruptedException) {
                    abandoned = true
                    worker.interrupt()
                    Thread.currentThread().interrupt()
                    val unclaimed = result
                    result = null
                    throw InterruptedResult(unclaimed)
                }
            }
            failure?.let { throw it }
            if (cancelled() || Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) {
                val expired = result
                result = null
                // Cleanup occurs after releasing the monitor below.
                throw ExpiredResult(expired)
            }
            return result ?: throw IOException("model acquisition failed")
        } } catch (expired: ExpiredResult) { expired.pack?.close(); throw IOException("model acquisition expired") }
        catch (interrupted: InterruptedResult) { interrupted.pack?.close(); throw CancellationException("model acquisition interrupted") }
        catch (failure: Throwable) {
            val unclaimed = synchronized(lock) {
                abandoned = true
                val value = result
                result = null
                value
            }
            try { worker.interrupt() } catch (interruptFailure: Throwable) { failure.addSuppressed(interruptFailure) }
            try { unclaimed?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
}

private class ExpiredResult(val pack: QuarantinedPack?) : Exception()

private class InterruptedResult(val pack: QuarantinedPack?) : Exception()
