package com.maxcloner.backup.job

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.CancelledException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.io.FsOps
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.SnapshotResult
import com.maxcloner.backup.snapshot.SnapshotWriter
import com.maxcloner.backup.snapshot.WriterOptions
import java.io.File
import java.io.FileInputStream

/** A directory tree to back up, stored under [prefix] inside the snapshot (e.g. "u0/com.app/data"). */
class SourceSpec(
    val prefix: String,
    val root: File,
    /** Return true to leave a file or directory out (caches, native libs...). Paths are relative to [root]. */
    val exclude: (relPath: String, isDir: Boolean) -> Boolean = { _, _ -> false },
)

class ScanEntry(val relPath: String, val file: File, val stat: com.maxcloner.backup.io.FileStat)

object DirectoryScanner {
    class Totals(val files: Long, val bytes: Long, val dirs: Long)

    /** Deterministic (sorted) depth-first walk that never follows symlinks. */
    fun scan(spec: SourceSpec, fs: FsOps, cancel: CancelToken, visit: (ScanEntry) -> Unit) {
        if (!spec.root.isDirectory) return
        walk(spec, fs, spec.root, "", cancel, visit)
    }

    private fun walk(spec: SourceSpec, fs: FsOps, dir: File, rel: String, cancel: CancelToken, visit: (ScanEntry) -> Unit) {
        val names = dir.list() ?: return
        names.sort()
        for (name in names) {
            cancel.throwIfCancelled()
            val f = File(dir, name)
            val r = if (rel.isEmpty()) name else "$rel/$name"
            val st = fs.lstat(f) ?: continue // vanished while scanning
            val isDir = st.type == EntryType.DIR
            if (spec.exclude(r, isDir)) continue
            visit(ScanEntry(r, f, st))
            if (isDir) walk(spec, fs, f, r, cancel, visit)
        }
    }

    fun measure(specs: List<SourceSpec>, fs: FsOps, cancel: CancelToken): Totals {
        var files = 0L
        var bytes = 0L
        var dirs = 0L
        for (s in specs) scan(s, fs, cancel) { e ->
            when (e.stat.type) {
                EntryType.FILE -> { files++; bytes += e.stat.size }
                EntryType.DIR -> dirs++
                EntryType.SYMLINK -> {}
            }
        }
        return Totals(files, bytes, dirs)
    }
}

/**
 * Backs up directory trees into one snapshot with the safety rules the design requires:
 * free space is checked before anything is written, cancellation removes only this snapshot's
 * partial output, and files that change while being read are retried and reported.
 */
class BackupRunner(
    private val storage: BackupStorage,
    private val keys: RepoKeys,
    private val fs: FsOps,
    private val workDir: File,
    private val options: WriterOptions = WriterOptions(),
) {
    class Outcome(val result: SnapshotResult, val skippedSymlinks: List<String>)

    /**
     * @param logical extra manifest lines (spaces/apps); written before the file entries
     * @throws BackupException INSUFFICIENT_SPACE before writing; CANCELLED after cleaning up
     */
    fun run(
        snapDir: String,
        snapshotId: ByteArray,
        sources: List<SourceSpec>,
        meta: SnapshotMeta,
        logical: List<Pair<String, Map<String, Any?>>> = emptyList(),
        progress: ProgressSink = ProgressSink.NONE,
        cancel: CancelToken = CancelToken.NONE,
    ): Outcome {
        progress.onProgress(Progress(Stage.SCANNING, 0, 0, 0, 0))
        val totals = DirectoryScanner.measure(sources, fs, cancel)
        progress.onProgress(Progress(Stage.CHECKING_SPACE, 0, totals.files, 0, totals.bytes))
        SpaceCheck.require(SpaceCheck.neededForBackup(totals.bytes, totals.files, options.blockSize), storage.freeBytes())

        val writer = SnapshotWriter(storage, snapDir, keys, snapshotId, workDir, meta, options, cancel)
        val skipped = ArrayList<String>()
        var filesDone = 0L
        var bytesDone = 0L
        try {
            for ((t, f) in logical) writer.addLogical(t, f)
            for (spec in sources) {
                DirectoryScanner.scan(spec, fs, cancel) { e ->
                    val path = if (spec.prefix.isEmpty()) e.relPath else "${spec.prefix}/${e.relPath}"
                    when (e.stat.type) {
                        EntryType.DIR -> writer.addDirectory(path, e.stat.mode, e.stat.mtimeMs)
                        EntryType.SYMLINK -> try {
                            writer.addSymlink(path, e.stat.linkTarget ?: "", e.stat.mode, e.stat.mtimeMs)
                        } catch (ex: BackupException) {
                            if (ex.errorCode == ErrorCode.UNSAFE_SYMLINK) skipped.add(path) else throw ex
                        }
                        EntryType.FILE -> {
                            val entry = writer.addFile(
                                path, e.stat.mode, e.stat.mtimeMs,
                                opener = { FileInputStream(e.file) },
                                stat = { fs.lstat(e.file)?.let { it.size to it.mtimeMs } ?: (-1L to -1L) },
                            )
                            filesDone++
                            bytesDone += entry.size
                            progress.onProgress(Progress(Stage.WRITING, filesDone, totals.files, bytesDone, totals.bytes, path))
                        }
                    }
                }
            }
            val result = writer.finish()
            progress.onProgress(Progress(Stage.DONE, filesDone, totals.files, bytesDone, totals.bytes))
            return Outcome(result, skipped)
        } catch (c: CancelledException) {
            writer.abort(deleteOutput = true)
            throw c
        } catch (t: Throwable) {
            writer.abort(deleteOutput = true)
            throw t
        }
    }
}
