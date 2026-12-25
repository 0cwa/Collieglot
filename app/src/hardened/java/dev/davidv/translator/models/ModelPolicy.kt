package dev.davidv.translator.models

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.util.Locale

// Each object is decoded directly, rather than through JsonObject, which drops duplicate keys.
private class ObjectReader(
  name: String,
  private val fields: List<Pair<String, KSerializer<*>>>,
  private val optionalFields: Set<String> = emptySet(),
) : KSerializer<Map<String, Any>> {
  override val descriptor: SerialDescriptor =
    buildClassSerialDescriptor(name) {
      fields.forEach { (name, serializer) -> element(name, serializer.descriptor) }
    }

  override fun serialize(
    encoder: Encoder,
    value: Map<String, Any>,
  ): Unit = error("read only")

  override fun deserialize(decoder: Decoder): Map<String, Any> =
    decoder.decodeStructure(descriptor) {
      val result = mutableMapOf<String, Any>()
      while (true) {
        val index = decodeElementIndex(descriptor)
        if (index == CompositeDecoder.DECODE_DONE) break
        if (index !in fields.indices) throw SerializationException("unknown field")
        val (name, serializer) = fields[index]
        if (result.containsKey(name)) throw SerializationException("duplicate field: $name")
        result[name] = decodeSerializableElement(descriptor, index, serializer) ?: throw SerializationException("null field")
      }
      val requiredCount = fields.count { (name, _) -> name !in optionalFields }
      val presentRequired = fields.count { (name, _) -> name !in optionalFields && result.containsKey(name) }
      if (presentRequired != requiredCount) throw SerializationException("missing field")
      result
    }
}

private val primitive = JsonPrimitive.serializer()

private fun obj(
  name: String,
  vararg fields: Pair<String, KSerializer<*>>,
  optional: Set<String> = emptySet(),
) = ObjectReader(name, fields.toList(), optional)

private val blobReader = obj("Blob", "sha256" to primitive, "length" to primitive)
private val assetReader =
  obj(
    "Asset", "id" to primitive, "role" to primitive, "encoding" to primitive,
    "url" to primitive, "wire" to blobReader, "installed" to blobReader, "license" to primitive, "provenance" to primitive,
  )
private val speechAssetReader =
  obj(
    "SpeechAsset",
    "id" to primitive,
    "role" to primitive,
    "installPath" to primitive,
    "encoding" to primitive,
    "url" to primitive,
    "wire" to blobReader,
    "installed" to blobReader,
    "license" to primitive,
    "provenance" to primitive,
  )
private val packReader =
  obj(
    "Pack",
    "id" to primitive,
    "source" to primitive,
    "target" to primitive,
    "engine" to primitive,
    "assets" to ListSerializer(assetReader),
  )
private val policyReader =
  obj(
    "Policy",
    "version" to primitive,
    "packs" to ListSerializer(packReader),
    "speech" to ListSerializer(speechAssetReader),
    optional = setOf("speech"),
  )

internal data class ModelCommitment(val sha256: String, val length: Long)

internal data class ModelAsset(
  val id: String,
  val role: String,
  val encoding: String,
  val url: String,
  val wire: ModelCommitment,
  val installed: ModelCommitment,
)

internal data class SpeechAsset(
  val id: String,
  val role: String,
  val installPath: String,
  val encoding: String,
  val url: String,
  val wire: ModelCommitment,
  val installed: ModelCommitment,
)

internal data class ModelPack(val id: String, val source: String, val target: String, val engine: String, val assets: List<ModelAsset>)

internal class ModelPolicy private constructor(
  private val packs: Map<String, ModelPack>,
  private val speechById: Map<String, SpeechAsset> = emptyMap(),
) {
  private val speechByPath: Map<String, SpeechAsset> = speechById.values.associateBy { it.installPath }

  fun resolve(id: String): ModelPack = packs[id] ?: throw IllegalArgumentException("unapproved pack")

  fun approvedPacks(): List<ModelPack> = packs.values.toList()

  fun approvedSpeech(): List<SpeechAsset> = speechById.values.toList()

  fun resolveSpeech(id: String): SpeechAsset? = speechById[id]

  fun resolveSpeechByPath(installPath: String): SpeechAsset? = speechByPath[installPath]

  companion object {
    // Caller must supply only the APK-bundled asset; never use downloaded policy data.
    internal fun parseBundled(text: String): ModelPolicy {
      val root = Json { ignoreUnknownKeys = false }.decodeFromString(policyReader, text)
      require(root.number("version") == 1L)
      val packIds = mutableSetOf<String>()
      val assetIds = mutableSetOf<String>()
      val directions = mutableSetOf<Pair<String, String>>()
      val urls = mutableMapOf<String, Triple<ModelCommitment, String, ModelCommitment>>()
      val digestLengths = mutableMapOf<String, Long>()
      val decoded = mutableMapOf<Pair<ModelCommitment, String>, ModelCommitment>()
      val packs =
        root.objects("packs").map { pack ->
          val id = pack.id("id")
          val source = pack.language("source")
          val target = pack.language("target")
          require(packIds.add(id) && source != target && directions.add(source to target))
          require(pack.string("engine") == "slimt-intgemm-alpha-v1")
          val roles = mutableSetOf<String>()
          val assets =
            pack.objects("assets").map { asset ->
              val assetId = asset.id("id")
              val role = asset.string("role")
              require(
                assetIds.add(assetId) && role in setOf("model", "shortlist", "vocabulary", "source-vocabulary", "target-vocabulary") && roles.add(role),
              )
              val encoding = asset.string("encoding")
              require(encoding in setOf("gzip", "raw"))
              val wire = asset.objectValue("wire").commitment()
              val installed = asset.objectValue("installed").commitment()
              require(encoding != "raw" || wire == installed)
              require(encoding != "gzip" || wire.length >= 20)
              for (blob in listOf(wire, installed)) {
                val previous = digestLengths[blob.sha256]
                require(previous == null || previous == blob.length)
                digestLengths[blob.sha256] = blob.length
              }
              val previousOutput = decoded[wire to encoding]
              require(previousOutput == null || previousOutput == installed)
              decoded[wire to encoding] = installed
              val url = asset.string("url")
              val uri = URI(url)
              require(uri.toASCIIString() == url && approvedModelOrigin(uri))
              val license = asset.string("license")
              val provenance = asset.string("provenance")
              if (uri.rawAuthority == "storage.googleapis.com") {
                require(license == "MPL-2.0" && provenance == "mozilla-archive-e7957fc")
                val query = uri.rawQuery ?: throw IllegalArgumentException("missing generation")
                require(query.matches(Regex("generation=[1-9][0-9]{0,18}")) && query.substringAfter('=').toLong() > 0)
              } else {
                require(encoding == "gzip" && license == "NOASSERTION" && provenance in mirrorProvenance)
              }
              val commitment = Triple(wire, encoding, installed)
              val prior = urls[url]
              require(prior == null || prior == commitment)
              urls[url] = commitment
              ModelAsset(assetId, role, encoding, url, wire, installed)
            }
          require(
            roles == setOf("model", "shortlist", "vocabulary") ||
              roles == setOf("model", "shortlist", "source-vocabulary", "target-vocabulary"),
          )
          ModelPack(id, source, target, pack.string("engine"), assets)
        }
      val speechIds = mutableSetOf<String>()
      val speechPaths = mutableSetOf<String>()
      val speechAssets =
        if (root.containsKey("speech")) {
          root.objects("speech").map { asset ->
            val speechId = asset.id("id")
            val role = asset.string("role")
            val installPath = asset.string("installPath")
            require(speechIds.add(speechId) && speechPaths.add(installPath))
            require(role in setOf("model", "vad", "languageIdentifier"))
            val encoding = asset.string("encoding")
            require(encoding == "gzip")
            val wire = asset.objectValue("wire").commitment()
            val installed = asset.objectValue("installed").commitment()
            require(wire.length >= 20)
            for (blob in listOf(wire, installed)) {
              val previous = digestLengths[blob.sha256]
              require(previous == null || previous == blob.length)
              digestLengths[blob.sha256] = blob.length
            }
            val previousOutput = decoded[wire to encoding]
            require(previousOutput == null || previousOutput == installed)
            decoded[wire to encoding] = installed
            val url = asset.string("url")
            val uri = URI(url)
            require(uri.toASCIIString() == url && approvedSpeechOrigin(uri, role, installPath))
            val expectedLicense = if (role == "vad") "MIT" else "GPL-3.0-or-later"
            require(asset.string("license") == expectedLicense && asset.string("provenance") == SPEECH_PROVENANCE)
            val commitment = Triple(wire, encoding, installed)
            val prior = urls[url]
            require(prior == null || prior == commitment)
            urls[url] = commitment
            SpeechAsset(speechId, role, installPath, encoding, url, wire, installed)
          }
        } else {
          emptyList()
        }
      return ModelPolicy(packs.associateBy { it.id }, speechAssets.associateBy { it.id })
    }
  }
}

private fun Map<String, Any>.string(key: String): String =
  (getValue(key) as JsonPrimitive).let {
    require(it.isString)
    it.content
  }

private fun Map<String, Any>.number(key: String): Long =
  (getValue(key) as JsonPrimitive).let {
    require(!it.isString && it.content.matches(Regex("[1-9][0-9]*")))
    it.content.toLong()
  }

@Suppress("UNCHECKED_CAST")
private fun Map<String, Any>.objectValue(key: String) = getValue(key) as Map<String, Any>

@Suppress("UNCHECKED_CAST")
private fun Map<String, Any>.objects(key: String) = getValue(key) as List<Map<String, Any>>

private fun Map<String, Any>.id(key: String) =
  string(key).also {
    require(it.length <= 80 && it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")))
  }

private fun Map<String, Any>.language(key: String) = string(key).also { require(canonicalModelLanguage(it)) }

private fun Map<String, Any>.commitment(): ModelCommitment {
  val hash = string("sha256")
  val length = number("length")
  require(hash.matches(Regex("[0-9a-f]{64}")) && length <= Int.MAX_VALUE)
  return ModelCommitment(hash, length)
}

private val languageTag = Regex("[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?(-([a-z0-9]{5,8}|[0-9][a-z0-9]{3}))*")
private val obsoleteTags = setOf("iw", "in", "ji", "und")

internal fun canonicalModelLanguage(tag: String): Boolean =
  tag.length in 2..35 && tag.substringBefore('-') !in obsoleteTags &&
    languageTag.matches(tag) && Locale.forLanguageTag(tag).toLanguageTag() == tag

private val modelObjectPath = Regex("/[A-Za-z0-9._/-]+")
private val mirrorModelPath = Regex("/translation/1/models/[a-z_]+-[a-z_]+/[A-Za-z0-9._/-]+\\.gz")
private val speechModelInstallPath = Regex("bin/asr/tinyasr/[a-z0-9-]+\\.tzf")
private val speechModelUrlPath = Regex("/asr/1/tinyasr/[a-z0-9-]+\\.tzf\\.gz")
private const val SPEECH_PROVENANCE = "dkaraush-tinyasr-39021c5"
private val mirrorProvenance =
  setOf(
    "offline-translator-gcs-models",
    "offline-translator-upstream-previous",
    "offline-translator-custom-models",
  )

internal fun approvedModelOrigin(uri: URI): Boolean {
  val path = uri.rawPath ?: return false
  if (uri.scheme != "https" || uri.rawFragment != null || !modelObjectPath.matches(path) ||
    path.substring(1).split('/').any { it.isEmpty() || it == "." || it == ".." }
  ) {
    return false
  }
  return when (uri.rawAuthority) {
    "storage.googleapis.com" -> path.startsWith("/moz-fx-translations-data--303e-prod-translations-data/models/")
    "offline-translator.davidv.dev" -> uri.rawQuery == null && mirrorModelPath.matches(path)
    else -> false
  }
}

internal fun approvedSpeechOrigin(
  uri: URI,
  role: String,
  installPath: String,
): Boolean {
  val path = uri.rawPath ?: return false
  if (uri.scheme != "https" || uri.rawAuthority != "offline-translator.davidv.dev" ||
    uri.rawQuery != null || uri.rawFragment != null ||
    path.substring(1).split('/').any { it.isEmpty() || it == "." || it == ".." }
  ) {
    return false
  }
  return when (role) {
    "model" ->
      speechModelInstallPath.matches(installPath) &&
        speechModelUrlPath.matches(path) &&
        installPath.substringAfterLast('/') + ".gz" == path.substringAfterLast('/')
    "vad" -> installPath == "bin/asr/silero_vad.onnx" && path == "/support/1/silero_vad.onnx.gz"
    "languageIdentifier" -> installPath == "bin/asr/tinylid.bin" && path == "/support/1/tinylid.bin.gz"
    else -> false
  }
}

internal fun approvedSpeechUrl(uri: URI): Boolean {
  val path = uri.rawPath ?: return false
  if (uri.scheme != "https" || uri.rawAuthority != "offline-translator.davidv.dev" ||
    uri.rawQuery != null || uri.rawFragment != null ||
    path.substring(1).split('/').any { it.isEmpty() || it == "." || it == ".." }
  ) {
    return false
  }
  return speechModelUrlPath.matches(path) || path == "/support/1/silero_vad.onnx.gz" || path == "/support/1/tinylid.bin.gz"
}
