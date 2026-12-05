package dev.davidv.translator.engine

import dev.davidv.translator.models.ModelGenerationStore
import dev.davidv.translator.scheduler.EngineCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GatewayEngineTest {
  @Test fun cleanLoadRejectionDoesNotPoisonLaterRequests() {
    VerifiedEngineTest().fixture { _, first, _ ->
      VerifiedEngineTest().fixture { _, second, _ ->
        var attempt = 0
        val adapter =
          GatewayEngine(
            acquire = { _, _ -> listOf(if (attempt == 0) first else second) },
            open = { lease ->
              if (attempt++ == 0) {
                VerifiedEngine.load(lease, VerifiedNativeLoader { throw NativeLoadRejected() })
              } else {
                VerifiedEngine.load(
                  lease,
                  VerifiedNativeLoader {
                    object : VerifiedNativeEngine {
                      override fun cancellation() =
                        object : NativeCancellation {
                          override fun cancel() {}

                          override fun close() {}
                        }

                      override fun translate(
                        text: String,
                        cancellation: NativeCancellation,
                      ) = text

                      override fun destroy() {}
                    }
                  },
                )
              }
            },
          )
        val selection = ModelGenerationStore.Selection("pack", "generation", "digest")
        val snapshot = ApprovedSnapshot(listOf(selection), first.pack.source, first.pack.target)
        assertEquals(
          EngineFailure.LOAD,
          (
            runCatching {
              adapter.translate("one", "es", "en", snapshot, EngineCancellation())
            }.exceptionOrNull() as EngineException
          ).failure,
        )
        assertFalse(adapter.isPoisoned())
        assertEquals("two", adapter.translate("two", "es", "en", snapshot, EngineCancellation()))
        assertFalse(adapter.isPoisoned())
      }
    }
  }
}
