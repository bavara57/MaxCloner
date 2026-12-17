package com.maxcloner.backup.snapshot

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.Hkdf
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.format.BlockCodec
import com.maxcloner.backup.format.BlockKind
import com.maxcloner.backup.format.BlockWriter
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.format.SegmentSummary
import com.maxcloner.backup.format.StreamHeader
import com.maxcloner.backup.format.StreamKeys
import com.maxcloner.backup.io.AbortableOutput
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class WriterOptions(
    /** A segment is closed once it reaches this size (checked after each block). */
    val segmentMaxBytes: Long = 256L shl 20,
    val blockSize: Int = Format.DEFAULT_BLOCK_SIZE,
    val compress: Boolean = true,
    /** Extra attempts when a file's size/mtime changed while it was being read. */
    val stabilityRetries: Int = 2,
) {
    init {
        require(blockSize in 4096..Format.MAX_RAW_BLOCK) { "blockSize" }
        require(segmentMaxBytes >= blockSize.toLong()) { "segmentMaxBytes" }
    }
}

class SnapshotResult(
    val snapshotDir: String,
    val files: Long,
    val dirs: Long,
    val symlinks: Long,
    val dataBytes: Long,
    val segments: List<SegmentSummary>,
    val unstableFiles: Long,
    val bytesWritten: Long,
)

/**
 * Streams files into encrypted segments plus an encrypted manifest and, last of all, the
 * `COMPLETE` marker. Memory use is a few block buffers regardless of backup size.
 *
 * Invariants:
 *  - nothing outside [snapDir] is ever touched, so older snapshots survive any failure here;
 *  - until [finish] writes COMPLETE the snapshot is "incomplete" and no reader treats it as valid;
 *  - [abort] removes what this writer produced.
 */
class SnapshotWriter(
    private val storage: BackupStorage,
    private val snapDir: String,
    private val keys: RepoKeys,
    private val snapshotId: ByteArray,
    private val workDir: File,
    private val meta: SnapshotMeta,
    private val options: WriterOptions = WriterOptions(),
    private val cancel: CancelToken = CancelToken.NONE,
) {
    private var segIndex = 0
    private var segOut: AbortableOutput? = null
    private var segWriter: BlockWriter? = null
    private val segments = ArrayList<SegmentSummary>()

    private val manifestFile = File(workDir, "manifest-${Hex.encode(snapshotId)}.part")
    private val manifestWriter: BlockWriter
    private val manifestOut: ManifestBlockOutput
    private val manifestRaw: FileOutputStream

    private val seenPaths = HashSet<Long>()
    private var nextFileId = 1L
    private var files = 0L
    private var dirs = 0L
    private var symlinks = 0L
    private var dataBytes = 0L
    private var unstable = 0L
    private var finished = false
    private var aborted = false

    private val buf = ByteArray(options.blockSize)
    private val scratch = ByteArray(options.blockSize + 1024)

    init {
        workDir.mkdirs()
        manifestRaw = FileOutputStream(manifestFile)
        val hdr = StreamHeader(Format.MAGIC_MANIFEST, Format.MAJOR, Format.MINOR, keys.repoId, snapshotId, 0)
        manifestWriter = BlockWriter(manifestRaw, hdr, StreamKeys.derive(keys, snapshotId, "manifest", 0))
        manifestOut = ManifestBlockOutput(manifestWriter, options.blockSize)
        writeMeta()
    }

    private fun writeMeta() {
        val m = LinkedHashMap<String, Any?>()
        m["t"] = "meta"
        m["schema"] = Format.MANIFEST_SCHEMA.toLong()
        m["formatMajor"] = Format.MAJOR.toLong()
        m["formatMinor"] = Format.MINOR.toLong()
        m["minReaderMajor"] = 1L
        m["minReaderMinor"] = 0L
        m["repoId"] = Hex.encode(keys.repoId)
        m["snapshotId"] = Hex.encode(snapshotId)
        m["kind"] = meta.kind
        if (meta.parent != null) m["parent"] = meta.parent
        m["appVersion"] = meta.appVersion
        m["engineSchema"] = meta.engineSchema.toLong()
        m["createdAt"] = meta.createdAt
        m["deviceAbis"] = meta.deviceAbis
        for ((k, v) in meta.extra) if (k !in m) m[k] = v
        writeLine(m)
    }

    private fun writeLine(m: Map<String, Any?>) {
        val b = (Json.write(m) + "\n").toByteArray(Charsets.UTF_8)
        manifestOut.write(b, 0, b.size)
    }

    private fun claimPath(path: String) {
        PathCheck.validateRelative(path)
        if (!seenPaths.add(fnv64(path))) throw BackupException(ErrorCode.DUPLICATE_PATH, path)
    }

    fun addDirectory(path: String, mode: Int, mtimeMs: Long) {
        checkOpen()
        claimPath(path)
        writeLine(FileEntry(nextFileId++, path, EntryType.DIR, 0, mode, mtimeMs, null, null, 0, 0, 0, 0).toMap())
        dirs++
    }

    fun addSymlink(path: String, target: String, mode: Int, mtimeMs: Long) {
        checkOpen()
        claimPath(path)
        PathCheck.validateSymlinkTarget(path, target)
        writeLine(FileEntry(nextFileId++, path, EntryType.SYMLINK, 0, mode, mtimeMs, null, target, 0, 0, 0, 0).toMap())
        symlinks++
    }

    /** Adds logical records (spaces, apps, host settings). [type] must not be one of meta/file/end. */
    fun addLogical(type: String, fields: Map<String, Any?>) {
        checkOpen()
        require(type != "meta" && type != "file" && type != "end") { "reserved type" }
        val m = LinkedHashMap<String, Any?>()
        m["t"] = type
        for ((k, v) in fields) if (k != "t") m[k] = v
        writeLine(m)
    }

    /**
     * Adds a file. [stat] (optional) reports (size, mtime) of the live source; if it differs before
     * and after the read, the file is re-read up to `stabilityRetries` times, and finally recorded
     * as unstable. The blocks of a discarded attempt remain in the segments as unreferenced data.
     */
    fun addFile(
        path: String,
        mode: Int,
        mtimeMs: Long,
        opener: () -> InputStream,
        stat: (() -> Pair<Long, Long>)? = null,
    ): FileEntry {
        checkOpen()
        claimPath(path)
        var attempt = 0
        while (true) {
            cancel.throwIfCancelled()
            val before = stat?.invoke()
            val w = opener().use { writeContent(it) }
            val after = stat?.invoke()
            val stable = before == null || after == null || (before == after && before.first == w.size)
            if (stable || attempt >= options.stabilityRetries) {
                val e = FileEntry(
                    nextFileId++, path, EntryType.FILE, w.size, mode, after?.second ?: mtimeMs, w.sha256, null,
                    w.seg, w.seq, w.off, w.blocks, unstable = !stable,
                )
                writeLine(e.toMap())
                files++
                dataBytes += w.size
                if (!stable) unstable++
                return e
            }
            attempt++
        }
    }

    private class Written(val size: Long, val sha256: String, val seg: Int, val seq: Long, val off: Long, val blocks: Long)

    private fun writeContent(input: InputStream): Written {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var blocks = 0L
        var seg = 0
        var seq = 0L
        var off = 0L
        val fileId = nextFileId
        while (true) {
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            if (n == 0) break
            cancel.throwIfCancelled()
            digest.update(buf, 0, n)
            total += n
            val w = currentSegment()
            val firstOfFile = blocks == 0L
            val blockSeq = w.seq
            val z = if (options.compress) BlockCodec.tryDeflate(buf, 0, n, scratch) else null
            val start = if (z != null) w.writeBlock(BlockKind.DATA, Format.FLAG_DEFLATED, fileId, blocks.toInt(), n, z, 0, z.size)
            else w.writeBlock(BlockKind.DATA, 0, fileId, blocks.toInt(), n, buf, 0, n)
            if (firstOfFile) {
                seg = segIndex; seq = blockSeq; off = start
            }
            blocks++
            if (w.bytesWritten >= options.segmentMaxBytes) closeSegment()
            if (n < buf.size) break
        }
        return Written(total, Hex.encode(digest.digest()), seg, seq, off, blocks)
    }

    private fun currentSegment(): BlockWriter {
        segWriter?.let { return it }
        segIndex++
        val out = storage.openWrite("$snapDir/${segmentName(segIndex)}")
        val hdr = StreamHeader(Format.MAGIC_SEGMENT, Format.MAJOR, Format.MINOR, keys.repoId, snapshotId, segIndex)
        segOut = out
        segWriter = BlockWriter(out, hdr, StreamKeys.derive(keys, snapshotId, "segment", segIndex))
        return segWriter!!
    }

    private fun closeSegment() {
        val w = segWriter ?: return
        val s = w.finish()
        segOut!!.close()
        segments.add(s)
        segWriter = null
        segOut = null
    }

    fun finish(): SnapshotResult {
        checkOpen()
        cancel.throwIfCancelled()
        closeSegment()
        val end = LinkedHashMap<String, Any?>()
        end["t"] = "end"
        end["files"] = files
        end["dirs"] = dirs
        end["symlinks"] = symlinks
        end["dataBytes"] = dataBytes
        end["unstable"] = unstable
        end["segments"] = segments.map {
            linkedMapOf<String, Any?>(
                "no" to it.index.toLong(), "size" to it.size, "blocks" to it.dataBlocks,
                "bytes" to it.dataBytes, "sha256" to Hex.encode(it.sha256),
            )
        }
        writeLine(end)
        manifestOut.finishBlocks()
        val msum = manifestWriter.finish()
        manifestRaw.flush()
        manifestRaw.fd.sync()
        manifestRaw.close()

        // Copy the (already encrypted) manifest to the destination.
        val mout = storage.openWrite("$snapDir/$MANIFEST_NAME")
        try {
            FileInputStream(manifestFile).use { it.copyTo(mout, 64 * 1024) }
            mout.close()
        } catch (t: Throwable) {
            mout.abort()
            throw t
        }
        manifestFile.delete()

        // The completion marker goes last: its presence means every earlier file is in place.
        val total = segments.sumOf { it.size } + msum.size
        val complete = CompleteMarker.build(
            keys, snapshotId,
            linkedMapOf(
                "manifestSha256" to Hex.encode(msum.sha256),
                "manifestSize" to msum.size,
                "segmentCount" to segments.size.toLong(),
                "totalBytes" to total,
                "files" to files,
                "createdAt" to meta.createdAt,
            ),
        )
        val cout = storage.openWrite("$snapDir/$COMPLETE_NAME")
        try {
            cout.write(complete)
            cout.close()
        } catch (t: Throwable) {
            cout.abort()
            throw t
        }
        finished = true
        return SnapshotResult(snapDir, files, dirs, symlinks, dataBytes, segments.toList(), unstable, total)
    }

    /** Stops writing. With [deleteOutput] the partial snapshot directory is removed (older snapshots are untouched). */
    fun abort(deleteOutput: Boolean = true) {
        if (aborted || finished) return
        aborted = true
        try {
            segOut?.abort()
        } catch (_: Exception) {
        }
        try {
            manifestRaw.close()
        } catch (_: Exception) {
        }
        manifestFile.delete()
        if (deleteOutput) storage.deleteTree(snapDir)
    }

    private fun checkOpen() {
        check(!finished) { "snapshot already finished" }
        check(!aborted) { "snapshot aborted" }
    }

    companion object {
        const val MANIFEST_NAME = "manifest.mcm"
        const val COMPLETE_NAME = "COMPLETE"
        fun segmentName(i: Int) = String.format("seg-%06d.mcb", i)
        private fun fnv64(s: String): Long {
            var h = -0x340d631b7bdddcdbL
            for (b in s.toByteArray(Charsets.UTF_8)) {
                h = h xor (b.toLong() and 0xff)
                h *= 0x100000001b3L
            }
            return h
        }
    }
}

/** `COMPLETE`: authenticated (HMAC) summary written after everything else. */
object CompleteMarker {
    class Info(val manifestSha256: String, val manifestSize: Long, val segmentCount: Int, val totalBytes: Long, val files: Long, val createdAt: Long)

    fun build(keys: RepoKeys, snapshotId: ByteArray, fields: Map<String, Any?>): ByteArray {
        val json = Json.write(fields).toByteArray(Charsets.UTF_8)
        val head = ByteBuffer.allocate(4 + 2 + 2 + 16 + 4 + json.size)
        head.put(Format.MAGIC_COMPLETE.toByteArray(Charsets.US_ASCII))
        head.putShort(Format.MAJOR.toShort()).putShort(Format.MINOR.toShort())
        head.put(snapshotId)
        head.putInt(json.size)
        head.put(json)
        val body = head.array()
        val mac = Hkdf.hmac(macKey(keys, snapshotId), body)
        return body + mac
    }

    private fun macKey(keys: RepoKeys, snapshotId: ByteArray): ByteArray =
        Hkdf.derive(keys.dek, keys.repoId, "MCB1 complete".toByteArray(Charsets.US_ASCII) + snapshotId)

    fun parse(bytes: ByteArray, keys: RepoKeys, expectedSnapshotId: ByteArray?): Info {
        if (bytes.size < 4 + 2 + 2 + 16 + 4 + 32) throw BackupException(ErrorCode.SNAPSHOT_INCOMPLETE, "marker too short")
        val bb = ByteBuffer.wrap(bytes)
        val magic = ByteArray(4).also { bb.get(it) }.toString(Charsets.US_ASCII)
        if (magic != Format.MAGIC_COMPLETE) throw BackupException(ErrorCode.SNAPSHOT_INCOMPLETE, "marker magic")
        val major = bb.short.toInt() and 0xffff
        bb.short
        if (major > Format.MAJOR) throw BackupException(ErrorCode.FORMAT_TOO_NEW)
        val snap = ByteArray(16).also { bb.get(it) }
        if (expectedSnapshotId != null && !snap.contentEquals(expectedSnapshotId)) throw BackupException(ErrorCode.COMPLETE_AUTH_FAILED, "snapshot id")
        val jl = bb.int
        if (jl < 0 || jl != bytes.size - (4 + 2 + 2 + 16 + 4) - 32) throw BackupException(ErrorCode.COMPLETE_AUTH_FAILED, "length")
        val bodyLen = bytes.size - 32
        val expect = Hkdf.hmac(macKey(keys, snap), bytes.copyOfRange(0, bodyLen))
        val got = bytes.copyOfRange(bodyLen, bytes.size)
        if (!MessageDigest.isEqual(expect, got)) throw BackupException(ErrorCode.COMPLETE_AUTH_FAILED)
        val m = Json.parseObject(String(bytes, 4 + 2 + 2 + 16 + 4, jl, Charsets.UTF_8))
        return Info(
            m["manifestSha256"] as String, m["manifestSize"] as Long, (m["segmentCount"] as Long).toInt(),
            m["totalBytes"] as Long, (m["files"] as? Long) ?: 0, (m["createdAt"] as? Long) ?: 0,
        )
    }

    fun snapshotIdOf(bytes: ByteArray): ByteArray {
        if (bytes.size < 4 + 2 + 2 + 16) throw BackupException(ErrorCode.SNAPSHOT_INCOMPLETE, "marker too short")
        return bytes.copyOfRange(8, 24)
    }
}
