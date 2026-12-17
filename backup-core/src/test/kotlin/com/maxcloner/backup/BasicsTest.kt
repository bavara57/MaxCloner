package com.maxcloner.backup

import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.AesGcm
import com.maxcloner.backup.crypto.Hkdf
import com.maxcloner.backup.crypto.Pbkdf2
import com.maxcloner.backup.crypto.RecoveryKey
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.json.Json
import com.maxcloner.backup.core.BackupException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BasicsTest {
    @Test
    fun pbkdf2_matches_platform_implementation() {
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        for ((pw, iter, len) in listOf(Triple("passwd", 1, 64), Triple("password", 2, 32), Triple("ปลอดภัย-пароль", 4096, 40), Triple("x", 10, 100))) {
            val salt = "NaCl-salt".toByteArray()
            val expected = skf.generateSecret(PBEKeySpec(pw.toCharArray(), salt, iter, len * 8)).encoded
            val mine = Pbkdf2.deriveSha256(String(pw.toCharArray()).toByteArray(Charsets.UTF_8), salt, iter, len)
            assertArrayEquals("pw=$pw iter=$iter len=$len", expected, mine)
        }
    }

    @Test
    fun pbkdf2_rfc_vector_sha256() {
        // RFC 7914 section 11: PBKDF2-HMAC-SHA-256 ("passwd", "salt", c=1, dkLen=64)
        val out = Pbkdf2.deriveSha256("passwd".toByteArray(), "salt".toByteArray(), 1, 64)
        assertEquals(
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
            Hex.encode(out),
        )
    }

    @Test
    fun hkdf_rfc5869_case1() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = Hex.decode("000102030405060708090a0b0c")
        val info = Hex.decode("f0f1f2f3f4f5f6f7f8f9")
        val okm = Hkdf.derive(ikm, salt, info, 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", Hex.encode(okm))
    }

    @Test
    fun aesgcm_nist_vector_and_tamper() {
        // NIST GCM test case 4 (AES-128 key is padded here to check the AES-256 path against a known 256-bit case: test case 16)
        val key = Hex.decode("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
        val iv = Hex.decode("cafebabefacedbaddecaf888")
        val pt = Hex.decode(
            "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a721c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39",
        )
        val aad = Hex.decode("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        val expected = Hex.decode(
            "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662" +
                "76fc6ece0f4e1768cddf8853bb2d551b",
        )
        val g = AesGcm(key)
        val ct = g.seal(iv, aad, pt)
        assertArrayEquals(expected, ct)
        assertArrayEquals(pt, g.open(iv, aad, ct))
        val bad = ct.copyOf().also { it[3] = (it[3].toInt() xor 1).toByte() }
        expectCode(ErrorCode.BLOCK_AUTH_FAILED) { g.open(iv, aad, bad) }
        expectCode(ErrorCode.BLOCK_AUTH_FAILED) { g.open(iv, aad + 1, ct) }
    }

    @Test
    fun recovery_key_roundtrip_and_format() {
        val raw = ByteArray(20) { (it * 7 + 3).toByte() }
        val s = RecoveryKey.format(raw)
        assertEquals(8 * 4 + 7, s.length)
        assertTrue(Regex("([A-Z2-7]{4}-){7}[A-Z2-7]{4}").matches(s))
        assertArrayEquals(raw, RecoveryKey.parse(s))
        assertArrayEquals(raw, RecoveryKey.parse(s.lowercase().replace("-", " ")))
        try {
            RecoveryKey.parse(s.dropLast(1)); fail()
        } catch (_: IllegalArgumentException) {
        }
        try {
            RecoveryKey.parse(s.replaceFirst(s[0], '1')); fail()
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun json_roundtrip_and_errors() {
        val m = linkedMapOf<String, Any?>(
            "a" to 1L, "b" to "he\"llo\n\u0001ไทย", "c" to listOf(1L, 2.5, true, null, linkedMapOf("x" to "y")), "d" to Long.MAX_VALUE, "e" to emptyList<Any>(),
        )
        val s = Json.write(m)
        assertEquals(m, Json.parseObject(s))
        for (bad in listOf("", "{", "{\"a\":}", "[1,]", "{\"a\":1}x", "{'a':1}", "\"\\u12\"", "{\"a\":\"\n\"}")) {
            try {
                Json.parse(bad); fail("accepted: $bad")
            } catch (_: BackupException) {
            }
        }
        // depth bomb
        try {
            Json.parse("[".repeat(500) + "]".repeat(500)); fail()
        } catch (_: BackupException) {
        }
    }
}
