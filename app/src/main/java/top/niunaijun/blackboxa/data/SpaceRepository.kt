package top.niunaijun.blackboxa.data

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import org.json.JSONObject
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.fake.frameworks.BActivityManager
import top.niunaijun.blackboxa.app.AppManager
import top.niunaijun.blackboxa.bean.SpaceInfo
import top.niunaijun.blackboxa.bean.SpaceOverview
import java.io.File

/**
 * Reads and edits clone spaces. Names, groups and app order are stored in the same
 * SharedPreferences file as before ("Remark<id>", "AppList<id>"); groups add "Group<id>".
 * All methods that touch storage or the engine are blocking: call them off the main thread.
 */
object SpaceRepository {
    private const val TAG = "SpaceRepository"
    private const val DEFAULT_SLOTS = 50

    private val prefs get() = AppManager.mRemarkSharedPreferences

    fun nameOf(id: Int): String {
        val v = prefs.getString("Remark$id", null)
        return if (v.isNullOrBlank()) "User $id" else v
    }

    fun groupOf(id: Int): String = prefs.getString("Group$id", "")?.trim() ?: ""

    fun rename(id: Int, name: String) {
        prefs.edit().putString("Remark$id", name.trim()).apply()
    }

    fun setGroup(id: Int, group: String) {
        prefs.edit().putString("Group$id", group.trim()).apply()
    }

    /** Stops every app in the space, deletes the space and all of its data, forgets its settings. */
    fun deleteSpace(id: Int) {
        val core = BlackBoxCore.get()
        try {
            core.getInstalledApplications(0, id).forEach { info ->
                try {
                    core.stopPackage(info.packageName, id)
                } catch (e: Exception) {
                    Log.w(TAG, "stopPackage failed for ${info.packageName}: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not enumerate packages of space $id: ${e.message}")
        }
        core.deleteUser(id)
        prefs.edit().remove("Remark$id").remove("Group$id").remove("AppList$id").apply()
    }

    fun stopAllInSpace(id: Int): Int {
        val core = BlackBoxCore.get()
        var n = 0
        core.getInstalledApplications(0, id).forEach { info ->
            try {
                core.stopPackage(info.packageName, id)
                n++
            } catch (e: Exception) {
                Log.w(TAG, "stopPackage failed for ${info.packageName}: ${e.message}")
            }
        }
        return n
    }

    /** Stops cached processes unused for at least [minIdleMs]. Never touches visible/service processes. */
    fun trimIdleProcesses(minIdleMs: Long): Int = BActivityManager.get().trimIdleProcesses(minIdleMs)

    fun loadOverview(context: Context): SpaceOverview {
        val core = BlackBoxCore.get()
        val users = core.users.sortedBy { it.id }

        // process stats: one entry per running virtual process
        val perUserProcs = HashMap<Int, MutableList<Int>>() // userId -> pids
        var slotsTotal = DEFAULT_SLOTS
        try {
            val json = BActivityManager.get().getProcessStatsJson()
            if (!json.isNullOrEmpty()) {
                val root = JSONObject(json)
                slotsTotal = root.optInt("slotsTotal", DEFAULT_SLOTS)
                val arr = root.optJSONArray("processes")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val pid = o.optInt("pid", -1)
                        if (pid > 0) perUserProcs.getOrPut(o.optInt("userId")) { mutableListOf() }.add(pid)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "process stats unavailable: ${e.message}")
        }
        val pssByPid = pssKb(context, perUserProcs.values.flatten())

        val spaces = users.map { u ->
            val infos = try {
                core.getInstalledApplications(0, u.id) ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
            val names = infos.map {
                try {
                    BlackBoxCore.getPackageManager().getApplicationLabel(it).toString()
                } catch (e: Exception) {
                    it.packageName
                }
            }
            val pids = perUserProcs[u.id].orEmpty()
            SpaceInfo(
                id = u.id,
                name = nameOf(u.id),
                group = groupOf(u.id),
                appNames = names,
                packages = infos.map { it.packageName },
                storageBytes = dirSize(BEnvironment.getUserDir(u.id)) + dirSize(BEnvironment.getExternalUserDir(u.id)),
                runningProcesses = pids.size,
                ramKb = pids.sumOf { pssByPid[it] ?: 0L }
            )
        }

        val stat = try {
            StatFs(Environment.getDataDirectory().path)
        } catch (e: Exception) {
            null
        }
        return SpaceOverview(
            spaces = spaces,
            totalCloneApps = spaces.sumOf { it.appCount },
            runningProcesses = spaces.sumOf { it.runningProcesses },
            slotsTotal = slotsTotal,
            ramKb = spaces.sumOf { it.ramKb },
            cloneStorageBytes = spaces.sumOf { it.storageBytes },
            freeStorageBytes = stat?.availableBytes ?: 0L,
            totalStorageBytes = stat?.totalBytes ?: 0L
        )
    }

    private fun pssKb(context: Context, pids: List<Int>): Map<Int, Long> {
        if (pids.isEmpty()) return emptyMap()
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val arr = pids.toIntArray()
            val infos = am.getProcessMemoryInfo(arr)
            val out = HashMap<Int, Long>()
            for (i in arr.indices) out[arr[i]] = infos[i].totalPss.toLong()
            out
        } catch (e: Exception) {
            Log.w(TAG, "memory info unavailable: ${e.message}")
            emptyMap()
        }
    }

    /** Total size of regular files below [dir]; does not follow symlinks. */
    fun dirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val f = stack.removeLast()
            try {
                val children = f.listFiles()
                if (children == null) {
                    total += f.length()
                    continue
                }
                for (c in children) {
                    if (java.nio.file.Files.isSymbolicLink(c.toPath())) continue
                    if (c.isDirectory) stack.add(c) else total += c.length()
                }
            } catch (e: Exception) {
                // unreadable entry: skip
            }
        }
        return total
    }
}
