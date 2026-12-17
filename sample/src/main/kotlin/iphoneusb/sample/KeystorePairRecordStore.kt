package iphoneusb.sample

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import iphoneusb.PairRecord
import iphoneusb.PairRecordStore
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keeps pair records encrypted with a key that never leaves the Android Keystore. */
class KeystorePairRecordStore(context: Context) : PairRecordStore {
    private val preferences = context.getSharedPreferences("pair_records", Context.MODE_PRIVATE)

    /** A record that can no longer be decrypted counts as missing, so the iPhone is asked again. */
    override fun load(udid: String): PairRecord? {
        val sealed = Base64.decode(preferences.getString(udid, null) ?: return null, Base64.NO_WRAP)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            PairRecord.deserialize(String(cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)))
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    override fun save(udid: String, record: PairRecord) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(record.serialize().toByteArray())
        preferences.edit().putString(udid, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    override fun forget(udid: String) = preferences.edit().remove(udid).apply()

    private fun key(): SecretKey {
        val keystore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keystore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "pair_records"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
