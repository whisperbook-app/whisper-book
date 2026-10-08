package com.whisperbook.app.engine.speech

import com.whisperbook.app.domain.model.VoiceDescriptor
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.*

internal data class PackFile(val path: String, val bytes: Long, val sha256: String, val url: String?)
internal data class PackArchive(val url: String, val bytes: Long, val sha256: String, val format: String, val root: String)
internal data class PackVoice(val id: String, val name: String, val speaker: Int)
internal data class ModelPack(
    val id: String, val name: String, val version: String, val engine: String, val runtimeVersion: String,
    val sampleRate: Int, val languages: Set<String>, val license: String, val provenance: String,
    val files: List<PackFile>, val voices: List<PackVoice>, val resources: Map<String, String>,
    val archive: PackArchive?, val json: String, val fingerprint: String,
) {
    val key: String get() = "$id-$fingerprint"
    val installedBytes: Long get() = files.sumOf { it.bytes }
    val downloadBytes: Long get() = archive?.bytes ?: installedBytes
    val cacheVersion: String get() = "$engine/$runtimeVersion/$id/$version/$fingerprint/pcm44100-v1"
    fun descriptors(available: Boolean): List<VoiceDescriptor> = voices.map { voice ->
        VoiceDescriptor(
            id = "pack:$key:${voice.id}", displayName = voice.name, speakerIndex = voice.speaker,
            localeTag = languages.first(), embedded = false, engineId = engine, modelId = key,
            modelVersion = cacheVersion, languages = languages, available = available,
            sourceLabel = "$name · Offline",
        )
    }
    companion object {
        const val MAX_MANIFEST_BYTES = 1024 * 1024
        const val MAX_PACK_BYTES = 1024L * 1024 * 1024
        const val RUNTIME = "sherpa-onnx-1.13.4"
        fun parse(raw: String, appVersionCode: Int): ModelPack {
            require(raw.toByteArray().size <= MAX_MANIFEST_BYTES) { "The model description is too large." }
            val j = Json.parseToJsonElement(raw).jsonObject
            require(j.int("schemaVersion") == 1) { "This model pack format needs a newer Whisperbook." }
            require(j.int("minAppVersionCode") <= appVersionCode) { "Update Whisperbook to install this model." }
            val id = j.string("id").safeIdentifier()
            val version = j.string("version").safeIdentifier()
            val engine = j.string("engine")
            require(engine == "sherpa-kitten") { "This model needs an engine Whisperbook does not support yet. A random checkpoint cannot be installed." }
            require(j.string("runtimeVersion") == RUNTIME) { "This model requires a different speech runtime. Update Whisperbook or use a compatible pack." }
            val files = j.getValue("files").jsonArray.map { node -> node.jsonObject.let { f ->
                PackFile(safePackPath(f.string("path")), f.long("bytes"), f.string("sha256").validHash(), f["url"]?.jsonPrimitive?.content?.also(::requireHttps))
            } }
            require(files.size in 1..2048 && files.map { it.path.lowercase() }.distinct().size == files.size) { "The pack has missing or duplicate files." }
            require(files.all { it.bytes in 1..MAX_PACK_BYTES } && files.sumOf { it.bytes } <= MAX_PACK_BYTES) { "This model pack is too large." }
            val resources = j.getValue("resources").jsonObject.mapValues { safePackPath(it.value.jsonPrimitive.content) }
            require(resources.keys == setOf("model", "voices", "tokens", "phonemizer")) { "The pack must describe its model, voices, tokens and phonemizer resources." }
            for (role in listOf("model", "voices", "tokens")) require(files.any { it.path == resources[role] }) { "A required model resource is missing." }
            require(resources.getValue("model").endsWith(".onnx")) { "Use a compatible ONNX model pack." }
            require(files.any { it.path.startsWith(resources.getValue("phonemizer") + "/") }) { "Phonemizer resources are missing." }
            val languages = j.getValue("languages").jsonArray.map { it.jsonPrimitive.content }.toSet()
            require(languages == setOf("en")) { "This Kitten engine currently supports English packs only." }
            require(j.int("sampleRate") == 24_000) { "This Kitten pack must produce 24 kHz audio." }
            val voices = j.getValue("voices").jsonArray.map { node -> node.jsonObject.let { v ->
                PackVoice(v.string("id").safeIdentifier(), v.string("name").limitedText(), v.int("speaker"))
            } }
            require(voices.size in 1..64 && voices.map { it.id }.distinct().size == voices.size && voices.all { it.speaker in 0..63 }) { "The model voice list is invalid." }
            val archive = j["archive"]?.jsonObject?.let { a ->
                PackArchive(a.string("url").also(::requireHttps), a.long("bytes"), a.string("sha256").validHash(), a.string("format"), safePackPath(a.string("root")))
            }
            if (archive != null) require(archive.bytes in 1..MAX_PACK_BYTES && archive.format in setOf("zip", "tar.bz2")) { "Use a ZIP or tar.bz2 model pack within the storage limit." }
            else require(files.all { it.url != null }) { "Every model file needs an HTTPS download link." }
            val license = j.string("license").limitedText()
            val provenance = j.string("provenance").also(::requireHttps)
            // Fingerprint the semantic JSON; formatting is irrelevant, content is immutable.
            val fingerprint = sha256(canonical(j).toByteArray())
            return ModelPack(id, j.string("name").limitedText(), version, engine, RUNTIME, 24_000,
                languages, license, provenance, files, voices, resources, archive, raw, fingerprint)
        }
    }
}
internal fun safePackPath(value: String): String {
    require(value.length in 1..240 && value.none { it.code < 32 } && '\\' !in value && ':' !in value && !value.startsWith('/')) { "The pack contains an unsafe file path." }
    require(value.split('/').none { it.isBlank() || it == "." || it == ".." }) { "The pack contains an unsafe file path." }
    require(value.substringAfterLast('.').lowercase() !in setOf("so", "dll", "dylib", "dex", "apk", "jar", "class", "py", "sh", "js", "exe")) { "Model packs must contain data only, never executable code." }
    return value
}
internal fun safePackFile(root: File, path: String): File = File(root, safePackPath(path)).also {
    require(it.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "The pack contains an unsafe file path." }
}
private fun String.safeIdentifier(): String = also { require(matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}"))) { "Invalid model or voice identity." } }
private fun String.limitedText(): String = also { require(length in 1..240 && none { it.code < 32 }) { "Invalid model description." } }
private fun String.validHash(): String = also { require(matches(Regex("[0-9a-f]{64}"))) { "Every model file needs a SHA-256 integrity hash." } }
internal fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.int(key: String): Int = getValue(key).jsonPrimitive.int
internal fun JsonObject.long(key: String): Long = getValue(key).jsonPrimitive.long
internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input -> val buffer = ByteArray(64 * 1024); while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) } }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
private fun canonical(node: JsonElement): String = when (node) {
    is JsonObject -> node.toSortedMap().entries.joinToString(",", "{", "}") { JsonPrimitive(it.key).toString() + ":" + canonical(it.value) }
    is JsonArray -> node.joinToString(",", "[", "]") { canonical(it) }
    else -> node.toString()
}
