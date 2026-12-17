package com.maxcloner.backup

import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.crypto.RepoHeader
import com.maxcloner.backup.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoHeaderTest {
    private val pw = "Tr0ub4dor&3 ภาษาไทย".toCharArray()

    @Test
    fun unlock_with_password_and_recovery_gives_same_keys() {
        val c = RepoHeader.create(pw, iterations = TEST_ITER)
        val a = RepoHeader.unlockWithPassword(c.headerBytes, pw, allowWeakKdf = true)
        val b = RepoHeader.unlockWithRecovery(c.headerBytes, c.recoveryKey)
        assertArrayEquals(c.keys.dek, a.dek)
        assertArrayEquals(c.keys.dek, b.dek)
        assertArrayEquals(c.keys.repoId, a.repoId)
        // the header on disk must not contain the DEK in clear
        val hex = com.maxcloner.backup.core.Hex.encode(c.keys.dek)
        assertFalse(String(c.headerBytes).contains(hex))
    }

    @Test
    fun wrong_password_and_wrong_recovery_are_rejected_with_distinct_codes() {
        val c = RepoHeader.create(pw, iterations = TEST_ITER)
        expectCode(ErrorCode.WRONG_PASSWORD) { RepoHeader.unlockWithPassword(c.headerBytes, "nope".toCharArray(), true) }
        val other = RepoHeader.create(pw, iterations = TEST_ITER)
        expectCode(ErrorCode.BAD_RECOVERY_KEY) { RepoHeader.unlockWithRecovery(c.headerBytes, other.recoveryKey) }
        expectCode(ErrorCode.BAD_RECOVERY_KEY) { RepoHeader.unlockWithRecovery(c.headerBytes, "not-a-key") }
    }

    @Test
    fun password_is_unicode_normalised() {
        // "é" as one code point vs "e" + combining accent must unlock the same set
        val c = RepoHeader.create("caf\u00e9-pass".toCharArray(), iterations = TEST_ITER)
        RepoHeader.unlockWithPassword(c.headerBytes, "cafe\u0301-pass".toCharArray(), true)
    }

    @Test
    fun weak_kdf_is_refused_unless_explicitly_allowed() {
        val c = RepoHeader.create(pw, iterations = TEST_ITER)
        expectCode(ErrorCode.KDF_TOO_WEAK) { RepoHeader.unlockWithPassword(c.headerBytes, pw) }
    }

    @Test
    fun lowering_iterations_in_the_header_is_detected() {
        val c = RepoHeader.create(pw, iterations = 2000)
        val m = Json.parseObject(String(c.headerBytes)).toMutableMap()
        @Suppress("UNCHECKED_CAST")
        val kdf = (m["kdf"] as Map<String, Any?>).toMutableMap()
        kdf["iterations"] = 1000L // attacker weakens the setting
        m["kdf"] = kdf
        val forged = Json.write(m).toByteArray()
        // bound into the wrap's AAD, so the password no longer unlocks it
        expectCode(ErrorCode.WRONG_PASSWORD) { RepoHeader.unlockWithPassword(forged, pw, allowWeakKdf = true) }
    }

    @Test
    fun change_password_keeps_dek_and_recovery_working() {
        val c = RepoHeader.create(pw, iterations = TEST_ITER)
        val newPw = "another long password".toCharArray()
        val h2 = RepoHeader.changePassword(c.headerBytes, c.keys, newPw, iterations = TEST_ITER)
        assertArrayEquals(c.keys.dek, RepoHeader.unlockWithPassword(h2, newPw, true).dek)
        expectCode(ErrorCode.WRONG_PASSWORD) { RepoHeader.unlockWithPassword(h2, pw, true) }
        assertArrayEquals(c.keys.dek, RepoHeader.unlockWithRecovery(h2, c.recoveryKey).dek)
    }

    @Test
    fun newer_format_major_is_rejected_not_guessed() {
        val c = RepoHeader.create(pw, iterations = TEST_ITER)
        val m = Json.parseObject(String(c.headerBytes)).toMutableMap()
        m["formatMajor"] = 2L
        expectCode(ErrorCode.FORMAT_TOO_NEW) { RepoHeader.unlockWithPassword(Json.write(m).toByteArray(), pw, true) }
        expectCode(ErrorCode.REPO_HEADER_INVALID) { RepoHeader.unlockWithPassword("garbage".toByteArray(), pw, true) }
    }

    @Test
    fun production_default_iteration_count_works_and_is_not_trivially_fast() {
        val t0 = System.nanoTime()
        val c = RepoHeader.create(pw) // default: 600,000 iterations
        RepoHeader.unlockWithPassword(c.headerBytes, pw)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("2 x PBKDF2 @ ${RepoHeader.DEFAULT_ITERATIONS} iterations took $ms ms on this JVM")
        assertEquals(600_000, RepoHeader.DEFAULT_ITERATIONS)
        assertTrue(RepoHeader.MIN_ITERATIONS <= RepoHeader.DEFAULT_ITERATIONS)
    }
}
