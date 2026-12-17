package com.maxcloner.backup.verify

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.format.BlockReader
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.format.IoUtil
import com.maxcloner.backup.format.StreamHeader
import com.maxcloner.backup.format.StreamKeys
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.snapshot.ManifestEnd
import com.maxcloner.backup.snapshot.ManifestLine
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.SnapshotWriter
import java.security.MessageDigest

enum class VerifyLevel {
    /** COMPLETE marker + manifest hash/structure + every segment present with the right size. Seconds. */
    QUICK,

    /** QUICK + every block of every segment authenticated and every segment hash compared. Reads the whole backup once. */
    STANDARD,

    /** STANDARD + every file decrypted and its SHA-256 compared with the manifest. Reads the whole backup twice. */
    DEEP,
}

class Issue(val code: ErrorCode, val where: String, val detail: String? = null) {
    override fun toString() = "${code.code} ${code.summary} [$where]" + (detail?.let { ": $it" } ?: "")
}

class VerifyReport(
    val level: VerifyLevel,
    val issues: List<Issue>,
    val warnings: List<String>,
    val files: Long,
    val bytesChecked: Long,
    val segmentsChecked: Int,
) {
    val ok: Boolean get() = issues.isEmpty()
}

/**
 * Checks a snapshot without modifying anything. Integrity problems are collected into the report
 * (so one damaged segment does not hide the others); only cancellation is thrown.
 */
object Verifier {
    fun verify(
        storage: BackupStorage,
        snapDir: String,
        keys: RepoKeys,
        level: VerifyLevel,
        cancel: CancelToken = CancelToken.NONE,
        progress: ProgressSink = ProgressSink.NONE,
    ): VerifyReport {
        val issues = ArrayList<Issue>()
        val warnings = ArrayList<String>()
        var bytes = 0L

        val reader = try {
            SnapshotReader.open(storage, snapDir, keys)
        } catch (e: BackupException) {
            issues.add(Issue(e.errorCode, snapDir, e.message))
            return VerifyReport(level, issues, warnings, 0, 0, 0)
        }

        // 1. manifest file: hash and size against the authenticated COMPLETE marker
        val mpath = "$snapDir/${SnapshotWriter.MANIFEST_NAME}"
        val msize = storage.size(mpath)
        if (msize != reader.complete.manifestSize) issues.add(Issue(ErrorCode.MANIFEST_HASH_MISMATCH, mpath, "size $msize != ${reader.complete.manifestSize}"))
        else {
            val md = IoUtil.sha256()
            storage.openRead(mpath).use { s ->
                val b = ByteArray(64 * 1024)
                while (true) {
                    cancel.throwIfCancelled()
                    val n = s.read(b)
                    if (n < 0) break
                    md.update(b, 0, n)
                }
            }
            if (!Hex.encode(md.digest()).equals(reader.complete.manifestSha256, true)) issues.add(Issue(ErrorCode.MANIFEST_HASH_MISMATCH, mpath))
        }

        // 2. manifest content (this authenticates every manifest block)
        var end: ManifestEnd? = null
        var files = 0L
        var dataBytes = 0L
        try {
            reader.lines().use { it ->
                while (it.hasNext()) {
                    cancel.throwIfCancelled()
                    when (val l = it.next()) {
                        is ManifestLine.Entry -> {
                            if (l.entry.type == EntryType.FILE) { files++; dataBytes += l.entry.size }
                            if (l.entry.unstable) warnings.add("File changed while it was backed up: ${l.entry.path}")
                        }
                        is ManifestLine.End -> end = l.end
                        else -> {}
                    }
                }
            }
        } catch (e: BackupException) {
            issues.add(Issue(e.errorCode, mpath, e.message))
            return VerifyReport(level, issues, warnings, files, bytes, 0)
        }
        val endRec = end
        if (endRec == null) {
            issues.add(Issue(ErrorCode.MANIFEST_INVALID, mpath, "no end record"))
            return VerifyReport(level, issues, warnings, files, bytes, 0)
        }
        if (endRec.files != files) issues.add(Issue(ErrorCode.MANIFEST_INVALID, mpath, "file count ${endRec.files} != $files"))
        if (endRec.segments.size != reader.complete.segmentCount) issues.add(Issue(ErrorCode.MANIFEST_INVALID, mpath, "segment count"))

        // 3. every segment present with the recorded size
        for (s in endRec.segments) {
            val p = reader.segmentPath(s.index)
            val sz = storage.size(p)
            if (sz < 0) issues.add(Issue(ErrorCode.SEGMENT_MISSING, p))
            else if (sz != s.size) issues.add(Issue(ErrorCode.SEGMENT_SIZE_MISMATCH, p, "$sz != ${s.size}"))
        }
        if (level == VerifyLevel.QUICK) return VerifyReport(level, issues, warnings, files, bytes, endRec.segments.size)

        // 4. STANDARD: authenticate every block of every segment
        var done = 0
        val damaged = HashSet<Int>()
        for (s in endRec.segments) {
            val p = reader.segmentPath(s.index)
            if (storage.size(p) < 0) { damaged.add(s.index); continue }
            try {
                storage.openRead(p).use { stream ->
                    val hdr = StreamHeader.read(stream, Format.MAGIC_SEGMENT)
                    if (hdr.index != s.index || !hdr.snapshotId.contentEquals(reader.snapshotId) || !hdr.repoId.contentEquals(keys.repoId)) {
                        throw BackupException(ErrorCode.SEGMENT_HEADER_INVALID, p)
                    }
                    val br = BlockReader(stream, hdr, StreamKeys.derive(keys, reader.snapshotId, "segment", s.index))
                    while (true) {
                        cancel.throwIfCancelled()
                        br.next() ?: break
                    }
                    bytes += br.bytesRead
                    if (br.dataBlocks != s.dataBlocks || br.dataBytes != s.dataBytes) issues.add(Issue(ErrorCode.SEGMENT_TRAILER_MISMATCH, p, "counts differ from manifest"))
                    if (!MessageDigest.isEqual(br.fileSha256(), Hex.decode(s.sha256))) issues.add(Issue(ErrorCode.SEGMENT_HASH_MISMATCH, p))
                }
            } catch (e: BackupException) {
                if (e.errorCode == ErrorCode.CANCELLED) throw e
                issues.add(Issue(e.errorCode, p, e.message))
                damaged.add(s.index)
            }
            done++
            progress.onProgress(Progress(Stage.VERIFYING, done.toLong(), endRec.segments.size.toLong(), bytes, 0, p))
        }
        if (level == VerifyLevel.STANDARD) {
            return VerifyReport(level, issues, warnings, files, bytes, done)
        }

        // 5. DEEP: decrypt each file and compare its SHA-256
        var filesDone = 0L
        val buf = ByteArray(64 * 1024)
        reader.lines().use { it ->
            while (it.hasNext()) {
                cancel.throwIfCancelled()
                val l = it.next()
                if (l !is ManifestLine.Entry || l.entry.type != EntryType.FILE) continue
                val e = l.entry
                if (e.blocks > 0 && (e.seg in damaged)) {
                    issues.add(Issue(ErrorCode.FILE_HASH_MISMATCH, e.path, "stored in a damaged segment"))
                    continue
                }
                try {
                    if (e.blocks == 0L) {
                        if (e.size != 0L) throw BackupException(ErrorCode.FILE_SIZE_MISMATCH, e.path)
                    } else reader.openFile(e).use { s ->
                        while (s.read(buf) >= 0) cancel.throwIfCancelled()
                    }
                } catch (ex: BackupException) {
                    if (ex.errorCode == ErrorCode.CANCELLED) throw ex
                    issues.add(Issue(ex.errorCode, e.path, ex.message))
                }
                filesDone++
                progress.onProgress(Progress(Stage.VERIFYING, filesDone, files, 0, dataBytes, e.path))
            }
        }
        return VerifyReport(level, issues, warnings, files, bytes, done)
    }
}
