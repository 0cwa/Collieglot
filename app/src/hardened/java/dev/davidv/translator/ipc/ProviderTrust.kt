// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ipc

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import dev.davidv.translator.BuildConfig
import java.security.MessageDigest

/** Identity includes install generation so uninstall/reinstall cannot inherit a stored grant. */
internal data class ProviderCaller(
  val uid: Int,
  val packageName: String,
  val signerSha256: String,
  val firstInstallTime: Long,
  val verifiedSignerSha256: String = signerSha256,
) {
  val grantKey: String get() = "$packageName|$signerSha256|$firstInstallTime"
}

internal data class TrustedCaller(val packageName: String, val signerSha256: String)

internal data class InspectedPackage(
  val packageName: String,
  val applicationPackageName: String?,
  val uid: Int,
  val enabled: Boolean,
  val installed: Boolean,
  val sharedUserId: String?,
  val firstInstallTime: Long,
  val hasMultipleSigners: Boolean,
  val apkContentsSignerSha256s: List<String>,
)

internal interface PackageInspector {
  fun packagesForUid(uid: Int): List<String>?

  fun inspectPackage(packageName: String): InspectedPackage?

  /** Returns null when the platform check is unavailable or fails, so callers fail closed. */
  fun hasSigningCertificate(
    packageName: String,
    certificateSha256Bytes: ByteArray,
  ): Boolean?
}

private class AndroidPackageInspector(private val pm: PackageManager) : PackageInspector {
  override fun packagesForUid(uid: Int): List<String>? =
    try {
      pm.getPackagesForUid(uid)?.toList()
    } catch (_: RuntimeException) {
      null
    }

  override fun inspectPackage(packageName: String): InspectedPackage? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    val info =
      try {
        pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
      } catch (_: PackageManager.NameNotFoundException) {
        return null
      } catch (_: RuntimeException) {
        return null
      }
    val app = info.applicationInfo ?: return null
    val signing = info.signingInfo ?: return null
    val signers =
      signing.apkContentsSigners?.map { signature ->
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
          .joinToString("") { "%02x".format(it) }
      }.orEmpty()
    return InspectedPackage(
      packageName = info.packageName,
      applicationPackageName = app.packageName,
      uid = app.uid,
      enabled = app.enabled,
      installed = (app.flags and ApplicationInfo.FLAG_INSTALLED) != 0,
      sharedUserId = info.sharedUserId,
      firstInstallTime = info.firstInstallTime,
      hasMultipleSigners = signing.hasMultipleSigners(),
      apkContentsSignerSha256s = signers,
    )
  }

  override fun hasSigningCertificate(
    packageName: String,
    certificateSha256Bytes: ByteArray,
  ): Boolean? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    return try {
      pm.hasSigningCertificate(packageName, certificateSha256Bytes, PackageManager.CERT_INPUT_SHA256)
    } catch (_: RuntimeException) {
      null
    }
  }
}

internal object ProviderTrust {
  const val COLLIE_PACKAGE = "im.collie.app"
  const val TRAILBLAZER_PACKAGE = "im.collie.app.trailblazer"
  val SUPPORTED_PACKAGES: Set<String> = setOf(COLLIE_PACKAGE, TRAILBLAZER_PACKAGE)
  val REVOKED_SIGNERS: Set<String> = emptySet()

  private val digestPattern = Regex("[A-Fa-f0-9]{64}")

  fun defaultProductionAllowlist(
    collieReleaseSignerSha256: String = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256,
    trailBlazerReleaseSignerSha256: String = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256,
  ): List<TrustedCaller> =
    listOf(
      TrustedCaller(COLLIE_PACKAGE, collieReleaseSignerSha256),
      TrustedCaller(TRAILBLAZER_PACKAGE, trailBlazerReleaseSignerSha256),
    ).filter { digestPattern.matches(it.signerSha256) }

  fun activeAllowlist(
    production: Boolean = BuildConfig.COLLIEGLOT_PRODUCTION,
    overridePackage: String = BuildConfig.TRANSLATION_CLIENT_PACKAGE,
    overrideSignerSha256: String = BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256,
    collieReleaseSignerSha256: String = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256,
    trailBlazerReleaseSignerSha256: String = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256,
  ): List<TrustedCaller> {
    if (production) {
      return defaultProductionAllowlist(collieReleaseSignerSha256, trailBlazerReleaseSignerSha256)
    }
    if (!digestPattern.matches(overrideSignerSha256)) return emptyList()
    if (overridePackage.isEmpty()) {
      return listOf(
        TrustedCaller(COLLIE_PACKAGE, overrideSignerSha256),
        TrustedCaller(TRAILBLAZER_PACKAGE, overrideSignerSha256),
      )
    }
    return if (overridePackage in SUPPORTED_PACKAGES) {
      listOf(TrustedCaller(overridePackage, overrideSignerSha256))
    } else {
      emptyList()
    }
  }

  fun configured(): Boolean = activeAllowlist().isNotEmpty()

  fun trustedPackages(): List<String> = activeAllowlist().map { it.packageName }.distinct()

  internal fun enabled(
    production: Boolean,
    packageName: String,
    signerSha256: String,
    collieReleaseSignerSha256: String = BuildConfig.COLLIE_RELEASE_SIGNER_SHA256,
    trailBlazerReleaseSignerSha256: String = BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256,
  ): Boolean {
    val allowlist =
      if (production) {
        defaultProductionAllowlist(collieReleaseSignerSha256, trailBlazerReleaseSignerSha256)
      } else {
        activeAllowlist(
          production = false,
          overridePackage = packageName,
          overrideSignerSha256 = signerSha256,
          collieReleaseSignerSha256 = collieReleaseSignerSha256,
          trailBlazerReleaseSignerSha256 = trailBlazerReleaseSignerSha256,
        )
      }
    return allowlist.any { it.packageName == packageName && isApprovedDigest(signerSha256, it.signerSha256) }
  }

  fun resolveUid(
    context: Context,
    uid: Int,
  ): ProviderCaller? = resolveUid(AndroidPackageInspector(context.packageManager), uid)

  internal fun resolveUid(
    inspector: PackageInspector,
    uid: Int,
    allowlist: List<TrustedCaller> = activeAllowlist(),
    revokedSigners: Set<String> = REVOKED_SIGNERS,
    sdkInt: Int = Build.VERSION.SDK_INT,
  ): ProviderCaller? {
    if (sdkInt < Build.VERSION_CODES.P || uid < 0 || allowlist.isEmpty()) return null
    val packages = inspector.packagesForUid(uid) ?: return null
    val pkg = packages.singleOrNull() ?: return null
    if (!isSingleConfiguredPackage(listOf(pkg), allowlist)) return null
    return resolvePackage(inspector, uid, pkg, allowlist, revokedSigners, sdkInt)
  }

  fun resolvePackage(
    context: Context,
    expectedUid: Int,
    packageName: String,
  ): ProviderCaller? = resolvePackage(AndroidPackageInspector(context.packageManager), expectedUid, packageName)

  internal fun resolvePackage(
    inspector: PackageInspector,
    expectedUid: Int,
    packageName: String,
    allowlist: List<TrustedCaller> = activeAllowlist(),
    revokedSigners: Set<String> = REVOKED_SIGNERS,
    sdkInt: Int = Build.VERSION.SDK_INT,
  ): ProviderCaller? {
    if (sdkInt < Build.VERSION_CODES.P || expectedUid < 0 || allowlist.isEmpty()) return null
    val matchingEntries = allowlist.filter { it.packageName == packageName && digestPattern.matches(it.signerSha256) }
    if (matchingEntries.isEmpty()) return null
    val pkg = inspector.inspectPackage(packageName) ?: return null
    if (!hasNoSharedUserId(pkg.sharedUserId) ||
      pkg.packageName != packageName ||
      pkg.applicationPackageName != packageName ||
      pkg.uid != expectedUid ||
      !pkg.enabled ||
      !pkg.installed ||
      pkg.firstInstallTime <= 0L
    ) {
      return null
    }
    // Multi-signer APKs and empty signer sets are deliberately rejected.
    if (pkg.hasMultipleSigners || pkg.apkContentsSignerSha256s.size != 1) return null
    val currentSigner = pkg.apkContentsSignerSha256s.single().lowercase()
    if (!digestPattern.matches(currentSigner)) return null

    val normalizedRevoked = normalizeDigests(revokedSigners)
    if (currentSigner in normalizedRevoked) return null
    for (revoked in normalizedRevoked) {
      val revokedBytes = hexToBytes(revoked) ?: return null
      val isRevoked =
        try {
          inspector.hasSigningCertificate(packageName, revokedBytes)
        } catch (_: RuntimeException) {
          return null
        }
      if (isRevoked != false) return null
    }

    for (entry in matchingEntries) {
      val certBytes = hexToBytes(entry.signerSha256) ?: continue
      val hasAllowedCert =
        try {
          inspector.hasSigningCertificate(packageName, certBytes)
        } catch (_: RuntimeException) {
          return null
        }
      if (hasAllowedCert == null) return null
      if (hasAllowedCert) {
        return ProviderCaller(
          uid = expectedUid,
          packageName = packageName,
          signerSha256 = currentSigner,
          firstInstallTime = pkg.firstInstallTime,
          verifiedSignerSha256 = entry.signerSha256.lowercase(),
        )
      }
    }
    return null
  }

  internal fun isSingleConfiguredPackage(
    packages: List<String>,
    allowlist: List<TrustedCaller>,
  ): Boolean = packages.size == 1 && allowlist.any { it.packageName == packages.single() && it.packageName in SUPPORTED_PACKAGES }

  internal fun isSingleConfiguredPackage(
    packages: List<String>,
    expected: String,
  ): Boolean = packages.size == 1 && packages.single() == expected && expected in SUPPORTED_PACKAGES

  internal fun hasNoSharedUserId(sharedUserId: String?): Boolean = sharedUserId == null

  internal fun isSingleApprovedSigner(
    signers: List<String>,
    expected: String,
  ): Boolean = signers.size == 1 && isApprovedDigest(signers.single(), expected)

  internal fun isApprovedDigest(
    actual: String,
    expected: String,
  ): Boolean = digestPattern.matches(actual) && digestPattern.matches(expected) && actual.equals(expected, ignoreCase = true)

  internal fun isRevokedDigest(
    digest: String,
    revokedSigners: Set<String>,
  ): Boolean = digest.lowercase() in normalizeDigests(revokedSigners)

  private fun normalizeDigests(digests: Set<String>): Set<String> =
    digests.mapNotNull { hex -> hex.lowercase().takeIf(digestPattern::matches) }.toSet()

  internal fun hexToBytes(hex: String): ByteArray? {
    if (!digestPattern.matches(hex)) return null
    val out = ByteArray(32)
    for (i in out.indices) {
      val hi = Character.digit(hex[i * 2], 16)
      val lo = Character.digit(hex[i * 2 + 1], 16)
      if (hi < 0 || lo < 0) return null
      out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
  }
}

/**
 * Signed first-party Collie callers are authorized automatically without a separate user grant
 * prompt, while still reporting a positive grant epoch expected by released clients. Explicit
 * grants remain intact in [ProviderGrantStore] for non-first-party callers.
 */
internal object ProviderAuthorizationPolicy {
  const val IMPLICIT_TRUSTED_GRANT_EPOCH = 1L

  fun isAutomaticallyTrusted(
    caller: ProviderCaller,
    trustedCallers: List<TrustedCaller> = ProviderTrust.activeAllowlist(),
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Boolean =
    !ProviderTrust.isRevokedDigest(caller.signerSha256, revokedSigners) &&
      !ProviderTrust.isRevokedDigest(caller.verifiedSignerSha256, revokedSigners) &&
      caller.packageName in ProviderTrust.SUPPORTED_PACKAGES &&
      trustedCallers.any {
        it.packageName == caller.packageName &&
          ProviderTrust.isApprovedDigest(caller.verifiedSignerSha256, it.signerSha256)
      }

  fun isAutomaticallyTrusted(
    caller: ProviderCaller,
    trustedPackage: String,
    trustedSignerSha256: String,
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Boolean =
    isAutomaticallyTrusted(
      caller = caller,
      trustedCallers = listOf(TrustedCaller(trustedPackage, trustedSignerSha256)),
      revokedSigners = revokedSigners,
    )

  fun effectiveGrantEpoch(
    caller: ProviderCaller,
    grants: ProviderGrantStore,
    trustedCallers: List<TrustedCaller> = ProviderTrust.activeAllowlist(),
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Long {
    if (ProviderTrust.isRevokedDigest(caller.signerSha256, revokedSigners) ||
      ProviderTrust.isRevokedDigest(caller.verifiedSignerSha256, revokedSigners)
    ) {
      return 0L
    }
    val stored = grants.epoch(caller)
    if (stored > 0L) return stored
    return if (isAutomaticallyTrusted(caller, trustedCallers, revokedSigners)) {
      IMPLICIT_TRUSTED_GRANT_EPOCH
    } else {
      0L
    }
  }

  fun effectiveGrantEpoch(
    caller: ProviderCaller,
    grants: ProviderGrantStore,
    trustedPackage: String,
    trustedSignerSha256: String,
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Long =
    effectiveGrantEpoch(
      caller = caller,
      grants = grants,
      trustedCallers = listOf(TrustedCaller(trustedPackage, trustedSignerSha256)),
      revokedSigners = revokedSigners,
    )

  fun isAuthorized(
    caller: ProviderCaller,
    grants: ProviderGrantStore,
    trustedCallers: List<TrustedCaller> = ProviderTrust.activeAllowlist(),
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Boolean = effectiveGrantEpoch(caller, grants, trustedCallers, revokedSigners) > 0L

  fun isAuthorized(
    caller: ProviderCaller,
    grants: ProviderGrantStore,
    trustedPackage: String,
    trustedSignerSha256: String,
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Boolean =
    isAuthorized(
      caller = caller,
      grants = grants,
      trustedCallers = listOf(TrustedCaller(trustedPackage, trustedSignerSha256)),
      revokedSigners = revokedSigners,
    )

  fun canRevoke(
    caller: ProviderCaller,
    trustedCallers: List<TrustedCaller> = ProviderTrust.activeAllowlist(),
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Boolean = !isAutomaticallyTrusted(caller, trustedCallers, revokedSigners)

  fun canRevoke(
    caller: ProviderCaller,
    trustedPackage: String,
    trustedSignerSha256: String,
    revokedSigners: Set<String> = ProviderTrust.REVOKED_SIGNERS,
  ): Boolean =
    canRevoke(
      caller = caller,
      trustedCallers = listOf(TrustedCaller(trustedPackage, trustedSignerSha256)),
      revokedSigners = revokedSigners,
    )
}

/** Private persistent user grants; only identity metadata and an epoch are stored. */
internal interface GrantPersistence {
  fun epoch(key: String): Long

  fun commitGrant(
    key: String,
    epoch: Long,
    nextEpoch: Long,
  ): Boolean

  fun commitRevoke(
    key: String,
    nextEpoch: Long,
  ): Boolean
}

internal class ProviderGrantStore internal constructor(private val persistence: GrantPersistence) {
  constructor(context: Context) : this(SharedPreferencesGrantPersistence(context))

  @Synchronized fun epoch(caller: ProviderCaller): Long = persistence.epoch(caller.grantKey)

  @Synchronized fun granted(caller: ProviderCaller): Boolean = epoch(caller) > 0L

  @Synchronized fun grant(caller: ProviderCaller): Long {
    val existing = epoch(caller)
    if (existing > 0L) return existing
    val next = persistence.epoch("next-epoch") + 1L
    check(next > 0L)
    check(persistence.commitGrant(caller.grantKey, next, next))
    return next
  }

  @Synchronized fun revoke(caller: ProviderCaller): Boolean {
    if (!granted(caller)) return false
    val next = persistence.epoch("next-epoch") + 1L
    check(next > 0L)
    check(persistence.commitRevoke(caller.grantKey, next))
    return true
  }
}

private class SharedPreferencesGrantPersistence(context: Context) : GrantPersistence {
  private val prefs = context.applicationContext.getSharedPreferences("translation-provider-grants", Context.MODE_PRIVATE)

  override fun epoch(key: String): Long = prefs.getLong(key, 0L)

  override fun commitGrant(
    key: String,
    epoch: Long,
    nextEpoch: Long,
  ): Boolean = prefs.edit().putLong("next-epoch", nextEpoch).putLong(key, epoch).commit()

  override fun commitRevoke(
    key: String,
    nextEpoch: Long,
  ): Boolean = prefs.edit().putLong("next-epoch", nextEpoch).remove(key).commit()
}

/** Monotonic process-local capability epoch for the exact direct route set. */
internal class ProviderCapabilityEpoch {
  private var routes: List<Pair<String, String>> = emptyList()
  var value: Long = 1L
    private set

  @Synchronized fun ready(
    source: String,
    target: String,
  ): Boolean = (source to target) in routes

  @Synchronized fun update(nextRoutes: List<Pair<String, String>>): Boolean {
    val normalized = nextRoutes.distinct().sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
    if (normalized == routes) return false
    check(value < Long.MAX_VALUE) { "capability epoch exhausted" }
    routes = normalized
    value++
    return true
  }
}

/** One immutable pair of installed packs and the epoch that describes those exact routes. */
internal data class ProviderCatalogSnapshot(val packs: List<dev.davidv.translator.models.ModelPack>, val capabilityEpoch: Long)
