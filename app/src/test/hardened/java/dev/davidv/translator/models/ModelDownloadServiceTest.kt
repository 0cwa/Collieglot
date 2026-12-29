// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import dev.davidv.translator.DownloadId
import dev.davidv.translator.DownloadStatus
import dev.davidv.translator.SupportKind
import dev.davidv.translator.TranslationPackFileSpec
import dev.davidv.translator.TranslationPackSpec
import dev.davidv.translator.VerifiedTranslationHook
import dev.davidv.translator.foregroundDownloads
import dev.davidv.translator.startDownloadForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private class RecordingServiceHost(
  private val onStartForeground: (() -> Unit)? = null,
) : ModelDownloadServiceHost {
  val foregroundStarts = mutableListOf<ModelDownloadState.Running?>()
  val notificationUpdates = mutableListOf<ModelDownloadState.Running?>()
  val stopCalls = mutableListOf<Int?>()
  val stopSelfOnlyCalls = mutableListOf<Int?>()

  override fun startForeground(running: ModelDownloadState.Running?) {
    onStartForeground?.invoke()
    foregroundStarts.add(running)
  }

  override fun updateNotification(running: ModelDownloadState.Running?) {
    notificationUpdates.add(running)
  }

  override fun stopForegroundAndSelf(startId: Int?) {
    stopCalls.add(startId)
  }

  override fun stopSelfOnly(startId: Int?) {
    stopSelfOnlyCalls.add(startId)
  }
}

private class ManualQueueExecutorService : AbstractExecutorService() {
  val queued = mutableListOf<Runnable>()
  private var shutdown = false

  override fun shutdown() {
    shutdown = true
  }

  override fun shutdownNow(): List<Runnable> {
    shutdown = true
    return queued.toList().also { queued.clear() }
  }

  override fun isShutdown(): Boolean = shutdown

  override fun isTerminated(): Boolean = shutdown

  override fun awaitTermination(
    timeout: Long,
    unit: TimeUnit,
  ): Boolean = true

  override fun execute(command: Runnable) {
    queued.add(command)
  }
}

class ModelDownloadServiceTest {
  @Test fun startProgressAndCompleteLifecycleStopsForegroundCleanly() {
    val executor = Executors.newSingleThreadExecutor()
    val coordinator = ModelDownloadCoordinator(executor)
    val host = RecordingServiceHost()
    val allowFinish = CountDownLatch(1)
    val startedWork = CountDownLatch(1)
    val controller =
      ModelDownloadServiceController(coordinator, host) { _, _, onProgress ->
        startedWork.countDown()
        onProgress(50L, 100L)
        assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
        onProgress(100L, 100L)
      }

    try {
      val request = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)
      assertNotNull(request)
      // Concurrent reservation fails while active.
      assertNull(coordinator.reserve("fr", "French", listOf("pack-fr"), 100L))

      controller.onStartCommand(ModelDownloadCommand.Start(request!!), startId = 7)
      assertTrue(startedWork.await(5, TimeUnit.SECONDS))
      assertEquals(1, host.foregroundStarts.size)
      assertTrue(host.stopCalls.isEmpty())

      val runningState = coordinator.currentRunning()
      assertNotNull(runningState)
      controller.onStateChanged(runningState!!)
      assertEquals(1, host.notificationUpdates.size)

      allowFinish.countDown()
      awaitUntil { coordinator.state.value is ModelDownloadState.Completed }
      controller.onStateChanged(coordinator.state.value)

      val completed = coordinator.state.value as ModelDownloadState.Completed
      assertEquals(request.requestId, completed.requestId)
      assertFalse(coordinator.isActive())
      assertEquals(listOf<Int?>(7), host.stopCalls)
    } finally {
      allowFinish.countDown()
      executor.shutdownNow()
    }
  }

  @Test fun onTimeoutCancelsActiveDownloadAndStopsSelfUnconditionally() {
    val executor = Executors.newSingleThreadExecutor()
    val coordinator = ModelDownloadCoordinator(executor)
    val host = RecordingServiceHost()
    val entered = CountDownLatch(1)
    val observedCancelled = AtomicBoolean(false)
    val workerExited = CountDownLatch(1)

    val controller =
      ModelDownloadServiceController(coordinator, host) { _, cancelled, _ ->
        try {
          entered.countDown()
          while (!cancelled()) {
            try {
              Thread.sleep(20L)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              break
            }
          }
          observedCancelled.set(true)
        } finally {
          workerExited.countDown()
        }
      }

    try {
      val request = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)!!
      controller.onStartCommand(ModelDownloadCommand.Start(request), startId = 11)
      assertTrue(entered.await(5, TimeUnit.SECONDS))

      // Android 15 calls onTimeout(startId, fgsType); service must cancel & stopSelf() cleanly.
      controller.onTimeout(startId = 11, fgsType = 1)

      val state = coordinator.state.value
      assertTrue(state is ModelDownloadState.Cancelled)
      assertTrue((state as ModelDownloadState.Cancelled).timedOut)
      assertFalse(coordinator.isActive())
      assertEquals(listOf<Int?>(null), host.stopCalls)
      assertTrue(workerExited.await(5, TimeUnit.SECONDS))
      assertTrue(observedCancelled.get())
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun cancelCommandAndPreStartCancelRaceDoNotLeakOrStartStaleWork() {
    val executor = Executors.newSingleThreadExecutor()
    val coordinator = ModelDownloadCoordinator(executor)
    val host = RecordingServiceHost()
    val workInvoked = AtomicBoolean(false)
    val controller =
      ModelDownloadServiceController(coordinator, host) { _, _, _ ->
        workInvoked.set(true)
      }

    try {
      // Reserve then cancel BEFORE onStartCommand arrives.
      val request = coordinator.reserve("de", "German", listOf("pack-de"), 500L)!!
      assertTrue(coordinator.cancel(timedOut = false))
      assertTrue(coordinator.state.value is ModelDownloadState.Cancelled)
      assertFalse((coordinator.state.value as ModelDownloadState.Cancelled).timedOut)

      // Late start command must satisfy FGS contract (startForeground) then immediately stop without running work.
      controller.onStartCommand(ModelDownloadCommand.Start(request), startId = 3)
      assertEquals(1, host.foregroundStarts.size)
      assertEquals(listOf<Int?>(3), host.stopCalls)
      assertFalse(workInvoked.get())

      // Explicit ACTION_CANCEL stops cleanly.
      controller.onStartCommand(ModelDownloadCommand.Cancel, startId = 4)
      assertEquals(listOf<Int?>(3, 4), host.stopCalls)
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun onDestroyCancelsInFlightDownloadAndFailureTransitionsCleanly() {
    val executor = Executors.newSingleThreadExecutor()
    val coordinator = ModelDownloadCoordinator(executor)
    val host = RecordingServiceHost()
    val entered = CountDownLatch(1)
    val exited = CountDownLatch(1)

    val controller =
      ModelDownloadServiceController(coordinator, host) { _, cancelled, _ ->
        try {
          entered.countDown()
          while (!cancelled()) {
            try {
              Thread.sleep(20L)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              break
            }
          }
        } finally {
          exited.countDown()
        }
      }

    try {
      val first = coordinator.reserve("fr", "French", listOf("pack-fr"), 200L)!!
      controller.onStartCommand(ModelDownloadCommand.Start(first), startId = 1)
      assertTrue(entered.await(5, TimeUnit.SECONDS))

      controller.onDestroy()
      assertTrue(exited.await(5, TimeUnit.SECONDS))
      assertFalse(coordinator.isActive())
      assertTrue(coordinator.state.value is ModelDownloadState.Cancelled)

      // Next request fails with IOException -> transitions to Failed and stops foreground.
      val failingController =
        ModelDownloadServiceController(coordinator, host) { _, _, _ ->
          throw IOException("network error")
        }
      val second = coordinator.reserve("it", "Italian", listOf("pack-it"), 200L)!!
      failingController.onStartCommand(ModelDownloadCommand.Start(second), startId = 2)
      awaitUntil { coordinator.state.value is ModelDownloadState.Failed }
      failingController.onStateChanged(coordinator.state.value)
      assertEquals(listOf<Int?>(2), host.stopCalls)
      assertFalse(coordinator.isActive())
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun invalidCommandStopsSelfCleanlyWithoutCrashing() {
    val executor = Executors.newSingleThreadExecutor()
    val coordinator = ModelDownloadCoordinator(executor)
    val host = RecordingServiceHost()
    val controller = ModelDownloadServiceController(coordinator, host) { _, _, _ -> }

    try {
      controller.onStartCommand(ModelDownloadCommand.Invalid, startId = 9)
      assertEquals(1, host.foregroundStarts.size)
      assertEquals(listOf<Int?>(9), host.stopCalls)
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun synchronousCompletionDuringOnStartCommandStopsForegroundImmediately() {
    val directExecutor =
      object : java.util.concurrent.AbstractExecutorService() {
        private var shutdown = false

        override fun shutdown() {
          shutdown = true
        }

        override fun shutdownNow(): List<Runnable> {
          shutdown = true
          return emptyList()
        }

        override fun isShutdown(): Boolean = shutdown

        override fun isTerminated(): Boolean = shutdown

        override fun awaitTermination(
          timeout: Long,
          unit: TimeUnit,
        ): Boolean = true

        override fun execute(command: Runnable) {
          command.run()
        }
      }
    val coordinator = ModelDownloadCoordinator(directExecutor)
    val host = RecordingServiceHost()
    val controller =
      ModelDownloadServiceController(coordinator, host) { _, _, onProgress ->
        onProgress(100L, 100L)
      }

    val request = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)!!
    controller.onStartCommand(ModelDownloadCommand.Start(request), startId = 15)

    assertTrue(coordinator.state.value is ModelDownloadState.Completed)
    assertEquals(1, host.foregroundStarts.size)
    assertEquals(listOf<Int?>(15), host.stopCalls)
  }

  @Test fun cancelWhileQueuedReleasesSlotImmediatelyForRetryAndBailsOutSafely() {
    val queuedExecutor = ManualQueueExecutorService()
    val coordinator = ModelDownloadCoordinator(queuedExecutor)
    val host = RecordingServiceHost()
    val executedPacks = mutableListOf<List<String>>()
    val controller =
      ModelDownloadServiceController(coordinator, host) { packIds, _, _ ->
        executedPacks.add(packIds)
      }

    // Reserve and submit request 1; task sits in executor queue before executeRun starts.
    val first = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)!!
    controller.onStartCommand(ModelDownloadCommand.Start(first), startId = 1)
    assertEquals(1, queuedExecutor.queued.size)
    assertTrue(coordinator.slotBusy.value)

    // Cancel while still queued -> future cancelled AND activeRun released immediately.
    assertTrue(coordinator.cancel(timedOut = false))
    assertFalse(coordinator.isActive())
    assertFalse(coordinator.slotBusy.value)
    assertTrue(coordinator.state.value is ModelDownloadState.Cancelled)

    // Immediate retry must NOT report busy.
    val second = coordinator.reserve("fr", "French", listOf("pack-fr"), 200L)
    assertNotNull(second)
    controller.onStartCommand(ModelDownloadCommand.Start(second!!), startId = 2)
    assertEquals(2, queuedExecutor.queued.size)

    // Even if the cancelled first task runs later, it must bail out without touching work or second run.
    queuedExecutor.queued[0].run()
    assertTrue(executedPacks.isEmpty())
    assertEquals(second.requestId, coordinator.currentRunning()?.requestId)

    // Second task runs and completes cleanly.
    queuedExecutor.queued[1].run()
    assertEquals(listOf(listOf("pack-fr")), executedPacks)
    assertTrue(coordinator.state.value is ModelDownloadState.Completed)
    assertEquals(second.requestId, (coordinator.state.value as ModelDownloadState.Completed).requestId)
    assertFalse(coordinator.slotBusy.value)
  }

  @Test fun oldServiceInstanceOnDestroyAndOnTimeoutDoNotCancelNewerReservation() {
    val executor = Executors.newSingleThreadExecutor()
    val coordinator = ModelDownloadCoordinator(executor)
    val host1 = RecordingServiceHost()
    val host2 = RecordingServiceHost()
    val secondEntered = CountDownLatch(1)
    val secondExited = CountDownLatch(1)

    val controller1 = ModelDownloadServiceController(coordinator, host1) { _, _, _ -> }
    val controller2 =
      ModelDownloadServiceController(coordinator, host2) { _, cancelled, _ ->
        try {
          secondEntered.countDown()
          while (!cancelled()) {
            try {
              Thread.sleep(20L)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              break
            }
          }
        } finally {
          secondExited.countDown()
        }
      }

    try {
      // Request 1 runs and completes on service instance 1.
      val first = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)!!
      controller1.onStartCommand(ModelDownloadCommand.Start(first), startId = 1)
      awaitUntil { coordinator.state.value is ModelDownloadState.Completed }
      controller1.onStateChanged(coordinator.state.value)

      // Request 2 is reserved (before instance 1 finishes destroying) and started on instance 2.
      val second = coordinator.reserve("fr", "French", listOf("pack-fr"), 200L)!!
      controller1.onDestroy()
      assertTrue(coordinator.isActive())
      assertEquals(second.requestId, coordinator.currentRunning()?.requestId)

      controller2.onStartCommand(ModelDownloadCommand.Start(second), startId = 2)
      assertTrue(secondEntered.await(5, TimeUnit.SECONDS))

      // Stale timeout/destroy on instance 1 must NOT cancel request 2 owned by instance 2.
      controller1.onTimeout(startId = 1, fgsType = 1)
      assertTrue(coordinator.isActive())
      assertEquals(second.requestId, coordinator.currentRunning()?.requestId)

      // Timeout on instance 2 DOES cancel request 2.
      controller2.onTimeout(startId = 2, fgsType = 1)
      assertTrue(secondExited.await(5, TimeUnit.SECONDS))
      assertFalse(coordinator.isActive())
      assertTrue((coordinator.state.value as ModelDownloadState.Cancelled).timedOut)
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun startForegroundRunsBeforeSubmitAndRejectionReleasesReservationCleanly() {
    val events = mutableListOf<String>()
    val recordingExecutor =
      object : AbstractExecutorService() {
        private var shutdown = false

        override fun shutdown() {
          shutdown = true
        }

        override fun shutdownNow(): List<Runnable> {
          shutdown = true
          return emptyList()
        }

        override fun isShutdown(): Boolean = shutdown

        override fun isTerminated(): Boolean = shutdown

        override fun awaitTermination(
          timeout: Long,
          unit: TimeUnit,
        ): Boolean = true

        override fun execute(command: Runnable) {
          events.add("submit")
          command.run()
        }
      }

    // Case 1: Normal flow promotes foreground BEFORE submitting work.
    val coordinator = ModelDownloadCoordinator(recordingExecutor)
    val orderingHost = RecordingServiceHost(onStartForeground = { events.add("startForeground") })
    val orderingController = ModelDownloadServiceController(coordinator, orderingHost) { _, _, _ -> }
    val first = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)!!
    orderingController.onStartCommand(ModelDownloadCommand.Start(first), startId = 1)
    assertEquals(listOf("startForeground", "submit"), events)

    // Case 2: Rejected startForeground does not submit work, fails cleanly, stops self, and allows retry.
    events.clear()
    val workInvoked = AtomicBoolean(false)
    val rejectingHost =
      RecordingServiceHost(
        onStartForeground = {
          events.add("startForeground-throws")
          throw SecurityException("foreground service start not allowed")
        },
      )
    val rejectingController =
      ModelDownloadServiceController(coordinator, rejectingHost) { _, _, _ ->
        workInvoked.set(true)
      }
    val second = coordinator.reserve("de", "German", listOf("pack-de"), 300L)!!
    rejectingController.onStartCommand(ModelDownloadCommand.Start(second), startId = 5)

    assertEquals(listOf("startForeground-throws"), events)
    assertFalse(workInvoked.get())
    assertFalse(coordinator.isActive())
    assertFalse(coordinator.slotBusy.value)
    assertTrue(coordinator.state.value is ModelDownloadState.Failed)
    assertEquals(second.requestId, (coordinator.state.value as ModelDownloadState.Failed).requestId)
    assertEquals(listOf<Int?>(5), rejectingHost.stopSelfOnlyCalls)
    assertTrue(rejectingHost.stopCalls.isEmpty())

    // Reservation slot is free for subsequent retry.
    val retry = coordinator.reserve("de", "German", listOf("pack-de"), 300L)
    assertNotNull(retry)
    coordinator.abortReservation(retry!!.requestId)
  }

  @Test fun manageLanguagesDownloadsUseOneForegroundServiceForTheWholePlan() =
    runBlocking {
      val executor = Executors.newSingleThreadExecutor()
      val coordinator = ModelDownloadCoordinator(executor)
      val host = RecordingServiceHost()
      var downloads: Map<DownloadId, DownloadStatus> = emptyMap()
      val controller =
        ModelDownloadServiceController(
          coordinator = coordinator,
          host = host,
          pendingDownloads = { foregroundDownloads(downloads) },
          runDownload = { _, _, _ -> },
        )
      var startId = 0
      var defaultServiceStarts = 0
      val runner =
        object : VerifiedDownloadRunner {
          override suspend fun run(
            key: String,
            label: String,
            packIds: List<String>,
            totalBytes: Long,
            isCancelled: () -> Boolean,
            onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
            work: ModelDownloadWork,
          ) = runCoordinatedDownload(
            coordinator = coordinator,
            key = key,
            label = label,
            packIds = packIds,
            totalBytes = totalBytes,
            isCancelled = isCancelled,
            onProgress = onProgress,
            startService = { controller.onStartCommand(ModelDownloadCommand.Start(it), ++startId) },
            work = work,
          )

          override fun startForegroundService(): Boolean {
            controller.onStartCommand(ModelDownloadCommand.KeepForeground, ++startId)
            return true
          }
        }
      val backend =
        object : VerifiedStoreBackend {
          override fun approvedPacks(): List<ModelPack> = emptyList()

          override fun installedPacks(): List<ModelPack> = emptyList()

          override fun activeGenerationDir(pack: ModelPack): File? = null

          override fun downloadAndActivate(
            pack: ModelPack,
            isCancelled: () -> Boolean,
            onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
          ) = Unit

          override fun withVerifiedLease(
            pack: ModelPack,
            isCancelled: () -> Boolean,
            block: ((String) -> File) -> Unit,
          ) = Unit

          override fun removePack(packId: String) = Unit

          override fun notifyModelsChanged() = Unit
        }
      val hook: VerifiedTranslationHook =
        VerifiedCatalogBridge(backend = backend, specsProvider = { emptyMap() }, downloadRunner = runner)

      try {
        // Builds without a hook, or whose hook has no service, keep the upstream DownloadService.
        val noHook: VerifiedTranslationHook? = null
        noHook.startDownloadForeground { defaultServiceStarts++ }
        VerifiedCatalogBridge(backend = backend, specsProvider = { emptyMap() })
          .startDownloadForeground { defaultServiceStarts++ }
        assertEquals(2, defaultServiceStarts)

        // The standard part of the plan is covered without starting DownloadService.
        downloads = mapOf(DownloadId.Support(SupportKind.ADBLOCK) to DownloadStatus.Running(10L, 100L))
        hook.startDownloadForeground { defaultServiceStarts++ }
        assertEquals(2, defaultServiceStarts)
        assertEquals(listOf<ModelDownloadState.Running?>(null), host.foregroundStarts)
        assertTrue(host.stopCalls.isEmpty())

        // Consecutive verified packs reuse the service, which stays foreground between them.
        repeat(2) { index ->
          runner.run("pack-$index", "Pack $index", listOf("pack-$index"), 100L, { false }, { _, _ -> }) { _, _ -> }
          assertTrue(coordinator.state.value is ModelDownloadState.Completed)
          assertTrue(host.foregroundStarts.last()!!.partOfPlan)
          controller.onStateChanged(coordinator.state.value)
          assertTrue(host.stopCalls.isEmpty())
          assertNull(host.notificationUpdates.last())
        }

        // The service stops once nothing is pending, and a late start request does not leave it running.
        downloads = emptyMap()
        controller.onStateChanged(coordinator.state.value)
        assertEquals(listOf<Int?>(startId), host.stopCalls)
        hook.startDownloadForeground { defaultServiceStarts++ }
        assertEquals(listOf<Int?>(startId - 1, startId), host.stopCalls)

        // A timeout stops the service at once, even though a stalled download is still pending.
        downloads = mapOf(DownloadId.Support(SupportKind.ADBLOCK) to DownloadStatus.Running(10L, 100L))
        hook.startDownloadForeground { defaultServiceStarts++ }
        controller.onTimeout(startId = startId, fgsType = 1)
        assertNull(host.stopCalls.last())
        assertEquals(3, host.stopCalls.size)
        assertEquals(2, defaultServiceStarts)
      } finally {
        executor.shutdownNow()
      }
    }

  @Test fun queueThatFillsAndDrainsBetweenProgressSamplesStillStopsTheService() =
    runBlocking {
      val adblock = DownloadId.Support(SupportKind.ADBLOCK) to DownloadStatus.Running(10L, 100L)
      val executor = ManualQueueExecutorService()
      val coordinator = ModelDownloadCoordinator(executor)
      val host = RecordingServiceHost()
      val downloads = MutableStateFlow<Map<DownloadId, DownloadStatus>>(emptyMap())
      val controller =
        ModelDownloadServiceController(
          coordinator = coordinator,
          host = host,
          pendingDownloads = { foregroundDownloads(downloads.value) },
          runDownload = { _, _, _ -> },
        )
      val request = coordinator.reserve("es", "Spanish", listOf("pack-es"), 100L)!!
      controller.onStartCommand(ModelDownloadCommand.Start(request), startId = 1)
      val observers = launchDownloadObservers(coordinator, downloads, controller)
      try {
        // The sampled observer has recorded an empty queue while the coordinated run is active.
        delay(700L)
        assertTrue(host.stopCalls.isEmpty())

        // A short download spans the end of the coordinated run and is gone before the next sample.
        downloads.value = mapOf(adblock)
        executor.queued.single().run()
        controller.onStartCommand(ModelDownloadCommand.KeepForeground, startId = 2)
        repeat(10) { yield() }
        assertTrue(coordinator.state.value is ModelDownloadState.Completed)
        assertTrue(host.stopCalls.isEmpty())
        downloads.value = emptyMap()

        // The drained queue stops the service without waiting for a sample.
        repeat(10) { yield() }
        assertEquals(listOf<Int?>(2), host.stopCalls)
      } finally {
        observers.cancel()
      }
    }

  @Test fun manageLanguagesPlanProgressNeverRestartsForTheNextPack() {
    val executor = ManualQueueExecutorService()
    val coordinator = ModelDownloadCoordinator(executor)
    val id = DownloadId.Support(SupportKind.ADBLOCK)
    var downloads: Map<DownloadId, DownloadStatus> = emptyMap()
    val shown = mutableListOf<Int?>()
    val host =
      object : ModelDownloadServiceHost {
        override fun startForeground(running: ModelDownloadState.Running?) = updateNotification(running)

        override fun updateNotification(running: ModelDownloadState.Running?) {
          shown.add(downloadNotificationPermille(running, foregroundDownloads(downloads)))
        }

        override fun stopForegroundAndSelf(startId: Int?) = Unit
      }
    lateinit var controller: ModelDownloadServiceController
    controller =
      ModelDownloadServiceController(
        coordinator = coordinator,
        host = host,
        pendingDownloads = { foregroundDownloads(downloads) },
        runDownload = { _, _, onProgress ->
          repeat(2) { half ->
            onProgress(50L * (half + 1), 100L)
            (downloads[id] as? DownloadStatus.Running)?.let {
              downloads = mapOf(id to it.copy(done = it.done + 50L))
            }
            controller.onStateChanged(coordinator.state.value)
          }
        },
      )
    var startId = 0

    fun runPack(
      packId: String,
      partOfPlan: Boolean,
    ) {
      val request = coordinator.reserve(packId, packId, listOf(packId), 100L, partOfPlan)!!
      controller.onStartCommand(ModelDownloadCommand.Start(request), ++startId)
      controller.onStateChanged(coordinator.state.value)
      executor.queued.removeAt(0).run()
      controller.onStateChanged(coordinator.state.value)
    }

    // A two-pack plan keeps showing its own total while each pack restarts at zero.
    downloads = mapOf(id to DownloadStatus.Running(0L, 200L))
    controller.onStartCommand(ModelDownloadCommand.KeepForeground, ++startId)
    runPack("pack-1", partOfPlan = true)
    runPack("pack-2", partOfPlan = true)
    assertEquals(listOf<Int?>(0, 0, 0, 250, 500, 500, 500, 500, 750, 1000, 1000), shown)

    // A setup download still shows its own progress, whatever a concurrent plan is doing.
    val concurrentPlans =
      listOf<Map<DownloadId, DownloadStatus>>(
        emptyMap(),
        mapOf(id to DownloadStatus.Queued),
        mapOf(id to DownloadStatus.Running(100L, 1000L)),
      )
    for (plan in concurrentPlans) {
      downloads = plan
      shown.clear()
      runPack("setup-pack", partOfPlan = false)
      assertEquals(listOf<Int?>(0, 0, 500, 1000), shown.take(4))
    }
  }

  @Test fun timeoutBetweenFinishedWorkAndSlotReleaseIsTheOnlyTerminalResult() {
    for (workError in listOf(null, IOException("network error"))) {
      val executor = Executors.newSingleThreadExecutor()
      val coordinator = ModelDownloadCoordinator(executor)
      val host = RecordingServiceHost()
      val controller = ModelDownloadServiceController(coordinator, host) { _, _, _ -> }
      val lockField = ModelDownloadCoordinator::class.java.getDeclaredField("lock").apply { isAccessible = true }
      val lock = checkNotNull(lockField.get(coordinator))
      val worker = AtomicReference<Thread>()
      val serviceStarted = CountDownLatch(1)
      val workEntered = CountDownLatch(1)
      val allowFinish = CountDownLatch(1)

      try {
        runBlocking {
          val waiter =
            async(Dispatchers.Default) {
              runCatching {
                runCoordinatedDownload(
                  coordinator = coordinator,
                  key = "es",
                  label = "Spanish",
                  packIds = listOf("pack-es"),
                  totalBytes = 100L,
                  isCancelled = { false },
                  onProgress = { _, _ -> },
                  startService = { request ->
                    controller.onStartCommand(ModelDownloadCommand.Start(request), startId = 1)
                    serviceStarted.countDown()
                  },
                ) { _, _ ->
                  worker.set(Thread.currentThread())
                  workEntered.countDown()
                  assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                  if (workError != null) throw workError
                }
              }
            }
          assertTrue(serviceStarted.await(5, TimeUnit.SECONDS))
          assertTrue(workEntered.await(5, TimeUnit.SECONDS))

          // Hold the coordinator lock so the worker finishes its work but cannot release the slot yet.
          synchronized(lock) {
            allowFinish.countDown()
            awaitUntil { worker.get().state == Thread.State.BLOCKED }
            controller.onTimeout(startId = 1, fgsType = 1)
          }

          val waiterError = waiter.await().exceptionOrNull()
          assertTrue("$waiterError", waiterError is CancellationException)
          assertEquals("model download timed out", waiterError?.message)
        }
        val state = coordinator.state.value
        assertTrue("$state", state is ModelDownloadState.Cancelled && state.timedOut)
        assertFalse(coordinator.slotBusy.value)
        assertEquals(listOf<Int?>(null), host.stopCalls)
      } finally {
        allowFinish.countDown()
        executor.shutdownNow()
      }
    }
  }

  @Test fun verifiedCatalogBridgeRoutesTranslationAndSpeechThroughServiceAndHonorsTimeout() =
    runBlocking {
      val root = Files.createTempDirectory("catalog-service-route").toFile()
      val storeRoot = File(root, "store")
      val quarantineRoot = File(root, "quarantine")
      val privateRoot = File(root, "no_backup").apply { mkdirs() }
      val baseDir = File(root, "files").apply { mkdirs() }
      val executor = Executors.newSingleThreadExecutor()
      val coordinator = ModelDownloadCoordinator(executor)
      val host = RecordingServiceHost()
      val controller = ModelDownloadServiceController(coordinator, host) { _, _, _ -> }
      val startIdCounter = AtomicInteger(0)

      val serviceRunner =
        VerifiedDownloadRunner { key, label, packIds, totalBytes, isCancelled, onProgress, work ->
          runCoordinatedDownload(
            coordinator = coordinator,
            key = key,
            label = label,
            packIds = packIds,
            totalBytes = totalBytes,
            isCancelled = isCancelled,
            onProgress = onProgress,
            startService = { request ->
              controller.onStartCommand(ModelDownloadCommand.Start(request), startIdCounter.incrementAndGet())
            },
            work = work,
          )
        }

      try {
        val fixture = ModelQuarantineTest()
        val data = "catalog-routed-payload".repeat(20).toByteArray()
        val wire = fixture.gzip(data)
        val policy = fixture.policy(wire, data)
        val pack = policy.approvedPacks().single()
        val spec =
          TranslationPackSpec(
            packId = pack.id,
            fromCode = "es",
            toCode = "en",
            files =
              listOf(
                TranslationPackFileSpec("model", "bin/model.esen.bin", "https://example.invalid/m", 10, true),
                TranslationPackFileSpec("lex", "bin/lex.esen.bin", "https://example.invalid/l", 10, true),
                TranslationPackFileSpec("vocab", "bin/vocab.esen.spm", "https://example.invalid/v", 10, true),
              ),
          )
        val installed = InstalledModelPacks(storeRoot, policy)
        var blockBackend = false
        val enteredBackend = CountDownLatch(1)
        var notifications = 0
        val backend =
          object : VerifiedStoreBackend {
            override fun approvedPacks(): List<ModelPack> = policy.approvedPacks()

            override fun installedPacks(): List<ModelPack> {
              installed.initialize()
              return installed.installed()
            }

            override fun activeGenerationDir(pack: ModelPack): File? {
              installed.initialize()
              return installed.activeGenerationDir(pack)
            }

            override fun downloadAndActivate(
              pack: ModelPack,
              isCancelled: () -> Boolean,
              onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
            ) {
              if (blockBackend) {
                enteredBackend.countDown()
                while (!isCancelled()) {
                  try {
                    Thread.sleep(20L)
                  } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw java.util.concurrent.CancellationException("interrupted")
                  }
                }
                throw java.util.concurrent.CancellationException("timed out")
              }
              ModelQuarantine(quarantineRoot, isCancelled, usableSpace = { Long.MAX_VALUE })
                .acquire(policy, pack.id, ModelSource { _, _ -> ByteArrayInputStream(wire) }, onProgress = onProgress)
                .use { stage -> installed.activate(stage, pack.engine, { it() }, isCancelled) }
            }

            override fun withVerifiedLease(
              pack: ModelPack,
              isCancelled: () -> Boolean,
              block: ((String) -> File) -> Unit,
            ) {
              val selection = installed.selection(pack)!!
              installed.leaseAll(listOf(selection), isCancelled)!!.single().use { lease ->
                block { role -> lease.file(role) }
              }
            }

            override fun removePack(packId: String) = installed.remove(policy.resolve(packId))

            override fun notifyModelsChanged() {
              notifications++
            }
          }

        val vadRaw = "speech-service-routed".repeat(30).toByteArray()
        val vadWire = fixture.gzip(vadRaw)
        val shaWire =
          java.security.MessageDigest.getInstance("SHA-256").digest(vadWire)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val shaInstalled =
          java.security.MessageDigest.getInstance("SHA-256").digest(vadRaw)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val speechPolicy =
          ModelPolicy.parseBundled(
            """
            {
              "version": 1,
              "packs": [],
              "speech": [
                {
                  "id": "support-asr-silero-vad",
                  "role": "vad",
                  "installPath": "bin/asr/silero_vad.onnx",
                  "encoding": "gzip",
                  "url": "https://offline-translator.davidv.dev/support/1/silero_vad.onnx.gz",
                  "wire": { "sha256": "$shaWire", "length": ${vadWire.size} },
                  "installed": { "sha256": "$shaInstalled", "length": ${vadRaw.size} },
                  "license": "MIT",
                  "provenance": "dkaraush-tinyasr-39021c5"
                }
              ]
            }
            """.trimIndent(),
          )
        var blockSpeech = false
        val enteredSpeech = CountDownLatch(1)
        val speechFs =
          object : SpeechFs {
            override fun isRegularFile(file: File): Boolean = file.isFile

            override fun isRealDirectory(file: File): Boolean = file.isDirectory

            override fun stamp(file: File): VerifiedFileStamp? = if (file.isFile) VerifiedFileStamp(1L, 1L, file.length(), 0L, 0L) else null

            override fun sameUnderlyingFile(
              src: File,
              dst: File,
            ): Boolean = false

            override fun linkOrCopy(
              src: File,
              dst: File,
              expected: ModelCommitment,
            ): Boolean {
              dst.parentFile?.mkdirs()
              src.copyTo(dst, overwrite = true)
              return true
            }

            override fun atomicMove(
              src: File,
              dst: File,
            ) {
              dst.parentFile?.mkdirs()
              if (dst.exists()) dst.delete()
              if (!src.renameTo(dst)) throw IOException("rename failed")
            }
          }
        val speechFiles =
          VerifiedSpeechFiles(
            privateRoot = privateRoot,
            privateFilesDir = baseDir,
            policy = speechPolicy,
            fs = speechFs,
            sourceFactory = { cancelled ->
              SpeechByteSource { _, _ ->
                if (blockSpeech) {
                  enteredSpeech.countDown()
                  while (!cancelled()) {
                    try {
                      Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                      Thread.currentThread().interrupt()
                      throw java.util.concurrent.CancellationException("interrupted")
                    }
                  }
                  throw java.util.concurrent.CancellationException("timed out")
                }
                ByteArrayInputStream(vadWire)
              }
            },
            usableSpace = { Long.MAX_VALUE / 4 },
          )
        val simpleLinker =
          object : VerifiedFileLinker {
            override fun sameUnderlyingFile(
              src: File,
              dst: File,
            ): Boolean = false

            override fun linkOrCopy(
              src: File,
              dst: File,
              expected: ModelCommitment,
            ): Boolean {
              dst.parentFile?.mkdirs()
              src.copyTo(dst, overwrite = true)
              return true
            }
          }
        val bridge =
          VerifiedCatalogBridge(
            backend = backend,
            specsProvider = { mapOf(("es" to "en") to spec) },
            linker = simpleLinker,
            speechFiles = speechFiles,
            downloadRunner = serviceRunner,
          )

        // 1) Translation install runs through ModelDownloadService, reports progress, projects files.
        val translationProgress = mutableListOf<Pair<Long, Long>>()
        bridge.installVerifiedDirection(
          fromCode = "es",
          toCode = "en",
          installPathsByRole = spec.installPathsByRole,
          baseDir = baseDir,
          isCancelled = { false },
          onProgress = { read, total -> translationProgress.add(read to total) },
        )
        assertTrue(translationProgress.isNotEmpty())
        assertEquals(1, notifications)
        assertArrayEquals(data, File(baseDir, "bin/model.esen.bin").readBytes())
        assertEquals(1, host.foregroundStarts.size)

        // 2) Speech install runs through ModelDownloadService, reports progress, promotes file.
        val speechProgress = mutableListOf<Pair<Long, Long>>()
        bridge.installVerifiedSpeech(
          packId = "support-asr-silero-vad",
          installPath = "bin/asr/silero_vad.onnx",
          baseDir = baseDir,
          isCancelled = { false },
          onProgress = { read, total -> speechProgress.add(read to total) },
        )
        assertTrue(speechProgress.isNotEmpty())
        assertArrayEquals(vadRaw, File(baseDir, "bin/asr/silero_vad.onnx").readBytes())
        assertEquals(2, host.foregroundStarts.size)

        // 3) ModelDownloadService.onTimeout cancels an in-flight Manage Languages translation download.
        blockBackend = true
        val timedOutTranslation =
          async(Dispatchers.Default) {
            bridge.installVerifiedDirection(
              fromCode = "es",
              toCode = "en",
              installPathsByRole = spec.installPathsByRole,
              baseDir = baseDir,
              isCancelled = { false },
              onProgress = { _, _ -> },
            )
          }
        assertTrue(enteredBackend.await(5, TimeUnit.SECONDS))
        controller.onTimeout(startId = 3, fgsType = 1)
        val translationError = runCatching { timedOutTranslation.await() }.exceptionOrNull()
        assertTrue(translationError is CancellationException)
        assertTrue((coordinator.state.value as ModelDownloadState.Cancelled).timedOut)

        // 4) ModelDownloadService.onTimeout cancels an in-flight Manage Languages speech download.
        File(privateRoot, "verified-speech/support-asr-silero-vad").delete()
        blockSpeech = true
        val timedOutSpeech =
          async(Dispatchers.Default) {
            bridge.installVerifiedSpeech(
              packId = "support-asr-silero-vad",
              installPath = "bin/asr/silero_vad.onnx",
              baseDir = baseDir,
              isCancelled = { false },
              onProgress = { _, _ -> },
            )
          }
        assertTrue(enteredSpeech.await(5, TimeUnit.SECONDS))
        controller.onTimeout(startId = 4, fgsType = 1)
        val speechError = runCatching { timedOutSpeech.await() }.exceptionOrNull()
        assertTrue(speechError is CancellationException)
        assertTrue((coordinator.state.value as ModelDownloadState.Cancelled).timedOut)
      } finally {
        executor.shutdownNow()
        root.deleteRecursively()
      }
    }

  private fun awaitUntil(
    timeoutMs: Long = 5000L,
    predicate: () -> Boolean,
  ) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (!predicate() && System.nanoTime() < deadline) {
      Thread.sleep(10L)
    }
    assertTrue("Condition not met within ${timeoutMs}ms", predicate())
  }
}
