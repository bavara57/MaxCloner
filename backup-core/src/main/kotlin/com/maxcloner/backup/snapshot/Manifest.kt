package com.maxcloner.backup.snapshot

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.io.EntryType

/** First line of the manifest: facts about the backup as a whole. Unknown keys are preserved in [raw]. */
class ManifestMeta(val raw: Map<String, Any?>) {
    val schema: Int get() = (raw["schema"] as? Long)?.toInt() ?: 1
    val formatMajor: Int get() = (raw["formatMajor"] as? Long)?.toInt() ?: 1
    val formatMinor: Int get() = (raw["formatMinor"] as? Long)?.toInt() ?: 0
    val minReaderMajor: Int get() = (raw["minReaderMajor"] as? Long)?.toInt() ?: 1
    val minReaderMinor: Int get() = (raw["minReaderMinor"] as? Long)?.toInt() ?: 0
    val kind: String get() = raw["kind"] as? String ?: "full"
    val parent: String? get() = raw["parent"] as? String
    val appVersion: String get() = raw["appVersion"] as? String ?: ""
    val engineSchema: Int get() = (raw["engineSchema"] as? Long)?.toInt() ?: 0
    val createdAt: Long get() = (raw["createdAt"] as? Long) ?: 0L
    val snapshotId: String get() = raw["snapshotId"] as? String ?: ""
    val repoId: String get() = raw["repoId"] as? String ?: ""
    val deviceAbis: List<String> get() = (raw["deviceAbis"] as? List<*>)?.filterIsInstance<String>() ?: emptyList()
}

/** Caller-supplied part of the meta line. */
class SnapshotMeta(
    val kind: String = "full",
    val parent: String? = null,
    val appVersion: String = "",
    val engineSchema: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val deviceAbis: List<String> = emptyList(),
    val extra: Map<String, Any?> = emptyMap(),
)

class FileEntry(
    val id: Long,
    val path: String,
    val type: EntryType,
    val size: Long,
    val mode: Int,
    val mtimeMs: Long,
    val sha256: String?,
    val link: String?,
    val seg: Int,
    val seq: Long,
    val off: Long,
    val blocks: Long,
    /** True when the file kept changing while it was read, so its content may not be a consistent snapshot. */
    val unstable: Boolean = false,
    val extra: Map<String, Any?> = emptyMap(),
) {
    fun toMap(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["t"] = "file"
        m["id"] = id
        m["p"] = path
        m["k"] = when (type) {
            EntryType.FILE -> "f"
            EntryType.DIR -> "d"
            EntryType.SYMLINK -> "l"
        }
        if (type == EntryType.FILE) m["s"] = size
        m["m"] = mode.toLong()
        m["mt"] = mtimeMs
        if (sha256 != null) m["h"] = sha256
        if (link != null) m["l"] = link
        if (type == EntryType.FILE && blocks > 0) {
            m["sg"] = seg.toLong()
            m["sq"] = seq
            m["of"] = off
            m["bl"] = blocks
        }
        if (unstable) m["u"] = true
        m.putAll(extra)
        return m
    }

    companion object {
        private val KNOWN = setOf("t", "id", "p", "k", "s", "m", "mt", "h", "l", "sg", "sq", "of", "bl", "u")

        fun fromMap(m: Map<String, Any?>): FileEntry {
            fun long(k: String, d: Long = 0) = (m[k] as? Long) ?: d
            val type = when (m["k"]) {
                "f" -> EntryType.FILE
                "d" -> EntryType.DIR
                "l" -> EntryType.SYMLINK
                else -> throw BackupException(ErrorCode.MANIFEST_INVALID, "entry kind ${m["k"]}")
            }
            val path = m["p"] as? String ?: throw BackupException(ErrorCode.MANIFEST_INVALID, "entry without path")
            return FileEntry(
                id = long("id"), path = path, type = type, size = long("s"), mode = long("m", 0b110_100_100).toInt(),
                mtimeMs = long("mt"), sha256 = m["h"] as? String, link = m["l"] as? String,
                seg = long("sg").toInt(), seq = long("sq"), off = long("of"), blocks = long("bl"),
                unstable = m["u"] == true, extra = m.filterKeys { it !in KNOWN },
            )
        }
    }
}

class SegmentRecord(val index: Int, val size: Long, val dataBlocks: Long, val dataBytes: Long, val sha256: String)

class ManifestEnd(val files: Long, val dataBytes: Long, val segments: List<SegmentRecord>, val unstableFiles: Long)

sealed class ManifestLine {
    class Meta(val meta: ManifestMeta) : ManifestLine()
    class Entry(val entry: FileEntry) : ManifestLine()

    /** Free-form logical record (spaces, apps, host settings...) written by the app layer. */
    class Logical(val type: String, val raw: Map<String, Any?>) : ManifestLine()
    class End(val end: ManifestEnd) : ManifestLine()
}

/**
 * Upgrades the meta line of older manifests to [Format.MANIFEST_SCHEMA]. Schema 1 is the first
 * released schema, so the default migrator has no steps; the chain mechanism is exercised by tests
 * with synthetic steps and by committed golden files for every released schema.
 */
class ManifestMigrator(private val steps: Map<Int, (MutableMap<String, Any?>) -> Unit> = emptyMap()) {
    fun migrate(meta: Map<String, Any?>, target: Int = Format.MANIFEST_SCHEMA): Map<String, Any?> {
        var schema = (meta["schema"] as? Long)?.toInt() ?: 1
        if (schema > target) throw BackupException(ErrorCode.SCHEMA_TOO_NEW, "schema $schema > $target")
        if (schema == target) return meta
        val m = LinkedHashMap(meta)
        while (schema < target) {
            val step = steps[schema] ?: throw BackupException(ErrorCode.FORMAT_UNSUPPORTED, "no migration from schema $schema")
            step(m)
            schema++
            m["schema"] = schema.toLong()
        }
        return m
    }
}
