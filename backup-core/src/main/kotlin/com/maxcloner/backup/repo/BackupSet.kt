package com.maxcloner.backup.repo

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.core.Hex
import com.maxcloner.backup.crypto.RepoHeader
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.io.BackupStorage
import com.maxcloner.backup.snapshot.SnapshotReader
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A snapshot found in a backup folder. [error] is set when it cannot be opened with the given keys. */
class SnapshotInfo(
    val dir: String,
    val createdAt: Long,
    val files: Long,
    val totalBytes: Long,
    val appVersion: String,
    val kind: String,
    val error: ErrorCode?,
)

/**
 * A backup folder = one *backup set*: a `repo.mcr` header (password/recovery-key wrapped key) plus
 * `snap-*` folders. Snapshots with no COMPLETE marker (an interrupted backup) are never listed as usable.
 */
object BackupSet {
    const val HEADER = "repo.mcr"

    fun exists(storage: BackupStorage) = storage.exists(HEADER)

    /** Creates a new backup set in an empty folder. Never overwrites an existing one. */
    fun create(storage: BackupStorage, password: CharArray, iterations: Int = RepoHeader.DEFAULT_ITERATIONS): RepoHeader.Created {
        if (exists(storage)) throw BackupException(ErrorCode.REPO_ALREADY_EXISTS)
        val c = RepoHeader.create(password, iterations)
        storage.openWrite(HEADER).use { it.write(c.headerBytes) }
        return c
    }

    private fun readHeader(storage: BackupStorage): ByteArray {
        if (!exists(storage)) throw BackupException(ErrorCode.REPO_NOT_FOUND)
        return storage.openRead(HEADER).use { it.readBytes() }
    }

    fun unlockWithPassword(storage: BackupStorage, password: CharArray, allowWeakKdf: Boolean = false): RepoKeys =
        RepoHeader.unlockWithPassword(readHeader(storage), password, allowWeakKdf)

    fun unlockWithRecovery(storage: BackupStorage, recoveryKey: String): RepoKeys =
        RepoHeader.unlockWithRecovery(readHeader(storage), recoveryKey)

    /** Newest first. Directories that are not snapshots are ignored; incomplete ones are skipped. */
    fun listSnapshots(storage: BackupStorage, keys: RepoKeys): List<SnapshotInfo> {
        val out = ArrayList<SnapshotInfo>()
        for (name in storage.list("")) {
            if (!name.startsWith("snap-")) continue
            if (!storage.exists("$name/COMPLETE")) continue
            try {
                val r = SnapshotReader.open(storage, name, keys)
                out.add(SnapshotInfo(name, r.complete.createdAt, r.complete.files, r.complete.totalBytes, r.meta.appVersion, r.meta.kind, null))
            } catch (e: BackupException) {
                out.add(SnapshotInfo(name, 0, 0, 0, "", "", e.errorCode))
            }
        }
        return out.sortedByDescending { it.createdAt }
    }

    /** Leftover folders of backups that never finished (no COMPLETE). Safe to delete. */
    fun incompleteSnapshots(storage: BackupStorage): List<String> =
        storage.list("").filter { it.startsWith("snap-") && !storage.exists("$it/COMPLETE") }

    /** `snap-20260131-235959-ab12cd34` and a random 16-byte id. UTC, so names sort by time. */
    fun newSnapshotName(now: Long = System.currentTimeMillis(), random: SecureRandom = SecureRandom()): Pair<String, ByteArray> {
        val id = ByteArray(16).also(random::nextBytes)
        val f = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return "snap-${f.format(Date(now))}-${Hex.encode(id).substring(0, 8)}" to id
    }

    fun deleteSnapshot(storage: BackupStorage, dir: String): Boolean {
        require(dir.startsWith("snap-") && !dir.contains('/')) { "not a snapshot folder" }
        // Remove the completion marker first so a half-deleted snapshot is never offered for restore.
        storage.delete("$dir/COMPLETE")
        return storage.deleteTree(dir)
    }
}
