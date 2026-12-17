package com.maxcloner.backup.space

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.io.FsOps
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.SpaceCheck
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.json.Json
import com.maxcloner.backup.restore.Extractor
import com.maxcloner.backup.restore.PlanAction
import com.maxcloner.backup.restore.PlanItem
import com.maxcloner.backup.restore.RestorePlan
import com.maxcloner.backup.snapshot.SnapshotReader
import java.io.File
import java.io.FileOutputStream

/** The engine side of a restore. The Android app implements it with the Bcore package manager. */
interface AppInstaller {
    /** Version code of the app inside the given space, or null when it is not installed there. */
    fun installedVersion(pkg: String, userId: Int): Long?

    /** True when the phone itself has this app (apps cloned straight from the phone have no APK of their own). */
    fun hostHasApp(pkg: String): Boolean

    /** Installs from APK files taken from the backup. Throws on failure. */
    fun installFromBackup(pkg: String, userId: Int, baseApk: File, splitsDir: File?)

    /** Installs the phone's own copy of the app into the space. Throws on failure. */
    fun installFromHost(pkg: String, userId: Int)

    fun uninstall(pkg: String, userId: Int)
}

/** Where the engine keeps data for (space, package). `null` means the engine has no such folder. */
fun interface DataLayout {
    fun dir(pkg: String, userId: Int, kind: Kind): File?
}

/** Called for spaces that were created by a restore so they get their old name and group back. */
fun interface SpaceNamer {
    fun onSpaceCreated(userId: Int, name: String, group: String)
}

/**
 * Staging and rollback folders must sit on the same file system as the folder they replace, because
 * the swap is done with atomic renames. The engine keeps app data on internal storage and "external"
 * data on shared storage, so there are two roots.
 */
class TxnRoots(val internal: File, val external: File?)

class RestoreOutcome(
    val txnId: String,
    val restoredApps: Int,
    val installedApps: List<String>,
    /** Apps that were upgraded in place from the backup's APK; a rollback restores their data but cannot downgrade the APK. */
    val upgradedApps: List<String>,
    val skippedSymlinks: List<String>,
    val hasRollbackPoint: Boolean,
)

enum class TxnState { STAGING, STAGED, COMMITTING, COMMITTED, ROLLED_BACK }

class TxnInfo(val id: String, val state: TxnState, val createdAt: Long, val apps: Int)

/**
 * Restore = Preview (planner) -> Stage -> Commit -> optional Rollback (design 2.8).
 *
 *  Stage   : everything is unpacked and hash-verified into `<root>/.restore/<txn>/stage`. Live data is untouched;
 *            a failure or a cancel here just deletes the staging folder.
 *  Commit  : apps are stopped and frozen, missing apps are installed, then for each data folder the live one is
 *            renamed into `rollback/` and the staged one renamed into place. Each step is recorded in a journal
 *            before and after it happens, so a crash or a failure can always be undone ([recover], [rollback]).
 *            Cancel is not honoured during commit: it is short (renames only) and stopping half way is the risk.
 *  Rollback: the journal is replayed backwards.
 */
class SpaceRestore(
    private val fs: FsOps,
    private val layout: DataLayout,
    private val installer: AppInstaller,
    private val roots: TxnRoots,
    private val gate: MaintenanceGate = MaintenanceGate.NONE,
    private val namer: SpaceNamer? = null,
    private val rename: (File, File) -> Boolean = { a, b -> a.renameTo(b) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun restore(
        reader: SnapshotReader,
        catalog: BackupCatalog,
        plan: RestorePlan,
        existingSpaceIds: Set<Int>,
        progress: ProgressSink = ProgressSink.NONE,
        cancel: CancelToken = CancelToken.NONE,
        txnId: String = newTxnId(),
    ): RestoreOutcome {
        val items = plan.items.filter { it.action != PlanAction.SKIP && it.targetUserId != null }
        if (items.isEmpty()) throw BackupException(ErrorCode.INVALID_ARGUMENT, "nothing to restore")
        if (plan.blockers.isNotEmpty()) throw BackupException(ErrorCode.INSUFFICIENT_SPACE, plan.blockers.joinToString())

        // Preflight: refuse before changing anything when an app could not be installed afterwards.
        val missing = items.filter { it.needsInstall() && !catalog.appHasApk(it.backupUserId, it.pkg) && !installer.hostHasApp(it.pkg) }
        if (missing.isNotEmpty()) {
            throw BackupException(ErrorCode.RESTORE_INSTALL_FAILED, "no APK in the backup and not installed on this phone: " + missing.joinToString { it.pkg })
        }
        SpaceCheck.require(plan.neededBytes, fs.freeBytes(roots.internal))

        val txn = Txn(txnId)
        txn.dirs().forEach { it.mkdirs() }
        txn.journal.state = TxnState.STAGING
        txn.journal.apps = items.size
        txn.save()
        val skipped = ArrayList<String>()
        try {
            stage(reader, items, txn, progress, cancel, skipped, plan.totalBytes)
            cancel.throwIfCancelled()
        } catch (t: Throwable) {
            txn.deleteAll()
            throw t
        }
        txn.journal.state = TxnState.STAGED
        txn.save()

        progress.onProgress(Progress(Stage.FINALIZING, 0, items.size.toLong(), 0, 0))
        val installed = ArrayList<String>()
        val upgraded = ArrayList<String>()
        gate.enter(items.map { it.targetUserId!! to it.pkg })
        try {
            txn.journal.state = TxnState.COMMITTING
            txn.save()
            try {
                var n = 0L
                for (item in items) {
                    commitItem(item, catalog, txn, installed, upgraded)
                    progress.onProgress(Progress(Stage.FINALIZING, ++n, items.size.toLong(), 0, 0, item.pkg))
                }
            } catch (t: Throwable) {
                // Undo everything that was done, then report the original failure.
                try {
                    undo(txn)
                    txn.journal.state = TxnState.ROLLED_BACK
                    txn.save()
                    txn.deleteAll()
                } catch (u: Throwable) {
                    t.addSuppressed(u)
                }
                throw if (t is BackupException) t else BackupException(ErrorCode.RESTORE_COMMIT_FAILED, t.message, t)
            }
            txn.journal.state = TxnState.COMMITTED
            txn.save()
        } finally {
            gate.exit()
        }
        deleteStage(txn)
        for (item in items) {
            val t = item.targetUserId!!
            if (t !in existingSpaceIds) {
                val sp = catalog.spaces.firstOrNull { it.userId == item.backupUserId }
                if (sp != null) namer?.onSpaceCreated(t, sp.name, sp.group)
            }
        }
        progress.onProgress(Progress(Stage.DONE, items.size.toLong(), items.size.toLong(), plan.totalBytes, plan.totalBytes))
        return RestoreOutcome(txnId, items.size, installed, upgraded, skipped, hasRollbackPoint = txn.journal.ops.any { it.type == OpType.MOVE })
    }

    // ---------------------------------------------------------------- staging

    private fun stage(reader: SnapshotReader, items: List<PlanItem>, txn: Txn, progress: ProgressSink, cancel: CancelToken, skipped: MutableList<String>, totalBytes: Long) {
        var doneBytes = 0L
        var doneFiles = 0L
        val totalFiles = items.sumOf { it.fileCount }
        for (item in items) {
            val t = item.targetUserId!!
            for (kind in Kind.values()) {
                val destRoot = txn.stageRoot(kind) ?: continue
                val prefix = ArchivePaths.kindPrefix(item.backupUserId, item.pkg, kind) + "/"
                val rewritePrefix = ArchivePaths.kindPrefix(t, item.pkg, kind) + "/"
                val baseBytes = doneBytes
                val baseFiles = doneFiles
                val r = Extractor.extract(
                    reader, destRoot, fs,
                    filter = { it.path.startsWith(prefix) },
                    rewrite = { rewritePrefix + it.removePrefix(prefix) },
                    progress = { p ->
                        if (p.stage == Stage.EXTRACTING) progress.onProgress(Progress(Stage.EXTRACTING, baseFiles + p.filesDone, totalFiles, baseBytes + p.bytesDone, totalBytes, p.currentPath))
                    },
                    cancel = cancel,
                    checkSpace = false,
                )
                doneBytes += r.bytes
                doneFiles += r.files
                skipped.addAll(r.skipped)
                // DATA and DE always exist for an installed app; make sure an empty backup folder still replaces the live one.
                if (kind == Kind.DATA || kind == Kind.DE) File(destRoot, rewritePrefix.trimEnd('/')).mkdirs()
            }
        }
    }

    private fun deleteStage(txn: Txn) {
        deleteTree(txn.internalStage, fs)
        txn.stageDir(true)?.let { deleteTree(it, fs) }
    }

    // ---------------------------------------------------------------- commit

    private fun PlanItem.needsInstall() = installer.installedVersion(pkg, targetUserId!!) == null

    private fun commitItem(item: PlanItem, catalog: BackupCatalog, txn: Txn, installed: MutableList<String>, upgraded: MutableList<String>) {
        val t = item.targetUserId!!
        val have = installer.installedVersion(item.pkg, t)
        val backupVersion = catalog.spaces.firstOrNull { it.userId == item.backupUserId }?.apps?.firstOrNull { it.pkg == item.pkg }?.versionCode ?: 0L
        val apkRoot = File(txn.internalStage, ArchivePaths.kindPrefix(t, item.pkg, Kind.APK))
        val base = File(apkRoot, "base.apk")
        val splits = File(apkRoot, "splits").takeIf { it.isDirectory }
        if (have == null || backupVersion > have) {
            val op = txn.begin(Op(OpType.INSTALL, pkg = item.pkg, userId = t, newInstall = have == null))
            try {
                if (base.isFile) installer.installFromBackup(item.pkg, t, base, splits) else installer.installFromHost(item.pkg, t)
            } catch (e: Throwable) {
                throw BackupException(ErrorCode.RESTORE_INSTALL_FAILED, item.pkg + ": " + e.message, e)
            }
            txn.done(op)
            if (have == null) installed.add(item.pkg) else upgraded.add(item.pkg)
        }
        for (kind in listOf(Kind.DATA, Kind.DE, Kind.EXT)) {
            val staged = File(txn.stageRoot(kind) ?: continue, ArchivePaths.kindPrefix(t, item.pkg, kind))
            if (!staged.isDirectory) continue
            val live = layout.dir(item.pkg, t, kind) ?: continue
            live.parentFile?.mkdirs()
            val rb = File(txn.rollbackRoot(kind)!!, ArchivePaths.kindPrefix(t, item.pkg, kind))
            if (live.exists()) {
                rb.parentFile?.mkdirs()
                move(txn, live, rb, item.pkg, t)
            }
            move(txn, staged, live, item.pkg, t)
        }
    }

    private fun move(txn: Txn, from: File, to: File, pkg: String, userId: Int) {
        val op = txn.begin(Op(OpType.MOVE, pkg = pkg, userId = userId, from = from.absolutePath, to = to.absolutePath))
        if (!rename(from, to)) throw BackupException(ErrorCode.RESTORE_COMMIT_FAILED, "rename ${from.name} failed")
        txn.done(op)
    }

    // ---------------------------------------------------------------- undo / recovery

    /** Replays the journal backwards. Every step checks what actually exists, so it is safe to run twice. */
    private fun undo(txn: Txn) {
        var failed: String? = null
        for (op in txn.journal.ops.reversed()) {
            try {
                when (op.type) {
                    OpType.MOVE -> {
                        val from = File(op.from!!)
                        val to = File(op.to!!)
                        // from -> to was (maybe) done; put it back if to exists and from does not.
                        if (fs.lstat(to) != null && fs.lstat(from) == null) {
                            from.parentFile?.mkdirs()
                            if (!rename(to, from)) failed = "cannot move back ${to.name}"
                        }
                    }
                    OpType.INSTALL -> if (op.newInstall && installer.installedVersion(op.pkg!!, op.userId!!) != null) installer.uninstall(op.pkg, op.userId)
                }
            } catch (e: Throwable) {
                failed = e.message ?: e.javaClass.simpleName
            }
        }
        if (failed != null) throw BackupException(ErrorCode.ROLLBACK_FAILED, failed)
    }

    /**
     * Call at app start: a transaction that never reached COMMITTED means the app died during a restore.
     * Such transactions are rolled back so live data is exactly what it was before.
     */
    fun recover(): List<TxnInfo> {
        val out = ArrayList<TxnInfo>()
        for (id in txnIds()) {
            val txn = Txn(id)
            val j = try {
                txn.load()
            } catch (e: BackupException) {
                continue
            }
            when (j.state) {
                TxnState.STAGING, TxnState.STAGED -> txn.deleteAll()
                TxnState.COMMITTING -> {
                    gate.enter(targetsOf(txn))
                    try {
                        undo(txn)
                        txn.journal.state = TxnState.ROLLED_BACK
                        txn.save()
                        txn.deleteAll()
                    } finally {
                        gate.exit()
                    }
                }
                TxnState.ROLLED_BACK -> txn.deleteAll()
                TxnState.COMMITTED -> {}
            }
            out.add(TxnInfo(id, j.state, j.createdAt, j.apps))
        }
        return out
    }

    /** Restore points the user can still undo (finished restores whose rollback data was kept). */
    fun listRollbackPoints(): List<TxnInfo> = txnIds().mapNotNull { id ->
        try {
            val j = Txn(id).load()
            if (j.state == TxnState.COMMITTED) TxnInfo(id, j.state, j.createdAt, j.apps) else null
        } catch (e: BackupException) {
            null
        }
    }.sortedByDescending { it.createdAt }

    /** Undoes a finished restore: previous data comes back, data created by the restore is dropped. */
    fun rollback(txnId: String, gateTargets: List<Pair<Int, String>> = emptyList()) {
        val txn = Txn(txnId)
        val j = txn.load()
        if (j.state != TxnState.COMMITTED) throw BackupException(ErrorCode.INVALID_ARGUMENT, "not a finished restore: ${j.state}")
        val targets = gateTargets.ifEmpty { targetsOf(txn) }
        gate.enter(targets)
        try {
            undo(txn)
            j.state = TxnState.ROLLED_BACK
            txn.save()
            txn.deleteAll()
        } finally {
            gate.exit()
        }
    }

    /** Frees the space held by a rollback point once the user is happy with the restore. */
    fun discardRollbackPoint(txnId: String) {
        val txn = Txn(txnId)
        val j = txn.load()
        if (j.state != TxnState.COMMITTED) throw BackupException(ErrorCode.INVALID_ARGUMENT, "not a finished restore: ${j.state}")
        txn.deleteAll()
    }

    // ---------------------------------------------------------------- journal and folders

    private fun targetsOf(txn: Txn): List<Pair<Int, String>> =
        txn.journal.ops.filter { it.pkg != null && it.userId != null }.map { it.userId!! to it.pkg!! }.distinct()

    private enum class OpType { INSTALL, MOVE }

    private class Op(
        val type: OpType,
        val pkg: String? = null,
        val userId: Int? = null,
        val newInstall: Boolean = false,
        val from: String? = null,
        val to: String? = null,
        var done: Boolean = false,
    )

    private class JournalData(var state: TxnState = TxnState.STAGING, var createdAt: Long = 0, var apps: Int = 0, val ops: MutableList<Op> = ArrayList())

    private fun txnIds(): List<String> {
        val d = File(roots.internal, ".restore")
        return (d.list() ?: emptyArray()).filter { File(d, it, ).isDirectory }.sorted()
    }

    private inner class Txn(val id: String) {
        val journal = JournalData(createdAt = clock())
        private val base = File(roots.internal, ".restore/$id")
        private val extBase = roots.external?.let { File(it, ".restore/$id") }
        private val journalFile = File(base, "journal.json")

        fun dirs(): List<File> = listOfNotNull(File(base, "stage"), File(base, "rollback"), extBase?.let { File(it, "stage") }, extBase?.let { File(it, "rollback") })
        val internalStage: File get() = File(base, "stage")
        fun stageDir(external: Boolean): File? = if (external) extBase?.let { File(it, "stage") } else File(base, "stage")
        fun stageRoot(kind: Kind): File? = stageDir(kind.external)
        fun rollbackRoot(kind: Kind): File? = if (kind.external) extBase?.let { File(it, "rollback") } else File(base, "rollback")

        fun begin(op: Op): Op {
            journal.ops.add(op)
            save()
            return op
        }

        fun done(op: Op) {
            op.done = true
            save()
        }

        fun save() {
            base.mkdirs()
            val ops = journal.ops.map { o ->
                val m = LinkedHashMap<String, Any?>()
                m["type"] = o.type.name
                m["done"] = o.done
                if (o.pkg != null) m["pkg"] = o.pkg
                if (o.userId != null) m["userId"] = o.userId.toLong()
                if (o.type == OpType.INSTALL) m["newInstall"] = o.newInstall
                if (o.from != null) m["from"] = o.from
                if (o.to != null) m["to"] = o.to
                m
            }
            val doc = mapOf("v" to 1L, "id" to id, "state" to journal.state.name, "createdAt" to journal.createdAt, "apps" to journal.apps.toLong(), "ops" to ops)
            val tmp = File(base, "journal.json.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(Json.write(doc).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(journalFile)) {
                journalFile.delete()
                if (!tmp.renameTo(journalFile)) throw BackupException(ErrorCode.IO_ERROR, "cannot write restore journal")
            }
        }

        fun load(): JournalData {
            if (!journalFile.isFile) throw BackupException(ErrorCode.JOURNAL_INVALID, "no journal in $id")
            val m = try {
                Json.parseObject(journalFile.readText(Charsets.UTF_8))
            } catch (e: BackupException) {
                throw BackupException(ErrorCode.JOURNAL_INVALID, id, e)
            }
            try {
                journal.state = TxnState.valueOf(m["state"] as String)
                journal.createdAt = m["createdAt"] as Long
                journal.apps = (m["apps"] as Long).toInt()
                journal.ops.clear()
                for (o in m["ops"] as List<*>) {
                    @Suppress("UNCHECKED_CAST")
                    val om = o as Map<String, Any?>
                    journal.ops.add(
                        Op(
                            OpType.valueOf(om["type"] as String),
                            pkg = om["pkg"] as? String,
                            userId = (om["userId"] as? Long)?.toInt(),
                            newInstall = om["newInstall"] as? Boolean ?: false,
                            from = om["from"] as? String,
                            to = om["to"] as? String,
                            done = om["done"] as? Boolean ?: false,
                        ),
                    )
                }
            } catch (e: Exception) {
                throw BackupException(ErrorCode.JOURNAL_INVALID, id, e)
            }
            return journal
        }

        fun deleteAll() {
            deleteTree(base, fs)
            extBase?.let { deleteTree(it, fs) }
        }
    }

    companion object {
        fun newTxnId(): String = "t" + System.currentTimeMillis().toString(36) + java.lang.Long.toString(java.util.Random().nextLong() ushr 40, 36)

        /** Deletes a folder without ever following symlinks (uses [fs], so it also works on Android 5-7). */
        fun deleteTree(f: File, fs: FsOps) {
            val st = fs.lstat(f) ?: return
            if (st.type == com.maxcloner.backup.io.EntryType.DIR) f.listFiles()?.forEach { deleteTree(it, fs) }
            f.delete()
        }
    }
}
