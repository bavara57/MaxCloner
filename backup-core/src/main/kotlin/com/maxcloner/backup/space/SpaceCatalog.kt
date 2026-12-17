package com.maxcloner.backup.space

import com.maxcloner.backup.io.EntryType
import com.maxcloner.backup.restore.AppRef
import com.maxcloner.backup.restore.SpaceRef
import com.maxcloner.backup.snapshot.ManifestLine
import com.maxcloner.backup.snapshot.SnapshotReader

/** What a snapshot contains, read from its manifest only (no data blocks are touched). */
class BackupCatalog(val spaces: List<SpaceRef>, val hasApk: Set<Pair<Int, String>>, val unstableFiles: Long) {
    fun appHasApk(userId: Int, pkg: String) = (userId to pkg) in hasApk
}

object SpaceCatalog {
    fun read(reader: SnapshotReader): BackupCatalog {
        class SpaceInfo(var name: String = "", var group: String = "")
        class AppInfo(val pkg: String, val versionCode: Long, val versionName: String, val abis: List<String>, val hasApk: Boolean) {
            var bytes = 0L
            var files = 0L
        }

        val spaces = LinkedHashMap<Int, SpaceInfo>()
        val apps = LinkedHashMap<Pair<Int, String>, AppInfo>()
        var unstable = 0L
        reader.lines().use { it ->
            while (it.hasNext()) {
                when (val l = it.next()) {
                    is ManifestLine.Logical -> when (l.type) {
                        "space" -> {
                            val id = (l.raw["userId"] as? Long)?.toInt() ?: continue
                            val s = spaces.getOrPut(id) { SpaceInfo() }
                            s.name = l.raw["name"] as? String ?: ""
                            s.group = l.raw["group"] as? String ?: ""
                        }
                        "app" -> {
                            val id = (l.raw["userId"] as? Long)?.toInt() ?: continue
                            val pkg = l.raw["pkg"] as? String ?: continue
                            spaces.getOrPut(id) { SpaceInfo() }
                            apps[id to pkg] = AppInfo(
                                pkg,
                                (l.raw["versionCode"] as? Long) ?: 0L,
                                l.raw["versionName"] as? String ?: "",
                                (l.raw["abis"] as? List<*>)?.filterIsInstance<String>() ?: emptyList(),
                                l.raw["hasApk"] as? Boolean ?: true,
                            )
                        }
                    }
                    is ManifestLine.Entry -> {
                        if (l.entry.unstable) unstable++
                        val p = ArchivePaths.parse(l.entry.path) ?: continue
                        val a = apps[p.userId to p.pkg] ?: continue
                        if (l.entry.type == EntryType.FILE) {
                            a.files++
                            a.bytes += l.entry.size
                        }
                    }
                    else -> {}
                }
            }
        }
        val refs = spaces.map { (id, s) ->
            SpaceRef(
                id, s.name, s.group,
                apps.filter { it.key.first == id }.values.map { AppRef(it.pkg, it.versionCode, it.versionName, it.abis, it.bytes, it.files) },
            )
        }
        return BackupCatalog(refs, apps.filter { it.value.hasApk }.keys.toSet(), unstable)
    }
}
