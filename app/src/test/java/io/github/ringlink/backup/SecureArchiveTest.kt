package io.github.ringlink.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException

class SecureArchiveTest {
    private fun convert(bytes: ByteArray, encrypt: Boolean, secret: String = "synthetic 123456789") =
        ByteArrayOutputStream().also { SecureArchive.transfer(bytes.inputStream(), it, secret.toCharArray(), encrypt) }.toByteArray()

    @Test fun encryptedArchiveRoundTripWithFreshSaltAndNonce() {
        val bytes = ByteArray(141234) { it.toByte() }
        val saved = convert(bytes, true)
        assertFalse(saved.contentEquals(convert(bytes,true)))
        assertArrayEquals(bytes, convert(saved,false))
    }

    @Test fun rejectWrongPasswordTruncationAndCorruption() {
        val saved = convert("test data".toByteArray(), true)
        assertThrows(GeneralSecurityException::class.java) { convert(saved, false, "another-password") }
        assertThrows(GeneralSecurityException::class.java) { convert(saved.copyOf(saved.size-1),false) }
        saved[36] = (saved[36].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { convert(saved, false) }
        assertThrows(IllegalArgumentException::class.java) { convert(ByteArray(40),false) }
    }
}
