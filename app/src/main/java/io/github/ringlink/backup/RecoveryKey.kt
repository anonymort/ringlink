package io.github.ringlink.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

/** Android Keystore protects the scheduled backup passphrase on this installation only. */
object RecoveryKey {
    private const val ALIAS = "s26.backup.wrap.v1"
    private fun prefs(c: Context) = c.getSharedPreferences("backup-key", Context.MODE_PRIVATE)
    fun configured(c: Context) = prefs(c).contains("wrapped")
    @Synchronized private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }
    fun save(c: Context, pass: String) {
        require(pass.length >= 14)
        val crypt = Cipher.getInstance("AES/GCM/NoPadding")
        crypt.init(Cipher.ENCRYPT_MODE, key())
        val bytes = crypt.iv + crypt.doFinal(pass.toByteArray())
        check(prefs(c).edit().putString("wrapped", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
    }
    fun read(c: Context): CharArray {
        val bytes = Base64.decode(prefs(c).getString("wrapped", null)
            ?: throw BackupException("Set a backup passphrase first."), Base64.NO_WRAP)
        val crypt = Cipher.getInstance("AES/GCM/NoPadding")
        crypt.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val plain = crypt.doFinal(bytes, 12, bytes.size - 12)
        return try { plain.toString(Charsets.UTF_8).toCharArray() } finally { plain.fill(0) }
    }
}
