/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.ui

import android.content.Intent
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
import dev.davidv.translator.R
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelPolicy
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The only inputs are selected through the system picker, one approved role at a time. */
class ModelSetupActivity : ComponentActivity() {
    companion object { private val installing = java.util.concurrent.atomic.AtomicBoolean(false) }
    private val roles = listOf("model", "shortlist", "vocabulary")
    private val selected = mutableListOf<Uri>()
    private lateinit var status: TextView
    private lateinit var choose: Button
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { selected.clear(); render("Setup cancelled. Choose the files to try again."); return@registerForActivityResult }
        selected.add(uri)
        if (selected.size < roles.size) render("Choose the ${roles[selected.size]} file.")
        else install()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(null)
        status = TextView(this).apply { textSize = 16f; accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        choose = Button(this).apply { setText(R.string.model_setup_choose); setOnClickListener { picker.launch(arrayOf("application/octet-stream", "application/gzip", "*/*")) } }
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
        render("Choose the model file.")
    }
    private fun render(message: String) { status.text = message }
    private fun removeModel() {
        if (!installing.compareAndSet(false, true)) { render("Another setup is in progress."); return }
        choose.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { HardenedModels(applicationContext).remove() }
                render("Model removed. Choose the files to install it again.")
            } catch (_: kotlinx.coroutines.CancellationException) { throw kotlinx.coroutines.CancellationException() }
            catch (_: Exception) { render("Could not remove the model. Try again.") }
            finally { installing.set(false); choose.isEnabled = true }
        }
    }
    private fun install() {
        if (!installing.compareAndSet(false, true)) { render("Another setup is in progress."); return }
        choose.isEnabled = false
        render("Verifying and installing the model…")
        val inputs = selected.toList()
        selected.clear()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val policy = ModelPolicy.parseBundled(assets.open("model-policy.json").bufferedReader().use { it.readText() })
                    val pack = policy.resolve(HardenedModels.GATEWAY_PACK)
                    val root = File(noBackupFilesDir.canonicalFile, "model-imports")
                    if (root.absoluteFile != root.canonicalFile || (!root.isDirectory && !root.mkdirs())) throw IOException()
                    val old = root.listFiles() ?: throw IOException()
                    old.filter { it.name.matches(Regex("setup-[0-9a-f-]{36}")) }.forEach { if (!it.delete()) throw IOException() }
                    val files = mutableMapOf<String, File>()
                    try {
                        roles.forEachIndexed { index, role ->
                            coroutineContext.ensureActive()
                            val limit = pack.assets.single { it.role == role }.wire.length
                            val file = File(root, "setup-${java.util.UUID.randomUUID()}")
                            if (!file.createNewFile()) throw IOException()
                            files[role] = file
                            contentResolver.openInputStream(inputs[index])!!.use { input ->
                                file.outputStream().use { output ->
                                    copyBounded(input, output, limit) { coroutineContext.ensureActive() }
                                }
                            }
                        }
                        val models = HardenedModels(applicationContext)
                        val job = coroutineContext[kotlinx.coroutines.Job]!!
                        models.importWire(HardenedModels.GATEWAY_PACK, files) { !job.isActive }.use { stage ->
                            models.activate(stage, HardenedModels.GATEWAY_ENGINE) { !job.isActive }
                        }
                    } finally {
                        var failed = false
                        files.values.forEach { if (it.exists() && !it.delete()) failed = true }
                        if (failed) throw IOException()
                    }
                }
                render("Model installed and verified. Return to translation.")
            } catch (_: kotlinx.coroutines.CancellationException) { throw kotlinx.coroutines.CancellationException() }
            catch (_: Exception) { choose.isEnabled = true; render("Model setup failed. Check the selected files and try again.") }
            finally { installing.set(false) }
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
