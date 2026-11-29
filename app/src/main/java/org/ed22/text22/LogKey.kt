package org.ed22.text22

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The 32-byte log master key is wrapped by a non-exportable AES key held in the
 * Android Keystore (hardware-backed where the device supports it), so the key
 * file alone is useless off the device.
 */
object LogKey {
    private const val ALIAS = "ed22_log_wrap"
    const val PROTECTION = "android-keystore"

    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    /** Returns the master key, or null if an existing key file can no longer be unwrapped. */
    fun loadOrCreate(dir: File): ByteArray? {
        dir.mkdirs()
        val f = File(dir, "key.bin")
        val wrap = wrapKey()
        if (f.exists()) {
            return try {
                val raw = f.readBytes()
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, wrap, GCMParameterSpec(128, raw.copyOfRange(0, 12)))
                c.doFinal(raw, 12, raw.size - 12)
            } catch (e: Exception) { null }
        }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrap)
        f.writeBytes(c.iv + c.doFinal(key))
        return key
    }
}
