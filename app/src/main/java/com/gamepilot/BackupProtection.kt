package com.gamepilot

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** The portable envelope uses its own passphrase, independent of any game
 * credentials and of the non-exportable key securing the recovery journal. */
internal object BackupProtection {
    private val header = "Asterion.Games.Backup.2\n".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()
    private const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    private const val ITERATIONS = 600_000
    val maxBytes get() = LearningArchive.LIMIT + header.size + IV + SALT + TAG

    fun encrypted(bytes: ByteArray) = bytes.size >= header.size && header.indices.all { bytes[it] == header[it] }

    private fun derive(passphrase: CharArray, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(passphrase, salt, ITERATIONS, 256)
        try {
            val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try { SecretKeySpec(encoded,"AES") } finally { encoded.fill(0) }
        } finally { spec.clearPassword() }
    }

    fun seal(plain: ByteArray, passphrase: CharArray): ByteArray {
        require(plain.size in 1..LearningArchive.LIMIT && passphrase.size >= 12)
        val salt=ByteArray(SALT).also(random::nextBytes)
        val iv=ByteArray(IV).also(random::nextBytes)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,derive(passphrase,salt),GCMParameterSpec(TAG*8,iv))
        cipher.updateAAD(header)
        return ByteBuffer.allocate(header.size+SALT+IV+cipher.getOutputSize(plain.size))
            .put(header).put(salt).put(iv).also { cipher.doFinal(ByteBuffer.wrap(plain),it) }.array()
    }

    fun open(bytes: ByteArray, passphrase: CharArray): ByteArray {
        require(encrypted(bytes) && bytes.size in (header.size+SALT+IV+TAG+1)..maxBytes) { "Invalid encrypted backup" }
        val salt=bytes.copyOfRange(header.size,header.size+SALT)
        val offset=header.size+SALT+IV
        val iv=bytes.copyOfRange(offset-IV,offset)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,derive(passphrase,salt),GCMParameterSpec(TAG*8,iv))
        cipher.updateAAD(header)
        return try {
            cipher.doFinal(bytes,offset,bytes.size-offset)
        } catch (_: javax.crypto.BadPaddingException) {
            throw IllegalArgumentException("The passphrase is incorrect or the file is damaged.")
        }
    }
}
