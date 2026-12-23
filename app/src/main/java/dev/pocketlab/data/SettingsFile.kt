package dev.pocketlab.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Settings export: the whole config (clusters, tokens, SSH keys, snippets) as a file encrypted with a
 * passphrase the person chooses, so it can be kept anywhere and restored on another phone. The phone's
 * own store is locked to its hardware and can't be moved; this is the way out.
 *
 * Format: JSON with PBKDF2-HMAC-SHA256 parameters and AES-256-GCM ciphertext. The header (format,
 * version, KDF settings) is bound into the ciphertext as associated data, so it can't be altered to
 * weaken the key derivation without the file failing to open.
 */
object SettingsFile {
    const val FORMAT = "pocketlab-settings"
    const val MIN_PASSPHRASE = 10
    private const val ITERATIONS = 600_000
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val pretty = Json { prettyPrint = true }

    @Serializable
    private data class Envelope(
        val format: String,
        val version: Int,
        val kdf: String,
        val iterations: Int,
        val salt: String,
        val iv: String,
        val data: String,
    )

    class WrongPassphrase : Exception("Wrong passphrase, or the file was changed")
    class NotASettingsFile(why: String) : Exception(why)

    fun export(config: AppConfig, passphrase: CharArray, random: SecureRandom = SecureRandom()): String {
        require(passphrase.size >= MIN_PASSPHRASE) { "Passphrase too short" }
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val head = Envelope(FORMAT, 1, "PBKDF2WithHmacSHA256", ITERATIONS, b64(salt), b64(iv), "")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(passphrase, salt, ITERATIONS), GCMParameterSpec(128, iv))
        c.updateAAD(aad(head))
        val data = c.doFinal(json.encodeToString(AppConfig.serializer(), config).toByteArray(Charsets.UTF_8))
        return pretty.encodeToString(Envelope.serializer(), head.copy(data = b64(data)))
    }

    fun import(text: String, passphrase: CharArray): AppConfig {
        val env = try { json.decodeFromString(Envelope.serializer(), text) }
            catch (e: Exception) { throw NotASettingsFile("This isn't a Pocketlab settings file") }
        if (env.format != FORMAT) throw NotASettingsFile("This isn't a Pocketlab settings file")
        if (env.version != 1) throw NotASettingsFile("Made by a newer Pocketlab: update the app first")
        if (env.kdf != "PBKDF2WithHmacSHA256" || env.iterations !in 100_000..10_000_000) throw NotASettingsFile("Unsupported file settings")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        val plain = try {
            c.init(Cipher.DECRYPT_MODE, key(passphrase, unb64(env.salt), env.iterations), GCMParameterSpec(128, unb64(env.iv)))
            c.updateAAD(aad(env.copy(data = "")))
            c.doFinal(unb64(env.data))
        } catch (e: AEADBadTagException) { throw WrongPassphrase() }
          catch (e: IllegalArgumentException) { throw NotASettingsFile("The file is damaged") }
        return json.decodeFromString(AppConfig.serializer(), plain.toString(Charsets.UTF_8))
    }

    /** One line saying what a settings file holds, before it replaces anything. */
    fun summary(c: AppConfig) = listOf(
        c.clusters.size to "Proxmox cluster", c.hosts.size to "SSH host", c.keys.size to "SSH key", c.snippets.size to "snippet",
    ).joinToString(" · ") { (n, what) -> "$n $what" + if (n == 1) "" else "s" }

    private fun key(pass: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(pass, salt, iterations, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }

    private fun aad(head: Envelope) = "${head.format}|${head.version}|${head.kdf}|${head.iterations}|${head.salt}|${head.iv}".toByteArray()
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String) = Base64.getDecoder().decode(s)
}
