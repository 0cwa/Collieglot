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
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.davidv.translator.R
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelPack
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SetupSelection : ViewModel() {
    val selected = mutableListOf<Uri>()
    var pickerPending = false
    var packId: String? = null
}

/** The only inputs are selected through the system picker, one approved role at a time. */
class ModelSetupActivity : ComponentActivity() {
    companion object {
        private val cleanupFailure = java.util.concurrent.atomic.AtomicBoolean(false)
        private val slot = SetupSlot()
        private val busy get() = slot.busy
        // A misbehaving provider may never return from cancel; never create unbounded helpers.
        private val cancellation = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(1), { task -> Thread(task, "model-cancel").apply { isDaemon = true } })
        private fun acquire(): Boolean = slot.acquire()
        private fun release() = slot.release()
    }
    private val roles = listOf("model", "shortlist", "vocabulary")
    private val selection get() = ViewModelProvider(this)[SetupSelection::class.java]
    private val selected get() = selection.selected
    private val models by lazy { HardenedModels(applicationContext) }
    private val packs by lazy { models.approvedPacks() }
    private val pack get() = packs.firstOrNull { it.id == selection.packId } ?: packs.firstOrNull()
    private var discardResult = false
    private var waitingForInstall = false
    private var recoveredStaging = false
    private val openSignal = android.os.CancellationSignal()
    private val attempt = SetupAttempt()
    private lateinit var status: TextView
    private lateinit var choose: Button
    private lateinit var choosePack: Button
    private lateinit var remove: Button
    private lateinit var explanation: TextView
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
        if (selection.packId == null) selection.packId = savedInstanceState?.getString("pack_id") ?: packs.firstOrNull()?.id
        discardResult = shouldDiscardRestoredResult(
            savedInstanceState?.getInt("selection_count", 0) ?: 0,
            selected.isNotEmpty(), savedInstanceState?.getBoolean("picker_pending") ?: false
        )
        status = TextView(this).apply { textSize = 16f; accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        choose = Button(this, null, 0, R.style.CollieglotPrimaryButton).apply { setText(R.string.model_setup_choose); setOnClickListener { selection.pickerPending = true; picker.launch(arrayOf("application/octet-stream", "application/gzip", "*/*")) } }
        choosePack = Button(this, null, 0, R.style.CollieglotSecondaryButton).apply {
            visibility = if (packs.size > 1) android.view.View.VISIBLE else android.view.View.GONE
            setOnClickListener {
                android.app.AlertDialog.Builder(context)
                    .setTitle(R.string.model_setup_select_pack)
                    .setSingleChoiceItems(packs.map { it.directionLabel(context) }.toTypedArray(), packs.indexOfFirst { it.id == selection.packId }) { dialog, index ->
                        selection.packId = packs[index].id
                        selected.clear()
                        describePack()
                        render("Choose the model file.")
                        dialog.dismiss()
                    }.show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        explanation = TextView(this)
        remove = Button(this).apply {
            setText(R.string.model_setup_remove)
            setOnClickListener {
                val target = pack ?: return@setOnClickListener
                android.app.AlertDialog.Builder(this@ModelSetupActivity)
                    .setMessage(getString(R.string.model_setup_confirm_remove, target.directionLabel(context)))
                    .setNegativeButton(R.string.model_setup_cancel, null)
                    .setPositiveButton(R.string.model_setup_remove_confirmed) { _, _ -> removeModel(target) }
                    .show()
            }
        }
        describePack()
        setSetupEnabled(pack != null)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply {
                setText(R.string.model_setup_title)
                setTextAppearance(R.style.CollieglotHeading)
                ViewCompat.setAccessibilityHeading(this, true)
            })
            addView(choosePack)
            addView(explanation)
            addView(status)
            addView(choose)
            addView(remove)
            addView(Button(context).apply { setText(R.string.model_setup_cancel); setOnClickListener { finish() } })
        }
        setCollieglotContent(ScrollView(this).apply { isFillViewport = true; addView(layout) })
        if (pack == null) return
        if (acquire()) {
            try { cleanImports() } catch (_: Exception) { setSetupEnabled(false); render("Could not clean up model files."); return }
            finally { release() }
            render(if (recoveredStaging) "Previous setup files were removed. Choose the model file."
                else "Choose the ${roles.getOrElse(selected.size) { "model" }} file.")
        } else {
            waitingForInstall = true
            setSetupEnabled(false)
            render("Finishing the previous setup…")
        }
        lifecycleScope.launch {
            busy.collect { active ->
                if (!active && waitingForInstall) {
                    waitingForInstall = false
                    try {
                        if (!acquire()) { waitingForInstall = true; return@collect }
                        try { cleanImports() } finally { release() }
                        setSetupEnabled(true)
                        render(if (recoveredStaging) "Previous setup files were removed. Choose the model file." else "Choose the model file.")
                    } catch (_: Exception) { render("Could not clean up model files.") }
                }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selection_count", selected.size)
        outState.putBoolean("picker_pending", selection.pickerPending)
        outState.putString("pack_id", selection.packId)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        if (!attempt.withdraw()) cleanupFailure.set(true)
        try { cancellation.execute { openSignal.cancel() } } catch (_: java.util.concurrent.RejectedExecutionException) {}
        super.onDestroy()
    }

    private fun cleanImports(): File {
        val root = File(noBackupFilesDir.canonicalFile, "model-imports")
        if (root.absoluteFile != root.canonicalFile || (!root.isDirectory && !root.mkdirs())) throw IOException()
        val old = root.listFiles() ?: throw IOException()
        var failed = false
        val stale = old.filter { it.name.matches(Regex("setup-[0-9a-f-]{36}")) }
        recoveredStaging = recoveredStaging || stale.isNotEmpty() || cleanupFailure.get()
        stale.forEach { if (!it.delete()) failed = true }
        if (failed) { cleanupFailure.set(true); throw IOException() }
        cleanupFailure.set(false)
        return root
    }
    private fun render(message: String) { status.text = message }
    private fun setSetupEnabled(enabled: Boolean) {
        choose.isEnabled = enabled
        choosePack.isEnabled = enabled
        remove.isEnabled = enabled
    }

    private fun describePack() {
        val selectedPack = pack
        if (selectedPack == null) {
            explanation.setText(R.string.model_setup_no_packs)
            return
        }
        val names = roles.map { role -> Uri.parse(selectedPack.assets.single { it.role == role }.url).lastPathSegment }
        val label = selectedPack.directionLabel(this)
        choosePack.text = label
        explanation.text = getString(R.string.model_setup_explanation, label, names[0], names[1], names[2])
    }

    private fun removeModel(target: ModelPack) {
        if (!acquire()) { render("Another setup is in progress."); return }
        setSetupEnabled(false)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { models.remove(target.id) }
                selected.clear()
                render("Model removed. Choose the files to install it again.")
            } catch (_: kotlinx.coroutines.CancellationException) { throw kotlinx.coroutines.CancellationException() }
            catch (_: Exception) { render("Could not remove the model. Try again.") }
            finally { release(); setSetupEnabled(true) }
        }
    }
    private fun install() {
        val target = pack ?: return
        if (!acquire()) { render("Another setup is in progress."); return }
        setSetupEnabled(false)
        render("Verifying and installing the model…")
        val inputs = selected.toList()
        selected.clear()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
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
                            val limit = target.assets.single { it.role == role }.wire.length
                            val (file, output) = attempt.create(root)
                            files[role] = file
                            val fd = handles[index].fileDescriptor
                            val input = cancellableInput(fd) { coroutineContext.ensureActive() }
                            output.use {
                                copyBounded(input, output, limit, write = { bytes, count -> attempt.write(output, bytes, count) }) {
                                    coroutineContext.ensureActive()
                                    if (attempt.isWithdrawn()) throw kotlinx.coroutines.CancellationException()
                                }
                            }
                        }
                        val job = coroutineContext[kotlinx.coroutines.Job]!!
                        models.importWire(target.id, files) { !job.isActive || attempt.isWithdrawn() }.use { stage ->
                            models.activate(stage, target.engine, commit = attempt::commit) { !job.isActive || attempt.isWithdrawn() }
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
            catch (_: Exception) { render("Model setup failed. Check the selected files and try again.") }
            finally { release(); setSetupEnabled(true) }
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

internal fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream, limit: Long,
    write: (ByteArray, Int) -> Unit = { bytes, count -> output.write(bytes, 0, count) }, check: () -> Unit) {
    val buffer = ByteArray(65536)
    var count = 0L
    while (true) {
        check()
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - count + 1).toInt())
        if (n < 0) break
        if (n == 0) continue
        check()
        count += n
        if (count > limit) throw IOException()
        write(buffer, n)
    }
    if (count != limit) throw IOException()
}

internal fun shouldDiscardRestoredResult(savedCount: Int, hasSelection: Boolean, pending: Boolean): Boolean =
    savedCount > 0 && !hasSelection && pending
