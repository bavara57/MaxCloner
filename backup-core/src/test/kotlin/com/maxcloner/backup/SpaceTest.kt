package com.maxcloner.backup

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.CancelledException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.io.JvmFsOps
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.repo.BackupSet
import com.maxcloner.backup.restore.AppRef
import com.maxcloner.backup.restore.PlanAction
import com.maxcloner.backup.restore.RestoreMode
import com.maxcloner.backup.restore.RestorePlan
import com.maxcloner.backup.restore.RestorePlanner
import com.maxcloner.backup.restore.RestoreRequest
import com.maxcloner.backup.restore.Resolution
import com.maxcloner.backup.restore.SpaceRef
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.WriterOptions
import com.maxcloner.backup.space.AppFiles
import com.maxcloner.backup.space.AppInstaller
import com.maxcloner.backup.space.BackupCatalog
import com.maxcloner.backup.space.DataLayout
import com.maxcloner.backup.space.Kind
import com.maxcloner.backup.space.MaintenanceGate
import com.maxcloner.backup.space.SpaceBackup
import com.maxcloner.backup.space.SpaceCatalog
import com.maxcloner.backup.space.SpaceNamer
import com.maxcloner.backup.space.SpaceRestore
import com.maxcloner.backup.space.SpaceSource
import com.maxcloner.backup.space.TxnRoots
import com.maxcloner.backup.space.TxnState
import com.maxcloner.backup.verify.VerifyLevel
import com.maxcloner.backup.verify.Verifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class SimulatedCrash : Error("simulated process death")

/** A tiny stand-in for the engine: per-space data folders, per-package APK folders and an install table. */
class FakeEngine(val root: File, val hostApps: MutableSet<String> = HashSet()) : AppInstaller, DataLayout {
    val virtual = File(root, "virtual").also { it.mkdirs() }
    val external = File(root, "external").also { it.mkdirs() }
    val installed = HashMap<Pair<String, Int>, Long>()
    val calls = ArrayList<String>()

    /** After a simulated crash nothing the process tries to do may succeed. */
    @Volatile var dead = false
    var failInstallFor: String? = null

    private fun alive() { if (dead) throw SimulatedCrash() }

    fun appDir(pkg: String) = File(virtual, "app/$pkg")
    override fun dir(pkg: String, userId: Int, kind: Kind): File? = when (kind) {
        Kind.DATA -> File(virtual, "data/user/$userId/$pkg")
        Kind.DE -> File(virtual, "data/user_de/$userId/$pkg")
        Kind.EXT -> File(external, "storage/$userId/Android/data/$pkg")
        Kind.APK -> null
    }

    fun addApp(userId: Int, pkg: String, version: Long, seed: Long, withApk: Boolean = true) {
        if (withApk) {
            val d = appDir(pkg)
            File(d, "splits").mkdirs()
            File(d, "lib").mkdirs()
            File(d, "base.apk").writeText("apk:$pkg:$version")
            File(d, "splits/config.arm64.apk").writeText("split:$pkg:$version")
            File(d, "lib/libx.so").writeText("native")
            File(d, "package.conf").writeText("parcel-bytes")
        }
        TreeUtil.makeTree(dir(pkg, userId, Kind.DATA)!!, seed, randomBytes = 150_000)
        File(dir(pkg, userId, Kind.DATA)!!, "cache").mkdirs()
        File(dir(pkg, userId, Kind.DATA)!!, "cache/junk.tmp").writeText("cache $seed")
        TreeUtil.makeTree(dir(pkg, userId, Kind.DE)!!, seed + 1000, randomBytes = 20_000)
        TreeUtil.makeTree(dir(pkg, userId, Kind.EXT)!!, seed + 2000, randomBytes = 20_000)
        installed[pkg to userId] = version
    }

    fun source(userId: Int, name: String, group: String = ""): SpaceSource {
        val apps = installed.keys.filter { it.second == userId }.sortedBy { it.first }.map { (pkg, _) ->
            AppFiles(pkg, installed[pkg to userId]!!, "v${installed[pkg to userId]}", listOf("arm64-v8a"), appDir(pkg),
                dir(pkg, userId, Kind.DATA)!!, dir(pkg, userId, Kind.DE)!!, dir(pkg, userId, Kind.EXT))
        }
        return SpaceSource(userId, name, group, apps)
    }

    fun refs(): List<SpaceRef> = installed.keys.map { it.second }.distinct().sorted().map { u ->
        SpaceRef(u, "", "", installed.filter { it.key.second == u }.map { AppRef(it.key.first, it.value) })
    }

    fun userIds(): Set<Int> = installed.keys.map { it.second }.toSet()

    // AppInstaller
    override fun installedVersion(pkg: String, userId: Int): Long? = installed[pkg to userId]
    override fun hostHasApp(pkg: String) = pkg in hostApps
    override fun installFromBackup(pkg: String, userId: Int, baseApk: File, splitsDir: File?) {
        alive()
        calls.add("install:$pkg:$userId")
        if (pkg == failInstallFor) throw IllegalStateException("simulated install failure")
        assertTrue("base apk must exist while installing", baseApk.isFile)
        val v = baseApk.readText().substringAfterLast(':').toLong()
        File(appDir(pkg), "splits").mkdirs()
        baseApk.copyTo(File(appDir(pkg), "base.apk"), overwrite = true)
        splitsDir?.listFiles()?.forEach { it.copyTo(File(appDir(pkg), "splits/${it.name}"), overwrite = true) }
        installed[pkg to userId] = v
        listOf(Kind.DATA, Kind.DE, Kind.EXT).forEach { dir(pkg, userId, it)!!.mkdirs() }
    }
    override fun installFromHost(pkg: String, userId: Int) {
        alive()
        calls.add("installHost:$pkg:$userId")
        installed[pkg to userId] = 1
        listOf(Kind.DATA, Kind.DE, Kind.EXT).forEach { dir(pkg, userId, it)!!.mkdirs() }
    }
    override fun uninstall(pkg: String, userId: Int) {
        alive()
        calls.add("uninstall:$pkg:$userId")
        installed.remove(pkg to userId)
        listOf(Kind.DATA, Kind.DE, Kind.EXT).forEach { SpaceRestore.deleteTree(dir(pkg, userId, it)!!, JvmFsOps()) }
    }
}

class RecordingGate : MaintenanceGate {
    var enters = 0
    var exits = 0
    var last: List<Pair<Int, String>> = emptyList()
    override fun enter(targets: List<Pair<Int, String>>) { enters++; last = targets }
    override fun exit() { exits++ }
}

class SpaceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val fs = JvmFsOps()
    private val opts = WriterOptions(segmentMaxBytes = 1L shl 20, blockSize = 32 * 1024)

    private lateinit var repo: TestRepo
    private lateinit var a: FakeEngine

    private var setups = 0

    private fun setup() {
        val n = ++setups
        repo = TestRepo(tmp.newFolder("repo$n"))
        a = FakeEngine(tmp.newFolder("phoneA$n"))
        a.addApp(0, "com.fb", 100, 1)
        a.addApp(0, "com.tt", 200, 2)
        a.addApp(1, "com.fb", 100, 3)
        a.addApp(2, "com.tt", 200, 4)
    }

    private fun backup(engine: FakeEngine, spaces: List<SpaceSource>, gate: MaintenanceGate = MaintenanceGate.NONE, name: String = "snap-test"): SnapshotReader {
        SpaceBackup(repo.storage, repo.keys, fs, repo.work, opts, gate).run(name, ByteArray(16) { 7 }, spaces, SnapshotMeta(appVersion = "t", engineSchema = 1), cancel = CancelToken.NONE)
        return SnapshotReader.open(repo.storage, name, repo.keys)
    }

    private fun plan(cat: BackupCatalog, existing: List<SpaceRef>, req: RestoreRequest, avail: Long = -1, res: Map<String, Resolution> = emptyMap()): RestorePlan =
        RestorePlanner.plan(cat.spaces, existing, req, listOf("arm64-v8a"), avail, res)

    private fun restorer(e: FakeEngine, gate: MaintenanceGate = MaintenanceGate.NONE, namer: SpaceNamer? = null, rename: (File, File) -> Boolean = { x, y -> if (e.dead) throw SimulatedCrash() else x.renameTo(y) }) =
        SpaceRestore(fs, e, e, TxnRoots(e.virtual, e.external), gate, namer, rename)

    private fun treeOf(e: FakeEngine, pkg: String, user: Int, kind: Kind) = TreeUtil.hashes(e.dir(pkg, user, kind)!!)

    // ------------------------------------------------------------------ backup side

    @Test fun backup_contains_apks_and_data_but_not_caches_or_native_libs() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main"), a.source(1, "Second")))
        val paths = ArrayList<String>()
        r.lines().use { while (it.hasNext()) (it.next() as? com.maxcloner.backup.snapshot.ManifestLine.Entry)?.let { e -> paths.add(e.entry.path) } }
        assertTrue(paths.contains("u0/com.fb/apk/base.apk"))
        assertTrue(paths.contains("u0/com.fb/apk/splits/config.arm64.apk"))
        assertTrue(paths.contains("u0/com.fb/data/databases/main.db"))
        assertTrue(paths.contains("u0/com.fb/de/tiny.txt"))
        assertTrue(paths.contains("u0/com.fb/ext/files/ไทย/ข้อมูล.txt"))
        assertFalse(paths.any { it.contains("/cache") })
        assertFalse(paths.any { it.contains("libx.so") || it.contains("package.conf") })
        assertFalse("space 2 was not selected", paths.any { it.startsWith("u2/") })
        assertTrue(Verifier.verify(repo.storage, "snap-test", repo.keys, VerifyLevel.DEEP).ok)
    }

    @Test fun catalog_lists_spaces_apps_versions_and_sizes() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main", "work"), a.source(2, "Third")))
        val cat = SpaceCatalog.read(r)
        assertEquals(listOf(0, 2), cat.spaces.map { it.userId })
        assertEquals("Main", cat.spaces[0].name)
        assertEquals("work", cat.spaces[0].group)
        assertEquals(listOf("com.fb", "com.tt"), cat.spaces[0].apps.map { it.pkg })
        assertEquals(200L, cat.spaces[0].apps[1].versionCode)
        assertTrue(cat.spaces[0].apps[0].sizeBytes > 100_000)
        assertTrue(cat.spaces[0].apps[0].fileCount > 5)
        assertTrue(cat.appHasApk(0, "com.fb"))
    }

    @Test fun backup_freezes_the_apps_and_always_releases_the_gate() {
        setup()
        val g = RecordingGate()
        backup(a, listOf(a.source(0, "Main")), g)
        assertEquals(1, g.enters)
        assertEquals(1, g.exits)
        assertEquals(listOf(0 to "com.fb", 0 to "com.tt"), g.last)
        // and when the backup fails
        val g2 = RecordingGate()
        val small = SpaceBackup(object : com.maxcloner.backup.io.BackupStorage by repo.storage {
            override fun freeBytes() = 1000L
        }, repo.keys, fs, repo.work, opts, g2)
        expectCode(ErrorCode.INSUFFICIENT_SPACE) {
            small.run("snap-x", ByteArray(16), listOf(a.source(0, "Main")), SnapshotMeta())
        }
        assertEquals(1, g2.exits)
    }

    // ------------------------------------------------------------------ restore: new phone

    @Test fun restore_onto_a_new_phone_as_same_ids_reproduces_data_and_installs_apps() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main", "work"), a.source(1, "Second")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        val names = ArrayList<Triple<Int, String, String>>()
        val gate = RecordingGate()
        val p = plan(cat, b.refs(), RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null, 1 to null)))
        val out = restorer(b, gate, { u, n, g -> names.add(Triple(u, n, g)) }).restore(r, cat, p, b.userIds())

        assertEquals(3, out.restoredApps)
        assertEquals(3, out.installedApps.size)
        assertEquals(1, gate.enters); assertEquals(1, gate.exits)
        for ((pkg, u) in listOf("com.fb" to 0, "com.tt" to 0, "com.fb" to 1)) {
            for (k in listOf(Kind.DATA, Kind.DE, Kind.EXT)) {
                val expected = TreeUtil.hashes(a.dir(pkg, u, k)!!).filterKeys { !(k == Kind.DATA && (it == "cache" || it.startsWith("cache/"))) }
                assertEquals("$pkg u$u $k", expected.keys, treeOf(b, pkg, u, k).keys)
                for ((path, h) in expected) if (!path.endsWith("/") && h.startsWith("F:")) assertEquals("$pkg u$u $k $path", h, treeOf(b, pkg, u, k)[path])
            }
        }
        assertEquals("apk:com.fb:100", File(b.appDir("com.fb"), "base.apk").readText())
        assertEquals("split:com.fb:100", File(b.appDir("com.fb"), "splits/config.arm64.apk").readText())
        assertEquals(listOf(Triple(0, "Main", "work"), Triple(1, "Second", ""), Triple(1, "Second", "")).take(2).toSet(), names.toSet().filter { it.first in 0..1 }.toSet())
        // staging is gone, nothing but the (empty) txn folder remains
        assertFalse(File(b.virtual, ".restore/${out.txnId}/stage").exists())
    }

    @Test fun restore_as_new_spaces_never_touches_existing_spaces() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(0, "com.fb", 90, 50)
        b.addApp(1, "com.other", 5, 51)
        val before = treeOf(b, "com.fb", 0, Kind.DATA)
        val p = plan(cat, b.refs(), RestoreRequest(RestoreMode.NEW_SPACES, mapOf(0 to null)))
        assertTrue(p.items.all { it.targetUserId == 2 })
        restorer(b).restore(r, cat, p, b.userIds())
        assertEquals(before, treeOf(b, "com.fb", 0, Kind.DATA))
        assertEquals(100L, b.installed["com.fb" to 2])
        assertEquals(90L, b.installed["com.fb" to 0])
        assertEquals(treeOf(a, "com.fb", 0, Kind.DE), treeOf(b, "com.fb", 2, Kind.DE))
    }

    // ------------------------------------------------------------------ merge, replace, rollback

    @Test fun merge_adds_missing_apps_and_keeps_existing_ones_by_default() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(5, "com.fb", 100, 60)
        val keep = treeOf(b, "com.fb", 5, Kind.DATA)
        val p = plan(cat, b.refs(), RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, mapOf(0 to null), mapOf(0 to 5)))
        assertEquals(1, p.conflicts.size)
        assertEquals(setOf(PlanAction.ADD_TO_EXISTING_SPACE, PlanAction.SKIP), p.items.map { it.action }.toSet())
        restorer(b).restore(r, cat, p, b.userIds())
        assertEquals(keep, treeOf(b, "com.fb", 5, Kind.DATA))
        assertEquals(treeOf(a, "com.tt", 0, Kind.DE), treeOf(b, "com.tt", 5, Kind.DE))
    }

    @Test fun replace_keeps_old_data_as_rollback_point_and_rollback_brings_it_back() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(5, "com.fb", 100, 61)
        b.addApp(5, "com.tt", 200, 62)
        val oldFb = treeOf(b, "com.fb", 5, Kind.DATA)
        val oldTtExt = treeOf(b, "com.tt", 5, Kind.EXT)
        val req = RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, mapOf(0 to null), mapOf(0 to 5))
        val c = plan(cat, b.refs(), req).conflicts
        val res = c.associate { it.key to Resolution.REPLACE_WITH_BACKUP }
        val p = plan(cat, b.refs(), req, resolutions(res))
        assertTrue(p.items.all { it.action == PlanAction.REPLACE_EXISTING && it.needsRollbackPoint })
        val rs = restorer(b)
        val out = rs.restore(r, cat, p, b.userIds())
        assertTrue(out.hasRollbackPoint)
        assertEquals(treeOf(a, "com.fb", 0, Kind.DE), treeOf(b, "com.fb", 5, Kind.DE))
        assertTrue("data now equals the backup", treeOf(b, "com.fb", 5, Kind.DATA) != oldFb)
        assertEquals(listOf(out.txnId), rs.listRollbackPoints().map { it.id })

        rs.rollback(out.txnId)

        assertEquals(oldFb, treeOf(b, "com.fb", 5, Kind.DATA))
        assertEquals(oldTtExt, treeOf(b, "com.tt", 5, Kind.EXT))
        assertTrue(rs.listRollbackPoints().isEmpty())
        assertFalse(File(b.virtual, ".restore/${out.txnId}").exists())
    }

    private fun resolutions(m: Map<String, Resolution>) = m

    private fun plan(cat: BackupCatalog, existing: List<SpaceRef>, req: RestoreRequest, res: Map<String, Resolution>) = plan(cat, existing, req, -1, res)

    @Test fun rollback_removes_apps_that_the_restore_installed() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        val rs = restorer(b)
        val out = rs.restore(r, cat, plan(cat, b.refs(), RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))), b.userIds())
        assertEquals(2, b.installed.size)
        rs.rollback(out.txnId)
        assertTrue(b.installed.isEmpty())
        assertFalse(b.dir("com.fb", 0, Kind.DATA)!!.exists())
    }

    @Test fun discarding_the_rollback_point_frees_it_and_keeps_the_restored_data() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(0, "com.fb", 100, 70)
        val rs = restorer(b)
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))
        val c = plan(cat, b.refs(), req).conflicts
        val out = rs.restore(r, cat, plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP }), b.userIds())
        rs.discardRollbackPoint(out.txnId)
        assertTrue(rs.listRollbackPoints().isEmpty())
        assertEquals(treeOf(a, "com.fb", 0, Kind.DE), treeOf(b, "com.fb", 0, Kind.DE))
        assertFalse(File(b.virtual, ".restore/${out.txnId}").exists())
    }

    // ------------------------------------------------------------------ failure injection

    /** Runs a restore that replaces existing data, failing the n-th rename; returns the state before and after. */
    private fun replaceWithFailure(failAt: Int): Triple<Map<String, Map<String, String>>, Map<String, Map<String, String>>, Boolean> {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB-$failAt"))
        b.addApp(5, "com.fb", 100, 61)
        b.addApp(5, "com.tt", 200, 62)
        fun snap() = listOf("com.fb", "com.tt").flatMap { p -> listOf(Kind.DATA, Kind.DE, Kind.EXT).map { k -> "$p/$k" to treeOf(b, p, 5, k) } }.toMap()
        val before = snap()
        val req = RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, mapOf(0 to null), mapOf(0 to 5))
        val c = plan(cat, b.refs(), req).conflicts
        val p = plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP })
        var n = 0
        val rs = restorer(b, rename = { x, y -> if (++n == failAt) false else x.renameTo(y) })
        var failed = false
        try {
            rs.restore(r, cat, p, b.userIds())
        } catch (e: BackupException) {
            failed = true
            assertEquals(ErrorCode.RESTORE_COMMIT_FAILED, e.errorCode)
        }
        val after = snap()
        assertTrue("no restore folder may be left behind", !File(b.virtual, ".restore").exists() || File(b.virtual, ".restore").list()!!.isEmpty() || !failed)
        return Triple(before, after, failed)
    }

    @Test fun a_failure_at_any_commit_step_leaves_the_old_data_exactly_as_it_was() {
        // 2 apps x 3 kinds x 2 renames = 12 renames
        for (failAt in 1..12) {
            val (before, after, failed) = replaceWithFailure(failAt)
            assertTrue("rename #$failAt should have failed the restore", failed)
            assertEquals("state after failing rename #$failAt", before, after)
        }
        // and with no failure the data does change
        val (before, after, failed) = replaceWithFailure(99)
        assertFalse(failed)
        assertTrue(before != after)
    }

    @Test fun an_install_failure_rolls_back_apps_installed_earlier_in_the_same_restore() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.failInstallFor = "com.tt" // second app (sorted order)
        val gate = RecordingGate()
        expectCode(ErrorCode.RESTORE_INSTALL_FAILED) {
            restorer(b, gate).restore(r, cat, plan(cat, b.refs(), RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))), b.userIds())
        }
        assertTrue("com.fb must have been uninstalled again", b.installed.isEmpty())
        assertTrue(b.calls.contains("uninstall:com.fb:0"))
        assertEquals(1, gate.exits)
        assertFalse(File(b.virtual, ".restore").list()?.isNotEmpty() ?: false)
    }

    @Test fun a_crash_in_the_middle_of_commit_is_undone_by_recover_on_next_start() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        for (crashAt in 1..12) {
            val b = FakeEngine(tmp.newFolder("phoneB-crash-$crashAt"))
            b.addApp(5, "com.fb", 100, 61)
            b.addApp(5, "com.tt", 200, 62)
            fun snap() = listOf("com.fb", "com.tt").flatMap { p -> listOf(Kind.DATA, Kind.DE, Kind.EXT).map { k -> "$p/$k" to treeOf(b, p, 5, k) } }.toMap()
            val before = snap()
            val req = RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, mapOf(0 to null), mapOf(0 to 5))
            val c = plan(cat, b.refs(), req).conflicts
            val p = plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP })
            var n = 0
            val crashing = restorer(b, rename = { x, y -> if (++n == crashAt) b.dead = true; if (b.dead) throw SimulatedCrash(); x.renameTo(y) })
            try {
                crashing.restore(r, cat, p, b.userIds())
                throw AssertionError("expected a crash at rename #$crashAt")
            } catch (e: BackupException) {
                // the process "died" so even the undo could not run: the exception here is the failed undo / wrapped crash
            } catch (e: SimulatedCrash) {
            }
            // restart
            b.dead = false
            val restarted = restorer(b)
            val recovered = restarted.recover()
            assertEquals("crash at #$crashAt", before, snap())
            assertTrue(recovered.all { it.state == TxnState.ROLLED_BACK || it.state == TxnState.COMMITTING || it.state == TxnState.STAGED })
            assertTrue("nothing left", File(b.virtual, ".restore").list().orEmpty().isEmpty())
            assertTrue(restarted.recover().isEmpty())
        }
    }

    @Test fun a_crash_while_staging_leaves_live_data_alone_and_recover_cleans_up() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(0, "com.fb", 100, 61)
        val before = treeOf(b, "com.fb", 0, Kind.DATA)
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))
        val c = plan(cat, b.refs(), req).conflicts
        val p = plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP })
        // Fake a dead process by leaving a STAGING txn behind.
        val txnDir = File(b.virtual, ".restore/tcrash")
        File(txnDir, "stage/u0/com.fb/data").mkdirs()
        File(txnDir, "stage/u0/com.fb/data/half.bin").writeText("partial")
        File(txnDir, "journal.json").writeText("""{"v":1,"id":"tcrash","state":"STAGING","createdAt":1,"apps":1,"ops":[]}""")
        val rs = restorer(b)
        rs.recover()
        assertFalse(txnDir.exists())
        assertEquals(before, treeOf(b, "com.fb", 0, Kind.DATA))
        assertNotNull(p)
    }

    @Test fun cancelling_while_staging_changes_nothing() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(0, "com.fb", 100, 61)
        val before = treeOf(b, "com.fb", 0, Kind.DATA)
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))
        val c = plan(cat, b.refs(), req).conflicts
        val p = plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP })
        val token = CancelToken()
        var seen = 0
        val gate = RecordingGate()
        try {
            restorer(b, gate).restore(r, cat, p, b.userIds(), progress = { pr -> if (pr.stage == Stage.EXTRACTING && ++seen == 3) token.cancel() }, cancel = token)
            throw AssertionError("expected cancel")
        } catch (e: CancelledException) {
        }
        assertEquals(before, treeOf(b, "com.fb", 0, Kind.DATA))
        assertTrue(b.calls.isEmpty())
        assertEquals("the gate is not even entered before staging is complete", 0, gate.enters)
        assertTrue(File(b.virtual, ".restore").list().orEmpty().isEmpty())
    }

    @Test fun a_tampered_backup_is_refused_during_staging_and_nothing_changes() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val seg = File(repo.dir, "dest/snap-test/seg-000001.mcb")
        flipBit(seg, seg.length() / 2)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(0, "com.fb", 100, 61)
        val before = treeOf(b, "com.fb", 0, Kind.DATA)
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))
        val c = plan(cat, b.refs(), req).conflicts
        val p = plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP })
        try {
            restorer(b).restore(r, cat, p, b.userIds())
            throw AssertionError("must fail")
        } catch (e: BackupException) {
            assertTrue(e.message, e.errorCode in setOf(ErrorCode.BLOCK_AUTH_FAILED, ErrorCode.SEGMENT_HASH_MISMATCH, ErrorCode.FILE_HASH_MISMATCH))
        }
        assertEquals(before, treeOf(b, "com.fb", 0, Kind.DATA))
        assertTrue(b.calls.isEmpty())
        assertTrue(File(b.virtual, ".restore").list().orEmpty().isEmpty())
    }

    // ------------------------------------------------------------------ preflight

    @Test fun apps_without_apk_use_the_phones_copy_and_are_refused_up_front_when_it_is_missing() {
        setup()
        val noApk = FakeEngine(tmp.newFolder("phoneNoApk"))
        noApk.addApp(0, "com.sys", 1, 9, withApk = false)
        val r = backup(noApk, listOf(noApk.source(0, "Main")), name = "snap-noapk")
        val cat = SpaceCatalog.read(r)
        assertFalse(cat.appHasApk(0, "com.sys"))
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))

        val bad = FakeEngine(tmp.newFolder("phoneBad"))
        expectCode(ErrorCode.RESTORE_INSTALL_FAILED) { restorer(bad).restore(r, cat, plan(cat, bad.refs(), req), bad.userIds()) }
        assertTrue(bad.installed.isEmpty())
        assertTrue(File(bad.virtual, ".restore").list().orEmpty().isEmpty())

        val good = FakeEngine(tmp.newFolder("phoneGood"), hostApps = hashSetOf("com.sys"))
        restorer(good).restore(r, cat, plan(cat, good.refs(), req), good.userIds())
        assertTrue(good.calls.contains("installHost:com.sys:0"))
        assertEquals(treeOf(noApk, "com.sys", 0, Kind.DATA).filterKeys { !it.startsWith("cache") }.keys, treeOf(good, "com.sys", 0, Kind.DATA).keys)
    }

    @Test fun not_enough_free_space_is_a_blocker_before_anything_is_written() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val p = plan(cat, emptyList(), RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null)), avail = 10_000)
        assertFalse(p.canRun)
        assertTrue(p.blockers.contains("INSUFFICIENT_SPACE"))
        val b = FakeEngine(tmp.newFolder("phoneB"))
        expectCode(ErrorCode.INSUFFICIENT_SPACE) { restorer(b).restore(r, cat, p, b.userIds()) }
        assertTrue(File(b.virtual, ".restore").list().orEmpty().isEmpty())
    }

    @Test fun upgrade_from_backup_when_backup_apk_is_newer_is_reported() {
        setup()
        val r = backup(a, listOf(a.source(0, "Main")))
        val cat = SpaceCatalog.read(r)
        val b = FakeEngine(tmp.newFolder("phoneB"))
        b.addApp(0, "com.fb", 50, 71)
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))
        val c = plan(cat, b.refs(), req).conflicts
        val out = restorer(b).restore(r, cat, plan(cat, b.refs(), req, c.associate { it.key to Resolution.REPLACE_WITH_BACKUP }), b.userIds())
        assertEquals(listOf("com.fb"), out.upgradedApps)
        assertEquals(100L, b.installed["com.fb" to 0])
    }

    @Test fun backup_set_create_unlock_list_and_incomplete_detection() {
        setup()
        val st = com.maxcloner.backup.io.LocalFileStorage(tmp.newFolder("set"))
        assertFalse(BackupSet.exists(st))
        expectCode(ErrorCode.REPO_NOT_FOUND) { BackupSet.unlockWithPassword(st, "x".toCharArray()) }
        val c = BackupSet.create(st, TEST_PASSWORD, iterations = 100_000)
        expectCode(ErrorCode.REPO_ALREADY_EXISTS) { BackupSet.create(st, TEST_PASSWORD, iterations = 100_000) }
        val keys = BackupSet.unlockWithPassword(st, TEST_PASSWORD)
        val keys2 = BackupSet.unlockWithRecovery(st, c.recoveryKey)
        assertTrue(keys.dek.contentEquals(keys2.dek))
        expectCode(ErrorCode.WRONG_PASSWORD) { BackupSet.unlockWithPassword(st, "wrong".toCharArray()) }

        val (n1, id1) = BackupSet.newSnapshotName(1_700_000_000_000L)
        SpaceBackup(st, keys, fs, repo.work, opts).run(n1, id1, listOf(a.source(0, "Main")), SnapshotMeta(appVersion = "t", createdAt = 1_700_000_000_000L))
        val (n2, _) = BackupSet.newSnapshotName(1_700_000_100_000L)
        st.openWrite("$n2/seg-000001.mcb").use { it.write(1) } // an interrupted backup: no COMPLETE
        assertTrue(n1.startsWith("snap-20231114-221320-"))
        val list = BackupSet.listSnapshots(st, keys)
        assertEquals(listOf(n1), list.map { it.dir })
        assertNull(list[0].error)
        assertEquals(listOf(n2), BackupSet.incompleteSnapshots(st))
        BackupSet.deleteSnapshot(st, n2)
        assertTrue(BackupSet.incompleteSnapshots(st).isEmpty())
    }
}
