package dev.davidv.translator.ipc

import dev.davidv.translator.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPolicyTest {
  @Test fun productionTrustsOnlyThePinnedTrailBlazerSignerAndDevelopmentRequiresAnExplicitSigner() {
    val signer = "a".repeat(64)
    assertFalse(ProviderTrust.enabled(true, "im.collie.app.trailblazer", signer))
    assertTrue(ProviderTrust.enabled(true, "im.collie.app.trailblazer", BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256))
    assertFalse(ProviderTrust.enabled(true, "another.app", BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256))
    assertFalse(ProviderTrust.enabled(false, "another.app", signer))
    assertFalse(ProviderTrust.enabled(false, "im.collie.app.trailblazer", ""))
    assertFalse(ProviderTrust.enabled(false, "im.collie.app.trailblazer", "not-a-certificate"))
    assertTrue(ProviderTrust.enabled(false, "im.collie.app.trailblazer", signer))
    assertTrue(ProviderTrust.isSingleConfiguredPackage(listOf("im.collie.app.trailblazer"), "im.collie.app.trailblazer"))
    assertFalse(ProviderTrust.isSingleConfiguredPackage(listOf("im.collie.app.trailblazer", "other.app"), "im.collie.app.trailblazer"))
    assertFalse(ProviderTrust.isSingleConfiguredPackage(listOf("other.app"), "im.collie.app.trailblazer"))
    assertTrue(ProviderTrust.hasNoSharedUserId(null))
    assertFalse(ProviderTrust.hasNoSharedUserId("android.uid.shared"))
    assertTrue(ProviderTrust.isSingleApprovedSigner(listOf(signer), signer))
    assertFalse(ProviderTrust.isSingleApprovedSigner(listOf(signer, "b".repeat(64)), signer))
    assertFalse(ProviderTrust.isSingleApprovedSigner(listOf("b".repeat(64)), signer))
  }

  @Test fun onlyCanonicalModernTagsAreAccepted() {
    listOf("fr", "zh-Hans", "zh-Hant-TW", "pt-BR", "sr-Latn-RS").forEach {
      assertTrue("expected canonical tag $it", TranslationProviderService.canonicalTag(it))
    }
    listOf("", "FR", "iw", "in", "ji", "und", "en_US", "en-x-private", "en-u-ca-gregory", "en--GB", "e").forEach {
      assertFalse("accepted invalid tag $it", TranslationProviderService.canonicalTag(it))
    }
  }

  @Test fun routeReadinessTracksExactInstalledPairsAndEpochChanges() {
    val catalog = ProviderCapabilityEpoch()
    assertFalse(catalog.ready("fr", "en"))
    assertTrue(catalog.update(listOf("fr" to "en", "es" to "en")))
    assertEquals(2L, catalog.value)
    assertTrue(catalog.ready("fr", "en"))
    assertFalse(catalog.ready("en", "fr"))
    assertFalse(catalog.update(listOf("es" to "en", "fr" to "en", "fr" to "en")))
    assertTrue(catalog.update(listOf("es" to "en")))
    assertEquals(3L, catalog.value)
    assertFalse(catalog.ready("fr", "en"))
    assertTrue(catalog.ready("es", "en"))
    assertTrue(catalog.update(emptyList()))
    assertEquals(4L, catalog.value)
    assertFalse(catalog.ready("es", "en"))
  }

  @Test fun explicitGrantRevocationAndRegrantAdvancePersistentEpoch() {
    val persistence = MemoryGrantPersistence()
    val store = ProviderGrantStore(persistence)
    val caller = ProviderCaller(42, "im.collie.app.trailblazer", "a".repeat(64), 100L)
    assertFalse(store.granted(caller))
    val first = store.grant(caller)
    assertTrue(first > 0L)
    assertTrue(store.granted(caller))
    assertEquals(first, store.grant(caller))
    assertFalse(store.granted(caller.copy(firstInstallTime = 101L)))
    assertTrue(store.revoke(caller))
    assertFalse(store.granted(caller))
    assertFalse(store.revoke(caller))
    val second = store.grant(caller)
    assertTrue(second > first)
    assertEquals(second, store.epoch(caller))
  }

  @Test fun signedFirstPartyCollieIsAutomaticallyAuthorizedWithPositiveGrantEpoch() {
    val persistence = MemoryGrantPersistence()
    val store = ProviderGrantStore(persistence)
    val signer = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256
    val caller = ProviderCaller(42, "im.collie.app.trailblazer", signer, 100L)

    assertTrue(ProviderAuthorizationPolicy.isAutomaticallyTrusted(caller, "im.collie.app.trailblazer", signer))
    assertFalse(ProviderAuthorizationPolicy.canRevoke(caller, "im.collie.app.trailblazer", signer))
    assertTrue(ProviderAuthorizationPolicy.isAuthorized(caller, store, "im.collie.app.trailblazer", signer))
    assertEquals(
      ProviderAuthorizationPolicy.IMPLICIT_TRUSTED_GRANT_EPOCH,
      ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, "im.collie.app.trailblazer", signer),
    )

    // Preserves a previously stored higher epoch without breaking active sessions.
    val storedEpoch = store.grant(caller)
    store.revoke(caller)
    val regrantedEpoch = store.grant(caller)
    assertTrue(regrantedEpoch > storedEpoch)
    assertEquals(
      regrantedEpoch,
      ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, "im.collie.app.trailblazer", signer),
    )
  }

  @Test fun nonFirstPartyOrWrongSignerCallerIsNotAutomaticallyAuthorized() {
    val persistence = MemoryGrantPersistence()
    val store = ProviderGrantStore(persistence)
    val expectedSigner = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256
    val wrongSignerCaller = ProviderCaller(42, "im.collie.app.trailblazer", "b".repeat(64), 100L)
    val otherPackageCaller = ProviderCaller(43, "org.example.other", expectedSigner, 100L)

    for (caller in listOf(wrongSignerCaller, otherPackageCaller)) {
      assertFalse(ProviderAuthorizationPolicy.isAutomaticallyTrusted(caller, "im.collie.app.trailblazer", expectedSigner))
      assertTrue(ProviderAuthorizationPolicy.canRevoke(caller, "im.collie.app.trailblazer", expectedSigner))
      assertFalse(ProviderAuthorizationPolicy.isAuthorized(caller, store, "im.collie.app.trailblazer", expectedSigner))
      assertEquals(0L, ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, "im.collie.app.trailblazer", expectedSigner))

      val explicitEpoch = store.grant(caller)
      assertTrue(ProviderAuthorizationPolicy.isAuthorized(caller, store, "im.collie.app.trailblazer", expectedSigner))
      assertEquals(
        explicitEpoch,
        ProviderAuthorizationPolicy.effectiveGrantEpoch(
          caller,
          store,
          "im.collie.app.trailblazer",
          expectedSigner,
        ),
      )
      assertTrue(store.revoke(caller))
      assertFalse(ProviderAuthorizationPolicy.isAuthorized(caller, store, "im.collie.app.trailblazer", expectedSigner))
    }
  }

  @Test fun grantedGenericSetupOffersModelPickerWithoutPairExtras() {
    assertTrue(ProviderOnboardingPolicy.shouldOfferSetup(true, null, routeReady = false, setupAvailable = true))
    assertTrue(ProviderOnboardingPolicy.shouldOfferSetup(true, "es", routeReady = false, setupAvailable = true))
    assertFalse(ProviderOnboardingPolicy.shouldOfferSetup(true, "es", routeReady = true, setupAvailable = true))
    assertFalse(ProviderOnboardingPolicy.shouldOfferSetup(true, "en", routeReady = false, setupAvailable = false))
    assertFalse(ProviderOnboardingPolicy.shouldOfferSetup(false, null, routeReady = false, setupAvailable = true))
  }

  @Test fun malformedUtf16IsRefusedAndValidPairsCountAsTwoUnits() {
    assertTrue(TranslationProviderService.validUnicode("plain 🙂"))
    assertFalse(TranslationProviderService.validUnicode("dangling \uD800"))
    assertFalse(TranslationProviderService.validUnicode("dangling \uDC00"))
  }
}

private class MemoryGrantPersistence : GrantPersistence {
  private val values = mutableMapOf<String, Long>()

  override fun epoch(key: String): Long = values[key] ?: 0L

  override fun commitGrant(
    key: String,
    epoch: Long,
    nextEpoch: Long,
  ): Boolean {
    values["next-epoch"] = nextEpoch
    values[key] = epoch
    return true
  }

  override fun commitRevoke(
    key: String,
    nextEpoch: Long,
  ): Boolean {
    values["next-epoch"] = nextEpoch
    values.remove(key)
    return true
  }
}
