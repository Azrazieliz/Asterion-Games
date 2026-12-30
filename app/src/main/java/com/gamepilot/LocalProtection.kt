package com.gamepilot

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Independent, non-exportable keys for each class of private documents.
 * Never regenerate a lost key when reading existing data. */
internal object LocalProtection {
    @Synchronized private fun key(alias: String, create: Boolean): SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing=ks.getKey(alias,null) as? SecretKey
        if (existing != null) return existing
        check(create) { "Local encryption key unavailable" }
        return KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }

    fun seal(alias: String, data: ByteArray): ByteArray {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key(alias,true))
        check(cipher.iv.size==12)
        return cipher.iv+cipher.doFinal(data)
    }

    fun open(alias: String, data: ByteArray): ByteArray {
        require(data.size>=28)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(alias,false),GCMParameterSpec(128,data,0,12))
        return cipher.doFinal(data,12,data.size-12)
    }
}
