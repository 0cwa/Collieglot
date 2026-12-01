package dev.davidv.translator.models

import java.net.URI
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
import kotlinx.serialization.json.jsonPrimitive

/* Each object is decoded directly, rather than through JsonObject, which drops duplicate keys. */
private class ObjectReader(name: String, private val fields: List<Pair<String, KSerializer<*>>>) : KSerializer<Map<String, Any>> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor(name) {
        fields.forEach { (name, serializer) -> element(name, serializer.descriptor) }
    }
    override fun serialize(encoder: Encoder, value: Map<String, Any>): Unit = error("read only")
    override fun deserialize(decoder: Decoder): Map<String, Any> = decoder.decodeStructure(descriptor) {
        val result = mutableMapOf<String, Any>()
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            if (index !in fields.indices) throw SerializationException("unknown field")
            val (name, serializer) = fields[index]
            if (result.containsKey(name)) throw SerializationException("duplicate field: $name")
            result[name] = decodeSerializableElement(descriptor, index, serializer) ?: throw SerializationException("null field")
        }
        if (result.size != fields.size) throw SerializationException("missing field")
        result
    }
}

private val primitive = JsonPrimitive.serializer()
private fun obj(name: String, vararg fields: Pair<String, KSerializer<*>>) = ObjectReader(name, fields.toList())
private val blobReader = obj("Blob", "sha256" to primitive, "length" to primitive)
private val assetReader = obj("Asset", "id" to primitive, "role" to primitive, "encoding" to primitive,
    "url" to primitive, "wire" to blobReader, "installed" to blobReader, "license" to primitive, "provenance" to primitive)
private val packReader = obj("Pack", "id" to primitive, "source" to primitive, "target" to primitive,
    "engine" to primitive, "assets" to ListSerializer(assetReader))
private val policyReader = obj("Policy", "version" to primitive, "packs" to ListSerializer(packReader))

internal data class ModelCommitment(val sha256: String, val length: Long)
internal data class ModelAsset(val id: String, val role: String, val encoding: String, val url: String,
    val wire: ModelCommitment, val installed: ModelCommitment)
internal data class ModelPack(val id: String, val source: String, val target: String, val engine: String, val assets: List<ModelAsset>)
internal class ModelPolicy private constructor(private val packs: Map<String, ModelPack>) {
    fun resolve(id: String): ModelPack = packs[id] ?: throw IllegalArgumentException("unapproved pack")
    fun approvedPacks(): List<ModelPack> = packs.values.toList()

    companion object {
        /* Caller must supply only the APK-bundled asset; never use downloaded policy data. */
        internal fun parseBundled(text: String): ModelPolicy {
            val root = Json { ignoreUnknownKeys = false }.decodeFromString(policyReader, text)
            require(root.number("version") == 1L)
            val packIds = mutableSetOf<String>(); val assetIds = mutableSetOf<String>()
            val directions = mutableSetOf<Pair<String, String>>()
            val urls = mutableMapOf<String, Triple<ModelCommitment, String, ModelCommitment>>()
            val digestLengths = mutableMapOf<String, Long>()
            val decoded = mutableMapOf<Pair<ModelCommitment, String>, ModelCommitment>()
            val packs = root.objects("packs").map { pack ->
                val id = pack.id("id"); val source = pack.id("source"); val target = pack.id("target")
                require(packIds.add(id) && source != target && directions.add(source to target))
                require(pack.string("engine") == "slimt-intgemm-alpha-v1")
                val roles = mutableSetOf<String>()
                val assets = pack.objects("assets").map { asset ->
                    val assetId = asset.id("id"); val role = asset.string("role")
                    require(assetIds.add(assetId) && role in setOf("model", "shortlist", "vocabulary") && roles.add(role))
                    val encoding = asset.string("encoding"); require(encoding in setOf("gzip", "raw"))
                    val wire = asset.objectValue("wire").commitment(); val installed = asset.objectValue("installed").commitment()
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
                    val url = asset.string("url"); validateUrl(url)
                    val commitment = Triple(wire, encoding, installed)
                    val prior = urls[url]
                    require(prior == null || prior == commitment)
                    urls[url] = commitment
                    require(asset.string("license") == "MPL-2.0" && asset.string("provenance") == "mozilla-archive-e7957fc")
                    ModelAsset(assetId, role, encoding, url, wire, installed)
                }
                require(roles == setOf("model", "shortlist", "vocabulary"))
                ModelPack(id, source, target, pack.string("engine"), assets)
            }
            return ModelPolicy(packs.associateBy { it.id })
        }
    }
}
private fun Map<String, Any>.string(key: String): String = (getValue(key) as JsonPrimitive).let { require(it.isString); it.content }
private fun Map<String, Any>.number(key: String): Long = (getValue(key) as JsonPrimitive).let {
    require(!it.isString && it.content.matches(Regex("[1-9][0-9]*"))); it.content.toLong()
}
@Suppress("UNCHECKED_CAST")
private fun Map<String, Any>.objectValue(key: String) = getValue(key) as Map<String, Any>
@Suppress("UNCHECKED_CAST")
private fun Map<String, Any>.objects(key: String) = getValue(key) as List<Map<String, Any>>
private fun Map<String, Any>.id(key: String) = string(key).also { require(it.length <= 80 && it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*"))) }
private fun Map<String, Any>.commitment(): ModelCommitment {
    val hash = string("sha256"); val length = number("length")
    require(hash.matches(Regex("[0-9a-f]{64}")) && length <= Int.MAX_VALUE)
    return ModelCommitment(hash, length)
}
private fun validateUrl(url: String) {
    val uri = URI(url)
    require(uri.toASCIIString() == url && uri.scheme == "https" && uri.rawAuthority == "storage.googleapis.com" && uri.rawFragment == null)
    val path = uri.rawPath ?: throw IllegalArgumentException("missing path")
    require(path.startsWith("/moz-fx-translations-data--303e-prod-translations-data/models/") && path.matches(Regex("/[A-Za-z0-9._/-]+")))
    require(path.substring(1).split('/').none { it.isEmpty() || it == "." || it == ".." })
    val query = uri.rawQuery ?: throw IllegalArgumentException("missing generation")
    require(query.matches(Regex("generation=[1-9][0-9]{0,18}")))
    require(query.substringAfter('=').toLong() > 0)
}
