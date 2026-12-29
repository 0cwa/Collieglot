// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private class RecordingServiceHost : ModelDownloadServiceHost {
  val foregroundStarts = mutableListOf<ModelDownloadState.Running?>()
  val notificationUpdates = mutableListOf<ModelDownloadState.Running>()
  val stopCalls = mutableListOf<Int?>()

  override fun startForeground(running: ModelDownloadState.Running?) {
    foregroundStarts.add(running)
  }

  override fun updateNotification(running: ModelDownloadState.Running) {
    notificationUpdates.add(running)
  }

  override fun stopForegroundAndSelf(startId: Int?) {
    stopCalls.add(startId)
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
