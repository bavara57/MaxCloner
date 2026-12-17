package top.niunaijun.blackboxa.backup

import android.content.Context
import android.net.Uri
import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.core.CancelledException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.job.ThrottledProgress
import com.maxcloner.backup.repo.BackupSet
import com.maxcloner.backup.restore.RestorePlan
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.snapshot.WriterOptions
import com.maxcloner.backup.space.BackupCatalog
import com.maxcloner.backup.space.SpaceBackup
import com.maxcloner.backup.space.SpaceRestore
import com.maxcloner.backup.verify.Verifier
import com.maxcloner.backup.verify.VerifyLevel
import top.niunaijun.blackbox.core.env.BEnvironment
import java.io.File

/** What a finished job tells the user. Never contains passwords, keys or file contents. */
class JobResult(
    val ok: Boolean,
    val cancelled: Boolean,
    val title: String,
    val details: List<String> = emptyList(),
    val errorCode: String? = null,
    /** Set after a restore that replaced data: lets the user undo it. */
    val rollbackTxn: String? = null,
)

/** One unit of work for the foreground service. */
abstract class Job(val kind: String, val title: String) {
    val cancel = CancelToken()
    abstract fun run(context: Context, progress: ProgressSink): JobResult
    open fun wipe() {}
}

object Jobs {
    fun workDir(context: Context): File = File(context.cacheDir, "mcb-work").also { it.mkdirs() }

    fun fromException(what: String, t: Throwable): JobResult = when (t) {
        is CancelledException -> JobResult(false, true, what, listOf("cancelled"), ErrorCode.CANCELLED.code)
        is BackupException -> JobResult(false, false, what, listOf(t.errorCode.summary), t.errorCode.code)
        else -> JobResult(false, false, what, listOf(t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")), null)
    }

    class Backup(
        private val treeUri: Uri,
        private val keys: RepoKeys,
        private val userIds: Set<Int>,
        title: String,
    ) : Job("backup", title) {
        override fun run(context: Context, progress: ProgressSink): JobResult {
            val storage = SafStorage(context, treeUri)
            try {
                val (name, id) = BackupSet.newSnapshotName()
                val spaces = AndroidEngine.sources(userIds)
                val meta = SnapshotMeta(
                    appVersion = AndroidEngine.appVersion(context),
                    engineSchema = AndroidEngine.ENGINE_SCHEMA,
                    deviceAbis = AndroidEngine.deviceAbis(),
                )
                val out = SpaceBackup(storage, keys, AndroidFsOps(), workDir(context), WriterOptions(), AndroidEngine.newGate())
                    .run(name, id, spaces, meta, progress, cancel)
                val notes = ArrayList<String>()
                notes.add("files=${out.result.files}, bytes=${out.result.dataBytes}")
                if (out.result.unstableFiles > 0) notes.add("unstable=${out.result.unstableFiles}")
                if (out.skippedSymlinks.isNotEmpty()) notes.add("skippedLinks=${out.skippedSymlinks.size}")
                // A backup nobody has checked is only a hope: read it back (STANDARD = every segment hash).
                progress.onProgress(Progress(Stage.VERIFYING, 0, 0, 0, 0))
                val v = try {
                    Verifier.verify(storage, name, keys, VerifyLevel.STANDARD, cancel, progress)
                } catch (c: CancelledException) {
                    return JobResult(true, false, title, notes + "verify skipped (cancelled): run Verify later", null)
                }
                if (!v.ok) {
                    return JobResult(false, false, title, listOf("verify failed") + v.issues.take(5).map { it.code.code }, v.issues.firstOrNull()?.code?.code)
                }
                return JobResult(true, false, title, notes + "verified=STANDARD", null)
            } catch (t: Throwable) {
                return fromException(title, t)
            }
        }

        override fun wipe() = keys.wipe()
    }

    class Verify(private val treeUri: Uri, private val keys: RepoKeys, private val snapDir: String, private val level: VerifyLevel, title: String) : Job("verify", title) {
        override fun run(context: Context, progress: ProgressSink): JobResult {
            return try {
                val r = Verifier.verify(SafStorage(context, treeUri), snapDir, keys, level, cancel, progress)
                if (r.ok) JobResult(true, false, title, listOf("level=$level"))
                else JobResult(false, false, title, r.issues.take(8).map { "${it.code.code} ${it.where}" }, r.issues.firstOrNull()?.code?.code)
            } catch (t: Throwable) {
                fromException(title, t)
            }
        }

        override fun wipe() = keys.wipe()
    }

    class Restore(
        private val treeUri: Uri,
        private val keys: RepoKeys,
        private val snapDir: String,
        private val catalog: BackupCatalog,
        private val plan: RestorePlan,
        title: String,
    ) : Job("restore", title) {
        override fun run(context: Context, progress: ProgressSink): JobResult {
            return try {
                val storage = SafStorage(context, treeUri)
                val reader = SnapshotReader.open(storage, snapDir, keys)
                val rs = restorer()
                val out = rs.restore(reader, catalog, plan, AndroidEngine.spaceIds().toSet(), progress, cancel)
                val d = ArrayList<String>()
                d.add("apps=${out.restoredApps}")
                if (out.installedApps.isNotEmpty()) d.add("installed=${out.installedApps.size}")
                if (out.upgradedApps.isNotEmpty()) d.add("upgraded=${out.upgradedApps.joinToString()}")
                if (out.skippedSymlinks.isNotEmpty()) d.add("skippedLinks=${out.skippedSymlinks.size}")
                JobResult(true, false, title, d, null, if (out.hasRollbackPoint) out.txnId else null)
            } catch (t: Throwable) {
                fromException(title, t)
            }
        }

        override fun wipe() = keys.wipe()
    }

    /** Runs [block] only while no backup/restore job is running, and keeps new ones from starting meanwhile. */
    fun <T> exclusive(block: () -> T): T {
        if (!JobHub.tryBeginRecovery()) throw IllegalStateException("another backup or restore is running")
        try {
            return block()
        } finally {
            JobHub.endRecovery()
        }
    }

    fun restorer() = SpaceRestore(AndroidFsOps(), AndroidEngine.layout, AndroidEngine.installer, AndroidEngine.roots, AndroidEngine.newGate(), AndroidEngine.namer)

    /**
     * Run at app start: undoes a restore that was cut short (app killed, phone restarted, battery died).
     * Costs one directory listing when there is nothing to do.
     */
    fun recoverInterruptedRestore(): Int {
        val d = File(BEnvironment.getVirtualRoot(), ".restore")
        val ext = BEnvironment.getExternalVirtualRoot()?.let { File(it, ".restore") }
        if (!d.exists() && ext?.exists() != true) return 0
        if (!JobHub.tryBeginRecovery()) return 0
        try {
            return restorer().recover().count { it.state != com.maxcloner.backup.space.TxnState.COMMITTED }
        } finally {
            JobHub.endRecovery()
        }
    }
}
