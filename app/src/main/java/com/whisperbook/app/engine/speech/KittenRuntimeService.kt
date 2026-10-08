package com.whisperbook.app.engine.speech

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import com.k2fsa.sherpa.onnx.OfflineTts
import com.whisperbook.app.BuildConfig
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.engine.audio.Pcm16WavWriter
import com.whisperbook.app.engine.tts.readPcm16Wav
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Private secondary process: a bad native model cannot terminate the reader. */
class KittenRuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = Mutex()
    private var active: Pair<String, OfflineTts>? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == GENERATE) {
            val reply = message.replyTo
            val data = message.data
            scope.launch {
                gate.withLock {
                    val id = data.getString("id").orEmpty()
                    if (!id.matches(Regex("[a-f0-9-]{36}"))) return@withLock
                    try {
                        val ipc = runtimeIpc(this@KittenRuntimeService)
                        val manifest = File(ipc, "$id.json")
                        check(manifest.length() <= ModelPack.MAX_MANIFEST_BYTES)
                        val pack = ModelPack.parse(manifest.readText(), BuildConfig.VERSION_CODE)
                        val root = File(requireNotNull(data.getString("root"))).canonicalFile
                        val models = File(noBackupFilesDir, "whisperbook/model-packs").canonicalFile
                        check(root == File(models, "installed/${pack.key}") || root == File(models, "staging/${pack.key}"))
                        val identity = root.path
                        if (active?.first != identity) {
                            active?.second?.release(); active = null
                            active = identity to createKittenRuntime(pack, root)
                        }
                        val voice = pack.descriptors(true).first { it.id == data.getString("voice") }
                        val text = data.getString("text").orEmpty()
                        val speed = data.getFloat("speed")
                        check(text.isNotBlank() && text.length <= 240 && speed in 0.5f..2f)
                        val audio = generateKitten(requireNotNull(active).second, pack,
                            SynthesisRequest(text, voice, speed, id))
                        Pcm16WavWriter.writeAtomic(File(ipc, "$id.wav"), audio.pcm16, audio.sampleRate)
                        reply.send(Message.obtain(null, GENERATED).apply { obj = null; this.data = Bundle().apply { putString("id", id) } })
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (_: Throwable) {
                        // Native exceptions may contain model paths or text; never send/log them.
                        runCatching { reply.send(Message.obtain(null, FAILED).apply { this.data = Bundle().apply { putString("id", id) } }) }
                    }
                }
            }
        }
        true
    })
    override fun onBind(intent: Intent): IBinder = messenger.binder
    override fun onDestroy() {
        scope.cancel()
        // The reader unbinds on cancellation/timeout/close. End ongoing native work immediately;
        // releasing a native runtime concurrently with inference would be unsafe.
        android.os.Process.killProcess(android.os.Process.myPid())
        super.onDestroy()
    }
}

/** One bounded request at a time. No PCM or manifest exceeds Binder's transaction limit. */
internal class KittenRuntimeClient(context: Context) : AutoCloseable {
    private val context = context.applicationContext
    private val gate = Mutex()
    private var connection: ServiceConnection? = null
    private var remote: Messenger? = null
    private var connectedRoot: String? = null
    private var connecting: CompletableDeferred<Messenger>? = null
    private var pending: Pair<String, CompletableDeferred<Unit>>? = null
    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        val request = pending
        if (request != null && message.data.getString("id") == request.first) {
            if (message.what == GENERATED) request.second.complete(Unit)
            else request.second.completeExceptionally(IllegalStateException(MODEL_FAILED))
        }
        true
    })
    private suspend fun connect(): Messenger {
        remote?.let { return it }
        val ready = CompletableDeferred<Messenger>()
        connecting = ready
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                val endpoint = Messenger(binder); remote = endpoint; ready.complete(endpoint)
            }
            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()
            override fun onNullBinding(name: ComponentName) = disconnected()
            private fun disconnected() {
                ready.completeExceptionally(IllegalStateException(MODEL_FAILED))
                pending?.second?.completeExceptionally(IllegalStateException(MODEL_FAILED))
                disconnect()
            }
        }
        connection = binding
        check(context.bindService(Intent(context, KittenRuntimeService::class.java), binding, Context.BIND_AUTO_CREATE)) { MODEL_FAILED }
        return withTimeoutOrNull(15_000) { ready.await() } ?: error(MODEL_FAILED)
    }
    suspend fun generate(pack: ModelPack, root: File, request: SynthesisRequest): SynthesisResult =
        withContext(Dispatchers.Main.immediate) {
            gate.withLock {
                val id = UUID.randomUUID().toString()
                val ipc = runtimeIpc(context)
                val manifest = File(ipc, "$id.json")
                val output = File(ipc, "$id.wav")
                try {
                    withContext(Dispatchers.IO) { atomicText(manifest, pack.json) }
                    if (connectedRoot != null && connectedRoot != root.absolutePath) releaseConnection()
                    val endpoint = connect()
                    connectedRoot = root.absolutePath
                    val done = CompletableDeferred<Unit>(); pending = id to done
                    endpoint.send(Message.obtain(null, GENERATE).apply {
                        replyTo = replies
                        data = Bundle().apply {
                            putString("id", id); putString("root", root.absolutePath)
                            putString("voice", request.voice.id); putString("text", request.text); putFloat("speed", request.speed)
                        }
                    })
                    check(withTimeoutOrNull(120_000) { done.await(); true } == true) { MODEL_FAILED }
                    withContext(Dispatchers.IO) {
                        check(output.length() in 45..(24_000L * 2 * 120 + 44)) { MODEL_FAILED }
                        readPcm16Wav(output)
                    }
                } catch (failure: Throwable) {
                    disconnect()
                    throw failure
                } finally {
                    pending = null
                    withContext(NonCancellable + Dispatchers.IO) { manifest.delete(); output.delete() }
                }
            }
        }
    private fun disconnect() {
        val binding = connection
        connection = null; remote = null; connectedRoot = null
        connecting?.cancel(); connecting = null
        if (binding != null) runCatching { context.unbindService(binding) }
    }
    // eSpeak keeps process-global paths. Wait for process death before moving a tested
    // staging tree or opening another pack, so its phonemizer cannot use a previous pack.
    private suspend fun releaseConnection() {
        val binder = remote?.binder
        if (binder == null) { disconnect(); return }
        val died = CompletableDeferred<Unit>()
        val observer = IBinder.DeathRecipient { died.complete(Unit) }
        try { binder.linkToDeath(observer, 0) } catch (_: RemoteException) { died.complete(Unit) }
        disconnect()
        try { check(withTimeoutOrNull(10_000) { died.await(); true } == true) { MODEL_FAILED } }
        finally { runCatching { binder.unlinkToDeath(observer, 0) } }
    }
    suspend fun unload() = withContext(Dispatchers.Main.immediate) { gate.withLock { releaseConnection() } }
    override fun close() {
        Handler(Looper.getMainLooper()).post {
            pending?.second?.completeExceptionally(CancellationException("Model voice stopped"))
            disconnect()
        }
    }
}
private fun runtimeIpc(context: Context): File = File(context.noBackupFilesDir, "whisperbook/model-ipc").apply { mkdirs() }
private const val GENERATE = 1
private const val GENERATED = 2
private const val FAILED = 3
private const val MODEL_FAILED = "This model could not narrate safely. Restore a compatible model or choose another voice. Completed audio is kept."
