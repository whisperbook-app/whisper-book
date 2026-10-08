package com.whisperbook.app.engine.speech

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** Immutable version directories; incomplete data is never visible as an installed model. */
internal class ModelPackInstaller(
    private val root: File,
    private val http: ModelPackDownloads,
    private val storageLimitBytes: () -> Long = { 2L * 1024 * 1024 * 1024 },
    private val verifyRuntime: suspend (ModelPack, File) -> Unit,
) {
    private val gate = Mutex()
    fun directory(pack: ModelPack) = File(root, "installed/${pack.key}")
    fun installed(pack: ModelPack): Boolean = File(directory(pack), ".ready").isFile
    fun retainedManifests(): List<File> = File(root, "descriptions").listFiles().orEmpty().filter { it.extension == "json" }
    fun remember(pack: ModelPack) {
        val dir = File(root, "descriptions").apply { mkdirs() }
        atomicText(File(dir, "${pack.key}.json"), pack.json)
    }
    fun pending(pack: ModelPack): Boolean = File(root, "downloads/${pack.key}").isDirectory

    suspend fun install(pack: ModelPack, progress: (String, Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        gate.withLock {
            remember(pack)
            if (installed(pack)) return@withLock
            root.mkdirs()
            val used = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val downloads = File(root, "downloads/${pack.key}").apply { mkdirs() }
            val staged = File(root, "staging/${pack.key}")
            // Only disposable staging is cleared; partial downloads and old installed versions survive.
            staged.deleteRecursively()
            val remainingDownload = (pack.downloadBytes - downloads.walkTopDown().filter { it.isFile }.sumOf { it.length() }).coerceAtLeast(0)
            val required = remainingDownload + pack.installedBytes + 16L * 1024 * 1024
            check(required <= root.usableSpace && used + required <= storageLimitBytes()) {
                "There is not enough space for this model. Remove a downloaded model or free storage, then Resume."
            }
            staged.mkdirs()
            try {
                if (pack.archive != null) {
                    val archive = File(downloads, "archive.part")
                    http.download(pack.archive.url, archive, pack.archive.bytes) { done -> progress("Downloading", done, pack.downloadBytes) }
                    currentCoroutineContext().ensureActive()
                    if (sha256(archive) != pack.archive.sha256) {
                        archive.delete()
                        error("The download failed its integrity check. Retry to download a fresh copy.")
                    }
                    progress("Checking model files", pack.downloadBytes, pack.downloadBytes)
                    extract(pack, archive, staged)
                } else {
                    var completed = 0L
                    for (file in pack.files) {
                        currentCoroutineContext().ensureActive()
                        val partial = File(downloads, "${file.sha256}.part")
                        http.download(requireNotNull(file.url), partial, file.bytes) { done -> progress("Downloading", completed + done, pack.downloadBytes) }
                        if (sha256(partial) != file.sha256) { partial.delete(); error("A model file failed its integrity check. Retry the download.") }
                        safePackFile(staged, file.path).also { it.parentFile?.mkdirs(); partial.copyTo(it, overwrite = true) }
                        completed += file.bytes
                    }
                }
                validateFiles(pack, staged)
                progress("Testing the offline voice", pack.downloadBytes, pack.downloadBytes)
                verifyRuntime(pack, staged)
                currentCoroutineContext().ensureActive()
                atomicText(File(staged, ".ready"), pack.fingerprint)
                val target = directory(pack)
                target.parentFile?.mkdirs()
                // Same filesystem atomic publication. Never overwrite an installed version.
                Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                downloads.deleteRecursively()
            } finally { staged.deleteRecursively() }
        }
    }

    suspend fun remove(pack: ModelPack) = withContext(Dispatchers.IO) {
        gate.withLock {
            directory(pack).deleteRecursively()
            File(root, "downloads/${pack.key}").deleteRecursively()
            File(root, "staging/${pack.key}").deleteRecursively()
            // Keep tiny descriptors so cached books still resolve this exact voice after removal.
        }
    }

    internal suspend fun validateFiles(pack: ModelPack, directory: File) {
        for (file in pack.files) {
            currentCoroutineContext().ensureActive()
            val actual = safePackFile(directory, file.path)
            check(actual.isFile && actual.length() == file.bytes && sha256(actual) == file.sha256) { "The model has a missing, damaged or changed file." }
        }
    }

    internal suspend fun extract(pack: ModelPack, archiveFile: File, destination: File) {
        val archive = requireNotNull(pack.archive)
        val declared = pack.files.associateBy { it.path }
        val seen = hashSetOf<String>()
        var entries = 0
        suspend fun entry(name: String, directory: Boolean, regular: Boolean, size: Long, input: InputStream) {
            currentCoroutineContext().ensureActive()
            check(++entries <= 4096) { "The archive contains too many entries." }
            val clean = name.removeSuffix("/")
            safePackPath(clean)
            check(clean == archive.root || clean.startsWith(archive.root + "/")) { "The archive contains an unexpected path." }
            check(directory || regular) { "Links and special files are not allowed in model packs." }
            if (directory) return
            val relative = clean.removePrefix(archive.root + "/")
            val expected = declared[relative] ?: error("The archive contains an undeclared file.")
            check(seen.add(relative)) { "The archive contains a duplicate file." }
            check(size < 0 || size == expected.bytes) { "The archive file size does not match its description." }
            val target = safePackFile(destination, relative)
            target.parentFile?.mkdirs()
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= expected.bytes) { "The archive expands beyond its declared size." }
                    output.write(buffer, 0, count)
                }
                check(total == expected.bytes) { "The model archive is incomplete." }
                output.fd.sync()
            }
        }
        archiveFile.inputStream().buffered().use { raw ->
            if (archive.format == "tar.bz2") {
                TarArchiveInputStream(BZip2CompressorInputStream(raw)).use { tar ->
                    while (true) {
                        val next = tar.nextEntry ?: break
                        entry(next.name, next.isDirectory, next.isFile && !next.isSymbolicLink && !next.isLink, next.size, tar)
                    }
                }
            } else {
                ZipArchiveInputStream(raw).use { zip ->
                    while (true) {
                        val next = zip.nextEntry ?: break
                        check(zip.canReadEntryData(next)) { "Encrypted or unsupported archives cannot be installed." }
                        entry(next.name, next.isDirectory, !next.isUnixSymlink && (next.unixMode == 0 || next.unixMode and 0xF000 == 0x8000), next.size, zip)
                    }
                }
            }
        }
        check(seen == declared.keys) { "The archive is missing required model files." }
    }
}

internal fun atomicText(target: File, value: String) {
    target.parentFile?.mkdirs()
    val temporary = File(target.parentFile, ".${target.name}.tmp")
    FileOutputStream(temporary).use { it.write(value.toByteArray()); it.fd.sync() }
    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
