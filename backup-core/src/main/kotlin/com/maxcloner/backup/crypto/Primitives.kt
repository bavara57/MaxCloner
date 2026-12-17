package com.maxcloner.backup.crypto

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * PBKDF2-HMAC-SHA256 implemented over javax.crypto.Mac.
 * The JDK/Android "PBKDF2WithHmacSHA256" factory is only available from Android 8 (API 26)
 * and the app supports API 21, so the algorithm (RFC 8018) is implemented here and
 * checked against the platform implementation in the unit tests.
 */
object Pbkdf2 {
    fun deriveSha256(password: ByteArray, salt: ByteArray, iterations: Int, outLen: Int): ByteArray {
        require(iterations >= 1) { "iterations" }
        require(outLen in 1..255 * 32) { "outLen" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        // An empty password cannot be a SecretKeySpec; a single zero byte is HMAC-equivalent
        // because HMAC zero-pads keys, so the result still matches the standard.
        val hLen = 32
        val blocks = (outLen + hLen - 1) / hLen
        val out = ByteArray(outLen)
        for (i in 1..blocks) {
            mac.update(salt)
            mac.update(byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (r in 1 until iterations) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            val off = (i - 1) * hLen
            System.arraycopy(t, 0, out, off, minOf(hLen, outLen - off))
        }
        return out
    }
}

/** HKDF-SHA256 (RFC 5869). */
object Hkdf {
    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256"))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        require(length in 1..255 * 32)
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            t = hmac(prk, t, info, byteArrayOf(counter.toByte()))
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }
}

/**
 * AES-256-GCM helper bound to one key. Not thread-safe (owns a Cipher). Every call must use a
 * nonce that was never used before with the same key; callers derive nonces from a counter.
 */
class AesGcm(key: ByteArray) {
    private val keySpec = SecretKeySpec(key, "AES")
    private val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")

    fun seal(nonce: ByteArray, aad: ByteArray, plain: ByteArray, off: Int = 0, len: Int = plain.size): ByteArray {
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain, off, len)
    }

    /** @throws BackupException(BLOCK_AUTH_FAILED) when the tag does not verify. */
    fun open(nonce: ByteArray, aad: ByteArray, ct: ByteArray, off: Int = 0, len: Int = ct.size): ByteArray {
        try {
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad)
            return cipher.doFinal(ct, off, len)
        } catch (e: GeneralSecurityException) {
            throw BackupException(ErrorCode.BLOCK_AUTH_FAILED, null, e)
        }
    }

    companion object {
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
        const val NONCE_BYTES = 12
    }
}
