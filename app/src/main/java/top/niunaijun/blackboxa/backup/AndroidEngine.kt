package top.niunaijun.blackboxa.backup

import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.maxcloner.backup.restore.AppRef
import com.maxcloner.backup.restore.SpaceRef
import com.maxcloner.backup.space.AppFiles
import com.maxcloner.backup.space.AppInstaller
import com.maxcloner.backup.space.DataLayout
import com.maxcloner.backup.space.Kind
import com.maxcloner.backup.space.MaintenanceGate
import com.maxcloner.backup.space.SpaceNamer
import com.maxcloner.backup.space.SpaceSource
import com.maxcloner.backup.space.TxnRoots
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.fake.frameworks.BActivityManager
import top.niunaijun.blackboxa.data.SpaceRepository
import java.io.File
import java.util.zip.ZipFile

/**
 * The glue between the backup core (plain Kotlin) and the MaxCloner engine (Bcore): where files live,
 * how apps are installed into a space, and how clone processes are stopped while files are copied.
 */
object AndroidEngine {
    private const val TAG = "AndroidEngine"

    /** Bump when the on-disk layout of the engine changes in a way restores must know about. */
    const val ENGINE_SCHEMA = 1

    val roots: TxnRoots get() = TxnRoots(BEnvironment.getVirtualRoot(), BEnvironment.getExternalVirtualRoot())

    fun appVersion(context: android.content.Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    fun deviceAbis(): List<String> = Build.SUPPORTED_ABIS.toList()

    fun spaceIds(): List<Int> = BlackBoxCore.get().users.map { it.id }.sorted()

    private fun versionOf(info: android.content.pm.PackageInfo): Long = PackageInfoCompat.getLongVersionCode(info)

    /** What exists in each space right now (for the restore planner). */
    fun existingSpaces(): List<SpaceRef> = spaceIds().map { id ->
        val apps = installedIn(id).map { AppRef(it.packageName, versionOf(it)) }
        SpaceRef(id, SpaceRepository.nameOf(id), SpaceRepository.groupOf(id), apps)
    }

    private fun installedIn(userId: Int) = try {
        BlackBoxCore.get().getInstalledPackages(0, userId) ?: emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "cannot list packages of space $userId: ${e.message}")
        emptyList()
    }

    /** Describes the selected spaces for the backup job. */
    fun sources(userIds: Collection<Int>, onlyPackages: Map<Int, Set<String>?> = emptyMap()): List<SpaceSource> =
        userIds.sorted().map { id ->
            val apps = installedIn(id)
                .filter { p -> onlyPackages[id]?.contains(p.packageName) ?: true }
                .map { p ->
                    val pkg = p.packageName
                    val apkDir = BEnvironment.getAppDir(pkg)
                    AppFiles(
                        pkg = pkg,
                        versionCode = versionOf(p),
                        versionName = p.versionName ?: "",
                        abis = abisOf(File(apkDir, "base.apk")),
                        apkDir = apkDir,
                        dataDir = BEnvironment.getDataDir(pkg, id),
                        deDataDir = BEnvironment.getDeDataDir(pkg, id),
                        extDataDir = BEnvironment.getExternalDataDir(pkg, id),
                    )
                }
            SpaceSource(id, SpaceRepository.nameOf(id), SpaceRepository.groupOf(id), apps)
        }

    /** ABIs an APK ships native code for (lib/<abi>/ entries); empty = pure Java, runs anywhere. */
    private fun abisOf(apk: File): List<String> {
        if (!apk.isFile) return emptyList()
        return try {
            ZipFile(apk).use { z ->
                val set = LinkedHashSet<String>()
                val e = z.entries()
                while (e.hasMoreElements()) {
                    val n = e.nextElement().name
                    if (n.startsWith("lib/")) n.split('/').getOrNull(1)?.let { set.add(it) }
                }
                set.toList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    val layout = DataLayout { pkg, userId, kind ->
        when (kind) {
            Kind.DATA -> BEnvironment.getDataDir(pkg, userId)
            Kind.DE -> BEnvironment.getDeDataDir(pkg, userId)
            Kind.EXT -> BEnvironment.getExternalDataDir(pkg, userId)
            Kind.APK -> null
        }
    }

    val installer = object : AppInstaller {
        override fun installedVersion(pkg: String, userId: Int): Long? = try {
            if (!BlackBoxCore.get().isInstalled(pkg, userId)) null
            else BlackBoxCore.getBPackageManager().getPackageInfo(pkg, 0, userId)?.let { versionOf(it) } ?: 0L
        } catch (e: Exception) {
            null
        }

        override fun hostHasApp(pkg: String): Boolean = try {
            BlackBoxCore.getPackageManager().getPackageInfo(pkg, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

        override fun installFromBackup(pkg: String, userId: Int, baseApk: File, splitsDir: File?) {
            val r = BlackBoxCore.get().installPackageFromBackup(baseApk, splitsDir, userId)
            if (!r.success) throw IllegalStateException(r.msg ?: "install failed")
        }

        override fun installFromHost(pkg: String, userId: Int) {
            val r = BlackBoxCore.get().installPackageAsUser(pkg, userId)
            if (!r.success) throw IllegalStateException(r.msg ?: "install failed")
        }

        override fun uninstall(pkg: String, userId: Int) {
            BlackBoxCore.get().uninstallPackageAsUser(pkg, userId)
        }
    }

    val namer = SpaceNamer { userId, name, group ->
        if (name.isNotBlank()) SpaceRepository.rename(userId, name)
        if (group.isNotBlank()) SpaceRepository.setGroup(userId, group)
    }

    /**
     * Stops the given apps and refuses to start them until [MaintenanceGate.exit]. The engine side holds a
     * lease that runs out on its own, so this renews it every minute while the job works.
     */
    fun newGate(): MaintenanceGate = object : MaintenanceGate {
        @Volatile private var targets: Map<Int, List<String>> = emptyMap()
        @Volatile private var renewer: Thread? = null

        override fun enter(targets: List<Pair<Int, String>>) {
            this.targets = targets.groupBy({ it.first }, { it.second })
            freezeAll()
            val t = Thread({
                try {
                    while (!Thread.currentThread().isInterrupted) {
                        Thread.sleep(60_000)
                        freezeAll()
                    }
                } catch (_: InterruptedException) {
                }
            }, "mcb-gate-renew")
            t.isDaemon = true
            renewer = t
            t.start()
        }

        private fun freezeAll() {
            for ((u, pkgs) in targets) BActivityManager.get().freezePackages(u, pkgs.toTypedArray(), 10 * 60_000L)
        }

        override fun exit() {
            renewer?.interrupt()
            renewer = null
            for ((u, pkgs) in targets) BActivityManager.get().thawPackages(u, pkgs.toTypedArray())
            targets = emptyMap()
        }
    }
}
