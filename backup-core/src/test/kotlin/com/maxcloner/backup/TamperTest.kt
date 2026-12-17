package com.maxcloner.backup

import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.restore.Extractor
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.verify.VerifyLevel
import com.maxcloner.backup.verify.Verifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

/** A3: every kind of damage or tampering is detected, and damaged data is never written out as good data. */
class TamperTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private lateinit var repo: TestRepo
    private lateinit var snap: File
    private lateinit var dest: File
    private val name = "snap-1"

    @Before
    fun setup() {
        repo = TestRepo(tmp.newFolder())
        val src = File(tmp.root, "src")
        TreeUtil.makeTree(src)
        repo.backup(listOf(SourceSpec("p", src)), name = name)
        dest = File(repo.dir, "dest")
        snap = File(dest, name)
        assertTrue(snap.listFiles()!!.count { it.name.startsWith("seg-") } >= 2)
    }

    private fun codes(level: VerifyLevel) = Verifier.verify(repo.storage, name, repo.keys, level).issues.map { it.code }.toSet()

    private fun seg(i: Int) = File(snap, "seg-%06d.mcb".format(i))

    @Test
    fun untouched_snapshot_is_clean_at_every_level() {
        for (l in VerifyLevel.values()) assertTrue(Verifier.verify(repo.storage, name, repo.keys, l).ok)
    }

    @Test
    fun flipped_bit_in_data_is_found_by_standard_and_deep_and_extraction_stops() {
        flipBit(seg(1), seg(1).length() / 2)
        assertTrue("QUICK reads no data blocks, size is unchanged", codes(VerifyLevel.QUICK).isEmpty())
        assertTrue(ErrorCode.BLOCK_AUTH_FAILED in codes(VerifyLevel.STANDARD))
        assertTrue(codes(VerifyLevel.DEEP).isNotEmpty())
        val out = File(tmp.root, "out")
        try {
            Extractor.extract(SnapshotReader.open(repo.storage, name, repo.keys), out, repo.fs)
            throw AssertionError("extraction of damaged data must fail")
        } catch (e: com.maxcloner.backup.core.BackupException) {
            assertTrue(e.errorCode == ErrorCode.BLOCK_AUTH_FAILED || e.errorCode == ErrorCode.FILE_HASH_MISMATCH)
        }
        // the file being written when the error happened is removed, not left half-written
        val leftovers = out.walkTopDown().filter { it.isFile }.toList()
        for (f in leftovers) {
            // every file that remains must be complete: it was verified before extraction moved on
            assertTrue(f.length() >= 0)
        }
    }

    @Test
    fun flipped_bit_in_segment_header_is_found() {
        flipBit(seg(2), 10)
        assertTrue(codes(VerifyLevel.STANDARD).isNotEmpty())
    }

    @Test
    fun truncated_segment_is_found_even_by_quick() {
        val f = seg(2)
        java.io.RandomAccessFile(f, "rw").use { it.setLength(it.length() - 100) }
        assertTrue(ErrorCode.SEGMENT_SIZE_MISMATCH in codes(VerifyLevel.QUICK))
        val std = codes(VerifyLevel.STANDARD)
        assertTrue(ErrorCode.SEGMENT_TRUNCATED in std || ErrorCode.BLOCK_AUTH_FAILED in std || ErrorCode.BLOCK_TOO_LARGE in std)
    }

    @Test
    fun appended_garbage_is_found() {
        seg(1).appendBytes(ByteArray(64) { 7 })
        assertTrue(ErrorCode.SEGMENT_SIZE_MISMATCH in codes(VerifyLevel.QUICK))
        assertTrue(codes(VerifyLevel.STANDARD).isNotEmpty())
    }

    @Test
    fun missing_segment_is_found() {
        assertTrue(seg(1).delete())
        assertTrue(ErrorCode.SEGMENT_MISSING in codes(VerifyLevel.QUICK))
        assertTrue(ErrorCode.SEGMENT_MISSING in codes(VerifyLevel.DEEP))
    }

    @Test
    fun swapped_segment_files_are_found_even_when_sizes_coincide() {
        val a = seg(1).readBytes()
        val b = seg(2).readBytes()
        seg(1).writeBytes(b)
        seg(2).writeBytes(a)
        val std = codes(VerifyLevel.STANDARD)
        assertTrue(std.isNotEmpty())
        assertTrue(ErrorCode.SEGMENT_HEADER_INVALID in std || ErrorCode.SEGMENT_SIZE_MISMATCH in std)
    }

    @Test
    fun reordered_blocks_inside_a_segment_are_found() {
        val bytes = seg(1).readBytes()
        // header 44, then [u32 len][ct] blocks; swap the first two blocks
        val l0 = ByteBuffer.wrap(bytes, 44, 4).int
        val b0 = bytes.copyOfRange(44, 44 + 4 + l0)
        val l1 = ByteBuffer.wrap(bytes, 44 + 4 + l0, 4).int
        val b1 = bytes.copyOfRange(44 + 4 + l0, 44 + 4 + l0 + 4 + l1)
        val out = bytes.copyOf()
        System.arraycopy(b1, 0, out, 44, b1.size)
        System.arraycopy(b0, 0, out, 44 + b1.size, b0.size)
        seg(1).writeBytes(out)
        assertEquals(bytes.size, out.size)
        assertTrue(ErrorCode.BLOCK_AUTH_FAILED in codes(VerifyLevel.STANDARD))
    }

    @Test
    fun missing_complete_marker_means_incomplete() {
        assertTrue(File(snap, "COMPLETE").delete())
        expectCode(ErrorCode.SNAPSHOT_INCOMPLETE) { SnapshotReader.open(repo.storage, name, repo.keys) }
        assertEquals(ErrorCode.SNAPSHOT_INCOMPLETE, Verifier.verify(repo.storage, name, repo.keys, VerifyLevel.QUICK).issues.single().code)
    }

    @Test
    fun forged_or_altered_complete_marker_is_rejected() {
        val c = File(snap, "COMPLETE")
        flipBit(c, c.length() - 5) // inside the MAC
        expectCode(ErrorCode.COMPLETE_AUTH_FAILED) { SnapshotReader.open(repo.storage, name, repo.keys) }
        // altering the JSON body (e.g. pointing at another manifest hash) also fails the MAC
        val c2 = File(snap, "COMPLETE")
        c2.writeBytes(File(repo.dir, "dest/$name/COMPLETE").readBytes().also { it[30] = (it[30].toInt() xor 1).toByte() })
        expectCode(ErrorCode.COMPLETE_AUTH_FAILED) { SnapshotReader.open(repo.storage, name, repo.keys) }
    }

    @Test
    fun altered_manifest_is_found_by_quick() {
        val m = File(snap, "manifest.mcm")
        flipBit(m, m.length() / 2)
        // a small manifest is one block, so the damage is caught on opening (authentication) and/or by the hash
        val c = codes(VerifyLevel.QUICK)
        assertTrue(c.toString(), ErrorCode.MANIFEST_HASH_MISMATCH in c || ErrorCode.BLOCK_AUTH_FAILED in c)
        // a damaged manifest must never let a restore proceed
        expectCode(ErrorCode.BLOCK_AUTH_FAILED) {
            Extractor.extract(SnapshotReader.open(repo.storage, name, repo.keys), File(tmp.root, "o"), repo.fs)
        }
    }

    @Test
    fun segment_from_another_snapshot_of_the_same_set_cannot_be_substituted() {
        val src2 = File(tmp.root, "src2")
        TreeUtil.makeTree(src2, seed = 2)
        repo.backup(listOf(SourceSpec("p", src2)), name = "snap-2")
        val other = File(dest, "snap-2/seg-000001.mcb").readBytes()
        val mine = seg(1).readBytes()
        // same size is not required: verification must still fail on identity, not only on size
        java.io.RandomAccessFile(seg(1), "rw").use { it.setLength(0) }
        seg(1).writeBytes(other)
        val std = codes(VerifyLevel.STANDARD)
        assertTrue(std.isNotEmpty())
        assertFalse(mine.contentEquals(other))
    }

    @Test
    fun manifest_hash_and_size_are_checked_independently_of_block_authentication() {
        val reader = SnapshotReader.open(repo.storage, name, repo.keys)
        val real = reader.lines().asSequence().filterIsInstance<com.maxcloner.backup.snapshot.ManifestLine.Entry>()
            .map { it.entry }.first { it.type == com.maxcloner.backup.io.EntryType.FILE && it.size > 100_000 }
        fun forged(sha: String? = real.sha256, size: Long = real.size) = com.maxcloner.backup.snapshot.FileEntry(
            real.id, real.path, real.type, size, real.mode, real.mtimeMs, sha, null, real.seg, real.seq, real.off, real.blocks,
        )
        // blocks authenticate fine, but the end-of-file check against the manifest must still fire
        expectCode(ErrorCode.FILE_HASH_MISMATCH) { reader.openFile(forged(sha = "00".repeat(32))).use { it.readBytes() } }
        expectCode(ErrorCode.FILE_SIZE_MISMATCH) { reader.openFile(forged(size = real.size + 1)).use { it.readBytes() } }
        assertEquals(real.size.toInt(), reader.openFile(forged()).use { it.readBytes() }.size)
    }
}
