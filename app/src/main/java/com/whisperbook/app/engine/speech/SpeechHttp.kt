package com.whisperbook.app.engine.speech

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal data class SpeechHttpRequest(val url: String, val body: ByteArray? = null, val headers: Map<String, String> = emptyMap()) {
    override fun toString() = "SpeechHttpRequest(redacted)"
}
internal data class SpeechHttpResponse(val status: Int, val bytes: ByteArray, val retryAfterSeconds: Long? = null)
internal fun interface SpeechTransport {
    suspend fun execute(request: SpeechHttpRequest): SpeechHttpResponse
}

internal fun requireHttps(value: String): URI {
    val uri = runCatching { URI(value) }.getOrElse { error("Enter a valid HTTPS link.") }
    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null) {
        "Use an HTTPS link without a password or fragment."
    }
    require(value.length <= 4096) { "This link is too long." }
    return uri
}

internal interface ModelPackDownloads {
    suspend fun download(url: String, target: File, expectedBytes: Long, progress: (Long) -> Unit)
}

/** No cookies, shared keys, request logging, automatic POST retries or insecure redirects. */
internal class SpeechHttp : SpeechTransport, ModelPackDownloads {
    override suspend fun execute(request: SpeechHttpRequest): SpeechHttpResponse = connection(request, false) { c ->
        val status = c.responseCode
        val output = ByteArrayOutputStream()
        val stream = if (status in 200..299) c.inputStream else c.errorStream
        stream?.use { input ->
            val buffer = ByteArray(16 * 1024)
            val ceiling = if (status in 200..299) MAX_RESPONSE_BYTES else 16 * 1024
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= ceiling) { "The speech service response is too large." }
                output.write(buffer, 0, count)
            }
        }
        SpeechHttpResponse(status, output.toByteArray(), c.getHeaderField("Retry-After")?.toLongOrNull())
    }

    suspend fun manifest(url: String): String = connection(SpeechHttpRequest(url), true) { c ->
        check(c.responseCode == 200) { "Could not download the model description. Check the link." }
        c.inputStream.use { input ->
            val bytes = input.readBytesLimited(ModelPack.MAX_MANIFEST_BYTES)
            bytes.toString(Charsets.UTF_8)
        }
    }

    override suspend fun download(url: String, target: File, expectedBytes: Long, progress: (Long) -> Unit) {
        require(expectedBytes in 1..ModelPack.MAX_PACK_BYTES)
        val offset = target.length().takeIf { it in 1 until expectedBytes } ?: 0L
        if (target.length() == expectedBytes) { progress(expectedBytes); return }
        val headers = if (offset > 0) mapOf("Range" to "bytes=$offset-") else emptyMap()
        connection(SpeechHttpRequest(url, headers = headers), true) { c ->
            val status = c.responseCode
            check(status == 200 || status == 206) { "Download interrupted. Check your connection and try Resume." }
            val append = status == 206 && offset > 0
            if (status == 206) {
                val range = c.getHeaderField("Content-Range").orEmpty()
                check(range == "bytes $offset-${expectedBytes - 1}/$expectedBytes") { "The download server returned an invalid resume range." }
            }
            var total = if (append) offset else 0L
            if (c.contentLengthLong >= 0) check(c.contentLengthLong == expectedBytes - total) { "The model download size changed." }
            target.parentFile?.mkdirs()
            FileOutputStream(target, append).use { output ->
                c.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= expectedBytes) { "The model download exceeds its declared size." }
                        output.write(buffer, 0, count)
                        progress(total)
                    }
                }
                output.fd.sync()
            }
            check(total == expectedBytes) { "Download interrupted. Tap Resume to continue." }
        }
    }

    private suspend fun <T> connection(request: SpeechHttpRequest, redirects: Boolean, read: (HttpURLConnection) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val active = AtomicReference<HttpURLConnection?>()
            val future = executor.submit {
                try {
                    var url = requireHttps(request.url).toURL()
                    var result: T? = null
                    for (hop in 0..5) {
                        if (!continuation.isActive) return@submit
                        val c = url.openConnection() as HttpURLConnection
                        active.set(c)
                        try {
                            c.connectTimeout = 20_000
                            c.readTimeout = 90_000
                            c.instanceFollowRedirects = false
                            c.setRequestProperty("Accept-Encoding", "identity")
                            request.headers.forEach { (key, value) -> c.setRequestProperty(key, value) }
                            if (request.body != null) {
                                c.requestMethod = "POST"
                                c.doOutput = true
                                c.setRequestProperty("Content-Type", "application/json")
                                c.setFixedLengthStreamingMode(request.body.size)
                                c.outputStream.use { it.write(request.body) }
                            }
                            if (c.responseCode in setOf(301, 302, 303, 307, 308)) {
                                check(redirects && request.body == null && hop < 5) { "The server returned an unsupported redirect." }
                                url = requireHttps(URL(url, c.getHeaderField("Location")).toString()).toURL()
                                continue
                            }
                            result = read(c)
                            break
                        } finally { c.disconnect(); active.compareAndSet(c, null) }
                    }
                    @Suppress("UNCHECKED_CAST")
                    if (continuation.isActive) continuation.resume(result as T)
                } catch (_: java.io.IOException) {
                    if (continuation.isActive) continuation.resumeWithException(SpeechNetworkException())
                } catch (failure: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(failure)
                }
            }
            continuation.invokeOnCancellation { active.getAndSet(null)?.disconnect(); future.cancel(true) }
        }

    private companion object {
        val executor = Executors.newFixedThreadPool(6) { task -> Thread(task, "WhisperbookNetwork").apply { isDaemon = true } }
        const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024
    }
}
internal class SpeechNetworkException : java.io.IOException("Connection interrupted. Check your network and try again. No automatic paid retry was made.")
internal fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        require(output.size() + count <= limit) { "The model description is too large." }
        output.write(buffer, 0, count)
    }
}
