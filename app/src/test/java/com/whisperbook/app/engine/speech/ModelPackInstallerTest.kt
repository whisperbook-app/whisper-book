package com.whisperbook.app.engine.speech

import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelPackInstallerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val contents = linkedMapOf("model.onnx" to "model", "voices.bin" to "voices", "tokens.txt" to "tokens", "espeak/en" to "phonemes")
    private fun pack(archive: JsonObject? = null, change: (MutableMap<String, JsonElement>) -> Unit = {}): ModelPack {
        val node = buildJsonObject {
            put("schemaVersion", 1); put("minAppVersionCode", 8); put("id", "test-model"); put("name", "Test model")
            put("version", "1"); put("engine", "sherpa-kitten"); put("runtimeVersion", ModelPack.RUNTIME)
            put("sampleRate", 24000); putJsonArray("languages") { add("en") }
            put("license", "Apache-2.0"); put("provenance", "https://example.invalid/model")
            putJsonObject("resources") { put("model", "model.onnx"); put("voices", "voices.bin"); put("tokens", "tokens.txt"); put("phonemizer", "espeak") }
            putJsonArray("voices") { addJsonObject { put("id", "a"); put("name", "Alice"); put("speaker", 0) } }
            putJsonArray("files") { contents.forEach { (path, value) -> addJsonObject {
                put("path", path); put("bytes", value.length); put("sha256", sha256(value.toByteArray())); put("url", "https://example.invalid/$path")
            } } }
            if (archive != null) put("archive", archive)
        }.toMutableMap().apply(change)
        return ModelPack.parse(JsonObject(node).toString(), 8)
    }
    private fun downloads(interrupt: Boolean = false) = object : ModelPackDownloads {
        var failed = false
        override suspend fun download(url: String, target: File, expectedBytes: Long, progress: (Long) -> Unit) {
            val text = contents.getValue(url.removePrefix("https://example.invalid/"))
            if (interrupt && !failed) { failed = true; target.writeText(text.take(2)); throw IOException("Interrupted") }
            val offset = target.length().toInt()
            assertEquals(text.take(offset), if (target.exists()) target.readText() else "")
            target.appendText(text.drop(offset)); progress(target.length())
        }
    }
    @Test fun interruptedInstallResumesAfterRestartAndRemovalKeepsDescriptorsAndAudio() = runTest {
        val root = temporary.newFolder("models")
        val audio = File(temporary.root, "book.wav").apply { writeText("saved audio") }
        val pack = pack()
        val downloader = downloads(interrupt = true)
        var verified = 0
        var installer = ModelPackInstaller(root, downloader) { _, _ -> verified++ }
        assertTrue(runCatching { installer.install(pack) { _, _, _ -> } }.isFailure)
        assertFalse(installer.installed(pack)); assertTrue(installer.pending(pack)); assertEquals(0, verified)
        installer = ModelPackInstaller(root, downloader) { _, directory -> assertTrue(File(directory, "model.onnx").isFile); verified++ }
        installer.install(pack) { _, _, _ -> }
        assertTrue(installer.installed(pack)); assertEquals(1, verified)
        assertFalse(installer.pending(pack)); assertEquals(1, installer.retainedManifests().size)
        installer.remove(pack)
        assertFalse(installer.installed(pack)); assertEquals("saved audio", audio.readText())
        assertEquals(1, installer.retainedManifests().size)
    }
    @Test fun cancellationNeverPublishesPartialModel() = runTest {
        val root = temporary.newFolder()
        val started = CompletableDeferred<Unit>()
        val installer = ModelPackInstaller(root, object : ModelPackDownloads {
            override suspend fun download(url: String, target: File, expectedBytes: Long, progress: (Long) -> Unit) {
                target.writeText("mo"); started.complete(Unit); awaitCancellation()
            }
        }) { _, _ -> fail("Cancelled files reached the runtime") }
        val pack = pack()
        val job = launch { installer.install(pack) { _, _, _ -> } }
        started.await(); job.cancelAndJoin()
        assertTrue(installer.pending(pack)); assertFalse(installer.installed(pack))
    }
    @Test fun storageBudgetIsCheckedBeforeDownloading() = runTest {
        val installer = ModelPackInstaller(temporary.newFolder(), object : ModelPackDownloads {
            override suspend fun download(url: String, target: File, expectedBytes: Long, progress: (Long) -> Unit) { fail("Download started") }
        }, storageLimitBytes = { 0 }) { _, _ -> }
        assertTrue(runCatching { installer.install(pack()) { _, _, _ -> } }.exceptionOrNull()?.message.orEmpty().contains("space"))
    }
    @Test fun corruptFileCannotReachNativeRuntime() = runTest {
        val installer = ModelPackInstaller(temporary.newFolder(), object : ModelPackDownloads {
            override suspend fun download(url: String, target: File, expectedBytes: Long, progress: (Long) -> Unit) { target.writeText("wrong") }
        }) { _, _ -> fail("Corrupt model reached runtime") }
        val pack = pack()
        assertTrue(runCatching { installer.install(pack) { _, _, _ -> } }.isFailure)
        assertFalse(installer.installed(pack))
    }
    @Test fun rejectsPathTraversalInArchive() = runTest {
        val zip = temporary.newFile("attack.zip")
        ZipOutputStream(zip.outputStream()).use { it.putNextEntry(ZipEntry("model/../../escape")); it.write(byteArrayOf(1)); it.closeEntry() }
        val pack = pack(buildJsonObject { put("url", "https://example.invalid/archive"); put("bytes", zip.length()); put("sha256", sha256(zip)); put("format", "zip"); put("root", "model") })
        val installer = ModelPackInstaller(temporary.newFolder(), downloads()) { _, _ -> }
        assertTrue(runCatching { installer.extract(pack, zip, temporary.newFolder()) }.isFailure)
        assertFalse(File(temporary.root, "escape").exists())
    }
    @Test fun manifestRejectsUnsupportedRuntimeExecutablePathsAndInvalidUrls() {
        for (path in listOf("../weights", "/absolute", "a\\b", "engine.so", "a//b", "a/./b", "a\u0000b")) {
            assertTrue(path, runCatching { safePackPath(path) }.isFailure)
        }
        for (url in listOf("http://example.com/m", "file:///model", "https://key:secret@example.com/m", "https://example.com/m#fragment")) {
            assertTrue(runCatching { requireHttps(url) }.isFailure)
        }
        assertTrue(runCatching { pack { it["runtimeVersion"] = JsonPrimitive("other") } }.isFailure)
        assertTrue(runCatching { pack { it["engine"] = JsonPrimitive("unknown") } }.isFailure)
        assertTrue(runCatching { pack { it["minAppVersionCode"] = JsonPrimitive(999) } }.isFailure)
        assertTrue(runCatching { pack { it["files"] = JsonArray(emptyList()) } }.isFailure)
    }
    @Test fun differentContentCannotReuseSameNamedModelVoiceIdentity() = runTest {
        val installer = ModelPackInstaller(temporary.newFolder(), downloads()) { _, _ -> }
        val first = pack()
        installer.install(first) { _, _, _ -> }
        contents["model.onnx"] = "other"
        val second = pack()
        installer.install(second) { _, _, _ -> }
        assertEquals(first.engine, second.engine); assertEquals(first.id, second.id); assertEquals(first.version, second.version)
        assertEquals("model", File(installer.directory(first), "model.onnx").readText())
        assertEquals("other", File(installer.directory(second), "model.onnx").readText())
        assertTrue(installer.installed(first)); assertTrue(installer.installed(second))
        fun cacheKey(pack: ModelPack): String {
            val request = com.whisperbook.app.domain.SynthesisRequest("The same book passage.", pack.descriptors(true).first(), 1f, "pending")
            return com.whisperbook.app.engine.audio.AudioCacheKey.forPassage("same-passage", request, "legacy-unused", 44100)
        }
        assertNotEquals(cacheKey(first), cacheKey(second))
        assertNotEquals(first.key, second.key)
        assertNotEquals(first.descriptors(true).first().id, second.descriptors(true).first().id)
        assertEquals(first.key, ModelPack.parse(first.json.replace(",", ",\n"), 8).key)
    }
}
