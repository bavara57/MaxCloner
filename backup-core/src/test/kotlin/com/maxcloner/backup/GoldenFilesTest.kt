package com.maxcloner.backup

import com.maxcloner.backup.compat.CompatStatus
import com.maxcloner.backup.compat.Compatibility
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.RepoHeader
import com.maxcloner.backup.io.JvmFsOps
import com.maxcloner.backup.io.LocalFileStorage
import com.maxcloner.backup.job.BackupRunner
import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.restore.Extractor
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.WriterOptions
import com.maxcloner.backup.verify.VerifyLevel
import com.maxcloner.backup.verify.Verifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Backward compatibility guard (design 2.9). `golden/v1` was written by the first release of the
 * format and is committed. Every future build must still open, verify and restore it. When the
 * format changes, a NEW golden set (v2, ...) is added; the old ones are never regenerated.
 */
class GoldenFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val password = "golden-password-v1".toCharArray()

    /** One-off generator: ./gradlew :backup-core:test --tests '*GoldenFilesTest.generate*' -Dmcb.generateGolden=true -Dmcb.goldenDir=<abs dir> */
    @Test
    fun generate_golden_v1_only_when_asked() {
        assumeTrue(System.getProperty("mcb.generateGolden") == "true")
        val out = File(System.getProperty("mcb.goldenDir")!!)
        check(!File(out, "repo.mcr").exists()) { "refusing to overwrite an existing golden set" }
        out.mkdirs()
        val src = File(tmp.root, "src")
        // small, fixed content: independent of random seeds elsewhere
        File(src, "a/b").mkdirs()
        File(src, "hello.txt").writeText("hello golden world\n")
        File(src, "a/b/data.bin").writeBytes(ByteArray(150_000) { (it * 31 % 253).toByte() })
        File(src, "a/rnd.bin").writeBytes(ByteArray(90_000).also { java.util.Random(1234).nextBytes(it) })
        File(src, "empty").writeBytes(ByteArray(0))
        File(src, "ไทย.txt").writeText("สวัสดี")
        java.nio.file.Files.createSymbolicLink(File(src, "ln").toPath(), java.nio.file.Paths.get("hello.txt"))
        listOf("hello.txt", "a/b/data.bin", "a/rnd.bin", "empty", "ไทย.txt").forEach { File(src, it).setLastModified(1_650_000_000_000L) }

        val created = RepoHeader.create(password, iterations = 1000)
        File(out, "repo.mcr").writeBytes(created.headerBytes)
        File(out, "recovery.txt").writeText(created.recoveryKey)
        val storage = LocalFileStorage(out)
        val r = BackupRunner(storage, created.keys, JvmFsOps(), File(tmp.root, "w"), WriterOptions(segmentMaxBytes = 60_000, blockSize = 32 * 1024))
        r.run("snap-1", ByteArray(16) { (it + 1).toByte() }, listOf(SourceSpec("u0/com.example", src)),
            SnapshotMeta(appVersion = "4.1.0", engineSchema = 1, createdAt = 1_700_000_000_000L, deviceAbis = listOf("arm64-v8a")),
            logical = listOf("space" to mapOf("userId" to 0L, "name" to "Golden", "apps" to listOf(mapOf("pkg" to "com.example", "versionCode" to 7L)))))
        val exp = TreeUtil.hashes(src)
        File(out, "expected.txt").writeText(exp.entries.joinToString("\n") { "${it.key}\t${it.value}" })
    }

    private fun goldenDir(): File = File(javaClass.getResource("/golden/v1/repo.mcr")!!.toURI()).parentFile

    @Test
    fun golden_v1_still_opens_verifies_and_restores_with_password_and_with_recovery_key() {
        val g = goldenDir()
        val header = File(g, "repo.mcr").readBytes()
        val keys = RepoHeader.unlockWithPassword(header, password, allowWeakKdf = true)
        val viaRecovery = RepoHeader.unlockWithRecovery(header, File(g, "recovery.txt").readText().trim())
        assertEquals(Hex.encode(keys.dek), Hex.encode(viaRecovery.dek))

        val storage = LocalFileStorage(g)
        val reader = SnapshotReader.open(storage, "snap-1", keys)
        assertEquals(1, reader.meta.schema)
        assertEquals("4.1.0", reader.meta.appVersion)
        assertEquals(CompatStatus.OK, Compatibility.check(reader.meta, appEngineSchema = 1).status)
        for (l in VerifyLevel.values()) {
            val rep = Verifier.verify(storage, "snap-1", keys, l)
            assertTrue("$l: ${rep.issues}", rep.ok)
        }
        val dest = File(tmp.root, "dest")
        Extractor.extract(reader, dest, JvmFsOps(), rewrite = { it.removePrefix("u0/com.example/") })
        val expected = File(g, "expected.txt").readLines().associate { it.substringBefore('\t') to it.substringAfter('\t') }
        // mode/mtime are part of the string, so this also pins metadata round-tripping
        TreeUtil.assertSameTree(expected, dest)
    }
}
