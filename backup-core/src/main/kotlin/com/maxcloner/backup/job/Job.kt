package com.maxcloner.backup.job

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode

enum class Stage { PREPARING, CHECKING_SPACE, SCANNING, WRITING, VERIFYING, EXTRACTING, FINALIZING, DONE }

/** Snapshot of how far a job has come; the UI shows these numbers directly. */
class Progress(
    val stage: Stage,
    val filesDone: Long,
    val filesTotal: Long,
    val bytesDone: Long,
    val bytesTotal: Long,
    val currentPath: String? = null,
) {
    val fraction: Double get() = if (bytesTotal > 0) (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0) else if (filesTotal > 0) filesDone.toDouble() / filesTotal else 0.0
}

fun interface ProgressSink {
    fun onProgress(p: Progress)

    companion object {
        val NONE = ProgressSink { }
    }
}

/** Throttles progress so a fast loop does not flood the UI; the final update is always delivered. */
class ThrottledProgress(private val sink: ProgressSink, private val minIntervalMs: Long = 200, private val clock: () -> Long = System::currentTimeMillis) : ProgressSink {
    private var last = 0L
    override fun onProgress(p: Progress) {
        val now = clock()
        if (p.stage == Stage.DONE || now - last >= minIntervalMs) {
            last = now
            sink.onProgress(p)
        }
    }
}

class SpaceCheckResult(val ok: Boolean, val neededBytes: Long, val availableBytes: Long) {
    val shortByBytes: Long get() = if (ok || availableBytes < 0) 0 else neededBytes - availableBytes
}

/** Free-space rules run before any backup or restore starts. */
object SpaceCheck {
    private const val MARGIN_FIXED = 64L shl 20
    private const val MARGIN_PERCENT = 5

    /** Compression is not counted on: the estimate is the uncompressed size plus per-block and manifest overhead. */
    fun neededForBackup(dataBytes: Long, fileCount: Long, blockSize: Int = 1 shl 20): Long {
        val blocks = dataBytes / blockSize + fileCount + 1
        val overhead = blocks * 64 + fileCount * 512
        return dataBytes + overhead + margin(dataBytes)
    }

    /** Restoring unpacks into a staging directory; replaced data is renamed aside, not copied. */
    fun neededForRestore(dataBytes: Long, fileCount: Long): Long = dataBytes + fileCount * 4096 + margin(dataBytes)

    private fun margin(bytes: Long) = MARGIN_FIXED + bytes / 100 * MARGIN_PERCENT

    /** @param available free bytes, or -1 when unknown (then the check passes but the UI should warn). */
    fun check(needed: Long, available: Long): SpaceCheckResult = SpaceCheckResult(available < 0 || available >= needed, needed, available)

    fun require(needed: Long, available: Long) {
        val r = check(needed, available)
        if (!r.ok) throw BackupException(ErrorCode.INSUFFICIENT_SPACE, "need ${r.neededBytes} B, have ${r.availableBytes} B")
    }
}
