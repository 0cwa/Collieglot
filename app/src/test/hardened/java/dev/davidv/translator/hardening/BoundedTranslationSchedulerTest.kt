package dev.davidv.translator.hardening

import dev.davidv.translator.gateway.*
import dev.davidv.translator.scheduler.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class BoundedTranslationSchedulerTest {
    private val snapshot = object : VerifiedLanguageSnapshot {
        override fun supports(source: String?, target: String) = target == "en" && (source == null || source == "sv")
    }
    private fun open(scheduler: BoundedTranslationScheduler) = (scheduler.openSession() as SessionOpening.Opened).session
    private fun accepted(value: Admission) = (value as Admission.Accepted).request
    @Test fun policyBoundsAndLanguages() {
        assertNull(TranslationPolicy.input("a".repeat(8192), "sv", "en", snapshot))
        assertEquals(TranslationError.INPUT_TOO_LARGE, TranslationPolicy.input("a".repeat(8193), null, "en", snapshot))
        assertEquals(TranslationError.INVALID_INPUT, TranslationPolicy.input("x", null, "../en", snapshot))
        assertEquals(TranslationError.UNSUPPORTED_LANGUAGE, TranslationPolicy.input("x", null, "fr", snapshot))
        assertEquals(TranslationError.OUTPUT_TOO_LARGE, TranslationPolicy.output("😀".repeat(16385)))
    }
    @Test fun timeoutKeepsSlotAndSuppressesLateResult() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val delivered = CountDownLatch(1); val now = AtomicLong()
        val outcomes = mutableListOf<Outcome>()
        val scheduler = BoundedTranslationScheduler(TranslationEngine { _, _, _, _ -> entered.countDown(); release.await(); "done" }, now::get)
        val first = open(scheduler); val second = open(scheduler)
        accepted(scheduler.submit(first, "one", null, "en", snapshot) { synchronized(outcomes) { outcomes.add(it) }; delivered.countDown() })
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        now.set(30000); scheduler.expire()
        assertTrue(delivered.await(2, TimeUnit.SECONDS))
        scheduler.closeSession(first)
        accepted(scheduler.submit(second, "two", null, "en", snapshot) { })
        synchronized(outcomes) { assertEquals(listOf(Outcome.Failure(TranslationError.TIMEOUT)), outcomes) }
        release.countDown(); scheduler.close()
    }
    @Test fun ownershipAndQueueFull() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val scheduler = BoundedTranslationScheduler(TranslationEngine { _, _, _, _ -> entered.countDown(); release.await(); "ok" })
        val sessions = List(4) { open(scheduler) }
        val request = accepted(scheduler.submit(sessions[0], "x", null, "en", snapshot) { fail() })
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        scheduler.cancel(sessions[1], request)
        repeat(4) { i -> accepted(scheduler.submit(sessions[1 + i / 2], "x", null, "en", snapshot) {}) }
        assertEquals(Admission.Rejected(TranslationError.BUSY), scheduler.submit(sessions[3], "x", null, "en", snapshot) { fail() })
        release.countDown(); scheduler.close()
    }
    @Test fun blockedCallbackDoesNotHoldMonitorAndCloseDropsPending() {
        val callbackEntered = CountDownLatch(1); val callbackRelease = CountDownLatch(1); val engineCalls = CountDownLatch(2)
        val scheduler = BoundedTranslationScheduler(TranslationEngine { _, _, _, _ -> engineCalls.countDown(); "result" })
        val first = open(scheduler); val second = open(scheduler); val replacement = open(scheduler)
        accepted(scheduler.submit(first, "x", null, "en", snapshot) { callbackEntered.countDown(); callbackRelease.await() })
        assertTrue(callbackEntered.await(2, TimeUnit.SECONDS))
        accepted(scheduler.submit(second, "x", null, "en", snapshot) { fail("closed callback") })
        assertTrue(engineCalls.await(2, TimeUnit.SECONDS))
        scheduler.closeSession(second)
        assertEquals(Admission.Rejected(TranslationError.CANCELLED), scheduler.submit(second, "", null, "en", snapshot) { fail() })
        val delivered = CountDownLatch(1)
        accepted(scheduler.submit(replacement, "x", null, "en", snapshot) { delivered.countDown() })
        callbackRelease.countDown()
        assertTrue(delivered.await(2, TimeUnit.SECONDS))
        scheduler.close()
    }
    @Test fun queueExpiryAndOwnerCancellation() {
        val now = AtomicLong(); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1); val expired = CountDownLatch(1)
        val scheduler = BoundedTranslationScheduler(TranslationEngine { _, _, _, _ -> entered.countDown(); release.await(); "ok" }, now::get)
        val a = open(scheduler); val b = open(scheduler)
        accepted(scheduler.submit(a, "active", null, "en", snapshot) {})
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val request = accepted(scheduler.submit(b, "cancel", null, "en", snapshot) { assertEquals(Outcome.Failure(TranslationError.CANCELLED), it); cancelled.countDown() })
        scheduler.cancel(a, request)
        scheduler.cancel(b, request)
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
        accepted(scheduler.submit(b, "expire", null, "en", snapshot) { assertEquals(Outcome.Failure(TranslationError.TIMEOUT), it); expired.countDown() })
        now.set(9999); scheduler.expire(); assertEquals(1L, expired.count)
        now.set(10000); scheduler.expire(); assertTrue(expired.await(2, TimeUnit.SECONDS))
        release.countDown(); scheduler.close()
    }
    @Test fun lateCompletionCannotReachClosedSession() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val replacementDone = CountDownLatch(1)
        val oldCalls = java.util.concurrent.atomic.AtomicInteger()
        val scheduler = BoundedTranslationScheduler(TranslationEngine { text, _, _, _ -> if (text == "old") { entered.countDown(); release.await() }; text })
        val old = open(scheduler)
        accepted(scheduler.submit(old, "old", null, "en", snapshot) { oldCalls.incrementAndGet() })
        assertTrue(entered.await(2, TimeUnit.SECONDS)); scheduler.closeSession(old)
        val replacement = open(scheduler)
        accepted(scheduler.submit(replacement, "new", null, "en", snapshot) { assertEquals("new", (it as Outcome.Success).text); replacementDone.countDown() })
        release.countDown(); assertTrue(replacementDone.await(2, TimeUnit.SECONDS)); assertEquals(0, oldCalls.get())
        scheduler.close()
    }
    @Test fun exceptionsDoNotStopLaterWork() {
        val failed = CountDownLatch(1); val done = CountDownLatch(1)
        val scheduler = BoundedTranslationScheduler(TranslationEngine { text, _, _, _ -> if (text == "bad") error("private engine detail") else text })
        val session = open(scheduler)
        accepted(scheduler.submit(session, "bad", null, "en", snapshot) { assertEquals(Outcome.Failure(TranslationError.ENGINE_UNAVAILABLE), it); failed.countDown(); error("callback failure") })
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        accepted(scheduler.submit(session, "good", null, "en", snapshot) { assertEquals("good", (it as Outcome.Success).text); done.countDown() })
        assertTrue(done.await(2, TimeUnit.SECONDS)); scheduler.close()
    }
    @Test fun cancelledBeforeWorkerClaimNeverCallsEngine() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val workerHeld = CountDownLatch(1); val workerRelease = CountDownLatch(1); val delivered = CountDownLatch(1)
        executor.execute { workerHeld.countDown(); workerRelease.await() }
        assertTrue(workerHeld.await(2, TimeUnit.SECONDS))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val scheduler = BoundedTranslationScheduler(TranslationEngine { _, _, _, _ -> calls.incrementAndGet(); "x" }, worker = executor)
        val session = open(scheduler)
        val request = accepted(scheduler.submit(session, "x", null, "en", snapshot) { delivered.countDown() })
        scheduler.cancel(session, request); assertTrue(delivered.await(2, TimeUnit.SECONDS))
        workerRelease.countDown()
        val drained = CountDownLatch(1); executor.execute { drained.countDown() }
        assertTrue(drained.await(2, TimeUnit.SECONDS)); assertEquals(0, calls.get())
        scheduler.close(); assertEquals(SessionOpening.Closed, scheduler.openSession())
    }
    @Test fun outstandingIncludesBlockedCallbacks() {
        val started = CountDownLatch(2); val release = CountDownLatch(1)
        val scheduler = BoundedTranslationScheduler(TranslationEngine { _, _, _, _ -> "ok" })
        val session = open(scheduler)
        repeat(2) { accepted(scheduler.submit(session, "x", null, "en", snapshot) { started.countDown(); release.await() }) }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertEquals(Admission.Rejected(TranslationError.BUSY), scheduler.submit(session, "x", null, "en", snapshot) {})
        release.countDown(); scheduler.close()
    }
}
