package com.maxcloner.backup

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.RepoHeader
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.io.FsOps
import com.maxcloner.backup.io.JvmFsOps
import com.maxcloner.backup.io.LocalFileStorage
import com.maxcloner.backup.job.BackupRunner
import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.WriterOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random

/** Small iteration count keeps the suite fast; one dedicated test uses the production default. */
const val TEST_ITER = 1000
val TEST_PASSWORD = "correct horse battery staple".toCharArray()

class TestRepo(val dir: File) {
    val created = RepoHeader.create(TEST_PASSWORD, iterations = TEST_ITER)
    val keys: RepoKeys get() = created.keys
    val storage = LocalFileStorage(File(dir, "dest"))
    val work = File(dir, "work").also { it.mkdirs() }
    val fs: FsOps = JvmFsOps()
    var snapCounter = 0

    fun newSnapshotId(): ByteArray = ByteArray(16).also { Random(snapCounter.toLong() + 77).nextBytes(it) }

    fun backup(
        sources: List<SourceSpec>,
        options: WriterOptions = WriterOptions(segmentMaxBytes = 2L shl 20, blockSize = 64 * 1024),
        name: String = "snap-${++snapCounter}",
        meta: SnapshotMeta = SnapshotMeta(appVersion = "4.1.0-test", engineSchema = 1, createdAt = 1_700_000_000_000L),
        runnerStorage: com.maxcloner.backup.io.BackupStorage = storage,
    ): Pair<String, BackupRunner.Outcome> {
        val id = ByteArray(16).also { Random((name.hashCode()).toLong()).nextBytes(it) }
        val r = BackupRunner(runnerStorage, keys, fs, work, options)
        return name to r.run(name, id, sources, meta)
    }
}

object TreeUtil {
    fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { s ->
            val b = ByteArray(1 shl 16)
            while (true) {
                val n = s.read(b)
                if (n < 0) break
                d.update(b, 0, n)
            }
        }
        return Hex.encode(d.digest())
    }

    /** Builds a varied tree: empty file, tiny, compressible, random, nested dirs, unicode, symlink, odd modes. */
    fun makeTree(root: File, seed: Long = 1, randomBytes: Int = 3 * 1024 * 1024): Map<String, String> {
        val rnd = Random(seed)
        root.mkdirs()
        fun write(rel: String, bytes: ByteArray, mode: Int? = null, mtime: Long = 1_600_000_000_000L + rnd.nextInt(1000) * 1000L) {
            val f = File(root, rel)
            f.parentFile.mkdirs()
            f.writeBytes(bytes)
            f.setLastModified(mtime)
            if (mode != null) JvmFsOps().setMode(f, mode)
        }
        write("empty.bin", ByteArray(0))
        write("tiny.txt", "hello".toByteArray())
        write("databases/main.db", ByteArray(200_000) { (it % 251).toByte() }, 0b110_110_000)
        write("shared_prefs/prefs.xml", ("<map>" + "<string name=\"k\">v</string>".repeat(5000) + "</map>").toByteArray())
        write("files/random.bin", ByteArray(randomBytes).also { rnd.nextBytes(it) })
        write("files/ไทย/ข้อมูล.txt", "สวัสดี".toByteArray())
        write("files/deep/a/b/c/d/e.dat", ByteArray(70_000).also { rnd.nextBytes(it) })
        write("files/exact-block.bin", ByteArray(64 * 1024).also { rnd.nextBytes(it) })
        File(root, "files/emptydir").mkdirs()
        Files.createSymbolicLink(File(root, "files/link-to-tiny").toPath(), java.nio.file.Paths.get("../tiny.txt"))
        return hashes(root)
    }

    /** relative path -> "F:<sha256>:<mode>" | "D" | "L:<target>" */
    fun hashes(root: File): Map<String, String> {
        val out = java.util.TreeMap<String, String>()
        val fs = JvmFsOps()
        fun walk(dir: File, rel: String) {
            for (n in dir.list()!!.sorted()) {
                val f = File(dir, n)
                val r = if (rel.isEmpty()) n else "$rel/$n"
                val st = fs.lstat(f)!!
                when (st.type) {
                    EntryType.DIR -> { out[r] = "D:${st.mode}"; walk(f, r) }
                    EntryType.SYMLINK -> out[r] = "L:${st.linkTarget}"
                    EntryType.FILE -> out[r] = "F:${sha256(f)}:${st.mode}:${st.mtimeMs / 1000}"
                }
            }
        }
        walk(root, "")
        return out
    }

    fun assertSameTree(expected: Map<String, String>, actualRoot: File) {
        val actual = hashes(actualRoot)
        assertEquals("entry set", expected.keys, actual.keys)
        for ((k, v) in expected) {
            // directory mtimes are not compared (they change as children are created)
            assertEquals("entry $k", v, actual[k])
        }
    }
}

fun expectCode(code: ErrorCode, block: () -> Unit) {
    try {
        block()
    } catch (e: BackupException) {
        assertEquals("unexpected: ${e.message}", code, e.errorCode)
        return
    }
    fail("expected ${code.code} but nothing was thrown")
}

fun flipBit(f: File, pos: Long, bit: Int = 0) {
    java.io.RandomAccessFile(f, "rw").use { r ->
        r.seek(pos)
        val b = r.read()
        r.seek(pos)
        r.write(b xor (1 shl bit))
    }
}

fun assertTrueMsg(msg: String, c: Boolean) = assertTrue(msg, c)
