package dev.davidv.translator.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelSetupTest {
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
