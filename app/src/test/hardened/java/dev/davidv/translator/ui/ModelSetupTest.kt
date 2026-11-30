package dev.davidv.translator.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelSetupTest {
    @get:org.junit.Rule val temporary = org.junit.rules.TemporaryFolder()

    @Test fun releaseAndNextAcquirePublishInOrder() {
        val published = java.util.concurrent.CountDownLatch(1)
        val continueRelease = java.util.concurrent.CountDownLatch(1)
        val acquired = java.util.concurrent.CountDownLatch(1)
        val slot = SetupSlot { active ->
            if (!active) { published.countDown(); continueRelease.await() }
        }
        org.junit.Assert.assertTrue(slot.acquire())
        val releasing = Thread { slot.release() }
        releasing.start()
        org.junit.Assert.assertTrue(published.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val next = Thread { if (slot.acquire()) acquired.countDown() }
        next.start()
        try { org.junit.Assert.assertFalse(acquired.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) }
        finally { continueRelease.countDown(); releasing.join(5000); next.join(5000) }
        org.junit.Assert.assertEquals(0L, acquired.count)
        org.junit.Assert.assertTrue(slot.busy.value)
    }

    @Test fun withdrawalUnlinksWhileProviderReadIsBlockedAndRejectsCommit() {
        val slot = SetupSlot()
        org.junit.Assert.assertTrue(slot.acquire())
        val attempt = SetupAttempt()
        val (file, stream) = attempt.create(temporary.root)
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val thread = Thread {
            try {
                stream.use { output ->
                    val input = object : java.io.InputStream() {
                        override fun read(): Int = throw UnsupportedOperationException()
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            entered.countDown()
                            resume.await()
                            bytes[offset] = 42
                            return 1
                        }
                    }
                    copyBounded(input, output, 1, write = { bytes, count -> attempt.write(output, bytes, count) }) { if (attempt.isWithdrawn()) throw java.util.concurrent.CancellationException() }
                }
            } catch (error: Throwable) { failure.set(error) }
        }
        thread.start()
        org.junit.Assert.assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            org.junit.Assert.assertTrue(attempt.withdraw())
            org.junit.Assert.assertFalse(file.exists())
            org.junit.Assert.assertTrue(thread.isAlive)
            org.junit.Assert.assertFalse(slot.acquire())
            assertThrows(java.util.concurrent.CancellationException::class.java) { attempt.commit { throw AssertionError() } }
        } finally { resume.countDown(); thread.join(5000) }
        org.junit.Assert.assertFalse(thread.isAlive)
        slot.release()
        org.junit.Assert.assertTrue(slot.acquire())
        slot.release()
        org.junit.Assert.assertTrue(failure.get() is java.util.concurrent.CancellationException)
    }

    @Test fun failedUnlinkRemainsRetryable() {
        var fail = true
        val attempt = SetupAttempt { if (fail) false else it.delete() }
        val (file, output) = attempt.create(temporary.root)
        output.close()
        org.junit.Assert.assertFalse(attempt.withdraw())
        org.junit.Assert.assertTrue(file.exists())
        fail = false
        org.junit.Assert.assertTrue(attempt.withdraw())
        org.junit.Assert.assertFalse(file.exists())
    }

    @Test fun withdrawalSerializesWithAnInProgressWrite() {
        val attempt = SetupAttempt()
        val (file, stream) = attempt.create(temporary.root)
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val output = object : java.io.FilterOutputStream(stream) {
            override fun write(bytes: ByteArray, offset: Int, count: Int) {
                entered.countDown()
                resume.await()
                out.write(bytes, offset, count)
            }
        }
        val writer = Thread { attempt.write(output, byteArrayOf(1), 1) }
        writer.start()
        org.junit.Assert.assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val withdrawing = Thread { attempt.withdraw(); done.countDown() }
        withdrawing.start()
        try { org.junit.Assert.assertFalse(done.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) }
        finally { resume.countDown(); writer.join(5000); withdrawing.join(5000); output.close() }
        org.junit.Assert.assertEquals(0L, done.count)
        org.junit.Assert.assertFalse(file.exists())
        assertThrows(java.util.concurrent.CancellationException::class.java) { attempt.write(output, byteArrayOf(2), 1) }
    }

    @Test fun commitCompletesBeforeWithdrawalCanWin() {
        val attempt = SetupAttempt()
        var committed = false
        attempt.commit { committed = true }
        org.junit.Assert.assertTrue(attempt.withdraw())
        org.junit.Assert.assertTrue(committed)
        assertThrows(java.util.concurrent.CancellationException::class.java) { attempt.commit {} }
    }
    @Test fun discardsResultIfProcessLostEarlierRoles() {
        org.junit.Assert.assertTrue(shouldDiscardRestoredResult(1, false, true))
        org.junit.Assert.assertFalse(shouldDiscardRestoredResult(1, true, true))
        org.junit.Assert.assertFalse(shouldDiscardRestoredResult(0, false, true))
        org.junit.Assert.assertFalse(shouldDiscardRestoredResult(1, false, false))
    }
    @Test fun acceptsExactLength() {
        val output = ByteArrayOutputStream()
        copyBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3)), output, 3) {}
        assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
    }
    @Test fun rejectsExcessBeforeWritingIt() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) { copyBounded(ByteArrayInputStream(ByteArray(8)), output, 3) {} }
        org.junit.Assert.assertTrue(output.size() <= 3)
    }
    @Test fun rejectsTruncatedInput() {
        assertThrows(IOException::class.java) { copyBounded(ByteArrayInputStream(ByteArray(2)), ByteArrayOutputStream(), 3) {} }
    }
    @Test fun propagatesWithdrawal() {
        assertThrows(IllegalStateException::class.java) { copyBounded(ByteArrayInputStream(ByteArray(1)), ByteArrayOutputStream(), 1) { throw IllegalStateException() } }
    }
}
