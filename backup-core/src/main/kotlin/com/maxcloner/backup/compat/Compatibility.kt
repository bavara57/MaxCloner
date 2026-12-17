package com.maxcloner.backup.compat

import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.format.Format
import com.maxcloner.backup.snapshot.ManifestMeta

enum class CompatStatus {
    OK,

    /** Readable, but the user should be told something (older engine layout, different ABI...). */
    OK_WITH_NOTES,

    /** Made by a newer MaxCloner: update the app, do not guess. */
    NEEDS_APP_UPDATE,
    UNSUPPORTED,
}

class CompatReport(val status: CompatStatus, val notes: List<String>, val code: ErrorCode?)

/**
 * Decides whether this build may restore a given backup. Rules (design 2.9):
 *  - a newer format major, or a minimum-reader version above ours -> NEEDS_APP_UPDATE (never guess);
 *  - older manifests are always readable through [com.maxcloner.backup.snapshot.ManifestMigrator];
 *  - an engine schema newer than the app's -> NEEDS_APP_UPDATE; older -> OK (restore is logical, so
 *    the current engine re-installs the apps and only the app data is copied).
 */
object Compatibility {
    fun check(meta: ManifestMeta, appEngineSchema: Int, appVersion: String = ""): CompatReport {
        val notes = ArrayList<String>()
        if (meta.formatMajor > Format.MAJOR || meta.minReaderMajor > Format.MAJOR ||
            (meta.minReaderMajor == Format.MAJOR && meta.minReaderMinor > Format.MINOR)
        ) {
            return CompatReport(CompatStatus.NEEDS_APP_UPDATE, listOf("backup format ${meta.formatMajor}.${meta.formatMinor}"), ErrorCode.FORMAT_TOO_NEW)
        }
        if (meta.schema > Format.MANIFEST_SCHEMA) {
            return CompatReport(CompatStatus.NEEDS_APP_UPDATE, listOf("manifest schema ${meta.schema}"), ErrorCode.SCHEMA_TOO_NEW)
        }
        if (meta.formatMajor < 1) return CompatReport(CompatStatus.UNSUPPORTED, emptyList(), ErrorCode.FORMAT_UNSUPPORTED)
        if (meta.engineSchema > appEngineSchema) {
            return CompatReport(CompatStatus.NEEDS_APP_UPDATE, listOf("engine schema ${meta.engineSchema} > $appEngineSchema"), ErrorCode.FORMAT_TOO_NEW)
        }
        if (meta.engineSchema < appEngineSchema) notes.add("Backup was made by an older engine layout (${meta.engineSchema}); apps will be re-installed by this version.")
        if (meta.schema < Format.MANIFEST_SCHEMA) notes.add("Backup manifest was upgraded from schema ${meta.schema}.")
        if (appVersion.isNotEmpty() && meta.appVersion.isNotEmpty() && meta.appVersion != appVersion) notes.add("Backup created by MaxCloner ${meta.appVersion}.")
        return CompatReport(if (notes.isEmpty()) CompatStatus.OK else CompatStatus.OK_WITH_NOTES, notes, null)
    }

    /** True when a 32-bit-only or 64-bit-only app can run on a device with these ABIs. Pure-Java apps (no ABIs) always can. */
    fun abiSupported(appAbis: List<String>, deviceAbis: List<String>): Boolean =
        appAbis.isEmpty() || appAbis.any { it in deviceAbis }
}
