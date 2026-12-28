package com.khimaros.mimic

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// encrypts what Storage saves, with a key that the android keystore has made and never gives
// out, so a copy of the file is worth nothing without this device. aes-gcm also notices any
// change to it. it does not help against whoever can act as this app here (root): they can ask
// the keystore like the app does.
//
// the key needs no unlocked screen, since the server has to start and save without the user.
//
// only Storage uses this, with `saving` held, and off the main thread: the keystore is another
// process, and may be slow. everything throws if it fails. nothing is ever saved, or read, in
// plain text instead.
object Vault {
    private const val STORE = "AndroidKeyStore"
    internal const val ALIAS = "access"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128

    private const val FIELD_IV = "iv"
    private const val FIELD_DATA = "data"

    // what the key was used for: nothing else that it may encrypt one day passes for this.
    private val PURPOSE = "mimic access.json".toByteArray(Charsets.UTF_8)

    // replace: nothing that can still be read needs the old key, so if that does not work, a new
    // one takes its place. without it, that is an error. a key that is not there is made.
    fun seal(plain: ByteArray, replace: Boolean): JSONObject = try {
        encrypt(existing() ?: generate(), plain)
    } catch (e: Exception) {
        if (!replace) throw e
        encrypt(generate(), plain)
    }

    // throws if the key is gone, or is another one, or if anything was changed. it never makes a
    // key: that would only hide that the old one is lost.
    fun open(sealed: JSONObject): ByteArray {
        val key = checkNotNull(existing()) { "the key is gone" }
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes(sealed, FIELD_IV)))
        cipher.updateAAD(PURPOSE)
        return cipher.doFinal(bytes(sealed, FIELD_DATA))
    }

    // the keystore draws the iv, a new one each time.
    private fun encrypt(key: SecretKey, plain: ByteArray): JSONObject {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(PURPOSE)
        val data = cipher.doFinal(plain)
        return JSONObject().put(FIELD_IV, text(cipher.iv)).put(FIELD_DATA, text(data))
    }

    // null only if there is none.
    private fun existing(): SecretKey? =
        KeyStore.getInstance(STORE).apply { load(null) }.getKey(ALIAS, null) as SecretKey?

    // takes the place of one that is there.
    private fun generate(): SecretKey {
        val use = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(ALIAS, use)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec) }.generateKey()
    }

    private fun text(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun bytes(o: JSONObject, field: String): ByteArray = Base64.decode(o.getString(field), Base64.NO_WRAP)
}
