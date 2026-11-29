/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.ui

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/** Coordinates withdrawal, private input ownership, and the activation commit point. */
internal class SetupAttempt(private val unlink: (File) -> Boolean = { it.delete() }) {
    private var withdrawn = false
    private val files = mutableSetOf<File>()

    @Synchronized fun isWithdrawn(): Boolean = withdrawn

    @Synchronized fun create(root: File): Pair<File, java.io.FileOutputStream> {
        checkActive()
        val file = File(root, "setup-${java.util.UUID.randomUUID()}")
        if (!file.createNewFile()) throw IOException("cannot create setup input")
        try {
            val output = java.io.FileOutputStream(file)
            files.add(file)
            return file to output
        } catch (error: Throwable) {
            if (!file.delete()) error.addSuppressed(IOException("cannot remove setup input"))
            throw error
        }
    }

    @Synchronized fun write(output: java.io.OutputStream, bytes: ByteArray, count: Int) {
        checkActive()
        output.write(bytes, 0, count)
    }

    /** Withdrawal wins over a commit that has not started. Attempt every unlink. */
    @Synchronized fun withdraw(): Boolean {
        withdrawn = true
        var success = true
        files.forEach {
            try { if (it.exists() && !unlink(it)) success = false }
            catch (_: SecurityException) { success = false }
        }
        return success
    }

    @Synchronized fun commit(action: () -> Unit) {
        checkActive()
        action()
    }

    private fun checkActive() { if (withdrawn) throw CancellationException() }
}

/** One slot remains held until the provider worker actually returns. */
internal class SetupSlot(private val afterPublish: (Boolean) -> Unit = {}) {
    private var occupied = false
    val busy = kotlinx.coroutines.flow.MutableStateFlow(false)
    @Synchronized fun acquire(): Boolean {
        if (occupied) return false
        occupied = true
        busy.value = true
        afterPublish(true)
        return true
    }
    @Synchronized fun release() {
        occupied = false
        busy.value = false
        afterPublish(false)
    }
}
