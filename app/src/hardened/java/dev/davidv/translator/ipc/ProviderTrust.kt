// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ipc

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.davidv.translator.BuildConfig
import java.security.MessageDigest

/** Identity includes install generation so uninstall/reinstall cannot inherit a stored grant. */
internal data class ProviderCaller(val uid: Int, val packageName: String, val signerSha256: String, val firstInstallTime: Long) {
  val grantKey: String get() = "$packageName|$signerSha256|$firstInstallTime"
}

internal object ProviderTrust {
  private val digestPattern = Regex("[A-Fa-f0-9]{64}")

  fun configured(): Boolean =
    enabled(
      BuildConfig.COLLIEGLOT_PRODUCTION,
      BuildConfig.TRANSLATION_CLIENT_PACKAGE,
      BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256,
    )

  internal fun enabled(
    production: Boolean,
    packageName: String,
    signerSha256: String,
  ): Boolean =
    packageName == "im.collie.app.trailblazer" && digestPattern.matches(signerSha256) &&
      (!production || signerSha256.equals(BuildConfig.TRAILBLAZER_RELEASE_SIGNER_SHA256, ignoreCase = true))

  fun resolveUid(
    context: Context,
    uid: Int,
  ): ProviderCaller? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !configured()) return null
    val packages =
      try {
        context.packageManager.getPackagesForUid(uid)?.toList()
      } catch (_: RuntimeException) {
        null
      } ?: return null
    if (!isSingleConfiguredPackage(packages, BuildConfig.TRANSLATION_CLIENT_PACKAGE)) return null
    return resolvePackage(context, uid, packages.single())
  }

  fun resolvePackage(
    context: Context,
    expectedUid: Int,
    packageName: String,
  ): ProviderCaller? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !configured() || packageName != BuildConfig.TRANSLATION_CLIENT_PACKAGE) return null
    val pm = context.packageManager
    return try {
      val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
      if (!hasNoSharedUserId(info.sharedUserId) || info.applicationInfo?.uid != expectedUid || info.firstInstallTime <= 0L) return null
      val signers = info.signingInfo?.apkContentsSigners ?: return null
      // Multi-signer APKs and signer sets are deliberately rejected.
      if (signers.size != 1) return null
      val actual =
        MessageDigest.getInstance("SHA-256").digest(signers.single().toByteArray())
          .joinToString("") { "%02x".format(it) }
      if (!isSingleApprovedSigner(listOf(actual), BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256)) return null
      ProviderCaller(expectedUid, packageName, actual, info.firstInstallTime)
    } catch (_: PackageManager.NameNotFoundException) {
      null
    } catch (_: RuntimeException) {
      null
    }
  }

  internal fun isSingleConfiguredPackage(
    packages: List<String>,
    expected: String,
  ): Boolean = packages.size == 1 && packages.single() == expected && expected == "im.collie.app.trailblazer"

  internal fun hasNoSharedUserId(sharedUserId: String?): Boolean = sharedUserId == null

  internal fun isSingleApprovedSigner(
    signers: List<String>,
    expected: String,
  ): Boolean = signers.size == 1 && digestPattern.matches(expected) && signers.single().equals(expected, ignoreCase = true)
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
    trustedPackage: String = BuildConfig.TRANSLATION_CLIENT_PACKAGE,
    trustedSignerSha256: String = BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256,
  ): Boolean =
    ProviderTrust.isSingleConfiguredPackage(listOf(caller.packageName), trustedPackage) &&
      ProviderTrust.isSingleApprovedSigner(listOf(caller.signerSha256), trustedSignerSha256)

  fun effectiveGrantEpoch(
    caller: ProviderCaller,
    grants: ProviderGrantStore,
    trustedPackage: String = BuildConfig.TRANSLATION_CLIENT_PACKAGE,
    trustedSignerSha256: String = BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256,
  ): Long {
    val stored = grants.epoch(caller)
    if (stored > 0L) return stored
    return if (isAutomaticallyTrusted(caller, trustedPackage, trustedSignerSha256)) {
      IMPLICIT_TRUSTED_GRANT_EPOCH
    } else {
      0L
    }
  }

  fun isAuthorized(
    caller: ProviderCaller,
    grants: ProviderGrantStore,
    trustedPackage: String = BuildConfig.TRANSLATION_CLIENT_PACKAGE,
    trustedSignerSha256: String = BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256,
  ): Boolean = effectiveGrantEpoch(caller, grants, trustedPackage, trustedSignerSha256) > 0L

  fun canRevoke(
    caller: ProviderCaller,
    trustedPackage: String = BuildConfig.TRANSLATION_CLIENT_PACKAGE,
    trustedSignerSha256: String = BuildConfig.TRANSLATION_CLIENT_SIGNER_SHA256,
  ): Boolean = !isAutomaticallyTrusted(caller, trustedPackage, trustedSignerSha256)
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
