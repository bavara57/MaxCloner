package com.maxcloner.backup.snapshot

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.format.Block
import com.maxcloner.backup.format.BlockCodec
import com.maxcloner.backup.format.BlockKind
import com.maxcloner.backup.format.BlockReader
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.format.IoUtil
import com.maxcloner.backup.format.StreamHeader
import com.maxcloner.backup.format.StreamKeys
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.io.EntryType
import java.io.Closeable
import java.io.InputStream
import java.security.MessageDigest

/**
 * Opens a finished snapshot. Opening checks, in this order: the COMPLETE marker exists and its
 * HMAC verifies under the supplied keys (so a wrong password or a forged marker fails here),
 * the format version is readable, and the first manifest line (meta) parses and is migrated.
 * It does not read the data segments; use [com.maxcloner.backup.verify.Verifier] for that.
 */
class SnapshotReader private constructor(
    val storage: BackupStorage,
    val snapDir: String,
    val keys: RepoKeys,
    val snapshotId: ByteArray,
    val complete: CompleteMarker.Info,
    val meta: ManifestMeta,
) {
    /** Streams every manifest line in order. Close it when done. */
    fun lines(): ManifestIterator = ManifestIterator(openManifest(), migrator = null)

    internal fun openManifest(): Pair<ManifestBlockInput, BlockReader> {
        val path = "$snapDir/${SnapshotWriter.MANIFEST_NAME}"
        val s = storage.openRead(path)
        try {
            val hdr = StreamHeader.read(s, Format.MAGIC_MANIFEST)
            if (!hdr.snapshotId.contentEquals(snapshotId) || !hdr.repoId.contentEquals(keys.repoId)) {
                throw BackupException(ErrorCode.SEGMENT_HEADER_INVALID, "manifest belongs to another snapshot")
            }
            val br = BlockReader(s, hdr, StreamKeys.derive(keys, snapshotId, "manifest", 0))
            return ManifestBlockInput(br, s) to br
        } catch (t: Throwable) {
            s.close()
            throw t
        }
    }

    /** Streams one file's content, verifying every block and, at the end, size and SHA-256. */
    fun openFile(entry: FileEntry): InputStream {
        if (entry.type != EntryType.FILE) throw BackupException(ErrorCode.INVALID_ARGUMENT, "not a regular file")
        return FileStream(this, entry)
    }

    internal fun segmentPath(i: Int) = "$snapDir/${SnapshotWriter.segmentName(i)}"

    internal fun openSegment(seg: Int, seq: Long, off: Long): Pair<BlockReader, InputStream> {
        val path = segmentPath(seg)
        if (!storage.exists(path)) throw BackupException(ErrorCode.SEGMENT_MISSING, path)
        val header = storage.openRead(path).use { StreamHeader.read(it, Format.MAGIC_SEGMENT) }
        if (!header.snapshotId.contentEquals(snapshotId) || !header.repoId.contentEquals(keys.repoId) || header.index != seg) {
            throw BackupException(ErrorCode.SEGMENT_HEADER_INVALID, path)
        }
        val s = storage.openRead(path, off)
        return BlockReader(s, header, StreamKeys.derive(keys, snapshotId, "segment", seg), seq, whole = false) to s
    }

    companion object {
        /**
         * @param migrator upgrades meta lines of older schemas
         * @throws BackupException with SNAPSHOT_INCOMPLETE when COMPLETE is missing,
         *   COMPLETE_AUTH_FAILED for a wrong key or forged marker, FORMAT_TOO_NEW / SCHEMA_TOO_NEW for newer backups
         */
        fun open(
            storage: BackupStorage,
            snapDir: String,
            keys: RepoKeys,
            migrator: ManifestMigrator = ManifestMigrator(),
        ): SnapshotReader {
            val cpath = "$snapDir/${SnapshotWriter.COMPLETE_NAME}"
            if (!storage.exists(cpath)) throw BackupException(ErrorCode.SNAPSHOT_INCOMPLETE, snapDir)
            val cbytes = storage.openRead(cpath).use { it.readBytes() }
            val snapId = CompleteMarker.snapshotIdOf(cbytes)
            val info = CompleteMarker.parse(cbytes, keys, snapId)
            val tmp = SnapshotReader(storage, snapDir, keys, snapId, info, ManifestMeta(emptyMap()))
            val (input, _) = tmp.openManifest()
            val metaLine = try {
                LineReader(input).readLine() ?: throw BackupException(ErrorCode.MANIFEST_INVALID, "empty manifest")
            } finally {
                input.close()
            }
            val first = ManifestLines.parse(metaLine)
            if (first !is ManifestLine.Meta) throw BackupException(ErrorCode.MANIFEST_INVALID, "first line is not meta")
            val m = first.meta
            if (m.minReaderMajor > Format.MAJOR || (m.minReaderMajor == Format.MAJOR && m.minReaderMinor > Format.MINOR)) {
                throw BackupException(ErrorCode.FORMAT_TOO_NEW, "needs reader ${m.minReaderMajor}.${m.minReaderMinor}")
            }
            if (m.formatMajor > Format.MAJOR) throw BackupException(ErrorCode.FORMAT_TOO_NEW)
            val migrated = migrator.migrate(m.raw)
            return SnapshotReader(storage, snapDir, keys, snapId, info, ManifestMeta(migrated))
        }
    }
}

class ManifestIterator internal constructor(
    private val src: Pair<ManifestBlockInput, BlockReader>,
    @Suppress("unused") private val migrator: ManifestMigrator?,
) : Iterator<ManifestLine>, Closeable {
    private val lines = LineReader(src.first)
    private var nextLine: ManifestLine? = null
    private var loaded = false

    private fun load() {
        if (loaded) return
        val l = lines.readLine()
        nextLine = l?.let { if (it.isEmpty()) null else ManifestLines.parse(it) }
        loaded = true
    }

    override fun hasNext(): Boolean {
        load()
        return nextLine != null
    }

    override fun next(): ManifestLine {
        load()
        val n = nextLine ?: throw NoSuchElementException()
        loaded = false
        nextLine = null
        return n
    }

    override fun close() {
        src.first.close()
    }
}

private class FileStream(private val r: SnapshotReader, private val e: FileEntry) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var blocksLeft = e.blocks
    private var nextBlockIdx = 0
    private var reader: BlockReader? = null
    private var raw: InputStream? = null
    private var segNo = e.seg
    private var cur: ByteArray = ByteArray(0)
    private var pos = 0
    private var produced = 0L
    private var finished = false

    private fun nextBlock(): Boolean {
        if (blocksLeft == 0L) return false
        while (true) {
            if (reader == null) {
                val (br, s) = if (nextBlockIdx == 0) r.openSegment(e.seg, e.seq, e.off)
                else r.openSegment(segNo, 0, Format.HEADER_SIZE.toLong())
                reader = br
                raw = s
            }
            val b: Block? = reader!!.next()
            if (b == null) {
                // trailer reached: the file continues in the next segment
                raw?.close()
                reader = null
                segNo++
                continue
            }
            if (b.kind != BlockKind.DATA || b.fileId != e.id || b.blockIdx != nextBlockIdx) {
                throw BackupException(ErrorCode.BLOCK_OUT_OF_ORDER, "file ${e.path} block $nextBlockIdx")
            }
            cur = BlockCodec.inflate(b)
            pos = 0
            nextBlockIdx++
            blocksLeft--
            return true
        }
    }

    private fun fill(): Boolean {
        while (pos >= cur.size) {
            if (!nextBlock()) {
                if (!finished) finish()
                return false
            }
        }
        return true
    }

    private fun finish() {
        finished = true
        raw?.close()
        raw = null
        if (produced != e.size) throw BackupException(ErrorCode.FILE_SIZE_MISMATCH, e.path)
        val sha = Hex.encode(digest.digest())
        if (e.sha256 != null && !sha.equals(e.sha256, ignoreCase = true)) throw BackupException(ErrorCode.FILE_HASH_MISMATCH, e.path)
    }

    override fun read(): Int {
        val b = ByteArray(1)
        val n = read(b, 0, 1)
        return if (n <= 0) -1 else b[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val c = minOf(len, cur.size - pos)
        System.arraycopy(cur, pos, b, off, c)
        digest.update(cur, pos, c)
        pos += c
        produced += c
        return c
    }

    override fun close() {
        raw?.close()
        raw = null
    }
}

internal fun sha256Hex(bytes: ByteArray): String = Hex.encode(IoUtil.sha256().digest(bytes))
