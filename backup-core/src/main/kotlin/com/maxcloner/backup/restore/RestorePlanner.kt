package com.maxcloner.backup.restore

import com.maxcloner.backup.compat.Compatibility
import com.maxcloner.backup.job.SpaceCheck

class AppRef(
    val pkg: String,
    val versionCode: Long,
    val versionName: String = "",
    val abis: List<String> = emptyList(),
    val sizeBytes: Long = 0,
    val fileCount: Long = 0,
)

class SpaceRef(val userId: Int, val name: String, val group: String = "", val apps: List<AppRef>)

enum class RestoreMode {
    /** Every selected space becomes a new space with a fresh id. Never touches existing data. */
    NEW_SPACES,

    /** Keep the ids from the backup (best for WebView sessions). Conflicts are resolved per space. */
    SAME_IDS,

    /** Put selected apps into spaces that already exist (merge restore). Conflicts are resolved per app. */
    MERGE_INTO_EXISTING,
}

enum class ConflictType { SPACE_ID_IN_USE, APP_ALREADY_PRESENT, ABI_INCOMPATIBLE }

enum class Resolution {
    /** Leave the existing data alone and do not restore this item. */
    KEEP_EXISTING,

    /** Replace existing data with the backup's (a rollback point is created first). */
    REPLACE_WITH_BACKUP,

    /** Restore into a brand-new space instead. */
    RESTORE_AS_NEW_SPACE,
    SKIP,
}

enum class VersionRelation { SAME, BACKUP_NEWER, BACKUP_OLDER }

enum class WarningCode {
    /** Sessions may need re-verification on a new device: Keystore keys and device ids do not move. */
    LOGIN_MAY_NEED_VERIFICATION,

    /** Restoring under a different space id: data kept in WebView storage is tied to the id. */
    WEBVIEW_BOUND_TO_SPACE_ID,
    DOWNGRADE_ON_REPLACE,
    UNSTABLE_BACKUP_DATA,
}

class Conflict(
    val type: ConflictType,
    val backupUserId: Int,
    val pkg: String?,
    val existingUserId: Int?,
    val relation: VersionRelation?,
    val options: List<Resolution>,
    val default: Resolution,
) {
    /** Stable key the UI uses to remember the user's choice. */
    val key: String get() = "$type|$backupUserId|${pkg ?: "*"}"
}

enum class PlanAction { RESTORE_INTO_NEW_SPACE, RESTORE_INTO_SAME_ID, ADD_TO_EXISTING_SPACE, REPLACE_EXISTING, SKIP }

class PlanItem(
    val backupUserId: Int,
    val pkg: String,
    val action: PlanAction,
    val targetUserId: Int?,
    val sizeBytes: Long,
    val fileCount: Long,
    /** True when existing data is replaced, so a rollback point must be taken first. */
    val needsRollbackPoint: Boolean,
)

class RestorePlan(
    val items: List<PlanItem>,
    val conflicts: List<Conflict>,
    val warnings: Set<WarningCode>,
    val totalBytes: Long,
    val neededBytes: Long,
    val availableBytes: Long,
    /** Reasons the plan cannot run at all (e.g. not enough space). Empty = can run. */
    val blockers: List<String>,
) {
    val canRun: Boolean get() = blockers.isEmpty() && items.any { it.action != PlanAction.SKIP }
}

class RestoreRequest(
    val mode: RestoreMode,
    /** Selected backup spaces. A null package set means all apps of that space. */
    val selection: Map<Int, Set<String>?>,
    /** For MERGE_INTO_EXISTING: backup space id -> existing space id. */
    val mergeTargets: Map<Int, Int> = emptyMap(),
)

/**
 * Pure planning: turns "what is in the backup", "what is on this device" and "what the user chose"
 * into a list of actions, conflicts and warnings. It performs no I/O, so the same function drives
 * the Restore Preview screen and the real restore, and is fully unit-testable.
 */
object RestorePlanner {
    fun plan(
        backup: List<SpaceRef>,
        existing: List<SpaceRef>,
        request: RestoreRequest,
        deviceAbis: List<String>,
        availableBytes: Long,
        resolutions: Map<String, Resolution> = emptyMap(),
        backupHasUnstableFiles: Boolean = false,
    ): RestorePlan {
        val existingById = existing.associateBy { it.userId }
        val usedIds = HashSet<Int>(existing.map { it.userId })
        val newIdFor = HashMap<Int, Int>() // backup id -> allocated new id (stable across apps of one space)
        fun allocateNew(backupId: Int): Int = newIdFor.getOrPut(backupId) {
            var id = (usedIds.maxOrNull() ?: -1) + 1
            while (id in usedIds) id++
            usedIds.add(id)
            id
        }

        val items = ArrayList<PlanItem>()
        val conflicts = ArrayList<Conflict>()
        val warnings = LinkedHashSet<WarningCode>()
        warnings.add(WarningCode.LOGIN_MAY_NEED_VERIFICATION)
        if (backupHasUnstableFiles) warnings.add(WarningCode.UNSTABLE_BACKUP_DATA)

        for (space in backup.sortedBy { it.userId }) {
            val sel = request.selection[space.userId]
            if (!request.selection.containsKey(space.userId)) continue
            val apps = space.apps.filter { sel == null || it.pkg in sel }

            // Space-level decision for SAME_IDS
            var spaceResolution: Resolution? = null
            if (request.mode == RestoreMode.SAME_IDS) {
                val ex = existingById[space.userId]
                if (ex != null && ex.apps.isNotEmpty()) {
                    val c = Conflict(ConflictType.SPACE_ID_IN_USE, space.userId, null, ex.userId, null,
                        listOf(Resolution.RESTORE_AS_NEW_SPACE, Resolution.REPLACE_WITH_BACKUP, Resolution.KEEP_EXISTING), Resolution.RESTORE_AS_NEW_SPACE)
                    conflicts.add(c)
                    spaceResolution = resolutions[c.key] ?: c.default
                }
            }

            for (app in apps) {
                if (!Compatibility.abiSupported(app.abis, deviceAbis)) {
                    conflicts.add(Conflict(ConflictType.ABI_INCOMPATIBLE, space.userId, app.pkg, null, null, listOf(Resolution.SKIP), Resolution.SKIP))
                    items.add(PlanItem(space.userId, app.pkg, PlanAction.SKIP, null, app.sizeBytes, app.fileCount, false))
                    continue
                }
                when (request.mode) {
                    RestoreMode.NEW_SPACES -> {
                        val t = allocateNew(space.userId)
                        items.add(PlanItem(space.userId, app.pkg, PlanAction.RESTORE_INTO_NEW_SPACE, t, app.sizeBytes, app.fileCount, false))
                        warnings.add(WarningCode.WEBVIEW_BOUND_TO_SPACE_ID)
                    }
                    RestoreMode.SAME_IDS -> {
                        val ex = existingById[space.userId]
                        when {
                            ex == null || ex.apps.isEmpty() ->
                                items.add(PlanItem(space.userId, app.pkg, PlanAction.RESTORE_INTO_SAME_ID, space.userId, app.sizeBytes, app.fileCount, false))
                            spaceResolution == Resolution.REPLACE_WITH_BACKUP -> {
                                val present = ex.apps.firstOrNull { it.pkg == app.pkg }
                                if (present != null && app.versionCode < present.versionCode) warnings.add(WarningCode.DOWNGRADE_ON_REPLACE)
                                items.add(PlanItem(space.userId, app.pkg, PlanAction.REPLACE_EXISTING, space.userId, app.sizeBytes, app.fileCount, present != null))
                            }
                            spaceResolution == Resolution.KEEP_EXISTING ->
                                items.add(PlanItem(space.userId, app.pkg, PlanAction.SKIP, null, app.sizeBytes, app.fileCount, false))
                            else -> {
                                items.add(PlanItem(space.userId, app.pkg, PlanAction.RESTORE_INTO_NEW_SPACE, allocateNew(space.userId), app.sizeBytes, app.fileCount, false))
                                warnings.add(WarningCode.WEBVIEW_BOUND_TO_SPACE_ID)
                            }
                        }
                    }
                    RestoreMode.MERGE_INTO_EXISTING -> {
                        val tid = request.mergeTargets[space.userId]
                        val target = tid?.let { existingById[it] }
                        if (target == null) {
                            // No valid target chosen: the safe default is a new space, never an overwrite.
                            items.add(PlanItem(space.userId, app.pkg, PlanAction.RESTORE_INTO_NEW_SPACE, allocateNew(space.userId), app.sizeBytes, app.fileCount, false))
                            warnings.add(WarningCode.WEBVIEW_BOUND_TO_SPACE_ID)
                            continue
                        }
                        warnings.add(WarningCode.WEBVIEW_BOUND_TO_SPACE_ID)
                        val present = target.apps.firstOrNull { it.pkg == app.pkg }
                        if (present == null) {
                            items.add(PlanItem(space.userId, app.pkg, PlanAction.ADD_TO_EXISTING_SPACE, target.userId, app.sizeBytes, app.fileCount, false))
                        } else {
                            val rel = when {
                                app.versionCode == present.versionCode -> VersionRelation.SAME
                                app.versionCode > present.versionCode -> VersionRelation.BACKUP_NEWER
                                else -> VersionRelation.BACKUP_OLDER
                            }
                            val c = Conflict(ConflictType.APP_ALREADY_PRESENT, space.userId, app.pkg, target.userId, rel,
                                listOf(Resolution.KEEP_EXISTING, Resolution.REPLACE_WITH_BACKUP, Resolution.RESTORE_AS_NEW_SPACE), Resolution.KEEP_EXISTING)
                            conflicts.add(c)
                            when (resolutions[c.key] ?: c.default) {
                                Resolution.REPLACE_WITH_BACKUP -> {
                                    if (rel == VersionRelation.BACKUP_OLDER) warnings.add(WarningCode.DOWNGRADE_ON_REPLACE)
                                    items.add(PlanItem(space.userId, app.pkg, PlanAction.REPLACE_EXISTING, target.userId, app.sizeBytes, app.fileCount, true))
                                }
                                Resolution.RESTORE_AS_NEW_SPACE ->
                                    items.add(PlanItem(space.userId, app.pkg, PlanAction.RESTORE_INTO_NEW_SPACE, allocateNew(space.userId), app.sizeBytes, app.fileCount, false))
                                else -> items.add(PlanItem(space.userId, app.pkg, PlanAction.SKIP, null, app.sizeBytes, app.fileCount, false))
                            }
                        }
                    }
                }
            }
        }

        val active = items.filter { it.action != PlanAction.SKIP }
        val total = active.sumOf { it.sizeBytes }
        val needed = if (active.isEmpty()) 0 else SpaceCheck.neededForRestore(total, active.sumOf { it.fileCount })
        val blockers = ArrayList<String>()
        if (active.isEmpty()) blockers.add("NOTHING_TO_RESTORE")
        if (availableBytes >= 0 && availableBytes < needed) blockers.add("INSUFFICIENT_SPACE")
        return RestorePlan(items, conflicts, warnings, total, needed, availableBytes, blockers)
    }
}
