package top.niunaijun.blackboxa.bean

/** One virtual space ("user") and the clone apps installed in it. */
data class SpaceInfo(
    val id: Int,
    val name: String,
    val group: String,
    val appNames: List<String>,
    val packages: List<String>,
    val storageBytes: Long,
    val runningProcesses: Int,
    val ramKb: Long
) {
    val appCount: Int get() = packages.size
}

/** Totals shown in the dashboard header. */
data class SpaceOverview(
    val spaces: List<SpaceInfo>,
    val totalCloneApps: Int,
    val runningProcesses: Int,
    val slotsTotal: Int,
    val ramKb: Long,
    val cloneStorageBytes: Long,
    val freeStorageBytes: Long,
    val totalStorageBytes: Long
)
