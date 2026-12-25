package com.mysocial.mesh.crypto

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class RestoredIdentity(
    val privateSeed: ByteArray,
    val authorId: String,
    val displayName: String,
    val createdAt: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RestoredIdentity) return false
        return privateSeed.contentEquals(other.privateSeed) &&
            authorId == other.authorId &&
            displayName == other.displayName &&
            createdAt == other.createdAt
    }

    override fun hashCode(): Int {
        var result = privateSeed.contentHashCode()
        result = 31 * result + authorId.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + createdAt.hashCode()
        return result
    }
}

/**
 * Passphrase-protected encrypted backup and restore for an Ed25519 mesh identity.
 * Uses PBKDF2-HMAC-SHA256 (120,000 iterations) to derive a 256-bit AES-GCM key.
 */
object IdentityBackupManager {

    private const val BACKUP_VERSION = 1
    private const val DEFAULT_ITERATIONS = 120_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 1_000_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val MIN_PASSPHRASE_LENGTH = 6

    private val secureRandom = SecureRandom()

    fun exportBackup(
        privateSeed: ByteArray,
        authorId: String,
        displayName: String,
        passphrase: String
    ): Result<String> = runCatching {
        require(privateSeed.size == 32) { "Ed25519 private seed must be 32 bytes" }
        require(passphrase.length >= MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
        }

        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val keyBytes = deriveKey(passphrase, salt, DEFAULT_ITERATIONS)

        val inner = JSONObject().apply {
            put("authorId", authorId)
            put("displayName", displayName)
            put("seedBase64", Base64.getEncoder().encodeToString(privateSeed))
            put("createdAt", System.currentTimeMillis())
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(inner.toString().toByteArray(Charsets.UTF_8))

        JSONObject().apply {
            put("v", BACKUP_VERSION)
            put("kdf", "PBKDF2-HMAC-SHA256")
            put("iter", DEFAULT_ITERATIONS)
            put("salt", Base64.getEncoder().encodeToString(salt))
            put("iv", Base64.getEncoder().encodeToString(iv))
            put("ct", Base64.getEncoder().encodeToString(ciphertext))
        }.toString()
    }

    fun importBackup(
        backupJson: String,
        passphrase: String
    ): Result<RestoredIdentity> = runCatching {
        require(backupJson.isNotBlank()) { "Backup data is empty" }
        require(passphrase.isNotEmpty()) { "Passphrase is required" }

        val env = JSONObject(backupJson.trim())
        val version = env.getInt("v")
        require(version == BACKUP_VERSION) { "Unsupported backup version: $version" }

        val iterations = env.getInt("iter")
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "Invalid KDF iteration count: $iterations"
        }

        val salt = Base64.getDecoder().decode(env.getString("salt"))
        val iv = Base64.getDecoder().decode(env.getString("iv"))
        val ciphertext = Base64.getDecoder().decode(env.getString("ct"))
        require(salt.size == SALT_BYTES) { "Invalid backup salt length" }
        require(iv.size == IV_BYTES) { "Invalid backup IV length" }

        val keyBytes = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val plainBytes = try {
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            throw IllegalArgumentException("Incorrect passphrase or corrupted backup", e)
        }

        val inner = JSONObject(String(plainBytes, Charsets.UTF_8))
        val seed = Base64.getDecoder().decode(inner.getString("seedBase64"))
        require(seed.size == 32) { "Restored seed must be 32 bytes" }

        val claimedAuthorId = inner.getString("authorId")
        val derivedAuthorId = CryptoManager.formatAuthorId(
            Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        )
        require(derivedAuthorId == claimedAuthorId) {
            "Backup identity integrity check failed"
        }

        RestoredIdentity(
            privateSeed = seed,
            authorId = derivedAuthorId,
            displayName = inner.optString("displayName", ""),
            createdAt = inner.optLong("createdAt", 0L)
        )
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BITS)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
