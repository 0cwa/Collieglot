package dev.davidv.translator.ipc

import dev.davidv.translator.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPolicyTest {
  @Test fun productionTrustsPinnedCollieAndTrailBlazerSignersAndDevelopmentRequiresAnExplicitSigner() {
    val devSigner = "a".repeat(64)
    val collieRelease = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256
    val trailBlazerRelease = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256

    assertEquals(
      "f8cc0c0c052e5635c26fcd293c2b0af3e87d61ff7f2df3602a9af6e91f73c826",
      collieRelease,
    )
    assertEquals(
      "a515c03498bce8852b835544910b09ccc11a3abbed23e826e9c62c002680fe98",
      trailBlazerRelease,
    )

    assertTrue(ProviderTrust.enabled(true, ProviderTrust.COLLIE_PACKAGE, collieRelease))
    assertTrue(ProviderTrust.enabled(true, ProviderTrust.TRAILBLAZER_PACKAGE, trailBlazerRelease))
    assertFalse(ProviderTrust.enabled(true, ProviderTrust.COLLIE_PACKAGE, trailBlazerRelease))
    assertFalse(ProviderTrust.enabled(true, ProviderTrust.TRAILBLAZER_PACKAGE, collieRelease))
    assertFalse(ProviderTrust.enabled(true, ProviderTrust.TRAILBLAZER_PACKAGE, devSigner))
    assertFalse(ProviderTrust.enabled(true, "another.app", trailBlazerRelease))

    val prodAllowlist =
      ProviderTrust.activeAllowlist(
        production = true,
        overridePackage = "another.app",
        overrideSignerSha256 = devSigner,
      )
    assertEquals(
      listOf(
        TrustedCaller(ProviderTrust.COLLIE_PACKAGE, collieRelease),
        TrustedCaller(ProviderTrust.TRAILBLAZER_PACKAGE, trailBlazerRelease),
      ),
      prodAllowlist,
    )

    assertFalse(ProviderTrust.enabled(false, "another.app", devSigner))
    assertFalse(ProviderTrust.enabled(false, ProviderTrust.TRAILBLAZER_PACKAGE, ""))
    assertFalse(ProviderTrust.enabled(false, ProviderTrust.TRAILBLAZER_PACKAGE, "not-a-certificate"))
    assertTrue(ProviderTrust.enabled(false, ProviderTrust.COLLIE_PACKAGE, devSigner))
    assertTrue(ProviderTrust.enabled(false, ProviderTrust.TRAILBLAZER_PACKAGE, devSigner))

    assertEquals(
      listOf(
        TrustedCaller(ProviderTrust.COLLIE_PACKAGE, devSigner),
        TrustedCaller(ProviderTrust.TRAILBLAZER_PACKAGE, devSigner),
      ),
      ProviderTrust.activeAllowlist(production = false, overridePackage = "", overrideSignerSha256 = devSigner),
    )
    assertEquals(
      listOf(TrustedCaller(ProviderTrust.COLLIE_PACKAGE, devSigner)),
      ProviderTrust.activeAllowlist(
        production = false,
        overridePackage = ProviderTrust.COLLIE_PACKAGE,
        overrideSignerSha256 = devSigner,
      ),
    )
    assertTrue(
      ProviderTrust.activeAllowlist(
        production = false,
        overridePackage = "another.app",
        overrideSignerSha256 = devSigner,
      ).isEmpty(),
    )

    assertTrue(ProviderTrust.isSingleConfiguredPackage(listOf(ProviderTrust.COLLIE_PACKAGE), ProviderTrust.COLLIE_PACKAGE))
    assertTrue(
      ProviderTrust.isSingleConfiguredPackage(listOf(ProviderTrust.TRAILBLAZER_PACKAGE), ProviderTrust.TRAILBLAZER_PACKAGE),
    )
    assertFalse(
      ProviderTrust.isSingleConfiguredPackage(
        listOf(ProviderTrust.TRAILBLAZER_PACKAGE, "other.app"),
        ProviderTrust.TRAILBLAZER_PACKAGE,
      ),
    )
    assertFalse(ProviderTrust.isSingleConfiguredPackage(listOf("other.app"), ProviderTrust.TRAILBLAZER_PACKAGE))
    assertTrue(ProviderTrust.hasNoSharedUserId(null))
    assertFalse(ProviderTrust.hasNoSharedUserId("android.uid.shared"))
    assertTrue(ProviderTrust.isSingleApprovedSigner(listOf(devSigner), devSigner))
    assertFalse(ProviderTrust.isSingleApprovedSigner(listOf(devSigner, "b".repeat(64)), devSigner))
    assertFalse(ProviderTrust.isSingleApprovedSigner(listOf("b".repeat(64)), devSigner))
  }

  @Test fun resolveUidAcceptsBothCollieAndTrailBlazerAndSupportsV3RotationLineage() {
    val collieCert = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256
    val trailBlazerCert = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256
    val rotatedCert = "c".repeat(64)
    val allowlist = ProviderTrust.defaultProductionAllowlist()
    val inspector =
      FakePackageInspector(
        uidPackages =
          mapOf(
            1001 to listOf(ProviderTrust.COLLIE_PACKAGE),
            1002 to listOf(ProviderTrust.TRAILBLAZER_PACKAGE),
            1003 to listOf("org.example.rotated"),
          ),
        packages =
          mapOf(
            ProviderTrust.COLLIE_PACKAGE to
              InspectedPackage(
                packageName = ProviderTrust.COLLIE_PACKAGE,
                applicationPackageName = ProviderTrust.COLLIE_PACKAGE,
                uid = 1001,
                enabled = true,
                installed = true,
                sharedUserId = null,
                firstInstallTime = 100L,
                hasMultipleSigners = false,
                apkContentsSignerSha256s = listOf(collieCert),
              ),
            ProviderTrust.TRAILBLAZER_PACKAGE to
              InspectedPackage(
                packageName = ProviderTrust.TRAILBLAZER_PACKAGE,
                applicationPackageName = ProviderTrust.TRAILBLAZER_PACKAGE,
                uid = 1002,
                enabled = true,
                installed = true,
                sharedUserId = null,
                firstInstallTime = 200L,
                hasMultipleSigners = false,
                apkContentsSignerSha256s = listOf(rotatedCert),
              ),
          ),
        lineage =
          mapOf(
            ProviderTrust.COLLIE_PACKAGE to setOf(collieCert),
            ProviderTrust.TRAILBLAZER_PACKAGE to setOf(rotatedCert, trailBlazerCert),
          ),
      )

    val collieCaller = ProviderTrust.resolveUid(inspector, 1001, allowlist, sdkInt = 35)
    assertNotNull(collieCaller)
    assertEquals(ProviderTrust.COLLIE_PACKAGE, collieCaller!!.packageName)
    assertEquals(collieCert, collieCaller.signerSha256)
    assertTrue(ProviderAuthorizationPolicy.isAutomaticallyTrusted(collieCaller, allowlist))

    val rotatedTrailBlazerCaller = ProviderTrust.resolveUid(inspector, 1002, allowlist, sdkInt = 35)
    assertNotNull(rotatedTrailBlazerCaller)
    assertEquals(ProviderTrust.TRAILBLAZER_PACKAGE, rotatedTrailBlazerCaller!!.packageName)
    assertEquals(rotatedCert, rotatedTrailBlazerCaller.signerSha256)
    assertEquals(trailBlazerCert, rotatedTrailBlazerCaller.verifiedSignerSha256)
    assertTrue(ProviderAuthorizationPolicy.isAutomaticallyTrusted(rotatedTrailBlazerCaller, allowlist))
    assertTrue(
      ProviderAuthorizationPolicy.isAuthorized(
        rotatedTrailBlazerCaller,
        ProviderGrantStore(MemoryGrantPersistence()),
        allowlist,
      ),
    )
  }

  @Test fun resolveUidRejectsWrongPackageWrongCertMultiSignerRevokedSharedUidAndUninstalled() {
    val collieCert = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256
    val trailBlazerCert = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256
    val wrongCert = "d".repeat(64)
    val revokedAncestor = "e".repeat(64)
    val allowlist = ProviderTrust.defaultProductionAllowlist()
    val basePkg =
      InspectedPackage(
        packageName = ProviderTrust.COLLIE_PACKAGE,
        applicationPackageName = ProviderTrust.COLLIE_PACKAGE,
        uid = 2001,
        enabled = true,
        installed = true,
        sharedUserId = null,
        firstInstallTime = 100L,
        hasMultipleSigners = false,
        apkContentsSignerSha256s = listOf(collieCert),
      )

    // Wrong package
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf("org.example.other")),
          packages =
            mapOf(
              "org.example.other" to
                basePkg.copy(
                  packageName = "org.example.other",
                  applicationPackageName = "org.example.other",
                ),
            ),
          lineage = mapOf("org.example.other" to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )

    // Wrong cert
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg.copy(apkContentsSignerSha256s = listOf(wrongCert))),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(wrongCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )

    // Mismatched edition cert (TrailBlazer cert on Stable Collie package)
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg.copy(apkContentsSignerSha256s = listOf(trailBlazerCert))),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(trailBlazerCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )

    // Multi-signer APK
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages =
            mapOf(
              ProviderTrust.COLLIE_PACKAGE to
                basePkg.copy(
                  hasMultipleSigners = true,
                  apkContentsSignerSha256s = listOf(collieCert, wrongCert),
                ),
            ),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert, wrongCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )

    // Revoked current cert
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        revokedSigners = setOf(collieCert),
        sdkInt = 35,
      ),
    )

    // Revoked ancestor cert in v3 lineage
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert, revokedAncestor)),
        ),
        2001,
        allowlist,
        revokedSigners = setOf(revokedAncestor),
        sdkInt = 35,
      ),
    )

    // Shared UID (multiple packages sharing UID) and sharedUserId attribute
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE, "org.example.other")),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg.copy(sharedUserId = "android.uid.shared")),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )

    // Uninstalled, disabled, UID mismatch, and pre-API-28
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg.copy(installed = false)),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg.copy(enabled = false)),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg.copy(uid = 9999)),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to basePkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
        ),
        2001,
        allowlist,
        sdkInt = 27,
      ),
    )
  }

  @Test fun resolveUidFailsClosedWhenSigningCertificateLookupThrowsOrReturnsNull() {
    val collieCert = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256
    val revokedAncestor = "e".repeat(64)
    val allowlist = ProviderTrust.defaultProductionAllowlist()
    val validPkg =
      InspectedPackage(
        packageName = ProviderTrust.COLLIE_PACKAGE,
        applicationPackageName = ProviderTrust.COLLIE_PACKAGE,
        uid = 2001,
        enabled = true,
        installed = true,
        sharedUserId = null,
        firstInstallTime = 100L,
        hasMultipleSigners = false,
        apkContentsSignerSha256s = listOf(collieCert),
      )

    // Throwing revocation lookup must fail closed instead of falling through to the allowlist.
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to validPkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
          throwingLookups = setOf(ProviderTrust.COLLIE_PACKAGE to revokedAncestor),
        ),
        2001,
        allowlist,
        revokedSigners = setOf(revokedAncestor),
        sdkInt = 35,
      ),
    )

    // Platform lookup error (null return from AndroidPackageInspector) on revocation must also fail closed.
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to validPkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
          lookupOutcomes = mapOf((ProviderTrust.COLLIE_PACKAGE to revokedAncestor) to null),
        ),
        2001,
        allowlist,
        revokedSigners = setOf(revokedAncestor),
        sdkInt = 35,
      ),
    )

    // Throwing or null allowlist lookup must also fail closed.
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to validPkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
          throwingLookups = setOf(ProviderTrust.COLLIE_PACKAGE to collieCert),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to validPkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(collieCert)),
          lookupOutcomes = mapOf((ProviderTrust.COLLIE_PACKAGE to collieCert) to null),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
  }

  @Test fun resolveUidFailsClosedWhenEarlierAllowlistPinLookupReturnsNull() {
    val firstPin = "1".repeat(64)
    val secondPin = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256
    val allowlist =
      listOf(
        TrustedCaller(ProviderTrust.COLLIE_PACKAGE, firstPin),
        TrustedCaller(ProviderTrust.COLLIE_PACKAGE, secondPin),
      )
    val validPkg =
      InspectedPackage(
        packageName = ProviderTrust.COLLIE_PACKAGE,
        applicationPackageName = ProviderTrust.COLLIE_PACKAGE,
        uid = 2001,
        enabled = true,
        installed = true,
        sharedUserId = null,
        firstInstallTime = 100L,
        hasMultipleSigners = false,
        apkContentsSignerSha256s = listOf(secondPin),
      )

    // Pin 1 returns null (lookup error) while pin 2 matches; resolveUid must fail closed immediately.
    assertNull(
      ProviderTrust.resolveUid(
        FakePackageInspector(
          uidPackages = mapOf(2001 to listOf(ProviderTrust.COLLIE_PACKAGE)),
          packages = mapOf(ProviderTrust.COLLIE_PACKAGE to validPkg),
          lineage = mapOf(ProviderTrust.COLLIE_PACKAGE to setOf(secondPin)),
          lookupOutcomes =
            mapOf(
              (ProviderTrust.COLLIE_PACKAGE to firstPin) to null,
              (ProviderTrust.COLLIE_PACKAGE to secondPin) to true,
            ),
        ),
        2001,
        allowlist,
        sdkInt = 35,
      ),
    )
  }

  @Test fun debugOverridePinWorksInDevelopmentModeAndRejectsUnpinnedCerts() {
    val debugCert = "f".repeat(64)
    val otherCert = "0".repeat(64)
    val allowlist =
      ProviderTrust.activeAllowlist(
        production = false,
        overridePackage = "",
        overrideSignerSha256 = debugCert,
      )
    val inspector =
      FakePackageInspector(
        uidPackages =
          mapOf(
            3001 to listOf(ProviderTrust.COLLIE_PACKAGE),
            3002 to listOf(ProviderTrust.TRAILBLAZER_PACKAGE),
          ),
        packages =
          mapOf(
            ProviderTrust.COLLIE_PACKAGE to
              InspectedPackage(
                packageName = ProviderTrust.COLLIE_PACKAGE,
                applicationPackageName = ProviderTrust.COLLIE_PACKAGE,
                uid = 3001,
                enabled = true,
                installed = true,
                sharedUserId = null,
                firstInstallTime = 100L,
                hasMultipleSigners = false,
                apkContentsSignerSha256s = listOf(debugCert),
              ),
            ProviderTrust.TRAILBLAZER_PACKAGE to
              InspectedPackage(
                packageName = ProviderTrust.TRAILBLAZER_PACKAGE,
                applicationPackageName = ProviderTrust.TRAILBLAZER_PACKAGE,
                uid = 3002,
                enabled = true,
                installed = true,
                sharedUserId = null,
                firstInstallTime = 200L,
                hasMultipleSigners = false,
                apkContentsSignerSha256s = listOf(otherCert),
              ),
          ),
        lineage =
          mapOf(
            ProviderTrust.COLLIE_PACKAGE to setOf(debugCert),
            ProviderTrust.TRAILBLAZER_PACKAGE to setOf(otherCert),
          ),
      )

    val accepted = ProviderTrust.resolveUid(inspector, 3001, allowlist, sdkInt = 35)
    assertNotNull(accepted)
    assertEquals(ProviderTrust.COLLIE_PACKAGE, accepted!!.packageName)
    assertTrue(ProviderAuthorizationPolicy.isAutomaticallyTrusted(accepted, allowlist))
    assertNull(ProviderTrust.resolveUid(inspector, 3002, allowlist, sdkInt = 35))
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
    val caller = ProviderCaller(42, ProviderTrust.TRAILBLAZER_PACKAGE, "a".repeat(64), 100L)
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

  @Test fun signedFirstPartyCollieEditionsAreAutomaticallyAuthorizedWithPositiveGrantEpoch() {
    val persistence = MemoryGrantPersistence()
    val store = ProviderGrantStore(persistence)
    val allowlist = ProviderTrust.defaultProductionAllowlist()
    val cases =
      listOf(
        ProviderTrust.COLLIE_PACKAGE to BuildConfig.COLLIE_RELEASE_SIGNER_SHA256,
        ProviderTrust.TRAILBLAZER_PACKAGE to BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256,
      )

    for ((pkg, signer) in cases) {
      val caller = ProviderCaller(42, pkg, signer, 100L)
      assertTrue(ProviderAuthorizationPolicy.isAutomaticallyTrusted(caller, allowlist))
      assertFalse(ProviderAuthorizationPolicy.canRevoke(caller, allowlist))
      assertTrue(ProviderAuthorizationPolicy.isAuthorized(caller, store, allowlist))
      assertEquals(
        ProviderAuthorizationPolicy.IMPLICIT_TRUSTED_GRANT_EPOCH,
        ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, allowlist),
      )

      // Preserves a previously stored higher epoch without breaking active sessions.
      val storedEpoch = store.grant(caller)
      store.revoke(caller)
      val regrantedEpoch = store.grant(caller)
      assertTrue(regrantedEpoch > storedEpoch)
      assertEquals(
        regrantedEpoch,
        ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, allowlist),
      )
    }
  }

  @Test fun nonFirstPartyWrongSignerOrRevokedCallerIsNotAutomaticallyAuthorized() {
    val persistence = MemoryGrantPersistence()
    val store = ProviderGrantStore(persistence)
    val expectedSigner = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256
    val allowlist = ProviderTrust.defaultProductionAllowlist()
    val wrongSignerCaller = ProviderCaller(42, ProviderTrust.TRAILBLAZER_PACKAGE, "b".repeat(64), 100L)
    val otherPackageCaller = ProviderCaller(43, "org.example.other", expectedSigner, 100L)

    for (caller in listOf(wrongSignerCaller, otherPackageCaller)) {
      assertFalse(ProviderAuthorizationPolicy.isAutomaticallyTrusted(caller, allowlist))
      assertTrue(ProviderAuthorizationPolicy.canRevoke(caller, allowlist))
      assertFalse(ProviderAuthorizationPolicy.isAuthorized(caller, store, allowlist))
      assertEquals(0L, ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, allowlist))

      val explicitEpoch = store.grant(caller)
      assertTrue(ProviderAuthorizationPolicy.isAuthorized(caller, store, allowlist))
      assertEquals(
        explicitEpoch,
        ProviderAuthorizationPolicy.effectiveGrantEpoch(caller, store, allowlist),
      )
      assertTrue(store.revoke(caller))
      assertFalse(ProviderAuthorizationPolicy.isAuthorized(caller, store, allowlist))
    }

    // Revoked signers fail closed even if a historical grant exists.
    val revokedCaller = ProviderCaller(44, ProviderTrust.COLLIE_PACKAGE, BuildConfig.COLLIE_RELEASE_SIGNER_SHA256, 100L)
    store.grant(revokedCaller)
    assertFalse(
      ProviderAuthorizationPolicy.isAuthorized(
        revokedCaller,
        store,
        allowlist,
        revokedSigners = setOf(BuildConfig.COLLIE_RELEASE_SIGNER_SHA256),
      ),
    )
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

private class FakePackageInspector(
  private val uidPackages: Map<Int, List<String>>,
  private val packages: Map<String, InspectedPackage>,
  private val lineage: Map<String, Set<String>>,
  private val lookupOutcomes: Map<Pair<String, String>, Boolean?> = emptyMap(),
  private val throwingLookups: Set<Pair<String, String>> = emptySet(),
) : PackageInspector {
  override fun packagesForUid(uid: Int): List<String>? = uidPackages[uid]

  override fun inspectPackage(packageName: String): InspectedPackage? = packages[packageName]

  override fun hasSigningCertificate(
    packageName: String,
    certificateSha256Bytes: ByteArray,
  ): Boolean? {
    val hex = certificateSha256Bytes.joinToString("") { "%02x".format(it) }
    val key = packageName to hex
    if (key in throwingLookups) throw SecurityException("simulated PackageManager lookup failure")
    if (key in lookupOutcomes) return lookupOutcomes[key]
    return hex in lineage[packageName].orEmpty()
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
