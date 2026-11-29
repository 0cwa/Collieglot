/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.ui

import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.davidv.translator.R
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelPolicy
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SetupSelection : ViewModel() { val selected = mutableListOf<Uri>(); var pickerPending = false }

/** The only inputs are selected through the system picker, one approved role at a time. */
class ModelSetupActivity : ComponentActivity() {
    companion object {
        private val installing = java.util.concurrent.atomic.AtomicBoolean(false)
        private val busy = kotlinx.coroutines.flow.MutableStateFlow(false)
        private fun acquire(): Boolean {
            if (!installing.compareAndSet(false, true)) return false
            busy.value = true
            return true
        }
        private fun release() { installing.set(false); busy.value = false }
    }
    private val roles = listOf("model", "shortlist", "vocabulary")
    private val selection get() = ViewModelProvider(this)[SetupSelection::class.java]
    private val selected get() = selection.selected
    private var discardResult = false
    private var waitingForInstall = false
    private val openSignal = android.os.CancellationSignal()
    private lateinit var status: TextView
    private lateinit var choose: Button
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selection.pickerPending = false
        if (discardResult) {
            discardResult = false
            selected.clear()
            render("Setup was interrupted. Choose the model file again.")
            return@registerForActivityResult
        }
        if (uri == null) { selected.clear(); render("Setup cancelled. Choose the files to try again."); return@registerForActivityResult }
        selected.add(uri)
        if (selected.size < roles.size) render("Choose the ${roles[selected.size]} file.")
        else install()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        discardResult = shouldDiscardRestoredResult(
            savedInstanceState?.getInt("selection_count", 0) ?: 0,
            selected.isNotEmpty(), savedInstanceState?.getBoolean("picker_pending") ?: false
        )
        status = TextView(this).apply { textSize = 16f; accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        choose = Button(this).apply { setText(R.string.model_setup_choose); setOnClickListener { selection.pickerPending = true; picker.launch(arrayOf("application/octet-stream", "application/gzip", "*/*")) } }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply { setText(R.string.model_setup_title); textSize = 22f })
            addView(TextView(context).apply { setText(R.string.model_setup_explanation) })
            addView(status)
            addView(choose)
            addView(Button(context).apply {
                text = "Remove installed model"
                setOnClickListener {
                    android.app.AlertDialog.Builder(this@ModelSetupActivity)
                        .setMessage("Remove the installed Spanish to English model?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Remove") { _, _ -> removeModel() }
                        .show()
                }
            })
            addView(Button(context).apply { setText(R.string.model_setup_cancel); setOnClickListener { finish() } })
        }
        setContentView(ScrollView(this).apply { addView(layout) })
        if (acquire()) {
            try { cleanImports() } catch (_: Exception) { choose.isEnabled = false; render("Could not clean up model files."); return }
            finally { release() }
            render("Choose the ${roles.getOrElse(selected.size) { "model" }} file.")
        } else {
            waitingForInstall = true
            choose.isEnabled = false
            render("Finishing the previous setup…")
        }
        lifecycleScope.launch {
            busy.collect { active ->
                if (!active && waitingForInstall) {
                    waitingForInstall = false
                    try {
                        if (!acquire()) { waitingForInstall = true; return@collect }
                        try { cleanImports() } finally { release() }
                        choose.isEnabled = true
                        render("Choose the model file.")
                    } catch (_: Exception) { render("Could not clean up model files.") }
                }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selection_count", selected.size)
        outState.putBoolean("picker_pending", selection.pickerPending)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { openSignal.cancel(); super.onDestroy() }

    private fun cleanImports(): File {
        val root = File(noBackupFilesDir.canonicalFile, "model-imports")
        if (root.absoluteFile != root.canonicalFile || (!root.isDirectory && !root.mkdirs())) throw IOException()
        val old = root.listFiles() ?: throw IOException()
        var failed = false
        old.filter { it.name.matches(Regex("setup-[0-9a-f-]{36}")) }.forEach { if (!it.delete()) failed = true }
        if (failed) throw IOException()
        return root
    }
    private fun render(message: String) { status.text = message }
    private fun removeModel() {
        if (!acquire()) { render("Another setup is in progress."); return }
        choose.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { HardenedModels(applicationContext).remove() }
                render("Model removed. Choose the files to install it again.")
            } catch (_: kotlinx.coroutines.CancellationException) { throw kotlinx.coroutines.CancellationException() }
            catch (_: Exception) { render("Could not remove the model. Try again.") }
            finally { release(); choose.isEnabled = true }
        }
    }
    private fun install() {
        if (!acquire()) { render("Another setup is in progress."); return }
        choose.isEnabled = false
        render("Verifying and installing the model…")
        val inputs = selected.toList()
        selected.clear()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val policy = ModelPolicy.parseBundled(assets.open("model-policy.json").bufferedReader().use { it.readText() })
                    val pack = policy.resolve(HardenedModels.GATEWAY_PACK)
                    val root = cleanImports()
                    // Open all picker documents before staging any bytes. A provider that stalls
                    // while opening cannot strand a partially copied file.
                    val handles = mutableListOf<android.os.ParcelFileDescriptor>()
                    try {
                        inputs.forEach { uri ->
                            coroutineContext.ensureActive()
                            handles.add(contentResolver.openFileDescriptor(uri, "r", openSignal) ?: throw IOException())
                        }
                    } catch (error: Throwable) { handles.forEach { it.close() }; throw error }
                    val files = mutableMapOf<String, File>()
                    try {
                        roles.forEachIndexed { index, role ->
                            coroutineContext.ensureActive()
                            val limit = pack.assets.single { it.role == role }.wire.length
                            val file = File(root, "setup-${java.util.UUID.randomUUID()}")
                            if (!file.createNewFile()) throw IOException()
                            files[role] = file
                            val fd = handles[index].fileDescriptor
                            val flags = android.system.Os.fcntlInt(fd, android.system.OsConstants.F_GETFL, 0)
                            android.system.Os.fcntlInt(fd, android.system.OsConstants.F_SETFL, flags or android.system.OsConstants.O_NONBLOCK)
                            val input = cancellableInput(fd) { coroutineContext.ensureActive() }
                            file.outputStream().use { output ->
                                copyBounded(input, output, limit) { coroutineContext.ensureActive() }
                            }
                        }
                        val models = HardenedModels(applicationContext)
                        val job = coroutineContext[kotlinx.coroutines.Job]!!
                        models.importWire(HardenedModels.GATEWAY_PACK, files) { !job.isActive }.use { stage ->
                            models.activate(stage, HardenedModels.GATEWAY_ENGINE) { !job.isActive }
                        }
                    } finally {
                        handles.forEach { try { it.close() } catch (_: IOException) {} }
                        var failed = false
                        files.values.forEach { if (it.exists() && !it.delete()) failed = true }
                        if (failed) throw IOException()
                    }
                }
                render("Model installed and verified. Return to translation.")
            } catch (_: kotlinx.coroutines.CancellationException) { throw kotlinx.coroutines.CancellationException() }
            catch (_: Exception) { choose.isEnabled = true; render("Model setup failed. Check the selected files and try again.") }
            finally { release(); choose.isEnabled = true }
        }
    }
}

internal fun cancellableInput(fd: java.io.FileDescriptor, check: () -> Unit): java.io.InputStream =
    object : java.io.InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val event = android.system.StructPollfd().apply { this.fd = fd; events = android.system.OsConstants.POLLIN.toShort() }
            while (true) {
                check()
                if (android.system.Os.poll(arrayOf(event), 250) == 0) continue
                try {
                    val count = android.system.Os.read(fd, buffer, offset, length)
                    return if (count == 0) -1 else count
                } catch (error: android.system.ErrnoException) {
                    if (error.errno != android.system.OsConstants.EAGAIN) throw IOException("Cannot read model file", error)
                }
            }
        }
    }

internal fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream, limit: Long, check: () -> Unit) {
    val buffer = ByteArray(65536)
    var count = 0L
    while (true) {
        check()
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - count + 1).toInt())
        if (n < 0) break
        if (n == 0) continue
        count += n
        if (count > limit) throw IOException()
        output.write(buffer, 0, n)
    }
    if (count != limit) throw IOException()
}

internal fun shouldDiscardRestoredResult(savedCount: Int, hasSelection: Boolean, pending: Boolean): Boolean =
    savedCount > 0 && !hasSelection && pending
