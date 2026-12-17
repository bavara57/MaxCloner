package com.maxcloner.backup.core

object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(b: ByteArray): String {
        val c = CharArray(b.size * 2)
        for (i in b.indices) {
            val v = b[i].toInt() and 0xff
            c[i * 2] = DIGITS[v ushr 4]
            c[i * 2 + 1] = DIGITS[v and 0x0f]
        }
        return String(c)
    }

    fun decode(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "bad hex digit" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
