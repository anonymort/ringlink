package io.github.ringlink.backup

import java.io.*
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Only open the destination with BackupFile after doFinal authenticates the entire archive. */
object SecureArchive {
    private val magic = "RLS26v01".toByteArray()
    private val random = SecureRandom()
    private fun cipher(password: CharArray, header: ByteArray, mode: Int): Cipher {
        val p = PBEKeySpec(password, header.copyOfRange(8, 24), 600_000, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(p).encoded }
            finally { p.clearPassword() }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header, 24, 12))
            updateAAD(header)
            key.fill(0)
        }
    }

    fun transfer(src: InputStream, dst: OutputStream, password: CharArray, encrypt: Boolean) {
        val header = ByteArray(36)
        if (encrypt) {
            random.nextBytes(header)
            magic.copyInto(header)
            dst.write(header)
        } else {
            DataInputStream(src).readFully(header)
            require(header.copyOf(8).contentEquals(magic)) { "Select an encrypted RingLink backup." }
        }
        val c = cipher(password, header, if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE)
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = src.read(buffer)
            if (n < 0) break
            if (n > 0) c.update(buffer, 0, n)?.let { dst.write(it) }
        }
        dst.write(c.doFinal())
    }
}
