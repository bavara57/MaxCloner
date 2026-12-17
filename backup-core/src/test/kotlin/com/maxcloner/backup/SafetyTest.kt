package com.maxcloner.backup

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.CancelledException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.io.AbortableOutput
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.io.FsOps
import com.maxcloner.backup.io.JvmFsOps
import com.maxcloner.backup.io.LocalFileStorage
import com.maxcloner.backup.job.BackupRunner
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.restore.Extractor
import com.maxcloner.backup.snapshot.PathCheck
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.SnapshotWriter
import com.maxcloner.backup.snapshot.WriterOptions
import com.maxcloner.backup.verify.VerifyLevel
import com.maxcloner.backup.verify.Verifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/** Cancellation, failures, free-space checks, unsafe paths, files that change while being read. */
class SafetyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun repoWithOldSnapshot(): Triple<TestRepo, File, String> {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src")
        TreeUtil.makeTree(src)
        val (n, _) = repo.backup(listOf(SourceSpec("p", src)), name = "snap-old")
        return Triple(repo, src, n)
    }

    private fun assertOldIntact(repo: TestRepo, old: String) {
        val r = Verifier.verify(repo.storage, old, repo.keys, VerifyLevel.DEEP)
        assertTrue("older snapshot damaged: ${r.issues}", r.ok)
    }

    @Test
    fun cancel_midway_removes_only_the_partial_snapshot() {
        val (repo, src, old) = repoWithOldSnapshot()
        val cancel = CancelToken()
        var files = 0
        val runner = BackupRunner(repo.storage, repo.keys, repo.fs, repo.work, WriterOptions(segmentMaxBytes = 1L shl 20, blockSize = 64 * 1024))
        try {
            runner.run("snap-new", repo.newSnapshotId(), listOf(SourceSpec("p", src)), SnapshotMeta(), emptyList(),
                ProgressSink { if (++files == 3) cancel.cancel() }, cancel)
            fail("must be cancelled")
        } catch (e: CancelledException) {
            assertEquals(ErrorCode.CANCELLED, e.errorCode)
        }
        assertFalse("partial snapshot must be removed", File(repo.dir, "dest/snap-new").exists())
        assertTrue("no plaintext/encrypted spool left behind", repo.work.listFiles()!!.isEmpty())
        assertOldIntact(repo, old)
    }

    /** Wraps a storage and fails after [limit] bytes were written through it. */
    private class FaultyStorage(private val d: BackupStorage, private val limit: Long) : BackupStorage by d {
        var written = 0L
        override fun openWrite(path: String): AbortableOutput {
            val inner = d.openWrite(path)
            return object : AbortableOutput() {
                override fun write(b: Int) { count(1); inner.write(b) }
                override fun write(b: ByteArray, off: Int, len: Int) { count(len); inner.write(b, off, len) }
                private fun count(n: Int) {
                    written += n
                    if (written > limit) throw IOException("injected: disk full / unplugged")
                }
                override fun flush() = inner.flush()
                override fun close() = inner.close()
                override fun abort() = inner.abort()
            }
        }
    }

    @Test
    fun io_failure_at_any_point_leaves_no_complete_snapshot_and_old_data_intact() {
        val (repo, src, old) = repoWithOldSnapshot()
        // sweep the failure point across the whole write, including the manifest and COMPLETE
        val total = File(repo.dir, "dest/snap-old").listFiles()!!.sumOf { it.length() }
        val points = (1..12).map { total * it / 13 } + listOf(10L, 100L, total - 30, total + 200)
        var injected = 0
        for ((i, p) in points.withIndex()) {
            val faulty = FaultyStorage(repo.storage, p)
            try {
                repo.backup(listOf(SourceSpec("p", src)), name = "snap-f$i", runnerStorage = faulty,
                    options = WriterOptions(segmentMaxBytes = 2L shl 20, blockSize = 64 * 1024))
                // total + 200 may be enough to finish: then it must be a valid snapshot
                assertTrue(Verifier.verify(repo.storage, "snap-f$i", repo.keys, VerifyLevel.DEEP).ok)
            } catch (e: IOException) {
                injected++
                assertFalse("failed snapshot snap-f$i must not exist", File(repo.dir, "dest/snap-f$i").exists())
            }
            assertOldIntact(repo, old)
        }
        assertTrue("fault injection must have triggered", injected >= 10)
        assertTrue(repo.work.listFiles()!!.isEmpty())
    }

    @Test
    fun not_enough_space_is_refused_before_anything_is_written() {
        val (repo, src, old) = repoWithOldSnapshot()
        val small = object : BackupStorage by repo.storage {
            override fun freeBytes() = 10_000L
        }
        expectCode(ErrorCode.INSUFFICIENT_SPACE) {
            repo.backup(listOf(SourceSpec("p", src)), name = "snap-nospace", runnerStorage = small)
        }
        assertFalse(File(repo.dir, "dest/snap-nospace").exists())
        assertOldIntact(repo, old)
    }

    @Test
    fun not_enough_space_for_restore_is_refused_and_destination_stays_empty() {
        val (repo, _, old) = repoWithOldSnapshot()
        val tight = object : FsOps by JvmFsOps() {
            override fun freeBytes(dir: File) = 100_000L
        }
        val dest = File(tmp.root, "staging")
        expectCode(ErrorCode.INSUFFICIENT_SPACE) {
            Extractor.extract(SnapshotReader.open(repo.storage, old, repo.keys), dest, tight)
        }
        assertTrue(dest.list().isNullOrEmpty())
    }

    @Test
    fun unknown_free_space_does_not_block() {
        val (repo, src, _) = repoWithOldSnapshot()
        val unknown = object : BackupStorage by repo.storage {
            override fun freeBytes() = -1L
        }
        repo.backup(listOf(SourceSpec("p", src)), name = "snap-unknown", runnerStorage = unknown)
    }

    @Test
    fun unsafe_paths_are_rejected_when_writing_and_unpacking() {
        for (bad in listOf("", "/abs", "a/../b", "../x", "a//b", "a/./b", "a\\b", "a/", "x\u0000y", "a/" + "n".repeat(300))) {
            try {
                PathCheck.validateRelative(bad); fail("accepted '$bad'")
            } catch (e: BackupException) {
                assertEquals(ErrorCode.UNSAFE_PATH, e.errorCode)
            }
        }
        PathCheck.validateRelative("u0/com.app/data/files/ข้อมูล.txt")
        for ((link, target) in listOf("a/l" to "/etc/passwd", "l" to "../x", "a/b/l" to "../../../x", "l" to "")) {
            expectCode(ErrorCode.UNSAFE_SYMLINK) { PathCheck.validateSymlinkTarget(link, target) }
        }
        PathCheck.validateSymlinkTarget("a/b/l", "../c/d")
        PathCheck.validateSymlinkTarget("a/l", "../a/x")

        // writer refuses unsafe and duplicate paths
        val repo = TestRepo(tmp.newFolder())
        val w = SnapshotWriter(repo.storage, "s", repo.keys, repo.newSnapshotId(), repo.work, SnapshotMeta())
        expectCode(ErrorCode.UNSAFE_PATH) { w.addDirectory("../evil", 0x1ed, 0) }
        w.addDirectory("ok", 0x1ed, 0)
        expectCode(ErrorCode.DUPLICATE_PATH) { w.addDirectory("ok", 0x1ed, 0) }
        w.abort()
    }

    @Test
    fun extraction_never_writes_outside_the_destination_or_through_symlinks() {
        val repo = TestRepo(tmp.newFolder())
        // a snapshot whose entries try to use an in-tree symlink as a stepping stone
        val w = SnapshotWriter(repo.storage, "s", repo.keys, repo.newSnapshotId(), repo.work, SnapshotMeta())
        w.addDirectory("real", 0x1ed, 0)
        w.addSymlink("hop", "real", 0x1ff, 0)
        w.addFile("hop/pwned.txt", 0x1a4, 0, { "data".byteInputStream() })
        w.finish()
        val dest = File(tmp.root, "dest-x")
        expectCode(ErrorCode.UNSAFE_PATH) { Extractor.extract(SnapshotReader.open(repo.storage, "s", repo.keys), dest, repo.fs) }
        assertFalse(File(dest, "real/pwned.txt").exists())

        // a rewrite that tries to climb out
        val ok = TestRepo(tmp.newFolder())
        val w2 = SnapshotWriter(ok.storage, "s", ok.keys, ok.newSnapshotId(), ok.work, SnapshotMeta())
        w2.addFile("f.txt", 0x1a4, 0, { "x".byteInputStream() })
        w2.finish()
        val dest2 = File(tmp.root, "inner/dest")
        expectCode(ErrorCode.UNSAFE_PATH) {
            Extractor.extract(SnapshotReader.open(ok.storage, "s", ok.keys), dest2, ok.fs, rewrite = { "../../outside/$it" })
        }
        assertFalse(File(tmp.root, "outside").exists())
    }

    @Test
    fun absolute_symlink_in_source_is_skipped_not_followed() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src").also { it.mkdirs() }
        File(src, "f.txt").writeText("x")
        Files.createSymbolicLink(File(src, "danger").toPath(), java.nio.file.Paths.get("/etc"))
        val (name, out) = repo.backup(listOf(SourceSpec("", src)))
        assertEquals(listOf("danger"), out.skippedSymlinks)
        val dest = File(tmp.root, "d")
        Extractor.extract(SnapshotReader.open(repo.storage, name, repo.keys), dest, repo.fs)
        assertFalse(File(dest, "danger").exists())
    }

    @Test
    fun file_that_changes_once_while_read_is_re_read_and_ends_stable() {
        val repo = TestRepo(tmp.newFolder())
        val w = SnapshotWriter(repo.storage, "s", repo.keys, repo.newSnapshotId(), repo.work, SnapshotMeta(),
            WriterOptions(stabilityRetries = 2, blockSize = 4096))
        var opens = 0
        var statCalls = 0
        val e = w.addFile("db.sqlite", 0x1a4, 5, opener = {
            opens++
            ("v$opens-" + "x".repeat(1000)).byteInputStream()
        }, stat = {
            // attempt 1: size/mtime differ before vs after; attempt 2: stable
            statCalls++
            if (statCalls == 1) 100L to 1L else if (statCalls == 2) 101L to 2L else (("v2-" + "x".repeat(1000)).length.toLong()) to 3L
        })
        w.finish()
        assertEquals(2, opens)
        assertFalse(e.unstable)
        val r = SnapshotReader.open(repo.storage, "s", repo.keys)
        assertTrue(r.openFile(e).use { it.readBytes().toString(Charsets.UTF_8).startsWith("v2-") })
        assertTrue(Verifier.verify(repo.storage, "s", repo.keys, VerifyLevel.DEEP).ok)
    }

    @Test
    fun file_that_never_settles_is_flagged_unstable_and_reported() {
        val repo = TestRepo(tmp.newFolder())
        val w = SnapshotWriter(repo.storage, "s", repo.keys, repo.newSnapshotId(), repo.work, SnapshotMeta(), WriterOptions(stabilityRetries = 1))
        var n = 0L
        val e = w.addFile("hot.db", 0x1a4, 5, opener = { ByteArray(100).inputStream() as InputStream }, stat = { (100L to ++n) })
        val res = w.finish()
        assertTrue(e.unstable)
        assertEquals(1, res.unstableFiles)
        val rep = Verifier.verify(repo.storage, "s", repo.keys, VerifyLevel.DEEP)
        assertTrue(rep.ok) // data is intact; it is just not guaranteed consistent
        assertTrue(rep.warnings.single().contains("hot.db"))
    }

    @Test
    fun source_files_are_never_modified_by_a_backup() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src")
        TreeUtil.makeTree(src)
        val before = TreeUtil.hashes(src)
        repo.backup(listOf(SourceSpec("p", src)))
        assertEquals(before, TreeUtil.hashes(src))
    }
}
