package dev.davidv.translator.models

import dev.davidv.translator.engine.ApprovedSnapshot
import dev.davidv.translator.engine.GatewayEngine
import dev.davidv.translator.engine.NativeCancellation
import dev.davidv.translator.engine.VerifiedEngine
import dev.davidv.translator.engine.VerifiedNativeEngine
import dev.davidv.translator.gateway.TranslationError
import dev.davidv.translator.scheduler.Admission
import dev.davidv.translator.scheduler.BoundedTranslationScheduler
import dev.davidv.translator.scheduler.Outcome
import dev.davidv.translator.scheduler.SessionOpening
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayPivotTest {
    @Test fun oneRequestReturnsOnlyTheSecondLeg() {
        val opened = AtomicInteger()
        withModels(translate = { input ->
            when (opened.getAndIncrement()) {
                0 -> { assertEquals("Hola", input); "Hello" }
                else -> { assertEquals("Hello", input); "Hallo" }
            }
        }) { models, snapshot, scheduler ->
            val session = (scheduler.openSession() as SessionOpening.Opened).session
            val result = AtomicReference<Outcome>()
            val delivered = CountDownLatch(1)
            assertTrue(scheduler.submit(session, "Hola", "es", "de", snapshot) {
                result.set(it)
                delivered.countDown()
            } is Admission.Accepted)
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
            assertEquals("Hallo", (result.get() as Outcome.Success).text)
            assertEquals(2, opened.get())
            assertEquals(2, models.installed().size)
        }
    }

    @Test fun removedSecondGenerationCannotStartTheFirstLeg() {
        val opened = AtomicInteger()
        withModels(onOpen = { opened.incrementAndGet() }, translate = { "unexpected" }) { models, snapshot, scheduler ->
            models.remove(models.installed().last())
            val session = (scheduler.openSession() as SessionOpening.Opened).session
            val result = AtomicReference<Outcome>()
            val delivered = CountDownLatch(1)
            assertTrue(scheduler.submit(session, "Hola", "es", "de", snapshot) {
                result.set(it)
                delivered.countDown()
            } is Admission.Accepted)
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
            assertEquals(Outcome.Failure(TranslationError.MODEL_NOT_INSTALLED), result.get())
            assertEquals(0, opened.get())
        }
    }

    @Test fun cancellationOfFirstLegPreventsSecondLegAndSuppressesIntermediateText() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val drain = CountDownLatch(1)
        val opened = AtomicInteger()
        withModels(onOpen = { opened.incrementAndGet() }, onCancel = { cancelled.countDown() }, translate = {
            entered.countDown()
            assertTrue(drain.await(5, TimeUnit.SECONDS))
            "Hello"
        }) { _, snapshot, scheduler ->
            val session = (scheduler.openSession(waitForActiveCancellationDrain = true) as SessionOpening.Opened).session
            val result = AtomicReference<Outcome>()
            val delivered = CountDownLatch(1)
            val admitted = scheduler.submit(session, "Hola", "es", "de", snapshot) {
                result.set(it)
                delivered.countDown()
            } as Admission.Accepted
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                scheduler.cancel(session, admitted.request)
                assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            } finally {
                drain.countDown()
            }
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
            assertEquals(Outcome.Failure(TranslationError.CANCELLED), result.get())
            assertEquals(1, opened.get())
        }
    }

    @Test fun fullCatalogOffersEveryReadyDirectAndViaEnglishChoice() {
        val installed = ModelPolicy.parseBundled(File("app/src/hardened/assets/model-policy.json").readText())
            .approvedPacks()
        val choices = installed.map(ModelPack::source).distinct().flatMap { directionsFrom(it, installed) }
        assertEquals(121, choices.count { it.second == null })
        assertEquals(3600, choices.count { it.second != null })
        assertEquals(choices.size, choices.map { it.source to it.target }.toSet().size)
        assertTrue(choices.all { it.source != it.target && it.isInstalled(installed) })
    }

    @Test fun pickerDropsPivotWhenEitherDirectionIsRemoved() {
        val catalog = ModelPolicy.parseBundled(File("app/src/hardened/assets/model-policy.json").readText())
        val first = catalog.resolve("mozilla-base-memory-es-en")
        val second = catalog.resolve("catalog-en-de")
        val pivot = TranslationDirection(first, second)
        assertTrue(pivot in directionsFrom("es", listOf(first, second)))
        assertEquals(listOf(TranslationDirection(first)), directionsFrom("es", listOf(first)))
        assertTrue(directionsFrom("es", listOf(second)).isEmpty())
    }

    private fun withModels(
        onOpen: () -> Unit = {},
        onCancel: () -> Unit = {},
        translate: (String) -> String,
        test: (InstalledModelPacks, ApprovedSnapshot, BoundedTranslationScheduler) -> Unit,
    ) {
        val root = kotlin.io.path.createTempDirectory("gateway-pivot").toFile()
        val fixture = ModelQuarantineTest()
        val bytes = "fixture".toByteArray()
        val wire = fixture.gzip(bytes)
        val policy = fixture.policy(wire, bytes, twoPacks = true)
        val packs = policy.approvedPacks()
        val models = InstalledModelPacks(root, policy)
        val scheduler = BoundedTranslationScheduler(GatewayEngine(models::leaseAll) { lease ->
            VerifiedEngine.load(lease) {
                onOpen()
                object : VerifiedNativeEngine {
                    override fun cancellation() = object : NativeCancellation {
                        override fun cancel() = onCancel()
                        override fun close() = Unit
                    }
                    override fun translate(text: String, cancellation: NativeCancellation) = translate(text)
                    override fun destroy() = Unit
                }
            }
        })
        try {
            for (pack in packs) {
                ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
                    .acquire(policy, pack.id, ModelSource { _, _ -> ByteArrayInputStream(wire) }).use {
                        models.activate(it, pack.engine, { commit -> commit() }, { false })
                    }
            }
            val snapshot = ApprovedSnapshot(packs.map { checkNotNull(models.selection(it)) }, "es", "de")
            test(models, snapshot, scheduler)
        } finally {
            scheduler.close()
            scheduler.awaitWorker()
            root.deleteRecursively()
        }
    }
}
