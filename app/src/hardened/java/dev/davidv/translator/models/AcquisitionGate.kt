package dev.davidv.translator.models

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One real worker at a time, including workers whose caller has stopped waiting. */
internal class AcquisitionGate(private val reportLateCleanup: (Throwable) -> Unit = { it.printStackTrace() }) {
  private val slot = Semaphore(1)

  fun run(
    timeoutMillis: Long,
    cancelled: () -> Boolean,
    work: (() -> Boolean) -> QuarantinedPack,
  ): QuarantinedPack {
    if (!slot.tryAcquire()) throw IOException("another model acquisition is in progress")
    val lock = Object()
    var abandoned = false
    var finished = false
    var result: QuarantinedPack? = null
    var failure: Throwable? = null
    val worker =
      try {
        Thread {
          var value: QuarantinedPack? = null
          var error: Throwable? = null
          try {
            value = work { synchronized(lock) { abandoned } || cancelled() }
          } catch (e: Throwable) {
            error = e
          }
          val dispose =
            synchronized(lock) {
              val late = if (abandoned) value else null
              if (!abandoned) {
                result = value
                failure = error
              }
              finished = true
              lock.notifyAll()
              late
            }
          try {
            dispose?.close()
          } catch (cleanup: Throwable) {
            reportLateCleanup(cleanup)
          } finally {
            slot.release()
          }
        }
      } catch (error: Throwable) {
        slot.release()
        throw error
      }
    try {
      worker.start()
    } catch (e: Throwable) {
      slot.release()
      throw e
    }
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    try {
      synchronized(lock) {
        while (!finished) {
          val remaining = deadline - System.nanoTime()
          val stopped = cancelled()
          if (stopped || remaining <= 0) {
            throw if (stopped) {
              CancellationException(
                "model acquisition cancelled",
              )
            } else {
              IOException("model acquisition deadline exceeded")
            }
          }
          try {
            lock.wait(minOf(100L, maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remaining))))
          } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("model acquisition interrupted")
          }
        }
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("model acquisition cancelled")
        if (System.nanoTime() >= deadline) throw IOException("model acquisition expired")
        failure?.let { throw it }
        return result ?: throw IOException("model acquisition failed")
      }
    } catch (failure: Throwable) {
      val unclaimed =
        synchronized(lock) {
          abandoned = true
          val value = result
          result = null
          value
        }
      try {
        worker.interrupt()
      } catch (interruptFailure: Throwable) {
        failure.addSuppressed(interruptFailure)
      }
      try {
        unclaimed?.close()
      } catch (cleanup: Throwable) {
        failure.addSuppressed(cleanup)
      }
      throw failure
    }
  }
}
