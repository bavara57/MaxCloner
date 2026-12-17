package com.maxcloner.backup.io

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

enum class EntryType { FILE, DIR, SYMLINK }

class FileStat(val type: EntryType, val size: Long, val mode: Int, val mtimeMs: Long, val linkTarget: String?) {
    /** Used to detect that a file changed while it was being read. */
    fun signature(): Pair<Long, Long> = size to mtimeMs
}

/**
 * Everything the core needs from the local file system beyond plain java.io.
 * [JvmFsOps] implements it with java.nio.file (JVM and Android 8+). The Android app provides an
 * implementation based on android.system.Os so that API 21-25 are covered as well.
 */
interface FsOps {
    /** Stat without following symlinks; null when the path does not exist. */
    fun lstat(f: File): FileStat?
    fun setMode(f: File, mode: Int)
    fun setMtime(f: File, ms: Long)
    fun createSymlink(link: File, target: String)
    fun freeBytes(dir: File): Long
}

class JvmFsOps : FsOps {
    override fun lstat(f: File): FileStat? {
        val p = f.toPath()
        if (!java.nio.file.Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        val isLink = java.nio.file.Files.isSymbolicLink(p)
        if (isLink) {
            val t = java.nio.file.Files.readSymbolicLink(p).toString()
            val mt = java.nio.file.Files.getLastModifiedTime(p, java.nio.file.LinkOption.NOFOLLOW_LINKS).toMillis()
            return FileStat(EntryType.SYMLINK, 0, 0b111_111_111, mt, t)
        }
        val a = java.nio.file.Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java)
        val mode = try {
            val perms = java.nio.file.Files.getPosixFilePermissions(p)
            perms.fold(0) { acc, x -> acc or (1 shl (8 - x.ordinal)) }
        } catch (e: UnsupportedOperationException) {
            0b110_100_100
        }
        val type = if (a.isDirectory) EntryType.DIR else EntryType.FILE
        return FileStat(type, if (a.isDirectory) 0 else a.size(), mode, a.lastModifiedTime().toMillis(), null)
    }

    override fun setMode(f: File, mode: Int) {
        try {
            val all = java.nio.file.attribute.PosixFilePermission.values()
            val set = HashSet<java.nio.file.attribute.PosixFilePermission>()
            for (p in all) if (mode and (1 shl (8 - p.ordinal)) != 0) set.add(p)
            java.nio.file.Files.setPosixFilePermissions(f.toPath(), set)
        } catch (e: UnsupportedOperationException) {
            // not a POSIX file system; ignore
        }
    }

    override fun setMtime(f: File, ms: Long) {
        f.setLastModified(ms)
    }

    override fun createSymlink(link: File, target: String) {
        java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(target))
    }

    override fun freeBytes(dir: File): Long = dir.usableSpace
}

/** Output that can be thrown away: closing commits it, [abort] removes any partial result. */
abstract class AbortableOutput : OutputStream() {
    abstract fun abort()
}

/**
 * Where backup sets live: a local folder, an SD card, an SAF tree (app side), a LAN peer.
 * Paths are relative, '/' separated, and validated by the implementation.
 */
interface BackupStorage {
    fun exists(path: String): Boolean
    fun size(path: String): Long
    fun list(dir: String): List<String>
    fun openRead(path: String, offset: Long = 0): InputStream
    fun openWrite(path: String): AbortableOutput
    fun delete(path: String): Boolean
    fun deleteTree(dir: String): Boolean

    /** Free bytes at the destination, or -1 when unknown. */
    fun freeBytes(): Long
}

/** A directory on the local file system. Writes go to a `.part` file and are renamed when closed. */
class LocalFileStorage(private val root: File) : BackupStorage {
    init {
        root.mkdirs()
    }

    private fun resolve(path: String): File {
        for (seg in path.split('/')) {
            if (seg == ".." || seg == "." || seg.contains('\u0000')) throw BackupException(ErrorCode.UNSAFE_PATH, path)
        }
        return File(root, path.trimStart('/'))
    }

    override fun exists(path: String) = resolve(path).exists()
    override fun size(path: String): Long = resolve(path).let { if (it.isFile) it.length() else -1L }
    override fun list(dir: String): List<String> = (resolve(dir).list() ?: emptyArray()).sorted()

    override fun openRead(path: String, offset: Long): InputStream {
        val f = resolve(path)
        if (!f.isFile) throw BackupException(ErrorCode.SEGMENT_MISSING, path)
        if (offset == 0L) return FileInputStream(f)
        val raf = RandomAccessFile(f, "r")
        raf.seek(offset)
        return object : InputStream() {
            override fun read(): Int = raf.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
            override fun close() = raf.close()
        }
    }

    override fun openWrite(path: String): AbortableOutput {
        val target = resolve(path)
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        val out = FileOutputStream(part)
        return object : AbortableOutput() {
            private var closed = false
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun close() {
                if (closed) return
                closed = true
                try {
                    out.flush()
                    out.fd.sync()
                } finally {
                    out.close()
                }
                if (target.exists() && !target.delete()) throw IOException("cannot replace $target")
                if (!part.renameTo(target)) throw IOException("cannot rename $part")
            }

            override fun abort() {
                if (closed) return
                closed = true
                try {
                    out.close()
                } catch (_: IOException) {
                }
                part.delete()
            }
        }
    }

    override fun delete(path: String): Boolean = resolve(path).delete()

    override fun deleteTree(dir: String): Boolean {
        val f = resolve(dir)
        if (!f.exists()) return true
        return deleteRecursive(f)
    }

    private fun deleteRecursive(f: File): Boolean {
        // Never follow symlinks while deleting.
        if (f.isDirectory && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
            f.listFiles()?.forEach { deleteRecursive(it) }
        }
        return f.delete()
    }

    override fun freeBytes(): Long = root.usableSpace
}
