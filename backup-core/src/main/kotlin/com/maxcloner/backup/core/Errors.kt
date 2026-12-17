package com.maxcloner.backup.core

/**
 * Stable error codes. They are shown to the user and written into diagnostics reports,
 * so the numbers must never be reused for a different meaning.
 */
enum class ErrorCode(val code: String, val summary: String) {
    WRONG_PASSWORD("MCB-1001", "Wrong password"),
    BAD_RECOVERY_KEY("MCB-1002", "Wrong recovery key"),
    REPO_HEADER_INVALID("MCB-1003", "Backup set header is damaged"),
    KDF_TOO_WEAK("MCB-1004", "Backup set uses a key-derivation setting that is too weak"),

    SEGMENT_HEADER_INVALID("MCB-2001", "Segment header is invalid"),
    BLOCK_AUTH_FAILED("MCB-2002", "Data block failed authentication (damaged or tampered)"),
    SEGMENT_TRUNCATED("MCB-2003", "Segment is truncated"),
    SEGMENT_TRAILER_MISMATCH("MCB-2004", "Segment trailer does not match its content"),
    SEGMENT_MISSING("MCB-2005", "Segment file is missing"),
    SEGMENT_SIZE_MISMATCH("MCB-2006", "Segment size differs from the manifest"),
    BLOCK_OUT_OF_ORDER("MCB-2007", "Data block is out of order or belongs to another file"),
    BLOCK_TOO_LARGE("MCB-2008", "Data block length is not plausible"),
    SEGMENT_HASH_MISMATCH("MCB-2009", "Segment hash differs from the manifest"),

    MANIFEST_INVALID("MCB-3001", "Manifest is invalid"),
    MANIFEST_HASH_MISMATCH("MCB-3002", "Manifest hash differs from the completion marker"),
    SNAPSHOT_INCOMPLETE("MCB-3003", "Backup is incomplete (no completion marker)"),
    COMPLETE_AUTH_FAILED("MCB-3004", "Completion marker failed authentication"),
    FILE_HASH_MISMATCH("MCB-3005", "File content hash does not match the manifest"),
    FILE_SIZE_MISMATCH("MCB-3006", "File size does not match the manifest"),

    FORMAT_TOO_NEW("MCB-4001", "Backup was made by a newer MaxCloner; update the app"),
    FORMAT_UNSUPPORTED("MCB-4002", "Backup format is not supported"),
    SCHEMA_TOO_NEW("MCB-4003", "Backup manifest schema is newer than this app understands"),

    UNSAFE_PATH("MCB-5001", "Unsafe path rejected"),
    UNSAFE_SYMLINK("MCB-5002", "Unsafe symbolic link rejected"),
    DUPLICATE_PATH("MCB-5003", "Duplicate path in backup"),

    INSUFFICIENT_SPACE("MCB-6001", "Not enough free space"),
    CANCELLED("MCB-6002", "Cancelled"),
    IO_ERROR("MCB-6003", "Storage read/write error"),
    SOURCE_CHANGED("MCB-6004", "A file kept changing while it was being read"),
    INVALID_ARGUMENT("MCB-6005", "Invalid argument"),

    RESTORE_INSTALL_FAILED("MCB-7001", "An app could not be installed from the backup"),
    RESTORE_COMMIT_FAILED("MCB-7002", "Restored data could not be put in place; nothing was changed"),
    JOURNAL_INVALID("MCB-7003", "Restore journal is unreadable"),
    ROLLBACK_FAILED("MCB-7004", "Rollback could not be completed fully"),
    REPO_NOT_FOUND("MCB-7005", "No backup set found in this folder"),
    REPO_ALREADY_EXISTS("MCB-7006", "This folder already holds a backup set"),
}

open class BackupException(
    val errorCode: ErrorCode,
    detail: String? = null,
    cause: Throwable? = null,
) : Exception(buildMessage(errorCode, detail), cause) {
    companion object {
        private fun buildMessage(c: ErrorCode, d: String?) =
            if (d.isNullOrBlank()) "${c.code} ${c.summary}" else "${c.code} ${c.summary}: $d"
    }
}

class CancelledException : BackupException(ErrorCode.CANCELLED)

/** Cooperative cancellation. Long operations poll it between blocks and stop at a safe point. */
class CancelToken {
    @Volatile
    var cancelled: Boolean = false
        private set

    fun cancel() {
        cancelled = true
    }

    fun throwIfCancelled() {
        if (cancelled) throw CancelledException()
    }

    companion object {
        val NONE = CancelToken()
    }
}
