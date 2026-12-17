package com.maxcloner.backup.restore

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.io.FsOps
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.SpaceCheck
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.snapshot.FileEntry
import com.maxcloner.backup.snapshot.ManifestLine
import com.maxcloner.backup.snapshot.PathCheck
import com.maxcloner.backup.snapshot.SnapshotReader
import java.io.File
import java.io.FileOutputStream

class ExtractResult(val files: Long, val dirs: Long, val symlinks: Long, val bytes: Long, val skipped: List<String>)

/**
 * Unpacks selected entries of a snapshot into a *staging* directory. Every path is validated, every
 * file is hash-verified while it is written, and nothing outside [destRoot] is ever touched. The
 * caller commits staging into the live data only after this returns successfully (design 2.8).
 */
object Extractor {
    fun extract(
        reader: SnapshotReader,
        destRoot: File,
        fs: FsOps,
        filter: (FileEntry) -> Boolean = { true },
        /** Maps a path stored in the backup to the path below [destRoot] (e.g. remapping a space id). */
        rewrite: (String) -> String = { it },
        progress: ProgressSink = ProgressSink.NONE,
        cancel: CancelToken = CancelToken.NONE,
        checkSpace: Boolean = true,
    ): ExtractResult {
        destRoot.mkdirs()
        // First pass over the manifest only: totals for the space check and progress.
        var wantFiles = 0L
        var wantBytes = 0L
        reader.lines().use { it ->
            while (it.hasNext()) {
                val l = it.next()
                if (l is ManifestLine.Entry && filter(l.entry)) {
                    wantFiles++
                    wantBytes += l.entry.size
                }
            }
        }
        progress.onProgress(Progress(Stage.CHECKING_SPACE, 0, wantFiles, 0, wantBytes))
        if (checkSpace) SpaceCheck.require(SpaceCheck.neededForRestore(wantBytes, wantFiles), fs.freeBytes(destRoot))

        val dirsToFix = ArrayList<Triple<File, Int, Long>>()
        val skipped = ArrayList<String>()
        var files = 0L
        var dirs = 0L
        var links = 0L
        var bytes = 0L
        reader.lines().use { it ->
            while (it.hasNext()) {
                cancel.throwIfCancelled()
                val l = it.next()
                if (l !is ManifestLine.Entry || !filter(l.entry)) continue
                val e = l.entry
                val rel = rewrite(e.path)
                when (e.type) {
                    EntryType.DIR -> {
                        val d = PathCheck.resolveForWrite(destRoot, rel, fs)
                        if (!d.isDirectory && !d.mkdirs()) throw BackupException(ErrorCode.IO_ERROR, "mkdir $rel")
                        dirsToFix.add(Triple(d, e.mode, e.mtimeMs))
                        dirs++
                    }
                    EntryType.SYMLINK -> {
                        val target = e.link ?: throw BackupException(ErrorCode.MANIFEST_INVALID, "symlink without target")
                        try {
                            PathCheck.validateSymlinkTarget(rel, target)
                        } catch (ex: BackupException) {
                            skipped.add(rel)
                            continue
                        }
                        val f = PathCheck.resolveForWrite(destRoot, rel, fs)
                        f.parentFile?.mkdirs()
                        if (fs.lstat(f) != null) throw BackupException(ErrorCode.DUPLICATE_PATH, rel)
                        fs.createSymlink(f, target)
                        links++
                    }
                    EntryType.FILE -> {
                        val f = PathCheck.resolveForWrite(destRoot, rel, fs)
                        f.parentFile?.mkdirs()
                        if (fs.lstat(f) != null) throw BackupException(ErrorCode.DUPLICATE_PATH, rel)
                        var ok = false
                        try {
                            FileOutputStream(f).use { out ->
                                if (e.blocks > 0) reader.openFile(e).use { inp -> inp.copyTo(out, 64 * 1024) }
                                else verifyEmpty(e)
                            }
                            ok = true
                        } finally {
                            if (!ok) f.delete() // never leave a half-written or unverified file behind
                        }
                        fs.setMode(f, e.mode or 0b110_000_000)
                        fs.setMtime(f, e.mtimeMs)
                        files++
                        bytes += e.size
                        progress.onProgress(Progress(Stage.EXTRACTING, files, wantFiles, bytes, wantBytes, rel))
                    }
                }
            }
        }
        // Directories last, deepest first, so setting a read-only mode or an mtime does not get undone.
        for ((d, mode, mt) in dirsToFix.sortedByDescending { it.first.path.length }) {
            fs.setMode(d, mode or 0b111_000_000)
            fs.setMtime(d, mt)
        }
        progress.onProgress(Progress(Stage.DONE, files, wantFiles, bytes, wantBytes))
        return ExtractResult(files, dirs, links, bytes, skipped)
    }

    private fun verifyEmpty(e: FileEntry) {
        if (e.size != 0L) throw BackupException(ErrorCode.FILE_SIZE_MISMATCH, e.path)
    }
}
