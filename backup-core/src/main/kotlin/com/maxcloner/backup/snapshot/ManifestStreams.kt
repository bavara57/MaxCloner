package com.maxcloner.backup.snapshot

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.format.Block
import com.maxcloner.backup.format.BlockCodec
import com.maxcloner.backup.format.BlockKind
import com.maxcloner.backup.format.BlockReader
import com.maxcloner.backup.format.BlockWriter
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.json.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Buffers manifest text into 1 MiB blocks, deflates when worthwhile and hands them to a [BlockWriter]. */
internal class ManifestBlockOutput(private val writer: BlockWriter, private val blockSize: Int = Format.DEFAULT_BLOCK_SIZE) : OutputStream() {
    private val buf = ByteArray(blockSize)
    private var n = 0
    private var blockIdx = 0
    private val scratch = ByteArray(blockSize + 1024)

    override fun write(b: Int) {
        if (n == buf.size) flushBlock()
        buf[n++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var o = off
        var l = len
        while (l > 0) {
            if (n == buf.size) flushBlock()
            val c = minOf(l, buf.size - n)
            System.arraycopy(b, o, buf, n, c)
            n += c; o += c; l -= c
        }
    }

    private fun flushBlock() {
        if (n == 0) return
        val z = BlockCodec.tryDeflate(buf, 0, n, scratch)
        if (z != null) writer.writeBlock(BlockKind.MANIFEST, Format.FLAG_DEFLATED, 0, blockIdx++, n, z, 0, z.size)
        else writer.writeBlock(BlockKind.MANIFEST, 0, 0, blockIdx++, n, buf, 0, n)
        n = 0
    }

    override fun flush() {}

    fun finishBlocks() = flushBlock()
}

/** Presents the decrypted, inflated manifest blocks as one continuous byte stream. */
internal class ManifestBlockInput(private val reader: BlockReader, private val underlying: java.io.Closeable) : InputStream() {
    private var cur: ByteArray = ByteArray(0)
    private var pos = 0
    private var expectedIdx = 0
    private var done = false

    private fun fill(): Boolean {
        while (pos >= cur.size) {
            if (done) return false
            val b: Block? = reader.next()
            if (b == null) {
                done = true
                return false
            }
            if (b.kind != BlockKind.MANIFEST || b.blockIdx != expectedIdx) {
                throw BackupException(ErrorCode.MANIFEST_INVALID, "manifest block order")
            }
            expectedIdx++
            cur = BlockCodec.inflate(b)
            pos = 0
        }
        return true
    }

    override fun read(): Int = if (fill()) cur[pos++].toInt() and 0xff else -1

    override fun close() {
        underlying.close()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val c = minOf(len, cur.size - pos)
        System.arraycopy(cur, pos, b, off, c)
        pos += c
        return c
    }
}

/** Reads newline-separated JSON objects with a hard per-line size limit. */
internal class LineReader(private val input: InputStream, private val maxLine: Int = 4 shl 20) {
    private val acc = ByteArrayOutputStream(256)
    private val chunk = ByteArray(8192)
    private var cpos = 0
    private var clen = 0

    fun readLine(): String? {
        acc.reset()
        while (true) {
            if (cpos >= clen) {
                clen = input.read(chunk, 0, chunk.size)
                cpos = 0
                if (clen <= 0) {
                    clen = 0
                    return if (acc.size() == 0) null else String(acc.toByteArray(), Charsets.UTF_8)
                }
            }
            val b = chunk[cpos++]
            if (b == '\n'.code.toByte()) return String(acc.toByteArray(), Charsets.UTF_8)
            acc.write(b.toInt())
            if (acc.size() > maxLine) throw BackupException(ErrorCode.MANIFEST_INVALID, "line too long")
        }
    }
}

internal object ManifestLines {
    fun parse(line: String): ManifestLine {
        val m = Json.parseObject(line)
        return when (val t = m["t"] as? String) {
            "meta" -> ManifestLine.Meta(ManifestMeta(m))
            "file" -> ManifestLine.Entry(FileEntry.fromMap(m))
            "end" -> {
                @Suppress("UNCHECKED_CAST")
                val segs = (m["segments"] as? List<Map<String, Any?>>)?.map {
                    SegmentRecord(
                        (it["no"] as Long).toInt(), it["size"] as Long, it["blocks"] as Long,
                        it["bytes"] as Long, it["sha256"] as String,
                    )
                } ?: throw BackupException(ErrorCode.MANIFEST_INVALID, "end.segments")
                ManifestLine.End(ManifestEnd((m["files"] as? Long) ?: 0, (m["dataBytes"] as? Long) ?: 0, segs, (m["unstable"] as? Long) ?: 0))
            }
            null -> throw BackupException(ErrorCode.MANIFEST_INVALID, "line without type")
            else -> ManifestLine.Logical(t, m)
        }
    }
}
