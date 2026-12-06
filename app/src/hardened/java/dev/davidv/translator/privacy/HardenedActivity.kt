// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.privacy

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import dev.davidv.translator.R
import dev.davidv.translator.engine.TranslationGateway
import dev.davidv.translator.gateway.TranslationError
import dev.davidv.translator.ipc.ProviderAccessActivity
import dev.davidv.translator.ipc.ProviderTrust
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelPack
import dev.davidv.translator.models.TranslationDirection
import dev.davidv.translator.models.directionsFrom
import dev.davidv.translator.scheduler.Admission
import dev.davidv.translator.scheduler.Outcome
import dev.davidv.translator.scheduler.Request
import dev.davidv.translator.scheduler.Session
import dev.davidv.translator.scheduler.SessionOpening
import dev.davidv.translator.ui.directionLabel
import dev.davidv.translator.ui.languageLabel
import dev.davidv.translator.ui.setCollieglotContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns only in-memory references. It does not promise erasure of JVM or native memory. */
internal class SensitiveSession : ViewModel() {
  var input: String? = null
  var output: String? = null
  var error: TranslationError? = null
    private set
  var busy = false
    private set
  var direction: TranslationDirection? = null
    private set
  var changed: (() -> Unit)? = null
  private val handler = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var preparation: Job? = null
  private var gateway: TranslationGateway? = null
  private var owner: Session? = null
  private var request: Request? = null
  private var generation = 0L
  private var expiresAt = 0L
  private val expire = Runnable { clear() }

  fun selectDirection(selected: TranslationDirection?) {
    if (direction == selected) return
    cancelWork()
    direction = selected
    error = null
    output = null
    changed?.invoke()
  }

  fun translate(models: HardenedModels) {
    val text = input ?: return
    val selected = direction ?: return
    if (busy) return
    cancelWork()
    val current = generation
    error = null
    output = null
    busy = true
    changed?.invoke()
    preparation =
      scope.launch {
        try {
          val engine = gateway ?: TranslationGateway.create(models).also { gateway = it }
          val session =
            owner ?: when (val opened = engine.openSession()) {
              is SessionOpening.Opened -> opened.session.also { owner = it }
              SessionOpening.Closed -> throw IllegalStateException()
            }
          if (generation != current) return@launch
          var submitted: Request? = null
          val submittedAt = System.nanoTime() / 1_000_000
          val completed: (Outcome) -> Unit = { outcome ->
            handler.post {
              val accepted = submitted
              if (generation != current || accepted == null || request !== accepted || owner !== session) return@post
              request = null
              busy = false
              if (System.nanoTime() / 1_000_000 - submittedAt >= 30_000) {
                error = TranslationError.TIMEOUT
              } else {
                when (outcome) {
                  is Outcome.Success -> output = outcome.text
                  is Outcome.Failure -> error = outcome.error
                }
              }
              changed?.invoke()
            }
          }
          val second = selected.second
          val admission =
            if (second == null) {
              engine.submit(session, text, selected.first, completed)
            } else {
              engine.submitPivot(session, text, selected.first, second, completed)
            }
          when (admission) {
            is Admission.Accepted -> {
              submitted = admission.request
              request = admission.request
            }
            is Admission.Rejected -> {
              busy = false
              error = admission.error
              changed?.invoke()
            }
          }
        } catch (_: kotlinx.coroutines.CancellationException) {
          // Lifecycle cancellation suppresses this request and all later delivery.
        } catch (_: Exception) {
          if (generation == current) {
            busy = false
            error = TranslationError.ENGINE_UNAVAILABLE
            changed?.invoke()
          }
        }
      }
  }

  private fun cancelWork() {
    generation++
    preparation?.cancel()
    preparation = null
    val current = request
    val session = owner
    if (current != null && session != null) gateway?.cancel(session, current)
    request = null
    busy = false
  }

  fun pause() = cancelWork()

  fun background() {
    cancelWork()
    expiresAt = SystemClock.elapsedRealtime() + 30_000
    handler.removeCallbacks(expire)
    handler.postDelayed(expire, 30_000)
  }

  fun foreground() {
    if (expiresAt != 0L && SystemClock.elapsedRealtime() >= expiresAt) clear()
    handler.removeCallbacks(expire)
    expiresAt = 0L
  }

  fun clear() {
    handler.removeCallbacks(expire)
    cancelWork()
    owner?.let { gateway?.closeSession(it) }
    owner = null
    gateway?.close()
    gateway = null
    input = null
    output = null
    error = null
    expiresAt = 0L
    changed?.invoke()
  }

  override fun onCleared() {
    clear()
    changed = null
    scope.cancel()
  }
}

/** A read-only, protected preview; the caller never receives a translated result. */
class HardenedActivity : ComponentActivity() {
  companion object {
    internal const val EXTRA_TOKEN = "dev.davidv.translator.privacy.TOKEN"
  }

  private lateinit var session: SensitiveSession
  private lateinit var content: TextView
  private lateinit var result: TextView
  private lateinit var status: TextView
  private lateinit var translate: Button
  private lateinit var direction: TextView
  private lateinit var changeDirection: Button
  private val models by lazy { HardenedModels(applicationContext) }
  private var installedPacks = emptyList<ModelPack>()
  private var modelRefresh: Job? = null
  private var modelLoadFailed = false

  override fun onCreate(savedInstanceState: Bundle?) {
    setTheme(R.style.Theme_Collieglot)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    super.onCreate(null)
    session = ViewModelProvider(this)[SensitiveSession::class.java]
    if (savedInstanceState == null && session.input == null) receive(intent)
    setIntent(Intent(this, HardenedActivity::class.java))
    content = sensitiveTextView().apply { id = R.id.hardened_input }
    result = sensitiveTextView().apply { id = R.id.hardened_output }
    status =
      TextView(this).apply {
        id = R.id.hardened_status
        setPadding(0, 12, 0, 12)
      }
    translate =
      Button(this, null, 0, R.style.CollieglotPrimaryButton).apply {
        id = R.id.hardened_translate
        setText(R.string.hardened_translate)
        setOnClickListener { session.translate(models) }
      }
    direction = TextView(this).apply { id = R.id.hardened_model_direction }
    changeDirection =
      Button(this, null, 0, R.style.CollieglotSecondaryButton).apply {
        setOnClickListener { chooseDirection() }
      }
    val layout =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (16 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
        addView(
          TextView(context).apply {
            setText(R.string.collieglot_name)
            setTextAppearance(R.style.CollieglotHeading)
            ViewCompat.setAccessibilityHeading(this, true)
          },
        )
        addView(
          TextView(context).apply {
            setText(R.string.hardened_selected_text)
            labelFor = R.id.hardened_input
          },
        )
        addView(content, LinearLayout.LayoutParams(-1, -2))
        addView(direction)
        addView(changeDirection)
        addView(
          TextView(context).apply {
            setText(R.string.hardened_result)
            labelFor = R.id.hardened_output
          },
        )
        addView(result, LinearLayout.LayoutParams(-1, -2))
        addView(status)
        addView(translate)
        addView(
          Button(context, null, 0, R.style.CollieglotSecondaryButton).apply {
            setText(R.string.model_setup_open)
            setOnClickListener { startActivity(Intent(this@HardenedActivity, dev.davidv.translator.ui.ModelSetupActivity::class.java)) }
          },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ProviderTrust.configured()) {
          addView(
            Button(context, null, 0, R.style.CollieglotSecondaryButton).apply {
              setText(R.string.provider_access_open)
              setOnClickListener { startActivity(Intent(this@HardenedActivity, ProviderAccessActivity::class.java)) }
            },
          )
        }
      }
    setCollieglotContent(
      android.widget.ScrollView(this).apply {
        isFillViewport = true
        addView(layout)
      },
    )
  }

  private fun sensitiveTextView() =
    TextView(this).apply {
      isSaveEnabled = false
      movementMethod = ScrollingMovementMethod()
      textSize = 16f
      minHeight = (80 * resources.displayMetrics.density).toInt()
      maxHeight = (240 * resources.displayMetrics.density).toInt()
      if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
    }

  private fun render() {
    content.text = session.input.orEmpty()
    result.text = session.output.orEmpty()
    val selected = session.direction?.takeIf { it.isInstalled(installedPacks) }
    val label = selected?.label()
    direction.text = label
    direction.visibility = if (label != null && installedPacks.size == 1) View.VISIBLE else View.GONE
    changeDirection.visibility = if (label != null && installedPacks.size > 1) View.VISIBLE else View.GONE
    if (label != null) changeDirection.text = getString(R.string.hardened_change_direction, label)
    changeDirection.isEnabled = !session.busy && modelRefresh == null
    translate.isEnabled = session.input?.isNotEmpty() == true && selected != null && !session.busy && modelRefresh == null
    status.setText(
      when {
        session.busy -> R.string.hardened_translating
        session.error == TranslationError.MODEL_NOT_INSTALLED -> R.string.hardened_missing_model
        session.error == TranslationError.UNSUPPORTED_LANGUAGE -> R.string.hardened_unsupported
        session.error == TranslationError.TIMEOUT -> R.string.hardened_timeout
        session.error != null -> R.string.hardened_failed
        session.input == null -> R.string.hardened_empty
        modelLoadFailed -> R.string.hardened_failed
        modelRefresh != null -> R.string.hardened_loading_models
        selected == null -> R.string.hardened_missing_model
        else -> R.string.hardened_preview
      },
    )
  }

  private fun TranslationDirection.label(): String =
    if (second == null) {
      first.directionLabel(this@HardenedActivity)
    } else {
      getString(
        R.string.hardened_pivot_direction,
        source.languageLabel(this@HardenedActivity),
        target.languageLabel(this@HardenedActivity),
      )
    }

  private fun chooseDirection() {
    val sources = installedPacks.map(ModelPack::source).distinct().sortedBy { it.languageLabel(this) }
    val labels = sources.map { it.languageLabel(this) }.toTypedArray()
    android.app.AlertDialog.Builder(this)
      .setTitle(R.string.hardened_choose_source)
      .setSingleChoiceItems(labels, sources.indexOfFirst { it == session.direction?.source }) { dialog, index ->
        dialog.dismiss()
        chooseTarget(sources[index])
      }.show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
  }

  private fun chooseTarget(source: String) {
    val choices = directionsFrom(source, installedPacks).sortedBy { it.label() }
    val labels = choices.map { it.label() }.toTypedArray()
    android.app.AlertDialog.Builder(this)
      .setTitle(R.string.hardened_choose_direction)
      .setSingleChoiceItems(labels, choices.indexOfFirst { it == session.direction }) { dialog, index ->
        session.selectDirection(choices[index])
        dialog.dismiss()
      }.show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
  }

  private fun receive(source: Intent?) {
    val token =
      try {
        source?.getStringExtra(EXTRA_TOKEN)
      } catch (_: RuntimeException) {
        null
      }
    session.input = PendingImport.take(token)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    session.clear()
    receive(intent)
    setIntent(Intent(this, HardenedActivity::class.java))
    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) render()
  }

  override fun onStart() {
    super.onStart()
    session.foreground()
  }

  override fun onResume() {
    super.onResume()
    session.changed = ::render
    modelLoadFailed = false
    modelRefresh =
      lifecycleScope.launch {
        try {
          installedPacks = withContext(Dispatchers.IO) { models.installedPacks() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          installedPacks = emptyList()
          modelLoadFailed = true
        }
        modelRefresh = null
        val selected =
          session.direction?.takeIf { it.isInstalled(installedPacks) }
            ?: installedPacks.firstOrNull()?.let { TranslationDirection(it) }
        session.selectDirection(selected)
        render()
      }
    render()
  }

  override fun onPause() {
    session.changed = null
    modelRefresh?.cancel()
    modelRefresh = null
    session.pause()
    content.text = ""
    result.text = ""
    super.onPause()
  }

  override fun onStop() {
    content.text = ""
    result.text = ""
    session.background()
    super.onStop()
  }

  override fun onDestroy() {
    if (isFinishing) session.clear()
    super.onDestroy()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    outState.putBoolean("session_discarded", true)
  }
}
