package com.maxcloner.backup

import com.maxcloner.backup.compat.CompatStatus
import com.maxcloner.backup.compat.Compatibility
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.SpaceCheck
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.job.ThrottledProgress
import com.maxcloner.backup.restore.AppRef
import com.maxcloner.backup.restore.ConflictType
import com.maxcloner.backup.restore.PlanAction
import com.maxcloner.backup.restore.RestoreMode
import com.maxcloner.backup.restore.RestorePlanner
import com.maxcloner.backup.restore.RestoreRequest
import com.maxcloner.backup.restore.Resolution
import com.maxcloner.backup.restore.SpaceRef
import com.maxcloner.backup.restore.VersionRelation
import com.maxcloner.backup.restore.WarningCode
import com.maxcloner.backup.snapshot.ManifestMeta
import com.maxcloner.backup.snapshot.ManifestMigrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MB = 1024L * 1024

class RestorePlannerTest {
    private val abis = listOf("arm64-v8a", "armeabi-v7a")
    private fun app(p: String, v: Long, mb: Long = 10, abi: List<String> = listOf("arm64-v8a")) = AppRef(p, v, "v$v", abi, mb * MB, 100)
    private val backup = listOf(
        SpaceRef(0, "Main", "", listOf(app("com.fb", 5), app("com.tt", 3))),
        SpaceRef(1, "Work", "biz", listOf(app("com.fb", 5))),
    )

    @Test
    fun new_spaces_never_touch_existing_ids() {
        val existing = listOf(SpaceRef(0, "x", "", listOf(app("com.fb", 9))), SpaceRef(2, "y", "", listOf(app("a", 1))))
        val p = RestorePlanner.plan(backup, existing, RestoreRequest(RestoreMode.NEW_SPACES, mapOf(0 to null, 1 to null)), abis, 10_000 * MB)
        assertTrue(p.canRun)
        assertTrue(p.conflicts.isEmpty())
        assertTrue(p.items.all { it.action == PlanAction.RESTORE_INTO_NEW_SPACE && !it.needsRollbackPoint })
        val targets = p.items.groupBy { it.backupUserId }.mapValues { e -> e.value.map { it.targetUserId }.toSet() }
        assertEquals(setOf(3), targets[0]) // 0 and 2 are used -> next free after max is 3
        assertEquals(setOf(4), targets[1])
        assertTrue(WarningCode.LOGIN_MAY_NEED_VERIFICATION in p.warnings)
        assertTrue(WarningCode.WEBVIEW_BOUND_TO_SPACE_ID in p.warnings)
    }

    @Test
    fun same_ids_on_an_empty_device_keep_ids_and_have_no_conflicts() {
        val p = RestorePlanner.plan(backup, emptyList(), RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null, 1 to null)), abis, -1)
        assertTrue(p.conflicts.isEmpty())
        assertTrue(p.items.all { it.action == PlanAction.RESTORE_INTO_SAME_ID && it.targetUserId == it.backupUserId })
        assertFalse(WarningCode.WEBVIEW_BOUND_TO_SPACE_ID in p.warnings)
    }

    @Test
    fun same_ids_in_use_default_to_the_safe_choice_and_replace_needs_a_rollback_point() {
        val existing = listOf(SpaceRef(0, "mine", "", listOf(app("com.fb", 9))))
        val req = RestoreRequest(RestoreMode.SAME_IDS, mapOf(0 to null))
        val d = RestorePlanner.plan(backup, existing, req, abis, 10_000 * MB)
        val c = d.conflicts.single()
        assertEquals(ConflictType.SPACE_ID_IN_USE, c.type)
        assertEquals(Resolution.RESTORE_AS_NEW_SPACE, c.default)
        assertTrue(d.items.none { it.needsRollbackPoint })
        assertTrue(d.items.all { it.targetUserId == 1 })

        val r = RestorePlanner.plan(backup, existing, req, abis, 10_000 * MB, mapOf(c.key to Resolution.REPLACE_WITH_BACKUP))
        assertTrue(r.items.all { it.action == PlanAction.REPLACE_EXISTING })
        assertTrue("replacing com.fb (present) needs a rollback point", r.items.first { it.pkg == "com.fb" }.needsRollbackPoint)
        assertFalse("com.tt is not present so nothing to roll back", r.items.first { it.pkg == "com.tt" }.needsRollbackPoint)
        assertTrue(WarningCode.DOWNGRADE_ON_REPLACE in r.warnings) // backup v5 < existing v9

        val k = RestorePlanner.plan(backup, existing, req, abis, 10_000 * MB, mapOf(c.key to Resolution.KEEP_EXISTING))
        assertTrue(k.items.all { it.action == PlanAction.SKIP })
        assertFalse(k.canRun)
    }

    @Test
    fun merge_adds_missing_apps_and_defaults_to_keeping_existing_data_on_conflict() {
        val existing = listOf(SpaceRef(7, "tgt", "", listOf(app("com.fb", 4))))
        val req = RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, mapOf(0 to null), mapOf(0 to 7))
        val p = RestorePlanner.plan(backup, existing, req, abis, 10_000 * MB)
        val fb = p.items.first { it.pkg == "com.fb" }
        val tt = p.items.first { it.pkg == "com.tt" }
        assertEquals(PlanAction.SKIP, fb.action) // default: keep existing
        assertEquals(PlanAction.ADD_TO_EXISTING_SPACE, tt.action)
        assertEquals(7, tt.targetUserId)
        val c = p.conflicts.single()
        assertEquals(ConflictType.APP_ALREADY_PRESENT, c.type)
        assertEquals(VersionRelation.BACKUP_NEWER, c.relation)
        assertTrue(c.options.containsAll(listOf(Resolution.KEEP_EXISTING, Resolution.REPLACE_WITH_BACKUP, Resolution.RESTORE_AS_NEW_SPACE)))

        val rep = RestorePlanner.plan(backup, existing, req, abis, 10_000 * MB, mapOf(c.key to Resolution.REPLACE_WITH_BACKUP))
        assertTrue(rep.items.first { it.pkg == "com.fb" }.needsRollbackPoint)
        val asNew = RestorePlanner.plan(backup, existing, req, abis, 10_000 * MB, mapOf(c.key to Resolution.RESTORE_AS_NEW_SPACE))
        assertEquals(PlanAction.RESTORE_INTO_NEW_SPACE, asNew.items.first { it.pkg == "com.fb" }.action)
        assertEquals(8, asNew.items.first { it.pkg == "com.fb" }.targetUserId)
    }

    @Test
    fun merge_without_a_valid_target_never_overwrites_anything() {
        val existing = listOf(SpaceRef(7, "tgt", "", listOf(app("com.fb", 4))))
        val p = RestorePlanner.plan(backup, existing, RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, mapOf(0 to null), mapOf(0 to 99)), abis, 10_000 * MB)
        assertTrue(p.items.all { it.action == PlanAction.RESTORE_INTO_NEW_SPACE })
    }

    @Test
    fun incompatible_abi_is_skipped_with_a_conflict_entry() {
        val b = listOf(SpaceRef(0, "m", "", listOf(app("native32", 1, abi = listOf("armeabi-v7a")), app("java", 1, abi = emptyList()))))
        val p = RestorePlanner.plan(b, emptyList(), RestoreRequest(RestoreMode.NEW_SPACES, mapOf(0 to null)), listOf("arm64-v8a"), -1)
        assertEquals(PlanAction.SKIP, p.items.first { it.pkg == "native32" }.action)
        assertEquals(PlanAction.RESTORE_INTO_NEW_SPACE, p.items.first { it.pkg == "java" }.action)
        assertEquals(ConflictType.ABI_INCOMPATIBLE, p.conflicts.single().type)
    }

    @Test
    fun partial_selection_and_free_space_blocker() {
        val req = RestoreRequest(RestoreMode.NEW_SPACES, mapOf(0 to setOf("com.tt")))
        val p = RestorePlanner.plan(backup, emptyList(), req, abis, 5 * MB)
        assertEquals(listOf("com.tt"), p.items.map { it.pkg })
        assertTrue(p.blockers.contains("INSUFFICIENT_SPACE"))
        assertFalse(p.canRun)
        val ok = RestorePlanner.plan(backup, emptyList(), req, abis, 1000 * MB)
        assertTrue(ok.canRun)
        assertTrue(ok.neededBytes > ok.totalBytes) // staging margin is included
        val none = RestorePlanner.plan(backup, emptyList(), RestoreRequest(RestoreMode.NEW_SPACES, emptyMap()), abis, 1000 * MB)
        assertTrue(none.blockers.contains("NOTHING_TO_RESTORE"))
    }

    @Test
    fun plan_is_deterministic() {
        val req = RestoreRequest(RestoreMode.NEW_SPACES, mapOf(0 to null, 1 to null))
        val a = RestorePlanner.plan(backup, emptyList(), req, abis, -1)
        val b = RestorePlanner.plan(backup, emptyList(), req, abis, -1)
        assertEquals(a.items.map { Triple(it.backupUserId, it.pkg, it.targetUserId) }, b.items.map { Triple(it.backupUserId, it.pkg, it.targetUserId) })
    }
}

class CompatAndMiscTest {
    private fun meta(vararg kv: Pair<String, Any?>) = ManifestMeta(mapOf<String, Any?>("t" to "meta") + kv)

    @Test
    fun compatibility_rules() {
        assertEquals(CompatStatus.OK, Compatibility.check(meta("schema" to 1L, "engineSchema" to 1L), 1).status)
        val older = Compatibility.check(meta("schema" to 1L, "engineSchema" to 1L, "appVersion" to "4.0.0"), 2, "4.2.0")
        assertEquals(CompatStatus.OK_WITH_NOTES, older.status)
        assertTrue(older.notes.isNotEmpty())
        assertEquals(CompatStatus.NEEDS_APP_UPDATE, Compatibility.check(meta("engineSchema" to 3L), 2).status)
        val newerFmt = Compatibility.check(meta("formatMajor" to (Format.MAJOR + 1).toLong()), 1)
        assertEquals(CompatStatus.NEEDS_APP_UPDATE, newerFmt.status)
        assertEquals(ErrorCode.FORMAT_TOO_NEW, newerFmt.code)
        assertEquals(CompatStatus.NEEDS_APP_UPDATE, Compatibility.check(meta("minReaderMajor" to 1L, "minReaderMinor" to (Format.MINOR + 1).toLong()), 1).status)
        assertEquals(ErrorCode.SCHEMA_TOO_NEW, Compatibility.check(meta("schema" to (Format.MANIFEST_SCHEMA + 1).toLong()), 1).code)
        assertTrue(Compatibility.abiSupported(emptyList(), listOf("arm64-v8a")))
        assertFalse(Compatibility.abiSupported(listOf("x86"), listOf("arm64-v8a")))
    }

    @Test
    fun migrator_chain_upgrades_in_order_and_refuses_gaps_and_newer() {
        val m = ManifestMigrator(
            mapOf(
                1 to { x -> x["renamed"] = x.remove("old") },
                2 to { x -> x["added"] = "default" },
            ),
        )
        val out = m.migrate(mapOf("schema" to 1L, "old" to "v"), target = 3)
        assertEquals(3L, out["schema"])
        assertEquals("v", out["renamed"])
        assertNull(out["old"])
        assertEquals("default", out["added"])
        expectCode(ErrorCode.FORMAT_UNSUPPORTED) { ManifestMigrator(mapOf(2 to { _ -> })).migrate(mapOf("schema" to 1L), 3) }
        expectCode(ErrorCode.SCHEMA_TOO_NEW) { m.migrate(mapOf("schema" to 9L), 3) }
        assertEquals(mapOf("schema" to 1L), ManifestMigrator().migrate(mapOf("schema" to 1L)))
    }

    @Test
    fun error_codes_are_unique_and_well_formed() {
        val codes = ErrorCode.values().map { it.code }
        assertEquals("duplicate error code", codes.size, codes.toSet().size)
        assertTrue(codes.all { Regex("MCB-\\d{4}").matches(it) })
    }

    @Test
    fun space_check_rules() {
        assertTrue(SpaceCheck.check(100, -1).ok) // unknown free space does not block
        assertTrue(SpaceCheck.check(100, 100).ok)
        val r = SpaceCheck.check(1000, 400)
        assertFalse(r.ok)
        assertEquals(600, r.shortByBytes)
        val gb = 1024L * MB
        assertTrue(SpaceCheck.neededForBackup(10 * gb, 50_000) > 10 * gb)
        assertTrue(SpaceCheck.neededForRestore(10 * gb, 50_000) > 10 * gb)
        expectCode(ErrorCode.INSUFFICIENT_SPACE) { SpaceCheck.require(10 * gb, gb) }
    }

    @Test
    fun progress_is_throttled_but_the_final_update_always_arrives() {
        var now = 0L
        val seen = ArrayList<Progress>()
        val t = ThrottledProgress(ProgressSink { seen.add(it) }, 200) { now }
        for (i in 0 until 100) { now += 10; t.onProgress(Progress(Stage.WRITING, i.toLong(), 100, i.toLong(), 100)) }
        t.onProgress(Progress(Stage.DONE, 100, 100, 100, 100))
        assertTrue(seen.size in 4..8)
        assertEquals(Stage.DONE, seen.last().stage)
        assertEquals(1.0, seen.last().fraction, 0.0)
    }
}
