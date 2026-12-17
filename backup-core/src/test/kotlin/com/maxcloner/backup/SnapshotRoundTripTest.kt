package com.maxcloner.backup

import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.restore.Extractor
import com.maxcloner.backup.snapshot.ManifestLine
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.WriterOptions
import com.maxcloner.backup.verify.VerifyLevel
import com.maxcloner.backup.verify.Verifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SnapshotRoundTripTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun a1_full_roundtrip_multi_segment_is_bit_exact() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src")
        val expected = TreeUtil.makeTree(src)
        val (name, out) = repo.backup(listOf(SourceSpec("u0/com.example.app", src)))
        println("segments=${out.result.segments.size} files=${out.result.files} bytes=${out.result.dataBytes} written=${out.result.bytesWritten}")
        assertTrue("test must exercise several segments", out.result.segments.size >= 2)

        for (lvl in VerifyLevel.values()) {
            val r = Verifier.verify(repo.storage, name, repo.keys, lvl)
            assertTrue("$lvl: ${r.issues}", r.ok)
        }

        val reader = SnapshotReader.open(repo.storage, name, repo.keys)
        val dest = File(tmp.root, "restored")
        val res = Extractor.extract(reader, dest, repo.fs, rewrite = { it.removePrefix("u0/com.example.app/") })
        assertEquals(out.result.files, res.files)
        TreeUtil.assertSameTree(expected, dest)
    }

    @Test
    fun a1b_file_spanning_many_segments_roundtrips() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src").also { it.mkdirs() }
        val big = ByteArray(5 * 1024 * 1024).also { java.util.Random(5).nextBytes(it) }
        File(src, "big.bin").writeBytes(big)
        val (name, out) = repo.backup(listOf(SourceSpec("", src)), WriterOptions(segmentMaxBytes = 512 * 1024L, blockSize = 64 * 1024))
        assertTrue(out.result.segments.size >= 8)
        val reader = SnapshotReader.open(repo.storage, name, repo.keys)
        val entry = reader.lines().asSequence().filterIsInstance<ManifestLine.Entry>().first().entry
        assertTrue("file must span segments", entry.blocks > 8)
        val got = reader.openFile(entry).use { it.readBytes() }
        assertEquals(big.size, got.size)
        assertTrue(big.contentEquals(got))
    }

    @Test
    fun nothing_readable_is_stored_in_plaintext() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src").also { it.mkdirs() }
        val secret = "SESSION-TOKEN-abcdef0123456789-SECRET"
        File(src, "cookies-for-secret-site.txt").writeText(secret.repeat(2000))
        val (name, _) = repo.backup(listOf(SourceSpec("u0/com.fb.app", src)))
        val root = File(repo.dir, "dest/$name")
        var scanned = 0
        for (f in root.listFiles()!!) {
            val bytes = f.readBytes()
            scanned += bytes.size
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse("secret content leaked in ${f.name}", text.contains("SESSION-TOKEN"))
            assertFalse("file name leaked in ${f.name}", text.contains("cookies-for-secret-site"))
            assertFalse("package name leaked in ${f.name}", text.contains("com.fb.app"))
        }
        assertTrue(scanned > 0)
    }

    @Test
    fun wrong_key_cannot_open_the_snapshot() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src")
        TreeUtil.makeTree(src, randomBytes = 1000)
        val (name, _) = repo.backup(listOf(SourceSpec("", src)))
        val other = TestRepo(tmp.newFolder())
        expectCode(ErrorCode.COMPLETE_AUTH_FAILED) { SnapshotReader.open(repo.storage, name, other.keys) }
        val rep = Verifier.verify(repo.storage, name, other.keys, VerifyLevel.QUICK)
        assertFalse(rep.ok)
        assertEquals(ErrorCode.COMPLETE_AUTH_FAILED, rep.issues.first().code)
    }

    @Test
    fun incompressible_data_is_not_inflated_much_and_compressible_data_shrinks() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src").also { it.mkdirs() }
        File(src, "text.txt").writeText("lorem ipsum dolor sit amet ".repeat(100_000))
        val rnd = ByteArray(1_000_000).also { java.util.Random(9).nextBytes(it) }
        File(src, "rnd.bin").writeBytes(rnd)
        val (_, out) = repo.backup(listOf(SourceSpec("", src)))
        val total = out.result.dataBytes
        println("data=$total written=${out.result.bytesWritten}")
        assertTrue("compressible part must shrink the backup", out.result.bytesWritten < total - 1_000_000)
        assertTrue(out.result.bytesWritten < total) // overhead never exceeds the savings here
    }

    @Test
    fun snapshots_are_independent_and_older_ones_survive_newer_ones() {
        val repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src")
        val e1 = TreeUtil.makeTree(src, 1, 100_000)
        val (n1, _) = repo.backup(listOf(SourceSpec("", src)))
        File(src, "tiny.txt").writeText("changed")
        val (n2, _) = repo.backup(listOf(SourceSpec("", src)))
        assertTrue(Verifier.verify(repo.storage, n1, repo.keys, VerifyLevel.DEEP).ok)
        assertTrue(Verifier.verify(repo.storage, n2, repo.keys, VerifyLevel.DEEP).ok)
        val d1 = File(tmp.root, "r1")
        Extractor.extract(SnapshotReader.open(repo.storage, n1, repo.keys), d1, repo.fs)
        TreeUtil.assertSameTree(e1, d1)
        assertEquals("hello", File(d1, "tiny.txt").readText())
    }
}
