package com.maxcloner.backup.space

import java.io.File

/**
 * Where one cloned app keeps its files on this device. The Android app fills this in from the
 * engine's environment; tests fill it with temporary folders. The core never guesses paths.
 */
class AppFiles(
    val pkg: String,
    val versionCode: Long,
    val versionName: String,
    val abis: List<String>,
    /** The engine's per-app code folder: base.apk and splits/<name>.apk. May lack base.apk for apps installed from the host. */
    val apkDir: File,
    val dataDir: File,
    val deDataDir: File,
    /** External app data (Android/data/<pkg> inside the clone's own storage), if the engine has one. */
    val extDataDir: File?,
)

/** One space (the engine's "user") with its apps, as presented to the backup job. */
class SpaceSource(val userId: Int, val name: String, val group: String, val apps: List<AppFiles>)

/** The parts of an app that go into a backup, and the folder name each one gets inside the archive. */
enum class Kind(val dir: String, val external: Boolean) {
    APK("apk", false),
    DATA("data", false),
    DE("de", false),
    EXT("ext", true);

    companion object {
        fun ofDir(d: String): Kind? = values().firstOrNull { it.dir == d }
    }
}

/** Archive path scheme: `u<spaceId>/<package>/<kind>/<relative path>`. */
object ArchivePaths {
    fun appPrefix(userId: Int, pkg: String) = "u$userId/$pkg"
    fun kindPrefix(userId: Int, pkg: String, kind: Kind) = "u$userId/$pkg/${kind.dir}"

    class Parsed(val userId: Int, val pkg: String, val kind: Kind, val rest: String)

    /** Returns null for paths that are not app content (e.g. a bare `u0` directory entry). */
    fun parse(path: String): Parsed? {
        val parts = path.split('/', limit = 4)
        if (parts.size < 3) return null
        val u = parts[0]
        if (!u.startsWith("u")) return null
        val id = u.substring(1).toIntOrNull() ?: return null
        val kind = Kind.ofDir(parts[2]) ?: return null
        return Parsed(id, parts[1], kind, if (parts.size == 4) parts[3] else "")
    }
}

/** Names of top-level folders inside an app's data that are rebuilt by the app and not worth backing up. */
object DefaultExcludes {
    private val TOP_LEVEL = setOf("cache", "code_cache", "lib")

    /** Used for DATA, DE and EXT roots. */
    fun dataExclude(relPath: String, isDir: Boolean): Boolean = relPath in TOP_LEVEL
}

/** Keeps only base.apk and splits/<name>.apk of an app's code folder (native libs and package.conf are rebuilt by the engine). */
object ApkExcludes {
    fun exclude(relPath: String, isDir: Boolean): Boolean = when {
        relPath == "base.apk" -> false
        relPath == "splits" -> !isDir
        relPath.startsWith("splits/") && relPath.endsWith(".apk") && relPath.count { it == '/' } == 1 -> false
        else -> true
    }
}
