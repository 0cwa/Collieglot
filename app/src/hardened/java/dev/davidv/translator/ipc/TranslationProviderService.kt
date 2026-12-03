/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.ipc

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import dev.davidv.translator.engine.TranslationGateway
import dev.davidv.translator.gateway.TranslationError
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelPack
import dev.davidv.translator.models.canonicalModelLanguage
import dev.davidv.translator.scheduler.Admission
import dev.davidv.translator.scheduler.Outcome
import dev.davidv.translator.scheduler.Request
import dev.davidv.translator.scheduler.Session
import dev.davidv.translator.scheduler.SessionOpening
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.collie.translation.ipc.v1.CapabilityChangeEvent
import org.collie.translation.ipc.v1.CapabilitySnapshot
import org.collie.translation.ipc.v1.ITranslationCallback
import org.collie.translation.ipc.v1.ITranslationProvider
import org.collie.translation.ipc.v1.RouteCapability
import org.collie.translation.ipc.v1.SessionOpenResult
import org.collie.translation.ipc.v1.SubmitAck
import org.collie.translation.ipc.v1.TranslationContract
import org.collie.translation.ipc.v1.TranslationRequest
import org.collie.translation.ipc.v1.TranslationResult
import org.collie.translation.ipc.v2.CapabilitySnapshotV2
import org.collie.translation.ipc.v2.ITranslationProviderV2
import org.collie.translation.ipc.v2.TranslationRequestV2
import org.collie.translation.ipc.v2.TranslationRouteMode
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Every entry point authenticates the Binder UID before any dispatch. */
class TranslationProviderService : Service() {
    private data class Route(val source: String, val target: String) {
        fun wire() = RouteCapability().also {
            it.sourceTag = source
            it.targetTag = target
            it.readiness = TranslationContract.READINESS_READY
            it.supportedDetectionModes = TranslationContract.DETECTION_FIXED_SOURCE
        }
    }

    private data class RetainedToken(val uid: Int, val sessionToken: String, val requestToken: String)
    private data class Retained(val expiresAt: Long)
    private data class RetiredSession(val caller: ProviderCaller, val version: Int, val revoked: Boolean)
    private class WorkRecord(val requestToken: String) {
        var accepted = false
        var terminal = false
        var buffered: TranslationResult? = null
        var schedulerRequest: Request? = null
    }
    private class ProviderSession(
        val token: String,
        val caller: ProviderCaller,
        val grantEpoch: Long,
        val capabilityEpoch: Long,
        val callback: ITranslationCallback,
        val schedulerSession: Session,
        val version: Int,
    ) {
        val requests = mutableMapOf<String, WorkRecord>()
        var retired = false
        lateinit var deathRecipient: IBinder.DeathRecipient
    }

    private val lock = processLock
    private val catalogRefreshLock = Any()
    private lateinit var models: HardenedModels
    private lateinit var grants: ProviderGrantStore
    private var gateway: TranslationGateway? = null
    private var destroyed = false
    private val capability = ProviderCapabilityEpoch()
    private var catalogSnapshot = ProviderCatalogSnapshot(emptyList(), capability.value)
    private val sessions = linkedMapOf<String, ProviderSession>()
    private val retired = LinkedHashMap<String, RetiredSession>()
    private val retainedTokens = LinkedHashMap<RetainedToken, Retained>(256, 0.75f, true)
    private val random = SecureRandom()
    private val cleanup = Executors.newSingleThreadScheduledExecutor()

    override fun onCreate() {
        super.onCreate()
        models = HardenedModels(applicationContext)
        grants = ProviderGrantStore(applicationContext)
        cleanup.scheduleAtFixedRate({ synchronized(lock) { pruneTokensLocked() } }, 100, 100, TimeUnit.MILLISECONDS)
        synchronized(lock) { current = this }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !ProviderTrust.configured()) return null
        return when (intent?.action) {
            SERVICE_ACTION -> binder
            SERVICE_ACTION_V2 -> binderV2
            else -> null
        }
    }

    override fun onDestroy() {
        synchronized(lock) {
            destroyed = true
            cleanup.shutdownNow()
            sessions.values.toList().forEach { retireLocked(it, revoked = false) }
            gateway?.close()
            gateway = null
            if (current === this) current = null
        }
        super.onDestroy()
    }

    private val binder = object : ITranslationProvider.Stub() {
        private val endpoint = Endpoint(PROTOCOL_V1)

        override fun getCapabilities(clientProtocolVersion: Int): CapabilitySnapshot =
            endpoint.capabilities(clientProtocolVersion)

        override fun openSession(callback: ITranslationCallback?, clientProtocolVersion: Int): SessionOpenResult =
            endpoint.openSession(callback, clientProtocolVersion)

        override fun submitTranslation(request: TranslationRequest?): SubmitAck =
            endpoint.submit(request, TranslationRouteMode.DIRECT)

        override fun cancelRequest(sessionToken: String?, requestToken: String?): Int =
            endpoint.cancel(sessionToken, requestToken)

        override fun closeSession(sessionToken: String?) = endpoint.closeSession(sessionToken)
    }

    private val binderV2 = object : ITranslationProviderV2.Stub() {
        private val endpoint = Endpoint(PROTOCOL_V2)

        override fun getCapabilities(clientProtocolVersion: Int): CapabilitySnapshotV2 {
            val snapshot = endpoint.capabilities(clientProtocolVersion)
            return CapabilitySnapshotV2().apply {
                capabilities = snapshot
                if (snapshot.statusCode == TranslationContract.STATUS_OK) pivotTag = ENGLISH
            }
        }

        override fun openSession(callback: ITranslationCallback?, clientProtocolVersion: Int): SessionOpenResult =
            endpoint.openSession(callback, clientProtocolVersion)

        override fun submitTranslation(request: TranslationRequestV2?): SubmitAck =
            endpoint.submit(request?.request, request?.routeMode ?: 0)

        override fun cancelRequest(sessionToken: String?, requestToken: String?): Int =
            endpoint.cancel(sessionToken, requestToken)

        override fun closeSession(sessionToken: String?) = endpoint.closeSession(sessionToken)
    }

    private inner class Endpoint(private val version: Int) {
        fun capabilities(clientProtocolVersion: Int): CapabilitySnapshot {
            val uid = Binder.getCallingUid()
            val caller = authenticate(uid) ?: return unauthorizedSnapshot()
            if (!grants.granted(caller)) return baseSnapshot(TranslationContract.STATUS_GRANT_REQUIRED, version)
            if (clientProtocolVersion < version) return baseSnapshot(TranslationContract.STATUS_PROTOCOL_MISMATCH, version)
            refreshCatalog()
            synchronized(lock) {
                if (destroyed) return baseSnapshot(TranslationContract.STATUS_ENGINE_UNAVAILABLE, version)
                if (!grants.granted(caller)) return baseSnapshot(TranslationContract.STATUS_GRANT_REQUIRED, version)
                val catalog = catalogSnapshot
                if (catalog.packs.size > TranslationContract.MAX_ROUTES) return baseSnapshot(TranslationContract.STATUS_INTERNAL_ERROR, version)
                val grantEpoch = grants.epoch(caller)
                return baseSnapshot(TranslationContract.STATUS_OK, version).also { result ->
                    result.protocolVersion = version
                    result.minSupportedClientVersion = version
                    result.capabilityEpoch = catalog.capabilityEpoch
                    result.grantEpoch = grantEpoch
                    result.providerFlags = TranslationContract.FLAG_SUPPORTS_PAIR_SETUP_INTENT
                    result.maxInputUtf16 = TranslationContract.MAX_INPUT_UTF16
                    result.maxInputUtf8 = TranslationContract.MAX_INPUT_UTF8
                    result.maxOutputUtf16 = TranslationContract.MAX_OUTPUT_UTF16
                    result.maxOutputUtf8 = TranslationContract.MAX_OUTPUT_UTF8
                    result.maxOutstandingPerCaller = TranslationContract.MAX_OUTSTANDING_PER_CALLER_CEILING
                    result.routes = ArrayList(catalog.packs.map { Route(it.source, it.target).wire() })
                }
            }
        }

        fun openSession(callback: ITranslationCallback?, clientProtocolVersion: Int): SessionOpenResult {
            val uid = Binder.getCallingUid()
            val caller = authenticate(uid) ?: return openResult(TranslationContract.STATUS_NOT_AUTHORIZED)
            if (callback == null) return openResult(TranslationContract.STATUS_INVALID_INPUT)
            if (!grants.granted(caller)) return openResult(TranslationContract.STATUS_GRANT_REQUIRED)
            if (clientProtocolVersion < version) return openResult(TranslationContract.STATUS_PROTOCOL_MISMATCH)
            refreshCatalog()
            synchronized(lock) {
                if (destroyed) return openResult(TranslationContract.STATUS_ENGINE_UNAVAILABLE)
                if (!grants.granted(caller)) return openResult(TranslationContract.STATUS_GRANT_REVOKED)
                if (sessions.values.count { !it.retired && it.caller.uid == uid } >= TranslationContract.MAX_SESSIONS_PER_CALLER) {
                    return openResult(TranslationContract.STATUS_TOO_MANY_SESSIONS)
                }
                val engine = gatewayLocked() ?: return openResult(TranslationContract.STATUS_ENGINE_UNAVAILABLE)
                val opened = engine.openSession(waitForActiveCancellationDrain = true) as? SessionOpening.Opened ?: return openResult(TranslationContract.STATUS_ENGINE_UNAVAILABLE)
                val token = sessionToken()
                val session = ProviderSession(token, caller, grants.epoch(caller), catalogSnapshot.capabilityEpoch, callback, opened.session, version)
                session.deathRecipient = IBinder.DeathRecipient { synchronized(lock) { retireLocked(session, revoked = false) } }
                try { callback.asBinder().linkToDeath(session.deathRecipient, 0) } catch (_: RemoteException) {
                    engine.closeSession(opened.session)
                    return openResult(TranslationContract.STATUS_SESSION_INVALID)
                }
                sessions[token] = session
                return SessionOpenResult().also {
                    it.statusCode = TranslationContract.STATUS_OK
                    it.negotiatedProtocolVersion = version
                    it.sessionToken = token
                    it.grantEpoch = session.grantEpoch
                    it.capabilityEpoch = session.capabilityEpoch
                }
            }
        }

        fun submit(request: TranslationRequest?, routeMode: Int): SubmitAck {
            val uid = Binder.getCallingUid()
            val caller = authenticate(uid) ?: return ack(TranslationContract.STATUS_NOT_AUTHORIZED)
            if (request == null) return ack(TranslationContract.STATUS_INVALID_INPUT)
            val sessionToken = request.sessionToken ?: return ack(TranslationContract.STATUS_INVALID_INPUT)
            val requestToken = request.requestToken ?: return ack(TranslationContract.STATUS_INVALID_INPUT)
            val sourceTag = request.sourceTag ?: return ack(TranslationContract.STATUS_INVALID_INPUT)
            val targetTag = request.targetTag ?: return ack(TranslationContract.STATUS_INVALID_INPUT)
            val text = request.text ?: return ack(TranslationContract.STATUS_INVALID_INPUT)
            if (!TOKEN.matches(sessionToken) || !REQUEST_TOKEN.matches(requestToken)) {
                return ack(TranslationContract.STATUS_INVALID_INPUT)
            }
            refreshCatalog()
            synchronized(lock) {
                if (destroyed) return ack(TranslationContract.STATUS_SESSION_INVALID)
                val catalog = catalogSnapshot
                val session = sessions[sessionToken]?.takeIf { it.version == version }
                if (session == null || session.caller != caller || session.retired) {
                    return ack(retired[sessionToken]?.let { if (it.version == version && it.caller == caller && it.revoked) TranslationContract.STATUS_GRANT_REVOKED else TranslationContract.STATUS_SESSION_INVALID }
                        ?: TranslationContract.STATUS_SESSION_INVALID)
                }
                if (!grants.granted(caller) || grants.epoch(caller) != session.grantEpoch) {
                    retireLocked(session, revoked = true)
                    return ack(TranslationContract.STATUS_GRANT_REVOKED)
                }
                if (request.detectionMode != TranslationContract.DETECTION_FIXED_SOURCE || !canonicalTag(sourceTag) ||
                    !canonicalTag(targetTag) || sourceTag == targetTag || !validUnicode(text)) {
                    return ack(TranslationContract.STATUS_INVALID_INPUT)
                }
                if (text.length > TranslationContract.MAX_INPUT_UTF16 || utf8Size(text) > TranslationContract.MAX_INPUT_UTF8) {
                    return ack(TranslationContract.STATUS_INPUT_TOO_LARGE)
                }
                val routes = when (routeMode) {
                    TranslationRouteMode.DIRECT -> listOf(Route(sourceTag, targetTag))
                    TranslationRouteMode.VIA_ENGLISH -> {
                        if (version != PROTOCOL_V2 || sourceTag == ENGLISH || targetTag == ENGLISH) {
                            return ack(TranslationContract.STATUS_INVALID_INPUT)
                        }
                        listOf(Route(sourceTag, ENGLISH), Route(ENGLISH, targetTag))
                    }
                    else -> return ack(TranslationContract.STATUS_INVALID_INPUT)
                }
                val packs = routes.mapNotNull { route ->
                    catalog.packs.firstOrNull { it.source == route.source && it.target == route.target }
                }
                if (packs.size != routes.size) {
                    val approved = models.approvedPacks()
                    val hasAllLegs = routes.all { route ->
                        approved.any { it.source == route.source && it.target == route.target }
                    }
                    return ack(if (hasAllLegs) TranslationContract.STATUS_ROUTE_NEEDS_SETUP else TranslationContract.STATUS_UNSUPPORTED_ROUTE)
                }
                pruneTokensLocked()
                val tokenKey = RetainedToken(uid, session.token, request.requestToken)
                if (requestToken in session.requests || retainedTokens.containsKey(tokenKey)) {
                    return ack(TranslationContract.STATUS_DUPLICATE_REQUEST)
                }
                if (sessions.values.filter { it.caller.uid == uid }.sumOf { activeCount(it) } >= TranslationContract.MAX_OUTSTANDING_PER_CALLER_CEILING) {
                    return ack(TranslationContract.STATUS_BUSY)
                }
                val work = WorkRecord(requestToken)
                session.requests[requestToken] = work
                val engine = gatewayLocked() ?: run { session.requests.remove(requestToken); return ack(TranslationContract.STATUS_ENGINE_UNAVAILABLE) }
                val completed: (Outcome) -> Unit = { outcome -> complete(session, work, outcome) }
                val admission = if (routeMode == TranslationRouteMode.DIRECT) {
                    engine.submit(session.schedulerSession, text, packs.single(), completed)
                } else {
                    engine.submitPivot(session.schedulerSession, text, packs[0], packs[1], completed)
                }
                when (admission) {
                    is Admission.Rejected -> {
                        session.requests.remove(request.requestToken)
                        return ack(status(admission.error))
                    }
                    is Admission.Accepted -> {
                        work.schedulerRequest = admission.request
                        work.accepted = true
                        work.buffered?.let { deliverLocked(session, work, it) }
                        return SubmitAck().also {
                            it.statusCode = TranslationContract.STATUS_ACCEPTED
                            it.capabilityEpoch = session.capabilityEpoch
                            it.grantEpoch = session.grantEpoch
                        }
                    }
                }
            }
        }

        fun cancel(sessionToken: String?, requestToken: String?): Int {
            val uid = Binder.getCallingUid()
            val caller = authenticate(uid) ?: return TranslationContract.STATUS_NOT_AUTHORIZED
            if (sessionToken == null || requestToken == null || !TOKEN.matches(sessionToken) || !REQUEST_TOKEN.matches(requestToken)) return TranslationContract.STATUS_INVALID_INPUT
            synchronized(lock) {
                if (destroyed) return TranslationContract.STATUS_SESSION_INVALID
                val session = sessions[sessionToken]?.takeIf { it.version == version } ?: return if (retired[sessionToken]?.let { it.version == version && it.caller == caller && it.revoked } == true)
                    TranslationContract.STATUS_GRANT_REVOKED else TranslationContract.STATUS_SESSION_INVALID
                if (session.caller != caller || session.retired) return TranslationContract.STATUS_SESSION_INVALID
                if (!grants.granted(caller) || grants.epoch(caller) != session.grantEpoch) {
                    retireLocked(session, revoked = true)
                    return TranslationContract.STATUS_GRANT_REVOKED
                }
                val work = session.requests[requestToken] ?: return TranslationContract.STATUS_NOT_FOUND
                if (work.terminal) return TranslationContract.STATUS_NOT_FOUND
                gateway?.cancel(session.schedulerSession, work.schedulerRequest ?: return TranslationContract.STATUS_NOT_FOUND)
                return TranslationContract.STATUS_OK
            }
        }

        fun closeSession(sessionToken: String?) {
            val uid = Binder.getCallingUid()
            val caller = authenticate(uid) ?: return
            if (sessionToken == null || !TOKEN.matches(sessionToken)) return
            synchronized(lock) {
                if (destroyed) return
                val session = sessions[sessionToken]?.takeIf { it.version == version } ?: return
                if (session.caller == caller && session.caller.uid == uid) retireLocked(session, revoked = false)
            }
        }
    }

    private fun complete(session: ProviderSession, work: WorkRecord, outcome: Outcome) {
        // Model setup can change an active route without a new client RPC.
        refreshCatalog()
        synchronized(lock) {
            if (destroyed || work.terminal) return
            val result = TranslationResult().also {
                it.sessionToken = session.token
                it.requestToken = work.requestToken
                it.capabilityEpoch = session.capabilityEpoch
                it.grantEpoch = session.grantEpoch
                when (outcome) {
                    is Outcome.Success -> if (validUnicode(outcome.text) && outcome.text.length <= TranslationContract.MAX_OUTPUT_UTF16 &&
                        utf8Size(outcome.text) <= TranslationContract.MAX_OUTPUT_UTF8) {
                        it.statusCode = TranslationContract.STATUS_OK
                        it.translatedText = outcome.text
                    } else it.statusCode = TranslationContract.STATUS_OUTPUT_TOO_LARGE
                    is Outcome.Failure -> it.statusCode = status(outcome.error)
                }
            }
            if (!work.accepted) {
                work.buffered = result
                return
            }
            deliverLocked(session, work, result)
        }
    }

    private fun deliverLocked(session: ProviderSession, work: WorkRecord, result: TranslationResult) {
        work.buffered = null
        if (destroyed || session.retired || sessions[session.token] !== session || !grants.granted(session.caller) ||
            grants.epoch(session.caller) != session.grantEpoch || session.capabilityEpoch != catalogSnapshot.capabilityEpoch) {
            session.requests.remove(work.requestToken)
            work.terminal = true
            return
        }
        if (authenticate(session.caller.uid) != session.caller) {
            retireLocked(session, revoked = false)
            return
        }
        work.terminal = true
        session.requests.remove(work.requestToken)
        val key = RetainedToken(session.caller.uid, session.token, work.requestToken)
        retainedTokens[key] = Retained(SystemClock.elapsedRealtime() + TOKEN_RETENTION_MS)
        pruneTokensLocked()
        try { session.callback.onTranslationResult(result) } catch (_: RemoteException) {
            retireLocked(session, revoked = false)
        } catch (_: RuntimeException) {
            retireLocked(session, revoked = false)
        }
    }

    private fun refreshCatalog() {
        synchronized(catalogRefreshLock) {
            if (synchronized(lock) { destroyed }) return
            val found = try {
                runBlocking { withContext(Dispatchers.IO) { models.installedPacks() } }
            } catch (_: Throwable) {
                emptyList()
            }
            val normalized = found.filter { canonicalTag(it.source) && canonicalTag(it.target) && it.source != it.target }
                .distinctBy { it.source to it.target }
                .sortedWith(compareBy(ModelPack::source, ModelPack::target))
            synchronized(lock) {
                if (destroyed) return
                val changed = capability.update(normalized.map { it.source to it.target })
                catalogSnapshot = ProviderCatalogSnapshot(normalized, capability.value)
                if (!changed) return
                sessions.values.toList().forEach { session ->
                    if (authenticate(session.caller.uid) == session.caller) {
                        try {
                            session.callback.onCapabilitiesChanged(CapabilityChangeEvent().also {
                                it.sessionToken = session.token
                                it.capabilityEpoch = catalogSnapshot.capabilityEpoch
                                it.grantEpoch = session.grantEpoch
                                it.reasonCode = TranslationContract.REASON_ROUTES_CHANGED
                            })
                        } catch (_: RemoteException) {
                            // The session is retired below whether or not its caller received the event.
                        } catch (_: RuntimeException) {
                        }
                    }
                    retireLocked(session, revoked = false)
                }
            }
        }
    }

    private fun authenticate(uid: Int): ProviderCaller? = ProviderTrust.resolveUid(this, uid)

    private fun gatewayLocked(): TranslationGateway? {
        if (gateway != null) return gateway
        return try { runBlocking(Dispatchers.IO) { TranslationGateway.create(models) }.also { gateway = it } } catch (_: Throwable) { null }
    }

    private fun retireLocked(session: ProviderSession, revoked: Boolean) {
        if (session.retired) return
        session.retired = true
        sessions.remove(session.token)
        retired[session.token] = RetiredSession(session.caller, session.version, revoked)
        while (retired.size > 64) retired.remove(retired.keys.first())
        runCatching { session.callback.asBinder().unlinkToDeath(session.deathRecipient, 0) }
        session.requests.values.forEach { it.terminal = true; it.buffered = null }
        session.requests.clear()
        gateway?.closeSession(session.schedulerSession)
    }

    private fun baseSnapshot(status: Int, version: Int = PROTOCOL_V1) = CapabilitySnapshot().also {
        it.statusCode = status
        it.routes = arrayListOf()
        if (status == TranslationContract.STATUS_GRANT_REQUIRED || status == TranslationContract.STATUS_PROTOCOL_MISMATCH) {
            it.protocolVersion = version
            it.minSupportedClientVersion = version
        }
    }

    private fun unauthorizedSnapshot() = baseSnapshot(TranslationContract.STATUS_NOT_AUTHORIZED)
    private fun openResult(status: Int) = SessionOpenResult().also { it.statusCode = status }
    private fun ack(status: Int) = SubmitAck().also { it.statusCode = status }

    private fun activeCount(session: ProviderSession) = session.requests.values.count { !it.terminal }

    private fun pruneTokensLocked() {
        val now = SystemClock.elapsedRealtime()
        retainedTokens.entries.removeAll { it.value.expiresAt <= now }
        while (retainedTokens.size > MAX_RETAINED_TOKENS) retainedTokens.remove(retainedTokens.keys.first())
    }

    private fun sessionToken(): String = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val SERVICE_ACTION = "org.collie.translation.ipc.v1.action.TRANSLATE"
        const val SERVICE_ACTION_V2 = "org.collie.translation.ipc.v2.action.TRANSLATE"
        const val ONBOARD_OR_SETUP_ACTION = "org.collie.translation.ipc.v1.action.ONBOARD_OR_SETUP"
        const val EXTRA_SOURCE_TAG = "org.collie.translation.ipc.v1.extra.SOURCE_TAG"
        const val EXTRA_TARGET_TAG = "org.collie.translation.ipc.v1.extra.TARGET_TAG"
        const val EXTRA_CLIENT_PROTOCOL_VERSION = "org.collie.translation.ipc.v1.extra.CLIENT_PROTOCOL_VERSION"
        const val EXTRA_RESULT_STATE = "org.collie.translation.ipc.v1.extra.RESULT_STATE"
        private const val PROTOCOL_V1 = 1
        private const val PROTOCOL_V2 = 2
        private const val ENGLISH = "en"
        private const val MAX_RETAINED_TOKENS = 256
        private const val TOKEN_RETENTION_MS = 5 * 60 * 1000L
        private val TOKEN = Regex("[A-Za-z0-9_-]{16,128}")
        private val REQUEST_TOKEN = Regex("[A-Za-z0-9_-]{1,64}")
        private val processLock = Any()
        @Volatile private var current: TranslationProviderService? = null

        /** Called off the main thread after setup commits an install or removal. */
        internal fun installedModelsChanged() {
            current?.refreshCatalog()
        }

        internal fun revoke(context: android.content.Context, caller: ProviderCaller): Boolean = synchronized(processLock) {
            val changed = ProviderGrantStore(context).revoke(caller)
            if (changed) {
                current?.sessions?.values?.filter { it.caller == caller }?.toList()?.forEach {
                    current?.retireLocked(it, revoked = true)
                }
            }
            changed
        }

        internal fun grant(context: android.content.Context, caller: ProviderCaller): Long = synchronized(processLock) {
            ProviderGrantStore(context).grant(caller)
        }

        internal fun isGranted(context: android.content.Context, caller: ProviderCaller): Boolean = synchronized(processLock) {
            ProviderGrantStore(context).granted(caller)
        }

        internal fun routeReady(context: android.content.Context, source: String, target: String): Boolean = try {
            runBlocking(Dispatchers.IO) {
                val installed = HardenedModels(context).installedPacks()
                    .filter { canonicalTag(it.source) && canonicalTag(it.target) && it.source != it.target }
                    .map { it.source to it.target }
                ProviderCapabilityEpoch().also { it.update(installed) }.ready(source, target)
            }
        } catch (_: Throwable) { false }

        internal fun routeSetupPackId(context: android.content.Context, source: String, target: String): String? = try {
            HardenedModels(context).approvedPacks().firstOrNull { it.source == source && it.target == target }?.id
        } catch (_: Exception) { null }

        internal fun validOnboardingTag(tag: String): Boolean = canonicalTag(tag)

        internal fun canonicalTag(tag: String): Boolean = canonicalModelLanguage(tag)

        internal fun validUnicode(text: String): Boolean {
            var index = 0
            while (index < text.length) {
                val char = text[index]
                if (char.isHighSurrogate()) {
                    if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return false
                    index += 2
                } else {
                    if (char.isLowSurrogate()) return false
                    index++
                }
            }
            return true
        }

        private fun utf8Size(text: String) = text.toByteArray(StandardCharsets.UTF_8).size

        private fun status(error: TranslationError): Int = when (error) {
            TranslationError.INVALID_INPUT -> TranslationContract.STATUS_INVALID_INPUT
            TranslationError.INPUT_TOO_LARGE -> TranslationContract.STATUS_INPUT_TOO_LARGE
            TranslationError.MODEL_NOT_INSTALLED -> TranslationContract.STATUS_ROUTE_UNAVAILABLE
            TranslationError.UNSUPPORTED_LANGUAGE -> TranslationContract.STATUS_UNSUPPORTED_ROUTE
            TranslationError.BUSY -> TranslationContract.STATUS_BUSY
            TranslationError.CANCELLED -> TranslationContract.STATUS_CANCELLED
            TranslationError.TIMEOUT -> TranslationContract.STATUS_TIMEOUT
            TranslationError.OUTPUT_TOO_LARGE -> TranslationContract.STATUS_OUTPUT_TOO_LARGE
            TranslationError.ENGINE_UNAVAILABLE -> TranslationContract.STATUS_ENGINE_UNAVAILABLE
            TranslationError.INTERNAL_ERROR -> TranslationContract.STATUS_INTERNAL_ERROR
        }
    }
}
