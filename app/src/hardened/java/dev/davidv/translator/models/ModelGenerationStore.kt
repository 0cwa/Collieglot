package dev.davidv.translator.models

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** Process-local authority. All users of a private store must go through this object. */
internal object ModelGenerationStore {
  @ConsistentCopyVisibility
  internal data class Selection internal constructor(val packId: String, val generation: String, val policyDigest: String)

  /** Unrelated catalog entries must not invalidate an installed pack. */
  internal fun packStamp(pack: ModelPack): String =
    hex(
      MessageDigest.getInstance("SHA-256")
        .digest("${pack.source}\n${pack.target}\n${generationId(pack)}".toByteArray(Charsets.UTF_8)),
    )

  internal fun matchesPack(
    selection: Selection,
    pack: ModelPack,
  ): Boolean = selection.packId == pack.id && selection.generation.startsWith(generationId(pack) + "-")

  private val published = ConcurrentHashMap<String, Selection>()
  private val leases = mutableMapOf<String, Int>()
  private val initialized = mutableSetOf<String>()
  private val cleanupErrors = mutableMapOf<String, IOException>()
  internal var publishFault: (String) -> Unit = {}
  internal var listDirectory: (File) -> Array<File>? = { it.listFiles() }

  @Synchronized fun startup(root: File) {
    prepare(root)
    if (root.absolutePath !in initialized) {
      collect(root)
      publishSelection(root, readRecord(root)?.first)
      initialized.add(root.absolutePath)
    }
  }

  /** Lock-free selection only; it does not attest that model bytes are valid. */
  fun selection(root: File): Selection? = published[root.absolutePath]

  /** Use the previously verified installation only while its active record and files are present. */
  fun hasReadableGeneration(
    root: File,
    selected: Selection,
    pack: ModelPack,
  ): Boolean =
    try {
      val record = readRecord(root)?.first
      if (record == listOf(selected.packId, selected.generation, selected.policyDigest)) {
        val directory = File(root, selected.generation)
        requireGenerationDirectory(directory, pack)
        pack.assets.forEach { requireGenerationFile(File(directory, it.role), it) }
        true
      } else {
        false
      }
    } catch (_: IOException) {
      false
    }

  /** A failed request must not withdraw a replacement published after it was admitted. */
  fun forgetUnavailableSelection(
    root: File,
    selected: Selection,
  ) {
    published.remove(root.absolutePath, selected)
  }

  private fun publishSelection(
    root: File,
    record: List<String>?,
  ) {
    if (record == null) {
      published.remove(root.absolutePath)
    } else {
      published[root.absolutePath] = Selection(record[0], record[1], record[2])
    }
  }

  @Synchronized fun takeCleanupError(root: File): IOException? = cleanupErrors.remove(root.absolutePath)

  private fun collectAfterCommit(root: File) {
    try {
      collect(root)
    } catch (error: IOException) {
      cleanupErrors[root.absolutePath] = error
    }
  }

  private fun releaseStagedAfterCommit(
    root: File,
    stage: QuarantinedPack,
  ) {
    try {
      stage.releaseStagedWireFiles()
    } catch (error: IOException) {
      cleanupErrors[root.absolutePath] = error
    }
  }

  internal class Lease internal constructor(
    val pack: ModelPack,
    private val directory: File,
    private val key: String,
    private val root: File,
  ) : Closeable {
    private var closed = false

    fun file(role: String): File =
      synchronized(ModelGenerationStore) {
        check(!closed)
        require(pack.assets.any { it.role == role })
        File(directory, role)
      }

    override fun close() =
      synchronized(ModelGenerationStore) {
        if (!closed) {
          closed = true
          val count = leases.getValue(key) - 1
          if (count == 0) leases.remove(key) else leases[key] = count
          if (count == 0) collectAfterCommit(root)
        }
      }
  }

  /** Takes ownership only after the directory move succeeds. */
  @Synchronized fun activate(
    root: File,
    stage: QuarantinedPack,
    policy: ModelPolicy,
    policyDigest: String,
    engine: String,
    commit: ((() -> Unit) -> Unit) = { it() },
    cancelled: () -> Boolean = { false },
  ) {
    requireDigest(policyDigest)
    val pack = policy.resolve(stage.pack.id)
    require(pack == stage.pack && pack.engine == engine) { "pack is no longer approved or compatible" }
    startup(root)
    checkCancelled(cancelled)
    val pending = File(root, "pending-${UUID.randomUUID()}")
    stage.moveTo(pending)
    var failure: Throwable? = null
    try {
      checkCancelled(cancelled)
      verify(pending, pack, cancelled)
      val id = generationId(pack) + "-" + UUID.randomUUID().toString()
      val generation = File(root, id)
      if (!pending.renameTo(generation)) throw IOException("cannot publish generation")
      publishFault("generation")
      val state = readRecord(root)
      if (File(root, "active").exists() && state == null) throw IOException("invalid activation record")
      val retained =
        listOfNotNull(state?.first, state?.second).firstOrNull {
          approved(root, it, policy, policyDigest, engine, cancelled)
        }
      publishRecord(root, listOf(pack.id, id, policyDigest), retained, cancelled, commit)
      collectAfterCommit(root)
      releaseStagedAfterCommit(root, stage)
    } catch (error: Throwable) {
      failure = error
      try {
        collect(root)
      } catch (cleanup: Throwable) {
        error.addSuppressed(cleanup)
      }
      throw error
    } finally {
      try {
        if (pending.exists()) deleteOwned(pending)
      } catch (cleanup: Throwable) {
        if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
      }
    }
  }

  @Synchronized fun lease(
    root: File,
    packId: String,
    policy: ModelPolicy,
    policyDigest: String,
    engine: String,
  ): Lease? {
    return leaseExpected(root, packId, policy, policyDigest, engine, null) { false }
  }

  /** Revalidates the exact selected generation under the store lock, on the worker. */
  @Synchronized fun leaseExpected(
    root: File,
    packId: String,
    policy: ModelPolicy,
    policyDigest: String,
    engine: String,
    expected: Selection?,
    cancelled: () -> Boolean,
  ): Lease? {
    checkCancelled(cancelled)
    requireDigest(policyDigest)
    if (root.exists()) startup(root)
    val record = readRecord(root)?.first ?: return null
    if (expected != null && expected != Selection(record[0], record[1], record[2])) return null
    if (record[0] != packId || record[2] != policyDigest) return null
    val pack =
      try {
        policy.resolve(record[0])
      } catch (_: IllegalArgumentException) {
        return null
      }
    if (pack.engine != engine || !record[1].startsWith(generationId(pack) + "-")) return null
    val directory = File(root, record[1])
    verify(directory, pack, cancelled)
    val key = directory.canonicalPath
    leases[key] = (leases[key] ?: 0) + 1
    return Lease(pack, directory, key, root)
  }

  @Synchronized fun remove(root: File) {
    if (!root.exists()) {
      published.remove(root.absolutePath)
      return
    }
    requirePlainDirectory(root)
    val record = File(root, "active")
    if (record.exists() && !record.delete()) throw IOException("cannot remove activation")
    published.remove(root.absolutePath)
    collectAfterCommit(root)
  }

  @Synchronized fun rollback(
    root: File,
    packId: String,
    policy: ModelPolicy,
    policyDigest: String,
    engine: String,
  ): Boolean {
    requireDigest(policyDigest)
    val state = readRecord(root) ?: return false
    val record = state.second ?: return false
    val pack =
      try {
        policy.resolve(packId)
      } catch (_: IllegalArgumentException) {
        return false
      }
    if (record[0] != packId || record[2] != policyDigest || pack.engine != engine ||
      !record[1].startsWith(generationId(pack) + "-")
    ) {
      return false
    }
    verify(File(root, record[1]), pack)
    val retained = state.first.takeIf { approved(root, it, policy, policyDigest, engine) }
    publishRecord(root, record, retained)
    collectAfterCommit(root)
    return true
  }

  /** Call only when no acquisition is in progress; retained stages remain caller-owned. */
  @Synchronized fun collect(root: File) {
    if (!root.exists()) return
    requirePlainDirectory(root)
    val state = readRecord(root)
    if (File(root, "active").exists() && state == null) throw IOException("invalid activation record")
    val active = setOfNotNull(state?.first?.get(1), state?.second?.get(1))
    val children = listDirectory(root) ?: throw IOException("cannot list generation store")
    children.forEach { file ->
      if ((file.name.startsWith("pending-") || file.name.matches(Regex("[0-9a-f]{64}-[0-9a-f-]{36}"))) &&
        file.name !in active && !leases.containsKey(file.absolutePath)
      ) {
        deleteOwned(file)
      }
      if (file.name.startsWith("activation-") && !file.delete()) throw IOException("cannot remove incomplete activation")
    }
  }

  private fun prepare(root: File) {
    if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create generation store")
    requirePlainDirectory(root)
  }

  private fun publishRecord(
    root: File,
    selected: List<String>,
    retained: List<String>?,
    cancelled: () -> Boolean = { false },
    commit: ((() -> Unit) -> Unit) = { it() },
  ) {
    val temporary = File(root, "activation-${UUID.randomUUID()}")
    var failure: Throwable? = null
    try {
      temporary.outputStream().use { out ->
        val fields = selected + (retained ?: listOf("-", "-", "-"))
        out.write(fields.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
        out.fd.sync()
      }
      publishFault("record")
      commit {
        checkCancelled(cancelled)
        if (!temporary.renameTo(File(root, "active"))) throw IOException("cannot publish activation")
        publishSelection(root, selected)
      }
    } catch (error: Throwable) {
      failure = error
      throw error
    } finally {
      if (temporary.exists() && !temporary.delete()) {
        val cleanup = IOException("cannot remove incomplete activation")
        if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
      }
    }
  }

  private fun readRecord(root: File): Pair<List<String>, List<String>?>? {
    val file = File(root, "active")
    if (!root.exists()) return null
    requirePlainDirectory(root)
    if (!file.isFile || file.absoluteFile != file.canonicalFile || file.length() > 512) return null
    val bytes =
      file.inputStream().use { input ->
        val buffer = ByteArray(513)
        var count = 0
        while (count < buffer.size) {
          val n = input.read(buffer, count, buffer.size - count)
          if (n < 0) break
          if (n > 0) count += n
        }
        if (count > 512) return null
        buffer.copyOf(count)
      }
    val fields = bytes.toString(Charsets.UTF_8).split('\n')
    if (fields.size != 7 || fields[6] != "") return null

    fun valid(record: List<String>) =
      record[0].length <= 80 && record[0].matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) &&
        record[1].matches(Regex("[0-9a-f]{64}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) &&
        record[2].matches(Regex("[0-9a-f]{64}"))
    val selected = fields.subList(0, 3)
    val retained = fields.subList(3, 6)
    if (!valid(selected) || (retained != listOf("-", "-", "-") && !valid(retained))) return null
    return selected to retained.takeUnless { it == listOf("-", "-", "-") }
  }

  private fun requireDigest(value: String) {
    require(value.matches(Regex("[0-9a-f]{64}")))
  }

  private fun generationId(pack: ModelPack): String {
    val data =
      buildString {
        append(pack.id).append('\n').append(pack.engine).append('\n')
        pack.assets.sortedBy {
          it.role
        }.forEach { append(it.role).append(' ').append(it.installed.length).append(' ').append(it.installed.sha256).append('\n') }
      }
    return hex(MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8)))
  }

  private fun approved(
    root: File,
    record: List<String>,
    policy: ModelPolicy,
    policyDigest: String,
    engine: String,
    cancelled: () -> Boolean = { false },
  ): Boolean {
    if (record[2] != policyDigest) return false
    val pack =
      try {
        policy.resolve(record[0])
      } catch (_: IllegalArgumentException) {
        return false
      }
    if (pack.engine != engine ||
      !record[1].startsWith(generationId(pack) + "-")
    ) {
      return false
    }
    return try {
      verify(File(root, record[1]), pack, cancelled)
      true
    } catch (_: IOException) {
      false
    }
  }

  private fun checkCancelled(cancelled: () -> Boolean) {
    if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("model activation cancelled")
  }

  private fun requireGenerationDirectory(
    directory: File,
    pack: ModelPack,
  ) {
    requirePlainDirectory(directory)
    if (directory.list()?.toSet() != pack.assets.map { it.role }.toSet()) throw IOException("incomplete generation")
  }

  private fun requireGenerationFile(
    file: File,
    asset: ModelAsset,
  ) {
    if (file.absoluteFile != file.canonicalFile || !file.isFile || !file.canRead() || file.length() != asset.installed.length) {
      throw IOException("invalid generation file")
    }
  }

  private fun verify(
    directory: File,
    pack: ModelPack,
    cancelled: () -> Boolean = { false },
  ) {
    requireGenerationDirectory(directory, pack)
    for (asset in pack.assets) {
      checkCancelled(cancelled)
      val file = File(directory, asset.role)
      requireGenerationFile(file, asset)
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        var count = 0L
        while (true) {
          checkCancelled(cancelled)
          val n = input.read(buffer)
          if (n < 0) break
          count += n
          if (count > asset.installed.length) throw IOException("generation length exceeded")
          digest.update(buffer, 0, n)
        }
        if (count != asset.installed.length) throw IOException("invalid generation length")
      }
      if (hex(digest.digest()) != asset.installed.sha256) throw IOException("invalid generation digest")
    }
  }

  private fun requirePlainDirectory(file: File) {
    if (file.absoluteFile != file.canonicalFile || !file.isDirectory) throw IOException("unsafe directory")
  }

  private fun deleteOwned(file: File) {
    if (file.absoluteFile == file.canonicalFile && file.isDirectory) {
      val children = file.listFiles() ?: throw IOException("cannot list owned directory")
      children.forEach { deleteOwned(it) }
    }
    if (!file.delete()) throw IOException("cannot remove owned entry")
  }

  private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
