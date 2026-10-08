package com.whisperbook.app.engine.speech

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.*

internal enum class CloudProvider(val id: String, val label: String, val model: String, val pricingUrl: String) {
    OPENAI("openai", "OpenAI", "gpt-4o-mini-tts-2025-12-15", "https://developers.openai.com/api/docs/pricing"),
    GEMINI("gemini", "Gemini", "gemini-3.1-flash-tts-preview", "https://ai.google.dev/gemini-api/docs/pricing"),
}
internal interface CloudSettings {
    fun key(provider: CloudProvider): String?
    fun enabled(provider: CloudProvider): Boolean
    fun recordAttempt(provider: CloudProvider, characters: Int)
    fun recordAudio(provider: CloudProvider, durationMs: Long)
}

/** Keys are only decrypted in memory; the encrypted file is outside all Android backup domains. */
internal class CloudCredentials(context: Context) : CloudSettings {
    private val root = File(context.noBackupFilesDir, "whisperbook/cloud").apply { mkdirs() }
    private val alias = "${context.packageName}.narration-keys-v1"
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun secretKey(): SecretKey = (store.getKey(alias, null) as? SecretKey) ?: run {
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized override fun key(provider: CloudProvider): String? {
        val file = File(root, "${provider.id}.key")
        if (!file.isFile) return null
        return runCatching {
            val pieces = file.readText().split(':')
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.getDecoder().decode(pieces[0])))
            cipher.updateAAD(provider.id.toByteArray())
            String(cipher.doFinal(Base64.getDecoder().decode(pieces[1])), Charsets.UTF_8)
        }.getOrNull()
    }
    @Synchronized fun save(provider: CloudProvider, value: String, consent: Boolean) {
        require(consent) { "Confirm text sharing and provider charges before enabling cloud narration." }
        require(value.length in 16..512 && value.all { it.code in 33..126 }) { "Enter a valid API key without spaces." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(provider.id.toByteArray())
        val encoded = Base64.getEncoder().encodeToString(cipher.iv) + ":" + Base64.getEncoder().encodeToString(cipher.doFinal(value.toByteArray()))
        atomicText(File(root, "${provider.id}.key"), encoded)
        atomicText(File(root, "${provider.id}.enabled"), "consent-v1")
    }
    @Synchronized fun disable(provider: CloudProvider, removeKey: Boolean = false) {
        File(root, "${provider.id}.enabled").delete()
        if (removeKey) File(root, "${provider.id}.key").delete()
    }
    @Synchronized override fun enabled(provider: CloudProvider): Boolean = File(root, "${provider.id}.enabled").isFile && key(provider) != null
    @Synchronized override fun recordAttempt(provider: CloudProvider, characters: Int) = updateUsage(provider, characters.toLong(), 0, 1)
    @Synchronized override fun recordAudio(provider: CloudProvider, durationMs: Long) = updateUsage(provider, 0, durationMs, 0)
    @Synchronized fun usage(provider: CloudProvider): Triple<Long, Long, Long> = runCatching {
        val values = File(root, "${provider.id}.usage").readText().split(',').map(String::toLong)
        Triple(values[0], values[1], values[2])
    }.getOrDefault(Triple(0, 0, 0))
    private fun updateUsage(provider: CloudProvider, characters: Long, duration: Long, attempts: Long) {
        val old = usage(provider)
        atomicText(File(root, "${provider.id}.usage"), "${old.first + characters},${old.second + duration},${old.third + attempts}")
    }
}
