// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.davidv.translator.R
import dev.davidv.translator.ui.ModelSetupActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val HARDENED_DOWNLOAD_CHANNEL_ID = "downloads"
private const val HARDENED_DOWNLOAD_NOTIFICATION_ID = 1005
private const val HARDENED_NOTIFICATION_SAMPLE_MS = 500L

internal sealed interface ModelDownloadState {
  data object Idle : ModelDownloadState

  data class Running(
    val requestId: Long,
    val key: String,
    val label: String,
    val packIds: List<String>,
    val bytesRead: Long,
    val totalBytes: Long,
  ) : ModelDownloadState {
    val fraction: Float
      get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
  }

  data class Completed(
    val requestId: Long,
    val key: String,
    val label: String,
  ) : ModelDownloadState

  data class Cancelled(
    val requestId: Long,
    val key: String,
    val label: String,
    val timedOut: Boolean,
  ) : ModelDownloadState

  data class Failed(
    val requestId: Long,
    val key: String,
    val label: String,
  ) : ModelDownloadState
}

internal data class ModelDownloadRequest(
  val requestId: Long,
  val key: String,
  val label: String,
  val packIds: List<String>,
  val totalBytes: Long,
)

/** Process-local single-flight coordinator for hardened foreground model downloads. */
internal class ModelDownloadCoordinator(
  private val executor: ExecutorService = defaultDownloadExecutor(),
) {
  private class ActiveRun(
    val request: ModelDownloadRequest,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val timedOut: AtomicBoolean = AtomicBoolean(false),
    @Volatile var future: Future<*>? = null,
  )

  private val lock = Any()
  private val nextRequestId = AtomicLong(0L)
  private var lastCancelledRequestId = 0L
  private var activeRun: ActiveRun? = null
  private val mutableState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
  val state: StateFlow<ModelDownloadState> = mutableState.asStateFlow()

  fun isActive(): Boolean = synchronized(lock) { activeRun != null && !activeRun!!.cancelled.get() }

  fun currentRunning(): ModelDownloadState.Running? = mutableState.value as? ModelDownloadState.Running

  /** Reserves a download request before starting the foreground service so concurrent callers fail fast. */
  fun reserve(
    key: String,
    label: String,
    packIds: List<String>,
    totalBytes: Long,
  ): ModelDownloadRequest? {
    if (packIds.isEmpty()) return null
    synchronized(lock) {
      if (activeRun != null) return null
      val request = ModelDownloadRequest(nextRequestId.incrementAndGet(), key, label, packIds.toList(), totalBytes)
      activeRun = ActiveRun(request)
      mutableState.value =
        ModelDownloadState.Running(
          requestId = request.requestId,
          key = request.key,
          label = request.label,
          packIds = request.packIds,
          bytesRead = 0L,
          totalBytes = request.totalBytes,
        )
      return request
    }
  }

  /** Releases a reservation if the service could not be started. */
  fun abortReservation(requestId: Long) {
    synchronized(lock) {
      val run = activeRun ?: return
      if (run.request.requestId != requestId || run.future != null) return
      activeRun = null
      mutableState.value = ModelDownloadState.Failed(run.request.requestId, run.request.key, run.request.label)
    }
  }

  /** Launches work for a reserved request (or reserves + launches directly when invoked outside startDownload). */
  fun launch(
    request: ModelDownloadRequest,
    work: (cancelled: () -> Boolean, onProgress: (bytesRead: Long, totalBytes: Long) -> Unit) -> Unit,
  ): Boolean {
    val run =
      synchronized(lock) {
        if (request.requestId <= lastCancelledRequestId) return false
        val current = activeRun
        when {
          current != null && current.request.requestId == request.requestId -> {
            if (current.future != null || current.cancelled.get()) return false
            current
          }
          current == null -> {
            val created = ActiveRun(request)
            activeRun = created
            mutableState.value =
              ModelDownloadState.Running(
                requestId = request.requestId,
                key = request.key,
                label = request.label,
                packIds = request.packIds,
                bytesRead = 0L,
                totalBytes = request.totalBytes,
              )
            created
          }
          else -> return false
        }
      }

    val future =
      try {
        executor.submit { executeRun(run, work) }
      } catch (_: Throwable) {
        synchronized(lock) {
          if (activeRun === run) {
            activeRun = null
            mutableState.value = ModelDownloadState.Failed(run.request.requestId, run.request.key, run.request.label)
          }
        }
        return false
      }

    synchronized(lock) {
      run.future = future
      if (run.cancelled.get()) {
        future.cancel(true)
      }
    }
    return true
  }

  fun cancel(timedOut: Boolean = false): Boolean {
    val run =
      synchronized(lock) {
        val current = activeRun ?: return false
        lastCancelledRequestId = maxOf(lastCancelledRequestId, current.request.requestId)
        if (timedOut) current.timedOut.set(true)
        val newlyCancelled = current.cancelled.compareAndSet(false, true)
        if (newlyCancelled || timedOut) {
          mutableState.value =
            ModelDownloadState.Cancelled(
              requestId = current.request.requestId,
              key = current.request.key,
              label = current.request.label,
              timedOut = current.timedOut.get(),
            )
        }
        current
      }
    run.future?.cancel(true)
    if (run.future == null) {
      synchronized(lock) {
        if (activeRun === run && run.future == null) {
          activeRun = null
        }
      }
    }
    return true
  }

  private fun executeRun(
    run: ActiveRun,
    work: (cancelled: () -> Boolean, onProgress: (bytesRead: Long, totalBytes: Long) -> Unit) -> Unit,
  ) {
    val isCancelled = { run.cancelled.get() || Thread.currentThread().isInterrupted }
    try {
      work(isCancelled) { bytesRead, totalBytes ->
        synchronized(lock) {
          if (activeRun === run && !run.cancelled.get()) {
            mutableState.value =
              ModelDownloadState.Running(
                requestId = run.request.requestId,
                key = run.request.key,
                label = run.request.label,
                packIds = run.request.packIds,
                bytesRead = bytesRead,
                totalBytes = totalBytes,
              )
          }
        }
      }
      synchronized(lock) {
        if (activeRun === run) {
          activeRun = null
          mutableState.value =
            if (run.cancelled.get()) {
              ModelDownloadState.Cancelled(run.request.requestId, run.request.key, run.request.label, run.timedOut.get())
            } else {
              ModelDownloadState.Completed(run.request.requestId, run.request.key, run.request.label)
            }
        }
      }
    } catch (_: CancellationException) {
      finishCancelled(run)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      finishCancelled(run)
    } catch (_: Exception) {
      synchronized(lock) {
        if (activeRun === run) {
          activeRun = null
          mutableState.value =
            if (run.cancelled.get()) {
              ModelDownloadState.Cancelled(run.request.requestId, run.request.key, run.request.label, run.timedOut.get())
            } else {
              ModelDownloadState.Failed(run.request.requestId, run.request.key, run.request.label)
            }
        }
      }
    }
  }

  private fun finishCancelled(run: ActiveRun) {
    synchronized(lock) {
      if (activeRun === run) {
        activeRun = null
        mutableState.value =
          ModelDownloadState.Cancelled(
            requestId = run.request.requestId,
            key = run.request.key,
            label = run.request.label,
            timedOut = run.timedOut.get(),
          )
      }
    }
  }

  companion object {
    private fun defaultDownloadExecutor(): ExecutorService =
      Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hardened-model-download").apply { isDaemon = true }
      }
  }
}

internal interface ModelDownloadServiceHost {
  fun startForeground(running: ModelDownloadState.Running?)

  fun updateNotification(running: ModelDownloadState.Running)

  fun stopForegroundAndSelf(startId: Int?)
}

internal sealed interface ModelDownloadCommand {
  data class Start(
    val request: ModelDownloadRequest,
  ) : ModelDownloadCommand

  data object Cancel : ModelDownloadCommand

  data object Invalid : ModelDownloadCommand
}

/** Pure lifecycle state controller for [ModelDownloadService], testable without Android framework stubs. */
internal class ModelDownloadServiceController(
  private val coordinator: ModelDownloadCoordinator,
  private val host: ModelDownloadServiceHost,
  private val runDownload: (
    packIds: List<String>,
    cancelled: () -> Boolean,
    onProgress: (Long, Long) -> Unit,
  ) -> Unit,
) {
  private var lastStartId: Int? = null
  private var foregroundActive = false

  fun onStartCommand(
    command: ModelDownloadCommand,
    startId: Int,
  ): Int {
    lastStartId = startId
    when (command) {
      is ModelDownloadCommand.Start -> {
        val started =
          coordinator.launch(command.request) { cancelled, onProgress ->
            runDownload(command.request.packIds, cancelled, onProgress)
          }
        val running = coordinator.currentRunning()
        host.startForeground(running)
        foregroundActive = true
        if ((!started && running == null) || !coordinator.isActive()) {
          stopForegroundIfActive(startId)
        }
      }
      ModelDownloadCommand.Cancel -> {
        coordinator.cancel(timedOut = false)
        stopForegroundIfActive(startId)
      }
      ModelDownloadCommand.Invalid -> {
        if (!foregroundActive) {
          host.startForeground(coordinator.currentRunning())
          foregroundActive = true
        }
        if (!coordinator.isActive()) {
          stopForegroundIfActive(startId)
        }
      }
    }
    return Service.START_NOT_STICKY
  }

  fun onStateChanged(state: ModelDownloadState) {
    if (state is ModelDownloadState.Running) {
      if (foregroundActive) {
        host.updateNotification(state)
      }
    } else if (foregroundActive) {
      stopForegroundIfActive(lastStartId)
    }
  }

  fun onTimeout(
    startId: Int,
    fgsType: Int? = null,
  ) {
    lastStartId = startId
    coordinator.cancel(timedOut = true)
    // Android 14+/15 requires stopping promptly on timeout regardless of queued startIds.
    foregroundActive = false
    host.stopForegroundAndSelf(null)
  }

  fun onDestroy() {
    if (coordinator.isActive()) {
      coordinator.cancel(timedOut = false)
    }
    foregroundActive = false
  }

  private fun stopForegroundIfActive(startId: Int?) {
    foregroundActive = false
    host.stopForegroundAndSelf(startId)
  }
}

/**
 * Non-exported `dataSync` foreground service owning hardened model download execution so verified
 * resumable downloads survive activity backgrounding and configuration changes.
 */
class ModelDownloadService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var observerJob: Job? = null
  private val models by lazy { HardenedModels(applicationContext) }
  private val controller by lazy {
    ModelDownloadServiceController(
      coordinator = coordinator,
      host =
        object : ModelDownloadServiceHost {
          override fun startForeground(running: ModelDownloadState.Running?) {
            ensureChannel()
            startForegroundCompat(buildNotification(running))
          }

          override fun updateNotification(running: ModelDownloadState.Running) {
            val manager = NotificationManagerCompat.from(this@ModelDownloadService)
            if (manager.areNotificationsEnabled()) {
              runCatching {
                manager.notify(HARDENED_DOWNLOAD_NOTIFICATION_ID, buildNotification(running))
              }
            }
          }

          override fun stopForegroundAndSelf(startId: Int?) {
            stopForegroundCompat()
            if (startId != null) stopSelf(startId) else stopSelf()
          }
        },
      runDownload = { packIds, cancelled, onProgress ->
        val policy = models.modelPolicy()
        val packs = packIds.map { policy.resolve(it) }
        models.downloadAndActivate(packs = packs, cancelled = cancelled, onProgress = onProgress)
      },
    )
  }

  override fun onBind(intent: Intent?): IBinder? = null

  @OptIn(FlowPreview::class)
  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    val command = parseCommand(intent)
    val result = controller.onStartCommand(command, startId)
    if (observerJob == null && coordinator.isActive()) {
      observerJob =
        scope.launch {
          launch {
            coordinator.state
              .sample(HARDENED_NOTIFICATION_SAMPLE_MS)
              .distinctUntilChanged()
              .collect { state ->
                if (state is ModelDownloadState.Running) {
                  controller.onStateChanged(state)
                }
              }
          }
          launch {
            coordinator.state.collect { state ->
              if (state !is ModelDownloadState.Running) {
                controller.onStateChanged(state)
              }
            }
          }
        }
    }
    return result
  }

  override fun onTimeout(startId: Int) {
    observerJob?.cancel()
    observerJob = null
    controller.onTimeout(startId)
  }

  override fun onTimeout(
    startId: Int,
    fgsType: Int,
  ) {
    observerJob?.cancel()
    observerJob = null
    controller.onTimeout(startId, fgsType)
  }

  override fun onDestroy() {
    observerJob?.cancel()
    observerJob = null
    scope.cancel()
    controller.onDestroy()
    super.onDestroy()
  }

  private fun parseCommand(intent: Intent?): ModelDownloadCommand {
    if (intent == null) return ModelDownloadCommand.Invalid
    return when (intent.action) {
      ACTION_CANCEL -> ModelDownloadCommand.Cancel
      ACTION_START -> {
        val requestId = intent.getLongExtra(EXTRA_REQUEST_ID, -1L)
        val key = intent.getStringExtra(EXTRA_KEY)
        val label = intent.getStringExtra(EXTRA_LABEL)
        val packIds = intent.getStringArrayListExtra(EXTRA_PACK_IDS)
        val totalBytes = intent.getLongExtra(EXTRA_TOTAL_BYTES, 0L)
        if (requestId <= 0L || key.isNullOrEmpty() || label.isNullOrEmpty() || packIds.isNullOrEmpty()) {
          ModelDownloadCommand.Invalid
        } else {
          ModelDownloadCommand.Start(ModelDownloadRequest(requestId, key, label, packIds, totalBytes))
        }
      }
      else -> ModelDownloadCommand.Invalid
    }
  }

  private fun buildNotification(running: ModelDownloadState.Running?): Notification {
    val openIntent =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, ModelSetupActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val cancelIntent =
      PendingIntent.getService(
        this,
        1,
        Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val builder =
      NotificationCompat
        .Builder(this, HARDENED_DOWNLOAD_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_translate_button)
        .setContentTitle(getString(R.string.download_notif_title))
        .setContentIntent(openIntent)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(0, getString(R.string.model_setup_cancel_download), cancelIntent)

    if (running == null || running.totalBytes <= 0L) {
      return builder.setProgress(0, 0, true).build()
    }
    val permille = (running.bytesRead * 1000L / running.totalBytes).toInt().coerceIn(0, 1000)
    return builder
      .setContentText(getString(R.string.doc_notif_progress_percent, permille / 10))
      .setProgress(1000, permille, false)
      .build()
  }

  private fun startForegroundCompat(notification: Notification) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
        HARDENED_DOWNLOAD_NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
    } else {
      startForeground(HARDENED_DOWNLOAD_NOTIFICATION_ID, notification)
    }
  }

  private fun stopForegroundCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } else {
      @Suppress("DEPRECATION")
      stopForeground(true)
    }
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = getSystemService(NotificationManager::class.java)
    if (manager.getNotificationChannel(HARDENED_DOWNLOAD_CHANNEL_ID) != null) return
    val channel =
      NotificationChannel(
        HARDENED_DOWNLOAD_CHANNEL_ID,
        getString(R.string.download_notif_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = getString(R.string.download_notif_channel_desc)
        setShowBadge(false)
      }
    manager.createNotificationChannel(channel)
  }

  companion object {
    private const val ACTION_START = "dev.davidv.translator.models.action.START_DOWNLOAD"
    private const val ACTION_CANCEL = "dev.davidv.translator.models.action.CANCEL_DOWNLOAD"
    private const val EXTRA_REQUEST_ID = "dev.davidv.translator.models.extra.REQUEST_ID"
    private const val EXTRA_KEY = "dev.davidv.translator.models.extra.KEY"
    private const val EXTRA_LABEL = "dev.davidv.translator.models.extra.LABEL"
    private const val EXTRA_PACK_IDS = "dev.davidv.translator.models.extra.PACK_IDS"
    private const val EXTRA_TOTAL_BYTES = "dev.davidv.translator.models.extra.TOTAL_BYTES"

    internal val coordinator = ModelDownloadCoordinator()

    internal val state: StateFlow<ModelDownloadState>
      get() = coordinator.state

    internal fun isActive(): Boolean = coordinator.isActive()

    internal fun startDownload(
      context: Context,
      key: String,
      label: String,
      packIds: List<String>,
      totalBytes: Long,
    ): Long? {
      val request = coordinator.reserve(key, label, packIds, totalBytes) ?: return null
      val intent =
        Intent(context, ModelDownloadService::class.java).apply {
          action = ACTION_START
          putExtra(EXTRA_REQUEST_ID, request.requestId)
          putExtra(EXTRA_KEY, request.key)
          putExtra(EXTRA_LABEL, request.label)
          putStringArrayListExtra(EXTRA_PACK_IDS, ArrayList(request.packIds))
          putExtra(EXTRA_TOTAL_BYTES, request.totalBytes)
        }
      try {
        ContextCompat.startForegroundService(context, intent)
      } catch (error: RuntimeException) {
        coordinator.abortReservation(request.requestId)
        throw error
      }
      return request.requestId
    }

    internal fun cancelDownload() {
      coordinator.cancel(timedOut = false)
    }
  }
}
