package com.maxcloner.backup.snapshot

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.io.FsOps
import java.io.File

/**
 * Rejects paths that could escape the destination when a backup is unpacked ("zip-slip"),
 * and symlinks that point outside the tree. Used both when writing and when restoring, so a
 * hostile or damaged backup can never write outside its staging directory.
 */
object PathCheck {
    private const val MAX_PATH = 4096
    private const val MAX_SEGMENT_BYTES = 255

    fun validateRelative(path: String): String {
        if (path.isEmpty() || path.length > MAX_PATH) throw unsafe(path, "length")
        if (path.startsWith("/") || path.endsWith("/")) throw unsafe(path, "absolute or trailing slash")
        for (seg in path.split('/')) {
            if (seg.isEmpty() || seg == "." || seg == "..") throw unsafe(path, "segment '$seg'")
            if (seg.toByteArray(Charsets.UTF_8).size > MAX_SEGMENT_BYTES) throw unsafe(path, "segment too long")
        }
        for (c in path) {
            if (c < ' ' || c == '\\' || c == '\u007f') throw unsafe(path, "control or backslash")
        }
        return path
    }

    /**
     * A symlink must be relative and, resolved against its own directory, must stay inside the tree.
     * Absolute targets are rejected: they would point at the real device file system.
     */
    fun validateSymlinkTarget(linkPath: String, target: String) {
        if (target.isEmpty() || target.startsWith("/") || target.contains('\u0000')) {
            throw BackupException(ErrorCode.UNSAFE_SYMLINK, "$linkPath -> $target")
        }
        val parts = ArrayList<String>(linkPath.split('/').dropLast(1))
        for (seg in target.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> {
                    if (parts.isEmpty()) throw BackupException(ErrorCode.UNSAFE_SYMLINK, "$linkPath -> $target")
                    parts.removeAt(parts.size - 1)
                }
                else -> parts.add(seg)
            }
        }
    }

    /**
     * Resolves [rel] under [root] for writing. Refuses when any existing parent is a symlink or
     * the canonical path leaves the root. [root] itself must exist.
     */
    fun resolveForWrite(root: File, rel: String, fs: FsOps): File {
        validateRelative(rel)
        val rootCanon = root.canonicalFile
        var cur = rootCanon
        val segs = rel.split('/')
        for (i in 0 until segs.size - 1) {
            cur = File(cur, segs[i])
            val st = fs.lstat(cur)
            if (st != null && st.type == EntryType.SYMLINK) throw BackupException(ErrorCode.UNSAFE_PATH, "$rel (parent is a symlink)")
        }
        val target = File(cur, segs.last())
        val canon = target.parentFile!!.canonicalFile
        val prefix = rootCanon.path + File.separator
        if (canon.path != rootCanon.path && !canon.path.startsWith(prefix)) throw unsafe(rel, "escapes root")
        return target
    }

    private fun unsafe(p: String, why: String) = BackupException(ErrorCode.UNSAFE_PATH, "$why: ${p.take(120)}")
}
