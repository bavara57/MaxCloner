package top.niunaijun.blackboxa.backup

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.io.FileStat
import com.maxcloner.backup.io.FsOps
import java.io.File
import java.io.IOException

/**
 * File-system access for the backup core on Android. Uses android.system.Os (API 21+) so that
 * symlinks and permission bits are handled the same way on every supported Android version.
 */
class AndroidFsOps : FsOps {
    override fun lstat(f: File): FileStat? {
        val st = try {
            Os.lstat(f.path)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT || e.errno == OsConstants.ENOTDIR) return null
            throw IOException("lstat ${f.name}: ${e.message}", e)
        }
        val fmt = st.st_mode and OsConstants.S_IFMT
        val mtime = st.st_mtime * 1000L
        return when (fmt) {
            OsConstants.S_IFLNK -> FileStat(EntryType.SYMLINK, 0, 0b111_111_111, mtime, readLink(f))
            OsConstants.S_IFDIR -> FileStat(EntryType.DIR, 0, st.st_mode and 0b111_111_111, mtime, null)
            OsConstants.S_IFREG -> FileStat(EntryType.FILE, st.st_size, st.st_mode and 0b111_111_111, mtime, null)
            // sockets, FIFOs and device nodes are not data; the scanner treats "vanished" entries as skipped
            else -> null
        }
    }

    private fun readLink(f: File): String = try {
        Os.readlink(f.path)
    } catch (e: ErrnoException) {
        throw IOException("readlink ${f.name}: ${e.message}", e)
    }

    override fun setMode(f: File, mode: Int) {
        try {
            Os.chmod(f.path, mode and 0b111_111_111)
        } catch (e: ErrnoException) {
            throw IOException("chmod ${f.name}: ${e.message}", e)
        }
    }

    override fun setMtime(f: File, ms: Long) {
        f.setLastModified(ms)
    }

    override fun createSymlink(link: File, target: String) {
        try {
            Os.symlink(target, link.path)
        } catch (e: ErrnoException) {
            throw IOException("symlink ${link.name}: ${e.message}", e)
        }
    }

    override fun freeBytes(dir: File): Long {
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        if (d == null) return -1
        return try {
            val s = Os.statvfs(d.path)
            s.f_bavail * s.f_frsize
        } catch (e: ErrnoException) {
            d.usableSpace
        }
    }
}
