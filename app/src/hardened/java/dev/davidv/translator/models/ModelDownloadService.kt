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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.davidv.translator.DownloadId
import dev.davidv.translator.DownloadStatus
import dev.davidv.translator.ForegroundDownloads
import dev.davidv.translator.MainActivity
import dev.davidv.translator.R
import dev.davidv.translator.TranslatorApplication
import dev.davidv.translator.foregroundDownloads
import dev.davidv.translator.ui.ModelSetupActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "ModelDownloadService"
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
    val partOfPlan: Boolean = false,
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
  /** True for a pack of a Manage Languages plan, false for a provider setup download. */
  val partOfPlan: Boolean = false,
)

internal typealias ModelDownloadWork =
  (cancelled: () -> Boolean, onProgress: (bytesRead: Long, totalBytes: Long) -> Unit) -> Unit

/** Process-local single-flight coordinator for hardened foreground model downloads. */
internal class ModelDownloadCoordinator(
  private val executor: ExecutorService = defaultDownloadExecutor(),
) {
  private enum class RunPhase {
    RESERVED,
    QUEUED,
    RUNNING,
  }

  private class ActiveRun(
    val request: ModelDownloadRequest,
    val customWork: ModelDownloadWork? = null,
    val onTerminal: ((ModelDownloadState, Throwable?) -> Unit)? = null,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val timedOut: AtomicBoolean = AtomicBoolean(false),
    val terminalDelivered: AtomicBoolean = AtomicBoolean(false),
    var phase: RunPhase = RunPhase.RESERVED,
    var future: Future<*>? = null,
  )

  private val lock = Any()
  private val nextRequestId = AtomicLong(0L)
  private var lastCancelledRequestId = 0L
  private var activeRun: ActiveRun? = null
  private val mutableState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
  val state: StateFlow<ModelDownloadState> = mutableState.asStateFlow()
  private val mutableBusy = MutableStateFlow(false)
  val slotBusy: StateFlow<Boolean> = mutableBusy.asStateFlow()

  fun isActive(): Boolean = synchronized(lock) { activeRun != null && !activeRun!!.cancelled.get() }

  fun currentRunning(): ModelDownloadState.Running? = mutableState.value as? ModelDownloadState.Running

  /** Reserves a download request before starting the foreground service so concurrent callers fail fast. */
  fun reserve(
    key: String,
    label: String,
    packIds: List<String>,
    totalBytes: Long,
    partOfPlan: Boolean = false,
    customWork: ModelDownloadWork? = null,
    onTerminal: ((ModelDownloadState, Throwable?) -> Unit)? = null,
  ): ModelDownloadRequest? {
    if (packIds.isEmpty()) return null
    synchronized(lock) {
      if (activeRun != null) return null
      val request = ModelDownloadRequest(nextRequestId.incrementAndGet(), key, label, packIds.toList(), totalBytes, partOfPlan)
      activeRun = ActiveRun(request = request, customWork = customWork, onTerminal = onTerminal)
      mutableBusy.value = true
      mutableState.value =
        ModelDownloadState.Running(
          requestId = request.requestId,
          key = request.key,
          label = request.label,
          packIds = request.packIds,
          bytesRead = 0L,
          totalBytes = request.totalBytes,
          partOfPlan = request.partOfPlan,
        )
      return request
    }
  }

  /** Releases a reservation if the service or foreground promotion could not be started. */
  fun abortReservation(
    requestId: Long,
    error: Throwable? = null,
  ) {
    val aborted =
      synchronized(lock) {
        val run = activeRun ?: return
        if (run.request.requestId != requestId || run.phase != RunPhase.RESERVED) return
        activeRun = null
        mutableBusy.value = false
        val failed = ModelDownloadState.Failed(run.request.requestId, run.request.key, run.request.label)
        mutableState.value = failed
        run to failed
      }
    notifyTerminal(aborted.first, aborted.second, error)
  }

  /** Launches work for a reserved request (or reserves + launches directly when invoked outside startDownload). */
  fun launch(
    request: ModelDownloadRequest,
    work: ModelDownloadWork,
  ): Boolean {
    val run =
      synchronized(lock) {
        if (request.requestId <= lastCancelledRequestId) return false
        val current = activeRun
        when {
          current != null && current.request.requestId == request.requestId -> {
            if (current.phase != RunPhase.RESERVED || current.cancelled.get()) return false
            current
          }
          current == null -> {
            val created = ActiveRun(request)
            activeRun = created
            mutableBusy.value = true
            mutableState.value =
              ModelDownloadState.Running(
                requestId = request.requestId,
                key = request.key,
                label = request.label,
                packIds = request.packIds,
                bytesRead = 0L,
                totalBytes = request.totalBytes,
                partOfPlan = request.partOfPlan,
              )
            created
          }
          else -> return false
        }
      }

    val effectiveWork = run.customWork ?: work
    val future =
      try {
        executor.submit { executeRun(run, effectiveWork) }
      } catch (error: Throwable) {
        val failed =
          synchronized(lock) {
            if (activeRun === run) {
              activeRun = null
              mutableBusy.value = false
              val state = ModelDownloadState.Failed(run.request.requestId, run.request.key, run.request.label)
              mutableState.value = state
              state
            } else {
              null
            }
          }
        if (failed != null) {
          notifyTerminal(run, failed, error)
        }
        return false
      }

    val cancelledDuringSubmit =
      synchronized(lock) {
        run.future = future
        if (activeRun === run && run.phase == RunPhase.RESERVED) {
          run.phase = RunPhase.QUEUED
        }
        run.cancelled.get()
      }
    if (cancelledDuringSubmit) {
      future.cancel(true)
      return false
    }
    return true
  }

  fun cancel(
    requestId: Long? = null,
    timedOut: Boolean = false,
  ): Boolean {
    var futureToCancel: Future<*>? = null
    var releasedRun: ActiveRun? = null
    var cancelledState: ModelDownloadState.Cancelled? = null
    synchronized(lock) {
      val current = activeRun ?: return false
      if (requestId != null && current.request.requestId != requestId) return false
      lastCancelledRequestId = maxOf(lastCancelledRequestId, current.request.requestId)
      if (timedOut) current.timedOut.set(true)
      val newlyCancelled = current.cancelled.compareAndSet(false, true)
      val state =
        ModelDownloadState.Cancelled(
          requestId = current.request.requestId,
          key = current.request.key,
          label = current.request.label,
          timedOut = current.timedOut.get(),
        )
      if (newlyCancelled || timedOut) {
        mutableState.value = state
      }
      futureToCancel = current.future
      if (current.phase != RunPhase.RUNNING) {
        activeRun = null
        mutableBusy.value = false
        releasedRun = current
        cancelledState = state
      }
    }
    futureToCancel?.cancel(true)
    val released = releasedRun
    val terminal = cancelledState
    if (released != null && terminal != null) {
      notifyTerminal(
        released,
        terminal,
        CancellationException(if (terminal.timedOut) "model download timed out" else "model download cancelled"),
      )
    }
    return true
  }

  private fun executeRun(
    run: ActiveRun,
    work: ModelDownloadWork,
  ) {
    val shouldRun =
      synchronized(lock) {
        if (activeRun !== run || run.cancelled.get()) {
          false
        } else {
          run.phase = RunPhase.RUNNING
          true
        }
      }
    if (!shouldRun) return

    val isCancelled = { run.cancelled.get() || Thread.currentThread().isInterrupted }
    var failure: Throwable? = null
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
                partOfPlan = run.request.partOfPlan,
              )
          }
        }
      }
    } catch (error: InterruptedException) {
      Thread.currentThread().interrupt()
      failure = CancellationException("model download interrupted").apply { initCause(error) }
    } catch (error: Exception) {
      failure = error
    } catch (error: Throwable) {
      failure = error
      throw error
    } finally {
      finishRun(run, failure)
    }
  }

  /**
   * Picks, publishes and delivers the only terminal state of [run] in one critical section, so a
   * cancellation or timeout that arrives after the work returned is never overwritten.
   */
  private fun finishRun(
    run: ActiveRun,
    failure: Throwable?,
  ) {
    synchronized(lock) {
      if (activeRun !== run) return
      val request = run.request
      val finalState =
        when {
          run.cancelled.get() || failure is CancellationException ->
            ModelDownloadState.Cancelled(request.requestId, request.key, request.label, run.timedOut.get())
          failure != null -> ModelDownloadState.Failed(request.requestId, request.key, request.label)
          else -> ModelDownloadState.Completed(request.requestId, request.key, request.label)
        }
      activeRun = null
      mutableState.value = finalState
      mutableBusy.value = false
      notifyTerminal(run, finalState, failure)
    }
  }

  private fun notifyTerminal(
    run: ActiveRun,
    state: ModelDownloadState,
    error: Throwable?,
  ) {
    if (run.terminalDelivered.compareAndSet(false, true)) {
      run.onTerminal?.invoke(state, error)
    }
  }

  companion object {
    private fun defaultDownloadExecutor(): ExecutorService =
      Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hardened-model-download").apply { isDaemon = true }
      }
  }
}

internal suspend fun runCoordinatedDownload(
  coordinator: ModelDownloadCoordinator,
  key: String,
  label: String,
  packIds: List<String>,
  totalBytes: Long,
  isCancelled: () -> Boolean,
  onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  startService: (ModelDownloadRequest) -> Unit,
  work: ModelDownloadWork,
) {
  val completion = CompletableDeferred<Unit>()
  val wrappedWork: ModelDownloadWork = { serviceCancelled, serviceProgress ->
    val combinedCancelled = { serviceCancelled() || isCancelled() }
    val combinedProgress: (Long, Long) -> Unit = { bytesRead, total ->
      serviceProgress(bytesRead, total)
      onProgress(bytesRead, total)
    }
    work(combinedCancelled, combinedProgress)
  }
  val onTerminal: (ModelDownloadState, Throwable?) -> Unit = { state, error ->
    when (state) {
      is ModelDownloadState.Completed -> completion.complete(Unit)
      is ModelDownloadState.Cancelled -> {
        val cancellation =
          (error as? CancellationException)
            ?: CancellationException(
              if (state.timedOut) "model download timed out" else "model download cancelled",
            )
        completion.completeExceptionally(cancellation)
      }
      is ModelDownloadState.Failed -> {
        completion.completeExceptionally(error ?: IOException("model download failed"))
      }
      else -> completion.completeExceptionally(error ?: IOException("unexpected download state"))
    }
  }
  var request: ModelDownloadRequest? = null
  while (request == null) {
    currentCoroutineContext().ensureActive()
    if (isCancelled()) throw CancellationException("model download cancelled")
    request =
      coordinator.reserve(
        key = key,
        label = label,
        packIds = packIds,
        totalBytes = totalBytes,
        partOfPlan = true,
        customWork = wrappedWork,
        onTerminal = onTerminal,
      )
    if (request == null) {
      coordinator.slotBusy.first { !it }
    }
  }
  try {
    startService(request)
  } catch (error: Throwable) {
    coordinator.abortReservation(request.requestId, error)
    throw error
  }
  try {
    completion.await()
  } catch (cancel: CancellationException) {
    coordinator.cancel(requestId = request.requestId, timedOut = false)
    throw cancel
  }
}

internal interface ModelDownloadServiceHost {
  fun startForeground(running: ModelDownloadState.Running?)

  fun updateNotification(running: ModelDownloadState.Running?)

  fun stopForegroundAndSelf(startId: Int?)

  fun stopSelfOnly(startId: Int?) {
    stopForegroundAndSelf(startId)
  }
}

internal sealed interface ModelDownloadCommand {
  data class Start(
    val request: ModelDownloadRequest,
  ) : ModelDownloadCommand

  /** Covers downloads that run outside the coordinator, and the gaps between coordinated ones. */
  data object KeepForeground : ModelDownloadCommand

  data object Cancel : ModelDownloadCommand

  data object Invalid : ModelDownloadCommand
}

/** Pure lifecycle state controller for [ModelDownloadService], testable without Android framework stubs. */
internal class ModelDownloadServiceController(
  private val coordinator: ModelDownloadCoordinator,
  private val host: ModelDownloadServiceHost,
  private val pendingDownloads: () -> ForegroundDownloads? = { null },
  private val runDownload: (
    packIds: List<String>,
    cancelled: () -> Boolean,
    onProgress: (Long, Long) -> Unit,
  ) -> Unit,
) {
  private var lastStartId: Int? = null
  private var foregroundActive = false
  private val ownedRequestIds = linkedSetOf<Long>()
  private val mutablePendingHolds = MutableStateFlow(0)

  /** Counts how often the service stayed foreground only for pending downloads; each needs a re-check once they drain. */
  val pendingHolds: StateFlow<Int> = mutablePendingHolds.asStateFlow()

  fun onStartCommand(
    command: ModelDownloadCommand,
    startId: Int,
  ): Int {
    lastStartId = startId
    when (command) {
      is ModelDownloadCommand.Start -> {
        val initialRunning = coordinator.currentRunning()
        try {
          host.startForeground(initialRunning)
          foregroundActive = true
        } catch (error: RuntimeException) {
          coordinator.abortReservation(command.request.requestId, error)
          if (!foregroundActive && !coordinator.isActive()) {
            host.stopSelfOnly(startId)
          }
          return Service.START_NOT_STICKY
        }
        val started =
          coordinator.launch(command.request) { cancelled, onProgress ->
            runDownload(command.request.packIds, cancelled, onProgress)
          }
        if (started) {
          ownedRequestIds.add(command.request.requestId)
        }
        val running = coordinator.currentRunning()
        if ((!started && running == null) || !coordinator.isActive()) {
          stopForegroundUnlessPending(startId)
        }
      }
      ModelDownloadCommand.Cancel -> {
        coordinator.cancel(timedOut = false)
        stopForegroundUnlessPending(startId)
      }
      ModelDownloadCommand.KeepForeground, ModelDownloadCommand.Invalid -> {
        if (!foregroundActive) {
          try {
            host.startForeground(coordinator.currentRunning())
            foregroundActive = true
          } catch (_: RuntimeException) {
            if (!coordinator.isActive()) {
              host.stopSelfOnly(startId)
            }
            return Service.START_NOT_STICKY
          }
        }
        if (!coordinator.isActive()) {
          stopForegroundUnlessPending(startId)
        }
      }
    }
    return Service.START_NOT_STICKY
  }

  fun onStateChanged(state: ModelDownloadState) {
    if (!foregroundActive) return
    if (state is ModelDownloadState.Running) {
      host.updateNotification(state)
    } else if (!coordinator.isActive()) {
      stopForegroundUnlessPending(lastStartId)
      if (foregroundActive) host.updateNotification(null)
    }
  }

  fun onTimeout(
    startId: Int,
    fgsType: Int? = null,
  ) {
    lastStartId = startId
    for (requestId in ownedRequestIds) {
      coordinator.cancel(requestId = requestId, timedOut = true)
    }
    // Android 14+/15 requires stopping promptly on timeout regardless of queued startIds.
    foregroundActive = false
    host.stopForegroundAndSelf(null)
  }

  fun onDestroy() {
    for (requestId in ownedRequestIds) {
      coordinator.cancel(requestId = requestId, timedOut = false)
    }
    foregroundActive = false
  }

  private fun stopForegroundUnlessPending(startId: Int?) {
    if (foregroundActive && pendingDownloads() != null) {
      mutablePendingHolds.value++
      return
    }
    foregroundActive = false
    host.stopForegroundAndSelf(startId)
  }
}

/**
 * Feeds [controller] from the coordinated run and the Manage Languages queue. Only progress is sampled:
 * run results and the queue draining decide when the service stops, so they must never be skipped.
 */
@OptIn(FlowPreview::class)
internal fun CoroutineScope.launchDownloadObservers(
  coordinator: ModelDownloadCoordinator,
  downloads: StateFlow<Map<DownloadId, DownloadStatus>>,
  controller: ModelDownloadServiceController,
): Job =
  launch {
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
    launch {
      // Waiting from each hold, instead of watching for empty/non-empty changes, also catches a queue
      // that fills and drains before this collector gets to run.
      controller.pendingHolds.collectLatest {
        downloads.first { foregroundDownloads(it) == null }
        controller.onStateChanged(coordinator.state.value)
      }
    }
    launch {
      downloads
        .sample(HARDENED_NOTIFICATION_SAMPLE_MS)
        .map(::foregroundDownloads)
        .distinctUntilChanged()
        .collect { controller.onStateChanged(coordinator.state.value) }
    }
  }

/**
 * Notification progress in permille, or null while the size is unknown. A Manage Languages plan covers
 * several coordinated runs, so its own total wins over the progress of whichever pack is running. A
 * setup download is not part of that plan and always shows its own progress.
 */
internal fun downloadNotificationPermille(
  running: ModelDownloadState.Running?,
  pending: ForegroundDownloads?,
): Int? {
  val plan = pending?.takeIf { it.total > 0L && running?.partOfPlan != false }
  val done = plan?.done ?: running?.bytesRead ?: 0L
  val total = plan?.total ?: running?.totalBytes ?: 0L
  if (total <= 0L) return null
  return (done * 1000L / total).toInt().coerceIn(0, 1000)
}

/**
 * Non-exported `dataSync` foreground service owning hardened model download execution so verified
 * resumable downloads survive activity backgrounding and configuration changes.
 */
class ModelDownloadService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var observerJob: Job? = null
  private val downloads by lazy {
    (application as TranslatorApplication).apply { ensureServicesInitialized() }.downloadManager
  }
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

          override fun updateNotification(running: ModelDownloadState.Running?) {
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

          override fun stopSelfOnly(startId: Int?) {
            if (startId != null) stopSelf(startId) else stopSelf()
          }
        },
      pendingDownloads = { foregroundDownloads(downloads.state.value) },
      runDownload = { packIds, cancelled, onProgress ->
        val policy = models.modelPolicy()
        val packs = packIds.map { policy.resolve(it) }
        models.downloadAndActivate(packs = packs, cancelled = cancelled, onProgress = onProgress)
      },
    )
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    val command = parseCommand(intent)
    val result = controller.onStartCommand(command, startId)
    if (observerJob == null) {
      observerJob = scope.launchDownloadObservers(coordinator, downloads.state, controller)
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
      ACTION_KEEP_FOREGROUND -> ModelDownloadCommand.KeepForeground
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
    val pending = foregroundDownloads(downloads.state.value)
    val contentActivity = if (pending != null) MainActivity::class.java else ModelSetupActivity::class.java
    val openIntent =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, contentActivity).apply {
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
    // Cancel only reaches the coordinated run, so offer it only while there is one.
    if (running != null) builder.addAction(0, getString(R.string.model_setup_cancel_download), cancelIntent)

    val permille =
      downloadNotificationPermille(running, pending) ?: return builder.setProgress(0, 0, true).build()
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
    private const val ACTION_KEEP_FOREGROUND = "dev.davidv.translator.models.action.KEEP_FOREGROUND"
    private const val EXTRA_REQUEST_ID = "dev.davidv.translator.models.extra.REQUEST_ID"
    private const val EXTRA_KEY = "dev.davidv.translator.models.extra.KEY"
    private const val EXTRA_LABEL = "dev.davidv.translator.models.extra.LABEL"
    private const val EXTRA_PACK_IDS = "dev.davidv.translator.models.extra.PACK_IDS"
    private const val EXTRA_TOTAL_BYTES = "dev.davidv.translator.models.extra.TOTAL_BYTES"

    internal val coordinator = ModelDownloadCoordinator()

    internal val state: StateFlow<ModelDownloadState>
      get() = coordinator.state

    internal fun isActive(): Boolean = coordinator.isActive()

    private fun startServiceForRequest(
      context: Context,
      request: ModelDownloadRequest,
    ) {
      val intent =
        Intent(context, ModelDownloadService::class.java).apply {
          action = ACTION_START
          putExtra(EXTRA_REQUEST_ID, request.requestId)
          putExtra(EXTRA_KEY, request.key)
          putExtra(EXTRA_LABEL, request.label)
          putStringArrayListExtra(EXTRA_PACK_IDS, ArrayList(request.packIds))
          putExtra(EXTRA_TOTAL_BYTES, request.totalBytes)
        }
      ContextCompat.startForegroundService(context, intent)
    }

    /** Covers Manage Languages downloads in place of the upstream `DownloadService`. */
    internal fun startForDownloads(context: Context) {
      val intent = Intent(context, ModelDownloadService::class.java).setAction(ACTION_KEEP_FOREGROUND)
      try {
        ContextCompat.startForegroundService(context, intent)
      } catch (error: IllegalStateException) {
        // Android 12+ refuses background starts; the downloads still run while the process lives.
        Log.w(TAG, "Foreground service start refused", error)
      }
    }

    internal fun startDownload(
      context: Context,
      key: String,
      label: String,
      packIds: List<String>,
      totalBytes: Long,
    ): Long? {
      val request = coordinator.reserve(key, label, packIds, totalBytes) ?: return null
      try {
        startServiceForRequest(context, request)
      } catch (error: RuntimeException) {
        coordinator.abortReservation(request.requestId, error)
        throw error
      }
      return request.requestId
    }

    internal suspend fun runDownload(
      context: Context,
      key: String,
      label: String,
      packIds: List<String>,
      totalBytes: Long,
      isCancelled: () -> Boolean,
      onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
      work: ModelDownloadWork,
    ) {
      runCoordinatedDownload(
        coordinator = coordinator,
        key = key,
        label = label,
        packIds = packIds,
        totalBytes = totalBytes,
        isCancelled = isCancelled,
        onProgress = onProgress,
        startService = { request -> startServiceForRequest(context, request) },
        work = work,
      )
    }

    internal fun cancelDownload() {
      coordinator.cancel(timedOut = false)
    }
  }
}
