package com.maxcloner.backup.crypto

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.json.Json
import java.security.SecureRandom
import java.text.Normalizer

/** The two secrets every snapshot of a backup set derives its keys from. Call [wipe] when done. */
class RepoKeys(val repoId: ByteArray, val dek: ByteArray) {
    fun wipe() {
        dek.fill(0)
    }
}

/**
 * `repo.mcr`: the backup-set header. Holds the random data-encryption key (DEK) wrapped twice:
 * once by a key derived from the user's password, once by the recovery key. Changing the
 * password only re-wraps the DEK; no backup data is re-encrypted.
 */
object RepoHeader {
    const val DEFAULT_ITERATIONS = 600_000
    const val MIN_ITERATIONS = 100_000
    private const val KDF_ALG = "pbkdf2-hmac-sha256"

    class Created(val headerBytes: ByteArray, val keys: RepoKeys, val recoveryKey: String)

    fun create(
        password: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
        nowMs: Long = System.currentTimeMillis(),
    ): Created {
        val repoId = ByteArray(16).also(random::nextBytes)
        val dek = ByteArray(32).also(random::nextBytes)
        val salt = ByteArray(16).also(random::nextBytes)
        val recoveryRaw = ByteArray(RecoveryKey.RAW_BYTES).also(random::nextBytes)
        val header = buildHeader(repoId, dek, password, salt, iterations, recoveryRaw, nowMs, random)
        val recovery = RecoveryKey.format(recoveryRaw)
        recoveryRaw.fill(0)
        return Created(header, RepoKeys(repoId, dek), recovery)
    }

    fun unlockWithPassword(headerBytes: ByteArray, password: CharArray, allowWeakKdf: Boolean = false): RepoKeys {
        val h = parse(headerBytes)
        if (h.iterations < MIN_ITERATIONS && !allowWeakKdf) throw BackupException(ErrorCode.KDF_TOO_WEAK, "${h.iterations} iterations")
        val pw = passwordBytes(password)
        val kek = Pbkdf2.deriveSha256(pw, h.salt, h.iterations, 32)
        pw.fill(0)
        val w = h.wraps["password"] ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "no password wrap")
        val dek = unwrap(kek, w, "password", h, ErrorCode.WRONG_PASSWORD)
        kek.fill(0)
        return RepoKeys(h.repoId, dek)
    }

    fun unlockWithRecovery(headerBytes: ByteArray, recoveryKey: String): RepoKeys {
        val h = parse(headerBytes)
        val raw = try {
            RecoveryKey.parse(recoveryKey)
        } catch (e: IllegalArgumentException) {
            throw BackupException(ErrorCode.BAD_RECOVERY_KEY, "malformed", e)
        }
        val kek = recoveryKek(raw, h.repoId)
        raw.fill(0)
        val w = h.wraps["recovery"] ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "no recovery wrap")
        val dek = unwrap(kek, w, "recovery", h, ErrorCode.BAD_RECOVERY_KEY)
        kek.fill(0)
        return RepoKeys(h.repoId, dek)
    }

    /**
     * Re-wraps the DEK under a new password (new salt). The recovery wrap is kept as is.
     * Needs the unlocked keys, so the caller proves knowledge of the old password/recovery first.
     */
    fun changePassword(
        headerBytes: ByteArray,
        keys: RepoKeys,
        newPassword: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): ByteArray {
        val h = parse(headerBytes)
        val salt = ByteArray(16).also(random::nextBytes)
        val pw = passwordBytes(newPassword)
        val kek = Pbkdf2.deriveSha256(pw, salt, iterations, 32)
        pw.fill(0)
        val recoveryWrap = h.wraps["recovery"] ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "no recovery wrap")
        // The recovery wrap is bound only to the repo id (not to the password KDF settings),
        // so it stays valid unchanged when the password wrap is replaced.
        val nonce = ByteArray(AesGcm.NONCE_BYTES).also(random::nextBytes)
        val ct = AesGcm(kek).seal(nonce, wrapAad("password", h.repoId, salt, iterations), keys.dek)
        kek.fill(0)
        return serialize(h.repoId, h.createdAt, salt, iterations, mapOf("password" to Wrap(nonce, ct), "recovery" to recoveryWrap))
    }

    fun repoIdOf(headerBytes: ByteArray): ByteArray = parse(headerBytes).repoId

    // ---- internals ----

    private class Wrap(val nonce: ByteArray, val ct: ByteArray)

    private class Parsed(
        val repoId: ByteArray,
        val createdAt: Long,
        val salt: ByteArray,
        val iterations: Int,
        val wraps: Map<String, Wrap>,
    )

    private fun buildHeader(
        repoId: ByteArray, dek: ByteArray, password: CharArray, salt: ByteArray, iterations: Int,
        recoveryRaw: ByteArray, nowMs: Long, random: SecureRandom,
    ): ByteArray {
        val pw = passwordBytes(password)
        val kek = Pbkdf2.deriveSha256(pw, salt, iterations, 32)
        pw.fill(0)
        val rkek = recoveryKek(recoveryRaw, repoId)
        val n1 = ByteArray(AesGcm.NONCE_BYTES).also(random::nextBytes)
        val n2 = ByteArray(AesGcm.NONCE_BYTES).also(random::nextBytes)
        val w1 = Wrap(n1, AesGcm(kek).seal(n1, wrapAad("password", repoId, salt, iterations), dek))
        val w2 = Wrap(n2, AesGcm(rkek).seal(n2, wrapAad("recovery", repoId, salt, iterations), dek))
        kek.fill(0)
        rkek.fill(0)
        return serialize(repoId, nowMs, salt, iterations, mapOf("password" to w1, "recovery" to w2))
    }

    private fun serialize(repoId: ByteArray, createdAt: Long, salt: ByteArray, iterations: Int, wraps: Map<String, Wrap>): ByteArray {
        val m = LinkedHashMap<String, Any?>()
        m["magic"] = "MCBR"
        m["formatMajor"] = Format.MAJOR.toLong()
        m["formatMinor"] = Format.MINOR.toLong()
        m["repoId"] = Hex.encode(repoId)
        m["createdAt"] = createdAt
        m["kdf"] = linkedMapOf<String, Any?>("alg" to KDF_ALG, "iterations" to iterations.toLong(), "salt" to Hex.encode(salt))
        m["wraps"] = wraps.map { (t, w) -> linkedMapOf<String, Any?>("type" to t, "nonce" to Hex.encode(w.nonce), "ct" to Hex.encode(w.ct)) }
        return Json.write(m).toByteArray(Charsets.UTF_8)
    }

    @Suppress("UNCHECKED_CAST")
    private fun parse(bytes: ByteArray): Parsed {
        try {
            val m = try {
                Json.parseObject(String(bytes, Charsets.UTF_8))
            } catch (e: BackupException) {
                throw BackupException(ErrorCode.REPO_HEADER_INVALID, "not a backup-set header", e)
            }
            if (m["magic"] != "MCBR") throw BackupException(ErrorCode.REPO_HEADER_INVALID, "magic")
            val major = (m["formatMajor"] as? Long) ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "version")
            if (major > Format.MAJOR) throw BackupException(ErrorCode.FORMAT_TOO_NEW)
            if (major < 1) throw BackupException(ErrorCode.FORMAT_UNSUPPORTED)
            val kdf = m["kdf"] as? Map<String, Any?> ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "kdf")
            if (kdf["alg"] != KDF_ALG) throw BackupException(ErrorCode.FORMAT_UNSUPPORTED, "kdf ${kdf["alg"]}")
            val iterations = (kdf["iterations"] as? Long)?.toInt() ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "iterations")
            if (iterations < 1 || iterations > 50_000_000) throw BackupException(ErrorCode.REPO_HEADER_INVALID, "iterations")
            val wraps = LinkedHashMap<String, Wrap>()
            for (w in (m["wraps"] as? List<Any?>) ?: throw BackupException(ErrorCode.REPO_HEADER_INVALID, "wraps")) {
                val wm = w as Map<String, Any?>
                wraps[wm["type"] as String] = Wrap(Hex.decode(wm["nonce"] as String), Hex.decode(wm["ct"] as String))
            }
            return Parsed(
                Hex.decode(m["repoId"] as String).also { if (it.size != 16) throw BackupException(ErrorCode.REPO_HEADER_INVALID, "repoId") },
                (m["createdAt"] as? Long) ?: 0L,
                Hex.decode(kdf["salt"] as String),
                iterations,
                wraps,
            )
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException(ErrorCode.REPO_HEADER_INVALID, null, e)
        }
    }

    private fun unwrap(kek: ByteArray, w: Wrap, type: String, h: Parsed, failCode: ErrorCode): ByteArray {
        try {
            return AesGcm(kek).open(w.nonce, wrapAad(type, h.repoId, h.salt, h.iterations), w.ct)
        } catch (e: BackupException) {
            if (e.errorCode == ErrorCode.BLOCK_AUTH_FAILED) throw BackupException(failCode, null, e)
            throw e
        }
    }

    /** Password wrap is bound to the KDF settings (stops a downgrade of iterations); recovery wrap only to the repo id. */
    private fun wrapAad(type: String, repoId: ByteArray, salt: ByteArray, iterations: Int): ByteArray =
        (if (type == "password") "MCB1 wrap|password|${Hex.encode(repoId)}|$KDF_ALG|$iterations|${Hex.encode(salt)}"
        else "MCB1 wrap|$type|${Hex.encode(repoId)}").toByteArray(Charsets.UTF_8)

    private fun recoveryKek(raw: ByteArray, repoId: ByteArray): ByteArray =
        Hkdf.derive(raw, repoId, "MCB1 recovery".toByteArray(Charsets.UTF_8))

    private fun passwordBytes(p: CharArray): ByteArray {
        val s = Normalizer.normalize(String(p), Normalizer.Form.NFKC)
        return s.toByteArray(Charsets.UTF_8)
    }
}

/** 160-bit random recovery key, shown to the user as 8 groups of 4 base32 characters. */
object RecoveryKey {
    const val RAW_BYTES = 20
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun format(raw: ByteArray): String {
        require(raw.size == RAW_BYTES)
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in raw) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        // 160 bits is a multiple of 5, so no padding bits remain.
        return sb.chunked(4).joinToString("-")
    }

    /** Accepts lower case and ignores dashes/spaces. @throws IllegalArgumentException if malformed. */
    fun parse(text: String): ByteArray {
        val clean = text.uppercase().filter { it != '-' && !it.isWhitespace() }
        require(clean.length == RAW_BYTES * 8 / 5) { "length" }
        val out = ByteArray(RAW_BYTES)
        var buffer = 0
        var bits = 0
        var pos = 0
        for (ch in clean) {
            val v = ALPHABET.indexOf(ch)
            require(v >= 0) { "character" }
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out[pos++] = ((buffer shr (bits - 8)) and 0xff).toByte()
                bits -= 8
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return out
    }
}
