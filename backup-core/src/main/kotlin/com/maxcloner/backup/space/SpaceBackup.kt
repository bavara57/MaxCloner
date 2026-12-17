package com.maxcloner.backup.space

import com.maxcloner.backup.core.CancelToken
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.io.FsOps
import com.maxcloner.backup.job.BackupRunner
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.SourceSpec
import com.maxcloner.backup.snapshot.SnapshotMeta
import com.maxcloner.backup.snapshot.WriterOptions
import java.io.File

/** Keeps clone apps from writing while their files are being copied, so the backup is consistent. */
interface MaintenanceGate {
    /** Stop the given (spaceId, package) pairs and refuse to start them until [exit]. */
    fun enter(targets: List<Pair<Int, String>>)

    fun exit()

    object NONE : MaintenanceGate {
        override fun enter(targets: List<Pair<Int, String>>) {}
        override fun exit() {}
    }
}

/** Builds and runs a backup of whole spaces (APKs + data) using [BackupRunner]. */
class SpaceBackup(
    private val storage: BackupStorage,
    private val keys: RepoKeys,
    private val fs: FsOps,
    private val workDir: File,
    private val options: WriterOptions = WriterOptions(),
    private val gate: MaintenanceGate = MaintenanceGate.NONE,
) {
    fun run(
        snapDir: String,
        snapshotId: ByteArray,
        spaces: List<SpaceSource>,
        meta: SnapshotMeta,
        progress: ProgressSink = ProgressSink.NONE,
        cancel: CancelToken = CancelToken.NONE,
    ): BackupRunner.Outcome {
        val sources = ArrayList<SourceSpec>()
        val logical = ArrayList<Pair<String, Map<String, Any?>>>()
        val targets = ArrayList<Pair<Int, String>>()
        for (space in spaces.sortedBy { it.userId }) {
            logical.add("space" to mapOf("userId" to space.userId.toLong(), "name" to space.name, "group" to space.group))
            for (app in space.apps.sortedBy { it.pkg }) {
                targets.add(space.userId to app.pkg)
                logical.add(
                    "app" to mapOf(
                        "userId" to space.userId.toLong(),
                        "pkg" to app.pkg,
                        "versionCode" to app.versionCode,
                        "versionName" to app.versionName,
                        "abis" to app.abis,
                        "hasApk" to File(app.apkDir, "base.apk").isFile,
                    ),
                )
                sources.add(SourceSpec(ArchivePaths.kindPrefix(space.userId, app.pkg, Kind.APK), app.apkDir, ApkExcludes::exclude))
                sources.add(SourceSpec(ArchivePaths.kindPrefix(space.userId, app.pkg, Kind.DATA), app.dataDir, DefaultExcludes::dataExclude))
                sources.add(SourceSpec(ArchivePaths.kindPrefix(space.userId, app.pkg, Kind.DE), app.deDataDir, DefaultExcludes::dataExclude))
                app.extDataDir?.let { sources.add(SourceSpec(ArchivePaths.kindPrefix(space.userId, app.pkg, Kind.EXT), it, DefaultExcludes::dataExclude)) }
            }
        }
        gate.enter(targets)
        try {
            return BackupRunner(storage, keys, fs, workDir, options).run(snapDir, snapshotId, sources, meta, logical, progress, cancel)
        } finally {
            gate.exit()
        }
    }
}
