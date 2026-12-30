// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationRunsTest {
  // Like TranslationService.onEngine, return across a dispatcher boundary after
  // native work that cannot be interrupted. The test controls when it returns.
  private class ColdRequest {
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val drained = CompletableDeferred<Unit>()

    suspend fun translate(): String =
      withContext(Dispatchers.Default) {
        started.complete(Unit)
        withContext(NonCancellable) { finish.await() }
        drained.complete(Unit)
        "first message / es"
      }
  }

  @Test
  fun onlyNewestInputPublishesAfterColdRequest() = runBlocking {
    val published = mutableListOf<String>()
    coroutineScope {
      val runs = TranslationRuns(this)
      val cold = ColdRequest()
      runs.update { published.add(cold.translate()) }
      cold.started.await()
      runs.update { published.add("intermediate message / es") }
      runs.update {
        assertTrue(cold.drained.isCompleted)
        published.add("latest message / es")
      }
      cold.finish.complete(Unit)
    }
    assertEquals(listOf("latest message / es"), published)
  }

  @Test(timeout = 5000)
  fun warmEditWinsEvenWhenInitialSelectionReturnsLast() = runBlocking {
    val published = mutableListOf<String>()
    coroutineScope {
      val runs = TranslationRuns(this)
      val cold = ColdRequest()
      val warm = CompletableDeferred<Unit>()
      runs.replace { published.add(cold.translate()) }
      cold.started.await()
      runs.update {
        published.add("edited message / es")
        warm.complete(Unit)
      }
      try {
        warm.await()
      } finally {
        cold.finish.complete(Unit)
      }
    }
    assertEquals(listOf("edited message / es"), published)
  }

  @Test
  fun languageSwitchDropsActiveAndQueuedInputs() = runBlocking {
    val published = mutableListOf<String>()
    coroutineScope {
      val runs = TranslationRuns(this)
      val cold = ColdRequest()
      runs.update { published.add(cold.translate()) }
      cold.started.await()
      runs.update { published.add("latest message / es") }
      runs.replace { published.add("latest message / fr") }
      cold.finish.complete(Unit)
    }
    assertEquals(listOf("latest message / fr"), published)
  }

  @Test
  fun dismissalDropsBothColdAndPendingRequests() = runBlocking {
    val published = mutableListOf<String>()
    coroutineScope {
      val runs = TranslationRuns(this)
      val cold = ColdRequest()
      runs.update { published.add(cold.translate()) }
      cold.started.await()
      runs.update { published.add("pending message / es") }
      runs.cancel()
      cold.finish.complete(Unit)
    }
    assertEquals(emptyList<String>(), published)
  }
}
