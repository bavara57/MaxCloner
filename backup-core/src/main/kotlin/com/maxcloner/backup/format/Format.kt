package com.maxcloner.backup.format

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.crypto.AesGcm
import com.maxcloner.backup.crypto.Hkdf
import com.maxcloner.backup.crypto.RepoKeys
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Constants of the MCB container format. See docs/design/MCB_FORMAT_SPEC.md. */
object Format {
    /** Incremented only for changes an older reader cannot understand. */
    const val MAJOR = 1

    /** Incremented for backwards-compatible additions (readers of the same major ignore unknown fields). */
    const val MINOR = 0

    /** Highest manifest schema this build can read. */
    const val MANIFEST_SCHEMA = 1

    const val MAGIC_SEGMENT = "MCBS"
    const val MAGIC_MANIFEST = "MCBM"
    const val MAGIC_COMPLETE = "MCBC"

    const val HEADER_SIZE = 44
    const val DEFAULT_BLOCK_SIZE = 1 shl 20

    /** Largest raw block we will ever accept from a file (guards against hostile length fields). */
    const val MAX_RAW_BLOCK = 4 shl 20
    const val MAX_CIPHER_BLOCK = MAX_RAW_BLOCK + 4096
    const val INNER_HEADER = 18

    const val FLAG_DEFLATED = 1
}

object BlockKind {
    const val DATA = 1
    const val TRAILER = 2
    const val MANIFEST = 3
}

/** 44-byte plain header that opens every segment and the manifest file. It is authenticated as AAD of every block. */
class StreamHeader(
    val magic: String,
    val major: Int,
    val minor: Int,
    val repoId: ByteArray,
    val snapshotId: ByteArray,
    val index: Int,
) {
    fun encode(): ByteArray {
        val b = ByteBuffer.allocate(Format.HEADER_SIZE)
        b.put(magic.toByteArray(Charsets.US_ASCII))
        b.putShort(major.toShort())
        b.putShort(minor.toShort())
        b.put(repoId)
        b.put(snapshotId)
        b.putInt(index)
        return b.array()
    }

    companion object {
        fun parse(bytes: ByteArray, expectedMagic: String): StreamHeader {
            if (bytes.size != Format.HEADER_SIZE) throw BackupException(ErrorCode.SEGMENT_HEADER_INVALID, "size")
            val b = ByteBuffer.wrap(bytes)
            val magic = ByteArray(4).also { b.get(it) }.toString(Charsets.US_ASCII)
            if (magic != expectedMagic) throw BackupException(ErrorCode.SEGMENT_HEADER_INVALID, "magic '$magic'")
            val major = b.short.toInt() and 0xffff
            val minor = b.short.toInt() and 0xffff
            if (major > Format.MAJOR) throw BackupException(ErrorCode.FORMAT_TOO_NEW)
            if (major < 1) throw BackupException(ErrorCode.FORMAT_UNSUPPORTED)
            val repoId = ByteArray(16).also { b.get(it) }
            val snap = ByteArray(16).also { b.get(it) }
            return StreamHeader(magic, major, minor, repoId, snap, b.int)
        }

        fun read(input: InputStream, expectedMagic: String): StreamHeader {
            val buf = ByteArray(Format.HEADER_SIZE)
            try {
                IoUtil.readFully(input, buf)
            } catch (e: EOFException) {
                throw BackupException(ErrorCode.SEGMENT_TRUNCATED, "header", e)
            }
            return parse(buf, expectedMagic)
        }
    }
}

object StreamKeys {
    /** Per-stream key: every segment and the manifest get their own subkey, so a nonce counter can restart at 0. */
    fun derive(keys: RepoKeys, snapshotId: ByteArray, purpose: String, index: Int): ByteArray {
        val info = ByteBuffer.allocate(8 + purpose.length + 16 + 4)
        info.put("MCB1 ".toByteArray(Charsets.US_ASCII))
        info.put(purpose.toByteArray(Charsets.US_ASCII))
        info.put(snapshotId)
        info.putInt(index)
        return Hkdf.derive(keys.dek, keys.repoId, info.array().copyOf(info.position()))
    }
}

internal object IoUtil {
    fun readFully(input: InputStream, buf: ByteArray, off: Int = 0, len: Int = buf.size) {
        var n = 0
        while (n < len) {
            val r = input.read(buf, off + n, len - n)
            if (r < 0) throw EOFException()
            n += r
        }
    }

    fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")
}

class Block(val kind: Int, val flags: Int, val fileId: Long, val blockIdx: Int, val rawLen: Int, val buf: ByteArray, val off: Int, val len: Int)

class SegmentSummary(val index: Int, val size: Long, val dataBlocks: Long, val dataBytes: Long, val sha256: ByteArray)

private fun nonceFor(seq: Long): ByteArray = ByteBuffer.allocate(AesGcm.NONCE_BYTES).putInt(0).putLong(seq).array()

private fun aadFor(header: ByteArray, seq: Long): ByteArray = ByteBuffer.allocate(header.size + 8).put(header).putLong(seq).array()

/** Writes one authenticated stream: header, encrypted blocks, encrypted trailer. */
class BlockWriter(private val out: OutputStream, val header: StreamHeader, key: ByteArray) {
    private val headerBytes = header.encode()
    private val aes = AesGcm(key)
    private val bodyDigest = IoUtil.sha256()
    private val fileDigest = IoUtil.sha256()
    var seq: Long = 0
        private set
    var bytesWritten: Long = 0
        private set
    var dataBlocks: Long = 0
        private set
    var dataBytes: Long = 0
        private set
    private var finished = false

    init {
        out.write(headerBytes)
        bodyDigest.update(headerBytes)
        fileDigest.update(headerBytes)
        bytesWritten = headerBytes.size.toLong()
    }

    /** @return byte offset of the block inside the stream. */
    fun writeBlock(kind: Int, flags: Int, fileId: Long, blockIdx: Int, rawLen: Int, payload: ByteArray, off: Int, len: Int): Long {
        check(!finished) { "stream finished" }
        require(kind != BlockKind.TRAILER)
        val start = bytesWritten
        emit(kind, flags, fileId, blockIdx, rawLen, payload, off, len, trailer = false)
        if (kind == BlockKind.DATA) {
            dataBlocks++
            dataBytes += rawLen
        }
        return start
    }

    fun finish(): SegmentSummary {
        check(!finished)
        val body = bodyDigest.digest()
        val p = ByteBuffer.allocate(8 + 8 + 32).putLong(dataBlocks).putLong(dataBytes).put(body).array()
        emit(BlockKind.TRAILER, 0, 0, 0, p.size, p, 0, p.size, trailer = true)
        finished = true
        out.flush()
        return SegmentSummary(header.index, bytesWritten, dataBlocks, dataBytes, fileDigest.digest())
    }

    private fun emit(kind: Int, flags: Int, fileId: Long, blockIdx: Int, rawLen: Int, payload: ByteArray, off: Int, len: Int, trailer: Boolean) {
        val inner = ByteBuffer.allocate(Format.INNER_HEADER + len)
        inner.put(kind.toByte()).put(flags.toByte()).putLong(fileId).putInt(blockIdx).putInt(rawLen)
        inner.put(payload, off, len)
        val ct = aes.seal(nonceFor(seq), aadFor(headerBytes, seq), inner.array())
        val lenBytes = ByteBuffer.allocate(4).putInt(ct.size).array()
        out.write(lenBytes)
        out.write(ct)
        fileDigest.update(lenBytes)
        fileDigest.update(ct)
        if (!trailer) {
            bodyDigest.update(lenBytes)
            bodyDigest.update(ct)
        }
        bytesWritten += 4 + ct.size
        seq++
    }
}

/**
 * Reads blocks of one stream, authenticating each. When [whole] is true the reader started right
 * after the header and verifies the trailer (block count, byte count, hash of all preceding bytes)
 * and that no data follows it. A stream that ends before its trailer is reported as truncated.
 */
class BlockReader(
    private val input: InputStream,
    val header: StreamHeader,
    key: ByteArray,
    startSeq: Long = 0,
    private val whole: Boolean = true,
) {
    private val headerBytes = header.encode()
    private val aes = AesGcm(key)
    private val bodyDigest = IoUtil.sha256()
    private val fileDigest = IoUtil.sha256()
    var seq: Long = startSeq
        private set
    var dataBlocks: Long = 0
        private set
    var dataBytes: Long = 0
        private set
    var reachedTrailer: Boolean = false
        private set
    var bytesRead: Long = Format.HEADER_SIZE.toLong()
        private set

    init {
        if (whole) {
            require(startSeq == 0L)
            bodyDigest.update(headerBytes)
            fileDigest.update(headerBytes)
        }
    }

    /** Whole-file SHA-256 (valid after the trailer was read in `whole` mode). */
    fun fileSha256(): ByteArray = fileDigest.digest()

    /** @return the next DATA/MANIFEST block, or null once the trailer was reached and verified. */
    fun next(): Block? {
        if (reachedTrailer) return null
        val lenBytes = ByteArray(4)
        try {
            IoUtil.readFully(input, lenBytes)
        } catch (e: EOFException) {
            throw BackupException(ErrorCode.SEGMENT_TRUNCATED, "stream ended before trailer", e)
        }
        val ctLen = ByteBuffer.wrap(lenBytes).int
        if (ctLen < Format.INNER_HEADER + AesGcm.TAG_BYTES || ctLen > Format.MAX_CIPHER_BLOCK) {
            throw BackupException(ErrorCode.BLOCK_TOO_LARGE, "length $ctLen")
        }
        val ct = ByteArray(ctLen)
        try {
            IoUtil.readFully(input, ct)
        } catch (e: EOFException) {
            throw BackupException(ErrorCode.SEGMENT_TRUNCATED, "block cut off", e)
        }
        val plain = aes.open(nonceFor(seq), aadFor(headerBytes, seq), ct)
        bytesRead += 4 + ctLen
        val bb = ByteBuffer.wrap(plain)
        val kind = bb.get().toInt() and 0xff
        val flags = bb.get().toInt() and 0xff
        val fileId = bb.long
        val blockIdx = bb.int
        val rawLen = bb.int
        val payloadLen = plain.size - Format.INNER_HEADER
        if (kind == BlockKind.TRAILER) {
            if (whole) {
                if (payloadLen != 48) throw BackupException(ErrorCode.SEGMENT_TRAILER_MISMATCH, "trailer size")
                val t = ByteBuffer.wrap(plain, Format.INNER_HEADER, 48)
                val blocks = t.long
                val bytes = t.long
                val sha = ByteArray(32).also { t.get(it) }
                if (blocks != dataBlocks || bytes != dataBytes || !MessageDigest.isEqual(sha, bodyDigest.digest())) {
                    throw BackupException(ErrorCode.SEGMENT_TRAILER_MISMATCH)
                }
                fileDigest.update(lenBytes)
                fileDigest.update(ct)
                if (input.read() != -1) throw BackupException(ErrorCode.SEGMENT_TRAILER_MISMATCH, "data after trailer")
            }
            reachedTrailer = true
            seq++
            return null
        }
        if (kind != BlockKind.DATA && kind != BlockKind.MANIFEST) throw BackupException(ErrorCode.BLOCK_OUT_OF_ORDER, "kind $kind")
        if (whole) {
            bodyDigest.update(lenBytes)
            bodyDigest.update(ct)
            fileDigest.update(lenBytes)
            fileDigest.update(ct)
        }
        if (kind == BlockKind.DATA) {
            dataBlocks++
            dataBytes += rawLen
        }
        seq++
        return Block(kind, flags, fileId, blockIdx, rawLen, plain, Format.INNER_HEADER, payloadLen)
    }
}

/** Per-block compression. Raw deflate; a block is stored deflated only if that is clearly smaller. */
object BlockCodec {
    private const val SAMPLE = 8192

    /** @return compressed bytes, or null when compression does not pay off. */
    fun tryDeflate(src: ByteArray, off: Int, len: Int, scratch: ByteArray): ByteArray? {
        // Cheap pre-check: already-compressed or encrypted data (jpg, mp4, apk...) is detected from the
        // first few KiB, so we do not spend a full deflate pass on every block of a large media file.
        if (len > SAMPLE) {
            val probe = Deflater(Deflater.BEST_SPEED, true)
            try {
                probe.setInput(src, off, SAMPLE)
                probe.finish()
                val tmp = ByteArray(SAMPLE + 256)
                var n = 0
                while (!probe.finished() && n < tmp.size) n += probe.deflate(tmp, n, tmp.size - n)
                if (n >= SAMPLE - SAMPLE / 16) return null
            } finally {
                probe.end()
            }
        }
        val d = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            d.setInput(src, off, len)
            d.finish()
            var total = 0
            while (!d.finished()) {
                if (total == scratch.size) return null
                val n = d.deflate(scratch, total, scratch.size - total)
                if (n == 0 && !d.finished() && d.needsInput()) break
                total += n
            }
            // Require at least ~6% saving, otherwise the CPU cost is not worth it.
            if (total >= len - len / 16) return null
            return scratch.copyOf(total)
        } finally {
            d.end()
        }
    }

    fun inflate(b: Block): ByteArray {
        if (b.rawLen < 0 || b.rawLen > Format.MAX_RAW_BLOCK) throw BackupException(ErrorCode.BLOCK_TOO_LARGE, "rawLen ${b.rawLen}")
        if (b.flags and Format.FLAG_DEFLATED == 0) {
            if (b.len != b.rawLen) throw BackupException(ErrorCode.BLOCK_OUT_OF_ORDER, "raw length mismatch")
            return b.buf.copyOfRange(b.off, b.off + b.len)
        }
        val inf = Inflater(true)
        try {
            inf.setInput(b.buf, b.off, b.len)
            val out = ByteArray(b.rawLen)
            var n = 0
            while (n < out.size) {
                val r = inf.inflate(out, n, out.size - n)
                if (r == 0 && (inf.finished() || inf.needsInput() || inf.needsDictionary())) break
                n += r
            }
            if (n != b.rawLen) throw BackupException(ErrorCode.BLOCK_AUTH_FAILED, "inflated length $n != ${b.rawLen}")
            return out
        } catch (e: DataFormatException) {
            throw BackupException(ErrorCode.BLOCK_AUTH_FAILED, "bad deflate data", e)
        } finally {
            inf.end()
        }
    }
}
