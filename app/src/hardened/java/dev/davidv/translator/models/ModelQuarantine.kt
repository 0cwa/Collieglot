package dev.davidv.translator.models

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

/** A source supplies bytes only. All commitments, names and URLs come from the policy. */
internal fun interface ModelSource { fun open(asset: ModelAsset, deadlineNanos: Long): InputStream }
internal enum class ModelRepresentation { WIRE, INSTALLED_LEGACY }
internal class QuarantinedPack internal constructor(val directory: File, val pack: ModelPack,
    private val remove: (File) -> Boolean = { deletePrivateTree(it); true }) : Closeable {
    @Synchronized fun file(role: String): File {
        check(!closed) { "quarantine already consumed" }
        require(pack.assets.any { it.role == role })
        return File(directory, role)
    }
    private var closed = false
    @Synchronized internal fun moveTo(destination: File) {
        check(!closed) { "quarantine already consumed" }
        if (destination.exists() || !directory.renameTo(destination)) throw IOException("cannot transfer quarantine")
        closed = true
    }
    @Synchronized override fun close() {
        if (closed) return
        if (!remove(directory)) throw IOException("cannot remove quarantine")
        closed = true
    }
}

internal class ModelQuarantine(private val root: File, private val cancelled: () -> Boolean = { false },
    private val usableSpace: (File) -> Long = { it.usableSpace },
    private val now: () -> Long = System::nanoTime,
    private val remove: (File) -> Boolean = { deletePrivateTree(it); true }) {
    fun acquire(
        policy: ModelPolicy,
        packId: String,
        source: ModelSource,
        representation: ModelRepresentation = ModelRepresentation.WIRE,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): QuarantinedPack {
        val pack = policy.resolve(packId)
        QuarantineStartup.prepare(root)
        val total = pack.assets.fold(0L) { sum, asset -> checkedAdd(sum, checkedAdd(asset.wire.length, asset.installed.length)) }
        val totalProgressBytes = pack.assets.fold(0L) { sum, asset ->
            checkedAdd(sum, if (representation == ModelRepresentation.INSTALLED_LEGACY) asset.installed.length else asset.wire.length)
        }
        var completedProgressBytes = 0L
        val margin = maxOf(16L * 1024 * 1024, total / 5 + if (total % 5 == 0L) 0 else 1)
        if (usableSpace(root) < checkedAdd(total, margin)) throw IOException("insufficient private storage")
        var marker: File
        do { marker = File(root, "pack-" + java.util.UUID.randomUUID().toString()) } while (!marker.mkdir() && marker.exists())
        if (!marker.isDirectory) throw IOException("cannot create quarantine")
        try {
            for (asset in pack.assets) {
                checkCancelled()
                val deadline = now() + deadlineMillis(asset.wire.length) * 1_000_000L
                if (representation == ModelRepresentation.INSTALLED_LEGACY) {
                    source.open(asset, deadline).use { input ->
                        File(marker, asset.role).outputStream().use { output ->
                            copyChecked(input, output, asset.installed, deadline) { count ->
                                onProgress?.invoke(completedProgressBytes + count, totalProgressBytes)
                            }
                        }
                    }
                    completedProgressBytes += asset.installed.length
                    checkDeadline(deadline)
                    continue
                }
                val wire = File(marker, asset.role + ".wire")
                source.open(asset, deadline).use { input ->
                    wire.outputStream().use { output ->
                        copyChecked(input, output, asset.wire, deadline) { count ->
                            onProgress?.invoke(completedProgressBytes + count, totalProgressBytes)
                        }
                    }
                }
                completedProgressBytes += asset.wire.length
                checkDeadline(deadline)
                val output = File(marker, asset.role)
                wire.inputStream().use { input ->
                    val decoded = when (asset.encoding) {
                        "raw" -> input
                        "gzip" -> GZIPInputStream(input, 65536)
                        else -> throw IOException("unsupported encoding")
                    }
                    decoded.use { data -> output.outputStream().use { copyChecked(data, it, asset.installed, deadline) } }
                }
                checkDeadline(deadline)
                if (!wire.delete()) throw IOException("cannot remove verified wire")
            }
            checkCancelled()
            return QuarantinedPack(marker, pack)
        } catch (failure: Throwable) {
            try { if (!remove(marker)) throw IOException("cannot remove failed quarantine") }
            catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    private fun checkDeadline(deadline: Long) {
        checkCancelled()
        if (now() >= deadline) throw IOException("model acquisition deadline exceeded")
    }
    private fun checkCancelled() { if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("model acquisition cancelled") }
    private fun copyChecked(
        input: InputStream,
        output: java.io.OutputStream,
        commitment: ModelCommitment,
        deadline: Long,
        onBytes: ((Long) -> Unit)? = null,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536); var count = 0L
        while (true) {
            checkCancelled()
            if (now() >= deadline) throw IOException("model acquisition deadline exceeded")
            val limit = minOf(buffer.size.toLong(), commitment.length - count + 1).toInt()
            val n = input.read(buffer, 0, limit)
            if (n < 0) break
            if (n == 0) continue
            count += n
            if (count > commitment.length) throw IOException("model length exceeded")
            digest.update(buffer, 0, n); output.write(buffer, 0, n)
            onBytes?.invoke(count)
        }
        checkCancelled()
        if (now() >= deadline || count != commitment.length || digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != commitment.sha256)
            throw IOException("model commitment mismatch or deadline exceeded")
    }
}

/* Initialize once per private root before any acquisition can create a live stage. */
internal object QuarantineStartup {
    private val initialized = mutableSetOf<String>()
    @Synchronized fun prepare(root: File) {
        if (root.absoluteFile != root.canonicalFile) throw IOException("unsafe quarantine root")
        if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create quarantine root")
        if (root.absoluteFile != root.canonicalFile || !root.isDirectory) throw IOException("unsafe quarantine root")
        val key = root.absolutePath
        if (key in initialized) return
        val children = root.listFiles() ?: throw IOException("cannot list quarantine")
        children.filter { it.name.matches(Regex("pack-[0-9a-f-]{36}")) }.forEach { deletePrivateTree(it) }
        initialized.add(key)
    }
}

internal fun deletePrivateTree(file: File) {
    if (file.absoluteFile == file.canonicalFile && file.isDirectory) {
        val children = file.listFiles() ?: throw IOException("cannot list private directory")
        children.forEach { deletePrivateTree(it) }
    }
    if (!file.delete()) throw IOException("cannot remove private entry")
}

/* 16 KiB/s plus two minutes, capped at one hour; applies to transfer and verification. */
internal fun deadlineMillis(length: Long): Long = minOf(3_600_000L, 120_000L + (length / 16384L + 1) * 1000L)

internal class HttpsModelSource(private val cancelled: () -> Boolean = { false },
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection }) : ModelSource {
    // An instance-local context ignores changes to HttpsURLConnection's global default socket factory.
    private val ssl = SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory
    override fun open(asset: ModelAsset, deadlineNanos: Long): InputStream {
        var uri = URI(asset.url)
        val origin = uri.rawAuthority
        repeat(4) { redirect ->
            if (cancelled()) throw CancellationException("model download cancelled")
            if (uri.rawAuthority != origin || !approvedModelOrigin(uri)) throw IOException("unapproved download origin")
            val remaining = remainingMillis(deadlineNanos)
            val connection = connect(uri)
            try {
                connection.sslSocketFactory = ssl
                connection.instanceFollowRedirects = false
                connection.connectTimeout = minOf(30_000, remaining)
                connection.readTimeout = minOf(60_000, remaining)
                connection.setRequestProperty("Accept-Encoding", "identity")
                val code = connection.responseCode
                remainingMillis(deadlineNanos)
                if (code in 300..399) {
                    if (origin != "storage.googleapis.com") throw IOException("unexpected model mirror redirect")
                    if (redirect == 3) throw IOException("too many redirects")
                    val location = connection.getHeaderField("Location") ?: throw IOException("missing redirect")
                    val target = try { URI(location) } catch (error: java.net.URISyntaxException) { throw IOException("invalid redirect", error) }
                    val targetPath = target.rawPath ?: ""
                    if (targetPath.contains('%') || targetPath.split('/').any { it == "." || it == ".." })
                        throw IOException("unapproved redirect path")
                    uri = uri.resolve(target)
                    connection.disconnect()
                } else {
                    if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
                    val encoding = connection.getHeaderField("Content-Encoding")
                    if (encoding != null && !encoding.equals("identity", true)) throw IOException("unexpected content encoding")
                    val stream = connection.inputStream
                    return object : InputStream() {
                        override fun read(): Int { val one = ByteArray(1); val n = read(one, 0, 1); return if (n < 0) -1 else one[0].toInt() and 255 }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (cancelled()) throw CancellationException("model download cancelled")
                            connection.readTimeout = minOf(60_000, remainingMillis(deadlineNanos))
                            val n = stream.read(b, off, len)
                            remainingMillis(deadlineNanos)
                            return n
                        }
                        override fun close() {
                            var failure: Throwable? = null
                            try { stream.close() } catch (error: Throwable) { failure = error }
                            try { connection.disconnect() } catch (error: Throwable) {
                                if (failure == null) failure = error else failure.addSuppressed(error)
                            }
                            if (failure != null) throw failure
                        }
                    }
                }
            } catch (failure: Throwable) {
                try { connection.disconnect() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        throw IOException("too many redirects")
    }
}
private fun remainingMillis(deadline: Long): Int {
    val remaining = (deadline - System.nanoTime()) / 1_000_000L
    if (remaining <= 0) throw IOException("model download deadline exceeded")
    return minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
}
private fun checkedAdd(a: Long, b: Long): Long { if (a > Long.MAX_VALUE - b) throw IOException("storage budget overflow"); return a + b }
