package com.maxcloner.backup

import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.restore.Extractor
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.WriterOptions
import com.maxcloner.backup.verify.VerifyLevel
import com.maxcloner.backup.verify.Verifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

/**
 * A4: a backup far larger than the JVM heap (96 MiB, set in build.gradle) is written, verified at
 * every level, and restored. If any stage buffered the data, this would die with OutOfMemoryError.
 * Size defaults to 768 MiB; run with -Dmcb.bigTestMiB=4096 for a multi-GiB run.
 */
class LargeStreamingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun a4_data_much_larger_than_the_heap_streams_through_every_stage() {
        val mib = (System.getProperty("mcb.bigTestMiB") ?: "768").toLong()
        val heapMax = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        println("test heap limit = $heapMax MiB, data = $mib MiB")
        assertTrue("heap must be small for this test to mean anything", heapMax <= 130)
        assertTrue(mib > heapMax * 4 || mib < 1000) // default run is still ~8x the heap

        val src = File(tmp.root, "src").also { it.mkdirs() }
        // One huge file: half pseudo-random (incompressible), half compressible, plus a few small ones.
        val big = File(src, "huge.bin")
        val chunk = ByteArray(1 shl 20)
        val rnd = java.util.Random(42)
        FileOutputStream(big).use { out ->
            for (i in 0 until mib) {
                if (i % 2 == 0L) rnd.nextBytes(chunk) else java.util.Arrays.fill(chunk, (i % 7).toByte())
                out.write(chunk)
            }
        }
        File(src, "small.txt").writeText("small")
        File(src, "empty").writeBytes(ByteArray(0))
        val srcHash = TreeUtil.sha256(big)

        val repo = TestRepo(tmp.newFolder())
        val t0 = System.nanoTime()
        val (name, out) = repo.backup(listOf(SourceSpec("p", src)), WriterOptions(segmentMaxBytes = 128L shl 20, blockSize = 1 shl 20))
        val tBackup = (System.nanoTime() - t0) / 1_000_000
        println("backup: ${out.result.segments.size} segments, written=${out.result.bytesWritten / (1 shl 20)} MiB, $tBackup ms")
        assertTrue(out.result.segments.size >= 2)
        assertEquals(mib * (1 shl 20) + 5, out.result.dataBytes)

        val t1 = System.nanoTime()
        val rep = Verifier.verify(repo.storage, name, repo.keys, VerifyLevel.DEEP)
        println("verify DEEP: ${(System.nanoTime() - t1) / 1_000_000} ms, issues=${rep.issues}")
        assertTrue(rep.issues.toString(), rep.ok)

        val dest = File(tmp.root, "restored")
        val t2 = System.nanoTime()
        Extractor.extract(SnapshotReader.open(repo.storage, name, repo.keys), dest, repo.fs, rewrite = { it.removePrefix("p/") })
        println("extract: ${(System.nanoTime() - t2) / 1_000_000} ms")
        assertEquals(srcHash, TreeUtil.sha256(File(dest, "huge.bin")))
        assertEquals("small", File(dest, "small.txt").readText())
        assertEquals(0L, File(dest, "empty").length())
    }
}
