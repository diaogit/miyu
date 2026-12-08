package app.e2ee.chat

import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

/**
 * Seals the local vault with an AES-256-GCM key that lives in the Android
 * Keystore and never leaves it. The key is non-exportable, so a filesystem dump
 * (adb backup, rooted read, cloud sync) yields ciphertext only.
 */
class Sealing(private val alias: String = "e2ee_vault_v1") {

    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: generate(store)
    }

    private fun generate(store: KeyStore): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey().also { generated ->
            // KeyGenerator already persisted it; keep the reference only.
            check(store.containsAlias(alias)) { "keystore entry missing after generation" }
            check(generated.encoded == null) { "keystore key must not be exportable" }
        }
    }

    fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The key was created with setRandomizedEncryptionRequired(true), so the
        // keystore insists on generating the IV itself and rejects a caller
        // supplied one. Read it back after init and prefix it to the blob.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: throw IllegalStateException("keystore returned no IV")
        return iv + cipher.doFinal(plain)
    }

    fun open(sealed: ByteArray): ByteArray {
        require(sealed.size > IV_BYTES) { "sealed blob too short" }
        val iv = sealed.copyOfRange(0, IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    fun read(file: File): ByteArray? =
        if (file.exists() && file.length() > 0) open(file.readBytes()) else null

    fun write(file: File, plain: ByteArray) {
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeBytes(seal(plain))
        if (!temp.renameTo(file)) {
            file.writeBytes(temp.readBytes())
            temp.delete()
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
